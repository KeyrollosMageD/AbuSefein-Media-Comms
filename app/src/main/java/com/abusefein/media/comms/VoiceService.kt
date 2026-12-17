package com.abusefein.media.comms

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.Process
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.Arrays
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.sqrt

class VoiceService : Service() {

    private data class PeerInfo(
        val memberId: String,
        val name: String,
        val address: InetAddress,
        val lastSeenMs: Long
    )

    companion object {
        private const val CHANNEL_ID = "AbuSefeinCommsChannel"
        private const val MULTICAST_IP = "239.0.0.1"
        private const val PORT = 50005
        private const val SAMPLE_RATE = 16000
        private const val FRAME_SAMPLES = 320
        private const val FRAME_BYTES = 640 // 20 ms of 16 kHz, 16-bit mono PCM
        private const val HEADER_SIZE = 10
        private const val SENDER_QUEUE_CAPACITY = 3
        private const val PEER_TIMEOUT_MS = 12_000L
        private const val REMOTE_TALK_TIMEOUT_MS = 2_000L
        private const val SENDER_QUEUE_STALE_MS = 2_000L
        private const val HEARTBEAT_INTERVAL_MS = 2_500L
        private const val NOISE_GATE_RMS_THRESHOLD = 220.0
        private const val NOISE_GATE_HANGOVER_FRAMES = 12 // 240 ms hangover
        private const val DSCP_EF_TRAFFIC_CLASS = 0xB8
    }

    @Volatile private var isRunning = false
    @Volatile private var isTalking = false
    @Volatile private var isSpeakerMuted = false
    @Volatile private var hasNetworkError = false
    @Volatile private var socket: MulticastSocket? = null
    @Volatile private var groupAddress: InetAddress? = null

    private val setupInProgress = AtomicBoolean(false)
    private lateinit var multicastLock: WifiManager.MulticastLock
    private lateinit var wifiLock: WifiManager.WifiLock
    private lateinit var audioManager: AudioManager

    private val sendExecutor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "voice-network-sender").apply { isDaemon = true }
    }

    private val memberId: String by lazy {
        val prefs = getSharedPreferences("user_settings", Context.MODE_PRIVATE)
        prefs.getString("member_id", null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString("member_id", it).apply()
        }
    }

    private val localTag: Int by lazy { memberId.hashCode() }
    private val peers = ConcurrentHashMap<Int, PeerInfo>()
    private val remoteTalkers = ConcurrentHashMap<Int, Long>()
    private val senderQueues = ConcurrentHashMap<Int, ArrayBlockingQueue<ByteArray>>()
    private val senderLastAudioMs = ConcurrentHashMap<Int, Long>()

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            stopSelf()
            return
        }

        startForegroundCompat()

        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        multicastLock = wifi.createMulticastLock("AbuSefein:MulticastLock").apply {
            setReferenceCounted(false)
            runCatching { acquire() }
        }

        val wifiLockMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        } else {
            @Suppress("DEPRECATION")
            WifiManager.WIFI_MODE_FULL_HIGH_PERF
        }
        wifiLock = wifi.createWifiLock(wifiLockMode, "AbuSefein:VoiceWifiLock").apply {
            setReferenceCounted(false)
            runCatching { acquire() }
        }

        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        // Default route: loudspeaker on first launch.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = true
        } else {
            val speaker = audioManager.availableCommunicationDevices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
            }
            if (speaker != null) {
                audioManager.setCommunicationDevice(speaker)
            }
        }

        startNetworkAndAudioAsync()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            stopSelf()
            return START_NOT_STICKY
        }

        startForegroundCompat()

        if (!isRunning && !setupInProgress.get()) {
            startNetworkAndAudioAsync()
        }

        when (intent?.action) {
            "TOGGLE_MIC" -> {
                if (hasNetworkError) {
                    isTalking = false
                    updateNotificationAndState()
                } else {
                    isTalking = !isTalking
                    sendControlPacketAsync(isTalking)
                    updateNotificationAndState()
                }
            }
            "TOGGLE_SPEAKER" -> {
                isSpeakerMuted = !isSpeakerMuted
                if (isSpeakerMuted) {
                    clearAllSenderQueues()
                }
                updateNotificationAndState()
            }
            "SET_USERNAME" -> {
                val name = intent.getStringExtra("USERNAME")?.trim()?.take(24).orEmpty()
                if (name.isNotBlank()) {
                    getSharedPreferences("user_settings", Context.MODE_PRIVATE)
                        .edit()
                        .putString("username", name)
                        .apply()
                    sendMemberHeartbeatAsync()
                    broadcastState()
                }
            }
            "REQUEST_MEMBERS", "REQUEST_STATE", null -> {
                broadcastState()
            }
        }
        return START_STICKY
    }

    private fun startForegroundCompat() {
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(1, notification)
        }
    }

    private fun startNetworkAndAudioAsync() {
        if (!setupInProgress.compareAndSet(false, true)) return
        hasNetworkError = false
        thread(name = "voice-network-setup", start = true) {
            try {
                setupNetworkAndAudio()
            } finally {
                setupInProgress.set(false)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun setupNetworkAndAudio() {
        val group = try {
            InetAddress.getByName(MULTICAST_IP)
        } catch (_: Exception) {
            isRunning = false
            isTalking = false
            hasNetworkError = true
            broadcastState()
            return
        }
        groupAddress = group

        val connectivityManager =
            applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val wifiNetwork = findActiveWifiNetwork(connectivityManager)
        val wifiInterface = findWifiNetworkInterface(connectivityManager, wifiNetwork)

        val configuredSocket = try {
            MulticastSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(PORT))

                // Force socket onto active Wi-Fi network even when the router has no internet.
                if (wifiNetwork != null) {
                    runCatching { wifiNetwork.bindSocket(this) }
                }

                if (wifiInterface != null) {
                    runCatching { networkInterface = wifiInterface }
                    val joinedOnInterface = runCatching {
                        joinGroup(InetSocketAddress(group, PORT), wifiInterface)
                    }.isSuccess
                    if (!joinedOnInterface) {
                        @Suppress("DEPRECATION")
                        joinGroup(group)
                    }
                } else {
                    @Suppress("DEPRECATION")
                    joinGroup(group)
                }

                @Suppress("DEPRECATION")
                runCatching { loopbackMode = true }
                runCatching { trafficClass = DSCP_EF_TRAFFIC_CLASS }
                soTimeout = 500
                timeToLive = 1
            }
        } catch (_: Exception) {
            isRunning = false
            isTalking = false
            hasNetworkError = true
            broadcastState()
            return
        }

        runCatching { socket?.close() }
        socket = configuredSocket
        hasNetworkError = false
        isRunning = true
        broadcastState()

        // Send multicast heartbeats immediately on startup and every 2.5 seconds; prune stale peers/talkers.
        thread(name = "voice-member-heartbeat", start = true) {
            var lastHeartbeatMs = 0L
            while (isRunning) {
                val now = System.currentTimeMillis()
                val shouldSendHeartbeat = (now - lastHeartbeatMs) >= HEARTBEAT_INTERVAL_MS
                if (shouldSendHeartbeat) {
                    sendMemberHeartbeatSync()
                    lastHeartbeatMs = now
                }
                val peersExpired = pruneExpiredPeers(now)
                val talkersExpired = pruneExpiredRemoteTalkers(now)
                if (shouldSendHeartbeat || peersExpired || talkersExpired) {
                    broadcastState()
                }
                try {
                    Thread.sleep(500)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }

        thread(name = "voice-network-receiver", start = true) {
            val receiveBuffer = ByteArray(2048)
            while (isRunning) {
                try {
                    val activeSocket = socket
                    if (activeSocket == null || activeSocket.isClosed) {
                        Thread.sleep(25)
                        continue
                    }
                    val packet = DatagramPacket(receiveBuffer, receiveBuffer.size)
                    activeSocket.receive(packet)
                    val data = packet.data
                    val len = packet.length
                    val now = System.currentTimeMillis()

                    if (pruneExpiredRemoteTalkers(now) || pruneExpiredPeers(now)) {
                        broadcastState()
                    }

                    if (len >= HEADER_SIZE &&
                        data[0] == 0x41.toByte() &&
                        data[1] == 0x53.toByte() &&
                        data[2] == 0x46.toByte() &&
                        data[3] == 0x31.toByte()
                    ) {
                        val senderTag = readSenderTag(data)
                        if (senderTag == localTag) {
                            continue
                        }

                        val senderAddress = packet.address

                        when (data[4].toInt()) {
                            1 -> {
                                if (senderAddress != null) {
                                    peers.computeIfPresent(senderTag) { _, existing ->
                                        existing.copy(address = senderAddress, lastSeenMs = now)
                                    }
                                }
                                val wasRemoteTalking = remoteTalkers.isNotEmpty()
                                remoteTalkers[senderTag] = now
                                if (!wasRemoteTalking) {
                                    broadcastState()
                                }
                                if (!isSpeakerMuted && len > HEADER_SIZE) {
                                    // Copy because DatagramPacket's receive buffer is reused.
                                    val pcm = data.copyOfRange(HEADER_SIZE, len)
                                    senderLastAudioMs[senderTag] = now
                                    val senderQueue = senderQueues.computeIfAbsent(senderTag) {
                                        ArrayBlockingQueue(SENDER_QUEUE_CAPACITY)
                                    }
                                    while (!senderQueue.offer(pcm)) {
                                        senderQueue.poll()
                                    }
                                }
                            }
                            2 -> {
                                if (senderAddress != null) {
                                    peers.computeIfPresent(senderTag) { _, existing ->
                                        existing.copy(address = senderAddress, lastSeenMs = now)
                                    }
                                }
                                val remoteActive = data[5].toInt() != 0
                                if (remoteActive) {
                                    remoteTalkers[senderTag] = now
                                } else {
                                    remoteTalkers.remove(senderTag)
                                }
                                broadcastState()
                            }
                            3 -> if (len > HEADER_SIZE && senderAddress != null) {
                                runCatching {
                                    val payload = String(data, HEADER_SIZE, len - HEADER_SIZE, Charsets.UTF_8)
                                    val split = payload.indexOf('|')
                                    if (split > 0) {
                                        val id = payload.substring(0, split)
                                        val name = payload.substring(split + 1).trim().take(24)
                                        if (id != memberId && name.isNotBlank()) {
                                            val previous = peers.put(
                                                senderTag,
                                                PeerInfo(
                                                    memberId = id,
                                                    name = name,
                                                    address = senderAddress,
                                                    lastSeenMs = now
                                                )
                                            )
                                            if (previous == null || previous.name != name) {
                                                broadcastState()
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                } catch (_: SocketTimeoutException) {
                    val now = System.currentTimeMillis()
                    if (pruneExpiredRemoteTalkers(now) || pruneExpiredPeers(now)) {
                        broadcastState()
                    }
                } catch (_: Exception) {
                    if (isRunning) {
                        try {
                            Thread.sleep(10)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }
            }
        }

        thread(name = "voice-audio-playback", start = true) {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)

            val minBufSize = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBufSize <= 0) return@thread

            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val format = AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .build()
            val trackBuilder = AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                .setBufferSizeInBytes(minBufSize.coerceAtLeast(1280))
                .setTransferMode(AudioTrack.MODE_STREAM)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                trackBuilder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            }
            val audioTrack = trackBuilder.build()

            if (audioTrack.state != AudioTrack.STATE_INITIALIZED) {
                audioTrack.release()
                return@thread
            }

            val mixAccumulator = IntArray(FRAME_SAMPLES)
            val mixedFrame = ByteArray(FRAME_BYTES)
            val frameDurationNs = TimeUnit.MILLISECONDS.toNanos(20)

            try {
                audioTrack.play()
                var nextTickNs = System.nanoTime()

                while (isRunning) {
                    nextTickNs += frameDurationNs

                    if (isSpeakerMuted) {
                        if (senderQueues.isNotEmpty()) {
                            clearAllSenderQueues()
                        }
                    } else if (senderQueues.isNotEmpty()) {
                        var activeSources = 0
                        Arrays.fill(mixAccumulator, 0)
                        val now = System.currentTimeMillis()

                        val iterator = senderQueues.entries.iterator()
                        while (iterator.hasNext()) {
                            val entry = iterator.next()
                            val tag = entry.key
                            val senderQueue = entry.value
                            val pcm = senderQueue.poll()

                            if (pcm != null) {
                                activeSources++
                                val sampleCount = minOf(pcm.size / 2, FRAME_SAMPLES)
                                for (i in 0 until sampleCount) {
                                    val idx = i * 2
                                    val low = pcm[idx].toInt() and 0xFF
                                    val high = pcm[idx + 1].toInt()
                                    val sample = (high shl 8) or low
                                    mixAccumulator[i] += sample
                                }
                            } else {
                                val lastAudio = senderLastAudioMs[tag] ?: 0L
                                if (now - lastAudio > SENDER_QUEUE_STALE_MS) {
                                    iterator.remove()
                                    senderLastAudioMs.remove(tag)
                                }
                            }
                        }

                        if (activeSources > 0 && !isSpeakerMuted) {
                            for (i in 0 until FRAME_SAMPLES) {
                                val clamped = mixAccumulator[i].coerceIn(
                                    Short.MIN_VALUE.toInt(),
                                    Short.MAX_VALUE.toInt()
                                )
                                val idx = i * 2
                                mixedFrame[idx] = (clamped and 0xFF).toByte()
                                mixedFrame[idx + 1] = ((clamped shr 8) and 0xFF).toByte()
                            }

                            var offset = 0
                            while (isRunning && offset < FRAME_BYTES) {
                                val written = audioTrack.write(
                                    mixedFrame,
                                    offset,
                                    FRAME_BYTES - offset,
                                    AudioTrack.WRITE_BLOCKING
                                )
                                if (written <= 0) break
                                offset += written
                            }
                        }
                    }

                    val remainingNs = nextTickNs - System.nanoTime()
                    if (remainingNs > 0L) {
                        val sleepMs = remainingNs / 1_000_000L
                        val sleepNs = (remainingNs % 1_000_000L).toInt()
                        Thread.sleep(sleepMs, sleepNs)
                    } else if (remainingNs < -frameDurationNs * 2) {
                        nextTickNs = System.nanoTime()
                    }
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } catch (_: Exception) {
                // AudioTrack is always released below.
            } finally {
                runCatching { audioTrack.pause() }
                runCatching { audioTrack.flush() }
                runCatching { audioTrack.stop() }
                runCatching { audioTrack.release() }
            }
        }

        thread(name = "voice-audio-capture", start = true) {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)

            val minBufSize = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBufSize <= 0) return@thread
            val audioRecord = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBufSize, 1280)
            )
            if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                audioRecord.release()
                return@thread
            }

            val frame = ByteArray(FRAME_BYTES)
            val framedPacket = ByteArray(HEADER_SIZE + FRAME_BYTES)
            var echoCanceler: AcousticEchoCanceler? = null
            var noiseSuppressor: NoiseSuppressor? = null
            var isRecordingActive = false
            var hangoverFramesRemaining = 0

            try {
                // Enable AEC and NS when available; intentionally omit AGC to avoid background hiss.
                if (AcousticEchoCanceler.isAvailable()) {
                    echoCanceler = runCatching {
                        AcousticEchoCanceler.create(audioRecord.audioSessionId)?.apply { enabled = true }
                    }.getOrNull()
                }
                if (NoiseSuppressor.isAvailable()) {
                    noiseSuppressor = runCatching {
                        NoiseSuppressor.create(audioRecord.audioSessionId)?.apply { enabled = true }
                    }.getOrNull()
                }

                while (isRunning) {
                    if (!isTalking) {
                        if (isRecordingActive) {
                            runCatching { audioRecord.stop() }
                            isRecordingActive = false
                            hangoverFramesRemaining = 0
                        }
                        try {
                            Thread.sleep(20)
                        } catch (_: InterruptedException) {
                            break
                        }
                        continue
                    }

                    if (!isRecordingActive) {
                        val startedRecording = runCatching {
                            audioRecord.startRecording()
                            audioRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING
                        }.getOrDefault(false)

                        if (!startedRecording) {
                            try {
                                Thread.sleep(50)
                            } catch (_: InterruptedException) {
                                break
                            }
                            continue
                        }
                        isRecordingActive = true
                        hangoverFramesRemaining = 0
                    }

                    var filled = 0
                    while (isRunning && isTalking && filled < FRAME_BYTES) {
                        val read = audioRecord.read(
                            frame,
                            filled,
                            FRAME_BYTES - filled,
                            AudioRecord.READ_BLOCKING
                        )
                        if (read > 0) {
                            filled += read
                        } else if (read < 0) {
                            break
                        }
                    }

                    if (!isRunning) break
                    if (!isTalking) {
                        if (isRecordingActive) {
                            runCatching { audioRecord.stop() }
                            isRecordingActive = false
                            hangoverFramesRemaining = 0
                        }
                        continue
                    }
                    if (filled != FRAME_BYTES) continue

                    // RMS noise gate with 12-frame (240 ms) hangover and linear fade-out on final frame.
                    val rms = computeRmsPcm16Le(frame, FRAME_SAMPLES)
                    if (rms >= NOISE_GATE_RMS_THRESHOLD) {
                        hangoverFramesRemaining = NOISE_GATE_HANGOVER_FRAMES
                    } else if (hangoverFramesRemaining > 0) {
                        val isFinalHangoverFrame = (hangoverFramesRemaining == 1)
                        hangoverFramesRemaining--
                        if (isFinalHangoverFrame) {
                            applyLinearFadeOutPcm16Le(frame, FRAME_SAMPLES)
                        }
                    } else {
                        continue
                    }

                    val activeSocket = socket
                    if (activeSocket != null && !activeSocket.isClosed) {
                        writeHeader(framedPacket, type = 1, flag = 0)
                        System.arraycopy(frame, 0, framedPacket, HEADER_SIZE, FRAME_BYTES)
                        sendToPeersOrMulticast(activeSocket, framedPacket, group)
                    }
                }
            } catch (_: Exception) {
                // Service shutdown or an unavailable microphone.
            } finally {
                if (isRecordingActive || audioRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    runCatching { audioRecord.stop() }
                }
                runCatching { echoCanceler?.release() }
                runCatching { noiseSuppressor?.release() }
                runCatching { audioRecord.release() }
            }
        }
    }

    private fun computeRmsPcm16Le(pcm: ByteArray, sampleCount: Int): Double {
        var sumSquares = 0L
        for (i in 0 until sampleCount) {
            val idx = i * 2
            val low = pcm[idx].toInt() and 0xFF
            val high = pcm[idx + 1].toInt()
            val sample = ((high shl 8) or low).toLong()
            sumSquares += sample * sample
        }
        return sqrt(sumSquares.toDouble() / sampleCount.toDouble())
    }

    private fun applyLinearFadeOutPcm16Le(pcm: ByteArray, sampleCount: Int) {
        for (i in 0 until sampleCount) {
            val idx = i * 2
            val low = pcm[idx].toInt() and 0xFF
            val high = pcm[idx + 1].toInt()
            val sample = (high shl 8) or low
            val faded = (sample * (sampleCount - 1 - i)) / sampleCount
            pcm[idx] = (faded and 0xFF).toByte()
            pcm[idx + 1] = ((faded shr 8) and 0xFF).toByte()
        }
    }

    private fun clearAllSenderQueues() {
        senderQueues.values.forEach { it.clear() }
        senderQueues.clear()
        senderLastAudioMs.clear()
    }

    @Suppress("DEPRECATION")
    private fun findActiveWifiNetwork(connectivityManager: ConnectivityManager): Network? {
        return runCatching {
            connectivityManager.allNetworks.firstOrNull { network ->
                val capabilities = connectivityManager.getNetworkCapabilities(network)
                capabilities != null && capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
            }
        }.getOrNull()
    }

    private fun findWifiNetworkInterface(
        connectivityManager: ConnectivityManager,
        wifiNetwork: Network?
    ): NetworkInterface? {
        val excludedPrefixes = listOf(
            "rmnet", "ccmni", "pdp", "tun", "tap", "ppp", "pptp",
            "l2tp", "ipsec", "clat", "v4-", "dummy", "sit", "lo", "epdg"
        )

        fun isEligibleWifiInterface(netIf: NetworkInterface, requireWifiPrefix: Boolean): Boolean {
            val lowerName = netIf.name?.lowercase() ?: return false
            if (excludedPrefixes.any { lowerName.startsWith(it) }) return false
            val validState = runCatching {
                netIf.isUp && !netIf.isLoopback && !netIf.isPointToPoint && netIf.supportsMulticast()
            }.getOrDefault(false)
            if (!validState) return false
            val hasIpv4 = Collections.list(netIf.inetAddresses).any { it is Inet4Address && !it.isLoopbackAddress }
            if (!hasIpv4) return false
            return !requireWifiPrefix ||
                lowerName.startsWith("wlan") ||
                lowerName.startsWith("ap") ||
                lowerName.startsWith("swlan") ||
                lowerName.startsWith("wifi")
        }

        // 1. Check LinkProperties interface from ConnectivityManager's Wi-Fi Network first.
        val linkInterfaceName = runCatching {
            wifiNetwork?.let { connectivityManager.getLinkProperties(it)?.interfaceName }
        }.getOrNull()
        if (!linkInterfaceName.isNullOrBlank()) {
            val byLink = runCatching { NetworkInterface.getByName(linkInterfaceName) }.getOrNull()
            if (byLink != null && isEligibleWifiInterface(byLink, requireWifiPrefix = false)) {
                return byLink
            }
        }

        // 2. Fall back to scanning active wlan*/ap* interfaces.
        val allInterfaces = runCatching {
            NetworkInterface.getNetworkInterfaces()?.let { Collections.list(it) }.orEmpty()
        }.getOrDefault(emptyList())

        return allInterfaces.firstOrNull { isEligibleWifiInterface(it, requireWifiPrefix = true) }
    }

    private fun writeHeader(buffer: ByteArray, type: Int, flag: Int) {
        buffer[0] = 0x41 // 'A'
        buffer[1] = 0x53 // 'S'
        buffer[2] = 0x46 // 'F'
        buffer[3] = 0x31 // '1'
        buffer[4] = type.toByte()
        buffer[5] = flag.toByte()
        val tag = localTag
        buffer[6] = (tag ushr 24).toByte()
        buffer[7] = (tag ushr 16).toByte()
        buffer[8] = (tag ushr 8).toByte()
        buffer[9] = tag.toByte()
    }

    private fun readSenderTag(buffer: ByteArray): Int {
        return ((buffer[6].toInt() and 0xFF) shl 24) or
            ((buffer[7].toInt() and 0xFF) shl 16) or
            ((buffer[8].toInt() and 0xFF) shl 8) or
            (buffer[9].toInt() and 0xFF)
    }

    private fun pruneExpiredPeers(now: Long = System.currentTimeMillis()): Boolean {
        return peers.entries.removeIf { now - it.value.lastSeenMs > PEER_TIMEOUT_MS }
    }

    private fun pruneExpiredRemoteTalkers(now: Long = System.currentTimeMillis()): Boolean {
        return remoteTalkers.entries.removeIf { now - it.value > REMOTE_TALK_TIMEOUT_MS }
    }

    private fun sendToPeersOrMulticast(
        activeSocket: MulticastSocket,
        payload: ByteArray,
        fallbackGroup: InetAddress? = groupAddress
    ) {
        if (activeSocket.isClosed) return
        pruneExpiredPeers()
        val activePeers = peers.values.toList()
        if (activePeers.isNotEmpty()) {
            val sentAddresses = HashSet<InetAddress>(activePeers.size)
            for (peer in activePeers) {
                if (sentAddresses.add(peer.address)) {
                    runCatching {
                        activeSocket.send(DatagramPacket(payload, payload.size, peer.address, PORT))
                    }
                }
            }
        } else {
            val targetGroup = fallbackGroup
                ?: runCatching { InetAddress.getByName(MULTICAST_IP) }.getOrNull()?.also { groupAddress = it }
            if (targetGroup != null) {
                runCatching {
                    activeSocket.send(DatagramPacket(payload, payload.size, targetGroup, PORT))
                }
            }
        }
    }

    private fun sendMemberHeartbeatAsync() {
        if (sendExecutor.isShutdown) return
        runCatching {
            sendExecutor.execute { sendMemberHeartbeatSync() }
        }
    }

    private fun sendMemberHeartbeatSync() {
        try {
            val activeSocket = socket ?: return
            if (activeSocket.isClosed) return
            val targetGroup = groupAddress ?: InetAddress.getByName(MULTICAST_IP).also { groupAddress = it }
            val prefs = getSharedPreferences("user_settings", Context.MODE_PRIVATE)
            val username = prefs.getString("username", "عضو جديد")
                ?.trim()
                ?.take(24)
                ?.takeIf { it.isNotBlank() }
                ?: "عضو جديد"
            val body = "$memberId|$username".toByteArray(Charsets.UTF_8)
            val packet = ByteArray(HEADER_SIZE + body.size)
            writeHeader(packet, type = 3, flag = 0)
            System.arraycopy(body, 0, packet, HEADER_SIZE, body.size)
            activeSocket.send(DatagramPacket(packet, packet.size, targetGroup, PORT))
        } catch (_: Exception) { }
    }

    private fun sendControlPacketAsync(talking: Boolean) {
        if (sendExecutor.isShutdown) return
        runCatching {
            sendExecutor.execute { sendControlPacketSync(talking, socket) }
        }
    }

    private fun sendControlPacketSync(talking: Boolean, targetSocket: MulticastSocket? = socket) {
        try {
            val activeSocket = targetSocket ?: return
            if (activeSocket.isClosed) return
            val payload = ByteArray(HEADER_SIZE)
            writeHeader(payload, type = 2, flag = if (talking) 1 else 0)
            sendToPeersOrMulticast(activeSocket, payload, groupAddress)
        } catch (_: Exception) { }
    }

    private fun broadcastState() {
        val now = System.currentTimeMillis()
        pruneExpiredPeers(now)
        pruneExpiredRemoteTalkers(now)

        val localUsername = getSharedPreferences("user_settings", Context.MODE_PRIVATE)
            .getString("username", "عضو جديد")
            ?.trim()
            ?.take(24)
            ?.takeIf { it.isNotBlank() }
            ?: "عضو جديد"

        val names = (listOf(localUsername) + peers.values.map { it.name }).toTypedArray()
        val remoteTalking = remoteTalkers.isNotEmpty()

        val broadcast = Intent("VOICE_STATE_UPDATE").apply {
            putExtra("IS_TALKING", isTalking)
            putExtra("IS_MUTED", isSpeakerMuted)
            putExtra("REMOTE_TALKING", remoteTalking)
            putExtra("NETWORK_ERROR", hasNetworkError)
            putExtra("MEMBER_NAMES", names)
            putExtra("MEMBER_COUNT", names.size)
            setPackage(packageName)
        }
        sendBroadcast(broadcast)
    }

    private fun updateNotificationAndState() {
        val manager = getSystemService(NotificationManager::class.java)
        manager?.notify(1, buildNotification())
        broadcastState()
    }

    private fun buildNotification(): Notification {
        val toggleMicIntent = Intent(this, VoiceService::class.java).apply { action = "TOGGLE_MIC" }
        val pendingMic = PendingIntent.getService(
            this,
            0,
            toggleMicIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val openAppIntent = Intent(this, MainActivity::class.java)
        val pendingOpen = PendingIntent.getActivity(
            this,
            1,
            openAppIntent,
            PendingIntent.FLAG_IMMUTABLE
        )

        val status = if (isTalking) "🔴 المايك مفتوح (الكل يسمعك)" else "🟢 متصل بالشبكة المحلية"
        val btnText = if (isTalking) "إغلاق المايك 🔇" else "تحدث الآن 🎙️"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("تواصل خدمة أبو سيفين للميديا")
            .setContentText(status)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pendingOpen)
            .addAction(android.R.drawable.ic_btn_speak_now, btnText, pendingMic)
            .setOngoing(true)
            .build()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "تواصل الشبكة المحلية",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }

    override fun onDestroy() {
        isRunning = false
        isTalking = false

        val closingSocket = socket
        socket = null
        val submitted = runCatching {
            sendExecutor.execute {
                sendControlPacketSync(false, closingSocket)
                runCatching { closingSocket?.close() }
            }
            true
        }.getOrDefault(false)
        if (!submitted && closingSocket != null) {
            thread(name = "voice-socket-teardown", start = true) {
                runCatching { closingSocket.close() }
            }
        }
        sendExecutor.shutdown()

        peers.clear()
        remoteTalkers.clear()
        clearAllSenderQueues()

        if (::multicastLock.isInitialized && multicastLock.isHeld) {
            runCatching { multicastLock.release() }
        }
        if (::wifiLock.isInitialized && wifiLock.isHeld) {
            runCatching { wifiLock.release() }
        }
        if (::audioManager.isInitialized) {
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    audioManager.clearCommunicationDevice()
                } else {
                    @Suppress("DEPRECATION")
                    run {
                        audioManager.stopBluetoothSco()
                        audioManager.isBluetoothScoOn = false
                        audioManager.isSpeakerphoneOn = false
                    }
                }
                audioManager.mode = AudioManager.MODE_NORMAL
            }
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

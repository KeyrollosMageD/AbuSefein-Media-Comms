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
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class VoiceService : Service() {

    companion object {
        private const val CHANNEL_ID = "AbuSefeinCommsChannel"
        private const val MULTICAST_IP = "239.0.0.1"
        private const val PORT = 50005
        private const val SAMPLE_RATE = 16000
        private const val HEADER_SIZE = 10
        private const val MEMBER_TIMEOUT_MS = 12_000L
        private const val REMOTE_TALK_TIMEOUT_MS = 2_000L
    }

    @Volatile private var isRunning = false
    @Volatile private var isTalking = false
    @Volatile private var isSpeakerMuted = false
    @Volatile private var hasNetworkError = false
    @Volatile private var socket: MulticastSocket? = null
    @Volatile private var groupAddress: InetAddress? = null
    @Volatile private var playbackQueue: ArrayBlockingQueue<ByteArray>? = null

    private val setupInProgress = AtomicBoolean(false)
    private lateinit var multicastLock: WifiManager.MulticastLock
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
    private val members = ConcurrentHashMap<String, Pair<String, Long>>()
    private val remoteTalkers = ConcurrentHashMap<Int, Long>()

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
        multicastLock = wifi.createMulticastLock("AbuSefeinLock").apply {
            setReferenceCounted(false)
            acquire()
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
                    playbackQueue?.clear()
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
            "REQUEST_MEMBERS", "REQUEST_STATE" -> {
                broadcastState()
            }
            null -> {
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

                // Force multicast traffic onto the active Wi-Fi network even when it has no internet.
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

                // Request disabling local multicast loopback; senderTag also filters self-echo reliably.
                @Suppress("DEPRECATION")
                runCatching { loopbackMode = true }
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

        // Announce this device periodically and expire stale members/talkers.
        thread(name = "voice-member-heartbeat", start = true) {
            var tick = 0
            while (isRunning) {
                if (tick % 4 == 0) {
                    sendMemberHeartbeatSync()
                }
                val now = System.currentTimeMillis()
                val membersExpired = members.entries.removeIf { now - it.value.second > MEMBER_TIMEOUT_MS }
                val talkersExpired = pruneExpiredRemoteTalkers(now)
                if (tick % 4 == 0 || membersExpired || talkersExpired) {
                    broadcastState()
                }
                tick++
                try {
                    Thread.sleep(1_000)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }

        // 20 ms PCM frames (16 kHz * 16 bit * mono = 640 bytes).
        // Eight frames cap queued latency at about 160 ms; on overload discard the oldest.
        val queue = ArrayBlockingQueue<ByteArray>(8)
        playbackQueue = queue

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

                    if (pruneExpiredRemoteTalkers()) {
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

                        when (data[4].toInt()) {
                            1 -> {
                                val wasRemoteTalking = remoteTalkers.isNotEmpty()
                                remoteTalkers[senderTag] = System.currentTimeMillis()
                                if (!wasRemoteTalking) {
                                    broadcastState()
                                }
                                if (!isSpeakerMuted && len > HEADER_SIZE) {
                                    // Copy because DatagramPacket's receive buffer is reused.
                                    val pcm = data.copyOfRange(HEADER_SIZE, len)
                                    if (!queue.offer(pcm)) {
                                        queue.poll()
                                        queue.offer(pcm)
                                    }
                                }
                            }
                            2 -> {
                                val remoteActive = data[5].toInt() != 0
                                if (remoteActive) {
                                    remoteTalkers[senderTag] = System.currentTimeMillis()
                                } else {
                                    remoteTalkers.remove(senderTag)
                                }
                                broadcastState()
                            }
                            3 -> if (len > HEADER_SIZE) {
                                runCatching {
                                    val payload = String(data, HEADER_SIZE, len - HEADER_SIZE, Charsets.UTF_8)
                                    val split = payload.indexOf('|')
                                    if (split > 0) {
                                        val id = payload.substring(0, split)
                                        val name = payload.substring(split + 1).trim().take(24)
                                        if (id != memberId && name.isNotBlank()) {
                                            members[id] = name to System.currentTimeMillis()
                                            broadcastState()
                                        }
                                    }
                                }
                            }
                        }
                    }
                } catch (_: SocketTimeoutException) {
                    // Periodic wake-up checks shutdown and expires silent remote talkers promptly.
                    if (pruneExpiredRemoteTalkers()) {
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
            val audioTrack = AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(format)
                // Keep the device buffer close to its minimum to avoid adding latency.
                .setBufferSizeInBytes(minBufSize.coerceAtLeast(2048))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()

            if (audioTrack.state != AudioTrack.STATE_INITIALIZED) {
                audioTrack.release()
                return@thread
            }

            var lastFrameSize = 640
            try {
                audioTrack.play()
                var started = false
                var firstFrameDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(80)
                while (isRunning) {
                    // Start with two short frames when possible (about 40 ms jitter cushion).
                    if (!started) {
                        if (queue.size >= 2 || System.nanoTime() >= firstFrameDeadline) {
                            started = true
                        } else {
                            Thread.sleep(2)
                            continue
                        }
                    }

                    val pcm = queue.poll(25, TimeUnit.MILLISECONDS)
                    val frame = if (pcm != null) {
                        lastFrameSize = pcm.size.coerceIn(2, 2048)
                        pcm
                    } else {
                        // Re-prime briefly after an actual underrun, not after every last queued frame.
                        started = false
                        firstFrameDeadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(40)
                        // Keep the playback clock moving through brief Wi-Fi packet gaps.
                        ByteArray(lastFrameSize)
                    }
                    var offset = 0
                    while (isRunning && offset < frame.size) {
                        val written = audioTrack.write(
                            frame,
                            offset,
                            frame.size - offset,
                            AudioTrack.WRITE_BLOCKING
                        )
                        if (written <= 0) break
                        offset += written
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
                maxOf(minBufSize * 2, 2560)
            )
            if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                audioRecord.release()
                return@thread
            }

            val frame = ByteArray(640) // exactly 20 ms of 16 kHz, 16-bit mono PCM
            var echoCanceler: AcousticEchoCanceler? = null
            var noiseSuppressor: NoiseSuppressor? = null
            var automaticGain: AutomaticGainControl? = null
            var isRecordingActive = false

            try {
                // Enable device-supported voice processing when available.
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
                if (AutomaticGainControl.isAvailable()) {
                    automaticGain = runCatching {
                        AutomaticGainControl.create(audioRecord.audioSessionId)?.apply { enabled = true }
                    }.getOrNull()
                }

                while (isRunning) {
                    if (!isTalking) {
                        if (isRecordingActive) {
                            runCatching { audioRecord.stop() }
                            isRecordingActive = false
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
                    }

                    var filled = 0
                    while (isRunning && isTalking && filled < frame.size) {
                        val read = audioRecord.read(
                            frame,
                            filled,
                            frame.size - filled,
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
                        }
                        continue
                    }
                    if (filled != frame.size) continue

                    try {
                        val framed = ByteArray(HEADER_SIZE + frame.size)
                        writeHeader(framed, type = 1, flag = 0)
                        System.arraycopy(frame, 0, framed, HEADER_SIZE, frame.size)
                        socket?.send(DatagramPacket(framed, framed.size, group, PORT))
                    } catch (_: Exception) { }
                }
            } catch (_: Exception) {
                // Service shutdown or an unavailable microphone.
            } finally {
                if (isRecordingActive || audioRecord.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    runCatching { audioRecord.stop() }
                }
                runCatching { echoCanceler?.release() }
                runCatching { noiseSuppressor?.release() }
                runCatching { automaticGain?.release() }
                runCatching { audioRecord.release() }
            }
        }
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

    private fun pruneExpiredRemoteTalkers(now: Long = System.currentTimeMillis()): Boolean {
        return remoteTalkers.entries.removeIf { now - it.value > REMOTE_TALK_TIMEOUT_MS }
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
            val targetGroup = groupAddress ?: InetAddress.getByName(MULTICAST_IP).also { groupAddress = it }
            val payload = ByteArray(HEADER_SIZE)
            writeHeader(payload, type = 2, flag = if (talking) 1 else 0)
            activeSocket.send(DatagramPacket(payload, payload.size, targetGroup, PORT))
        } catch (_: Exception) { }
    }

    private fun broadcastState() {
        val now = System.currentTimeMillis()
        members.entries.removeIf { now - it.value.second > MEMBER_TIMEOUT_MS }
        pruneExpiredRemoteTalkers(now)

        val localUsername = getSharedPreferences("user_settings", Context.MODE_PRIVATE)
            .getString("username", "عضو جديد")
            ?.trim()
            ?.take(24)
            ?.takeIf { it.isNotBlank() }
            ?: "عضو جديد"

        val names = (listOf(localUsername) + members.values.map { it.first }).toTypedArray()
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

        members.clear()
        remoteTalkers.clear()
        playbackQueue?.clear()
        playbackQueue = null

        if (::multicastLock.isInitialized && multicastLock.isHeld) {
            runCatching { multicastLock.release() }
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

package com.abusefein.media.comms

import android.Manifest
import android.app.AlertDialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat

class MainActivity : AppCompatActivity() {

    private lateinit var btnMic: Button
    private lateinit var btnMuteSpeaker: Button
    private lateinit var tvHint: TextView
    private lateinit var tvStatus: TextView
    private lateinit var audioManager: AudioManager
    private lateinit var btnAudioOutput: Button
    private var memberNames: Array<String> = emptyArray()

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val isTalking = intent?.getBooleanExtra("IS_TALKING", false) ?: false
            val isMuted = intent?.getBooleanExtra("IS_MUTED", false) ?: false
            val networkError = intent?.getBooleanExtra("NETWORK_ERROR", false) ?: false
            val remoteTalking = intent?.getBooleanExtra("REMOTE_TALKING", false) ?: false
            intent?.getStringArrayExtra("MEMBER_NAMES")?.let { memberNames = it }

            updateUI(isTalking, isMuted)
            when {
                networkError -> {
                    tvStatus.text = "⚪ غير متصل — الواجهة تعمل، اتصل بشبكة Wi‑Fi"
                    tvStatus.setTextColor(Color.LTGRAY)
                }
                isTalking -> {
                    tvStatus.text = "🔴 المايك مفتوح — الفريق يسمعك الآن"
                    tvStatus.setTextColor(Color.parseColor("#FCA5A5"))
                }
                remoteTalking -> {
                    tvStatus.text = "🟢 أحد أعضاء الفريق يتحدث الآن"
                    tvStatus.setTextColor(Color.parseColor("#4ADE80"))
                }
                else -> {
                    tvStatus.text = "🟢 خدمة الصوت جاهزة — في انتظار الفريق"
                    tvStatus.setTextColor(Color.parseColor("#4ADE80"))
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        btnMic = findViewById(R.id.btnMic)
        btnMuteSpeaker = findViewById(R.id.btnMuteSpeaker)
        tvHint = findViewById(R.id.tvHint)
        tvStatus = findViewById(R.id.tvStatus)
        audioManager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        volumeControlStream = AudioManager.STREAM_VOICE_CALL
        btnAudioOutput = findViewById(R.id.btnAudioOutput)

        findViewById<Button>(R.id.btnVolume).setOnClickListener { showVolumeControl() }
        btnAudioOutput.setOnClickListener { showAudioOutputChoices() }
        findViewById<Button>(R.id.btnMembers).setOnClickListener {
            if (hasAudioPermission()) {
                sendActionToService("REQUEST_MEMBERS")
                window.decorView.postDelayed({ if (!isFinishing) showMembersDialog() }, 400)
            } else {
                requestPermissionsAndStart()
            }
        }
        findViewById<TextView>(R.id.btnSettings).setOnClickListener {
            showUserSettings()
        }

        updateUI(isTalking = false, isMuted = false)
        requestPermissionsAndStart()

        btnMic.setOnClickListener {
            sendActionToService("TOGGLE_MIC")
        }

        btnMuteSpeaker.setOnClickListener {
            sendActionToService("TOGGLE_SPEAKER")
        }

        findViewById<Button>(R.id.btnExit).setOnClickListener {
            stopService(Intent(this, VoiceService::class.java))
            finish()
        }
    }

    private fun hasAudioPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO
        ) == PackageManager.PERMISSION_GRANTED
    }

    private fun showUserSettings() {
        val prefs = getSharedPreferences("user_settings", Context.MODE_PRIVATE)
        val editName = EditText(this).apply {
            hint = "اكتب اسمك الذي سيظهر للأعضاء"
            setSingleLine(true)
            setText(prefs.getString("username", ""))
            setPadding(36, 24, 36, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("الإعدادات والحساب")
            .setMessage("اسم المستخدم الذي سيظهر لباقي أعضاء الفريق")
            .setView(editName)
            .setPositiveButton("حفظ") { _, _ ->
                val name = editName.text.toString().trim().take(24)
                if (name.isNotBlank()) {
                    prefs.edit().putString("username", name).apply()
                    sendServiceActionWithName(name)
                    Toast.makeText(this, "تم حفظ اسم المستخدم", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "اكتب اسم مستخدم صحيح", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun showMembersDialog() {
        val names = memberNames
        val message = if (names.isEmpty()) {
            "لا يوجد أعضاء ظاهرون حاليًا. تأكد أن الأجهزة على نفس شبكة Wi‑Fi وأن التطبيق مفتوح."
        } else {
            "الأعضاء المتصلون حاليًا (${names.size}):\n\n" + names.joinToString("\n") { "• $it" }
        }
        AlertDialog.Builder(this)
            .setTitle("أعضاء الفريق")
            .setMessage(message)
            .setPositiveButton("تحديث") { _, _ ->
                sendActionToService("REQUEST_MEMBERS")
                Toast.makeText(
                    this,
                    "تم طلب تحديث القائمة؛ افتح الأعضاء مرة أخرى بعد لحظات",
                    Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton("إغلاق", null)
            .show()
    }

    private fun sendServiceActionWithName(name: String) {
        if (!hasAudioPermission()) return
        val intent = Intent(this, VoiceService::class.java).apply {
            action = "SET_USERNAME"
            putExtra("USERNAME", name)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun showVolumeControl() {
        val maxVolume = audioManager.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
        val currentVolume = audioManager.getStreamVolume(AudioManager.STREAM_VOICE_CALL)
        val seekBar = SeekBar(this).apply {
            max = maxVolume
            progress = currentVolume
            contentDescription = "مستوى صوت الاستقبال"
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 12, 28, 4)
            addView(
                seekBar,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            )
        }
        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    audioManager.setStreamVolume(AudioManager.STREAM_VOICE_CALL, progress, 0)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        AlertDialog.Builder(this)
            .setTitle("مستوى صوت الاستقبال")
            .setView(container)
            .setPositiveButton("تم", null)
            .show()
    }

    private fun showAudioOutputChoices() {
        val choices = mutableListOf("مكبر الصوت الخارجي", "سماعة المكالمات")
        val bluetoothAvailable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.availableCommunicationDevices.any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            }
        } else {
            @Suppress("DEPRECATION")
            audioManager.isBluetoothScoAvailableOffCall
        }
        if (bluetoothAvailable) {
            choices.add("سماعة البلوتوث")
        }
        AlertDialog.Builder(this)
            .setTitle("اختيار مخرج الصوت")
            .setItems(choices.toTypedArray()) { _, which ->
                when (choices[which]) {
                    "مكبر الصوت الخارجي" -> setAudioRoute(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
                    "سماعة المكالمات" -> setAudioRoute(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)
                    else -> setBluetoothRoute()
                }
            }
            .setNegativeButton("إلغاء", null)
            .show()
    }

    private fun setAudioRoute(deviceType: Int) {
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val device = audioManager.availableCommunicationDevices.firstOrNull {
                it.type == deviceType
            }
            if (device != null && audioManager.setCommunicationDevice(device)) {
                showRouteToast(
                    if (deviceType == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                        "الصوت يخرج من مكبر الصوت"
                    } else {
                        "الصوت يخرج من سماعة المكالمات"
                    }
                )
            } else {
                showRouteToast("مخرج الصوت غير متاح على هذا الجهاز")
            }
        } else {
            @Suppress("DEPRECATION")
            run {
                audioManager.stopBluetoothSco()
                audioManager.isBluetoothScoOn = false
                audioManager.isSpeakerphoneOn = (deviceType == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
            }
            showRouteToast(
                if (deviceType == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                    "تم اختيار مكبر الصوت"
                } else {
                    "تم اختيار سماعة المكالمات"
                }
            )
        }
    }

    private fun setBluetoothRoute() {
        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
                != PackageManager.PERMISSION_GRANTED
            ) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(Manifest.permission.BLUETOOTH_CONNECT),
                    202
                )
                return
            }
            val device = audioManager.availableCommunicationDevices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                    it.type == AudioDeviceInfo.TYPE_BLE_HEADSET
            }
            if (device != null && audioManager.setCommunicationDevice(device)) {
                showRouteToast("الصوت يخرج من سماعة البلوتوث")
            } else {
                showRouteToast("وصل سماعة بلوتوث أولًا ثم حاول مرة أخرى")
            }
        } else {
            @Suppress("DEPRECATION")
            run {
                audioManager.isSpeakerphoneOn = false
                audioManager.startBluetoothSco()
                audioManager.isBluetoothScoOn = true
            }
            showRouteToast("تم طلب توصيل صوت البلوتوث")
        }
    }

    private fun showRouteToast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    private fun requestPermissionsAndStart() {
        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 101)
        } else {
            startVoiceService()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 101) {
            if (hasAudioPermission()) {
                startVoiceService()
            } else {
                tvStatus.text = "⚠️ يلزم منح إذن الميكروفون لتشغيل التواصل الصوتي"
                tvStatus.setTextColor(Color.parseColor("#FFD45A"))
                Toast.makeText(
                    this,
                    "يلزم منح إذن الميكروفون لتشغيل الخدمة",
                    Toast.LENGTH_LONG
                ).show()
            }
        } else if (requestCode == 202) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED
            ) {
                setBluetoothRoute()
            }
        }
    }

    private fun startVoiceService() {
        if (!hasAudioPermission()) return
        val intent = Intent(this, VoiceService::class.java)
        ContextCompat.startForegroundService(this, intent)
    }

    private fun sendActionToService(actionName: String, requestIfMissing: Boolean = true) {
        if (!hasAudioPermission()) {
            if (requestIfMissing) {
                requestPermissionsAndStart()
            }
            return
        }
        val intent = Intent(this, VoiceService::class.java).apply { action = actionName }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun updateUI(isTalking: Boolean, isMuted: Boolean) {
        btnMic.background = ContextCompat.getDrawable(this, R.drawable.mic_button)?.mutate()
        if (isTalking) {
            btnMic.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#DC2626"))
            btnMic.text = "🔴\nمباشر"
            btnMic.textSize = 32f
            btnMic.setTextColor(Color.WHITE)
            btnMic.contentDescription = "أنت تتحدث الآن — اضغط لإيقاف المايك"
            tvHint.text = "🔴 أنت تتحدث الآن — اضغط لإيقاف المايك"
            tvHint.setTextColor(Color.parseColor("#FCA5A5"))
        } else {
            btnMic.backgroundTintList = null
            btnMic.text = "🎙"
            btnMic.textSize = 62f
            btnMic.setTextColor(Color.parseColor("#FFD45A"))
            btnMic.contentDescription = "اضغط للتحدث"
            tvHint.text = "اضغط للتحدث\nكل الفريق يسمع بعضه"
            tvHint.setTextColor(Color.WHITE)
        }

        btnMuteSpeaker.text = if (isMuted) "🔇\nالصوت مكتوم" else "🔊\nكتم الصوت"
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter("VOICE_STATE_UPDATE")
        ContextCompat.registerReceiver(
            this,
            stateReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        if (hasAudioPermission()) {
            sendActionToService("REQUEST_STATE", requestIfMissing = false)
        }
    }

    override fun onPause() {
        super.onPause()
        try {
            unregisterReceiver(stateReceiver)
        } catch (_: IllegalArgumentException) {
        }
    }
}

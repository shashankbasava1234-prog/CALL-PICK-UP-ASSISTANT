package com.bikemode.callassistant

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var am: AudioManager
    private lateinit var bikeButton: Button
    private lateinit var statusText: TextView
    private lateinit var switchPhone: Switch
    private lateinit var switchWhatsApp: Switch
    private lateinit var phoneHint: TextView
    private lateinit var whatsappHint: TextView
    private lateinit var testButton: Button
    private lateinit var testResult: TextView
    private lateinit var switchVoiceEnd: Switch
    private lateinit var voiceEndHint: TextView
    private lateinit var endCallBox: View

    private val main = Handler(Looper.getMainLooper())
    private var updatingUi = false
    private var testVoice: VoiceEngine? = null
    private var testRunning = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        am = getSystemService(AudioManager::class.java)

        bikeButton = findViewById(R.id.bikeButton)
        statusText = findViewById(R.id.statusText)
        switchPhone = findViewById(R.id.switchPhone)
        switchWhatsApp = findViewById(R.id.switchWhatsApp)
        phoneHint = findViewById(R.id.phoneHint)
        whatsappHint = findViewById(R.id.whatsappHint)
        testButton = findViewById(R.id.testButton)
        testResult = findViewById(R.id.testResult)
        switchVoiceEnd = findViewById(R.id.switchVoiceEnd)
        voiceEndHint = findViewById(R.id.voiceEndHint)
        endCallBox = findViewById(R.id.endCallBox)

        findViewById<View>(R.id.endCallButton).setOnClickListener {
            BikeModeService.instance?.endCurrentCall()
        }

        switchVoiceEnd.setOnCheckedChangeListener { _, checked ->
            if (updatingUi) return@setOnCheckedChangeListener
            Prefs.setVoiceEndCall(this, checked)
            if (checked && !VoiceAccessService.isEnabled(this)) askForAccessibility()
            refreshUi()
        }

        bikeButton.setOnClickListener { toggleBikeMode() }

        switchPhone.setOnCheckedChangeListener { _, checked ->
            if (updatingUi) return@setOnCheckedChangeListener
            if (checked && !PhoneCalls.hasPermissions(this)) {
                requestPermissions(PhoneCalls.PERMISSIONS, REQ_PHONE)
            } else {
                Prefs.setPhoneEnabled(this, checked)
                BikeModeService.instance?.refreshSources()
            }
            refreshUi()
        }

        switchWhatsApp.setOnCheckedChangeListener { _, checked ->
            if (updatingUi) return@setOnCheckedChangeListener
            Prefs.setWhatsappEnabled(this, checked)
            if (checked && !AppCallListener.hasAccess(this)) askForNotificationAccess()
            BikeModeService.instance?.refreshSources()
            refreshUi()
        }

        bindOption(R.id.switchMuteRing, Prefs.muteRing(this)) { Prefs.setMuteRing(this, it) }
        bindOption(R.id.switchContactsOnly, Prefs.contactsOnly(this)) { Prefs.setContactsOnly(this, it) }
        bindOption(R.id.switchAutoOff, Prefs.autoOff(this)) { Prefs.setAutoOff(this, it) }

        testButton.setOnClickListener { runVoiceTest() }
    }

    private fun bindOption(id: Int, value: Boolean, save: (Boolean) -> Unit) {
        val s = findViewById<Switch>(id)
        s.isChecked = value
        s.setOnCheckedChangeListener { _, checked -> save(checked) }
    }

    override fun onResume() {
        super.onResume()
        // If WhatsApp was switched on but notification access was not given, switch it back off.
        if (Prefs.whatsappEnabled(this) && !AppCallListener.hasAccess(this)) {
            Prefs.setWhatsappEnabled(this, false)
        }
        if (Prefs.phoneEnabled(this) && !PhoneCalls.hasPermissions(this)) {
            Prefs.setPhoneEnabled(this, false)
        }
        if (Prefs.voiceEndCall(this) && !VoiceAccessService.isEnabled(this)) {
            Prefs.setVoiceEndCall(this, false)
        }
        BikeModeService.instance?.refreshSources()
        BikeModeService.uiListener = { main.post { refreshUi() } }
        am.registerAudioDeviceCallback(deviceCallback, main)
        refreshUi()
    }

    override fun onPause() {
        super.onPause()
        am.unregisterAudioDeviceCallback(deviceCallback)
        BikeModeService.uiListener = null
    }

    override fun onDestroy() {
        super.onDestroy()
        val v = testVoice
        testVoice = null
        if (v != null) Thread { v.shutdown() }.start()
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) { main.postDelayed({ refreshUi() }, 300) }
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) { main.postDelayed({ refreshUi() }, 6000) }
    }

    private fun refreshUi() {
        updatingUi = true
        switchPhone.isChecked = Prefs.phoneEnabled(this)
        switchWhatsApp.isChecked = Prefs.whatsappEnabled(this)
        switchVoiceEnd.isChecked = Prefs.voiceEndCall(this)
        updatingUi = false

        endCallBox.visibility = if (BikeModeService.instance?.hasOngoingCall == true) View.VISIBLE else View.GONE
        voiceEndHint.text = if (VoiceAccessService.isEnabled(this)) "Accessibility on ✓. Works while bike mode is on."
        else "Needs: accessibility (Android's rule for using the mic during a call)"

        val on = BikeModeService.isRunning
        bikeButton.text = if (on) "BIKE MODE\nON" else "BIKE MODE\nOFF"
        bikeButton.setBackgroundResource(if (on) R.drawable.bike_button_on else R.drawable.bike_button_off)

        val earphones = AudioRoutes.bluetoothName(am)
            ?: if (AudioRoutes.isBluetoothAudioConnected(am)) "Bluetooth audio" else null
        statusText.text = buildString {
            append(if (earphones != null) "🎧 Connected: $earphones" else "🎧 No Bluetooth earphones connected")
            if (on) append(if (earphones != null) "\nListening for calls" else "\nWaiting for earphones")
        }

        phoneHint.text = if (PhoneCalls.hasPermissions(this)) "Permissions given ✓"
        else "Needs: phone, call log, contacts, answer calls"
        whatsappHint.text = if (AppCallListener.hasAccess(this)) "Notification access given ✓"
        else "Needs: notification access (to read the call and press Answer)"
    }

    // ---------------------------------------------------------------- bike mode

    private fun toggleBikeMode() {
        if (BikeModeService.isRunning) {
            BikeModeService.stop(this)
            main.postDelayed({ refreshUi() }, 200)
            return
        }
        val missing = basePermissions().filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) {
            requestPermissions(missing.toTypedArray(), REQ_BIKE)
            return
        }
        if (!Prefs.phoneEnabled(this) && !Prefs.whatsappEnabled(this)) {
            toast("Switch on Phone calls or WhatsApp calls first")
            return
        }
        if (!AudioRoutes.isBluetoothAudioConnected(am)) {
            toast("Bike mode is on. It will start announcing once your earphones connect.")
        }
        BikeModeService.start(this)
        main.postDelayed({ refreshUi() }, 300)
    }

    private fun basePermissions(): List<String> = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            REQ_BIKE -> {
                if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    toggleBikeMode()
                } else {
                    showSettingsHint("Bike mode needs the microphone to hear \"receive\" or \"reject\".")
                }
            }
            REQ_PHONE -> {
                val ok = PhoneCalls.hasPermissions(this)
                Prefs.setPhoneEnabled(this, ok)
                if (!ok) showSettingsHint("Phone calls need all four permissions: phone, call logs, contacts, and answering calls.")
                BikeModeService.instance?.refreshSources()
            }
            REQ_TEST -> if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) runVoiceTest()
        }
        refreshUi()
    }

    private fun askForNotificationAccess() {
        val restrictedNote = if (Build.VERSION.SDK_INT >= 33) {
            "\n\nIf Android says this is a \"restricted setting\": open App info for Bike Call Assistant, " +
                "tap the ⋮ menu (top right), choose \"Allow restricted settings\", then try again."
        } else ""
        AlertDialog.Builder(this)
            .setTitle("Allow notification access")
            .setMessage(
                "To announce WhatsApp calls, this app reads WhatsApp's incoming call notification " +
                    "(the caller's name) and presses its Answer or Decline button for you.\n\n" +
                    "On the next screen, turn on Bike Call Assistant." + restrictedNote
            )
            .setPositiveButton("Open settings") { _, _ ->
                try {
                    startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
                } catch (e: ActivityNotFoundException) {
                    openAppInfo()
                }
            }
            .setNeutralButton("App info") { _, _ -> openAppInfo() }
            .setNegativeButton("Cancel") { _, _ ->
                Prefs.setWhatsappEnabled(this, false)
                refreshUi()
            }
            .setCancelable(false)
            .show()
    }

    private fun askForAccessibility() {
        val restrictedNote = if (Build.VERSION.SDK_INT >= 33) {
            "\n\nIf it is greyed out or says \"restricted setting\": open App info, tap the ⋮ menu, " +
                "choose \"Allow restricted settings\", then try again."
        } else ""
        AlertDialog.Builder(this)
            .setTitle("Allow microphone during calls")
            .setMessage(
                "Android only lets an app hear you during a call if it has an accessibility service " +
                    "switched on. This one does nothing else: it doesn't read your screen or tap anything.\n\n" +
                    "On the next screen, open Installed apps (or Downloaded apps), choose " +
                    "\"Bike Call Assistant: end call by voice\" and switch it on." + restrictedNote
            )
            .setPositiveButton("Open settings") { _, _ ->
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            .setNeutralButton("App info") { _, _ -> openAppInfo() }
            .setNegativeButton("Cancel") { _, _ ->
                Prefs.setVoiceEndCall(this, false)
                refreshUi()
            }
            .setCancelable(false)
            .show()
    }

    private fun showSettingsHint(message: String) {
        AlertDialog.Builder(this)
            .setMessage("$message\n\nYou can allow them in App info > Permissions.")
            .setPositiveButton("App info") { _, _ -> openAppInfo() }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun openAppInfo() {
        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
    }

    // ---------------------------------------------------------------- voice test

    private fun runVoiceTest() {
        if (testRunning) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_TEST)
            return
        }
        testRunning = true
        testButton.isEnabled = false
        testResult.text = "Preparing voice engine…"
        val voice = testVoice ?: VoiceEngine(this).also { testVoice = it }
        Thread {
            if (voice.loadModel() == null) {
                main.post { finishTest("Speech model is missing from this build.") }
                return@Thread
            }
            main.post { testResult.text = "Listen in your earphones. After the beep, say \"receive\" or \"reject\"." }
            voice.speak("Test. After the beep, say receive, or reject.")
            val headsetMic = AudioRoutes.startHeadsetMic(am)
            main.post { testResult.text = if (headsetMic) "Listening (earphone mic)…" else "Listening (phone mic)…" }
            val heard = StringBuilder()
            val cmd = try {
                voice.listen(
                    VoiceEngine.ANSWER_OR_REJECT, 8000,
                    onListening = { voice.beep(headsetMic) },
                    onHeard = { heard.append(it).append(' ') },
                )
            } finally {
                AudioRoutes.stopHeadsetMic(am)
            }
            val result = when (cmd) {
                Command.ANSWER -> "Heard \"${heard.trim()}\" → would ANSWER ✓"
                Command.REJECT -> "Heard \"${heard.trim()}\" → would REJECT ✓"
                else -> if (heard.isBlank()) "Didn't hear a command. Try again a bit louder."
                else "Heard \"${heard.trim()}\" but no command."
            }
            voice.speak(
                when (cmd) {
                    Command.ANSWER -> "I heard receive."
                    Command.REJECT -> "I heard reject."
                    else -> "I didn't catch that."
                }
            )
            main.post { finishTest(result) }
        }.start()
    }

    private fun finishTest(message: String) {
        testRunning = false
        testButton.isEnabled = true
        testResult.text = message
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    companion object {
        private const val REQ_BIKE = 1
        private const val REQ_PHONE = 2
        private const val REQ_TEST = 3
    }
}

package com.bikemode.callassistant

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.telephony.TelephonyManager
import android.util.Log
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The "bike mode" foreground service. While running it watches for incoming phone and WhatsApp
 * calls, announces the caller through the Bluetooth earphones and waits for "receive" / "reject".
 */
class BikeModeService : Service() {

    /** One incoming call that we are announcing. */
    class IncomingCall(
        val key: String,
        val announcement: String,
        val answer: () -> Boolean,
        val reject: () -> Boolean,
    ) {
        val cancelled = AtomicBoolean(false)
    }

    /** A call that is in progress (answered). [end] hangs it up. */
    class OngoingCall(val key: String, @Volatile var end: () -> Boolean) {
        val ended = AtomicBoolean(false)
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var executor: ExecutorService
    private lateinit var inCallExecutor: ExecutorService
    private lateinit var voice: VoiceEngine
    private lateinit var am: AudioManager

    private var activeCall: IncomingCall? = null      // main thread only
    private var ongoingCall: OngoingCall? = null      // main thread only
    private var btConnected = false
    private var phoneRingHandled = false
    private var phoneReceiverRegistered = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannels()
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIF_ID, buildNotification())
            }
        } catch (e: Exception) {
            Log.e(TAG, "Could not start bike mode", e)
            stopSelf()
            return
        }
        instance = this
        am = getSystemService(AudioManager::class.java)
        executor = Executors.newSingleThreadExecutor()
        inCallExecutor = Executors.newSingleThreadExecutor()
        voice = VoiceEngine(this)
        // Unpack the model and build the recognisers now so the first call is fast.
        executor.execute { voice.prepare(VoiceEngine.ANSWER_OR_REJECT, VoiceEngine.END_CALL) }
        btConnected = AudioRoutes.isBluetoothAudioConnected(am)
        am.registerAudioDeviceCallback(deviceCallback, main)
        refreshSources()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_END_CALL) {
            endCurrentCall()
            return START_NOT_STICKY
        }
        updateNotification()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
            am.unregisterAudioDeviceCallback(deviceCallback)
            if (phoneReceiverRegistered) unregisterReceiver(phoneReceiver)
            activeCall?.cancelled?.set(true)
            ongoingCall?.ended?.set(true)
            main.removeCallbacksAndMessages(null)
            inCallExecutor.shutdown()
            executor.execute {
                inCallExecutor.awaitTermination(3, java.util.concurrent.TimeUnit.SECONDS)
                voice.shutdown()
            }
            executor.shutdown()
            notifyUi()
        }
        super.onDestroy()
    }

    /** Called when settings change so the right call sources are being watched. */
    fun refreshSources() {
        val wantPhone = Prefs.phoneEnabled(this) && PhoneCalls.hasPermissions(this)
        if (wantPhone && !phoneReceiverRegistered) {
            val filter = IntentFilter(TelephonyManager.ACTION_PHONE_STATE_CHANGED)
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(phoneReceiver, filter, Context.RECEIVER_EXPORTED)
            else registerReceiver(phoneReceiver, filter)
            phoneReceiverRegistered = true
        } else if (!wantPhone && phoneReceiverRegistered) {
            unregisterReceiver(phoneReceiver)
            phoneReceiverRegistered = false
        }
        updateNotification()
    }

    // ---------------------------------------------------------------- calls

    /** Entry point for any incoming call (phone or WhatsApp). Main thread. */
    fun onIncomingCall(call: IncomingCall) {
        main.post {
            if (activeCall != null) return@post          // already announcing a call
            if (!btConnected) return@post                // only help while earphones are on
            activeCall = call
            executor.execute { runPrompt(call) }
        }
    }

    /** The call is over (hung up, missed, rejected). */
    fun onCallGone(key: String) {
        main.post {
            activeCall?.takeIf { it.key == key }?.let { it.cancelled.set(true); activeCall = null }
            ongoingCall?.takeIf { it.key == key }?.let { it.ended.set(true); ongoingCall = null }
            updateNotification()
            notifyUi()
        }
    }

    /** The call was answered (by voice or on the phone) and is now in progress. */
    fun onCallOngoing(key: String, end: () -> Boolean) {
        main.post {
            // Stop announcing: the call is already answered.
            activeCall?.takeIf { it.key == key }?.let { it.cancelled.set(true); activeCall = null }
            val existing = ongoingCall
            if (existing != null && existing.key == key) {
                existing.end = end
                return@post
            }
            val call = OngoingCall(key, end)
            ongoingCall = call
            updateNotification()
            notifyUi()
            if (btConnected && Prefs.voiceEndCall(this) && VoiceAccessService.isEnabled(this)) {
                inCallExecutor.execute { listenForEndCall(call) }
            }
        }
    }

    val hasOngoingCall: Boolean get() = ongoingCall != null

    /** Hangs up the call in progress (notification button, app button, or voice). */
    fun endCurrentCall() {
        main.post {
            val call = ongoingCall ?: return@post
            executor.execute { call.end() }
        }
    }

    private fun listenForEndCall(call: OngoingCall) {
        Thread.sleep(1500) // let the call audio settle
        while (!call.ended.get() && instance === this) {
            val started = System.currentTimeMillis()
            val command = voice.listen(
                VoiceEngine.END_CALL, 20_000, usePartials = false, isCancelled = { call.ended.get() },
            )
            if (command == Command.END_CALL && !call.ended.get()) {
                call.end()
                return
            }
            // If the microphone could not be opened, don't spin.
            if (System.currentTimeMillis() - started < 1000) Thread.sleep(3000)
        }
    }

    private fun runPrompt(call: IncomingCall) {
        val wl = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BikeCallAssistant:prompt")
        wl.acquire(60_000)
        var ringMuted = false
        val cancelled = { call.cancelled.get() }
        try {
            if (Prefs.muteRing(this)) ringMuted = muteRinger()
            for (attempt in 0 until 2) {
                if (cancelled()) return
                val text = if (attempt == 0) {
                    "${call.announcement}. ${call.announcement}. After the beep, say receive, or reject."
                } else {
                    "Sorry. After the beep, say receive, or reject."
                }
                voice.speak(text, cancelled)
                if (cancelled()) return
                val headsetMic = AudioRoutes.startHeadsetMic(am)
                val command = try {
                    voice.listen(
                        VoiceEngine.ANSWER_OR_REJECT, LISTEN_MS,
                        isCancelled = cancelled,
                        onListening = { voice.beep(headsetMic) },
                    )
                } finally {
                    AudioRoutes.stopHeadsetMic(am)
                }
                if (cancelled()) return
                when (command) {
                    Command.ANSWER -> {
                        if (ringMuted) { unmuteRinger(); ringMuted = false }
                        if (!call.answer()) voice.speak("Sorry, I could not answer this call.")
                        return
                    }
                    Command.REJECT -> {
                        call.reject()
                        voice.speak("Call rejected.")
                        return
                    }
                    else -> Unit
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Prompt failed", e)
        } finally {
            if (ringMuted) unmuteRinger()
            if (wl.isHeld) wl.release()
            main.post { if (activeCall === call) activeCall = null }
        }
    }

    private fun muteRinger(): Boolean = try {
        if (am.ringerMode == AudioManager.RINGER_MODE_NORMAL && !am.isStreamMute(AudioManager.STREAM_RING)) {
            am.adjustStreamVolume(AudioManager.STREAM_RING, AudioManager.ADJUST_MUTE, 0)
            true
        } else false
    } catch (e: SecurityException) {
        false // Do Not Disturb is on; leave the ringer alone
    }

    private fun unmuteRinger() {
        try { am.adjustStreamVolume(AudioManager.STREAM_RING, AudioManager.ADJUST_UNMUTE, 0) } catch (_: Exception) {}
    }

    // ---------------------------------------------------------------- normal phone calls

    private val phoneFallback = Runnable { handlePhoneRinging(null) }

    private val phoneReceiver = object : BroadcastReceiver() {
        @Suppress("DEPRECATION")
        override fun onReceive(context: Context, intent: Intent) {
            val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE)
            val number = intent.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
            when (state) {
                TelephonyManager.EXTRA_STATE_RINGING -> {
                    // Android sends this twice: once without the number and once with it.
                    if (number != null) {
                        main.removeCallbacks(phoneFallback)
                        handlePhoneRinging(number)
                    } else if (!phoneRingHandled) {
                        main.removeCallbacks(phoneFallback)
                        main.postDelayed(phoneFallback, 1500)
                    }
                }
                TelephonyManager.EXTRA_STATE_OFFHOOK -> {
                    main.removeCallbacks(phoneFallback)
                    phoneRingHandled = false
                    onCallOngoing(PHONE_KEY) { PhoneCalls.reject(this@BikeModeService) }
                }
                else -> {
                    main.removeCallbacks(phoneFallback)
                    phoneRingHandled = false
                    onCallGone(PHONE_KEY)
                }
            }
        }
    }

    private fun handlePhoneRinging(number: String?) {
        if (phoneRingHandled) return
        phoneRingHandled = true
        val name = number?.let { PhoneCalls.contactName(this, it) }
        if (name == null && Prefs.contactsOnly(this)) return
        val announcement = when {
            name != null -> "Call from $name"
            !number.isNullOrBlank() -> "Call from ${PhoneCalls.spokenDigits(number)}"
            else -> "Incoming call"
        }
        onIncomingCall(
            IncomingCall(
                key = PHONE_KEY,
                announcement = announcement,
                answer = { PhoneCalls.answer(this) },
                reject = { PhoneCalls.reject(this) },
            )
        )
    }

    // ---------------------------------------------------------------- earphones

    private val autoOffCheck = Runnable {
        if (!AudioRoutes.isBluetoothAudioConnected(am) && activeCall == null && ongoingCall == null && isPhoneIdle() &&
            Prefs.autoOff(this)
        ) {
            notifyAutoOff()
            stopSelf()
        }
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = onDevicesChanged()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = onDevicesChanged()
    }

    private fun onDevicesChanged() {
        val now = AudioRoutes.isBluetoothAudioConnected(am)
        val wasConnected = btConnected
        btConnected = now
        if (wasConnected && !now) {
            // Wait a few seconds in case the earphones are only switching profiles.
            main.removeCallbacks(autoOffCheck)
            main.postDelayed(autoOffCheck, 5000)
        } else if (now) {
            main.removeCallbacks(autoOffCheck)
        }
        updateNotification()
    }

    @Suppress("DEPRECATION")
    private fun isPhoneIdle(): Boolean = try {
        getSystemService(TelephonyManager::class.java).callState == TelephonyManager.CALL_STATE_IDLE
    } catch (e: SecurityException) {
        am.mode == AudioManager.MODE_NORMAL
    }

    // ---------------------------------------------------------------- notifications

    private fun createChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Bike mode", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ALERT, "Bike mode alerts", NotificationManager.IMPORTANCE_DEFAULT)
        )
    }

    private fun buildNotification(): Notification {
        val sources = buildList {
            if (Prefs.phoneEnabled(this@BikeModeService)) add("Phone")
            if (Prefs.whatsappEnabled(this@BikeModeService)) add("WhatsApp")
        }.joinToString(", ").ifEmpty { "no call types selected" }
        val ear = if (::am.isInitialized && btConnected) "earphones connected" else "waiting for earphones"
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, BikeModeService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE
        )
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(if (ongoingCall != null) "On a call · say \"end call\" to hang up" else "Bike mode is on")
            .setContentText("$sources · $ear")
            .setContentIntent(open)
            .setOngoing(true)
        if (ongoingCall != null) {
            val endCall = PendingIntent.getService(
                this, 2, Intent(this, BikeModeService::class.java).setAction(ACTION_END_CALL), PendingIntent.FLAG_IMMUTABLE
            )
            builder.addAction(Notification.Action.Builder(null, "End call", endCall).build())
        }
        builder.addAction(Notification.Action.Builder(null, "Turn off bike mode", stop).build())
        return builder.build()
    }

    private fun updateNotification() {
        if (instance !== this) return
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification())
    }

    private fun notifyAutoOff() {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, CHANNEL_ALERT)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Bike mode turned off")
            .setContentText("Your earphones disconnected.")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        getSystemService(NotificationManager::class.java).notify(NOTIF_AUTO_OFF_ID, n)
    }

    companion object {
        private const val TAG = "BikeModeService"
        private const val CHANNEL_ID = "bike_mode"
        private const val CHANNEL_ALERT = "bike_mode_alerts"
        private const val NOTIF_ID = 1
        private const val NOTIF_AUTO_OFF_ID = 2
        private const val ACTION_STOP = "com.bikemode.callassistant.STOP"
        private const val ACTION_END_CALL = "com.bikemode.callassistant.END_CALL"
        private const val PHONE_KEY = "phone"
        private const val LISTEN_MS = 8000L

        @Volatile
        var instance: BikeModeService? = null
            private set

        val isRunning get() = instance != null

        /** The open screen sets this to refresh itself when a call starts or ends. */
        @Volatile
        var uiListener: (() -> Unit)? = null

        private fun notifyUi() { uiListener?.invoke() }

        fun start(c: Context) = c.startForegroundService(Intent(c, BikeModeService::class.java))
        fun stop(c: Context) = c.stopService(Intent(c, BikeModeService::class.java))
    }
}

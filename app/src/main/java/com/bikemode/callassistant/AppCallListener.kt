package com.bikemode.callassistant

import android.app.ActivityOptions
import android.app.Notification
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.app.NotificationManager
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log

/**
 * Watches WhatsApp's incoming-call notification. WhatsApp has no public calling API, so we read
 * the caller's name from the notification and press its Answer / Decline buttons for the rider.
 */
class AppCallListener : NotificationListenerService() {

    override fun onNotificationPosted(sbn: StatusBarNotification) {
        if (sbn.packageName !in WHATSAPP_PACKAGES) return
        val service = BikeModeService.instance ?: return
        if (!Prefs.whatsappEnabled(this)) return
        val n = sbn.notification

        val buttons = findCallButtons(n)
        if (buttons == null) {
            // An answered WhatsApp call shows a "Hang up" button instead of "Answer".
            val hangUp = findAction(n, HANG_UP_WORDS)
            if (hangUp != null) {
                callKeys += sbn.key
                val context = applicationContext
                service.onCallOngoing(KEY) { fire(context, hangUp) }
            }
            return
        }
        callKeys += sbn.key

        val extras = n.extras
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim().orEmpty()
        val caller = when {
            title.isNotEmpty() && !title.equals("WhatsApp", ignoreCase = true) -> title
            text.isNotEmpty() -> text
            else -> "unknown caller"
        }
        val kind = if (text.contains("video", ignoreCase = true)) "WhatsApp video call" else "WhatsApp call"
        val context = applicationContext

        service.onIncomingCall(
            BikeModeService.IncomingCall(
                key = KEY,
                announcement = "$kind from $caller",
                answer = { fire(context, buttons.first) },
                reject = { buttons.second?.let { fire(context, it) } ?: false },
            )
        )
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) {
        if (sbn.packageName !in WHATSAPP_PACKAGES) return
        if (!callKeys.remove(sbn.key)) return
        // Another call notification (e.g. ringing -> ongoing) may still be showing.
        if (callKeys.isEmpty()) BikeModeService.instance?.onCallGone(KEY)
    }

    private fun findAction(n: Notification, words: List<String>): PendingIntent? =
        n.actions?.firstOrNull { a ->
            val t = a.title?.toString()?.lowercase() ?: ""
            words.any { t.contains(it) }
        }?.actionIntent

    /** Returns (answer, decline) if this looks like a ringing call notification, else null. */
    private fun findCallButtons(n: Notification): Pair<PendingIntent, PendingIntent?>? {
        val actions = n.actions ?: return null
        if (actions.isEmpty()) return null
        fun find(words: List<String>) = actions.firstOrNull { a ->
            val t = a.title?.toString()?.lowercase() ?: ""
            words.any { t.contains(it) }
        }
        val answer = find(ANSWER_WORDS)
        val decline = find(DECLINE_WORDS)
        if (answer != null) return answer.actionIntent to decline?.actionIntent

        // Phone language may not be English: WhatsApp's ringing call has exactly two buttons,
        // Decline first and Answer second.
        if (n.category == Notification.CATEGORY_CALL && actions.size == 2 && isRinging(n)) {
            return actions[1].actionIntent to actions[0].actionIntent
        }
        return null
    }

    private fun isRinging(n: Notification): Boolean {
        // An ongoing (already answered) call notification uses a chronometer; a ringing one does not.
        return !n.extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER, false) &&
            (n.fullScreenIntent != null || n.flags and Notification.FLAG_INSISTENT != 0 ||
                n.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.contains("incoming", true) == true)
    }

    companion object {
        private const val TAG = "AppCallListener"
        private const val KEY = "whatsapp"
        private val HANG_UP_WORDS = listOf("hang up", "end call", "end", "leave")
        private val callKeys = java.util.Collections.synchronizedSet(HashSet<String>())
        val WHATSAPP_PACKAGES = setOf("com.whatsapp", "com.whatsapp.w4b")
        private val ANSWER_WORDS = listOf("answer", "accept", "pick up", "receive")
        private val DECLINE_WORDS = listOf("decline", "reject", "dismiss", "ignore")

        fun hasAccess(c: Context): Boolean =
            c.getSystemService(NotificationManager::class.java)
                .isNotificationListenerAccessGranted(ComponentName(c, AppCallListener::class.java))

        fun fire(c: Context, pi: PendingIntent): Boolean = try {
            if (Build.VERSION.SDK_INT >= 34) {
                val opts = ActivityOptions.makeBasic()
                    .setPendingIntentBackgroundActivityStartMode(ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                    .toBundle()
                pi.send(c, 0, null, null, null, null, opts)
            } else {
                pi.send()
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "Could not press WhatsApp button", e)
            false
        }
    }
}

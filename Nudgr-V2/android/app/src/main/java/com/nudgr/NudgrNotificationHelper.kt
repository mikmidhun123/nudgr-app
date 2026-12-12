package com.nudgr

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.google.firebase.auth.FirebaseAuth

object NudgrNotificationHelper {
    private const val TAG = "NudgrNotifHelper"
    const val CHANNEL_ID = "nudgr_calls_v5"
    const val SENDER_CHANNEL_ID = "nudgr_sent"
    internal val LEGACY_CALL_CHANNELS = listOf("nudgr_calls", "nudgr_calls_v2", "nudgr_calls_v3", "nudgr_calls_v4")
    const val NOTIFICATION_ID = 0
    const val SENDER_NOTIFICATION_ID = 1
    @Volatile private var activityResumed = false
    private val recentPosts = mutableMapOf<String, Long>()

    fun setActivityResumed(resumed: Boolean) {
        activityResumed = resumed
    }

    fun isNotificationActive(context: Context, nudgeId: String): Boolean {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
        return manager.activeNotifications.any {
            it.tag == "nudgr_$nudgeId" && it.id == NOTIFICATION_ID &&
                it.notification.extras.getBoolean("nudgr_native", false)
        }
    }

    fun isAppInForeground(context: Context): Boolean {
        return activityResumed
    }

    internal fun fallbackRingtoneUri(context: Context): Uri {
        // Compile-time R.raw.ringtone reference prevents shrinkResources from stripping ringtone.mp3
        return Uri.parse("android.resource://${context.packageName}/${R.raw.ringtone}")
    }

    private fun ringtoneUri(context: Context): Uri {
        return RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ?: Settings.System.DEFAULT_RINGTONE_URI
            ?: fallbackRingtoneUri(context)
    }

    fun createNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return

            // Remove obsolete/poisoned legacy call channels
            for (legacyId in LEGACY_CALL_CHANNELS) {
                try {
                    if (notificationManager.getNotificationChannel(legacyId) != null) {
                        notificationManager.deleteNotificationChannel(legacyId)
                    }
                } catch (_: Exception) {}
            }

            if (notificationManager.getNotificationChannel(CHANNEL_ID) == null) {
                val soundUri = ringtoneUri(context)
                val audioAttributes = AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .build()

                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Nudgr Incoming Calls",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Incoming Nudgr call alerts using your phone's configured ringtone"
                    setSound(soundUri, audioAttributes)
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 1000, 800, 1000)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                    lightColor = Color.parseColor("#2e7d32")
                    enableLights(true)
                    setShowBadge(true)
                }
                notificationManager.createNotificationChannel(channel)
                Log.d(TAG, "Created native ringtone channel $CHANNEL_ID")
            }

            if (notificationManager.getNotificationChannel(SENDER_CHANNEL_ID) == null) {
                val senderChannel = NotificationChannel(
                    SENDER_CHANNEL_ID,
                    "Nudgr Sent Confirmations",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Delivery confirmations when your location Nudgr triggers"
                    enableVibration(true)
                    vibrationPattern = longArrayOf(0, 250, 150, 250)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                    lightColor = Color.parseColor("#6366F1")
                    setShowBadge(false)
                }
                notificationManager.createNotificationChannel(senderChannel)
            }
        }
    }

    /**
     * Posts or updates Phone A's honest progressive sender confirmation notification natively.
     */
    fun showSenderStatusNotification(
        context: Context,
        nudgeId: String,
        triggerEventId: String,
        recipientName: String,
        triggerLabel: String = "",
        title: String = "",
        stage: String = "SENDING"
    ): Boolean {
        createNotificationChannel(context)
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            nm.getNotificationChannel(SENDER_CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE) {
            return false
        }

        val target = recipientName.ifBlank { "your connection" }
        val place = if (triggerLabel.isNotBlank() && triggerLabel != "My current location") " at $triggerLabel" else ""
        val heading = when (stage) {
            "RINGING" -> "Ringing $target's phone"
            "ANSWERED" -> "$target answered your Nudgr"
            "DECLINED" -> "$target declined your Nudgr"
            "DISPATCHED" -> "Nudgr sent to $target"
            "FAILED" -> "Could not reach $target's phone"
            else -> if (title.isNotBlank()) "Arrived: $title" else "Arrived · Sending to $target"
        }
        val body = when (stage) {
            "RINGING" -> "Confirmed ringing on $target's device$place"
            "ANSWERED" -> "Delivery complete$place"
            "DECLINED" -> "Declined on $target's device$place"
            "DISPATCHED" -> "Push delivered by server · Waiting for device ring receipt"
            "FAILED" -> "Arrival recorded$place, but push delivery did not succeed"
            "PENDING_BACKEND" -> "Saved to server$place · Waiting for Cloud Function dispatch"
            else -> "Triggered$place · Dispatching alert to $target..."
        }

        val openIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra("nudgeId", nudgeId)
            putExtra("isReceived", false)
        }
        val openPending = PendingIntent.getActivity(
            context,
            (nudgeId.hashCode() * 31 + 11),
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val tag = "nudgr_sent_${triggerEventId.ifBlank { nudgeId }}"
        val silentUpdate = stage != "SENDING"
        val notification = NotificationCompat.Builder(context, SENDER_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_nudgr)
            .setContentTitle(heading)
            .setContentText(body)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setOnlyAlertOnce(silentUpdate)
            .setSilent(silentUpdate)
            .setColor(Color.parseColor("#6366F1"))
            .setContentIntent(openPending)
            .build()

        nm.notify(tag, SENDER_NOTIFICATION_ID, notification)
        return true
    }

    @Synchronized
    fun showIncomingNotification(
        context: Context,
        nudgeId: String,
        triggerId: String,
        senderName: String,
        message: String,
        recipientUid: String = FirebaseAuth.getInstance().currentUser?.uid ?: "",
        expiresAt: Long = System.currentTimeMillis() + 300_000L
    ): Boolean {
        val currentUid = FirebaseAuth.getInstance().currentUser?.uid
        val policyReason = NudgrIncomingPolicy.evaluate(recipientUid, currentUid, expiresAt)
        if (policyReason != "ACCEPT" || nudgeId.isBlank() || triggerId.isBlank() ||
            nudgeId.contains('/') || triggerId.contains('/')) {
            NudgrTraceStore.record(
                context = context,
                side = "receiver",
                stage = "RECEIVER_POLICY_CHECK",
                outcome = "DROPPED",
                reasonCode = if (policyReason != "ACCEPT") policyReason else "INVALID_IDS",
                message = "Incoming notification rejected before posting ($policyReason)",
                nudgeId = nudgeId,
                triggerEventId = triggerId
            )
            return false
        }
        createNotificationChannel(context)

        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
        val tag = "nudgr_$nudgeId"
        val soundUri = ringtoneUri(context)

        val previous = NudgrIncomingState.get(context, nudgeId)
        val sameTrigger = previous != null && (triggerId.isEmpty() ||
            previous.optString("triggerId").isEmpty() || previous.optString("triggerId") == triggerId)
        if (sameTrigger && previous.optString("state") != "ringing") {
            Log.d(TAG, "[NATIVE_NOTIFICATION_SUPPRESSED] nudgeId=$nudgeId triggerId=$triggerId state=${previous.optString("state")}")
            return true
        }
        if (sameTrigger && (isNotificationActive(context, nudgeId) ||
            SystemClock.elapsedRealtime() - (recentPosts[nudgeId] ?: Long.MIN_VALUE / 2) < 1_000L)) {
            Log.d(TAG, "[NATIVE_NOTIFICATION_DEDUPLICATED] nudgeId=$nudgeId triggerId=$triggerId")
            return true
        }
        if (!sameTrigger) {
            NudgrIncomingState.received(context, nudgeId, triggerId, senderName, recipientUid, expiresAt)
        }
        val nonce = NudgrIncomingState.get(context, nudgeId)?.optString("intentNonce") ?: return false
        if (nonce.isEmpty()) return false

        val appNotifsEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
        val channel = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) notificationManager.getNotificationChannel(CHANNEL_ID) else null
        val channelBlocked = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            channel?.importance == NotificationManager.IMPORTANCE_NONE
        if (!appNotifsEnabled || channelBlocked) {
            Log.w(TAG, "[NATIVE_NOTIFICATION_BLOCKED] nudgeId=$nudgeId reason=PERMISSION_OR_CHANNEL")
            NudgrTraceStore.record(
                context = context,
                side = "receiver",
                stage = "RECEIVER_NOTIF_POSTED",
                outcome = "DROPPED",
                reasonCode = if (!appNotifsEnabled) "POST_NOTIFICATIONS_DENIED" else "CALL_CHANNEL_MUTED",
                message = "Android blocked incoming notification (appEnabled=$appNotifsEnabled, channelBlocked=$channelBlocked)",
                nudgeId = nudgeId,
                triggerEventId = triggerId
            )
            return false
        }

        // 1. PendingIntent for Answer (opens MainActivity in answered mode)
        val answerIntent = Intent(context, MainActivity::class.java).apply {
            action = NudgrNotificationActionReceiver.ACTION_ANSWER
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            data = Uri.parse("nudgr://incoming?nudgeId=$nudgeId&triggerId=$triggerId&action=ANSWER")
            putExtra("nudgeId", nudgeId)
            putExtra("triggerId", triggerId)
            putExtra("triggerEventId", triggerId)
            putExtra("action", "ANSWER")
            putExtra("startAnswered", true)
            putExtra("authNonce", nonce)
            putExtra("notificationTag", tag)
            putExtra("notificationId", NOTIFICATION_ID)
        }
        val answerPendingIntent = PendingIntent.getActivity(
            context,
            (nudgeId.hashCode() * 31 + 1),
            answerIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // 2. PendingIntent for Decline (handled silently via BroadcastReceiver without foregrounding app)
        val declineIntent = Intent(context, NudgrNotificationActionReceiver::class.java).apply {
            action = NudgrNotificationActionReceiver.ACTION_DECLINE
            putExtra("nudgeId", nudgeId)
            putExtra("triggerId", triggerId)
            putExtra("triggerEventId", triggerId)
            putExtra("action", "DECLINE")
            putExtra("authNonce", nonce)
            putExtra("notificationTag", tag)
            putExtra("notificationId", NOTIFICATION_ID)
        }
        val declinePendingIntent = PendingIntent.getBroadcast(
            context,
            (nudgeId.hashCode() * 31 + 2),
            declineIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // 3. Content PendingIntent (opens ringing incoming UI)
        val contentIntent = Intent(context, MainActivity::class.java).apply {
            action = NudgrNotificationActionReceiver.ACTION_OPEN
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
            data = Uri.parse("nudgr://incoming?nudgeId=$nudgeId&triggerId=$triggerId&action=OPEN")
            putExtra("nudgeId", nudgeId)
            putExtra("triggerId", triggerId)
            putExtra("triggerEventId", triggerId)
            putExtra("action", "OPEN")
            putExtra("startAnswered", false)
            putExtra("authNonce", nonce)
            putExtra("notificationTag", tag)
            putExtra("notificationId", NOTIFICATION_ID)
        }
        val contentPendingIntent = PendingIntent.getActivity(
            context,
            (nudgeId.hashCode() * 31 + 3),
            contentIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // 4. Delete PendingIntent (user swipes away notification)
        val deleteIntent = Intent(context, NudgrNotificationActionReceiver::class.java).apply {
            action = NudgrNotificationActionReceiver.ACTION_DISMISSED
            putExtra("authNonce", nonce)
            putExtra("nudgeId", nudgeId)
            putExtra("triggerId", triggerId)
            putExtra("triggerEventId", triggerId)
            putExtra("notificationTag", tag)
            putExtra("notificationId", NOTIFICATION_ID)
        }
        val deletePendingIntent = PendingIntent.getBroadcast(
            context,
            (nudgeId.hashCode() * 31 + 4),
            deleteIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val title = "Incoming Nudgr from $senderName"
        val body = if (message.isNotBlank()) message else "$senderName arrived — tap Answer to listen"

        // Crash-free Two-Tier Android 16 Alerting:
        // Never use CallStyle.forIncomingCall without an active phoneCall FGS (throws IllegalArgumentException on API 34-36 when FSI is denied).
        // Standard CATEGORY_CALL + PRIORITY_MAX + FLAG_INSISTENT loops ringtone on nudgr_calls_v5 even when FSI is false,
        // and upgrades cleanly to setFullScreenIntent when canUseFullScreenIntent() is true.
        val fullScreenAllowed = Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE ||
            notificationManager.canUseFullScreenIntent()

        val builder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_nudgr)
            .setContentTitle(title)
            .setContentText(body)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setAutoCancel(true)
            .setOngoing(false)
            .setColor(Color.parseColor("#2e7d32"))
            .setSound(soundUri)
            .setVibrate(longArrayOf(0, 1000, 800, 1000))
            .setContentIntent(contentPendingIntent)
            .setTimeoutAfter(NudgrIncomingState.RINGING_TIMEOUT_MS)
            .setDeleteIntent(deletePendingIntent)
            .addAction(R.drawable.ic_stat_nudgr, "Answer", answerPendingIntent)
            .addAction(R.drawable.ic_stat_nudgr, "Decline", declinePendingIntent)

        if (fullScreenAllowed) {
            builder.setFullScreenIntent(contentPendingIntent, true)
        }
        builder.addExtras(android.os.Bundle().apply { putBoolean("nudgr_native", true) })
        val notification = builder.build().apply { flags = flags or Notification.FLAG_INSISTENT }
        notificationManager.notify(tag, NOTIFICATION_ID, notification)
        recentPosts[nudgeId] = SystemClock.elapsedRealtime()

        NudgrReceiverWorkers.scheduleIncomingTimeout(context, nudgeId, triggerId)

        NudgrTraceStore.record(
            context = context,
            side = "receiver",
            stage = "RECEIVER_NOTIF_POSTED",
            outcome = "OK",
            reasonCode = if (fullScreenAllowed) "POSTED_FULL_SCREEN" else "POSTED_INSISTENT_HEADSUP",
            message = "Posted incoming alert on $CHANNEL_ID (fullScreenAllowed=$fullScreenAllowed)",
            nudgeId = nudgeId,
            triggerEventId = triggerId,
            details = mapOf(
                "channelId" to CHANNEL_ID,
                "fullScreenAllowed" to fullScreenAllowed,
                "channelImportance" to (channel?.importance ?: -1),
                "audioUsage" to (channel?.audioAttributes?.usage ?: -1),
                "soundUri" to (channel?.sound?.toString() ?: "")
            )
        )
        Log.d(TAG, "[NATIVE_NOTIFICATION_POSTED] tag=$tag nudgeId=$nudgeId triggerId=$triggerId fullScreenAllowed=$fullScreenAllowed")
        return true
    }

    @Synchronized
    fun cancelNotification(context: Context, nudgeId: String) {
        val notificationManager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val tag = "nudgr_$nudgeId"
        notificationManager.cancel(tag, NOTIFICATION_ID)
        recentPosts.remove(nudgeId)
        Log.d(TAG, "[NATIVE_NOTIFICATION_CANCELLED] tag=$tag")
    }
}

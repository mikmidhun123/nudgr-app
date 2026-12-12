package com.nudgr

import android.content.Intent
import android.util.Log
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.messaging.RemoteMessage
import io.invertase.firebase.messaging.ReactNativeFirebaseMessagingService

class NudgrFirebaseMessagingService : ReactNativeFirebaseMessagingService() {
    private fun expiry(value: String?, sentAt: Long): Long {
        val explicit = value?.toLongOrNull()
        if (explicit != null && explicit > 0L) return explicit
        return if (sentAt > 0L) sentAt + 300_000L else System.currentTimeMillis() + 300_000L
    }

    override fun onNewToken(token: String) {
        super.onNewToken(token)
        NudgrReceiverWorkers.enqueueTokenSync(applicationContext, token)
    }

    override fun handleIntent(intent: Intent) {
        val extras = intent.extras
        val nudgeId = extras?.getString("nudgeId")
        val triggerId = extras?.getString("triggerEventId") ?: extras?.getString("triggerId") ?: ""
        val hasLegacyNotificationBlock = extras?.containsKey("gcm.n.e") == true || extras?.containsKey("gcm.notification.e") == true
        val isNudgr = !nudgeId.isNullOrEmpty() || extras?.getString("type") in listOf("nudge", "nudge_incoming")

        // Only intercept in handleIntent when an older backend sent a hybrid notification+data message;
        // pure data-only messages flow cleanly into onMessageReceived() below without private extra-stripping.
        if (isNudgr && hasLegacyNotificationBlock) {
            try {
                val sentAt = (extras.getLong("google.sent_time", 0L)).let {
                    if (it > 0L) it else extras.getString("google.sent_time")?.toLongOrNull() ?: 0L
                }
                val deadline = expiry(extras.getString("expiresAt"), sentAt)
                val recipientUid = extras.getString("recipientUid")
                val currentUid = FirebaseAuth.getInstance().currentUser?.uid
                val policyReason = NudgrIncomingPolicy.evaluate(recipientUid, currentUid, deadline)

                NudgrTraceStore.record(
                    context = applicationContext,
                    side = "receiver",
                    stage = "RECEIVER_FCM_NATIVE_RX",
                    outcome = if (policyReason == "ACCEPT") "OK" else "DROPPED",
                    reasonCode = policyReason,
                    message = "Received legacy hybrid FCM push ($policyReason)",
                    nudgeId = nudgeId ?: "",
                    triggerEventId = triggerId,
                    details = mapOf("remainingMs" to (deadline - System.currentTimeMillis()), "mode" to "legacy_hybrid")
                )

                // Strip generic system notification so we either post our custom ringtone alert or suppress mismatched accounts cleanly
                listOf("gcm.n.e", "gcm.notification.e", "gcm.n.title", "gcm.n.body", "gcm.notification.title", "gcm.notification.body")
                    .forEach { intent.removeExtra(it) }

                if (!nudgeId.isNullOrEmpty() && policyReason == "ACCEPT") {
                    if (!NudgrNotificationHelper.isAppInForeground(this)) {
                        NudgrNotificationHelper.showIncomingNotification(
                            this,
                            nudgeId,
                            triggerId,
                            extras.getString("senderName") ?: "Someone",
                            extras.getString("message") ?: "Incoming Nudgr",
                            recipientUid!!,
                            deadline
                        )
                        // Short-circuit when app is in background so headless React Native does not cold-boot unnecessarily
                        return
                    }
                } else {
                    return
                }
            } catch (failure: Exception) {
                Log.w("NudgrFCMService", "[FCM_NATIVE_ERROR] ${failure.javaClass.simpleName}")
            }
        }
        super.handleIntent(intent)
    }

    override fun onMessageReceived(remoteMessage: RemoteMessage) {
        val data = remoteMessage.data
        val nudgeId = data["nudgeId"]
        if (!nudgeId.isNullOrEmpty()) {
            val triggerId = data["triggerEventId"] ?: data["triggerId"] ?: ""
            val recipientUid = data["recipientUid"]
            val deadline = expiry(data["expiresAt"], remoteMessage.sentTime)
            val currentUid = FirebaseAuth.getInstance().currentUser?.uid
            val policyReason = NudgrIncomingPolicy.evaluate(recipientUid, currentUid, deadline)

            NudgrTraceStore.record(
                context = applicationContext,
                side = "receiver",
                stage = "RECEIVER_FCM_NATIVE_RX",
                outcome = if (policyReason == "ACCEPT") "OK" else "DROPPED",
                reasonCode = policyReason,
                message = "Received data-only FCM push ($policyReason)",
                nudgeId = nudgeId,
                triggerEventId = triggerId,
                details = mapOf(
                    "remainingMs" to (deadline - System.currentTimeMillis()),
                    "foreground" to NudgrNotificationHelper.isAppInForeground(this),
                    "mode" to "data_only"
                )
            )

            if (policyReason != "ACCEPT") return
            if (!NudgrNotificationHelper.isAppInForeground(this)) {
                NudgrNotificationHelper.showIncomingNotification(
                    this,
                    nudgeId,
                    triggerId,
                    data["senderName"] ?: "Someone",
                    data["message"] ?: "Incoming Nudgr",
                    recipientUid!!,
                    deadline
                )
                // Handled 100% natively in background; skip super.onMessageReceived() to avoid cold-booting headless JS
                return
            }
        }
        super.onMessageReceived(remoteMessage)
    }
}

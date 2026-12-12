package com.nudgr

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.google.android.gms.tasks.Tasks
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.SetOptions
import java.util.concurrent.TimeUnit

/**
 * Background receiver workers for:
 * 1. Deterministic 31s MISSED receipt commit when an incoming Nudgr rings out unanswered.
 * 2. Native background FCM token rotation sync (onNewToken) when React Native is not mounted.
 * 3. Locked-screen native incoming ring self-test on nudgr_calls_v5.
 */
object NudgrReceiverWorkers {
    fun scheduleIncomingTimeout(context: Context, nudgeId: String, triggerId: String) {
        val data = Data.Builder()
            .putString("task", "INCOMING_TIMEOUT")
            .putString("nudgeId", nudgeId)
            .putString("triggerId", triggerId)
            .build()
        val req = OneTimeWorkRequestBuilder<ReceiverWorker>()
            .setInputData(data)
            .setInitialDelay(31, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork("nudgr_ring_timeout_${nudgeId}_$triggerId", ExistingWorkPolicy.KEEP, req)
    }

    fun enqueueTokenSync(context: Context, token: String) {
        if (token.isBlank()) return
        val data = Data.Builder()
            .putString("task", "TOKEN_SYNC")
            .putString("fcmToken", token)
            .build()
        val req = OneTimeWorkRequestBuilder<ReceiverWorker>()
            .setInputData(data)
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork("nudgr_native_token_sync", ExistingWorkPolicy.REPLACE, req)
    }

    fun scheduleIncomingSelfTest(context: Context, delaySeconds: Long, senderName: String, message: String) {
        val uid = FirebaseAuth.getInstance().currentUser?.uid ?: return
        val data = Data.Builder()
            .putString("task", "SELF_TEST_RING")
            .putString("recipientUid", uid)
            .putString("senderName", senderName)
            .putString("message", message)
            .build()
        val req = OneTimeWorkRequestBuilder<ReceiverWorker>()
            .setInputData(data)
            .setInitialDelay(delaySeconds.coerceIn(1L, 60L), TimeUnit.SECONDS)
            .build()
        WorkManager.getInstance(context.applicationContext)
            .enqueueUniqueWork("nudgr_incoming_self_test", ExistingWorkPolicy.REPLACE, req)
    }

    class ReceiverWorker(appContext: Context, params: WorkerParameters) : Worker(appContext, params) {
        override fun doWork(): Result {
            val ctx = applicationContext
            when (inputData.getString("task")) {
                "INCOMING_TIMEOUT" -> {
                    val nudgeId = inputData.getString("nudgeId") ?: return Result.success()
                    val triggerId = inputData.getString("triggerId") ?: ""
                    // Calling get() after 30s deterministically transitions ringing -> missed and enqueues NudgrDeliveryReceipts
                    val updated = NudgrIncomingState.get(ctx, nudgeId)
                    if (updated?.optString("state") == "missed") {
                        NudgrNotificationHelper.cancelNotification(ctx, nudgeId)
                        NudgrRingtonePlayer.stop()
                        NudgrTraceStore.record(
                            context = ctx,
                            side = "receiver",
                            stage = "RECEIVER_TIMEOUT_MISSED",
                            outcome = "OK",
                            reasonCode = "RING_TIMEOUT_30S",
                            message = "Incoming Nudgr rang out unanswered; queued MISSED receipt",
                            nudgeId = nudgeId,
                            triggerEventId = triggerId
                        )
                    }
                    return Result.success()
                }

                "TOKEN_SYNC" -> {
                    val uid = FirebaseAuth.getInstance().currentUser?.uid ?: return Result.success()
                    val token = inputData.getString("fcmToken") ?: return Result.success()
                    if (token.isBlank() || BuildConfig.NUDGR_CI_AUTH) return Result.success()
                    val deviceId = NudgrDeliveryReceipts.installationId(ctx)
                    val db = FirebaseFirestore.getInstance()
                    val userRef = db.collection("users").document(uid)
                    return try {
                        Tasks.await(
                            userRef.collection("devices").document(deviceId).set(
                                mapOf(
                                    "uid" to uid,
                                    "deviceId" to deviceId,
                                    "fcmToken" to token,
                                    "platform" to "android",
                                    "enabled" to true,
                                    "updatedAt" to FieldValue.serverTimestamp()
                                ),
                                SetOptions.merge()
                            ),
                            8,
                            TimeUnit.SECONDS
                        )
                        Tasks.await(
                            userRef.set(
                                mapOf(
                                    "uid" to uid,
                                    "fcmTokens" to mapOf(token to true),
                                    "updatedAt" to FieldValue.serverTimestamp()
                                ),
                                SetOptions.merge()
                            ),
                            8,
                            TimeUnit.SECONDS
                        )
                        NudgrTraceStore.record(
                            ctx, "receiver", "RECEIVER_FCM_TOKEN_REFRESH", "OK", "SYNCED",
                            "Synchronized rotated FCM token natively in background"
                        )
                        Result.success()
                    } catch (_: Exception) {
                        if (runAttemptCount < 3) Result.retry() else Result.success()
                    }
                }

                "SELF_TEST_RING" -> {
                    val uid = FirebaseAuth.getInstance().currentUser?.uid ?: return Result.success()
                    if (uid != inputData.getString("recipientUid")) return Result.success()
                    val testId = "selftest_${System.currentTimeMillis() / 1000L}"
                    val posted = NudgrNotificationHelper.showIncomingNotification(
                        context = ctx,
                        nudgeId = testId,
                        triggerId = "trig_$testId",
                        senderName = inputData.getString("senderName") ?: "Nudgr Ring Test",
                        message = inputData.getString("message") ?: "Locked-screen ringtone & full-screen alert test",
                        recipientUid = uid,
                        expiresAt = System.currentTimeMillis() + 120_000L
                    )
                    NudgrTraceStore.record(
                        ctx, "receiver", "RECEIVER_SELF_TEST", if (posted) "OK" else "FAILED",
                        if (posted) "RING_POSTED" else "RING_BLOCKED",
                        "Executed locked-screen native incoming ring test"
                    )
                    return Result.success()
                }
            }
            return Result.success()
        }
    }
}

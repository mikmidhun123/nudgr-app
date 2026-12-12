package com.nudgr

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.CancellationTokenSource
import com.google.android.gms.tasks.Tasks
import com.google.firebase.Timestamp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import java.util.TimeZone
import java.util.concurrent.TimeUnit

/**
 * Executes sender arrival verification, direct atomic Firestore trigger transactions (Option S2),
 * offline outbox retries, approach GPS warm-ups, schedule boundary checks, and sender delivery updates
 * purely in native Kotlin via WorkManager (zero headless JS cold-boots).
 */
class NudgrGeofenceWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : Worker(appContext, workerParams) {

    companion object {
        private const val WORK_ARRIVAL_PREFIX = "nudgr_arrival_"
        private const val WORK_WARMUP = "nudgr_approach_warmup"
        private const val WORK_OUTBOX = "nudgr_sender_outbox"
        private const val WORK_BOUNDARY = "nudgr_sender_boundary"
        private const val WORK_RECEIPT_FOLLOWUP = "nudgr_sender_followup_"
        private const val BG_SYNC_CHANNEL_ID = "nudgr_bg_sync"
        private const val BG_SYNC_NOTIF_ID = 73160

        fun enqueueArrival(
            context: Context,
            nudgeIds: List<String>,
            latitude: Double?,
            longitude: Double?,
            accuracy: Double?,
            observedAtMs: Long,
            mode: String = "ARRIVAL"
        ) {
            val data = Data.Builder()
                .putString("mode", mode)
                .putStringArray("nudgeIds", nudgeIds.toTypedArray())
                .putLong("observedAtMs", observedAtMs)
                .putBoolean("hasCoords", latitude != null && longitude != null)
                .putDouble("latitude", latitude ?: 0.0)
                .putDouble("longitude", longitude ?: 0.0)
                .putDouble("accuracy", accuracy ?: -1.0)
                .build()

            val req = OneTimeWorkRequestBuilder<NudgrGeofenceWorker>()
                .setInputData(data)
                .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.SECONDS)
                .build()

            val uniqueKey = if (nudgeIds.size == 1) "$WORK_ARRIVAL_PREFIX${nudgeIds[0]}" else "${WORK_ARRIVAL_PREFIX}batch"
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(uniqueKey, ExistingWorkPolicy.REPLACE, req)
        }

        fun enqueueWarmup(context: Context, approachNudgeId: String) {
            val data = Data.Builder()
                .putString("mode", "WARMUP")
                .putString("approachNudgeId", approachNudgeId)
                .build()
            val req = OneTimeWorkRequestBuilder<NudgrGeofenceWorker>()
                .setInputData(data)
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(WORK_WARMUP, ExistingWorkPolicy.KEEP, req)
        }

        fun enqueueOutboxRetry(context: Context, delaySeconds: Long = 15L) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val data = Data.Builder().putString("mode", "RETRY_OUTBOX").build()
            val req = OneTimeWorkRequestBuilder<NudgrGeofenceWorker>()
                .setInputData(data)
                .setConstraints(constraints)
                .setInitialDelay(delaySeconds, TimeUnit.SECONDS)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 20, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork(WORK_OUTBOX, ExistingWorkPolicy.REPLACE, req)
        }

        fun enqueueDeliveryFollowup(
            context: Context,
            nudgeId: String,
            triggerEventId: String,
            recipientName: String,
            triggerLabel: String,
            title: String,
            delaySeconds: Long = 12L
        ) {
            val data = Data.Builder()
                .putString("mode", "DELIVERY_FOLLOWUP")
                .putString("nudgeId", nudgeId)
                .putString("triggerEventId", triggerEventId)
                .putString("recipientName", recipientName)
                .putString("triggerLabel", triggerLabel)
                .putString("title", title)
                .build()
            val req = OneTimeWorkRequestBuilder<NudgrGeofenceWorker>()
                .setInputData(data)
                .setInitialDelay(delaySeconds, TimeUnit.SECONDS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context.applicationContext)
                .enqueueUniqueWork("$WORK_RECEIPT_FOLLOWUP$triggerEventId", ExistingWorkPolicy.KEEP, req)
        }

        fun scheduleNextBoundaryCheck(context: Context, nudges: List<NudgrTriggerPolicy.NudgeSpec>, nowMs: Long = System.currentTimeMillis()) {
            val wm = WorkManager.getInstance(context.applicationContext)
            var earliest = Long.MAX_VALUE
            for (n in nudges) {
                if (n.status == "cancelled") continue
                if (!n.enabled && n.disableMode == "manual") continue
                if (n.disableMode == "today" && n.disabledUntil != null && n.disabledUntil > nowMs) {
                    earliest = minOf(earliest, n.disabledUntil)
                }
                val activeAfter = n.schedule?.activeAfter
                if (activeAfter != null && activeAfter > nowMs) {
                    earliest = minOf(earliest, activeAfter)
                }
                if (n.schedule?.startHour != null) {
                    // Check at top of next window start (bounded within 24h)
                    val tzMin = TimeZone.getDefault().getOffset(nowMs) / 60_000
                    val (_, hour, min) = NudgrTriggerPolicy.localWallClock(nowMs, tzMin)
                    val curMin = hour * 60 + min
                    val startMin = n.schedule.startHour * 60 + n.schedule.startMinute
                    val deltaMin = if (startMin > curMin) startMin - curMin else (1440 - curMin + startMin)
                    earliest = minOf(earliest, nowMs + deltaMin.toLong() * 60_000L + 5_000L)
                }
            }
            if (earliest == Long.MAX_VALUE) {
                wm.cancelUniqueWork(WORK_BOUNDARY)
                return
            }
            val delayMs = (earliest - nowMs).coerceAtLeast(15_000L)
            val data = Data.Builder().putString("mode", "BOUNDARY_CHECK").build()
            val req = OneTimeWorkRequestBuilder<NudgrGeofenceWorker>()
                .setInputData(data)
                .setInitialDelay(delayMs, TimeUnit.MILLISECONDS)
                .build()
            wm.enqueueUniqueWork(WORK_BOUNDARY, ExistingWorkPolicy.REPLACE, req)
        }

        fun cancelAllSenderWork(context: Context) {
            val wm = WorkManager.getInstance(context.applicationContext)
            wm.cancelUniqueWork(WORK_WARMUP)
            wm.cancelUniqueWork(WORK_OUTBOX)
            wm.cancelUniqueWork(WORK_BOUNDARY)
        }

        /**
         * Fast-path arrival evaluator invoked directly from NudgrGeofenceReceiver.goAsync()
         * so arrival triggers commit immediately inside Android's 10s broadcast wake/network exemption
         * instead of waiting for Doze/OEM-deferred JobScheduler execution.
         */
        fun executeImmediateBroadcastArrival(
            context: Context,
            nudgeIds: List<String>,
            latitude: Double?,
            longitude: Double?,
            accuracy: Double?,
            observedAtMs: Long
        ) {
            val appCtx = context.applicationContext
            val uid = FirebaseAuth.getInstance().currentUser?.uid
            if (uid.isNullOrEmpty()) {
                enqueueArrival(appCtx, nudgeIds, latitude, longitude, accuracy, observedAtMs)
                return
            }

            var resolvedLat = Double.NaN
            var resolvedLon = Double.NaN
            var resolvedAcc = -1.0
            var coordSource = "none"

            if (latitude != null && longitude != null && latitude.isFinite() && longitude.isFinite() &&
                (accuracy == null || accuracy <= 0.0 || accuracy <= 800.0)) {
                resolvedLat = latitude
                resolvedLon = longitude
                resolvedAcc = if (accuracy != null && accuracy > 0.0) accuracy else 50.0
                coordSource = "os_triggering_location_fast"
            } else {
                val fresh = acquireFreshOrLastLocationStatic(appCtx, maxWaitSeconds = 3L)
                if (fresh != null) {
                    resolvedLat = fresh.latitude
                    resolvedLon = fresh.longitude
                    resolvedAcc = fresh.accuracy.toDouble()
                    coordSource = "fused_provider_fast"
                } else if (latitude != null && longitude != null && latitude.isFinite() && longitude.isFinite()) {
                    resolvedLat = latitude
                    resolvedLon = longitude
                    resolvedAcc = accuracy ?: 500.0
                    coordSource = "coarse_triggering_location_fast"
                }
            }

            if (!resolvedLat.isFinite() || !resolvedLon.isFinite()) {
                enqueueArrival(appCtx, nudgeIds, latitude, longitude, accuracy, observedAtMs)
                return
            }

            NudgrTraceStore.record(
                context = appCtx,
                side = "sender",
                stage = "SENDER_LOCATION_VERIFIED",
                outcome = "OK",
                reasonCode = coordSource,
                message = "Fast-path broadcast coordinates ($coordSource, accuracy=${resolvedAcc.toInt()}m)",
                nudgeId = nudgeIds.firstOrNull() ?: "",
                details = mapOf("source" to coordSource, "accuracyM" to resolvedAcc)
            )

            evaluateAndSubmitStatic(
                ctx = appCtx,
                uid = uid,
                lat = resolvedLat,
                lon = resolvedLon,
                acc = resolvedAcc,
                matchedIds = nudgeIds.toSet(),
                observedAtMs = observedAtMs,
                txTimeoutSeconds = 6L
            )
        }

        @SuppressLint("MissingPermission")
        internal fun acquireFreshOrLastLocationStatic(context: Context, maxWaitSeconds: Long): Location? {
            val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
            val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
            if (!fine && !coarse) return null

            val fused = LocationServices.getFusedLocationProviderClient(context)
            val cts = CancellationTokenSource()
            try {
                val fresh = Tasks.await(
                    fused.getCurrentLocation(Priority.PRIORITY_BALANCED_POWER_ACCURACY, cts.token),
                    maxWaitSeconds,
                    TimeUnit.SECONDS
                )
                if (fresh != null && fresh.latitude.isFinite() && fresh.longitude.isFinite()) {
                    return fresh
                }
            } catch (_: Exception) {
            } finally {
                cts.cancel()
            }

            return try {
                val last = Tasks.await(fused.lastLocation, 2, TimeUnit.SECONDS)
                val ageMs = if (last != null) System.currentTimeMillis() - last.time else Long.MAX_VALUE
                if (last != null && ageMs <= 600_000L && last.accuracy <= 1000f) last else null
            } catch (_: Exception) {
                null
            }
        }

        internal fun evaluateAndSubmitStatic(
            ctx: Context,
            uid: String,
            lat: Double,
            lon: Double,
            acc: Double,
            matchedIds: Set<String>,
            observedAtMs: Long,
            txTimeoutSeconds: Long = 12L
        ) {
            val nudges = NudgrGeofenceStore.getNudges(ctx, uid)
            if (nudges.isEmpty()) return
            val insideMap = NudgrGeofenceStore.getInsideRegions(ctx, uid)
            var insideDirty = false
            val nowMs = System.currentTimeMillis()
            val tzMin = TimeZone.getDefault().getOffset(nowMs) / 60_000

            for (nudge in nudges) {
                if (insideMap[nudge.id] == true && NudgrTriggerPolicy.hasExitedRadiusWithHysteresis(nudge, lat, lon, acc)) {
                    insideMap.remove(nudge.id)
                    insideDirty = true
                    NudgrTraceStore.record(
                        context = ctx,
                        side = "sender",
                        stage = "SENDER_HYSTERESIS_EXIT",
                        outcome = "OK",
                        reasonCode = "EXITED_WITH_BUFFER",
                        message = "Exited geofence + 200m hysteresis; re-armed for next visit",
                        nudgeId = nudge.id
                    )
                }

                val isTarget = matchedIds.contains(nudge.id)
                if (!NudgrTriggerPolicy.isNudgeActive(nudge, nowMs, tzMin)) {
                    if (isTarget) {
                        NudgrTraceStore.record(ctx, "sender", "SENDER_POLICY_EVAL", "SKIPPED", "DISABLED_OR_COMPLETED", "Nudgr is paused or already completed", nudge.id)
                    }
                    continue
                }
                if (!NudgrTriggerPolicy.scheduleAllows(nudge, nowMs, tzMin)) {
                    if (isTarget) {
                        NudgrTraceStore.record(ctx, "sender", "SENDER_POLICY_EVAL", "SKIPPED", "OUTSIDE_SCHEDULE_WINDOW", "Outside configured weekday/time schedule", nudge.id)
                    }
                    continue
                }

                val distM = NudgrTriggerPolicy.calculateDistanceMeters(lat, lon, nudge.triggerLatitude, nudge.triggerLongitude)
                if (!NudgrTriggerPolicy.isWithinRadiusWithTolerance(nudge, lat, lon, acc, isTarget)) {
                    if (isTarget) {
                        NudgrTraceStore.record(
                            ctx, "sender", "SENDER_POLICY_EVAL", "SKIPPED", "OUTSIDE_RADIUS",
                            "Distance ${distM.toInt()}m exceeds ${(nudge.radiusKm * 1000).toInt()}m + tolerance",
                            nudge.id,
                            details = mapOf("distanceM" to distM.toInt(), "radiusM" to (nudge.radiusKm * 1000).toInt(), "accuracyM" to acc.toInt())
                        )
                    }
                    continue
                }

                val wasInside = insideMap[nudge.id] == true
                if (!NudgrTriggerPolicy.canTriggerByRepeatPolicy(nudge, nowMs, tzMin, wasInside)) {
                    if (isTarget) {
                        NudgrTraceStore.record(
                            ctx, "sender", "SENDER_POLICY_EVAL", "SKIPPED", "COOLDOWN_OR_INSIDE_GUARD",
                            "Blocked by repeat/cooldown/exit-hysteresis policy (mode=${nudge.repeatMode}, wasInside=$wasInside)",
                            nudge.id
                        )
                    }
                    continue
                }

                val trigId = NudgrTriggerPolicy.generateTriggerEventId(nudge.id, observedAtMs)
                val txOutcome = submitTriggerTransactionStatic(
                    ctx = ctx,
                    uid = uid,
                    nudge = nudge,
                    triggerEventId = trigId,
                    lat = lat,
                    lon = lon,
                    observedAtMs = observedAtMs,
                    txTimeoutSeconds = txTimeoutSeconds
                )

                if (txOutcome == TxOutcome.CREATED || txOutcome == TxOutcome.COOLDOWN_OR_EXISTS) {
                    insideMap[nudge.id] = true
                    insideDirty = true
                } else if (txOutcome == TxOutcome.TRANSIENT_FAILURE) {
                    NudgrGeofenceStore.queueOutbox(
                        ctx,
                        NudgrGeofenceStore.OutboxEntry(
                            uid = uid,
                            nudgeId = nudge.id,
                            recipientUid = nudge.recipientUid,
                            recipientName = nudge.recipientName,
                            triggerLabel = nudge.triggerLabel,
                            title = nudge.title,
                            latitude = lat,
                            longitude = lon,
                            accuracy = acc,
                            observedAtMs = observedAtMs,
                            triggerEventId = trigId
                        )
                    )
                    enqueueOutboxRetry(ctx, delaySeconds = 15L)
                }
            }

            if (insideDirty) {
                NudgrGeofenceStore.saveInsideRegions(ctx, uid, insideMap)
            }
            scheduleNextBoundaryCheck(ctx, NudgrGeofenceStore.getNudges(ctx, uid), nowMs)
        }

        internal enum class TxOutcome { CREATED, COOLDOWN_OR_EXISTS, SKIPPED, TRANSIENT_FAILURE, PERMANENT_FAILURE }

        private fun isTransientFirestoreErrorStatic(code: FirebaseFirestoreException.Code?): Boolean {
            return code in setOf(
                FirebaseFirestoreException.Code.UNAVAILABLE,
                FirebaseFirestoreException.Code.DEADLINE_EXCEEDED,
                FirebaseFirestoreException.Code.ABORTED,
                FirebaseFirestoreException.Code.INTERNAL,
                FirebaseFirestoreException.Code.RESOURCE_EXHAUSTED,
                FirebaseFirestoreException.Code.UNKNOWN
            )
        }

        internal fun submitTriggerTransactionStatic(
            ctx: Context,
            uid: String,
            nudge: NudgrTriggerPolicy.NudgeSpec,
            triggerEventId: String,
            lat: Double,
            lon: Double,
            observedAtMs: Long,
            txTimeoutSeconds: Long = 12L
        ): TxOutcome {
            val nowMs = System.currentTimeMillis()
            if (nowMs - observedAtMs >= 290_000L || observedAtMs - nowMs > 25_000L) {
                NudgrTraceStore.record(
                    ctx, "sender", "SENDER_TRIGGER_WRITE", "DROPPED", "OBSERVATION_WINDOW_EXPIRED",
                    "Arrival observation exceeded 5-minute freshness window",
                    nudge.id, triggerEventId
                )
                return TxOutcome.PERMANENT_FAILURE
            }

            val db = FirebaseFirestore.getInstance()
            val nudgeRef = db.collection("nudges").document(nudge.id)
            val trigRef = nudgeRef.collection("triggerEvents").document(triggerEventId)
            val tzMin = TimeZone.getDefault().getOffset(observedAtMs) / 60_000

            var created = false
            var cooldownHit = false

            return try {
                Tasks.await(
                    db.runTransaction { tx ->
                        val snap = tx.get(nudgeRef)
                        if (!snap.exists()) return@runTransaction null
                        val liveSender = snap.getString("senderUid") ?: ""
                        val liveRecipient = snap.getString("recipientUid") ?: ""
                        val liveStatus = snap.getString("status") ?: ""
                        val liveRepeat = (snap.getString("repeatMode") ?: "once").ifEmpty { "once" }
                        val liveEnabled = if (snap.contains("enabled")) snap.getBoolean("enabled") ?: true else true
                        val liveDisableMode = snap.getString("disableMode")
                        val liveDisabledUntil = snap.getLong("disabledUntil")
                        val liveDisabledUntilDate = snap.getString("disabledUntilDate")
                        val liveCooldownMins = snap.getLong("cooldownMinutes")?.toInt()
                        val liveTzMin = snap.getLong("timezoneOffsetMinutes")?.toInt()
                        val liveLastDate = snap.getString("lastTriggeredDate")
                        val liveLastDayIdx = snap.getLong("lastTriggeredDayIndex")
                        val liveLastTrigMs = (snap.get("lastTriggeredAt") as? Timestamp)?.toDate()?.time
                            ?: (snap.get("lastTriggeredAt") as? Number)?.toLong()
                        val liveTrigMs = (snap.get("triggeredAt") as? Timestamp)?.toDate()?.time
                            ?: (snap.get("triggeredAt") as? Number)?.toLong()
                        val liveHidden = snap.getBoolean("recipientHidden") ?: false

                        val statusAllowed = if (liveRepeat == "once") {
                            liveStatus in listOf("active", "scheduled")
                        } else {
                            liveStatus in listOf("active", "scheduled", "triggered", "completed")
                        }
                        if (liveSender != uid || liveRecipient.isEmpty() || !statusAllowed) {
                            return@runTransaction null
                        }

                        val liveSpec = nudge.copy(
                            senderUid = liveSender,
                            recipientUid = liveRecipient,
                            status = liveStatus,
                            enabled = liveEnabled,
                            disableMode = liveDisableMode,
                            disabledUntil = liveDisabledUntil,
                            disabledUntilDate = liveDisabledUntilDate,
                            repeatMode = liveRepeat,
                            cooldownMinutes = liveCooldownMins,
                            timezoneOffsetMinutes = liveTzMin,
                            lastTriggeredAtMs = liveLastTrigMs,
                            triggeredAtMs = liveTrigMs,
                            lastTriggeredDate = liveLastDate,
                            lastTriggeredDayIndex = liveLastDayIdx,
                            recipientHidden = liveHidden
                        )

                        if (!NudgrTriggerPolicy.isNudgeActive(liveSpec, observedAtMs, tzMin) ||
                            !NudgrTriggerPolicy.scheduleAllows(liveSpec, observedAtMs, tzMin)
                        ) {
                            return@runTransaction null
                        }

                        if (!NudgrTriggerPolicy.canTriggerByRepeatPolicy(liveSpec, observedAtMs, tzMin, insideZone = false)) {
                            cooldownHit = true
                            return@runTransaction null
                        }

                        val existingTrig = tx.get(trigRef)
                        if (existingTrig.exists()) {
                            cooldownHit = true
                            return@runTransaction null
                        }

                        // Exact 12-key schema enforced by firestore.rules
                        val triggerDoc = hashMapOf<String, Any?>(
                            "nudgeId" to nudge.id,
                            "triggerEventId" to triggerEventId,
                            "senderUid" to uid,
                            "recipientUid" to liveRecipient,
                            "triggerLatitude" to lat,
                            "triggerLongitude" to lon,
                            "triggeredAt" to FieldValue.serverTimestamp(),
                            "status" to "CREATED",
                            "deliveryVersion" to 2L,
                            "observedAtMs" to observedAtMs,
                            "createdAt" to FieldValue.serverTimestamp(),
                            "updatedAt" to FieldValue.serverTimestamp()
                        )

                        val nextStatus = if (liveRepeat == "once") "triggered" else "active"
                        val resolvedTzMin = liveTzMin ?: tzMin
                        val todayKey = NudgrTriggerPolicy.localDateKey(observedAtMs, tzMin)
                        val dayIdx = NudgrTriggerPolicy.localDayIndex(observedAtMs, resolvedTzMin)

                        val parentUpdates = hashMapOf<String, Any>(
                            "status" to nextStatus,
                            "lastTriggeredAt" to FieldValue.serverTimestamp(),
                            "lastTriggerEventId" to triggerEventId,
                            "lastTriggerExpiresAtMs" to (observedAtMs + NudgrTriggerPolicy.DELIVERY_TTL_MS),
                            "timezoneOffsetMinutes" to resolvedTzMin,
                            "lastTriggeredDate" to todayKey,
                            "lastTriggeredDayIndex" to dayIdx,
                            "updatedAt" to FieldValue.serverTimestamp()
                        )
                        if (liveHidden) parentUpdates["recipientHidden"] = false
                        if (snap.get("triggeredAt") == null) {
                            parentUpdates["triggeredAt"] = FieldValue.serverTimestamp()
                        }

                        tx.set(trigRef, triggerDoc)
                        tx.update(nudgeRef, parentUpdates)
                        created = true
                        Triple(nextStatus, todayKey, dayIdx)
                    },
                    txTimeoutSeconds,
                    TimeUnit.SECONDS
                )?.let { (nextStatus, todayKey, dayIdx) ->
                    NudgrGeofenceStore.markLocalNudgeTriggered(ctx, uid, nudge.id, nextStatus, observedAtMs, todayKey, dayIdx)
                }

                if (created) {
                    NudgrTraceStore.record(
                        context = ctx,
                        side = "sender",
                        stage = "SENDER_TRIGGER_WRITE",
                        outcome = "OK",
                        reasonCode = "CREATED",
                        message = "Firestore trigger transaction committed",
                        nudgeId = nudge.id,
                        triggerEventId = triggerEventId
                    )
                    val posted = NudgrNotificationHelper.showSenderStatusNotification(
                        context = ctx,
                        nudgeId = nudge.id,
                        triggerEventId = triggerEventId,
                        recipientName = nudge.recipientName,
                        triggerLabel = nudge.triggerLabel,
                        title = nudge.title,
                        stage = "SENDING"
                    )
                    NudgrTraceStore.record(
                        context = ctx,
                        side = "sender",
                        stage = "SENDER_CONFIRM_NOTIF",
                        outcome = if (posted) "OK" else "DROPPED",
                        reasonCode = if (posted) "POSTED_SENDING" else "NOTIF_BLOCKED",
                        message = if (posted) "Posted sender confirmation notification" else "Sender notification blocked by OS permission",
                        nudgeId = nudge.id,
                        triggerEventId = triggerEventId
                    )
                    enqueueDeliveryFollowup(
                        context = ctx,
                        nudgeId = nudge.id,
                        triggerEventId = triggerEventId,
                        recipientName = nudge.recipientName,
                        triggerLabel = nudge.triggerLabel,
                        title = nudge.title
                    )
                    if (nudge.repeatMode.ifEmpty { "once" } == "once") {
                        NudgrGeofenceManager.rearmFromStore(ctx, reason = "one_shot_triggered")
                    }
                    TxOutcome.CREATED
                } else if (cooldownHit) {
                    NudgrTraceStore.record(
                        ctx, "sender", "SENDER_TRIGGER_WRITE", "SKIPPED", "COOLDOWN_OR_ALREADY_EXISTS",
                        "Skipped duplicate or cooldown-guarded trigger",
                        nudge.id, triggerEventId
                    )
                    TxOutcome.COOLDOWN_OR_EXISTS
                } else {
                    NudgrTraceStore.record(
                        ctx, "sender", "SENDER_TRIGGER_WRITE", "SKIPPED", "LIVE_DOC_INELIGIBLE",
                        "Live Firestore Nudgr doc was paused, cancelled, or outside window",
                        nudge.id, triggerEventId
                    )
                    TxOutcome.SKIPPED
                }
            } catch (e: Exception) {
                val cause = e.cause ?: e
                val fsCode = (cause as? FirebaseFirestoreException)?.code
                val transient = isTransientFirestoreErrorStatic(fsCode) || cause is java.util.concurrent.TimeoutException
                val reason = fsCode?.name ?: cause.javaClass.simpleName
                NudgrTraceStore.record(
                    context = ctx,
                    side = "sender",
                    stage = "SENDER_TRIGGER_WRITE",
                    outcome = "FAILED",
                    reasonCode = "FIRESTORE_$reason",
                    message = "Trigger transaction failed ($reason)${if (transient) " — queuing retry" else ""}",
                    nudgeId = nudge.id,
                    triggerEventId = triggerEventId
                )
                if (transient) TxOutcome.TRANSIENT_FAILURE else TxOutcome.PERMANENT_FAILURE
            }
        }
    }

    /** Required on Android API 24-30 when WorkManager executes expedited work via fallback foreground notification. */
    override fun getForegroundInfo(): ForegroundInfo {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            if (nm?.getNotificationChannel(BG_SYNC_CHANNEL_ID) == null) {
                nm?.createNotificationChannel(
                    NotificationChannel(BG_SYNC_CHANNEL_ID, "Nudgr Arrival Sync", NotificationManager.IMPORTANCE_LOW)
                )
            }
        }
        val notif = NotificationCompat.Builder(applicationContext, BG_SYNC_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_nudgr)
            .setContentTitle("Checking arrival alert")
            .setContentText("Verifying Nudgr destination")
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()
        return ForegroundInfo(BG_SYNC_NOTIF_ID, notif)
    }

    override fun doWork(): Result {
        val ctx = applicationContext
        val mode = inputData.getString("mode") ?: "ARRIVAL"

        if (mode == "WARMUP") {
            val id = inputData.getString("approachNudgeId") ?: ""
            val loc = acquireFreshOrLastLocation(ctx, maxWaitSeconds = 6L)
            NudgrTraceStore.record(
                context = ctx,
                side = "sender",
                stage = "SENDER_APPROACH_WARMUP",
                outcome = if (loc != null) "OK" else "SKIPPED",
                reasonCode = if (loc != null) "GPS_WARMED" else "NO_FIX_YET",
                message = "Outer approach ring warmed fused location provider",
                nudgeId = id,
                details = mapOf("accuracyM" to (loc?.accuracy?.toDouble() ?: -1.0))
            )
            return Result.success()
        }

        if (mode == "DELIVERY_FOLLOWUP") {
            return runDeliveryFollowup(ctx)
        }

        val uid = FirebaseAuth.getInstance().currentUser?.uid
        if (uid.isNullOrEmpty()) {
            val storedOwner = NudgrGeofenceStore.getOwnerUid(ctx)
            NudgrTraceStore.record(
                context = ctx,
                side = "sender",
                stage = "SENDER_AUTH_UNAVAILABLE",
                outcome = if (runAttemptCount < 2 && !storedOwner.isNullOrEmpty()) "SKIPPED" else "DROPPED",
                reasonCode = "AUTH_NULL",
                message = "FirebaseAuth.currentUser was null during background sender worker ($mode)",
                details = mapOf("attempt" to runAttemptCount, "mode" to mode)
            )
            return if (runAttemptCount < 2 && !storedOwner.isNullOrEmpty()) Result.retry() else Result.success()
        }

        // 1. Drain any pending outbox items first
        val outboxResult = flushOutbox(ctx, uid)
        if (mode == "RETRY_OUTBOX") return outboxResult

        if (mode == "BOUNDARY_CHECK") {
            NudgrGeofenceManager.rearmFromStore(ctx, reason = "boundary_check")
            val loc = acquireFreshOrLastLocation(ctx, maxWaitSeconds = 6L)
            if (loc != null) {
                evaluateAndSubmit(ctx, uid, loc.latitude, loc.longitude, loc.accuracy.toDouble(), emptySet(), System.currentTimeMillis())
            }
            return Result.success()
        }

        // ARRIVAL or FOREGROUND_EVAL
        val targetIds = (inputData.getStringArray("nudgeIds") ?: emptyArray()).toSet()
        val observedAtMs = inputData.getLong("observedAtMs", System.currentTimeMillis())
        val hasInputCoords = inputData.getBoolean("hasCoords", false)
        val inLat = inputData.getDouble("latitude", Double.NaN)
        val inLon = inputData.getDouble("longitude", Double.NaN)
        val inAcc = inputData.getDouble("accuracy", -1.0)

        var resolvedLat = Double.NaN
        var resolvedLon = Double.NaN
        var resolvedAcc = -1.0
        var coordSource = "none"

        if (hasInputCoords && inLat.isFinite() && inLon.isFinite() && (inAcc <= 0.0 || inAcc <= 800.0)) {
            resolvedLat = inLat
            resolvedLon = inLon
            resolvedAcc = if (inAcc > 0.0) inAcc else 50.0
            coordSource = "os_triggering_location"
        } else {
            val fresh = acquireFreshOrLastLocation(ctx, maxWaitSeconds = 8L)
            if (fresh != null) {
                resolvedLat = fresh.latitude
                resolvedLon = fresh.longitude
                resolvedAcc = fresh.accuracy.toDouble()
                coordSource = "fused_provider"
            } else if (hasInputCoords && inLat.isFinite() && inLon.isFinite()) {
                resolvedLat = inLat
                resolvedLon = inLon
                resolvedAcc = inAcc
                coordSource = "coarse_triggering_location"
            }
        }

        if (!resolvedLat.isFinite() || !resolvedLon.isFinite()) {
            // Queue targeted arrivals so they can resolve coordinates within the 5-minute TTL
            val storedNudges = NudgrGeofenceStore.getNudges(ctx, uid)
            for (n in storedNudges.filter { targetIds.contains(it.id) }) {
                val trigId = NudgrTriggerPolicy.generateTriggerEventId(n.id, observedAtMs)
                NudgrGeofenceStore.queueOutbox(
                    ctx,
                    NudgrGeofenceStore.OutboxEntry(
                        uid = uid,
                        nudgeId = n.id,
                        recipientUid = n.recipientUid,
                        recipientName = n.recipientName,
                        triggerLabel = n.triggerLabel,
                        title = n.title,
                        latitude = null,
                        longitude = null,
                        accuracy = null,
                        observedAtMs = observedAtMs,
                        triggerEventId = trigId
                    )
                )
            }
            if (targetIds.isNotEmpty()) enqueueOutboxRetry(ctx, delaySeconds = 20L)
            NudgrTraceStore.record(
                context = ctx,
                side = "sender",
                stage = "SENDER_LOCATION_DEFERRED",
                outcome = "SKIPPED",
                reasonCode = "GPS_UNAVAILABLE",
                message = "No GPS fix available yet; queued arrival to retry outbox",
                nudgeId = targetIds.firstOrNull() ?: "",
                details = mapOf("targetCount" to targetIds.size)
            )
            return Result.success()
        }

        NudgrTraceStore.record(
            context = ctx,
            side = "sender",
            stage = "SENDER_LOCATION_VERIFIED",
            outcome = "OK",
            reasonCode = coordSource,
            message = "Resolved sender coordinates ($coordSource, accuracy=${resolvedAcc.toInt()}m)",
            nudgeId = targetIds.firstOrNull() ?: "",
            details = mapOf("source" to coordSource, "accuracyM" to resolvedAcc)
        )

        evaluateAndSubmitStatic(ctx, uid, resolvedLat, resolvedLon, resolvedAcc, targetIds, observedAtMs, txTimeoutSeconds = 12L)
        return Result.success()
    }

    private fun acquireFreshOrLastLocation(context: Context, maxWaitSeconds: Long): Location? =
        acquireFreshOrLastLocationStatic(context, maxWaitSeconds)

    private fun evaluateAndSubmit(
        ctx: Context,
        uid: String,
        lat: Double,
        lon: Double,
        acc: Double,
        matchedIds: Set<String>,
        observedAtMs: Long
    ) = evaluateAndSubmitStatic(ctx, uid, lat, lon, acc, matchedIds, observedAtMs, txTimeoutSeconds = 12L)

    private fun flushOutbox(ctx: Context, uid: String): Result {
        val entries = NudgrGeofenceStore.getOutbox(ctx, uid)
        if (entries.isEmpty()) return Result.success()
        val nowMs = System.currentTimeMillis()
        var needsRetry = false
        val nudgesById = NudgrGeofenceStore.getNudges(ctx, uid).associateBy { it.id }

        for (entry in entries) {
            if (nowMs - entry.observedAtMs >= NudgrTriggerPolicy.DELIVERY_TTL_MS) {
                NudgrGeofenceStore.removeOutboxEntry(ctx, uid, entry.nudgeId, entry.observedAtMs)
                NudgrTraceStore.record(
                    ctx, "sender", "SENDER_OUTBOX_EXPIRED", "DROPPED", "TTL_EXPIRED",
                    "Queued arrival expired after 5 minutes offline",
                    entry.nudgeId, entry.triggerEventId
                )
                continue
            }

            val nudge = nudgesById[entry.nudgeId]
            if (nudge == null) {
                NudgrGeofenceStore.removeOutboxEntry(ctx, uid, entry.nudgeId, entry.observedAtMs)
                continue
            }

            var lat = entry.latitude
            var lon = entry.longitude
            if (lat == null || lon == null) {
                val loc = acquireFreshOrLastLocationStatic(ctx, maxWaitSeconds = 6L)
                if (loc == null) {
                    needsRetry = true
                    continue
                }
                if (!NudgrTriggerPolicy.isWithinRadiusWithTolerance(nudge, loc.latitude, loc.longitude, loc.accuracy.toDouble(), true)) {
                    NudgrGeofenceStore.removeOutboxEntry(ctx, uid, entry.nudgeId, entry.observedAtMs)
                    continue
                }
                lat = loc.latitude
                lon = loc.longitude
            }

            val trigId = entry.triggerEventId.ifEmpty { NudgrTriggerPolicy.generateTriggerEventId(entry.nudgeId, entry.observedAtMs) }
            val outcome = submitTriggerTransactionStatic(ctx, uid, nudge, trigId, lat, lon, entry.observedAtMs, txTimeoutSeconds = 12L)
            if (outcome == TxOutcome.TRANSIENT_FAILURE) {
                needsRetry = true
            } else {
                if (outcome == TxOutcome.CREATED || outcome == TxOutcome.COOLDOWN_OR_EXISTS) {
                    NudgrGeofenceStore.setInsideRegion(ctx, uid, entry.nudgeId, true)
                }
                NudgrGeofenceStore.removeOutboxEntry(ctx, uid, entry.nudgeId, entry.observedAtMs)
            }
        }

        if (needsRetry) enqueueOutboxRetry(ctx, delaySeconds = 20L)
        return Result.success()
    }

    private fun runDeliveryFollowup(ctx: Context): Result {
        val uid = FirebaseAuth.getInstance().currentUser?.uid ?: return Result.success()
        val nudgeId = inputData.getString("nudgeId") ?: return Result.success()
        val triggerEventId = inputData.getString("triggerEventId") ?: return Result.success()
        val recipientName = inputData.getString("recipientName") ?: "your connection"
        val triggerLabel = inputData.getString("triggerLabel") ?: ""
        val title = inputData.getString("title") ?: ""

        try {
            val trigRef = FirebaseFirestore.getInstance()
                .collection("nudges").document(nudgeId)
                .collection("triggerEvents").document(triggerEventId)
            val snap = Tasks.await(trigRef.get(), 8, TimeUnit.SECONDS)
            if (!snap.exists() || snap.getString("senderUid") != uid) return Result.success()

            val status = snap.getString("status") ?: "CREATED"
            val receiptsSnap = try {
                Tasks.await(trigRef.collection("receipts").limit(5).get(), 6, TimeUnit.SECONDS)
            } catch (_: Exception) { null }
            val receiptStates = receiptsSnap?.documents?.mapNotNull { it.getString("state") } ?: emptyList()

            val stage = when {
                receiptStates.contains("ANSWERED") -> "ANSWERED"
                receiptStates.contains("DECLINED") -> "DECLINED"
                receiptStates.contains("RECEIVED") -> "RINGING"
                status == "FCM_SENT" -> "DISPATCHED"
                status == "FCM_FAILED" || status == "EXPIRED" -> "FAILED"
                else -> "PENDING_BACKEND"
            }

            NudgrNotificationHelper.showSenderStatusNotification(
                context = ctx,
                nudgeId = nudgeId,
                triggerEventId = triggerEventId,
                recipientName = recipientName,
                triggerLabel = triggerLabel,
                title = title,
                stage = stage
            )
            NudgrTraceStore.record(
                context = ctx,
                side = "sender",
                stage = "SENDER_DELIVERY_FOLLOWUP",
                outcome = if (stage == "FAILED" || stage == "PENDING_BACKEND") "SKIPPED" else "OK",
                reasonCode = stage,
                message = "Backend status=$status, receipts=${receiptStates.joinToString(",").ifEmpty { "none" }}",
                nudgeId = nudgeId,
                triggerEventId = triggerEventId
            )
        } catch (_: Exception) {}
        return Result.success()
    }
}

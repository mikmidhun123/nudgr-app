package com.nudgr

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofenceStatusCodes
import com.google.android.gms.location.GeofencingRequest
import com.google.android.gms.location.LocationServices
import com.google.android.gms.tasks.Tasks
import com.google.firebase.auth.FirebaseAuth
import org.json.JSONObject
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import kotlin.math.min

/**
 * Sole Android geofence owner for Phone A (Sender).
 * Registers Play Services geofences natively using an explicit FLAG_MUTABLE PendingIntent,
 * adds concentric outer approach wake-up rings within Android's 100-geofence limit,
 * diffs signatures to avoid unnecessary Play Services churn, and logs exact outcomes to NudgrTraceStore.
 */
object NudgrGeofenceManager {
    private const val REQUEST_CODE = 73150
    const val PREFIX_PRIMARY = "nudgr-"
    const val PREFIX_APPROACH = "nudgr-approach-"
    private const val MAX_NUDGES_WITH_APPROACH_RING = 45
    private const val MAX_PLAY_GEOFENCES = 95
    // In-memory only: every cold process start or foreground forceReRegister re-asserts geofences with Play Services
    // so reboots, GPS toggles, or Vivo/OEM process kills can never leave a stale SharedPreferences signature hiding 0 OS geofences.
    @Volatile private var processRegisteredSignature: String = ""

    fun hasBackgroundLocationPermission(context: Context): Boolean {
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine) return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun isLocationServicesEnabled(context: Context): Boolean {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lm.isLocationEnabled
        } else {
            @Suppress("DEPRECATION")
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
        }
    }

    private fun buildPendingIntent(context: Context): PendingIntent {
        val appCtx = context.applicationContext
        val intent = Intent(appCtx, NudgrGeofenceReceiver::class.java).apply {
            action = NudgrGeofenceReceiver.ACTION_GEOFENCE_TRANSITION
            putExtra(NudgrGeofenceReceiver.EXTRA_PI_TOKEN, NudgrGeofenceStore.getOrCreatePendingIntentToken(appCtx))
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        return PendingIntent.getBroadcast(appCtx, REQUEST_CODE, intent, flags)
    }

    /**
     * Filters sender-owned Nudgrs that should stay registered with Play Services.
     * Includes scheduled / today-paused Nudgrs so OS geofences remain armed across midnight/schedule boundaries
     * without requiring headless JS wakeups.
     */
    private fun registrationCandidates(nudges: List<NudgrTriggerPolicy.NudgeSpec>, uid: String, nowMs: Long): List<NudgrTriggerPolicy.NudgeSpec> {
        return nudges.filter { n ->
            if (n.senderUid != uid) return@filter false
            if (n.status == "cancelled") return@filter false
            if (!n.enabled && n.disableMode == "manual") return@filter false
            val exp = n.schedule?.expiresAt
            if (exp != null && exp > 0L && nowMs >= exp) return@filter false
            val mode = n.repeatMode.ifEmpty { "once" }
            if (mode == "once" && (n.status == "completed" || n.status == "triggered")) return@filter false
            n.radiusKm in NudgrTriggerPolicy.RADIUS_MIN_KM..NudgrTriggerPolicy.RADIUS_MAX_KM
        }.take(MAX_PLAY_GEOFENCES)
    }

    @SuppressLint("MissingPermission")
    @Synchronized
    fun syncSenderGeofences(
        context: Context,
        expectedUid: String,
        nudgesJson: String?,
        forceReRegister: Boolean = false,
        reason: String = "js_sync"
    ): JSONObject {
        val appCtx = context.applicationContext
        val authUid = FirebaseAuth.getInstance().currentUser?.uid
        if (expectedUid.isBlank() || authUid != expectedUid) {
            NudgrTraceStore.record(
                context = appCtx,
                side = "sender",
                stage = "SENDER_GEOFENCE_SKIPPED",
                outcome = "SKIPPED",
                reasonCode = "AUTH_MISMATCH",
                message = "Skipped geofence sync because signed-in UID did not match",
                details = mapOf("reason" to reason, "hasAuth" to (authUid != null))
            )
            return JSONObject().put("success", 0).put("failed", 0).put("reason", "sender-uid-unavailable")
        }

        if (nudgesJson != null) {
            NudgrGeofenceStore.saveNudgesJson(appCtx, expectedUid, nudgesJson)
        }

        val nowMs = System.currentTimeMillis()
        val allSenderNudges = NudgrGeofenceStore.getNudges(appCtx, expectedUid)
        val candidates = registrationCandidates(allSenderNudges, expectedUid, nowMs)

        // Schedule next time-window/cooldown boundary evaluation via WorkManager
        NudgrGeofenceWorker.scheduleNextBoundaryCheck(appCtx, allSenderNudges, nowMs)

        if (candidates.isEmpty()) {
            processRegisteredSignature = ""
            removePlayGeofencesOnly(appCtx)
            NudgrGeofenceStore.recordRegistrationState(appCtx, "", false, 0, "", emptyList())
            NudgrTraceStore.record(
                context = appCtx,
                side = "sender",
                stage = "SENDER_GEOFENCE_CLEARED",
                outcome = "OK",
                reasonCode = "NO_ACTIVE_SENDER_NUDGES",
                message = "No active sender Nudgrs require OS geofencing",
                details = mapOf("reason" to reason, "totalSenderNudges" to allSenderNudges.size)
            )
            return JSONObject().put("success", 0).put("failed", 0).put("reason", "no-active-nudges")
        }

        if (!hasBackgroundLocationPermission(appCtx)) {
            processRegisteredSignature = ""
            NudgrGeofenceStore.recordRegistrationState(appCtx, "", false, 0, "permission-denied", emptyList())
            NudgrTraceStore.record(
                context = appCtx,
                side = "sender",
                stage = "SENDER_GEOFENCE_REGISTER_FAILED",
                outcome = "FAILED",
                reasonCode = "BG_LOCATION_PERMISSION_MISSING",
                message = "Background ('Allow all the time') + Fine location required to arm OS geofences",
                details = mapOf("reason" to reason, "candidateCount" to candidates.size)
            )
            return JSONObject().put("success", 0).put("failed", candidates.size).put("reason", "permission-denied")
        }

        if (!isLocationServicesEnabled(appCtx)) {
            processRegisteredSignature = ""
            NudgrGeofenceStore.recordRegistrationState(appCtx, "", false, 0, "location-services-off", emptyList())
            NudgrTraceStore.record(
                context = appCtx,
                side = "sender",
                stage = "SENDER_GEOFENCE_REGISTER_FAILED",
                outcome = "FAILED",
                reasonCode = "LOCATION_SERVICES_OFF",
                message = "Device Location Services (GPS) are switched off",
                details = mapOf("reason" to reason, "candidateCount" to candidates.size)
            )
            return JSONObject().put("success", 0).put("failed", candidates.size).put("reason", "location-services-off")
        }

        val includeApproachRings = candidates.size <= MAX_NUDGES_WITH_APPROACH_RING
        val signature = buildString {
            append(expectedUid).append("|approach=").append(includeApproachRings).append("|")
            candidates.sortedBy { it.id }.forEach { n ->
                append(n.id).append(':')
                    .append("%.6f".format(java.util.Locale.US, n.triggerLatitude)).append(',')
                    .append("%.6f".format(java.util.Locale.US, n.triggerLongitude)).append(':')
                    .append("%.3f".format(java.util.Locale.US, n.radiusKm)).append(';')
            }
        }

        if (!forceReRegister &&
            processRegisteredSignature.isNotEmpty() &&
            processRegisteredSignature == signature &&
            NudgrGeofenceStore.isPlayServicesRegistered(appCtx)
        ) {
            return JSONObject()
                .put("success", candidates.size)
                .put("failed", 0)
                .put("reused", true)
                .put("osRegionCount", NudgrGeofenceStore.getActiveRegionCount(appCtx))
        }

        val geofenceList = mutableListOf<Geofence>()
        val newRequestIds = mutableListOf<String>()
        for (n in candidates) {
            val radiusMeters = (n.radiusKm * 1000.0).toFloat()
            val primaryId = "$PREFIX_PRIMARY${n.id}"
            newRequestIds.add(primaryId)
            geofenceList.add(
                Geofence.Builder()
                    .setRequestId(primaryId)
                    .setCircularRegion(n.triggerLatitude, n.triggerLongitude, radiusMeters)
                    .setExpirationDuration(Geofence.NEVER_EXPIRE)
                    .setNotificationResponsiveness(0)
                    .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER or Geofence.GEOFENCE_TRANSITION_EXIT)
                    .build()
            )
            if (includeApproachRings) {
                val approachMeters = min(radiusMeters + 3000f, 15000f)
                val approachId = "$PREFIX_APPROACH${n.id}"
                newRequestIds.add(approachId)
                geofenceList.add(
                    Geofence.Builder()
                        .setRequestId(approachId)
                        .setCircularRegion(n.triggerLatitude, n.triggerLongitude, approachMeters)
                        .setExpirationDuration(Geofence.NEVER_EXPIRE)
                        .setNotificationResponsiveness(0)
                        .setTransitionTypes(Geofence.GEOFENCE_TRANSITION_ENTER)
                        .build()
                )
            }
        }

        val request = GeofencingRequest.Builder()
            .setInitialTrigger(GeofencingRequest.INITIAL_TRIGGER_ENTER or GeofencingRequest.INITIAL_TRIGGER_EXIT)
            .addGeofences(geofenceList)
            .build()

        val client = LocationServices.getGeofencingClient(appCtx)
        val pendingIntent = buildPendingIntent(appCtx)
        val previousIds = NudgrGeofenceStore.getRegisteredRequestIds(appCtx)
        val staleIds = (previousIds - newRequestIds.toSet()).toList()

        return try {
            if (staleIds.isNotEmpty()) {
                try {
                    Tasks.await(client.removeGeofences(staleIds), 5, TimeUnit.SECONDS)
                } catch (_: Exception) {}
            }

            Tasks.await(client.addGeofences(request, pendingIntent), 10, TimeUnit.SECONDS)
            processRegisteredSignature = signature
            NudgrGeofenceStore.recordRegistrationState(appCtx, signature, true, geofenceList.size, "", newRequestIds)
            NudgrTraceStore.record(
                context = appCtx,
                side = "sender",
                stage = "SENDER_GEOFENCE_REGISTERED",
                outcome = "OK",
                reasonCode = "NONE",
                message = "Play Services accepted ${candidates.size} sender Nudgr(s) (${geofenceList.size} OS regions)",
                details = mapOf(
                    "reason" to reason,
                    "nudgeCount" to candidates.size,
                    "osRegionCount" to geofenceList.size,
                    "approachRings" to includeApproachRings
                )
            )
            JSONObject()
                .put("success", candidates.size)
                .put("failed", 0)
                .put("osRegionCount", geofenceList.size)
        } catch (e: Exception) {
            processRegisteredSignature = ""
            val cause = e.cause ?: e
            val statusCode = (cause as? ApiException)?.statusCode
            val codeName = if (statusCode != null) GeofenceStatusCodes.getStatusCodeString(statusCode) else cause.javaClass.simpleName
            NudgrGeofenceStore.recordRegistrationState(appCtx, "", false, 0, codeName, emptyList())
            NudgrTraceStore.record(
                context = appCtx,
                side = "sender",
                stage = "SENDER_GEOFENCE_REGISTER_FAILED",
                outcome = "FAILED",
                reasonCode = "PLAY_GEOFENCE_REJECTED",
                message = "Play Services rejected addGeofences ($codeName)",
                details = mapOf(
                    "reason" to reason,
                    "errorCode" to codeName,
                    "candidateCount" to candidates.size
                )
            )
            JSONObject()
                .put("success", 0)
                .put("failed", candidates.size)
                .put("reason", codeName)
        }
    }

    fun rearmFromStore(context: Context, reason: String) {
        val appCtx = context.applicationContext
        val storedOwner = NudgrGeofenceStore.getOwnerUid(appCtx) ?: return
        val authUid = FirebaseAuth.getInstance().currentUser?.uid
        if (authUid == null || authUid != storedOwner) {
            NudgrTraceStore.record(
                context = appCtx,
                side = "sender",
                stage = "SENDER_GEOFENCE_REARM_SKIPPED",
                outcome = "SKIPPED",
                reasonCode = if (authUid == null) "AUTH_NULL" else "UID_MISMATCH",
                message = "Skipped system re-arm ($reason)",
                details = mapOf("triggerAction" to reason)
            )
            return
        }
        syncSenderGeofences(appCtx, storedOwner, null, forceReRegister = true, reason = reason)
    }

    private fun removePlayGeofencesOnly(context: Context) {
        try {
            val client = LocationServices.getGeofencingClient(context.applicationContext)
            val pi = buildPendingIntent(context.applicationContext)
            Tasks.await(client.removeGeofences(pi), 5, TimeUnit.SECONDS)
            pi.cancel()
        } catch (_: Exception) {}
    }

    @Synchronized
    fun stopAndClearForOwner(context: Context, uid: String?, reason: String = "sign_out") {
        val appCtx = context.applicationContext
        val storedOwner = NudgrGeofenceStore.getOwnerUid(appCtx)
        if (!uid.isNullOrEmpty() && storedOwner != null && storedOwner != uid &&
            FirebaseAuth.getInstance().currentUser?.uid != uid) {
            return
        }
        processRegisteredSignature = ""
        removePlayGeofencesOnly(appCtx)
        NudgrGeofenceWorker.cancelAllSenderWork(appCtx)
        NudgrGeofenceStore.clearAll(appCtx)
        NudgrTraceStore.record(
            context = appCtx,
            side = "sender",
            stage = "SENDER_GEOFENCE_STOPPED",
            outcome = "OK",
            reasonCode = reason.uppercase(),
            message = "Stopped OS geofences and cleared sender cache ($reason)"
        )
    }

    fun getDiagnostics(context: Context): JSONObject {
        val appCtx = context.applicationContext
        val uid = FirebaseAuth.getInstance().currentUser?.uid
        val nudges = if (uid != null) NudgrGeofenceStore.getNudges(appCtx, uid) else emptyList()
        val nowMs = System.currentTimeMillis()
        val tzMin = TimeZone.getDefault().getOffset(nowMs) / 60_000
        val activeCandidates = if (uid != null) registrationCandidates(nudges, uid, nowMs) else emptyList()
        val outboxCount = if (uid != null) NudgrGeofenceStore.getOutbox(appCtx, uid).size else 0
        val fineGranted = ContextCompat.checkSelfPermission(appCtx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val bgGranted = hasBackgroundLocationPermission(appCtx)
        val servicesOn = isLocationServicesEnabled(appCtx)
        val playRegistered = NudgrGeofenceStore.isPlayServicesRegistered(appCtx)
        val regionCount = NudgrGeofenceStore.getActiveRegionCount(appCtx)
        val lastError = NudgrGeofenceStore.getLastError(appCtx)

        return JSONObject().apply {
            put("engine", "native_kotlin_geofencing_client")
            put("taskRegistered", playRegistered)
            put("geofencesStarted", playRegistered && regionCount > 0)
            put("activeRegionsCount", regionCount)
            put("armedNudgesCount", activeCandidates.size)
            put("totalSenderNudges", nudges.size)
            put("pendingOutboxCount", outboxCount)
            put("foregroundPermission", if (fineGranted) "granted" else "denied")
            put("backgroundPermission", if (bgGranted) "granted" else "denied")
            put("locationServicesEnabled", servicesOn)
            put("timezoneOffsetMinutes", tzMin)
            put("lastError", lastError)
            put("wasForceStoppedPreviously", NudgrTraceStore.lastForceStopDetected(appCtx))
            put(
                "statusMessage",
                when {
                    activeCandidates.isEmpty() -> "Idle — no active sender Nudgrs armed on this phone"
                    playRegistered && regionCount > 0 -> "Native Play Services geofences active ($regionCount OS regions)"
                    !bgGranted -> "Blocked — grant 'Allow all the time' precise location"
                    !servicesOn -> "Blocked — turn on device Location (GPS)"
                    else -> "Not registered (${lastError.ifEmpty { "pending sync" }})"
                }
            )
        }
    }
}

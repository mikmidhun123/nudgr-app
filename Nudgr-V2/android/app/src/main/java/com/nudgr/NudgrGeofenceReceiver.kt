package com.nudgr

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import com.google.android.gms.location.Geofence
import com.google.android.gms.location.GeofenceStatusCodes
import com.google.android.gms.location.GeofencingEvent
import java.util.concurrent.Executors

/**
 * Receives OS-level Play Services geofence transitions directly in native Kotlin
 * without booting React Native or losing GeofencingEvent.triggeringLocation.
 * Executes immediate arrival verification + atomic Firestore commit inside BroadcastReceiver.goAsync()
 * (holding Android's active broadcast wake/network exemption) with WorkManager as durable fallback.
 */
class NudgrGeofenceReceiver : BroadcastReceiver() {
    companion object {
        const val ACTION_GEOFENCE_TRANSITION = "com.nudgr.action.GEOFENCE_TRANSITION"
        const val EXTRA_PI_TOKEN = "nudgr_pi_token"
        private val receiverExecutor = Executors.newCachedThreadPool()
    }

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return
        val appCtx = context.applicationContext
        val expectedToken = NudgrGeofenceStore.getOrCreatePendingIntentToken(appCtx)
        val tokenVerified = intent.getStringExtra(EXTRA_PI_TOKEN) == expectedToken
        val event = GeofencingEvent.fromIntent(intent)
        if (event == null) {
            NudgrTraceStore.record(
                context = appCtx,
                side = "sender",
                stage = "SENDER_OS_GEOFENCE_EVENT",
                outcome = "DROPPED",
                reasonCode = "NULL_GEOFENCING_EVENT",
                message = "Received null GeofencingEvent from broadcast intent"
            )
            return
        }

        if (event.hasError()) {
            val codeStr = GeofenceStatusCodes.getStatusCodeString(event.errorCode)
            NudgrTraceStore.record(
                context = appCtx,
                side = "sender",
                stage = "SENDER_OS_GEOFENCE_ERROR",
                outcome = "FAILED",
                reasonCode = codeStr,
                message = "Android Play Services reported geofence error: $codeStr",
                details = mapOf("errorCode" to event.errorCode)
            )
            return
        }

        val transition = event.geofenceTransition
        val triggering = event.triggeringGeofences ?: emptyList()
        val loc = if (tokenVerified) event.triggeringLocation else null
        val observedAtMs = System.currentTimeMillis()

        val primaryIds = mutableListOf<String>()
        val approachIds = mutableListOf<String>()
        for (g in triggering) {
            val reqId = g.requestId
            if (reqId.isEmpty()) continue
            when {
                reqId.startsWith(NudgrGeofenceManager.PREFIX_APPROACH) ->
                    approachIds.add(reqId.removePrefix(NudgrGeofenceManager.PREFIX_APPROACH))
                reqId.startsWith(NudgrGeofenceManager.PREFIX_PRIMARY) ->
                    primaryIds.add(reqId.removePrefix(NudgrGeofenceManager.PREFIX_PRIMARY))
                else -> primaryIds.add(reqId)
            }
        }

        val transitionName = when (transition) {
            Geofence.GEOFENCE_TRANSITION_ENTER -> "ENTER"
            Geofence.GEOFENCE_TRANSITION_EXIT -> "EXIT"
            Geofence.GEOFENCE_TRANSITION_DWELL -> "DWELL"
            else -> "UNKNOWN_$transition"
        }

        NudgrTraceStore.record(
            context = appCtx,
            side = "sender",
            stage = "SENDER_OS_GEOFENCE_EVENT",
            outcome = "OK",
            reasonCode = transitionName,
            message = "OS geofence $transitionName (primary=${primaryIds.size}, approach=${approachIds.size})",
            nudgeId = primaryIds.firstOrNull() ?: approachIds.firstOrNull() ?: "",
            details = mapOf(
                "transition" to transitionName,
                "primaryCount" to primaryIds.size,
                "approachCount" to approachIds.size,
                "hasTriggeringLocation" to (loc != null),
                "tokenVerified" to tokenVerified,
                "accuracyM" to (loc?.accuracy?.toDouble() ?: -1.0)
            )
        )

        if (transition == Geofence.GEOFENCE_TRANSITION_EXIT) {
            if (tokenVerified) {
                val ownerUid = NudgrGeofenceStore.getOwnerUid(appCtx)
                if (!ownerUid.isNullOrEmpty()) {
                    for (id in primaryIds) {
                        NudgrGeofenceStore.setInsideRegion(appCtx, ownerUid, id, false)
                    }
                }
            }
            return
        }

        if (transition == Geofence.GEOFENCE_TRANSITION_ENTER) {
            if (primaryIds.isNotEmpty()) {
                val pendingResult = goAsync()
                val lat = loc?.latitude
                val lon = loc?.longitude
                val acc = loc?.accuracy?.toDouble()
                val idsSnapshot = primaryIds.toList()
                receiverExecutor.execute {
                    val pm = appCtx.getSystemService(Context.POWER_SERVICE) as? PowerManager
                    val wl = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nudgr:geofence_arrival")?.apply {
                        setReferenceCounted(false)
                        try { acquire(10_000L) } catch (_: Exception) {}
                    }
                    try {
                        NudgrGeofenceWorker.executeImmediateBroadcastArrival(
                            context = appCtx,
                            nudgeIds = idsSnapshot,
                            latitude = lat,
                            longitude = lon,
                            accuracy = acc,
                            observedAtMs = observedAtMs
                        )
                    } catch (_: Exception) {
                        NudgrGeofenceWorker.enqueueArrival(
                            context = appCtx,
                            nudgeIds = idsSnapshot,
                            latitude = lat,
                            longitude = lon,
                            accuracy = acc,
                            observedAtMs = observedAtMs
                        )
                    } finally {
                        try { if (wl?.isHeld == true) wl.release() } catch (_: Exception) {}
                        try { pendingResult.finish() } catch (_: Exception) {}
                    }
                }
            } else if (approachIds.isNotEmpty()) {
                NudgrGeofenceWorker.enqueueWarmup(appCtx, approachIds.first())
            }
        }
    }
}

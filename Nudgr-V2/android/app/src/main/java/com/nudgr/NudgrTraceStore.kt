package com.nudgr

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Process
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Durable, thread-safe, QA-namespaced ring buffer for stage-by-stage sender, receiver, and system diagnostics.
 * Accessible from cold-start BroadcastReceivers, WorkManager, FirebaseMessagingService, and React Native JS.
 * Automatically strips sensitive token/credential keys so exported traces never leak secrets.
 */
object NudgrTraceStore {
    private const val TAG = "NudgrTrace"
    private const val PREFS = "nudgr_trace_store"
    private const val KEY_ENTRIES = "entries_v1"
    private const val KEY_LAST_FORCE_STOP = "last_force_stop"
    const val MAX_ENTRIES = 250

    private val SENSITIVE_KEY_REGEX = Regex("(?i)(token|secret|password|authorization|bearer|cookie|nonce)")

    private fun preferences(context: Context) = context.applicationContext.getSharedPreferences(
        if (BuildConfig.NUDGR_QA_BUILD) "${PREFS}_qa" else PREFS,
        Context.MODE_PRIVATE
    )

    private fun isoUtc(ms: Long): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        fmt.timeZone = TimeZone.getTimeZone("UTC")
        return fmt.format(Date(ms))
    }

    private fun sanitizeDetails(raw: Map<String, Any?>?): JSONObject {
        val out = JSONObject()
        if (raw == null) return out
        for ((key, value) in raw) {
            if (key.isBlank() || SENSITIVE_KEY_REGEX.containsMatchIn(key)) continue
            when (value) {
                null -> out.put(key, JSONObject.NULL)
                is Boolean, is Int, is Long, is Double, is Float -> out.put(key, value)
                is Number -> out.put(key, value.toDouble())
                else -> out.put(key, value.toString().take(240))
            }
        }
        return out
    }

    @Synchronized
    fun record(
        context: Context,
        side: String,
        stage: String,
        outcome: String = "OK",
        reasonCode: String = "NONE",
        message: String = "",
        nudgeId: String = "",
        triggerEventId: String = "",
        details: Map<String, Any?>? = null
    ): JSONObject {
        val nowMs = System.currentTimeMillis()
        val cleanDetails = sanitizeDetails(details).apply {
            if (!has("pid")) put("pid", Process.myPid())
        }
        val entry = JSONObject().apply {
            put("tsMs", nowMs)
            put("at", isoUtc(nowMs))
            put("side", side)
            put("stage", stage)
            put("outcome", outcome)
            put("reasonCode", reasonCode)
            put("message", message.take(300))
            if (nudgeId.isNotEmpty()) put("nudgeId", nudgeId.take(120))
            if (triggerEventId.isNotEmpty()) put("triggerEventId", triggerEventId.take(120))
            put("details", cleanDetails)
        }

        Log.i(TAG, "[$side][$stage][$outcome] reason=$reasonCode nudge=$nudgeId trig=$triggerEventId msg=$message")

        try {
            val prefs = preferences(context)
            val existingRaw = prefs.getString(KEY_ENTRIES, null)
            val current = if (!existingRaw.isNullOrEmpty()) {
                try { JSONArray(existingRaw) } catch (_: Exception) { JSONArray() }
            } else {
                JSONArray()
            }
            val next = JSONArray()
            next.put(entry)
            val limit = (MAX_ENTRIES - 1).coerceAtLeast(0)
            for (i in 0 until minOf(current.length(), limit)) {
                current.optJSONObject(i)?.let { next.put(it) }
            }
            prefs.edit().putString(KEY_ENTRIES, next.toString()).commit()
        } catch (e: Exception) {
            Log.w(TAG, "Failed to persist trace entry: ${e.javaClass.simpleName}")
        }
        return entry
    }

    @Synchronized
    fun recordFromJson(context: Context, stage: String, message: String, detailsJson: String?): JSONObject {
        val map = mutableMapOf<String, Any?>()
        var side = "js"
        var outcome = "OK"
        var reasonCode = "NONE"
        var nudgeId = ""
        var triggerEventId = ""
        if (!detailsJson.isNullOrBlank()) {
            try {
                val parsed = JSONObject(detailsJson)
                val keys = parsed.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = parsed.opt(k)
                    when (k) {
                        "side" -> side = v?.toString() ?: side
                        "outcome" -> outcome = v?.toString() ?: outcome
                        "reasonCode" -> reasonCode = v?.toString() ?: reasonCode
                        "nudgeId" -> nudgeId = v?.toString() ?: ""
                        "triggerEventId" -> triggerEventId = v?.toString() ?: ""
                        else -> map[k] = if (v == JSONObject.NULL) null else v
                    }
                }
            } catch (_: Exception) {}
        }
        return record(
            context = context,
            side = side,
            stage = stage,
            outcome = outcome,
            reasonCode = reasonCode,
            message = message,
            nudgeId = nudgeId,
            triggerEventId = triggerEventId,
            details = map
        )
    }

    @Synchronized
    fun getAllJson(context: Context): String {
        return preferences(context).getString(KEY_ENTRIES, "[]") ?: "[]"
    }

    @Synchronized
    fun clear(context: Context) {
        preferences(context).edit().remove(KEY_ENTRIES).commit()
    }

    fun lastForceStopDetected(context: Context): Boolean {
        return preferences(context).getBoolean(KEY_LAST_FORCE_STOP, false)
    }

    fun clearForceStopBanner(context: Context) {
        preferences(context).edit().putBoolean(KEY_LAST_FORCE_STOP, false).commit()
    }

    /**
     * Records process startup provenance (including Android 15/16 wasForceStopped() and Android 11+ exit reason)
     * so field tests immediately distinguish OEM Recents-swipe force-stops from app logic bugs.
     */
    fun auditProcessStart(context: Context) {
        try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return
            var wasForceStopped = false
            var startReason = -1
            var exitReason = -1
            var exitDescription = ""

            if (Build.VERSION.SDK_INT >= 35) {
                val starts = am.getHistoricalProcessStartReasons(1)
                if (starts.isNotEmpty()) {
                    val info = starts[0]
                    wasForceStopped = info.wasForceStopped()
                    startReason = info.reason
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val exits = am.getHistoricalProcessExitReasons(context.packageName, 0, 1)
                if (exits.isNotEmpty()) {
                    val lastExit = exits[0]
                    exitReason = lastExit.reason
                    exitDescription = lastExit.description ?: ""
                }
            }

            if (wasForceStopped) {
                preferences(context).edit().putBoolean(KEY_LAST_FORCE_STOP, true).commit()
            }

            record(
                context = context,
                side = "system",
                stage = "PROCESS_START_AUDIT",
                outcome = if (wasForceStopped) "DROPPED" else "OK",
                reasonCode = if (wasForceStopped) "FORCE_STOPPED_PREVIOUSLY" else "NORMAL_START",
                message = if (wasForceStopped) {
                    "Android/OEM previously force-stopped Nudgr; background geofences & FCM were paused until relaunch"
                } else {
                    "Process started normally"
                },
                details = mapOf(
                    "wasForceStopped" to wasForceStopped,
                    "startReason" to startReason,
                    "lastExitReason" to exitReason,
                    "lastExitDescription" to exitDescription.take(120),
                    "sdkInt" to Build.VERSION.SDK_INT,
                    "manufacturer" to Build.MANUFACTURER,
                    "model" to Build.MODEL
                )
            )
        } catch (e: Exception) {
            Log.w(TAG, "auditProcessStart skipped: ${e.javaClass.simpleName}")
        }
    }
}

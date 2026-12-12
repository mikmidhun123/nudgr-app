package com.nudgr

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Owner-scoped, QA-namespaced native persistence for Phone A's armed sender Nudgrs,
 * inside-region exit hysteresis state, Play Services registration state, and offline arrival outbox.
 */
object NudgrGeofenceStore {
    private const val PREFS = "nudgr_sender_geofence"
    private const val KEY_OWNER_UID = "owner_uid"
    private const val KEY_NUDGES = "nudges_v1"
    private const val KEY_INSIDE = "inside_v1"
    private const val KEY_OUTBOX = "outbox_v1"
    private const val KEY_SIGNATURE = "registered_signature"
    private const val KEY_REGISTERED_IDS = "registered_ids_v1"
    private const val KEY_PLAY_REGISTERED = "play_registered"
    private const val KEY_ACTIVE_REGION_COUNT = "active_region_count"
    private const val KEY_LAST_ERROR = "last_error"
    private const val KEY_PI_TOKEN = "pi_token_v1"

    data class OutboxEntry(
        val uid: String,
        val nudgeId: String,
        val recipientUid: String,
        val recipientName: String,
        val triggerLabel: String,
        val title: String,
        val latitude: Double?,
        val longitude: Double?,
        val accuracy: Double?,
        val observedAtMs: Long,
        val triggerEventId: String
    )

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(
        if (BuildConfig.NUDGR_QA_BUILD) "${PREFS}_qa" else PREFS,
        Context.MODE_PRIVATE
    )

    @Synchronized
    fun getOwnerUid(context: Context): String? = prefs(context).getString(KEY_OWNER_UID, null)

    @Synchronized
    fun saveNudgesJson(context: Context, uid: String, nudgesJson: String) {
        val p = prefs(context)
        val previousOwner = p.getString(KEY_OWNER_UID, null)
        val editor = p.edit()
        if (previousOwner != null && previousOwner != uid) {
            // Account changed: purge previous owner's inside-regions, outbox, and signature.
            editor.remove(KEY_INSIDE)
                .remove(KEY_OUTBOX)
                .remove(KEY_SIGNATURE)
                .putBoolean(KEY_PLAY_REGISTERED, false)
                .putInt(KEY_ACTIVE_REGION_COUNT, 0)
        }
        editor.putString(KEY_OWNER_UID, uid)
            .putString(KEY_NUDGES, nudgesJson)
            .commit()
    }

    @Synchronized
    fun getNudges(context: Context, expectedUid: String): List<NudgrTriggerPolicy.NudgeSpec> {
        val p = prefs(context)
        if (p.getString(KEY_OWNER_UID, null) != expectedUid) return emptyList()
        val raw = p.getString(KEY_NUDGES, null) ?: return emptyList()
        return parseNudgesJson(raw, expectedUid)
    }

    fun parseNudgesJson(raw: String, expectedUid: String): List<NudgrTriggerPolicy.NudgeSpec> {
        val out = mutableListOf<NudgrTriggerPolicy.NudgeSpec>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id", "")
                val senderUid = obj.optString("senderUid", "")
                val recipientUid = obj.optString("recipientUid", "")
                val lat = obj.optDouble("triggerLatitude", Double.NaN)
                val lon = obj.optDouble("triggerLongitude", Double.NaN)
                val radiusKm = obj.optDouble("radiusKm", Double.NaN)
                if (id.isEmpty() || senderUid != expectedUid || recipientUid.isEmpty() ||
                    !lat.isFinite() || !lon.isFinite() || !radiusKm.isFinite()) continue

                val schedObj = obj.optJSONObject("schedule")
                val sched = schedObj?.let { s ->
                    val daysArr = s.optJSONArray("daysOfWeek")
                    val days = mutableListOf<Int>()
                    if (daysArr != null) {
                        for (d in 0 until daysArr.length()) {
                            days.add(daysArr.optInt(d))
                        }
                    }
                    val sh = if (s.has("startHour") && !s.isNull("startHour")) s.optInt("startHour")
                    else if (s.has("afterHour") && !s.isNull("afterHour")) s.optInt("afterHour")
                    else null
                    val sm = if (s.has("startMinute") && !s.isNull("startMinute")) s.optInt("startMinute")
                    else if (s.has("afterMinute") && !s.isNull("afterMinute")) s.optInt("afterMinute")
                    else 0
                    val eh = if (s.has("endHour") && !s.isNull("endHour")) s.optInt("endHour") else null
                    val em = if (s.has("endMinute") && !s.isNull("endMinute")) s.optInt("endMinute") else 59
                    NudgrTriggerPolicy.ScheduleSpec(
                        activeAfter = if (s.has("activeAfter") && !s.isNull("activeAfter")) s.optLong("activeAfter") else null,
                        expiresAt = if (s.has("expiresAt") && !s.isNull("expiresAt")) s.optLong("expiresAt") else null,
                        startHour = sh,
                        startMinute = sm,
                        endHour = eh,
                        endMinute = em,
                        daysOfWeek = days
                    )
                }

                out.add(
                    NudgrTriggerPolicy.NudgeSpec(
                        id = id,
                        senderUid = senderUid,
                        recipientUid = recipientUid,
                        recipientName = obj.optString("recipientName", "your connection").ifEmpty { "your connection" },
                        title = obj.optString("title", ""),
                        triggerLabel = obj.optString("triggerLabel", ""),
                        message = obj.optString("message", ""),
                        status = obj.optString("status", "active"),
                        enabled = if (obj.has("enabled") && !obj.isNull("enabled")) obj.optBoolean("enabled", true) else true,
                        disableMode = if (obj.has("disableMode") && !obj.isNull("disableMode")) obj.optString("disableMode") else null,
                        disabledUntil = if (obj.has("disabledUntil") && !obj.isNull("disabledUntil")) obj.optLong("disabledUntil") else null,
                        disabledUntilDate = if (obj.has("disabledUntilDate") && !obj.isNull("disabledUntilDate")) obj.optString("disabledUntilDate") else null,
                        repeatMode = obj.optString("repeatMode", "once").ifEmpty { "once" },
                        cooldownMinutes = if (obj.has("cooldownMinutes") && !obj.isNull("cooldownMinutes")) obj.optInt("cooldownMinutes") else null,
                        requireExitBeforeRetrigger = if (obj.has("requireExitBeforeRetrigger") && !obj.isNull("requireExitBeforeRetrigger")) obj.optBoolean("requireExitBeforeRetrigger", true) else true,
                        timezoneOffsetMinutes = if (obj.has("timezoneOffsetMinutes") && !obj.isNull("timezoneOffsetMinutes")) obj.optInt("timezoneOffsetMinutes") else null,
                        triggerLatitude = lat,
                        triggerLongitude = lon,
                        radiusKm = radiusKm,
                        lastTriggeredAtMs = extractEpochMs(obj.opt("lastTriggeredAt")),
                        triggeredAtMs = extractEpochMs(obj.opt("triggeredAt")),
                        lastTriggeredDate = if (obj.has("lastTriggeredDate") && !obj.isNull("lastTriggeredDate")) obj.optString("lastTriggeredDate") else null,
                        lastTriggeredDayIndex = if (obj.has("lastTriggeredDayIndex") && !obj.isNull("lastTriggeredDayIndex")) obj.optLong("lastTriggeredDayIndex") else null,
                        recipientHidden = obj.optBoolean("recipientHidden", false),
                        schedule = sched
                    )
                )
            }
        } catch (_: Exception) {}
        return out
    }

    private fun extractEpochMs(raw: Any?): Long? {
        return when (raw) {
            null, JSONObject.NULL -> null
            is Number -> raw.toLong()
            is JSONObject -> {
                val sec = when {
                    raw.has("seconds") -> raw.optLong("seconds")
                    raw.has("_seconds") -> raw.optLong("_seconds")
                    else -> return null
                }
                val nano = raw.optLong("nanoseconds", raw.optLong("_nanoseconds", 0L))
                sec * 1000L + nano / 1_000_000L
            }
            else -> null
        }
    }

    @Synchronized
    fun markLocalNudgeTriggered(
        context: Context,
        uid: String,
        nudgeId: String,
        newStatus: String,
        triggeredMs: Long,
        dateKey: String,
        dayIndex: Long
    ) {
        val p = prefs(context)
        if (p.getString(KEY_OWNER_UID, null) != uid) return
        val raw = p.getString(KEY_NUDGES, null) ?: return
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optString("id") == nudgeId) {
                    obj.put("status", newStatus)
                    obj.put("lastTriggeredAt", triggeredMs)
                    obj.put("lastTriggeredDate", dateKey)
                    obj.put("lastTriggeredDayIndex", dayIndex)
                    if (!obj.has("triggeredAt") || obj.isNull("triggeredAt")) {
                        obj.put("triggeredAt", triggeredMs)
                    }
                }
            }
            p.edit().putString(KEY_NUDGES, arr.toString()).commit()
        } catch (_: Exception) {}
    }

    @Synchronized
    fun getInsideRegions(context: Context, uid: String): MutableMap<String, Boolean> {
        val p = prefs(context)
        if (p.getString(KEY_OWNER_UID, null) != uid) return mutableMapOf()
        val raw = p.getString(KEY_INSIDE, null) ?: return mutableMapOf()
        val map = mutableMapOf<String, Boolean>()
        try {
            val obj = JSONObject(raw)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (obj.optBoolean(k, false)) map[k] = true
            }
        } catch (_: Exception) {}
        return map
    }

    @Synchronized
    fun saveInsideRegions(context: Context, uid: String, regions: Map<String, Boolean>) {
        val p = prefs(context)
        if (p.getString(KEY_OWNER_UID, null) != uid) return
        val obj = JSONObject()
        for ((k, v) in regions) {
            if (v) obj.put(k, true)
        }
        p.edit().putString(KEY_INSIDE, obj.toString()).commit()
    }

    @Synchronized
    fun setInsideRegion(context: Context, uid: String, nudgeId: String, inside: Boolean) {
        val current = getInsideRegions(context, uid)
        if (inside) current[nudgeId] = true else current.remove(nudgeId)
        saveInsideRegions(context, uid, current)
    }

    @Synchronized
    fun mergeLegacyInsideRegions(context: Context, uid: String, regionsJson: String?) {
        if (regionsJson.isNullOrBlank()) return
        try {
            val incoming = JSONObject(regionsJson)
            val current = getInsideRegions(context, uid)
            val keys = incoming.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                if (incoming.optBoolean(k, false)) current[k] = true
            }
            saveInsideRegions(context, uid, current)
        } catch (_: Exception) {}
    }

    @Synchronized
    fun queueOutbox(context: Context, entry: OutboxEntry) {
        val p = prefs(context)
        if (p.getString(KEY_OWNER_UID, null) != entry.uid) return
        val now = System.currentTimeMillis()
        val list = getOutbox(context, entry.uid)
            .filter { it.observedAtMs + NudgrTriggerPolicy.DELIVERY_TTL_MS > now }
            .toMutableList()
        val existingIdx = list.indexOfFirst { it.nudgeId == entry.nudgeId }
        if (existingIdx >= 0) {
            val prev = list[existingIdx]
            if (prev.latitude == null && entry.latitude != null) {
                list[existingIdx] = entry.copy(observedAtMs = prev.observedAtMs, triggerEventId = prev.triggerEventId)
            }
        } else {
            list.add(entry)
        }
        saveOutbox(context, entry.uid, list.takeLast(80))
    }

    @Synchronized
    fun getOutbox(context: Context, uid: String): List<OutboxEntry> {
        val p = prefs(context)
        if (p.getString(KEY_OWNER_UID, null) != uid) return emptyList()
        val raw = p.getString(KEY_OUTBOX, null) ?: return emptyList()
        val out = mutableListOf<OutboxEntry>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("uid") != uid) continue
                out.add(
                    OutboxEntry(
                        uid = uid,
                        nudgeId = o.optString("nudgeId"),
                        recipientUid = o.optString("recipientUid"),
                        recipientName = o.optString("recipientName", "your connection"),
                        triggerLabel = o.optString("triggerLabel", ""),
                        title = o.optString("title", ""),
                        latitude = if (o.has("latitude") && !o.isNull("latitude")) o.optDouble("latitude") else null,
                        longitude = if (o.has("longitude") && !o.isNull("longitude")) o.optDouble("longitude") else null,
                        accuracy = if (o.has("accuracy") && !o.isNull("accuracy")) o.optDouble("accuracy") else null,
                        observedAtMs = o.optLong("observedAtMs", 0L),
                        triggerEventId = o.optString("triggerEventId", "")
                    )
                )
            }
        } catch (_: Exception) {}
        return out
    }

    @Synchronized
    fun removeOutboxEntry(context: Context, uid: String, nudgeId: String, observedAtMs: Long? = null) {
        val remaining = getOutbox(context, uid).filterNot {
            it.nudgeId == nudgeId && (observedAtMs == null || it.observedAtMs == observedAtMs)
        }
        saveOutbox(context, uid, remaining)
    }

    @Synchronized
    private fun saveOutbox(context: Context, uid: String, entries: List<OutboxEntry>) {
        val p = prefs(context)
        if (p.getString(KEY_OWNER_UID, null) != uid) return
        val arr = JSONArray()
        for (e in entries) {
            arr.put(
                JSONObject().apply {
                    put("uid", e.uid)
                    put("nudgeId", e.nudgeId)
                    put("recipientUid", e.recipientUid)
                    put("recipientName", e.recipientName)
                    put("triggerLabel", e.triggerLabel)
                    put("title", e.title)
                    if (e.latitude != null) put("latitude", e.latitude) else put("latitude", JSONObject.NULL)
                    if (e.longitude != null) put("longitude", e.longitude) else put("longitude", JSONObject.NULL)
                    if (e.accuracy != null) put("accuracy", e.accuracy) else put("accuracy", JSONObject.NULL)
                    put("observedAtMs", e.observedAtMs)
                    put("triggerEventId", e.triggerEventId)
                }
            )
        }
        p.edit().putString(KEY_OUTBOX, arr.toString()).commit()
    }

    @Synchronized
    fun removeDeletedNudge(context: Context, nudgeId: String) {
        val p = prefs(context)
        val uid = p.getString(KEY_OWNER_UID, null) ?: return
        setInsideRegion(context, uid, nudgeId, false)
        removeOutboxEntry(context, uid, nudgeId, null)
        val raw = p.getString(KEY_NUDGES, null) ?: return
        try {
            val arr = JSONArray(raw)
            val next = JSONArray()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optString("id") != nudgeId) next.put(obj)
            }
            p.edit().putString(KEY_NUDGES, next.toString()).commit()
        } catch (_: Exception) {}
    }

    @Synchronized
    fun getOrCreatePendingIntentToken(context: Context): String {
        val p = prefs(context)
        val existing = p.getString(KEY_PI_TOKEN, null)
        if (!existing.isNullOrEmpty()) return existing
        val fresh = java.util.UUID.randomUUID().toString()
        p.edit().putString(KEY_PI_TOKEN, fresh).commit()
        return fresh
    }

    @Synchronized
    fun getRegisteredRequestIds(context: Context): Set<String> {
        val raw = prefs(context).getString(KEY_REGISTERED_IDS, null) ?: return emptySet()
        val out = mutableSetOf<String>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val id = arr.optString(i, "")
                if (id.isNotEmpty()) out.add(id)
            }
        } catch (_: Exception) {}
        return out
    }

    @Synchronized
    fun recordRegistrationState(
        context: Context,
        signature: String,
        playRegistered: Boolean,
        activeRegionCount: Int,
        lastError: String = "",
        requestIds: List<String> = emptyList()
    ) {
        val idsArr = JSONArray()
        requestIds.forEach { idsArr.put(it) }
        prefs(context).edit()
            .putString(KEY_SIGNATURE, signature)
            .putString(KEY_REGISTERED_IDS, idsArr.toString())
            .putBoolean(KEY_PLAY_REGISTERED, playRegistered)
            .putInt(KEY_ACTIVE_REGION_COUNT, activeRegionCount)
            .putString(KEY_LAST_ERROR, lastError)
            .commit()
    }

    @Synchronized
    fun getRegisteredSignature(context: Context): String = prefs(context).getString(KEY_SIGNATURE, "") ?: ""

    @Synchronized
    fun isPlayServicesRegistered(context: Context): Boolean = prefs(context).getBoolean(KEY_PLAY_REGISTERED, false)

    @Synchronized
    fun getActiveRegionCount(context: Context): Int = prefs(context).getInt(KEY_ACTIVE_REGION_COUNT, 0)

    @Synchronized
    fun getLastError(context: Context): String = prefs(context).getString(KEY_LAST_ERROR, "") ?: ""

    @Synchronized
    fun clearAll(context: Context) {
        val token = prefs(context).getString(KEY_PI_TOKEN, null)
        val editor = prefs(context).edit().clear()
        if (!token.isNullOrEmpty()) editor.putString(KEY_PI_TOKEN, token)
        editor.commit()
    }
}

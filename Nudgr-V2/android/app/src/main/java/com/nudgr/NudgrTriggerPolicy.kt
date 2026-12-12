package com.nudgr

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Pure Kotlin trigger eligibility, geometry, schedule, repeat, hysteresis, and deterministic ID policy.
 * Must stay 100% aligned with src/location/geoUtils.js, src/db/nudges.js, src/db/triggers.js,
 * and tests/fixtures/trigger-policy-golden.json.
 */
object NudgrTriggerPolicy {
    const val RADIUS_MIN_KM = 2.5
    const val RADIUS_MAX_KM = 10.0
    const val DEFAULT_COOLDOWN_MS = 30L * 60L * 1000L
    const val EXIT_HYSTERESIS_MIN_METERS = 200.0
    const val TRIGGER_BUCKET_MS = 60_000L
    const val DELIVERY_TTL_MS = 300_000L

    data class ScheduleSpec(
        val activeAfter: Long? = null,
        val expiresAt: Long? = null,
        val startHour: Int? = null,
        val startMinute: Int = 0,
        val endHour: Int? = null,
        val endMinute: Int = 59,
        val daysOfWeek: List<Int> = emptyList()
    )

    data class NudgeSpec(
        val id: String,
        val senderUid: String,
        val recipientUid: String,
        val recipientName: String = "your connection",
        val title: String = "",
        val triggerLabel: String = "",
        val message: String = "",
        val status: String = "active",
        val enabled: Boolean = true,
        val disableMode: String? = null,
        val disabledUntil: Long? = null,
        val disabledUntilDate: String? = null,
        val repeatMode: String = "once",
        val cooldownMinutes: Int? = null,
        val requireExitBeforeRetrigger: Boolean = true,
        val timezoneOffsetMinutes: Int? = null,
        val triggerLatitude: Double,
        val triggerLongitude: Double,
        val radiusKm: Double,
        val lastTriggeredAtMs: Long? = null,
        val triggeredAtMs: Long? = null,
        val lastTriggeredDate: String? = null,
        val lastTriggeredDayIndex: Long? = null,
        val recipientHidden: Boolean = false,
        val schedule: ScheduleSpec? = null
    )

    fun fnv1a64(str: String): String {
        var h1 = -0x7ee3623b // 0x811c9dc5u.toInt()
        var h2 = -0x61c88647 // 0x9e3779b9u.toInt()
        for (i in str.indices) {
            val ch = str[i].code
            h1 = (h1 xor ch) * 0x01000193
            h2 = (h2 xor (ch * 31)) * -0x7a143595 // 0x85ebca6bu.toInt()
        }
        val part1 = Integer.toUnsignedString(h1, 16).padStart(8, '0')
        val part2 = Integer.toUnsignedString(h2, 16).padStart(8, '0')
        return "$part1$part2"
    }

    /**
     * Episode/minute-bucketed deterministic trigger event ID.
     * Ensures OS geofence and foreground/follow-up checks inside the same 60s window converge on one ID.
     */
    fun generateTriggerEventId(nudgeId: String, enterTimeMs: Long): String {
        val bucket = Math.floorDiv(enterTimeMs, TRIGGER_BUCKET_MS)
        return "trig_${fnv1a64("$nudgeId:$bucket")}"
    }

    fun localDayIndex(nowMs: Long, tzOffsetMinutes: Int): Long {
        return Math.floorDiv(nowMs + tzOffsetMinutes.toLong() * 60_000L, 86_400_000L)
    }

    /**
     * Computes YYYY-MM-DD in the given UTC offset (minutes, e.g. +330 for IST, -300 for EST).
     * Uses Howard Hinnant's civil-from-days algorithm for exact proleptic Gregorian calendar dates.
     */
    fun localDateKey(nowMs: Long, tzOffsetMinutes: Int): String {
        val z = localDayIndex(nowMs, tzOffsetMinutes) + 719468L
        val era = if (z >= 0) z / 146097L else (z - 146096L) / 146097L
        val doe = z - era * 146097L
        val yoe = (doe - doe / 1460L + doe / 36524L - doe / 146096L) / 365L
        var y = yoe + era * 400L
        val doy = doe - (365L * yoe + yoe / 4L - yoe / 100L)
        val mp = (5L * doy + 2L) / 153L
        val d = doy - (153L * mp + 2L) / 5L + 1L
        val m = mp + (if (mp < 10L) 3L else -9L)
        if (m <= 2L) y += 1L
        return "%04d-%02d-%02d".format(java.util.Locale.US, y, m, d)
    }

    /**
     * Returns (dayOfWeek 0=Sun..6=Sat, hour 0..23, minute 0..59) for nowMs at tzOffsetMinutes.
     */
    fun localWallClock(nowMs: Long, tzOffsetMinutes: Int): Triple<Int, Int, Int> {
        val shiftedMs = nowMs + tzOffsetMinutes.toLong() * 60_000L
        val dayIdx = Math.floorDiv(shiftedMs, 86_400_000L)
        val msOfDay = Math.floorMod(shiftedMs, 86_400_000L)
        // 1970-01-01 (dayIdx=0) was Thursday (4)
        val dow = Math.floorMod(dayIdx + 4L, 7L).toInt()
        val totalMinutes = (msOfDay / 60_000L).toInt()
        val hour = totalMinutes / 60
        val minute = totalMinutes % 60
        return Triple(dow, hour, minute)
    }

    fun calculateDistanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        if (!lat1.isFinite() || !lon1.isFinite() || !lat2.isFinite() || !lon2.isFinite()) {
            return Double.POSITIVE_INFINITY
        }
        val r = 6_371_000.0
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2.0) * sin(dLat / 2.0) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) *
            sin(dLon / 2.0) * sin(dLon / 2.0)
        val c = 2.0 * atan2(sqrt(a), sqrt(1.0 - a))
        return r * c
    }

    fun isWithinRadiusWithTolerance(
        nudge: NudgeSpec,
        latitude: Double,
        longitude: Double,
        accuracyMeters: Double,
        isMatchingRegion: Boolean
    ): Boolean {
        val distance = calculateDistanceMeters(latitude, longitude, nudge.triggerLatitude, nudge.triggerLongitude)
        val radiusMeters = nudge.radiusKm * 1000.0
        val safeAcc = if (accuracyMeters.isFinite() && accuracyMeters > 0.0) accuracyMeters else 0.0
        val minTol = if (isMatchingRegion) 150.0 else 50.0
        // Cap GPS accuracy tolerance to at most 800m so wildly coarse cell-only fixes 5km away never false-fire.
        val tolerance = min(max(safeAcc, minTol), 800.0)
        return distance <= radiusMeters + tolerance
    }

    fun hasExitedRadiusWithHysteresis(
        nudge: NudgeSpec,
        latitude: Double,
        longitude: Double,
        accuracyMeters: Double
    ): Boolean {
        val distance = calculateDistanceMeters(latitude, longitude, nudge.triggerLatitude, nudge.triggerLongitude)
        val safeAcc = if (accuracyMeters.isFinite() && accuracyMeters > 0.0) accuracyMeters else 0.0
        val hysteresis = max(safeAcc, EXIT_HYSTERESIS_MIN_METERS)
        return distance > nudge.radiusKm * 1000.0 + hysteresis
    }

    fun isNudgeActive(nudge: NudgeSpec, nowMs: Long, tzOffsetMinutes: Int): Boolean {
        if (nudge.status == "cancelled") return false
        val repeatMode = nudge.repeatMode.ifEmpty { "once" }
        if (repeatMode == "once" && (nudge.status == "completed" || nudge.status == "triggered")) {
            return false
        }
        val expiresAt = nudge.schedule?.expiresAt
        if (expiresAt != null && expiresAt > 0L && nowMs >= expiresAt) {
            return false
        }
        if (!nudge.enabled && nudge.disableMode == "manual") {
            return false
        }
        if (nudge.disableMode == "today") {
            val todayStr = localDateKey(nowMs, tzOffsetMinutes)
            if (!nudge.disabledUntilDate.isNullOrEmpty() && nudge.disabledUntilDate == todayStr) {
                return false
            }
            if (nudge.disabledUntil != null && nowMs < nudge.disabledUntil) {
                return false
            }
            return true
        }
        return nudge.enabled
    }

    fun scheduleAllows(nudge: NudgeSpec, nowMs: Long, tzOffsetMinutes: Int): Boolean {
        val s = nudge.schedule ?: return true
        if (s.activeAfter != null && nowMs < s.activeAfter) return false
        if (s.expiresAt != null && s.expiresAt > 0L && nowMs >= s.expiresAt) return false

        val (dow, hour, minute) = localWallClock(nowMs, tzOffsetMinutes)
        var effectiveDow = dow
        if (s.startHour != null) {
            val currentMinutes = hour * 60 + minute
            val startMinutes = s.startHour * 60 + s.startMinute
            if (s.endHour != null) {
                val endMinutes = s.endHour * 60 + s.endMinute
                if (endMinutes >= startMinutes) {
                    if (currentMinutes < startMinutes || currentMinutes > endMinutes) return false
                } else {
                    if (currentMinutes < startMinutes && currentMinutes > endMinutes) return false
                    if (currentMinutes <= endMinutes) {
                        effectiveDow = (dow + 6) % 7
                    }
                }
            } else if (currentMinutes < startMinutes) {
                return false
            }
        }

        if (s.daysOfWeek.isNotEmpty() && !s.daysOfWeek.contains(effectiveDow)) {
            return false
        }
        return true
    }

    fun isCooldownActive(nudge: NudgeSpec, cooldownMs: Long, nowMs: Long): Boolean {
        val lastTrigger = nudge.lastTriggeredAtMs ?: nudge.triggeredAtMs ?: return false
        return nowMs - lastTrigger < cooldownMs
    }

    fun canTriggerByRepeatPolicy(
        nudge: NudgeSpec,
        nowMs: Long,
        tzOffsetMinutes: Int,
        insideZone: Boolean
    ): Boolean {
        if (nudge.status == "cancelled") return false
        val mode = nudge.repeatMode.ifEmpty { "once" }
        val effectiveTz = nudge.timezoneOffsetMinutes ?: tzOffsetMinutes

        if (mode == "once") {
            if (nudge.status in listOf("triggered", "completed", "cancelled")) return false
            return !isCooldownActive(nudge, DEFAULT_COOLDOWN_MS, nowMs)
        }

        if (mode == "once_per_day") {
            val todayStr = localDateKey(nowMs, tzOffsetMinutes)
            if (nudge.lastTriggeredDate == todayStr) return false
            val todayIdx = localDayIndex(nowMs, effectiveTz)
            if (nudge.lastTriggeredDayIndex != null && nudge.lastTriggeredDayIndex == todayIdx) return false
            if (nudge.lastTriggeredAtMs != null && localDateKey(nudge.lastTriggeredAtMs, tzOffsetMinutes) == todayStr) {
                return false
            }
            return true
        }

        if (mode == "multiple_per_day") {
            if (nudge.requireExitBeforeRetrigger && insideZone) return false
            val mins = if (nudge.cooldownMinutes != null && nudge.cooldownMinutes >= 5) {
                min(720, nudge.cooldownMinutes)
            } else {
                30
            }
            return !isCooldownActive(nudge, mins.toLong() * 60_000L, nowMs)
        }

        return !isCooldownActive(nudge, DEFAULT_COOLDOWN_MS, nowMs)
    }
}

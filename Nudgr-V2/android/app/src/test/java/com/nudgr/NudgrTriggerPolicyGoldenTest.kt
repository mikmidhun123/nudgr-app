package com.nudgr

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

class NudgrTriggerPolicyGoldenTest {

    /** Minimal dependency-free JSON parser so JVM unit tests run without external JSON libraries or Android stubs. */
    private class MiniJson(private val src: String) {
        private var pos = 0

        fun parse(): Any? {
            skipWs()
            return parseValue()
        }

        private fun skipWs() {
            while (pos < src.length && src[pos].isWhitespace()) pos++
        }

        private fun parseValue(): Any? {
            skipWs()
            return when (src[pos]) {
                '{' -> parseObj()
                '[' -> parseArr()
                '"' -> parseStr()
                't', 'f' -> parseBool()
                'n' -> { pos += 4; null }
                else -> parseNum()
            }
        }

        private fun parseObj(): Map<String, Any?> {
            pos++ // '{'
            val map = LinkedHashMap<String, Any?>()
            skipWs()
            if (src[pos] == '}') { pos++; return map }
            while (true) {
                skipWs()
                val k = parseStr()
                skipWs()
                check(src[pos++] == ':')
                map[k] = parseValue()
                skipWs()
                val ch = src[pos++]
                if (ch == '}') break
                check(ch == ',')
            }
            return map
        }

        private fun parseArr(): List<Any?> {
            pos++ // '['
            val list = ArrayList<Any?>()
            skipWs()
            if (src[pos] == ']') { pos++; return list }
            while (true) {
                list.add(parseValue())
                skipWs()
                val ch = src[pos++]
                if (ch == ']') break
                check(ch == ',')
            }
            return list
        }

        private fun parseStr(): String {
            check(src[pos++] == '"')
            val sb = StringBuilder()
            while (src[pos] != '"') {
                val ch = src[pos++]
                if (ch == '\\') {
                    when (val esc = src[pos++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            sb.append(src.substring(pos, pos + 4).toInt(16).toChar())
                            pos += 4
                        }
                    }
                } else {
                    sb.append(ch)
                }
            }
            pos++ // '"'
            return sb.toString()
        }

        private fun parseBool(): Boolean {
            return if (src.startsWith("true", pos)) {
                pos += 4; true
            } else {
                pos += 5; false
            }
        }

        private fun parseNum(): Number {
            val start = pos
            if (src[pos] == '-') pos++
            while (pos < src.length && (src[pos].isDigit() || src[pos] == '.' || src[pos] == 'e' || src[pos] == 'E' || src[pos] == '+' || src[pos] == '-')) {
                pos++
            }
            val token = src.substring(start, pos)
            return if (token.contains('.') || token.contains('e') || token.contains('E')) token.toDouble() else token.toLong()
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun loadGolden(): Map<String, Any?> {
        val candidates = listOf(
            File("../tests/fixtures/trigger-policy-golden.json"),
            File("../../tests/fixtures/trigger-policy-golden.json"),
            File("tests/fixtures/trigger-policy-golden.json")
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: error("Could not locate trigger-policy-golden.json from ${File(".").absolutePath}")
        return MiniJson(file.readText(Charsets.UTF_8)).parse() as Map<String, Any?>
    }

    @Suppress("UNCHECKED_CAST")
    private fun toNudgeSpec(map: Map<String, Any?>): NudgrTriggerPolicy.NudgeSpec {
        val schedMap = map["schedule"] as? Map<String, Any?>
        val schedule = schedMap?.let {
            NudgrTriggerPolicy.ScheduleSpec(
                activeAfter = (it["activeAfter"] as? Number)?.toLong(),
                expiresAt = (it["expiresAt"] as? Number)?.toLong(),
                startHour = (it["startHour"] as? Number)?.toInt(),
                startMinute = (it["startMinute"] as? Number)?.toInt() ?: 0,
                endHour = (it["endHour"] as? Number)?.toInt(),
                endMinute = (it["endMinute"] as? Number)?.toInt() ?: 59,
                daysOfWeek = (it["daysOfWeek"] as? List<Number>)?.map { d -> d.toInt() } ?: emptyList()
            )
        }
        return NudgrTriggerPolicy.NudgeSpec(
            id = map["id"] as String,
            senderUid = map["senderUid"] as String,
            recipientUid = map["recipientUid"] as String,
            status = (map["status"] as? String) ?: "active",
            enabled = (map["enabled"] as? Boolean) ?: true,
            disableMode = map["disableMode"] as? String,
            disabledUntil = (map["disabledUntil"] as? Number)?.toLong(),
            disabledUntilDate = map["disabledUntilDate"] as? String,
            repeatMode = (map["repeatMode"] as? String) ?: "once",
            cooldownMinutes = (map["cooldownMinutes"] as? Number)?.toInt(),
            requireExitBeforeRetrigger = (map["requireExitBeforeRetrigger"] as? Boolean) ?: true,
            timezoneOffsetMinutes = (map["timezoneOffsetMinutes"] as? Number)?.toInt(),
            triggerLatitude = (map["triggerLatitude"] as Number).toDouble(),
            triggerLongitude = (map["triggerLongitude"] as Number).toDouble(),
            radiusKm = (map["radiusKm"] as Number).toDouble(),
            lastTriggeredAtMs = (map["lastTriggeredAtMs"] as? Number)?.toLong(),
            lastTriggeredDate = map["lastTriggeredDate"] as? String,
            lastTriggeredDayIndex = (map["lastTriggeredDayIndex"] as? Number)?.toLong(),
            schedule = schedule
        )
    }

    @Test
    @Suppress("UNCHECKED_CAST")
    fun goldenVectorsMatchJavaScriptPolicyExactly() {
        val root = loadGolden()

        for (c in root["triggerIds"] as List<Map<String, Any?>>) {
            val name = c["name"] as String
            val actual = NudgrTriggerPolicy.generateTriggerEventId(
                c["nudgeId"] as String,
                (c["enterTimeMs"] as Number).toLong()
            )
            assertEquals(name, c["expected"] as String, actual)
        }

        for (c in root["calendar"] as List<Map<String, Any?>>) {
            val name = c["name"] as String
            val nowMs = (c["nowMs"] as Number).toLong()
            val tz = (c["tzOffsetMinutes"] as Number).toInt()
            assertEquals("$name: dayIndex", (c["expectedDayIndex"] as Number).toLong(), NudgrTriggerPolicy.localDayIndex(nowMs, tz))
            assertEquals("$name: dateKey", c["expectedDateKey"] as String, NudgrTriggerPolicy.localDateKey(nowMs, tz))
        }

        for (c in root["geometry"] as List<Map<String, Any?>>) {
            val name = c["name"] as String
            val nudge = toNudgeSpec(c["nudge"] as Map<String, Any?>)
            val lat = (c["latitude"] as Number).toDouble()
            val lon = (c["longitude"] as Number).toDouble()
            val acc = (c["accuracyMeters"] as Number).toDouble()
            val matching = c["isMatchingRegion"] as Boolean
            assertEquals(
                "$name: insideWithTolerance",
                c["expectedInsideWithTolerance"] as Boolean,
                NudgrTriggerPolicy.isWithinRadiusWithTolerance(nudge, lat, lon, acc, matching)
            )
            assertEquals(
                "$name: exitedWithHysteresis",
                c["expectedExitedWithHysteresis"] as Boolean,
                NudgrTriggerPolicy.hasExitedRadiusWithHysteresis(nudge, lat, lon, acc)
            )
        }

        for (c in root["eligibility"] as List<Map<String, Any?>>) {
            val name = c["name"] as String
            val nudge = toNudgeSpec(c["nudge"] as Map<String, Any?>)
            val nowMs = (c["nowMs"] as Number).toLong()
            val tz = (c["tzOffsetMinutes"] as Number).toInt()
            val inside = c["insideZone"] as Boolean
            assertEquals("$name: active", c["expectedActive"] as Boolean, NudgrTriggerPolicy.isNudgeActive(nudge, nowMs, tz))
            assertEquals("$name: schedule", c["expectedScheduleAllows"] as Boolean, NudgrTriggerPolicy.scheduleAllows(nudge, nowMs, tz))
            assertEquals(
                "$name: repeat",
                c["expectedRepeatAllows"] as Boolean,
                NudgrTriggerPolicy.canTriggerByRepeatPolicy(nudge, nowMs, tz, inside)
            )
        }
    }
}

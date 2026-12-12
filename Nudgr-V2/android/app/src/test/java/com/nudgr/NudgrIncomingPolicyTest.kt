package com.nudgr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NudgrIncomingPolicyTest {
    @Test fun onlyTheSignedInRecipientCanReceiveAnUnexpiredIncoming() {
        val now = 2_000_000_000_000L
        assertTrue(NudgrIncomingPolicy.accepts("recipient", "recipient", now + 300_000, now))
        // Tolerates minor carrier/device clock lag (>30s up to 5m forward skew) without dropping valid alerts
        assertTrue(NudgrIncomingPolicy.accepts("recipient", "recipient", now + 345_000, now))
        assertFalse(NudgrIncomingPolicy.accepts("recipient", null, now + 300_000, now))
        assertEquals("AUTH_NULL", NudgrIncomingPolicy.evaluate("recipient", null, now + 300_000, now))
        assertFalse(NudgrIncomingPolicy.accepts("recipient", "another", now + 300_000, now))
        assertEquals("UID_MISMATCH", NudgrIncomingPolicy.evaluate("recipient", "another", now + 300_000, now))
        assertFalse(NudgrIncomingPolicy.accepts("recipient", "recipient", now, now))
        assertEquals("EXPIRED", NudgrIncomingPolicy.evaluate("recipient", "recipient", now, now))
        assertFalse(NudgrIncomingPolicy.accepts("recipient", "recipient", now + 86_400_000, now))
        assertEquals("EXCESSIVE_DEADLINE", NudgrIncomingPolicy.evaluate("recipient", "recipient", now + 86_400_000, now))
    }

    @Test fun incomingCallChannelMigratesFromV4ToV5() {
        assertEquals("nudgr_calls_v5", NudgrNotificationHelper.CHANNEL_ID)
        assertTrue(NudgrNotificationHelper.LEGACY_CALL_CHANNELS.contains("nudgr_calls_v4"))
    }
}

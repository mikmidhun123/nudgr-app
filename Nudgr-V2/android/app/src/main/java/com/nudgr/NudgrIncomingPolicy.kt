package com.nudgr

object NudgrIncomingPolicy {
    const val DELIVERY_TTL_MS = 300_000L
    // Allow up to 5 minutes of forward clock skew (DELIVERY_TTL_MS + 300_000L = 600_000L)
    // so minor carrier/device clock lag never suppresses a live alert, while still rejecting 24h+ bogus deadlines.
    const val MAX_FUTURE_WINDOW_MS = 600_000L

    fun evaluate(
        recipientUid: String?,
        currentUid: String?,
        expiresAt: Long,
        now: Long = System.currentTimeMillis()
    ): String {
        if (currentUid.isNullOrEmpty()) return "AUTH_NULL"
        if (recipientUid.isNullOrEmpty() || recipientUid != currentUid) return "UID_MISMATCH"
        if (expiresAt <= now) return "EXPIRED"
        if (expiresAt > now + MAX_FUTURE_WINDOW_MS) return "EXCESSIVE_DEADLINE"
        return "ACCEPT"
    }

    fun accepts(
        recipientUid: String?,
        currentUid: String?,
        expiresAt: Long,
        now: Long = System.currentTimeMillis()
    ): Boolean = evaluate(recipientUid, currentUid, expiresAt, now) == "ACCEPT"
}

package org.ed22.kiosk

import org.json.JSONObject

/**
 * House-tablet parent-phone sign-in (`holLogin`) and scoped `holLogout`: pure decisions, JVM-tested.
 * The custom token never appears here. Claim, the in-memory handoff and loginDone live in [HolLogin].
 */
object HolLoginPlan {
    const val TYPE = "holLogin"
    const val LOGOUT = "holLogout"
    const val FEATURE = "holLogin"
    const val CLAIM_URL = "https://us.ed22.org/project/hol/cloud/hol"

    const val MAX_AGE_MS = 120_000L
    const val MAX_FUTURE_MS = 60_000L
    const val TOKEN_TTL_MS = 120_000L
    const val RESULT_TIMEOUT_MS = 20_000L

    const val WHY_STALE = "stale"
    const val WHY_BUSY = "busy"
    const val WHY_VISITING = "visiting"
    const val WHY_HOUSE = "wrong house"
    const val WHY_VISIT = "visit"
    const val WHY_CLAIM = "claim"
    const val WHY_TIMEOUT = "timeout"
    const val WHY_LOGOUT = "logout"
    const val WHY_UNKNOWN = "unknown visit"
    const val WHY_IGNORED = "ignored"

    const val PHASE_CLAIMING = "claiming"
    const val PHASE_SIGNING = "signingIn"
    const val PHASE_DONE = "done"

    enum class Logout { END, IGNORE, REFUSE, CANCEL_LOGIN }

    fun accepts(holOn: Boolean, fromTopLevel: Boolean, type: String?): Boolean =
        holOn && fromTopLevel && type == TYPE

    fun loginId(raw: String?): String? =
        raw?.trim()?.takeIf { it.length in 16..64 && it.all { c -> c.isLetterOrDigit() || c == '-' || c == '_' } }

    fun stale(id: String?, nowMs: Long): Boolean {
        val sent = id?.toLongOrNull() ?: return true
        if (nowMs - sent > MAX_AGE_MS) return true
        if (sent - nowMs > MAX_FUTURE_MS) return true
        return false
    }

    /** Why a login must not start, or null. [visiting] with a blank reserve id is an unknown Quick Connect session. */
    fun refuseStart(
        visiting: Boolean,
        activeReserveId: String?,
        cameraBusy: Boolean,
        playOpen: Boolean,
        paused: Boolean,
        loginBusy: Boolean,
    ): String? = when {
        cameraBusy || playOpen || paused || loginBusy -> WHY_BUSY
        visiting && activeReserveId.isNullOrBlank() -> WHY_VISITING
        else -> null
    }

    /** After the claim: wrong house or an ended reservation never reaches the page. */
    fun refuseClaim(serviceId: String?, houseServiceId: String?, endsAtMs: Long, nowMs: Long): String? = when {
        houseServiceId.isNullOrBlank() || serviceId != houseServiceId -> WHY_HOUSE
        endsAtMs <= nowMs -> WHY_VISIT
        else -> null
    }

    /** Same reservation may sign in again (switch child / co-parent). A different one may not. */
    fun refuseVisit(visiting: Boolean, activeReserveId: String?, claimedReserveId: String?): String? = when {
        !visiting -> null
        activeReserveId.isNullOrBlank() || claimedReserveId.isNullOrBlank() -> WHY_VISITING
        activeReserveId != claimedReserveId -> WHY_VISITING
        else -> null
    }

    fun tokenExpired(claimedAt: Long, nowMs: Long): Boolean = nowMs - claimedAt >= TOKEN_TTL_MS

    /**
     * Scoped logout. A reserve id with no known active reservation is refused, so a newer family is not signed out.
     * A blank reserve id keeps the legacy "end the current visit" behavior.
     */
    fun logout(cmdReserveId: String?, visiting: Boolean, activeReserveId: String?, inFlightReserveId: String?): Logout {
        val want = cmdReserveId?.trim().orEmpty()
        if (want.isEmpty()) return Logout.END
        if (!inFlightReserveId.isNullOrBlank() && inFlightReserveId == want) return Logout.CANCEL_LOGIN
        if (!visiting) return Logout.IGNORE
        if (activeReserveId.isNullOrBlank()) return Logout.REFUSE
        if (activeReserveId != want) return Logout.IGNORE
        return Logout.END
    }

    /**
     * Delete `session` only when it belongs to the visit that ended, and no login is in flight
     * (a co-parent switch writes the new session before the old web session ends).
     */
    fun clearSession(
        loginInFlight: Boolean,
        endedLoginId: String?,
        endedReserveId: String?,
        sessionLoginId: String?,
        sessionReserveId: String?,
    ): Boolean {
        if (loginInFlight) return false
        if (!endedLoginId.isNullOrBlank()) return sessionLoginId == endedLoginId
        if (!endedReserveId.isNullOrBlank()) return sessionReserveId == endedReserveId
        // Legacy visit with no stored ids: clear a leftover session so the phone list can show available.
        return true
    }

    fun bridgeAllowed(isMainFrame: Boolean, url: String?): Boolean =
        isMainFrame && QuickSettingsPlan.isMobile(url)

    fun remote(id: String, ok: Boolean, why: String, phase: String, at: Long): Map<String, Any> =
        mapOf("id" to id, "ok" to ok, "why" to why, "phase" to phase, "at" to at)

    fun features(current: Collection<String>?): List<String> {
        val out = LinkedHashSet<String>()
        current?.forEach { if (it.isNotBlank()) out += it }
        out += FEATURE
        return out.toList()
    }

    fun parseClaim(body: JSONObject, loginId: String, commandId: String): Claim? {
        if (!body.optBoolean("ok")) return null
        val token = body.optString("customToken")
        val studentId = body.optString("studentId")
        val reserveId = body.optString("reserveId")
        val serviceId = body.optString("serviceId")
        val ends = (body.opt("endsAtMs") as? Number)?.toLong() ?: return null
        if (token.isBlank() || studentId.isBlank() || reserveId.isBlank() || serviceId.isBlank()) return null
        return Claim(token, studentId, reserveId, serviceId, ends, loginId, commandId)
    }

    data class Claim(
        val customToken: String,
        val studentId: String,
        val reserveId: String,
        val serviceId: String,
        val endsAtMs: Long,
        val loginId: String,
        val commandId: String,
    ) {
        fun pageJson(): JSONObject = JSONObject()
            .put("customToken", customToken)
            .put("studentId", studentId)
            .put("reserveId", reserveId)
            .put("serviceId", serviceId)
            .put("endsAtMs", endsAtMs)
            .put("loginId", loginId)
            .put("commandId", commandId)
    }
}

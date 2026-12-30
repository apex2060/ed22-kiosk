package org.ed22.kiosk

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.firebase.auth.FirebaseAuth
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

/**
 * House explorer `holLogin`: claim with the hol-device token, hold the custom token in memory only,
 * and hand it once to /mobile. The token is never logged, stored, or put in an event or URL.
 */
object HolLogin {
    private const val TAG = "HolLogin"
    private val main = Handler(Looper.getMainLooper())

    @Volatile var inFlight = false
        private set
    @Volatile var inFlightReserveId: String? = null
        private set

    private var pending: HolLoginPlan.Claim? = null
    private var claimedAt = 0L
    private var taken = false
    private var switchLogin = false
    private var cancelled = false
    private var cancelledLoginId: String? = null
    private var cancelledWasSwitch = false
    private var app: Context? = null
    private val listeners = mutableSetOf<(String) -> Unit>()

    private val expire = Runnable { failOpen(HolLoginPlan.WHY_TIMEOUT) }
    private val resultTimeout = Runnable { failOpen(HolLoginPlan.WHY_TIMEOUT) }

    fun listen(fn: (String) -> Unit) { listeners += fn }
    fun unlisten(fn: (String) -> Unit) { listeners -= fn }

    fun onCommand(ctx: Context, cmd: JSONObject) {
        val c = ctx.applicationContext
        app = c
        val id = RemoteCommands.id(cmd) ?: return
        val loginId = HolLoginPlan.loginId(cmd.optString("loginId"))
        val now = System.currentTimeMillis()
        if (HolLoginPlan.stale(id, now) || loginId == null) {
            refuse(c, id, loginId, if (loginId == null) HolLoginPlan.WHY_CLAIM else HolLoginPlan.WHY_STALE)
            return
        }
        val why = HolLoginPlan.refuseStart(
            visiting = HolVisit.visiting(c),
            activeReserveId = HolVisit.reserveId(c),
            cameraBusy = CameraPhoto.inProgress,
            playOpen = PlaySetup.isOpen(c),
            paused = Prefs.isMaintenance(c),
            loginBusy = inFlight,
        )
        if (why != null) {
            refuse(c, id, loginId, why)
            return
        }
        inFlight = true
        cancelled = false
        taken = false
        switchLogin = false
        inFlightReserveId = DeviceSync.sessionReserveId()
        currentLoginId = loginId
        currentCommandId = id
        report(id, true, "", HolLoginPlan.PHASE_CLAIMING)
        RingDevice.wakeScreen(c)
        if (!MainActivity.inForeground) DeviceSync.returnToKiosk(c, "house login")
        Thread({
            val claimed = runCatching { claim(c, loginId) }
            main.post { onClaimed(c, id, loginId, claimed) }
        }, "kiosk-hol-login").start()
    }

    /** One-shot. Returns the payload once, then drops the token from memory. */
    fun takeLogin(): JSONObject? {
        val claim = pending ?: return null
        if (taken || cancelled) return null
        if (HolLoginPlan.tokenExpired(claimedAt, System.currentTimeMillis())) {
            failOpen(HolLoginPlan.WHY_TIMEOUT)
            return null
        }
        taken = true
        pending = null
        main.removeCallbacks(expire)
        main.removeCallbacks(resultTimeout)
        main.postDelayed(resultTimeout, HolLoginPlan.RESULT_TIMEOUT_MS)
        report(claim.commandId, true, "", HolLoginPlan.PHASE_SIGNING)
        return claim.pageJson()
    }

    fun loginResult(loginId: String?, ok: Boolean, why: String?) {
        val c = app ?: return
        if (loginId != null && loginId == cancelledLoginId) {
            // A late success after cancel or timeout must not leave a fresh sign-in on the tablet.
            if (ok && !cancelledWasSwitch && HolVisit.visiting(c)) HolVisit.end(c, "login cancelled")
            return
        }
        val claimId = currentLoginId ?: return
        if (loginId != claimId || cancelled) return
        main.removeCallbacks(resultTimeout)
        if (ok) {
            HolVisit.rememberLogin(c, claimId, inFlightReserveId)
            finish(c, currentCommandId ?: return, claimId, true, "")
        } else {
            val wasSwitch = switchLogin
            finish(c, currentCommandId ?: return, claimId, false, why?.takeIf { it.isNotBlank() } ?: "sign-in")
            if (!wasSwitch) HolVisit.finishInterruptedEnd(c)
        }
    }

    /** Cancel the in-flight login, including during the claim. A late claim result is dropped. */
    fun cancelInFlight(why: String = HolLoginPlan.WHY_LOGOUT) {
        if (!inFlight) return
        cancelled = true
        cancelledLoginId = currentLoginId
        cancelledWasSwitch = switchLogin
        val took = taken
        val wasSwitch = switchLogin
        failOpen(why)
        val c = app ?: return
        if (took && !wasSwitch && HolVisit.visiting(c)) HolVisit.end(c, "login cancelled")
    }

    private var currentLoginId: String? = null
    private var currentCommandId: String? = null

    /** Report only this command. Leave any in-flight login, its token, and its timers alone. */
    private fun refuse(ctx: Context, commandId: String, loginId: String?, why: String) {
        report(commandId, false, why, HolLoginPlan.PHASE_DONE)
        if (!loginId.isNullOrBlank()) Thread({ runCatching { loginDone(ctx, loginId, false, why) } }, "kiosk-hol-login-done").start()
    }

    private fun onClaimed(ctx: Context, commandId: String, loginId: String, claimed: Result<JSONObject>) {
        if (cancelled || commandId != currentCommandId) return
        val body = claimed.getOrNull()
        if (body == null || !body.optBoolean("ok")) {
            finish(ctx, commandId, loginId, false, HolLoginPlan.claimWhy(body))
            return
        }
        val claim = HolLoginPlan.parseClaim(body, loginId, commandId)
        if (claim == null) {
            finish(ctx, commandId, loginId, false, HolLoginPlan.WHY_CLAIM)
            return
        }
        val bad = HolLoginPlan.refuseClaim(claim.serviceId, HolDevice.serviceId(ctx), claim.endsAtMs, System.currentTimeMillis())
            ?: HolLoginPlan.refuseVisit(HolVisit.visiting(ctx), HolVisit.reserveId(ctx), claim.reserveId)
        if (bad != null) {
            finish(ctx, commandId, loginId, false, bad)
            return
        }
        pending = claim
        claimedAt = System.currentTimeMillis()
        taken = false
        switchLogin = HolVisit.visiting(ctx) && HolVisit.reserveId(ctx) == claim.reserveId
        inFlightReserveId = claim.reserveId
        report(commandId, true, "", HolLoginPlan.PHASE_SIGNING)
        listeners.toList().forEach { runCatching { it(loginId) } }
        main.removeCallbacks(expire)
        main.postDelayed(expire, HolLoginPlan.TOKEN_TTL_MS)
    }

    private fun failOpen(why: String) {
        val c = app ?: return
        val commandId = currentCommandId ?: return
        val loginId = currentLoginId
        val took = taken
        val wasSwitch = switchLogin
        cancelled = true
        cancelledLoginId = loginId
        cancelledWasSwitch = wasSwitch
        finish(c, commandId, loginId, false, why)
        if (took && !wasSwitch && HolVisit.visiting(c)) HolVisit.end(c, "login cancelled")
        else HolVisit.finishInterruptedEnd(c)
    }

    private fun finish(ctx: Context, commandId: String, loginId: String?, ok: Boolean, why: String) {
        main.removeCallbacks(expire)
        main.removeCallbacks(resultTimeout)
        pending = null
        taken = false
        inFlight = false
        val reserve = inFlightReserveId
        inFlightReserveId = null
        currentLoginId = null
        currentCommandId = null
        report(commandId, ok, why, HolLoginPlan.PHASE_DONE)
        if (!loginId.isNullOrBlank()) Thread({ runCatching { loginDone(ctx, loginId, ok, why) } }, "kiosk-hol-login-done").start()
        if (ok && !reserve.isNullOrBlank()) HolVisit.rememberReserve(ctx, reserve)
        CameraPhoto.onVisitOrChildChanged()
    }

    private fun report(id: String, ok: Boolean, why: String, phase: String) {
        DeviceSync.reportHolLoginRemote(HolLoginPlan.remote(id, ok, why, phase, System.currentTimeMillis()))
    }

    private fun claim(ctx: Context, loginId: String): JSONObject {
        val jwt = deviceJwt() ?: throw IllegalStateException(HolLoginPlan.WHY_CLAIM)
        return post(JSONObject().put("action", "explorer.loginClaim").put("jwt", jwt).put("loginId", loginId))
    }

    private fun loginDone(ctx: Context, loginId: String, ok: Boolean, why: String) {
        val jwt = deviceJwt() ?: return
        val req = JSONObject().put("action", "explorer.loginDone").put("jwt", jwt).put("loginId", loginId).put("ok", ok)
        if (!ok && why.isNotBlank()) req.put("why", why)
        post(req)
    }

    private fun deviceJwt(): String? {
        val user = FirebaseAuth.getInstance().currentUser ?: return null
        if (!HolDevicePlan.isHolDeviceUid(user.uid)) return null
        return runCatching { Tasks.await(user.getIdToken(false), 15, TimeUnit.SECONDS).token }.getOrNull()
    }

    /** POST the HOL cloud action. The response body is parsed and never logged (it may hold the custom token). */
    private fun post(req: JSONObject): JSONObject {
        val conn = URL(HolLoginPlan.CLAIM_URL).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15_000
            conn.readTimeout = 20_000
            conn.useCaches = false
            conn.doOutput = true
            conn.requestMethod = "POST"
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            conn.outputStream.use { it.write(req.toString().toByteArray(Charsets.UTF_8)) }
            val text = (if (conn.responseCode in 200..299) conn.inputStream else conn.errorStream)
                ?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            return runCatching { JSONObject(text) }.getOrNull() ?: JSONObject().put("ok", false).put("error", HolLoginPlan.WHY_CLAIM)
        } catch (e: Exception) {
            Log.w(TAG, "hol login request failed: ${e.javaClass.simpleName}")
            return JSONObject().put("ok", false).put("error", HolLoginPlan.WHY_CLAIM)
        } finally {
            conn.disconnect()
        }
    }
}

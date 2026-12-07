package org.ed22.kiosk

import android.content.Context
import com.google.android.gms.tasks.Tasks
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.FirebaseFirestoreException
import com.google.firebase.firestore.Source
import java.util.concurrent.TimeUnit

/**
 * The Android side of [ProfilePinCheck]: the kiosk's own Firebase session reads its own `profile/{uid}.pin`
 * (rules: a uid may read profile/{uid}). Used by the bridge's `verifyParentPin` and the Parent Menu prompt; both share
 * one wrong-guess counter (apart from the Service PIN's). Blocking (Firestore read): never call on the main thread.
 * The PIN is never returned, logged or stored here.
 */
object ProfilePin {
    private val lock = Any()

    /** Serialized so parallel calls can't dodge the strike count. */
    fun verify(ctx: Context, typed: String?): AppBridgePlan.PinAnswer = synchronized(lock) {
        ProfilePinCheck.verify(typed, source, Attempts(ctx), System.currentTimeMillis())
    }

    private val source = object : ProfilePinCheck.Source {
        override fun uid(): String? = FirebaseAuth.getInstance().currentUser?.uid
        override fun read(uid: String): ProfilePinCheck.Read = try {
            val snap = Tasks.await(FirebaseFirestore.getInstance().collection("profile").document(uid).get(Source.SERVER), 10, TimeUnit.SECONDS)
            if (snap.exists() && snap.contains("pin")) ProfilePinCheck.Read.Pin(snap.get("pin")) else ProfilePinCheck.Read.None
        } catch (e: Exception) {
            val fe = (e.cause as? FirebaseFirestoreException) ?: (e as? FirebaseFirestoreException)
            if (fe?.code == FirebaseFirestoreException.Code.PERMISSION_DENIED) ProfilePinCheck.Read.None else ProfilePinCheck.Read.Error
        }
    }

    /** The profile PIN's wrong-guess counter (private prefs; file name kept from when only the bridge used it). */
    private class Attempts(ctx: Context) : ProfilePinCheck.Attempts {
        private val p = ctx.getSharedPreferences("bridge_pin_attempts", Context.MODE_PRIVATE)
        override fun lockedForMs(now: Long) = (p.getLong("locked_until", 0) - now).coerceAtLeast(0)
        override fun state() = PinStore.Attempts(p.getInt("failures", 0), p.getInt("lockouts", 0))
        override fun save(state: PinStore.Attempts, lockedUntil: Long) {
            val e = p.edit().putInt("failures", state.failures).putInt("lockouts", state.lockouts)
            if (lockedUntil > 0) e.putLong("locked_until", lockedUntil)
            e.commit()
        }
    }
}

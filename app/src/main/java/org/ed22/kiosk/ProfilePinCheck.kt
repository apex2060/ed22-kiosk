package org.ed22.kiosk

import java.security.MessageDigest

/**
 * `verifyParentPin`: is the typed PIN the signed-in parent's profile PIN (`profile/{uid}.pin`, project homeschool-express,
 * the PIN set in /me Personal Settings)? Pure (no Android): the kiosk's Firebase session, the profile read and the attempt
 * counter are passed in, so it is unit tested with fakes. The check stays inside the kiosk; the PIN is read only to compare,
 * held only in a local variable for the call, and never returned, logged or stored by this code.
 *
 *  - uid is the kiosk's own signed-in uid (the explorerAuth custom token is minted for the parent's uid), never a caller-sent one;
 *    firestore rules let a uid read its own profile/{uid}.
 *  - Answers: no_pin (nobody signed in, no profile doc / PIN, or the profile can't be read: the caller's own fallback),
 *    error (a PIN exists but couldn't be read now), locked, wrong, ok.
 *  - Wrong guesses are limited by [PinStore.step] (5 wrong in a row lock it 1, 2, 4, 8, max 15 min), kept in a counter of
 *    its own (not the Parent Menu's). A lockout in force answers `locked` before anything is read or compared.
 */
object ProfilePinCheck {
    sealed class Read {
        /** The profile doc's `pin` field as stored (a Number from /me, or a String). */
        class Pin(val raw: Any?) : Read()
        /** No such profile, no pin field, or the account may not read it. */
        object None : Read()
        /** Offline / timeout / any other failure. */
        object Error : Read()
    }

    interface Source {
        /** The kiosk's signed-in uid, or null when nobody is signed in. */
        fun uid(): String?
        fun read(uid: String): Read
    }

    interface Attempts {
        fun lockedForMs(now: Long): Long
        fun state(): PinStore.Attempts
        fun save(state: PinStore.Attempts, lockedUntil: Long)
    }

    /** The stored PIN as digits: a Number (leading zeros are lost on save, so padded back to 4) or a digit String; else null. */
    fun storedPin(raw: Any?): String? = when (raw) {
        is Number -> raw.toDouble().takeIf { it >= 0 && it == Math.floor(it) && it < 1e8 }?.toLong()?.toString()?.padStart(4, '0')
        is String -> raw.trim().takeIf { PinStore.PIN_REGEX.matches(it) }
        else -> null
    }

    /** Constant-time compare of the typed and stored digits. */
    fun matches(typed: String, stored: String): Boolean =
        MessageDigest.isEqual(typed.toByteArray(Charsets.UTF_8), stored.toByteArray(Charsets.UTF_8))

    fun verify(typedRaw: String?, source: Source, attempts: Attempts, now: Long): AppBridgePlan.PinAnswer {
        val uid = source.uid() ?: return AppBridgePlan.PinAnswer(AppBridgePlan.PIN_NONE)
        val locked = attempts.lockedForMs(now)
        if (locked > 0) return AppBridgePlan.PinAnswer(AppBridgePlan.PIN_LOCKED, locked)
        val stored = when (val r = source.read(uid)) {
            is Read.None -> return AppBridgePlan.PinAnswer(AppBridgePlan.PIN_NONE)
            is Read.Error -> return AppBridgePlan.PinAnswer(AppBridgePlan.PIN_ERROR)
            is Read.Pin -> storedPin(r.raw) ?: return AppBridgePlan.PinAnswer(AppBridgePlan.PIN_NONE)
        }
        // Nothing usable typed (empty, over the limit): wrong, no strike (a stray tap is not a guess).
        val typed = AppBridgePlan.pinInput(typedRaw) ?: return AppBridgePlan.PinAnswer(AppBridgePlan.PIN_WRONG)
        val s = PinStore.step(matches(typed, stored), attempts.state(), now)
        attempts.save(s.state, s.lockedUntil)
        return when (s.check) {
            PinStore.Check.OK -> AppBridgePlan.PinAnswer(AppBridgePlan.PIN_OK)
            PinStore.Check.WRONG -> AppBridgePlan.PinAnswer(AppBridgePlan.PIN_WRONG)
            PinStore.Check.LOCKED -> AppBridgePlan.PinAnswer(AppBridgePlan.PIN_LOCKED, (s.lockedUntil - now).coerceAtLeast(0))
        }
    }
}

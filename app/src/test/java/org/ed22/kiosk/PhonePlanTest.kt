package org.ed22.kiosk

import org.junit.Assert.*
import org.junit.Test

class PhonePlanTest {
    private val aosp = "com.android.dialer"
    private val pixel = "com.google.android.dialer"

    @Test fun noExtrasWithoutTelephony() {
        assertTrue(PhonePlan.lockTaskExtras(false, listOf(aosp), aosp, listOf(aosp)).isEmpty())
    }

    @Test fun noExtrasWhenNoPhoneAppIsAllowed() {
        assertTrue(PhonePlan.lockTaskExtras(true, emptyList(), aosp, listOf(aosp)).isEmpty())
        assertTrue(PhonePlan.lockTaskExtras(true, listOf("org.ed22.web22", "com.android.chrome"), aosp, listOf(aosp)).isEmpty())
    }

    @Test fun allowedDialerBringsTelecomPhoneAndInCallUi() {
        val x = PhonePlan.lockTaskExtras(true, listOf("org.ed22.web22", aosp), aosp, listOf(aosp))
        assertEquals(listOf("com.android.server.telecom", aosp), x)
    }

    @Test fun samsungInCallUiInAnotherPackageIsAdded() {
        val x = PhonePlan.lockTaskExtras(true, listOf("com.samsung.android.dialer"), "com.samsung.android.dialer", listOf("com.samsung.android.incallui"))
        assertTrue("com.samsung.android.incallui" in x)
        assertTrue("com.samsung.android.dialer" in x)
        assertTrue("com.android.server.telecom" in x)
    }

    @Test fun knownDialerCountsEvenIfTheSystemCannotBeAsked() {
        assertTrue(PhonePlan.phoneAllowed(true, listOf(pixel), PhonePlan.dialers(null, emptyList())))
        assertFalse(PhonePlan.phoneAllowed(true, listOf("org.ed22.text22"), PhonePlan.dialers(pixel, emptyList())))
    }

    @Test fun settingsAndPlayServicesNeverJoin() {
        val x = PhonePlan.lockTaskExtras(true, listOf(aosp), "com.android.settings", listOf("com.google.android.gms", aosp))
        assertTrue(x.none { it in EscapeGuard.ALWAYS_BLOCKED })
        assertTrue(aosp in x)
    }

    @Test fun bluetoothAndTheSystemPackageNeverJoin() {
        val x = PhonePlan.lockTaskExtras(true, listOf(aosp), aosp, listOf("android", "com.android.bluetooth", "com.android.systemui", aosp))
        assertEquals(listOf("com.android.server.telecom", aosp), x)
        assertFalse(PhonePlan.phoneAllowed(true, listOf("android"), PhonePlan.dialers("android", emptyList())))
    }

    @Test fun extrasHaveNoDuplicates() {
        val x = PhonePlan.lockTaskExtras(true, listOf(aosp), aosp, listOf(aosp, aosp))
        assertEquals(x.size, x.toSet().size)
    }

    @Test fun inCallScreenOnlyForRingingOrOffHookWhenAllowed() {
        assertFalse(PhonePlan.shouldShowInCall(0, true))
        assertTrue(PhonePlan.shouldShowInCall(1, true))
        assertTrue(PhonePlan.shouldShowInCall(2, true))
        assertFalse(PhonePlan.shouldShowInCall(1, false))
        assertFalse(PhonePlan.shouldShowInCall(2, false))
    }

    @Test fun telephonyAppNeverJoinsLockTask() {
        // com.android.phone exports RadioInfo, SIM PIN, FDN and call settings screens; it must not be allowlisted for calls.
        val x = PhonePlan.lockTaskExtras(true, listOf(aosp), aosp, listOf(aosp, "com.android.phone"))
        assertFalse("com.android.phone" in x)
        assertFalse("com.android.phone" in PhonePlan.lockTaskExtras(true, listOf("com.android.phone", aosp), null, emptyList()))
    }
}

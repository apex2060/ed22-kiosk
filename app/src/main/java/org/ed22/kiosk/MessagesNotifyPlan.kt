package org.ed22.kiosk

/**
 * When the kiosk (device owner) should grant [android.Manifest.permission.POST_NOTIFICATIONS]
 * to 22 Text. The status bar stays disabled; the grant is so notifications work if a parent
 * pauses the kiosk (the status bar comes back). Pure rules; [KioskPolicy] runs them.
 */
object MessagesNotifyPlan {
    const val PKG = SmsRolePlan.PKG

    /** SDK 33+ and 22 Text installed with its pinned cert ([SmsRolePlan.verified] == [SmsRolePlan.WHY_OK]). */
    fun shouldGrant(sdk: Int, verifyWhy: String): Boolean = sdk >= 33 && verifyWhy == SmsRolePlan.WHY_OK
}

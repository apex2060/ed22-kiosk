package org.ed22.kiosk

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MessagesNotifyPlanTest {
    @Test fun grantsOnlyWhenVerifiedOnSdk33() {
        assertTrue(MessagesNotifyPlan.shouldGrant(33, SmsRolePlan.WHY_OK))
        assertTrue(MessagesNotifyPlan.shouldGrant(34, SmsRolePlan.WHY_OK))
        assertFalse(MessagesNotifyPlan.shouldGrant(32, SmsRolePlan.WHY_OK))
        assertFalse(MessagesNotifyPlan.shouldGrant(33, SmsRolePlan.WHY_NOT_INSTALLED))
        assertFalse(MessagesNotifyPlan.shouldGrant(33, SmsRolePlan.WHY_UNVERIFIED))
        assertFalse(MessagesNotifyPlan.shouldGrant(33, SmsRolePlan.WHY_NOT_OWNER))
        assertEqualsPkg()
    }

    private fun assertEqualsPkg() {
        org.junit.Assert.assertEquals("org.ed22.text22", MessagesNotifyPlan.PKG)
        org.junit.Assert.assertEquals(SmsRolePlan.PKG, MessagesNotifyPlan.PKG)
    }
}

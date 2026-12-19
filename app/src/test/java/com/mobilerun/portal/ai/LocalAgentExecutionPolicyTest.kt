package com.mobilerun.portal.ai

import com.mobilerun.portal.taskprompt.PortalTaskTracking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalAgentExecutionPolicyTest {
    @Test
    fun cloudAndLocalTaskModesDoNotOverlap() {
        assertFalse(LocalAgentExecutionPolicy.canStartLocal(true, null))
        assertFalse(
            LocalAgentExecutionPolicy.canStartLocal(
                false,
                PortalTaskTracking.STATUS_RUNNING,
            ),
        )
        assertTrue(LocalAgentExecutionPolicy.canStartLocal(false, null))
        assertFalse(LocalAgentExecutionPolicy.canStartCloud(true))
        assertTrue(LocalAgentExecutionPolicy.canStartCloud(false))
    }
}

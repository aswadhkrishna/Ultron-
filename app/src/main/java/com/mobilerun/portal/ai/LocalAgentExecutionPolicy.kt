package com.mobilerun.portal.ai

import com.mobilerun.portal.taskprompt.PortalTaskTracking

object LocalAgentExecutionPolicy {
    fun canStartLocal(localAgentRunning: Boolean, cloudTaskStatus: String?): Boolean =
        !localAgentRunning && !PortalTaskTracking.isBlockingStatus(cloudTaskStatus)

    fun canStartCloud(localAgentRunning: Boolean): Boolean = !localAgentRunning
}

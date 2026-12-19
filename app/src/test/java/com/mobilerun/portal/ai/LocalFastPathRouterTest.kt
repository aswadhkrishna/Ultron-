package com.mobilerun.portal.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalFastPathRouterTest {
    private val apps = listOf(
        InstalledApp("com.instagram.android", "Instagram"),
        InstalledApp("com.android.settings", "Settings"),
    )

    @Test
    fun routesSingleStepNavigationAndCancelCommandsLocally() {
        assertEquals(FastPathRoute.Cancel, LocalFastPathRouter.route("stop", apps))
        assertEquals(FastPathRoute.Cancel, LocalFastPathRouter.route("Hey Ultron cancel", apps))

        val home = LocalFastPathRouter.route("go home", apps)
        assertTrue(home is FastPathRoute.Action && home.action == LocalAgentAction.Home)

        val back = LocalFastPathRouter.route("Hey Ultron, go back!", apps)
        assertTrue(back is FastPathRoute.Action && back.action == LocalAgentAction.Back)

        val scrollDown = LocalFastPathRouter.route("scroll down", apps)
        assertTrue(scrollDown is FastPathRoute.Action && scrollDown.action == LocalAgentAction.Scroll("DOWN"))

        val scrollLeft = LocalFastPathRouter.route("scroll left", apps)
        assertTrue(scrollLeft is FastPathRoute.Action && scrollLeft.action == LocalAgentAction.Scroll("LEFT"))
    }

    @Test
    fun routesSingleStepOpenAppAndSkipsMultiStepCommands() {
        val openIg = LocalFastPathRouter.route("Hey Ultron open Instagram", apps)
        assertTrue(openIg is FastPathRoute.Action)
        assertEquals(
            LocalAgentAction.OpenApp("Instagram", "com.instagram.android"),
            (openIg as FastPathRoute.Action).action,
        )

        val multiStep = LocalFastPathRouter.route("Open Instagram and search cats", apps)
        assertEquals(FastPathRoute.None, multiStep)
    }
}

package com.mobilerun.portal.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppLaunchResolverTest {
    private val installed = listOf(
        InstalledApp("com.instagram.android", "Instagram"),
        InstalledApp("com.android.settings", "Settings"),
        InstalledApp("com.google.android.youtube", "YouTube"),
        InstalledApp("com.example.notes", "Quick Notes"),
        InstalledApp("com.example.notespro", "Quick Notes Pro"),
    )

    @Test
    fun resolvesInstagramAndSettingsByNameAliasOrPackage() {
        assertEquals(
            AppResolution.Found(InstalledApp("com.instagram.android", "Instagram")),
            AppLaunchResolver.resolve("Instagram", installed),
        )
        assertEquals(
            AppResolution.Found(InstalledApp("com.instagram.android", "Instagram")),
            AppLaunchResolver.resolve("insta", installed),
        )
        assertEquals(
            AppResolution.Found(InstalledApp("com.instagram.android", "Instagram")),
            AppLaunchResolver.resolve("com.instagram.android", installed),
        )
        assertEquals(
            AppResolution.Found(InstalledApp("com.android.settings", "Settings")),
            AppLaunchResolver.resolve("settings", installed),
        )
    }

    @Test
    fun reportsNotInstalledAndAmbiguousAccurately() {
        val missing = AppLaunchResolver.resolve("Instagram", installed.filterNot { it.packageName == "com.instagram.android" })
        assertTrue(missing is AppResolution.NotInstalled)

        val ambiguous = AppLaunchResolver.resolve("Quick", installed)
        assertTrue(ambiguous is AppResolution.Ambiguous)
        assertEquals(2, (ambiguous as AppResolution.Ambiguous).candidates.size)
    }
}

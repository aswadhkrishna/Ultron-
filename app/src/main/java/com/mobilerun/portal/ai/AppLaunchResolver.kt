package com.mobilerun.portal.ai

/**
 * Installed launchable app descriptor obtained from Android PackageManager.
 */
data class InstalledApp(
    val packageName: String,
    val label: String,
)

sealed class AppResolution {
    data class Found(val app: InstalledApp) : AppResolution()
    data class Ambiguous(val query: String, val candidates: List<InstalledApp>) : AppResolution()
    data class NotInstalled(val query: String) : AppResolution()
}

/**
 * Pure-Kotlin resolver that maps user/LLM app names or package IDs to real
 * installed launchable apps. Never claims an uninstalled app is available.
 */
object AppLaunchResolver {
    private val commonAliases: Map<String, List<String>> = mapOf(
        "instagram" to listOf("com.instagram.android", "com.instagram.lite"),
        "insta" to listOf("com.instagram.android", "com.instagram.lite"),
        "ig" to listOf("com.instagram.android", "com.instagram.lite"),
        "settings" to listOf("com.android.settings"),
        "whatsapp" to listOf("com.whatsapp", "com.whatsapp.w4b"),
        "youtube" to listOf("com.google.android.youtube"),
        "chrome" to listOf("com.android.chrome"),
        "camera" to listOf("com.android.camera", "com.android.camera2", "com.google.android.GoogleCamera"),
        "telegram" to listOf("org.telegram.messenger", "org.telegram.plus"),
        "spotify" to listOf("com.spotify.music"),
        "gmail" to listOf("com.google.android.gm"),
        "maps" to listOf("com.google.android.apps.maps"),
        "play store" to listOf("com.android.vending"),
        "playstore" to listOf("com.android.vending"),
        "clock" to listOf("com.google.android.deskclock", "com.android.deskclock"),
        "calculator" to listOf("com.google.android.calculator", "com.android.calculator2"),
        "messages" to listOf("com.google.android.apps.messaging", "com.android.mms"),
        "phone" to listOf("com.google.android.dialer", "com.android.dialer"),
        "twitter" to listOf("com.twitter.android"),
        "x" to listOf("com.twitter.android"),
    )

    fun resolve(query: String, installedApps: List<InstalledApp>): AppResolution {
        val cleaned = query.trim()
        if (cleaned.isEmpty()) return AppResolution.NotInstalled(query)
        val lower = cleaned.lowercase()

        // 1. Exact package name match
        installedApps.firstOrNull { it.packageName.equals(cleaned, ignoreCase = true) }
            ?.let { return AppResolution.Found(it) }

        // 2. Exact label match (case-insensitive)
        val exactLabels = installedApps.filter { it.label.trim().equals(cleaned, ignoreCase = true) }
        if (exactLabels.size == 1) return AppResolution.Found(exactLabels.single())
        if (exactLabels.size > 1) return AppResolution.Ambiguous(cleaned, exactLabels)

        // 3. Known package alias match (only if actually installed!)
        val aliasPackages = commonAliases[lower].orEmpty()
        for (pkg in aliasPackages) {
            installedApps.firstOrNull { it.packageName.equals(pkg, ignoreCase = true) }
                ?.let { return AppResolution.Found(it) }
        }

        // 4. Label starts with query
        val prefixMatches = installedApps.filter { it.label.trim().lowercase().startsWith(lower) }
        if (prefixMatches.size == 1) return AppResolution.Found(prefixMatches.single())
        if (prefixMatches.size > 1) return AppResolution.Ambiguous(cleaned, prefixMatches.take(5))

        // 5. Substring match on label or package segment
        val containsMatches = installedApps.filter { app ->
            app.label.lowercase().contains(lower) ||
                app.packageName.lowercase().split('.').any { segment -> segment == lower }
        }
        if (containsMatches.size == 1) return AppResolution.Found(containsMatches.single())
        if (containsMatches.size > 1) return AppResolution.Ambiguous(cleaned, containsMatches.take(5))

        return AppResolution.NotInstalled(cleaned)
    }

    fun formatCompactAppList(installedApps: List<InstalledApp>, maxApps: Int = 60): String =
        installedApps
            .sortedBy { it.label.lowercase() }
            .take(maxApps)
            .joinToString(", ") { "${it.label}=${it.packageName}" }
}

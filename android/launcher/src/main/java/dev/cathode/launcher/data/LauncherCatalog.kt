package dev.cathode.launcher.data

import dev.cathode.launcher.model.CatalogItem
import dev.cathode.launcher.model.RawApp

object LauncherCatalog {
    const val LAUNCHER_PACKAGE = "dev.cathode.launcher"
    const val SETTINGS_PACKAGE = "com.android.tv.settings"
    const val SPOTIFY_PACKAGE = "com.spotify.tv.android"

    val DEPRIORITIZED_PACKAGES = setOf("com.spocky.projengmenu")
    val DEFAULT_PINNED_PACKAGES = listOf(
        "com.nuvio.tv",
        SPOTIFY_PACKAGE,
        "com.apple.atve.androidtv.appletv",
    )

    data class CatalogSnapshot(
        val favorites: List<CatalogItem>,
        val otherApps: List<CatalogItem>,
    )

    fun build(
        installedApps: List<RawApp>,
        pinnedPackages: List<String>,
        spotifyLabel: String = "Spotify",
    ): CatalogSnapshot {
        val byPackage = LinkedHashMap<String, RawApp>(installedApps.size)
        for (app in installedApps) {
            if (app.packageName == LAUNCHER_PACKAGE) continue
            if (!byPackage.containsKey(app.packageName)) {
                byPackage[app.packageName] = app
            }
        }

        val normalizedPins = ArrayList<String>(pinnedPackages.size)
        val pinnedSet = HashSet<String>(pinnedPackages.size)
        for (pkg in pinnedPackages) {
            if (pkg == LAUNCHER_PACKAGE || pkg.isBlank()) continue
            if (pinnedSet.add(pkg)) {
                normalizedPins.add(pkg)
            }
        }

        val favorites = ArrayList<CatalogItem>(normalizedPins.size)
        for (pkg in normalizedPins) {
            val installed = byPackage[pkg]
            if (installed != null) {
                favorites.add(
                    CatalogItem(
                        packageName = installed.packageName,
                        activityName = installed.activityName,
                        label = installed.label,
                        isInstalled = true,
                        isPinned = true,
                    ),
                )
            } else if (pkg == SPOTIFY_PACKAGE) {
                favorites.add(
                    CatalogItem(
                        packageName = SPOTIFY_PACKAGE,
                        activityName = null,
                        label = spotifyLabel,
                        isInstalled = false,
                        isPinned = true,
                    ),
                )
            }
        }

        val otherApps = byPackage.values
            .asSequence()
            .filter { app ->
                !pinnedSet.contains(app.packageName) && app.packageName != SETTINGS_PACKAGE
            }
            .sortedWith(
                compareBy<RawApp>(
                    { if (DEPRIORITIZED_PACKAGES.contains(it.packageName)) 1 else 0 },
                    { it.label.lowercase() },
                    { it.packageName },
                ),
            )
            .map { app ->
                CatalogItem(
                    packageName = app.packageName,
                    activityName = app.activityName,
                    label = app.label,
                    isInstalled = true,
                    isPinned = false,
                )
            }
            .toList()

        return CatalogSnapshot(favorites = favorites, otherApps = otherApps)
    }

    fun togglePin(packageName: String, currentPinned: List<String>): List<String> {
        val next = ArrayList<String>(currentPinned.size + 1)
        var removed = false
        for (pkg in currentPinned) {
            if (pkg == packageName) {
                removed = true
            } else if (pkg.isNotBlank() && !next.contains(pkg)) {
                next.add(pkg)
            }
        }
        if (!removed && packageName.isNotBlank() && packageName != LAUNCHER_PACKAGE) {
            next.add(packageName)
        }
        return next
    }
}

package dev.cathode.launcher

import dev.cathode.launcher.data.LauncherCatalog
import dev.cathode.launcher.model.RawApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LauncherCatalogTest {

    private fun sampleInstalled(includeSpotify: Boolean): List<RawApp> {
        val apps = mutableListOf(
            RawApp("dev.cathode.launcher", ".MainActivity", "Cathode Launcher"),
            RawApp("com.android.tv.settings", ".MainSettings", "Settings"),
            RawApp("com.spocky.projengmenu", ".ui.home.MainActivity", "Projectivy Launcher"),
            RawApp("com.stremio.one", "com.stremio.tv.MainActivity", "Stremio"),
            RawApp("com.limelight", ".PcView", "Moonlight"),
            RawApp("com.tailscale.ipn", ".MainActivity", "Tailscale"),
            RawApp("com.android.vending", ".TvMainActivity", "Play Store"),
            RawApp("dev.cathode.bridge", ".ui.SetupActivity", "Cathode Bridge"),
            RawApp("com.apple.atve.androidtv.appletv", ".MainActivity", "Apple TV"),
            RawApp("com.nuvio.tv", ".launcher.AppIconDefault", "Nuvio"),
        )
        if (includeSpotify) {
            apps.add(RawApp("com.spotify.tv.android", ".MainActivity", "Spotify"))
        }
        return apps
    }

    @Test
    fun defaultPinsKeepOrderWhenAllInstalled() {
        val snapshot = LauncherCatalog.build(
            installedApps = sampleInstalled(includeSpotify = true),
            pinnedPackages = LauncherCatalog.DEFAULT_PINNED_PACKAGES,
        )

        assertEquals(
            listOf("com.nuvio.tv", "com.spotify.tv.android", "com.apple.atve.androidtv.appletv"),
            snapshot.favorites.map { it.packageName },
        )
        assertTrue(snapshot.favorites.all { it.isInstalled && it.isPinned })
        assertEquals(
            listOf(
                "dev.cathode.bridge",
                "com.limelight",
                "com.android.vending",
                "com.stremio.one",
                "com.tailscale.ipn",
                "com.spocky.projengmenu",
            ),
            snapshot.otherApps.map { it.packageName },
        )
    }

    @Test
    fun missingSpotifyBecomesPlaceholderThenPromotesWhenInstalled() {
        val missingSnapshot = LauncherCatalog.build(
            installedApps = sampleInstalled(includeSpotify = false),
            pinnedPackages = LauncherCatalog.DEFAULT_PINNED_PACKAGES,
            spotifyLabel = "Spotify",
        )

        assertEquals(3, missingSnapshot.favorites.size)
        assertEquals("com.nuvio.tv", missingSnapshot.favorites[0].packageName)
        assertTrue(missingSnapshot.favorites[0].isInstalled)
        assertEquals("com.spotify.tv.android", missingSnapshot.favorites[1].packageName)
        assertFalse(missingSnapshot.favorites[1].isInstalled)
        assertEquals("Spotify", missingSnapshot.favorites[1].label)
        assertEquals("com.apple.atve.androidtv.appletv", missingSnapshot.favorites[2].packageName)
        assertTrue(missingSnapshot.favorites[2].isInstalled)

        val installedSnapshot = LauncherCatalog.build(
            installedApps = sampleInstalled(includeSpotify = true),
            pinnedPackages = LauncherCatalog.DEFAULT_PINNED_PACKAGES,
            spotifyLabel = "Spotify",
        )
        assertTrue(installedSnapshot.favorites[1].isInstalled)
        assertEquals(".MainActivity", installedSnapshot.favorites[1].activityName)
    }

    @Test
    fun togglePinRemovesAndAddsCleanly() {
        val withoutSpotify = LauncherCatalog.togglePin(
            "com.spotify.tv.android",
            LauncherCatalog.DEFAULT_PINNED_PACKAGES,
        )
        assertEquals(
            listOf("com.nuvio.tv", "com.apple.atve.androidtv.appletv"),
            withoutSpotify,
        )

        val missingWithoutPin = LauncherCatalog.build(
            installedApps = sampleInstalled(includeSpotify = false),
            pinnedPackages = withoutSpotify,
        )
        assertEquals(
            listOf("com.nuvio.tv", "com.apple.atve.androidtv.appletv"),
            missingWithoutPin.favorites.map { it.packageName },
        )

        val withStremio = LauncherCatalog.togglePin("com.stremio.one", withoutSpotify)
        assertEquals(
            listOf("com.nuvio.tv", "com.apple.atve.androidtv.appletv", "com.stremio.one"),
            withStremio,
        )
    }

    @Test
    fun excludesLauncherDeduplicatesSettingsAndDeprioritizesProjectivy() {
        val appsWithDup = sampleInstalled(includeSpotify = false) + listOf(
            RawApp("com.nuvio.tv", ".launcher.AppIconEmerald", "Nuvio Alt"),
        )
        val snapshot = LauncherCatalog.build(
            installedApps = appsWithDup,
            pinnedPackages = listOf("com.nuvio.tv"),
        )

        assertEquals(1, snapshot.favorites.size)
        assertEquals(".launcher.AppIconDefault", snapshot.favorites[0].activityName)
        assertFalse(snapshot.otherApps.any { it.packageName == "dev.cathode.launcher" })
        assertFalse(snapshot.otherApps.any { it.packageName == "com.android.tv.settings" })
        assertEquals("com.spocky.projengmenu", snapshot.otherApps.last().packageName)

        val pinnedSettings = LauncherCatalog.build(
            installedApps = sampleInstalled(includeSpotify = false),
            pinnedPackages = listOf("com.android.tv.settings"),
        )
        assertEquals(listOf("com.android.tv.settings"), pinnedSettings.favorites.map { it.packageName })
    }
}

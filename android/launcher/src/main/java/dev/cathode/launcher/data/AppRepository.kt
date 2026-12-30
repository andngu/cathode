package dev.cathode.launcher.data

import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.os.Build
import dev.cathode.launcher.model.AppTileModel
import dev.cathode.launcher.model.CatalogItem
import dev.cathode.launcher.model.RawApp
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.roundToInt

class AppRepository(
    context: Context,
    private val spotifyLabel: String,
) {
    private val appContext = context.applicationContext
    private val pm: PackageManager = appContext.packageManager
    private val density = appContext.resources.displayMetrics.density

    private val heroBannerW = (HERO_WIDTH_DP * density).roundToInt().coerceAtLeast(1)
    private val heroBannerH = (HERO_HEIGHT_DP * density).roundToInt().coerceAtLeast(1)
    private val compactBannerW = (COMPACT_WIDTH_DP * density).roundToInt().coerceAtLeast(1)
    private val compactBannerH = (COMPACT_HEIGHT_DP * density).roundToInt().coerceAtLeast(1)
    private val heroIconPx = (HERO_ICON_DP * density).roundToInt().coerceAtLeast(1)
    private val compactIconPx = (COMPACT_ICON_DP * density).roundToInt().coerceAtLeast(1)

    private val executor: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "cathode-launcher-loader").apply {
            isDaemon = true
            priority = Thread.NORM_PRIORITY - 1
        }
    }

    private data class ArtworkKey(
        val packageName: String,
        val activityName: String,
        val versionCode: Long,
        val isHero: Boolean,
    )

    private data class CachedArtwork(
        val bitmap: Bitmap?,
        val isWideBanner: Boolean,
        val accentColor: Int,
    )

    data class LoadedCatalog(
        val favorites: List<AppTileModel>,
        val otherApps: List<AppTileModel>,
        val appBadges: Map<String, Bitmap>,
        val appLabels: Map<String, String>,
        val fingerprint: Long,
    )

    private val artworkCache = ConcurrentHashMap<ArtworkKey, CachedArtwork>()
    private val badgeCache = ConcurrentHashMap<String, Bitmap>()

    @Volatile
    private var lastFingerprint: Long = Long.MIN_VALUE

    fun loadAsync(
        pinnedPackages: List<String>,
        force: Boolean,
        onLoaded: (LoadedCatalog) -> Unit,
    ) {
        executor.execute {
            val loaded = loadInternal(pinnedPackages, force) ?: return@execute
            onLoaded(loaded)
        }
    }

    fun shutdown() {
        executor.shutdownNow()
    }

    private fun loadInternal(pinnedPackages: List<String>, force: Boolean): LoadedCatalog? {
        val resolveByPkg = queryInstalledActivities(pinnedPackages)
        val rawApps = ArrayList<RawApp>(resolveByPkg.size)
        for ((pkg, info) in resolveByPkg) {
            val label = loadSafeLabel(info)
            rawApps.add(
                RawApp(
                    packageName = pkg,
                    activityName = info.activityInfo.name,
                    label = label,
                ),
            )
        }

        val fingerprint = computeFingerprint(rawApps, pinnedPackages)
        if (!force && fingerprint == lastFingerprint) {
            return null
        }

        val snapshot = LauncherCatalog.build(rawApps, pinnedPackages, spotifyLabel)
        val versionCache = HashMap<String, Long>(resolveByPkg.size)
        val favoriteModels = snapshot.favorites.map { item ->
            buildTileModel(item, resolveByPkg[item.packageName], versionCache, isHero = true)
        }
        val otherModels = snapshot.otherApps.map { item ->
            buildTileModel(item, resolveByPkg[item.packageName], versionCache, isHero = false)
        }
        val appBadges = HashMap<String, Bitmap>(resolveByPkg.size)
        val appLabels = HashMap<String, String>(resolveByPkg.size)
        val badgePx = (BADGE_ICON_DP * density).roundToInt().coerceAtLeast(1)
        for ((pkg, info) in resolveByPkg) {
            appLabels[pkg] = loadSafeLabel(info)
            val cachedBadge = badgeCache[pkg] ?: safeLoadIcon(info.activityInfo)?.let { icon ->
                renderFitBitmap(icon, badgePx, badgePx).also { badgeCache[pkg] = it }
            }
            if (cachedBadge != null) {
                appBadges[pkg] = cachedBadge
            }
        }

        lastFingerprint = fingerprint
        return LoadedCatalog(
            favorites = favoriteModels,
            otherApps = otherModels,
            appBadges = appBadges,
            appLabels = appLabels,
            fingerprint = fingerprint,
        )
    }

    private fun queryInstalledActivities(pinnedPackages: List<String>): LinkedHashMap<String, ResolveInfo> {
        val leanbackIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
        val leanbackResults = queryActivities(leanbackIntent)

        val result = LinkedHashMap<String, ResolveInfo>(leanbackResults.size + 2)
        for (info in leanbackResults) {
            val activityInfo = info.activityInfo ?: continue
            val pkg = activityInfo.packageName ?: continue
            if (pkg == LauncherCatalog.LAUNCHER_PACKAGE) continue
            if (!result.containsKey(pkg)) {
                result[pkg] = info
            }
        }

        for (pkg in pinnedPackages) {
            if (pkg == LauncherCatalog.LAUNCHER_PACKAGE || result.containsKey(pkg)) continue
            val launchIntent = pm.getLaunchIntentForPackage(pkg) ?: continue
            val fallback = queryActivities(launchIntent).firstOrNull() ?: continue
            result[pkg] = fallback
        }
        return result
    }

    @Suppress("DEPRECATION")
    private fun queryActivities(intent: Intent): List<ResolveInfo> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
        } else {
            pm.queryIntentActivities(intent, 0)
        }
    }

    @Suppress("DEPRECATION")
    private fun getVersionCode(packageName: String, versionCache: HashMap<String, Long>): Long {
        versionCache[packageName]?.let { return it }
        val code = try {
            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                pm.getPackageInfo(packageName, 0)
            }
            pkgInfo.longVersionCode
        } catch (_: PackageManager.NameNotFoundException) {
            0L
        }
        versionCache[packageName] = code
        return code
    }

    private fun loadSafeLabel(resolveInfo: ResolveInfo): String {
        val label = try {
            resolveInfo.loadLabel(pm)?.toString()?.trim()
        } catch (_: Exception) {
            null
        }
        return if (!label.isNullOrEmpty()) label else resolveInfo.activityInfo.packageName
    }

    private fun buildTileModel(
        item: CatalogItem,
        resolveInfo: ResolveInfo?,
        versionCache: HashMap<String, Long>,
        isHero: Boolean,
    ): AppTileModel {
        if (!item.isInstalled || resolveInfo == null) {
            val accent = if (item.packageName == LauncherCatalog.SPOTIFY_PACKAGE) {
                SPOTIFY_ACCENT
            } else {
                DEFAULT_ACCENT
            }
            return AppTileModel(
                item = item,
                artwork = null,
                isWideBanner = false,
                accentColor = accent,
            )
        }

        val activityInfo = resolveInfo.activityInfo
        val versionCode = getVersionCode(item.packageName, versionCache)
        val key = ArtworkKey(item.packageName, activityInfo.name, versionCode, isHero)
        val cached = artworkCache[key] ?: loadAndCacheArtwork(key, activityInfo, isHero)

        return AppTileModel(
            item = item,
            artwork = cached.bitmap,
            isWideBanner = cached.isWideBanner,
            accentColor = cached.accentColor,
        )
    }

    private fun loadAndCacheArtwork(
        key: ArtworkKey,
        activityInfo: ActivityInfo,
        isHero: Boolean,
    ): CachedArtwork {
        val banner = safeLoadBanner(activityInfo)
        val artwork = if (isWideDrawable(banner)) {
            val targetW = if (isHero) heroBannerW else compactBannerW
            val targetH = if (isHero) heroBannerH else compactBannerH
            val bitmap = renderCenterCropBitmap(banner!!, targetW, targetH)
            val accent = extractAccentColor(bitmap)
            CachedArtwork(bitmap = bitmap, isWideBanner = true, accentColor = accent)
        } else {
            val icon = safeLoadIcon(activityInfo)
            val targetPx = if (isHero) heroIconPx else compactIconPx
            val bitmap = icon?.let { renderFitBitmap(it, targetPx, targetPx) }
            val accent = bitmap?.let { extractAccentColor(it) } ?: DEFAULT_ACCENT
            CachedArtwork(bitmap = bitmap, isWideBanner = false, accentColor = accent)
        }

        artworkCache[key] = artwork
        return artwork
    }

    private fun safeLoadBanner(activityInfo: ActivityInfo): Drawable? {
        return try {
            activityInfo.loadBanner(pm) ?: activityInfo.applicationInfo.loadBanner(pm)
        } catch (_: Exception) {
            null
        }
    }

    private fun safeLoadIcon(activityInfo: ActivityInfo): Drawable? {
        return try {
            activityInfo.loadIcon(pm) ?: activityInfo.applicationInfo.loadIcon(pm)
        } catch (_: Exception) {
            null
        }
    }

    private fun isWideDrawable(drawable: Drawable?): Boolean {
        if (drawable == null) return false
        val w = drawable.intrinsicWidth
        val h = drawable.intrinsicHeight
        return w > 0 && h > 0 && (w.toFloat() / h.toFloat()) >= WIDE_ASPECT_THRESHOLD
    }

    private fun renderCenterCropBitmap(drawable: Drawable, targetW: Int, targetH: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val srcW = drawable.intrinsicWidth.toFloat()
        val srcH = drawable.intrinsicHeight.toFloat()
        val scale = max(targetW / srcW, targetH / srcH)
        val drawW = (srcW * scale).roundToInt()
        val drawH = (srcH * scale).roundToInt()
        val left = (targetW - drawW) / 2
        val top = (targetH - drawH) / 2
        drawable.setBounds(left, top, left + drawW, top + drawH)
        drawable.draw(canvas)
        return bitmap
    }

    private fun renderFitBitmap(drawable: Drawable, targetW: Int, targetH: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, targetW, targetH)
        drawable.draw(canvas)
        return bitmap
    }

    private fun extractAccentColor(bitmap: Bitmap): Int {
        val stepX = max(1, bitmap.width / SAMPLE_GRID)
        val stepY = max(1, bitmap.height / SAMPLE_GRID)
        var sumR = 0L
        var sumG = 0L
        var sumB = 0L
        var count = 0L
        val hsv = FloatArray(3)

        var y = stepY / 2
        while (y < bitmap.height) {
            var x = stepX / 2
            while (x < bitmap.width) {
                val pixel = bitmap.getPixel(x, y)
                if (Color.alpha(pixel) >= 180) {
                    Color.colorToHSV(pixel, hsv)
                    if (hsv[1] >= 0.22f && hsv[2] in 0.25f..0.95f) {
                        sumR += Color.red(pixel)
                        sumG += Color.green(pixel)
                        sumB += Color.blue(pixel)
                        count++
                    }
                }
                x += stepX
            }
            y += stepY
        }

        if (count == 0L) return DEFAULT_ACCENT
        val r = (sumR / count).toInt().coerceIn(0, 255)
        val g = (sumG / count).toInt().coerceIn(0, 255)
        val b = (sumB / count).toInt().coerceIn(0, 255)
        return Color.rgb(r, g, b)
    }

    private fun computeFingerprint(apps: List<RawApp>, pinnedPackages: List<String>): Long {
        var h = 1125899906842597L
        val sorted = apps.sortedBy { it.packageName }
        for (app in sorted) {
            h = 31L * h + app.packageName.hashCode()
            h = 31L * h + app.activityName.hashCode()
            h = 31L * h + app.label.hashCode()
        }
        h = 31L * h + 0x50494E53L
        for (pin in pinnedPackages) {
            h = 31L * h + pin.hashCode()
        }
        return h
    }

    companion object {
        const val HERO_WIDTH_DP = 272f
        const val HERO_HEIGHT_DP = 153f
        const val COMPACT_WIDTH_DP = 132f
        const val COMPACT_HEIGHT_DP = 74f
        private const val HERO_ICON_DP = 64f
        private const val COMPACT_ICON_DP = 36f
        private const val BADGE_ICON_DP = 22f
        private const val WIDE_ASPECT_THRESHOLD = 1.35f
        private const val SAMPLE_GRID = 16
        const val DEFAULT_ACCENT = 0xFF3B82F6.toInt()
        const val SPOTIFY_ACCENT = 0xFF1DB954.toInt()
    }
}

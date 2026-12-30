package dev.cathode.launcher

import android.app.Activity
import android.app.ActivityOptions
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.Space
import android.widget.TextClock
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import dev.cathode.launcher.data.AppRepository
import dev.cathode.launcher.data.LauncherCatalog
import dev.cathode.launcher.data.PinStore
import dev.cathode.launcher.model.AppTileModel
import dev.cathode.launcher.ui.AppTileView
import dev.cathode.launcher.ui.HeaderActionView
import kotlin.math.roundToInt

class MainActivity : Activity() {

    private lateinit var pinStore: PinStore
    private lateinit var repository: AppRepository
    private lateinit var favoritesHost: LinearLayout
    private lateinit var appsSectionLabel: TextView
    private lateinit var appsContainer: LinearLayout
    private lateinit var settingsButton: HeaderActionView

    private var pinnedPackages: List<String> = emptyList()
    private var focusedPackageName: String? = null
    private var focusedSettings: Boolean = false
    private var hasRenderedOnce: Boolean = false
    private var packageReceiverRegistered: Boolean = false
    private var backCallback: OnBackInvokedCallback? = null

    private val favoriteTileViews = ArrayList<AppTileView>()
    private val appRowTileViews = ArrayList<List<AppTileView>>()

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            requestReload(force = true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        pinStore = PinStore(this)
        pinnedPackages = pinStore.load()
        repository = AppRepository(this, getString(R.string.label_spotify))

        setContentView(buildRootLayout())
        registerBackSuppression()
        registerPackageReceiver()

        requestReload(force = true)
    }

    override fun onResume() {
        super.onResume()
        pinnedPackages = pinStore.load()
        requestReload(force = false)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    override fun onDestroy() {
        unregisterBackSuppression()
        if (packageReceiverRegistered) {
            try {
                unregisterReceiver(packageReceiver)
            } catch (_: IllegalArgumentException) {
            }
            packageReceiverRegistered = false
        }
        repository.shutdown()
        super.onDestroy()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK) {
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    @Suppress("OVERRIDE_DEPRECATION")
    override fun onBackPressed() {
        // Consume BACK on Home so pressing Back never exits or flickers.
    }

    private fun registerBackSuppression() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val callback = OnBackInvokedCallback {
                // Intentionally ignore BACK on Home.
            }
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                callback,
            )
            backCallback = callback
        }
    }

    private fun unregisterBackSuppression() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            backCallback?.let {
                onBackInvokedDispatcher.unregisterOnBackInvokedCallback(it)
            }
            backCallback = null
        }
    }

    private fun registerPackageReceiver() {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_PACKAGE_ADDED)
            addAction(Intent.ACTION_PACKAGE_REMOVED)
            addAction(Intent.ACTION_PACKAGE_REPLACED)
            addAction(Intent.ACTION_PACKAGE_CHANGED)
            addDataScheme("package")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(packageReceiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            registerReceiver(packageReceiver, filter)
        }
        packageReceiverRegistered = true
    }

    private fun buildRootLayout(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_BG)
            setPadding(dp(48), dp(28), dp(48), dp(22))
            clipChildren = false
            clipToPadding = false
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(44),
            )
        }

        val wordmark = TextView(this).apply {
            text = getString(R.string.wordmark)
            setTextColor(COLOR_WORDMARK)
            textSize = 14f
            letterSpacing = 0.24f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        header.addView(wordmark)

        header.addView(
            Space(this).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
            },
        )

        val clock = TextClock(this).apply {
            format12Hour = "h:mm a"
            format24Hour = "HH:mm"
            setTextColor(COLOR_CLOCK)
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setPadding(0, 0, dp(18), 0)
        }
        header.addView(clock)

        settingsButton = HeaderActionView(this, getString(R.string.action_settings)).apply {
            id = View.generateViewId()
            setOnClickListener { launchSettings() }
            setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus && hasRenderedOnce) {
                    focusedSettings = true
                    focusedPackageName = null
                }
            }
        }
        header.addView(settingsButton)
        root.addView(header)

        val favoritesLabel = createSectionLabel(getString(R.string.section_favorites)).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(24)
                bottomMargin = dp(10)
            }
        }
        root.addView(favoritesLabel)

        favoritesHost = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(AppRepository.HERO_HEIGHT_DP.toInt()),
            )
        }
        root.addView(favoritesHost)

        appsSectionLabel = createSectionLabel(getString(R.string.section_apps)).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(24)
                bottomMargin = dp(10)
            }
        }
        root.addView(appsSectionLabel)

        appsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        root.addView(appsContainer)

        root.addView(
            Space(this).apply {
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                layoutParams = LinearLayout.LayoutParams(1, 0, 1f)
            },
        )

        val hint = TextView(this).apply {
            text = getString(R.string.hint_controls)
            setTextColor(COLOR_HINT)
            textSize = 11.5f
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        root.addView(hint)

        return root
    }

    private fun createSectionLabel(label: String): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(COLOR_SECTION)
            textSize = 11f
            letterSpacing = 0.16f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
    }

    private fun requestReload(force: Boolean) {
        val snapshotPins = pinnedPackages
        repository.loadAsync(snapshotPins, force) { loaded ->
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                render(loaded)
            }
        }
    }

    private fun render(loaded: AppRepository.LoadedCatalog) {
        val restorePkg = focusedPackageName
        val restoreSettings = focusedSettings

        favoriteTileViews.clear()
        appRowTileViews.clear()
        favoritesHost.removeAllViews()
        appsContainer.removeAllViews()

        val heroW = dp(AppRepository.HERO_WIDTH_DP.toInt())
        val heroH = dp(AppRepository.HERO_HEIGHT_DP.toInt())
        val heroGap = dp(18)

        val favoritesRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            clipChildren = false
            clipToPadding = false
        }

        for ((index, model) in loaded.favorites.withIndex()) {
            val tile = createTile(model, AppTileView.Style.HERO)
            val lp = LinearLayout.LayoutParams(heroW, heroH).apply {
                if (index > 0) leftMargin = heroGap
            }
            favoritesRow.addView(tile, lp)
            favoriteTileViews.add(tile)
        }

        if (loaded.favorites.size > 3) {
            val scroller = HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled = false
                isSmoothScrollingEnabled = false
                overScrollMode = View.OVER_SCROLL_NEVER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    heroH,
                )
            }
            scroller.addView(
                favoritesRow,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    heroH,
                ),
            )
            favoritesHost.addView(scroller)
        } else {
            favoritesHost.addView(
                favoritesRow,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    heroH,
                ),
            )
        }

        val compactW = dp(AppRepository.COMPACT_WIDTH_DP.toInt())
        val compactH = dp(AppRepository.COMPACT_HEIGHT_DP.toInt())
        val compactGap = dp(12)
        val rowGap = dp(12)

        if (loaded.otherApps.isEmpty()) {
            appsSectionLabel.visibility = View.GONE
            appsContainer.visibility = View.GONE
        } else {
            appsSectionLabel.visibility = View.VISIBLE
            appsContainer.visibility = View.VISIBLE

            val chunks = loaded.otherApps.chunked(MAX_APPS_PER_ROW)
            for ((rowIndex, chunk) in chunks.withIndex()) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    clipChildren = false
                    clipToPadding = false
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        compactH,
                    ).apply {
                        if (rowIndex > 0) topMargin = rowGap
                    }
                }
                val viewsInRow = ArrayList<AppTileView>(chunk.size)
                for ((colIndex, model) in chunk.withIndex()) {
                    val tile = createTile(model, AppTileView.Style.COMPACT)
                    val lp = LinearLayout.LayoutParams(compactW, compactH).apply {
                        if (colIndex > 0) leftMargin = compactGap
                    }
                    row.addView(tile, lp)
                    viewsInRow.add(tile)
                }
                appsContainer.addView(row)
                appRowTileViews.add(viewsInRow)
            }
        }

        wireFocusNavigation()
        restoreFocus(restorePkg, restoreSettings)
        hasRenderedOnce = true
    }

    private fun createTile(model: AppTileModel, style: AppTileView.Style): AppTileView {
        return AppTileView(this, style).apply {
            id = View.generateViewId()
            bind(model)
            onLaunch = { clicked -> launchModel(clicked) }
            onTogglePin = { target -> togglePin(target.item.packageName) }
            setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) {
                    focusedPackageName = model.item.packageName
                    focusedSettings = false
                }
            }
        }
    }

    private fun wireFocusNavigation() {
        val firstFavId = favoriteTileViews.firstOrNull()?.id ?: View.NO_ID
        val firstRow = appRowTileViews.firstOrNull()
        val firstAppId = firstRow?.firstOrNull()?.id ?: View.NO_ID

        settingsButton.nextFocusDownId = when {
            firstFavId != View.NO_ID -> firstFavId
            firstAppId != View.NO_ID -> firstAppId
            else -> settingsButton.id
        }
        settingsButton.nextFocusUpId = settingsButton.id

        for ((index, favTile) in favoriteTileViews.withIndex()) {
            favTile.nextFocusUpId = settingsButton.id
            if (!firstRow.isNullOrEmpty()) {
                val targetCol = (index * 2).coerceAtMost(firstRow.lastIndex)
                favTile.nextFocusDownId = firstRow[targetCol].id
            } else {
                favTile.nextFocusDownId = favTile.id
            }
        }

        for ((rowIndex, row) in appRowTileViews.withIndex()) {
            val prevRow = if (rowIndex > 0) appRowTileViews[rowIndex - 1] else null
            val nextRow = if (rowIndex < appRowTileViews.lastIndex) appRowTileViews[rowIndex + 1] else null
            for ((colIndex, tile) in row.withIndex()) {
                tile.nextFocusUpId = when {
                    prevRow != null -> prevRow[colIndex.coerceAtMost(prevRow.lastIndex)].id
                    favoriteTileViews.isNotEmpty() -> {
                        favoriteTileViews[(colIndex / 2).coerceAtMost(favoriteTileViews.lastIndex)].id
                    }
                    else -> settingsButton.id
                }
                tile.nextFocusDownId = when {
                    nextRow != null -> nextRow[colIndex.coerceAtMost(nextRow.lastIndex)].id
                    else -> tile.id
                }
            }
        }
    }

    private fun restoreFocus(targetPkg: String?, targetSettings: Boolean) {
        if (targetSettings) {
            settingsButton.requestFocus()
            return
        }
        if (targetPkg != null) {
            for (tile in favoriteTileViews) {
                if (tile.boundPackageName() == targetPkg) {
                    tile.requestFocus()
                    return
                }
            }
            for (row in appRowTileViews) {
                for (tile in row) {
                    if (tile.boundPackageName() == targetPkg) {
                        tile.requestFocus()
                        return
                    }
                }
            }
        }
        val fallback = favoriteTileViews.firstOrNull()
            ?: appRowTileViews.firstOrNull()?.firstOrNull()
            ?: settingsButton
        if (!hasRenderedOnce || currentFocus == null) {
            fallback.requestFocus()
        } else {
            fallback.requestFocus()
        }
    }

    private fun togglePin(packageName: String) {
        val nextPins = LauncherCatalog.togglePin(packageName, pinnedPackages)
        pinnedPackages = nextPins
        focusedPackageName = packageName
        focusedSettings = false
        pinStore.save(nextPins)
        requestReload(force = true)
    }

    private fun launchModel(model: AppTileModel) {
        val pkg = model.item.packageName
        if (!model.item.isInstalled) {
            launchPlayStoreDetails(pkg)
            return
        }
        val intent = packageManager.getLeanbackLaunchIntentForPackage(pkg)
            ?: packageManager.getLaunchIntentForPackage(pkg)
            ?: return
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        startActivityInstant(intent)
    }

    private fun launchPlayStoreDetails(packageName: String) {
        val marketIntent = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$packageName")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (marketIntent.resolveActivity(packageManager) != null) {
            startActivityInstant(marketIntent)
            return
        }
        val storeIntent = packageManager.getLeanbackLaunchIntentForPackage(PLAY_STORE_PACKAGE)
            ?: packageManager.getLaunchIntentForPackage(PLAY_STORE_PACKAGE)
            ?: return
        storeIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        startActivityInstant(storeIntent)
    }

    private fun launchSettings() {
        val settingsIntent = Intent(Settings.ACTION_SETTINGS).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        }
        val target = if (settingsIntent.resolveActivity(packageManager) != null) {
            settingsIntent
        } else {
            packageManager.getLeanbackLaunchIntentForPackage(LauncherCatalog.SETTINGS_PACKAGE)
                ?.apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                }
        } ?: return
        startActivityInstant(target)
    }

    private fun startActivityInstant(intent: Intent) {
        val opts = ActivityOptions.makeCustomAnimation(this, 0, 0).toBundle()
        try {
            startActivity(intent, opts)
        } catch (_: Exception) {
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    companion object {
        private const val MAX_APPS_PER_ROW = 6
        private const val PLAY_STORE_PACKAGE = "com.android.vending"
        private const val COLOR_BG = 0xFF090B10.toInt()
        private const val COLOR_WORDMARK = 0xFF94A3B8.toInt()
        private const val COLOR_CLOCK = 0xFFE2E8F0.toInt()
        private const val COLOR_SECTION = 0xFF64748B.toInt()
        private const val COLOR_HINT = 0xFF475569.toInt()
    }
}

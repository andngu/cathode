package dev.cathode.launcher

import android.app.Activity
import android.app.ActivityOptions
import android.app.Dialog
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Space
import android.widget.TextClock
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import dev.cathode.launcher.data.AppRepository
import dev.cathode.launcher.data.FeedRepository
import dev.cathode.launcher.data.LauncherCatalog
import dev.cathode.launcher.data.LauncherResumeClient
import dev.cathode.launcher.data.PinStore
import dev.cathode.launcher.model.AppTileModel
import dev.cathode.launcher.model.CardFormatter
import dev.cathode.launcher.model.LauncherCard
import dev.cathode.launcher.model.LauncherFeed
import dev.cathode.launcher.ui.AppTileView
import dev.cathode.launcher.ui.HeaderActionView
import dev.cathode.launcher.ui.MediaCardView
import java.time.LocalDate
import kotlin.math.roundToInt

class MainActivity : Activity() {

    private sealed class FocusTarget {
        data object Settings : FocusTarget()
        data class ContinueCard(val id: String) : FocusTarget()
        data class CalendarCard(val id: String) : FocusTarget()
        data class AppTile(val packageName: String) : FocusTarget()
    }

    private lateinit var pinStore: PinStore
    private lateinit var repository: AppRepository
    private lateinit var feedRepository: FeedRepository

    private lateinit var verticalScroll: ScrollView
    private lateinit var settingsButton: HeaderActionView
    private lateinit var hintText: TextView

    private lateinit var continueSectionLabel: TextView
    private lateinit var continueScroll: HorizontalScrollView
    private lateinit var continueRow: LinearLayout

    private lateinit var favoritesSectionLabel: TextView
    private lateinit var favoritesScroll: HorizontalScrollView
    private lateinit var favoritesRow: LinearLayout

    private lateinit var calendarSectionLabel: TextView
    private lateinit var calendarScroll: HorizontalScrollView
    private lateinit var calendarRow: LinearLayout

    private lateinit var appsSectionLabel: TextView
    private lateinit var appsContainer: LinearLayout

    private var pinnedPackages: List<String> = emptyList()
    private var appBadges: Map<String, Bitmap> = emptyMap()
    private var appLabels: Map<String, String> = emptyMap()
    private var renderedFeed: LauncherFeed? = null
    private var focusTarget: FocusTarget? = null
    private var hasRenderedAppsOnce: Boolean = false
    private var appsDirty: Boolean = true
    private var lastAppsCheckElapsedMs: Long = 0L
    private var packageReceiverRegistered: Boolean = false
    private var backCallback: OnBackInvokedCallback? = null
    private var detailsDialog: Dialog? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val deferredResumeRefresh = Runnable {
        if (isDestroyed || isFinishing) return@Runnable
        val now = SystemClock.elapsedRealtime()
        if (appsDirty || now - lastAppsCheckElapsedMs >= APPS_STALE_CHECK_MS) {
            requestAppsReload(force = appsDirty)
        }
        requestFeedRefresh()
    }

    private val continueCardViews = ArrayList<MediaCardView>()
    private val favoriteTileViews = ArrayList<AppTileView>()
    private val calendarCardViews = ArrayList<MediaCardView>()
    private val appRowTileViews = ArrayList<List<AppTileView>>()
    private val mediaCardsByArtId = HashMap<String, MutableList<MediaCardView>>()

    private val packageReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            appsDirty = true
            requestAppsReload(force = true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        }

        pinStore = PinStore(this)
        pinnedPackages = pinStore.load()
        repository = AppRepository(this, getString(R.string.label_spotify))
        feedRepository = FeedRepository(this)

        setContentView(buildRootLayout())
        registerBackSuppression()
        registerPackageReceiver()

        requestAppsReload(force = true)
        requestFeedRefresh()
    }

    override fun onResume() {
        super.onResume()

        // Fast cached paint from memory with zero I/O, Binder IPC, or thread spawns on the first frame.
        val cachedFeed = feedRepository.memoryFeed()
        if (cachedFeed != null && cachedFeed != renderedFeed) {
            renderFeed(cachedFeed)
        }

        mainHandler.removeCallbacks(deferredResumeRefresh)
        if (hasRenderedAppsOnce) {
            window.decorView.postOnAnimation {
                mainHandler.postDelayed(deferredResumeRefresh, POST_FRAME_REFRESH_DELAY_MS)
            }
        }
    }

    override fun onPause() {
        mainHandler.removeCallbacks(deferredResumeRefresh)
        dismissDetailsDialog()
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(deferredResumeRefresh)
        dismissDetailsDialog()
        unregisterBackSuppression()
        if (packageReceiverRegistered) {
            try {
                unregisterReceiver(packageReceiver)
            } catch (_: IllegalArgumentException) {
            }
            packageReceiverRegistered = false
        }
        repository.shutdown()
        feedRepository.shutdown()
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
            // Rely on Theme.CathodeLauncher windowBackground to avoid full-screen double overdraw.
            setPadding(dp(48), dp(22), dp(48), dp(14))
            // Confine scrolling rows to the viewport between the fixed header and footer.
            clipChildren = true
            clipToPadding = false
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

        // Fixed Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(40),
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
                if (hasFocus && hasRenderedAppsOnce) {
                    focusTarget = FocusTarget.Settings
                    hintText.text = getString(R.string.hint_settings)
                }
            }
        }
        header.addView(settingsButton)
        root.addView(header)

        // Scrollable Content
        verticalScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
            clipChildren = false
            clipToPadding = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ).apply {
                topMargin = dp(8)
                bottomMargin = dp(6)
            }
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(0, dp(8), 0, dp(22))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }

        // Row 1: Continue Watching
        continueSectionLabel = createSectionLabel(getString(R.string.section_continue_watching)).apply {
            visibility = View.GONE
            layoutParams = sectionLabelParams(topMarginDp = 4)
        }
        content.addView(continueSectionLabel)

        continueRow = createHorizontalRow()
        continueScroll = createHorizontalScroller(continueRow, MediaCardView.CONTINUE_HEIGHT_DP).apply {
            visibility = View.GONE
        }
        content.addView(continueScroll)

        // Row 2: Pinned Apps
        favoritesSectionLabel = createSectionLabel(getString(R.string.section_favorites)).apply {
            layoutParams = sectionLabelParams(topMarginDp = 18)
        }
        content.addView(favoritesSectionLabel)

        favoritesRow = createHorizontalRow().apply {
            // Three pins plus the two gaps fit in the 864dp TV content area.
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        favoritesScroll = createHorizontalScroller(favoritesRow, AppRepository.HERO_HEIGHT_DP.toInt())
        content.addView(favoritesScroll)

        // Row 3: Release Calendar
        calendarSectionLabel = createSectionLabel(getString(R.string.section_release_calendar)).apply {
            visibility = View.GONE
            layoutParams = sectionLabelParams(topMarginDp = 18)
        }
        content.addView(calendarSectionLabel)

        calendarRow = createHorizontalRow()
        calendarScroll = createHorizontalScroller(calendarRow, MediaCardView.CALENDAR_HEIGHT_DP).apply {
            visibility = View.GONE
        }
        content.addView(calendarScroll)

        // Row 4: All Apps
        appsSectionLabel = createSectionLabel(getString(R.string.section_apps)).apply {
            layoutParams = sectionLabelParams(topMarginDp = 18)
        }
        content.addView(appsSectionLabel)

        appsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(4), dp(4), dp(4), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        content.addView(appsContainer)

        verticalScroll.addView(content)
        root.addView(verticalScroll)

        // Contextual Footer Hint
        hintText = TextView(this).apply {
            text = getString(R.string.hint_controls)
            setTextColor(COLOR_HINT)
            textSize = 11.5f
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        root.addView(hintText)

        return root
    }

    private fun sectionLabelParams(topMarginDp: Int): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            topMargin = dp(topMarginDp)
            bottomMargin = dp(6)
            leftMargin = dp(4)
        }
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

    private fun createHorizontalRow(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            clipChildren = false
            clipToPadding = false
            setPadding(dp(6), dp(6), dp(24), dp(6))
        }
    }

    private fun createHorizontalScroller(row: LinearLayout, itemHeightDp: Int): HorizontalScrollView {
        val totalHeight = dp(itemHeightDp + 12)
        return HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isSmoothScrollingEnabled = true
            overScrollMode = View.OVER_SCROLL_NEVER
            clipChildren = false
            clipToPadding = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                totalHeight,
            )
            addView(
                row,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    totalHeight,
                ),
            )
        }
    }

    private fun requestAppsReload(force: Boolean) {
        val snapshotPins = pinnedPackages
        appsDirty = false
        lastAppsCheckElapsedMs = SystemClock.elapsedRealtime()
        repository.loadAsync(snapshotPins, force) { loaded ->
            runOnUiThread {
                if (isDestroyed || isFinishing) return@runOnUiThread
                renderApps(loaded)
            }
        }
    }

    private fun requestFeedRefresh() {
        feedRepository.refreshAsync(
            onFeed = { feed ->
                runOnUiThread {
                    if (isDestroyed || isFinishing) return@runOnUiThread
                    renderFeed(feed)
                }
            },
            onArtwork = { artId, bitmap ->
                runOnUiThread {
                    if (isDestroyed || isFinishing) return@runOnUiThread
                    applyArtworkUpdate(artId, bitmap)
                }
            },
        )
    }

    private fun renderFeed(feed: LauncherFeed) {
        val restoreTarget = focusTarget
        val today = LocalDate.now()

        renderedFeed = feed
        continueCardViews.clear()
        calendarCardViews.clear()
        mediaCardsByArtId.clear()
        continueRow.removeAllViews()
        calendarRow.removeAllViews()

        // Row 1: Continue Watching
        if (feed.continueWatching.isEmpty()) {
            continueSectionLabel.visibility = View.GONE
            continueScroll.visibility = View.GONE
        } else {
            continueSectionLabel.visibility = View.VISIBLE
            continueScroll.visibility = View.VISIBLE
            val cardW = dp(MediaCardView.CONTINUE_WIDTH_DP)
            val cardH = dp(MediaCardView.CONTINUE_HEIGHT_DP)
            val gap = dp(16)
            for ((index, card) in feed.continueWatching.withIndex()) {
                val view = createMediaCard(
                    card = card,
                    style = MediaCardView.Style.CONTINUE_WATCHING,
                    scroller = continueScroll,
                    sectionLabel = continueSectionLabel,
                    today = today,
                )
                val lp = LinearLayout.LayoutParams(cardW, cardH).apply {
                    if (index > 0) leftMargin = gap
                }
                continueRow.addView(view, lp)
                continueCardViews.add(view)
                registerArtView(card.artId, view)
            }
        }

        // Row 3: Release Calendar
        if (feed.upcomingCalendar.isEmpty()) {
            calendarSectionLabel.visibility = View.GONE
            calendarScroll.visibility = View.GONE
        } else {
            calendarSectionLabel.visibility = View.VISIBLE
            calendarScroll.visibility = View.VISIBLE
            val cardW = dp(MediaCardView.CALENDAR_WIDTH_DP)
            val cardH = dp(MediaCardView.CALENDAR_HEIGHT_DP)
            val gap = dp(14)
            for ((index, card) in feed.upcomingCalendar.withIndex()) {
                val view = createMediaCard(
                    card = card,
                    style = MediaCardView.Style.CALENDAR,
                    scroller = calendarScroll,
                    sectionLabel = calendarSectionLabel,
                    today = today,
                )
                val lp = LinearLayout.LayoutParams(cardW, cardH).apply {
                    if (index > 0) leftMargin = gap
                }
                calendarRow.addView(view, lp)
                calendarCardViews.add(view)
                registerArtView(card.artId, view)
            }
        }

        wireFocusNavigation()
        if (hasRenderedAppsOnce) {
            restoreFocus(restoreTarget)
        }
    }

    private fun renderApps(loaded: AppRepository.LoadedCatalog) {
        val restoreTarget = focusTarget
        appBadges = loaded.appBadges
        appLabels = loaded.appLabels

        favoriteTileViews.clear()
        appRowTileViews.clear()
        favoritesRow.removeAllViews()
        appsContainer.removeAllViews()

        val heroW = dp(AppRepository.HERO_WIDTH_DP.toInt())
        val heroH = dp(AppRepository.HERO_HEIGHT_DP.toInt())
        val heroGap = dp(16)

        if (loaded.favorites.isEmpty()) {
            favoritesSectionLabel.visibility = View.GONE
            favoritesScroll.visibility = View.GONE
        } else {
            favoritesSectionLabel.visibility = View.VISIBLE
            favoritesScroll.visibility = View.VISIBLE
            for ((index, model) in loaded.favorites.withIndex()) {
                val tile = createTile(model, AppTileView.Style.HERO, favoritesScroll, favoritesSectionLabel)
                val lp = LinearLayout.LayoutParams(heroW, heroH).apply {
                    if (index > 0) leftMargin = heroGap
                }
                favoritesRow.addView(tile, lp)
                favoriteTileViews.add(tile)
            }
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
                    val tile = createTile(model, AppTileView.Style.COMPACT, null, appsSectionLabel)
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

        // Refresh corner app badges on already-rendered Continue Watching cards.
        for (cardView in continueCardViews) {
            val pkg = cardView.boundPackageName()
            cardView.setAppBadge(pkg?.let { appBadges[it] })
        }

        wireFocusNavigation()
        restoreFocus(restoreTarget)
        hasRenderedAppsOnce = true
    }

    private fun registerArtView(artId: String?, view: MediaCardView) {
        if (artId == null) return
        mediaCardsByArtId.getOrPut(artId) { ArrayList(2) }.add(view)
    }

    private fun applyArtworkUpdate(artId: String, bitmap: Bitmap) {
        val views = mediaCardsByArtId[artId] ?: return
        for (view in views) {
            view.setArtwork(bitmap)
        }
    }

    private fun createMediaCard(
        card: LauncherCard,
        style: MediaCardView.Style,
        scroller: HorizontalScrollView,
        sectionLabel: TextView,
        today: LocalDate,
    ): MediaCardView {
        val badge = if (style == MediaCardView.Style.CONTINUE_WATCHING) {
            card.packageName?.let { appBadges[it] }
        } else {
            null
        }
        return MediaCardView(this, style).apply {
            id = View.generateViewId()
            bind(
                newCard = card,
                initialArtwork = feedRepository.memoryBitmap(card.artId),
                badgeIcon = badge,
                today = today,
            )
            onSelect = { selected ->
                when (style) {
                    MediaCardView.Style.CONTINUE_WATCHING -> handleResumeCard(selected)
                    MediaCardView.Style.CALENDAR -> {
                        if (selected.available) {
                            handleResumeCard(selected)
                        } else {
                            showUpcomingDetailsDialog(selected)
                        }
                    }
                }
            }
            setOnFocusChangeListener { v, hasFocus ->
                if (hasFocus) {
                    focusTarget = when (style) {
                        MediaCardView.Style.CONTINUE_WATCHING -> FocusTarget.ContinueCard(card.id)
                        MediaCardView.Style.CALENDAR -> FocusTarget.CalendarCard(card.id)
                    }
                    hintText.text = when {
                        style == MediaCardView.Style.CONTINUE_WATCHING -> getString(R.string.hint_continue)
                        card.available -> getString(R.string.hint_calendar_available)
                        else -> getString(R.string.hint_calendar_upcoming)
                    }
                    scrollIntoView(v, scroller, sectionLabel)
                }
            }
        }
    }

    private fun createTile(
        model: AppTileModel,
        style: AppTileView.Style,
        scroller: HorizontalScrollView?,
        sectionLabel: TextView,
    ): AppTileView {
        return AppTileView(this, style).apply {
            id = View.generateViewId()
            bind(model)
            onLaunch = { clicked -> launchModel(clicked) }
            onTogglePin = { target -> togglePin(target.item.packageName) }
            setOnFocusChangeListener { v, hasFocus ->
                if (hasFocus) {
                    focusTarget = FocusTarget.AppTile(model.item.packageName)
                    hintText.text = getString(R.string.hint_controls)
                    scrollIntoView(v, scroller, sectionLabel)
                }
            }
        }
    }

    private fun scrollIntoView(
        view: View,
        horizontalScroller: HorizontalScrollView?,
        sectionLabel: TextView,
    ) {
        if (horizontalScroller != null) {
            horizontalScroller.post {
                val targetLeft = (view.left - dp(24)).coerceAtLeast(0)
                val targetRight = view.right + dp(24)
                val currentScroll = horizontalScroller.scrollX
                val visibleWidth = horizontalScroller.width
                if (visibleWidth > 0) {
                    if (view.left - dp(24) < currentScroll) {
                        horizontalScroller.smoothScrollTo(targetLeft, 0)
                    } else if (targetRight > currentScroll + visibleWidth) {
                        horizontalScroller.smoothScrollTo((targetRight - visibleWidth).coerceAtLeast(0), 0)
                    }
                }
            }
        }
        verticalScroll.post {
            val rowTop = sectionLabel.top - dp(8)
            val viewBottom = getRelativeTop(view, verticalScroll) + view.height + dp(18)
            val scrollY = verticalScroll.scrollY
            val viewportH = verticalScroll.height
            if (viewportH <= 0) return@post
            if (rowTop < scrollY) {
                verticalScroll.smoothScrollTo(0, rowTop.coerceAtLeast(0))
            } else if (viewBottom > scrollY + viewportH) {
                verticalScroll.smoothScrollTo(0, (viewBottom - viewportH).coerceAtLeast(0))
            }
        }
    }

    private fun getRelativeTop(view: View, ancestor: ViewGroup): Int {
        var top = view.top
        var parent = view.parent
        while (parent is View && parent !== ancestor) {
            top += parent.top
            parent = parent.parent
        }
        return top
    }

    private fun wireFocusNavigation() {
        val rows = ArrayList<List<View>>()
        if (continueCardViews.isNotEmpty()) rows.add(continueCardViews)
        if (favoriteTileViews.isNotEmpty()) rows.add(favoriteTileViews)
        if (calendarCardViews.isNotEmpty()) rows.add(calendarCardViews)
        rows.addAll(appRowTileViews)

        settingsButton.nextFocusUpId = settingsButton.id
        settingsButton.nextFocusLeftId = settingsButton.id
        settingsButton.nextFocusRightId = settingsButton.id
        settingsButton.nextFocusDownId = rows.firstOrNull()?.firstOrNull()?.id ?: settingsButton.id

        for ((rowIndex, row) in rows.withIndex()) {
            val prevRow = if (rowIndex > 0) rows[rowIndex - 1] else null
            val nextRow = if (rowIndex < rows.lastIndex) rows[rowIndex + 1] else null
            for ((colIndex, view) in row.withIndex()) {
                view.nextFocusLeftId = if (colIndex > 0) row[colIndex - 1].id else view.id
                view.nextFocusRightId = if (colIndex < row.lastIndex) row[colIndex + 1].id else view.id
                view.nextFocusUpId = if (prevRow != null) {
                    prevRow[mapColumn(colIndex, row.size, prevRow.size)].id
                } else {
                    settingsButton.id
                }
                view.nextFocusDownId = if (nextRow != null) {
                    nextRow[mapColumn(colIndex, row.size, nextRow.size)].id
                } else {
                    view.id
                }
            }
        }
    }

    private fun mapColumn(col: Int, fromSize: Int, toSize: Int): Int {
        if (fromSize <= 1 || toSize <= 1) return 0
        val ratio = col.toFloat() / (fromSize - 1).toFloat()
        return (ratio * (toSize - 1)).roundToInt().coerceIn(0, toSize - 1)
    }

    private fun restoreFocus(target: FocusTarget?) {
        when (target) {
            FocusTarget.Settings -> {
                settingsButton.requestFocus()
                return
            }
            is FocusTarget.ContinueCard -> {
                continueCardViews.firstOrNull { it.boundCard()?.id == target.id }?.let {
                    it.requestFocus()
                    return
                }
                continueCardViews.firstOrNull()?.let {
                    it.requestFocus()
                    return
                }
            }
            is FocusTarget.CalendarCard -> {
                calendarCardViews.firstOrNull { it.boundCard()?.id == target.id }?.let {
                    it.requestFocus()
                    return
                }
                calendarCardViews.firstOrNull()?.let {
                    it.requestFocus()
                    return
                }
            }
            is FocusTarget.AppTile -> {
                favoriteTileViews.firstOrNull { it.boundPackageName() == target.packageName }?.let {
                    it.requestFocus()
                    return
                }
                for (row in appRowTileViews) {
                    row.firstOrNull { it.boundPackageName() == target.packageName }?.let {
                        it.requestFocus()
                        return
                    }
                }
            }
            null -> Unit
        }

        val fallback: View = continueCardViews.firstOrNull()
            ?: favoriteTileViews.firstOrNull()
            ?: calendarCardViews.firstOrNull()
            ?: appRowTileViews.firstOrNull()?.firstOrNull()
            ?: settingsButton
        fallback.requestFocus()
    }

    private fun handleResumeCard(card: LauncherCard) {
        when (LauncherResumeClient.sendResume(this, card.id)) {
            LauncherResumeClient.Outcome.Sent -> Unit
            LauncherResumeClient.Outcome.BridgeUnavailable,
            LauncherResumeClient.Outcome.SignatureMismatch,
            LauncherResumeClient.Outcome.InvalidId,
            -> {
                // Safe fallback: open the app directly if installed (public feed never contains URIs).
                val pkg = card.packageName
                if (pkg != null && launchPackageIfInstalled(pkg)) {
                    return
                }
                Toast.makeText(this, R.string.toast_resume_unavailable, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showUpcomingDetailsDialog(card: LauncherCard) {
        dismissDetailsDialog()

        val dialog = Dialog(this).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
            setCanceledOnTouchOutside(true)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }

        val cardContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(COLOR_DIALOG_BG)
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), COLOR_DIALOG_BORDER)
            }
            clipToOutline = true
        }

        val art = feedRepository.memoryBitmap(card.artId)
        if (art != null && !art.isRecycled) {
            val imageView = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setImageBitmap(art)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(190),
                )
            }
            cardContainer.addView(imageView)
        }

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(20), dp(24), dp(22))
        }

        val pill = TextView(this).apply {
            text = CardFormatter.calendarPill(card)
            setTextColor(COLOR_DIALOG_PILL_TEXT)
            textSize = 11f
            letterSpacing = 0.08f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            background = GradientDrawable().apply {
                setColor(COLOR_DIALOG_PILL_BG)
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), COLOR_DIALOG_BORDER)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
        body.addView(pill)

        val titleView = TextView(this).apply {
            text = card.title
            setTextColor(COLOR_TITLE)
            textSize = 20f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(12)
            }
        }
        body.addView(titleView)

        val meta = CardFormatter.detailsMeta(card)
        if (meta.isNotEmpty()) {
            val metaView = TextView(this).apply {
                text = meta
                setTextColor(COLOR_SUBTITLE)
                textSize = 13f
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = dp(6)
                }
            }
            body.addView(metaView)
        }

        val fullDate = CardFormatter.fullReleaseDate(card)
        val statusView = TextView(this).apply {
            text = if (fullDate != null) {
                getString(R.string.dialog_available_on, fullDate)
            } else {
                getString(R.string.dialog_upcoming_fallback)
            }
            setTextColor(COLOR_MUTED)
            textSize = 12.5f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(10)
            }
        }
        body.addView(statusView)

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = dp(20)
            }
        }

        val pkg = card.packageName
        if (pkg != null && appLabels.containsKey(pkg)) {
            val appName = appLabels[pkg] ?: pkg
            val openBtn = createDialogButton(getString(R.string.dialog_open_app, appName)) {
                dialog.dismiss()
                launchPackageIfInstalled(pkg)
            }.apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    dp(38),
                ).apply {
                    rightMargin = dp(10)
                }
            }
            actions.addView(openBtn)
        }

        val closeBtn = createDialogButton(getString(R.string.dialog_close)) {
            dialog.dismiss()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(38),
            )
        }
        actions.addView(closeBtn)

        body.addView(actions)
        cardContainer.addView(body)

        dialog.setContentView(
            cardContainer,
            ViewGroup.LayoutParams(dp(440), ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        dialog.window?.setLayout(dp(440), ViewGroup.LayoutParams.WRAP_CONTENT)
        dialog.setOnDismissListener {
            if (detailsDialog === dialog) {
                detailsDialog = null
            }
        }
        detailsDialog = dialog
        dialog.show()
        closeBtn.requestFocus()
    }

    private fun createDialogButton(label: String, onClick: () -> Unit): Button {
        val idleBg = GradientDrawable().apply {
            setColor(COLOR_DIALOG_BTN_IDLE)
            cornerRadius = dp(10).toFloat()
            setStroke(dp(1), COLOR_DIALOG_BORDER)
        }
        val focusedBg = GradientDrawable().apply {
            setColor(COLOR_DIALOG_BTN_FOCUSED)
            cornerRadius = dp(10).toFloat()
            setStroke(dp(2), Color.WHITE)
        }
        val selector = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), focusedBg)
            addState(intArrayOf(android.R.attr.state_pressed), focusedBg)
            addState(intArrayOf(), idleBg)
        }
        return Button(this).apply {
            text = label
            isAllCaps = false
            setTextColor(COLOR_TITLE)
            textSize = 13f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            background = selector
            setPadding(dp(18), 0, dp(18), 0)
            isFocusable = true
            isFocusableInTouchMode = true
            setOnClickListener { onClick() }
        }
    }

    private fun dismissDetailsDialog() {
        detailsDialog?.let { dialog ->
            try {
                if (dialog.isShowing) {
                    dialog.dismiss()
                }
            } catch (_: IllegalArgumentException) {
            }
        }
        detailsDialog = null
    }

    private fun togglePin(packageName: String) {
        val nextPins = LauncherCatalog.togglePin(packageName, pinnedPackages)
        pinnedPackages = nextPins
        focusTarget = FocusTarget.AppTile(packageName)
        pinStore.save(nextPins)
        requestAppsReload(force = true)
    }

    private fun launchModel(model: AppTileModel) {
        val pkg = model.item.packageName
        if (!model.item.isInstalled) {
            launchPlayStoreDetails(pkg)
            return
        }
        launchPackageIfInstalled(pkg)
    }

    private fun launchPackageIfInstalled(pkg: String): Boolean {
        val intent = packageManager.getLeanbackLaunchIntentForPackage(pkg)
            ?: packageManager.getLaunchIntentForPackage(pkg)
            ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        startActivityInstant(intent)
        return true
    }

    private fun launchPlayStoreDetails(packageName: String) {
        val marketIntent = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$packageName")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (marketIntent.resolveActivity(packageManager) != null) {
            startActivityInstant(marketIntent)
            return
        }
        launchPackageIfInstalled(PLAY_STORE_PACKAGE)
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
        private const val POST_FRAME_REFRESH_DELAY_MS = 60L
        private const val APPS_STALE_CHECK_MS = 60_000L
        private const val PLAY_STORE_PACKAGE = "com.android.vending"
        private const val COLOR_WORDMARK = 0xFF94A3B8.toInt()
        private const val COLOR_CLOCK = 0xFFE2E8F0.toInt()
        private const val COLOR_SECTION = 0xFF64748B.toInt()
        private const val COLOR_HINT = 0xFF475569.toInt()
        private const val COLOR_TITLE = 0xFFF8FAFC.toInt()
        private const val COLOR_SUBTITLE = 0xFFCBD5E1.toInt()
        private const val COLOR_MUTED = 0xFF94A3B8.toInt()
        private const val COLOR_DIALOG_BG = 0xFF121722.toInt()
        private const val COLOR_DIALOG_BORDER = 0x33FFFFFF
        private const val COLOR_DIALOG_PILL_BG = 0xFF1E293B.toInt()
        private const val COLOR_DIALOG_PILL_TEXT = 0xFFE2E8F0.toInt()
        private const val COLOR_DIALOG_BTN_IDLE = 0xFF1E2534.toInt()
        private const val COLOR_DIALOG_BTN_FOCUSED = 0xFF2B364D.toInt()
    }
}

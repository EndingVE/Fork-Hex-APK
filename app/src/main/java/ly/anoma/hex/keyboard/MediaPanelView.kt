package ly.anoma.hex.keyboard

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicLong
import ly.anoma.hex.R
import ly.anoma.hex.media.GifCache
import ly.anoma.hex.media.GifItem
import ly.anoma.hex.media.GifPreferences
import ly.anoma.hex.media.GifProviderRouter
import ly.anoma.hex.media.GifSearchResult
import ly.anoma.hex.media.GifVariant
import ly.anoma.hex.typing.EmojiLexicon
import ly.anoma.hex.useInter
import kotlin.math.roundToInt

/**
 * Reusable media panel (Emojis + GIFs + inline search) instantiated once per [KeyboardView].
 * Toggles visibility with GONE/VISIBLE and collapses to ~2.5 rows during inline QWERTY search.
 */
@SuppressLint("ViewConstructor")
internal class MediaPanelView(
    context: Context,
    private val ime: HexKeyboard,
    private val host: KeyboardView,
    private var look: KeyboardLook,
) : FrameLayout(context) {

    enum class Tab { Emojis, Gifs }

    private val density = resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).roundToInt()
    private fun px(value: Float) = (value * density).roundToInt()
    private val landscape get() = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    private val fit get() = look.fit(context)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val mediaPool: ExecutorService = Executors.newFixedThreadPool(3) { runnable ->
        Thread(runnable, "Hex media").apply { isDaemon = true }
    }
    @Volatile private var destroyed = false

    private val gifPreferences = GifPreferences(context)
    private val gifRouter: GifProviderRouter by lazy { GifProviderRouter.fromPreferences(gifPreferences) }
    private val gifRequestSeq = AtomicLong(0L)
    private var activeTab = Tab.Emojis
    private var searchOpen = false
    private var currentQuery = ""
    private var pendingGifSearch: Runnable? = null

    private val searchBuffer = SearchBufferTarget(
        onQueryChanged = { query -> onSearchQueryChanged(query) },
        onSubmit = { query -> if (activeTab == Tab.Gifs) runGifQueryNow(query) },
    )

    // UI structure
    private val rootColumn = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val headerRow = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val switcherContainer = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val emojisTabFrame = FrameLayout(context)
    private val emojisTabLabel = TextView(context)
    private val emojisTabIndicator = View(context)
    private val gifsTabFrame = FrameLayout(context)
    private val gifsTabLabel = TextView(context)
    private val gifsTabIndicator = View(context)

    private val searchPill = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        visibility = GONE
    }
    private val searchPillIcon = ImageView(context)
    private val searchPillText = TextView(context)
    private val searchClearBtn = FrameLayout(context)
    private val searchClearIcon = ImageView(context)

    private val searchToggleBtn = FrameLayout(context)
    private val searchToggleIcon = ImageView(context)
    private val abcBtn = TextView(context)

    private val categoryBar = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val categoryViews = ArrayList<TextView>()
    private var activeCategoryIndex = 0

    private val contentHost = FrameLayout(context)
    private val emojiRecycler = RecyclerView(context)
    private val gifRecycler = RecyclerView(context)
    private val emptyNotice = TextView(context)
    private val attributionLabel = TextView(context)

    // Recents & emoji data
    private val recentsPrefs = context.getSharedPreferences("emoji_recents", Context.MODE_PRIVATE)
    private val emojiSpanCount get() = if (landscape) 12 else 8
    private val emojiLayoutManager = GridLayoutManager(context, emojiSpanCount)
    private val emojiItems = ArrayList<EmojiRowItem>()
    private val categoryStartPositions = HashMap<Int, Int>()
    private val emojiAdapter = EmojiGridAdapter()

    private val gifLayoutManager = GridLayoutManager(context, 2)
    private val gifItems = ArrayList<GifItem>()
    private val gifAdapter = GifGridAdapter()
    private var currentAttribution = ""
    private var lastGifLoadedQuery: String? = null
    private var gifHasLoadedOnce = false

    // Skin tone popup overlay inside MediaPanelView
    private var skinOverlay: FrameLayout? = null

    init {
        buildHeader()
        buildCategoryBar()
        buildContentArea()
        addView(rootColumn, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        applyLook(look)
        rebuildEmojiItems()
    }

    private fun buildHeader() {
        val headerH = px(KeyboardMetrics.MEDIA_HEADER * fit.strip)
        headerRow.setPadding(dp(8), 0, dp(8), 0)

        fun buildTab(frame: FrameLayout, label: TextView, indicator: View, titleRes: Int, tab: Tab) {
            label.apply {
                text = context.getString(titleRes)
                textSize = 14f * fit.stripGlyph
                useInter(600)
                includeFontPadding = false
                gravity = Gravity.CENTER
                maxLines = 1
            }
            frame.apply {
                isFocusable = true
                setPadding(dp(12), 0, dp(12), 0)
                setOnClickListener { selectTab(tab) }
                addView(label, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT, Gravity.CENTER))
                addView(
                    indicator,
                    LayoutParams(dp(24), maxOf(2, dp(2)), Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL),
                )
            }
        }
        buildTab(emojisTabFrame, emojisTabLabel, emojisTabIndicator, R.string.media_tab_emojis, Tab.Emojis)
        buildTab(gifsTabFrame, gifsTabLabel, gifsTabIndicator, R.string.media_tab_gifs, Tab.Gifs)
        switcherContainer.addView(emojisTabFrame, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, -1))
        switcherContainer.addView(gifsTabFrame, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, -1))
        headerRow.addView(switcherContainer, LinearLayout.LayoutParams(0, -1, 1f))

        searchPill.apply {
            setPadding(dp(10), dp(4), dp(6), dp(4))
            searchPillIcon.apply {
                setImageResource(R.drawable.ic_action_search)
                importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            addView(searchPillIcon, LinearLayout.LayoutParams(dp(16), dp(16)).apply { marginEnd = dp(8) })
            searchPillText.apply {
                textSize = 14f * fit.stripGlyph
                useInter(450)
                includeFontPadding = false
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.START
            }
            addView(searchPillText, LinearLayout.LayoutParams(0, -2, 1f))
            searchClearBtn.apply {
                contentDescription = context.getString(R.string.media_clear_search)
                isFocusable = true
                setOnClickListener {
                    if (currentQuery.isNotEmpty()) {
                        searchBuffer.clear()
                    } else {
                        setInlineSearch(false)
                    }
                }
                searchClearIcon.setImageResource(R.drawable.ic_cancel)
                addView(searchClearIcon, LayoutParams(dp(16), dp(16), Gravity.CENTER))
            }
            addView(searchClearBtn, LinearLayout.LayoutParams(dp(34), -1))
        }
        headerRow.addView(
            searchPill,
            LinearLayout.LayoutParams(0, px(30f * fit.strip), 1f).apply { marginEnd = dp(4) },
        )

        searchToggleBtn.apply {
            contentDescription = context.getString(R.string.media_search)
            isFocusable = true
            setOnClickListener { setInlineSearch(!searchOpen) }
            searchToggleIcon.setImageResource(R.drawable.ic_action_search)
            addView(searchToggleIcon, LayoutParams(dp(20), dp(20), Gravity.CENTER))
        }
        headerRow.addView(searchToggleBtn, LinearLayout.LayoutParams(dp(40), -1))

        abcBtn.apply {
            text = context.getString(R.string.keyboard_letters_label)
            contentDescription = context.getString(R.string.keyboard_letters)
            textSize = 14f * fit.stripGlyph
            useInter(600)
            includeFontPadding = false
            gravity = Gravity.CENTER
            setPadding(dp(10), 0, dp(10), 0)
            minimumWidth = dp(44)
            isFocusable = true
            setOnClickListener { host.closeEmoji(); ime.engine.letters() }
        }
        headerRow.addView(abcBtn, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, -1))
        rootColumn.addView(headerRow, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, headerH))
    }

    private fun buildCategoryBar() {
        val catH = px(KeyboardMetrics.MEDIA_CATEGORIES * fit.strip)
        categoryBar.setPadding(dp(6), 0, dp(6), 0)
        for ((index, cat) in EmojiCatalog.categories.withIndex()) {
            val tv = TextView(context).apply {
                text = cat.icon
                textSize = 16f * fit.stripGlyph
                includeFontPadding = false
                gravity = Gravity.CENTER
                isFocusable = true
                contentDescription = context.getString(cat.titleRes)
                setOnClickListener { jumpToCategory(index) }
            }
            categoryViews += tv
            categoryBar.addView(tv, LinearLayout.LayoutParams(0, -1, 1f))
        }
        rootColumn.addView(categoryBar, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, catH))
    }

    private fun buildContentArea() {
        emojiLayoutManager.spanSizeLookup = object : GridLayoutManager.SpanSizeLookup() {
            override fun getSpanSize(position: Int): Int {
                return if (emojiItems.getOrNull(position) is EmojiRowItem.Header) emojiSpanCount else 1
            }
        }
        emojiRecycler.apply {
            layoutManager = emojiLayoutManager
            adapter = emojiAdapter
            itemAnimator = null
            overScrollMode = OVER_SCROLL_NEVER
            setHasFixedSize(false)
            setPadding(dp(4), 0, dp(4), dp(4))
            clipToPadding = false
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                    if (searchOpen || activeTab != Tab.Emojis) return
                    val first = emojiLayoutManager.findFirstVisibleItemPosition()
                    if (first != RecyclerView.NO_POSITION) {
                        val catIdx = emojiItems.getOrNull(first)?.categoryIndex ?: return
                        if (catIdx != activeCategoryIndex) {
                            activeCategoryIndex = catIdx
                            paintCategoryBar()
                        }
                    }
                }
            })
        }

        gifRecycler.apply {
            layoutManager = gifLayoutManager
            adapter = gifAdapter
            itemAnimator = null
            overScrollMode = OVER_SCROLL_NEVER
            setPadding(dp(6), dp(2), dp(6), dp(4))
            clipToPadding = false
            visibility = GONE
        }

        emptyNotice.apply {
            gravity = Gravity.CENTER
            textSize = 13.5f * fit.glyph
            useInter(450)
            includeFontPadding = false
            setPadding(dp(20), dp(12), dp(20), dp(12))
            visibility = GONE
        }

        contentHost.addView(emojiRecycler, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        contentHost.addView(gifRecycler, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        contentHost.addView(emptyNotice, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        rootColumn.addView(contentHost, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))

        attributionLabel.apply {
            textSize = 10.5f * fit.glyph
            useInter(500)
            includeFontPadding = false
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(2), dp(10), dp(4))
            visibility = GONE
        }
        rootColumn.addView(attributionLabel, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    fun open(fullHeight: Int, searchRowHeight: Int) {
        this.fullHeightPx = fullHeight
        this.searchHeightPx = searchRowHeight
        setInlineSearch(false)
        if (activeTab == Tab.Emojis) {
            rebuildEmojiItems()
        } else {
            refreshGifTab()
        }
        updateLayoutHeight()
        visibility = VISIBLE
    }

    fun close() {
        dismissSkinPopup()
        pendingGifSearch?.let(mainHandler::removeCallbacks)
        pendingGifSearch = null
        gifRequestSeq.incrementAndGet()
        if (searchOpen) {
            searchOpen = false
            currentQuery = ""
            searchBuffer.clear()
            ime.engine.clearSearchTarget(reconfigure = false)
        }
        stopVisibleGifDrawables()
        visibility = GONE
    }

    fun destroy() {
        destroyed = true
        close()
        mediaPool.shutdownNow()
    }

    fun applyLook(nextLook: KeyboardLook) {
        look = nextLook
        emojisTabIndicator.setBackgroundColor(look.accent)
        gifsTabIndicator.setBackgroundColor(look.accent)
        searchToggleIcon.imageTintList = ColorStateList.valueOf(if (searchOpen) look.accent else look.letter)
        searchPillIcon.imageTintList = ColorStateList.valueOf(look.quiet)
        searchClearIcon.imageTintList = ColorStateList.valueOf(look.quiet)
        abcBtn.setTextColor(look.active)
        look.shadowed(abcBtn)
        searchPill.background = GradientDrawable().apply {
            cornerRadius = px(15f).toFloat()
            setColor(look.panel)
            setStroke(maxOf(1, dp(1)), look.panelEdge)
        }
        emptyNotice.setTextColor(look.quiet)
        attributionLabel.setTextColor(look.quiet)
        paintTabs()
        paintCategoryBar()
        paintSearchPill()
        emojiAdapter.notifyDataSetChanged()
        gifAdapter.notifyDataSetChanged()
    }

    private var fullHeightPx = 0
    private var searchHeightPx = 0

    private fun updateLayoutHeight() {
        val targetH = if (searchOpen) searchHeightPx else fullHeightPx
        if (targetH > 0) {
            val lp = layoutParams ?: LayoutParams(LayoutParams.MATCH_PARENT, targetH)
            if (lp.height != targetH) {
                lp.height = targetH
                layoutParams = lp
            }
        }
    }

    private fun selectTab(tab: Tab) {
        if (activeTab == tab && !searchOpen) return
        dismissSkinPopup()
        activeTab = tab
        paintTabs()
        paintSearchPill()
        updateChromeVisibility()
        if (tab == Tab.Emojis) {
            stopVisibleGifDrawables()
            if (searchOpen) filterEmojis(currentQuery) else rebuildEmojiItems()
        } else {
            refreshGifTab()
        }
    }

    private fun setInlineSearch(enabled: Boolean) {
        dismissSkinPopup()
        if (searchOpen == enabled) return
        searchOpen = enabled
        currentQuery = ""
        searchBuffer.clear()
        pendingGifSearch?.let(mainHandler::removeCallbacks)
        pendingGifSearch = null
        if (enabled) {
            ime.engine.setSearchTarget(searchBuffer)
            host.onMediaSearchChanged(true)
        } else {
            ime.engine.clearSearchTarget(reconfigure = true)
            host.onMediaSearchChanged(false)
        }
        searchToggleIcon.imageTintList = ColorStateList.valueOf(if (enabled) look.accent else look.letter)
        paintSearchPill()
        updateChromeVisibility()
        updateLayoutHeight()
        if (activeTab == Tab.Emojis) {
            if (enabled) filterEmojis("") else rebuildEmojiItems()
        } else {
            refreshGifTab()
        }
    }

    private fun updateChromeVisibility() {
        switcherContainer.visibility = if (searchOpen) GONE else VISIBLE
        searchPill.visibility = if (searchOpen) VISIBLE else GONE
        categoryBar.visibility = if (!searchOpen && activeTab == Tab.Emojis) VISIBLE else GONE
        emojiRecycler.visibility = if (activeTab == Tab.Emojis) VISIBLE else GONE
        gifRecycler.visibility = if (activeTab == Tab.Gifs) VISIBLE else GONE
        attributionLabel.visibility = if (activeTab == Tab.Gifs && currentAttribution.isNotEmpty() && gifItems.isNotEmpty()) VISIBLE else GONE
        updateEmptyState()
    }

    private fun paintTabs() {
        val emojiSelected = activeTab == Tab.Emojis
        emojisTabLabel.setTextColor(if (emojiSelected) look.active else look.quiet)
        emojisTabIndicator.visibility = if (emojiSelected) VISIBLE else INVISIBLE
        gifsTabLabel.setTextColor(if (!emojiSelected) look.active else look.quiet)
        gifsTabIndicator.visibility = if (!emojiSelected) VISIBLE else INVISIBLE
        look.shadowed(emojisTabLabel)
        look.shadowed(gifsTabLabel)
    }

    private fun paintCategoryBar() {
        for ((index, tv) in categoryViews.withIndex()) {
            val selected = index == activeCategoryIndex
            tv.setTextColor(if (selected) look.accent else look.quiet)
            tv.alpha = if (selected) 1f else 0.65f
        }
    }

    private fun paintSearchPill() {
        if (currentQuery.isEmpty()) {
            searchPillText.text = context.getString(
                if (activeTab == Tab.Emojis) R.string.media_search_emojis_hint else R.string.media_search_gifs_hint,
            )
            searchPillText.setTextColor(look.quiet)
        } else {
            searchPillText.text = currentQuery
            searchPillText.setTextColor(look.active)
        }
    }

    private fun onSearchQueryChanged(query: String) {
        currentQuery = query
        paintSearchPill()
        if (activeTab == Tab.Emojis) {
            filterEmojis(query)
        } else {
            scheduleGifSearch(query)
        }
    }

    private fun jumpToCategory(index: Int) {
        dismissSkinPopup()
        activeCategoryIndex = index
        paintCategoryBar()
        val targetPos = categoryStartPositions[index] ?: if (index == 0) 0 else null
        if (targetPos != null) {
            emojiLayoutManager.scrollToPositionWithOffset(targetPos, 0)
        }
    }

    // ---- Emoji logic ----

    private fun loadRecents(): List<String> {
        val raw = recentsPrefs.getString(KEY_RECENTS, null).orEmpty()
        if (raw.isBlank()) return emptyList()
        return raw.split('\n').map(String::trim).filter(String::isNotEmpty).take(MAX_RECENTS)
    }

    private fun saveRecent(emoji: String) {
        if (!ime.engine.canLearnPersonal || emoji.isEmpty()) return
        val updated = (listOf(emoji) + loadRecents().filter { it != emoji }).take(MAX_RECENTS)
        recentsPrefs.edit().putString(KEY_RECENTS, updated.joinToString("\n")).apply()
    }

    private fun rebuildEmojiItems() {
        emojiItems.clear()
        categoryStartPositions.clear()
        val recents = loadRecents()
        for ((catIndex, cat) in EmojiCatalog.categories.withIndex()) {
            val list = if (catIndex == 0) recents else cat.emojis
            if (list.isEmpty()) continue
            categoryStartPositions[catIndex] = emojiItems.size
            emojiItems += EmojiRowItem.Header(catIndex, context.getString(cat.titleRes))
            for (emoji in list) {
                emojiItems += EmojiRowItem.Cell(catIndex, emoji)
            }
        }
        emojiAdapter.notifyDataSetChanged()
        updateEmptyState()
    }

    private fun filterEmojis(query: String) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            rebuildEmojiItems()
            return
        }
        emojiItems.clear()
        categoryStartPositions.clear()
        val lexicon = ime.loadedEmojiLexicon
        val folded = EmojiLexicon.foldAscii(trimmed)
        val hits = LinkedHashSet<String>()
        if (folded != null) {
            lexicon?.lookupFolded(folded)?.let(hits::addAll)
            if (folded.length >= 2) {
                for (token in folded.split(' ')) {
                    if (token.isNotEmpty()) lexicon?.lookupFolded(token)?.let(hits::addAll)
                }
                EmojiCatalog.searchKeywords(folded, hits)
            }
        }
        for ((idx, emoji) in hits.withIndex()) {
            if (idx >= 80) break
            emojiItems += EmojiRowItem.Cell(0, emoji)
        }
        emojiAdapter.notifyDataSetChanged()
        updateEmptyState()
    }

    private fun pickEmojiFromPanel(emoji: String) {
        dismissSkinPopup()
        if (vibrates(context, ime.feedback.haptics)) {
            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
        saveRecent(emoji)
        ime.engine.commitMediaText(emoji)
    }

    private fun showSkinTonePopup(anchor: View, baseEmoji: String) {
        val variants = EmojiCatalog.skinToneVariants(baseEmoji) ?: return
        dismissSkinPopup()
        if (vibrates(context, ime.feedback.haptics)) {
            anchor.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        }
        val overlay = FrameLayout(context).apply {
            isClickable = true
            setOnClickListener { dismissSkinPopup() }
        }
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(6), dp(4), dp(6), dp(4))
            background = GradientDrawable().apply {
                setColor(look.panel)
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), look.panelEdge)
            }
            elevation = dp(4).toFloat()
        }
        val cellW = dp(38)
        val cellH = dp(40)
        for (variant in variants) {
            val tv = TextView(context).apply {
                text = variant
                textSize = 21f * fit.glyph
                includeFontPadding = false
                gravity = Gravity.CENTER
                setTextColor(look.panelInk)
                setOnClickListener { pickEmojiFromPanel(variant) }
                setOnTouchListener { v, event ->
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> v.background = GradientDrawable().apply {
                            setColor(look.highlight)
                            cornerRadius = dp(7).toFloat()
                        }
                        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.background = null
                    }
                    false
                }
            }
            box.addView(tv, LinearLayout.LayoutParams(cellW, cellH))
        }
        val popupW = cellW * variants.size + dp(12)
        val popupH = cellH + dp(8)
        val loc = IntArray(2)
        val myLoc = IntArray(2)
        anchor.getLocationInWindow(loc)
        getLocationInWindow(myLoc)
        val relLeft = loc[0] - myLoc[0] + (anchor.width - popupW) / 2
        val relTop = loc[1] - myLoc[1] - popupH - dp(4)
        val clampedLeft = relLeft.coerceIn(dp(6), maxOf(dp(6), width - popupW - dp(6)))
        val clampedTop = if (relTop >= dp(4)) relTop else (loc[1] - myLoc[1] + anchor.height + dp(4)).coerceAtMost(maxOf(dp(4), height - popupH - dp(4)))
        overlay.addView(
            box,
            LayoutParams(popupW, popupH).apply {
                leftMargin = clampedLeft
                topMargin = clampedTop
            },
        )
        skinOverlay = overlay
        addView(overlay, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
    }

    private fun dismissSkinPopup() {
        skinOverlay?.let(::removeView)
        skinOverlay = null
    }

    private fun runMedia(work: () -> Unit) {
        if (destroyed) return
        try {
            mediaPool.execute(work)
        } catch (_: RejectedExecutionException) {
            // Pool already shut down by destroy().
        }
    }

    // ---- GIF logic ----

    private fun refreshGifTab() {
        if (!ime.engine.allowNetworkMedia) {
            pendingGifSearch?.let(mainHandler::removeCallbacks)
            pendingGifSearch = null
            gifRequestSeq.incrementAndGet()
            gifItems.clear()
            currentAttribution = ""
            gifHasLoadedOnce = false
            gifAdapter.notifyDataSetChanged()
            updateChromeVisibility()
            return
        }
        val q = currentQuery.trim()
        if (q.isEmpty() && gifHasLoadedOnce && lastGifLoadedQuery == "" && gifItems.isNotEmpty()) {
            gifAdapter.notifyDataSetChanged()
            updateChromeVisibility()
            return
        }
        scheduleGifSearch(q, immediate = true)
    }

    private fun scheduleGifSearch(query: String, immediate: Boolean = false) {
        pendingGifSearch?.let(mainHandler::removeCallbacks)
        pendingGifSearch = null
        if (!ime.engine.allowNetworkMedia) {
            refreshGifTab()
            return
        }
        if (immediate) {
            runGifQueryNow(query)
            return
        }
        val task = Runnable {
            pendingGifSearch = null
            runGifQueryNow(query)
        }
        pendingGifSearch = task
        mainHandler.postDelayed(task, GIF_SEARCH_DEBOUNCE_MS)
    }

    private fun runGifQueryNow(rawQuery: String) {
        if (destroyed || !ime.engine.allowNetworkMedia) {
            refreshGifTab()
            return
        }
        if (gifPreferences.effectiveKlipyKey == null && gifPreferences.effectiveGiphyKey == null) {
            gifRequestSeq.incrementAndGet()
            gifItems.clear()
            currentAttribution = ""
            attributionLabel.text = ""
            gifAdapter.notifyDataSetChanged()
            updateChromeVisibility()
            return
        }
        val query = rawQuery.trim()
        val seq = gifRequestSeq.incrementAndGet()
        val locale = Locale.getDefault().language.ifBlank { "es" }
        emptyNotice.text = context.getString(R.string.media_gif_loading)
        if (gifItems.isEmpty()) emptyNotice.visibility = VISIBLE
        runMedia {
            val result: GifSearchResult? = if (query.isEmpty()) {
                gifRouter.trending(limit = 24, locale = locale)
            } else {
                gifRouter.search(query, limit = 24, locale = locale)
            }
            mainHandler.post {
                if (destroyed || seq != gifRequestSeq.get()) return@post
                if (!ime.engine.allowNetworkMedia) {
                    refreshGifTab()
                    return@post
                }
                gifHasLoadedOnce = true
                lastGifLoadedQuery = query
                gifItems.clear()
                if (result != null) {
                    gifItems.addAll(result.items)
                    currentAttribution = result.attributionText
                } else {
                    currentAttribution = ""
                }
                attributionLabel.text = currentAttribution
                gifAdapter.notifyDataSetChanged()
                updateChromeVisibility()
            }
        }
    }

    private fun updateEmptyState() {
        if (activeTab == Tab.Emojis) {
            emptyNotice.text = context.getString(R.string.media_emoji_empty)
            emptyNotice.visibility = if (emojiItems.isEmpty()) VISIBLE else GONE
            return
        }
        if (!ime.engine.allowNetworkMedia) {
            emptyNotice.text = context.getString(R.string.media_gif_private)
            emptyNotice.visibility = VISIBLE
            return
        }
        val hasKeys = gifPreferences.effectiveKlipyKey != null || gifPreferences.effectiveGiphyKey != null
        if (!hasKeys) {
            emptyNotice.text = context.getString(R.string.media_gif_no_key)
            emptyNotice.visibility = VISIBLE
            return
        }
        if (gifItems.isEmpty()) {
            emptyNotice.text = context.getString(
                if (currentQuery.isBlank() && !gifHasLoadedOnce) R.string.media_gif_loading
                else if (currentAttribution.isEmpty() && gifHasLoadedOnce) R.string.media_gif_unavailable
                else R.string.media_gif_empty,
            )
            emptyNotice.visibility = VISIBLE
        } else {
            emptyNotice.visibility = GONE
        }
    }

    private fun shareGif(item: GifItem) {
        if (!ime.engine.allowNetworkMedia) {
            updateEmptyState()
            return
        }
        if (vibrates(context, ime.feedback.haptics)) {
            performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
        }
        val variant = selectShareVariant(item, ime.engine.acceptedImageMimeTypes)
        if (variant == null) {
            fallbackCopyGifLink(item)
            return
        }
        runMedia {
            val file = ime.gifCache.prepareShareFile(context.cacheDir, variant.url)
            val uri = if (file != null) {
                runCatching {
                    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                }.getOrNull()
            } else {
                null
            }
            mainHandler.post {
                if (destroyed) return@post
                val linkUri = runCatching { Uri.parse(item.shareUrl) }.getOrNull()
                val committed = uri != null && ime.engine.commitGif(uri, variant.mimeType, item.title, linkUri)
                if (committed) {
                    if (searchOpen) setInlineSearch(false)
                } else {
                    GifCache.purgeShareFiles(context.cacheDir)
                    fallbackCopyGifLink(item)
                }
            }
        }
    }

    private fun fallbackCopyGifLink(item: GifItem) {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        clipboard?.setPrimaryClip(ClipData.newPlainText(item.title, item.shareUrl))
        host.closeEmoji()
        host.showNotice(context.getString(R.string.media_gif_link_copied))
    }

    private fun stopVisibleGifDrawables() {
        for (i in 0 until gifRecycler.childCount) {
            val holder = gifRecycler.getChildViewHolder(gifRecycler.getChildAt(i)) as? GifViewHolder
            holder?.stopAnimation()
        }
    }

    // ---- Adapters ----

    private sealed class EmojiRowItem(val categoryIndex: Int) {
        class Header(categoryIndex: Int, val title: String) : EmojiRowItem(categoryIndex)
        class Cell(categoryIndex: Int, val emoji: String) : EmojiRowItem(categoryIndex)
    }

    private inner class EmojiGridAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemViewType(position: Int): Int =
            if (emojiItems[position] is EmojiRowItem.Header) 0 else 1

        override fun getItemCount(): Int = emojiItems.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            return if (viewType == 0) {
                val tv = TextView(parent.context).apply {
                    textSize = 12f * fit.glyph
                    useInter(500)
                    includeFontPadding = false
                    setPadding(dp(8), dp(8), dp(8), dp(4))
                    layoutParams = RecyclerView.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                    )
                }
                HeaderHolder(tv)
            } else {
                val cellH = px(KeyboardMetrics.MEDIA_EMOJI_CELL * fit.key)
                val pad = dp(KeyboardMetrics.MEDIA_EMOJI_PAD.toInt())
                val tv = TextView(parent.context).apply {
                    textSize = KeyboardMetrics.MEDIA_EMOJI_TEXT * fit.glyph
                    includeFontPadding = false
                    gravity = Gravity.CENTER
                    setPadding(pad, 0, pad, 0)
                    layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, cellH)
                }
                EmojiHolder(tv)
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            when (val item = emojiItems[position]) {
                is EmojiRowItem.Header -> {
                    val tv = (holder as HeaderHolder).label
                    tv.text = item.title
                    tv.setTextColor(look.quiet)
                    look.shadowed(tv)
                }
                is EmojiRowItem.Cell -> {
                    val h = holder as EmojiHolder
                    h.bind(item.emoji)
                }
            }
        }

        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            if (holder is EmojiHolder) holder.cancelHold()
        }
    }

    private class HeaderHolder(val label: TextView) : RecyclerView.ViewHolder(label)

    private inner class EmojiHolder(val label: TextView) : RecyclerView.ViewHolder(label) {
        private var currentEmoji = ""
        private var heldFired = false
        private val holdRunnable = Runnable {
            heldFired = true
            showSkinTonePopup(label, currentEmoji)
        }

        init {
            label.setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        heldFired = false
                        v.isPressed = true
                        v.alpha = 0.6f
                        if (EmojiCatalog.supportsSkinTone(currentEmoji)) {
                            v.postDelayed(holdRunnable, KeyboardMetrics.HOLD_MS)
                        }
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (event.x < 0 || event.x > v.width || event.y < 0 || event.y > v.height) {
                            v.removeCallbacks(holdRunnable)
                            v.isPressed = false
                            v.alpha = 1f
                        }
                    }
                    MotionEvent.ACTION_UP -> {
                        v.removeCallbacks(holdRunnable)
                        val wasPressed = v.isPressed
                        v.isPressed = false
                        v.alpha = 1f
                        if (wasPressed && !heldFired) pickEmojiFromPanel(currentEmoji)
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        v.removeCallbacks(holdRunnable)
                        v.isPressed = false
                        v.alpha = 1f
                    }
                }
                true
            }
        }

        fun bind(emoji: String) {
            cancelHold()
            currentEmoji = emoji
            label.text = emoji
            label.contentDescription = emoji
            label.alpha = 1f
        }

        fun cancelHold() {
            label.removeCallbacks(holdRunnable)
            label.isPressed = false
            label.alpha = 1f
        }
    }

    private inner class GifGridAdapter : RecyclerView.Adapter<GifViewHolder>() {
        override fun getItemCount(): Int = gifItems.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): GifViewHolder {
            val container = FrameLayout(parent.context).apply {
                clipToOutline = true
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(96),
                ).apply {
                    val m = dp(3)
                    setMargins(m, m, m, m)
                }
            }
            val iv = ImageView(parent.context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
            }
            container.addView(iv)
            return GifViewHolder(container, iv)
        }

        override fun onBindViewHolder(holder: GifViewHolder, position: Int) {
            holder.bind(gifItems[position])
        }

        override fun onViewRecycled(holder: GifViewHolder) {
            holder.stopAnimation()
        }
    }

    private inner class GifViewHolder(
        private val container: FrameLayout,
        private val image: ImageView,
    ) : RecyclerView.ViewHolder(container) {
        private var boundUrl: String? = null

        fun bind(item: GifItem) {
            stopAnimation()
            container.background = GradientDrawable().apply {
                cornerRadius = KeyboardMetrics.MEDIA_GIF_RADIUS * density
                setColor(look.panel)
            }
            val preview = item.previewWebp ?: item.previewGif ?: item.shareWebp ?: item.shareGif
            val colWidth = maxOf(dp(120), (gifRecycler.width - dp(24)) / 2)
            val maxH = if (searchOpen) dp(92) else dp(136)
            val minH = dp(64)
            val targetH = if (preview != null && preview.width > 0 && preview.height > 0) {
                (colWidth.toFloat() * preview.height / preview.width).roundToInt().coerceIn(minH, maxH)
            } else {
                dp(96)
            }
            val lp = container.layoutParams as RecyclerView.LayoutParams
            if (lp.height != targetH) {
                lp.height = targetH
                container.layoutParams = lp
            }
            container.contentDescription = item.title
            container.setOnClickListener { shareGif(item) }

            val url = preview?.url
            boundUrl = url
            image.setImageDrawable(null)
            if (url == null || !ime.engine.allowNetworkMedia) return

            val cachedBytes = ime.gifCache.thumbnail(url)
            if (cachedBytes != null) {
                decodeAndApply(url, cachedBytes)
                return
            }
            runMedia {
                if (destroyed || !ime.engine.allowNetworkMedia) return@runMedia
                val bytes = ime.gifCache.loadThumbnail(url) ?: return@runMedia
                val drawable = decodeGifDrawable(bytes) ?: return@runMedia
                mainHandler.post {
                    if (destroyed || boundUrl != url) {
                        (drawable as? AnimatedImageDrawable)?.stop()
                        return@post
                    }
                    applyDrawable(drawable)
                }
            }
        }

        private fun decodeAndApply(url: String, bytes: ByteArray) {
            runMedia {
                val drawable = decodeGifDrawable(bytes) ?: return@runMedia
                mainHandler.post {
                    if (destroyed || boundUrl != url) {
                        (drawable as? AnimatedImageDrawable)?.stop()
                        return@post
                    }
                    applyDrawable(drawable)
                }
            }
        }

        private fun decodeGifDrawable(bytes: ByteArray): Drawable? = runCatching {
            val source = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
            ImageDecoder.decodeDrawable(source) { decoder, info, _ ->
                val maxDim = 360
                val w = info.size.width
                val h = info.size.height
                if (w > maxDim || h > maxDim) {
                    if (w >= h) decoder.setTargetSize(maxDim, maxOf(1, h * maxDim / w))
                    else decoder.setTargetSize(maxOf(1, w * maxDim / h), maxDim)
                }
            }
        }.getOrNull()

        private fun applyDrawable(drawable: Drawable) {
            image.setImageDrawable(drawable)
            (drawable as? AnimatedImageDrawable)?.start()
        }

        fun stopAnimation() {
            boundUrl = null
            (image.drawable as? AnimatedImageDrawable)?.stop()
            image.setImageDrawable(null)
        }
    }

    companion object {
        private const val KEY_RECENTS = "recent_emojis"
        private const val MAX_RECENTS = 32
        private const val GIF_SEARCH_DEBOUNCE_MS = 350L

        internal fun selectShareVariant(item: GifItem, acceptedMimeTypes: List<String>): GifVariant? {
            if (acceptedMimeTypes.isEmpty()) return null
            val acceptsAll = acceptedMimeTypes.any { it == "*/*" || it == "image/*" }
            val acceptsWebp = acceptsAll || acceptedMimeTypes.any { it.equals("image/webp", ignoreCase = true) }
            val acceptsGif = acceptsAll || acceptedMimeTypes.any { it.equals("image/gif", ignoreCase = true) }
            if (acceptsWebp) {
                (item.shareWebp ?: item.previewWebp)?.let { return it }
            }
            if (acceptsGif) {
                (item.shareGif ?: item.previewGif)?.let { return it }
            }
            return null
        }
    }
}

internal object EmojiCatalog {
    data class Category(val titleRes: Int, val icon: String, val emojis: List<String>)

    private val fitzpatrick = listOf("\uD83C\uDFFB", "\uD83C\uDFFC", "\uD83C\uDFFD", "\uD83C\uDFFE", "\uD83C\uDFFF")

    private val skinCapable: Set<String> = setOf(
        "👋", "🤚", "🖐️", "✋", "🖖", "🫱", "🫲", "🫳", "🫴", "👌", "🤌", "🤏", "✌️", "🤞",
        "🫰", "🤟", "🤘", "🤙", "👈", "👉", "👆", "🖕", "👇", "☝️", "🫵", "👍", "👎", "✊",
        "👊", "🤛", "🤜", "👏", "🙌", "🫶", "👐", "🤲", "🙏", "✍️", "💅", "🤳", "💪",
        "👂", "🦻", "👃", "👶", "👧", "🧒", "👦", "👩", "🧑", "👨", "👵", "🧓", "👴",
        "🙇", "💁", "🙅", "🙆", "🙋", "🤦", "🤷", "👮", "🕵️", "💂", "👷", "🤴", "👸",
        "👳", "👲", "🧕", "🤵", "👰", "🤰", "🤱", "👼", "🎅", "🤶", "🦸", "🦹", "🧙",
        "🧚", "🧛", "🧜", "🧝", "💆", "💇", "🚶", "🏃", "💃", "🕺", "🧘", "🛀", "🛌",
    )

    fun supportsSkinTone(emoji: String): Boolean = emoji in skinCapable

    fun skinToneVariants(base: String): List<String>? {
        if (base !in skinCapable) return null
        val firstCp = base.codePointAt(0)
        val firstCharCount = Character.charCount(firstCp)
        val baseOnly = String(Character.toChars(firstCp))
        val rest = base.substring(firstCharCount).removePrefix("\uFE0F")
        return listOf(base) + fitzpatrick.map { tone -> "$baseOnly$tone$rest" }
    }

    val categories: List<Category> = listOf(
        Category(R.string.emoji_category_recent, "🕒", emptyList()),
        Category(
            R.string.emoji_category_emotions, "😀",
            listOf(
                "😀", "😃", "😄", "😁", "😆", "😅", "🤣", "😂", "🙂", "🙃", "🫠", "😉", "😊", "😇", "🥰", "😍",
                "🤩", "😘", "😗", "☺️", "😚", "😙", "🥲", "😋", "😛", "😜", "🤪", "😝", "🤑", "🤗", "🤭", "🫢",
                "🫣", "🤫", "🤔", "🫡", "🤐", "🤨", "😐", "😑", "😶", "🫥", "😏", "😒", "🙄", "😬", "🤥", "😌",
                "😔", "😪", "🤤", "😴", "😷", "🤒", "🤕", "🤢", "🤮", "🤧", "🥵", "🥶", "🥴", "😵", "🤯", "🤠",
                "🥳", "🥸", "😎", "🤓", "🧐", "😕", "🫤", "😟", "🙁", "☹️", "😮", "😯", "😲", "😳", "🥺", "🥹",
                "😦", "😧", "😨", "😰", "😥", "😢", "😭", "😱", "😖", "😣", "😞", "😓", "😩", "😫", "🥱", "😤",
                "😡", "😠", "🤬", "😈", "👿", "💀", "☠️", "💩", "🤡", "👹", "👺", "👻", "👽", "👾", "🤖", "💋",
                "❤️", "🩷", "🧡", "💛", "💚", "💙", "🩵", "💜", "🤎", "🖤", "🩶", "🤍", "💔", "❤️‍🔥", "💕", "💖",
                "💘", "💝", "💯", "💢", "💥", "💫", "💦", "💨", "💤",
            ),
        ),
        Category(
            R.string.emoji_category_people, "👋",
            listOf(
                "👋", "🤚", "🖐️", "✋", "🖖", "🫱", "🫲", "👌", "🤌", "🤏", "✌️", "🤞", "🫰", "🤟", "🤘", "🤙",
                "👈", "👉", "👆", "🖕", "👇", "☝️", "🫵", "👍", "👎", "✊", "👊", "🤛", "🤜", "👏", "🙌", "🫶",
                "👐", "🤲", "🤝", "🙏", "✍️", "💅", "🤳", "💪", "🦵", "🦶", "👂", "👃", "🧠", "🫀", "🫁", "👀",
                "👁️", "👅", "👄", "👶", "👧", "🧒", "👦", "👩", "🧑", "👨", "👵", "🧓", "👴", "🙇", "💁", "🙅",
                "🙆", "🙋", "🤦", "🤷", "👮", "🕵️", "💂", "👷", "🤴", "👸", "👳", "🧕", "🤵", "👰", "🤰", "🤱",
                "👼", "🎅", "🤶", "🦸", "🦹", "🧙", "🧚", "🧛", "🧜", "🧝", "💆", "💇", "🚶", "🏃", "💃", "🕺",
                "🧘", "🛀", "🛌", "🧑‍🤝‍🧑", "👭", "👫", "👬", "💏", "💑", "👨‍👩‍👧", "👨‍👩‍👦", "🗣️", "👤", "👥", "🫂",
            ),
        ),
        Category(
            R.string.emoji_category_animals_nature, "🌿",
            listOf(
                "🐶", "🐱", "🐭", "🐹", "🐰", "🦊", "🐻", "🐼", "🐻‍❄️", "🐨", "🐯", "🦁", "🐮", "🐷", "🐸", "🐵",
                "🙈", "🙉", "🙊", "🐒", "🐔", "🐧", "🐦", "🐤", "🦆", "🦅", "🦉", "🦇", "🐺", "🐗", "🐴", "🦄",
                "🐝", "🪱", "🐛", "🦋", "🐌", "🐞", "🐜", "🪰", "🪲", "🦟", "🐢", "🐍", "🦎", "🦖", "🦕", "🐙",
                "🦑", "🦐", "🦞", "🦀", "🐡", "🐠", "🐟", "🐬", "🐳", "🐋", "🦈", "🐊", "🐅", "🐆", "🦓", "🦍",
                "🐘", "🦛", "🦏", "🐪", "🐫", "🦒", "🦘", "🦬", "🐃", "🐂", "🐄", "🐎", "🐖", "🐏", "🐑", "🦙",
                "🐐", "🦌", "🐕", "🐩", "🐈", "🐓", "🦃", "🦚", "🦜", "🦢", "🦩", "🕊️", "🐇", "🦝", "🦨", "🦡",
                "🦫", "🦦", "🦥", "🐁", "🐀", "🐿️", "🦔", "🌵", "🎄", "🌲", "🌳", "🌴", "🌱", "🌿", "☘️", "🍀",
                "🎍", "🪴", "🍃", "🍂", "🍁", "🌾", "💐", "🌷", "🌹", "🥀", "🌺", "🌸", "🌼", "🌻", "🌞", "🌝",
                "🌙", "⭐", "🌟", "✨", "⚡", "🔥", "🌈", "☀️", "⛅", "☁️", "🌧️", "⛈️", "❄️", "💧", "🌊",
            ),
        ),
        Category(
            R.string.emoji_category_food_drink, "☕",
            listOf(
                "🍏", "🍎", "🍐", "🍊", "🍋", "🍌", "🍉", "🍇", "🍓", "🫐", "🍈", "🍒", "🍑", "🥭", "🍍", "🥥",
                "🥝", "🍅", "🍆", "🥑", "🥦", "🥬", "🥒", "🌶️", "🫑", "🌽", "🥕", "🫒", "🧄", "🧅", "🥔", "🍠",
                "🥐", "🥖", "🍞", "🥨", "🥯", "🥞", "🧇", "🧀", "🍖", "🍗", "🥩", "🥓", "🍔", "🍟", "🍕", "🌭",
                "🥪", "🌮", "🌯", "🫔", "🥙", "🧆", "🥚", "🍳", "🥘", "🍲", "🥣", "🥗", "🍿", "🧈", "🧂", "🥫",
                "🍱", "🍘", "🍙", "🍚", "🍛", "🍜", "🍝", "🍠", "🍢", "🍣", "🍤", "🍥", "🥮", "🍡", "🥟", "🥠",
                "🥡", "🍦", "🍧", "🍨", "🍩", "🍪", "🎂", "🍰", "🧁", "🥧", "🍫", "🍬", "🍭", "🍮", "🍯", "🍼",
                "🥛", "☕", "🫖", "🍵", "🍶", "🍾", "🍷", "🍸", "🍹", "🍺", "🍻", "🥂", "🥃", "🫗", "🥤", "🧋",
                "🧃", "🧉", "🧊", "🥢", "🍽️", "🍴", "🥄",
            ),
        ),
        Category(
            R.string.emoji_category_travel_places, "✈️",
            listOf(
                "🚗", "🚕", "🚙", "🚌", "🚎", "🏎️", "🚓", "🚑", "🚒", "🚐", "🛻", "🚚", "🚛", "🚜", "🏍️", "🛵",
                "🚲", "🛴", "🚨", "🚔", "🚍", "🚘", "🚖", "🚡", "🚠", "🚟", "🚃", "🚋", "🚞", "🚝", "🚄", "🚅",
                "🚈", "🚂", "🚆", "🚇", "🚊", "🚉", "✈️", "🛫", "🛬", "🛩️", "💺", "🛰️", "🚀", "🛸", "🚁", "🛶",
                "⛵", "🚤", "🛥️", "🛳️", "⛴️", "🚢", "⚓", "⛽", "🚧", "🚦", "🚥", "🗺️", "🗿", "🗽", "🗼", "🏰",
                "🏯", "🏟️", "🎡", "🎢", "🎠", "⛲", "⛱️", "🏖️", "🏝️", "🏜️", "🌋", "⛰️", "🏔️", "🗻", "🏕️", "⛺",
                "🏠", "🏡", "🏘️", "🏚️", "🏗️", "🏭", "🏢", "🏬", "🏣", "🏤", "🏥", "🏦", "🏨", "🏪", "🏫", "🏩",
                "💒", "🏛️", "⛪", "🕌", "🕍", "🛕", "🕋", "⛩️", "🛤️", "🛣️", "🌅", "🌄", "🌠", "🎇", "🎆", "🌇",
                "🌆", "🏙️", "🌃", "🌌", "🌉", "🌁", "🌍", "🌎", "🌏", "🌐", "🧭",
            ),
        ),
        Category(
            R.string.emoji_category_activity, "⚽",
            listOf(
                "⚽", "🏀", "🏈", "⚾", "🥎", "🎾", "🏐", "🏉", "🥏", "🎱", "🪀", "🏓", "🏸", "🏒", "🏑", "🥍",
                "🏏", "🪃", "🥅", "⛳", "🪁", "🏹", "🎣", "🤿", "🥊", "🥋", "🎽", "🛹", "🛼", "🛷", "⛸️", "🥌",
                "🎿", "⛷️", "🏂", "🪂", "🏋️", "🤼", "🤸", "⛹️", "🤺", "🤾", "🏌️", "🏇", "🧘", "🏄", "🏊", "🤽",
                "🚣", "🧗", "🚵", "🚴", "🏆", "🥇", "🥈", "🥉", "🏅", "🎖️", "🏵️", "🎗️", "🎫", "🎟️", "🎪", "🤹",
                "🎭", "🩰", "🎨", "🎬", "🎤", "🎧", "🎼", "🎹", "🥁", "🪘", "🎷", "🎺", "🪗", "🎸", "🪕", "🎻",
                "🎲", "♟️", "🎯", "🎳", "🎮", "🎰", "🧩", "🎉", "🎊", "🎈", "🎂", "🎁",
            ),
        ),
        Category(
            R.string.emoji_category_objects, "💡",
            listOf(
                "⌚", "📱", "📲", "💻", "⌨️", "🖥️", "🖨️", "🖱️", "🖲️", "🕹️", "🗜️", "💽", "💾", "💿", "📀", "📼",
                "📷", "📸", "📹", "🎥", "📽️", "🎞️", "📞", "☎️", "📟", "📠", "📺", "📻", "🎙️", "🎚️", "🎛️", "🧭",
                "⏱️", "⏲️", "⏰", "🕰️", "⌛", "⏳", "📡", "🔋", "🔌", "💡", "🔦", "🕯️", "🪔", "🧯", "🛢️", "💸",
                "💵", "💴", "💶", "💷", "🪙", "💰", "💳", "💎", "⚖️", "🪜", "🧰", "🪛", "🔧", "🔨", "⚒️", "🛠️",
                "⛏️", "🪚", "🔩", "⚙️", "🪤", "🧱", "⛓️", "🧲", "🔫", "💣", "🧨", "🪓", "🔪", "🗡️", "⚔️", "🛡️",
                "🚬", "⚰️", "🪦", "⚱️", "🏺", "🔮", "📿", "🧿", "💈", "⚗️", "🔭", "🔬", "🕳️", "🩹", "🩺", "💊",
                "💉", "🩸", "🧬", "🦠", "🧫", "🧪", "🌡️", "🧹", "🪠", "🧺", "🧻", "🚽", "🚰", "🚿", "🛁", "🧼",
                "🪥", "🪒", "🧽", "🪣", "🧴", "🔑", "🗝️", "🚪", "🪑", "🛋️", "🛏️", "🛌", "🧸", "🖼️", "🛍️", "🛒",
                "🎀", "🎊", "🎉", "✉️", "📩", "📨", "📧", "💌", "📥", "📤", "📦", "🏷️", "🪧", "📪", "📫", "📬",
                "📭", "📮", "📯", "📜", "📃", "📄", "📑", "🧾", "📊", "📈", "📉", "🗒️", "🗓️", "📆", "📅", "🗑️",
                "📇", "🗃️", "🗳️", "🗄️", "📋", "📁", "📂", "🗂️", "🗞️", "📰", "📓", "📔", "📒", "📕", "📗", "📘",
                "📙", "📚", "📖", "🔖", "🧷", "🔗", "📎", "🖇️", "📐", "📏", "🧮", "📌", "📍", "✂️", "🖊️", "🖋️",
                "✒️", "🖌️", "🖍️", "📝", "✏️", "🔍", "🔎", "🔏", "🔐", "🔒", "🔓",
            ),
        ),
        Category(
            R.string.emoji_category_symbols, "✨",
            listOf(
                "❤️", "🧡", "💛", "💚", "💙", "💜", "🖤", "🤍", "🤎", "💔", "❣️", "💕", "💞", "💓", "💗", "💖",
                "💘", "💝", "💟", "☮️", "✝️", "☪️", "🕉️", "☸️", "✡️", "🔯", "🕎", "☯️", "☦️", "🛐", "⛎", "♈",
                "♉", "♊", "♋", "♌", "♍", "♎", "♏", "♐", "♑", "♒", "♓", "🆔", "⚛️", "🉑", "☢️", "☣️",
                "📴", "📳", "🈶", "🈚", "🈸", "🈺", "🈷️", "✴️", "🆚", "💮", "🉐", "㊙️", "㊗️", "🈴", "🈵", "🈹",
                "🈲", "🅰️", "🅱️", "🆎", "🆑", "🅾️", "🆘", "❌", "⭕", "🛑", "⛔", "📛", "🚫", "💯", "💢", "♨️",
                "🚷", "🚯", "🚳", "🚱", "🔞", "📵", "🚭", "❗", "❕", "❓", "❔", "‼️", "⁉️", "🔅", "🔆", "〽️",
                "⚠️", "🚸", "🔱", "⚜️", "🔰", "♻️", "✅", "🈯", "💹", "❇️", "✳️", "❎", "🌐", "💠", "Ⓜ️", "🌀",
                "💤", "🏧", "🚾", "♿", "🅿️", "🛗", "🈳", "🈂️", "🛂", "🛃", "🛄", "🛅", "🚹", "🚺", "🚼", "⚧️",
                "🚻", "🚮", "🎦", "📶", "🛜", "🈁", "🔣", "ℹ️", "🔤", "🔡", "🔠", "🆖", "🆗", "🆙", "🆒", "🆕",
                "🆓", "0️⃣", "1️⃣", "2️⃣", "3️⃣", "4️⃣", "5️⃣", "6️⃣", "7️⃣", "8️⃣", "9️⃣", "🔟", "🔢", "#️⃣", "*️⃣", "⏏️",
                "▶️", "⏸️", "⏯️", "⏹️", "⏺️", "⏭️", "⏮️", "⏩", "⏪", "⏫", "⏬", "◀️", "🔼", "🔽", "➡️", "⬅️",
                "⬆️", "⬇️", "↗️", "↘️", "↙️", "↖️", "↕️", "↔️", "↪️", "↩️", "⤴️", "⤵️", "🔀", "🔁", "🔂", "🔄",
                "🔃", "🎵", "🎶", "➕", "➖", "➗", "✖️", "🟰", "♾️", "💲", "💱", "™️", "©️", "®️", "👁️‍🗨️", "🔚",
                "🔙", "🔛", "🔝", "🔜", "〰️", "➰", "➿", "✔️", "☑️", "🔘", "🔴", "🟠", "🟡", "🟢", "🔵", "🟣",
                "⚫", "⚪", "🟤", "🔺", "🔻", "🔸", "🔹", "🔶", "🔷", "🔳", "🔲", "▪️", "▫️", "◾", "◽", "◼️",
                "◻️", "🟥", "🟧", "🟨", "🟩", "🟦", "🟪", "⬛", "⬜", "🟫", "🔈", "🔇", "🔉", "🔊", "🔔", "🔕",
                "📣", "📢", "💬", "💭", "🗯️", "♠️", "♣️", "♥️", "♦️", "🃏", "🎴", "🀄", "🕐", "🕑", "🕒", "🕓",
            ),
        ),
        Category(
            R.string.emoji_category_flags, "🏁",
            listOf(
                "🏁", "🚩", "🎌", "🏴", "🏳️", "🏳️‍🌈", "🏳️‍⚧️", "🏴‍☠️",
                "🇻🇪", "🇪🇸", "🇺🇸", "🇲🇽", "🇨🇴", "🇦🇷", "🇨🇱", "🇵🇪", "🇪🇨", "🇺🇾", "🇵🇾", "🇧🇴", "🇨🇷", "🇵🇦",
                "🇩🇴", "🇵🇷", "🇨🇺", "🇬🇹", "🇭🇳", "🇸🇻", "🇳🇮", "🇧🇷", "🇵🇹", "🇫🇷", "🇮🇹", "🇩🇪", "🇳🇴", "🇸🇪",
                "🇩🇰", "🇫🇮", "🇬🇧", "🇮🇪", "🇳🇱", "🇧🇪", "🇨🇭", "🇦🇹", "🇵🇱", "🇬🇷", "🇹🇷", "🇷🇺", "🇺🇦", "🇯🇵",
                "🇰🇷", "🇨🇳", "🇹🇼", "🇮🇳", "🇦🇺", "🇳🇿", "🇨🇦", "🇿🇦", "🇪🇬", "🇲🇦", "🇮🇱", "🇦🇪", "🇸🇦", "🇸🇬",
            ),
        ),
    )

    private val quickKeywordFallback = mapOf(
        "feliz" to listOf("😊", "😄", "🥳"),
        "happy" to listOf("😊", "😄", "🥳"),
        "triste" to listOf("😢", "😔", "😭"),
        "sad" to listOf("😢", "😔", "😭"),
        "risa" to listOf("😂", "🤣"),
        "laugh" to listOf("😂", "🤣"),
        "jaja" to listOf("😂", "🤣"),
        "amor" to listOf("❤️", "😍", "🥰"),
        "love" to listOf("❤️", "😍", "🥰"),
        "cora" to listOf("❤️", "💖", "💘"),
        "heart" to listOf("❤️", "💖", "💘"),
        "fuego" to listOf("🔥"),
        "fire" to listOf("🔥"),
        "cafe" to listOf("☕"),
        "coffee" to listOf("☕"),
        "pizza" to listOf("🍕"),
        "cerveza" to listOf("🍺", "🍻"),
        "beer" to listOf("🍺", "🍻"),
        "fiesta" to listOf("🥳", "🎉", "🎊"),
        "party" to listOf("🥳", "🎉", "🎊"),
        "ok" to listOf("👌", "👍", "✅"),
        "gracias" to listOf("🙏", "💐"),
        "thanks" to listOf("🙏", "🙌"),
        "perro" to listOf("🐶", "🐕"),
        "dog" to listOf("🐶", "🐕"),
        "gato" to listOf("🐱", "🐈"),
        "cat" to listOf("🐱", "🐈"),
        "sol" to listOf("☀️", "🌞"),
        "sun" to listOf("☀️", "🌞"),
        "lluvia" to listOf("🌧️", "☔"),
        "rain" to listOf("🌧️", "☔"),
        "avion" to listOf("✈️", "🛫"),
        "plane" to listOf("✈️", "🛫"),
        "carro" to listOf("🚗", "🚙"),
        "car" to listOf("🚗", "🚙"),
        "casa" to listOf("🏠", "🏡"),
        "home" to listOf("🏠", "🏡"),
        "trabajo" to listOf("💼", "💻"),
        "work" to listOf("💼", "💻"),
        "codigo" to listOf("💻", "⌨️"),
        "code" to listOf("💻", "⌨️"),
        "musica" to listOf("🎵", "🎶", "🎧"),
        "music" to listOf("🎵", "🎶", "🎧"),
        "dinero" to listOf("💰", "💵", "💸"),
        "money" to listOf("💰", "💵", "💸"),
        "venezuela" to listOf("🇻🇪"),
        "espana" to listOf("🇪🇸"),
        "spain" to listOf("🇪🇸"),
        "usa" to listOf("🇺🇸"),
    )

    fun searchKeywords(foldedQuery: String, out: MutableSet<String>) {
        for ((k, list) in quickKeywordFallback) {
            if (k.startsWith(foldedQuery) || foldedQuery.startsWith(k)) {
                out.addAll(list)
            }
        }
    }
}

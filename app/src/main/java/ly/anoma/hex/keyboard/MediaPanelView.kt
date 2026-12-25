package ly.anoma.hex.keyboard

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Typeface
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.util.LruCache
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.net.URI
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicLong
import ly.anoma.hex.R
import ly.anoma.hex.emoji.EmojiFontStore
import ly.anoma.hex.emoji.KitchenMashup
import ly.anoma.hex.media.GifCache
import ly.anoma.hex.media.GifItem
import ly.anoma.hex.media.GifPreferences
import ly.anoma.hex.media.GifProviderRouter
import ly.anoma.hex.media.GifSearchResult
import ly.anoma.hex.media.GifVariant
import ly.anoma.hex.productivity.ClipboardListView
import ly.anoma.hex.sensory.KeyRole
import ly.anoma.hex.typing.EmojiLexicon
import ly.anoma.hex.useInter
import kotlin.math.roundToInt

/**
 * Reusable media panel (Emojis + Emoji Kitchen + GIFs + Clipboard + inline search) instantiated once per [KeyboardView].
 * Toggles visibility with GONE/VISIBLE and collapses to ~2.5 rows during inline QWERTY search.
 */
@SuppressLint("ViewConstructor")
internal class MediaPanelView(
    context: Context,
    private val ime: HexKeyboard,
    private val host: KeyboardView,
    private var look: KeyboardLook,
) : FrameLayout(context) {

    enum class Tab { Emojis, Gifs, Clipboard }

    private val density = resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).roundToInt()
    private fun px(value: Float) = (value * density).roundToInt()
    private val landscape get() = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
    private val fit get() = look.fit(context)

    private val mainHandler = Handler(Looper.getMainLooper())
    private val gifApiPool: ExecutorService = Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable, "Hex gif api").apply { isDaemon = true }
    }
    private val mediaThumbPool: ExecutorService = Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable, "Hex media thumb").apply { isDaemon = true }
    }
    @Volatile private var destroyed = false

    private val gifPreferences = GifPreferences(context)
    private val gifRouter: GifProviderRouter by lazy { GifProviderRouter.fromPreferences(gifPreferences) }
    private val gifRequestSeq = AtomicLong(0L)
    private val typefaceRequestSeq = AtomicLong(0L)
    private var lastGifKeyFingerprint: String? = null
    @Volatile private var hasEffectiveGifKeys = false
    private var activeTab = Tab.Emojis
    private var searchOpen = false
    private var lookDirty = false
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
    private val switcherScroller = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_NEVER
        isFillViewport = false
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
    private val clipboardTabFrame = FrameLayout(context)
    private val clipboardTabLabel = TextView(context)
    private val clipboardTabIndicator = View(context)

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
    private val kitchenRecycler = RecyclerView(context)
    private val emojiRecycler = RecyclerView(context)
    private val gifRecycler = RecyclerView(context)
    private val clipboardView = ClipboardListView(
        context = context,
        look = look,
        onPick = { text ->
            ime.hapticEngine.perform(this, KeyRole.Emoji, ime.sensoryPrefs.hapticIntensity, vibrates(context, ime.feedback.haptics))
            ime.keySoundEngine.play(KeyRole.Emoji, ime.sensoryPrefs.soundProfile, ime.sensoryPrefs.soundVolume)
            ime.engine.commitMediaText(text)
        },
        onPinToggle = { entry ->
            if (entry.pinned) ime.clipboardStore.unpin(entry.id) else ime.clipboardStore.pin(entry.id)
        },
        onDelete = { entry -> ime.clipboardStore.delete(entry.id) },
        onClearRecents = { ime.clipboardStore.clearRecents() },
        searchProvider = { ime.clipboardStore.search(it) },
    ).apply { visibility = GONE }
    private val emptyNotice = TextView(context)
    private val attributionLabel = TextView(context)

    // Recents & emoji data
    private val recentsPrefs = context.getSharedPreferences("emoji_recents", Context.MODE_PRIVATE)
    private var activeEmojiTypeface: Typeface? = EmojiFontStore.cachedTypefaceFor(context, ime.emojiPrefs.selectedPack)
    private var activeEmojiSizeSp: Float = ime.emojiPrefs.emojiSizeSp
    private val emojiSpanCount get() = if (landscape) (if (ime.emojiPrefs.gridColumns <= 6) 10 else 12) else ime.emojiPrefs.gridColumns
    private val emojiLayoutManager = GridLayoutManager(context, emojiSpanCount)
    private val emojiItems = ArrayList<EmojiRowItem>()
    private val categoryStartPositions = HashMap<Int, Int>()
    private val emojiAdapter = EmojiGridAdapter()

    // Emoji Kitchen strip
    private val kitchenItems = ArrayList<KitchenMashup>()
    private val kitchenAdapter = KitchenAdapter()
    private val kitchenRequestSeq = AtomicLong(0L)
    private val kitchenBitmaps = object : LruCache<String, Bitmap>(KITCHEN_BITMAP_CACHE_KB) {
        override fun sizeOf(key: String, value: Bitmap): Int = maxOf(1, value.byteCount / 1024)
    }
    private var lastTappedEmoji: String? = null
    private var previousTappedEmoji: String? = null

    private val gifLayoutManager = GridLayoutManager(context, 2)
    private val gifItems = ArrayList<GifItem>()
    private val gifAdapter = GifGridAdapter()
    private var currentAttribution = ""
    private var lastGifLoadedQuery: String? = null
    private var gifHasLoadedOnce = false

    // Skin tone popup & floating touch magnifier overlay inside MediaPanelView
    private var skinOverlay: FrameLayout? = null
    private val magnifierBubble = FrameLayout(context).apply {
        visibility = GONE
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
    }
    private val magnifierText = TextView(context).apply {
        textSize = MAGNIFIER_TEXT_SP
        gravity = Gravity.CENTER
        includeFontPadding = false
        typeface = activeEmojiTypeface
    }
    private val panelNotice = TextView(context).apply {
        textSize = 12f * fit.glyph
        useInter(550)
        includeFontPadding = false
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(6), dp(12), dp(6))
        visibility = GONE
    }
    private val dismissNoticeRunnable = Runnable { panelNotice.visibility = GONE }

    init {
        clipChildren = false
        buildHeader()
        buildCategoryBar()
        buildKitchenStrip()
        buildContentArea()
        addView(rootColumn, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        magnifierBubble.addView(magnifierText, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(magnifierBubble, LayoutParams(dp(MAGNIFIER_WIDTH_DP), dp(MAGNIFIER_HEIGHT_DP)))
        addView(
            panelNotice,
            LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = dp(12)
            },
        )
        applyLook(look)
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
                setPadding(dp(9), 0, dp(9), 0)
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
        buildTab(clipboardTabFrame, clipboardTabLabel, clipboardTabIndicator, R.string.media_tab_clipboard, Tab.Clipboard)
        switcherContainer.addView(emojisTabFrame, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, -1))
        switcherContainer.addView(gifsTabFrame, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, -1))
        switcherContainer.addView(clipboardTabFrame, LinearLayout.LayoutParams(LayoutParams.WRAP_CONTENT, -1))
        switcherScroller.addView(switcherContainer, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT))
        headerRow.addView(switcherScroller, LinearLayout.LayoutParams(0, -1, 1f))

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
                typeface = activeEmojiTypeface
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

    private fun buildKitchenStrip() {
        kitchenRecycler.apply {
            layoutManager = LinearLayoutManager(context, LinearLayoutManager.HORIZONTAL, false)
            adapter = kitchenAdapter
            itemAnimator = null
            overScrollMode = OVER_SCROLL_NEVER
            setPadding(dp(6), dp(4), dp(6), dp(4))
            clipToPadding = false
            visibility = GONE
        }
        rootColumn.addView(kitchenRecycler, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, dp(KITCHEN_STRIP_HEIGHT_DP)))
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
                override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
                    if (newState != RecyclerView.SCROLL_STATE_IDLE) {
                        dismissMagnifier(immediate = true)
                    }
                }

                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                    if (dy != 0) dismissMagnifier(immediate = true)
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
        contentHost.addView(clipboardView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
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

    fun open(fullHeight: Int, searchRowHeight: Int) = openTab(activeTab, fullHeight, searchRowHeight)

    fun openTab(tab: Tab, fullHeight: Int, searchRowHeight: Int) {
        this.fullHeightPx = fullHeight
        this.searchHeightPx = searchRowHeight
        activeTab = tab
        setInlineSearch(false)
        refreshEmojiPrefs(rebuild = false)
        when (activeTab) {
            Tab.Emojis -> {
                val recents = loadRecents()
                if (lastTappedEmoji == null) {
                    lastTappedEmoji = recents.firstOrNull()
                    previousTappedEmoji = recents.getOrNull(1)
                }
                rebuildEmojiItems()
                refreshKitchenStrip()
            }
            Tab.Gifs -> refreshGifTab()
            Tab.Clipboard -> refreshClipboard()
        }
        paintTabs()
        paintSearchPill()
        updateChromeVisibility()
        scrollTabIntoView(tab)
        updateLayoutHeight()
        visibility = VISIBLE
        flushLookIfDirty()
        scrollTabIntoView(tab)
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (changedView === this && visibility == VISIBLE) {
            flushLookIfDirty()
        }
    }

    private fun flushLookIfDirty() {
        if (!lookDirty) return
        lookDirty = false
        notifyAdaptersLookChanged()
    }

    private fun notifyAdaptersLookChanged() {
        if (kitchenAdapter.itemCount > 0) kitchenAdapter.notifyItemRangeChanged(0, kitchenAdapter.itemCount, PAYLOAD_LOOK)
        if (emojiAdapter.itemCount > 0) emojiAdapter.notifyItemRangeChanged(0, emojiAdapter.itemCount, PAYLOAD_LOOK)
        if (gifAdapter.itemCount > 0) gifAdapter.notifyItemRangeChanged(0, gifAdapter.itemCount, PAYLOAD_LOOK)
    }

    fun close() {
        dismissMagnifier(immediate = true)
        dismissSkinPopup()
        removeCallbacks(dismissNoticeRunnable)
        panelNotice.visibility = GONE
        pendingGifSearch?.let(mainHandler::removeCallbacks)
        pendingGifSearch = null
        gifRequestSeq.incrementAndGet()
        kitchenRequestSeq.incrementAndGet()
        gifRecycler.alpha = 1f
        kitchenBitmaps.evictAll()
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
        gifApiPool.shutdownNow()
        mediaThumbPool.shutdownNow()
    }

    fun refreshClipboard() {
        clipboardView.setSecureMode(ime.isClipboardRestricted)
        clipboardView.refresh(
            recents = ime.clipboardStore.recents(),
            pinned = ime.clipboardStore.pinned(),
            quickData = ime.learned.quickData(),
        )
    }

    fun refreshEmojiPrefs(rebuild: Boolean = true) {
        val pack = ime.emojiPrefs.selectedPack
        applyEmojiTypeface(EmojiFontStore.cachedTypefaceFor(context, pack))
        activeEmojiSizeSp = ime.emojiPrefs.emojiSizeSp
        val targetSpans = emojiSpanCount
        if (emojiLayoutManager.spanCount != targetSpans) {
            emojiLayoutManager.spanCount = targetSpans
        }
        if (rebuild && activeTab == Tab.Emojis) {
            if (searchOpen) filterEmojis(currentQuery) else rebuildEmojiItems()
            refreshKitchenStrip()
        } else if (rebuild && emojiAdapter.itemCount > 0) {
            emojiAdapter.notifyItemRangeChanged(0, emojiAdapter.itemCount, PAYLOAD_LOOK)
        }
        val seq = typefaceRequestSeq.incrementAndGet()
        EmojiFontStore.loadTypefaceAsync(context, pack) { loaded ->
            if (destroyed || seq != typefaceRequestSeq.get()) return@loadTypefaceAsync
            if (loaded !== activeEmojiTypeface) {
                applyEmojiTypeface(loaded)
                if (emojiAdapter.itemCount > 0) emojiAdapter.notifyItemRangeChanged(0, emojiAdapter.itemCount, PAYLOAD_LOOK)
            }
        }
    }

    private fun applyEmojiTypeface(typeface: Typeface?) {
        activeEmojiTypeface = typeface
        for (tv in categoryViews) {
            tv.typeface = typeface
        }
        magnifierText.typeface = typeface
    }

    fun applyLook(nextLook: KeyboardLook) {
        look = nextLook
        emojisTabIndicator.setBackgroundColor(look.accent)
        gifsTabIndicator.setBackgroundColor(look.accent)
        clipboardTabIndicator.setBackgroundColor(look.accent)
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
        magnifierBubble.background = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(look.panel)
            setStroke(maxOf(1, dp(1)), look.panelEdge)
        }
        magnifierBubble.elevation = dp(6).toFloat()
        magnifierText.setTextColor(look.panelInk)
        panelNotice.setTextColor(look.active)
        panelNotice.background = GradientDrawable().apply {
            cornerRadius = dp(14).toFloat()
            setColor(look.panel)
            setStroke(maxOf(1, dp(1)), look.panelEdge)
        }
        panelNotice.elevation = dp(4).toFloat()
        emptyNotice.setTextColor(look.quiet)
        attributionLabel.setTextColor(look.quiet)
        clipboardView.applyLook(nextLook)
        paintTabs()
        paintCategoryBar()
        paintSearchPill()
        if (visibility != VISIBLE) {
            lookDirty = true
            return
        }
        lookDirty = false
        notifyAdaptersLookChanged()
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
        dismissMagnifier(immediate = true)
        dismissSkinPopup()
        if (tab == Tab.Clipboard && searchOpen) {
            setInlineSearch(false)
        }
        activeTab = tab
        paintTabs()
        paintSearchPill()
        updateChromeVisibility()
        scrollTabIntoView(tab)
        when (tab) {
            Tab.Emojis -> {
                stopVisibleGifDrawables()
                if (searchOpen) filterEmojis(currentQuery) else rebuildEmojiItems()
                refreshKitchenStrip()
            }
            Tab.Gifs -> {
                refreshKitchenStrip()
                refreshGifTab()
            }
            Tab.Clipboard -> {
                stopVisibleGifDrawables()
                refreshKitchenStrip()
                refreshClipboard()
            }
        }
    }

    private fun setInlineSearch(enabled: Boolean) {
        dismissMagnifier(immediate = true)
        dismissSkinPopup()
        if (searchOpen == enabled) return
        if (enabled && activeTab == Tab.Clipboard) {
            activeTab = Tab.Emojis
            paintTabs()
        }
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
        when (activeTab) {
            Tab.Emojis -> {
                if (enabled) filterEmojis("") else rebuildEmojiItems()
                refreshKitchenStrip()
            }
            Tab.Gifs -> refreshGifTab()
            Tab.Clipboard -> refreshClipboard()
        }
    }

    private fun scrollTabIntoView(tab: Tab) {
        val tabFrame = when (tab) {
            Tab.Emojis -> emojisTabFrame
            Tab.Gifs -> gifsTabFrame
            Tab.Clipboard -> clipboardTabFrame
        }
        switcherScroller.post {
            if (switcherScroller.width <= 0) return@post
            val targetLeft = (tabFrame.left - dp(8)).coerceAtLeast(0)
            val targetRight = tabFrame.right + dp(8)
            val visibleLeft = switcherScroller.scrollX
            val visibleRight = visibleLeft + switcherScroller.width
            if (targetLeft < visibleLeft) {
                switcherScroller.smoothScrollTo(targetLeft, 0)
            } else if (targetRight > visibleRight) {
                switcherScroller.smoothScrollTo((targetRight - switcherScroller.width).coerceAtLeast(0), 0)
            }
        }
    }

    private fun updateChromeVisibility() {
        switcherScroller.visibility = if (searchOpen) GONE else VISIBLE
        searchPill.visibility = if (searchOpen) VISIBLE else GONE
        searchToggleBtn.visibility = if (activeTab == Tab.Clipboard) GONE else VISIBLE
        categoryBar.visibility = if (!searchOpen && activeTab == Tab.Emojis) VISIBLE else GONE
        emojiRecycler.visibility = if (activeTab == Tab.Emojis) VISIBLE else GONE
        gifRecycler.visibility = if (activeTab == Tab.Gifs) VISIBLE else GONE
        clipboardView.visibility = if (activeTab == Tab.Clipboard) VISIBLE else GONE
        attributionLabel.visibility = if (activeTab == Tab.Gifs && currentAttribution.isNotEmpty() && gifItems.isNotEmpty()) VISIBLE else GONE
        if (activeTab != Tab.Emojis || searchOpen) {
            kitchenRecycler.visibility = GONE
        }
        updateEmptyState()
    }

    private fun paintTabs() {
        val emojiSelected = activeTab == Tab.Emojis
        val gifSelected = activeTab == Tab.Gifs
        val clipSelected = activeTab == Tab.Clipboard
        emojisTabLabel.setTextColor(if (emojiSelected) look.active else look.quiet)
        emojisTabIndicator.visibility = if (emojiSelected) VISIBLE else INVISIBLE
        gifsTabLabel.setTextColor(if (gifSelected) look.active else look.quiet)
        gifsTabIndicator.visibility = if (gifSelected) VISIBLE else INVISIBLE
        clipboardTabLabel.setTextColor(if (clipSelected) look.active else look.quiet)
        clipboardTabIndicator.visibility = if (clipSelected) VISIBLE else INVISIBLE
        look.shadowed(emojisTabLabel)
        look.shadowed(gifsTabLabel)
        look.shadowed(clipboardTabLabel)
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

    private fun dispatchEmojiItems(newItems: List<EmojiRowItem>) {
        val oldItems = ArrayList(emojiItems)
        val diff = DiffUtil.calculateDiff(
            object : DiffUtil.Callback() {
                override fun getOldListSize(): Int = oldItems.size
                override fun getNewListSize(): Int = newItems.size
                override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                    val old = oldItems[oldItemPosition]
                    val next = newItems[newItemPosition]
                    return when {
                        old is EmojiRowItem.Header && next is EmojiRowItem.Header ->
                            old.categoryIndex == next.categoryIndex
                        old is EmojiRowItem.Cell && next is EmojiRowItem.Cell ->
                            old.categoryIndex == next.categoryIndex && old.baseEmoji == next.baseEmoji
                        else -> false
                    }
                }
                override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                    oldItems[oldItemPosition] == newItems[newItemPosition]
            },
        )
        emojiItems.clear()
        emojiItems.addAll(newItems)
        diff.dispatchUpdatesTo(emojiAdapter)
    }

    private fun dispatchKitchenItems(newItems: List<KitchenMashup>) {
        val oldItems = ArrayList(kitchenItems)
        val diff = DiffUtil.calculateDiff(
            object : DiffUtil.Callback() {
                override fun getOldListSize(): Int = oldItems.size
                override fun getNewListSize(): Int = newItems.size
                override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                    oldItems[oldItemPosition].url == newItems[newItemPosition].url
                override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                    oldItems[oldItemPosition] == newItems[newItemPosition]
            },
        )
        kitchenItems.clear()
        kitchenItems.addAll(newItems)
        diff.dispatchUpdatesTo(kitchenAdapter)
    }

    private fun dispatchGifItems(newItems: List<GifItem>) {
        val oldItems = ArrayList(gifItems)
        val diff = DiffUtil.calculateDiff(
            object : DiffUtil.Callback() {
                override fun getOldListSize(): Int = oldItems.size
                override fun getNewListSize(): Int = newItems.size
                override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                    oldItems[oldItemPosition].id == newItems[newItemPosition].id &&
                        oldItems[oldItemPosition].shareUrl == newItems[newItemPosition].shareUrl
                override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                    oldItems[oldItemPosition] == newItems[newItemPosition]
            },
        )
        gifItems.clear()
        gifItems.addAll(newItems)
        diff.dispatchUpdatesTo(gifAdapter)
    }

    private fun rebuildEmojiItems() {
        val newItems = ArrayList<EmojiRowItem>()
        categoryStartPositions.clear()
        val recents = loadRecents()
        val favorites = ime.emojiPrefs.favorites
        for ((catIndex, cat) in EmojiCatalog.categories.withIndex()) {
            val list = when (catIndex) {
                0 -> recents
                1 -> favorites
                else -> cat.emojis
            }
            if (list.isEmpty()) continue
            categoryStartPositions[catIndex] = newItems.size
            newItems += EmojiRowItem.Header(catIndex, context.getString(cat.titleRes))
            for (emoji in list) {
                if (catIndex <= 1) {
                    val base = EmojiCatalog.baseEmoji(emoji) ?: emoji
                    newItems += EmojiRowItem.Cell(catIndex, base, emoji)
                } else {
                    val display = if (EmojiCatalog.supportsSkinTone(emoji)) {
                        ime.emojiPrefs.preferredSkinTone(emoji) ?: emoji
                    } else {
                        emoji
                    }
                    newItems += EmojiRowItem.Cell(catIndex, emoji, display)
                }
            }
        }
        dispatchEmojiItems(newItems)
        updateEmptyState()
    }

    private fun filterEmojis(query: String) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            rebuildEmojiItems()
            return
        }
        val newItems = ArrayList<EmojiRowItem>()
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
            val base = EmojiCatalog.baseEmoji(emoji) ?: emoji
            val display = if (EmojiCatalog.supportsSkinTone(base)) {
                ime.emojiPrefs.preferredSkinTone(base) ?: emoji
            } else {
                emoji
            }
            newItems += EmojiRowItem.Cell(0, base, display)
        }
        dispatchEmojiItems(newItems)
        updateEmptyState()
    }

    private fun pickEmojiFromPanel(emoji: String) {
        dismissMagnifier(immediate = true)
        dismissSkinPopup()
        ime.hapticEngine.perform(this, KeyRole.Emoji, ime.sensoryPrefs.hapticIntensity, vibrates(context, ime.feedback.haptics))
        ime.keySoundEngine.play(KeyRole.Emoji, ime.sensoryPrefs.soundProfile, ime.sensoryPrefs.soundVolume)
        saveRecent(emoji)
        if (emoji != lastTappedEmoji) {
            previousTappedEmoji = lastTappedEmoji
            lastTappedEmoji = emoji
        }
        ime.engine.commitMediaText(emoji)
        refreshKitchenStrip()
    }

    private fun showMagnifier(anchor: View, emoji: String) {
        if (width <= 0 || height <= 0) return
        val bubbleW = dp(MAGNIFIER_WIDTH_DP)
        val bubbleH = dp(MAGNIFIER_HEIGHT_DP)
        val loc = IntArray(2)
        val myLoc = IntArray(2)
        anchor.getLocationInWindow(loc)
        getLocationInWindow(myLoc)
        val relLeft = loc[0] - myLoc[0] + (anchor.width - bubbleW) / 2
        val relTop = loc[1] - myLoc[1] - bubbleH - dp(6)
        val clampedLeft = relLeft.coerceIn(dp(4), maxOf(dp(4), width - bubbleW - dp(4)))
        val clampedTop = if (relTop >= dp(4)) {
            relTop
        } else {
            (loc[1] - myLoc[1] + anchor.height + dp(4)).coerceAtMost(maxOf(dp(4), height - bubbleH - dp(4)))
        }

        val lp = magnifierBubble.layoutParams as LayoutParams
        lp.leftMargin = clampedLeft
        lp.topMargin = clampedTop
        magnifierBubble.layoutParams = lp
        magnifierText.text = emoji
        magnifierText.typeface = activeEmojiTypeface
        magnifierBubble.animate().cancel()
        magnifierBubble.alpha = 1f
        magnifierBubble.visibility = VISIBLE
        if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
            magnifierBubble.scaleX = 0.88f
            magnifierBubble.scaleY = 0.88f
            magnifierBubble.animate().scaleX(1f).scaleY(1f).setDuration(70L).start()
        } else {
            magnifierBubble.scaleX = 1f
            magnifierBubble.scaleY = 1f
        }
    }

    private fun dismissMagnifier(immediate: Boolean = false) {
        if (magnifierBubble.visibility != VISIBLE) return
        magnifierBubble.animate().cancel()
        if (immediate || !android.animation.ValueAnimator.areAnimatorsEnabled()) {
            magnifierBubble.visibility = GONE
            magnifierBubble.alpha = 1f
            magnifierBubble.scaleX = 1f
            magnifierBubble.scaleY = 1f
            return
        }
        magnifierBubble.animate()
            .alpha(0f)
            .setDuration(90L)
            .withEndAction {
                magnifierBubble.visibility = GONE
                magnifierBubble.alpha = 1f
                magnifierBubble.scaleX = 1f
                magnifierBubble.scaleY = 1f
            }
            .start()
    }

    internal fun showPanelNotice(message: String) {
        removeCallbacks(dismissNoticeRunnable)
        panelNotice.text = message
        panelNotice.visibility = VISIBLE
        postDelayed(dismissNoticeRunnable, 2_000L)
    }

    private fun toggleFavoriteFromHold(anchor: View, displayEmoji: String) {
        dismissMagnifier(immediate = true)
        ime.hapticEngine.perform(anchor, KeyRole.LongPress, ime.sensoryPrefs.hapticIntensity, vibrates(context, ime.feedback.haptics))
        val added = ime.emojiPrefs.toggleFavorite(displayEmoji)
        rebuildEmojiItems()
        showPanelNotice(context.getString(if (added) R.string.emoji_favorite_added else R.string.emoji_favorite_removed))
    }

    private fun showSkinTonePopup(anchor: View, baseEmoji: String, displayEmoji: String) {
        val variants = EmojiCatalog.skinToneVariants(baseEmoji) ?: return
        dismissMagnifier(immediate = true)
        dismissSkinPopup()
        ime.hapticEngine.perform(anchor, KeyRole.LongPress, ime.sensoryPrefs.hapticIntensity, vibrates(context, ime.feedback.haptics))
        val overlay = FrameLayout(context).apply {
            isClickable = true
            setOnClickListener { dismissSkinPopup() }
        }
        val box = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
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
                typeface = activeEmojiTypeface
                includeFontPadding = false
                gravity = Gravity.CENTER
                setTextColor(look.panelInk)
                setOnClickListener {
                    ime.emojiPrefs.setPreferredSkinTone(baseEmoji, variant)
                    refreshVisibleSkinToneCells(baseEmoji, variant)
                    pickEmojiFromPanel(variant)
                }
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
        // Star button to pin/unpin favorite on skin-capable emojis.
        val isFav = ime.emojiPrefs.isFavorite(displayEmoji)
        val starDivider = View(context).apply { setBackgroundColor(look.panelEdge) }
        box.addView(starDivider, LinearLayout.LayoutParams(maxOf(1, dp(1)), dp(24)).apply {
            marginStart = dp(2)
            marginEnd = dp(2)
        })
        val starBtn = TextView(context).apply {
            text = if (isFav) "★" else "☆"
            textSize = 19f * fit.glyph
            includeFontPadding = false
            gravity = Gravity.CENTER
            setTextColor(if (isFav) look.accent else look.quiet)
            contentDescription = context.getString(if (isFav) R.string.emoji_favorite_remove else R.string.emoji_favorite_add)
            setOnClickListener {
                val added = ime.emojiPrefs.toggleFavorite(displayEmoji)
                dismissSkinPopup()
                rebuildEmojiItems()
                showPanelNotice(context.getString(if (added) R.string.emoji_favorite_added else R.string.emoji_favorite_removed))
            }
        }
        box.addView(starBtn, LinearLayout.LayoutParams(dp(34), cellH))

        val popupW = cellW * variants.size + dp(12 + 34 + 5)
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

    private fun refreshVisibleSkinToneCells(baseEmoji: String, variant: String) {
        for (i in emojiItems.indices) {
            val item = emojiItems[i]
            if (item is EmojiRowItem.Cell && item.categoryIndex >= 2 && item.baseEmoji == baseEmoji) {
                emojiItems[i] = item.copy(displayEmoji = variant)
                emojiAdapter.notifyItemChanged(i)
            }
        }
    }

    private fun refreshKitchenStrip() {
        val allowed = activeTab == Tab.Emojis &&
            !searchOpen &&
            ime.emojiPrefs.kitchenEnabled &&
            ime.engine.allowNetworkMedia
        if (!allowed) {
            kitchenRequestSeq.incrementAndGet()
            dispatchKitchenItems(emptyList())
            kitchenRecycler.visibility = GONE
            return
        }
        val recents = loadRecents()
        val primary = lastTappedEmoji ?: recents.firstOrNull()
        val secondary = previousTappedEmoji ?: recents.getOrNull(1)
        val catalog = ime.loadedKitchenCatalog
        val mashups = if (!primary.isNullOrEmpty() && catalog != null) {
            catalog.mashupsFor(primary, secondary, limit = 10)
        } else {
            emptyList()
        }
        dispatchKitchenItems(mashups)
        kitchenRecycler.visibility = if (mashups.isEmpty()) GONE else VISIBLE
    }

    private fun shareKitchenMashup(mashup: KitchenMashup) {
        if (!ime.engine.allowNetworkMedia) {
            refreshKitchenStrip()
            return
        }
        ime.hapticEngine.perform(this, KeyRole.Emoji, ime.sensoryPrefs.hapticIntensity, vibrates(context, ime.feedback.haptics))
        ime.keySoundEngine.play(KeyRole.Emoji, ime.sensoryPrefs.soundProfile, ime.sensoryPrefs.soundVolume)
        runGifApi {
            val file = ime.kitchenClient.prepareSharePng(context.cacheDir, mashup.url)
            val uri = if (file != null) {
                runCatching {
                    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                }.getOrNull()
            } else {
                null
            }
            mainHandler.post {
                if (destroyed) {
                    file?.delete()
                    return@post
                }
                if (!ime.engine.allowNetworkMedia) {
                    file?.delete()
                    refreshKitchenStrip()
                    return@post
                }
                val committed = uri != null && ime.engine.commitGif(uri, "image/png", mashup.description, null)
                if (!committed) {
                    file?.delete()
                    showPanelNotice(context.getString(R.string.media_kitchen_failed))
                }
            }
        }
    }

    private fun dismissSkinPopup() {
        skinOverlay?.let(::removeView)
        skinOverlay = null
    }

    private fun runGifApi(work: () -> Unit) {
        if (destroyed) return
        try {
            gifApiPool.execute(work)
        } catch (_: RejectedExecutionException) {
            // Pool already shut down by destroy().
        }
    }

    private fun runThumb(work: () -> Unit) {
        if (destroyed) return
        try {
            mediaThumbPool.execute(work)
        } catch (_: RejectedExecutionException) {
            // Pool already shut down by destroy().
        }
    }

    private data class GifKeySnapshot(val fingerprint: String, val hasKeys: Boolean)

    private fun readGifKeySnapshot(): GifKeySnapshot {
        val klipy = gifPreferences.effectiveKlipyKey
        val giphy = gifPreferences.effectiveGiphyKey
        val raw = "${klipy.orEmpty()}\u0000${giphy.orEmpty()}"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return GifKeySnapshot(
            fingerprint = digest.joinToString("") { "%02x".format(Locale.ROOT, it) },
            hasKeys = klipy != null || giphy != null,
        )
    }

    // ---- GIF logic ----

    private fun refreshGifTab() {
        if (!ime.engine.allowNetworkMedia) {
            pendingGifSearch?.let(mainHandler::removeCallbacks)
            pendingGifSearch = null
            gifRequestSeq.incrementAndGet()
            gifRecycler.alpha = 1f
            dispatchGifItems(emptyList())
            currentAttribution = ""
            gifHasLoadedOnce = false
            updateChromeVisibility()
            return
        }
        val q = currentQuery.trim()
        val seq = gifRequestSeq.incrementAndGet()
        runGifApi {
            val snap = readGifKeySnapshot()
            hasEffectiveGifKeys = snap.hasKeys
            mainHandler.post {
                if (destroyed || seq != gifRequestSeq.get()) return@post
                if (!ime.engine.allowNetworkMedia) {
                    refreshGifTab()
                    return@post
                }
                if (lastGifKeyFingerprint != null && snap.fingerprint != lastGifKeyFingerprint) {
                    gifHasLoadedOnce = false
                    lastGifLoadedQuery = null
                    dispatchGifItems(emptyList())
                    currentAttribution = ""
                    attributionLabel.text = ""
                }
                lastGifKeyFingerprint = snap.fingerprint
                if (!snap.hasKeys) {
                    gifRecycler.alpha = 1f
                    dispatchGifItems(emptyList())
                    currentAttribution = ""
                    attributionLabel.text = ""
                    updateChromeVisibility()
                    return@post
                }
                if (q.isEmpty() && gifHasLoadedOnce && lastGifLoadedQuery == "" && gifItems.isNotEmpty()) {
                    gifRecycler.alpha = 1f
                    updateChromeVisibility()
                    return@post
                }
                scheduleGifSearch(q, immediate = true)
            }
        }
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
        val query = rawQuery.trim()
        val seq = gifRequestSeq.incrementAndGet()
        val locale = Locale.getDefault().language.ifBlank { "es" }
        emptyNotice.text = context.getString(R.string.media_gif_loading)
        if (gifItems.isEmpty()) {
            emptyNotice.visibility = VISIBLE
            gifRecycler.alpha = 1f
        } else if (query.isNotEmpty()) {
            gifRecycler.alpha = 0.6f
            attributionLabel.text = context.getString(R.string.media_gif_loading)
            attributionLabel.visibility = VISIBLE
        }
        runGifApi {
            val snap = readGifKeySnapshot()
            hasEffectiveGifKeys = snap.hasKeys
            if (!snap.hasKeys) {
                mainHandler.post {
                    if (destroyed || seq != gifRequestSeq.get()) return@post
                    lastGifKeyFingerprint = snap.fingerprint
                    gifHasLoadedOnce = false
                    lastGifLoadedQuery = null
                    gifRecycler.alpha = 1f
                    dispatchGifItems(emptyList())
                    currentAttribution = ""
                    attributionLabel.text = ""
                    updateChromeVisibility()
                }
                return@runGifApi
            }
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
                lastGifKeyFingerprint = snap.fingerprint
                gifRecycler.alpha = 1f
                gifHasLoadedOnce = true
                lastGifLoadedQuery = query
                val newItems = result?.items.orEmpty()
                currentAttribution = result?.attributionText.orEmpty()
                attributionLabel.text = currentAttribution
                dispatchGifItems(newItems)
                updateChromeVisibility()
            }
        }
    }

    private fun updateEmptyState() {
        if (activeTab == Tab.Clipboard) {
            emptyNotice.visibility = GONE
            return
        }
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
        if (!hasEffectiveGifKeys) {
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
        ime.hapticEngine.perform(this, KeyRole.Emoji, ime.sensoryPrefs.hapticIntensity, vibrates(context, ime.feedback.haptics))
        ime.keySoundEngine.play(KeyRole.Emoji, ime.sensoryPrefs.soundProfile, ime.sensoryPrefs.soundVolume)
        val variant = selectShareVariant(item, ime.engine.acceptedImageMimeTypes)
        if (variant == null) {
            fallbackCopyGifLink(item)
            return
        }
        runGifApi {
            val file = ime.gifCache.prepareShareFile(context.cacheDir, variant.url)
            val uri = if (file != null) {
                runCatching {
                    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                }.getOrNull()
            } else {
                null
            }
            mainHandler.post {
                if (destroyed) {
                    file?.delete()
                    return@post
                }
                if (!ime.engine.allowNetworkMedia) {
                    file?.delete()
                    updateEmptyState()
                    return@post
                }
                val safeUrl = item.shareUrl.takeIf(::isSafeGifShareUrl)
                val linkUri = safeUrl?.let { runCatching { Uri.parse(it) }.getOrNull() }
                val committed = uri != null && ime.engine.commitGif(uri, variant.mimeType, item.title, linkUri)
                if (committed) {
                    if (searchOpen) setInlineSearch(false)
                } else {
                    file?.delete()
                    fallbackCopyGifLink(item)
                }
            }
        }
    }

    private fun fallbackCopyGifLink(item: GifItem) {
        if (!isSafeGifShareUrl(item.shareUrl)) {
            showPanelNotice(context.getString(R.string.media_gif_unavailable))
            return
        }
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

    private sealed class EmojiRowItem {
        abstract val categoryIndex: Int
        data class Header(override val categoryIndex: Int, val title: String) : EmojiRowItem()
        data class Cell(override val categoryIndex: Int, val baseEmoji: String, val displayEmoji: String) : EmojiRowItem()
    }

    private inner class KitchenAdapter : RecyclerView.Adapter<KitchenHolder>() {
        override fun getItemCount(): Int = kitchenItems.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): KitchenHolder {
            val container = FrameLayout(parent.context).apply {
                clipToOutline = true
                isFocusable = true
                layoutParams = RecyclerView.LayoutParams(dp(44), dp(44)).apply {
                    marginEnd = dp(6)
                }
            }
            val iv = ImageView(parent.context).apply {
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setPadding(dp(4), dp(4), dp(4), dp(4))
                layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
            }
            container.addView(iv)
            return KitchenHolder(container, iv)
        }

        override fun onBindViewHolder(holder: KitchenHolder, position: Int, payloads: MutableList<Any>) {
            if (payloads.isNotEmpty() && payloads.all { it === PAYLOAD_LOOK }) {
                holder.applyLook()
                return
            }
            super.onBindViewHolder(holder, position, payloads)
        }

        override fun onBindViewHolder(holder: KitchenHolder, position: Int) {
            holder.bind(kitchenItems[position])
        }

        override fun onViewRecycled(holder: KitchenHolder) {
            holder.clear()
        }
    }

    private inner class KitchenHolder(
        private val container: FrameLayout,
        private val image: ImageView,
    ) : RecyclerView.ViewHolder(container) {
        private val bgDrawable = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
        }
        private var boundUrl: String? = null

        init {
            container.background = bgDrawable
        }

        fun applyLook() {
            bgDrawable.setColor(look.panel)
            bgDrawable.setStroke(maxOf(1, dp(1)), look.panelEdge)
        }

        fun bind(mashup: KitchenMashup) {
            applyLook()
            container.contentDescription = mashup.description
            container.setOnClickListener { shareKitchenMashup(mashup) }

            val url = mashup.url
            boundUrl = url
            image.setImageDrawable(null)
            if (!ime.engine.allowNetworkMedia) return

            val cachedBitmap = kitchenBitmaps.get(url)
            if (cachedBitmap != null && !cachedBitmap.isRecycled) {
                image.setImageBitmap(cachedBitmap)
                return
            }
            val cached = ime.kitchenClient.getCached(url)
            if (cached != null) {
                decodeAndApply(url, cached)
                return
            }
            val seq = kitchenRequestSeq.get()
            runThumb {
                if (destroyed || !ime.engine.allowNetworkMedia || seq != kitchenRequestSeq.get()) return@runThumb
                val bytes = ime.kitchenClient.loadPng(url) ?: return@runThumb
                val bmp = decodeKitchenBitmap(bytes) ?: return@runThumb
                kitchenBitmaps.put(url, bmp)
                mainHandler.post {
                    if (destroyed || boundUrl != url || seq != kitchenRequestSeq.get()) return@post
                    image.setImageBitmap(bmp)
                }
            }
        }

        private fun decodeAndApply(url: String, bytes: ByteArray) {
            runThumb {
                val bmp = decodeKitchenBitmap(bytes) ?: return@runThumb
                kitchenBitmaps.put(url, bmp)
                mainHandler.post {
                    if (destroyed || boundUrl != url) return@post
                    image.setImageBitmap(bmp)
                }
            }
        }

        private fun decodeKitchenBitmap(bytes: ByteArray): Bitmap? = runCatching {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            var sample = 1
            while (opts.outWidth / (sample * 2) >= 128 && opts.outHeight / (sample * 2) >= 128) {
                sample *= 2
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        }.getOrNull()

        fun clear() {
            boundUrl = null
            image.setImageDrawable(null)
        }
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
                    textSize = activeEmojiSizeSp * fit.glyph
                    typeface = activeEmojiTypeface
                    includeFontPadding = false
                    gravity = Gravity.CENTER
                    setPadding(pad, 0, pad, 0)
                    layoutParams = RecyclerView.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, cellH)
                }
                EmojiHolder(tv)
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
            if (payloads.isNotEmpty() && payloads.all { it === PAYLOAD_LOOK }) {
                when (holder) {
                    is HeaderHolder -> {
                        holder.label.setTextColor(look.quiet)
                        look.shadowed(holder.label)
                    }
                    is EmojiHolder -> holder.applyLook()
                }
                return
            }
            super.onBindViewHolder(holder, position, payloads)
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
                    h.bind(item.baseEmoji, item.displayEmoji)
                }
            }
        }

        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            if (holder is EmojiHolder) holder.cancelHold()
        }
    }

    private class HeaderHolder(val label: TextView) : RecyclerView.ViewHolder(label)

    private inner class EmojiHolder(val label: TextView) : RecyclerView.ViewHolder(label) {
        private var currentBaseEmoji = ""
        private var currentDisplayEmoji = ""
        private var heldFired = false
        private val holdRunnable = Runnable {
            heldFired = true
            if (EmojiCatalog.supportsSkinTone(currentBaseEmoji)) {
                showSkinTonePopup(label, currentBaseEmoji, currentDisplayEmoji)
            } else {
                toggleFavoriteFromHold(label, currentDisplayEmoji)
            }
        }

        init {
            label.isFocusable = true
            label.setOnClickListener {
                pickEmojiFromPanel(currentDisplayEmoji)
            }
            label.setOnLongClickListener {
                if (EmojiCatalog.supportsSkinTone(currentBaseEmoji)) {
                    showSkinTonePopup(label, currentBaseEmoji, currentDisplayEmoji)
                } else {
                    toggleFavoriteFromHold(label, currentDisplayEmoji)
                }
                true
            }
            label.setOnTouchListener { v, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        heldFired = false
                        v.isPressed = true
                        v.alpha = 0.6f
                        showMagnifier(label, currentDisplayEmoji)
                        v.postDelayed(holdRunnable, KeyboardMetrics.HOLD_MS)
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (event.x < 0 || event.x > v.width || event.y < 0 || event.y > v.height) {
                            v.removeCallbacks(holdRunnable)
                            v.isPressed = false
                            v.alpha = 1f
                            dismissMagnifier()
                        }
                    }
                    MotionEvent.ACTION_UP -> {
                        v.removeCallbacks(holdRunnable)
                        val wasPressed = v.isPressed
                        v.isPressed = false
                        v.alpha = 1f
                        dismissMagnifier()
                        if (wasPressed && !heldFired) v.performClick()
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        v.removeCallbacks(holdRunnable)
                        v.isPressed = false
                        v.alpha = 1f
                        dismissMagnifier()
                    }
                }
                true
            }
        }

        fun applyLook() {
            label.textSize = activeEmojiSizeSp * fit.glyph
            label.typeface = activeEmojiTypeface
        }

        fun bind(baseEmoji: String, displayEmoji: String) {
            cancelHold()
            currentBaseEmoji = baseEmoji
            currentDisplayEmoji = displayEmoji
            label.text = displayEmoji
            label.textSize = activeEmojiSizeSp * fit.glyph
            label.typeface = activeEmojiTypeface
            label.contentDescription = displayEmoji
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

        override fun onBindViewHolder(holder: GifViewHolder, position: Int, payloads: MutableList<Any>) {
            if (payloads.isNotEmpty() && payloads.all { it === PAYLOAD_LOOK }) {
                holder.applyLook()
                return
            }
            super.onBindViewHolder(holder, position, payloads)
        }

        override fun onBindViewHolder(holder: GifViewHolder, position: Int) {
            holder.bind(gifItems[position])
        }

        override fun onViewRecycled(holder: GifViewHolder) {
            holder.stopAnimation()
        }

        override fun onViewDetachedFromWindow(holder: GifViewHolder) {
            holder.stopAnimation()
        }
    }

    private inner class GifViewHolder(
        private val container: FrameLayout,
        private val image: ImageView,
    ) : RecyclerView.ViewHolder(container) {
        private val bgDrawable = GradientDrawable().apply {
            cornerRadius = KeyboardMetrics.MEDIA_GIF_RADIUS * density
        }
        private var boundUrl: String? = null

        init {
            container.background = bgDrawable
        }

        fun applyLook() {
            bgDrawable.setColor(look.panel)
        }

        fun bind(item: GifItem) {
            stopAnimation()
            applyLook()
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
            val reqSeq = gifRequestSeq.get()
            runThumb {
                if (destroyed || !ime.engine.allowNetworkMedia || reqSeq != gifRequestSeq.get()) return@runThumb
                val bytes = ime.gifCache.loadThumbnail(url) ?: return@runThumb
                if (destroyed || reqSeq != gifRequestSeq.get()) return@runThumb
                val drawable = decodeGifDrawable(bytes) ?: return@runThumb
                mainHandler.post {
                    if (destroyed || boundUrl != url || reqSeq != gifRequestSeq.get()) {
                        (drawable as? AnimatedImageDrawable)?.stop()
                        return@post
                    }
                    applyDrawable(drawable)
                }
            }
        }

        private fun decodeAndApply(url: String, bytes: ByteArray) {
            val reqSeq = gifRequestSeq.get()
            runThumb {
                if (destroyed || reqSeq != gifRequestSeq.get()) return@runThumb
                val drawable = decodeGifDrawable(bytes) ?: return@runThumb
                mainHandler.post {
                    if (destroyed || boundUrl != url || reqSeq != gifRequestSeq.get()) {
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
        private val PAYLOAD_LOOK = Any()
        private const val KEY_RECENTS = "recent_emojis"
        private const val MAX_RECENTS = 32
        private const val GIF_SEARCH_DEBOUNCE_MS = 350L
        private const val KITCHEN_STRIP_HEIGHT_DP = 52
        private const val KITCHEN_BITMAP_CACHE_KB = 4 * 1024
        private const val MAGNIFIER_WIDTH_DP = 64
        private const val MAGNIFIER_HEIGHT_DP = 64
        private const val MAGNIFIER_TEXT_SP = 44f

        internal fun isSafeGifShareUrl(rawUrl: String?): Boolean {
            if (rawUrl.isNullOrBlank()) return false
            val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return false
            if (!"https".equals(uri.scheme, ignoreCase = true)) return false
            if (uri.rawUserInfo != null) return false
            if (uri.port != -1 && uri.port != 443) return false
            val host = uri.host?.lowercase(Locale.ROOT)?.trimEnd('.') ?: return false
            return host == "giphy.com" || host.endsWith(".giphy.com") ||
                host == "klipy.com" || host.endsWith(".klipy.com")
        }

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

    fun baseEmoji(emoji: String): String? {
        if (emoji in skinCapable) return emoji
        val sb = StringBuilder(emoji.length)
        var i = 0
        var strippedTone = false
        while (i < emoji.length) {
            val cp = emoji.codePointAt(i)
            val count = Character.charCount(cp)
            if (cp in 0x1F3FB..0x1F3FF) {
                strippedTone = true
            } else {
                sb.appendCodePoint(cp)
            }
            i += count
        }
        if (!strippedTone) return null
        val plain = sb.toString()
        if (plain in skinCapable) return plain
        val withFe0f = "$plain\uFE0F"
        if (withFe0f in skinCapable) return withFe0f
        return null
    }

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
        Category(R.string.emoji_category_favorites, "⭐", emptyList()),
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

package ly.anoma.hex.productivity

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import ly.anoma.hex.R
import ly.anoma.hex.keyboard.KeyboardLook
import ly.anoma.hex.keyboard.VisualInsetDrawable
import ly.anoma.hex.typing.LearnedModel
import ly.anoma.hex.useInter
import kotlin.math.roundToInt

/**
 * Reusable clipboard & quick-data list view styled with [KeyboardLook],
 * ready to embed as the 3rd tab ("Portapapeles") in MediaPanelView.
 */
@SuppressLint("ViewConstructor")
internal class ClipboardListView(
    context: Context,
    private var look: KeyboardLook,
    private val onPick: (String) -> Unit,
    private val onPinToggle: (ClipboardEntry) -> Unit = {},
    private val onDelete: (ClipboardEntry) -> Unit = {},
    private val onClearRecents: () -> Unit = {},
    var onSearchFocus: (() -> Unit)? = null,
    var onSaveAsSnippet: ((String) -> Unit)? = null,
    private val searchProvider: ((String) -> List<ClipboardEntry>)? = null,
) : LinearLayout(context) {

    enum class Filter { Recents, Pinned, QuickData }

    private sealed class RowItem {
        data class Clip(val entry: ClipboardEntry) : RowItem()
        data class Quick(val data: LearnedModel.QuickData) : RowItem()
    }

    private val density = resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).roundToInt()
    private val fit get() = look.fit(context)

    private var activeFilter = Filter.Recents
    private var secureMode = false
    private var searchQuery = ""
    private var recentsData: List<ClipboardEntry> = emptyList()
    private var pinnedData: List<ClipboardEntry> = emptyList()
    private var quickDataItems: List<LearnedModel.QuickData> = emptyList()
    private val visibleRows = ArrayList<RowItem>()
    private val expandedIds = HashSet<String>()

    private val topBar = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val chipScroller = HorizontalScrollView(context).apply {
        isHorizontalScrollBarEnabled = false
        overScrollMode = OVER_SCROLL_NEVER
    }
    private val chipRow = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
    private val recentsChip = TextView(context)
    private val pinnedChip = TextView(context)
    private val quickChip = TextView(context)
    private val clearButton = TextView(context)

    private val searchRow = LinearLayout(context).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        isFocusable = true
    }
    private val searchIcon = ImageView(context)
    private val searchText = TextView(context)
    private val searchClearBtn = ImageView(context)

    private val contentHost = FrameLayout(context)
    private val recycler = RecyclerView(context)
    private val adapter = ClipAdapter()

    private val noticeContainer = LinearLayout(context).apply {
        orientation = VERTICAL
        gravity = Gravity.CENTER
        visibility = GONE
    }
    private val noticeIcon = ImageView(context)
    private val noticeText = TextView(context)

    init {
        orientation = VERTICAL
        buildTopBar()
        buildSearchBar()
        buildContentArea()
        applyLook(look)
        rebuildVisibleRows()
    }

    private fun buildSearchBar() {
        searchRow.apply {
            setPadding(dp(10), 0, 0, 0)
            setOnClickListener {
                onSearchFocus?.invoke()
            }
        }
        searchIcon.apply {
            setImageResource(R.drawable.ic_action_search)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        searchText.apply {
            textSize = 12.5f * fit.stripGlyph
            useInter(450)
            includeFontPadding = false
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        searchClearBtn.apply {
            setImageResource(R.drawable.ic_cancel)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(11), dp(11), dp(11), dp(11))
            contentDescription = context.getString(R.string.media_clear_search)
            visibility = GONE
            isFocusable = true
            setOnClickListener {
                setSearchQuery("")
            }
        }
        searchRow.addView(searchIcon, LayoutParams(dp(15), dp(15)).apply { marginEnd = dp(8) })
        searchRow.addView(searchText, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        searchRow.addView(searchClearBtn, LayoutParams(dp(40), dp(40)))
        addView(
            searchRow,
            LayoutParams(LayoutParams.MATCH_PARENT, dp(40)).apply {
                marginStart = dp(8)
                marginEnd = dp(8)
                bottomMargin = dp(4)
            },
        )
        paintSearchBar()
    }

    private fun buildTopBar() {
        topBar.setPadding(dp(8), dp(4), dp(8), dp(4))

        fun setupChip(chip: TextView, label: String, filter: Filter) {
            chip.apply {
                text = label
                textSize = 12.5f * fit.stripGlyph
                useInter(550)
                includeFontPadding = false
                gravity = Gravity.CENTER
                maxLines = 1
                setPadding(dp(11), 0, dp(11), 0)
                minHeight = dp(40)
                isFocusable = true
                setOnClickListener {
                    if (activeFilter != filter) {
                        activeFilter = filter
                        paintChips()
                        rebuildVisibleRows()
                    }
                }
            }
            chipRow.addView(
                chip,
                LayoutParams(LayoutParams.WRAP_CONTENT, dp(40)).apply {
                    marginEnd = dp(6)
                },
            )
        }

        setupChip(recentsChip, context.getString(R.string.clipboard_filter_recents), Filter.Recents)
        setupChip(pinnedChip, context.getString(R.string.clipboard_filter_pinned), Filter.Pinned)
        setupChip(quickChip, context.getString(R.string.clipboard_filter_quick), Filter.QuickData)

        chipScroller.addView(chipRow, FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        topBar.addView(chipScroller, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

        clearButton.apply {
            text = context.getString(R.string.clipboard_clear)
            textSize = 12f * fit.stripGlyph
            useInter(600)
            includeFontPadding = false
            gravity = Gravity.CENTER
            maxLines = 1
            setPadding(dp(10), 0, dp(10), 0)
            minHeight = dp(40)
            isFocusable = true
            setOnClickListener {
                onClearRecents()
            }
        }
        topBar.addView(clearButton, LayoutParams(LayoutParams.WRAP_CONTENT, dp(40)))
        addView(topBar, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
    }

    private fun buildContentArea() {
        recycler.apply {
            layoutManager = LinearLayoutManager(context)
            adapter = this@ClipboardListView.adapter
            itemAnimator = null
            overScrollMode = OVER_SCROLL_NEVER
            setPadding(dp(8), dp(2), dp(8), dp(6))
            clipToPadding = false
        }

        noticeIcon.apply {
            setImageResource(R.drawable.ic_lock)
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        noticeText.apply {
            gravity = Gravity.CENTER
            textSize = 13.5f * fit.glyph
            useInter(450)
            includeFontPadding = false
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        noticeContainer.addView(noticeIcon, LayoutParams(dp(22), dp(22)).apply { bottomMargin = dp(4) })
        noticeContainer.addView(noticeText, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        contentHost.addView(recycler, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        contentHost.addView(noticeContainer, FrameLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(contentHost, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
    }

    fun setSearchQuery(query: String) {
        if (searchQuery == query) return
        searchQuery = query
        paintSearchBar()
        rebuildVisibleRows()
    }

    fun setSecureMode(secure: Boolean) {
        if (secureMode == secure) return
        secureMode = secure
        rebuildVisibleRows()
    }

    fun refresh(
        recents: List<ClipboardEntry>,
        pinned: List<ClipboardEntry>,
        quickData: List<LearnedModel.QuickData>,
    ) {
        recentsData = recents
        pinnedData = pinned
        quickDataItems = quickData
        rebuildVisibleRows()
    }

    fun applyLook(nextLook: KeyboardLook) {
        look = nextLook
        paintChips()
        paintSearchBar()
        clearButton.setTextColor(look.accent)
        look.shadowed(clearButton)
        noticeIcon.imageTintList = ColorStateList.valueOf(look.quiet)
        noticeText.setTextColor(look.quiet)
        if (adapter.itemCount > 0) {
            adapter.notifyItemRangeChanged(0, adapter.itemCount, PAYLOAD_LOOK)
        }
    }

    private fun paintSearchBar() {
        searchRow.background = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(look.panel)
            setStroke(maxOf(1, dp(1)), look.panelEdge)
        }
        searchIcon.imageTintList = ColorStateList.valueOf(look.quiet)
        searchClearBtn.imageTintList = ColorStateList.valueOf(look.quiet)
        if (searchQuery.isEmpty()) {
            searchText.text = context.getString(R.string.media_search)
            searchText.setTextColor(look.quiet)
            searchClearBtn.visibility = GONE
        } else {
            searchText.text = searchQuery
            searchText.setTextColor(look.panelInk)
            searchClearBtn.visibility = VISIBLE
        }
    }

    private fun paintChips() {
        fun paintChip(view: TextView, selected: Boolean) {
            view.setTextColor(if (selected) look.active else look.quiet)
            val visualH = dp(28)
            val touchH = dp(40)
            val insetY = (touchH - visualH) / 2
            view.background = VisualInsetDrawable(
                GradientDrawable().apply {
                    cornerRadius = dp(14).toFloat()
                    if (selected) {
                        setColor(look.highlight)
                        setStroke(maxOf(1, dp(1)), look.accent)
                    } else {
                        setColor(look.panel)
                        setStroke(maxOf(1, dp(1)), look.panelEdge)
                    }
                },
                0,
                insetY,
                0,
                insetY,
            )
        }
        paintChip(recentsChip, activeFilter == Filter.Recents)
        paintChip(pinnedChip, activeFilter == Filter.Pinned)
        paintChip(quickChip, activeFilter == Filter.QuickData)
    }

    private fun rebuildVisibleRows() {
        val newRows = ArrayList<RowItem>()
        if (secureMode) {
            searchRow.visibility = GONE
            recycler.visibility = GONE
            clearButton.visibility = GONE
            noticeIcon.visibility = VISIBLE
            noticeText.text = context.getString(R.string.clipboard_hidden_secure)
            noticeContainer.visibility = VISIBLE
            dispatchRows(newRows)
            return
        }

        searchRow.visibility = VISIBLE
        val trimmedQuery = searchQuery.trim()
        if (trimmedQuery.isNotEmpty() && activeFilter != Filter.QuickData) {
            val matches = searchProvider?.invoke(trimmedQuery)
                ?: run {
                    val combined = ArrayList<ClipboardEntry>(pinnedData.size + recentsData.size)
                    combined.addAll(pinnedData)
                    combined.addAll(recentsData)
                    combined.filter { it.text.contains(trimmedQuery, ignoreCase = true) }
                }
            matches.forEach { newRows.add(RowItem.Clip(it)) }
        } else {
            when (activeFilter) {
                Filter.Recents -> recentsData.forEach { newRows.add(RowItem.Clip(it)) }
                Filter.Pinned -> pinnedData.forEach { newRows.add(RowItem.Clip(it)) }
                Filter.QuickData -> {
                    val items = if (trimmedQuery.isEmpty()) quickDataItems else quickDataItems.filter {
                        it.label.contains(trimmedQuery, ignoreCase = true) ||
                            it.value.contains(trimmedQuery, ignoreCase = true)
                    }
                    items.forEach { newRows.add(RowItem.Quick(it)) }
                }
            }
        }

        clearButton.visibility =
            if (trimmedQuery.isEmpty() && activeFilter == Filter.Recents && recentsData.isNotEmpty()) VISIBLE else GONE

        if (newRows.isEmpty()) {
            recycler.visibility = GONE
            noticeIcon.visibility = GONE
            noticeText.text = context.getString(
                when (activeFilter) {
                    Filter.Recents -> R.string.clipboard_empty_recents
                    Filter.Pinned -> R.string.clipboard_empty_pinned
                    Filter.QuickData -> R.string.clipboard_empty_quick
                },
            )
            noticeContainer.visibility = VISIBLE
        } else {
            noticeContainer.visibility = GONE
            recycler.visibility = VISIBLE
        }
        dispatchRows(newRows)
    }

    private fun dispatchRows(newRows: List<RowItem>) {
        val oldRows = ArrayList(visibleRows)
        val diff = DiffUtil.calculateDiff(
            object : DiffUtil.Callback() {
                override fun getOldListSize(): Int = oldRows.size
                override fun getNewListSize(): Int = newRows.size

                override fun areItemsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean {
                    val old = oldRows[oldItemPosition]
                    val next = newRows[newItemPosition]
                    return when {
                        old is RowItem.Clip && next is RowItem.Clip -> old.entry.id == next.entry.id
                        old is RowItem.Quick && next is RowItem.Quick ->
                            old.data.label == next.data.label && old.data.value == next.data.value
                        else -> false
                    }
                }

                override fun areContentsTheSame(oldItemPosition: Int, newItemPosition: Int): Boolean =
                    oldRows[oldItemPosition] == newRows[newItemPosition]
            },
        )
        visibleRows.clear()
        visibleRows.addAll(newRows)
        diff.dispatchUpdatesTo(adapter)
    }

    private fun formatAge(timestampMs: Long): String {
        val elapsedMs = maxOf(0L, System.currentTimeMillis() - timestampMs)
        val minutes = elapsedMs / 60_000L
        return when {
            minutes < 1L -> context.getString(R.string.clipboard_age_now)
            minutes < 60L -> context.getString(R.string.clipboard_age_minutes, minutes.toInt())
            else -> context.getString(R.string.clipboard_age_hours, (minutes / 60L).toInt())
        }
    }

    private inner class ClipAdapter : RecyclerView.Adapter<ClipAdapter.Holder>() {
        inner class Holder(
            val card: LinearLayout,
            val cardBg: GradientDrawable,
            val metaRow: LinearLayout,
            val metaLabel: TextView,
            val otpBadge: TextView,
            val otpBg: GradientDrawable,
            val preview: TextView,
            val expandBtn: TextView,
            val snippetBtn: TextView,
            val pinBtn: ImageView,
            val deleteBtn: ImageView,
            val pinnedDrawable: PinDrawable,
            val unpinnedDrawable: PinDrawable,
        ) : RecyclerView.ViewHolder(card)

        override fun getItemCount(): Int = visibleRows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val cardBg = GradientDrawable().apply { cornerRadius = dp(10).toFloat() }
            val otpBg = GradientDrawable().apply { cornerRadius = dp(6).toFloat() }
            val card = LinearLayout(parent.context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = cardBg
                setPadding(dp(12), dp(6), dp(2), dp(6))
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    bottomMargin = dp(6)
                }
            }

            val textCol = LinearLayout(parent.context).apply {
                orientation = VERTICAL
            }
            val metaRow = LinearLayout(parent.context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val metaLabel = TextView(parent.context).apply {
                textSize = 11f * fit.glyph
                useInter(600)
                includeFontPadding = false
                maxLines = 1
            }
            val otpBadge = TextView(parent.context).apply {
                textSize = 10.5f * fit.glyph
                useInter(600)
                includeFontPadding = false
                maxLines = 1
                background = otpBg
                setPadding(dp(6), dp(2), dp(6), dp(2))
                visibility = GONE
            }
            metaRow.addView(metaLabel, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
            metaRow.addView(
                otpBadge,
                LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(8)
                },
            )

            val preview = TextView(parent.context).apply {
                textSize = 13.5f * fit.glyph
                useInter(450)
                includeFontPadding = false
                maxLines = COLLAPSED_MAX_LINES
                ellipsize = TextUtils.TruncateAt.END
            }
            textCol.addView(metaRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(3)
            })
            textCol.addView(preview, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            card.addView(textCol, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

            val expandBtn = TextView(parent.context).apply {
                textSize = 14f * fit.glyph
                useInter(600)
                includeFontPadding = false
                gravity = Gravity.CENTER
                isFocusable = true
                visibility = GONE
            }
            val snippetBtn = TextView(parent.context).apply {
                text = ";+"
                textSize = 11.5f * fit.glyph
                useInter(600)
                includeFontPadding = false
                gravity = Gravity.CENTER
                contentDescription = context.getString(R.string.flagship_snippets_add)
                isFocusable = true
                visibility = GONE
            }
            val pinBtn = ImageView(parent.context).apply {
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setPadding(dp(11), dp(11), dp(11), dp(11))
                isFocusable = true
            }
            val deleteBtn = ImageView(parent.context).apply {
                setImageResource(R.drawable.ic_cancel)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setPadding(dp(11), dp(11), dp(11), dp(11))
                contentDescription = context.getString(R.string.clipboard_delete)
                isFocusable = true
            }
            card.addView(expandBtn, LayoutParams(dp(40), dp(40)))
            card.addView(snippetBtn, LayoutParams(dp(40), dp(40)))
            card.addView(pinBtn, LayoutParams(dp(40), dp(40)))
            card.addView(deleteBtn, LayoutParams(dp(40), dp(40)))

            return Holder(
                card,
                cardBg,
                metaRow,
                metaLabel,
                otpBadge,
                otpBg,
                preview,
                expandBtn,
                snippetBtn,
                pinBtn,
                deleteBtn,
                PinDrawable(look.accent, filled = true),
                PinDrawable(look.quiet, filled = false),
            )
        }

        override fun onBindViewHolder(holder: Holder, position: Int, payloads: MutableList<Any>) {
            if (payloads.isNotEmpty() && payloads.all { it === PAYLOAD_LOOK }) {
                applyHolderLook(holder, visibleRows.getOrNull(position))
                return
            }
            super.onBindViewHolder(holder, position, payloads)
        }

        private fun applyHolderLook(holder: Holder, item: RowItem?) {
            holder.cardBg.setColor(look.panel)
            holder.cardBg.setStroke(maxOf(1, dp(1)), look.panelEdge)
            holder.preview.setTextColor(look.panelInk)
            holder.pinnedDrawable.setColor(look.accent)
            holder.unpinnedDrawable.setColor(look.quiet)
            holder.expandBtn.setTextColor(look.quiet)
            holder.snippetBtn.setTextColor(look.accent)
            holder.deleteBtn.imageTintList = ColorStateList.valueOf(look.quiet)
            when (item) {
                is RowItem.Clip -> {
                    holder.metaLabel.setTextColor(if (item.entry.pinned) look.accent else look.quiet)
                    if (item.entry.otpCode != null) {
                        holder.otpBadge.setTextColor(look.active)
                        holder.otpBg.setColor(look.highlight)
                    }
                    holder.pinBtn.invalidate()
                }
                is RowItem.Quick -> holder.metaLabel.setTextColor(look.accent)
                null -> Unit
            }
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = visibleRows[position]
            holder.cardBg.setColor(look.panel)
            holder.cardBg.setStroke(maxOf(1, dp(1)), look.panelEdge)
            holder.preview.setTextColor(look.panelInk)
            holder.pinnedDrawable.setColor(look.accent)
            holder.unpinnedDrawable.setColor(look.quiet)

            when (item) {
                is RowItem.Clip -> {
                    val entry = item.entry
                    val age = formatAge(entry.timestampMs)
                    holder.metaLabel.text = if (entry.pinned) context.getString(R.string.clipboard_meta_pinned, age) else age
                    holder.metaLabel.setTextColor(if (entry.pinned) look.accent else look.quiet)

                    if (entry.otpCode != null) {
                        holder.otpBadge.text = context.getString(R.string.clipboard_otp_badge, entry.otpCode)
                        holder.otpBadge.setTextColor(look.active)
                        holder.otpBg.setColor(look.highlight)
                        holder.otpBadge.visibility = VISIBLE
                    } else {
                        holder.otpBadge.visibility = GONE
                    }

                    val trimmed = entry.text.trim()
                    val expandable = trimmed.length > EXPAND_CHAR_THRESHOLD || '\n' in trimmed
                    val expanded = expandable && entry.id in expandedIds
                    holder.preview.text = trimmed
                    holder.preview.maxLines = if (expanded) EXPANDED_MAX_LINES else COLLAPSED_MAX_LINES

                    val toggleExpand = {
                        val pos = holder.bindingAdapterPosition
                        if (pos != RecyclerView.NO_POSITION) {
                            if (!expandedIds.add(entry.id)) expandedIds.remove(entry.id)
                            notifyItemChanged(pos)
                        }
                    }
                    if (expandable) {
                        holder.expandBtn.visibility = VISIBLE
                        holder.expandBtn.text = if (expanded) "▴" else "▾"
                        holder.expandBtn.contentDescription = context.getString(
                            if (expanded) R.string.clipboard_collapse else R.string.clipboard_expand,
                        )
                        holder.expandBtn.setTextColor(look.quiet)
                        holder.expandBtn.setOnClickListener {
                            toggleExpand()
                        }
                        holder.preview.setOnClickListener {
                            toggleExpand()
                        }
                    } else {
                        holder.expandBtn.visibility = GONE
                        holder.expandBtn.contentDescription = null
                        holder.expandBtn.setOnClickListener(null)
                        holder.preview.setOnClickListener {
                            onPick(entry.text)
                        }
                    }

                    val saveSnippet = onSaveAsSnippet
                    if (saveSnippet != null && entry.otpCode == null) {
                        holder.snippetBtn.visibility = VISIBLE
                        holder.snippetBtn.setTextColor(look.accent)
                        holder.snippetBtn.setOnClickListener {
                            saveSnippet(entry.text)
                        }
                    } else {
                        holder.snippetBtn.visibility = GONE
                        holder.snippetBtn.setOnClickListener(null)
                    }

                    if (entry.otpCode != null) {
                        holder.pinBtn.visibility = GONE
                        holder.pinBtn.setOnClickListener(null)
                    } else {
                        holder.pinBtn.visibility = VISIBLE
                        holder.pinBtn.setImageDrawable(if (entry.pinned) holder.pinnedDrawable else holder.unpinnedDrawable)
                        holder.pinBtn.contentDescription = context.getString(
                            if (entry.pinned) R.string.clipboard_unpin else R.string.clipboard_pin,
                        )
                        holder.pinBtn.setOnClickListener {
                            onPinToggle(entry)
                        }
                    }

                    holder.deleteBtn.visibility = VISIBLE
                    holder.deleteBtn.imageTintList = ColorStateList.valueOf(look.quiet)
                    holder.deleteBtn.setOnClickListener {
                        onDelete(entry)
                    }

                    holder.card.setOnClickListener {
                        onPick(entry.text)
                    }
                }
                is RowItem.Quick -> {
                    val quick = item.data
                    holder.metaLabel.text = quick.label
                    holder.metaLabel.setTextColor(look.accent)
                    holder.otpBadge.visibility = GONE
                    holder.preview.text = quick.value
                    holder.preview.maxLines = COLLAPSED_MAX_LINES
                    holder.preview.setOnClickListener(null)
                    holder.expandBtn.visibility = GONE
                    holder.expandBtn.contentDescription = null
                    holder.expandBtn.setOnClickListener(null)
                    holder.snippetBtn.visibility = GONE
                    holder.snippetBtn.setOnClickListener(null)
                    holder.pinBtn.visibility = GONE
                    holder.deleteBtn.visibility = GONE
                    holder.card.setOnClickListener {
                        onPick(quick.value)
                    }
                }
            }
        }
    }

    private companion object {
        val PAYLOAD_LOOK = Any()
        const val COLLAPSED_MAX_LINES = 2
        const val EXPANDED_MAX_LINES = 12
        const val EXPAND_CHAR_THRESHOLD = 60
    }

    private class PinDrawable(
        color: Int,
        private val filled: Boolean,
    ) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            style = if (filled) Paint.Style.FILL_AND_STROKE else Paint.Style.STROKE
            strokeWidth = 2.2f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val path = Path()

        fun setColor(color: Int) {
            if (paint.color != color) {
                paint.color = color
                invalidateSelf()
            }
        }

        override fun draw(canvas: Canvas) {
            val b = bounds
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            if (w <= 0f || h <= 0f) return
            val cx = b.left + w * 0.5f
            val top = b.top + h * 0.16f

            paint.strokeWidth = maxOf(1.5f, w * 0.09f)
            path.reset()
            path.moveTo(cx - w * 0.22f, top)
            path.lineTo(cx + w * 0.22f, top)
            path.lineTo(cx + w * 0.14f, top + h * 0.30f)
            path.lineTo(cx + w * 0.28f, top + h * 0.44f)
            path.lineTo(cx - w * 0.28f, top + h * 0.44f)
            path.lineTo(cx - w * 0.14f, top + h * 0.30f)
            path.close()
            canvas.drawPath(path, paint)

            // Needle stem
            canvas.drawLine(cx, top + h * 0.44f, cx, b.top + h * 0.86f, paint)
        }

        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(colorFilter: ColorFilter?) { paint.colorFilter = colorFilter }
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }
}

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
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import ly.anoma.hex.R
import ly.anoma.hex.keyboard.KeyboardLook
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
    private var recentsData: List<ClipboardEntry> = emptyList()
    private var pinnedData: List<ClipboardEntry> = emptyList()
    private var quickDataItems: List<LearnedModel.QuickData> = emptyList()
    private val visibleRows = ArrayList<RowItem>()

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
        buildContentArea()
        applyLook(look)
        rebuildVisibleRows()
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
                setPadding(dp(11), dp(6), dp(11), dp(6))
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
                LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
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
            setPadding(dp(10), dp(6), dp(10), dp(6))
            isFocusable = true
            setOnClickListener {
                performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onClearRecents()
            }
        }
        topBar.addView(clearButton, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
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
        clearButton.setTextColor(look.accent)
        look.shadowed(clearButton)
        noticeIcon.imageTintList = ColorStateList.valueOf(look.quiet)
        noticeText.setTextColor(look.quiet)
        adapter.notifyDataSetChanged()
    }

    private fun paintChips() {
        fun paintChip(view: TextView, selected: Boolean) {
            view.setTextColor(if (selected) look.active else look.quiet)
            view.background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                if (selected) {
                    setColor(look.highlight)
                    setStroke(maxOf(1, dp(1)), look.accent)
                } else {
                    setColor(look.panel)
                    setStroke(maxOf(1, dp(1)), look.panelEdge)
                }
            }
        }
        paintChip(recentsChip, activeFilter == Filter.Recents)
        paintChip(pinnedChip, activeFilter == Filter.Pinned)
        paintChip(quickChip, activeFilter == Filter.QuickData)
    }

    private fun rebuildVisibleRows() {
        visibleRows.clear()
        if (secureMode) {
            recycler.visibility = GONE
            clearButton.visibility = GONE
            noticeIcon.visibility = VISIBLE
            noticeText.text = context.getString(R.string.clipboard_hidden_secure)
            noticeContainer.visibility = VISIBLE
            adapter.notifyDataSetChanged()
            return
        }

        when (activeFilter) {
            Filter.Recents -> recentsData.forEach { visibleRows.add(RowItem.Clip(it)) }
            Filter.Pinned -> pinnedData.forEach { visibleRows.add(RowItem.Clip(it)) }
            Filter.QuickData -> quickDataItems.forEach { visibleRows.add(RowItem.Quick(it)) }
        }

        clearButton.visibility =
            if (activeFilter == Filter.Recents && recentsData.isNotEmpty()) VISIBLE else GONE

        if (visibleRows.isEmpty()) {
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
        adapter.notifyDataSetChanged()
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
            val metaRow: LinearLayout,
            val metaLabel: TextView,
            val otpBadge: TextView,
            val preview: TextView,
            val pinBtn: ImageView,
            val deleteBtn: ImageView,
        ) : RecyclerView.ViewHolder(card)

        override fun getItemCount(): Int = visibleRows.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val card = LinearLayout(parent.context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(8), dp(6), dp(8))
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
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            textCol.addView(metaRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(3)
            })
            textCol.addView(preview, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            card.addView(textCol, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))

            val pinBtn = ImageView(parent.context).apply {
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setPadding(dp(8), dp(8), dp(8), dp(8))
                isFocusable = true
            }
            val deleteBtn = ImageView(parent.context).apply {
                setImageResource(R.drawable.ic_cancel)
                scaleType = ImageView.ScaleType.CENTER_INSIDE
                setPadding(dp(8), dp(8), dp(8), dp(8))
                contentDescription = context.getString(R.string.clipboard_delete)
                isFocusable = true
            }
            card.addView(pinBtn, LayoutParams(dp(34), dp(34)))
            card.addView(deleteBtn, LayoutParams(dp(34), dp(34)))

            return Holder(card, metaRow, metaLabel, otpBadge, preview, pinBtn, deleteBtn)
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val item = visibleRows[position]
            holder.card.background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(look.panel)
                setStroke(maxOf(1, dp(1)), look.panelEdge)
            }
            holder.preview.setTextColor(look.panelInk)

            when (item) {
                is RowItem.Clip -> {
                    val entry = item.entry
                    val age = formatAge(entry.timestampMs)
                    holder.metaLabel.text = if (entry.pinned) context.getString(R.string.clipboard_meta_pinned, age) else age
                    holder.metaLabel.setTextColor(if (entry.pinned) look.accent else look.quiet)

                    if (entry.otpCode != null) {
                        holder.otpBadge.text = context.getString(R.string.clipboard_otp_badge, entry.otpCode)
                        holder.otpBadge.setTextColor(look.active)
                        holder.otpBadge.background = GradientDrawable().apply {
                            cornerRadius = dp(6).toFloat()
                            setColor(look.highlight)
                        }
                        holder.otpBadge.visibility = VISIBLE
                    } else {
                        holder.otpBadge.visibility = GONE
                    }

                    holder.preview.text = entry.text.trim()

                    val pinColor = if (entry.pinned) look.accent else look.quiet
                    holder.pinBtn.visibility = VISIBLE
                    holder.pinBtn.setImageDrawable(PinDrawable(pinColor, filled = entry.pinned))
                    holder.pinBtn.contentDescription = context.getString(
                        if (entry.pinned) R.string.clipboard_unpin else R.string.clipboard_pin,
                    )
                    holder.pinBtn.setOnClickListener {
                        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        onPinToggle(entry)
                    }

                    holder.deleteBtn.visibility = VISIBLE
                    holder.deleteBtn.imageTintList = ColorStateList.valueOf(look.quiet)
                    holder.deleteBtn.setOnClickListener {
                        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        onDelete(entry)
                    }

                    holder.card.setOnClickListener {
                        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        onPick(entry.text)
                    }
                }
                is RowItem.Quick -> {
                    val quick = item.data
                    holder.metaLabel.text = quick.label
                    holder.metaLabel.setTextColor(look.accent)
                    holder.otpBadge.visibility = GONE
                    holder.preview.text = quick.value
                    holder.pinBtn.visibility = GONE
                    holder.deleteBtn.visibility = GONE
                    holder.card.setOnClickListener {
                        performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                        onPick(quick.value)
                    }
                }
            }
        }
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

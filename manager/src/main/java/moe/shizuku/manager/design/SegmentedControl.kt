package moe.shizuku.manager.design

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import moe.shizuku.manager.R

/**
 * iOS-like segmented control (2..4 segments, 32dp tall).
 * The selected segment is a raised rounded rect that slides with a short animation.
 */
class SegmentedControl @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val items = ArrayList<CharSequence>()
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val indicatorPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val selectedTextPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    private var indicatorPosition = 0f

    var onSelectedListener: ((Int) -> Unit)? = null

    var selectedIndex: Int = 0
        private set

    init {
        isClickable = true
        isFocusable = true
        minimumHeight = Tokens.dimen(context, R.dimen.ios_segment_height)
        val textSize = resources.getDimension(R.dimen.ios_text_footnote)
        textPaint.textSize = textSize
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.color = Tokens.color(context, R.color.ios_label_primary)
        textPaint.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        selectedTextPaint.textSize = textSize
        selectedTextPaint.textAlign = Paint.Align.CENTER
        selectedTextPaint.color = Tokens.color(context, R.color.ios_label_primary)
        selectedTextPaint.typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        trackPaint.color = Tokens.color(context, R.color.ios_fill_quaternary)
        indicatorPaint.color = Tokens.color(context, R.color.ios_bg_card)
    }

    fun setItems(newItems: List<CharSequence>) {
        items.clear()
        items.addAll(newItems)
        selectedIndex = selectedIndex.coerceIn(0, (items.size - 1).coerceAtLeast(0))
        indicatorPosition = selectedIndex.toFloat()
        requestLayout()
        invalidate()
    }

    fun setSelected(index: Int, notify: Boolean = false) {
        if (index !in items.indices) {
            return
        }
        val changed = index != selectedIndex
        selectedIndex = index
        indicatorPosition = index.toFloat()
        invalidate()
        if (notify && changed) {
            onSelectedListener?.invoke(index)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val height = Tokens.dimen(context, R.dimen.ios_segment_height)
        setMeasuredDimension(
            getDefaultSize(suggestedMinimumWidth, widthMeasureSpec),
            resolveSize(height, heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (items.isEmpty()) {
            return
        }

        val radius = Tokens.dimenF(context, R.dimen.ios_radius_control) - Tokens.dpF(context, 2f)
        val padding = Tokens.dpF(context, 2f)
        val top = padding
        val bottom = height - padding

        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), radius, radius, trackPaint)

        val segmentWidth = width.toFloat() / items.size
        val indicatorLeft = indicatorPosition * segmentWidth + padding
        val indicatorRight = indicatorLeft + segmentWidth - padding * 2f
        canvas.drawRoundRect(
            indicatorLeft,
            top,
            indicatorRight,
            bottom,
            radius,
            radius,
            indicatorPaint
        )

        val textBaseline = height / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
        for ((index, item) in items.withIndex()) {
            val centerX = segmentWidth * index + segmentWidth / 2f
            val paint = if (index == selectedIndex) selectedTextPaint else textPaint
            canvas.drawText(item.toString(), centerX, textBaseline, paint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled || items.isEmpty()) {
            return false
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> return true
            MotionEvent.ACTION_UP -> {
                val index = (event.x / (width.toFloat() / items.size)).toInt().coerceIn(0, items.size - 1)
                if (index != selectedIndex) {
                    Tokens.haptic(this)
                    setSelected(index, notify = true)
                }
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.TabWidget"
        info.isClickable = true
        info.text = items.getOrNull(selectedIndex)
    }
}

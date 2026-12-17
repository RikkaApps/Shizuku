package moe.shizuku.manager.design

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.PathInterpolator
import androidx.core.graphics.ColorUtils
import moe.shizuku.manager.R

/**
 * iOS-like switch: 51x31dp track with a 27dp thumb, animated colour + position,
 * light haptic on user toggle.
 *
 * `setChecked(..., notify = false)` is used when binding data so that listeners
 * are not triggered by the initial state.
 */
class IosSwitch @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Tokens.color(context, R.color.ios_switch_thumb) }
    private val thumbShadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x26000000 }

    private val trackOn = Tokens.color(context, R.color.ios_switch_on)
    private val trackOff = Tokens.color(context, R.color.ios_switch_off)

    private var progress = 0f
    private var animator: ValueAnimator? = null

    private var checkedState = false

    /** Listener invoked only for user initiated changes. */
    var onCheckedChangeListener: ((Boolean) -> Unit)? = null

    val isChecked: Boolean
        get() = checkedState

    init {
        isClickable = true
        isFocusable = true
        setOnClickListener { setChecked(!checkedState, animate = true, notify = true, haptic = true) }
    }

    fun setChecked(checked: Boolean, animate: Boolean = true, notify: Boolean = false, haptic: Boolean = false) {
        if (checkedState == checked) {
            return
        }
        checkedState = checked
        if (animate) {
            animateTo(if (checked) 1f else 0f)
        } else {
            animator?.cancel()
            progress = if (checked) 1f else 0f
            invalidate()
        }
        if (haptic) {
            Tokens.haptic(this)
        }
        if (notify) {
            onCheckedChangeListener?.invoke(checked)
        }
    }

    private fun animateTo(target: Float) {
        animator?.cancel()
        val valueAnimator = ValueAnimator.ofFloat(progress, target)
        valueAnimator.duration = Tokens.ANIM_DURATION
        // Critically damped approximation of stiffness 300 / damping 30.
        valueAnimator.interpolator = PathInterpolator(0.3f, 0f, 0.2f, 1f)
        valueAnimator.addUpdateListener {
            progress = it.animatedValue as Float
            invalidate()
        }
        animator = valueAnimator
        valueAnimator.start()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = resolveSize(
            Tokens.dimen(context, R.dimen.ios_switch_width) + paddingLeft + paddingRight,
            widthMeasureSpec
        )
        val height = resolveSize(
            Tokens.dimen(context, R.dimen.ios_switch_height) + paddingTop + paddingBottom,
            heightMeasureSpec
        )
        setMeasuredDimension(width, height)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val trackHeight = Tokens.dimenF(context, R.dimen.ios_switch_height)
        val trackWidth = Tokens.dimenF(context, R.dimen.ios_switch_width)
        val left = paddingLeft.toFloat()
        val top = (height - trackHeight) / 2f

        trackPaint.color = ColorUtils.blendARGB(trackOff, trackOn, progress)
        val radius = trackHeight / 2f
        canvas.drawRoundRect(left, top, left + trackWidth, top + trackHeight, radius, radius, trackPaint)

        val thumbSize = Tokens.dimenF(context, R.dimen.ios_switch_thumb_size)
        val inset = (trackHeight - thumbSize) / 2f
        val travel = trackWidth - thumbSize - inset * 2f
        val thumbLeft = left + inset + progress * travel
        val centerX = thumbLeft + thumbSize / 2f
        val centerY = top + trackHeight / 2f

        canvas.drawCircle(centerX, centerY + Tokens.dpF(context, 0.5f), thumbSize / 2f + Tokens.dpF(context, 0.5f), thumbShadowPaint)
        canvas.drawCircle(centerX, centerY, thumbSize / 2f, thumbPaint)
    }

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = "android.widget.Switch"
        info.isCheckable = true
        info.isChecked = checkedState
        info.isClickable = true
    }
}

package moe.shizuku.manager.design

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.view.View
import androidx.recyclerview.widget.RecyclerView
import moe.shizuku.manager.R

/**
 * Hairline separator between list items: 0.5dp, inset 16dp on the start edge and
 * flush on the end edge, like an iOS table view. Used by flat lists that are not
 * wrapped in an [InsetGroupedList].
 */
class SeparatorDecoration(
    private val insetStartDp: Float = 16f,
    private val insetEndDp: Float = 0f
) : RecyclerView.ItemDecoration() {

    private var paint: Paint? = null
    private val bounds = Rect()

    override fun onDraw(canvas: Canvas, parent: RecyclerView, state: RecyclerView.State) {
        val currentPaint = paint ?: Paint().apply {
            color = Tokens.color(parent.context, R.color.ios_separator)
        }.also { paint = it }

        val insetStart = Tokens.dpF(parent.context, insetStartDp)
        val insetEnd = Tokens.dpF(parent.context, insetEndDp)
        val thickness = Tokens.dimenF(parent.context, R.dimen.ios_separator_height).coerceAtLeast(1f)

        val childCount = parent.childCount
        for (index in 0 until childCount) {
            val child: View = parent.getChildAt(index)
            if (child.visibility == View.GONE) {
                continue
            }
            val params = child.layoutParams as? RecyclerView.LayoutParams
            val bottom = (child.bottom + (params?.bottomMargin ?: 0)).toFloat()
            parent.getDecoratedBoundsWithMargins(child, bounds)
            canvas.drawRect(
                insetStart,
                bottom - thickness,
                parent.width.toFloat() - insetEnd,
                bottom,
                currentPaint
            )
        }
    }

    override fun getItemOffsets(
        outRect: Rect,
        view: View,
        parent: RecyclerView,
        state: RecyclerView.State
    ) {
        outRect.set(0, 0, 0, 0)
    }
}

package moe.shizuku.manager.design

import android.app.Activity
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.recyclerview.widget.RecyclerView
import moe.shizuku.manager.R

/**
 * Page skeleton for the iOS-like screens: grouped background, [NavBar] at the top,
 * content area below, window insets handled once.
 *
 * A large title can be attached with [setLargeTitle]; when the content is a
 * [RecyclerView] the title collapses into the navigation bar while scrolling.
 */
class IosScaffold(private val activity: Activity) {

    val root = LinearLayout(activity)
    val navBar = NavBar(activity)
    val contentFrame = FrameLayout(activity)

    private var largeTitleView: TextView? = null
    private var largeTitleHeight = 0
    private var attachedRecyclerView: RecyclerView? = null
    private var pageView: View? = null

    init {
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Tokens.color(activity, R.color.ios_bg_grouped))

        root.addView(navBar, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))

        contentFrame.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            0,
            1f
        )
        contentFrame.clipChildren = false
        root.addView(contentFrame)

        navBar.setTranslucent(true)
        navBar.setTitleAlpha(0f)
        applyInsets()
    }

    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            navBar.applyTopInset(bars.top)
            contentFrame.setPadding(0, 0, 0, bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    /** Replaces the page content (kept across configuration changes by the activity). */
    fun setPage(view: View) {
        contentFrame.removeAllViews()
        pageView = view
        // index 0: the large title (added by setLargeTitle) must stay on top
        contentFrame.addView(view, 0, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT
        ))
        if (view is RecyclerView) {
            attachRecyclerView(view)
        }
    }

    /** Adds a large title above the page content. Call before [setPage]. */
    fun setLargeTitle(text: CharSequence) {
        val title = TextView(activity)
        Tokens.applyFont(title, IosFont.LARGE_TITLE, R.color.ios_label_primary)
        title.text = text
        title.setPadding(
            Tokens.dimen(activity, R.dimen.ios_page_margin),
            Tokens.dimen(activity, R.dimen.ios_space_2),
            Tokens.dimen(activity, R.dimen.ios_page_margin),
            Tokens.dimen(activity, R.dimen.ios_space_2)
        )
        contentFrame.addView(title, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.TOP
        })
        largeTitleView = title
        title.post {
            largeTitleHeight = title.height
            updateContentPadding()
            updateCollapse()
        }
        navBar.setTitle(text)
        navBar.setTitleAlpha(0f)
    }

    fun setNavTitle(title: CharSequence?) {
        navBar.setTitle(title)
        navBar.setTitleAlpha(1f)
    }

    private fun attachRecyclerView(recyclerView: RecyclerView) {
        attachedRecyclerView = recyclerView
        recyclerView.clipToPadding = false
        updateContentPadding()
        recyclerView.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                updateCollapse()
            }
        })
    }

    private fun updateContentPadding() {
        if (largeTitleView == null) {
            return
        }
        val topInset = largeTitleHeight + Tokens.dimen(activity, R.dimen.ios_space_1)
        val recyclerView = attachedRecyclerView
        if (recyclerView != null) {
            recyclerView.setPadding(
                recyclerView.paddingLeft,
                topInset,
                recyclerView.paddingRight,
                recyclerView.paddingBottom
            )
            return
        }
        // pages that are not a RecyclerView (e.g. a ScrollView) simply reserve the
        // space of the large title so nothing is hidden behind it
        pageView?.setPadding(
            pageView?.paddingLeft ?: 0,
            topInset,
            pageView?.paddingRight ?: 0,
            pageView?.paddingBottom ?: 0
        )
    }

    private fun updateCollapse() {
        val title = largeTitleView ?: return
        val recyclerView = attachedRecyclerView ?: return
        if (largeTitleHeight <= 0) {
            return
        }
        val offset = recyclerView.computeVerticalScrollOffset().coerceAtLeast(0)
        val fraction = (offset.toFloat() / largeTitleHeight).coerceIn(0f, 1f)

        title.translationY = -(offset.toFloat().coerceAtMost(largeTitleHeight.toFloat()))
        title.alpha = 1f - fraction
        navBar.setTitleAlpha(fraction)
        navBar.setSeparatorAlpha(if (offset > 0) 1f else 0f)
        title.visibility = if (fraction >= 1f) View.INVISIBLE else View.VISIBLE
    }

    /** Adds a view pinned to the bottom of the page (batch action bar and similar). */
    fun setBottomBar(view: View) {
        contentFrame.addView(view, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.WRAP_CONTENT
        ).apply {
            gravity = Gravity.BOTTOM
        })
    }
}

package com.henry.dalapp.feature.chat.browser

import android.content.Context
import android.graphics.Canvas
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import kotlin.math.min

/** One Android window container; every page retains its requested physical pixel size. */
internal class BrowserViewport(context: Context, val chat: BrowserChat, val uploads: BrowserUploads) : ViewGroup(context) {
    private val pages = mutableListOf<BrowserPage>()
    private var shown: BrowserPage? = null
    var backdrop: Int = android.graphics.Color.BLACK
    var toolbarHeight: Int = 0
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
        }

    init { isSaveFromParentEnabled = false }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        BrowserHost.mount(this)
    }

    override fun onDetachedFromWindow() {
        BrowserHost.unmount(this)
        super.onDetachedFromWindow()
    }

    fun append(page: BrowserPage) {
        pages.add(page)
        addView(page.view, LayoutParams(page.width, page.height))
        measurePage(page)
        layoutPage(page)
        update(shown)
    }

    fun discard(page: BrowserPage) {
        if (shown === page) shown = null
        pages.remove(page)
        if (page.view.hasFocus()) hideKeyboard(page)
        removeView(page.view)
        update(shown)
    }

    fun update(selected: BrowserPage?) {
        shown = selected?.takeIf { it in pages }
        val manual = shown?.takeIf { it.human }
        pages.forEach { page ->
            val view = page.view
            if (page !== manual && view.hasFocus()) {
                hideKeyboard(page)
                view.clearFocus()
            }
            view.isFocusable = page === manual
            view.isFocusableInTouchMode = page === manual
            view.importantForAccessibility = if (page === manual) View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        }
        descendantFocusability = if (manual == null) FOCUS_BLOCK_DESCENDANTS else FOCUS_AFTER_DESCENDANTS
        requestLayout()
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec))
        pages.forEach(::measurePage)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) = pages.forEach(::layoutPage)

    override fun dispatchDraw(canvas: Canvas) {
        // Peer loads and captures still need compositing callbacks while another page is in front.
        val selected = shown
        for (page in pages) if (page !== selected) drawChild(canvas, page.view, drawingTime)
        canvas.drawColor(backdrop)
        if (selected != null) drawChild(canvas, selected.view, drawingTime)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        val page = shown ?: return false
        if (page.human) toPage(event, page.view, View::dispatchTouchEvent)
        return true
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        val page = shown ?: return false
        if (page.human) toPage(event, page.view, View::dispatchGenericMotionEvent)
        return true
    }

    private fun toPage(event: MotionEvent, view: View, dispatch: (View, MotionEvent) -> Boolean) {
        if (view.scaleX == 0f || view.scaleY == 0f) return
        val local = MotionEvent.obtain(event)
        try {
            local.offsetLocation(-view.left - view.translationX, -view.top - view.translationY)
            val transform = android.graphics.Matrix()
            transform.setScale(1f / view.scaleX, 1f / view.scaleY)
            local.transform(transform)
            dispatch(view, local)
        } finally {
            local.recycle()
        }
    }

    private fun measurePage(page: BrowserPage) {
        page.view.measure(MeasureSpec.makeMeasureSpec(page.width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(page.height, MeasureSpec.EXACTLY))
    }

    private fun layoutPage(page: BrowserPage) {
        val view = page.view
        val displayed = page === shown
        val top = if (displayed) toolbarHeight else 0
        view.layout(0, top, page.width, top + page.height)
        val scale = if (displayed) min(1f, min(width.toFloat() / page.width,
            (height - top).coerceAtLeast(0).toFloat() / page.height)) else 1f
        view.pivotX = 0f
        view.pivotY = 0f
        view.scaleX = scale
        view.scaleY = scale
        view.translationX = if (displayed) ((width - page.width * scale) / 2).coerceAtLeast(0f) else 0f
    }

    private fun hideKeyboard(page: BrowserPage) {
        context.getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(page.view.windowToken, 0)
    }
}

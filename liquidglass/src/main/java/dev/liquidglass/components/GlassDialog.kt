package dev.liquidglass.components

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import dev.liquidglass.core.GlassBackdropLayout
import dev.liquidglass.core.GlassChoreographerTicker
import dev.liquidglass.core.GlassConfig
import dev.liquidglass.core.GlassMaterial
import dev.liquidglass.core.GlassOptics
import dev.liquidglass.core.GlassRenderer
import dev.liquidglass.core.GlassSurface
import dev.liquidglass.core.MutableGlassDrawParams
import dev.liquidglass.core.SpringParams
import dev.liquidglass.core.SpringState
import dev.liquidglass.core.dp
import dev.liquidglass.core.dpPx
import dev.liquidglass.core.glassHapticClick
import dev.liquidglass.core.withAlpha
import java.lang.ref.WeakReference

/**
 * `GlassDialog` (Rise) — matches `glass-dialog.tsx`:
 * - Apple HIG Alert layout: `38dp` concentric pane corners, `dim = 0.30` page scrim, `17sp` semibold
 *   title, `15sp` description, and two equal-width (`48dp` tall, `10dp` gap) capsule buttons (`Cancel`
 *   quiet `bg-current/10`, `Save` solid `#0088FF` / `#0091FF`).
 * - Respects system bars + IME insets and caps `customContent` height dynamically so the title and
 *   footer buttons are ALWAYS visible and reachable even on tall forms or when the keyboard opens!
 * - Rises from `92%` scale about its own center (`ω=16, ζ=0.6`, zero Y shift so backdrop refraction
 *   stays aligned!) and sinks fast (`97%`) on dismiss.
 * - Full Android Back / predictive-back (`OnBackInvokedCallback`) and Escape key support.
 */
object GlassDialog {

    fun show(
        activity: Activity,
        title: String,
        description: String,
        confirmText: String = "Save",
        cancelText: String = "Cancel",
        customContent: View? = null,
        onConfirm: (() -> Unit)? = null,
        onCancel: (() -> Unit)? = null
    ): () -> Unit {
        val root = activity.findViewById<ViewGroup>(android.R.id.content)
        val overlay = GlassDialogOverlay(
            context = activity,
            title = title,
            description = description,
            confirmText = confirmText,
            cancelText = cancelText,
            customContent = customContent,
            onConfirm = onConfirm,
            onCancel = onCancel
        )
        root.addView(overlay, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        overlay.open(activity)
        return { overlay.dismiss(cancelled = false) }
    }
}

/**
 * Vertically constrained dialog pane that ALWAYS measures its header (title + description) and
 * footer action buttons first, then clamps [customContent] cleanly to the remaining vertical budget
 * (honoring any smaller explicit height on [customContent] while preventing overflow off-screen).
 */
private class BoundedDialogPane(
    context: Context,
    private val customContentView: View?,
    private val requestedContentHeight: Int
) : LinearLayout(context) {

    var maxPaneHeightPx: Int = Int.MAX_VALUE
        set(value) {
            val safe = value.coerceAtLeast(dpPx(180f))
            if (field != safe) {
                field = safe
                requestLayout()
            }
        }

    init {
        orientation = VERTICAL
        clipChildren = true
        clipToPadding = true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val parentHMode = MeasureSpec.getMode(heightMeasureSpec)
        val parentHSize = MeasureSpec.getSize(heightMeasureSpec)
        val availH = when (parentHMode) {
            MeasureSpec.EXACTLY, MeasureSpec.AT_MOST -> minOf(parentHSize, maxPaneHeightPx)
            else -> maxPaneHeightPx
        }.coerceAtLeast(dpPx(180f))

        if (customContentView == null || customContentView.parent !== this || customContentView.visibility == GONE) {
            val clampedHSpec = if (availH < Int.MAX_VALUE) {
                MeasureSpec.makeMeasureSpec(availH, MeasureSpec.AT_MOST)
            } else {
                heightMeasureSpec
            }
            super.onMeasure(widthMeasureSpec, clampedHSpec)
            return
        }

        val wMode = MeasureSpec.getMode(widthMeasureSpec)
        val wSize = MeasureSpec.getSize(widthMeasureSpec)
        var fixedUsedH = paddingTop + paddingBottom
        var maxChildW = 0

        // 1. Measure header (title + description) and footer first with unconstrained vertical space
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child === customContentView || child.visibility == GONE) continue
            val lp = child.layoutParams as MarginLayoutParams
            val childWSpec = getChildMeasureSpec(
                MeasureSpec.makeMeasureSpec(wSize, wMode),
                paddingLeft + paddingRight + lp.leftMargin + lp.rightMargin,
                lp.width
            )
            val childHSpec = if (lp.height >= 0) {
                MeasureSpec.makeMeasureSpec(lp.height, MeasureSpec.EXACTLY)
            } else {
                MeasureSpec.makeMeasureSpec(availH, MeasureSpec.AT_MOST)
            }
            child.measure(childWSpec, childHSpec)
            fixedUsedH += child.measuredHeight + lp.topMargin + lp.bottomMargin
            maxChildW = maxOf(maxChildW, child.measuredWidth + lp.leftMargin + lp.rightMargin)
        }

        // 2. Clamp customContent strictly to remaining height so footer buttons NEVER clip off-screen!
        val cLp = customContentView.layoutParams as MarginLayoutParams
        val remainingH = (availH - fixedUsedH - cLp.topMargin - cLp.bottomMargin).coerceAtLeast(dpPx(72f))
        val targetMaxContentH = if (requestedContentHeight > 0) {
            minOf(requestedContentHeight, remainingH)
        } else {
            remainingH
        }
        val contentWSpec = getChildMeasureSpec(
            MeasureSpec.makeMeasureSpec(wSize, wMode),
            paddingLeft + paddingRight + cLp.leftMargin + cLp.rightMargin,
            cLp.width
        )
        val contentHSpec = MeasureSpec.makeMeasureSpec(targetMaxContentH, MeasureSpec.AT_MOST)
        customContentView.measure(contentWSpec, contentHSpec)

        val totalH = (fixedUsedH + customContentView.measuredHeight + cLp.topMargin + cLp.bottomMargin)
            .coerceAtMost(availH)
        val measuredW = when (wMode) {
            MeasureSpec.EXACTLY -> wSize
            MeasureSpec.AT_MOST -> minOf(wSize, maxOf(maxChildW, customContentView.measuredWidth + cLp.leftMargin + cLp.rightMargin) + paddingLeft + paddingRight)
            else -> maxOf(maxChildW, customContentView.measuredWidth + cLp.leftMargin + cLp.rightMargin) + paddingLeft + paddingRight
        }
        setMeasuredDimension(measuredW, totalH)
    }
}

internal class GlassDialogOverlay(
    context: Context,
    title: String,
    description: String,
    confirmText: String,
    cancelText: String,
    customContent: View?,
    private val onConfirm: (() -> Unit)?,
    private val onCancel: (() -> Unit)?
) : FrameLayout(context) {

    private val renderer = GlassRenderer()
    private val paneDrawParams = MutableGlassDrawParams()
    private val scrimPaint = Paint()
    private val paneShadowPadPx = dpPx(72f)
    private lateinit var paneBackdropView: View
    private val paneContainer: BoundedDialogPane
    private val openSpring = SpringState(0f, 0f)
    private val openParams = SpringParams(omega = 16f, zeta = 0.60f)
    private val closeParams = SpringParams(omega = 26f, zeta = 1.0f)

    private var target = 1f
    private var closing = false
    private var removed = false
    private var insetTopPx = 0
    private var insetBottomPx = 0
    private var previousFocusRef: WeakReference<View>? = null
    private var modalBackdropRef: WeakReference<GlassBackdropLayout>? = null
    private var modalFreezeActive = false
    private var backCallback: Any? = null
    private var backRegistered = false

    private val ticker: GlassChoreographerTicker
    private val themeListener: () -> Unit = {
        if (::paneBackdropView.isInitialized) {
            paneBackdropView.invalidate()
        }
        invalidate()
    }

    init {
        setWillNotDraw(false)
        clipChildren = false
        clipToPadding = false
        isFocusable = true
        isFocusableInTouchMode = true
        descendantFocusability = FOCUS_AFTER_DESCENDANTS
        val p = GlassConfig.palette

        paneBackdropView = object : View(context) {
            init {
                isClickable = false
                isFocusable = false
                alpha = 0f
            }

            override fun onDraw(canvas: Canvas) {
                val pad = paneShadowPadPx.toFloat()
                val pw = width - pad * 2f
                val ph = height - pad * 2f
                if (pw <= 1f || ph <= 1f) return
                val p = GlassConfig.palette
                val d = resources.displayMetrics.density
                val pair = if (renderer.isUsingAgsl && canvas.isHardwareAccelerated) {
                    GlassBackdropLayout.findNearest(this)?.getBackdropPairFor(this)
                } else {
                    null
                }
                // Uses FAST_FROSTED_AGSL automatically (`squircle = false`, `frostAmount >= 0.85f`),
                // rendered ONCE into a hardware FBO texture so scrolling forms inside the dialog
                // composite at 120Hz with zero per-frame shader re-execution!
                paneDrawParams.viewWidth = width.toFloat()
                paneDrawParams.viewHeight = height.toFloat()
                paneDrawParams.centerX = width * 0.5f
                paneDrawParams.centerY = height * 0.5f
                paneDrawParams.halfW = pw * 0.5f
                paneDrawParams.halfH = ph * 0.5f
                paneDrawParams.stretchX = 1f
                paneDrawParams.stretchY = 1f
                paneDrawParams.cornerRadius = dp(38f)
                paneDrawParams.density = d
                paneDrawParams.surface = GlassSurface.FROSTED
                paneDrawParams.material = GlassMaterial.CLEAR
                paneDrawParams.tintColor = Color.TRANSPARENT
                paneDrawParams.tintMix = 0f
                paneDrawParams.setOptics(GlassOptics.FROSTED)
                paneDrawParams.bevelDp = 16f
                paneDrawParams.refractionDp = 6f
                paneDrawParams.frostAmount = 0.94f
                paneDrawParams.palette = p
                paneDrawParams.pointerStrength = 0f
                paneDrawParams.lightMix = 0f
                paneDrawParams.shadowOffset = 14f
                paneDrawParams.shadowSoft = 24f
                paneDrawParams.shadowOpacity = if (p.isDark) 0.26f else 0.16f
                paneDrawParams.backFallbackColor = null
                paneDrawParams.frostCover = 0f
                paneDrawParams.floating = false
                paneDrawParams.squircle = false
                renderer.drawLens(canvas, paneDrawParams, pair)
            }
        }
        addView(paneBackdropView, LayoutParams(0, 0, Gravity.CENTER))

        val requestedContentHeight = customContent?.layoutParams?.height?.takeIf { it > 0 } ?: 0
        paneContainer = BoundedDialogPane(context, customContent, requestedContentHeight).apply {
            // 16dp horizontal padding matches concentric 38dp outer / 24dp button capsule corners without
            // needing negative margins or `clipChildren = false`!
            setPadding(dpPx(16f), dpPx(23f), dpPx(16f), dpPx(15f))
            alpha = 0f

            addView(TextView(context).apply {
                text = title
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17.5f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                setTextColor(p.text)
                setPadding(dpPx(8f), 0, dpPx(8f), 0)
            })
            if (description.isNotEmpty()) {
                addView(TextView(context).apply {
                    text = description
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                    setLineSpacing(dp(2f), 1f)
                    setTextColor(withAlpha(p.text, 0.72f))
                    setPadding(dpPx(8f), dpPx(6f), dpPx(8f), dpPx(14f))
                })
            }
            if (customContent != null) {
                // Ensure ScrollView / scrollable containers strictly clip inside the middle viewport
                // between description and footer buttons so scrolled rows NEVER bleed over header/footer!
                if (customContent is ViewGroup) {
                    customContent.clipChildren = true
                    customContent.clipToPadding = true
                }
                val contentLp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    if (requestedContentHeight > 0) requestedContentHeight else LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    leftMargin = dpPx(6f)
                    rightMargin = dpPx(6f)
                    topMargin = if (description.isEmpty()) dpPx(10f) else 0
                    bottomMargin = dpPx(14f)
                }
                addView(customContent, contentLp)
            }

            // Apple HIG equal-width 48dp capsule buttons (`16dp` outer inset + `22dp..24dp` radius = `38dp` concentric pane corners!)
            val footer = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val cancelBtn = buildCapsuleAction(
                label = cancelText,
                solid = false,
                isDark = p.isDark,
                textColor = p.text
            ) {
                dismiss(cancelled = true)
            }
            val confirmBtn = buildCapsuleAction(
                label = confirmText,
                solid = true,
                isDark = p.isDark,
                textColor = Color.WHITE
            ) {
                onConfirm?.invoke()
                dismiss(cancelled = false)
            }
            footer.addView(
                cancelBtn,
                LinearLayout.LayoutParams(0, dpPx(48f), 1f).apply {
                    rightMargin = dpPx(10f)
                }
            )
            footer.addView(
                confirmBtn,
                LinearLayout.LayoutParams(0, dpPx(48f), 1f)
            )
            addView(
                footer,
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            )
        }

        ticker = GlassChoreographerTicker { dt, _ ->
            val moving = openSpring.step(
                target,
                if (closing) closeParams else openParams,
                dt,
                GlassConfig.isReducedMotion()
            )
            val t = openSpring.x
            val tc = t.coerceIn(0f, 1f)
            // Exact `glass-dialog.tsx:108`: center scale from `0.92` on open (`0.97` on close), zero Y translation!
            val scale = if (closing) (0.97f + 0.03f * tc) else (0.92f + 0.08f * t)
            paneBackdropView.scaleX = scale
            paneBackdropView.scaleY = scale
            paneBackdropView.alpha = tc
            paneContainer.scaleX = scale
            paneContainer.scaleY = scale
            paneContainer.alpha = if (closing) tc else (t / 0.45f).coerceIn(0f, 1f)
            invalidate()
            if (!moving && closing && !removed) {
                removed = true
                (parent as? ViewGroup)?.removeView(this@GlassDialogOverlay)
                previousFocusRef?.get()?.takeIf { it.isAttachedToWindow }?.requestFocus()
            }
            moving
        }

        val paneW = minOf((resources.displayMetrics.widthPixels - dpPx(32f)), dpPx(372f))
        addView(paneContainer, LayoutParams(paneW, LayoutParams.WRAP_CONTENT, Gravity.CENTER))

        // Apply safe initial vertical padding + live system bar / IME inset updates so tall dialogs
        // NEVER collide with status bar, navigation bar, or soft keyboard!
        val fallbackMarginV = dpPx(24f)
        setPadding(0, fallbackMarginV, 0, fallbackMarginV)
        ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val barsAndIme = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            )
            insetTopPx = barsAndIme.top
            insetBottomPx = barsAndIme.bottom
            updateSafeViewportBounds()
            insets
        }
    }

    private fun updateSafeViewportBounds() {
        val marginTop = maxOf(dpPx(18f), insetTopPx + dpPx(14f))
        val marginBottom = maxOf(dpPx(18f), insetBottomPx + dpPx(14f))
        if (paddingTop != marginTop || paddingBottom != marginBottom) {
            setPadding(0, marginTop, 0, marginBottom)
        }
        val totalH = if (height > 0) height else resources.displayMetrics.heightPixels
        val safeAvailH = (totalH - marginTop - marginBottom).coerceAtLeast(dpPx(200f))
        val maxPaneH = minOf(safeAvailH - dpPx(8f), (safeAvailH * 0.90f).toInt()).coerceAtLeast(dpPx(180f))
        paneContainer.maxPaneHeightPx = maxPaneH
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val pw = paneContainer.measuredWidth
        val ph = paneContainer.measuredHeight
        if (pw > 0 && ph > 0) {
            val pad2 = paneShadowPadPx * 2
            paneBackdropView.measure(
                MeasureSpec.makeMeasureSpec(pw + pad2, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(ph + pad2, MeasureSpec.EXACTLY)
            )
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateSafeViewportBounds()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        if (paneBackdropView.width > 0 && paneBackdropView.height > 0) {
            paneBackdropView.pivotX = paneBackdropView.width * 0.5f
            paneBackdropView.pivotY = paneBackdropView.height * 0.5f
        }
    }

    private fun buildCapsuleAction(
        label: String,
        solid: Boolean,
        isDark: Boolean,
        textColor: Int,
        onTap: () -> Unit
    ): TextView {
        val bgCol = if (solid) {
            if (isDark) ACCENT_DARK else ACCENT_LIGHT
        } else {
            withAlpha(if (isDark) Color.WHITE else Color.BLACK, if (isDark) 0.12f else 0.08f)
        }
        return TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setTextColor(textColor)
            background = GradientDrawable().apply {
                cornerRadius = dp(999f)
                setColor(bgCol)
            }
            isClickable = true
            isFocusable = true
            setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> v.animate().scaleX(0.97f).scaleY(0.97f).setDuration(90).start()
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).setDuration(130).start()
                }
                false
            }
            setOnClickListener {
                glassHapticClick()
                onTap()
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        GlassConfig.addThemeListener(themeListener)
        val backdrop = GlassBackdropLayout.findNearest(this)
        if (backdrop != null && !modalFreezeActive) {
            backdrop.enterModalOverlay()
            modalBackdropRef = WeakReference(backdrop)
            modalFreezeActive = true
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            paneBackdropView.setLayerType(LAYER_TYPE_HARDWARE, null)
        }
        ViewCompat.getRootWindowInsets(this)?.let { insets ->
            val barsAndIme = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime()
            )
            insetTopPx = barsAndIme.top
            insetBottomPx = barsAndIme.bottom
        }
        updateSafeViewportBounds()
        ViewCompat.requestApplyInsets(this)
    }

    override fun onDetachedFromWindow() {
        GlassConfig.removeThemeListener(themeListener)
        ticker.stop()
        unregisterBackCallback()
        if (paneBackdropView.layerType != LAYER_TYPE_NONE) {
            paneBackdropView.setLayerType(LAYER_TYPE_NONE, null)
        }
        if (modalFreezeActive) {
            modalFreezeActive = false
            modalBackdropRef?.get()?.exitModalOverlay()
            modalBackdropRef = null
        }
        super.onDetachedFromWindow()
    }

    fun open(activity: Activity) {
        previousFocusRef = WeakReference(activity.currentFocus)
        registerBackCallback(activity)
        requestFocus()
        target = 1f
        closing = false
        scheduleTick()
    }

    fun dismiss(cancelled: Boolean = false) {
        if (closing || removed) return
        if (cancelled) onCancel?.invoke()
        closing = true
        target = 0f
        unregisterBackCallback()
        scheduleTick()
    }

    private fun registerBackCallback(activity: Activity) {
        if (backRegistered) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val cb = OnBackInvokedCallback { dismiss(cancelled = true) }
            activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_OVERLAY,
                cb
            )
            backCallback = cb
            backRegistered = true
        }
    }

    private fun unregisterBackCallback() {
        if (!backRegistered) return
        backRegistered = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val cb = backCallback as? OnBackInvokedCallback
            val act = findActivity(context)
            if (cb != null && act != null) {
                try {
                    act.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(cb)
                } catch (_: Throwable) {
                }
            }
        }
        backCallback = null
    }

    private fun findActivity(ctx: Context?): Activity? {
        var cur = ctx
        while (cur is ContextWrapper) {
            if (cur is Activity) return cur
            cur = cur.baseContext
        }
        return null
    }

    override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (event.action == KeyEvent.ACTION_UP && !closing) {
                dismiss(cancelled = true)
            }
            return true
        }
        return super.dispatchKeyEventPreIme(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (event.action == KeyEvent.ACTION_UP && !closing) {
                dismiss(cancelled = true)
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun scheduleTick() {
        ticker.start()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            val x = event.x
            val y = event.y
            if (x < paneContainer.left || x > paneContainer.right || y < paneContainer.top || y > paneContainer.bottom) {
                dismiss(cancelled = true)
            }
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val tc = openSpring.x.coerceIn(0f, 1f)
        // Exact `DIM = 0.30` page scrim (`glass-dialog.tsx:96`); frosted glass pane itself is drawn
        // by the hardware-cached `paneBackdropView` child so inner scrolling stays 120Hz.
        scrimPaint.color = Color.argb((77f * tc).toInt().coerceIn(0, 120), 0, 0, 0)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)
    }

    companion object {
        private const val ACCENT_DARK = 0xFF0091FF.toInt()
        private const val ACCENT_LIGHT = 0xFF0088FF.toInt()
    }
}

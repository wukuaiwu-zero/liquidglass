package dev.liquidglass.components

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.os.Build
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ScrollView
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
import dev.liquidglass.core.GlassSprings
import dev.liquidglass.core.GlassSurface
import dev.liquidglass.core.MutableGlassDrawParams
import dev.liquidglass.core.SpringParams
import dev.liquidglass.core.SpringState
import dev.liquidglass.core.dp
import dev.liquidglass.core.withAlpha
import java.lang.ref.WeakReference
import kotlin.math.sin

enum class GlassPopupOpening {
    /** Select / Dropdown: smoothly expands from the trigger edge with staggered option arrival. */
    STRETCH,
    /** Popover: trigger smoothly unfolds into a compact panel right where it is. */
    MORPH,
    /** Menu: grows smoothly into a full menu toward whichever side has more room. */
    GROW
}

/**
 * Shared floating overlay container powering `GlassSelect`, `GlassDropdownMenu`,
 * `GlassPopover`, and `GlassMenu`.
 *
 * Designed for crisp legibility and 120fps fluidity over dense scrolling content:
 * - Edge-aligned placement (left/center/right smart alignment) with safe system-bar & bottom-bar clearance.
 * - Dynamic height clamping so scrollable popups never clip off-screen or collide with bottom navigation.
 * - Subtle adaptive backdrop scrim + elevated `FAST_FROSTED_AGSL` panel + crisp rim hairline so options
 *   remain unmistakably readable over dense cards.
 * - VSYNC-paced [GlassChoreographerTicker] spring expansion with zero per-frame allocations.
 */
internal class GlassPopupOverlay(
    context: Context,
    private val anchorView: View,
    private val opening: GlassPopupOpening,
    private val panelWidthPx: Int,
    private val panelHeightPx: Int,
    private val contentView: View,
    private val onDismissed: (() -> Unit)? = null
) : FrameLayout(context) {

    private val renderer = GlassRenderer()
    private val panelDrawParams = MutableGlassDrawParams()
    private val scrimPaint = Paint()
    private val boostFillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val panelRect = RectF()
    private val panelClipPath = Path()

    private val progressSpring = SpringState(0f, 0f)
    private val edgeSpring = SpringState(0f, 0f)
    private val sizeSpring = SpringState(0f, 0f)
    private val growEdgeParams = SpringParams(omega = 24f, zeta = 0.80f)
    private val growSizeParams = SpringParams(omega = 22f, zeta = 0.86f)

    private var target = 1f
    private var closing = false
    private var dismissed = false
    private var revealElapsedSec = 0f

    private val anchorRect = RectF()
    private val targetRect = RectF()
    private val hitRect = Rect()
    private val locTmp = IntArray(2)
    private val rootLoc = IntArray(2)

    private var openBelow = true
    private var previousFocusRef: WeakReference<View>? = null
    private var modalBackdropRef: WeakReference<GlassBackdropLayout>? = null
    private var modalFreezeActive = false
    private var backCallback: Any? = null
    private var backRegistered = false

    private val ticker = GlassChoreographerTicker { dt, _ ->
        val rm = GlassConfig.isReducedMotion()
        val sp = if (closing) GlassSprings.QUICK_POPUP_CLOSE else GlassSprings.QUICK_POPUP_OPEN
        val m1 = progressSpring.step(target, sp, dt, rm)
        val m2 = edgeSpring.step(target, if (closing) sp else growEdgeParams, dt, rm)
        val m3 = sizeSpring.step(target, if (closing) sp else growSizeParams, dt, rm)

        val t = progressSpring.x.coerceIn(0f, 1.06f)
        val tc = t.coerceIn(0f, 1f)

        when (opening) {
            GlassPopupOpening.STRETCH -> {
                val dir = if (openBelow) 1f else -1f
                val sag = if (!closing && tc < 0.65f) sin(tc / 0.65f * Math.PI).toFloat() * dp(2.2f) else 0f
                anchorView.translationY = dir * sag
                contentView.alpha = ((tc - 0.14f) / 0.48f).coerceIn(0f, 1f)
                val sx = 0.92f + 0.08f * t.coerceIn(0f, 1.03f)
                val sy = 0.86f + 0.14f * t.coerceIn(0f, 1.03f)
                contentView.scaleX = sx
                contentView.scaleY = sy
            }
            GlassPopupOpening.MORPH -> {
                anchorView.alpha = (1f - tc * 3.0f).coerceIn(0f, 1f)
                contentView.alpha = ((tc - 0.25f) / 0.55f).coerceIn(0f, 1f)
                val s = 0.86f + 0.14f * t.coerceIn(0f, 1.03f)
                contentView.scaleX = s
                contentView.scaleY = s
            }
            GlassPopupOpening.GROW -> {
                anchorView.alpha = (1f - tc * 3.5f).coerceIn(0f, 1f)
                contentView.alpha = ((tc - 0.22f) / 0.52f).coerceIn(0f, 1f)
                val s = 0.90f + 0.10f * sizeSpring.x.coerceIn(0f, 1.03f)
                contentView.scaleX = s
                contentView.scaleY = s
            }
        }

        val itemGroup = resolveRevealGroup()
        applyStaggeredItemReveal(itemGroup, tc, dt)
        val itemsStillRevealing = !closing && opening == GlassPopupOpening.STRETCH &&
            itemGroup != null && revealElapsedSec < minOf(itemGroup.childCount, 7) * 0.024f + 0.16f

        invalidate()
        val keepGoing = m1 || m2 || m3 || itemsStillRevealing
        if (!keepGoing && closing && !dismissed) {
            dismissed = true
            restoreAnchorState(triggerReveal = true)
            (parent as? ViewGroup)?.removeView(this@GlassPopupOverlay)
            previousFocusRef?.get()?.takeIf { it.isAttachedToWindow }?.requestFocus()
            onDismissed?.invoke()
        }
        keepGoing
    }

    private val themeListener: () -> Unit = { invalidate() }

    init {
        setWillNotDraw(false)
        clipChildren = false
        clipToPadding = false
        isFocusable = true
        isFocusableInTouchMode = true
        descendantFocusability = FOCUS_AFTER_DESCENDANTS
        contentView.alpha = 0f
        addView(contentView, LayoutParams(panelWidthPx, panelHeightPx))
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        GlassConfig.addThemeListener(themeListener)
        val backdrop = GlassBackdropLayout.findNearest(anchorView) ?: GlassBackdropLayout.findNearest(this)
        if (backdrop != null && !modalFreezeActive) {
            backdrop.enterModalOverlay()
            modalBackdropRef = WeakReference(backdrop)
            modalFreezeActive = true
        }
    }

    override fun onDetachedFromWindow() {
        GlassConfig.removeThemeListener(themeListener)
        ticker.stop()
        unregisterBackCallback()
        restoreAnchorState(triggerReveal = false)
        if (modalFreezeActive) {
            modalFreezeActive = false
            modalBackdropRef?.get()?.exitModalOverlay()
            modalBackdropRef = null
        }
        super.onDetachedFromWindow()
    }

    fun show() {
        val activity = findActivity(anchorView.context)
        val root = activity?.findViewById<ViewGroup>(android.R.id.content) ?: (anchorView.rootView as? ViewGroup) ?: return
        previousFocusRef = WeakReference(activity?.currentFocus)
        root.addView(this, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        registerBackCallback(activity)
        requestFocus()
        post {
            if (dismissed) return@post
            computeRects(root)
            val lp = contentView.layoutParams as LayoutParams
            lp.width = targetRect.width().toInt().coerceAtLeast(1)
            lp.height = targetRect.height().toInt().coerceAtLeast(1)
            lp.leftMargin = targetRect.left.toInt()
            lp.topMargin = targetRect.top.toInt()
            lp.gravity = Gravity.TOP or Gravity.START
            contentView.layoutParams = lp
            // Pivot expansion cleanly from the anchor-facing edge!
            contentView.pivotX = (anchorRect.centerX() - targetRect.left).coerceIn(0f, targetRect.width())
            contentView.pivotY = if (openBelow) 0f else targetRect.height()
            target = 1f
            closing = false
            revealElapsedSec = 0f
            scheduleTick()
        }
    }

    fun dismiss() {
        if (closing || dismissed) return
        closing = true
        target = 0f
        unregisterBackCallback()
        scheduleTick()
    }

    fun dismissImmediate() {
        if (dismissed) return
        dismissed = true
        closing = true
        ticker.stop()
        unregisterBackCallback()
        restoreAnchorState(triggerReveal = false)
        (parent as? ViewGroup)?.removeView(this)
        onDismissed?.invoke()
    }

    private fun restoreAnchorState(triggerReveal: Boolean) {
        anchorView.translationY = 0f
        if (opening == GlassPopupOpening.MORPH || opening == GlassPopupOpening.GROW) {
            anchorView.alpha = 1f
            if (triggerReveal && opening == GlassPopupOpening.MORPH) {
                (anchorView as? GlassButton)?.triggerTextReveal()
            }
        }
    }

    private fun registerBackCallback(activity: Activity?) {
        if (backRegistered || activity == null) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val cb = OnBackInvokedCallback { dismiss() }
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
            val activity = findActivity(anchorView.context)
            if (cb != null && activity != null) {
                try {
                    activity.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(cb)
                } catch (_: Throwable) {
                }
            }
        }
        backCallback = null
    }

    override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (event.action == KeyEvent.ACTION_UP && !closing) {
                dismiss()
            }
            return true
        }
        return super.dispatchKeyEventPreIme(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK || event.keyCode == KeyEvent.KEYCODE_ESCAPE) {
            if (event.action == KeyEvent.ACTION_UP && !closing) {
                dismiss()
            }
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun findActivity(ctx: Context?): Activity? {
        var cur = ctx
        while (cur is ContextWrapper) {
            if (cur is Activity) return cur
            cur = cur.baseContext
        }
        return null
    }

    private fun resolveRevealGroup(): ViewGroup? {
        return when (val cv = contentView) {
            is ScrollView -> cv.getChildAt(0) as? ViewGroup
            is ViewGroup -> cv
            else -> null
        }
    }

    private fun computeRects(root: ViewGroup) {
        root.getLocationInWindow(rootLoc)
        anchorView.getLocationInWindow(locTmp)
        val ax = (locTmp[0] - rootLoc[0]).toFloat()
        val ay = (locTmp[1] - rootLoc[1]).toFloat()
        anchorRect.set(ax, ay, ax + anchorView.width, ay + anchorView.height)

        val sysBars = ViewCompat.getRootWindowInsets(root)?.getInsets(WindowInsetsCompat.Type.systemBars())
        val topSafe = (sysBars?.top ?: 0) + dp(14f)
        // Reserve generous clearance above navigation bar & floating bottom tab bar
        val bottomSafe = (sysBars?.bottom ?: 0) + dp(96f)
        val marginH = dp(14f)
        val gap = dp(8f)

        val availBelow = (root.height - bottomSafe - anchorRect.bottom - gap).coerceAtLeast(0f)
        val availAbove = (anchorRect.top - topSafe - gap).coerceAtLeast(0f)
        openBelow = availBelow >= panelHeightPx || availBelow >= availAbove

        val maxW = (root.width - marginH * 2f).coerceAtLeast(dp(120f))
        val effW = panelWidthPx.toFloat().coerceAtMost(maxW)
        val maxH = (if (opening == GlassPopupOpening.MORPH) (root.height - topSafe - bottomSafe) else if (openBelow) availBelow else availAbove)
            .coerceAtLeast(dp(96f))
        val effH = panelHeightPx.toFloat().coerceAtMost(maxH)

        // Edge-aligned horizontal positioning so left/right column triggers align crisply!
        val relCenter = anchorRect.centerX() / root.width.coerceAtLeast(1).toFloat()
        val idealLeft = when {
            relCenter < 0.38f -> anchorRect.left
            relCenter > 0.62f -> anchorRect.right - effW
            else -> anchorRect.centerX() - effW * 0.5f
        }
        val left = idealLeft.coerceIn(marginH, (root.width - effW - marginH).coerceAtLeast(marginH))

        val top = when {
            opening == GlassPopupOpening.MORPH -> {
                (anchorRect.centerY() - effH * 0.5f)
                    .coerceIn(topSafe, (root.height - bottomSafe - effH).coerceAtLeast(topSafe))
            }
            openBelow -> {
                (anchorRect.bottom + gap)
                    .coerceIn(topSafe, (root.height - bottomSafe - effH).coerceAtLeast(topSafe))
            }
            else -> {
                (anchorRect.top - gap - effH)
                    .coerceIn(topSafe, (root.height - bottomSafe - effH).coerceAtLeast(topSafe))
            }
        }
        targetRect.set(left, top, left + effW, top + effH)
    }

    private fun scheduleTick() {
        ticker.start()
    }

    private fun applyStaggeredItemReveal(vg: ViewGroup?, t: Float, dt: Float) {
        if (vg == null) return
        if (opening != GlassPopupOpening.STRETCH) {
            for (i in 0 until vg.childCount) {
                val ch = vg.getChildAt(i)
                ch.alpha = 1f
                ch.translationY = 0f
            }
            return
        }
        if (!closing && t > 0.16f) {
            revealElapsedSec += dt
        }
        val maxAnim = minOf(vg.childCount, 8)
        for (i in 0 until vg.childCount) {
            val ch = vg.getChildAt(i)
            if (closing) {
                ch.alpha = ((t - 0.50f) / 0.50f).coerceIn(0f, 1f)
                ch.translationY = 0f
            } else if (i < maxAnim) {
                val prog = ((revealElapsedSec - i * 0.022f) / 0.14f).coerceIn(0f, 1f)
                val ease = 1f - (1f - prog) * (1f - prog)
                ch.alpha = ease
                ch.translationY = (1f - ease) * dp(5f)
            } else {
                ch.alpha = 1f
                ch.translationY = 0f
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            contentView.getHitRect(hitRect)
            if (!hitRect.contains(event.x.toInt(), event.y.toInt())) {
                dismiss()
                return true
            }
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0 || targetRect.isEmpty) return
        val d = resources.displayMetrics.density
        val p = GlassConfig.palette
        val t = progressSpring.x.coerceIn(0f, 1.06f)
        val tc = t.coerceIn(0f, 1f)
        if (tc <= 0.01f) return

        // 1. Subtle adaptive scrim behind dropdown so busy scrolling cards recede cleanly
        val scrimMax = if (p.isDark) 84f else 36f
        scrimPaint.color = Color.argb((scrimMax * tc).toInt().coerceIn(0, 110), 0, 0, 0)
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)

        // 2. Smoothly animated glass panel bounds expanding cleanly from anchor edge
        val sx: Float
        val sy: Float
        val cx: Float
        val cy: Float
        val curW: Float
        val curH: Float
        if (opening == GlassPopupOpening.STRETCH) {
            sx = 0.90f + 0.10f * t.coerceIn(0f, 1.03f)
            sy = 0.80f + 0.20f * t.coerceIn(0f, 1.03f)
            val pivX = anchorRect.centerX().coerceIn(targetRect.left, targetRect.right)
            val pivY = if (openBelow) targetRect.top else targetRect.bottom
            curW = targetRect.width() * sx
            curH = targetRect.height() * sy
            val left = pivX - (pivX - targetRect.left) * sx
            val top = if (openBelow) pivY else pivY - curH
            cx = left + curW * 0.5f
            cy = top + curH * 0.5f
        } else {
            val eT = if (opening == GlassPopupOpening.GROW) edgeSpring.x.coerceIn(0f, 1.05f) else t
            val sT = if (opening == GlassPopupOpening.GROW) sizeSpring.x.coerceIn(0f, 1.05f) else t
            cx = anchorRect.centerX() + (targetRect.centerX() - anchorRect.centerX()) * eT
            cy = anchorRect.centerY() + (targetRect.centerY() - anchorRect.centerY()) * eT
            curW = (anchorRect.width() + (targetRect.width() - anchorRect.width()) * sT).coerceAtLeast(dp(24f))
            curH = (anchorRect.height() + (targetRect.height() - anchorRect.height()) * sT).coerceAtLeast(dp(24f))
        }

        val hx = (curW * 0.5f).coerceAtLeast(dp(12f))
        val hy = (curH * 0.5f).coerceAtLeast(dp(12f))
        val cardR = dp(20f).coerceAtMost(minOf(hx, hy))

        val pair = if (renderer.isUsingAgsl && canvas.isHardwareAccelerated) {
            GlassBackdropLayout.findNearest(anchorView)?.getBackdropPairFor(this)
                ?: GlassBackdropLayout.findNearest(this)?.getBackdropPairFor(this)
        } else {
            null
        }

        // 3. Elevated frosted glass panel via fast fp16 `FAST_FROSTED_AGSL` (zero metaball artifacts!)
        panelDrawParams.viewWidth = width.toFloat()
        panelDrawParams.viewHeight = height.toFloat()
        panelDrawParams.centerX = cx
        panelDrawParams.centerY = cy
        panelDrawParams.halfW = hx
        panelDrawParams.halfH = hy
        panelDrawParams.stretchX = 1f
        panelDrawParams.stretchY = 1f
        panelDrawParams.cornerRadius = cardR
        panelDrawParams.density = d
        panelDrawParams.surface = GlassSurface.FROSTED
        panelDrawParams.material = GlassMaterial.CLEAR
        panelDrawParams.tintColor = Color.TRANSPARENT
        panelDrawParams.tintMix = 0f
        panelDrawParams.setOptics(GlassOptics.FROSTED)
        panelDrawParams.bevelDp = 12f
        panelDrawParams.refractionDp = 5f
        panelDrawParams.frostAmount = 1.0f
        panelDrawParams.palette = p
        panelDrawParams.pointerStrength = 0f
        panelDrawParams.lightMix = 0f
        panelDrawParams.floating = true
        panelDrawParams.shadowOffset = 10f
        panelDrawParams.shadowSoft = 22f
        panelDrawParams.shadowOpacity = (if (p.isDark) 0.28f else 0.16f) * tc
        panelDrawParams.backFallbackColor = null
        panelDrawParams.frostCover = 0f
        panelDrawParams.squircle = false
        renderer.drawLens(canvas, panelDrawParams, pair)

        // 4. Elevated frosted veil + crisp specular border so option text never clashes with cards underneath
        panelRect.set(cx - hx, cy - hy, cx + hx, cy + hy)
        boostFillPaint.color = if (p.isDark) {
            withAlpha(ELEVATED_DARK_SURFACE, 0.72f * tc)
        } else {
            withAlpha(Color.WHITE, 0.76f * tc)
        }
        canvas.drawRoundRect(panelRect, cardR, cardR, boostFillPaint)

        rimStrokePaint.strokeWidth = dp(1f).coerceAtLeast(1f)
        rimStrokePaint.color = if (p.isDark) {
            withAlpha(Color.WHITE, 0.16f * tc)
        } else {
            withAlpha(Color.BLACK, 0.08f * tc)
        }
        canvas.drawRoundRect(panelRect, cardR, cardR, rimStrokePaint)
    }

    override fun dispatchDraw(canvas: Canvas) {
        if (!targetRect.isEmpty) {
            val r = dp(20f)
            panelClipPath.reset()
            panelClipPath.addRoundRect(targetRect, r, r, Path.Direction.CW)
            canvas.save()
            canvas.clipPath(panelClipPath)
            super.dispatchDraw(canvas)
            canvas.restore()
        } else {
            super.dispatchDraw(canvas)
        }
    }

    companion object {
        private const val ELEVATED_DARK_SURFACE = 0xFF1A1D24.toInt()
    }
}

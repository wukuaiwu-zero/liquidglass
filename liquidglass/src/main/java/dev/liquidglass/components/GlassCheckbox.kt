package dev.liquidglass.components

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import dev.liquidglass.core.GlassBackdropLayout
import dev.liquidglass.core.GlassConfig
import dev.liquidglass.core.GlassDrawParams
import dev.liquidglass.core.GlassIconType
import dev.liquidglass.core.GlassIcons
import dev.liquidglass.core.GlassOptics
import dev.liquidglass.core.GlassRenderer
import dev.liquidglass.core.GlassSprings
import dev.liquidglass.core.GlassSurface
import dev.liquidglass.core.SpringParams
import dev.liquidglass.core.SpringState
import dev.liquidglass.core.dp
import dev.liquidglass.core.glassHapticClick
import dev.liquidglass.core.glassSp
import dev.liquidglass.core.withAlpha

/**
 * `GlassCheckbox` (Tick) — matches `controls/Checkbox.tsx` (`useGlassCap`):
 * Always glass! The recessed well, animated accent fill (`ω=18, ζ=1`), and self-drawing white
 * checkmark are painted **beneath** an overhanging `1.20×` clear refractive glass cap that bends
 * the box edges at rest (`REST_BEND = 0.55`) and swells `1.18×` under press.
 */
class GlassCheckbox @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var label: String = "Remember this device"
        set(value) {
            field = value
            requestLayout()
            invalidate()
        }

    var checked: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                if (!isAttachedToWindow || GlassConfig.isReducedMotion()) {
                    checkSpring.snap(if (value) 1f else 0f)
                    invalidate()
                } else {
                    scheduleTick()
                }
                onCheckedChanged?.invoke(value)
            }
        }

    var circular: Boolean = false
        set(value) {
            field = value
            invalidate()
        }

    var accentColor: Int = Color.parseColor("#3291FF")
        set(value) {
            field = value
            invalidate()
        }

    var onCheckedChanged: ((Boolean) -> Unit)? = null

    private val renderer = GlassRenderer()
    private val backdropPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val wellPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val wellBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = context.glassSp(14.5f)
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
    }
    private val depthPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val boxRect = RectF()

    private var capBmp: Bitmap? = null
    private var capCanvas: Canvas? = null
    private var capShader: BitmapShader? = null
    private val locTmp = IntArray(2)
    private var capKeyW = 0
    private var capKeyH = 0
    private var capKeyCk = -1f
    private var capKeyCircular = false
    private var capKeyAccent = 0
    private var capKeyDark = false
    private var capKeyGen = Long.MIN_VALUE
    private var capKeyLocX = Int.MIN_VALUE
    private var capKeyLocY = Int.MIN_VALUE

    private val fillParams = SpringParams(omega = 18f, zeta = 1.0f)
    private val checkSpring = SpringState(0f, 0f)
    private val pressSpring = SpringState(0f, 0f)
    private var pressed = false
    private var animating = false
    private var lastFrameNs = 0L

    private val themeListener: () -> Unit = { invalidate() }

    init {
        isClickable = true
        isFocusable = true
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        GlassConfig.addThemeListener(themeListener)
        if (!animating) checkSpring.snap(if (checked) 1f else 0f)
    }

    override fun onDetachedFromWindow() {
        GlassConfig.removeThemeListener(themeListener)
        removeCallbacks(tick)
        pressed = false
        pressSpring.snap(0f)
        capBmp = null
        capCanvas = null
        capShader = null
        capKeyGen = Long.MIN_VALUE
        animating = false
        super.onDetachedFromWindow()
    }

    private fun scheduleTick() {
        if (!animating) {
            animating = true
            lastFrameNs = 0L
            postOnAnimation(tick)
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            val now = System.nanoTime()
            val dt = if (lastFrameNs == 0L) 1f / 60f else ((now - lastFrameNs) / 1e9f).coerceIn(0f, 1f / 30f)
            lastFrameNs = now
            val rm = GlassConfig.isReducedMotion()
            val m1 = checkSpring.step(if (checked) 1f else 0f, fillParams, dt, rm)
            val m2 = pressSpring.step(if (pressed) 1f else 0f, GlassSprings.PRESS, dt, rm)
            invalidate()
            if (m1 || m2) postOnAnimation(this) else {
                animating = false
                lastFrameNs = 0L
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressed = true
                scheduleTick()
            }
            MotionEvent.ACTION_UP -> {
                pressed = false
                if (event.x >= 0 && event.x <= width && event.y >= 0 && event.y <= height) {
                    checked = !checked
                    glassHapticClick()
                }
                scheduleTick()
            }
            MotionEvent.ACTION_CANCEL -> {
                pressed = false
                scheduleTick()
            }
        }
        return true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val capSlot = dp(34f)
        val gap = if (label.isNotEmpty()) dp(10f) else 0f
        val textW = if (label.isNotEmpty()) textPaint.measureText(label) else 0f
        val w = (dp(8f) + capSlot + gap + textW + dp(8f)).toInt()
        val h = dp(44f).toInt()
        setMeasuredDimension(resolveSize(w, widthMeasureSpec), resolveSize(h, heightMeasureSpec))
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val cy = h * 0.5f
        // Cache the top inset shadow and the reflected light along the bottom of the well.
        depthPaint.shader = LinearGradient(
            0f, cy - dp(11f), 0f, cy + dp(11f),
            intArrayOf(0x36000000, 0x08000000, 0x00000000, 0x26FFFFFF),
            floatArrayOf(0f, 0.18f, 0.72f, 1f), Shader.TileMode.CLAMP
        )
        rimPaint.strokeWidth = dp(0.7f)
        rimPaint.shader = LinearGradient(
            0f, cy - dp(13.2f), 0f, cy + dp(13.2f),
            intArrayOf(0xA0FFFFFF.toInt(), 0x10FFFFFF, 0x08FFFFFF, 0x52FFFFFF),
            floatArrayOf(0f, 0.32f, 0.72f, 1f), Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        val d = resources.displayMetrics.density
        val p = GlassConfig.palette
        val cy = height * 0.5f
        val boxHalf = dp(11f)
        val capBaseHalf = boxHalf * 1.20f // `CAP = 1.2` overhanging clear glass cap!
        val cx = dp(8f) + dp(17f)
        val pr = pressSpring.x.coerceIn(-0.10f, 1.18f)
        val swell = 1f + pr * 0.18f    // `swell = 1.18`
        val ck = checkSpring.x.coerceIn(0f, 1f)
        // Let the accent establish contrast before tracing the mark.
        val mark = ((ck - 0.18f) / 0.82f).coerceIn(0f, 1f)
        val boxR = if (circular) boxHalf else boxHalf * 0.60f
        val capR = if (circular) capBaseHalf else capBaseHalf * 0.60f

        val texW = dp(50f).toInt().coerceAtMost(width)
        val pair = GlassBackdropLayout.findNearest(this)?.getBackdropPairFor(this)
        val gen = pair?.generation ?: -1L
        getLocationInWindow(locTmp)
        val lx = locTmp[0]
        val ly = locTmp[1]

        // 1. Recessed box + animated accent fill + self-drawing checkmark painted BENEATH the clear glass cap!
        val drawBoxContent = { target: Canvas ->
            boxRect.set(cx - boxHalf, cy - boxHalf, cx + boxHalf, cy + boxHalf)
            wellPaint.color = if (p.isDark) Color.argb(32, 255, 255, 255) else Color.argb(20, 0, 0, 0)
            target.drawRoundRect(boxRect, boxR, boxR, wellPaint)

            if (ck < 0.98f) {
                wellBorderPaint.strokeWidth = dp(1f)
                wellBorderPaint.color = withAlpha(if (p.isDark) Color.WHITE else Color.BLACK, (if (p.isDark) 0.22f else 0.16f) * (1f - ck))
                target.drawRoundRect(boxRect, boxR, boxR, wellBorderPaint)
            }

            if (ck > 0.01f) {
                fillPaint.color = withAlpha(accentColor, ck)
                target.drawRoundRect(boxRect, boxR, boxR, fillPaint)
            }
            depthPaint.alpha = (255f - 145f * ck).toInt()
            target.drawRoundRect(boxRect, boxR, boxR, depthPaint)
            if (mark > 0f) {
                GlassIcons.draw(
                    target, GlassIconType.CHECK, cx, cy, dp(18f),
                    withAlpha(Color.WHITE, (mark * 5f).coerceAtMost(1f)), dp(2.2f), mark
                )
            }
        }

        if (capBmp == null || capKeyW != texW || capKeyH != height ||
            capKeyCk != ck || capKeyCircular != circular ||
            capKeyAccent != accentColor || capKeyDark != p.isDark ||
            capKeyGen != gen || capKeyLocX != lx || capKeyLocY != ly
        ) {
            if (capBmp == null || capBmp?.width != texW || capBmp?.height != height) {
                val b = Bitmap.createBitmap(texW, height, Bitmap.Config.ARGB_8888)
                capBmp = b
                capCanvas = Canvas(b)
                capShader = BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            }
            val cc = capCanvas ?: return
            capBmp?.eraseColor(p.surface)
            if (pair != null) {
                backdropPaint.shader = pair.sharp
                cc.drawRect(0f, 0f, texW.toFloat(), height.toFloat(), backdropPaint)
                backdropPaint.shader = null
            }
            drawBoxContent(cc)
            capKeyW = texW
            capKeyH = height
            capKeyCk = ck
            capKeyCircular = circular
            capKeyAccent = accentColor
            capKeyDark = p.isDark
            capKeyGen = gen
            capKeyLocX = lx
            capKeyLocY = ly
        }
        // Also paint recessed box directly onto canvas before overhanging lens so outer anti-aliased edge blends cleanly
        drawBoxContent(canvas)

        // 2. Overhanging clear glass cap (`CAP = 1.2`, `REST_BEND = 0.55`, `swell = 1.18` on press!)
        val pc = pr.coerceIn(0f, 1f)
        renderer.drawLens(
            canvas,
            GlassDrawParams(
                viewWidth = texW.toFloat(),
                viewHeight = height.toFloat(),
                centerX = cx,
                centerY = cy,
                halfW = capBaseHalf,
                halfH = capBaseHalf,
                stretchX = swell,
                stretchY = swell,
                cornerRadius = capR,
                density = d,
                surface = GlassSurface.CLEAR,
                optics = GlassOptics.CLEAR.copy(
                    bevelDp = 8f + 3f * pc,
                    refractionDp = 2.75f + 2.25f * pc,
                    magnification = 0.035f + 0.045f * pc,
                    dispersion = 0.10f + 0.10f * pc,
                    frostAmount = 0f,
                    blurPx = 0f
                ),
                palette = p,
                pointerStrength = pc * 0.16f,
                pointerRadius = capBaseHalf * 2.2f,
                shadowOffset = 2.5f + 2f * pc,
                shadowSoft = 5f + 3f * pc,
                shadowOpacity = if (p.isDark) 0.16f else 0.07f,
                backFallbackColor = p.surface
            ),
            capShader
        )

        // Keep the mark below the lens on both rendering paths.
        canvas.save()
        canvas.scale(swell, swell, cx, cy)
        val edge = capBaseHalf - rimPaint.strokeWidth * 0.5f
        boxRect.set(cx - edge, cy - edge, cx + edge, cy + edge)
        rimPaint.alpha = (120f + 70f * pc).toInt()
        canvas.drawRoundRect(boxRect, capR, capR, rimPaint)
        canvas.restore()

        // 3. Label
        if (label.isNotEmpty()) {
            textPaint.color = p.text
            val fm = textPaint.fontMetrics
            val baseY = cy - (fm.ascent + fm.descent) * 0.5f
            canvas.drawText(label, dp(8f) + dp(34f) + dp(10f), baseY, textPaint)
        }
    }
}

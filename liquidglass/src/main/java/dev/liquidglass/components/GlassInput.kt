package dev.liquidglass.components

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import dev.liquidglass.core.GlassBackdropLayout
import dev.liquidglass.core.GlassConfig
import dev.liquidglass.core.GlassIconType
import dev.liquidglass.core.GlassIcons
import dev.liquidglass.core.GlassMaterial
import dev.liquidglass.core.GlassOptics
import dev.liquidglass.core.GlassRenderer
import dev.liquidglass.core.GlassSprings
import dev.liquidglass.core.GlassSurface
import dev.liquidglass.core.MutableGlassDrawParams
import dev.liquidglass.core.SpringState
import dev.liquidglass.core.dp
import dev.liquidglass.core.dpPx
import dev.liquidglass.core.glassHapticClick
import dev.liquidglass.core.withAlpha
import kotlin.math.hypot

/**
 * `GlassInput` (Type) — matches `glass-input.tsx`:
 * A liquid glass text field whose clear (`×`) button is a metaball droplet of the field itself:
 * melted seamlessly into the right end while empty, pinching off as its own droplet while filled,
 * with `EditText` bounds dynamically tracking the body pill width so text never collides with the rim.
 */
class GlassInput @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    val editText: EditText = EditText(context).apply {
        background = null
        setSingleLine(true)
        includeFontPadding = false
        gravity = Gravity.CENTER_VERTICAL
        setPadding(0, 0, 0, 0)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
        hint = "Email"
        inputType = InputType.TYPE_CLASS_TEXT
    }

    private var surfaceOverride: GlassSurface? = null
    var surface: GlassSurface
        get() = surfaceOverride ?: GlassConfig.defaultSurface
        set(value) {
            surfaceOverride = value
            invalidate()
        }

    var onTextChanged: ((String) -> Unit)? = null

    private val renderer = GlassRenderer()
    private val restDrawParams = MutableGlassDrawParams()
    private val pressHighlightPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val emptyDrop = floatArrayOf(0f, 0f, 0f, 0f)
    private val clearDrop = floatArrayOf(0f, 0f, 0f, 0f)
    private val dropSpring = SpringState(0f, 0f) // 0 = melted in, 1 = separated out
    private val focusSpring = SpringState(0f, 0f)
    private var dropTarget = 0f
    private var focusTarget = 0f
    private var animating = false
    private var lastFrameNs = 0L
    private var lastRightMargin = -1

    private var clearCx = 0f
    private var clearCy = 0f
    private var clearR = 0f
    private var lastBodyRightX = 0f
    private var pressedClear = false
    private var pressedBody = false
    private var downX = 0f
    private var downY = 0f

    private val themeListener: () -> Unit = {
        applyColors()
        invalidate()
    }

    init {
        setWillNotDraw(false)
        clipChildren = false
        clipToPadding = false
        val inset = dpPx(8f)
        val lp = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT).apply {
            leftMargin = inset + dpPx(18f)
            rightMargin = inset + dpPx(18f)
            topMargin = inset
            bottomMargin = inset
        }
        addView(editText, lp)
        applyColors()

        editText.setOnFocusChangeListener { _, hasFocus ->
            focusTarget = if (hasFocus) 1f else 0f
            scheduleTick()
        }
        editText.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val txt = s?.toString().orEmpty()
                dropTarget = if (txt.isNotEmpty()) 1f else 0f
                if (!isAttachedToWindow || GlassConfig.isReducedMotion()) {
                    dropSpring.snap(dropTarget)
                    syncEditTextRightMargin()
                    invalidate()
                } else {
                    scheduleTick()
                }
                onTextChanged?.invoke(txt)
            }
        })
    }

    var hint: String
        get() = editText.hint?.toString().orEmpty()
        set(value) { editText.hint = value }

    var text: String
        get() = editText.text?.toString().orEmpty()
        set(value) {
            editText.setText(value)
            editText.setSelection(value.length)
            if (!isAttachedToWindow || GlassConfig.isReducedMotion()) {
                dropTarget = if (value.isNotEmpty()) 1f else 0f
                dropSpring.snap(dropTarget)
                syncEditTextRightMargin()
            }
        }

    private fun applyColors() {
        val p = GlassConfig.palette
        editText.setTextColor(p.text)
        editText.setHintTextColor(p.textMuted)
    }

    private fun syncEditTextRightMargin() {
        val inset = dp(8f)
        val fieldH = (if (height > 0) height - inset * 2f else dp(48f)).coerceAtLeast(dp(36f))
        val dropletR = fieldH * 0.5f * 0.88f
        val gap = dp(8f)
        val sep = dropSpring.x.coerceIn(0f, 1.05f)
        // Apart (`APART = 1.25 * h` in `glass-input.tsx:91`): full droplet slot + gap + 18dp inner pad
        val targetRight = (inset + (dropletR * 2f + gap) * sep + dp(18f)).toInt()
        if (kotlin.math.abs(targetRight - lastRightMargin) >= 2) {
            lastRightMargin = targetRight
            val lp = editText.layoutParams as LayoutParams
            lp.rightMargin = targetRight
            editText.layoutParams = lp
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        GlassConfig.addThemeListener(themeListener)
        applyColors()
        syncEditTextRightMargin()
    }

    override fun onDetachedFromWindow() {
        GlassConfig.removeThemeListener(themeListener)
        animating = false
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        syncEditTextRightMargin()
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
            val m1 = dropSpring.step(
                dropTarget,
                if (dropTarget > dropSpring.x) GlassSprings.DROPLET_OUT else GlassSprings.DROPLET_IN,
                dt,
                rm
            )
            val m2 = focusSpring.step(focusTarget, GlassSprings.PRESS, dt, rm)
            syncEditTextRightMargin()
            invalidate()
            if (m1 || m2) postOnAnimation(this) else {
                animating = false
                lastFrameNs = 0L
            }
        }
    }

    private fun isInsideClearDroplet(x: Float, y: Float, radiusMultiplier: Float): Boolean {
        if (dropSpring.x <= 0.45f || clearR <= dp(8f)) return false
        val hitR = clearR * radiusMultiplier
        val dx = x - clearCx
        val dy = y - clearCy
        return dx * dx + dy * dy <= hitR * hitR
    }

    private fun focusInput() {
        editText.requestFocus()
        editText.setSelection(editText.text?.length ?: 0)
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(editText, InputMethodManager.SHOW_IMPLICIT)
    }

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN && isInsideClearDroplet(ev.x, ev.y, 1.45f)) {
            pressedClear = true
            pressedBody = false
            downX = ev.x
            downY = ev.y
            return true
        }
        return super.onInterceptTouchEvent(ev)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (isInsideClearDroplet(event.x, event.y, 1.45f)) {
                    pressedClear = true
                    pressedBody = false
                    downX = event.x
                    downY = event.y
                    invalidate()
                    return true
                }
                val inset = dp(8f)
                val bodyRight = if (lastBodyRightX > inset) lastBodyRightX else (width - inset)
                if (event.x >= inset && event.x <= bodyRight && event.y >= inset && event.y <= height - inset) {
                    pressedClear = false
                    pressedBody = true
                    downX = event.x
                    downY = event.y
                    return true
                }
                pressedClear = false
                pressedBody = false
                return super.onTouchEvent(event)
            }
            MotionEvent.ACTION_MOVE -> {
                if (pressedClear) {
                    if (!isInsideClearDroplet(event.x, event.y, 1.65f)) {
                        pressedClear = false
                        invalidate()
                    }
                    return true
                }
                if (pressedBody) {
                    if (hypot((event.x - downX).toDouble(), (event.y - downY).toDouble()) > touchSlop) {
                        pressedBody = false
                    }
                    return true
                }
            }
            MotionEvent.ACTION_UP -> {
                val wasClear = pressedClear
                val wasBody = pressedBody
                pressedClear = false
                pressedBody = false
                if (wasClear) {
                    invalidate()
                    if (isInsideClearDroplet(event.x, event.y, 1.65f)) {
                        glassHapticClick()
                        editText.setText("")
                        focusInput()
                    }
                    return true
                }
                if (wasBody) {
                    if (hypot((event.x - downX).toDouble(), (event.y - downY).toDouble()) <= touchSlop) {
                        focusInput()
                    }
                    return true
                }
            }
            MotionEvent.ACTION_CANCEL -> {
                val hadPress = pressedClear || pressedBody
                pressedClear = false
                pressedBody = false
                if (hadPress) {
                    invalidate()
                    return true
                }
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val h = dp(64f).toInt()
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY))
    }

    override fun onDraw(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        val d = resources.displayMetrics.density
        val inset = dp(8f)
        val p = GlassConfig.palette
        val cy = height * 0.5f
        val fieldH = height - inset * 2f
        val fieldR = fieldH * 0.5f
        val sep = dropSpring.x.coerceIn(0f, 1.12f)
        val sepClamped = sep.coerceIn(0f, 1f)
        val gap = dp(8f)
        val dropletR = fieldR * 0.88f
        val bodyW = (width - inset * 2f - (dropletR * 2f + gap) * sep.coerceAtLeast(0f)).coerceAtLeast(fieldH)
        lastBodyRightX = inset + bodyW
        val bodyCx = inset + bodyW * 0.5f
        val bodyHx = bodyW * 0.5f
        val bodyHy = fieldR

        clearR = dropletR * sepClamped
        clearCx = inset + bodyW + gap * sep + dropletR * (0.2f + 0.8f * sepClamped)
        clearCy = cy
        clearDrop[0] = clearCx
        clearDrop[1] = clearCy
        clearDrop[2] = clearR
        clearDrop[3] = clearR

        val pair = if (renderer.isUsingAgsl && canvas.isHardwareAccelerated) {
            GlassBackdropLayout.findNearest(this)?.getBackdropPairFor(this)
        } else {
            null
        }
        val effectiveSurface = surface
        val useFastRestPath = !animating && (
            dropSpring.x <= 0.01f ||
                dropSpring.x >= 0.99f ||
                effectiveSurface == GlassSurface.FROSTED ||
                effectiveSurface == GlassSurface.HYBRID
        )
        if (useFastRestPath) {
            fun drawRestCapsule(cx: Float, cy: Float, hx: Float, hy: Float, rad: Float) {
                if (hx <= 0.5f || hy <= 0.5f) return
                restDrawParams.viewWidth = width.toFloat()
                restDrawParams.viewHeight = height.toFloat()
                restDrawParams.centerX = cx
                restDrawParams.centerY = cy
                restDrawParams.halfW = hx
                restDrawParams.halfH = hy
                restDrawParams.stretchX = 1f
                restDrawParams.stretchY = 1f
                restDrawParams.cornerRadius = rad
                restDrawParams.density = d
                restDrawParams.surface = effectiveSurface
                restDrawParams.material = GlassMaterial.CLEAR
                restDrawParams.tintColor = if (focusSpring.x > 0.02f) p.accent else Color.TRANSPARENT
                restDrawParams.tintMix = focusSpring.x * 0.06f
                restDrawParams.setOptics(GlassOptics.forSurface(effectiveSurface))
                restDrawParams.palette = p
                restDrawParams.pointerX = bodyCx
                restDrawParams.pointerY = cy
                restDrawParams.pointerRadius = maxOf(hx, hy) * 1.4f
                restDrawParams.pointerStrength = focusSpring.x * 0.06f
                restDrawParams.lightMix = 0f
                restDrawParams.shadowOffset = 6f
                restDrawParams.shadowSoft = 5f
                restDrawParams.shadowOpacity = if (p.isDark) 0.10f else 0.025f
                restDrawParams.backFallbackColor = null
                restDrawParams.frostCover = 0f
                restDrawParams.floating = false
                restDrawParams.squircle = false
                renderer.drawLens(canvas, restDrawParams, pair)
            }
            drawRestCapsule(bodyCx, cy, bodyHx, bodyHy, bodyHy)
            if (clearR > 1f) {
                val s = if (pressedClear) 0.92f else 1f
                drawRestCapsule(clearCx, clearCy, clearR * s, clearR * s, clearR * s)
            }
        } else {
            renderer.drawMetaball(
                canvas = canvas,
                viewW = width.toFloat(),
                viewH = height.toFloat(),
                bodyCx = bodyCx,
                bodyCy = cy,
                bodyHx = bodyHx,
                bodyHy = bodyHy,
                bodyR = bodyHy,
                drop1 = clearDrop,
                drop2 = emptyDrop,
                drop3 = emptyDrop,
                smoothPx = dp(11f),
                density = d,
                surface = effectiveSurface,
                tintColor = if (focusSpring.x > 0.02f) p.accent else Color.TRANSPARENT,
                tintMix = focusSpring.x * 0.06f,
                pointerX = bodyCx,
                pointerY = cy,
                pointerStrength = focusSpring.x * 0.06f,
                pair = pair
            )
        }

        // Cross fades & scales in out of soft blur once droplet pinches off (`glass-input.tsx:311`)
        if (sepClamped > 0.35f) {
            val a = ((sepClamped - 0.35f) / 0.65f).coerceIn(0f, 1f)
            if (pressedClear) {
                pressHighlightPaint.color = withAlpha(if (p.isDark) Color.WHITE else Color.BLACK, if (p.isDark) 0.14f else 0.08f)
                canvas.drawCircle(clearCx, clearCy, clearR * 0.92f, pressHighlightPaint)
            }
            val iconScale = (0.45f + 0.55f * a) * (if (pressedClear) 0.92f else 1f)
            val iconColor = (p.text and 0x00FFFFFF) or (((a * 195).toInt()) shl 24)
            GlassIcons.draw(canvas, GlassIconType.CLOSE, clearCx, clearCy, dp(15f) * iconScale, iconColor, dp(2f))
        }
    }
}

package dev.liquidglass.core

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Shader
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AttributeSet
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import android.view.ViewParent
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Provides BOTH sharp and smoothly gamma-weighted Gaussian-blurred backdrop shaders to descendant
 * and window-overlay Liquid Glass views — matching `engine.ts`'s dual-texture architecture
 * (`uBack` + `uFrostPic`) with ping-pong double buffering so RenderThread never reads a bitmap
 * being overwritten mid-frame.
 */
class GlassBackdropLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {

    var captureScale: Float = 0.5f

    /** Target frosted blur sigma in dp (matches `FROSTED.frost = 10` in `glass-surface.tsx`). */
    var frostBlurDp: Float = 10f
        set(value) {
            if (field != value) {
                field = value
                markBackdropDirty()
            }
        }

    private class CacheEntry(
        val sharpBmps: Array<Bitmap>,
        val sharpCanvases: Array<Canvas>,
        val frostBmps: Array<Bitmap>,
        val frostCanvases: Array<Canvas>,
        val originY: Int,
        val regionH: Int,
        val isBandClipped: Boolean = false,
        var activeSlot: Int = 0,
        var dirty: Boolean = true,
        var frostDirty: Boolean = true,
        var fastScrollPass: Boolean = false,
        var needsFullSettle: Boolean = false,
        var lastCaptureNs: Long = 0L,
        var lastBlurDark: Boolean = false,
        var generation: Long = 0L,
        var allowOneFrozenCapture: Boolean = false
    )

    private class RequesterShaders(
        val sharpBmps: Array<Bitmap>,
        val frostBmps: Array<Bitmap>,
        val sharpShaders: Array<BitmapShader>,
        val frostShaders: Array<BitmapShader>,
        val pairs: Array<BackdropPair>,
        val pairGens: LongArray,
        var topChild: View? = null,
        var topChildKnown: Boolean = false
    )

    private val entries = WeakHashMap<View, CacheEntry>()
    private val requesterShaders = WeakHashMap<View, RequesterShaders>()
    private var defaultEntry: CacheEntry? = null
    private val shaderMatrix = Matrix()
    private val frostMatrix = Matrix()
    private val tempLoc = IntArray(2)
    private val selfLoc = IntArray(2)
    private val srcRect = Rect()
    private val dstRect = Rect()
    private val filterPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var isCapturing = false

    private var scratchPixels: IntArray = IntArray(0)
    private var rA: IntArray = IntArray(0)
    private var gA: IntArray = IntArray(0)
    private var bA: IntArray = IntArray(0)
    private var rB: IntArray = IntArray(0)
    private var gB: IntArray = IntArray(0)
    private var bB: IntArray = IntArray(0)

    /**
     * Minimum interval between live scroll-driven floating-bar captures when [liveScrollBackdropCapture]
     * is enabled. `16ms` tracks scrolling in real time at 60Hz (every 2nd VSYNC on 120Hz displays)
     * with sub-millisecond fast proxy band capture, eliminating visible transparency lag!
     */
    var scrollRefreshIntervalMs: Long = 16L

    /**
     * Compact capture scale used for floating bar bands (`GlassTabBar` / floating top bar) during
     * active scrolling (~216×40 px on 1080p), upgraded automatically to crisp settle resolution
     * once scrolling stops.
     */
    var scrollBandScale: Float = 0.20f

    /**
     * When `true` (default), floating bars (`GlassTabBar`, floating top bar) dynamically refract
     * scrolling content **live in real time** using VSYNC-coalesced ping-pong double buffers +
     * sub-millisecond fast-proxy band capture + 2-pass blur, followed by one crisp settle pass
     * once scrolling stops (`100ms` idle).
     */
    var liveScrollBackdropCapture: Boolean = true

    /** Ref-counted freeze so theme transitions or animations never trigger mid-frame capture storms. */
    private var captureFreezeCount = 0

    val isCaptureFrozen: Boolean
        get() = captureFreezeCount > 0

    /** Temporarily suspends backdrop recapturing while returning cached shaders for smooth animations. */
    fun pauseCapture() {
        captureFreezeCount++
    }

    /** Resumes backdrop capturing; optionally refreshes floating/dirty views once unfrozen. */
    fun resumeCapture(refreshIfDirty: Boolean = false) {
        if (captureFreezeCount > 0) {
            captureFreezeCount--
        }
        if (captureFreezeCount == 0 && refreshIfDirty) {
            invalidate()
            invalidateFloatingChildren()
        }
    }

    /**
     * Suspends live scroll backdrop recaptures while a modal overlay (`GlassDialog`,
     * `GlassPopupOverlay`, etc.) sits above this layout. When entering the outermost modal,
     * cancels any pending scroll capture callbacks and allows the overlay backdrop (`defaultEntry`)
     * to capture once cleanly on first draw, then keeps all backdrop entries frozen so scrolling
     * forms and lists inside the modal run at 120Hz with zero main-thread software redraws.
     */
    fun enterModalOverlay() {
        if (captureFreezeCount == 0) {
            removeCallbacks(liveScrollFrameRunnable)
            removeCallbacks(scrollSettleRunnable)
            removeCallbacks(staggeredRefreshRunnable)
            pendingStaggeredBranches.clear()
            scrollFrameScheduled = false
            scrollSettleScheduled = false
            defaultEntry?.let {
                it.dirty = true
                it.frostDirty = true
                it.fastScrollPass = false
                it.needsFullSettle = false
                it.allowOneFrozenCapture = true
            }
        }
        captureFreezeCount++
    }

    /** Releases one modal overlay freeze acquired via [enterModalOverlay]. */
    fun exitModalOverlay() {
        resumeCapture(refreshIfDirty = false)
    }

    private var lastScrollDirtyMs = 0L
    private var lastScrollEventMs = 0L
    private var scrollFrameScheduled = false
    private var scrollSettleScheduled = false
    private var scrollAltToggle = false
    private val pendingStaggeredBranches = ArrayDeque<View>(4)
    private val floatingScratch = ArrayList<View>(4)

    private val staggeredRefreshRunnable = object : Runnable {
        override fun run() {
            if (captureFreezeCount > 0 || pendingStaggeredBranches.isEmpty()) {
                pendingStaggeredBranches.clear()
                return
            }
            val branch = pendingStaggeredBranches.removeFirst()
            if (branch.parent === this@GlassBackdropLayout && branch.visibility == View.VISIBLE) {
                entries[branch]?.let {
                    it.dirty = true
                    it.frostDirty = true
                    it.fastScrollPass = false
                    it.needsFullSettle = false
                }
                branch.invalidate()
                invalidateRequestersForBranch(branch)
            }
            if (pendingStaggeredBranches.isNotEmpty()) {
                postOnAnimation(this)
            }
        }
    }

    /**
     * VSYNC-coalesced live scroll refresh: marks floating bars dirty for ultra-fast proxy capture
     * (`fastScrollPass = true`). When 2+ floating bars exist (e.g. `topBarCard` + `GlassTabBar`),
     * updates the highest-index floating bar (`GlassTabBar`!) every live tick and alternates upper
     * floating bars on even/odd ticks so total CPU work per frame stays <0.5ms on 120Hz!
     */
    private val liveScrollFrameRunnable = Runnable {
        scrollFrameScheduled = false
        if (captureFreezeCount > 0 || !liveScrollBackdropCapture) return@Runnable
        val now = SystemClock.uptimeMillis()
        lastScrollDirtyMs = now

        floatingScratch.clear()
        val count = childCount
        for (i in 2 until count) {
            val child = getChildAt(i)
            if (child.visibility == View.VISIBLE && entries.containsKey(child)) {
                floatingScratch.add(child)
            }
        }
        val n = floatingScratch.size
        if (n == 1) {
            val b = floatingScratch[0]
            entries[b]?.let {
                it.dirty = true
                it.frostDirty = true
                it.fastScrollPass = true
                it.needsFullSettle = true
            }
            b.invalidate()
            invalidateRequestersForBranch(b)
        } else if (n > 1) {
            // Always update the primary bottom floating bar (highest index, e.g. GlassTabBar) live every tick!
            val primary = floatingScratch[n - 1]
            entries[primary]?.let {
                it.dirty = true
                it.frostDirty = true
                it.fastScrollPass = true
                it.needsFullSettle = true
            }
            primary.invalidate()
            invalidateRequestersForBranch(primary)

            // Alternate secondary floating bar(s) (e.g. topBarCard) so 120Hz frame time stays rock-solid
            scrollAltToggle = !scrollAltToggle
            if (scrollAltToggle) {
                for (j in 0 until n - 1) {
                    val sec = floatingScratch[j]
                    entries[sec]?.let {
                        it.dirty = true
                        it.frostDirty = true
                        it.fastScrollPass = true
                        it.needsFullSettle = true
                    }
                    sec.invalidate()
                    invalidateRequestersForBranch(sec)
                }
            }
        }
    }

    private val scrollSettleRunnable: Runnable = object : Runnable {
        override fun run() {
            scrollSettleScheduled = false
            if (captureFreezeCount > 0) return
            val idleMs = SystemClock.uptimeMillis() - lastScrollEventMs
            if (idleMs < 95L) {
                scrollSettleScheduled = true
                postDelayed(this, (105L - idleMs).coerceAtLeast(16L))
                return
            }
            scheduleStaggeredFloatingRefresh()
        }
    }

    private val scrollListener = ViewTreeObserver.OnScrollChangedListener {
        if (captureFreezeCount > 0 || !GlassConfig.supportsAgsl) return@OnScrollChangedListener
        val now = SystemClock.uptimeMillis()
        lastScrollEventMs = now
        if (liveScrollBackdropCapture && !scrollFrameScheduled && (now - lastScrollDirtyMs >= scrollRefreshIntervalMs)) {
            scrollFrameScheduled = true
            postOnAnimation(liveScrollFrameRunnable)
        }
        // Zero MessageQueue churn on 120Hz scroll ticks: schedule once, re-arm inside runnable if still scrolling!
        if (!scrollSettleScheduled) {
            scrollSettleScheduled = true
            postDelayed(scrollSettleRunnable, 105L)
        }
    }

    private val themeListener: () -> Unit = {
        markBackdropDirty()
        if (captureFreezeCount == 0) {
            invalidate()
        }
    }

    fun markBackdropDirty() {
        defaultEntry?.let {
            it.dirty = true
            it.frostDirty = true
            it.fastScrollPass = false
            it.needsFullSettle = false
        }
        for (entry in entries.values) {
            entry.dirty = true
            entry.frostDirty = true
            entry.fastScrollPass = false
            entry.needsFullSettle = false
        }
    }

    /**
     * Marks only floating overlay/bar backdrop entries (`idx > 1` and window overlays) dirty
     * and invalidates their glass requesters, without redundantly re-capturing a static background
     * (Child 0) or page container (Child 1). Ideal after switching visible tabs or sub-pages.
     */
    fun refreshFloatingBackdrops() {
        if (!GlassConfig.supportsAgsl) return
        if (markFloatingEntriesDirty(floatingOnly = true) && captureFreezeCount == 0) {
            invalidateFloatingChildren()
        }
    }

    internal fun hasDirtyFloatingEntries(): Boolean {
        if (defaultEntry?.let { it.dirty || it.frostDirty } == true) return true
        for ((key, entry) in entries) {
            val idx = indexOfChild(key)
            if ((idx > 1 || idx < 0) && (entry.dirty || entry.frostDirty)) return true
        }
        return false
    }

    /**
     * Marks entries dirty for views that sit *above* scrollable content (overlays + top-level
     * floating siblings like `GlassTabBar`), without redundantly re-blurring a static background
     * layer (child 0) when a nested `ScrollView` scrolls.
     * Returns `true` if any entry was actually dirtied.
     */
    private fun markFloatingEntriesDirty(floatingOnly: Boolean = false): Boolean {
        var dirtied = false
        defaultEntry?.let {
            it.dirty = true
            it.frostDirty = true
            it.fastScrollPass = false
            it.needsFullSettle = false
            dirtied = true
        }
        val staticBg = floatingOnly || (childCount > 0 && getChildAt(0).let { it !is ViewGroup && it.scrollX == 0 && it.scrollY == 0 })
        for ((key, entry) in entries) {
            val idx = indexOfChild(key)
            if (!staticBg || idx > 1 || idx < 0) {
                entry.dirty = true
                entry.frostDirty = true
                entry.fastScrollPass = false
                entry.needsFullSettle = false
                dirtied = true
            }
        }
        return dirtied
    }

    private fun hasFloatingEntries(): Boolean {
        if (defaultEntry != null) return true
        val staticBg = childCount > 0 && getChildAt(0).let { it !is ViewGroup && it.scrollX == 0 && it.scrollY == 0 }
        for (key in entries.keys) {
            val idx = indexOfChild(key)
            if (!staticBg || idx > 1 || idx < 0) return true
        }
        return false
    }

    private fun invalidateRequestersForBranch(branch: View?) {
        for ((req, rs) in requesterShaders) {
            if (!req.isAttachedToWindow) continue
            val tc = if (rs.topChildKnown && (rs.topChild == null || rs.topChild?.parent === this)) {
                rs.topChild
            } else {
                topChildFor(req)
            }
            if (tc === branch) {
                req.invalidate()
            }
        }
    }

    private fun scheduleStaggeredFloatingRefresh() {
        pendingStaggeredBranches.clear()
        removeCallbacks(staggeredRefreshRunnable)
        defaultEntry?.let {
            it.dirty = true
            it.frostDirty = true
            invalidateRequestersForBranch(null)
        }
        for (key in entries.keys) {
            val idx = indexOfChild(key)
            if (idx > 1 && key.visibility == View.VISIBLE) {
                pendingStaggeredBranches.addLast(key)
            }
        }
        if (pendingStaggeredBranches.isNotEmpty()) {
            staggeredRefreshRunnable.run()
        }
    }

    private fun invalidateFloatingChildren() {
        for (key in entries.keys) {
            val idx = indexOfChild(key)
            if (idx > 1) {
                key.invalidate()
            }
        }
        // Also invalidate nested glass children inside floating containers (e.g. buttons in a top bar)
        // and window-level overlays (`topChild == null`, e.g. GlassDialog / GlassToaster).
        for ((req, rs) in requesterShaders) {
            if (!req.isAttachedToWindow) continue
            val tc = if (rs.topChildKnown && (rs.topChild == null || rs.topChild?.parent === this)) {
                rs.topChild
            } else {
                topChildFor(req)
            }
            if (tc == null || indexOfChild(tc) > 1) {
                req.invalidate()
            }
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        GlassConfig.addThemeListener(themeListener)
        if (GlassConfig.supportsAgsl) {
            viewTreeObserver.addOnScrollChangedListener(scrollListener)
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(liveScrollFrameRunnable)
        removeCallbacks(scrollSettleRunnable)
        removeCallbacks(staggeredRefreshRunnable)
        pendingStaggeredBranches.clear()
        floatingScratch.clear()
        scrollFrameScheduled = false
        scrollSettleScheduled = false
        captureFreezeCount = 0
        GlassConfig.removeThemeListener(themeListener)
        if (viewTreeObserver.isAlive) {
            viewTreeObserver.removeOnScrollChangedListener(scrollListener)
        }
        releaseAll()
        super.onDetachedFromWindow()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w <= 0 || h <= 0) releaseAll() else markBackdropDirty()
    }

    override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
        super.onScrollChanged(l, t, oldl, oldt)
        markBackdropDirty()
    }

    private fun topChildFor(target: View?): View? {
        if (target == null) return null
        var cur: View? = target
        while (cur != null) {
            val p = cur.parent
            if (p === this) return cur
            cur = if (p is View) p else null
        }
        return null
    }

    data class BackdropPair(
        val sharp: BitmapShader,
        val frost: BitmapShader,
        val isFullScreen: Boolean = true,
        val generation: Long = 0L
    )

    /**
     * Returns both sharp and silky gamma-blurred backdrop shaders mapped into [requester]'s local
     * space. Each top-level child branch ping-pongs between double-buffered bitmaps so RenderThread
     * never reads pixels being overwritten mid-frame, and each requester keeps its own 2-slot
     * [BitmapShader] instances so [BitmapShader.setLocalMatrix] never collides across sibling views
     * and ping-pong swaps never allocate shaders.
     */
    fun getBackdropPairFor(requester: View, forceRefresh: Boolean = false): BackdropPair? {
        // API 26-32 renders translucent Canvas specular glass without reading backdrop bitmaps;
        // skipping software View.draw() + 3-pass CPU Gaussian blur eliminates massive wasted work!
        if (!GlassConfig.supportsAgsl || isCapturing || width <= 0 || height <= 0) return null
        val density = resources.displayMetrics.density
        val scale = captureScale.coerceIn(0.25f, 0.75f)
        val fScale = (0.45f / density).coerceIn(0.10f, 0.22f)

        val existingReq = requesterShaders[requester]
        val topChild = if (existingReq != null && existingReq.topChildKnown &&
            (existingReq.topChild == null || existingReq.topChild?.parent === this)
        ) {
            existingReq.topChild
        } else {
            topChildFor(requester).also {
                if (existingReq != null) {
                    existingReq.topChild = it
                    existingReq.topChildKnown = true
                }
            }
        }

        // Band-clipped capture for localized floating branches (e.g. top bar, GlassTabBar)
        var originY = 0
        var regionH = height
        var isBandClipped = false
        if (topChild != null && topChild.height > 0) {
            val marginPx = (if (liveScrollBackdropCapture) 56f else 96f) * density
            val bandTop = (topChild.top - marginPx.roundToInt()).coerceAtLeast(0)
            val bandBottom = (topChild.bottom + marginPx.roundToInt()).coerceAtMost(height)
            val bandH = bandBottom - bandTop
            if (bandH in 1 until (height * 0.65f).toInt()) {
                originY = bandTop
                regionH = bandH
                isBandClipped = true
            }
        }

        val effScale = if (isBandClipped) minOf(scale, 0.35f) else scale
        val effFrostScale = if (isBandClipped) minOf(fScale, scrollBandScale.coerceIn(0.12f, 0.30f)) else fScale
        val bw = maxOf(1, (width * effScale).roundToInt())
        val bh = maxOf(1, (regionH * effScale).roundToInt())
        val fw = maxOf(1, (width * effFrostScale).roundToInt())
        val fh = maxOf(1, (regionH * effFrostScale).roundToInt())

        val entry = ensureEntry(topChild, bw, bh, fw, fh, originY, regionH, isBandClipped)
        val nowNs = System.nanoTime()
        val isDark = GlassConfig.palette.isDark
        val frozen = captureFreezeCount > 0 && entry.generation > 0L && !entry.allowOneFrozenCapture
        val shouldCapture = !frozen && (entry.dirty || (forceRefresh && (nowNs - entry.lastCaptureNs >= 16_000_000L)))

        if (shouldCapture) {
            // Ping-pong to the off-duty buffer so any in-flight RenderThread display list keeps its pixels intact.
            val nextSlot = (entry.activeSlot + 1) and 1
            val useFastScroll = entry.fastScrollPass && isBandClipped
            val isFastProxy = isBandClipped && (useFastScroll || entry.generation > 0L)
            val prevFastFlag = isFastBackdropCapture
            isFastBackdropCapture = isFastProxy
            isCapturing = true

            if (useFastScroll) {
                // Ultra-fast direct-to-frost-bitmap band capture during active scroll:
                // Captures directly into the compact frost bitmap (~160×38 px) with flat glass proxies
                // -> skips sharp bitmap draw + downsample blit completely (~0.3ms total on Snapdragon 870)!
                val frostBmp = entry.frostBmps[nextSlot]
                val frostCanvas = entry.frostCanvases[nextSlot]
                frostBmp.eraseColor(GlassConfig.palette.surface)
                val saveCount = frostCanvas.save()
                val sx = fw / width.toFloat()
                val sy = fh / regionH.toFloat()
                frostCanvas.scale(sx, sy)
                if (originY != 0) frostCanvas.translate(0f, -originY.toFloat())
                try {
                    drawUnderlyingChildren(frostCanvas, topChild, originY, regionH)
                } finally {
                    isCapturing = false
                    isFastBackdropCapture = prevFastFlag
                    frostCanvas.restoreToCount(saveCount)
                }
                val sigmaSmall = (frostBlurDp * density * effFrostScale).coerceAtLeast(0.5f)
                val radius = ((sqrt((4.0 * sigmaSmall * sigmaSmall + 1.0)) - 1.0) * 0.5).roundToInt().coerceIn(1, 10)
                // 2-pass separable box blur at ~160×38 px is visually silky smooth and runs in <0.12ms!
                fastGammaBoxBlur(frostBmp, radius = radius, passes = 2, isDark = isDark)

                // Keep sharp slot synchronized cheaply for any CLEAR/LIQUID floating bar without re-drawing view tree
                val sharpCanvas = entry.sharpCanvases[nextSlot]
                srcRect.set(0, 0, fw, fh)
                dstRect.set(0, 0, bw, bh)
                sharpCanvas.drawBitmap(frostBmp, srcRect, dstRect, filterPaint)

                entry.activeSlot = nextSlot
                entry.dirty = false
                entry.frostDirty = false
                entry.fastScrollPass = false
                entry.allowOneFrozenCapture = false
                entry.lastBlurDark = isDark
                entry.lastCaptureNs = nowNs
                entry.generation++
            } else {
                val sharpBmp = entry.sharpBmps[nextSlot]
                val sharpCanvas = entry.sharpCanvases[nextSlot]
                sharpBmp.eraseColor(GlassConfig.palette.surface)
                val saveCount = sharpCanvas.save()
                sharpCanvas.scale(bw / width.toFloat(), bh / regionH.toFloat())
                if (originY != 0) sharpCanvas.translate(0f, -originY.toFloat())
                try {
                    drawUnderlyingChildren(sharpCanvas, topChild, originY, regionH)
                } finally {
                    isCapturing = false
                    isFastBackdropCapture = prevFastFlag
                    sharpCanvas.restoreToCount(saveCount)
                }
                entry.activeSlot = nextSlot
                entry.dirty = false
                entry.frostDirty = true
                entry.fastScrollPass = false
                entry.lastCaptureNs = nowNs
                entry.generation++
            }
        }

        val slot = entry.activeSlot
        val activeSharp = entry.sharpBmps[slot]
        val activeFrost = entry.frostBmps[slot]

        if (!frozen && (entry.frostDirty || entry.lastBlurDark != isDark)) {
            val fc = entry.frostCanvases[slot]
            srcRect.set(0, 0, activeSharp.width, activeSharp.height)
            dstRect.set(0, 0, fw, fh)
            fc.drawBitmap(activeSharp, srcRect, dstRect, filterPaint)
            // Density-calibrated 3-pass separable box blur matching `FROSTED.frost = 10` CSS px:
            // variance = passes * ((2R+1)^2 - 1) / 12  =>  (2R+1)^2 = 4 * sigmaSmall^2 + 1
            val sigmaSmall = (frostBlurDp * density * effFrostScale).coerceAtLeast(0.5f)
            val radius = ((sqrt((4.0 * sigmaSmall * sigmaSmall + 1.0)) - 1.0) * 0.5).roundToInt().coerceIn(1, 14)
            fastGammaBoxBlur(activeFrost, radius = radius, passes = 3, isDark = isDark)
            entry.frostDirty = false
            entry.allowOneFrozenCapture = false
            entry.lastBlurDark = isDark
            entry.generation++
        } else if (entry.allowOneFrozenCapture && !entry.dirty && !entry.frostDirty) {
            entry.allowOneFrozenCapture = false
        }

        val shaders = ensureRequesterShaders(requester, entry, topChild)

        getLocationInWindow(selfLoc)
        requester.getLocationInWindow(tempLoc)
        val dx = (selfLoc[0] - tempLoc[0]).toFloat()
        val dy = (selfLoc[1] - tempLoc[1]).toFloat()

        shaderMatrix.reset()
        shaderMatrix.setScale(width.toFloat() / bw.toFloat(), regionH.toFloat() / bh.toFloat())
        shaderMatrix.postTranslate(dx, dy + originY.toFloat())
        shaders.sharpShaders[slot].setLocalMatrix(shaderMatrix)

        frostMatrix.reset()
        frostMatrix.setScale(width.toFloat() / fw.toFloat(), regionH.toFloat() / fh.toFloat())
        frostMatrix.postTranslate(dx, dy + originY.toFloat())
        shaders.frostShaders[slot].setLocalMatrix(frostMatrix)

        if (shaders.pairGens[slot] != entry.generation) {
            shaders.pairGens[slot] = entry.generation
            shaders.pairs[slot] = BackdropPair(
                shaders.sharpShaders[slot],
                shaders.frostShaders[slot],
                isFullScreen = true,
                generation = entry.generation
            )
        }
        return shaders.pairs[slot]
    }

    /** Draws all siblings underneath [topChild], culling views strictly outside `[originY, originY + regionH]`. */
    private fun drawUnderlyingChildren(
        canvas: Canvas,
        topChild: View?,
        originY: Int,
        regionH: Int
    ) {
        background?.draw(canvas)
        val bandTop = originY.toFloat()
        val bandBottom = (originY + regionH).toFloat()
        val limitIdx = if (topChild == null) childCount else indexOfChild(topChild).let { if (it < 0) childCount else it }
        for (i in 0 until limitIdx) {
            val child = getChildAt(i)
            if (child.visibility != View.VISIBLE || child === topChild) continue
            // Skip siblings completely outside the captured band (e.g. topBarCard when capturing GlassTabBar!)
            val cTop = child.top + child.translationY
            val cBottom = child.bottom + child.translationY
            if (cBottom <= bandTop || cTop >= bandBottom) continue
            val cSave = canvas.save()
            canvas.translate(child.left.toFloat(), child.top.toFloat())
            val cm = child.matrix
            if (!cm.isIdentity) canvas.concat(cm)
            if (child.scrollX != 0 || child.scrollY != 0) {
                canvas.clipRect(0f, 0f, child.width.toFloat(), child.height.toFloat())
                canvas.translate(-child.scrollX.toFloat(), -child.scrollY.toFloat())
            }
            child.draw(canvas)
            canvas.restoreToCount(cSave)
        }
    }

    /** Convenience wrapper for callers that only need the sharp texture. */
    fun getBackdropShaderFor(requester: View, forceRefresh: Boolean = false): BitmapShader? =
        getBackdropPairFor(requester, forceRefresh)?.sharp

    /**
     * Separable O(W*H) 3-pass box blur approximating a true Gaussian sigma with:
     * - Exact `FROSTED` gamma weighting (`gamma = 1.4` light / `0.8` dark per `glass-surface.tsx`)
     * - 12-bit intermediate precision (`0..4095`) and half-up rounding `(sum + div/2) / div`
     *   eliminating multi-pass integer truncation darkening.
     */
    private fun fastGammaBoxBlur(bmp: Bitmap, radius: Int, passes: Int, isDark: Boolean) {
        val w = bmp.width
        val h = bmp.height
        val count = w * h
        if (w <= 2 || h <= 2 || radius <= 0) return

        if (scratchPixels.size < count) {
            scratchPixels = IntArray(count)
            rA = IntArray(count); gA = IntArray(count); bA = IntArray(count)
            rB = IntArray(count); gB = IntArray(count); bB = IntArray(count)
        }
        val pixels = scratchPixels
        bmp.getPixels(pixels, 0, w, 0, 0, w, h)

        val toLut = if (isDark) DARK_TO_GAMMA else LIGHT_TO_GAMMA
        val fromLut = if (isDark) DARK_FROM_GAMMA else LIGHT_FROM_GAMMA

        for (i in 0 until count) {
            val c = pixels[i]
            rA[i] = toLut[(c shr 16) and 0xFF]
            gA[i] = toLut[(c shr 8) and 0xFF]
            bA[i] = toLut[c and 0xFF]
        }

        val div = radius * 2 + 1
        val halfDiv = div ushr 1
        val invMul = ((1L shl 24) + div - 1L) / div
        val wm1 = w - 1
        val hm1 = h - 1
        val branchlessH = w > radius * 2 + 2
        val branchlessV = h > radius * 2 + 2

        repeat(passes) {
            // Horizontal pass: A -> B
            if (branchlessH) {
                val rEnd = radius
                val midEnd = wm1 - radius
                for (y in 0 until h) {
                    val rowOff = y * w
                    var rSum = rA[rowOff] * (radius + 1)
                    var gSum = gA[rowOff] * (radius + 1)
                    var bSum = bA[rowOff] * (radius + 1)
                    for (i in 1..radius) {
                        val idx = rowOff + i
                        rSum += rA[idx]; gSum += gA[idx]; bSum += bA[idx]
                    }
                    val firstR = rA[rowOff]; val firstG = gA[rowOff]; val firstB = bA[rowOff]
                    for (x in 0..rEnd) {
                        val dstIdx = rowOff + x
                        rB[dstIdx] = (((rSum + halfDiv).toLong() * invMul) ushr 24).toInt()
                        gB[dstIdx] = (((gSum + halfDiv).toLong() * invMul) ushr 24).toInt()
                        bB[dstIdx] = (((bSum + halfDiv).toLong() * invMul) ushr 24).toInt()
                        val inIdx = rowOff + x + radius + 1
                        rSum += rA[inIdx] - firstR
                        gSum += gA[inIdx] - firstG
                        bSum += bA[inIdx] - firstB
                    }
                    for (x in (rEnd + 1) until midEnd) {
                        val dstIdx = rowOff + x
                        rB[dstIdx] = (((rSum + halfDiv).toLong() * invMul) ushr 24).toInt()
                        gB[dstIdx] = (((gSum + halfDiv).toLong() * invMul) ushr 24).toInt()
                        bB[dstIdx] = (((bSum + halfDiv).toLong() * invMul) ushr 24).toInt()
                        val outIdx = dstIdx - radius
                        val inIdx = dstIdx + radius + 1
                        rSum += rA[inIdx] - rA[outIdx]
                        gSum += gA[inIdx] - gA[outIdx]
                        bSum += bA[inIdx] - bA[outIdx]
                    }
                    val lastIdx = rowOff + wm1
                    val lastR = rA[lastIdx]; val lastG = gA[lastIdx]; val lastB = bA[lastIdx]
                    for (x in midEnd until w) {
                        val dstIdx = rowOff + x
                        rB[dstIdx] = (((rSum + halfDiv).toLong() * invMul) ushr 24).toInt()
                        gB[dstIdx] = (((gSum + halfDiv).toLong() * invMul) ushr 24).toInt()
                        bB[dstIdx] = (((bSum + halfDiv).toLong() * invMul) ushr 24).toInt()
                        val outIdx = dstIdx - radius
                        rSum += lastR - rA[outIdx]
                        gSum += lastG - gA[outIdx]
                        bSum += lastB - bA[outIdx]
                    }
                }
            } else {
                for (y in 0 until h) {
                    val rowOff = y * w
                    var rSum = 0; var gSum = 0; var bSum = 0
                    for (i in -radius..radius) {
                        val idx = rowOff + i.coerceIn(0, wm1)
                        rSum += rA[idx]; gSum += gA[idx]; bSum += bA[idx]
                    }
                    for (x in 0 until w) {
                        val dstIdx = rowOff + x
                        rB[dstIdx] = (((rSum + halfDiv).toLong() * invMul) ushr 24).toInt()
                        gB[dstIdx] = (((gSum + halfDiv).toLong() * invMul) ushr 24).toInt()
                        bB[dstIdx] = (((bSum + halfDiv).toLong() * invMul) ushr 24).toInt()
                        val outIdx = rowOff + (x - radius).coerceIn(0, wm1)
                        val inIdx = rowOff + (x + radius + 1).coerceIn(0, wm1)
                        rSum += rA[inIdx] - rA[outIdx]
                        gSum += gA[inIdx] - gA[outIdx]
                        bSum += bA[inIdx] - bA[outIdx]
                    }
                }
            }
            // Vertical pass: B -> A
            if (branchlessV) {
                val rEnd = radius
                val midEnd = hm1 - radius
                val radW = radius * w
                val rad1W = (radius + 1) * w
                val lastRowOff = hm1 * w
                for (x in 0 until w) {
                    val firstR = rB[x]; val firstG = gB[x]; val firstB = bB[x]
                    var rSum = firstR * (radius + 1)
                    var gSum = firstG * (radius + 1)
                    var bSum = firstB * (radius + 1)
                    var idx = x + w
                    for (i in 1..radius) {
                        rSum += rB[idx]; gSum += gB[idx]; bSum += bB[idx]
                        idx += w
                    }
                    var dstIdx = x
                    var inIdx = x + rad1W
                    for (y in 0..rEnd) {
                        rA[dstIdx] = (((rSum + halfDiv).toLong() * invMul) ushr 24).toInt()
                        gA[dstIdx] = (((gSum + halfDiv).toLong() * invMul) ushr 24).toInt()
                        bA[dstIdx] = (((bSum + halfDiv).toLong() * invMul) ushr 24).toInt()
                        rSum += rB[inIdx] - firstR
                        gSum += gB[inIdx] - firstG
                        bSum += bB[inIdx] - firstB
                        dstIdx += w
                        inIdx += w
                    }
                    var outIdx = dstIdx - radW
                    for (y in (rEnd + 1) until midEnd) {
                        rA[dstIdx] = (((rSum + halfDiv).toLong() * invMul) ushr 24).toInt()
                        gA[dstIdx] = (((gSum + halfDiv).toLong() * invMul) ushr 24).toInt()
                        bA[dstIdx] = (((bSum + halfDiv).toLong() * invMul) ushr 24).toInt()
                        rSum += rB[inIdx] - rB[outIdx]
                        gSum += gB[inIdx] - gB[outIdx]
                        bSum += bB[inIdx] - bB[outIdx]
                        dstIdx += w
                        inIdx += w
                        outIdx += w
                    }
                    val lastIdx = lastRowOff + x
                    val lastR = rB[lastIdx]; val lastG = gB[lastIdx]; val lastB = bB[lastIdx]
                    for (y in midEnd until h) {
                        rA[dstIdx] = (((rSum + halfDiv).toLong() * invMul) ushr 24).toInt()
                        gA[dstIdx] = (((gSum + halfDiv).toLong() * invMul) ushr 24).toInt()
                        bA[dstIdx] = (((bSum + halfDiv).toLong() * invMul) ushr 24).toInt()
                        rSum += lastR - rB[outIdx]
                        gSum += lastG - gB[outIdx]
                        bSum += lastB - bB[outIdx]
                        dstIdx += w
                        outIdx += w
                    }
                }
            } else {
                for (x in 0 until w) {
                    var rSum = 0; var gSum = 0; var bSum = 0
                    for (i in -radius..radius) {
                        val idx = i.coerceIn(0, hm1) * w + x
                        rSum += rB[idx]; gSum += gB[idx]; bSum += bB[idx]
                    }
                    for (y in 0 until h) {
                        val dstIdx = y * w + x
                        rA[dstIdx] = (((rSum + halfDiv).toLong() * invMul) ushr 24).toInt()
                        gA[dstIdx] = (((gSum + halfDiv).toLong() * invMul) ushr 24).toInt()
                        bA[dstIdx] = (((bSum + halfDiv).toLong() * invMul) ushr 24).toInt()
                        val outIdx = (y - radius).coerceIn(0, hm1) * w + x
                        val inIdx = (y + radius + 1).coerceIn(0, hm1) * w + x
                        rSum += rB[inIdx] - rB[outIdx]
                        gSum += gB[inIdx] - gB[outIdx]
                        bSum += bB[inIdx] - bB[outIdx]
                    }
                }
            }
        }

        for (i in 0 until count) {
            val r = fromLut[rA[i].coerceIn(0, 4095)]
            val g = fromLut[gA[i].coerceIn(0, 4095)]
            val b = fromLut[bA[i].coerceIn(0, 4095)]
            pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        bmp.setPixels(pixels, 0, w, 0, 0, w, h)
    }

    /**
     * Pre-captures and blurs all existing dirty backdrop entries in a single controlled pass
     * (used by `GlassSweep` behind its opaque cover BEFORE the wave animation begins so zero
     * capture or CPU blur happens mid-animation).
     */
    fun prewarmBackdrops() {
        if (!GlassConfig.supportsAgsl || isCapturing || width <= 0 || height <= 0) return
        val prevFreeze = captureFreezeCount
        captureFreezeCount = 0
        try {
            val keys = entries.keys.toList()
            for (topChild in keys) {
                if (topChild.parent === this && topChild.visibility == View.VISIBLE) {
                    getBackdropPairFor(topChild, forceRefresh = false)
                }
            }
            val defEntry = defaultEntry
            if (defEntry != null && (defEntry.dirty || defEntry.frostDirty)) {
                var overlayReq: View? = null
                for ((req, rs) in requesterShaders) {
                    if (req.isAttachedToWindow && req.visibility == View.VISIBLE &&
                        ((rs.topChildKnown && rs.topChild == null) || topChildFor(req) == null)
                    ) {
                        overlayReq = req
                        break
                    }
                }
                if (overlayReq != null) {
                    getBackdropPairFor(overlayReq, forceRefresh = false)
                }
            }
        } finally {
            captureFreezeCount = prevFreeze
        }
    }

    /** Captures a fresh snapshot of this layout for `GlassSweep`. */
    fun captureFullSnapshot(scaleFactor: Float = 0.5f): Bitmap? {
        if (isCapturing || width <= 0 || height <= 0) return null
        val s = scaleFactor.coerceIn(0.25f, 1f)
        val bmp = Bitmap.createBitmap(
            maxOf(1, (width * s).toInt()),
            maxOf(1, (height * s).toInt()),
            Bitmap.Config.ARGB_8888
        )
        val c = Canvas(bmp)
        c.scale(s, s)
        isCapturing = true
        try {
            draw(c)
        } finally {
            isCapturing = false
        }
        return bmp
    }

    /**
     * Fast hardware-accelerated window snapshot using [PixelCopy] (API 26+) so AGSL liquid glass
     * surfaces are captured accurately on the GPU in ~1-2ms with zero CPU `View.draw()` stall;
     * falls back cleanly to software snapshot on any failure.
     */
    fun captureSnapshotAsync(
        activity: Activity,
        targetView: View = this,
        scaleFactor: Float = 0.5f,
        onReady: (Bitmap?) -> Unit
    ) {
        captureViewSnapshotAsync(activity, targetView, scaleFactor, this, onReady)
    }

    private fun ensureRequesterShaders(
        requester: View,
        entry: CacheEntry,
        topChild: View?
    ): RequesterShaders {
        val existing = requesterShaders[requester]
        if (existing != null && existing.sharpBmps === entry.sharpBmps && existing.frostBmps === entry.frostBmps) {
            existing.topChild = topChild
            existing.topChildKnown = true
            return existing
        }
        val sharp0 = BitmapShader(entry.sharpBmps[0], Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        val sharp1 = BitmapShader(entry.sharpBmps[1], Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        val frost0 = BitmapShader(entry.frostBmps[0], Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        val frost1 = BitmapShader(entry.frostBmps[1], Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        val created = RequesterShaders(
            sharpBmps = entry.sharpBmps,
            frostBmps = entry.frostBmps,
            sharpShaders = arrayOf(sharp0, sharp1),
            frostShaders = arrayOf(frost0, frost1),
            pairs = arrayOf(
                BackdropPair(sharp0, frost0, isFullScreen = true, generation = -1L),
                BackdropPair(sharp1, frost1, isFullScreen = true, generation = -1L)
            ),
            pairGens = longArrayOf(-1L, -1L),
            topChild = topChild,
            topChildKnown = true
        )
        requesterShaders[requester] = created
        return created
    }

    private fun ensureEntry(
        key: View?,
        bw: Int,
        bh: Int,
        fw: Int,
        fh: Int,
        originY: Int,
        regionH: Int,
        isBandClipped: Boolean = false
    ): CacheEntry {
        val existing = if (key == null) defaultEntry else entries[key]
        if (existing != null &&
            existing.originY == originY && existing.regionH == regionH &&
            existing.isBandClipped == isBandClipped &&
            !existing.sharpBmps[0].isRecycled && !existing.sharpBmps[1].isRecycled &&
            existing.sharpBmps[0].width == bw && existing.sharpBmps[0].height == bh &&
            !existing.frostBmps[0].isRecycled && !existing.frostBmps[1].isRecycled &&
            existing.frostBmps[0].width == fw && existing.frostBmps[0].height == fh
        ) {
            return existing
        }
        val sharp0 = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        val sharp1 = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        val frost0 = Bitmap.createBitmap(fw, fh, Bitmap.Config.ARGB_8888)
        val frost1 = Bitmap.createBitmap(fw, fh, Bitmap.Config.ARGB_8888)
        val created = CacheEntry(
            sharpBmps = arrayOf(sharp0, sharp1),
            sharpCanvases = arrayOf(Canvas(sharp0), Canvas(sharp1)),
            frostBmps = arrayOf(frost0, frost1),
            frostCanvases = arrayOf(Canvas(frost0), Canvas(frost1)),
            originY = originY,
            regionH = regionH,
            isBandClipped = isBandClipped,
            activeSlot = 0,
            dirty = true,
            frostDirty = true
        )
        if (key == null) defaultEntry = created else entries[key] = created
        return created
    }

    private fun releaseAll() {
        defaultEntry = null
        entries.clear()
        requesterShaders.clear()
        lookupCache.clear()
    }

    companion object {
        /**
         * `true` on the UI thread while [GlassBackdropLayout] is drawing underlying children into
         * a small blurred band bitmap (e.g. behind `GlassTabBar`). Allows [GlassRenderer] to draw
         * a single flat rounded-rect proxy (~0.02ms) instead of multi-ring shadows & gradients!
         */
        internal var isFastBackdropCapture: Boolean = false

        // Precomputed gamma LUTs matching `FROSTED.light.gamma = 1.4` and `FROSTED.dark.gamma = 0.8`.
        private val LIGHT_TO_GAMMA = IntArray(256) { i ->
            ((i / 255.0).pow(1.4) * 4095.0 + 0.5).toInt().coerceIn(0, 4095)
        }
        private val LIGHT_FROM_GAMMA = IntArray(4096) { j ->
            ((j / 4095.0).pow(1.0 / 1.4) * 255.0 + 0.5).toInt().coerceIn(0, 255)
        }
        private val DARK_TO_GAMMA = IntArray(256) { i ->
            ((i / 255.0).pow(0.8) * 4095.0 + 0.5).toInt().coerceIn(0, 4095)
        }
        private val DARK_FROM_GAMMA = IntArray(4096) { j ->
            ((j / 4095.0).pow(1.0 / 0.8) * 255.0 + 0.5).toInt().coerceIn(0, 255)
        }

        private class CachedLookup(
            val parentRef: WeakReference<ViewParent>,
            val rootRef: WeakReference<View>,
            val backdropRef: WeakReference<GlassBackdropLayout>
        )

        private val lookupCache = WeakHashMap<View, CachedLookup>()

        /**
         * Finds the nearest ancestor [GlassBackdropLayout], or falls back to searching the window's
         * `rootView` so window-level overlays (`GlassDialogOverlay`, `GlassToaster`, `GlassPopupOverlay`)
         * and their child glass controls get full AGSL frosted backdrops instead of Canvas2D fallback.
         * Cached in O(1) per attached view while its parent/root remain unchanged.
         */
        fun findNearest(view: View): GlassBackdropLayout? {
            if (view.isAttachedToWindow) {
                val root = view.rootView
                val cached = lookupCache[view]
                if (cached != null &&
                    cached.parentRef.get() === view.parent &&
                    cached.rootRef.get() === root
                ) {
                    val b = cached.backdropRef.get()
                    if (b != null && b.isAttachedToWindow && b.rootView === root) {
                        return b
                    }
                }
            }
            var found: GlassBackdropLayout? = null
            var p = view.parent
            while (p is ViewGroup) {
                if (p is GlassBackdropLayout) {
                    found = p
                    break
                }
                p = p.parent
            }
            if (found == null) {
                val root = view.rootView as? ViewGroup ?: return null
                found = findInTree(root)
            }
            if (found != null && view.isAttachedToWindow) {
                lookupCache[view] = CachedLookup(
                    WeakReference(view.parent),
                    WeakReference(view.rootView),
                    WeakReference(found)
                )
            }
            return found
        }

        private val mainHandler = Handler(Looper.getMainLooper())

        /**
         * Captures [targetView] cleanly using hardware [PixelCopy] when available, falling back
         * to scaled software rendering if the window surface is not ready.
         */
        internal fun captureViewSnapshotAsync(
            activity: Activity,
            targetView: View,
            scaleFactor: Float = 0.5f,
            backdrop: GlassBackdropLayout? = null,
            onReady: (Bitmap?) -> Unit
        ) {
            val w = targetView.width
            val h = targetView.height
            if (w <= 0 || h <= 0) {
                onReady(null)
                return
            }
            val s = scaleFactor.coerceIn(0.25f, 1f)
            val bw = maxOf(1, (w * s).toInt())
            val bh = maxOf(1, (h * s).toInt())
            val window = activity.window
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && window != null && targetView.isAttachedToWindow) {
                val decor = window.decorView
                if (decor.width > 0 && decor.height > 0) {
                    val loc = IntArray(2)
                    targetView.getLocationInWindow(loc)
                    val left = loc[0].coerceIn(0, decor.width - 1)
                    val top = loc[1].coerceIn(0, decor.height - 1)
                    val right = (loc[0] + w).coerceIn(left + 1, decor.width)
                    val bottom = (loc[1] + h).coerceIn(top + 1, decor.height)
                    val srcRect = Rect(left, top, right, bottom)
                    val dest = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
                    try {
                        PixelCopy.request(
                            window,
                            srcRect,
                            dest,
                            { result ->
                                if (result == PixelCopy.SUCCESS) {
                                    onReady(dest)
                                } else {
                                    onReady(captureSoftwareView(targetView, bw, bh, backdrop))
                                }
                            },
                            mainHandler
                        )
                        return
                    } catch (_: Throwable) {
                        // Fall through to software snapshot
                    }
                }
            }
            onReady(captureSoftwareView(targetView, bw, bh, backdrop))
        }

        private fun captureSoftwareView(
            targetView: View,
            bw: Int,
            bh: Int,
            backdrop: GlassBackdropLayout?
        ): Bitmap? {
            if (backdrop != null && targetView === backdrop) {
                return backdrop.captureFullSnapshot(bw.toFloat() / targetView.width.coerceAtLeast(1))
            }
            val w = targetView.width
            val h = targetView.height
            if (w <= 0 || h <= 0) return null
            val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            c.scale(bw / w.toFloat(), bh / h.toFloat())
            val prevCap = backdrop?.isCapturing ?: false
            backdrop?.isCapturing = true
            try {
                targetView.draw(c)
            } finally {
                if (backdrop != null) backdrop.isCapturing = prevCap
            }
            return bmp
        }

        private fun findInTree(vg: ViewGroup): GlassBackdropLayout? {
            if (vg is GlassBackdropLayout) return vg
            for (i in 0 until vg.childCount) {
                val child = vg.getChildAt(i)
                if (child is GlassBackdropLayout) return child
                if (child is ViewGroup) {
                    val found = findInTree(child)
                    if (found != null) return found
                }
            }
            return null
        }
    }
}

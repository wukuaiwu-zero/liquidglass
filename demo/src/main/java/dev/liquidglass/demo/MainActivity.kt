package dev.liquidglass.demo

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import dev.liquidglass.components.GlassAccordion
import dev.liquidglass.components.GlassActionButton
import dev.liquidglass.components.GlassBadge
import dev.liquidglass.components.GlassButton
import dev.liquidglass.components.GlassButtonGroup
import dev.liquidglass.components.GlassButtonSize
import dev.liquidglass.components.GlassCard
import dev.liquidglass.components.GlassCheckbox
import dev.liquidglass.components.GlassDateReel
import dev.liquidglass.components.GlassDialog
import dev.liquidglass.components.GlassDropdownMenu
import dev.liquidglass.components.GlassGroupAction
import dev.liquidglass.components.GlassInput
import dev.liquidglass.components.GlassMenu
import dev.liquidglass.components.GlassMenuItem
import dev.liquidglass.components.GlassPopover
import dev.liquidglass.components.GlassSearch
import dev.liquidglass.components.GlassSelect
import dev.liquidglass.components.GlassSlideToConfirm
import dev.liquidglass.components.GlassSlider
import dev.liquidglass.components.GlassSweep
import dev.liquidglass.components.GlassSweepDirection
import dev.liquidglass.components.GlassSwitch
import dev.liquidglass.components.GlassTabBar
import dev.liquidglass.components.GlassTabItem
import dev.liquidglass.components.GlassTabs
import dev.liquidglass.components.GlassToaster
import dev.liquidglass.core.GlassBackdropLayout
import dev.liquidglass.core.GlassConfig
import dev.liquidglass.core.GlassCounter
import dev.liquidglass.core.GlassIconType
import dev.liquidglass.core.GlassMaterial
import dev.liquidglass.core.GlassSurface
import dev.liquidglass.core.dpPx
import dev.liquidglass.core.glassDpPx
import dev.liquidglass.core.withAlpha

class MainActivity : AppCompatActivity() {

    private lateinit var backdropLayout: GlassBackdropLayout
    private lateinit var backdropCanvas: BackdropCanvasView
    private lateinit var pageScroll: ScrollView
    private lateinit var pageContainer: LinearLayout
    private lateinit var headerHost: FrameLayout
    private lateinit var tabContentHost: FrameLayout
    private lateinit var topScrim: View
    private lateinit var bottomScrim: View
    private lateinit var tabBar: GlassTabBar

    private var currentTab = 0
    private var gridToggleBtn: GlassButton? = null
    private var cachedDark: Boolean? = null
    private val cachedPages = arrayOfNulls<LinearLayout>(4)
    private var toastSeq = 0
    private val surfaces = listOf(GlassSurface.HYBRID, GlassSurface.LIQUID, GlassSurface.CLEAR, GlassSurface.FROSTED)

    companion object {
        private const val STATE_TAB = "lg_tab"
        private const val STATE_DARK = "lg_dark"
        private const val STATE_SURFACE = "lg_surface"
        private const val STATE_BACKDROP = "lg_backdrop"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)

        val initBackdropStyle = if (savedInstanceState != null) {
            currentTab = savedInstanceState.getInt(STATE_TAB, 0)
            val dark = savedInstanceState.getBoolean(STATE_DARK, GlassConfig.isDark)
            val surfOrd = savedInstanceState.getInt(STATE_SURFACE, GlassConfig.defaultSurface.ordinal)
            val surf = GlassSurface.entries.getOrElse(surfOrd) { GlassSurface.HYBRID }
            GlassConfig.setTheme(dark, surf)
            DemoBackdropStyle.entries.getOrElse(savedInstanceState.getInt(STATE_BACKDROP, 0)) { DemoBackdropStyle.GRID }
        } else {
            DemoBackdropStyle.GRID
        }
        applySystemBars()

        backdropLayout = GlassBackdropLayout(this).apply {
            captureScale = 0.5f
        }
        backdropCanvas = BackdropCanvasView(this).apply {
            style = initBackdropStyle
        }
        backdropLayout.addView(
            backdropCanvas,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        pageScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            clipChildren = false
            setPadding(glassDpPx(16f), glassDpPx(48f), glassDpPx(16f), glassDpPx(128f))
        }
        pageContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            clipChildren = false
            clipToPadding = false
        }
        headerHost = FrameLayout(this).apply {
            clipChildren = false
            clipToPadding = false
        }
        tabContentHost = FrameLayout(this).apply {
            clipChildren = false
            clipToPadding = false
        }
        pageContainer.addView(
            headerHost,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        pageContainer.addView(
            tabContentHost,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        pageScroll.addView(
            pageContainer,
            ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        backdropLayout.addView(
            pageScroll,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        )

        // Soft top fade scrim behind the status bar so scrolled text stays crisp
        topScrim = View(this).apply {
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        // Soft bottom fade scrim above floating GlassTabBar so scrolled cards never clash harshly behind it
        bottomScrim = View(this).apply {
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        updateBottomScrim()
        backdropLayout.addView(
            topScrim,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                glassDpPx(44f),
                Gravity.TOP
            )
        )
        backdropLayout.addView(
            bottomScrim,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                glassDpPx(96f),
                Gravity.BOTTOM
            )
        )

        // Floating bottom GlassTabBar (04 Navigate)
        tabBar = GlassTabBar(this).apply {
            items = listOf(
                GlassTabItem("Overview", GlassIconType.HOME),
                GlassTabItem("Controls", GlassIconType.SLIDERS),
                GlassTabItem("Pickers", GlassIconType.CALENDAR),
                GlassTabItem("Overlays", GlassIconType.LAYERS)
            )
            selectedIndex = currentTab
            onTabSelected = { idx ->
                if (currentTab != idx) {
                    currentTab = idx
                    renderPage(forceRebuild = false)
                    pageScroll.scrollTo(0, 0)
                }
            }
        }
        backdropLayout.addView(
            tabBar,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply {
                bottomMargin = glassDpPx(16f)
            }
        )

        setContentView(backdropLayout)
        ViewCompat.setOnApplyWindowInsetsListener(backdropLayout) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            pageScroll.setPadding(glassDpPx(16f), bars.top + glassDpPx(14f), glassDpPx(16f), bars.bottom + glassDpPx(120f))
            (topScrim.layoutParams as? FrameLayout.LayoutParams)?.let { tlp ->
                tlp.height = bars.top + glassDpPx(18f)
                topScrim.layoutParams = tlp
            }
            (bottomScrim.layoutParams as? FrameLayout.LayoutParams)?.let { slp ->
                slp.height = bars.bottom + glassDpPx(92f)
                bottomScrim.layoutParams = slp
            }
            (tabBar.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
                lp.bottomMargin = bars.bottom + glassDpPx(6f)
                tabBar.layoutParams = lp
            }
            insets
        }
        renderPage()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_TAB, currentTab)
        outState.putBoolean(STATE_DARK, GlassConfig.isDark)
        outState.putInt(STATE_SURFACE, GlassConfig.defaultSurface.ordinal)
        if (::backdropCanvas.isInitialized) {
            outState.putInt(STATE_BACKDROP, backdropCanvas.style.ordinal)
        }
    }

    private fun updateBottomScrim() {
        val surf = GlassConfig.palette.surface
        topScrim.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(
                withAlpha(surf, 0.94f),
                withAlpha(surf, 0.72f),
                Color.TRANSPARENT
            )
        )
        bottomScrim.background = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(
                Color.TRANSPARENT,
                withAlpha(surf, 0.52f),
                withAlpha(surf, 0.88f)
            )
        )
    }

    private fun applySystemBars() {
        val ic = WindowCompat.getInsetsController(window, window.decorView)
        ic.isAppearanceLightStatusBars = !GlassConfig.isDark
        ic.isAppearanceLightNavigationBars = !GlassConfig.isDark
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
    }

    private fun renderPage(forceRebuild: Boolean = false) {
        val isDark = GlassConfig.isDark
        val themeChanged = forceRebuild || cachedDark != isDark
        if (themeChanged) {
            cachedDark = isDark
            headerHost.removeAllViews()
            headerHost.addView(buildHeader())
            tabContentHost.removeAllViews()
            for (i in cachedPages.indices) cachedPages[i] = null
        }

        val idx = currentTab.coerceIn(0, 3)
        var page = cachedPages[idx]
        if (page == null) {
            page = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                clipChildren = false
                clipToPadding = false
            }
            when (idx) {
                0 -> buildOverviewPage(page)
                1 -> buildControlsPage(page)
                2 -> buildPickersPage(page)
                else -> buildOverlaysPage(page)
            }
            cachedPages[idx] = page
            tabContentHost.addView(
                page,
                FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            )
        }
        for (i in cachedPages.indices) {
            cachedPages[i]?.visibility = if (i == idx) View.VISIBLE else View.GONE
        }

        backdropLayout.markBackdropDirty()
        applySystemBars()
        updateBottomScrim()
        backdropCanvas.invalidate()
        backdropLayout.post {
            backdropLayout.markBackdropDirty()
            tabBar.invalidate()
        }
    }

    private fun rowGapParams(gapDp: Float = 8f): LinearLayout.LayoutParams {
        return LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply {
            marginEnd = glassDpPx(gapDp)
        }
    }

    private fun buildHeader(): View {
        val p = GlassConfig.palette
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpPx(2f), 0, dpPx(2f), dpPx(12f))

            val topRow = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val titleCol = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
            }
            titleCol.addView(TextView(this@MainActivity).apply {
                text = "Liquid Glass"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                setTextColor(p.text)
            })
            titleCol.addView(TextView(this@MainActivity).apply {
                text = "22 Native Kotlin Components · ${GlassConfig.tierLabel}"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setTextColor(p.textMuted)
            })
            topRow.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            addView(topRow)

            // Quick utility pills row (Backdrop / Surface / Theme sweep) with 8dp spacing
            val controls = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(0, dpPx(12f), 0, 0)
            }
            val gridBtn = GlassButton(this@MainActivity).apply {
                text = if (backdropCanvas.style == DemoBackdropStyle.GRID) "Grid" else "Aurora"
                buttonSize = GlassButtonSize.XS
                shadowInsetDp = 4f
                onClick = {
                    backdropCanvas.style = if (backdropCanvas.style == DemoBackdropStyle.GRID) {
                        DemoBackdropStyle.AURORA
                    } else DemoBackdropStyle.GRID
                    text = if (backdropCanvas.style == DemoBackdropStyle.GRID) "Grid" else "Aurora"
                    backdropLayout.markBackdropDirty()
                    GlassConfig.notifyThemeChanged()
                }
            }
            gridToggleBtn = gridBtn
            controls.addView(gridBtn, rowGapParams(8f))
            controls.addView(GlassButton(this@MainActivity).apply {
                text = GlassConfig.defaultSurface.name.lowercase().replaceFirstChar { it.uppercase() }
                buttonSize = GlassButtonSize.XS
                shadowInsetDp = 4f
                onClick = {
                    val idx = surfaces.indexOf(GlassConfig.defaultSurface)
                    val next = surfaces[(idx + 1) % surfaces.size]
                    GlassConfig.setTheme(GlassConfig.isDark, next)
                    text = next.name.lowercase().replaceFirstChar { it.uppercase() }
                    backdropLayout.markBackdropDirty()
                }
            }, rowGapParams(8f))
            controls.addView(GlassButton(this@MainActivity).apply {
                text = if (GlassConfig.isDark) "Light" else "Dark"
                icon = if (GlassConfig.isDark) GlassIconType.SUN else GlassIconType.MOON
                iconAtStart = true
                buttonSize = GlassButtonSize.XS
                shadowInsetDp = 4f
                onClick = {
                    GlassSweep.sweepPage(
                        activity = this@MainActivity,
                        direction = GlassSweepDirection.TOP_TO_BOTTOM
                    ) {
                        GlassConfig.setTheme(!GlassConfig.isDark, GlassConfig.defaultSurface)
                        renderPage()
                    }
                }
            })
            addView(controls)
        }
    }

    private fun sectionHeader(number: String, verb: String, name: String, desc: String): View {
        val p = GlassConfig.palette
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpPx(4f), dpPx(18f), dpPx(4f), dpPx(8f))
            val row = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            row.addView(TextView(this@MainActivity).apply {
                text = "$number  "
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.MONOSPACE
                setTextColor(p.accent)
            })
            row.addView(TextView(this@MainActivity).apply {
                text = "$name · $verb"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
                typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
                setTextColor(p.text)
            })
            addView(row)
            addView(TextView(this@MainActivity).apply {
                text = desc
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setTextColor(p.textMuted)
                setPadding(0, dpPx(2f), 0, 0)
            })
        }
    }

    private fun buildOverviewPage(parent: LinearLayout) {
        val p = GlassConfig.palette

        // 01 Press — GlassButton
        parent.addView(sectionHeader("01", "Press", "GlassButton", "Swells under touch, shifts specular light, refracts backdrop."))
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        btnRow.addView(GlassButton(this).apply {
            text = "Play"
            buttonSize = GlassButtonSize.XL
            icon = GlassIconType.PLAY
            iconAtStart = true
            surface = GlassSurface.CLEAR
            onClick = { GlassToaster.of(this@MainActivity).show("GlassButton", "Clear liquid glass pressed!", icon = GlassIconType.PLAY) }
        }, rowGapParams(8f))
        btnRow.addView(GlassButton(this).apply {
            text = "Get started"
            buttonSize = GlassButtonSize.LG
            material = GlassMaterial.TINTED
            tintColor = p.accent
            tintMix = 0.88f
            customTextColor = Color.WHITE
            onClick = { GlassToaster.of(this@MainActivity).show("Tinted glass", "Adapts to any accent color.", icon = GlassIconType.SPARKLE) }
        })
        parent.addView(btnRow)

        // 02 Merge — GlassActionButton
        parent.addView(sectionHeader("02", "Merge", "GlassActionButton", "Arrow droplet melts into body on press, then draws a check."))
        val actionBtn = GlassActionButton(this)
        parent.addView(actionBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        parent.addView(GlassButton(this).apply {
            text = "Start over"
            buttonSize = GlassButtonSize.SM
            onClick = { actionBtn.reset() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = glassDpPx(6f)
        })

        // 03 Travel — GlassCounter + GlassTabs
        parent.addView(sectionHeader("03", "Travel", "GlassTabs & Counter", "Click or drag: lens magnifies and bends labels it passes."))
        val counterCard = GlassCard(this).apply {
            liveBackdrop = false
        }
        val counterInner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val counter = GlassCounter(this).apply {
            textSizeSp = 44f
            decimalPlaces = 1
            suffix = "km"
            setValue(52.1, animate = false)
        }
        val subtitle = TextView(this).apply {
            text = "Distance this week"
            gravity = Gravity.CENTER_HORIZONTAL
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(p.textMuted)
            setPadding(0, dpPx(2f), 0, dpPx(10f))
        }
        val distances = doubleArrayOf(8.4, 52.1, 214.0, 2480.0)
        val labels = arrayOf("day", "week", "month", "year")
        val tabs = GlassTabs(this).apply {
            options = listOf("Day", "Week", "Month", "Year")
            selectedIndex = 1
            onSelectionChanged = { idx, _ ->
                counter.setValue(distances[idx])
                subtitle.text = "Distance this ${labels[idx]}"
            }
        }
        counterInner.addView(counter, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        counterInner.addView(subtitle, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        counterInner.addView(tabs, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        counterCard.addView(counterInner)
        parent.addView(counterCard, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = glassDpPx(4f)
        })

        // 04 Navigate — GlassTabBar
        parent.addView(sectionHeader("04", "Navigate", "GlassTabBar", "Press or drag the floating bar below — even past either edge!"))

        // 05 Flow — GlassBadge
        parent.addView(sectionHeader("05", "Flow", "GlassBadge", "Marquee text flows through compact tinted glass drops; rims bend each letter."))
        val badgeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        badgeRow.addView(GlassBadge(this).apply {
            text = "New"
            tintColor = Color.parseColor("#3291FF")
        }, rowGapParams(10f))
        badgeRow.addView(GlassBadge(this).apply {
            text = "AGSL"
            tintColor = Color.parseColor("#8B5CF6")
            speedDpPerSec = 32f
        }, rowGapParams(10f))
        badgeRow.addView(GlassBadge(this).apply {
            text = "Live"
            tintColor = Color.parseColor("#10B981")
            speedDpPerSec = 24f
        })
        parent.addView(badgeRow)
    }

    private fun buildControlsPage(parent: LinearLayout) {
        val p = GlassConfig.palette

        // 06 Drag — GlassSlideToConfirm
        parent.addView(sectionHeader("06", "Drag", "GlassSlideToConfirm", "Drag or flick the lens thumb to confirm; track collapses around it."))
        val slide = GlassSlideToConfirm(this).apply {
            label = "Slide to stop"
            confirmedLabel = "Stopped"
            accentColor = Color.parseColor("#3291FF")
            onConfirmed = {
                GlassToaster.of(this@MainActivity).show("Confirmed", "Slide action executed!", icon = GlassIconType.CHECK)
            }
        }
        parent.addView(slide, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        parent.addView(GlassButton(this).apply {
            text = "Reset slider"
            buttonSize = GlassButtonSize.XS
            onClick = { slide.reset() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = glassDpPx(6f)
        })

        // 07 Hold — GlassCard (scoped GlassBackdropLayout so GlassCard refracts the vivid gradient sibling!)
        parent.addView(sectionHeader("07", "Hold", "GlassCard", "Frosted & clear cards sitting over vivid color stripes."))
        val cardShowcase = GlassBackdropLayout(this).apply {
            captureScale = 0.5f
            val bg = View(this@MainActivity).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(Color.parseColor("#FF6B6B"), Color.parseColor("#7C3AED"), Color.parseColor("#06B6D4"))
                ).apply { cornerRadius = dpPx(28f).toFloat() }
            }
            addView(bg, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpPx(134f)))
            addView(GlassCard(this@MainActivity).apply {
                setClearGlass()
                shadowOpacity = 0.14f
                addView(LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(TextView(this@MainActivity).apply {
                        text = "Istanbul · 16°"
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                        typeface = Typeface.DEFAULT_BOLD
                        setTextColor(Color.WHITE)
                    })
                    addView(TextView(this@MainActivity).apply {
                        text = "Cloudy · Clear Glass Card (H:19° L:15°)"
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                        setTextColor(withAlpha(Color.WHITE, 0.92f))
                    })
                })
            }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER).apply {
                leftMargin = dpPx(14f); rightMargin = dpPx(14f)
            })
        }
        parent.addView(cardShowcase)

        // 08 Slide — GlassSlider
        parent.addView(sectionHeader("08", "Slide", "GlassSlider", "White pill opens into a wide refractive lens that stretches with speed."))
        val sliderHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val sliderLbl = TextView(this).apply {
            text = "Brightness"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.text)
        }
        val sliderCounter = GlassCounter(this).apply {
            textSizeSp = 22f
            decimalPlaces = 0
            setValue(40.0, animate = false)
        }
        sliderHeader.addView(sliderLbl, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        sliderHeader.addView(sliderCounter)
        val sliderCard = GlassCard(this)
        val sliderInner = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        sliderInner.addView(sliderHeader)
        sliderInner.addView(GlassSlider(this).apply {
            value = 0.4f
            onValueChanged = { v -> sliderCounter.setValue((v * 100).toDouble()) }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        sliderCard.addView(sliderInner)
        parent.addView(sliderCard)

        // 09 Flip — GlassSwitch
        parent.addView(sectionHeader("09", "Flip", "GlassSwitch", "Knob swells into clear glass while crossing, then settles white."))
        val switchCard = GlassCard(this)
        val switchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val swText = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        swText.addView(TextView(this).apply {
            text = "Notifications"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.text)
        })
        swText.addView(TextView(this).apply {
            text = "Banners and sounds"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            setTextColor(p.textMuted)
        })
        switchRow.addView(swText, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        switchRow.addView(GlassSwitch(this).apply { setCheckedImmediate(true) })
        switchCard.addView(switchRow)
        parent.addView(switchCard)

        // 10 Tick — GlassCheckbox
        parent.addView(sectionHeader("10", "Tick", "GlassCheckbox", "Always glass: mark draws beneath an overhanging clear cap that swells."))
        parent.addView(GlassCheckbox(this).apply { label = "Remember this device"; checked = true })
        parent.addView(GlassCheckbox(this).apply { label = "Circle variant"; circular = true; checked = false })

        // 12 Share — GlassButtonGroup
        parent.addView(sectionHeader("12", "Share", "GlassButtonGroup", "Several buttons sharing one continuous body of glass."))
        parent.addView(GlassButtonGroup(this).apply {
            actions = listOf(
                GlassGroupAction("Back"),
                GlassGroupAction("Archive"),
                GlassGroupAction("Report"),
                GlassGroupAction("Snooze")
            )
            onActionClicked = { _, act ->
                GlassToaster.of(this@MainActivity).show(act.label, "Triggered from shared glass group.", icon = GlassIconType.SPARKLE)
            }
        })
    }

    private fun buildPickersPage(parent: LinearLayout) {
        val p = GlassConfig.palette

        // 11 Stretch — GlassSelect
        parent.addView(sectionHeader("11", "Stretch", "GlassSelect", "List and button are one liquid connected by a stretching neck."))
        parent.addView(GlassSelect(this).apply {
            placeholder = "Choose a speed"
            options = listOf("Standard (3–5 days)", "Express (1–2 days)", "Overnight Air", "Store Pickup")
            onOptionSelected = { _, opt ->
                GlassToaster.of(this@MainActivity).show("Selected", opt, icon = GlassIconType.CHECK)
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 13/14/15 Popups row
        parent.addView(sectionHeader("13–15", "Open / Unfold / Grow", "Dropdown · Popover · Menu", "Liquid stretch, in-place morph, and full menu growth."))
        val popupRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        popupRow.addView(GlassDropdownMenu(this).apply {
            text = "Options"
            buttonSize = GlassButtonSize.SM
            shadowInsetDp = 4f
            items = listOf(
                GlassMenuItem("Duplicate", onSelect = { GlassToaster.of(this@MainActivity).show("Duplicated") }),
                GlassMenuItem("Share", onSelect = { GlassToaster.of(this@MainActivity).show("Shared") }),
                GlassMenuItem("Delete", destructive = true, onSelect = { GlassToaster.of(this@MainActivity).show("Deleted") })
            )
        }, rowGapParams(8f))
        popupRow.addView(GlassPopover(this).apply {
            text = "Remind"
            buttonSize = GlassButtonSize.SM
            shadowInsetDp = 4f
        }, rowGapParams(8f))
        popupRow.addView(GlassMenu(this).apply {
            text = "Menu"
            buttonSize = GlassButtonSize.SM
            shadowInsetDp = 4f
        })
        parent.addView(popupRow)

        // 16 Find — GlassSearch
        parent.addView(sectionHeader("16", "Find", "GlassSearch", "Layered droplets bud off when idle; snap back when typing."))
        parent.addView(GlassSearch(this).apply {
            onActionDropletClicked = { idx ->
                GlassToaster.of(this@MainActivity).show("Search Droplet #${idx + 1}", "Tapped budded glass control.", icon = GlassIconType.SPARKLE)
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 17 Type — GlassInput
        parent.addView(sectionHeader("17", "Type", "GlassInput", "Type text to watch the clear button droplet separate out."))
        parent.addView(GlassInput(this).apply {
            hint = "Email address"
            text = "hello@liquidglass.dev"
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 21 Spin — GlassDateReel
        parent.addView(sectionHeader("21", "Spin", "GlassDateReel", "Flick the 3D drums: cyclic months & days glide and settle into the band."))
        val reelCard = GlassCard(this)
        val reelInner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        val dateReadout = TextView(this).apply {
            text = "Dec 25, 2026"
            gravity = Gravity.CENTER_HORIZONTAL
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(p.accent)
            setPadding(0, 0, 0, dpPx(8f))
        }
        val monthNames = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
        val reel = GlassDateReel(this).apply {
            onDateChanged = { m, d, y ->
                dateReadout.text = "${monthNames.getOrElse(m - 1) { "Jan" }} $d, $y"
            }
        }
        reelInner.addView(dateReadout, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        reelInner.addView(reel, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        reelCard.addView(reelInner)
        parent.addView(reelCard)
    }

    private fun buildOverlaysPage(parent: LinearLayout) {
        // 18 Rise — GlassDialog
        parent.addView(sectionHeader("18", "Rise", "GlassDialog", "Frosted Apple-style alert pane rises over dimmed page with spring overshoot."))
        parent.addView(GlassButton(this).apply {
            text = "Spring launch"
            icon = GlassIconType.SPARKLE
            iconAtStart = true
            onClick = {
                val field = GlassInput(this@MainActivity).apply {
                    hint = "Board name"
                    text = "Spring launch"
                }
                GlassDialog.show(
                    activity = this@MainActivity,
                    title = "Rename Board",
                    description = "Everyone on the team will see the new name.",
                    confirmText = "Save",
                    cancelText = "Cancel",
                    customContent = field,
                    onConfirm = {
                        GlassToaster.of(this@MainActivity).show("Renamed", field.text, icon = GlassIconType.CHECK)
                    }
                )
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 19 Expand — GlassAccordion
        parent.addView(sectionHeader("19", "Expand", "GlassAccordion", "Compact glass pills morph in width & height into cards while siblings glide apart."))
        parent.addView(GlassAccordion(this))

        // 20 Arrive — GlassToaster
        parent.addView(sectionHeader("20", "Arrive", "GlassToaster", "Tap multiple times to pile up; tap pile to expand, swipe to dismiss."))
        val toastSamples = listOf(
            "Event created" to "Friday, June 12 at 10:00",
            "Message sent" to "To the whole design team",
            "Hollis joined" to "They can edit the launch plan",
            "Invoice sent" to "Inès Moreau · \$240.00"
        )
        parent.addView(GlassButton(this).apply {
            text = "Notify"
            icon = GlassIconType.BELL
            iconAtStart = true
            onClick = {
                val (t, d) = toastSamples[toastSeq++ % toastSamples.size]
                GlassToaster.of(this@MainActivity).show(
                    title = t,
                    description = d,
                    actionLabel = "Undo",
                    onAction = { GlassToaster.of(this@MainActivity).show("Undone", "$t reverted.", icon = GlassIconType.CHECK) }
                )
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        // 22 Turn — GlassSweep
        parent.addView(sectionHeader("22", "Turn", "GlassSweep", "Distortion wave of color crosses screen and flips theme behind it."))
        val sweepRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        sweepRow.addView(GlassButton(this).apply {
            text = "Wave ↓ Theme"
            material = GlassMaterial.TINTED
            tintColor = Color.parseColor("#5B3DFF")
            tintMix = 0.88f
            customTextColor = Color.WHITE
            onClick = {
                GlassSweep.sweepPage(this@MainActivity, GlassSweepDirection.TOP_TO_BOTTOM) {
                    GlassConfig.setTheme(!GlassConfig.isDark, GlassConfig.defaultSurface)
                    renderPage()
                }
            }
        }, rowGapParams(8f))
        sweepRow.addView(GlassButton(this).apply {
            text = "Wave → Style"
            onClick = {
                GlassSweep.sweepPage(
                    activity = this@MainActivity,
                    direction = GlassSweepDirection.LEFT_TO_RIGHT,
                    colors = intArrayOf(
                        Color.parseColor("#FF6B6B"),
                        Color.parseColor("#FFA94D"),
                        Color.parseColor("#F06595"),
                        Color.parseColor("#845EF7")
                    )
                ) {
                    backdropCanvas.style = if (backdropCanvas.style == DemoBackdropStyle.AURORA) {
                        DemoBackdropStyle.GRID
                    } else DemoBackdropStyle.AURORA
                    gridToggleBtn?.text = if (backdropCanvas.style == DemoBackdropStyle.GRID) "Grid" else "Aurora"
                    backdropLayout.markBackdropDirty()
                    GlassConfig.notifyThemeChanged()
                }
            }
        })
        parent.addView(sweepRow)
    }
}

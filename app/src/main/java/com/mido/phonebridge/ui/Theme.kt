package com.mido.phonebridge.ui

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.EditText
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.mido.phonebridge.BottomInset
import com.mido.phonebridge.R

/**
 * The app's single source of design truth.
 *
 * Before this file, every screen carried its own button helper (`coloredButton`,
 * `colored`, `smallButton`, `chip`, `small`) and its own raw hex literals — the same
 * colour copy-pasted up to nine times, `pill()` sizing its corners in PIXELS rather
 * than dp, and no press feedback anywhere because a `GradientDrawable` background
 * discards the ripple and the state list. That is what "looks like a hacky tool"
 * means in code: not one ugly value, but no single place that owns the values.
 *
 * Rules this file exists to enforce:
 *  - **Semantic, not decorative.** A colour says what a thing MEANS (`success`,
 *    `danger`, `accent`), never what it looks like. A screen that wants green asks
 *    for `success`, so restyling is one edit here, not a grep across seven files.
 *  - **dp, always.** Radii, padding and stroke widths are density-independent. The
 *    old `cornerRadius = radiusDp * 3` only looked right at ~3x density.
 *  - **Touch targets are ≥48dp.** A control you can miss is a control that denies a
 *    request by accident.
 *  - **Every button ripples.** Built on `MaterialButton` with a `backgroundTintList`,
 *    so the state list and the ripple survive — the thing a custom background kills.
 */
object Theme {

    // --- palette (warm paper + ink: one stamp accent, three semantic states) ---
    //
    // STMP rebrand (2026-10-26). The old palette was a cold, near-black dark UI with a
    // single blue accent. The new identity is "ink on paper": a warm cream paper base,
    // near-black brown ink for text, and one deep stamp-red accent that is the ONLY
    // saturated hit of colour on the screen. Success/warning/danger keep their meaning
    // but are re-tinted as ink analogues (green ink, amber ink, red ink) so the risk
    // semantics the approval flow depends on survive unchanged.

    /**
     * The palette every role below reads from.
     *
     * The values live in `ui/tokens/Palette.kt`, so a screen can be written against roles
     * (`signal`, `etched`) instead of literals. These names stay as getters because a dozen
     * screens already use them; the point of the layer is that changing the palette is one file,
     * not that every call site had to be rewritten in the same change.
     *
     * It resolves from the application context, so services and overlay windows — which have no
     * Activity to read a configuration from — get the same palette the screens do.
     */
    @Volatile private var app: android.app.Application? = null

    /** Called once by [com.mido.phonebridge.StmpApp]. */
    fun install(application: android.app.Application) {
        app = application
    }

    private fun paper(): com.mido.phonebridge.ui.tokens.Palette =
        com.mido.phonebridge.ui.tokens.Palettes.of(
            checkNotNull(app) {
                "Theme.install was not called; StmpApp must be the application class"
            }
        )

    /** Paper background: warm cream, not white, not grey. */
    val BG: Int get() = paper().body

    /** Raised paper: slightly darker kraft, like a card sitting on the desk. */
    val SURFACE: Int get() = paper().panel

    /** Secondary paper: chips, secondary buttons, inset blocks. */
    val SURFACE_VARIANT: Int get() = paper().sunken

    /** Ink line: hairline borders, drawn separators. */
    val BORDER: Int get() = paper().hairline

    /** Primary ink: near-black brown, never pure black. */
    /**
     * Body text on a light surface.
     *
     * **Every `EditText` must set this explicitly.** The platform's default input colour comes
     * from the launch theme and reads white-ish — invisible on this app's cream background — so
     * a field left to default hides what the human typed: a sudo password, a secret value, a
     * host. Set `setTextColor(ON_SURFACE)` and `setHintTextColor(ON_SURFACE_VARIANT)` on every
     * input, or the value is there and unreadable.
     */
    val ON_SURFACE: Int get() = paper().ink

    /** Faded ink: secondary text, captions. */
    val ON_SURFACE_VARIANT: Int get() = paper().etched

    /** The one stamp accent: deep rubber-stamp red. */
    val ACCENT: Int get() = paper().signal

    // Ink re-tints for the existing semantic states. Deliberately muted so they read as
    // ink, not as neon over paper.
    val SUCCESS: Int get() = paper().okText
    val SUCCESS_SURFACE: Int get() = paper().okSurface
    val WARNING: Int get() = paper().cautionText
    val WARNING_SURFACE: Int get() = paper().cautionSurface
    val DANGER: Int get() = paper().signalText
    val DANGER_SURFACE: Int get() = paper().signalSurface

    /**
     * How a RISK bucket looks, in one place.
     *
     * Three surfaces now say the same thing: the NOTIFY card's strip, the modal's risk line,
     * and — since Mido asked for it (2026-10-19: *"make the approve button color match the
     * risk label color"*) — the APPROVE button itself. A second copy of this mapping is how
     * the card and the modal end up disagreeing about what HIGH looks like, which is worse
     * than either being wrong on its own.
     *
     * Deliberately the app's existing semantic colours rather than a new palette: SUCCESS /
     * WARNING / DANGER already mean "fine / careful / stop" everywhere else on these screens,
     * and a risk badge that introduced a fourth green would just be decoration.
     */
    fun riskColor(risk: com.mido.phonebridge.ai.Risk): Int = when (risk) {
        com.mido.phonebridge.ai.Risk.LOW -> SUCCESS
        com.mido.phonebridge.ai.Risk.MEDIUM -> WARNING
        com.mido.phonebridge.ai.Risk.HIGH -> DANGER
    }

    /**
     * The risk as a BACKGROUND WASH, for surfaces that should carry it as a tint rather
     * than a mark (Mido, 2026-11-03: *"the level result shouldn't be a left border it should
     * affect the bg color with a light tint effect"*).
     *
     * The `_SURFACE` colours already exist for exactly this purpose — they are the muted
     * ink re-tints, chosen so a filled area still reads as paper with ink on it rather than
     * as a coloured panel. Reusing them keeps the tint consistent with the rest of the app
     * instead of introducing a second, paler palette that only this screen knows about.
     *
     * `null` (no assessment yet) returns [BG], the untouched sheet — an absent risk is not
     * "safe", so it must not wear the green.
     */
    fun riskSurface(risk: com.mido.phonebridge.ai.Risk?): Int = when (risk) {
        com.mido.phonebridge.ai.Risk.LOW -> SUCCESS_SURFACE
        com.mido.phonebridge.ai.Risk.MEDIUM -> WARNING_SURFACE
        com.mido.phonebridge.ai.Risk.HIGH -> DANGER_SURFACE
        null -> BG
    }

    /** Text/icons on a filled coloured control. On paper the only filled controls are the
     *  stamp red and the ink-tinted semantic buttons, so this stays cream-white for legibility. */
    val ON_COLOR: Int get() = paper().onInk

    // --- metrics ---

    const val RADIUS_CARD = 12
    const val RADIUS_CONTROL = 10
    const val RADIUS_CHIP = 8

    /**
     * The padding inside a card: 14dp at the sides, 12dp top and bottom.
     *
     * **One constant, because there were five.** Card insets were `14/12`, `16/14`, `12/10`,
     * `12/12` and `14/12` across fifteen call sites, chosen per file, so two cards side by side on
     * one screen disagreed about where their text started. Nothing exposed the number, so every
     * new card invented one.
     *
     * 14 horizontal is the width of the app's own gutter, so a card's text lines up with the
     * section headings above it; 12 vertical is tight enough that a short card still reads as a
     * card rather than a panel.
     */
    const val CARD_PAD_H = 14

    /** Top and bottom card padding, in dp. See [CARD_PAD_H]. */
    const val CARD_PAD_V = 12

    /**
     * The screen gutter: how far content keeps from the display edge, in dp.
     *
     * **Nothing touches the edge.** There was no constant for this, so screens picked their own —
     * 16, 20, 24, and some content had none at all — which is why a card sat hard against the side
     * on one screen and 20dp in on the next. One gutter, applied by [padScreen].
     *
     * 16dp is the smallest inset that still reads as deliberate at phone density, and it lines up
     * with the widest card inset so a card's own padding is not visibly larger than the gap beside
     * it.
     */
    const val SCREEN_GUTTER_DP = 16

    /**
     * Apply the standard screen gutter to a root container.
     *
     * Horizontal only: vertical spacing belongs to the content, and a root that pads its top would
     * push the first card away from the header that introduces it.
     */
    fun padScreen(ctx: Context, v: View) {
        val g = dp(ctx, SCREEN_GUTTER_DP)
        v.setPadding(g, v.paddingTop, g, v.paddingBottom)
    }

    /**
     * How far a drawn line wanders from true, in dp.
     *
     * 1.5dp reads as ink dragged by hand. Below ~1dp it is invisible at phone density; above ~3dp
     * a 40dp button starts looking like a doodle instead of a control.
     */
    const val SQUIGGLE_DP = 0.85f

    /**
     * Stroke weight of a squiggled outline, in dp.
     *
     * The wobble's amplitude and its line weight are different decisions: [SQUIGGLE_DP] is how far
     * the line wanders, this is how thick it is. Callers that want a heavier selected state scale
     * this, they do not change the waveform.
     */
    const val SQUIGGLE_STROKE_DP = 1.2f

    /**
     * The bottom bar's elevation, in dp.
     *
     * Real elevation rather than a painted gradient: the platform draws a blurred, genuinely
     * transparent shadow beneath the view. A gradient inside the view's own bounds can only ever
     * look like a grey rectangle sitting above the paper, which is exactly what it looked like.
     */
    const val BAR_ELEVATION_DP = 8f


    /**
     * The edge weight on every torn surface, in dp.
     *
     * Derived from what a 6dp tear used to imply (`6 / 4`), now stated once so a caller that
     * chooses a smaller tear — the toggle, at 2dp — keeps the SAME visible line weight instead of
     * getting a fainter one by arithmetic accident.
     */
    const val CARD_STROKE_DP = 1.5f

    /**
     * Elevation for a full-screen overlay inside the modal window.
     *
     * **This is load-bearing, not decoration.** `ViewGroup.dispatchDraw` draws children in
     * ascending Z order as soon as ANY child has non-zero elevation — and `PaperEntranceView`
     * carries 4dp for its sheet shadow. An overlay added at the default Z=0 was therefore painted
     * FIRST and then covered by that sheet: correct frames, zero visible pixels, and the modal
     * looked frozen because the top child took every tap. Reported 2026-11-11 as *"I saw nothing,
     * and the modal stuck after success"*.
     *
     * 32dp clears the sheet's resting 4dp and its 28dp entrance peak with room to spare.
     */
    const val OVERLAY_ELEVATION_DP = 32

    /** Minimum touch target. Below this a tap is a coin flip. */
    const val MIN_TARGET_DP = 48

    /**
     * The type scale, as sp values.
     *
     * **Why these exist rather than literals.** Sizes had drifted across nine files to 9, 10, 11,
     * 12, 13, 14, 15, 16, 17 and 20sp with no rule, so the same kind of caption was 9sp on one
     * screen and 13sp on another — and the smallest ones were genuinely hard to read. Mido,
     * 2026-11-04: *"review all font sizes, in general I feel some can be hard to read so increase
     * the smallest font size then apply common typography rules"*.
     *
     * The rule, in one place:
     *
     *  - **13sp** — captions, never smaller functional text.
     *  - **14sp** — supporting detail and secondary rows.
     *  - **16sp** — body copy and ordinary controls.
     *  - **17–18sp** — row titles and emphasized controls.
     *  - **22sp** — section/page headings in the handwritten display face.
     *
     * Two steps between adjacent roles, which is the smallest gap that still reads as deliberate
     * hierarchy rather than an accident.
     */
    const val TEXT_FLOOR_SP = 13f
    const val TEXT_CAPTION_SP = 13f
    const val TEXT_DETAIL_SP = 14f
    const val TEXT_BODY_SP = 16f
    const val TEXT_LABEL_SP = 17f
    const val TEXT_ROW_TITLE_SP = 18f
    const val TEXT_TITLE_SP = 22f

    /** Ripple colour for controls on paper. A translucent ink tint, not the old white ripple. */
    private val RIPPLE: Int get() = paper().ripple

    fun dp(ctx: Context, v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), ctx.resources.displayMetrics
    ).toInt()

    /**
     * The STMP handwritten face, loaded once. Cached because `ResourcesCompat.getFont`
     * re-inflates and multi-font documents would otherwise be re-read on every TextView;
     * a cache keeps the cost to a single font load per process.
     *
     * Never null in practice (the font ships with the APK), but a missing resource must
     * fail loudly rather than silently fall back to a system face that would quietly undo
     * the whole handwritten look. See [handFont].
     */
    @Volatile private var handleeCache: Typeface? = null
    @Volatile private var bodyRegularCache: Typeface? = null
    @Volatile private var bodyBoldCache: Typeface? = null
    @Volatile private var monoRegularCache: Typeface? = null
    @Volatile private var monoBoldCache: Typeface? = null

    private fun bundledFont(ctx: Context, resource: Int, name: String): Typeface =
        ResourcesCompat.getFont(ctx, resource)
            ?: error("STMP font missing: $name not found in APK")

    /** Handlee is reserved for expressive headings and the rubber-stamp identity. */
    fun handFont(ctx: Context): Typeface = handleeCache ?: synchronized(this) {
        handleeCache ?: bundledFont(ctx, R.font.handlee, "R.font.handlee").also { handleeCache = it }
    }

    /** Named separately so future stamp styling cannot accidentally leak into body text. */
    fun stampFont(ctx: Context): Typeface = handFont(ctx)

    /** Atkinson Hyperlegible Next: body copy, status text and controls, never the stamp. */
    fun bodyFont(ctx: Context, bold: Boolean = false): Typeface {
        val cached = if (bold) bodyBoldCache else bodyRegularCache
        return cached ?: synchronized(this) {
            val current = if (bold) bodyBoldCache else bodyRegularCache
            current ?: bundledFont(
                ctx,
                if (bold) R.font.atkinson_bold else R.font.atkinson_regular,
                if (bold) "R.font.atkinson_bold" else "R.font.atkinson_regular",
            ).also {
                if (bold) bodyBoldCache = it else bodyRegularCache = it
            }
        }
    }

    /** JetBrains Mono NL: exact commands, JSON, paths and identifiers, without ligatures. */
    fun monoFont(ctx: Context, bold: Boolean = false): Typeface {
        val cached = if (bold) monoBoldCache else monoRegularCache
        return cached ?: synchronized(this) {
            val current = if (bold) monoBoldCache else monoRegularCache
            current ?: bundledFont(
                ctx,
                if (bold) R.font.jetbrains_mono_nl_bold else R.font.jetbrains_mono_nl_regular,
                if (bold) "R.font.jetbrains_mono_nl_bold" else "R.font.jetbrains_mono_nl_regular",
            ).also {
                if (bold) monoBoldCache = it else monoRegularCache = it
            }
        }
    }

    private fun radiusPx(ctx: Context, radiusDp: Int): Float = dp(ctx, radiusDp).toFloat()

    /**
     * Keep a screen clear of the system bars.
     *
     * **Every screen needs this, not just the modal.** The app is edge-to-edge (targetSdk 35),
     * so by default content draws UNDER the status bar and the navigation bar. Only
     * `ApprovalActivity` had handling; the other six screens did not, which is why content sat
     * under the clock and the buttons sat under the gesture bar (Mido, 2026-10-19:
     * *"no need for app ui to render under the notification bar"*).
     *
     * Applied as WINDOW INSETS, never a fixed dp: the bar height varies per device, per OEM and
     * per orientation, so a hardcoded number is wrong exactly where it matters.
     *
     * Pads TOP and BOTTOM only. Horizontal insets are handled by each screen's own padding, and
     * adding them here would double-pad. Bottom is included because a pinned control under the
     * gesture bar is unreachable.
     *
     * Returns [root] so a call site can write `setContentView(Theme.inset(root))`.
     */
    fun <T : View> inset(root: T): T {
        // Capture the existing padding and ADD to it rather than replacing: several screens
        // already pad their root for content breathing room, and clobbering that would make
        // every one of them flush to the edges.
        val baseTop = root.paddingTop
        val baseBottom = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(v.paddingLeft, baseTop + bars.top, v.paddingRight, baseBottom + bars.bottom)
            insets
        }
        return root
    }

    // --- bottom navigation ---

    /** The three top-level screens. Order is the order they appear in the bar. */
    enum class Tab(val label: String) {
        HOME("Home"),
        ACTIVITY("Activity"),
        PREFERENCES("Preferences"),
    }

    /**
     * The bottom bar.
     *
     * **Hand-built, not `BottomNavigationView`.** That component wants a menu resource and vector
     * icons, and this app has neither — every control in it is constructed in code and the visual
     * language is paper and ink, not Material. Fighting the component to fit would cost more than
     * these forty lines and would still look borrowed.
     *
     * **A `LinearLayout` of three equal weights**, so the bar cannot be a thing a screen forgets
     * to size: each label takes a third regardless of text length, and the tap target is the full
     * third.
     *
     * The selected tab is passed in, not stored. Each screen knows which tab it IS, which is a
     * fact that cannot go stale the way a shared "current tab" could.
     */
    /**
     * The bottom bar.
     *
     * **Built ONCE and repainted in place.** Mido, 2026-11-04: *"add animation or fade, switching
     * is too sharp"* — and the first attempt at that could not work, because the host called
     * `removeAllViews()` and built a brand-new bar on every tab change. An animation needs a
     * previous state to move FROM; a rebuilt bar has none, and the fade ran `1f -> 1f`.
     *
     * So this returns a [BottomBar] that owns its three tabs and exposes [BottomBar.select]. The
     * shell builds it once per Activity and calls `select` on a tab change.
     */
    fun bottomNav(ctx: Context, current: Tab, onSelect: (Tab) -> Unit): BottomBar {
        val bar = BottomBar(ctx, onSelect)
        for (tab in Tab.entries) {
            // `addTabView`, not `addView`: the bar has to know the parts to repaint them, and a
            // plain addView would leave its registry empty so select() would silently do nothing.
            bar.addTabView(
                tabView(ctx, tab, tab == current, onSelect),
                // EQUAL WEIGHTS across the full width. Without this the bar measures as
                // wrap-content, so the three tabs huddle at the left edge.
                LinearLayout.LayoutParams(0, dp(ctx, 52), 1f),
            )
        }

        // The bottom inset is applied to the BAR, not to its host: padding the host leaves the
        // paper stopping above the gesture bar, which reads as the bar floating with a margin.
        BottomInset.apply(bar)

        // Real elevation, with a RECTANGULAR outline. `elevation` is the only way to get a
        // genuinely transparent blurred shadow, and it needs an outline; a torn edge is CONCAVE
        // and `Outline.setConvexPath` throws on those, so the shadow follows a rectangle. A 2dp
        // tear under an 8dp blur still reads as torn.
        bar.elevation = dpF(ctx, BAR_ELEVATION_DP)
        bar.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: android.view.View, outline: android.graphics.Outline) {
                outline.setRect(0, 0, view.width, view.height)
            }
        }
        return bar
    }

    /**
     * The bar itself: three tabs whose selection can change without being rebuilt.
     *
     * Keeping the tab views alive is what makes the fade possible — the outgoing tab still exists
     * when the incoming one is selected, so the marker can visibly retreat rather than blink out.
     */
    class BottomBar(
        ctx: Context,
        private val onSelect: (Tab) -> Unit,
    ) : LinearLayout(ctx) {

        /** One entry per [Tab], in the order they were added. */
        private val tabs = mutableListOf<TabView>()

        init {
            orientation = LinearLayout.HORIZONTAL
            background = tornBar(ctx, BG)
            // No band above the paper: the shadow is real elevation, drawn OUTSIDE these bounds.
            setPadding(0, dp(ctx, 8), 0, dp(ctx, 6))
        }

        /** Register a tab's parts so [select] can repaint them later. */
        internal fun addTabView(parts: TabView, params: LayoutParams) {
            tabs += parts
            addView(parts.column, params)
        }

        /**
         * Move the selection to [tab].
         *
         * `animate` is false on the first paint — a bar that fades in as the app opens is
         * animating something nobody did.
         */
        fun select(tab: Tab, animate: Boolean = true) {
            for (parts in tabs) {
                parts.setSelected(parts.tab == tab, animate)
            }
        }

        fun setPendingCount(count: Int) {
            tabs.firstOrNull { it.tab == Tab.ACTIVITY }?.setPendingCount(count)
        }
    }

    /**
     * One tab's parts, kept alive so its selection can change without rebuilding it.
     *
     * A plain data holder rather than a custom ViewGroup: the column is the view Android lays out,
     * and wrapping it in another layer would add a level of nesting for no benefit.
     */
    internal class TabView(
        val tab: Tab,
        val column: LinearLayout,
        private val label: TextView,
        private val icon: TabIcon,
        private val badge: TextView,
        private val rule: View,
        private val accent: Int,
        private val variant: Int,
        private val bold: android.graphics.Typeface,
        private val normal: android.graphics.Typeface,
    ) {
        /**
         * Repaint for the selected state.
         *
         * **The rule's alpha is the animation.** Its colour is always [accent]; only opacity
         * moves, so nothing has to be re-created mid-transition. The OUTGOING tab fades its rule
         * away while the INCOMING one fades in, which is what makes the marker look like it
         * travelled instead of teleporting.
         */
        fun setPendingCount(count: Int) {
            badge.text = if (count > 0) count.toString() else ""
            badge.visibility = if (count > 0) View.VISIBLE else View.GONE
        }

        fun setSelected(selected: Boolean, animate: Boolean) {
            icon.isActive = selected
            column.contentDescription =
                if (selected) "${tab.label}, selected" else tab.label
            label.setTextColor(if (selected) accent else variant)
            // Synthesised bold: Handlee ships one weight, so Android thickens the glyphs itself.
            // It reads as weight rather than as a different face, which is what is wanted here.
            label.setTypeface(if (selected) bold else normal)

            val target = if (selected) 1f else 0f
            val labelTarget = if (selected) 1f else 0.72f
            if (animate) {
                rule.animate().alpha(target).setDuration(180L).start()
                label.animate().alpha(labelTarget).setDuration(180L).start()
            } else {
                rule.animate().cancel()
                label.animate().cancel()
                rule.alpha = target
                label.alpha = labelTarget
            }
            // Only the unselected tab is tappable, so tapping the current one does nothing.
            column.setOnClickListener(
                if (selected) null else android.view.View.OnClickListener { onSelectClicked() }
            )
        }

        /** Set by [tabView]; kept here so [setSelected] can rewire the listener each time. */
        internal var onSelectClicked: () -> Unit = {}
    }

    /**
     * One tab: a column holding the label and its underline, plus the parts [BottomBar] needs to
     * repaint it in place.
     *
     * The rule is a SIBLING of the label, never its background — a background cannot be narrower
     * than its view, and the label's view is a third of the screen wide, which is what made the
     * underline span a third of the bar with the word sitting under it.
     */
    private fun tabView(
        ctx: Context,
        tab: Tab,
        initiallySelected: Boolean,
        onSelect: (Tab) -> Unit,
    ): TabView {
        val column = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
        }

        val label = TextView(ctx).apply {
            // ALL CAPS by request (Mido, 2026-11-04). The hand font is informal; caps give the
            // three words the weight of labels rather than of prose, which is what a tab bar is.
            text = tab.label.uppercase(java.util.Locale.US)
            textSize = Theme.TEXT_LABEL_SP
            gravity = Gravity.CENTER
            // One line, always. "Settings" wrapped to "Setting / s" as a third of a narrow bar.
            isSingleLine = true
            maxLines = 1
            ellipsize = null
            setAutoSizeTextTypeUniformWithConfiguration(
                12, 16, 1, android.util.TypedValue.COMPLEX_UNIT_SP
            )
        }
        val icon = TabIcon(ctx, tab).apply { isActive = initiallySelected }
        column.addView(icon, LinearLayout.LayoutParams(dp(ctx, 22), dp(ctx, 22)))
        val badge = TextView(ctx).apply {
            textSize = TEXT_CAPTION_SP
            setTextColor(ON_COLOR)
            gravity = Gravity.CENTER
            typeface = bodyFont(ctx, bold = true)
            background = surface(ctx, DANGER, 8)
            visibility = View.GONE
            setPadding(dp(ctx, 5), 0, dp(ctx, 5), 0)
        }
        column.addView(badge)
        column.addView(label)

        val rule = View(ctx)
        val ruleHeight = dp(ctx, 6)
        // Measured with the same face and at the SMALLEST size the label may take, so the rule
        // cannot come out wider than the word it underlines.
        val measure = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            // Functional navigation uses the readable UI face, not tiny handwriting.
            typeface = bodyFont(ctx)
            textSize = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP, TEXT_FLOOR_SP, ctx.resources.displayMetrics
            )
        }
        val ruleWidth = measure.measureText(tab.label.uppercase(java.util.Locale.US)).toInt() +
            dp(ctx, 12)
        column.addView(
            rule,
            LinearLayout.LayoutParams(ruleWidth.coerceAtLeast(dp(ctx, 16)), ruleHeight)
                .apply { topMargin = dp(ctx, 2) },
        )
        rule.background = SquiggleRule(
            color = ACCENT,
            strokePx = dpF(ctx, 2.6f),
            amplitudePx = dpF(ctx, SQUIGGLE_DP),
            spanFraction = 1.0f,
            atBottom = true,
        )

        val parts = TabView(
            tab = tab,
            column = column,
            label = label,
            icon = icon,
            badge = badge,
            rule = rule,
            accent = ACCENT,
            variant = ON_SURFACE_VARIANT,
            // Real bundled weights, so selection never depends on Handlee synthesis.
            bold = bodyFont(ctx, bold = true),
            normal = bodyFont(ctx),
        )
        parts.onSelectClicked = { onSelect(tab) }
        // First paint: no animation, because nothing moved.
        parts.setSelected(initiallySelected, animate = false)
        return parts
    }

    // --- surfaces ---

    /**
     * THE ONE WAY TO PAINT A BACKGROUND. Use this for every screen root, card, block and
     * panel — `Theme.sheet(Theme.BG)` for a full sheet, `Theme.sheet(Theme.SURFACE, r)` for a
     * rounded card.
     *
     * **Do not call `setBackgroundColor` on a view.** That is a flat fill with no grain, and a
     * flat fill next to a textured one is exactly how the homepage ended up looking unchanged
     * while the code claimed paper. `GrainCoverageTest` scans the source and fails the build on
     * any raw background assignment outside this file, so this is enforced, not remembered.
     */
    fun sheet(color: Int, radiusPx: Float = 0f, squigglePx: Float = 0f): android.graphics.drawable.Drawable {
        val base = GradientDrawable().apply {
            setColor(color)
            if (radiusPx > 0f) cornerRadius = radiusPx
        }
        val layers = mutableListOf<android.graphics.drawable.Drawable>(base, GrainOverlay(radiusPx))
        // A drawn edge only makes sense on a bounded surface. A full-bleed sheet has no outline to
        // draw, so it stays fill + grain.
        if (radiusPx > 0f && squigglePx > 0f) {
            layers += SquiggleBorder(
                color = BORDER,
                strokePx = squigglePx * (SQUIGGLE_STROKE_DP / SQUIGGLE_DP),
                radiusPx = radiusPx,
                amplitudePx = squigglePx,
            )
        }
        return LayerDrawable(layers.toTypedArray())
    }

    /**
     * Convenience: a bounded surface with the one card edge.
     *
     * Was the third way of drawing a wobbly edge. It now delegates to the torn edge like every
     * other bounded surface; a radius of 0 is still a full-bleed sheet with NO edge, because a
     * full-bleed panel has no outline to tear.
     */
    fun sheetDp(ctx: Context, color: Int, radiusDp: Int = 0): android.graphics.drawable.Drawable =
        if (radiusDp > 0) outlined(ctx, color, radiusDp) else sheet(color)

    /** dp as a Float — the drawn-edge constructors work in pixels. */
    fun dpF(ctx: Context, v: Float): Float = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v, ctx.resources.displayMetrics
    )

    /**
     * A filled surface (card / block / badge), with paper grain and the hand-drawn edge.
     *
     * Same material as [card]; kept as its own name because a block is often not a card and call
     * sites read better for it. It produces the identical border, so a block and a card on one
     * screen cannot disagree.
     */
    fun surface(ctx: Context, color: Int, radiusDp: Int = RADIUS_CARD): android.graphics.drawable.Drawable =
        outlined(ctx, color, radiusDp)

    /**
     * **The card.** Fill, [RADIUS_CARD] corners and the drawn squiggle edge in one place.
     *
     * The fill defaults to [SURFACE] — the slightly darker panel that reads as a sheet lying on the
     * page. It is a parameter only so a risk card can pass [DANGER_SURFACE] or [WARNING_SURFACE]: a
     * tint is a state, not a different species of card.
     *
     * Use this rather than reaching for [outlined] / [surface] / [rippled] directly. Those still
     * exist because a control and an input well really are different surfaces, but a card is one
     * thing.
     */
    fun card(ctx: Context, fill: Int = SURFACE): android.graphics.drawable.Drawable =
        outlined(ctx, fill, RADIUS_CARD)

    /** The same card, but tappable. */
    fun cardRippled(ctx: Context, fill: Int = SURFACE): RippleDrawable =
        RippleDrawable(
            ColorStateList.valueOf(RIPPLE),
            card(ctx, fill),
            null
        )

    /**
     * Apply the standard card padding.
     *
     * Separate from [card] because a `Drawable` cannot carry insets that a view will honor, and
     * wrapping every card in an `InsetDrawable` would move the drawn border inwards instead of the
     * text. So the drawable fixes the look and this fixes the spacing, and every card calls both.
     */
    fun padCard(ctx: Context, v: View) {
        val h = dp(ctx, CARD_PAD_H)
        val vert = dp(ctx, CARD_PAD_V)
        v.setPadding(h, vert, h, vert)
    }

    /**
     * A filled surface with the drawn squiggle edge — the app's standard bounded surface.
     *
     * No `setStroke` on the base: the [SquiggleBorder] IS the border. Two strokes would disagree
     * about where the edge is, and the straight one would show through the wobble at every peak.
     */
    fun outlined(
        ctx: Context,
        color: Int = SURFACE,
        radiusDp: Int = RADIUS_CARD,
        strokeDp: Int = 1
    ): android.graphics.drawable.Drawable {
        val r = radiusPx(ctx, radiusDp)
        val base = GradientDrawable().apply {
            setColor(color)
            cornerRadius = r
        }
        return LayerDrawable(
            arrayOf(
                base,
                GrainOverlay(r),
                SquiggleBorder(
                    // The ONE line colour. There used to be a `strokeColor` parameter, and four
                    // call sites passed ACCENT or SUCCESS, so the app drew two shades of border
                    // side by side. A selected or granted state is already carried by the FILL.
                    color = BORDER,
                    // A selected row asks for 2dp. The amplitude stays fixed and the STROKE
                    // scales, so a heavier state is the same edge drawn heavier rather than a
                    // second style.
                    strokePx = dpF(ctx, strokeDp.toFloat() * SQUIGGLE_STROKE_DP / SQUIGGLE_DP),
                    radiusPx = r,
                    amplitudePx = dpF(ctx, SQUIGGLE_DP),
                )
            )
        )
    }

    /** A filled surface that ripples when tapped (for tappable rows). */
    fun rippled(ctx: Context, color: Int, radiusDp: Int = RADIUS_CARD): RippleDrawable =
        RippleDrawable(
            ColorStateList.valueOf(RIPPLE),
            outlined(ctx, color, radiusDp),
            null
        )


    /**
     * The bottom bar's surface: paper with a torn TOP edge.
     *
     * **No shadow is painted here, and no outline is stroked.**
     *
     * It used to reserve a band at the top of its own bounds and paint a gradient into it, because
     * a view is clipped to its bounds and a shadow above the top edge would not appear. On a light
     * page that band read as a grey rectangle sitting above the paper — a hard-edged strip, not a
     * shadow — and stroking the path drew a thin grey line around all four sides.
     *
     * The fix is to stop imitating a shadow: the bar's View carries real `elevation`, which the
     * platform renders as a genuine blurred, transparent shadow outside the view's own drawing.
     * That needs an outline, which [TornTopBar] now supplies from the torn path, so the shadow
     * follows the ragged edge instead of a rectangle.
     */
    fun tornBar(
        ctx: Context,
        fill: Int = BG,
        tearDp: Int = 5,
    ): android.graphics.drawable.Drawable = TornTopBar(
        fill = fill,
        tearPx = dp(ctx, tearDp).toFloat(),
    )

    /**
     * Paper with a torn top edge, and an outline that lets the platform draw the shadow.
     *
     * See [tornBar] for why nothing is stroked or banded here.
     */
    class TornTopBar(
        private val fill: Int,
        private val tearPx: Float,
    ) : android.graphics.drawable.Drawable() {

        private val path = android.graphics.Path()
        private val fillPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        private val builtFor = android.graphics.Rect()
        private var built = false

        /**
         * The same pattern [TornEdge] uses, referenced rather than copied.
         *
         * It cannot call `TornEdge.path` directly because that tears the BOTTOM edge and this bar
         * is pinned to the window's bottom — its ragged edge has to face upward. The shape is the
         * same; only the side it is applied to differs.
         */
        private val tearPattern = TornEdge.PATTERN

        override fun draw(canvas: android.graphics.Canvas) {
            val b = bounds
            if (b.isEmpty) return
            if (!built || builtFor != b) {
                build(b)
                builtFor.set(b)
                built = true
            }

            fillPaint.style = android.graphics.Paint.Style.FILL
            fillPaint.color = fill
            canvas.drawPath(path, fillPaint)

            // Grain inside the paper only, clipped to the torn shape so the texture follows the
            // ragged edge instead of stopping at a rectangle.
            canvas.save()
            canvas.clipPath(path)
            canvas.drawPaint(PaperGrain.paint())
            canvas.restore()
        }

        private fun build(b: android.graphics.Rect) {
            path.reset()
            val left = b.left.toFloat()
            val right = b.right.toFloat()
            // The tear rides the very top of the view. No band is reserved above it: the shadow
            // comes from elevation now, so the paper starts where the bar starts.
            val top = b.top.toFloat()
            val bottom = b.bottom.toFloat()
            if (top >= bottom) return

            // Torn top edge, left -> right, each step dipped DOWN from the baseline.
            val segments = tearPattern.size
            val span = right - left
            path.moveTo(left, top + tearPattern[0] * tearPx)
            for (i in 1 until segments) {
                val x = left + span * (i.toFloat() / segments)
                path.lineTo(x, top + tearPattern[i] * tearPx)
            }
            path.lineTo(right, top)

            // Square sides and bottom: the bar is pinned to the window's bottom edge.
            path.lineTo(right, bottom)
            path.lineTo(left, bottom)
            path.close()
        }

        override fun setAlpha(alpha: Int) { fillPaint.alpha = alpha }

        override fun setColorFilter(cf: android.graphics.ColorFilter?) {
            fillPaint.colorFilter = cf
        }

        @Deprecated("Deprecated in the framework; required by the Drawable contract")
        override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
    }

    // --- text ---

    /** A small all-caps section header in the handwritten face, with a drawn rule under it.
     *  The rule is a painted [SquiggleRule], not a background fill: a background has no concept
     *  of "just the bottom edge", and the first attempt at that turned every header into a solid
     *  salmon bar. */
    /**
     * A section header with its action: the title, a rule, and a quiet `+`.
     *
     * **Why the `+` is here rather than a full-width button under the list.** A green block button
     * per section turned a page into a stack of lists, and on the credential screens "ADD" then read
     * as opening yet another list instead of inserting a row (Mido, 2026-11-29: *"I expected add to
     * just add not show yet another list"*). The `+` belongs to the LIST it fills, so it sits in the
     * list's own header, and the verb lives in the sheet it opens ("Add SSH connection").
     *
     * It is a text chip rather than a MaterialButton on purpose: at 16sp in the accent colour it
     * reads as part of the heading, which is what it is. A button here would re-introduce the block
     * that made the page look like a stack of lists.
     */
    fun sectionHeaderWithAction(
        ctx: Context,
        text: String,
        action: String,
        secondaryLabel: String? = null,
        primary: () -> Unit = {},
        secondary: (() -> Unit)? = null,
    ): LinearLayout {
        val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val title = sectionHeader(ctx, text)
        // The header carries its own top padding and bottom margin; inside a row only the flexible
        // width matters, so it pushes the action to the trailing edge.
        title.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        row.addView(title)
        val chip = TextView(ctx).apply {
            this.text = action
            textSize = TEXT_TITLE_SP
            typeface = bodyFont(ctx, bold = true)
            setTextColor(ACCENT)
            setPadding(dp(ctx, 12), dp(ctx, 22), 0, dp(ctx, 10))
            isClickable = true
            isFocusable = true
            // The whole label area is the target, and a ripple says it is one.
            background = android.util.TypedValue().let {
                ctx.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackgroundBorderless))
                    .let { ta ->
                        val d = ta.getDrawable(0)
                        ta.recycle()
                        d
                    }
            }
            setOnClickListener { primary() }
        }
        chip.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        row.addView(chip)
        // A second, quieter verb for the same list (OAuth's `import`). Muted ink so the primary
        // `+` stays the one thing the eye lands on.
        if (secondaryLabel != null && secondary != null) {
            val quiet = TextView(ctx).apply {
                this.text = secondaryLabel
                textSize = TEXT_DETAIL_SP
                typeface = bodyFont(ctx, bold = true)
                setTextColor(ON_SURFACE_VARIANT)
                setPadding(dp(ctx, 10), dp(ctx, 24), 0, dp(ctx, 12))
                isClickable = true
                isFocusable = true
                setOnClickListener { secondary.invoke() }
            }
            row.addView(quiet)
        }
        row.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        return row
    }

    fun sectionHeader(ctx: Context, text: String): TextView = TextView(ctx).apply {
        this.text = text.uppercase()
        // 16sp (Mido, 2026-11-03: *"increase its font size a little"*). These are the only
        // structural landmarks on a page of body text, so at 14 they competed with the 15sp rows
        // underneath instead of out-ranking them.
        textSize = TEXT_TITLE_SP
        letterSpacing = 0.025f
        typeface = handFont(ctx)
        setTextColor(ACCENT)
        // Bottom padding is the room the RULE lives in. Without it the wave has nowhere to go
        // inside the view and gets clipped into a straight line.
        setPadding(0, dp(ctx, 22), 0, dp(ctx, 10))
        // Real margin under the header, so the first row is not crowded against the rule
        // (Mido, 2026-11-03: *"add a little bit of bottom margin to the headers"*). Padding
        // cannot do this: it lives INSIDE the measured view, so the rule would sit 10dp above the
        // row and read as an underline of the first card rather than a heading over it.
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(ctx, 6) }
        // A drawn rule, not a printed one.
        //
        // `atBottom` and a 1.0 span, both deliberate: the rule used to be drawn through the
        // vertical CENTRE of the view, which struck a line through the text, and it covered only
        // 60% of the width, which ended mid-word. Now it sits under the text and runs the full
        // width of the header.
        background = SquiggleRule(
            color = ACCENT,
            strokePx = dpF(ctx, 2f),
            amplitudePx = dpF(ctx, SQUIGGLE_DP),
            spanFraction = 1.0f,
            atBottom = true,
        )
    }

    /** Functional text uses Atkinson; exact payloads use the bundled no-ligature mono face. */
    fun text(
        ctx: Context,
        text: String,
        size: Float = TEXT_BODY_SP,
        color: Int = ON_SURFACE,
        mono: Boolean = false
    ): TextView = TextView(ctx).apply {
        this.text = text
        textSize = size
        setTextColor(color)
        typeface = if (mono) monoFont(ctx) else bodyFont(ctx)
        setLineSpacing(0f, 1.15f)
    }

    // --- controls ---

    /** How a button should read. Chosen by MEANING, never by colour name. */
    enum class ButtonStyle { PRIMARY, NEUTRAL, SUCCESS, DANGER, GHOST }

    private fun styleColors(style: ButtonStyle): Pair<Int, Int> = when (style) {
        ButtonStyle.PRIMARY -> ACCENT to ON_COLOR
        ButtonStyle.NEUTRAL -> SURFACE_VARIANT to ON_SURFACE
        ButtonStyle.SUCCESS -> SUCCESS to ON_COLOR
        ButtonStyle.DANGER -> DANGER to ON_COLOR
        ButtonStyle.GHOST -> Color.TRANSPARENT to ACCENT
    }

    /**
     * The one button. Every screen uses this — there is no second variant.
     *
     * `backgroundTintList` (not `background`) is what preserves the ripple and the
     * disabled/pressed states; setting a drawable directly is what removed them before.
     */
    fun button(
        ctx: Context,
        label: String,
        style: ButtonStyle = ButtonStyle.NEUTRAL,
        small: Boolean = false,
        onClick: () -> Unit
    ): MaterialButton {
        val (bg, fg) = styleColors(style)
        return MaterialButton(ctx).apply {
            text = label
            textSize = if (small) TEXT_DETAIL_SP else TEXT_BODY_SP
            isAllCaps = false
            typeface = bodyFont(ctx, bold = true)
            minHeight = dp(ctx, MIN_TARGET_DP)
            minimumHeight = dp(ctx, MIN_TARGET_DP)
            setTextColor(fg)
            backgroundTintList = ColorStateList.valueOf(bg)
            rippleColor = ColorStateList.valueOf(RIPPLE)
            cornerRadius = dp(ctx, RADIUS_CONTROL)
            insetTop = 0
            insetBottom = 0
            setPadding(dp(ctx, if (small) 12 else 20), 0, dp(ctx, if (small) 12 else 20), 0)
            // **NO platform stroke, on any style.**
            //
            // GHOST used to set `strokeWidth`/`strokeColor` on the MaterialButton AND rely on the
            // squiggle foreground below, which drew TWO borders on one button: a straight
            // rounded-rect outline from the platform plus the wobbling one on top of it. A GHOST
            // button is already distinguished by its transparent fill and accent text; the accent
            // edge it used to get is now the squiggle's own colour, chosen once below.
            // **GRAIN AND THE DRAWN EDGE GO IN FOREGROUND, not background.**
            //
            // `backgroundTintList` is what preserves the ripple, the pressed/disabled state and
            // the corner radius — replacing the background with a drawable drops all three, which
            // is the exact regression this file's header exists to prevent. But a tint paints
            // over the entire button, so grain in the background could never show through: that
            // is why buttons were the last flat elements on screen (Mido, 2026-10-27: *"EVERY
            // FUCKING ELEMENT MUST HAVE IT"*).
            //
            // A LayerDrawable in the foreground draws grain first, then the wobbly border, over
            // the tinted background. The ripple still fires underneath because the foreground
            // layers are not clickable and do not consume touch.
            foreground = LayerDrawable(
                arrayOf(
                    GrainOverlay(radiusPx(ctx, RADIUS_CONTROL)),
                    SquiggleBorder(
                        // **One border colour in the app: BORDER.** This used to switch to ACCENT
                        // for the accent style and to a translucent ink for the others, so a ghost
                        // button and the card beside it carried visibly different line colours.
                        // The style is already carried by the FILL and the text colour; the edge is
                        // the same ink everywhere.
                        color = BORDER,
                        strokePx = dpF(ctx, SQUIGGLE_STROKE_DP),
                        radiusPx = radiusPx(ctx, RADIUS_CONTROL),
                        amplitudePx = dpF(ctx, SQUIGGLE_DP),
                    )
                )
            )
            setOnClickListener { onClick() }
        }
    }

    /**
     * A button whose own background DRAINS, for a control that shows time running out.
     *
     * **Why this cannot be [button] with a swapped background, which is what it used to be.**
     * [button] sets `backgroundTintList`, and `MaterialButton.setBackgroundDrawable` feeds the new
     * drawable straight back through `AppCompatBackgroundHelper.onSetBackgroundDrawable`, which
     * re-applies that tint. A `LayerDrawable(track, drain)` handed to it is therefore repainted in
     * the tint colour — every layer, including the fill — and the bar renders as flat beige. That
     * is not a theory: the DENY button shipped like this and the armed baseline carried ZERO red
     * pixels, because the fill had been washed to `SURFACE_VARIANT` before it ever drew.
     *
     * So this factory never sets a tint. The track and the fill are one `background` layer stack,
     * and the ripple moves to the FOREGROUND as a masked ripple, where grain and the drawn edge
     * already live — so press feedback survives without a tint that can recolour the fill.
     *
     * **The fill is drawn as a translucent wash over the track, not a solid colour.** A solid fill's
     * boundary crosses the centred label at the halfway point, and no single label colour survives
     * both ends (ink on the stamp red is 2.1:1; cream on the trough is 1.4:1). A wash keeps the ink
     * label legible at every level — 5.4:1 on the fill, 10.8:1 on the trough — while the boundary
     * still reads at arm's length.
     *
     * @param fill a colour ALREADY carrying its alpha (the blend strength).
     */
    fun countdownButton(
        ctx: Context,
        label: String,
        fill: Int,
        style: ButtonStyle = ButtonStyle.NEUTRAL,
        onClick: () -> Unit,
    ): CountdownControl {
        val h = dp(ctx, MIN_TARGET_DP)
        val radius = radiusPx(ctx, RADIUS_CONTROL)
        // The trough: what the fill drains INTO, so an empty bar still reads as a control.
        val track = GradientDrawable().apply {
            setColor(SURFACE_VARIANT)
            cornerRadius = radius
        }
        val drain = ClipDrawable(
            GradientDrawable().apply {
                setColor(fill)
                cornerRadius = radius
            },
            Gravity.START,
            ClipDrawable.HORIZONTAL,
        ).apply { level = 0 }
        // The ripple's mask is the button's own rounded rect; without a mask a foreground ripple
        // bleeds square corners over the paper.
        val ripple = RippleDrawable(
            ColorStateList.valueOf(RIPPLE),
            null,
            GradientDrawable().apply { cornerRadius = radius },
        )
        val (_, fg) = styleColors(style)
        val button = MaterialButton(ctx).apply {
            text = label
            textSize = TEXT_BODY_SP
            isAllCaps = false
            typeface = bodyFont(ctx, bold = true)
            minHeight = h
            minimumHeight = h
            // **The label never changes colour.** That is the whole point of the wash: a flip
            // mid-countdown would be a second animation on a control whose only job is to report.
            setTextColor(ON_SURFACE)
            cornerRadius = dp(ctx, RADIUS_CONTROL)
            insetTop = 0
            insetBottom = 0
            setPadding(dp(ctx, 20), 0, dp(ctx, 20), 0)
            // NOT `backgroundTintList`, and that is the fix rather than a style choice: a tint is
            // what repaints the drain. See the note above this function before changing it back.
            background = LayerDrawable(arrayOf(track, drain))
            foreground = LayerDrawable(
                arrayOf(
                    ripple,
                    GrainOverlay(radius),
                    SquiggleBorder(
                        color = BORDER,
                        strokePx = dpF(ctx, SQUIGGLE_STROKE_DP),
                        radiusPx = radius,
                        amplitudePx = dpF(ctx, SQUIGGLE_DP),
                    ),
                )
            )
            setOnClickListener { onClick() }
        }
        if (style == ButtonStyle.GHOST) {
            // GHOST is text-on-transparent everywhere else, and the wash would erase that meaning,
            // so the text colour is the one thing a style may still change here.
            button.setTextColor(fg)
        }
        val layer = button.background as LayerDrawable
        // **The tint has to be CLEARED after the swap, or the swap is pointless.** The Material
        // style supplies its own `backgroundTintList`, and assigning `background` re-applies it —
        // measurably: without this line every pixel of the button renders as flat accent red
        // instead of the track and the wash, because a tint is a colour filter over the whole
        // layer stack. `setBackgroundDrawable` is not the only trigger either; the helper
        // re-applies on the next state change, so the list is removed rather than left for a
        // later pass to restore.
        button.backgroundTintList = null
        return CountdownControl(button, layer, drain)
    }

    /**
     * The drain handle [countdownButton] hands back, so the caller does not have to find it.
     *
     * **Drive [setLevel], not [drain]'s own level.** A `ClipDrawable` inside a `LayerDrawable` is
     * given its level by the LAYER at draw time; setting it on the child looks correct and paints
     * nothing, which is one more way this control can be invisible while the code reads right.
     * [drain] is exposed so a test can assert the fill it belongs to, and so a caller that needs the
     * drawable itself (pixel assertions, accessibility) has it.
     */
    data class CountdownControl(
        val button: MaterialButton,
        val layer: LayerDrawable,
        val drain: ClipDrawable,
    ) {
        fun setLevel(level: Int) {
            layer.level = level
        }
    }

    /**
     * The DENY wash: [color] at [alpha] over the trough, flattened to one opaque colour.
     *
     * Returned opaque rather than translucent because a `ClipDrawable`'s fill and the track under
     * it are two layers of ONE background; blending them at draw time makes the boundary's exact
     * colour depend on what is behind the button, which is nothing the contrast can be measured
     * against.
     */
    fun washOverTrough(color: Int, alpha: Float): Int {
        val trough = SURFACE_VARIANT
        fun mix(from: Int, to: Int, by: Float): Int =
            (from + ((to - from) * by)).toInt().coerceIn(0, 255)
        fun ch(shift: Int, from: Int, to: Int) = mix((from shr shift) and 0xFF, (to shr shift) and 0xFF, alpha)
        return (0xFF shl 24) or
            (ch(16, trough, color) shl 16) or
            (ch(8, trough, color) shl 8) or
            ch(0, trough, color)
    }

    /** A compact filter chip. Same machinery as [button], tighter. */
    fun chip(ctx: Context, label: String, selected: Boolean = false, onClick: () -> Unit): MaterialButton =
        button(ctx, label, if (selected) ButtonStyle.PRIMARY else ButtonStyle.NEUTRAL, small = true, onClick = onClick)

    /**
     * A round bulb badge that opens an explanation, sized to be tapped rather than aimed at.
     *
     * **Why a bulb and not a `?`.** A question mark on a row reads as "something is wrong" or
     * "unknown value" — it is the shape of a diagnostic, not of an offer to explain. A bulb in a
     * disc says "there is more to read here" before it is tapped (Mido, 2026-11-10).
     *
     * **The target is the BOX, not the paint.** A 30dp disc is easy to see and small to hit, so it
     * is centred inside a 44dp touch frame: minimumWidth/minimumHeight do nothing on a fixed-size
     * child, so the frame is what makes the affordance hittable. The disc carries the app's paper
     * grain and drawn edge through [surface], like every other bounded surface in the app.
     *
     * Its own click listener is deliberate — a clickable child wins the touch, so tapping the badge
     * never navigates the row underneath it.
     */
    fun bulbBadge(ctx: Context, describe: String, onClick: () -> Unit): FrameLayout {
        // **Half-size, flush against the row title** (Mido, 2026-11-11: *"make the ? icon half as
        // big, and 0 right margin"*).
        //
        // The touch frame is halved with the disc rather than kept at MIN_TARGET_DP: a 48dp box
        // around a 14dp dot left ~17dp of dead air on each side, which read as a margin the human
        // could not see the source of. This is a help affordance rather than a decision control,
        // so the smaller target is a compromise the owner asked for explicitly — the alternative
        // was a dot that looked half-size inside a box that still reserved full-size space.
        val touch = dp(ctx, 24)
        val disc = dp(ctx, 14)
        val holder = FrameLayout(ctx)
        holder.contentDescription = describe
        holder.isClickable = true
        holder.isFocusable = true
        holder.setOnClickListener { onClick() }
        holder.layoutParams = LinearLayout.LayoutParams(touch, touch).apply {
            marginEnd = 0
        }
        holder.addView(View(ctx).apply {
            background = surface(ctx, WARNING_SURFACE, 15)
        }, FrameLayout.LayoutParams(disc, disc, Gravity.CENTER))
        holder.addView(TextView(ctx).apply {
            text = "?"
            // The scale's floor: `TypographyTest` refuses anything smaller, and a glyph below it
            // is unreadable at arm's length even when the disc is small.
            textSize = TEXT_FLOOR_SP
            typeface = bodyFont(ctx, bold = true)
            gravity = Gravity.CENTER
            includeFontPadding = false
            // No hand font and no ink colour: the glyph is drawn by the system emoji font, so the
            // typeface and colour are ignored. Kept explicit so a later pass does not wonder.
            setTextColor(ON_SURFACE)
        }, FrameLayout.LayoutParams(disc, disc, Gravity.CENTER))
        return holder
    }

    /**
     * A radio marker: a small ring, filled with the accent when selected.
     *
     * Lives here rather than in the screen because `GrainCoverageTest` forbids a bare
     * `GradientDrawable` outside the ui package — and rightly so, that rule is what keeps
     * surfaces from shipping flat. A 12dp marker cannot carry grain, so it belongs where the
     * sanctioned constructors live.
     */
    fun radioDot(ctx: Context, selected: Boolean): View {
        val size = dp(ctx, 16)
        val ring = dp(ctx, 2)
        return View(ctx).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                if (selected) {
                    // A solid accent disc: the stroke matches the fill so the two read as
                    // ONE shape. The old version stroked SURFACE at 3dp inside a 14dp
                    // circle, which left an 8dp dot — so selecting a radio made its marker
                    // SMALLER than the unselected one, changing shape as well as colour.
                    setColor(ACCENT)
                    setStroke(ring, ACCENT)
                } else {
                    // Identical outer diameter and ring weight; only the fill differs. That
                    // is the whole constraint: the marker must not change size or shape when
                    // selection moves, or the eye reads two different controls.
                    //
                    // The fill is SURFACE_VARIANT — the exact colour of an UNSELECTED card,
                    // which is the only card an unfilled marker ever sits on — rather than
                    // TRANSPARENT. Stating the colour means the hole can never read as
                    // whatever happens to be behind it.
                    //
                    // Checked the two call sites: both put the dot inside a card that is
                    // SURFACE_VARIANT when unselected and SURFACE when selected, and this
                    // branch only runs when unselected. So one constant is correct at both.
                    setColor(SURFACE_VARIANT)
                    setStroke(ring, BORDER)
                }
            }
            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                marginEnd = dp(ctx, 10)
                // The row is TOP-aligned so the marker sits beside the TITLE rather than
                // floating in the middle of a two-line card. This small nudge puts its
                // centre on that first line instead of level with the cap height.
                topMargin = dp(ctx, 2)
            }
        }
    }

    /**
     * A themed select: a visible well showing the CURRENT value, which expands its options in
     * place when tapped.
     *
     * **Inline, not a dialog.** A select that opens a system list is a hidden control: the
     * options are not on screen until you commit to changing something, and the dialog is drawn
     * in the platform's chrome rather than the app's paper. This expands under the well, inside
     * the same card, so the choices read as part of the page and the current value is always
     * visible above them.
     *
     * **One open at a time is the caller's job.** [onOpen] fires when the well is expanded so the
     * screen can collapse a sibling select — two open selects in one list would make the page's
     * height depend on two independent states.
     */
    fun select(
        ctx: Context,
        options: List<String>,
        selectedIndex: Int,
        enabled: Boolean = true,
        onSelect: (Int) -> Unit,
    ): FrameLayout {
        require(options.isNotEmpty()) { "a select with no options cannot show a value" }
        require(selectedIndex in options.indices) {
            "selectedIndex $selectedIndex is outside ${options.indices} — a select cannot show a value it does not have"
        }

        val well = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(ctx, 10), dp(ctx, 6), dp(ctx, 8), dp(ctx, 6))
            // SURFACE_VARIANT is the sunken fill: an input well, not a card.
            background = outlined(ctx, SURFACE_VARIANT, RADIUS_CONTROL)
            isClickable = enabled
            isFocusable = enabled
            contentDescription = "Current value ${options[selectedIndex]}. Tap to choose."
        }
        well.addView(TextView(ctx).apply {
            text = options[selectedIndex]
            textSize = TEXT_CAPTION_SP
            setTextColor(if (enabled) ON_SURFACE else ON_SURFACE_VARIANT)
            typeface = bodyFont(ctx)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        well.addView(TextView(ctx).apply {
            text = "▾"
            textSize = TEXT_CAPTION_SP
            setTextColor(ON_SURFACE_VARIANT)
            setPadding(dp(ctx, 6), 0, 0, 0)
        })

        if (enabled) {
            well.setOnClickListener { anchor ->
                // **A PopupWindow, not an in-flow expansion.** Growing the menu inside the list
                // changed the page height every time a select opened — rows below jumped, and a
                // select near the bottom pushed content off-screen. A dropdown OVERLAYS: the list
                // never reflows, which is what makes it behave like a select rather than an
                // accordion.
                //
                // Its content is OUR drawable and OUR rows, so the overlay is still paper and ink;
                // the only thing borrowed from the platform is the window, which is what positions
                // it next to the well and dismisses it on an outside tap.
                val menu = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp(ctx, 4), dp(ctx, 4), dp(ctx, 4), dp(ctx, 4))
                    background = card(ctx)
                }
                val popup = android.widget.PopupWindow(
                    menu,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    true,
                ).apply {
                    isOutsideTouchable = true
                    elevation = dpF(ctx, 8f)
                }
                options.forEachIndexed { index, label ->
                    val chosen = index == selectedIndex
                    val option = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(ctx, 8), dp(ctx, 8), dp(ctx, 12), dp(ctx, 8))
                        background = outlined(
                            ctx,
                            if (chosen) SUCCESS_SURFACE else SURFACE,
                            RADIUS_CONTROL,
                        )
                        isClickable = true
                        isFocusable = true
                        contentDescription = label + if (chosen) ", selected" else ""
                        setOnClickListener {
                            popup.dismiss()
                            if (!chosen) onSelect(index)
                        }
                    }
                    option.addView(radioDot(ctx, chosen))
                    option.addView(TextView(ctx).apply {
                        text = label
                        textSize = TEXT_CAPTION_SP
                        setTextColor(if (chosen) ON_SURFACE else ON_SURFACE_VARIANT)
                        typeface = if (chosen) bodyFont(ctx, bold = true) else bodyFont(ctx)
                    })
                    menu.addView(option, LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    ).apply { if (index != options.lastIndex) bottomMargin = dp(ctx, 2) })
                }
                // Alignment: the overlay starts at the well's left edge and is at least as wide,
                // so it reads as belonging to that control rather than floating near it.
                popup.width = maxOf(anchor.width, dp(ctx, 200))
                popup.showAsDropDown(anchor, 0, dp(ctx, 4))
            }
        }

        return FrameLayout(ctx).apply {
            addView(well, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ))
            // The well sizes itself to its text; the frame is only here so callers can put it in
            // a row without the control claiming full width unexpectedly.
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            )
        }
    }

    /**
     * An on/off switch, drawn as paper with a sliding knob.
     *
     * **Why this returns a custom View and not a styled `SwitchCompat`.** Material's switch is a
     * capsule with a circular thumb and a ripple. All three are wrong here: this app is paper and
     * ink, and a switch has to look cut from the same sheet as the cards. See [RuggedToggle].
     *
     * **State, not action.** The knob's position IS the answer — left off, right on. There is no
     * label to recompute, so the control cannot go stale and claim the server is stopped while it
     * is running.
     *
     * The callback fires ONLY on a tap. Callers must render from stored truth and let this be
     * driven by it; calling [RuggedToggle.setCheckedAnimated] from the callback would show the
     * tapped intent before it was real.
     */
    fun toggle(
        ctx: Context,
        on: Boolean,
        pending: Boolean = false,
        onChange: (Boolean) -> Unit,
    ): RuggedToggle = RuggedToggle(ctx).apply {
        // No animation on the first paint: a switch that slides as the screen opens is animating
        // something the human did not do.
        setCheckedImmediately(on)
        this.pending = pending
        setOnClickListener {
            // **Read the knob's CURRENT state, never the `on` captured at build time.**
            //
            // This closure used to send `!on`, where `on` was fixed when the switch was built. A
            // screen that repaints its switch in place — which is most of them, on purpose, to
            // avoid tearing down a view mid-press — therefore kept sending the ORIGINAL value
            // forever: after turning the setting on, every later tap sent `true` again, so it
            // could turn on and never off. Reported 2026-11-04: *"fingerprint for modals doesn't
            // turn off even after fingerprint reading, only turned on"*.
            //
            // `checked` is the live field the render drives, so this always inverts the real
            // current state no matter how many times the screen has repainted since.
            onChange(!checked)
        }
    }

    /**
     * A button whose own background fills with progress — the "downloading" control.
     *
     * **Why a button and not a separate bar.** The action and its feedback are the same
     * thing here: you tap to start the fetch, and the thing you tapped is what fills. A
     * detached `ProgressBar` under a status row says "something is happening"; a filling
     * button says "the thing you pressed is doing it", which is the whole difference
     * between a control and a readout (Mido, 2026-10-19: *"the loader should be button
     * scoped, using a bg color progress fill style"*).
     *
     * Built from a [MaterialButton] with its OWN background drawable rather than
     * `backgroundTintList`, because the fill has to be a two-tone layer (track + fill)
     * that `setLevel` can drain. That means the ripple is gone while loading — which is
     * correct: a control mid-download is not tappable, so press feedback would be a lie.
     * On completion the caller swaps back to [button], and the ripple returns with it.
     *
     * [progress] is 0..100 and drives the fill width directly. It is set from the real
     * byte count, never interpolated — a progress bar that animates on a timer is a
     * decoration, and this one has to be honest about a 474 MB transfer.
     */
    fun progressButton(
        ctx: Context,
        label: String,
        progress: Int,
        style: ButtonStyle = ButtonStyle.SUCCESS
    ): MaterialButton {
        val (bg, fg) = styleColors(style)
        dp(ctx, MIN_TARGET_DP)
        val pct = progress.coerceIn(0, 100)
        val radius = radiusPx(ctx, RADIUS_CONTROL)
        // Track = the button's own colour, dimmed; fill = the solid colour. So the
        val h = dp(ctx, MIN_TARGET_DP)
        // control reads as itself, partially completed, rather than as a separate bar.
        val track = GradientDrawable().apply {
            setColor(withAlpha(bg, 0x33))
            cornerRadius = radius
        }
        val fill = ClipDrawable(
            GradientDrawable().apply {
                setColor(bg)
                cornerRadius = radius
            },
            Gravity.START,
            ClipDrawable.HORIZONTAL
        ).apply { level = pct * 100 }
        // A LAYER, not a tint: the fill has to be a second layer that `setLevel` drains,
        // and `backgroundTintList` can only recolour one. Setting `background` directly
        // would normally cost the ripple — which is correct here, because a control
        // mid-download is not tappable (see below) and press feedback would be a lie.
        // On completion the caller swaps back to [button] and the ripple returns with it.
        // Grain ON TOP of the two-tone track/fill: the progress button is the one control that
        // sets its own background, so this is the only place the texture can go.
        val layered = LayerDrawable(arrayOf(track, fill, GrainOverlay(radius)))
        return MaterialButton(ctx).apply {
            text = label
            textSize = TEXT_BODY_SP
            isAllCaps = false
            typeface = bodyFont(ctx, bold = true)
            minHeight = h
            minimumHeight = h
            setTextColor(fg)
            background = layered
            cornerRadius = dp(ctx, RADIUS_CONTROL)
            insetTop = 0
            insetBottom = 0
            setPadding(dp(ctx, 20), 0, dp(ctx, 20), 0)
            // Not tappable while filling: the download is already running, and a second
            // writer on one `.part` file is a corrupt model (see ModelProvisioner).
            isEnabled = false
        }
    }

    /** [color] with its alpha replaced. For tinting a token without a second literal. */
    private fun withAlpha(color: Int, alpha: Int): Int =
        (color and 0x00FFFFFF) or (alpha shl 24)

    /** A status row: coloured dot + label + value, optionally tappable. */
    fun statusRow(
        ctx: Context,
        label: String,
        value: String,
        color: Int,
        onClick: (() -> Unit)? = null
    ): LinearLayout {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(ctx, 12), dp(ctx, 12), dp(ctx, 12), dp(ctx, 12))
            background = outlined(ctx, SURFACE, RADIUS_CONTROL)
            if (onClick != null) {
                isClickable = true
                isFocusable = true
                setOnClickListener { onClick() }
            }
        }
        val dot = View(ctx).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color)
            }
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 10), dp(ctx, 10)).apply {
                marginEnd = dp(ctx, 12)
            }
        }
        val body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        body.addView(text(ctx, label, TEXT_LABEL_SP))
        body.addView(text(ctx, value, TEXT_DETAIL_SP, ON_SURFACE_VARIANT))
        row.addView(dot)
        row.addView(body, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (onClick != null) {
            row.addView(TextView(ctx).apply {
                text = "›"
                textSize = Theme.TEXT_TITLE_SP
                setTextColor(ON_SURFACE_VARIANT)
            })
        }
        // A gap between stacked rows (Mido, 2026-10-19: "add margin around list items they
        // are touching"). Set HERE rather than at every call site: the spacing is a property
        // of the component, and a row that has to be spaced by its caller is a row that will
        // eventually be added somewhere without spacing. `addView` keeps these params when
        // they are already a `LinearLayout.LayoutParams`, which they are, so a vertical
        // parent honours this without the caller passing anything.
        row.layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(ctx, ROW_GAP_DP) }
        return row
    }

    /**
     * The gap between stacked rows. One constant, so every list in the app breathes by the
     * same amount — the alternative is a different number per screen, which is how a UI
     * drifts into looking assembled rather than designed.
     */
    const val ROW_GAP_DP = 8

    /** Vertical space. */
    fun spacer(ctx: Context, dp: Int): View = View(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(ctx, dp))
    }

}

package io.github.angeeinstein.benchlink.app

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView

/**
 * The app's building blocks, in the dashboard's colours (worker/app/src/styles.css): cards, rows
 * with a switch, buttons, small pills. Plain Android views, so the app runs from Android 5 on and on
 * instruments such as the scope.
 */
class Ui(val ctx: Context) {
    private val density = ctx.resources.displayMetrics.density

    init {
        // the phone's dark mode, as the dashboard (its colours from styles.css' dark scheme)
        dark = (ctx.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
    }
    fun dp(v: Int) = (v * density).toInt()

    fun text(t: CharSequence = "", size: Float = 14f, bold: Boolean = false, color: Int = FG) = TextView(ctx).apply {
        text = t
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    fun rounded(fill: Int, radius: Int = 14, stroke: Int? = null) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
        if (stroke != null) setStroke(dp(1), stroke)
    }

    /** A vertical column whose children are [gap] dp apart (use [add]). */
    fun column(padding: Int = 0) = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(padding), dp(padding), dp(padding), dp(padding))
    }

    fun row(gap: Int = 8) = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        tag = gap
    }

    /** Adds [v] below the column's other children, [gap] dp from the one before. */
    fun add(parent: LinearLayout, v: View, gap: Int = 12, width: Int = MATCH_PARENT): View {
        val lp = LinearLayout.LayoutParams(width, WRAP_CONTENT)
        if (parent.childCount > 0) lp.topMargin = dp(gap)
        parent.addView(v, lp)
        return v
    }

    /** Adds [v] to a row; [weight] > 0 takes the remaining width. */
    fun addInRow(parent: LinearLayout, v: View, weight: Float = 0f, gap: Int = 8): View {
        val lp = LinearLayout.LayoutParams(if (weight > 0) 0 else WRAP_CONTENT, WRAP_CONTENT, weight)
        if (parent.childCount > 0) lp.leftMargin = dp(gap)
        parent.addView(v, lp)
        return v
    }

    fun card() = column(16).apply { background = rounded(CARD, stroke = LINE) }

    fun title(t: String) = text(t, 16f, bold = true)

    fun note(t: String) = text(t, 12f, color = MUT).apply { setLineSpacing(0f, 1.15f) }

    fun button(label: String, primary: Boolean = false, danger: Boolean = false, onClick: (View) -> Unit) = Button(ctx).apply {
        text = label
        isAllCaps = false
        textSize = 15f
        minHeight = dp(46)
        setTypeface(typeface, Typeface.BOLD)
        stateListAnimator = null
        val fill = when { danger -> STOP; primary -> ACCENT; else -> CARD }
        setTextColor(when { danger -> 0xffffffff.toInt(); primary -> ACCENT_FG; else -> FG })
        background = touch(rounded(fill, 10, stroke = if (danger || primary) null else BORDER), 10)
        setOnClickListener(onClick)
    }

    /** [bg] that shows a touch (Android's ripple), as native buttons do. */
    fun touch(bg: android.graphics.drawable.Drawable?, radius: Int = 14): android.graphics.drawable.Drawable =
        android.graphics.drawable.RippleDrawable(ColorStateList.valueOf(RIPPLE), bg, rounded(0xff000000.toInt(), radius))

    /** A whole row that can be tapped (a list entry): the touch shows across it. */
    fun tappable(v: View, onClick: () -> Unit): View = v.apply {
        background = touch(null, 10)
        isClickable = true
        isFocusable = true
        setOnClickListener { onClick() }
    }

    fun pill(t: String, fill: Int, color: Int) = text(t, 12f, bold = true, color = color).apply {
        background = rounded(fill, 999)
        setPadding(dp(10), dp(4), dp(10), dp(4))
    }

    /** A row with a title, a smaller line below, an optional value and a switch. Returns the row, its switch and its value text. */
    fun switchRow(title: String, sub: String, checked: Boolean, enabled: Boolean = true, onChange: (Boolean) -> Unit): Triple<View, Switch, TextView> {
        val r = row()
        r.minimumHeight = dp(48)
        val texts = column()
        texts.addView(text(title, 15f, bold = true))
        val subText = text(sub, 13f, color = MUT)
        texts.addView(subText)
        addInRow(r, texts, 1f)
        val value = text("", 15f, bold = true)
        addInRow(r, value)
        val sw = toggle(checked, title, enabled, onChange)
        addInRow(r, sw, gap = 12)
        return Triple(r, sw, value)
    }

    /** A switch on its own, in the app's colours; [desc] names it for accessibility (and the emulator checks). */
    fun toggle(checked: Boolean, desc: String, enabled: Boolean = true, onChange: (Boolean) -> Unit) = Switch(ctx).apply {
        isChecked = checked
        isEnabled = enabled
        contentDescription = desc
        if (android.os.Build.VERSION.SDK_INT >= 23) { // Android 5 and 6.0 keep the theme's colours
            thumbTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(ACCENT, if (dark) 0xffb9b9b3.toInt() else 0xfff4f4f2.toInt()))
            trackTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(if (dark) 0xff2c4a7a.toInt() else 0xff9dbcf0.toInt(), BORDER))
        }
        setOnCheckedChangeListener { _, on -> onChange(on) }
    }

    /** A page of a tab: scrolls, the dashboard's background, 16 dp around. */
    fun page(content: LinearLayout) = ScrollView(ctx).apply {
        setBackgroundColor(BG)
        isFillViewport = true
        addView(content, android.view.ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    /** The dashboard's colours, light or dark (worker/app/src/styles.css). */
    companion object {
        @Volatile var dark = false
        private fun c(light: Long, night: Long) = (if (dark) night else light).toInt()
        val BG get() = c(0xfff6f6f3, 0xff141413)
        val FG get() = c(0xff1d1d1b, 0xffececea)
        val MUT get() = c(0xff6b6b66, 0xff9b9b95)
        val LINE get() = c(0xffdeded8, 0xff33332f)
        val BORDER get() = c(0xffc9c9c2, 0xff4a4a45)
        val CARD get() = c(0xffffffff, 0xff1e1e1c)
        val ACCENT get() = c(0xff2f6fd6, 0xff6ea8ff)
        /** Text on an accent-coloured button. */
        val ACCENT_FG get() = c(0xffffffff, 0xff0b1a33)
        val OK get() = c(0xff1f7a3a, 0xff4cc276)
        val WARN get() = c(0xff8a5a00, 0xffe3b341)
        val BAD get() = c(0xffb42318, 0xffff6b5b)
        val STOP get() = c(0xffc0261b, 0xffd0342c)
        val OK_BG get() = c(0xffe7f3ea, 0xff1b3324)
        val WARN_BG get() = c(0xfffff4e5, 0xff3a2f12)
        val INFO_BG get() = c(0xffeef3fc, 0xff1a2740)
        val GREY_BG get() = c(0xffecece7, 0xff2a2a27)
        val RIPPLE get() = c(0x22000000, 0x33ffffff)
    }
}

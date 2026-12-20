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
        setTextColor(if (danger || primary) 0xffffffff.toInt() else FG)
        background = rounded(fill, 10, stroke = if (danger || primary) null else 0xffc9c9c2.toInt())
        setOnClickListener(onClick)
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
        val sw = Switch(ctx).apply {
            isChecked = checked
            isEnabled = enabled
            contentDescription = title
            if (android.os.Build.VERSION.SDK_INT >= 23) { // Android 5 and 6.0 keep the theme's colours
                thumbTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(ACCENT, 0xfff4f4f2.toInt()))
                trackTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(0xff9dbcf0.toInt(), 0xffc9c9c2.toInt()))
            }
            setOnCheckedChangeListener { _, on -> onChange(on) }
        }
        addInRow(r, sw, gap = 12)
        return Triple(r, sw, value)
    }

    /** A page of a tab: scrolls, the dashboard's background, 16 dp around. */
    fun page(content: LinearLayout) = ScrollView(ctx).apply {
        setBackgroundColor(BG)
        isFillViewport = true
        addView(content, android.view.ViewGroup.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    companion object {
        const val BG = 0xfff6f6f3.toInt()
        const val FG = 0xff1d1d1b.toInt()
        const val MUT = 0xff6b6b66.toInt()
        const val LINE = 0xffdeded8.toInt()
        const val CARD = 0xffffffff.toInt()
        const val ACCENT = 0xff2f6fd6.toInt()
        const val OK = 0xff1f7a3a.toInt()
        const val WARN = 0xff8a5a00.toInt()
        const val BAD = 0xffb42318.toInt()
        const val STOP = 0xffc0261b.toInt()
        const val OK_BG = 0xffe7f3ea.toInt()
        const val WARN_BG = 0xfffff4e5.toInt()
        const val INFO_BG = 0xffeef3fc.toInt()
        const val GREY_BG = 0xffecece7.toInt()
    }
}

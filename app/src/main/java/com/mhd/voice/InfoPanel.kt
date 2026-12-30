package com.mhd.voice

import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Card shown above the voice bar for smart answers: weather (today + 5 days),
 * gold prices and fuel prices. Built in code, like the rest of the overlay.
 */
class InfoPanel(context: Context) : FrameLayout(context) {
    private val density = context.resources.displayMetrics.density
    private val body = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    private val accent = 0xFF00DFFF.toInt()
    private val muted = 0xFFB7C3D6.toInt()
    private val rainColor = 0xFF7CC4FF.toInt()

    // Emoji icons only when the TV's fonts can draw them; otherwise text only.
    private val emojiOk: Boolean = try {
        Paint().hasGlyph("\uD83C\uDF27")
    } catch (e: Throwable) {
        false
    }

    init {
        visibility = View.GONE
        background = GradientDrawable().apply {
            setColor(0xEE0B1220.toInt())
            cornerRadius = dp(18).toFloat()
            setStroke(dp(1), 0x44FFFFFF)
        }
        setPadding(dp(22), dp(14), dp(22), dp(14))
        addView(body, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun dp(v: Int): Int = (v * density).toInt()

    // ------------------------------------------------------------- helpers

    private fun label(
        text: String,
        sp: Float,
        color: Int = Color.WHITE,
        bold: Boolean = false,
        gravity: Int = Gravity.START
    ): TextView = TextView(context).apply {
        this.text = text
        setTextColor(color)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        typeface = Typeface.create("sans-serif", if (bold) Typeface.BOLD else Typeface.NORMAL)
        this.gravity = gravity
        includeFontPadding = false
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

    private fun icon(code: Int): String {
        if (!emojiOk) return ""
        return when (code) {
            0 -> "\u2600\uFE0F"
            1 -> "\uD83C\uDF24\uFE0F"
            2 -> "\u26C5"
            3 -> "\u2601\uFE0F"
            45, 48 -> "\uD83C\uDF2B\uFE0F"
            51, 53, 55, 56, 57 -> "\uD83C\uDF26\uFE0F"
            61, 63, 65, 66, 67, 80, 81, 82 -> "\uD83C\uDF27\uFE0F"
            71, 73, 75, 77, 85, 86 -> "\u2744\uFE0F"
            95, 96, 99 -> "\u26C8\uFE0F"
            else -> "\uD83C\uDF21\uFE0F"
        }
    }

    private fun rainText(percent: Int): String =
        if (emojiOk) "\uD83D\uDCA7 $percent%" else "Mưa $percent%"

    private fun reset() {
        body.removeAllViews()
        if (visibility != View.VISIBLE) {
            alpha = 0f
            visibility = View.VISIBLE
            animate().alpha(1f).setDuration(180).start()
        }
    }

    private fun vParams(top: Int = 0) =
        LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(top) }

    // ----------------------------------------------------------- public API

    fun hide() {
        animate().cancel()
        body.removeAllViews()
        visibility = View.GONE
    }

    fun showLoading(title: String) {
        reset()
        body.addView(label(title, 22f, Color.WHITE, true))
        body.addView(label("Đang lấy dữ liệu...", 17f, muted), vParams(8))
    }

    fun showError(title: String, message: String) {
        reset()
        body.addView(label(title, 22f, Color.WHITE, true))
        val msg = label(message, 17f, 0xFFFFB4A8.toInt())
        msg.maxLines = 3
        body.addView(msg, vParams(8))
    }

    fun showBoard(board: PriceBoard) {
        reset()
        body.addView(label(board.title, 24f, Color.WHITE, true))

        val header = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        header.addView(label("", 15f), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 3f))
        header.addView(
            label(board.firstHeader, 16f, accent, true, Gravity.END),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f)
        )
        header.addView(
            label(board.secondHeader, 16f, accent, true, Gravity.END),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f)
        )
        body.addView(header, vParams(10))

        for (row in board.rows) {
            val line = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            line.addView(
                label(row.label, 20f),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 3f)
            )
            line.addView(
                label(row.first, 22f, Color.WHITE, true, Gravity.END),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f)
            )
            line.addView(
                label(row.second, 22f, Color.WHITE, true, Gravity.END),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 2f)
            )
            body.addView(line, vParams(9))
        }
        body.addView(label(board.footer, 13f, muted), vParams(12))
    }

    fun showWeather(w: WeatherInfo) {
        reset()

        // Header: current conditions on the left, today's range on the right.
        val head = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (emojiOk) {
            head.addView(
                label(icon(w.nowCode), 46f),
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { rightMargin = dp(12) }
            )
        }
        head.addView(
            label("${w.nowTemp}°", 52f, Color.WHITE, true),
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { rightMargin = dp(16) }
        )
        val mid = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        mid.addView(label("${InfoProvider.weatherDescription(w.nowCode)} · ${w.city}", 22f, Color.WHITE, true))
        mid.addView(
            label("Cảm giác ${w.feelsLike}° · Độ ẩm ${w.humidity}% · Gió ${w.windKmh} km/h", 15f, muted),
            vParams(4)
        )
        head.addView(mid, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val right = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.END
        }
        right.addView(label("Cao ${w.todayMax}° · Thấp ${w.todayMin}°", 20f, Color.WHITE, true, Gravity.END))
        right.addView(label(rainText(w.todayRain), 16f, rainColor, false, Gravity.END), vParams(4))
        head.addView(right, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        body.addView(head)

        if (w.hours.isNotEmpty()) {
            body.addView(label("Trong ngày", 14f, accent, true), vParams(12))
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            for (h in w.hours) {
                row.addView(
                    slot(h.label, "", h.code, "${h.temp}°", rainText(h.rain)),
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                )
            }
            body.addView(row, vParams(4))
        }

        if (w.days.isNotEmpty()) {
            body.addView(label("${w.days.size} ngày tới", 14f, accent, true), vParams(12))
            val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            for (d in w.days) {
                row.addView(
                    slot(d.label, d.date, d.code, "${d.max}° / ${d.min}°", rainText(d.rain)),
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                )
            }
            body.addView(row, vParams(4))
        }

        body.addView(label("Vị trí theo địa chỉ IP · Dữ liệu Open-Meteo", 12f, muted), vParams(10))
    }

    private fun slot(title: String, sub: String, code: Int, temp: String, rain: String): View {
        val col = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(4), dp(6), dp(4), dp(6))
        }
        col.addView(label(title, 15f, Color.WHITE, true, Gravity.CENTER_HORIZONTAL))
        if (sub.isNotEmpty()) {
            col.addView(label(sub, 12f, muted, false, Gravity.CENTER_HORIZONTAL))
        }
        if (emojiOk) {
            col.addView(label(icon(code), 26f, Color.WHITE, false, Gravity.CENTER_HORIZONTAL), vParams(2))
        } else {
            col.addView(
                label(InfoProvider.weatherDescription(code), 13f, muted, false, Gravity.CENTER_HORIZONTAL),
                vParams(2)
            )
        }
        col.addView(label(temp, 18f, Color.WHITE, true, Gravity.CENTER_HORIZONTAL), vParams(2))
        col.addView(label(rain, 13f, rainColor, false, Gravity.CENTER_HORIZONTAL), vParams(2))
        return col
    }
}

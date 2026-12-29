package com.aobo.phonecam

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class OsdItem(
    val text: String,
    val textSize: Float,
    val boxX: Float,
    val boxY: Float,
    val boxW: Float,
    val boxH: Float,
    val padX: Float,
    val padY: Float,
    val ascent: Float,
)

/** Wall-clock + text watermark overlay, drawn identically onto the GL video frame and snapshots. */
object Osd {
    const val POS_TL = 0
    const val POS_TR = 1
    const val POS_BL = 2
    const val POS_BR = 3

    @Volatile
    var enabled = false

    @Volatile
    var clock = false

    @Volatile
    var clockFormat = 0

    @Volatile
    var clockPos = POS_TR

    @Volatile
    var text = ""

    @Volatile
    var textPos = POS_BL

    @Volatile
    var size = 1

    private val formats = arrayOf("HH:mm:ss", "yyyy-MM-dd HH:mm:ss", "yyyy/MM/dd HH:mm:ss")

    private fun textPaint(): Paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        color = Color.WHITE
    }

    fun load(prefs: android.content.SharedPreferences) {
        enabled = prefs.getBoolean("osdEnabled", false)
        clock = prefs.getBoolean("osdClock", true)
        clockFormat = prefs.getInt("osdClockFormat", 1).coerceIn(0, 2)
        clockPos = prefs.getInt("osdClockPos", POS_TR).coerceIn(0, 3)
        text = prefs.getString("osdText", "") ?: ""
        textPos = prefs.getInt("osdTextPos", POS_BL).coerceIn(0, 3)
        size = prefs.getInt("osdSize", 1).coerceIn(0, 2)
    }

    fun hasContent(): Boolean = enabled && (clock || text.isNotBlank())

    /** Positioned text items in output pixel coordinates (top-left origin). */
    fun layout(width: Int, height: Int, now: Long): List<OsdItem> {
        if (!hasContent()) return emptyList()
        val cache = textPaint()
        val textSize = maxOf(12f, height * floatArrayOf(0.028f, 0.040f, 0.055f)[size])
        cache.textSize = textSize
        val fm = cache.fontMetrics
        val lineH = fm.descent - fm.ascent
        val padX = textSize * 0.35f
        val padY = textSize * 0.2f
        val margin = height * 0.025f
        val gap = textSize * 0.3f

        val entries = ArrayList<Pair<String, Int>>()
        if (clock) {
            val time = SimpleDateFormat(formats[clockFormat], Locale.US).format(Date(now))
            entries.add(time to clockPos)
        }
        for (line in text.split("\n")) {
            val trimmed = line.trimEnd()
            if (trimmed.isNotEmpty()) entries.add(trimmed to textPos)
        }
        if (entries.isEmpty()) return emptyList()

        val result = ArrayList<OsdItem>()
        for (pos in 0..3) {
            val group = entries.filter { it.second == pos }
            if (group.isEmpty()) continue
            val widths = group.map { cache.measureText(it.first) + padX * 2 }
            val boxW = widths.maxOrNull() ?: 0f
            val boxH = lineH + padY * 2
            val totalH = boxH * group.size + gap * (group.size - 1)
            val startY = if (pos == POS_TL || pos == POS_TR) margin else height - margin - totalH
            group.forEachIndexed { i, (line, _) ->
                val x = if (pos == POS_TL || pos == POS_BL) margin else width - margin - boxW
                val y = startY + i * (boxH + gap)
                result.add(OsdItem(line, textSize, x, y, boxW, boxH, padX, padY, fm.ascent))
            }
        }
        return result
    }

    fun draw(canvas: Canvas, width: Int, height: Int, now: Long) {
        val items = layout(width, height, now)
        if (items.isEmpty()) return
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99000000.toInt() }
        val fg = textPaint()
        val radius = (items[0].textSize * 0.25f)
        for (item in items) {
            canvas.drawRoundRect(RectF(item.boxX, item.boxY, item.boxX + item.boxW, item.boxY + item.boxH), radius, radius, bg)
            fg.textSize = item.textSize
            canvas.drawText(item.text, item.boxX + item.padX, item.boxY + item.padY - item.ascent, fg)
        }
    }

    /** Renders one item to a small ARGB bitmap for GL texture upload. */
    fun renderItem(item: OsdItem): Bitmap {
        val w = maxOf(1, kotlin.math.ceil(item.boxW).toInt())
        val h = maxOf(1, kotlin.math.ceil(item.boxH).toInt())
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99000000.toInt() }
        val radius = item.textSize * 0.25f
        canvas.drawRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), radius, radius, bg)
        val fg = textPaint()
        fg.textSize = item.textSize
        canvas.drawText(item.text, item.padX, item.padY - item.ascent, fg)
        return bitmap
    }
}

package com.Johnny.wcx.features.items.moments

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.style.ReplacementSpan
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * 朋友圈「已拦截」胶囊。
 *
 * 自绘一个两端半圆的色块嵌进文本流，不额外添加控件。尺寸关系与宿主自带的标记一致：
 * 字号取所在文本的 0.8 倍、字体 sans-serif-medium，左右留白 0.375×字号、上下留白 1/8 字号，
 * 描边宽度为 1/20 字号，圆角取高度一半；底色与描边按深浅色各一套。
 */
class MomentBadgeSpan(
    private val label: CharSequence,
    private val dark: Boolean,
) : ReplacementSpan() {

    private val textPaint = Paint().apply {
        isAntiAlias = true
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        color = if (dark) 0xFFF2B85A.toInt() else 0xFF9A5A00.toInt()
    }

    private val fillPaint = Paint().apply {
        isAntiAlias = true
        color = if (dark) 0xF23B2C12.toInt() else 0xF2FFF1D6.toInt()
    }

    private val strokePaint = Paint().apply {
        isAntiAlias = true
        style = Paint.Style.STROKE
        color = if (dark) 0x66F2B85A else 0x4D9A5A00
    }

    private val rect = RectF()

    private fun scaled(base: Paint): Paint {
        textPaint.textSize = base.textSize * SCALE
        return textPaint
    }

    override fun getSize(
        paint: Paint,
        text: CharSequence?,
        start: Int,
        end: Int,
        fm: Paint.FontMetricsInt?,
    ): Int {
        val p = scaled(paint)
        val vPad = paint.textSize / VPAD_DIVISOR
        if (fm != null) {
            val metrics = p.fontMetrics
            fm.ascent = min(fm.ascent, floor(metrics.ascent - vPad).toInt())
            fm.descent = max(fm.descent, ceil(metrics.descent + vPad).toInt())
            fm.top = min(fm.top, fm.ascent)
            fm.bottom = max(fm.bottom, fm.descent)
        }
        return ceil(paint.textSize * PADDING_SCALE * 2f + p.measureText(label, 0, label.length)).toInt()
    }

    override fun draw(
        canvas: Canvas,
        text: CharSequence?,
        start: Int,
        end: Int,
        x: Float,
        top: Int,
        y: Int,
        bottom: Int,
        paint: Paint,
    ) {
        val p = scaled(paint)
        val vPad = paint.textSize / VPAD_DIVISOR
        val metrics = p.fontMetrics
        rect.set(
            x,
            y + metrics.ascent - vPad,
            x + getSize(paint, text, start, end, null),
            y + metrics.descent + vPad,
        )
        canvas.drawRoundRect(rect, rect.height() / 2f, rect.height() / 2f, fillPaint)

        strokePaint.strokeWidth = paint.textSize / STROKE_DIVISOR
        val inset = strokePaint.strokeWidth / 2f
        rect.inset(inset, inset)
        canvas.drawRoundRect(rect, rect.height() / 2f, rect.height() / 2f, strokePaint)

        canvas.drawText(label, 0, label.length, x + paint.textSize * PADDING_SCALE, y.toFloat(), p)
    }

    companion object {
        private const val SCALE = 0.8f
        private const val VPAD_DIVISOR = 8f
        private const val STROKE_DIVISOR = 20f
        private const val PADDING_SCALE = 0.375f
    }
}

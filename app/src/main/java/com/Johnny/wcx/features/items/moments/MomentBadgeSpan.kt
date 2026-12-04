package com.Johnny.wcx.features.items.moments

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.style.ReplacementSpan

/**
 * 朋友圈「已拦截」胶囊。
 *
 * 自绘一个两端半圆的色块嵌进文本流，不额外添加控件：
 * 字号取所在文本的 0.8 倍、字体 sans-serif-medium，底色与描边按深浅色各一套。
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
        color = if (dark) 0x4D9A5A00 else 0x66F2B85A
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
        if (fm != null) {
            val metrics = p.fontMetricsInt
            fm.ascent = minOf(fm.ascent, metrics.ascent)
            fm.descent = maxOf(fm.descent, metrics.descent)
        }
        return (p.measureText(label, 0, label.length) + PADDING_H * 2).toInt()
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
        strokePaint.strokeWidth = p.textSize * STROKE_SCALE
        val metrics = p.fontMetrics
        rect.set(x, y + metrics.ascent, x + getSize(paint, text, start, end, null), y + metrics.descent)
        val radius = rect.height() / 2f
        canvas.drawRoundRect(rect, radius, radius, fillPaint)
        val inset = strokePaint.strokeWidth / 2f
        rect.inset(inset, inset)
        canvas.drawRoundRect(rect, radius - inset, radius - inset, strokePaint)
        canvas.drawText(label, 0, label.length, x + PADDING_H, y.toFloat(), p)
    }

    companion object {
        private const val SCALE = 0.8f
        private const val STROKE_SCALE = 0.375f
        private const val PADDING_H = 8f
    }
}

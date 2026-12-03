package com.sentinel.console

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader

object SentinelRingRenderer {

    /**
     * Renders an Apple iOS-inspired glowing circular progress ring onto a crisp ARGB Bitmap.
     * Kept at 180x180 px (~129 KB) for razor-sharp rendering while staying far under Binder IPC limits.
     */
    fun renderCircularRing(
        progress: Float,
        startColor: Int,
        endColor: Int,
        trackColor: Int = Color.parseColor("#1A2336"),
        sizePx: Int = 180,
        strokePx: Float = 15f
    ): Bitmap {
        val clamped = progress.coerceIn(0f, 1f)
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        val pad = strokePx + 6f
        val rect = RectF(pad, pad, sizePx - pad, sizePx - pad)

        // Recessed Dark Track
        val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokePx
            color = trackColor
            strokeCap = Paint.Cap.ROUND
        }
        canvas.drawArc(rect, 0f, 360f, false, trackPaint)

        if (clamped > 0.005f) {
            val sweep = 360f * clamped

            // Soft Ambient Outer Glow
            val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = strokePx + 4f
                color = startColor
                alpha = 95
                strokeCap = Paint.Cap.ROUND
                maskFilter = BlurMaskFilter(8f, BlurMaskFilter.Blur.NORMAL)
            }
            canvas.drawArc(rect, -90f, sweep, false, glowPaint)

            // Crisp Gradient Progress Arc
            val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = strokePx
                strokeCap = Paint.Cap.ROUND
                shader = LinearGradient(
                    0f, 0f, sizePx.toFloat(), sizePx.toFloat(),
                    startColor, endColor, Shader.TileMode.CLAMP
                )
            }
            canvas.drawArc(rect, -90f, sweep, false, arcPaint)
        }

        return bmp
    }

    /**
     * Renders a sleek rounded Apple-style capsule progress bar with soft internal glow.
     */
    fun renderCapsuleBar(
        progress: Float,
        startColor: Int,
        endColor: Int,
        trackColor: Int = Color.parseColor("#161F31"),
        widthPx: Int = 320,
        heightPx: Int = 22
    ): Bitmap {
        val clamped = progress.coerceIn(0f, 1f)
        val bmp = Bitmap.createBitmap(widthPx, heightPx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        val radius = heightPx / 2f
        val fullRect = RectF(1f, 1f, widthPx - 1f, heightPx - 1f)

        val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = trackColor
        }
        canvas.drawRoundRect(fullRect, radius, radius, trackPaint)

        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.5f
            color = Color.parseColor("#25344F")
        }
        canvas.drawRoundRect(fullRect, radius, radius, borderPaint)

        if (clamped > 0.01f) {
            val fillWidth = (widthPx * clamped).coerceAtLeast(heightPx.toFloat())
            val fillRect = RectF(1.5f, 1.5f, fillWidth - 1.5f, heightPx - 1.5f)
            val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                shader = LinearGradient(
                    0f, 0f, fillWidth, 0f,
                    startColor, endColor, Shader.TileMode.CLAMP
                )
            }
            canvas.drawRoundRect(fillRect, radius, radius, fillPaint)
        }

        return bmp
    }

    /**
     * Renders a crisp glowing live status indicator dot.
     */
    fun renderStatusDot(color: Int, sizePx: Int = 24): Bitmap {
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val c = sizePx / 2f

        val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            alpha = 85
            maskFilter = BlurMaskFilter(4f, BlurMaskFilter.Blur.NORMAL)
        }
        canvas.drawCircle(c, c, sizePx * 0.36f, halo)

        val core = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
        }
        canvas.drawCircle(c, c, sizePx * 0.26f, core)

        return bmp
    }
}

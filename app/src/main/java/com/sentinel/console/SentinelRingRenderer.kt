package com.sentinel.console

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import kotlin.math.cos
import kotlin.math.sin

object SentinelRingRenderer {

    /**
     * Renders an artistic monochrome watch-dial precision ring with a smoked dark frosted halo,
     * subtle 60-tick perimeter scale, and a crisp silver-to-white progress arc.
     */
    fun renderCircularRing(
        progress: Float,
        startColor: Int = Color.parseColor("#A1A1AA"),
        endColor: Int = Color.parseColor("#FFFFFF"),
        trackColor: Int = Color.parseColor("#24FFFFFF"),
        sizePx: Int = 200,
        strokePx: Float = 11f,
        isDimmed: Boolean = false
    ): Bitmap {
        val clamped = progress.coerceIn(0f, 1f)
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)

        val cx = sizePx / 2f
        val cy = sizePx / 2f
        val outerRadius = (sizePx / 2f) - 10f
        val ringRadius = outerRadius - 10f
        val rect = RectF(cx - ringRadius, cy - ringRadius, cx + ringRadius, cy + ringRadius)

        // 1. Smoked frosted radial center depth (keeps inner white typography crisp over any wallpaper)
        val smokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                cx, cy, outerRadius,
                intArrayOf(
                    Color.parseColor("#66000000"),
                    Color.parseColor("#38000000"),
                    Color.TRANSPARENT
                ),
                floatArrayOf(0f, 0.78f, 1f),
                Shader.TileMode.CLAMP
            )
        }
        canvas.drawCircle(cx, cy, outerRadius, smokePaint)

        // 2. Subtle artistic 60-tick chronograph precision dial
        val minorTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor(if (isDimmed) "#16FFFFFF" else "#26FFFFFF")
            strokeWidth = 1.4f
            strokeCap = Paint.Cap.ROUND
        }
        val majorTickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor(if (isDimmed) "#24FFFFFF" else "#48FFFFFF")
            strokeWidth = 2.0f
            strokeCap = Paint.Cap.ROUND
        }
        for (i in 0 until 60) {
            val angleRad = Math.toRadians((i * 6.0) - 90.0)
            val isMajor = (i % 5 == 0)
            val rOuter = outerRadius - 1f
            val rInner = rOuter - (if (isMajor) 5.5f else 3.0f)
            val x1 = cx + (cos(angleRad) * rInner).toFloat()
            val y1 = cy + (sin(angleRad) * rInner).toFloat()
            val x2 = cx + (cos(angleRad) * rOuter).toFloat()
            val y2 = cy + (sin(angleRad) * rOuter).toFloat()
            canvas.drawLine(x1, y1, x2, y2, if (isMajor) majorTickPaint else minorTickPaint)
        }

        // 3. Recessed graphite track
        val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = strokePx
            color = trackColor
            strokeCap = Paint.Cap.ROUND
        }
        canvas.drawArc(rect, 0f, 360f, false, trackPaint)

        // 4. Crisp dual-tone monochrome progress arc with subtle frosted glow
        if (clamped > 0.005f) {
            val sweep = 360f * clamped

            val glowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = strokePx + 5f
                color = endColor
                alpha = if (isDimmed) 28 else 62
                strokeCap = Paint.Cap.ROUND
                maskFilter = BlurMaskFilter(9f, BlurMaskFilter.Blur.NORMAL)
            }
            canvas.drawArc(rect, -90f, sweep, false, glowPaint)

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

            // Pinpoint luminous white tip dot at leading edge of arc
            if (!isDimmed && clamped < 0.995f) {
                val tipRad = Math.toRadians(-90.0 + sweep)
                val tx = cx + (cos(tipRad) * ringRadius).toFloat()
                val ty = cy + (sin(tipRad) * ringRadius).toFloat()
                val tipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                }
                canvas.drawCircle(tx, ty, strokePx * 0.38f, tipPaint)
            }
        }

        return bmp
    }

    /**
     * Renders an ultra-minimal monochrome frosted capsule progress bar.
     */
    fun renderCapsuleBar(
        progress: Float,
        startColor: Int = Color.parseColor("#A1A1AA"),
        endColor: Int = Color.parseColor("#FFFFFF"),
        trackColor: Int = Color.parseColor("#20FFFFFF"),
        widthPx: Int = 320,
        heightPx: Int = 18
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
            strokeWidth = 1.2f
            color = Color.parseColor("#2AFFFFFF")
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
     * Renders a sleek monochrome status indicator dot (solid white = live, hollow/dim = standby/offline).
     */
    fun renderStatusDot(isLive: Boolean, isAlert: Boolean = false, sizePx: Int = 24): Bitmap {
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val c = sizePx / 2f

        when {
            isAlert -> {
                val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = 2.5f
                    color = Color.WHITE
                }
                canvas.drawCircle(c, c, sizePx * 0.36f, ring)
                val core = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                }
                canvas.drawCircle(c, c, sizePx * 0.17f, core)
            }
            isLive -> {
                val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    alpha = 80
                    maskFilter = BlurMaskFilter(4f, BlurMaskFilter.Blur.NORMAL)
                }
                canvas.drawCircle(c, c, sizePx * 0.36f, halo)
                val core = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                }
                canvas.drawCircle(c, c, sizePx * 0.24f, core)
            }
            else -> {
                val dim = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    style = Paint.Style.STROKE
                    strokeWidth = 2.2f
                    color = Color.parseColor("#66FFFFFF")
                }
                canvas.drawCircle(c, c, sizePx * 0.24f, dim)
            }
        }

        return bmp
    }
}

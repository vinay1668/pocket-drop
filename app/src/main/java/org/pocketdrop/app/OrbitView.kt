package org.pocketdrop.app

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.SystemClock
import android.view.View
import kotlin.math.cos
import kotlin.math.sin

internal class OrbitView(context: Context) : View(context) {
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG)
    private var animate = false
    private var pulse = 0L
    var available = false
        set(value) { field = value; invalidate() }

    fun motion(enabled: Boolean) {
        animate = enabled && ValueAnimator.areAnimatorsEnabled()
        invalidate()
    }
    fun celebrate() { pulse = SystemClock.elapsedRealtime(); invalidate() }

    override fun onDraw(c: Canvas) {
        val scale = minOf(width / 300f, height / 170f)
        c.save()
        c.translate(width / 2f, height / 2f)
        c.scale(scale, scale)
        val now = SystemClock.elapsedRealtime()
        val time = if (animate) now % 5000L / 5000f * 6.283185f else 0f
        pen.style = Paint.Style.STROKE
        pen.strokeWidth = 1f
        for (radius in floatArrayOf(49f, 72f, 96f)) {
            pen.color = 0xFF30405A.toInt()
            c.drawOval(-radius * 1.32f, -radius * .61f, radius * 1.32f, radius * .61f, pen)
        }
        pen.style = Paint.Style.FILL
        for (i in 0..2) {
            val a = time + i * 2.094f
            val radius = 62 + i * 15f
            pen.color = if (i % 2 == 0) 0xFFA7F2D3.toInt() else 0xFFB5B9FD.toInt()
            c.drawCircle(cos(a) * radius * 1.32f, sin(a) * radius * .61f, 3.5f, pen)
        }
        val beat = if (animate) sin(time * 2) else 0f
        c.translate(0f, -2f * beat)
        pen.color = if (available) 0xFFA7F2D3.toInt() else 0xFFB5B9FD.toInt()
        c.drawRoundRect(-24f, -36f, 24f, 36f, 12f, 12f, pen)
        pen.color = 0xFF142132.toInt()
        c.drawRoundRect(-19f, -30f, 19f, 27f, 7f, 7f, pen)
        pen.color = 0xFFA7F2D3.toInt()
        c.drawCircle(0f, 31.5f, 2f, pen)
        pen.strokeWidth = 3f
        pen.strokeCap = Paint.Cap.ROUND
        c.drawLine(-8f,-5f,0f,-13f,pen)
        c.drawLine(0f,-13f,8f,-5f,pen)
        c.drawLine(0f,-13f,0f,9f,pen)
        val p = (now - pulse) / 800f
        if (animate && pulse != 0L && p < 1f) {
            pen.style = Paint.Style.STROKE
            pen.color = (0x00A7F2D3 or ((160 * (1 - p)).toInt() shl 24))
            c.drawCircle(0f, 0f, 35f + p * 90f, pen)
        }
        c.restore()
        if (animate && isShown) postInvalidateDelayed(33)
    }
}

package io.github.cherycontrol

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * 圆环温度旋钮。
 *
 * 拖动圆点或沿圆弧滑动即可调温；与温度数值、底部滑杆、快捷胶囊三方联动。
 * 只做 **1℃ 步进**：车控协议的 temperature 参数是整数摄氏度，硬做 0.5℃ 只会出现
 * 「界面变了、车没变」的假状态，所以这里不做 0.5。
 */
class TemperatureDial(context: Context) : View(context) {

    /** 温度变化回调（用户拖动时触发）。 */
    var onChanged: ((Int) -> Unit)? = null

    var minValue = 16
        private set
    var maxValue = 30
        private set

    var value = 24
        set(v) {
            val c = v.coerceIn(minValue, maxValue)
            if (c != field) { field = c; invalidate() }
        }

    var accent = 0xFF3B7BFF.toInt()
        set(v) { field = v; arc.color = v; knob.color = v; invalidate() }
    var trackColor = 0xFFEDEFF3.toInt()
        set(v) { field = v; track.color = v; invalidate() }
    var valueColor = 0xFF101114.toInt()
        set(v) { field = v; valuePaint.color = v; invalidate() }
    var unitColor = 0xFF9AA0A6.toInt()
        set(v) { field = v; unitPaint.color = v; invalidate() }

    private val stroke = dp(11f)
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeWidth = stroke; color = trackColor }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeWidth = stroke; color = accent }
    private val knob = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
    private val knobRing = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(3f); color = 0xFFFFFFFF.toInt() }
    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = valueColor; textAlign = Paint.Align.CENTER; typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD) }
    private val unitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = unitColor; textAlign = Paint.Align.CENTER }
    private val rect = RectF()

    private val startAngle = 135f
    private val sweep = 270f

    private fun dp(v: Float) = v * resources.displayMetrics.density

    private fun angleFor(v: Int) = startAngle + (v - minValue).toFloat() / (maxValue - minValue) * sweep

    private fun valueFor(angle: Float): Int {
        var a = angle
        while (a < startAngle) a += 360f
        while (a > startAngle + 360f) a -= 360f
        val t = ((a - startAngle) / sweep).coerceIn(0f, 1f)
        return (minValue + t * (maxValue - minValue)).roundToInt()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val size = resolveSize(dp(150f).toInt(), widthMeasureSpec)
        setMeasuredDimension(size, size)
    }

    override fun onDraw(canvas: Canvas) {
        val pad = stroke / 2 + dp(4f)
        rect.set(pad, pad, width - pad, height - pad)
        canvas.drawArc(rect, startAngle, sweep, false, track)
        val t = (value - minValue).toFloat() / (maxValue - minValue)
        if (t > 0f) canvas.drawArc(rect, startAngle, sweep * t, false, arc)

        val rad = Math.toRadians(angleFor(value).toDouble())
        val cx = rect.centerX()
        val cy = rect.centerY()
        val r = rect.width() / 2f
        val kx = cx + (r * cos(rad)).toFloat()
        val ky = cy + (r * sin(rad)).toFloat()
        canvas.drawCircle(kx, ky, stroke * 0.95f, knob)
        canvas.drawCircle(kx, ky, stroke * 0.95f, knobRing)

        valuePaint.textSize = dp(34f)
        unitPaint.textSize = dp(12f)
        canvas.drawText(value.toString(), cx, cy + dp(6f), valuePaint)
        canvas.drawText("℃", cx, cy + dp(24f), unitPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val cx = width / 2f
                val cy = height / 2f
                var deg = Math.toDegrees(atan2((event.y - cy).toDouble(), (event.x - cx).toDouble())).toFloat()
                if (deg < 0f) deg += 360f
                val v = valueFor(deg)
                if (v != value) { value = v; onChanged?.invoke(v) }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (event.actionMasked == MotionEvent.ACTION_UP) performClick()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean { super.performClick(); return true }
}

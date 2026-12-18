package io.github.cherycontrol

import android.animation.ObjectAnimator
import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import org.json.JSONObject

/**
 * 爱车页「蓝牙钥匙」徽标。
 *
 * 规格全部取自解析包（hajirui）：
 *  · 位置：车辆名称右侧（原实现放在右上角，已按解析包改到车名行）
 *  · 图标：蓝牙字形，路径数据与 res/drawable/widget_ic_ble_badge_*.xml 完全一致
 *  · 形态：30dp 圆形底 + 17dp 字形；连接中字形缩为 14dp 并旋转（解析包 bu4 的做法）
 *  · 五态：未开通 / 未连接 / 连接中 / 已连接 / 连接失败
 *  · 无障碍文案逐字对齐解析包 lt 枚举：蓝牙钥匙，未开通 / 蓝牙钥匙，未连接，点按连接 /
 *    蓝牙钥匙，连接中 / 蓝牙钥匙，已连接 / 蓝牙钥匙，连接失败，点按查看
 */
internal class HomeKey(private val activity: Activity) {

    private enum class KeyState(val desc: String) {
        Unactivated("蓝牙钥匙，未开通"),
        Disconnected("蓝牙钥匙，未连接，点按连接"),
        Connecting("蓝牙钥匙，连接中"),
        Connected("蓝牙钥匙，已连接"),
        Failed("蓝牙钥匙，连接失败，点按查看")
    }

    private var car: JSONObject? = null
    private var name: String = ""
    private var account: String = ""
    private var ui: UiKit? = null
    private var badge: FrameLayout? = null
    private var glyph: ImageView? = null
    private var spin: ObjectAnimator? = null

    private val ticker = Handler(Looper.getMainLooper())
    private val refresh = object : Runnable {
        override fun run() {
            render()
            ticker.postDelayed(this, 900)
        }
    }

    fun resume() {
        ticker.removeCallbacks(refresh)
        ticker.post(refresh)
    }

    fun pause() {
        ticker.removeCallbacks(refresh)
        stopSpin()
    }

    fun select(car: JSONObject?, name: String, account: String) {
        this.car = car
        this.name = name
        this.account = account
        render()
    }

    /** 在车辆名称右侧挂上蓝牙徽标。host 为车名所在的那一行。 */
    fun addTo(host: LinearLayout, ui: UiKit, enabled: Boolean) {
        this.ui = ui
        val circle = ui.dp(20)
        val frame = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(ui.dp(24), ui.dp(24))
            isClickable = true
            isFocusable = true
            isEnabled = enabled
            alpha = if (enabled) 1f else 0.45f
            setOnClickListener { open() }
        }
        val icon = ImageView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(circle, circle, Gravity.CENTER)
            setImageResource(R.drawable.ic_ble_badge)
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        frame.addView(icon)
        badge = frame
        glyph = icon
        host.addView(frame)
        host.addView(View(activity).apply { layoutParams = LinearLayout.LayoutParams(ui.dp(2), 1) })
        render()
    }

    private fun render() {
        val ui = ui ?: return
        val frame = badge ?: return
        val icon = glyph ?: return
        val vin = car?.optString("vin").orEmpty()
        val state = stateFor(vin)
        frame.contentDescription = state.desc
        frame.isClickable = vin.isNotBlank()
        val tint = when (state) {
            KeyState.Unactivated -> ui.secondary
            KeyState.Disconnected -> ui.mint
            KeyState.Connecting -> ui.orange
            KeyState.Connected -> ui.ready
            KeyState.Failed -> ui.red
        }
        val disc = ui.shape(tint, 99).apply { alpha = 34 }
        frame.background = disc
        icon.setColorFilter(tint)
        val target = ui.dp(if (state == KeyState.Connecting) 14 else 17)
        val lp = icon.layoutParams as FrameLayout.LayoutParams
        if (lp.width != target || lp.height != target) {
            lp.width = target
            lp.height = target
            icon.layoutParams = lp
        }
        if (state == KeyState.Connecting) startSpin() else stopSpin()
    }

    private fun stateFor(vin: String): KeyState {
        if (vin.isBlank()) return KeyState.Unactivated
        val owner = account.ifBlank { "?" }
        if (!BleKeyForegroundService.canRestore(activity, owner, vin)) return KeyState.Unactivated
        val live = BleKeyForegroundService.isRunning &&
            BleKeyForegroundService.liveVin == vin &&
            BleKeyForegroundService.liveAccount == owner
        if (live && BleKeyForegroundService.liveStepVerified) return KeyState.Connected
        if (!BleKeyForegroundService.radioEnabled(activity)) return KeyState.Failed
        if (live) return KeyState.Connecting
        return KeyState.Disconnected
    }

    /** 解析包语义：未连接时「点按连接」；其余状态点按进入钥匙面板。 */
    private fun open() {
        val vin = car?.optString("vin").orEmpty()
        if (vin.isBlank()) return
        val state = stateFor(vin)
        if (state == KeyState.Disconnected || state == KeyState.Connecting) {
            runCatching { BleKeyForegroundService.startKeepAlive(activity) }
        }
        activity.startActivity(
            Intent(activity, BluetoothKeyActivity::class.java)
                .putExtra("vin", vin)
                .putExtra("name", name)
        )
    }

    private fun startSpin() {
        if (spin != null) return
        val icon = glyph ?: return
        spin = ObjectAnimator.ofFloat(icon, View.ROTATION, 0f, 360f).apply {
            duration = 900
            repeatCount = ObjectAnimator.INFINITE
            interpolator = LinearInterpolator()
            start()
        }
    }

    private fun stopSpin() {
        spin?.cancel()
        spin = null
        glyph?.rotation = 0f
    }
}

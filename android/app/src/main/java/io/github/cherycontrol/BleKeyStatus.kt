package io.github.cherycontrol

import android.content.Context
import org.json.JSONObject

/**
 * 蓝牙钥匙的统一状态与入口。
 *
 * 状态全部来自 [BleKeyForegroundService] 的公开字段，不猜测「是否已开通」：
 * 只有真正握手成功（sessionVerified）才算可用，避免界面上出现假的「已连接」。
 */
object BleKeyStatus {

    data class Snapshot(val title: String, val detail: String, val ready: Boolean)

    /** 该车当前的钥匙连接状态。 */
    fun of(context: Context, vin: String?): Snapshot {
        if (vin.isNullOrBlank()) return Snapshot("未选择车辆", "先绑定车辆后再开通钥匙", false)
        if (!BleKeyForegroundService.hasPermissions(context))
            return Snapshot("需要蓝牙权限", "点击授权后即可连接车辆", false)
        if (!BleKeyForegroundService.radioEnabled(context))
            return Snapshot("蓝牙未开启", "开启手机蓝牙后自动连接", false)
        if (BleKeyForegroundService.isRunning && BleKeyForegroundService.liveVin == vin) {
            if (BleKeyForegroundService.isSessionReadyForVin(vin))
                return Snapshot("已连接 · 可蓝牙控车", "靠近自动解锁 / 远离自动上锁", true)
            if (BleKeyForegroundService.liveReconnectWaiting)
                return Snapshot("已断开 · 等待重连", "靠近车辆会自动重连", false)
            if (BleKeyForegroundService.liveStepVerified)
                return Snapshot("已认证 · 正在连接", "保持 App 在前台等待完成握手", false)
            return Snapshot("正在连接…", "请靠近车辆并保持蓝牙开启", false)
        }
        return Snapshot("未连接", "点击进入钥匙页连接或开通", false)
    }

    /** 车辆页 / 我的页共用的副标题。 */
    fun subtitle(context: Context, vin: String?): String {
        val snapshot = of(context, vin)
        return if (snapshot.ready) snapshot.title else snapshot.title + " · " + snapshot.detail
    }

    /** 打开蓝牙钥匙操作页（已装在清单里，内部自行读取账号与车辆）。 */
    fun open(context: Context, vin: String?, name: String) {
        if (vin.isNullOrBlank()) return
        runCatching {
            context.startActivity(android.content.Intent(context, BluetoothKeyActivity::class.java)
                .putExtra("vin", vin)
                .putExtra("name", name)
                .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    fun open(context: Context, car: JSONObject?, name: String) =
        open(context, car?.optString("vin"), name.ifBlank { "当前车辆" })
}

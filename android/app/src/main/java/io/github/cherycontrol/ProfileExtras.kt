package io.github.cherycontrol

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.LinearLayout
import android.widget.Toast
import org.json.JSONObject
import java.io.File

/**
 * 「我的」页里对齐参考 App（com.inkedus.hajirui）的「数据与诊断 / 关于」两块。
 * 全部是本地真实能力，不依赖任何第三方后端：
 * - 诊断日志：DiagnosticLog 落盘的脱敏导出 → 复制到剪贴板
 * - 登录态：奇瑞账号的 session JSON 复制 / 粘贴导入后立即 restore
 * - 关于：版本号、签名证书说明、数据流向说明
 */
object ProfileExtras {

    /** 复制脱敏日志：导出到缓存文件后读文本进剪贴板（超长截断，避免撑爆 Binder）。 */
    fun copyRedactedLog(activity: Activity) {
        val log = DiagnosticLog.current
        if (log == null) {
            Toast.makeText(activity, "诊断日志尚未初始化，请重启应用后再试", Toast.LENGTH_SHORT).show()
            return
        }
        runCatching {
            val file = File(activity.cacheDir, "diagnostics-redacted.txt")
            log.export(file, true)
            val text = file.readText().take(600_000)
            if (text.isBlank()) return@runCatching "日志为空，先开关一次车控或刷新车况再试"
            val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("cherylink-diagnostics", text))
            "已复制脱敏日志（${text.length / 1024} KiB）"
        }.fold(
            onSuccess = { msg ->
                // 返回字符串既可能是错误提示也可能是成功提示，统一提示一次
                Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
            },
            onFailure = { Toast.makeText(activity, "复制失败：${it.message ?: it.javaClass.simpleName}", Toast.LENGTH_LONG).show() }
        )
    }

    /** 清空本地诊断日志，返回是否成功。 */
    fun clearLog(activity: Activity): String {
        val log = DiagnosticLog.current ?: return "诊断日志尚未初始化"
        runCatching { log.clear() }.onFailure { return "清空失败：${it.message ?: it.javaClass.simpleName}" }
        return "已清空本地日志"
    }

    fun logStatus(): String = DiagnosticLog.current?.status() ?: "诊断日志尚未初始化"

    /** 导出登录态：把当前会话 JSON 复制到剪贴板（含 token，提示用户不要外发）。 */
    fun exportSession(activity: Activity, provider: String) {
        if (provider != "chery") {
            Toast.makeText(activity, "当前协议仅支持奇瑞汽车账号的登录态导出", Toast.LENGTH_SHORT).show()
            return
        }
        val session = SecureStore(activity).read("session")
        if (session.isNullOrBlank()) {
            Toast.makeText(activity, "当前没有可导出的登录态，请先登录", Toast.LENGTH_SHORT).show()
            return
        }
        runCatching {
            val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("cherylink-session", session))
        }.fold(
            onSuccess = { Toast.makeText(activity, "登录态已复制，注意其中含凭证，请勿外发", Toast.LENGTH_LONG).show() },
            onFailure = { Toast.makeText(activity, "复制失败：${it.message ?: it.javaClass.simpleName}", Toast.LENGTH_LONG).show() }
        )
    }

    /**
     * 导入登录态：从剪贴板读取 JSON → 校验结构 → 写回安全存储 → restore 会话。
     * 返回提示文案；成功时 [onRestored] 会被调用，由调用方刷新界面。
     */
    fun importSession(activity: Activity, provider: String, onRestored: () -> Unit): String {
        if (provider != "chery") return "当前协议仅支持奇瑞汽车账号的登录态导入"
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val raw = clipboard.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(activity)?.toString()
        if (raw.isNullOrBlank()) return "剪贴板里没有内容，先复制登录态 JSON"
        val json = runCatching { JSONObject(raw.trim()) }.getOrNull()
            ?: return "剪贴板内容不是合法 JSON"
        val hasToken = json.optString("accessToken").isNotBlank() ||
            json.optString("access_token").isNotBlank() ||
            json.optString("token").isNotBlank()
        if (!hasToken) return "JSON 里缺少 accessToken，不是本应用的登录态"
        runCatching { SecureStore(activity).write("session", json.toString()) }
            .onFailure { return "写入失败：${it.message ?: it.javaClass.simpleName}" }
        val restored = runCatching { VehicleProviders.service(activity, provider).restore() }.getOrDefault(false)
        if (!restored) return "已写入登录态，但会话恢复失败：可能已过期，请重新登录"
        onRestored()
        return "登录态已导入并恢复会话"
    }

    /** 数据与诊断：日志状态 + 复制脱敏日志 + 清空日志。 */
    fun logDialog(activity: Activity, ui: UiKit) {
        val host = ui.column().apply {setPadding(ui.dp(18),ui.dp(6),ui.dp(18),0)}
        ui.label(host,logStatus(),12f,ui.secondary)
        ui.space(host,10)
        val card = ui.panel(0,ui.card,16)
        card.addView(ui.listRow("复制脱敏日志","设备型号 · 版本 · 连接状态，已脱敏",R.drawable.ic_info) {
            Toast.makeText(activity,copyRedactedLog(activity),Toast.LENGTH_SHORT).show()
        })
        ui.line(card,52)
        card.addView(ui.listRow("清空日志","删除本机已记录的诊断日志",R.drawable.ic_close) {
            Toast.makeText(activity,clearLog(activity),Toast.LENGTH_SHORT).show()
        })
        host.addView(card)
        android.app.AlertDialog.Builder(activity).setTitle("诊断模式与日志").setView(host)
            .setPositiveButton("关闭",null).show()
    }

    /** 数据与诊断：导出 / 导入登录态（会话备份）。 */
    fun sessionDialog(activity: Activity, ui: UiKit, provider: String, onRestored: () -> Unit) {
        val host = ui.column().apply {setPadding(ui.dp(18),ui.dp(6),ui.dp(18),0)}
        val supported = provider == "chery"
        ui.label(host,
            if (supported) "导出后可在重装应用、换机时直接恢复，无需重新输入验证码。登录态包含账号凭证，请勿发给他人。"
            else "当前协议（${provider}）的登录态暂不支持导出。",12f,ui.secondary)
        ui.space(host,10)
        val card = ui.panel(0,ui.card,16)
        card.addView(ui.listRow("导出登录态",if (supported) "复制到剪贴板" else "当前协议不可用",R.drawable.ic_download,supported) {
            exportSession(activity,provider)
        })
        ui.line(card,52)
        card.addView(ui.listRow("导入登录态",if (supported) "从剪贴板恢复会话" else "当前协议不可用",R.drawable.ic_lock,supported) {
            Toast.makeText(activity,importSession(activity,provider,onRestored),Toast.LENGTH_LONG).show()
        })
        host.addView(card)
        android.app.AlertDialog.Builder(activity).setTitle("导出 / 导入登录态").setView(host)
            .setPositiveButton("关闭",null).show()
    }

    /** 关于：版本、签名、隐私说明（纯本地，不联网）。 */
    fun aboutDialog(activity: Activity, ui: UiKit, versionName: String, versionCode: Long) {
        val host = ui.column().apply {setPadding(ui.dp(18),ui.dp(6),ui.dp(18),0)}
        ui.label(host,"奇瑞车控 $versionName（$versionCode）",15f,ui.white,true)
        ui.space(host,8)
        ui.label(host,
            "第三方车控客户端，车控指令直连奇瑞官方接口，不经过任何中间服务器。\n\n" +
            "· 提醒与小组件在本机判定，数据不上传\n" +
            "· 蓝牙钥匙走官方数字钥匙云，密钥存于系统 Keystore\n" +
            "· 诊断日志仅保存在本机，可随时清空\n" +
            "· 登录态保存在应用私有目录，导出功能由你主动触发",12f,ui.secondary)
        host.addView(LinearLayout(activity).apply {minimumHeight=ui.dp(12)})
        android.app.AlertDialog.Builder(activity).setTitle("关于本应用").setView(host)
            .setPositiveButton("知道了",null).show()
    }
}

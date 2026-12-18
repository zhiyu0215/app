package io.github.cherycontrol

import android.app.Activity
import android.app.Dialog
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 消息与提醒。
 * 接口与字段完全取自解析包：
 *  - 系统消息 MessageApi：GET web/message/inbox/pagingToC?pageNo=&pageSize=100&messageTypeCode=SYSTEM_MESSAGE
 *    字段 id/title/content/url/sendTime/status/level/icon/receiverId/messageTypeCode/senderType
 *  - 哨兵提醒 SentryMessageApi：GET web/chery/car-service/tsp-message/list?
 *    messageTypeCode=14,15,996,997&isSetRead=&pageNo=&pageSize=40
 *    字段 id/title/content/url/status/sendTime/pageParameter/senderCode/senderName/avatarUrl/icon/messageTypeCode/unread
 *  - 未读数：GET web/chery/car-service/tsp-message/getUnread
 */
internal class MessageCenterActivity : Activity() {
    private val ui by lazy { UiKit(this) }
    private var service: io.github.cherycontrol.VehicleGateway? = null
    private var vin = ""
    private var carName = ""
    private var provider = "chery"
    private var tab = "system"
    private var records = JSONArray()
    private var total = 0
    private var pageNo = 1
    private var loading = false
    private var error: String? = null
    private var unread = -1
    private var generation = 0
    private var headBox: LinearLayout? = null
    private var bodyBox: LinearLayout? = null

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        vin = intent.getStringExtra("vin").orEmpty()
        carName = intent.getStringExtra("name").orEmpty()
        provider = intent.getStringExtra("provider") ?: "chery"
        service = VehicleProviders.service(this, provider)
        val shell = ui.column()
        shell.setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(28))
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(if (ui.light) 0xFFF3F5F9.toInt() else 0xFF0B1120.toInt())
            addView(shell, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        setContentView(scroll)
        ui.fitSystemBars(this, scroll)
        val head = ui.column()
        val body = ui.column()
        headBox = head
        bodyBox = body
        shell.addView(head)
        shell.addView(body)
        render()
        load(true)
        loadUnread()
    }

    private fun render() {
        val head = headBox ?: return
        val body = bodyBox ?: return
        head.removeAllViews()
        body.removeAllViews()

        val row = ui.row()
        row.addView(ui.iconButton(R.drawable.ic_back, "返回") { finish() })
        ui.gap(row, 10)
        val titles = ui.column()
        ui.label(titles, "消息与提醒", 20f, ui.white, true)
        ui.label(titles, if (carName.isBlank()) "奇瑞官方消息" else "$carName · 奇瑞官方消息", 12f, ui.secondary)
        ui.weighted(row, titles)
        if (unread > 0) row.addView(pill("$unread 条未读", ui.orange))
        head.addView(row)
        ui.space(head, 14)

        val tabs = ui.row()
        tabs.addView(pill("系统消息", if (tab == "system") ui.mint else ui.secondary).apply {
            setOnClickListener { switchTo("system") }
        })
        ui.gap(tabs, 8)
        tabs.addView(pill("哨兵提醒", if (tab == "sentry") ui.mint else ui.secondary).apply {
            setOnClickListener { switchTo("sentry") }
        })
        head.addView(tabs)
        ui.space(body, 12)

        if (loading && records.length() == 0) {
            ui.label(body, "正在读取消息…", 14f, ui.secondary)
            return
        }
        val problem = error
        if (problem != null) {
            val card = card()
            ui.label(card, "读取失败", 15f, ui.red, true)
            ui.space(card, 6)
            ui.label(card, problem, 13f, ui.secondary)
            ui.space(card, 10)
            ui.label(card, "点按重试", 13f, ui.mint, true).apply { ui.interactive(this) { load(true) } }
            body.addView(card)
            return
        }
        if (records.length() == 0) {
            val card = card()
            ui.label(card, if (tab == "system") "暂无系统消息" else "哨兵消息列表为空", 14f, ui.secondary)
            ui.space(card, 4)
            ui.label(card, "车辆产生的官方报警会出现在这里", 12f, ui.secondary)
            body.addView(card)
            return
        }
        for (i in 0 until records.length()) {
            body.addView(item(records.optJSONObject(i) ?: JSONObject()))
            ui.space(body, 8)
        }
        if (records.length() < total) {
            val more = card()
            val label = ui.text(if (loading) "加载中…" else "加载更多", 14f, ui.mint, true)
            label.gravity = Gravity.CENTER
            more.addView(label)
            ui.interactive(more, !loading) { load(false) }
            body.addView(more)
        }
    }

    private fun pill(value: String, tint: Int): TextView {
        val view = ui.text(value, 11f, tint, true)
        view.setPadding(ui.dp(10), ui.dp(5), ui.dp(10), ui.dp(5))
        view.background = ui.shape(withAlpha(tint, 0.16f), 99)
        return view
    }

    private fun switchTo(next: String) {
        if (tab == next) return
        tab = next
        records = JSONArray()
        total = 0
        pageNo = 1
        error = null
        render()
        load(true)
    }

    private fun loadUnread() {
        val gen = generation
        val svc = service ?: return
        if (vin.isBlank()) return
        VehicleExecution.executor.execute {
            try {
                svc.restore()
                val value = (svc.readData("messages", vin, JSONObject().put("type", "unread")) as? JSONObject)?.optInt("unread", 0) ?: 0
                runOnUiThread { if (gen == generation) { unread = value; render() } }
            } catch (_: Throwable) {
            }
        }
    }

    private fun load(reset: Boolean) {
        if (loading) return
        val svc = service ?: return
        if (vin.isBlank()) {
            error = "请先选择车辆"
            render()
            return
        }
        if (reset) {
            pageNo = 1
            records = JSONArray()
            total = 0
        }
        loading = true
        error = null
        render()
        val gen = generation
        val page = pageNo
        val kind = tab
        VehicleExecution.executor.execute {
            try {
                svc.restore()
                val params = JSONObject().put("type", kind).put("pageNo", page)
                if (kind == "system") params.put("pageSize", 100)
                val data = (svc.readData("messages", vin, params) as? JSONObject) ?: JSONObject()
                val rows = data.optJSONArray("data") ?: data.optJSONArray("rows") ?: JSONArray()
                val all = data.optInt("total", rows.length())
                runOnUiThread {
                    if (gen != generation) return@runOnUiThread
                    loading = false
                    if (page == 1) records = JSONArray()
                    for (i in 0 until rows.length()) records.put(rows.optJSONObject(i) ?: JSONObject())
                    total = all
                    pageNo = page + 1
                    render()
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    if (gen != generation) return@runOnUiThread
                    loading = false
                    error = t.message?.takeIf { it.isNotBlank() } ?: "消息读取失败"
                    render()
                }
            }
        }
    }

    private fun item(record: JSONObject): LinearLayout {
        val card = card()
        val title = record.optString("title").ifBlank { "车辆提醒" }
        val time = prettyTime(record.optString("sendTime"))
        val head = ui.row()
        val name = ui.text(title, 15f, ui.white, true)
        name.maxLines = 2
        head.addView(name, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (time.isNotBlank()) {
            ui.gap(head, 8)
            head.addView(ui.text(time, 11f, ui.secondary))
        }
        card.addView(head)
        val content = record.optString("content").ifBlank { record.optString("pageParameter") }
        if (content.isNotBlank()) {
            ui.space(card, 6)
            val text = ui.text(content, 13f, ui.secondary)
            text.maxLines = 3
            card.addView(text)
        }
        val sender = record.optString("senderName")
        if (sender.isNotBlank()) {
            ui.space(card, 6)
            card.addView(ui.text("来自 $sender", 11f, ui.secondary))
        }
        ui.interactive(card) { detail(record) }
        return card
    }

    private fun detail(record: JSONObject) {
        val dialog = Dialog(this)
        val shell = ui.column()
        shell.setPadding(ui.dp(18), ui.dp(18), ui.dp(18), ui.dp(18))
        shell.background = ui.shape(if (ui.light) Color.WHITE else 0xFF141C2B.toInt(), 20)
        val scroll = ScrollView(this)
        scroll.addView(shell)
        val title = record.optString("title").ifBlank { "车辆提醒" }
        ui.label(shell, title, 17f, ui.white, true)
        ui.space(shell, 6)
        val time = prettyTime(record.optString("sendTime"))
        if (time.isNotBlank()) ui.label(shell, time, 12f, ui.secondary)
        ui.space(shell, 12)
        val content = record.optString("content").ifBlank { record.optString("pageParameter") }
        if (content.isNotBlank()) ui.label(shell, content, 14f, ui.white)
        val sender = record.optString("senderName").ifBlank { record.optString("senderCode") }
        if (sender.isNotBlank()) {
            ui.space(shell, 10)
            ui.label(shell, "来源：$sender", 12f, ui.secondary)
        }
        val url = record.optString("url")
        if (url.startsWith("http")) {
            ui.space(shell, 14)
            ui.label(shell, "查看详情链接", 14f, ui.mint, true).apply {
                ui.interactive(this) {
                    runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                    dialog.dismiss()
                }
            }
        }
        ui.space(shell, 16)
        ui.label(shell, "关闭", 14f, ui.secondary, true).apply {
            gravity = Gravity.CENTER
            ui.interactive(this) { dialog.dismiss() }
        }
        dialog.setContentView(scroll)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.show()
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.9f).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    private fun card(): LinearLayout {
        val view = ui.column()
        view.setPadding(ui.dp(14), ui.dp(14), ui.dp(14), ui.dp(14))
        view.background = ui.shape(if (ui.light) Color.WHITE else 0xFF141C2B.toInt(), 18)
        return view
    }

    private fun withAlpha(color: Int, ratio: Float): Int = Color.argb(
        (ratio * 255).toInt().coerceIn(0, 255),
        Color.red(color),
        Color.green(color),
        Color.blue(color)
    )

    private fun prettyTime(raw: String): String {
        if (raw.isBlank()) return ""
        val millis = raw.toLongOrNull()
        if (millis != null && millis > 100000000L) {
            return SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(millis))
        }
        return raw
    }

    override fun onDestroy() {
        generation++
        super.onDestroy()
    }
}

package io.github.cherycontrol

import android.content.Context
import org.json.JSONObject

/**
 * 首页「快捷控制」目录，逐条对齐解析包 jf3：
 *  - jf3.a 共 14 项，key / 中文名 / 是否可切换 / 关联动作 全部照抄
 *    车锁(lock, lock+unlock, 可切换) 闪灯鸣笛(flash, findCar) 车窗(window, windowClose+windowOpen+windowVent, 可切换)
 *    尾门(trunk, trunkOpen+trunkClose, 可切换) 解锁(unlock) 锁车(lockOnly) 开窗(windowOpen) 关窗(windowClose)
 *    开尾门(trunkOpen) 关尾门(trunkClose) 前除霜(defrost, frontDefrost, 可切换) 远程启动(engine, engineStart+engineStop, 可切换)
 *    启动车辆(engineStart) 远程熄火(engineStop)
 *  - jf3.c 默认集只有 6 项：lock / unlock / flash / window / trunk / defrost
 *  - jf3.h 可见性判定：可切换项要求「任一动作可用」，否则要求「全部动作可用」
 *  - 编辑页原话「每页 4 个 · 本车支持的功能才能添加」，故首页一排 4 个、可横向滑动、末位为自定义入口
 */
object QuickControlCatalog {

    /** 一个目录项。actions 为映射到我们 Action 的动作序列，configured 用于前除霜这类需要参数的指令。 */
    data class Item(
        val key: String,
        val title: String,
        val switchable: Boolean,
        val actions: List<Action> = emptyList(),
        val configured: ((String) -> ConfiguredControl)? = null
    )

    val all: List<Item> = listOf(
        Item("lock", "车锁", true, listOf(Action.LOCK, Action.UNLOCK)),
        Item("flash", "闪灯鸣笛", false, listOf(Action.FIND)),
        Item("window", "车窗", true, listOf(Action.CLOSE, Action.OPEN, Action.VENT)),
        Item("trunk", "尾门", true, listOf(Action.TAIL_OPEN, Action.TAIL_CLOSE)),
        Item("unlock", "解锁", false, listOf(Action.UNLOCK)),
        Item("lockOnly", "锁车", false, listOf(Action.LOCK)),
        Item("windowOpen", "开窗", false, listOf(Action.OPEN)),
        Item("windowClose", "关窗", false, listOf(Action.CLOSE)),
        Item("trunkOpen", "开尾门", false, listOf(Action.TAIL_OPEN)),
        Item("trunkClose", "关尾门", false, listOf(Action.TAIL_CLOSE)),
        Item("defrost", "前除霜", true, configured = { platform ->
            ConfiguredControl(
                title = "前挡除霜 · 10分钟",
                action = "front_windshield",
                parameters = JSONObject().put("frontWindshieldHeat", "1").put("times", 10)
            )
        }),
        Item("engine", "远程启动", true, listOf(Action.START, Action.STOP)),
        Item("engineStart", "启动车辆", false, listOf(Action.START)),
        Item("engineStop", "远程熄火", false, listOf(Action.STOP))
    )

    /** 解析包 jf3.c 默认集。 */
    val defaults: List<String> = listOf("lock", "unlock", "flash", "window", "trunk", "defrost")

    fun item(key: String): Item? = all.firstOrNull { it.key == key }

    /** 解析包 jf3.h：可切换项任一动作可用即显示，否则要求全部动作可用。 */
    fun supported(item: Item, car: JSONObject, permissions: VehiclePermissionProfile): Boolean {
        if (item.configured != null) {
            val control = item.configured.invoke(car.optString("platform"))
            if (!permissions.allows(control)) return false
            return runCatching { VehiclePresentation.configured(control, car) }.isSuccess
        }
        if (!item.switchable) return item.actions.all { allowed(it, car, permissions) }
        return item.actions.any { allowed(it, car, permissions) }
    }

    private fun allowed(action: Action, car: JSONObject, permissions: VehiclePermissionProfile) =
        permissions.allows("basic:" + action.name) && VehiclePresentation.allows(action, car)

    /** 该车当前可添加的 key 列表，顺序与目录一致。 */
    fun available(car: JSONObject, permissions: VehiclePermissionProfile): List<String> =
        all.filter { supported(it, car, permissions) }.map { it.key }
}

/** 快捷控制配置：本地保存 key 列表，渲染时按车辆能力过滤（配置跟账号走，不跟车走）。 */
object QuickControlStore {
    private const val FILE = "home_quick_controls"
    private const val KEY = "keys"
    private const val MAX = 12

    fun load(context: Context): List<String> {
        val raw = context.getSharedPreferences(FILE, Context.MODE_PRIVATE).getString(KEY, null)
            ?: return QuickControlCatalog.defaults
        val parsed = raw.split(',').map { it.trim() }.filter { QuickControlCatalog.item(it) != null }
        return if (parsed.isEmpty()) QuickControlCatalog.defaults else parsed.distinct().take(MAX)
    }

    fun save(context: Context, keys: List<String>) {
        val clean = keys.map { it.trim() }.filter { QuickControlCatalog.item(it) != null }.distinct().take(MAX)
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit().putString(KEY, clean.joinToString(",")).apply()
    }

    /** 已配置项里仍然受当前车辆支持的（解析包 jf3.b 的做法：先过滤再渲染）。 */
    fun visible(context: Context, car: JSONObject, permissions: VehiclePermissionProfile): List<String> {
        val ok = QuickControlCatalog.available(car, permissions).toSet()
        return load(context).filter { it in ok }
    }
}

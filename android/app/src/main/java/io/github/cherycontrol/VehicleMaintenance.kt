package io.github.cherycontrol

import android.content.Context
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * 保养提醒 —— 算法移植自参考 App（com.inkedus.hajirui）的 `yk2.b(...)` / `bl2`
 * 与原实现保持在语义上一致：
 *
 *  - 剩余里程 = 下次保养里程 − 当前总里程（正数=还差多少，负数=已超）
 *  - 剩余天数 = 下次保养日期（Asia/Shanghai 的当天）− 今天
 *  - 「该保养了」判定：
 *      · 公里口径：剩余里程 ≤ 提前公里数（默认 500 km）
 *      · 日期口径：剩余天数 ≤ 提前天数（默认 15 天）
 *  - 未到期时按「距到期比例」取更近的一个口径做展示：
 *      公里比例 = 提前公里数 / 剩余里程，日期比例 = 提前天数 / 剩余天数，
 *      日期比例 ≤ 公里比例 → 用日期口径，否则用公里口径
 *
 * 数据来源优先级：车辆接口下发的 nextMaintenanceKm / nextMaintenanceAt → 用户手动设置的本车保养计划。
 * 两者都没有时返回 null，界面显示「未设置保养计划」而不是编一个数字。
 */
data class MaintenancePlan(
    val nextKm: Int?,
    val nextAtMs: Long?
)

data class MaintenanceSettings(
    val aheadDays: Int=15,
    val aheadKm: Int=500,
    val enabled: Boolean=true,
    val daysEnabled: Boolean=true,
    val kmEnabled: Boolean=true
)

data class MaintenanceStatus(
    val remainingKm: Int?,
    val remainingDays: Long?,
    /** 公里口径已到期 */
    val dueKm: Boolean,
    /** 日期口径已到期 */
    val dueDays: Boolean,
    /** 未到期时更接近到期的口径：true=公里，false=日期 */
    val closeByKm: Boolean
) {
    val due get()=dueKm || dueDays
    val title get()=if(due) "该保养了" else "保养"

    /** 卡片副标题，文案对齐参考 App。 */
    val detail: String get()=when {
        dueKm && remainingKm!=null -> if(remainingKm>=0) "约 ${thousands(remainingKm)} 公里后到保养里程"
            else "已超过预计保养里程 ${thousands(-remainingKm)} 公里"
        dueDays && remainingDays!=null -> if(remainingDays>=0) "约 $remainingDays 天后到保养日期"
            else "已超过预计保养日期 ${-remainingDays} 天"
        closeByKm && remainingKm!=null && remainingKm>=0 -> "约 ${thousands(remainingKm)} 公里后保养"
        !closeByKm && remainingDays!=null && remainingDays>=0 -> "约 $remainingDays 天后保养"
        remainingKm!=null && remainingKm>=0 -> "约 ${thousands(remainingKm)} 公里后保养"
        remainingDays!=null && remainingDays>=0 -> "约 $remainingDays 天后保养"
        remainingKm!=null -> "已超过预计保养里程 ${thousands(-remainingKm)} 公里"
        remainingDays!=null -> "已超过预计保养日期 ${-remainingDays} 天"
        else -> "未设置保养计划"
    }

    companion object {
        fun thousands(value: Int)=String.format(Locale.ROOT,"%,d",value)
    }
}

object VehicleMaintenance {
    private const val PREF="maintenance"
    private const val KEY_NEXT_KM="plan.nextKm."
    private const val KEY_NEXT_AT="plan.nextAt."

    // ── 提醒设置（对应参考 App 的 xk2，默认 15 天 / 500 公里 / 全部开启）
    fun settings(context: Context): MaintenanceSettings {
        val p=context.getSharedPreferences(PREF,Context.MODE_PRIVATE)
        return MaintenanceSettings(
            aheadDays=p.getInt("ahead.days",15).coerceIn(1,60),
            aheadKm=p.getInt("ahead.km",500).coerceIn(100,5000),
            enabled=p.getBoolean("enabled",true),
            daysEnabled=p.getBoolean("daysEnabled",true),
            kmEnabled=p.getBoolean("kmEnabled",true)
        )
    }

    fun saveSettings(context: Context,settings: MaintenanceSettings) {
        context.getSharedPreferences(PREF,Context.MODE_PRIVATE).edit()
            .putInt("ahead.days",settings.aheadDays.coerceIn(1,60))
            .putInt("ahead.km",settings.aheadKm.coerceIn(100,5000))
            .putBoolean("enabled",settings.enabled)
            .putBoolean("daysEnabled",settings.daysEnabled)
            .putBoolean("kmEnabled",settings.kmEnabled)
            .apply()
    }

    // ── 本车手动保养计划（接口没下发时的兜底，由用户填写真实数据）
    fun manualPlan(context: Context,vin: String)=MaintenancePlan(
        context.getSharedPreferences(PREF,Context.MODE_PRIVATE).getInt(KEY_NEXT_KM+key(vin),0).takeIf {it>0},
        context.getSharedPreferences(PREF,Context.MODE_PRIVATE).getLong(KEY_NEXT_AT+key(vin),0L).takeIf {it>0}
    )

    fun saveManualPlan(context: Context,vin: String,plan: MaintenancePlan) {
        val e=context.getSharedPreferences(PREF,Context.MODE_PRIVATE).edit()
        if(plan.nextKm!=null) e.putInt(KEY_NEXT_KM+key(vin),plan.nextKm) else e.remove(KEY_NEXT_KM+key(vin))
        if(plan.nextAtMs!=null) e.putLong(KEY_NEXT_AT+key(vin),plan.nextAtMs) else e.remove(KEY_NEXT_AT+key(vin))
        e.apply()
    }

    private fun key(vin: String)=vin.filter {it.isLetterOrDigit()}.takeLast(17).ifBlank {"default"}

    // ── 从车辆接口下发的字段读取保养计划
    fun serverPlan(car: JSONObject?): MaintenancePlan {
        if(car==null) return MaintenancePlan(null,null)
        val km=car.opt("nextMaintenanceKm")?.takeIf {it!=JSONObject.NULL}?.toString()?.trim()?.toIntOrNull()?.takeIf {it>0}
        val at=millis(car.opt("nextMaintenanceAt"))
        return MaintenancePlan(km,at)
    }

    /** 接口字段格式不固定：毫秒 / 秒 / "yyyy-MM-dd HH:mm:ss" / "yyyy-MM-dd"。 */
    fun millis(raw: Any?): Long? {
        if(raw==null || raw==JSONObject.NULL) return null
        if(raw is Number) {
            val v=raw.toLong()
            if(v<=0) return null
            return if(v<100000000000L) v*1000 else v
        }
        val text=raw.toString().trim()
        if(text.isEmpty() || text=="null") return null
        if(Regex("[0-9]{10}").matches(text)) return text.toLong()*1000
        if(Regex("[0-9]{13}").matches(text)) return text.toLong()
        for(pattern in listOf("yyyy-MM-dd HH:mm:ss","yyyy-MM-dd'T'HH:mm:ss","yyyy-MM-dd")) {
            runCatching {
                val format=SimpleDateFormat(pattern,Locale.CHINA).apply {isLenient=false}
                val date=format.parse(text) ?: return@runCatching
                return date.time
            }
        }
        return null
    }

    /** 合并：接口优先，其次用户手动设置。 */
    fun plan(context: Context,vin: String,car: JSONObject?): MaintenancePlan {
        val server=serverPlan(car)
        val manual=manualPlan(context,vin)
        return MaintenancePlan(server.nextKm ?: manual.nextKm,server.nextAtMs ?: manual.nextAtMs)
    }

    /** 保养履历：上次保养里程 / 时间、购车日期，均取自车辆接口下发字段。 */
    data class History(val lastKm: Int?,val lastAtMs: Long?,val purchaseAtMs: Long?,val nextKm: Int?,val nextAtMs: Long?)

    fun history(context: Context,vin: String,car: JSONObject?): History {
        fun intOf(key: String)=car?.opt(key)?.takeIf {it!=JSONObject.NULL}?.toString()?.trim()?.toIntOrNull()?.takeIf {it>0}
        val plan=plan(context,vin,car)
        return History(
            // 接口没下发上次保养里程时，用用户在本机记录的值
            lastKm=intOf("lastMaintenanceKm") ?: localLastKm(context,vin),
            lastAtMs=millis(car?.opt("lastMaintenanceAt")),
            purchaseAtMs=millis(car?.opt("purchaseDate")),
            nextKm=plan.nextKm,
            nextAtMs=plan.nextAtMs
        )
    }

    private const val KEY_LAST_KM="last.km."

    /** 用户在本机记录的「上次保养里程」。 */
    fun localLastKm(context: Context,vin: String)=
        context.getSharedPreferences(PREF,Context.MODE_PRIVATE).getInt(KEY_LAST_KM+key(vin),0).takeIf {it>0}

    fun saveLocalLastKm(context: Context,vin: String,km: Int) {
        context.getSharedPreferences(PREF,Context.MODE_PRIVATE).edit().putInt(KEY_LAST_KM+key(vin),km).apply()
    }

    /**
     * 移植自 yk2.b：返回 null 表示两项数据都没有，无法判断。
     */
    fun status(plan: MaintenancePlan,odometer: Int?,settings: MaintenanceSettings,now: Long=System.currentTimeMillis()): MaintenanceStatus? {
        val remainingKm=if(plan.nextKm!=null && odometer!=null) plan.nextKm-odometer else null
        val remainingDays=plan.nextAtMs?.let {daysBetween(now,it)}
        if(remainingKm==null && remainingDays==null) return null

        // 提醒开关关闭时仍然展示计划本身，只是不判定「该保养了」
        val dueKm=settings.enabled && settings.kmEnabled && remainingKm!=null && remainingKm<=settings.aheadKm
        val dueDays=settings.enabled && settings.daysEnabled && remainingDays!=null && remainingDays<=settings.aheadDays

        // 未到期时比较「距到期比例」，比例更小者更接近到期
        var closeByKm=true
        if(!dueKm && !dueDays) {
            val kmRatio=if(settings.kmEnabled && remainingKm!=null && remainingKm>0) settings.aheadKm.toDouble()/remainingKm else null
            val dayRatio=if(settings.daysEnabled && remainingDays!=null && remainingDays>0) settings.aheadDays.toDouble()/remainingDays else null
            closeByKm=when {
                kmRatio!=null -> dayRatio==null || !(dayRatio<=kmRatio)
                else -> false
            }
        }
        return MaintenanceStatus(remainingKm,remainingDays,dueKm,dueDays,closeByKm)
    }

    /** 以 Asia/Shanghai 的自然日计算天数差（与参考 App 一致）。 */
    fun daysBetween(now: Long,target: Long): Long {
        val zone=runCatching {java.util.TimeZone.getTimeZone("Asia/Shanghai")}.getOrNull()
        fun startOfDay(ms: Long): Long {
            val c=Calendar.getInstance(zone ?: java.util.TimeZone.getDefault(),Locale.CHINA)
            c.timeInMillis=ms
            c.set(Calendar.HOUR_OF_DAY,0);c.set(Calendar.MINUTE,0);c.set(Calendar.SECOND,0);c.set(Calendar.MILLISECOND,0)
            return c.timeInMillis
        }
        return (startOfDay(target)-startOfDay(now))/(24L*60L*60L*1000L)
    }
}

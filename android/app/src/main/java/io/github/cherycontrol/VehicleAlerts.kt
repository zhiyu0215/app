package io.github.cherycontrol

import org.json.JSONObject
import java.util.Locale

/**
 * 车况提醒 —— 判定规则移植自参考 App（com.inkedus.hajirui）`uw4.f(...)`。
 *
 * 原实现的规则与其阈值：
 *  - 胎压过低：任一胎压 < 2.0 bar，且车况数据在 5 分钟内（超时即不下结论）
 *  - 尾门未关：尾门处于打开状态
 *  - 车窗未关：至少一扇车窗未关闭
 *  - 天窗未关：天窗开启或翘起
 *  - 该保养了：保养里程 / 日期已进入提醒区间
 *  - 未锁车：车门未锁且发动机已熄火
 *  - 发动机未熄火：发动机正在运转
 *
 * 所有判定都基于本地快照字段，不依赖额外接口。
 */
data class VehicleAlert(
    val title: String,
    val detail: String,
    val level: Level,
    val icon: Int
) {
    enum class Level { WARN, INFO }
}

/**
 * 提醒项开关 —— 对应参考 App 的防盗/车况通知设置。
 * 每项独立开关，关闭后该规则不再上报。
 */
data class AlertSettings(
    val enabled: Boolean=true,
    val tyre: Boolean=true,
    val closure: Boolean=true,
    val sunroof: Boolean=true,
    val lock: Boolean=true,
    val engine: Boolean=true,
    val maintenance: Boolean=true
)

object VehicleAlerts {
    /** 参考 App 的胎压阈值：2.0 bar。 */
    const val TYRE_MIN_BAR=2.0
    /** 快照新鲜度上限：超过 5 分钟不再对胎压下结论。 */
    const val FRESH_MILLIS=5L*60L*1000L

    private const val PREF="vehicle-alerts"

    fun settings(context: android.content.Context): AlertSettings {
        val p=context.getSharedPreferences(PREF,android.content.Context.MODE_PRIVATE)
        return AlertSettings(
            enabled=p.getBoolean("enabled",true),
            tyre=p.getBoolean("tyre",true),
            closure=p.getBoolean("closure",true),
            sunroof=p.getBoolean("sunroof",true),
            lock=p.getBoolean("lock",true),
            engine=p.getBoolean("engine",true),
            maintenance=p.getBoolean("maintenance",true)
        )
    }

    fun saveSettings(context: android.content.Context,settings: AlertSettings) {
        context.getSharedPreferences(PREF,android.content.Context.MODE_PRIVATE).edit()
            .putBoolean("enabled",settings.enabled)
            .putBoolean("tyre",settings.tyre)
            .putBoolean("closure",settings.closure)
            .putBoolean("sunroof",settings.sunroof)
            .putBoolean("lock",settings.lock)
            .putBoolean("engine",settings.engine)
            .putBoolean("maintenance",settings.maintenance)
            .apply()
    }

    fun list(
        snapshot: JSONObject,
        tyres: List<TyreReading>,
        maintenance: MaintenanceStatus?,
        fresh: Boolean,
        settings: AlertSettings=AlertSettings()
    ): List<VehicleAlert> {
        val out=mutableListOf<VehicleAlert>()
        // 总开关关闭：一条规则都不上报
        if(!settings.enabled) return out

        // ── 胎压过低（仅在数据新鲜时判定，避免拿旧数据误报）
        if(fresh && settings.tyre) {
            val low=tyres.filter {it.hasData && (it.pressureKPa?.let {p->p/100.0} ?: 99.0) < TYRE_MIN_BAR}
            if(low.isNotEmpty()) {
                val lowest=low.minOf {it.pressureKPa ?: 0.0}
                val names=low.joinToString("、") {it.title+"轮"}
                val detail=if(low.size==1) "${names}胎压 ${bar(lowest/100.0)} bar，低于 2.0 bar"
                else "${names}胎压低，最低 ${bar(lowest/100.0)} bar"
                out.add(VehicleAlert("胎压过低",detail,VehicleAlert.Level.WARN,R.drawable.ic_car))
            }
        }

        // ── 门窗 / 尾门 / 天窗
        if(settings.closure) {
            val closures=runCatching {VehicleClosures.readings(snapshot)}.getOrDefault(emptyList())
            if(closures.any {it.kind=="trunk" && it.state=="open"})
                out.add(VehicleAlert("尾门未关","尾门处于打开状态",VehicleAlert.Level.WARN,R.drawable.ic_car))
            if(closures.any {it.kind=="window" && it.state=="open"})
                out.add(VehicleAlert("车窗未关","至少一扇车窗未关闭",VehicleAlert.Level.WARN,R.drawable.ic_car))
        }
        if(settings.sunroof && sunroofOpen(snapshot))
            out.add(VehicleAlert("天窗未关",if(snapshot.optString("sunroofStatus")=="2") "天窗处于翘起状态" else "天窗处于开启状态",VehicleAlert.Level.WARN,R.drawable.ic_car))

        // ── 保养
        if(settings.maintenance && maintenance?.due==true)
            out.add(VehicleAlert("该保养了",maintenance.detail,VehicleAlert.Level.WARN,R.drawable.ic_info))

        // ── 未锁车 / 发动机未熄火
        val engineRunning=snapshot.optString("engineState")=="1"
        if(settings.lock && snapshot.optString("doorLock")=="1" && !engineRunning)
            out.add(VehicleAlert("未锁车","车门未锁，发动机已熄火",VehicleAlert.Level.WARN,R.drawable.ic_lock))
        if(settings.engine && engineRunning)
            out.add(VehicleAlert("发动机未熄火","发动机正在运转",VehicleAlert.Level.INFO,R.drawable.ic_info))

        return out
    }

    /** 天窗开启或翘起（兼容各协议的字段命名）。 */
    private fun sunroofOpen(snapshot: JSONObject): Boolean {
        for(key in listOf("sunroofStatus","sunroofState","skylightStatus")) {
            when(snapshot.optString(key).trim()) {
                "1","2","open","opened" -> return true
            }
        }
        val closures=runCatching {VehicleClosures.readings(snapshot)}.getOrDefault(emptyList())
        return closures.any {it.kind=="sunroof" && it.state=="open"}
    }

    private fun bar(value: Double)=String.format(Locale.ROOT,"%.1f",value)
}

package io.github.cherycontrol

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 车况提醒的后台轮询。
 *
 * 与小组件刷新同一种机制（JobScheduler，持久化、需要网络），因此无需常驻前台服务：
 *  - 每 15 分钟（系统允许的最小周期）恢复会话、拉一次当前车快照、按开关判定并推送通知
 *  - 用户关掉总开关时直接取消任务并清空通知
 *  - 会话失效 / 无绑定车辆时静默跳过，不打扰用户
 */
object VehicleAlertSchedule {
    private const val JOB=4103
    private const val PREF="vehicle-alerts-poll"
    private const val PERIOD=15L*60L*1000L

    fun ensure(context: Context) {
        val scheduler=context.getSystemService(JobScheduler::class.java) ?: return
        if(!VehicleAlerts.settings(context).enabled) {
            scheduler.cancel(JOB)
            VehicleAlertNotifier.clear(context)
            return
        }
        if(scheduler.getPendingJob(JOB)!=null) return
        runCatching {
            scheduler.schedule(JobInfo.Builder(JOB,ComponentName(context,VehicleAlertJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .setPeriodic(PERIOD)
                .setBackoffCriteria(30L*60L*1000L,JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                .build())
        }
    }

    /** 用户手动改了开关：立刻重排，不必等下次进入 App。 */
    fun refresh(context: Context) {
        context.getSystemService(JobScheduler::class.java)?.cancel(JOB)
        ensure(context)
    }

    fun lastCheck(context: Context)=context.getSharedPreferences(PREF,Context.MODE_PRIVATE).getLong("at",0L)
    internal fun markChecked(context: Context,at: Long)=context.getSharedPreferences(PREF,Context.MODE_PRIVATE).edit().putLong("at",at).apply()
}

class VehicleAlertRestoreReceiver: BroadcastReceiver() {
    override fun onReceive(context: Context,intent: Intent) {
        if(intent.action in setOf(Intent.ACTION_BOOT_COMPLETED,Intent.ACTION_MY_PACKAGE_REPLACED))
            runCatching {VehicleAlertSchedule.ensure(context)}
    }
}

class VehicleAlertJob: JobService() {
    private var stopped=AtomicBoolean(false)

    override fun onStartJob(params: JobParameters): Boolean {
        val stop=AtomicBoolean(false)
        stopped=stop
        VehicleExecution.executor.execute {
            var retry=false
            try {
                retry=VehicleAlertPoll.run(this) {stop.get()}
            } catch(_: Throwable) {
                retry=true
            } finally {
                if(!stop.get()) jobFinished(params,retry)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {stopped.set(true);return true}
}

/** 拉一次车况并推送提醒。返回 true 表示建议由 JobScheduler 重试。 */
object VehicleAlertPoll {
    private const val PREF="vehicle-alerts-poll"

    fun run(context: Context,stopped: ()->Boolean={false}): Boolean {
        val settings=VehicleAlerts.settings(context)
        if(!settings.enabled) {VehicleAlertNotifier.clear(context);return false}
        if(stopped()) return false

        val provider=VehicleProviders.active(context)
        val account=WidgetStore.currentAccount(context,provider) ?: return false
        val service=VehicleProviders.service(context,provider)

        // 会话恢复失败（未登录 / 已过期）不重试，等用户下次打开 App
        val restored=runCatching {service.restore()}.getOrDefault(false)
        if(!restored) return false
        if(stopped()) return false

        val preferred=lastVin(context)
        val garage=runCatching {GarageCache(SecureStore(context)).read(provider,account,preferred,null)}.getOrNull()
        val car=garage?.selected ?: runCatching {
            val cars=service.vehicles()
            cars.firstOrNull {it.optString("vin")==preferred} ?: cars.singleOrNull() ?: cars.firstOrNull()
        }.getOrNull() ?: return false

        val vin=car.optString("vin")
        if(vin.isBlank()) return false
        saveVin(context,vin)
        if(stopped()) return false

        val snapshot=runCatching {service.state(vin)}.getOrElse {return true}
        if(snapshot.length()==0) return true

        post(context,snapshot,car,vin)
        VehicleAlertSchedule.markChecked(context,System.currentTimeMillis())
        return false
    }

    /** 前台刷新时也调用一次，让提醒不必等到下一轮后台轮询。 */
    fun post(context: Context,snapshot: JSONObject,car: JSONObject?,vin: String) {
        val settings=VehicleAlerts.settings(context)
        if(!settings.enabled) return
        val protocol=protocolOf(car ?: JSONObject())
        val tyres=runCatching {TyreReading.from(snapshot,protocol)}.getOrDefault(emptyList())
        val odometer=VehiclePresentation.number(snapshot.opt("odometer")).toDoubleOrNull()?.toInt()
        val maintenance=VehicleMaintenance.status(
            VehicleMaintenance.plan(context,vin,car),odometer,VehicleMaintenance.settings(context))
        val alerts=VehicleAlerts.list(snapshot,tyres,maintenance,freshEnough(snapshot),settings)
        VehicleAlertNotifier.post(context,alerts,vin)
    }

    /** 与车辆页一致：快照需在 5 分钟内才对胎压下结论。 */
    private fun freshEnough(snapshot: JSONObject): Boolean {
        val collected=VehicleDataAge.date(snapshot.optString("time")) ?: return false
        val age=System.currentTimeMillis()-collected
        return age in 0..VehicleAlerts.FRESH_MILLIS
    }

    fun protocolOf(car: JSONObject)=
        mapOf("0" to "ntsp","1" to "dtsp","2" to "stsp","qq" to "qq","zhiyun" to "zhiyun0300")[car.optString("platform")] ?: "ntsp"

    private fun lastVin(context: Context)=context.getSharedPreferences(PREF,Context.MODE_PRIVATE).getString("vin","").orEmpty()
    private fun saveVin(context: Context,vin: String) {
        context.getSharedPreferences(PREF,Context.MODE_PRIVATE).edit().putString("vin",vin).apply()
    }
}

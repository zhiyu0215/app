package io.github.cherycontrol

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 后台静默检查更新。
 * 旧实现用一次性 AtomicBoolean，第一次失败（网络不可达 / GitHub 限流）后整个进程不再重试，
 * 所以「收不到更新提醒」往往是检查没跑成功且原因被吞掉。这里改成：
 *  - 冷却期内不重复请求（默认 10 分钟），过期可再次检查；
 *  - 记录最近一次失败原因，供「我的 → 版本与更新」如实展示；
 *  - 手动触发（[retry]）忽略冷却与一次性限制。
 */
object UpdateDiscovery {
    @Volatile var offer: UpdateOffer?=null; private set
    /** 最近一次检查的失败描述；null 表示上次检查成功。 */
    @Volatile var lastFailure: String?=null; private set
    /** 是否已经完成过一次检查（成功或失败）。 */
    @Volatile var checkedOnce: Boolean=false; private set
    private const val COOLDOWN_MS=10*60*1000L
    private val running=AtomicBoolean(false)
    @Volatile private var lastRun=0L

    fun check(context: Context,done: ()->Unit={}) {
        if(System.currentTimeMillis()-lastRun<COOLDOWN_MS) return
        run(context,done)
    }

    /** 手动重试：忽略冷却。 */
    fun retry(context: Context,done: ()->Unit={}) = run(context,done)

    private fun run(context: Context,done: ()->Unit) {
        if(!running.compareAndSet(false,true)) return
        lastRun=System.currentTimeMillis()
        val app=context.applicationContext
        val executor=Executors.newSingleThreadExecutor()
        executor.execute {
            try {
                val build=ApkUpdateVerifier.build(app.packageManager.getPackageInfo(app.packageName,0))
                offer=AppUpdateTransfer().check(build)
                lastFailure=null
            } catch(e: Exception) {
                // 检查失败不能打扰登录与车控，但必须留下可解释的原因
                lastFailure=UpdateFeedback.message(e,UpdateStage.CHECK)
            } finally {
                checkedOnce=true
                running.set(false)
            }
            Handler(Looper.getMainLooper()).post { done() }
        }
        executor.shutdown()
    }
}

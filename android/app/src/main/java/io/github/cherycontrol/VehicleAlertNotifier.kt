package io.github.cherycontrol

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build

/**
 * 系统通知推送 —— 对应参考 App（com.inkedus.hajirui）的防盗 / 车况通知栏提醒。
 *
 * 约定：
 *  - 每条提醒一个独立通知，通知 id 由标题算得（同一问题反复出现时更新同一条，不堆叠）
 *  - 同一标题在 [COOLDOWN] 内不重复推送，避免后台轮询把用户刷屏
 *  - 问题消失后调用 [clear]，下次再出现立刻重新推送
 */
object VehicleAlertNotifier {
    const val CHANNEL="vehicle-alerts"

    private const val PREF="vehicle-alerts-notified"
    private const val KEY_IDS="ids"
    private const val BASE_ID=4300
    private const val COOLDOWN=60L*60L*1000L

    /** 通知渠道（API 26+ 必须提前创建，否则通知静默丢弃）。 */
    fun ensureChannel(context: Context) {
        val manager=context.getSystemService(NotificationManager::class.java) ?: return
        if(manager.getNotificationChannel(CHANNEL)!=null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL,"车况与防盗提醒",NotificationManager.IMPORTANCE_HIGH).apply {
                description="胎压过低、车窗尾门天窗未关、未锁车、该保养了"
                enableVibration(true)
                setShowBadge(true)
            })
    }

    /** 通知权限是否放行（Android 13+ 需运行时授权）。 */
    fun canNotify(context: Context): Boolean {
        if(Build.VERSION.SDK_INT>=33 &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED) return false
        return context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled()==true
    }

    /** 需要申请运行时权限（Android 13+ 且尚未授权）。 */
    fun needsPermission(context: Context)=Build.VERSION.SDK_INT>=33 &&
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED

    /**
     * 推送提醒。返回本次真正发出的条数。
     * @param now 便于测试注入时间
     */
    fun post(context: Context,alerts: List<VehicleAlert>,vin: String="",now: Long=System.currentTimeMillis()): Int {
        if(alerts.isEmpty()) {clear(context);return 0}
        if(!canNotify(context)) return 0
        ensureChannel(context)
        val manager=context.getSystemService(NotificationManager::class.java) ?: return 0
        val prefs=context.getSharedPreferences(PREF,Context.MODE_PRIVATE)
        val editor=prefs.edit()
        val keep=mutableSetOf<String>()
        var sent=0

        for(alert in alerts) {
            keep.add(alert.title)
            val last=prefs.getLong(alert.title,0L)
            // 冷却期内不重复推送，但同一问题仍保持通知存在
            if(last>0 && now-last<COOLDOWN) continue
            val id=idOf(alert.title)
            val notification=Notification.Builder(context,CHANNEL)
                .setSmallIcon(R.drawable.ic_alert_notify)
                .setContentTitle(alert.title)
                .setContentText(alert.detail)
                .setStyle(Notification.BigTextStyle().bigText(alert.detail))
                .setWhen(now)
                .setShowWhen(true)
                .setAutoCancel(true)
                .setCategory(Notification.CATEGORY_REMINDER)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(openIntent(context,id,vin))
                .build()
            runCatching {manager.notify(id,notification)}
            editor.putLong(alert.title,now)
            sent++
        }
        // 已经消失的问题：清掉冷却记录，下次出现可以立刻推送
        prefs.all.keys.filter {it!=KEY_IDS && it !in keep}.forEach {editor.remove(it)}
        editor.putStringSet(KEY_IDS,keep)
        editor.apply()
        return sent
    }

    /** 问题全部消失后清空通知。 */
    fun clear(context: Context) {
        val manager=context.getSystemService(NotificationManager::class.java) ?: return
        val prefs=context.getSharedPreferences(PREF,Context.MODE_PRIVATE)
        prefs.getStringSet(KEY_IDS,emptySet()).orEmpty().forEach {runCatching {manager.cancel(idOf(it))}}
        prefs.edit().clear().apply()
    }

    /** 设置页里的「发送测试通知」，绕过冷却期。 */
    fun test(context: Context) {
        ensureChannel(context)
        val manager=context.getSystemService(NotificationManager::class.java) ?: return
        val notification=Notification.Builder(context,CHANNEL)
            .setSmallIcon(R.drawable.ic_alert_notify)
            .setContentTitle("测试通知")
            .setContentText("推送通道正常，出现车况异常时会这样提醒你")
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_REMINDER)
            .setContentIntent(openIntent(context,4399,""))
            .build()
        runCatching {manager.notify(4399,notification)}
    }

    private fun openIntent(context: Context,id: Int,vin: String): PendingIntent {
        val intent=Intent(context,MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            .putExtra("alert_vin",vin)
        return PendingIntent.getActivity(context,id,intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    /** 稳定 id：同一标题始终落到同一个通知位。 */
    private fun idOf(title: String)=BASE_ID+(title.hashCode() and 0x7FFFFFFF)%100
}

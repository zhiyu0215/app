package io.github.cherycontrol

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.content.Intent
import android.widget.*

/** External entry point never accepts action/VIN/credentials from the incoming intent. */
class HomeQuickActionActivity: Activity() {
 private val ui by lazy {UiKit(this)}
 private var generation=0
 private var dialog: AlertDialog?=null
 private var submitting=false
 private var stsp=false
 override fun onCreate(state: Bundle?) {super.onCreate(state);show("正在核对桌面操作的车辆…");prepare()}
 override fun onStop() {generation++;if(!submitting) dialog?.dismiss();super.onStop()}
 private fun show(message: String) {
  val body=ui.column().apply {setPadding(ui.dp(24),ui.dp(24),ui.dp(24),ui.dp(24))}
  val scroll=ScrollView(this).apply {setBackgroundColor(ui.bg);addView(body)};setContentView(scroll);ui.fitSystemBars(this,scroll)
  ui.label(body,"桌面快捷操作",24f,ui.white,true);ui.space(body,24);ui.label(body,message,16f,ui.secondary);ui.space(body,24)
  body.addView(ui.action("返回 App",false) {startActivity(Intent(this,MainActivity::class.java));finish()})
 }
 private fun prepare() {
  val id=intent.getStringExtra("entry") ?: ""
  if(VehicleExecution.isBusy) {show("App 或小组件正在处理操作，请稍后重新点击。");return}
  val gen=++generation
  VehicleExecution.executor.execute {
   val result=runCatching {
     val entry=HomeQuickActions(this).resolve(id) ?: error("此快捷操作已关闭、删除或失效。")
    val service=VehicleProviders.service(this,entry.provider)
    HomeQuickActionExecution.checkBinding(entry,service)
    stsp=service.vehicles().single {it.optString("vin")==entry.vin}.optString("platform")=="2"
    service.state(entry.vin).also {WidgetStore.cacheSnapshot(this,entry.vin,it,provider=entry.provider)}
    entry
   }
   runOnUiThread {
    if(gen!=generation || isFinishing || isDestroyed) return@runOnUiThread
    result.fold({entry->
     show("${entry.vehicleName} · ${entry.vin.takeLast(4)} · ${VehicleProviders.title(entry.provider)}")
     dialog=AlertDialog.Builder(this).setTitle("确认${entry.title}？").setMessage("${entry.vehicleName} · VIN 尾号 ${entry.vin.takeLast(4)}\n"+(if(stsp) "STSP实验适配，不设置空调/发动机运行时长，请自行确认关闭。\n" else "")+when(entry.action) {Action.AIR_ON->if(stsp) "开启空调 ${entry.temperature}℃，不承诺自动关闭。" else "开启空调 ${entry.temperature}℃，${entry.minutes} 分钟，部分车型可能联动发动机。";Action.START->if(stsp) "发动机启动时长由车辆决定，请确保室外通风。" else "远程启动发动机 15 分钟，请确保室外通风。";Action.AIR_OFF->"关闭空调，部分车型可能同时熄火。";else->"将发送真实车辆操作。"})
      .setNegativeButton("取消") {_,_->finish()}.setPositiveButton("确认执行") {_,_->submit(entry,gen)}.setOnCancelListener {finish()}.show()
    },{show(it.message ?: "暂时无法核对车辆，请重新打开 App。")})
   }
  }
 }
 private fun submit(entry: HomeQuickAction,gen: Int) {
  if(gen!=generation || VehicleExecution.isBusy || isFinishing) {show("状态已变化，请重新点击桌面操作。");return}
  submitting=true;show("正在发送「${entry.title}」并查询回执…")
  VehicleExecution.executor.execute {
   val result=runCatching {
    val service=VehicleProviders.service(this,entry.provider)
    val receipt=HomeQuickActionExecution.execute(entry,HomeQuickActions(this).resolve(entry.id),service)
    val message=entry.title+"："+VehicleService.resultMessage(receipt)
    val fresh=runCatching {service.state(entry.vin)}.getOrDefault(org.json.JSONObject())
    WidgetStore.cacheSnapshot(this,entry.vin,fresh,status=message,provider=entry.provider,feedback=when(receipt.status) {"success"->"success";"failed"->"error";else->"pending"})
    message
   }
   runCatching {VehicleWidgetProvider.renderAll(this)}
   runOnUiThread {if(!isDestroyed && !isFinishing) {submitting=false;show(result.getOrElse {VehicleService.message(it as? Exception ?: Exception(it))})}}
  }
 }
}

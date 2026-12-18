package io.github.cherycontrol

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.view.*
import android.widget.*
import org.json.JSONObject
import java.util.UUID

class WidgetConfigureActivity: Activity() {
 private var widgetId=-1
 private var editor: WidgetCustomizationEditor?=null
 private var savedDraft: Bundle?=null
 private var saveBindingDraft: ((Bundle)->Unit)?=null
 private var pendingStickerUri: android.net.Uri?=null
 private val provider get()=VehicleProviders.active(this)
 private val ui by lazy {UiKit(this)}
 private val widgets by lazy {WidgetEditorUi(this)}
 private lateinit var body: LinearLayout
 private lateinit var previewHost: LinearLayout
 private lateinit var tabsHost: LinearLayout
 private lateinit var footer: LinearLayout
 private lateinit var saveError: TextView
 private var saving=false
 private var hasChanges: ()->Boolean={false}
 private fun label(s: String) {ui.label(body,s,14f,ui.secondary)}
 private fun button(s: String,click: ()->Unit) {ui.space(body,10);body.addView(widgets.action(s,click=click))}
 override fun onCreate(state: Bundle?) {
  super.onCreate(state);savedDraft=state;setResult(RESULT_CANCELED)
  widgetId=intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,-1)
  val shell=ui.column().apply {setBackgroundColor(ui.bg)}
  ui.edgeToEdge(window)
  window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
  if(android.os.Build.VERSION.SDK_INT>=30) window.setDecorFitsSystemWindows(false)
  val toolbar=ui.row().apply {setPadding(ui.dp(16),ui.dp(8),ui.dp(16),ui.dp(8))}
  toolbar.addView(ui.iconButton(R.drawable.ic_back,"返回") {onBackPressed()});ui.gap(toolbar,12)
  ui.weighted(toolbar,ui.text("编辑小组件",20f,ui.white,true));shell.addView(toolbar)
  previewHost=ui.column().apply {setPadding(ui.dp(20),0,ui.dp(20),ui.dp(4))};shell.addView(previewHost)
  tabsHost=ui.column().apply {setPadding(ui.dp(20),ui.dp(4),ui.dp(20),ui.dp(4))};shell.addView(tabsHost)
  body=ui.column().apply {setPadding(ui.dp(20),0,ui.dp(20),ui.dp(20))}
  val scroll=ScrollView(this).apply {addView(body);isFillViewport=false;clipToPadding=false}
  shell.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
  footer=ui.column().apply {setPadding(ui.dp(20),ui.dp(10),ui.dp(20),ui.dp(12));setBackgroundColor(ui.bg);visibility=View.GONE}
  saveError=ui.text("",12f,ui.orange).apply {visibility=View.GONE;maxLines=3};footer.addView(saveError);shell.addView(footer)
  // Use real system insets rather than a device-dependent fixed bottom spacer.
  shell.setOnApplyWindowInsetsListener {v,insets->
   if(android.os.Build.VERSION.SDK_INT>=30) {
    val bars=insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
    val ime=insets.getInsets(WindowInsets.Type.ime())
    v.setPadding(bars.left,bars.top,bars.right,maxOf(bars.bottom,ime.bottom))
    previewHost.visibility=if(insets.isVisible(WindowInsets.Type.ime())) View.GONE else View.VISIBLE
    WindowInsets.CONSUMED
   } else {
    var left=0;var top=0;var right=0;var bottom=0
    if(android.os.Build.VERSION.SDK_INT>=28) insets.displayCutout?.let {left=it.safeInsetLeft;top=it.safeInsetTop;right=it.safeInsetRight;bottom=it.safeInsetBottom}
    v.setPadding(maxOf(insets.stableInsetLeft,left),maxOf(insets.stableInsetTop,top),maxOf(insets.stableInsetRight,right),maxOf(insets.stableInsetBottom,bottom))
    insets
   }
  }
  setContentView(shell);shell.requestApplyInsets()
  if(!VehicleWidgetProvider.owns(this,widgetId)) {
   label("选择组件尺寸，添加后即可设计外观和按钮。")
   listOf("快捷车控 · 2×2" to VehicleSmallWidgetProvider::class.java,"车控横条 · 4×2" to VehicleWideWidgetProvider::class.java,"爱车卡片 · 4×3" to VehicleWidgetProvider::class.java).forEach {(name,provider)->button("添加 $name") {val m=AppWidgetManager.getInstance(this);if(m.isRequestPinAppWidgetSupported) m.requestPinAppWidget(ComponentName(this,provider),null,null) else toast("请长按桌面，选择小组件 → "+getString(R.string.app_name))}}
   WidgetStore.ids(this).forEach {id->button("配置组件 #$id") {startActivity(Intent(this,WidgetConfigureActivity::class.java).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,id))}};return
  }
  label("正在读取车辆…")
  VehicleExecution.executor.execute {
   try {
    val backend=WidgetBackendFactory.create(this);check(backend.restore()) {"请先打开 App 登录"}
    val account=backend.account();val cars=backend.vehicles().filter {val target=WidgetFollow.target(this);target!=null && target.optString("provider")==provider && target.optString("account")==account && target.optString("vin")==it.optString("vin")}
    runOnUiThread {if(!isDestroyed) {body.removeAllViews();configure(cars,account)}}
   } catch(e: Exception) {runOnUiThread {if(!isDestroyed) {body.removeAllViews();label(if(e is IllegalStateException) e.message.orEmpty() else VehicleService.message(e));button("打开 App 登录") {startActivity(Intent(this,MainActivity::class.java));finish()}}}}
  }
 }
 private fun toast(s: String) {Toast.makeText(this,s,Toast.LENGTH_LONG).show()}
 private fun configure(cars: List<JSONObject>,account: String) {
  if(cars.isEmpty()) {label("没有可用车辆，请先在 App 中确认车辆绑定");return}
  val old=runCatching {WidgetStore(this).read(widgetId)}.getOrNull()
  var selection=cars.indexOfFirst {it.optString("vin")==(savedDraft?.getString("draftVIN") ?: old?.vin)}.coerceAtLeast(0)
  var temperature=(savedDraft?.getInt("draftTemperature") ?: old?.temperature ?: 24).coerceIn(16,30)
  if(provider=="qq") temperature=25
  val durations=if(provider=="qq") listOf(5) else if(provider=="zhiyun") listOf(5,10,15) else (5..30).toList()
  var minutes=(savedDraft?.getInt("draftMinutes") ?: old?.minutes ?: 10).let {if(it in durations) it else durations.first()}
  if(provider=="qq") minutes=5
  val binding=ui.column();val carPanel=widgets.section(binding,"绑定车辆","样式调整只作用于当前组件。")
  widgets.choice(carPanel,"车辆",cars.map {it.optString("vehicleName").ifBlank {"我的爱车"}+" · "+it.optString("vin").takeLast(4)},{selection},{selection=it})
  if(provider=="qq") ui.label(binding,"QQ当前开放车锁、车窗、空调；其他模板按钮会停用。",12f,ui.secondary)
  val climate=widgets.section(binding,"默认空调参数")
  if(provider=="qq") ui.label(climate,"QQ空调固定25℃、5分钟",14f,ui.secondary) else widgets.choice(climate,"温度",(16..30).map {"${it}℃"},{temperature-16},{temperature=16+it});ui.line(climate)
  widgets.choice(climate,"运行时长",durations.map {"$it 分钟"},{durations.indexOf(minutes)},{minutes=durations[it]})
  editor=WidgetCustomizationEditor(this,body,widgetId,old,savedDraft,previewHost,tabsHost,binding)
  pendingStickerUri?.let {editor?.import(it);pendingStickerUri=null}
  saveBindingDraft={out->out.putString("draftVIN",cars[selection].optString("vin"));out.putInt("draftTemperature",temperature);out.putInt("draftMinutes",minutes)}
  hasChanges={old==null || cars[selection].optString("vin")!=old.vin || temperature!=old.temperature || minutes!=old.minutes || editor?.differsFrom(old)==true}
  val save=widgets.action("保存到桌面",true) {}
  save.setOnClickListener {
   if(saving) return@setOnClickListener
   val opacity=editor!!.backgroundOpacity()
   val appearance: String;val customization: Triple<String,String,String>
   try {appearance=editor!!.designCode();customization=editor!!.values()} catch(e: Exception) {saveError.text=e.message ?: "请检查配置";saveError.visibility=View.VISIBLE;return@setOnClickListener}
   val car=cars[selection];val t=temperature;val m=minutes;val bindingProvider=provider
   saving=true;save.isEnabled=false;save.text="正在保存…";saveError.visibility=View.GONE
   VehicleExecution.executor.execute {
    try {
     check(WidgetStore.currentAccount(this)==account && provider==bindingProvider) {"登录账号已变化，请重新配置"}
     check(VehicleWidgetProvider.owns(this,widgetId))
     WidgetStore(this).save(WidgetRecord(widgetId,UUID.randomUUID().toString(),UUID.randomUUID().toString(),car.getString("vin"),car.optString("vehicleName").ifBlank {"我的爱车"},account,t,m,snapshot=if(old?.vin==car.getString("vin") && old.account==account && old.provider==bindingProvider) JSONObject(old.snapshot.toString()) else JSONObject(),status="组件配置已更新",provider=bindingProvider,layoutCode=customization.first,sticker=customization.second,stickerCode=customization.third,backgroundOpacity=opacity,designCode=appearance))
     runOnUiThread {if(!isDestroyed) {WidgetFollow.apply(this);WidgetRefreshSchedule.ensure(this);VehicleWidgetProvider.render(this,widgetId);setResult(RESULT_OK,Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID,widgetId));finish()}}
    } catch(e: Exception) {runOnUiThread {if(!isDestroyed) {saving=false;save.isEnabled=true;save.text="保存到桌面";saveError.text=VehicleService.message(e);saveError.visibility=View.VISIBLE}}}
   }
  }
  footer.addView(save);footer.visibility=View.VISIBLE
 }
 override fun onBackPressed() {
  if(saving) return
  if(hasChanges()) android.app.AlertDialog.Builder(this).setTitle("放弃未保存的修改？").setMessage("当前组件会保留之前的设置。").setNegativeButton("继续编辑",null).setPositiveButton("放弃修改") {_,_->super.onBackPressed()}.show() else super.onBackPressed()
 }
 override fun onSaveInstanceState(out: Bundle) {editor?.save(out);saveBindingDraft?.invoke(out);super.onSaveInstanceState(out)}
 override fun onActivityResult(requestCode: Int,resultCode: Int,data: Intent?) {
  super.onActivityResult(requestCode,resultCode,data)
  if(requestCode==904 && resultCode==RESULT_OK) data?.data?.let {uri->if(editor!=null) editor?.import(uri) else pendingStickerUri=uri}
 }
}

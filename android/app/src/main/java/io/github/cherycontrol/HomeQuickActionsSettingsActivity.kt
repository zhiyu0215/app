package io.github.cherycontrol

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.widget.*
import android.content.pm.ApplicationInfo
import org.json.JSONObject

class HomeQuickActionsSettingsActivity: Activity() {
 private val ui by lazy {UiKit(this)}
 private val store by lazy {HomeQuickActions(this)}
 private var items=emptyList<HomeQuickAction>()
 private var cars=emptyList<JSONObject>()
 private var account=""
 private var failure=""
 private var loading=true
 private val provider get()=VehicleProviders.active(this)
 private val preview get()=applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE!=0 && intent.getBooleanExtra("preview",false)
 override fun onCreate(state: Bundle?) {
  super.onCreate(state);items=store.load();render()
  VehicleExecution.executor.execute {
   runCatching {
    if(preview) {account="a".repeat(64);cars=listOf(JSONObject().put("vin","LVTDEMA1234567890").put("vehicleName","纯电车型演示").put("platform","0").put("powerType",1))}
    else {val service=VehicleProviders.service(this);check(service.restore()) {"请先登录当前车辆服务，再添加快捷操作。"};account=service.accountTag();cars=service.vehicles()}
   }.onFailure {failure=it.message ?: "车辆列表暂时无法读取"}
   runOnUiThread {if(!isDestroyed && !isFinishing) {loading=false;render()}}
  }
 }
 private fun persist(updated: List<HomeQuickAction>) {try {store.save(updated);items=updated;render()} catch(e: Exception) {Toast.makeText(this,"保存失败，请重试",Toast.LENGTH_SHORT).show()}}
 private fun render() {
  val body=ui.column().apply {setPadding(ui.dp(20),ui.dp(16),ui.dp(20),ui.dp(28))};val scroll=ScrollView(this).apply {setBackgroundColor(ui.bg);addView(body)};setContentView(scroll);ui.fitSystemBars(this,scroll)
  val head=ui.row();head.addView(ui.iconButton(R.drawable.ic_back,"返回设置") {finish()});ui.gap(head,12);head.addView(ui.text("桌面快捷操作",23f,ui.white,true));body.addView(head);ui.space(body,20)
  body.addView(Switch(this).apply {text="启用桌面快捷操作";setTextColor(ui.white);isChecked=store.enabled;minHeight=ui.dp(48);setOnCheckedChangeListener {_,v->runCatching {store.setEnabled(v)}.onFailure {Toast.makeText(this@HomeQuickActionsSettingsActivity,"系统菜单暂未更新，请稍后重试",Toast.LENGTH_SHORT).show()}}})
  body.addView(Switch(this).apply {text="快捷操作显示车辆名称";setTextColor(ui.white);isChecked=store.showsVehicleName;setOnCheckedChangeListener {_,v->runCatching {store.setShowsVehicleName(v);render()}.onFailure {Toast.makeText(this@HomeQuickActionsSettingsActivity,"菜单更新失败，请重试",Toast.LENGTH_SHORT).show()}}})
  ui.label(body,"返回桌面，长按 App 图标即可选择。最多 4 项；打开 App 核对绑定车辆并确认执行。启动器可能限制显示数量，支持的启动器也可将操作拖到桌面。",13f,ui.secondary);ui.space(body,22)
  ui.label(body,"已配置 · ${items.size}/4",14f,ui.secondary,true);ui.space(body,12)
  items.forEachIndexed {index,e->
   val card=ui.panel(14);card.addView(ui.listRow(e.title,store.subtitle(e),R.drawable.ic_car,!loading) {editor(e)})
   val row=ui.row();ui.weighted(row,ui.action("上移",false,index>0) {val n=items.toMutableList();java.util.Collections.swap(n,index,index-1);persist(n)});ui.gap(row,6);ui.weighted(row,ui.action("下移",false,index<items.lastIndex) {val n=items.toMutableList();java.util.Collections.swap(n,index,index+1);persist(n)});ui.gap(row,6);ui.weighted(row,ui.action("删除",false) {AlertDialog.Builder(this).setTitle("删除${e.title}？").setNegativeButton("取消",null).setPositiveButton("删除") {_,_->persist(items.filter {it.id!=e.id})}.show()});card.addView(row);body.addView(card);ui.space(body,12)
  }
  if(loading) body.addView(ProgressBar(this))
  if(failure.isNotEmpty()) {ui.label(body,failure,14f,ui.orange);ui.space(body,12)}
  body.addView(ui.action("添加快捷操作",true,!loading && cars.isNotEmpty() && items.size<4) {editor(null)});ui.space(body,10)
  body.addView(ui.action("使用当前车辆的推荐操作",false,!loading && cars.isNotEmpty()) {AlertDialog.Builder(this).setTitle("替换为推荐操作？").setMessage("将替换当前菜单配置，不会发送车辆控制。").setNegativeButton("取消",null).setPositiveButton("替换") {_,_->persist(store.recommended(cars,provider,account))}.show()});ui.space(body,18)
  ui.label(body,"当前车辆服务：${VehicleProviders.title(provider)}。切换服务后可添加其他车辆；已有配置保留。纯电车型隐藏发动机启停。配置只保存在本机，不包含登录凭证。",12f,ui.secondary)
 }
 private fun editor(existing: HomeQuickAction?) {
  if(existing!=null && existing.provider!=provider) {AlertDialog.Builder(this).setMessage("请先在 App 中切换到${VehicleProviders.title(existing.provider)}，再编辑此操作。").setPositiveButton("知道了",null).show();return}
  if(existing!=null && existing.account!=account) {AlertDialog.Builder(this).setMessage("此配置属于之前的账号，请删除后重新添加。").setPositiveButton("知道了",null).show();return}
  val available=cars.filter {it.optString("platform") in listOf("0","1","zhiyun","qq")};if(available.isEmpty()) return
  val body=ui.column().apply {setPadding(ui.dp(20),ui.dp(12),ui.dp(20),ui.dp(12))}
  fun field(label: String)=EditText(this).also {it.hint=label;it.setSingleLine();body.addView(it)}
   val vehicle=Spinner(this);body.addView(vehicle);vehicle.adapter=ArrayAdapter(this,android.R.layout.simple_spinner_dropdown_item,available.map {(VehicleModel.resolve(it) ?: VehicleModel.FALLBACK)+" · "+it.optString("vin").takeLast(4)})
  val operation=Spinner(this);body.addView(operation)
  val title=field("显示名称，留空使用操作名");title.filters=arrayOf(android.text.InputFilter.LengthFilter(30));title.setText(existing?.title ?: "")
  val temp=field("空调温度 16–30℃");temp.inputType=android.text.InputType.TYPE_CLASS_NUMBER;temp.setText((existing?.temperature ?: if(provider=="qq") 25 else 24).toString())
  val minutes=field(if(provider=="zhiyun") "空调时长 5 / 10 / 15 分钟" else "空调时长 5–30 分钟");minutes.inputType=android.text.InputType.TYPE_CLASS_NUMBER;minutes.setText((existing?.minutes ?: if(provider=="qq") 5 else 10).toString())
  var actions=emptyList<Action>()
  vehicle.onItemSelectedListener=object: android.widget.AdapterView.OnItemSelectedListener {
   override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
   override fun onItemSelected(p: android.widget.AdapterView<*>?,v: android.view.View?,position: Int,id: Long) {
    actions=Action.values().filter {VehiclePresentation.allows(it,available[position])};operation.adapter=ArrayAdapter(this@HomeQuickActionsSettingsActivity,android.R.layout.simple_spinner_dropdown_item,actions.map {it.title});existing?.action?.let {a->actions.indexOf(a).takeIf {it>=0}?.let {operation.setSelection(it)}}
   }
  }
  operation.onItemSelectedListener=object: android.widget.AdapterView.OnItemSelectedListener {override fun onNothingSelected(p: android.widget.AdapterView<*>?) {};override fun onItemSelected(p: android.widget.AdapterView<*>?,v: android.view.View?,position: Int,id: Long) {val air=actions.getOrNull(position)==Action.AIR_ON;temp.visibility=if(air) android.view.View.VISIBLE else android.view.View.GONE;minutes.visibility=temp.visibility;temp.isEnabled=provider!="qq";minutes.isEnabled=provider!="qq";if(provider=="qq" && air) {temp.setText("25");minutes.setText("5")}}}
  available.indexOfFirst {it.optString("vin")==existing?.vin}.takeIf {it>=0}?.let {vehicle.setSelection(it)}
  val scroll=ScrollView(this).apply {addView(body)}
  val d=AlertDialog.Builder(this).setTitle(if(existing==null) "添加桌面操作" else "编辑桌面操作").setView(scroll).setNegativeButton("取消",null).setPositiveButton("保存",null).create()
  d.setOnShowListener {d.getButton(-1).setOnClickListener {
   try {
    val car=available[vehicle.selectedItemPosition];val action=actions[operation.selectedItemPosition]
    val e=HomeQuickAction(id=existing?.id ?: java.util.UUID.randomUUID().toString(),title=title.text.toString().trim().ifEmpty {action.title},provider=provider,account=account,vin=car.getString("vin"),vehicleName=car.optString("vehicleName").take(100),action=action,temperature=if(action==Action.AIR_ON) temp.text.toString().toInt() else 24,minutes=if(action==Action.AIR_ON) minutes.text.toString().toInt() else 10)
    e.validate();val updated=items.toMutableList();if(existing==null) updated.add(e) else updated[updated.indexOfFirst {it.id==existing.id}]=e
    store.save(updated);items=updated;d.dismiss();render()
   } catch(_: Exception) {title.error="请核对名称、车辆及空调参数"}
  }};d.show()
 }
}

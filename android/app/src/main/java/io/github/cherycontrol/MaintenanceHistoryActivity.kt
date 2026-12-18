package io.github.cherycontrol
import android.app.Activity
import android.os.Bundle
import android.content.pm.ApplicationInfo
import android.widget.*
import android.view.Gravity
import org.json.JSONArray
import org.json.JSONObject

/**
 * 保养履历（工单结算记录）。
 * 接口与字段全部取自解析包 protocol.maintenance：
 *  GET /2c/chery/car-service/reservation/read/paging-settlement-record?access_token=&pageNo=&pageSize=
 *  → MaintenanceHistoryResponse{status,error,message,data=MaintenanceHistoryPage{total,data[],empty}}
 *  → MaintenanceRecord{id,settlementId,reservationId,contactName,contactPhone,vehicleName,vehicleCode,vin,
 *     license,reservationType,erp,facilitator,upkeep,area,province,city,amount,receivedAmount,arrivalTime,
 *     settlementTime,syncTime,maintenanceMileage,nextMaintenanceTime,nextMaintenanceMileage,repairContractCode}
 * 详情页字段顺序与解析包 z92 一致：服务站 / 工单号 / 车架号 / 行驶里程 / 结算日期。
 * 金额字段解析包不在界面展示（单位未注明），这里同样只在原始数据里给，避免把分当元显示。
 */
class MaintenanceHistoryActivity: Activity() {
 private val ui by lazy {UiKit(this)}
 private lateinit var vin: String
 private lateinit var provider: String
 private var owner: String?=null
 private var name=""
 private val pages=mutableListOf<JSONObject>()
 private val records=mutableListOf<JSONObject>()
 private var pageNo=0
 private var total=-1
 private var loading=false
 private var loadingMore=false
 private var message=""
 private var selected: JSONObject?=null
 private var rawDialog: android.app.AlertDialog?=null
 private var foreground=false
 private var generation=0
 private val pageSize=10
 private val preview get()=applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE!=0 && intent.getBooleanExtra("preview",false)
 override fun onCreate(state: Bundle?) {
  super.onCreate(state);vin=intent.getStringExtra("vin").orEmpty();provider=intent.getStringExtra("provider").orEmpty()
  if(!Regex("[A-HJ-NPR-Z0-9]{17}").matches(vin) || provider !in setOf("chery")) {finish();return}
  window.statusBarColor=ui.bg;window.navigationBarColor=ui.bg;render()
 }
 override fun onResume() {super.onResume();foreground=true;if(!preview && owner!=null && !current()) {pages.clear();records.clear();message="账号或服务已变化，请返回车库重新打开";render()} else if(!loading && records.isEmpty() && message.isBlank()) load(1)}
 override fun onPause() {rawDialog?.dismiss();foreground=false;generation++;loading=false;loadingMore=false;super.onPause()}
 private fun current()=VehicleProviders.active(this)==provider && WidgetStore.currentAccount(this,provider)==owner
 private fun load(target: Int) {
  if(loading || loadingMore) return
  val more=target>1
  if(more) loadingMore=true else loading=true
  if(!more) {message="";records.clear();pageNo=0;total=-1}
  val epoch=generation;render()
  VehicleExecution.executor.execute {
   val result=runCatching {
    if(preview) demoPage(target) else {
     check(VehicleProviders.active(this)==provider) {"车辆服务已变化"}
     val service=VehicleProviders.service(this,provider);check(service.restore()) {"请先登录"};val account=service.accountTag()
     if(owner!=null) check(owner==account) {"账号已变化，请重新打开"};owner=account
     val car=service.vehicles().singleOrNull {it.optString("vin")==vin} ?: error("车辆不属于当前账号")
     check(car.optString("platform") in setOf("0","1","2")) {"当前平台暂不支持保养履历"}
     name=VehicleModel.displayName(this,provider,vin,car)
     val params=JSONObject().put("pageNo",target).put("pageSize",pageSize)
     val page=service.readData("maintenance",vin,params) as? JSONObject ?: JSONObject()
     require(page.toString().length<=1048576) {"保养履历数据异常"}
     check(current() && service.accountTag()==account) {"账号或服务已变化"}
     page
    }
   }
   runOnUiThread {
    if(isDestroyed || isFinishing || !foreground || generation!=epoch) return@runOnUiThread
    loading=false;loadingMore=false
    result.fold({page->
     pages.add(page)
     val list=page.optJSONArray("data") ?: JSONArray()
     var added=0
     for(i in 0 until list.length()) list.optJSONObject(i)?.let {records.add(it);added++}
     total=page.optInt("total",records.size)
     if(pageNo==0) pageNo=target
     if(added==0 && records.isEmpty()) message=""
    },{message=VehicleService.message(it as? Exception ?: Exception(it))})
    render()
   }
  }
 }
 private fun demoPage(target: Int): JSONObject {
  val list=JSONArray()
  if(target==1) {
   list.put(JSONObject().put("id",1).put("settlementId","JJ20261201001").put("vin",vin).put("license","沪A·8Z6M9")
    .put("vehicleName","艾瑞泽8").put("facilitator","奇瑞汽车上海浦东服务站").put("province","上海市").put("city","上海市").put("area","浦东新区")
    .put("maintenanceMileage",5230).put("settlementTime","2026-12-01 10:24:00").put("arrivalTime","2026-12-01 08:40:00")
    .put("contactName","张师傅").put("contactPhone","021-58000000").put("reservationType",1).put("erp","ERP202612001")
    .put("nextMaintenanceTime","2027-06-01").put("nextMaintenanceMileage",10230))
   list.put(JSONObject().put("id",2).put("settlementId","JJ20260520007").put("vin",vin).put("license","沪A·8Z6M9")
    .put("vehicleName","艾瑞泽8").put("facilitator","奇瑞汽车上海浦东服务站").put("province","上海市").put("city","上海市").put("area","浦东新区")
    .put("maintenanceMileage",1130).put("settlementTime","2026-05-20 15:02:00").put("arrivalTime","2026-05-20 13:10:00")
    .put("contactName","张师傅").put("contactPhone","021-58000000").put("reservationType",1).put("erp","ERP202605002"))
  }
  return JSONObject().put("total",2).put("data",list).put("empty",list.length()==0)
 }
 private fun render() {
  val shell=ui.column().apply {setBackgroundColor(ui.bg)}
  setContentView(shell);ui.fitSystemBars(this,shell)
  val head=ui.row().apply {setPadding(ui.dp(16),ui.dp(8),ui.dp(16),ui.dp(12))}
  head.addView(ui.iconButton(R.drawable.ic_back,if(selected!=null) "返回保养履历" else "返回车辆") {back()});ui.gap(head,12)
  ui.weighted(head,ui.text(if(selected!=null) "保养详情" else "保养履历",20f,ui.white,true))
  head.addView(ui.iconButton(R.drawable.ic_refresh,"刷新保养履历",!loading) {load(1)});shell.addView(head)
  val body=ui.column().apply {setPadding(ui.dp(20),ui.dp(8),ui.dp(20),ui.dp(24))}
  shell.addView(ScrollView(this).apply {addView(body);isVerticalScrollBarEnabled=false},LinearLayout.LayoutParams(-1,0,1f))
  val context=ui.row();ui.weighted(context,ui.text((if(preview) "演示车辆" else name.ifBlank {"当前车辆"})+" · "+vin.takeLast(4),12f,ui.secondary))
  if(preview) context.addView(ui.pill("演示数据",ui.secondary));body.addView(context);ui.space(body,20)
  if(loading) {val state=ui.panel(24);state.addView(ProgressBar(this).apply {indeterminateTintList=android.content.res.ColorStateList.valueOf(ui.mint)},LinearLayout.LayoutParams(ui.dp(28),ui.dp(28)).apply {gravity=Gravity.CENTER_HORIZONTAL});ui.space(state,16);ui.label(state,"正在读取保养履历…",14f,ui.secondary).gravity=Gravity.CENTER;body.addView(state);return}
  if(selected!=null) {renderDetail(body,selected!!);return}
  if(message.isNotBlank()) {val state=ui.panel(20);ui.label(state,"暂时无法读取保养履历",18f,ui.white,true);ui.space(state,8);ui.label(state,message,14f,ui.secondary);ui.space(state,20);state.addView(ui.action("重新加载",true) {load(1)});body.addView(state);return}
  if(records.isEmpty()) {val state=ui.panel(24);ui.label(state,"还没有保养履历",20f,ui.white,true);ui.space(state,10);ui.label(state,"到店保养结算后，服务站上传的工单会显示在这里。",14f,ui.secondary);body.addView(state);return}
  val overview=ui.row();ui.weighted(overview,ui.text("共 ${if(total>=0) total else records.size} 次保养",15f,ui.white,true));overview.addView(ui.text("按结算时间倒序",12f,ui.secondary));body.addView(overview);ui.space(body,14)
  for((index,record) in records.withIndex()) {
   if(index>0) ui.space(body,12)
   body.addView(card(record))
  }
  if(total>records.size) {
   ui.space(body,20)
   if(loadingMore) {val more=ui.row().apply {gravity=Gravity.CENTER};more.addView(ProgressBar(this).apply {indeterminateTintList=android.content.res.ColorStateList.valueOf(ui.mint)},LinearLayout.LayoutParams(ui.dp(20),ui.dp(20)));ui.gap(more,10);more.addView(ui.text("正在加载更多…",13f,ui.secondary));body.addView(more)}
   else body.addView(ui.action("加载更多（还有 ${total-records.size} 条）",false) {load(pageNo+1)})
  }
  ui.space(body,16);ui.label(body,"履历由奇瑞车主服务在到店结算后生成，免费保养项目以服务站上传的工单为准。",12f,ui.secondary)
 }
 private fun card(record: JSONObject): LinearLayout {
  val box=ui.panel(18)
  val top=ui.row()
  ui.weighted(top,ui.text(text(record,"facilitator","未注明服务站"),16f,ui.white,true).apply {maxLines=2})
  top.addView(ui.text(date(record,"settlementTime"),12f,ui.secondary));box.addView(top)
  ui.space(box,14);ui.line(box);ui.space(box,14)
  val metrics=ui.row()
  metric(metrics,mileage(record,"maintenanceMileage"),"保养里程")
  metric(metrics,text(record,"settlementTime").take(10).ifBlank {"—"},"结算日期")
  box.addView(metrics)
  ui.space(box,14)
  val footer=ui.row();ui.weighted(footer,ui.text(region(record),12f,ui.secondary).apply {maxLines=1});footer.addView(ui.text("看详情",14f,ui.mint,true));ui.gap(footer,4);footer.addView(ui.icon(R.drawable.ic_chevron,16));box.addView(footer)
  box.contentDescription="保养履历 "+date(record,"settlementTime")+"，"+text(record,"facilitator","未注明服务站")+"，"+mileage(record,"maintenanceMileage")+"，看详情"
  ui.interactive(box) {selected=record;render()}
  return box
 }
 private fun metric(row: LinearLayout,value: String,label: String) {val c=ui.column();ui.label(c,label,12f,ui.secondary);ui.space(c,8);ui.label(c,value,17f,ui.white,true);ui.weighted(row,c)}
 private fun renderDetail(body: LinearLayout,record: JSONObject) {
  val head=ui.panel(20)
  ui.label(head,text(record,"facilitator","未注明服务站"),19f,ui.white,true)
  ui.space(head,8);ui.label(head,date(record,"settlementTime")+" · "+mileage(record,"maintenanceMileage"),13f,ui.secondary)
  body.addView(head);ui.space(body,20)
  ui.label(body,"工单信息",16f,ui.white,true);ui.space(body,12)
  val rows=listOf(
   "服务站" to text(record,"facilitator"),
   "工单号" to text(record,"settlementId"),
   "车架号" to text(record,"vin"),
   "行驶里程" to mileage(record,"maintenanceMileage"),
   "结算日期" to text(record,"settlementTime"),
   "进店时间" to text(record,"arrivalTime"),
   "车牌号" to text(record,"license"),
   "车型" to text(record,"vehicleName")
  )
  val card=ui.panel(18);var first=true
  for((label,value) in rows) {
   if(value.isBlank()) continue
   if(!first) {ui.space(card,14);ui.line(card);ui.space(card,14)}
   first=false
   ui.label(card,label,12f,ui.secondary);ui.space(card,6);ui.label(card,value,15f)
  }
  body.addView(card)
  val next=listOf("下次保养时间" to text(record,"nextMaintenanceTime"),"下次保养里程" to mileage(record,"nextMaintenanceMileage"))
   .filter {it.second.isNotBlank()}
  if(next.isNotEmpty()) {
   ui.space(body,20);ui.label(body,"下次保养",16f,ui.white,true);ui.space(body,12)
   val nextCard=ui.panel(18);var nextFirst=true
   for((label,value) in next) {
    if(!nextFirst) {ui.space(nextCard,14);ui.line(nextCard);ui.space(nextCard,14)}
    nextFirst=false
    ui.label(nextCard,label,12f,ui.secondary);ui.space(nextCard,6);ui.label(nextCard,value,15f)
   }
   body.addView(nextCard)
  }
  val staff=listOf("接待人" to text(record,"contactName"),"联系电话" to text(record,"contactPhone"),"服务门店" to region(record)).filter {it.second.isNotBlank()}
  if(staff.isNotEmpty()) {
   ui.space(body,20);ui.label(body,"服务信息",16f,ui.white,true);ui.space(body,12)
   val staffCard=ui.panel(18);var staffFirst=true
   for((label,value) in staff) {
    if(!staffFirst) {ui.space(staffCard,14);ui.line(staffCard);ui.space(staffCard,14)}
    staffFirst=false
    ui.label(staffCard,label,12f,ui.secondary);ui.space(staffCard,6);ui.label(staffCard,value,15f)
   }
   body.addView(staffCard)
  }
  ui.space(body,16)
  body.addView(ui.listRow("原始数据","查看该工单服务端返回内容",R.drawable.ic_info) {
   rawDialog=android.app.AlertDialog.Builder(this).setTitle("服务端原始工单数据")
    .setView(ScrollView(this).apply {addView(ui.text(record.toString(2).take(64000),12f,ui.secondary).apply {setPadding(ui.dp(16),ui.dp(12),ui.dp(16),ui.dp(12));setTextIsSelectable(true)})})
    .setPositiveButton("关闭",null).show()
  }.apply {background=ui.shape(ui.card)})
  ui.space(body,12)
  ui.label(body,"金额字段未注明单位（解析包同样不展示），因此这里不做换算展示；可在“原始数据”中查看。",12f,ui.secondary)
 }
 private fun text(record: JSONObject,key: String,fallback: String=""): String {
  if(!record.has(key) || record.isNull(key)) return fallback
  val value=record.opt(key)?.toString().orEmpty().trim()
  return if(value.isEmpty() || value=="null") fallback else value
 }
 private fun date(record: JSONObject,key: String): String {
  val value=text(record,key)
  val match=Regex("([0-9]{4}-[0-9]{2}-[0-9]{2})").find(value)
  return match?.groupValues?.get(1) ?: value.ifBlank {"—"}
 }
 private fun mileage(record: JSONObject,key: String): String {
  if(!record.has(key) || record.isNull(key)) return ""
  val raw=when(val value=record.opt(key)) {is Number->value.toLong().toString();else->value?.toString().orEmpty()}
  if(raw.isBlank() || raw=="null" || raw=="0") return ""
  return "$raw KM"
 }
 private fun region(record: JSONObject): String = listOf("province","city","area").map {text(record,it)}.filter {it.isNotBlank()}.distinct().joinToString("")
 private fun back() {if(selected!=null) {selected=null;render()} else finish()}
 @Deprecated("Platform back callback") override fun onBackPressed() {back()}
}

package io.github.cherycontrol
import android.app.Activity
import android.os.Bundle
import android.content.pm.ApplicationInfo
import android.widget.*
import android.view.Gravity
import org.json.JSONObject

/** Second-level summary and third-level detail share an in-memory, account-bound read-only result. */
class TripActivity: Activity() {
 private val ui by lazy {UiKit(this)}
 private lateinit var vin: String
 private lateinit var provider: String
 private var owner: String?=null
 private var name=""
 private var summary=JSONObject()
 private var detail=JSONObject()
 private var inDetail=false
 private var loading=false
 private var message=""
 private var rawDialog: android.app.AlertDialog?=null
 private var foreground=false
 private var generation=0
 private val preview get()=applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE!=0 && intent.getBooleanExtra("preview",false)
 override fun onCreate(state: Bundle?) {
  super.onCreate(state);vin=intent.getStringExtra("vin").orEmpty();provider=intent.getStringExtra("provider").orEmpty();inDetail=state?.getBoolean("detail",false) ?: false
  if(!Regex("[A-HJ-NPR-Z0-9]{17}").matches(vin) || provider !in setOf("chery")) {finish();return}
  window.statusBarColor=ui.bg;window.navigationBarColor=ui.bg;render()
 }
 override fun onResume() {super.onResume();foreground=true;if(!preview && owner!=null && !current()) {summary=JSONObject();detail=JSONObject();message="账号或服务已变化，请返回车库重新打开";render()} else if(!loading && detail.length()==0) load()}
 override fun onPause() {rawDialog?.dismiss();foreground=false;generation++;loading=false;super.onPause()}
 override fun onSaveInstanceState(out: Bundle) {out.putBoolean("detail",inDetail);super.onSaveInstanceState(out)}
 private fun current()=VehicleProviders.active(this)==provider && WidgetStore.currentAccount(this,provider)==owner
 private fun load() {
  if(loading) return
  loading=true;message="";val epoch=++generation;render()
  VehicleExecution.executor.execute {
   val result=runCatching {
    if(preview) {
     val s=JSONObject().put("distanceSum","20.7").put("distanceUnit","km")
     val d=JSONObject().put("startTime","2026-12-01 07:18:00").put("endTime","2026-12-01 07:45:00").put("distance","20.7").put("distanceUnit","km").put("consumeTime","27").put("durationUnit","分钟")
      .put("points",org.json.JSONArray().put(JSONObject().put("lat",31.2155).put("lon",121.5510)).put(JSONObject().put("lat",31.218).put("lon",121.554)).put(JSONObject().put("lat",31.220).put("lon",121.556)))
     s to d
    } else {
     check(VehicleProviders.active(this)==provider) {"车辆服务已变化"}
     val service=VehicleProviders.service(this,provider);check(service.restore()) {"请先登录"};val account=service.accountTag()
     if(owner!=null) check(owner==account) {"账号已变化，请重新打开"};owner=account
     val car=service.vehicles().singleOrNull {it.optString("vin")==vin} ?: error("车辆不属于当前账号")
     check(car.optString("platform") in setOf("0","1")) {"当前平台暂不支持行程查询"}
      name=VehicleAliases.name(this,provider,vin,VehicleModel.DISPLAY_NAME)
     val s=service.readData("driveLast",vin,JSONObject()) as? JSONObject ?: JSONObject()
     check(!isFinishing && !isDestroyed && generation==epoch) {"页面已关闭"}
     val d=service.readData("driveDetail",vin,JSONObject()) as? JSONObject ?: JSONObject()
     require(s.toString().length<=262144 && d.toString().length<=1048576)
     check(current() && service.accountTag()==account) {"账号或服务已变化"}
     s to d
    }
   }
   runOnUiThread {if(!isDestroyed && !isFinishing && foreground && generation==epoch) {loading=false;result.fold({summary=it.first;detail=it.second},{summary=JSONObject();detail=JSONObject();message=VehicleService.message(it as? Exception ?: Exception(it))});render()}}
  }
 }
 private fun render() {
  val shell=ui.column().apply {setBackgroundColor(ui.bg)}
  setContentView(shell);ui.fitSystemBars(this,shell)
  val head=ui.row().apply {setPadding(ui.dp(16),ui.dp(8),ui.dp(16),ui.dp(12))}
  head.addView(ui.iconButton(R.drawable.ic_back,if(inDetail) "返回行程列表" else "返回车库") {back()});ui.gap(head,12)
  ui.weighted(head,ui.text(if(inDetail) "行程详情" else "行程记录",20f,ui.white,true))
  head.addView(ui.iconButton(R.drawable.ic_refresh,"刷新最近行程",!loading) {load()});shell.addView(head)
  val body=ui.column().apply {setPadding(ui.dp(20),ui.dp(8),ui.dp(20),ui.dp(24))}
  shell.addView(ScrollView(this).apply {addView(body);isVerticalScrollBarEnabled=false},LinearLayout.LayoutParams(-1,0,1f))
  val context=ui.row();ui.weighted(context,ui.text((if(preview) "演示车辆" else name.ifBlank {"当前车辆"})+" · "+vin.takeLast(4),12f,ui.secondary))
  if(preview) context.addView(ui.pill("演示数据",ui.secondary));body.addView(context);ui.space(body,20)
  if(loading) {val state=ui.panel(24);state.addView(ProgressBar(this).apply {indeterminateTintList=android.content.res.ColorStateList.valueOf(ui.mint)},LinearLayout.LayoutParams(ui.dp(28),ui.dp(28)).apply {gravity=Gravity.CENTER_HORIZONTAL});ui.space(state,16);ui.label(state,"正在读取最近行程…",14f,ui.secondary).gravity=Gravity.CENTER;body.addView(state);return}
  if(message.isNotBlank()) {val state=ui.panel(20);ui.label(state,"暂时无法读取行程",18f,ui.white,true);ui.space(state,8);ui.label(state,message,14f,ui.secondary);ui.space(state,20);state.addView(ui.action("重新加载",true) {load()});body.addView(state);return}
  if(!TripPresentation.hasTrip(detail) && summary.length()==0) {val state=ui.panel(24);ui.label(state,"还没有行程记录",20f,ui.white,true);ui.space(state,10);ui.label(state,"车辆返回最近行程后，会在这里显示里程和轨迹。",14f,ui.secondary);body.addView(state);return}
  if(inDetail) {if(!TripPresentation.hasTrip(detail)) ui.label(body,"本次未返回行程详情",18f,ui.secondary) else renderDetail(body);return}
  ui.label(body,"行程概览",14f,ui.secondary);ui.space(body,12)
  val totals=ui.panel(18);val metrics=ui.row()
  metric(metrics,TripPresentation.distance(summary,"distanceSum"),"累计里程")
  metric(metrics,if(TripPresentation.hasTrip(detail)) "1" else "—","最近行程")
  totals.addView(metrics);body.addView(totals);ui.space(body,24)
  val section=ui.row();ui.weighted(section,ui.text("最近一次行程",16f,ui.white,true));section.addView(ui.text(TripPresentation.text(detail,"startTime").take(10).takeIf {it.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}"))}.orEmpty(),12f,ui.secondary));body.addView(section);ui.space(body,12)
  if(TripPresentation.hasTrip(detail)) {
   val card=ui.panel(18);val top=ui.row()
   ui.weighted(top,ui.text(TripPresentation.clock(TripPresentation.text(detail,"startTime"))+" → "+TripPresentation.clock(TripPresentation.text(detail,"endTime")),19f,ui.white,true).apply {maxLines=2})
   card.addView(top);ui.space(card,20)
   val value=ui.row();ui.weighted(value,ui.text(TripPresentation.distance(detail),32f,ui.white,true))
   val duration=TripPresentation.numeric(detail,"consumeTime");val unit=TripPresentation.unit(detail,"durationUnit",setOf("分钟","秒","min","s"))
   value.addView(ui.text(if(duration=="—") "时长未上报" else duration+if(unit.isNotEmpty()) " $unit" else "（原值）",12f,ui.secondary).apply {maxEms=8});card.addView(value)
   if(TripPresentation.unit(detail,"distanceUnit",setOf("km","m")).isBlank()) {ui.space(card,4);ui.label(card,"距离单位未注明",12f,ui.secondary)}
   ui.space(card,18);ui.line(card);ui.space(card,14)
   val footer=ui.row();ui.weighted(footer,ui.text("${RecentTripView.points(detail).length()} 个轨迹点",12f,ui.secondary));footer.addView(ui.text("看轨迹",14f,ui.mint,true));ui.gap(footer,4);footer.addView(ui.icon(R.drawable.ic_chevron,16));card.addView(footer)
   card.contentDescription="行程 "+TripPresentation.clock(TripPresentation.text(detail,"startTime"))+" 至 "+TripPresentation.clock(TripPresentation.text(detail,"endTime"))+"，"+TripPresentation.distance(detail)+"，看轨迹"
   ui.interactive(card) {inDetail=true;render()};body.addView(card)
  } else {ui.label(body,"本次未返回行程详情",14f,ui.secondary)}
  ui.space(body,16);ui.label(body,"目前仅支持最近一次行程，更多历史记录暂未开放。",12f,ui.secondary)
 }
 private fun metric(row: LinearLayout,value: String,label: String) {val c=ui.column();ui.label(c,label,12f,ui.secondary);ui.space(c,10);ui.label(c,value,24f,ui.white,true);ui.weighted(row,c)}
 private fun renderDetail(body: LinearLayout) {
  val title=ui.row();ui.weighted(title,ui.text(TripPresentation.distance(detail),30f,ui.white,true));title.addView(ui.text("${RecentTripView.points(detail).length()} 个轨迹点",12f,ui.secondary));body.addView(title);ui.space(body,8)
  ui.label(body,TripPresentation.clock(TripPresentation.text(detail,"startTime"))+" → "+TripPresentation.clock(TripPresentation.text(detail,"endTime")),15f,ui.secondary);ui.space(body,20)
  RecentTripView.renderMap(this,body,detail)
  ui.space(body,24);ui.label(body,"行程信息",16f,ui.white,true);ui.space(body,12)
  val times=ui.panel(18)
  for((key,label) in listOf("startTime" to "出发时间","endTime" to "到达时间")) {
   if(key=="endTime") {ui.space(times,14);ui.line(times);ui.space(times,14)}
   ui.label(times,label,12f,ui.secondary);ui.space(times,6);ui.label(times,TripPresentation.text(detail,key),15f)
  };body.addView(times);ui.space(body,16)
  ui.label(body,"速度、用油量与油耗暂无已确认数据。",12f,ui.secondary);ui.space(body,16)
  body.addView(ui.listRow("原始数据","查看服务端返回内容",R.drawable.ic_info) {rawDialog=android.app.AlertDialog.Builder(this).setTitle("服务端原始行程数据").setView(ScrollView(this).apply {addView(ui.text(detail.toString(2).take(64000),12f,ui.secondary).apply {setPadding(ui.dp(16),ui.dp(12),ui.dp(16),ui.dp(12));setTextIsSelectable(true)})}).setPositiveButton("关闭",null).show()}.apply {background=ui.shape(ui.card)})
 }
 private fun back() {if(inDetail) {inDetail=false;render()} else finish()}
 @Deprecated("Platform back callback") override fun onBackPressed() {back()}
}

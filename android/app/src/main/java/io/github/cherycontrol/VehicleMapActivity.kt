package io.github.cherycontrol

import android.app.Activity
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * 车辆定位（车辆页 → 车辆定位 子栏目）。
 *
 * 版式与取值口径照解析包 `s3.java`（case 6）/ `c91.c` / `z92`（case 5）：
 *  - 车图示意区：自绘，不加载任何地图瓦片，也不代表实时车况（`cv4.a`）
 *  - 「位置」：内置离线区县表做最近匹配（`qs.e()` + `mm2.F`），取不到就说未知
 *  - 详情行：车机上报 / 本次刷新 / 坐标 / 坐标系 / 数据来源
 *  - 按钮：「刷新定位」+「导航去这里」（只发 geo: 意图，失败如实提示）
 *
 * 页面所有字段都**始终渲染**：拿不到值就显示「—」，不整段消失。
 */
class VehicleMapActivity: Activity() {
 private val ui by lazy {UiKit(this)}
 private val handler=Handler(Looper.getMainLooper())
 private lateinit var sketch: LocationSketch
 private lateinit var info: LinearLayout
 private lateinit var actions: LinearLayout
 private lateinit var scroll: ScrollView
 private var location: VehicleLocation?=null
 private var refreshedAt=0L
 private var failure: String?=null
 private var account: String?=null
 private var request=0
 private var reading=false
 private val vin get()=intent.getStringExtra("vin").orEmpty()
 private val provider get()=intent.getStringExtra("provider").orEmpty()
 private val name get()=intent.getStringExtra("name").orEmpty().take(60).ifBlank {"我的爱车"}
 private val preview get()=(applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE)!=0 && intent.getBooleanExtra("preview",false)

 override fun onCreate(state: Bundle?) {
  super.onCreate(state)
  val root=ui.column().apply {setBackgroundColor(ui.bg)}
  window.statusBarColor=android.graphics.Color.TRANSPARENT
  window.navigationBarColor=android.graphics.Color.TRANSPARENT
  if(android.os.Build.VERSION.SDK_INT>=30) window.setDecorFitsSystemWindows(false)
  root.setOnApplyWindowInsetsListener {v,insets->
   if(android.os.Build.VERSION.SDK_INT>=30) {
    val bars=insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
    v.setPadding(bars.left,bars.top,bars.right,bars.bottom);WindowInsets.CONSUMED
   } else {
    var left=insets.stableInsetLeft;var top=insets.stableInsetTop;var right=insets.stableInsetRight;var bottom=insets.stableInsetBottom
    if(android.os.Build.VERSION.SDK_INT>=28) insets.displayCutout?.let {left=maxOf(left,it.safeInsetLeft);top=maxOf(top,it.safeInsetTop);right=maxOf(right,it.safeInsetRight);bottom=maxOf(bottom,it.safeInsetBottom)}
    v.setPadding(left,top,right,bottom);insets
   }
  }
  val header=ui.row().apply {setPadding(ui.dp(16),ui.dp(8),ui.dp(16),ui.dp(8))}
  header.addView(ui.iconButton(R.drawable.ic_back,"返回") {finish()});ui.gap(header,12)
  val heading=ui.column()
  ui.label(heading,"车辆定位",20f,ui.white,true)
  ui.space(heading,4)
  ui.label(heading,name,12f,ui.secondary).maxLines=1
  ui.weighted(header,heading);root.addView(header)

  scroll=ScrollView(this).apply {isFillViewport=false;isVerticalScrollBarEnabled=false;overScrollMode=View.OVER_SCROLL_NEVER}
  val content=ui.column().apply {setPadding(ui.dp(20),ui.dp(4),ui.dp(20),ui.dp(28))}
  sketch=LocationSketch(this)
  content.addView(sketch,LinearLayout.LayoutParams(-1,ui.dp(200)))
  ui.space(content,8)
  ui.label(content,"示意：使用当前车辆的车图；不加载地图瓦片，也不代表实时车况。",11f,VStyle.faint(ui))
  ui.space(content,16)
  info=ui.column();content.addView(info)
  ui.space(content,20)
  actions=ui.column();content.addView(actions)
  scroll.addView(content);root.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
  setContentView(root);root.requestApplyInsets()

  if(!Regex("[A-HJ-NPR-Z0-9]{17}").matches(vin) || provider !in setOf("chery","jetour","qq")) {
   failure="无法读取此车辆位置"
   render();return
  }
  render()
  readLocation()
 }

 /** 整页按当前状态重建：示意区、位置段、详情行、按钮都随数据变化，但字段位置固定。 */
 private fun render() {
  sketch.point=location
  sketch.preview=preview
  sketch.invalidate()
  info.removeAllViews()
  actions.removeAllViews()
  val point=location
  if(point==null) {
   val title=when {
    failure!=null -> failure!!
    reading -> "正在获取车辆位置"
    else -> "还没有车辆位置"
   }
   ui.label(info,title,16f,if(failure!=null) ui.red else ui.white,true)
   ui.space(info,6)
   ui.label(info,"点下方「刷新定位」让车机上报一次；休眠车辆可能需要多试几次。",12.5f,ui.secondary)
   ui.space(info,16)
  }
  renderPlace(point)
  ui.space(info,16)
  renderDetails(point)
  ui.space(actions,4)
  actions.addView(ui.action(if(reading) "刷新中…" else "刷新定位",true,!reading) {readLocation()},LinearLayout.LayoutParams(-1,-2))
  ui.space(actions,8)
  actions.addView(ui.action("导航去这里",false,point!=null && !reading) {navigate()},LinearLayout.LayoutParams(-1,-2))
  if(reading && point!=null) {ui.space(actions,8);ui.label(actions,"正在获取车辆位置…",11.5f,ui.secondary)}
 }

 /** 「位置」段（解析包 c91.b）：地址来自离线区县表，取不到完整地址时如实说明。 */
 private fun renderPlace(point: VehicleLocation?) {
  ui.label(info,"位置",12f,ui.secondary,true)
  ui.space(info,6)
  val place=point?.let {ChinaDistricts.nearest(this,it.latitude,it.longitude)}
  if(place==null) {
   ui.label(info,"未知",17f,ui.secondary,true)
   ui.space(info,4)
   ui.label(info,if(point==null) "还没有取到车辆位置" else "未取到完整地址",11.5f,ui.secondary)
  } else {
   ui.label(info,ChinaDistricts.display(place),17f,ui.white,true)
   ui.space(info,4)
   ui.label(info,"按离线区县中心近似，不是门牌地址",11.5f,VStyle.faint(ui))
  }
 }

 /** 详情行（解析包 c91.c）：车机上报 / 本次刷新 / 坐标 / 坐标系 / 数据来源，五行始终存在。 */
 private fun renderDetails(point: VehicleLocation?) {
  val card=ui.panel(14,ui.card,16)
  val now=System.currentTimeMillis()
  val reported=point?.reportedAt?.trim().orEmpty()
  val reportedValue=when {
   reported.isEmpty() -> "—"
   else -> epoch(reported)?.let {"${dayLabel(it)} · ${relative(it,now)}"} ?: reported
  }
  detailRow(card,"车机上报",reportedValue)
  detailRow(card,"本次刷新",if(refreshedAt>0) relative(refreshedAt,now) else "—")
  detailRow(card,"坐标",point?.let {String.format(Locale.ROOT,"%.6f, %.6f",it.latitude,it.longitude)} ?: "—")
  detailRow(card,"坐标系",when(point?.system) {
   VehicleCoordinateSystem.GCJ02 -> "GCJ-02（高德）"
   VehicleCoordinateSystem.WGS84 -> "WGS-84（GPS）"
   VehicleCoordinateSystem.BD09 -> "BD-09（百度）"
   else -> "未注明"
  })
  detailRow(card,"数据来源",point?.source?.label ?: "—",last=true)
  info.addView(card)
  if(preview) {ui.space(info,8);ui.label(info,"演示数据 · 不代表真实车辆",11.5f,ui.orange)}
 }

 private fun detailRow(parent: LinearLayout,title: String,value: String,last: Boolean=false) {
  val row=ui.row().apply {setPadding(0,ui.dp(9),0,ui.dp(9))}
  ui.label(row,title,13f,ui.secondary)
  val spacer=View(this)
  row.addView(spacer,LinearLayout.LayoutParams(0,1,1f))
  val text=ui.text(value,13f,ui.white,true).apply {gravity=Gravity.END;maxLines=2}
  row.addView(text,LinearLayout.LayoutParams(-2,-2))
  parent.addView(row)
  if(!last) ui.line(parent)
 }

 private fun readLocation() {
  if(reading || isDestroyed) return
  reading=true;failure=null
  val generation=++request
  render()
  // 看门狗：真机上网络无响应时不能永远停在「刷新中…」。
  handler.postDelayed({
   if(generation==request && reading) {
    reading=false
    if(location==null) failure="定位超时，请重试"
    render()
   }
  },20000L)
  VehicleExecution.executor.execute {
   try {
    val point=if(preview) VehicleLocation(31.2155,121.5510,VehicleCoordinateSystem.GCJ02,"",VehicleLocationSource.UNKNOWN) else {
     check(VehicleProviders.active(this)==provider) {"车辆服务已切换，请返回车库"}
     val service=VehicleProviders.service(this,provider)
     check(service.restore()) {"请先返回 App 登录"}
     val owner=service.accountTag()
     if(account!=null) check(owner==account) {"账号已变化，请返回车库"}
     account=owner
     val car=service.vehicles().singleOrNull {it.optString("vin")==vin} ?: error("车辆不属于当前账号")
     check((provider in setOf("chery","jetour") && car.optString("platform") in setOf("0","1","2")) || (provider=="qq" && car.optString("platform")=="qq")) {"当前车辆平台暂不支持位置查询"}
     val result=service.mapLocation(vin)
     check(VehicleProviders.active(this)==provider && service.accountTag()==owner && WidgetStore.currentAccount(this,provider)==owner) {"账号已变化，请返回车库"}
     result
    }
    runOnUiThread {
     if(isDestroyed || isFinishing || generation!=request) return@runOnUiThread
     reading=false
     if(!preview && !sameAccount()) {fail("账号已变化","请返回车库重新打开位置。");return@runOnUiThread}
     location=point;refreshedAt=System.currentTimeMillis();failure=null;render()
    }
   } catch(e: Exception) {runOnUiThread {
    if(isDestroyed || isFinishing || generation!=request) return@runOnUiThread
    reading=false;location=null;refreshedAt=0
    failure="定位失败：${VehicleService.message(e)}"
    render()
   }}
  }
 }

 private fun fail(title: String,message: String) {
  ++request;reading=false;location=null;refreshedAt=0;failure="$title · $message";render()
 }

 private fun sameAccount()=VehicleProviders.active(this)==provider && runCatching {WidgetStore.currentAccount(this,provider)==account}.getOrDefault(false)

 /** 导航只发 geo: 意图，与解析包一致；没有地图应用时如实提示。 */
 private fun navigate() {
  val point=location ?: return
  if(!preview && !sameAccount()) {fail("账号已变化","请返回车库重新打开位置。");return}
  val plain=coordinate(point)
  val place=ChinaDistricts.nearest(this,point.latitude,point.longitude)?.let {ChinaDistricts.display(it)}
  val query=if(place.isNullOrBlank()) plain else plain+"("+sanitize(place)+")"
  val opened=runCatching {startActivity(Intent(Intent.ACTION_VIEW,Uri.parse("geo:$plain?q=$query")));true}.getOrDefault(false)
  if(!opened) Toast.makeText(this,"没有找到可用的地图应用",Toast.LENGTH_SHORT).show()
 }

 private fun coordinate(point: VehicleLocation)=trim(point.latitude)+","+trim(point.longitude)
 /** 解析包 fa1.J：%.6f 后去掉末尾 0 与小数点。 */
 private fun trim(value: Double)=String.format(Locale.ROOT,"%.6f",value).trimEnd('0').trimEnd('.')
 private fun sanitize(text: String)=text.replace('%','％').replace('?','？').replace('&','＆').replace('#','＃').replace('(','（').replace(')','）')

 /** 车辆上报时间只认接口给的时间串；解析不了就原样显示，绝不用手机时间冒充。 */
 private fun epoch(raw: String): Long? {
  val text=raw.trim()
  if(text.isEmpty()) return null
  if(Regex("[0-9]{10,13}").matches(text)) return text.toLong().let {if(it<10_000_000_000L) it*1000 else it}
  for(pattern in listOf("yyyy-MM-dd HH:mm:ss","yyyy-MM-dd'T'HH:mm:ss","yyyy/MM/dd HH:mm:ss","yyyy-MM-dd HH:mm","yyyy/MM/dd HH:mm","yyyy-MM-dd HH:mm:ss.SSS","yyyy-MM-dd'T'HH:mm:ss.SSS")) {
   val parsed=runCatching {SimpleDateFormat(pattern,Locale.ROOT).apply {isLenient=false}.parse(text)?.time}.getOrNull()
   if(parsed!=null) return parsed
  }
  return null
 }

 /** 解析包 uf3.H：今天 / 昨天 / M月d日 / yyyy年M月d日 + HH:mm。 */
 private fun dayLabel(time: Long): String {
  val date=Calendar.getInstance().apply {timeInMillis=time}
  val today=Calendar.getInstance()
  val yesterday=(today.clone() as Calendar).apply {add(Calendar.DAY_OF_YEAR,-1)}
  val clock=String.format(Locale.ROOT,"%02d:%02d",date.get(Calendar.HOUR_OF_DAY),date.get(Calendar.MINUTE))
  return when {
   sameDay(date,today) -> "今天 $clock"
   sameDay(date,yesterday) -> "昨天 $clock"
   date.get(Calendar.YEAR)==today.get(Calendar.YEAR) -> "${date.get(Calendar.MONTH)+1}月${date.get(Calendar.DAY_OF_MONTH)}日 $clock"
   else -> "${date.get(Calendar.YEAR)}年${date.get(Calendar.MONTH)+1}月${date.get(Calendar.DAY_OF_MONTH)}日 $clock"
  }
 }
 private fun sameDay(a: Calendar,b: Calendar)=a.get(Calendar.YEAR)==b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR)==b.get(Calendar.DAY_OF_YEAR)

 /** 解析包 uf3.f0：刚刚 / N 秒前 / N 分钟前 / N 小时前 / 超过一天用日期。 */
 private fun relative(time: Long,now: Long=System.currentTimeMillis()): String {
  val seconds=((now-time)/1000).coerceAtLeast(0)
  return when {
   seconds<10 -> "刚刚"
   seconds<60 -> "$seconds 秒前"
   seconds<3600 -> "${seconds/60} 分钟前"
   seconds<86400 -> "${seconds/3600} 小时前"
   else -> dayLabel(time)
  }
 }

 override fun onResume() {super.onResume();if(!preview && account!=null && !sameAccount()) fail("账号已变化","请返回车库重新打开位置。")}
 override fun onDestroy() {++request;handler.removeCallbacksAndMessages(null);super.onDestroy()}

 /**
  * 自绘车图示意（解析包 `cv4.a` 等价物）：没有瓦片、没有地图引擎，只有网格底 + 车辆标记 + 坐标。
  * 无论有没有定位结果都会画出底色与文案，避免整块空白。
  */
 private inner class LocationSketch(context: android.content.Context): View(context) {
  var point: VehicleLocation?=null
  var preview=false
  private val fill=Paint(Paint.ANTI_ALIAS_FLAG)
  private val stroke=Paint(Paint.ANTI_ALIAS_FLAG).apply {style=Paint.Style.STROKE}
  private val label=Paint(Paint.ANTI_ALIAS_FLAG)
  init {setBackgroundColor(VStyle.sunken(ui))}
  override fun onDraw(canvas: Canvas) {
   val w=width.toFloat();val h=height.toFloat()
   if(w<=0f || h<=0f) return
   fill.style=Paint.Style.FILL;fill.alpha=255;fill.color=VStyle.sunken(ui)
   canvas.drawRect(0f,0f,w,h,fill)
   stroke.strokeWidth=ui.dp(1).toFloat();stroke.color=VStyle.line(ui)
   var x=ui.dp(28).toFloat()
   while(x<w) {canvas.drawLine(x,0f,x,h,stroke);x+=ui.dp(28)}
   var y=ui.dp(28).toFloat()
   while(y<h) {canvas.drawLine(0f,y,w,y,stroke);y+=ui.dp(28)}
   val bounds=RectF(ui.dp(1).toFloat(),ui.dp(1).toFloat(),w-ui.dp(1),h-ui.dp(1))
   val radius=ui.dp(16).toFloat()
   stroke.strokeWidth=ui.dp(1).toFloat()
   canvas.drawRoundRect(bounds,radius,radius,stroke)
   label.textSize=ui.dp(11).toFloat()
   label.color=VStyle.sub(ui)
   val marker=point
   if(marker==null) {
    fill.alpha=255;fill.color=ui.mint
    canvas.drawCircle(w/2f,h/2f-ui.dp(10),ui.dp(9).toFloat(),fill)
    fill.color=VStyle.sunken(ui)
    canvas.drawCircle(w/2f,h/2f-ui.dp(10),ui.dp(4).toFloat(),fill)
    label.textAlign=Paint.Align.CENTER
    label.color=VStyle.sub(ui)
    canvas.drawText("还没有车辆位置",w/2f,h/2f+ui.dp(18),label)
    return
   }
   val cx=w/2f;val cy=h/2f-ui.dp(6)
   fill.alpha=40;fill.color=ui.mint
   canvas.drawCircle(cx,cy,ui.dp(44).toFloat(),fill)
   fill.alpha=80
   canvas.drawCircle(cx,cy,ui.dp(28).toFloat(),fill)
   fill.alpha=255
   canvas.drawCircle(cx,cy,ui.dp(10).toFloat(),fill)
   fill.color=ui.card
   canvas.drawCircle(cx,cy,ui.dp(4).toFloat(),fill)
   label.textAlign=Paint.Align.LEFT;label.color=VStyle.sub(ui)
   canvas.drawText(String.format(Locale.ROOT,"%.6f, %.6f",marker.latitude,marker.longitude),ui.dp(12).toFloat(),h-ui.dp(12),label)
   label.textAlign=Paint.Align.RIGHT
   canvas.drawText(if(preview) "演示位置" else "车辆示意",w-ui.dp(12),h-ui.dp(12),label)
  }
 }
}

package io.github.cherycontrol

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.*
import android.webkit.*
import android.net.http.SslError
import org.json.JSONObject
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import java.util.UUID

/** Dedicated, non-exported map screen. Vehicle reads use the same serialized account queue. */
class VehicleMapActivity: Activity() {
 private val ui by lazy {UiKit(this)}
 private val handler=Handler(Looper.getMainLooper())
 private val privacy by lazy {getSharedPreferences("map_privacy",MODE_PRIVATE)}
 private lateinit var mapHost: FrameLayout
 private lateinit var status: TextView
 private lateinit var details: TextView
 private lateinit var refreshButton: View
 private lateinit var recenterButton: View
 private lateinit var navigationButton: View
 private lateinit var failure: LinearLayout
 private lateinit var failureScroll: ScrollView
 private var mapView: WebView?=null
 private var pointToken=""
 private var deliveredToken=""
 private var pageEpoch=0
 private var location: VehicleLocation?=null
 private var displayedPoint: VehicleLocation?=null
 private var account: String?=null
 private var request=0
 private var reading=false
 private var loaded=false
 private var resumed=false
 private val vin get()=intent.getStringExtra("vin").orEmpty()
 private val provider get()=intent.getStringExtra("provider").orEmpty()
 private val name get()=intent.getStringExtra("name").orEmpty().take(60).ifBlank {"我的爱车"}
 private val preview get()=applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE!=0 && intent.getBooleanExtra("preview",false)
 private val webKey get()=getString(R.string.amap_web_key)
 private val serviceHost get()=getString(R.string.amap_web_service_host)
 private val loadingTimeout=Runnable {if(!loaded && !isDestroyed && mapView!=null) mapFailure("地图加载超时","请检查网络或地图服务配置后重试。")}
 private val poll=object: Runnable {override fun run() {pollMap();if(resumed && mapView!=null) handler.postDelayed(this,500)}}
 override fun onCreate(state: Bundle?) {
  super.onCreate(state)
  val root=ui.column().apply {setBackgroundColor(ui.bg)}
  window.statusBarColor=android.graphics.Color.TRANSPARENT;window.navigationBarColor=android.graphics.Color.TRANSPARENT
  if(android.os.Build.VERSION.SDK_INT>=30) window.setDecorFitsSystemWindows(false)
  window.decorView.systemUiVisibility=View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
  root.setOnApplyWindowInsetsListener {v,insets->
   if(android.os.Build.VERSION.SDK_INT>=30) {val bars=insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout());v.setPadding(bars.left,bars.top,bars.right,bars.bottom);WindowInsets.CONSUMED}
   else {var left=insets.stableInsetLeft;var top=insets.stableInsetTop;var right=insets.stableInsetRight;var bottom=insets.stableInsetBottom
    if(android.os.Build.VERSION.SDK_INT>=28) insets.displayCutout?.let {left=maxOf(left,it.safeInsetLeft);top=maxOf(top,it.safeInsetTop);right=maxOf(right,it.safeInsetRight);bottom=maxOf(bottom,it.safeInsetBottom)}
    v.setPadding(left,top,right,bottom);insets}
  }
  val header=ui.row().apply {setPadding(ui.dp(16),ui.dp(8),ui.dp(16),ui.dp(8))}
  header.addView(ui.iconButton(R.drawable.ic_back,"返回") {finish()});ui.gap(header,12)
  val heading=ui.column();ui.label(heading,if(preview) "演示车辆位置" else "车辆位置",20f,ui.white,true);ui.space(heading,4);ui.label(heading,name,12f,ui.secondary).maxLines=1;ui.weighted(header,heading)
  header.addView(ui.iconButton(R.drawable.ic_info,"地图服务说明") {privacySettings()});ui.gap(header,6)
  refreshButton=ui.iconButton(R.drawable.ic_refresh,"刷新车辆位置") {readLocation()};header.addView(refreshButton);root.addView(header)
  mapHost=FrameLayout(this).apply {setBackgroundColor(ui.card)};root.addView(mapHost,LinearLayout.LayoutParams(-1,0,1f))
  failure=ui.panel(20).apply {gravity=Gravity.CENTER}
  failureScroll=ScrollView(this).apply {isFillViewport=true;setPadding(ui.dp(20),ui.dp(12),ui.dp(20),ui.dp(12));addView(failure)}
  mapHost.addView(failureScroll,FrameLayout.LayoutParams(-1,-1))
  val footer=ui.column().apply {setPadding(ui.dp(20),ui.dp(12),ui.dp(20),ui.dp(12))}
  status=ui.label(footer,"准备地图…",13f,ui.white,true).apply {maxLines=3}
  ui.space(footer,5);details=ui.label(footer,"显示车辆最近上报位置，以车辆实际位置为准。",11f,ui.secondary).apply {maxLines=3}
  val actions=ui.row();ui.space(footer,12)
  recenterButton=ui.action("回到车辆") {recenter()};actions.addView(recenterButton,LinearLayout.LayoutParams(0,-2,1f));ui.gap(actions,10)
  navigationButton=ui.action("打开导航") {navigate()};actions.addView(navigationButton,LinearLayout.LayoutParams(0,-2,1f));footer.addView(actions);root.addView(footer)
  setContentView(root);root.requestApplyInsets();setControls()
  if(!Regex("[A-HJ-NPR-Z0-9]{17}").matches(vin) || provider !in setOf("chery","jetour","qq")) {showFailure("无法读取此车辆位置","请返回车库重新选择车辆。");return}
  prepareMap()
 }
 private fun keyConfigured()=runCatching {WebMapPolicy.configuration(webKey,serviceHost);true}.getOrDefault(false)
 private fun prepareMap() {
   if(!keyConfigured()) {renderSystemLocationPanel();readLocation();return}
  if(!privacy.getBoolean("amap_web_v1",false)) {
   failure.removeAllViews();ui.label(failure,"在 App 内查看地图",18f,ui.white,true);ui.space(failure,12)
   ui.label(failure,"地图由高德提供。网页地图会连接高德及安全代理服务，车辆坐标用于地图显示，并产生必要的网络/设备信息。仅显示车辆上报位置，不申请手机定位权限。",14f,ui.secondary)
   ui.space(failure,14);failure.addView(ui.action("查看高德隐私政策") {openPrivacy()});ui.space(failure,8)
   failure.addView(ui.action("同意并显示地图",true) {
    if(privacy.edit().putBoolean("amap_web_v1",true).commit()) initializeMap() else status.text="同意状态保存失败，请重试"
   });ui.space(failure,8);failure.addView(ui.action("暂不使用") {finish()});failureScroll.visibility=View.VISIBLE;status.text="首次使用前，请阅读地图服务说明";return
  }
  initializeMap()
 }
 @Suppress("DEPRECATION")
 private fun initializeMap() {
  if(mapView!=null) return
  try {
   val view=WebView(this);mapView=view;val epoch=++pageEpoch
   view.setBackgroundColor(ui.card)
   view.settings.apply {
    javaScriptEnabled=true;domStorageEnabled=true;databaseEnabled=false;allowFileAccess=false;allowContentAccess=false
    allowFileAccessFromFileURLs=false;allowUniversalAccessFromFileURLs=false
    javaScriptCanOpenWindowsAutomatically=false;setSupportMultipleWindows(false);setGeolocationEnabled(false)
    mixedContentMode=WebSettings.MIXED_CONTENT_NEVER_ALLOW;cacheMode=WebSettings.LOAD_NO_CACHE;mediaPlaybackRequiresUserGesture=true
    safeBrowsingEnabled=true
   }
   // This is the app's only WebView; vehicle HTTP sessions never use its cookie storage.
   CookieManager.getInstance().setAcceptCookie(false)
   CookieManager.getInstance().setAcceptThirdPartyCookies(view,false)
   view.webChromeClient=object: WebChromeClient() {
    override fun onGeolocationPermissionsShowPrompt(origin: String?,callback: GeolocationPermissions.Callback?) {callback?.invoke(origin,false,false)}
    override fun onPermissionRequest(request: PermissionRequest?) {request?.deny()}
    override fun onShowFileChooser(webView: WebView?,callback: android.webkit.ValueCallback<Array<Uri>>?,params: FileChooserParams?): Boolean {callback?.onReceiveValue(null);return true}
   }
   val html=assets.open("map/index.html").bufferedReader().use {it.readText()}.replace("/*CHERY_CONFIG*/{}",WebMapPolicy.configuration(webKey,serviceHost))
   view.webViewClient=object: WebViewClient() {
    override fun shouldOverrideUrlLoading(v: WebView,request: WebResourceRequest)=true
    override fun shouldInterceptRequest(v: WebView,request: WebResourceRequest): WebResourceResponse? {
     if(request.isForMainFrame && WebMapPolicy.trustedDocument(request.url.toString(),serviceHost)) return WebResourceResponse("text/html","UTF-8",200,"OK",mapOf("Cache-Control" to "no-store","Content-Security-Policy" to WebMapPolicy.csp(serviceHost)),ByteArrayInputStream(html.toByteArray(Charsets.UTF_8)))
     return if(WebMapPolicy.resource(request.url.toString(),serviceHost)) null else WebResourceResponse("text/plain","UTF-8",403,"Blocked",emptyMap(),ByteArrayInputStream(ByteArray(0)))
    }
    override fun onPageFinished(v: WebView,url: String?) {
     if(mapView===v && epoch==pageEpoch && !WebMapPolicy.trustedDocument(url,serviceHost)) mapFailure("地图页面不可用","地图页面来源校验失败，请重试。")
    }
    override fun onReceivedError(v: WebView,r: WebResourceRequest,e: WebResourceError) {if(r.isForMainFrame && mapView===v) mapFailure("地图网络错误","请检查网络后重试。")}
    override fun onReceivedSslError(v: WebView,h: SslErrorHandler,e: SslError) {h.cancel();if(mapView===v) mapFailure("地图连接失败","地图服务安全连接未通过，请检查网络或稍后重试。")}
    override fun onRenderProcessGone(v: WebView,detail: RenderProcessGoneDetail): Boolean {if(mapView===v) mapFailure("地图组件已停止","请重试，或更新系统 WebView 后再试。");return true}
   }
   mapHost.addView(view,0,FrameLayout.LayoutParams(-1,-1))
   // HTTPS virtual origin gives the JS API a domain-bound referer. Coordinates are never in this URL.
   view.loadUrl(WebMapPolicy.document(serviceHost))
   failureScroll.visibility=View.GONE
   handler.postDelayed(loadingTimeout,25000);handler.removeCallbacks(poll);if(resumed) handler.post(poll)
   readLocation()
  } catch(_: Exception) {mapFailure("地图组件不可用","请更新系统 WebView，或检查网络后重试。")}
  catch(_: LinkageError) {mapFailure("地图组件不可用","请更新系统 WebView 后重试。")}
 }
 private fun pollMap() {
  val view=mapView ?: return;val epoch=pageEpoch
  view.evaluateJavascript("window.cheryMap ? window.cheryMap.status() : null") {value->
   if(mapView!==view || epoch!=pageEpoch || isDestroyed || isFinishing || !resumed) return@evaluateJavascript
   if(!preview && account!=null && !sameAccount()) {showFailure("账号已变化","请返回车库重新打开位置。");return@evaluateJavascript}
   try {
    val raw=JSONTokener(value ?: "null").nextValue() as? String ?: return@evaluateJavascript
    val current=WebMapPolicy.status(raw)
    if(current.error.isNotEmpty()) {mapFailure(if(current.error=="conversion") "坐标转换失败" else "地图加载失败",if(current.error=="conversion") "坐标转换服务未完成请求，未显示车辆标记或启用导航。请检查安全代理配置后重试。" else "请检查网络、JS API Key 或安全代理配置后重试。");return@evaluateJavascript}
    if(location!=null && pointToken.isNotEmpty() && deliveredToken!=pointToken) {
     deliveredToken=pointToken
     view.evaluateJavascript("window.cheryMap.setPoint("+WebMapPolicy.point(location!!,pointToken)+")",null)
    }
    loaded=current.ready
    if(loaded) handler.removeCallbacks(loadingTimeout)
    displayedPoint=if(current.token==pointToken && pointToken.isNotEmpty() && loaded) current.point else null
    updateStatus();setControls()
   } catch(_: Exception) {mapFailure("地图状态异常","请重新加载地图后重试。")}
  }
 }
 private fun setControls() {
  if(!::refreshButton.isInitialized) return
  refreshButton.isEnabled=!reading && mapView!=null;refreshButton.alpha=if(refreshButton.isEnabled) 1f else .4f
  val enabled=displayedPoint!=null && loaded && !reading
  for(view in listOf(recenterButton,navigationButton)) {view.isEnabled=enabled;view.alpha=if(enabled) 1f else .4f}
 }
  /**
   * 没有配置高德 Web（JS API）Key 时的定位兜底，也是地图引擎不可用时的统一降级面板。
   * 解析包没有内嵌地图，坐标展示 + 系统地图跳转就是等价实现，绝不出现死路。
   * 版式对齐解析包：车辆位置 / 地址 / 最后更新时间 / 更新时间戳 + 跳转按钮。
   */
  private fun renderSystemLocationPanel(point: VehicleLocation?=null, title: String="车辆位置", note: String="此安装包未配置高德地图 Key，先用系统地图查看车辆位置。") {
   val target=point ?: location
   failure.removeAllViews()
   ui.label(failure,title,19f,ui.white,true);ui.space(failure,6)
   ui.label(failure,note,12.5f,ui.secondary)
   ui.space(failure,16)
   if(target==null) {
    ui.label(failure,"正在读取车辆上报位置…",14f,ui.secondary)
   } else {
    val card=ui.column().apply {background=ui.shape(ui.tileSurface,16);setPadding(ui.dp(14),ui.dp(14),ui.dp(14),ui.dp(14))}
    ui.label(card,"坐标",11f,ui.secondary);ui.space(card,4)
    ui.label(card,String.format(java.util.Locale.ROOT,"%.6f, %.6f",target.latitude,target.longitude),17f,ui.white,true)
    ui.space(card,10)
    ui.label(card,"地址",11f,ui.secondary);ui.space(card,2)
    ui.label(card,"未提供（无逆地理编码源）",13f,ui.white,false)
    ui.space(card,8)
    ui.label(card,"最后更新时间",11f,ui.secondary);ui.space(card,2)
    ui.label(card,if(target.reportedAt.isNotBlank()) target.reportedAt else "未提供",13f,ui.white,false)
    ui.space(card,8)
    ui.label(card,"更新时间戳",11f,ui.secondary);ui.space(card,2)
    ui.label(card,java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss",java.util.Locale.ROOT).format(java.util.Date()),13f,ui.white,false)
    failure.addView(card);ui.space(failure,14)
    failure.addView(ui.action("用系统地图打开",true) {openSystemMap(target)});ui.space(failure,8)
    failure.addView(ui.action("复制坐标",false) {copyCoordinates(target)});ui.space(failure,8)
    failure.addView(ui.action("在高德网页中打开",false) {openAmapWeb(target)});ui.space(failure,8)
   }
   failure.addView(ui.action("返回",false) {finish()})
   failureScroll.visibility=View.VISIBLE
   status.text=if(target==null) "正在读取车辆位置…" else "已读取车辆位置"
  }
 private fun copyCoordinates(point: VehicleLocation) {
  val text=String.format(java.util.Locale.ROOT,"%.6f,%.6f",point.latitude,point.longitude)
  runCatching {
   (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager).setPrimaryClip(android.content.ClipData.newPlainText("车辆坐标",text))
  }
  Toast.makeText(this,"已复制坐标 $text",Toast.LENGTH_SHORT).show()
 }
 /** 系统地图：geo: URI 不需要任何 Key；没有地图 App 时自动退回高德网页。 */
 private fun openSystemMap(point: VehicleLocation) {
  val q=String.format(java.util.Locale.ROOT,"%.6f,%.6f",point.latitude,point.longitude)
  if(runCatching {startActivity(Intent(Intent.ACTION_VIEW,Uri.parse("geo:$q?q=$q(车辆位置)")));true}.getOrDefault(false)) return
  openAmapWeb(point)
 }
 private fun openAmapWeb(point: VehicleLocation) {
  val url=String.format(java.util.Locale.ROOT,"https://uri.amap.com/marker?position=%.6f,%.6f&name=车辆位置&coordinate=gaode&callnative=1",point.longitude,point.latitude)
  if(runCatching {startActivity(Intent(Intent.ACTION_VIEW,Uri.parse(url)));true}.getOrDefault(false)) return
  Toast.makeText(this,"没有可用的地图或浏览器",Toast.LENGTH_SHORT).show()
 }

 private fun readLocation() {
  if(reading || isDestroyed) return
  reading=true;val generation=++request;clearPoint();status.text="正在读取车辆上报位置…";setControls()
  VehicleExecution.executor.execute {
   try {
    val result=if(preview) VehicleLocation(31.2155,121.5510,runCatching {VehicleCoordinateSystem.valueOf(intent.getStringExtra("preview_coordinate_system") ?: "GCJ02")}.getOrDefault(VehicleCoordinateSystem.GCJ02),"演示数据") else {
     check(VehicleProviders.active(this)==provider) {"车辆服务已切换，请返回车库"}
     val service=VehicleProviders.service(this,provider);check(service.restore()) {"请先返回 App 登录"}
     val owner=service.accountTag();if(account!=null) check(owner==account) {"账号已变化，请返回车库"};account=owner
     val car=service.vehicles().singleOrNull {it.optString("vin")==vin} ?: error("车辆不属于当前账号")
     check((provider in setOf("chery","jetour") && car.optString("platform") in setOf("0","1","2")) || (provider=="qq" && car.optString("platform")=="qq")) {"当前车辆平台暂不支持位置查询"}
     val point=service.mapLocation(vin)
     check(VehicleProviders.active(this)==provider && service.accountTag()==owner && WidgetStore.currentAccount(this,provider)==owner) {"账号已变化，请返回车库"}
     point
    }
    runOnUiThread {
     if(isDestroyed || isFinishing || generation!=request) return@runOnUiThread
     reading=false
     if(!preview && !sameAccount()) {showFailure("账号已变化","请返回车库重新打开位置。");return@runOnUiThread}
     try {display(result)} catch(_: Exception) {clearPoint();status.text="位置显示失败，请刷新重试";setControls()}
    }
   } catch(e: Exception) {runOnUiThread {
    if(isDestroyed || isFinishing || generation!=request) return@runOnUiThread
    reading=false;clearPoint();status.text=VehicleService.message(e);details.text="本次未取得有效位置，已清除旧标记。";setControls()
   }}
  }
 }
 private fun sameAccount()=VehicleProviders.active(this)==provider && runCatching {WidgetStore.currentAccount(this,provider)==account}.getOrDefault(false)
 private fun display(point: VehicleLocation) {
  if(mapView==null) {location=point;displayedPoint=point;renderSystemLocationPanel(point);updateStatus();setControls();return}
  location=point;displayedPoint=null;pointToken=UUID.randomUUID().toString();deliveredToken=""
  updateStatus();setControls()
 }
 private fun updateStatus() {
  val point=location ?: return
  status.text=if(point.system==VehicleCoordinateSystem.UNKNOWN) "车辆上报位置 · 坐标类型未注明，可能存在偏移" else if(preview) "演示位置 · 不代表真实车辆" else "车辆最近上报位置"
  details.text=if(point.reportedAt.isNotBlank()) "车辆上报时间：${point.reportedAt}" else "接口未提供上报时间；此位置不是手机实时定位。"
  if(!loaded) status.text=status.text.toString()+" · 底图加载中"
  else if(displayedPoint==null) status.text=status.text.toString()+" · 正在绘制位置"
 }
 private fun recenter() {if(displayedPoint!=null) mapView?.evaluateJavascript("window.cheryMap && window.cheryMap.recenter()",null)}
 private fun clearPoint() {pointToken="";deliveredToken="";location=null;displayedPoint=null;mapView?.let {runCatching {it.evaluateJavascript("window.cheryMap && window.cheryMap.clear()",null)}};setControls()}
  private fun showFailure(title: String,message: String) {
   ++request;reading=false;clearPoint();disposeMap();failure.removeAllViews();failureScroll.visibility=View.VISIBLE
   ui.label(failure,title,19f,ui.white,true);ui.space(failure,10);ui.label(failure,message,14f,ui.secondary);ui.space(failure,18)
   failure.addView(ui.action("重试") {prepareMap()})
   status.text=title;details.text="车辆位置不会自动跳转到其他 App。";setControls()
  }
  /**
   * 地图引擎不可用时统一走这里：退化为解析包同款的「坐标展示 + 系统地图跳转」面板，
   * 绝不出现死路。保留最近一次读到的坐标供展示与跳转。
   */
  private fun mapFailure(title: String,message: String) {
   ++request;reading=false;displayedPoint=null;disposeMap()
   renderSystemLocationPanel(location,title,message)
   status.text=if(location!=null) "$title · 已切换为系统地图查看" else title
   details.text=message+"；可点下方按钮用系统地图或高德网页查看车辆位置。";setControls()
  }
 private fun navigate() {
  if(!preview && !sameAccount()) {showFailure("账号已变化","请返回车库重新打开位置。");return}
  val point=displayedPoint ?: return
  val open={val uri=Uri.parse("https://uri.amap.com/navigation").buildUpon().appendQueryParameter("to","${point.longitude},${point.latitude},车辆位置").appendQueryParameter("mode","car").appendQueryParameter("coordinate","gaode").appendQueryParameter("src",getString(R.string.app_name)).build()
   try {startActivity(Intent(Intent.ACTION_VIEW,uri))} catch(_: android.content.ActivityNotFoundException) {Toast.makeText(this,"没有可用的导航应用或浏览器",Toast.LENGTH_LONG).show()}}
  if(location?.system==VehicleCoordinateSystem.UNKNOWN) AlertDialog.Builder(this).setTitle("导航位置可能有偏移").setMessage("车辆未注明坐标类型，地图使用原始上报坐标。请核实车辆位置后再导航。").setNegativeButton("取消",null).setPositiveButton("继续导航") {_,_->open()}.show() else open()
 }
 private fun privacySettings(): AlertDialog {
  val dialog=AlertDialog.Builder(this).setTitle("高德地图服务").setMessage("仅在此页面加载地图。车辆坐标用于地图显示，不申请手机定位权限。可查看隐私政策或撤回地图服务同意。")
   .setNegativeButton("关闭",null).setNeutralButton("隐私政策") {_,_->openPrivacy()}
  if(privacy.getBoolean("amap_web_v1",false)) dialog.setPositiveButton("撤回同意") {_,_->
   if(privacy.edit().remove("amap_web_v1").commit()) {
    ++request;reading=false;clearPoint();disposeMap();prepareMap()
   } else status.text="设置保存失败，请重试"
  }
  return dialog.show()
 }
 private fun openPrivacy() {try {startActivity(Intent(Intent.ACTION_VIEW,Uri.parse("https://lbs.amap.com/pages/privacy/")))} catch(_: android.content.ActivityNotFoundException) {Toast.makeText(this,"请使用浏览器查看高德开放平台隐私政策",Toast.LENGTH_LONG).show()}}
 private fun disposeMap() {
  handler.removeCallbacks(loadingTimeout);handler.removeCallbacks(poll);++pageEpoch;loaded=false
  val view=mapView;mapView=null
  view?.let {
   mapHost.removeView(it)
   runCatching {it.stopLoading();it.loadUrl("about:blank")}
   runCatching {it.clearHistory();it.clearCache(true)}
   runCatching {it.removeAllViews();it.destroy()}
  }
  runCatching {WebStorage.getInstance().deleteAllData()}
 }
 override fun onResume() {super.onResume();resumed=true;mapView?.onResume();handler.removeCallbacks(poll);if(mapView!=null) handler.post(poll);if(!preview && account!=null && !sameAccount()) {showFailure("账号已变化","请返回车库重新打开位置。")}}
 override fun onPause() {resumed=false;handler.removeCallbacks(poll);mapView?.onPause();super.onPause()}
 override fun onDestroy() {++request;handler.removeCallbacksAndMessages(null);disposeMap();super.onDestroy()}
}

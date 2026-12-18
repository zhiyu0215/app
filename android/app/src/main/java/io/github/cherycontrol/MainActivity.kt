package io.github.cherycontrol

import android.app.Activity
import android.app.Dialog
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.text.Editable
import android.text.TextWatcher
import android.text.InputType
import android.view.*
import android.view.inputmethod.InputMethodManager
import android.widget.*
import io.github.cheryvehiclesdk.CheryException
import io.github.cheryvehiclesdk.CommandTicket
import org.json.JSONObject
import java.util.concurrent.Executors
import kotlin.math.roundToInt

class MainActivity: Activity() {
    private val ui by lazy { UiKit(this) }
    private val homeKey by lazy { HomeKey(this) }
    private val handler=Handler(Looper.getMainLooper())
    private lateinit var service: VehicleGateway
    private lateinit var root: LinearLayout
    private lateinit var scroll: ScrollView
    private val preferences by lazy {getSharedPreferences("preferences",MODE_PRIVATE)}
    private val smsCooldown by lazy {SmsCooldown({preferences.getLong(if(provider=="qq") "qq.smsCooldownUntil" else "smsCooldownUntil",0)},{check(preferences.edit().putLong(if(provider=="qq") "qq.smsCooldownUntil" else "smsCooldownUntil",it).commit())})}
    private val provider get()=VehicleProviders.active(this)
    private val miniLogin get()=provider=="chery" && CheryLoginSettings.mini(this)
    private var deviceVerification=false
    private var ready=false
    private var initialSync=false
    private var initialAccount: String?=null
    private var needsVehicleList=false
    private val garageCache by lazy { GarageCache(SecureStore(applicationContext)) }
    private var busy=false
    /**
     * 蓝牙通道是否还值得优先尝试。车辆对蓝牙控车帧常静默丢弃（身份/条件不满足），
     * 一旦本次运行里没拿到回执就关掉，后续直接走云端，避免每次都要先干等超时。
     */
    private var bleControlTrusted=true
    private var loggedIn=false
    private var preview=false
    private var cars=emptyList<JSONObject>()
    private var permissions=VehiclePermissionProfile.from(JSONObject())
    private var selected: JSONObject?=null
        set(value) {
            field=value
            permissions=VehiclePermissionProfile.from(value ?: JSONObject())
        }
    private var restoredVIN: String?=null
    private var snapshot=JSONObject()
    private var smsMode=true
    private var phone=""
    private var secret=""
    private var notice=""
    private var noticeKind="info"
    private var operationTitle="正在连接…"
    private var activeAction: Action?=null
    private var checkingGroup=""
    private var foreground=false
    private var interactionGeneration=0
    private var temperature=24
    private var minutes=10
    private val climateByVIN=mutableMapOf<String,Pair<Int,Int>>()
    private val previewStates=mutableMapOf<String,JSONObject>()
    private var overlay: Dialog?=null
    private var refreshQueued=false
    private var refreshing=false
    /** 后台刷新 / 同步进行中：不锁界面，只用于阻止重复触发（busy 只留给真实车控指令）。 */
    private var syncing=false
    private var lastRefreshAt=0L
    /** 从后台回到前台时，距上次车况刷新超过该间隔（10 分钟）才静默刷新一次；不再定时刷新。 */
    private val resumeRefreshInterval=10*60*1000L
    /** 静默刷新进行中的标记：不弹加载横幅、不置忙、不打断正在进行的车控操作。 */
    private var silentRefreshing=false
    private var guideOpening=false
    // 车辆页折叠状态：胎压、车况详情、权限明细、车辆安全
    private var vehicleTyreOpen=false
    /** 首页「操作日志」：真实下发的指令，按需求保留历史（本机存储，上限 50 条）。 */
    private val recentOps: List<String> get()=OperationLog.labels(this)
    private var vehicleDetailOpen=true
    private var vehiclePermOpen=false
    private var vehicleSafetyOpen=false
    private var homeFileScope: String?=null
    private var homeFileExport: String?=null
    private var homeRestore: Pair<String,String>?=null
    private var pendingSlider: io.github.cheryvehiclesdk.SliderSession?=null
    private var homeCanvas: HomeCanvas?=null
    private var studioTab="home"
    /** 首页当前背景色（画布或车图底色），底部导航条与系统栏都要跟它同色，才算铺满。 */
    private var homeBackdrop: Int?=null
    /** 承载内容与底部导航条的外层容器，改背景色时一起刷。 */
    private var chrome: LinearLayout?=null
    private var appearanceStamp=""
    private fun actionTitle(action: Action)=if(stsp() && action==Action.START) "启动发动机" else action.title
    private fun stsp()=selected?.let(VehiclePresentation::stsp)==true

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        studioTab=state?.getString("studioTab")?.takeIf {it in listOf("home","vehicle","profile")} ?: "home"
        homeFileScope=state?.getString("homeFileScope");homeFileExport=state?.getString("homeFileExport")
        state?.getString("homeDraftScope")?.let {key->state.getString("homeDraft")?.let {homeRestore=key to it}}
        DiagnosticLog.initialize(applicationContext)
        CrashGuard.install(applicationContext)
        runCatching {WidgetRefreshSchedule.ensure(this)}
        runCatching {VehicleAlertSchedule.ensure(this)}
        restoredVIN=state?.getString("selectedVIN")
        deviceVerification=provider=="zhiyun" && state?.getBoolean("deviceVerification",false)==true
        phone=state?.getString("phone") ?: "";smsMode=state?.getBoolean("smsMode",true) ?: true
        ui.edgeToEdge(window)
        if(applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE!=0 && intent.getBooleanExtra("widget_preview",false)) getSharedPreferences("widget_debug",MODE_PRIVATE).edit().putBoolean("enabled",true).commit()
        preview=applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE!=0 && (intent.getBooleanExtra("preview",false)||intent.getBooleanExtra("preview_login",false))
        if(preview) {
            ready=true;seedPreview();loggedIn=!intent.getBooleanExtra("preview_login",false);render(false)
        } else {
            restoreSession()
            UpdateDiscovery.check(applicationContext) {
                if(!isDestroyed && !isFinishing) showUpdateBanner()
            }
        }
        window.decorView.post {reportPreviousCrash()}
    }
    /** 上次启动崩溃过就摊开堆栈，用户直接复制即可反馈，不必再靠描述猜。 */
    private fun reportPreviousCrash() {
        val trace=CrashGuard.last(this) ?: return
        CrashGuard.clear(this)
        runCatching {
            DiagnosticLog.current?.record("crash.previous",JSONObject().put("head",trace.lineSequence().filter {it.isNotBlank()}.take(6).joinToString(" | ").take(600)))
        }
        val head=trace.lineSequence().firstOrNull {it.contains("Exception") || it.contains("Error")}?.take(120) ?: "未知异常"
        try {
            val dialog=ui.sheet(this,"上次启动异常") {content,_->
                content.addView(ui.text("App 上次提前退出，已记下堆栈。反馈时把下面内容复制出来即可定位。",13f,ui.secondary))
                ui.space(content,12)
                content.addView(ui.text(trace.lineSequence().take(28).joinToString("\n"),10f,ui.white).apply {
                    typeface=android.graphics.Typeface.MONOSPACE
                    setTextIsSelectable(true)
                })
                ui.space(content,16)
                content.addView(ui.action("复制堆栈",true) {copyToClipboard("崩溃堆栈",trace)})
            }
            handler.postDelayed({if(!isFinishing && !isDestroyed) runCatching {dialog.show()}},600)
        } catch(e: Throwable) {
            Toast.makeText(this,"上次启动异常：$head",Toast.LENGTH_LONG).show()
        }
    }

    // Resolve the local session before constructing either the login form or its captcha WebView.
    private fun restoreSession() {
        val splash=FrameLayout(this).apply { setBackgroundColor(ui.bg) }
        splash.addView(ImageView(this).apply {
            setImageResource(R.drawable.app_icon)
            contentDescription=getString(R.string.app_name)
            background=ui.shape(radius=18)
            clipToOutline=true
        },FrameLayout.LayoutParams(ui.dp(68),ui.dp(68),Gravity.CENTER))
        setContentView(splash)
        val channel=provider
        val preferred=restoredVIN
        var gateway: VehicleGateway?=null
        var signedIn=false
        var account: String?=null
        var garage: GarageCache.Garage?=null
        var failure: Exception?=null
        VehicleExecution.execute({
            try {
                val local=VehicleProviders.service(applicationContext,channel)
                gateway=local
                signedIn=local.restore()
                if(signedIn) {
                    garage=runCatching {
                        val followed=runCatching {WidgetFollow.target(applicationContext)}.getOrNull()
                        val tag=local.accountTag()
                        account=tag
                        garageCache.read(channel,tag,preferred,followed)
                    }.getOrNull()
                } else {
                    runCatching {HomeQuickActions(applicationContext).synchronize(channel,emptyList(),local,false)}
                }
            } catch(e: Exception) {failure=e}
        },{
            runOnUiThread {
                if(isFinishing || isDestroyed) return@runOnUiThread
                if(provider!=channel) {recreate();return@runOnUiThread}
                gateway?.let { service=it }
                ready=failure==null && ::service.isInitialized
                loggedIn=ready && signedIn
                if(loggedIn) {
                    garage?.let(::showGarage)
                    initialAccount=account
                    initialSync=true
                    quietTask(if(snapshot.length()>0) "上次车况 · 正在更新" else "正在同步车辆…",{loadCars()})
                } else {
                    failure?.let {notice=VehicleService.message(it);noticeKind="error"}
                    render(false)
                }
            }
        })
    }
    override fun onSaveInstanceState(out: Bundle) {out.putString("studioTab",studioTab);out.putString("homeFileScope",homeFileScope);out.putString("homeFileExport",homeFileExport);homeCanvas?.state()?.let {out.putString("homeDraftScope",homeCanvas?.scope);out.putString("homeDraft",it)};out.putBoolean("deviceVerification",deviceVerification);out.putString("phone",phone);out.putString("selectedVIN",selected?.optString("vin"));out.putBoolean("smsMode",smsMode);super.onSaveInstanceState(out)}
    @Deprecated("Platform back callback") override fun onBackPressed() {if(homeCanvas?.editing==true) homeCanvas?.exit() else if(loggedIn && studioTab!="home") {studioTab="home";render(false)} else super.onBackPressed()}
    override fun onDestroy() {pendingSlider?.cancel();pendingSlider=null;io.github.cheryvehiclesdk.SliderCaptchaDialog.clearPrepared();handler.removeCallbacksAndMessages(null);overlay?.dismiss();super.onDestroy()}
    override fun onResume() {
        super.onResume();foreground=true
        homeKey.resume()
        val stamp=AppTheme.hex(this)+getSharedPreferences("appearance",MODE_PRIVATE).all.toString()
        if(appearanceStamp!=stamp) {appearanceStamp=stamp;if(::scroll.isInitialized) render()}
        // 只在「首次进入」和「后台离开超过 10 分钟」时静默刷新车况，普通切后台再回来不再触发。
        val sinceLast=android.os.SystemClock.elapsedRealtime()-lastRefreshAt
        if(ready && loggedIn && !initialSync && overlay?.isShowing!=true && !preview
            && (lastRefreshAt==0L || sinceLast>=resumeRefreshInterval)) silentRefresh()
        maybeShowControlGuide()
    }
    override fun onPause() {homeKey.pause();foreground=false;interactionGeneration++;super.onPause()}
    private fun pending(): CommandTicket?=if(ready && !preview && ::service.isInitialized) service.pending else null
    private fun supported()=selected?.optString("platform") in listOf("0","1","2","zhiyun","qq")
    private fun canControl()=homeCanvas?.editing!=true && ready && !busy && !needsVehicleList && supported() && pending()==null
    private fun seedPreview() {
        cars=listOf(JSONObject().put("vin","LVTDEMA1234567890").put("vehicleName","瑞虎 8 PRO").put("platform",0),JSONObject().put("vin","LVTDEMA1234567891").put("vehicleName","探索 06").put("platform",1))
        if(intent.getBooleanExtra("preview_electric",false)) cars[0].put("powerType",1).put("vehicleName","纯电车型演示")
        if(intent.getBooleanExtra("preview_stsp",false)) cars[0].put("platform",2).put("powerType",2).put("vehicleName","STSP混动车型演示")
        if(provider=="qq") cars=cars.map {JSONObject(it.toString()).put("platform","qq").put("vehicleName","QQ3演示车")}
        if(provider=="qq") {temperature=25;minutes=5}
        selected=cars[0];snapshot=previewState()
        if(VehiclePresentation.electric(selected!!)) snapshot.put("electricitySurplus",39).put("pureElectricRange",201).put("electricitymileageCltc",258).put("electricitymileageWltc",215).put("oilSurplus",65535)
    }
    private fun previewState(): JSONObject {
        val vin=selected!!.getString("vin")
        val result=previewStates.getOrPut(vin) {JSONObject().put("doorLock","0").put("engineState","0").put("airState","1").put("windowStatus","0").put("oilSurplus","76").put("mileageSurplus","528").put("odometer","12860").put("time","演示 · 08:55")}
        if(intent.getBooleanExtra("preview_telemetry",false)) result.put("leftFrontTyrekPa",246).put("rightFrontTyrekPa",255).put("leftRearTyrekPa",248).put("rightRearTyrekPa",249).put("lFrontTyreTemp",24).put("rFrontTyreTemp",25).put("lRearTyreTemp",23).put("rRearTyreTemp",24).put("frontLeftDoor","1").put("frontRightDoor","0").put("backLeftDoor","0").put("backRightDoor","0").put("trunkDoor","0")
        if(intent.getBooleanExtra("preview_stsp",false)) result.put("electricitySurplus",70.4).put("electricitymileage",135)
        if(provider=="qq") result.put("electricitySurplus",62).put("pureElectricRange",218)
        if(intent.getBooleanExtra("preview_telemetry",false)) result.put("frontLeftWindowState",1).put("frontRightWindowState",2).put("backLeftWindowState",2).put("backRightWindowState",2).put("averageFuel","8.4")
        return VehiclePresentation.snapshot(result,selected!!.optString("platform"))
    }
    private fun task(title: String,work: ()->Unit,done: ()->Unit={}) {
        if(busy) return
        busy=true;operationTitle=title;render()
        var failure: Exception?=null
        VehicleExecution.execute({
            try {work()} catch(e: Exception) {
                failure=e
                if(e is SessionExpiredException) runCatching {garageCache.clear(provider)}
            }
            runCatching {VehicleWidgetProvider.renderAll(this)}
            if(::service.isInitialized && !preview) runCatching {HomeQuickActions(this).synchronize(provider,cars,service,loggedIn)}
        },{
            runOnUiThread {
                if(isFinishing || isDestroyed) return@runOnUiThread
                busy=false;activeAction=null;sceneRunning=false;initialSync=false;initialAccount=null
                failure?.let {
                    if(it is io.github.cheryvehiclesdk.ZhiyunException && it.code=="0843") {deviceVerification=true;smsCooldown.clear();secret=""}
                    if(it is SessionExpiredException) {loggedIn=false;cars=emptyList();selected=null;snapshot=JSONObject();climateByVIN.clear();refreshQueued=false}
                    notice=VehicleService.message(it);noticeKind=if(pending()!=null) "pending" else "error"
                }
                render()
                if(failure==null) done()
                if(refreshQueued && !refreshing) {refreshQueued=false;requestRefresh()}
            }
        })
    }
    /**
     * 后台刷新 / 同步：**不置 busy**，因此整页保持可操作（不置灰、不禁用车控、不挡滚动），
     * 只在顶部通知条显示进行中的文案。busy 从此只服务于真实车控指令防连点。
     * 与 task() 的区别：完成时不重置 busy / activeAction / sceneRunning，避免打断
     * 用户在此期间下发的车控指令。
     */
    private fun quietTask(title: String,work: ()->Unit) {
        if(syncing) {refreshQueued=true;return}
        syncing=true;refreshing=true;operationTitle=title;render()
        var failure: Exception?=null
        VehicleExecution.execute({
            try {work()} catch(e: Exception) {
                failure=e
                if(e is SessionExpiredException) runCatching {garageCache.clear(provider)}
            }
            runCatching {VehicleWidgetProvider.renderAll(this)}
            if(::service.isInitialized && !preview) runCatching {HomeQuickActions(this).synchronize(provider,cars,service,loggedIn)}
        },{
            runOnUiThread {
                if(isFinishing || isDestroyed) return@runOnUiThread
                syncing=false;refreshing=false;initialSync=false;initialAccount=null
                lastRefreshAt=android.os.SystemClock.elapsedRealtime()
                refreshQueued=false
                val error=failure
                if(error==null) {
                    if(noticeKind=="error") {notice="";noticeKind="info"}
                } else {
                    if(error is SessionExpiredException) {loggedIn=false;cars=emptyList();selected=null;snapshot=JSONObject();climateByVIN.clear()}
                    else {notice=VehicleService.message(error);noticeKind=if(pending()!=null) "pending" else "error"}
                }
                render()
            }
        })
    }
    private fun saveOfflineCache() {
        if (preview || !loggedIn) return
        runCatching {
            garageCache.save(provider,service.accountTag(),cars,selected?.optString("vin").orEmpty(),snapshot)
            val legacy=getSharedPreferences("chery_offline_cache", MODE_PRIVATE)
            if(legacy.contains("cars_$provider")) legacy.edit().remove("cars_$provider")
                .remove("selected_$provider").remove("snapshot_$provider").apply()
        }
    }
    private fun showGarage(garage: GarageCache.Garage) {
        cars=garage.cars
        selected=garage.selected
        snapshot=garage.snapshot
        if(provider=="qq") {temperature=25;minutes=5}
    }
    private fun refreshSelected(justListed: Boolean=false) {
        val car=selected ?: return
        val vin=car.getString("vin")
        val gateway=service
        permissions=VehiclePermissionProfile.from(car)
        val listedGateway=if(justListed) gateway as? VehicleService else null
        if(listedGateway!=null) acceptSnapshot(vin,listedGateway.stateAfterListing(car)) else readSnapshot(vin)
        if("permissions" !in VehicleData.keys(car)) return
        val response=try {
            if(listedGateway!=null) listedGateway.permissions(vin) else gateway.readData("permissions",vin)
        } catch(e: SessionExpiredException) {
            throw e
        } catch(_: Exception) {
            // A permissions outage must not discard a valid vehicle snapshot.
            return
        }
        if(selected===car && loggedIn && service===gateway)
            permissions=VehiclePermissionProfile.from(car,response)
    }
    private fun readSnapshot(vin: String)=acceptSnapshot(vin,service.state(vin))
    private fun acceptSnapshot(vin: String,fresh: JSONObject): JSONObject {
        runCatching {WidgetStore.cacheSnapshot(this,vin,fresh)}
        if(selected?.optString("vin")==vin) {
            snapshot=fresh
            // 车辆自身已上报天窗状态 → 本车确有天窗（权限列表偶尔缺 209xx，用真实上报兜底）
            if(!permissions.sunroof && listOf("sunroofStatus","sunroofState","skylightStatus","sunroofOperateState").any {fresh.has(it) && !fresh.isNull(it)}) permissions=permissions.copy(sunroof=true)
            saveOfflineCache()
            // 车况一到手就判定提醒并推送（同一条提醒有 1 小时冷却，不会刷屏）
            if(!preview) runCatching {VehicleAlertPoll.post(applicationContext,fresh,selected,vin)}
        }
        return fresh
    }
    private fun invalidateSnapshot(vin: String) {
        val empty=JSONObject()
        if(selected?.optString("vin")==vin) {snapshot=empty;saveOfflineCache()}
        runCatching {WidgetStore.cacheSnapshot(this,vin,empty,"车况未取得，请刷新")}
    }
    private fun loadCars() {
        val account=service.accountTag()
        val followed=runCatching {WidgetFollow.target(this)}.getOrNull()?.takeIf {
            it.optString("provider")==provider && it.optString("account")==account
        }
        val oldVin=selected?.optString("vin")
        val previous=oldVin ?: restoredVIN ?: followed?.optString("vin")
        cars=try {service.vehicles()} catch(e: Exception) {
            if(e is SessionExpiredException) throw e
            needsVehicleList=true
            if(selected==null) showGarage(garageCache.read(provider,account,previous,null) ?: throw e)
            showOfflineNotice()
            return
        }
        needsVehicleList=false
        selected=cars.firstOrNull {it.optString("vin")==previous} ?: cars.singleOrNull()
        val vin=selected?.optString("vin")
        if(vin==null || vin!=oldVin) snapshot=JSONObject()
        if(provider=="qq") {temperature=25;minutes=5}
        if(supported()) {
            if(initialSync && vin!=oldVin) runOnUiThread {
                if(initialSync && !isDestroyed && !isFinishing) render(false)
            }
            try {
                refreshSelected(justListed=true)
            } catch(e: Exception) {
                if(e is SessionExpiredException) throw e
                // Keep the authoritative list. Only the selected vehicle's snapshot may be reused.
                if(snapshot.length()==0 && vin!=null) {
                    snapshot=garageCache.read(provider,account,vin,null)?.snapshot ?: JSONObject()
                }
                saveOfflineCache()
                showOfflineNotice()
            }
        } else {
            snapshot=JSONObject()
            saveOfflineCache()
        }
        lastRefreshAt=android.os.SystemClock.elapsedRealtime()
    }
    private fun showOfflineNotice() {
        notice=when {
            needsVehicleList -> "车辆列表未更新，暂时无法控车，请下拉刷新"
            snapshot.length()>0 -> "车况更新失败，显示上次车况"
            else -> "暂时无法更新车况，请稍后重试"
        }
        noticeKind="info"
    }
    private fun requestRefresh() {
        if(!loggedIn || !supported() || refreshing || initialSync) return
        if(busy) {refreshQueued=true;return}
        if(android.os.SystemClock.elapsedRealtime()-lastRefreshAt<700) return
        refresh(false)
    }
    /**
     * 刷新车况。手动刷新同样走后台静默通路：不置 busy，页面全程可滚动可车控。
     * 旧版走 task() 会把整页 alpha 压到 0.42 并禁用全部可点项，等于把用户锁在加载态。
     */
    private fun refresh(manual: Boolean=true) {
        if(!supported()) return
        if(preview) {snapshot=previewState();render();return}
        if(!manual) {silentRefresh();return}
        if(syncing) return
        quietTask("正在刷新车况…",{
            if(needsVehicleList) {notice="";loadCars()} else refreshSelected()
        })
    }
    /**
     * 静默刷新：不显示加载横幅、不置忙、不打断正在进行的操作，数据回来后直接重绘。
     * 只用于「首次进入」与「后台离开超过 10 分钟回来」两种场景。
     */
    private fun silentRefresh() {
        if(!ready || !loggedIn || preview || busy || syncing || silentRefreshing || needsVehicleList) return
        if(!supported() || !::service.isInitialized) return
        silentRefreshing=true
        var failure: Throwable?=null
        VehicleExecution.execute({
            failure=runCatching {refreshSelected()}.exceptionOrNull()
            if(failure is SessionExpiredException) runCatching {garageCache.clear(provider)}
            runCatching {VehicleWidgetProvider.renderAll(this)}
        },{
            runOnUiThread {
                if(isFinishing || isDestroyed) return@runOnUiThread
                silentRefreshing=false
                lastRefreshAt=android.os.SystemClock.elapsedRealtime()
                val error=failure
                if(error==null) {
                    if(noticeKind=="error") notice=""
                    if(::scroll.isInitialized) render()
                } else {
                    notice=VehicleService.message(error as? Exception ?: Exception(error));noticeKind="error";render()
                }
            }
        })
    }
    private fun render(preserveScroll: Boolean=true) {
        val y=if(preserveScroll && ::scroll.isInitialized) scroll.scrollY else 0
        scroll=RefreshScrollView(this).apply {canRefresh={loggedIn && studioTab!="profile" && !busy && !syncing && supported()};onRefresh={refresh()};setBackgroundColor(ui.bg);isFillViewport=true;clipToPadding=true;overScrollMode=View.OVER_SCROLL_IF_CONTENT_SCROLLS}
        paintHomeBackground(ui.bg,ui.white)
        root=ui.column().apply {setPadding(ui.dp(18),ui.dp(12),ui.dp(18),ui.dp(24));layoutTransition=null}
        scroll.addView(root)
        if(loggedIn) {
            val backdrop=homeBackdrop ?: ui.bg
            val shell=ui.column().apply {setBackgroundColor(backdrop)}
            chrome=shell
            shell.addView(scroll,LinearLayout.LayoutParams(-1,0,1f))
            val navigation=studioNavigation()
            // 导航条底色铺到屏幕最后一行像素，只让里面的图标文字避开「小白条」
            ui.padBarInsets(navigation,padBottom=true,padHorizontal=false)
            shell.addView(navigation)
            setContentView(shell);ui.edgeToEdge(window)
            // 内容区只避开状态栏与刘海，底部留给导航条自己留白
            ui.padBarInsets(scroll,padTop=true,padBottom=false)
        } else {
            setContentView(scroll);ui.edgeToEdge(window)
            ui.padBarInsets(scroll,padBottom=true,padIme=true)
        }
        if(!preview && ready && !busy && (!loggedIn || !needsVehicleList) && ::service.isInitialized) runCatching {
            val car=selected
            val target=if(loggedIn && car!=null && supported()) JSONObject().put("provider",provider).put("account",service.accountTag()).put("vin",car.getString("vin")).put("name",carName(car)).put("car",JSONObject(car.toString())).put("temperature",temperature).put("minutes",minutes) else null
            WidgetFollow.sync(this,target,snapshot)
        }
        if(!preview && ready && !busy) {
            val car=selected?.takeIf {loggedIn && provider=="chery" && !miniLogin}
            homeKey.select(car,car?.let {carName(it)}.orEmpty(),car?.let {service.accountTag()}.orEmpty())
        }
        if(initialSync && selected==null && studioTab!="profile") {
            ui.label(root,if(studioTab=="vehicle") "车辆" else "爱车",25f,ui.white,true)
            ui.space(root,18)
            noticeView(root)
        } else if(loggedIn) when(studioTab) {"vehicle"->studioVehicle();"profile"->profileContent(root,null);else->dashboard()} else loginPage()
        scroll.post {scroll.scrollTo(0,y);maybeShowControlGuide()}
    }
    private fun maybeShowControlGuide() {
        if(homeCanvas?.editing==true || isFinishing || isDestroyed || !foreground || guideOpening || !ready || !loggedIn || !supported() || busy || VehicleExecution.isBusy || overlay?.isShowing==true || pending()!=null) return
        if(getSharedPreferences("control_guide",MODE_PRIVATE).getBoolean("seen.v1",false)) return
        guideOpening=true
        startActivity(Intent(this,ControlGuideActivity::class.java).putExtra("stsp",stsp()))
    }
    private fun showUpdateBanner() {
        if(!::root.isInitialized || UpdateDiscovery.offer==null || root.findViewWithTag<View>("update-banner")!=null) return
        val row=ui.listRow("发现新版本 ${UpdateDiscovery.offer!!.version}","查看更新说明",R.drawable.ic_download,!busy) {openUpdates()}.apply {tag="update-banner";background=ui.shape(0xFF22382C.toInt(),16)}
        root.addView(row,0)
    }
    private fun noticeView(parent: LinearLayout) {
        val progress=busy || syncing
        if(notice.isBlank() && !progress) return
        val color=when(noticeKind) {"error"->ui.red;"pending"->ui.orange;else->ui.mint}
        val panel=ui.panel(14,Color.argb(20,Color.red(color),Color.green(color),Color.blue(color)),16).apply {tag="home-status"}
        val row=ui.row()
        if(progress) row.addView(ProgressBar(this).apply {indeterminateTintList=ColorStateList.valueOf(ui.mint)},LinearLayout.LayoutParams(ui.dp(20),ui.dp(20)))
        else row.addView(ui.icon(if(noticeKind=="error") R.drawable.ic_error else R.drawable.ic_check,20,color))
        ui.gap(row,10);ui.weighted(row,ui.text(if(progress) operationTitle else notice,13f,color));panel.addView(row)
        if(busy && sceneRunning) {
            ui.space(panel,10)
            panel.addView(ui.action(if(sceneCancelled) "正在停止后续步骤" else "停止组合",false,!sceneCancelled) {sceneCancelled=true;render()})
        }
        parent.addView(panel);ui.space(parent,14)
    }
    private fun loginPage() {
        if(provider=="chery") runCatching {io.github.cheryvehiclesdk.SliderCaptchaDialog.prepare(this)}
        ui.space(root,36)
        val brand=ui.row();brand.addView(ImageView(this).apply {setImageResource(R.drawable.app_icon);clipToOutline=true;background=ui.shape(radius=11)},LinearLayout.LayoutParams(ui.dp(40),ui.dp(40)))
        ui.gap(brand,12);brand.addView(ui.text(getString(R.string.app_name),18f,ui.white,true));root.addView(brand);ui.space(root,28)
        ui.label(root,"连接你的爱车",34f,ui.white,true);ui.space(root,12)
        ui.label(root,when(provider) {"jetour"->"捷途账号 · 密码 / 短信登录";"qq"->"奇瑞QQ · 图片验证与短信登录";"zhiyun"->"智云互联 · 短信登录";else->"奇瑞账号 · NTSP / DTSP"},13f,ui.secondary);ui.space(root,16)
        val providerCard=ui.panel(0)
        providerCard.addView(ui.listRow("车辆服务：${VehicleProviders.title(provider)}","点击切换账号体系",R.drawable.ic_car,!busy) {chooseProvider()})
        root.addView(providerCard);ui.space(root,16)
        if(deviceVerification) {ui.label(root,"需要验证本机：先获取设备验证码，验证后重新获取登录码。",13f,ui.orange);ui.space(root,12)}
        val tabs=ui.row().apply {background=ui.shape(ui.card,12);setPadding(ui.dp(4),ui.dp(4),ui.dp(4),ui.dp(4))}
        (if(provider in setOf("zhiyun","qq") || miniLogin) listOf("验证码登录") else listOf("验证码登录","密码登录")).forEachIndexed {i,title ->
            val chosen=if(i==0) smsMode else !smsMode
            val tab=ui.text(title,14f,if(chosen) ui.white else ui.secondary,chosen).apply {isSelected=chosen;gravity=Gravity.CENTER;minHeight=ui.dp(38);if(chosen) background=ui.shape(ui.accentSurface,9)}
            ui.interactive(tab,!busy) {smsMode=i==0;secret="";notice="";render()};ui.weighted(tabs,tab)
        };root.addView(tabs);ui.space(root,20)
        val fields=ui.panel(4)
        val phoneField=entry("11 位手机号",InputType.TYPE_CLASS_PHONE).apply {setText(phone);setAutofillHints(View.AUTOFILL_HINT_USERNAME)}
        fields.addView(phoneField,LinearLayout.LayoutParams(-1,ui.dp(57)));ui.line(fields,16)
        val inputRow=ui.row()
        val secretField=entry(if(smsMode) "短信验证码" else "账号密码",if(smsMode) InputType.TYPE_CLASS_NUMBER else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD).apply {setText(secret);setAutofillHints(if(smsMode) "smsOTPCode" else View.AUTOFILL_HINT_PASSWORD)}
        ui.weighted(inputRow,secretField,57)
        val send=ui.text("获取验证码",13f,ui.mint,true).apply {gravity=Gravity.CENTER;minHeight=ui.dp(48);setPadding(ui.dp(8),0,ui.dp(12),0)}
        val submit=ui.action(if(deviceVerification) "验证本机" else if(smsMode) "验证码登录" else "密码登录",true,false) {
            if(busy) return@action
            val value=secret;secret="";(getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(secretField.windowToken,0)
            if(preview) {loggedIn=true;notice="";render(false)}
            else task("正在安全登录…",{
                if(provider=="zhiyun" && deviceVerification) {service.verifyDevice(phone.trim(),value);deviceVerification=false;smsCooldown.clear();notice="本机验证完成，请重新获取登录验证码"}
                else {service.login(phone.trim(),value,smsMode);loggedIn=true;notice="";selected=null;loadCars()}
            })
        }
        fun validity() {
            val validPhone=Regex("[0-9]{11}").matches(phone.trim())
            val validSecret=if(smsMode) secret.length>=4 && secret.isNotBlank() else secret.isNotEmpty()
            submit.isEnabled=ready && !busy && validPhone && validSecret;submit.alpha=if(submit.isEnabled) 1f else .4f
            send.isEnabled=ready && !busy && validPhone && smsCooldown.remainingSeconds()==0;send.alpha=if(send.isEnabled) 1f else .45f
            send.text=if(smsCooldown.remainingSeconds()>0) "${smsCooldown.remainingSeconds()}s 后重发" else "获取验证码"
        }
        phoneField.addTextChangedListener(watcher {if(phone!=it) {phone=it;secret="";secretField.setText("")};validity()})
        secretField.addTextChangedListener(watcher {secret=it;validity()})
        if(smsMode) {
            send.setOnClickListener {requestSMS()};inputRow.addView(send)
            handler.postDelayed(object: Runnable {override fun run() {if(isDestroyed || !send.isAttachedToWindow) return;validity();handler.postDelayed(this,1000)}},1000)
        }
        fields.addView(inputRow);root.addView(fields);ui.space(root,18)
        noticeView(root);root.addView(submit);validity();ui.space(root,16)
        val links=ui.row().apply {gravity=Gravity.CENTER}
        val update=ui.text("版本与更新",13f,ui.secondary,true).apply {gravity=Gravity.CENTER;minHeight=ui.dp(44);setPadding(ui.dp(14),ui.dp(8),ui.dp(14),ui.dp(8))}
        ui.interactive(update) {openUpdates()}
        links.addView(update)
        root.addView(links);ui.space(root,16);ui.label(root,"非官方独立客户端。密码和验证码仅用于本次登录，不会保存；凭证安全保存在本机。",12f,ui.secondary)
        if(!ready && !busy) root.addView(ui.action("重新初始化") {recreate()})
    }
    private fun watcher(change: (String)->Unit)=object: TextWatcher {override fun beforeTextChanged(s: CharSequence?,start: Int,count: Int,after: Int) {};override fun onTextChanged(s: CharSequence?,start: Int,before: Int,count: Int) {change(s.toString())};override fun afterTextChanged(s: Editable?) {}}
    private fun entry(hintText: String,type: Int)=EditText(this).apply {
        hint=hintText;inputType=type;setSingleLine();textSize=16f;setTextColor(ui.white);setHintTextColor(ui.secondary);background=null
        setPadding(ui.dp(16),ui.dp(12),ui.dp(12),ui.dp(12));isEnabled=!busy;imeOptions=android.view.inputmethod.EditorInfo.IME_ACTION_DONE
    }
    private fun requestSMS() {
        if(busy || pendingSlider!=null || smsCooldown.remainingSeconds()>0)return
        if(provider=="qq") {requestQQImage();return}
        val target=phone.trim();val targetProvider=provider;val targetMini=miniLogin;val generation=interactionGeneration
        var needsSlider=false
        try {smsCooldown.begin()} catch(_:Exception) {notice="冷却状态保存失败，请重试";noticeKind="error";render();return}
        task("正在发送验证码…",{
            try {
                if(preview && intent.getBooleanExtra("preview_sms_captcha",false))throw LoginRequestFailure("获取短信验证码失败",200,"400","滑动验证失败")
                if(!preview) {if(targetProvider=="zhiyun" && deviceVerification)service.sendDeviceCode(target) else service.sms(target,null)}
                notice="验证码请求已受理，请查收短信。";noticeKind="success"
            } catch(e:Exception) {
                if(targetProvider=="chery" && SmsFailurePolicy.requiresSlider(e)) {smsCooldown.clear();needsSlider=true;notice="服务端要求安全验证，请完成滑块后获取短信。";noticeKind="info"}
                else {val outcome=SmsFailurePolicy.outcome(e);if(outcome==SmsFailurePolicy.Outcome.REJECTED)smsCooldown.clear();notice=when(outcome) {SmsFailurePolicy.Outcome.RATE_LIMITED->SmsFailurePolicy.limitHint;SmsFailurePolicy.Outcome.REJECTED->VehicleService.message(e);else->VehicleService.message(e)+"；短信可能已发送，请查收并等待倒计时。不会自动重发。"};noticeKind="error"}
            }
        },{
            if(needsSlider && foreground && generation==interactionGeneration && provider==targetProvider && phone.trim()==target && miniLogin==targetMini)requestCherySlider()
        })
    }
    private fun requestCherySlider() {
        if(pendingSlider!=null || busy || smsCooldown.remainingSeconds()>0)return
        val target=phone.trim();val mini=miniLogin
        val session=runCatching {io.github.cheryvehiclesdk.SliderSession(target)}.getOrElse {notice="请输入11位手机号";render();return}
        pendingSlider=session
        try {
            overlay=io.github.cheryvehiclesdk.SliderCaptchaDialog.show(this,session) {result->
                if(pendingSlider!==session) {session.cancel();return@show}
                pendingSlider=null;overlay=null
                if(isDestroyed || isFinishing || !foreground || provider!="chery" || phone.trim()!=target || miniLogin!=mini || busy || smsCooldown.remainingSeconds()>0) {session.cancel();return@show}
                result.fold({completed->
                    if(completed!==session || completed.status!="verified") {session.cancel();notice="验证已过期，未发送短信";render();return@fold}
                    try {smsCooldown.begin()} catch(_:Exception) {session.cancel();notice="冷却状态保存失败，未发送短信";render();return@fold}
                    task("正在发送验证码…",{
                        if(session.status!="verified") {smsCooldown.clear();notice="验证已过期，未发送短信，请重新获取";noticeKind="info";return@task}
                        try {
                            if(preview) {session.cancel();notice="演示：滑块已完成，未发送短信"} else {service.smsSlider(target,session);notice="验证码请求已受理，请查收短信。"}
                            noticeKind="success"
                        } catch(e:Exception) {
                            val outcome=SmsFailurePolicy.outcome(e)
                            if(outcome==SmsFailurePolicy.Outcome.REJECTED)smsCooldown.clear()
                            notice=when(outcome) {SmsFailurePolicy.Outcome.RATE_LIMITED->SmsFailurePolicy.limitHint;SmsFailurePolicy.Outcome.REJECTED->VehicleService.message(e);else->VehicleService.message(e)+"；短信可能已发送，请查收并等待倒计时，不会自动重发。"};noticeKind="error"
                        }
                    })
                },{error->session.cancel();notice=SliderFailureFeedback.message(error);noticeKind=if(SliderFailureFeedback.cancelled(error)) "info" else "error";render()})
            }
        } catch(_:Exception) {pendingSlider=null;session.cancel();notice="无法打开滑块验证，请更新 Android System WebView 后重试。";noticeKind="error";render()}
    }
    private fun requestQQImage() {
        val target=phone.trim();val generation=interactionGeneration
        if(!Regex("[0-9]{11}").matches(target)) return
        var image: android.graphics.Bitmap?=null
        task("正在获取QQ图片验证码…",{image=if(preview) QQImageDialog.demo() else QQImageDialog.decode(service.imageChallenge(target))},{
            if(!foreground || generation!=interactionGeneration || provider!="qq" || phone.trim()!=target) return@task
            image?.let {overlay=QQImageDialog.show(this,it) {answer->
                if(!foreground || generation!=interactionGeneration || provider!="qq" || phone.trim()!=target || busy || smsCooldown.remainingSeconds()>0) return@show
                try {smsCooldown.begin()} catch(_: Exception) {notice="冷却状态保存失败";render();return@show}
                task("正在发送QQ登录短信…",{
                    try {if(!preview) service.sms(target,JSONObject().put("imageCode",answer));notice=if(preview) "演示：未发送短信" else "短信请求已受理，请查收";noticeKind="success"}
                    catch(e: Exception) {val outcome=SmsFailurePolicy.outcome(e);if(outcome==SmsFailurePolicy.Outcome.REJECTED) smsCooldown.clear();notice=if(outcome==SmsFailurePolicy.Outcome.RATE_LIMITED) SmsFailurePolicy.limitHint else VehicleService.message(e)+(if(outcome==SmsFailurePolicy.Outcome.UNCERTAIN) "；短信可能已发送，不会自动重发" else "");noticeKind="error"}
                })
            }}
        })
    }
    private fun bindQQVehicle() {
        if(provider!="qq" || busy) return
        val input=EditText(this).apply {hint="已授权车辆完整17位VIN";setSingleLine();filters=arrayOf(android.text.InputFilter.AllCaps(),android.text.InputFilter.LengthFilter(17))}
        val d=android.app.AlertDialog.Builder(this).setTitle("绑定已授权QQ车辆").setMessage("QQ暂不能自动获取车辆。请输入本人已授权车辆的17位VIN，验证车况后保存本地绑定；不会新增服务端授权。").setView(input).setNegativeButton("取消",null).setPositiveButton("验证并绑定",null).create()
        d.setOnShowListener {d.getButton(-1).setOnClickListener {val vin=input.text.toString().trim();if(!Regex("[A-HJ-NPR-Z0-9]{17}").matches(vin)) input.error="请输入有效VIN" else {d.dismiss();task("正在核对QQ车辆…",{if(preview) {notice="演示模式不绑定真实车辆";return@task};service.bindAuthorizedVehicle(vin);restoredVIN=vin;loadCars()})}}};d.show()
    }
    private fun paintHomeBackground(color: Int,foreground: Int) {
        // 背景色一律「铺满」：内容容器、外层容器同一色，系统栏透明后下面看到的就是这个颜色
        homeBackdrop=color
        scroll.setBackgroundColor(color)
        chrome?.setBackgroundColor(color)
        val light=Color.red(color)*.299+Color.green(color)*.587+Color.blue(color)*.114>160
        ui.setBarIcons(light)
        if(::root.isInitialized) {
            ((root.findViewWithTag<View>("home-recovery") as? LinearLayout)?.getChildAt(0) as? TextView)?.setTextColor(foreground)
            if(light) {root.findViewWithTag<View>("home-status")?.background=ui.shape(ui.card);for(i in 0 until root.childCount) {val child=root.getChildAt(i);if(child is TextView && child.tag=="home-warning")child.setTextColor(0xFF874000.toInt())}}
        }
    }
    private fun homeScope()=provider+":"+(if(preview) "preview" else initialAccount ?: service.accountTag())+":"+(selected?.optString("vin") ?: "none")
    private fun homeControls(block: HomeBlock)=ControlArea(this,homeScope()+(if(block.kind=="legacy_custom") "" else ":home:"+block.id),selected!!.optString("platform"),{if(homeCanvas?.editing!=true) executeConfigured(it)},{render()},VehiclePresentation.electric(selected!!),snapshot,checkingGroup.ifEmpty {activeAction?.let(WidgetToggle::group).orEmpty()},permissions)
    private fun stspFeatures() {
        overlay=showSheet("STSP 模式与能源") {body,dialog->
            val list=ui.column().apply {background=ui.shape(ui.tileSurface,14,ui.border);clipToOutline=true}
            STSPFeatureOptions.names.entries.forEachIndexed {idx,(feature,title)->
                if(idx>0) ui.line(list,52)
                val icon=when {
                    feature.contains("cool") || feature.contains("warm") || feature.contains("clean") || feature.contains("steril") || feature.contains("health") -> R.drawable.ic_fan
                    feature.contains("power") || feature.contains("charge") || feature.contains("discharge") -> R.drawable.ic_power
                    feature.contains("light") -> R.drawable.ic_find
                    else -> R.drawable.ic_car
                }
                list.addView(ui.listRow(title,"选择参数后核对发送",icon,canControl()) {
                    dialog.dismiss();val action=STSPFeatureOptions.PREFIX+feature
                    overlay=showSheet(title) {form,picker->
                        ui.label(form,STSPFeatureOptions.hint(action),13f,ui.orange);ui.space(form,14)
                        val fields=STSPFeatureOptions.spec(action)!!.getJSONObject("fields");val read=linkedMapOf<String,()->Int?>()
                        fields.keys().forEach {k->
                            val choices=ControlParameterOptions.choices(action,k)!!
                            ui.label(form,when(k) {"enabled"->"开关";"soc"->"充电上限";else->"灯效方案"},13f,ui.secondary,true);ui.space(form,6)
                            val spinner=ui.spinner(listOf("请选择")+choices.map {it.second})
                            form.addView(spinner,LinearLayout.LayoutParams(-1,ui.dp(48)));ui.space(form,12)
                            read[k]={choices.getOrNull(spinner.selectedItemPosition-1)?.first?.toInt()}
                        }
                        ui.space(form,8);form.addView(ui.action("核对并继续",true,canControl()) {val parameters=JSONObject();read.forEach {(k,r)->r()?.let {parameters.put(k,it)}};val c=ConfiguredControl(title=title,action=action,parameters=STSPFeatureOptions.normalized(action,parameters));runCatching {ConfiguredControl.validate(c,"2")}.fold({picker.dismiss();executeConfigured(c)},{Toast.makeText(this,it.message ?: "请选择完整参数",Toast.LENGTH_LONG).show()})})
                    }
                })
            }
            body.addView(list)
        }
    }
    private fun studioNavigation(): View {
        val container=ui.column().apply {setBackgroundColor(ui.card);elevation=ui.dp(4).toFloat()}
        container.addView(View(this).apply {setBackgroundColor(ui.border)},LinearLayout.LayoutParams(-1,ui.dp(1)))
        val nav=ui.row().apply {setPadding(ui.dp(12),ui.dp(6),ui.dp(12),ui.dp(6))}
        listOf(Triple("home","爱车",R.drawable.ic_car),Triple("vehicle","车辆",R.drawable.ic_grid),Triple("profile","我的",R.drawable.ic_person)).forEach {(key,title,icon)->
            val active=studioTab==key
            val tab=ui.column().apply {gravity=Gravity.CENTER;minimumHeight=ui.dp(52);contentDescription=title;isSelected=active}
            val iconPill=FrameLayout(this).apply {
                if(active) background=ui.shape(Color.argb(if(ui.light) 24 else 38,Color.red(ui.mint),Color.green(ui.mint),Color.blue(ui.mint)),999)
                addView(ui.icon(icon,21,if(active)ui.mint else ui.secondary),FrameLayout.LayoutParams(ui.dp(21),ui.dp(21),Gravity.CENTER))
            }
            tab.addView(iconPill,LinearLayout.LayoutParams(ui.dp(52),ui.dp(30)).apply {gravity=Gravity.CENTER_HORIZONTAL})
            ui.space(tab,3)
            tab.addView(ui.text(title,11f,if(active)ui.mint else ui.secondary,active).apply {gravity=Gravity.CENTER;maxLines=1;setAutoSizeTextTypeUniformWithConfiguration(10,15,1,android.util.TypedValue.COMPLEX_UNIT_SP)},LinearLayout.LayoutParams(-1,-2))
            ui.interactive(tab,homeCanvas?.editing!=true) {if(studioTab!=key) {studioTab=key;render(false)}};ui.weighted(nav,tab)
        }
        container.addView(nav)
        return container
    }
    private fun openStudioDiy() {studioTab="home";render(false);homeCanvas?.begin()}
    private fun studioHeader(title: String) {val row=ui.row();ui.weighted(row,ui.text(title,25f,ui.white,true));row.addView(ui.iconButton(R.drawable.ic_refresh,"刷新车况",!busy) {refresh()});root.addView(row);ui.space(root,18)}
    @Volatile private var sceneCancelled=false
    private var sceneRunning=false
    private fun sceneStepIcon(step: SceneStep): Int = when(step) {
        SceneStep.AIR_ON,SceneStep.AIR_OFF,SceneStep.VENT_SEAT -> R.drawable.ic_fan
        SceneStep.VENT,SceneStep.DEFROST -> R.drawable.ic_wind
        SceneStep.LOCK -> R.drawable.ic_lock
        SceneStep.UNLOCK -> R.drawable.ic_unlock
        SceneStep.CLOSE -> R.drawable.ic_raise
        SceneStep.OPEN -> R.drawable.ic_lower
        SceneStep.FIND -> R.drawable.ic_find
        SceneStep.TAIL_OPEN -> R.drawable.ic_car
        else -> R.drawable.ic_power
    }
    private fun sceneCard(compact:Boolean=false) {
        val scenes=VehicleScene.load(this)
        if(compact) {
            if(scenes.isEmpty()) return
            val strip=ui.row().apply {setPadding(ui.dp(2),ui.dp(2),ui.dp(2),ui.dp(2))}
            scenes.forEachIndexed {i,scene->
                if(i>0) ui.gap(strip,8)
                val iconRes=scene.steps.firstOrNull()?.let(::sceneStepIcon) ?: R.drawable.ic_power
                val pill=ui.row().apply {
                    gravity=Gravity.CENTER_VERTICAL
                    background=ui.shape(ui.card,999,ui.border)
                    setPadding(ui.dp(12),ui.dp(8),ui.dp(13),ui.dp(8))
                    if(ui.light) elevation=ui.dp(2).toFloat()
                    addView(ui.icon(iconRes,14,ui.mint))
                    ui.gap(this,6)
                    addView(ui.text(scene.name,12f,ui.white,true).apply {maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END})
                    ui.interactive(this,canControl()) {showScene(scene)}
                    isLongClickable=true
                    setOnLongClickListener {
                        android.app.AlertDialog.Builder(this@MainActivity)
                            .setTitle(scene.name)
                            .setItems(arrayOf("立即执行","编辑组合","删除组合")) { _, which ->
                                when(which) {
                                    0 -> showScene(scene)
                                    1 -> editScene(scene)
                                    2 -> confirm("删除组合？","确认删除「${scene.name}」吗？","删除") {
                                        VehicleScene.save(this@MainActivity,VehicleScene.load(this@MainActivity).filter {it.id!=scene.id})
                                        render(false)
                                    }
                                }
                            }.show()
                        true
                    }
                }
                strip.addView(pill,LinearLayout.LayoutParams(-2,-2))
            }
            if(scenes.isNotEmpty()) ui.gap(strip,8)
            val addBtn=FrameLayout(this).apply {
                background=ui.shape(ui.card,999,ui.border)
                if(ui.light) elevation=ui.dp(2).toFloat()
                contentDescription="新建一键组合"
                addView(ui.icon(R.drawable.ic_plus,14,ui.secondary),FrameLayout.LayoutParams(ui.dp(14),ui.dp(14),Gravity.CENTER))
                ui.interactive(this,!busy) {editScene(null)}
            }
            strip.addView(addBtn,LinearLayout.LayoutParams(ui.dp(34),ui.dp(34)))
            root.addView(android.widget.HorizontalScrollView(this).apply {
                isHorizontalScrollBarEnabled=false;overScrollMode=View.OVER_SCROLL_NEVER
                addView(strip)
            })
            ui.space(root,12)
            return
        }
        val header=ui.row()
        ui.weighted(header,ui.text("一键组合场景",13f,ui.secondary,true))
        if(scenes.isEmpty()) {
            val resetBtn=ui.text("恢复默认",12f,ui.secondary,true).apply {
                setPadding(ui.dp(8),ui.dp(4),ui.dp(8),ui.dp(4))
                ui.interactive(this,!busy) {VehicleScene.save(this@MainActivity,VehicleScene.defaults());render(false)}
            }
            header.addView(resetBtn);ui.gap(header,6)
        }
        val newBtn=ui.pill("＋ 新建",ui.mint).apply {contentDescription="新建一键组合"}
        ui.interactive(newBtn,!busy) {editScene(null)}
        header.addView(newBtn)
        root.addView(header);ui.space(root,8)
        val list=ui.panel(0,ui.card,20)
        if(scenes.isEmpty()) {
            list.addView(ui.text("暂无一键组合，点击右上角「＋ 新建」或「恢复默认」。",13f,ui.secondary).apply {
                gravity=Gravity.CENTER;setPadding(ui.dp(16),ui.dp(20),ui.dp(16),ui.dp(20))
            })
        } else {
            scenes.forEachIndexed {i,scene->
                if(i>0) ui.line(list,58)
                val iconRes=scene.steps.firstOrNull()?.let(::sceneStepIcon) ?: R.drawable.ic_power
                val itemRow=ui.row().apply {setPadding(ui.dp(14),ui.dp(12),ui.dp(12),ui.dp(12))}
                val iconBox=FrameLayout(this).apply {
                    background=ui.shape(Color.argb(36,Color.red(ui.mint),Color.green(ui.mint),Color.blue(ui.mint)),10)
                    addView(ui.icon(iconRes,16,ui.mint),FrameLayout.LayoutParams(ui.dp(16),ui.dp(16),Gravity.CENTER))
                }
                val mainTap=ui.row().apply {
                    addView(iconBox,LinearLayout.LayoutParams(ui.dp(34),ui.dp(34)));ui.gap(this,12)
                    val info=ui.column()
                    ui.label(info,scene.name,15f,ui.white,true)
                    ui.space(info,3)
                    ui.label(info,scene.summary(),11f,ui.secondary).apply {maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END}
                    ui.weighted(this,info)
                    ui.interactive(this,canControl()) {showScene(scene)}
                }
                ui.weighted(itemRow,mainTap);ui.gap(itemRow,8)
                val editTag=ui.text("改",11f,ui.secondary,true).apply {
                    gravity=Gravity.CENTER;background=ui.shape(ui.tileSurface,999)
                    ui.interactive(this,!busy) {editScene(scene)}
                }
                itemRow.addView(editTag,LinearLayout.LayoutParams(ui.dp(28),ui.dp(28)));ui.gap(itemRow,6)
                val delTag=ui.text("删",11f,ui.red,true).apply {
                    gravity=Gravity.CENTER;background=ui.shape(Color.argb(32,Color.red(ui.red),Color.green(ui.red),Color.blue(ui.red)),999)
                    ui.interactive(this,!busy) {
                        confirm("删除组合？","确认删除「${scene.name}」吗？","删除") {
                            VehicleScene.save(this@MainActivity,VehicleScene.load(this@MainActivity).filter {it.id!=scene.id})
                            render(false)
                        }
                    }
                }
                itemRow.addView(delTag,LinearLayout.LayoutParams(ui.dp(28),ui.dp(28)))
                list.addView(itemRow)
            }
        }
        root.addView(list);ui.space(root,16)
    }
    private fun editSceneList() {
        val items=VehicleScene.load(this)
        overlay=showSheet("组合场景") {body,dialog->
            val list=ui.column().apply {background=ui.shape(ui.tileSurface,14,ui.border);clipToOutline=true}
            items.forEachIndexed {i,scene->
                if(i>0) ui.line(list,52)
                val row=ui.row().apply {setPadding(ui.dp(12),ui.dp(10),ui.dp(10),ui.dp(10))}
                val icon=scene.steps.firstOrNull()?.let(::sceneStepIcon) ?: R.drawable.ic_power
                val tap=ui.row().apply {
                    addView(ui.icon(icon,18,ui.mint));ui.gap(this,10)
                    val info=ui.column()
                    ui.label(info,scene.name,14f,ui.white,true);ui.space(info,2)
                    ui.label(info,scene.summary(),11f,ui.secondary).apply {maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END}
                    ui.weighted(this,info)
                    ui.interactive(this) {dialog.dismiss();editScene(scene)}
                }
                ui.weighted(row,tap);ui.gap(row,8)
                val delBtn=ui.text("删",11f,ui.red,true).apply {
                    gravity=Gravity.CENTER;background=ui.shape(Color.argb(32,Color.red(ui.red),Color.green(ui.red),Color.blue(ui.red)),999)
                    ui.interactive(this) {
                        VehicleScene.save(this@MainActivity,VehicleScene.load(this@MainActivity).filter {it.id!=scene.id})
                        dialog.dismiss();render(false)
                    }
                }
                row.addView(delBtn,LinearLayout.LayoutParams(ui.dp(28),ui.dp(28)))
                list.addView(row)
            }
            body.addView(list);ui.space(body,16)
            body.addView(ui.action("＋ 新建场景",true) {dialog.dismiss();editScene(null)})
        }
    }
    private fun editScene(existing:VehicleScene?) {
        val steps=(existing?.steps ?: emptyList()).toMutableList()
        overlay=showSheet(if(existing==null) "新建组合" else "编辑组合") {body,dialog->
            ui.label(body,"组合名称",13f,ui.secondary,true);ui.space(body,6)
            val name=EditText(this).apply {
                hint="例如：冬季暖车";setText(existing?.name.orEmpty());setSingleLine()
                textSize=15f;setTextColor(ui.white);setHintTextColor(ui.secondary)
                background=ui.shape(ui.tileSurface,12,ui.border)
                setPadding(ui.dp(14),ui.dp(12),ui.dp(14),ui.dp(12))
                filters=arrayOf(android.text.InputFilter.LengthFilter(20))
            }
            body.addView(name,LinearLayout.LayoutParams(-1,ui.dp(48)));ui.space(body,14)
            ui.label(body,"空调目标温度",13f,ui.secondary,true);ui.space(body,6)
            val temp=ui.spinner((16..30).map {"空调 $it ℃"}).apply {setSelection(((existing?.temperature ?: 24)-16).coerceIn(0,14))}
            body.addView(temp,LinearLayout.LayoutParams(-1,ui.dp(48)));ui.space(body,16)
            ui.label(body,"执行步骤（按顺序依次执行）",13f,ui.secondary,true);ui.space(body,6)
            val list=ui.column().apply {background=ui.shape(ui.tileSurface,14,ui.border);clipToOutline=true}
            fun draw() {
                list.removeAllViews()
                if(steps.isEmpty()) {
                    list.addView(ui.text("暂未添加操作，请点击下方按钮添加",13f,ui.secondary).apply {gravity=Gravity.CENTER;setPadding(ui.dp(16),ui.dp(18),ui.dp(16),ui.dp(18))})
                } else {
                    steps.forEachIndexed {i,a->
                        if(i>0) ui.line(list,14)
                        val row=ui.row().apply {setPadding(ui.dp(12),ui.dp(10),ui.dp(10),ui.dp(10))}
                        val num=ui.text("${i+1}",11f,ui.mint,true).apply {
                            gravity=Gravity.CENTER
                            background=ui.shape(Color.argb(36,Color.red(ui.mint),Color.green(ui.mint),Color.blue(ui.mint)),999)
                        }
                        row.addView(num,LinearLayout.LayoutParams(ui.dp(22),ui.dp(22)));ui.gap(row,10)
                        row.addView(ui.icon(sceneStepIcon(a),16,ui.mint));ui.gap(row,8)
                        ui.weighted(row,ui.text(a.title,14f,ui.white,true))
                        if(i>0) {
                            val up=ui.text("↑",13f,ui.secondary,true).apply {
                                gravity=Gravity.CENTER;background=ui.shape(ui.card,999)
                                ui.interactive(this) {steps[i]=steps[i-1];steps[i-1]=a;draw()}
                            }
                            row.addView(up,LinearLayout.LayoutParams(ui.dp(26),ui.dp(26)));ui.gap(row,6)
                        }
                        val rm=ui.text("×",14f,ui.red,true).apply {
                            gravity=Gravity.CENTER;background=ui.shape(Color.argb(32,Color.red(ui.red),Color.green(ui.red),Color.blue(ui.red)),999)
                            ui.interactive(this) {steps.removeAt(i);draw()}
                        }
                        row.addView(rm,LinearLayout.LayoutParams(ui.dp(26),ui.dp(26)))
                        list.addView(row)
                    }
                }
            }
            draw()
            body.addView(list);ui.space(body,12)
            body.addView(ui.action("＋ 添加操作") {
                if(steps.size>=12) {Toast.makeText(this,"最多添加 12 个操作",Toast.LENGTH_SHORT).show();return@action}
                ui.sheet(this,"选择操作") {pickerBody,pickerDialog->
                    val options=ui.column().apply {background=ui.shape(ui.tileSurface,14,ui.border);clipToOutline=true}
                    SceneStep.values().forEachIndexed {idx,step->
                        if(idx>0) ui.line(options,52)
                        options.addView(ui.listRow(step.title,"",sceneStepIcon(step),true) {steps.add(step);draw();pickerDialog.dismiss()})
                    }
                    pickerBody.addView(options)
                }
            })
            ui.space(body,16)
            body.addView(ui.action("保存",true) {
                if(name.text.isBlank() || steps.isEmpty()) {Toast.makeText(this,"填写名称并添加操作",Toast.LENGTH_SHORT).show();return@action}
                val scene=VehicleScene(existing?.id ?: java.util.UUID.randomUUID().toString(),name.text.toString().trim(),steps.toList(),temp.selectedItemPosition+16)
                VehicleScene.save(this,VehicleScene.load(this).filter {it.id!=scene.id}+scene)
                dialog.dismiss();render()
            })
            if(existing!=null) {
                ui.space(body,10)
                val del=ui.text("删除该组合",15f,ui.red,true).apply {
                    gravity=Gravity.CENTER;minHeight=ui.dp(48);setPadding(ui.dp(16),ui.dp(10),ui.dp(16),ui.dp(10))
                    background=ui.shape(Color.argb(26,Color.red(ui.red),Color.green(ui.red),Color.blue(ui.red)),14,ui.red)
                    layoutParams=LinearLayout.LayoutParams(-1,-2)
                }
                ui.interactive(del) {
                    confirm("删除组合？","确认删除「${existing.name}」吗？","删除") {
                        VehicleScene.save(this,VehicleScene.load(this).filter {it.id!=existing.id})
                        dialog.dismiss();render()
                    }
                }
                body.addView(del)
            }
        }
    }
    private fun showScene(scene:VehicleScene) {
        val car=selected ?: return
        val steps=scene.steps.filterNot {VehiclePresentation.electric(car) && it in listOf(SceneStep.START,SceneStep.STOP)}
        if(steps.isEmpty() || steps.any {!it.allows(car)}) {Toast.makeText(this,"当前车辆不支持组合中的操作，请编辑后重试",Toast.LENGTH_LONG).show();return}
        if(preview) {confirm("演示组合",scene.summary(),"演示执行") {notice="演示：${scene.summary()}，未发送指令";render()};return}
        val vin=car.getString("vin");val boundService=service;val generation=interactionGeneration;val boundProvider=provider;val boundAccount=if(preview) "preview" else service.accountTag()
        fun current()=foreground && generation==interactionGeneration && provider==boundProvider && selected?.optString("vin")==vin && service===boundService && (preview || service.accountTag()==boundAccount)
        confirm("执行「${scene.name}」？",steps.joinToString(" → ") {it.title}+"\nVIN 尾号 ${vin.takeLast(4)}；失败、结果未知或离开页面时停止后续步骤。纯电车型跳过发动机操作。","按顺序执行") {
            if(!canControl() || !current() || VehicleExecution.isBusy)return@confirm
            if(preview) {notice="演示：${scene.summary()}，未发送指令";render();return@confirm}
            sceneCancelled=false;sceneRunning=true
            task("正在执行「${scene.name}」…",{
                SceneSequence.run(steps,{current() && !sceneCancelled}) {i,action->
                    check(boundService.pending==null) {"存在待确认指令，组合已停止"}
                    runOnUiThread {if(current()) {operationTitle="${scene.name} · ${i+1}/${steps.size} · ${action.title}";render()}}
                    action.basic?.let {boundService.submit(it,vin,scene.temperature,15)} ?: boundService.submitConfigured(action.configured(car.optString("platform")),vin)
                    val result=boundService.receipt(true)
                    check(result.status=="success" && boundService.pending==null) {"${action.title}：${VehicleService.resultMessage(result)}；已停止后续步骤"}
                    true
                }
                snapshot=readSnapshot(vin);notice="${scene.name} · 全部完成";noticeKind="success"
            },{sceneRunning=false})
        }
    }
    private fun studioHome() {
        val header=ui.row().apply {gravity=Gravity.CENTER_VERTICAL}
        val name=ui.column()
        val nameRow=ui.row().apply {gravity=Gravity.CENTER_VERTICAL}
        ui.label(nameRow,selected?.let {carName(it)} ?: "选择爱车",24f,ui.white,true)
        // 蓝牙钥匙徽标：解析包位置为车辆名称右侧（原为右上角）
        if(!preview && provider=="chery" && selected!=null) homeKey.addTo(nameRow,ui,!busy)
        name.addView(nameRow)
        ui.space(name,5)
        val statusRow=ui.row().apply {gravity=Gravity.CENTER_VERTICAL}
        val plateRaw=selected?.let {
            it.optString("licensenum").ifBlank { it.optString("licensePlate") }.ifBlank { snapshot.optString("licensePlate") }
        }.orEmpty().trim()
        val isElecHeader=selected?.let { VehiclePresentation.electric(it) } == true
        if(plateRaw.isNotBlank()) {
            statusRow.addView(ui.plateBadge(plateRaw, isElecHeader))
            ui.gap(statusRow,7)
        }
        val lockNextHeader=WidgetToggle.next("LOCK",snapshot)
        val isLockedHeader=lockNextHeader==Action.UNLOCK
        val isUnlockedHeader=lockNextHeader==Action.LOCK
        val dotColor=when { isLockedHeader -> ui.ready; isUnlockedHeader -> ui.orange; else -> ui.secondary }
        val statusText=when { isLockedHeader -> "已锁车"; isUnlockedHeader -> "未锁车"; selected!=null -> "VIN ···· ${selected!!.optString("vin").takeLast(4)}"; else -> "添加你的第一辆车" }
        statusRow.addView(View(this).apply {background=ui.shape(dotColor,99)},LinearLayout.LayoutParams(ui.dp(6),ui.dp(6)))
        ui.gap(statusRow,5)
        ui.label(statusRow,statusText,12f,if(isUnlockedHeader) ui.orange else ui.secondary,true)
        name.addView(statusRow)
        ui.interactive(name,!busy) {chooseCar()};ui.weighted(header,name)

        val bell=ui.iconButton(R.drawable.ic_alert_notify,"消息与提醒",!busy) {
            // 解析包：铃声图标进入消息页（系统消息 + 哨兵提醒）
            startActivity(Intent(this,MessageCenterActivity::class.java)
                .putExtra("vin",selected?.optString("vin").orEmpty())
                .putExtra("name",selected?.let {carName(it)}.orEmpty())
                .putExtra("provider",provider))
        }
        bell.setOnLongClickListener {alertSettingsDialog();true}
        header.addView(bell)
        root.addView(header)
        // 第二行：绿点 +「车牌 · 车况新鲜度」；右侧「更新于 …」+ 刷新（版式对齐解析包）
        val freshLine=ui.row().apply {gravity=Gravity.CENTER_VERTICAL}
        val offlineNow=VehicleDataAge.offline(snapshot.optString("time"),snapshot.optString("systemDatetime"))
        val freshText=VehicleDataAge.freshness(snapshot.optString("time"),snapshot.optString("systemDatetime"))
        freshLine.addView(View(this).apply {background=ui.shape(if(offlineNow) ui.orange else ui.ready,99)},LinearLayout.LayoutParams(ui.dp(6),ui.dp(6)))
        ui.gap(freshLine,6)
        ui.label(freshLine,listOfNotNull(plateRaw.ifBlank {null },freshText ?: if(selected==null) "添加你的第一辆车" else "等待上报").joinToString(" · "),11.5f,ui.secondary)
        ui.weighted(freshLine,View(this))
        val stampShort=VehicleDataAge.date(snapshot.optString("time"))?.let {
            java.text.SimpleDateFormat("M月d日 HH:mm",java.util.Locale.CHINA).format(java.util.Date(it))
        } ?: "未上报"
        ui.label(freshLine,"更新于 $stampShort",10.5f,ui.orange)
        ui.gap(freshLine,5)
        val refreshTiny=ui.icon(R.drawable.ic_refresh,14,ui.orange)
        freshLine.addView(refreshTiny)
        ui.interactive(refreshTiny,!syncing) {refresh()}
        root.addView(freshLine);ui.space(root,12)
        noticeView(root);pending()?.let {pendingCard(it)}
        val car=selected ?: run {emptyGarage();return}
        val topLayout=HomeTopLayoutStore.load(this)
        fun addTelemetryBar() {
            val telemetry=ui.panel(14,radius=20)
            val row=ui.row().apply {gravity=Gravity.CENTER_VERTICAL}
            topLayout.slots.forEachIndexed { idx, slot ->
                if(idx>0) row.addView(View(this).apply {setBackgroundColor(ui.border)},LinearLayout.LayoutParams(ui.dp(1),ui.dp(28)))
                val resolved=HomeTopLayoutStore.resolve(slot,car,snapshot,ui)
                val col=ui.column().apply {gravity=Gravity.CENTER_HORIZONTAL;setPadding(ui.dp(4),0,ui.dp(4),0)}
                if(resolved.statusDotColor!=null) {
                    val top=ui.row().apply {gravity=Gravity.CENTER}
                    top.addView(View(this).apply {background=ui.shape(resolved.statusDotColor,99)},LinearLayout.LayoutParams(ui.dp(6),ui.dp(6)));ui.gap(top,4)
                    ui.label(top,resolved.value,13f,resolved.valueColor,true).apply {maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END}
                    col.addView(top)
                } else {
                    col.addView(ui.text(resolved.value,17f,resolved.valueColor,true).apply {gravity=Gravity.CENTER;maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END},LinearLayout.LayoutParams(-1,-2))
                }
                resolved.progressPercent?.let { pct ->
                    ui.space(col,4)
                    val barTrack=ui.row().apply {background=ui.shape(ui.border,99);clipToOutline=true}
                    val fillWeight=pct.toFloat().coerceAtLeast(if(pct>0.0) 6f else 0f)
                    if(fillWeight>0f) barTrack.addView(View(this).apply {background=ui.shape(if(pct>20.0) ui.ready else ui.orange,99)},LinearLayout.LayoutParams(0,ui.dp(3),fillWeight))
                    if(fillWeight<100f) barTrack.addView(View(this),LinearLayout.LayoutParams(0,ui.dp(3),(100f-fillWeight).coerceAtLeast(0.1f)))
                    col.addView(barTrack,LinearLayout.LayoutParams(-1,ui.dp(3)).apply {leftMargin=ui.dp(10);rightMargin=ui.dp(10)})
                }
                ui.space(col,4)
                col.addView(ui.text(resolved.bottomLabel,10.5f,ui.secondary).apply {gravity=Gravity.CENTER;maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END},LinearLayout.LayoutParams(-1,-2))
                ui.weighted(row,col)
            }
            telemetry.addView(row)
            telemetry.isLongClickable=true
            telemetry.setOnLongClickListener { openHomeTopLayoutEditor(); true }
            root.addView(telemetry);ui.space(root,12)
        }
        fun addCarStage() {
            root.addView(StudioCarView(this,provider,car.getString("vin"),snapshot,car=car,onCustomize={openHomeTopLayoutEditor()}),LinearLayout.LayoutParams(-1,ui.dp((resources.configuration.screenHeightDp-590).coerceIn(170,235))))
            ui.label(root,"更新于 "+snapshot.optString("time").ifBlank {"等待上报"},10.5f,ui.secondary).apply {gravity=Gravity.CENTER};ui.space(root,10)
        }
        if(topLayout.carFirst) { addCarStage(); addTelemetryBar() } else { addTelemetryBar(); addCarStage() }
        sceneCard(true)

        // ── 区块 4-6 的共用小部件（版式对齐解析包「车辆」/首页：蓝竖条小标题、圆底圆钮、磁贴、状态行）
        fun sectionHead(section: LinearLayout,title: String,trailing: (LinearLayout)->Unit={}) {
            val head=ui.row().apply {gravity=Gravity.CENTER_VERTICAL}
            head.addView(View(this).apply {background=ui.shape(VStyle.blue(ui),99)},LinearLayout.LayoutParams(ui.dp(3),ui.dp(14)))
            ui.gap(head,8)
            ui.label(head,title,15f,VStyle.text(ui),true)
            ui.weighted(head,View(this))
            trailing(head)
            section.addView(head)
        }
        fun vCard()=ui.column().apply {
            background=ui.shape(VStyle.card(ui),20,VStyle.line(ui))
            setPadding(ui.dp(16),ui.dp(14),ui.dp(16),ui.dp(16))
            if(ui.light) elevation=ui.dp(1).toFloat()
        }
        /** 圆底图标 + 两行文字，对齐解析包「快捷控制」的按钮形态；执行中靠 canControl() 置灰防连点。 */
        fun roundAction(title: String,state: String,icon: Int,tint: Int,enabled: Boolean,usesBle: Boolean,work: ()->Unit): View {
            val cell=ui.column().apply {
                gravity=Gravity.CENTER
                contentDescription=title+"，"+state+(if(usesBle)"，蓝牙离线直控" else "")
            }
            val disc=FrameLayout(this).apply {
                background=ui.shape(VStyle.sunken(ui),999,VStyle.line(ui))
                addView(ui.icon(icon,20,tint),FrameLayout.LayoutParams(ui.dp(20),ui.dp(20),Gravity.CENTER))
            }
            val host=FrameLayout(this).apply {
                clipChildren=false;clipToPadding=false
                addView(disc,FrameLayout.LayoutParams(ui.dp(52),ui.dp(52),Gravity.CENTER))
                if(usesBle) addView(ui.text("蓝牙",8.5f,Color.WHITE,true).apply {
                    setPadding(ui.dp(5),ui.dp(1),ui.dp(5),ui.dp(1))
                    background=ui.shape(0xFF0A84FF.toInt(),999)
                },FrameLayout.LayoutParams(-2,-2,Gravity.TOP or Gravity.END))
            }
            cell.addView(host,LinearLayout.LayoutParams(-1,ui.dp(56)))
            ui.space(cell,5)
            ui.label(cell,title,12f,VStyle.text(ui),true).apply {gravity=Gravity.CENTER;maxLines=1}
            ui.space(cell,2)
            cell.addView(ui.text(state,10f,VStyle.sub(ui)).apply {
                gravity=Gravity.CENTER;maxLines=1;ellipsize=android.text.TextUtils.TruncateAt.END
            },LinearLayout.LayoutParams(-1,-2))
            ui.interactive(disc,enabled,work)
            cell.alpha=if(enabled) 1f else 0.45f
            return cell
        }
        /** 2×2 功能磁贴：左图标方块 + 名称 / 状态 + 右箭头。 */
        fun featureTile(title: String,state: String,icon: Int,tint: Int,soft: Int,enabled: Boolean,work: ()->Unit): View {
            val line=ui.row().apply {
                background=ui.shape(VStyle.sunken(ui),14)
                setPadding(ui.dp(12),ui.dp(12),ui.dp(12),ui.dp(12))
                contentDescription=title+"，"+state
            }
            val box=FrameLayout(this).apply {background=ui.shape(soft,10)}
            box.addView(ui.icon(icon,16,tint),FrameLayout.LayoutParams(ui.dp(16),ui.dp(16),Gravity.CENTER))
            line.addView(box,LinearLayout.LayoutParams(ui.dp(30),ui.dp(30)))
            ui.gap(line,10)
            val texts=ui.column()
            ui.label(texts,title,13f,VStyle.text(ui),true)
            ui.space(texts,2)
            ui.label(texts,state,10.5f,VStyle.sub(ui))
            ui.weighted(line,texts)
            line.addView(ui.icon(R.drawable.ic_chevron,13,VStyle.faint(ui)))
            ui.interactive(line,enabled,work)
            line.alpha=if(enabled) 1f else 0.5f
            return line
        }
        /** 车辆状态行：左图标方块 + 名称 / 说明 + 右侧胶囊。 */
        fun statusLine(section: LinearLayout,title: String,detail: String,pill: String,pillOk: Boolean,icon: Int) {
            val line=ui.row().apply {gravity=Gravity.CENTER_VERTICAL;setPadding(0,ui.dp(7),0,ui.dp(7))}
            val box=FrameLayout(this).apply {background=ui.shape(if(pillOk) VStyle.greenSoft(ui) else VStyle.orangeSoft(ui),10)}
            box.addView(ui.icon(icon,15,if(pillOk) VStyle.green(ui) else VStyle.orange(ui)),FrameLayout.LayoutParams(ui.dp(15),ui.dp(15),Gravity.CENTER))
            line.addView(box,LinearLayout.LayoutParams(ui.dp(30),ui.dp(30)))
            ui.gap(line,10)
            val texts=ui.column()
            ui.label(texts,title,13f,VStyle.text(ui),true)
            ui.space(texts,2)
            ui.label(texts,detail,10.5f,VStyle.sub(ui))
            ui.weighted(line,texts)
            line.addView(ui.text(pill,11f,if(pillOk) VStyle.green(ui) else VStyle.orange(ui),true).apply {
                setPadding(ui.dp(9),ui.dp(3),ui.dp(9),ui.dp(3))
                background=ui.shape(if(pillOk) VStyle.greenSoft(ui) else VStyle.orangeSoft(ui),99)
            })
            section.addView(line)
        }
        // ── 区块 4：快捷控制（两行排列，取消解析包的横滑分页；点击即下发真实远程指令）
        val bleReady=!preview && BleHomeBridge.isSessionReady(car.optString("vin"))
        val dock=ui.column()
        val proto=mapOf("0" to "ntsp","1" to "dtsp","2" to "stsp","qq" to "qq","zhiyun" to "zhiyun0300")[car.optString("platform")] ?: "ntsp"
        val tyreReadings=vehicleTyreReadings(proto)
        val pressures=tyreReadings.mapNotNull {it.pressureKPa}.filter {it>0.0}
        val tyrePillText=if(pressures.isEmpty()) "胎压未上报" else {
            val lo=(pressures.minOrNull() ?: 0.0)/100.0;val hi=(pressures.maxOrNull() ?: 0.0)/100.0
            if(Math.abs(hi-lo)<0.005) String.format(java.util.Locale.ROOT,"%.2f bar",lo)
            else String.format(java.util.Locale.ROOT,"%.2f–%.2f bar",lo,hi)
        }
        val quick=vCard()
        sectionHead(quick,"快捷控制") {head->
            val pill=ui.row().apply {
                background=ui.shape(if(pressures.isEmpty()) VStyle.sunken(ui) else VStyle.greenSoft(ui),99)
                setPadding(ui.dp(9),ui.dp(4),ui.dp(4),ui.dp(4))
            }
            pill.addView(ui.icon(R.drawable.ic_car,12,if(pressures.isEmpty()) VStyle.faint(ui) else VStyle.green(ui)))
            ui.gap(pill,5)
            pill.addView(ui.text(tyrePillText,11f,if(pressures.isEmpty()) VStyle.faint(ui) else VStyle.green(ui),true))
            ui.gap(pill,2)
            pill.addView(ui.icon(R.drawable.ic_chevron,11,if(pressures.isEmpty()) VStyle.faint(ui) else VStyle.green(ui)))
            ui.interactive(pill) {tyreSheet()}
            head.addView(pill)
        }
        ui.space(quick,10)
        val airOn=snapshot.optString("airState")=="0"
        val lockNext=WidgetToggle.next("LOCK",snapshot)
        val engineNext=WidgetToggle.next("ENGINE",snapshot)
        val engineRunning=engineNext==Action.STOP
        val electricCar=VehiclePresentation.electric(car)
        // 解析包版式：一排 4 个、可横向滑动；末位「自定义」可增删（原文「每页 4 个 · 本车支持的功能才能添加」）
        // 每格宽度在布局完成后按 HorizontalScrollView 实际宽度除以 4 计算，保证一屏正好 4 个。
        var cellWidth=ui.dp(72)
        val strip=ui.row()
        val configuredKeys=QuickControlStore.visible(this,car,permissions)
        fun trunkOpenNow()=runCatching {VehicleClosures.readings(snapshot)}.getOrDefault(emptyList()).any {it.kind=="trunk" && it.state=="open"}
        fun stateText(item: QuickControlCatalog.Item): String = when(item.key) {
            "lock" -> when(lockNext){Action.UNLOCK->"已锁车";Action.LOCK->"未锁车";else->"状态未知"}
            "lockOnly" -> "点按锁车"
            "unlock" -> "点按解锁"
            "flash" -> "鸣笛闪灯"
            "window" -> windowState()
            "windowOpen" -> "点按开窗"
            "windowClose" -> "点按关窗"
            "trunk" -> if(trunkOpenNow()) "尾门已开" else "尾门已关"
            "trunkOpen" -> "点按打开"
            "trunkClose" -> "点按关闭"
            "defrost" -> "前挡除霜"
            "engine" -> when(engineNext){Action.STOP->"已启动";Action.START->"已熄火";else->"状态未知"}
            "engineStart" -> "点按启动"
            else -> "点按熄火"
        }
        fun iconOf(item: QuickControlCatalog.Item)=when(item.key) {
            "lock","lockOnly"->R.drawable.ic_lock;"unlock"->R.drawable.ic_unlock;"flash"->R.drawable.ic_find
            "window","windowOpen","windowClose"->R.drawable.ic_window;"defrost"->R.drawable.ic_wind
            "engine","engineStart","engineStop"->R.drawable.ic_power;else->R.drawable.ic_car
        }
        fun tap(item: QuickControlCatalog.Item) {
            when(item.key) {
                "lock" -> requestToggle("LOCK")
                "unlock" -> request(Action.UNLOCK)
                "lockOnly" -> request(Action.LOCK)
                "flash" -> request(Action.FIND)
                "window","windowOpen","windowClose" -> {
                    val next=if(item.key=="window") WidgetToggle.next("WINDOW",snapshot) else item.actions.firstOrNull()
                    if(next==null) {notice="车窗状态未知，请先刷新车况";noticeKind="info";render();return}
                    request(next)
                }
                "trunk","trunkOpen","trunkClose" -> {
                    val action=when(item.key) {"trunkOpen"->Action.TAIL_OPEN;"trunkClose"->Action.TAIL_CLOSE;else->if(trunkOpenNow()) Action.TAIL_CLOSE else Action.TAIL_OPEN}
                    request(action)
                }
                "defrost" -> item.configured?.let {executeConfigured(it(car.optString("platform")))}
                "engine" -> when {
                    electricCar -> {notice="纯电车型不支持远程启动";noticeKind="info";render()}
                    stsp() -> engineOptions()
                    else -> requestToggle("ENGINE")
                }
                "engineStart" -> request(Action.START)
                else -> request(Action.STOP)
            }
        }
        for(key in configuredKeys) {
            val item=QuickControlCatalog.item(key) ?: continue
            strip.addView(roundAction(item.title,stateText(item),iconOf(item),VStyle.text(ui),canControl(),bleReady) {tap(item)},LinearLayout.LayoutParams(cellWidth,-2))
        }
        // 末位：自定义入口（解析包 jf3 的「自定义」磁贴）
        val customCell=ui.column().apply {gravity=Gravity.CENTER}
        val customDisc=FrameLayout(this).apply {
            background=ui.shape(VStyle.sunken(ui),999,VStyle.line(ui))
            addView(ui.icon(R.drawable.ic_grid,20,VStyle.sub(ui)),FrameLayout.LayoutParams(ui.dp(20),ui.dp(20),Gravity.CENTER))
        }
        customCell.addView(customDisc,LinearLayout.LayoutParams(ui.dp(52),ui.dp(52)))
        ui.space(customCell,5)
        ui.label(customCell,"自定义",12f,VStyle.text(ui),true).apply {gravity=Gravity.CENTER}
        ui.space(customCell,2)
        customCell.addView(ui.text("增删功能",10f,VStyle.sub(ui)).apply {gravity=Gravity.CENTER},LinearLayout.LayoutParams(-1,-2))
        ui.interactive(customDisc,!busy) {quickControlEditor()}
        strip.addView(customCell,LinearLayout.LayoutParams(cellWidth,-2))
        val quickStrip=HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled=false
            clipToPadding=false
            addView(strip)
        }
        quick.addView(quickStrip)
        quickStrip.post {
            val width=quickStrip.width
            if(width>0) {
                cellWidth=width/4
                for(index in 0 until strip.childCount) {
                    val child=strip.getChildAt(index)
                    child.layoutParams=LinearLayout.LayoutParams(cellWidth,child.layoutParams?.height ?: -2)
                }
            }
        }
        dock.addView(quick);ui.space(dock,12)

        // ── 区块 5：车辆功能（入口型磁贴 2×2）
        val features=vCard()
        sectionHead(features,"车辆功能") {head->
            val more=ui.row().apply {gravity=Gravity.CENTER_VERTICAL}
            ui.label(more,"自定义",11.5f,VStyle.blue(ui),true)
            ui.gap(more,1)
            more.addView(ui.icon(R.drawable.ic_chevron,11,VStyle.blue(ui)))
            ui.interactive(more) {openHomeTopLayoutEditor()}
            head.addView(more)
        }
        ui.space(features,12)
        val featureRow1=ui.row()
        ui.weighted(featureRow1,featureTile("空调",if(airOn)"已开启" else "已关闭",R.drawable.ic_fan,0xFF0EA5E9.toInt(),0xFFE6F4FD.toInt(),canControl()){climate()})
        ui.gap(featureRow1,10)
        ui.weighted(featureRow1,featureTile("座椅","加热与通风",R.drawable.ic_person,0xFFE86A17.toInt(),0xFFFDEEE2.toInt(),provider!="zhiyun"&&canControl()){overlay=SeatComfortView.show(this,carName(car),canControl(),::executeConfigured,car.optString("platform"))})
        features.addView(featureRow1);ui.space(features,10)
        val featureRow2=ui.row()
        ui.weighted(featureRow2,featureTile("天窗",if(permissions.sunroof)"点按控制" else "本车未开通",R.drawable.ic_car,0xFF6366F1.toInt(),0xFFEDEBFD.toInt(),permissions.sunroof&&canControl()){sunroof()})
        ui.gap(featureRow2,10)
        if(electricCar) ui.weighted(featureRow2,featureTile("远程启动","纯电车型不支持",R.drawable.ic_power,VStyle.faint(ui),0xFFF0F1F4.toInt(),false){})
        else ui.weighted(featureRow2,featureTile("远程启动",if(engineRunning)"已启动" else "已熄火",R.drawable.ic_power,0xFF12B76A.toInt(),0xFFE7F8F0.toInt(),canControl()){if(stsp()) engineOptions() else requestToggle("ENGINE")})
        features.addView(featureRow2)
        dock.addView(features);ui.space(dock,12)

        // ── 区块 6：车辆状态（只读总览，「详情」进车辆页看完整数据）
        val statuses=vCard()
        sectionHead(statuses,"车辆状态") {head->
            val more=ui.row().apply {gravity=Gravity.CENTER_VERTICAL}
            ui.label(more,"详情",11.5f,VStyle.sub(ui),true)
            ui.gap(more,1)
            more.addView(ui.icon(R.drawable.ic_chevron,11,VStyle.faint(ui)))
            ui.interactive(more) {studioTab="vehicle";render(false)}
            head.addView(more)
        }
        ui.space(statuses,4)
        val winText=windowState()
        // 「未知」不等于「未关」——和天窗那条同理，只有明确的开/关才给结论
        val winOpen=winText in setOf("未关闭","已打开","通风中","部分开启")
        val winPill=when {winText=="已关闭"->"已关";winOpen->"未关";else->"未知"}
        statusLine(statuses,"车窗",winText,winPill,winText=="已关闭",R.drawable.ic_window)
        val reportedTyres=tyreReadings.count {it.hasData}
        statusLine(statuses,"四轮胎压",if(reportedTyres==0) "车辆暂未上报胎压" else if(reportedTyres>=4) "4 个轮胎均已上报" else "$reportedTyres/4 个轮胎已上报",if(reportedTyres==0) "未上报" else "已上报",reportedTyres>0,R.drawable.ic_car)
        val alertCount=runCatching {VehicleAlerts.list(snapshot,tyreReadings,maintenanceStatus(car),freshForAlerts(),VehicleAlerts.settings(this)).size}.getOrDefault(0)
        statusLine(statuses,"车辆安全",if(alertCount==0) "全部正常，状态安全" else "有 $alertCount 项需要关注",if(alertCount==0)"正常" else "$alertCount 项",alertCount==0,R.drawable.ic_lock)
        dock.addView(statuses);ui.space(dock,12)

        // ── 区块 7：操作日志（本会话真实下发的指令，不伪造历史记录；完整列表在弹层）
        val records=vCard()
        sectionHead(records,"操作日志") {head->
            val more=ui.row().apply {gravity=Gravity.CENTER_VERTICAL}
            ui.label(more,"全部记录",11f,VStyle.faint(ui))
            ui.gap(more,1)
            more.addView(ui.icon(R.drawable.ic_chevron,11,VStyle.faint(ui)))
            ui.interactive(more) {opsSheet()}
            head.addView(more)
        }
        ui.space(records,10)
        if(recentOps.isEmpty()) {
            val empty=ui.row().apply {gravity=Gravity.CENTER_VERTICAL}
            empty.addView(ui.icon(R.drawable.ic_clock,16,VStyle.faint(ui)))
            ui.gap(empty,10)
            val texts=ui.column()
            ui.label(texts,"还没有操作记录",12.5f,VStyle.sub(ui),true)
            ui.space(texts,2)
            ui.label(texts,"车控操作会显示在这里",11f,VStyle.faint(ui))
            ui.weighted(empty,texts)
            records.addView(empty)
        } else recentOps.take(3).forEach {item->
            val line=ui.row().apply {gravity=Gravity.CENTER_VERTICAL;setPadding(0,ui.dp(5),0,ui.dp(5))}
            line.addView(ui.icon(R.drawable.ic_check,13,VStyle.green(ui)))
            ui.gap(line,8)
            ui.weighted(line,ui.text(item,12f,VStyle.sub(ui)))
            records.addView(line)
        }
        dock.addView(records)
        // 蓝牙钥匙入口只保留在顶部标题栏图标（homeKey），此处不再重复一行
        // ── 保养提醒：与车辆页共用同一份判定逻辑，避免两处口径不一致
        val maint=maintenanceStatus(car)
        if(maint!=null) {
            ui.space(dock,10)
            dock.addView(ui.listRow("保养提醒",maint.title+" · "+maint.detail,R.drawable.ic_clock,!busy) {maintenanceDetailDialog(car)})
        }
        root.addView(dock)
        ui.space(root,10);ui.label(root,if(bleReady) "蓝牙数字钥匙已连接 · 带「蓝牙」角标的按钮将离线直控。" else "车况为云端快照，控制结果以回执及实车为准。",11f,if(bleReady) 0xFF0A84FF.toInt() else ui.secondary).apply {gravity=Gravity.CENTER}
    }
    private fun studioVehicle() {
        noticeView(root);pending()?.let {pendingCard(it)}
        val car=selected ?: run {emptyGarage();return}
        val protocol=mapOf("0" to "ntsp","1" to "dtsp","2" to "stsp","qq" to "qq","zhiyun" to "zhiyun0300")[car.optString("platform")] ?: "ntsp"
        val plate=car.optString("licensenum").ifBlank {car.optString("licensePlate")}.ifBlank {snapshot.optString("licensePlate")}.trim()
        // 车况新鲜度：如实说「几分钟前更新」，只有超过 24 小时才标「离线」。
        // 注意这**不是**车辆 TBOX 的真实在线状态——官方接口并没有下发该字段，
        // 旧版用 5 分钟阈值判定「在线/离线」，会把正常休眠的车误报成离线。
        val collected=snapshot.optString("time");val serverTime=snapshot.optString("systemDatetime")
        val offline=VehicleDataAge.offline(collected,serverTime)
        val statusOk=snapshot.length()>0 && !offline
        val statusLabel=when {
            snapshot.length()==0 -> "未上报"
            offline -> "离线"
            else -> VehicleDataAge.freshness(collected,serverTime) ?: "已上报"
        }

        // ── 顶部标题区
        val head=ui.row()
        val headText=ui.column()
        ui.label(headText,"车辆",29f,ui.white,true);ui.space(headText,7)
        val bindRow=ui.row();bindRow.addView(vDotView(ui.ready));ui.gap(bindRow,6)
        ui.label(bindRow,"${cars.size.coerceAtLeast(1)} 台已绑定 · 当前 ${carName(car)}",12f,ui.secondary)
        headText.addView(bindRow)
        ui.weighted(head,headText)
        head.addView(ui.iconButton(R.drawable.ic_refresh,"刷新车况",!busy) {refresh()})
        root.addView(head);ui.space(root,16)

        // ── 车辆照片卡（参考 App 版式：照片 + 更换照片 + 车名 / 车型 / 能源 / 在线）
        val photo=runCatching {VehiclePhotoStore.load(this,car.getString("vin"))}.getOrNull()
        root.addView(VehicleTabCards.hero(ui,carName(car),VehicleModel.variant(car),
            plate,energyLabel(car),energyColor(car),statusOk,statusLabel,photo,
            onPhoto={pickVehiclePhoto(car.getString("vin"))},onSwitch={chooseCar()}))
        ui.space(root,10)

        // ── 续航 / 能源卡
        val electric=VehiclePresentation.electric(car)
        val rangeValue=if(electric) VehiclePresentation.range(snapshot) else number("mileageSurplus")
        val batteryPct=VehiclePresentation.battery(snapshot).toIntOrNull() ?: -1
        // 只有插混（既有电池又有油箱）才显示「纯电续航」；燃油车没有这一项，不要留空占位、不要显示「—」。
        val energyStats=buildList {
            if(VehiclePresentation.powertrain(car)=="hybrid") add("纯电续航" to VehiclePresentation.number(snapshot.opt("electricitymileageCltc")).let {if(it=="—") "—" else "$it km"})
            add("燃油" to VehiclePresentation.number(snapshot.opt("oilSurplus"),true).let {if(it=="—") it else "$it%"})
            add("平均油耗" to VehiclePresentation.averageFuel(snapshot).let {if(it=="—") it else "$it L"})
            add("总里程" to number("odometer").let {if(it=="—") it else "$it km"})
        }
        root.addView(VehicleTabCards.energy(ui,electric,"续航",rangeValue,batteryPct,energyStats))
        ui.space(root,10)

        // ── 保养卡 + 车况提醒：判定逻辑移植自参考 App（VehicleMaintenance / VehicleAlerts）
        val tyres=vehicleTyreReadings(protocol)
        val maintenance=maintenanceStatus(car)
        root.addView(VehicleTabCards.maintenance(ui,maintenance) {maintenanceDetailDialog(car)})
        ui.space(root,10)
        val alerts=VehicleAlerts.list(snapshot,tyres,maintenance,freshForAlerts(),VehicleAlerts.settings(this))
        root.addView(VehicleTabCards.alerts(ui,alerts) {alertSettingsDialog()})
        ui.space(root,10)

        // ── 四宫格快捷入口（2×2 独立小卡）
        val quickEntries=mutableListOf(
            VehicleTabCards.QuickEntry("车辆信息","年款配置 · 车况与保养",R.drawable.ic_car,VStyle.blue(ui),VStyle.blueSoft(ui)) {vehicleInfoSheet()},
            VehicleTabCards.QuickEntry("空调","设定 ${temperature}.0°C · ${StatefulControl.state("AIR",snapshot)}",R.drawable.ic_fan,0xFF0EA5E9.toInt(),if(ui.light) 0xFFE8F4FD.toInt() else 0xFF12293A.toInt(),canControl()) {climate()},
            VehicleTabCards.QuickEntry("车辆定位",if(provider=="zhiyun") "当前服务暂不支持应用内定位" else "车机上报位置 · 可跳转导航",R.drawable.ic_location,VStyle.green(ui),VStyle.greenSoft(ui),provider!="zhiyun") {location()},
            VehicleTabCards.QuickEntry("保养履历","到店结算工单 · 真实里程与门店",R.drawable.ic_clock,VStyle.orange(ui),VStyle.orangeSoft(ui),provider=="chery" && car.optString("platform") in setOf("0","1","2")) {startActivity(Intent(this,MaintenanceHistoryActivity::class.java).putExtra("vin",car.optString("vin")).putExtra("provider",provider))}
        )
        // 总里程已在上方续航卡内纯展示，这里不再给子入口（多一层跳转属于冗余层级）
        root.addView(VehicleTabCards.quickGrid(ui,quickEntries));ui.space(root,10)

        // ── 四轮胎压（可折叠）
        val tyreCard=ui.panel(0)
        val tyreReported=tyres.count {it.hasData}
        vSectionHeader(tyreCard,R.drawable.ic_car,title="四轮胎压",
            detail=if(tyreReported==0) "车辆暂未上报胎压" else "$tyreReported 个轮胎均已上报",
            open=vehicleTyreOpen) {vehicleTyreOpen=!vehicleTyreOpen;render()}
        if(vehicleTyreOpen) {
            ui.line(tyreCard,14);ui.space(tyreCard,6)
            if(tyres.none {it.hasData}) {ui.label(tyreCard,"车辆暂未上报有效胎压数据",12f,ui.secondary)}
            else tyres.chunked(2).forEachIndexed {rowIdx,pair->
                if(rowIdx>0) ui.space(tyreCard,8)
                val gridRow=ui.row().apply {setPadding(ui.dp(14),0,ui.dp(14),0)}
                pair.forEachIndexed {colIdx,t->
                    if(colIdx>0) ui.gap(gridRow,10)
                    val warnColor=when(t.warning) {true->ui.orange;false->ui.ready;null->ui.secondary}
                    val cell=ui.column().apply {setPadding(ui.dp(12),ui.dp(10),ui.dp(12),ui.dp(10));background=ui.shape(ui.tileSurface,12)}
                    ui.label(cell,t.title+"轮胎",12f,ui.secondary,true)
                    ui.space(cell,6)
                    ui.label(cell,t.pressureText("bar")+" bar",17f,if(t.warning==true) ui.orange else ui.white,true)
                    ui.space(cell,3);ui.label(cell,t.temperatureText,11f,warnColor)
                    ui.weighted(gridRow,cell)
                }
                tyreCard.addView(gridRow)
            }
            ui.space(tyreCard,10)
        }
        root.addView(tyreCard);ui.space(root,10)

        // ── 空调信息 / 车辆安全 双列卡片
        val pairCard=ui.panel(0)
        val pairRow=ui.row()
        val airCol=ui.column().apply {setPadding(ui.dp(14),ui.dp(14),ui.dp(10),ui.dp(14))}
        val airHead=ui.row();airHead.addView(ui.icon(R.drawable.ic_fan,16,0xFF3B7BFF.toInt()));ui.gap(airHead,8)
        ui.label(airHead,"空调信息",14f,ui.white,true);airCol.addView(airHead);ui.space(airCol,8)
        ui.label(airCol,"设定 ${temperature}.0°C · ${StatefulControl.state("AIR",snapshot)}",12f,ui.secondary)
        ui.interactive(airCol,canControl()) {climate()}
        ui.weighted(pairRow,airCol)
        pairRow.addView(View(this).apply {setBackgroundColor(if(ui.light) 0x14000000 else 0x1AFFFFFF)},LinearLayout.LayoutParams(ui.dp(1),ui.dp(72)))
        val safetyCol=ui.column().apply {setPadding(ui.dp(12),ui.dp(14),ui.dp(14),ui.dp(14))}
        val safetyHead=ui.row()
        safetyHead.addView(ui.icon(R.drawable.ic_lock,16,0xFF3B7BFF.toInt()));ui.gap(safetyHead,8)
        ui.label(safetyHead,"车辆安全",14f,ui.white,true);ui.gap(safetyHead,7)
        safetyHead.addView(vDotView(ui.ready))
        ui.weighted(safetyHead,ui.column())
        safetyHead.addView(ui.icon(if(vehicleSafetyOpen) R.drawable.ic_up else R.drawable.ic_down,16,ui.secondary))
        safetyCol.addView(safetyHead);ui.space(safetyCol,8)
        ui.label(safetyCol,if(vehicleSafetyOpen) "车门、车窗与胎压明细" else "全部正常，状态安全",12f,ui.secondary)
        ui.interactive(safetyCol) {vehicleSafetyOpen=!vehicleSafetyOpen;render()}
        ui.weighted(pairRow,safetyCol)
        pairCard.addView(pairRow)
        if(vehicleSafetyOpen) {
            ui.line(pairCard,14);ui.space(pairCard,6)
            val closures=VehicleClosures.readings(snapshot,car.optString("platform")!="zhiyun")
            if(closures.isEmpty()) {ui.label(pairCard,"车辆暂未上报门锁与车窗状态",12f,ui.secondary)}
            closures.chunked(2).forEachIndexed {idx,pair->
                if(idx>0) ui.space(pairCard,6)
                val line=ui.row().apply {setPadding(ui.dp(14),0,ui.dp(14),0)}
                pair.forEachIndexed {col,item->
                    if(col>0) ui.gap(line,10)
                    val cell=ui.column().apply {setPadding(ui.dp(12),ui.dp(9),ui.dp(12),ui.dp(9));background=ui.shape(ui.tileSurface,12)}
                    ui.label(cell,item.title,12f,ui.secondary)
                    ui.space(cell,4);ui.label(cell,item.label,13f,ui.white,true)
                    ui.weighted(line,cell)
                }
                pairCard.addView(line)
            }
            ui.space(pairCard,10)
        }
        root.addView(pairCard);ui.space(root,10)

        // ── 行程与轨迹
        val tripCard=ui.panel(0)
        vRow(tripCard,R.drawable.ic_location,title="行程与轨迹",
            subtitle="近 7 天 · 查看行程记录",
            enabled=car.optString("platform") in setOf("0","1")) {
            startActivity(Intent(this,TripActivity::class.java).putExtra("vin",car.getString("vin")).putExtra("provider",provider).putExtra("preview",preview))
        }
        root.addView(tripCard);ui.space(root,10)

        // ── 车况详情（可折叠）+ 权限子区块
        val detailCard=ui.panel(0)
        vSectionHeader(detailCard,R.drawable.ic_car,title="车况详情",
            detail=if(vehicleDetailOpen) "" else "点按展开",open=vehicleDetailOpen) {vehicleDetailOpen=!vehicleDetailOpen;render()}
        if(vehicleDetailOpen) {
            fun detailRow(title: String,detail: String,click: (()->Unit)?=null) {
                val row=ui.row().apply {setPadding(ui.dp(14),ui.dp(13),ui.dp(14),ui.dp(13));minimumHeight=ui.dp(52)}
                ui.weighted(row,ui.text(title,14f,ui.white))
                row.addView(ui.text(detail,14f,ui.secondary,true))
                if(click!=null) ui.interactive(row,canControl(),click)
                detailCard.addView(row);ui.line(detailCard,14)
            }
            ui.line(detailCard,14)
            val seatsEnabled=canControl() && car.optString("platform") in setOf("0","1","2")
            detailRow("座椅加热","按座位设置") {overlay=SeatComfortView.show(this,carName(car),seatsEnabled,::executeConfigured,car.optString("platform"))}
            detailRow("座椅通风","按座位设置") {overlay=SeatComfortView.show(this,carName(car),seatsEnabled,::executeConfigured,car.optString("platform"))}
            detailRow("车锁",StatefulControl.state("LOCK",snapshot))
            detailRow("车窗",windowState())

            ui.space(detailCard,6)
            val perm=ui.column().apply {setPadding(ui.dp(14),ui.dp(10),ui.dp(14),ui.dp(10));background=ui.shape(ui.tileSurface,14)}
            val permHead=ui.row()
            permHead.addView(ui.icon(R.drawable.ic_lock,15,0xFF3B7BFF.toInt()));ui.gap(permHead,8)
            ui.label(permHead,"权限",14f,ui.white,true)
            ui.weighted(permHead,ui.column())
            val supported=permissionSupportedFeatures(car)
            ui.label(permHead,"${supported.size} / ${supported.size+unsupportedFeatures(permissions).size} 项",12f,ui.secondary);ui.gap(permHead,6)
            permHead.addView(ui.icon(if(vehiclePermOpen) R.drawable.ic_up else R.drawable.ic_down,15,ui.secondary))
            ui.interactive(permHead) {vehiclePermOpen=!vehiclePermOpen;render()}
            perm.addView(permHead)
            if(vehiclePermOpen) {
                ui.space(perm,10)
                ui.label(perm,"服务端下发",13f,ui.white,true)
                ui.space(perm,4)
                ui.label(perm,"已开通："+(if(supported.isEmpty()) "暂无" else supported.joinToString("、")),12f,ui.secondary)
                ui.space(perm,10)
                ui.label(perm,"下列功能本车不支持，首页不显示入口。",11f,ui.secondary)
                unsupportedFeatures(permissions).forEach {name->
                    ui.space(perm,4)
                    val lineRow=ui.row()
                    ui.weighted(lineRow,ui.text(name,13f,ui.white))
                    lineRow.addView(ui.text("未开通",12f,ui.secondary))
                    perm.addView(lineRow)
                }
                ui.space(perm,8)
                val sourceRow=ui.row()
                ui.weighted(sourceRow,ui.text("权限来源",13f,ui.white))
                sourceRow.addView(ui.text("服务端下发",12f,ui.secondary))
                perm.addView(sourceRow)
            }
            detailCard.addView(perm);ui.space(detailCard,8)
        }
        root.addView(detailCard);ui.space(root,10)

        // ── 底部功能入口
        val moreCard=ui.panel(0)
        // 蓝牙钥匙入口统一在首页标题栏图标与数字钥匙页，车辆页不再重复一行
        vRow(moreCard,R.drawable.ic_lock,title="防盗提醒",subtitle=alertSummary()) {alertSettingsDialog()}
        ui.line(moreCard,52)
        vRow(moreCard,R.drawable.ic_car,title="保养履历",subtitle=maintenanceSummary(car)) {maintenanceDetailDialog(car)}
        ui.line(moreCard,52)
        vRow(moreCard,R.drawable.ic_grid,title="更多功能",subtitle="全部入口") {overlay=showSheet("全部车控与自定义") {body,_->homeControls(HomeBlock(kind="legacy_custom")).render(body,canControl())}}
        if(provider=="jetour") {
            ui.line(moreCard,52)
            vRow(moreCard,R.drawable.ic_lock,title="捷途控车密码",subtitle="按当前账号与车辆独立保存在本机") {
                val input=EditText(this).apply {hint="六位控车密码";inputType=android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD;filters=arrayOf(android.text.InputFilter.LengthFilter(6))}
                android.app.AlertDialog.Builder(this).setTitle("捷途控车密码").setView(input).setNegativeButton("取消",null).setPositiveButton("保存") {_,_->
                    val value=input.text.toString()
                    if(!Regex("[0-9]{6}").matches(value)) android.widget.Toast.makeText(this,"请输入六位数字",android.widget.Toast.LENGTH_SHORT).show()
                    else {val vin=car.getString("vin");VehicleExecution.executor.execute {runCatching {JetourVehicleService.shared(this).setControlCode(vin,value)}.onFailure {runOnUiThread {android.widget.Toast.makeText(this,"保存失败，请确认登录与车辆",android.widget.Toast.LENGTH_SHORT).show()}}}}
                }.show()
            }
        }
        root.addView(moreCard);ui.space(root,14)
    }
    // ── 保养与车况提醒（逻辑移植自参考 App，数据取接口字段 / 用户设置）
    private fun maintenanceStatus(car: JSONObject): MaintenanceStatus? {
        val vin=car.optString("vin").ifBlank {selected?.optString("vin").orEmpty()}
        val plan=VehicleMaintenance.plan(this,vin,car)
        val odometer=VehiclePresentation.number(snapshot.opt("odometer")).toDoubleOrNull()?.toInt()
        return VehicleMaintenance.status(plan,odometer,VehicleMaintenance.settings(this))
    }
    /** 快照是否在 5 分钟内；超出则不对胎压等瞬时值下结论。 */
    private fun freshForAlerts(): Boolean {
        val collected=VehicleDataAge.date(snapshot.optString("time")) ?: return false
        val age=System.currentTimeMillis()-collected
        return age in 0..VehicleAlerts.FRESH_MILLIS
    }
    private fun fill(host: LinearLayout,hint: String,value: String,keyboard: Int=InputType.TYPE_CLASS_NUMBER): EditText {
        val field=EditText(this).apply {
            this.hint=hint
            setText(value)
            inputType=keyboard
            textSize=15f
            setSingleLine(true)
        }
        host.addView(field)
        return field
    }
    /** 本车保养计划：接口没下发时由用户填写真实里程 / 日期。 */
    private fun maintenancePlanDialog(car: JSONObject) {
        val vin=car.optString("vin").ifBlank {selected?.optString("vin").orEmpty()}
        val plan=VehicleMaintenance.plan(this,vin,car)
        val host=LinearLayout(this).apply {orientation=LinearLayout.VERTICAL;setPadding(ui.dp(20),ui.dp(8),ui.dp(20),0)}
        val km=fill(host,"下次保养里程（km）",plan.nextKm?.toString().orEmpty())
        val date=fill(host,"下次保养日期（yyyy-MM-dd）",plan.nextAtMs?.let {java.text.SimpleDateFormat("yyyy-MM-dd",java.util.Locale.CHINA).format(java.util.Date(it))}.orEmpty(),InputType.TYPE_CLASS_DATETIME)
        val d=android.app.AlertDialog.Builder(this).setTitle("本车保养计划").setView(host)
            .setPositiveButton("保存",null).setNegativeButton("取消",null).create()
        d.setOnShowListener {d.getButton(-1).setOnClickListener {
            val kmValue=km.text.toString().trim().toIntOrNull()?.takeIf {it>0}
            val textDate=date.text.toString().trim()
            val at=if(textDate.isEmpty()) null else VehicleMaintenance.millis(textDate)
            if(textDate.isNotEmpty() && at==null) {date.error="请输入 yyyy-MM-dd";return@setOnClickListener}
            if(kmValue==null && at==null) {km.error="里程与日期至少填一项";return@setOnClickListener}
            VehicleMaintenance.saveManualPlan(this,vin,MaintenancePlan(kmValue,at))
            d.dismiss();render()
        }}
        d.show()
    }
    /** 提醒设置：提前公里 / 天数（默认 500 km / 15 天）。 */
    private fun maintenanceRemindDialog() {
        val settings=VehicleMaintenance.settings(this)
        val host=LinearLayout(this).apply {orientation=LinearLayout.VERTICAL;setPadding(ui.dp(20),ui.dp(8),ui.dp(20),0)}
        val km=fill(host,"提前里程（km，默认 500）",settings.aheadKm.toString())
        val days=fill(host,"提前天数（默认 15）",settings.aheadDays.toString())
        val enabled=CheckBox(this).apply {text="启用保养提醒";isChecked=settings.enabled}
        host.addView(enabled)
        val d=android.app.AlertDialog.Builder(this).setTitle("保养提醒设置").setView(host)
            .setPositiveButton("保存",null).setNegativeButton("取消",null).create()
        d.setOnShowListener {d.getButton(-1).setOnClickListener {
            val kmValue=km.text.toString().trim().toIntOrNull()?.takeIf {it in 100..5000} ?: settings.aheadKm
            val dayValue=days.text.toString().trim().toIntOrNull()?.takeIf {it in 1..60} ?: settings.aheadDays
            VehicleMaintenance.saveSettings(this,settings.copy(aheadKm=kmValue,aheadDays=dayValue,enabled=enabled.isChecked))
            d.dismiss();render()
        }}
        d.show()
    }
    private fun vehicleTyreReadings(protocol: String)=runCatching {TyreReading.from(snapshot,protocol)}.getOrDefault(TyreReading.from(JSONObject(),protocol))
    /** 记录一次真实下发的车控指令，供首页「操作日志」卡片与弹层展示（保留历史，上限 50 条）。 */
    private fun recordOp(title: String) {
        OperationLog.record(this,title)
    }
    /** 操作日志弹层：保留历史，每页 10 条，最多 50 条（超出覆盖最早一条）。 */
    private fun opsSheet() {
        val all=OperationLog.labels(this)
        var page=0
        ui.sheet(this,"全部记录") {body,_->
            val pages=OperationLog.pageCount(all.size)
            val pageLabel=ui.label(body,"",11.5f,VStyle.sub(ui))
            fun fill() {
                while(body.childCount>1) body.removeViewAt(1)
                pageLabel.text="共 ${all.size} 条 · 第 ${page+1}/${pages} 页"
                ui.space(body,10)
                if(all.isEmpty()) {
                    ui.label(body,"还没有操作记录",15f,VStyle.sub(ui),true)
                    ui.space(body,6)
                    ui.label(body,"车控操作会显示在这里",12f,VStyle.faint(ui))
                    return
                }
                all.drop(page*OperationLog.PAGE_SIZE).take(OperationLog.PAGE_SIZE).forEach {item->
                    val line=ui.row().apply {gravity=Gravity.CENTER_VERTICAL;setPadding(0,ui.dp(8),0,ui.dp(8))}
                    line.addView(ui.icon(R.drawable.ic_check,13,VStyle.green(ui)))
                    ui.gap(line,8)
                    ui.weighted(line,ui.text(item,12.5f,VStyle.text(ui)))
                    body.addView(line)
                    body.addView(View(this).apply {background=ui.shape(VStyle.line(ui),1)},LinearLayout.LayoutParams(-1,1))
                }
                if(pages>1) {
                    ui.space(body,10)
                    val nav=ui.row()
                    nav.addView(ui.action("上一页",false,page>0) {page--;fill()},LinearLayout.LayoutParams(0,-2,1f))
                    ui.gap(nav,10)
                    nav.addView(ui.action("下一页",true,page<pages-1) {page++;fill()},LinearLayout.LayoutParams(0,-2,1f))
                    body.addView(nav)
                }
            }
            fill()
        }
    }
    /** 底部「防盗提醒」行副标题：当前开启了几项。 */
    private fun alertSummary(): String {
        val s=VehicleAlerts.settings(this)
        if(!s.enabled) return "已关闭 · 点击开启"
        val on=listOf(s.tyre,s.closure,s.sunroof,s.lock,s.engine,s.maintenance).count {it}
        return "已开启 $on 项 · 点击调整"
    }
    /** 防盗与车况提醒：逐项开关，规则与 VehicleAlerts.list 一一对应。 */
    private fun alertSettingsDialog() {
        val settings=VehicleAlerts.settings(this)
        val host=LinearLayout(this).apply {orientation=LinearLayout.VERTICAL;setPadding(ui.dp(20),ui.dp(6),ui.dp(20),0)}
        val enabledBox=CheckBox(this).apply {text="启用防盗与车况提醒";isChecked=settings.enabled}
        host.addView(enabledBox)
        val tyreBox=CheckBox(this).apply {text="胎压过低（低于 2.0 bar）";isChecked=settings.tyre}
        val closureBox=CheckBox(this).apply {text="尾门 / 车窗未关";isChecked=settings.closure}
        val sunroofBox=CheckBox(this).apply {text="天窗未关";isChecked=settings.sunroof}
        val lockBox=CheckBox(this).apply {text="未锁车";isChecked=settings.lock}
        val engineBox=CheckBox(this).apply {text="发动机未熄火";isChecked=settings.engine}
        val maintainBox=CheckBox(this).apply {text="该保养了";isChecked=settings.maintenance}
        listOf(tyreBox,closureBox,sunroofBox,lockBox,engineBox,maintainBox).forEach {host.addView(it)}
        ui.space(host,8)
        ui.label(host,"胎压仅在车况数据 5 分钟内判定，避免用旧数据误报。",11f,ui.secondary)
        ui.space(host,6)
        val channelState=when {
            !VehicleAlertNotifier.canNotify(this) -> "通知权限未开启，提醒只在本页显示。"
            else -> "后台每 15 分钟检查一次，异常会推到通知栏（同一问题 1 小时内不重复）。"
        }
        ui.label(host,channelState,11f,ui.secondary)
        ui.space(host,4)
        ui.label(host,"今天已检查："+(VehicleAlertSchedule.lastCheck(this).takeIf {it>0}?.let {
            java.text.SimpleDateFormat("MM-dd HH:mm",java.util.Locale.CHINA).format(java.util.Date(it))
        } ?: "尚未检查"),11f,ui.secondary)
        ui.space(host,8)
        val testButton=ui.action("发送测试通知",true) {
            if(VehicleAlertNotifier.needsPermission(this)) requestNotificationPermission()
            else if(!VehicleAlertNotifier.canNotify(this)) Toast.makeText(this,"请在系统设置中允许「互联」发送通知",Toast.LENGTH_LONG).show()
            else {VehicleAlertNotifier.test(this);Toast.makeText(this,"已发送，请查看通知栏",Toast.LENGTH_SHORT).show()}
        }
        host.addView(testButton)
        ui.space(host,8)
        val d=android.app.AlertDialog.Builder(this).setTitle("防盗与车况提醒").setView(host)
            .setPositiveButton("保存",null).setNegativeButton("取消",null).create()
        d.setOnShowListener {d.getButton(-1).setOnClickListener {
            VehicleAlerts.saveSettings(this,AlertSettings(
                enabled=enabledBox.isChecked,tyre=tyreBox.isChecked,closure=closureBox.isChecked,
                sunroof=sunroofBox.isChecked,lock=lockBox.isChecked,engine=engineBox.isChecked,
                maintenance=maintainBox.isChecked))
            VehicleAlertSchedule.refresh(this)
            if(enabledBox.isChecked && VehicleAlertNotifier.needsPermission(this)) requestNotificationPermission()
            d.dismiss();render()
        }}
        d.show()
    }

    /** Android 13+ 需要运行时授权，否则通知被系统丢弃。 */
    private fun requestNotificationPermission() {
        if(android.os.Build.VERSION.SDK_INT<33) return
        runCatching {requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),11094)}
    }
    /** 底部「保养履历」行副标题。 */
    private fun maintenanceSummary(car: JSONObject): String {
        val status=maintenanceStatus(car) ?: return "未设置 · 点击录入"
        return status.title+" · "+status.detail
    }
    /** 保养履历：接口下发的上次保养 / 购车日期 + 本车计划的三个动作入口。 */
    private fun maintenanceDetailDialog(car: JSONObject) {
        val vin=car.optString("vin").ifBlank {selected?.optString("vin").orEmpty()}
        val h=VehicleMaintenance.history(this,vin,car)
        val dateFmt=java.text.SimpleDateFormat("yyyy-MM-dd",java.util.Locale.CHINA)
        fun date(ms: Long?)=ms?.let {dateFmt.format(java.util.Date(it))} ?: "未上报"
        val status=maintenanceStatus(car)
        val text=buildString {
            appendLine("上次保养里程："+(h.lastKm?.let {MaintenanceStatus.thousands(it)+" km"} ?: "未上报"))
            if(h.lastAtMs!=null) appendLine("上次保养日期："+date(h.lastAtMs))
            appendLine("下次保养里程："+(h.nextKm?.let {MaintenanceStatus.thousands(it)+" km"} ?: "未设置"))
            appendLine("下次保养日期："+date(h.nextAtMs))
            if(h.purchaseAtMs!=null) appendLine("购车日期："+date(h.purchaseAtMs))
            appendLine()
            append(status?.let {"当前判定："+it.title+" · "+it.detail} ?: "当前判定：数据不足，先录入保养计划")
        }
        val host=LinearLayout(this).apply {orientation=LinearLayout.VERTICAL;setPadding(ui.dp(20),ui.dp(12),ui.dp(20),ui.dp(4))}
        ui.label(host,text.trim(),13f,ui.secondary)
        ui.space(host,14)
        val d=android.app.AlertDialog.Builder(this).setTitle("保养履历").setView(host).setNegativeButton("关闭",null).create()
        host.addView(ui.action("修改保养计划",true) {d.dismiss();maintenancePlanDialog(car)});ui.space(host,8)
        host.addView(ui.action("保养提醒设置",false) {d.dismiss();maintenanceRemindDialog()});ui.space(host,8)
        host.addView(ui.action("把当前总里程记为上次保养",false) {
            val odo=VehiclePresentation.number(snapshot.opt("odometer")).toDoubleOrNull()?.toInt()
            if(odo==null || odo<=0) {Toast.makeText(this,"当前没有可用的总里程，请先刷新车况",Toast.LENGTH_SHORT).show();return@action}
            VehicleMaintenance.saveLocalLastKm(this,vin,odo)
            Toast.makeText(this,"已记录 ${MaintenanceStatus.thousands(odo)} km 为上次保养里程",Toast.LENGTH_SHORT).show()
            d.dismiss();render()
        })
        d.show()
    }
    /** 总里程卡：里程口径明细，支持行程的协议可直接进行程页。 */
    private fun mileageDialog(car: JSONObject) {
        val odo=number("odometer").let {if(it=="—") "未上报" else "$it km"}
        val lines=listOf(
            "总里程：$odo",
            "纯电续航："+VehiclePresentation.number(snapshot.opt("electricitymileageCltc")).let {if(it=="—") "未上报" else "$it km"},
            "剩余续航："+VehiclePresentation.range(snapshot).let {if(it=="—") "未上报" else "$it km"},
            "油量："+VehiclePresentation.number(snapshot.opt("oilSurplus"),true).let {if(it=="—") "未上报" else "$it%"},
            "平均油耗："+VehiclePresentation.averageFuel(snapshot).let {if(it=="—") "未上报" else "$it L/100km"},
            "电量："+VehiclePresentation.battery(snapshot).let {if(it=="—") "未上报" else "$it%"}
        )
        val tripsSupported=car.optString("platform") in setOf("0","1")
        val builder=android.app.AlertDialog.Builder(this).setTitle("里程与能耗")
            .setMessage(lines.joinToString("\n"))
            .setNegativeButton("关闭",null)
        if(tripsSupported) builder.setPositiveButton("行程记录") {_,_->startActivity(Intent(this,TripActivity::class.java).putExtra("vin",car.getString("vin")).putExtra("provider",provider).putExtra("preview",preview))}
        builder.show()
    }
    private fun unsupportedFeatures(permissions: VehiclePermissionProfile): List<String> {
        val hidden=mutableListOf<String>()
        if(!permissions.sunroof) hidden.add("天窗控制")
        if(!permissions.hasTailgate) hidden.add("尾门控制")
        hidden.addAll(listOf("方向盘加热","哨兵模式","预约充电","备车出行","副驾座椅通风","后排左座椅加热","后排左座椅通风","后排右座椅加热","后排右座椅通风","三排左座椅加热","三排右座椅加热"))
        return hidden
    }
    private fun permissionSupportedFeatures(car: JSONObject): List<String> {
        val names=linkedMapOf("车锁" to true,"空调" to true,"车窗" to true,"座椅加热" to true,"座椅通风" to true,"车辆定位" to (provider!="zhiyun"),"行程记录" to (car.optString("platform") in setOf("0","1")))
        if(permissions.sunroof) names["天窗控制"]=true
        if(permissions.hasTailgate) names[permissions.tailgateTitle]=true
        if(stsp()) names["STSP 功能"]=true
        return names.entries.filter {it.value}.map {it.key}
    }
    private fun vDotView(color: Int): View {val v=View(this);v.background=ui.shape(color,99);v.layoutParams=LinearLayout.LayoutParams(ui.dp(6),ui.dp(6));return v}
    private fun vPill(value: String,bg: Int,fg: Int): TextView {val t=ui.text(value,11f,fg,true);t.setPadding(ui.dp(9),ui.dp(4),ui.dp(9),ui.dp(4));t.background=ui.shape(bg,99);return t}
    /** 当前登录实际走的协议，用于替代原先写死的「老车控」标签。 */
    private fun protocolLabel(protocol: String): String {
        val base=when(protocol) {"dtsp"->"DTSP";"stsp"->"STSP";"qq"->"QQ 协议";"zhiyun0300"->"智云 0300";else->"NTSP"}
        return if(provider=="jetour") "$base · 捷途" else base
    }
    private fun vIconBox(icon: Int,tint: Int=0xFF3B7BFF.toInt()): FrameLayout {
        val box=FrameLayout(this);box.background=ui.shape(if(ui.light) 0xFFE8F0FF.toInt() else 0xFF1B2740.toInt(),99)
        box.layoutParams=LinearLayout.LayoutParams(ui.dp(34),ui.dp(34))
        val img=ImageView(this);img.setImageResource(icon);img.imageTintList=ColorStateList.valueOf(tint)
        img.importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
        box.addView(img,FrameLayout.LayoutParams(ui.dp(18),ui.dp(18),Gravity.CENTER))
        return box
    }
    /** 蓝牙钥匙使用说明：把激活前置条件、配对、靠近解锁讲清楚，对应参考 App 的引导文案。 */
    private fun bleKeyGuide() {
        val steps = "① 开通条件\n带实体钥匙进入车内，启动车辆（不是只通电），保持不熄火等 10–30 秒，再进钥匙页点「一键领取本机钥匙」。\n\n" +
            "② 不要先去官方 App 解绑\n需要清理由本 App 开通的钥匙时，请在本 App 的钥匙页操作；在别处解绑会留下旧授权导致激活被拒。\n\n" +
            "③ 配对码\n首次连接车辆蓝牙时系统会弹出配对请求，按钥匙页显示的配对码确认即可。\n\n" +
            "④ 靠近解锁 / 远离上锁\n依赖后台保活连接。请在钥匙页开启保活并允许「忽略电池优化」，同时把本 App 加入系统后台白名单，否则锁屏一段时间后会被系统断开。\n\n" +
            "⑤ 需要的权限\n蓝牙（扫描/连接）、通知（保活提示与快捷控车）、定位（Android 11 及以下扫描蓝牙必需）。\n\n" +
            "⑥ 车控指令\n解锁、上锁、开尾门、寻车、启动 15 分钟、熄火、车窗通风、关车窗，均为蓝牙直连下发，不经过网络。"
        android.app.AlertDialog.Builder(this).setTitle("蓝牙钥匙使用说明").setMessage(steps)
            .setPositiveButton("知道了",null)
            .setNeutralButton("去钥匙页") {_,_->selected?.let {BleKeyStatus.open(this,it,carName(it))}}
            .show()
    }

    private fun vRow(parent: LinearLayout,icon: Int,tint: Int=0xFF3B7BFF.toInt(),title: String,subtitle: String,arrow: Boolean=true,enabled: Boolean=true,click: ()->Unit) {
        val row=ui.row().apply {setPadding(ui.dp(14),ui.dp(12),ui.dp(14),ui.dp(12));minimumHeight=ui.dp(62)}
        row.addView(vIconBox(icon,tint));ui.gap(row,12)
        val labels=ui.column()
        ui.label(labels,title,15f,ui.white,true)
        if(subtitle.isNotBlank()) {ui.space(labels,4);ui.label(labels,subtitle,12f,ui.secondary)}
        ui.weighted(row,labels)
        if(arrow) {ui.gap(row,10);row.addView(ui.icon(R.drawable.ic_chevron,17,ui.secondary))}
        ui.interactive(row,enabled,click)
        parent.addView(row)
    }
    private fun vSectionHeader(card: LinearLayout,icon: Int,title: String,detail: String,open: Boolean,click: ()->Unit) {
        val row=ui.row().apply {setPadding(ui.dp(14),ui.dp(14),ui.dp(14),ui.dp(14));minimumHeight=ui.dp(60)}
        row.addView(vIconBox(icon));ui.gap(row,12)
        val labels=ui.column()
        ui.label(labels,title,15f,ui.white,true)
        if(detail.isNotBlank()) {ui.space(labels,4);ui.label(labels,detail,12f,ui.secondary)}
        ui.weighted(row,labels)
        row.addView(ui.icon(if(open) R.drawable.ic_up else R.drawable.ic_down,16,ui.secondary))
        ui.interactive(row,true,click)
        card.addView(row)
    }
    private fun dashboard() {
        if(!preferences.getBoolean("homeDiyEnabled",false)) {homeCanvas=null;homeRestore=null;paintHomeBackground(ui.bg,ui.white);studioHome();return}
        // Always reachable recovery and safety controls sit outside the editable canvas.
        val recovery=ui.row().apply {tag="home-recovery"};ui.weighted(recovery,ui.text(if(preview) "演示车库" else "车库",12f,ui.secondary))
        if(!preview && provider=="chery" && selected!=null) homeKey.addTo(recovery,ui,!busy)
        recovery.addView(ui.iconButton(R.drawable.ic_refresh,"刷新车况",!busy) {refresh()});ui.gap(recovery,8);recovery.addView(ui.iconButton(R.drawable.ic_person,"设置与账号",!busy) {settings()});root.addView(recovery);ui.space(root,12)
        noticeView(root);pending()?.let {pendingCard(it)}
        if(selected==null) {emptyGarage();return}
        VehicleDataAge.notice(snapshot.optString("time"),snapshot.optString("systemDatetime"))?.let {ui.label(root,it,13f,ui.orange).tag="home-warning";ui.space(root,12)}
        if(stsp()) {ui.label(root,"STSP实验适配 · 车况可能是历史快照，以最终回执及实车为准。",12f,ui.orange).tag="home-warning";ui.space(root,12)}
        if(homeCanvas?.scope!=homeScope()) homeCanvas=HomeCanvas(this,homeScope(),::homeCatalog,::homeBlock,{render()},{if(it.kind.startsWith("control:")) homeControls(it.copy(kind="legacy_custom")).editComponent(it.kind.removePrefix("control:")) else homeControls(it).edit()},::homeTagSources,::homeTagValue,::paintHomeBackground,::homeLayoutFile,::homePreviewSample)
        homeRestore?.let {if(it.first==homeScope()) homeCanvas!!.restore(it.second);homeRestore=null}
        homeCanvas!!.render(root)
    }
    private fun legacyDashboard() {
        val toolbar=ui.row();ui.weighted(toolbar,ui.text("我的车库",13f,ui.secondary))
        if(preview) {toolbar.addView(ui.pill("演示"));ui.gap(toolbar,10)}
        toolbar.addView(ui.iconButton(R.drawable.ic_refresh,"刷新车况",!busy) {refresh()});ui.gap(toolbar,8)
        toolbar.addView(ui.iconButton(R.drawable.ic_person,"设置与账号",!busy) {settings()});root.addView(toolbar);ui.space(root,20)
        val heading=ui.row();ui.weighted(heading,ui.text(selected?.let {carName(it)} ?: "选择你的爱车",25f,ui.white,true))
        selected?.let {heading.addView(ui.pill(it.optString("vin").takeLast(4)));ui.gap(heading,8)};heading.addView(ui.icon(R.drawable.ic_down,23))
        ui.interactive(heading,!busy) {chooseCar()};root.addView(heading)
        val power=selected?.let {VehiclePresentation.powertrain(it)};val powerLabel=mapOf("fuel" to "燃油","hybrid" to "混动","electric" to "纯电")[power]
        if(powerLabel!=null) {ui.space(root,6);ui.label(root,powerLabel,12f,ui.secondary)}
        ui.space(root,18)
        if(UpdateDiscovery.offer!=null && !preview) {showUpdateBanner();ui.space(root,10)}
        noticeView(root)
        pending()?.let {pendingCard(it)}
        if(selected==null) {emptyGarage();return}
        hero();tyres();VehicleDataAge.notice(snapshot.optString("time"),snapshot.optString("systemDatetime"))?.let {ui.space(root,12);ui.label(root,it,13f,ui.orange)};ui.space(root,18)
        if(stsp()) {ui.label(root,"STSP实验适配 · 不设置空调/发动机运行时长。车况可能是历史快照，以最终回执及实车为准。",13f,ui.orange);ui.space(root,14)}
        ControlArea(this,homeScope(),selected!!.optString("platform"),::executeConfigured,{render()},VehiclePresentation.electric(selected!!),snapshot,checkingGroup.ifEmpty {activeAction?.let(WidgetToggle::group).orEmpty()},permissions).render(root,canControl())
        ui.space(root,18)
        val locked=snapshot.optString("doorLock");val engine=snapshot.optString("engineState");val air=snapshot.optString("airState")
        val lockTile=tile(if(locked=="0") "已锁车" else if(locked=="1") "已解锁" else "车锁状态未知",StatefulControl.hint("LOCK",snapshot),if(locked=="1") R.drawable.ic_unlock else R.drawable.ic_lock,locked in listOf("0","1","2","zhiyun","qq"),activeAction in listOf(Action.LOCK,Action.UNLOCK),accent=if(locked=="1") ui.orange else ui.mint) {requestToggle("LOCK")}
        val airTile=tile(if(air=="0") "空调已开" else if(air=="1") "空调已关" else "空调状态未知",(if(stsp()) "点按选择开启或关闭" else StatefulControl.hint("AIR",snapshot))+(if(provider=="qq") " · 25℃/5分钟" else if(stsp()) " · 手动选择开关" else " · 长按调温"),R.drawable.ic_fan,air=="0",activeAction in listOf(Action.AIR_ON,Action.AIR_OFF),"${temperature}°C") {if(stsp()) climate() else requestToggle("AIR")}
        bindAirGesture(airTile)
        val first=ui.row();ui.weighted(first,lockTile);ui.gap(first,12);ui.weighted(first,airTile);equalizeTiles(first);root.addView(first);ui.space(root,12)
        val second=ui.row();if(provider!="qq" && !VehiclePresentation.electric(selected!!)) {ui.weighted(second,tile(if(engine=="1") "发动机运行中" else if(engine=="0") "发动机已停止" else "发动机状态未知",if(stsp()) "点按选择启动或熄火" else StatefulControl.hint("ENGINE",snapshot),R.drawable.ic_power,engine=="1",activeAction in listOf(Action.START,Action.STOP)) {if(stsp()) engineOptions() else requestToggle("ENGINE")})
        ui.gap(second,12)};if(provider!="qq" && !stsp()) ui.weighted(second,tile("鸣笛闪灯","快速寻车",R.drawable.ic_find,false,activeAction==Action.FIND) {request(Action.FIND)});equalizeTiles(second);root.addView(second)
        ui.space(root,20);val windowHeader=ui.row();ui.weighted(windowHeader,ui.text("车窗",14f,ui.secondary,true));windowHeader.addView(ui.text(windowState(),12f,ui.secondary));root.addView(windowHeader);ui.space(root,10);VehicleWindowStatusView.render(this,root,snapshot)
        val windows=ui.row()
        listOf(Triple("关窗",R.drawable.ic_raise,Action.CLOSE),Triple("通风",R.drawable.ic_wind,Action.VENT),Triple("开窗",R.drawable.ic_lower,Action.OPEN)).forEachIndexed {i,(label,icon,action) ->
            if(i>0) ui.gap(windows,10)
            val on=VehicleWindows.summary(snapshot)==when(action) {Action.CLOSE->"已关闭";Action.VENT->"通风中";else->"已打开"}
            val pill=ui.row().apply {gravity=Gravity.CENTER;minimumHeight=ui.dp(48);background=ui.shape(if(on) ui.accentSurface else ui.card,15,if(on) ui.mint else Color.TRANSPARENT);addView(ui.icon(icon,19));ui.gap(this,7);addView(ui.text(label,14f,ui.white,true))}
            ui.interactive(pill,canControl()) {request(action)};ui.weighted(windows,pill)
        };root.addView(windows);ui.space(root,22);ui.label(root,"更多",14f,ui.secondary,true);ui.space(root,10)
        val more=ui.panel(0)
        more.addView(ui.listRow("空调控制",if(air=="0") "空调运行中 · 温度与时长" else "远程开启与温度调节",R.drawable.ic_fan,canControl()) {climate()});ui.line(more,52)
        if(permissions.hasTailgate) {more.addView(ui.listRow(permissions.tailgateTitle,"查看本车可用操作",R.drawable.ic_car,canControl()) {tailgate()});ui.line(more,52)}
        more.addView(ui.listRow("车辆位置",if(selected?.optString("platform") in setOf("0","1","2","qq")) "App 内查看车辆位置" else "当前服务暂不支持位置查询",R.drawable.ic_location,!busy && selected?.optString("platform") in setOf("0","1","2","qq")) {location()});root.addView(more)
        if(provider=="qq") {ui.line(more,52);more.addView(ui.listRow("预约充电","每天单条计划 · 查询与替换",R.drawable.ic_power,!busy) {startActivity(Intent(this,QQChargeActivity::class.java).putExtra("vin",selected!!.getString("vin")).putExtra("preview",preview))})}
        if(selected!!.optString("platform") in setOf("0","1")) more.addView(ui.listRow("行程记录","最近行程与轨迹",R.drawable.ic_location,!busy) {startActivity(Intent(this,TripActivity::class.java).putExtra("vin",selected!!.getString("vin")).putExtra("provider",provider).putExtra("preview",preview))})
        if(selected!!.optString("platform")=="0") more.addView(ui.listRow("座椅舒适","加热与通风 · 按座位设置",R.drawable.ic_car,canControl()) {overlay=SeatComfortView.show(this,carName(selected!!),canControl(),::executeConfigured,selected!!.optString("platform"))})
        more.addView(ui.listRow("车辆数据","完整车况、车辆权限及更多数据",R.drawable.ic_info,!busy) {vehicleData()})
        ui.space(root,18);ui.label(root,"车况为云端快照，以车辆实际状态为准。",11f,ui.secondary)
    }
    private fun homePreviewSample(): Map<String,String> = homeTagSources().keys.filter {key->
        HomeLayoutDocument.previewFieldAllowed(key) && (!key.startsWith("raw:") || snapshot.opt(key.removePrefix("raw:")).let {it !is JSONObject && it !is org.json.JSONArray && !it.toString().trim().startsWith("{") && !it.toString().trim().startsWith("[")})
    }.associateWith {homeTagValue(it).take(160)}
    private fun homeLayoutFile(mode: String,raw: String?) {
        if(homeCanvas?.editing!=true)return
        homeFileScope=homeScope()
        try {
            if(mode=="export") {
                val file=java.io.File(cacheDir,"home-layout-export-"+java.util.UUID.randomUUID()+".json");file.writeText(requireNotNull(raw));homeFileExport=file.name
                startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {type="application/json";addCategory(Intent.CATEGORY_OPENABLE);putExtra(Intent.EXTRA_TITLE,"chery-home-layout.json")},11091)
            } else startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {type="*/*";addCategory(Intent.CATEGORY_OPENABLE)},11092)
        } catch(_: Exception) {homeFileExport?.let {java.io.File(cacheDir,it).delete()};homeFileScope=null;homeFileExport=null;Toast.makeText(this,"无法打开文件选择器",Toast.LENGTH_LONG).show()}
    }
    @Deprecated("Platform document picker callback") override fun onActivityResult(request: Int,result: Int,data: Intent?) {
        super.onActivityResult(request,result,data)
        if(request==11093) {saveVehiclePhoto(result,data);return}
        if(request !in setOf(11091,11092))return
        val target=homeFileScope;val file=homeFileExport?.takeIf {it.matches(Regex("home-layout-export-[a-f0-9-]+\\.json"))}?.let {java.io.File(cacheDir,it)};homeFileScope=null;homeFileExport=null
        val uri=data?.data
        if(result!=RESULT_OK || uri==null || uri.scheme!="content") {file?.delete();return}
        val io=Executors.newSingleThreadExecutor()
        io.execute {
            val outcome=runCatching {
                if(request==11091) {val bytes=requireNotNull(file).readBytes();require(bytes.size<=HomeLayoutDocument.LIMIT);contentResolver.openOutputStream(uri,"wt")?.use {it.write(bytes)} ?: error("无法写入所选文件");null}
                else {val bytes=contentResolver.openInputStream(uri)?.use {input->val output=java.io.ByteArrayOutputStream();val chunk=ByteArray(8192);val deadline=System.nanoTime()+20_000_000_000L;while(true) {check(System.nanoTime()<deadline) {"读取布局超时"};val n=input.read(chunk);if(n<0)break;require(output.size()+n<=HomeLayoutDocument.LIMIT) {"布局文件超过600KB"};output.write(chunk,0,n)};output.toByteArray()} ?: error("无法读取所选文件");HomeLayoutDocument.decode(bytes);bytes}
            }
            file?.delete();runOnUiThread {if(!isDestroyed && !isFinishing)outcome.fold({bytes->if(bytes==null)Toast.makeText(this,"已导出布局和本地预览车况",Toast.LENGTH_LONG).show() else if(homeCanvas?.scope==target && homeScope()==target)homeCanvas?.importDocument(bytes) else Toast.makeText(this,"车辆或账号已变化，请重新导入",Toast.LENGTH_LONG).show()},{Toast.makeText(this,it.message ?: "布局文件处理失败",Toast.LENGTH_LONG).show()})};io.shutdown()
        }
    }
    private fun homeTagSources()=linkedMapOf("model" to "车型名称","alias" to "车辆别名","vin" to "VIN尾号","fuel" to "油量","range" to "剩余续航","odometer" to "总里程","battery" to "动力电池电量","electricRange" to "纯电续航","average" to "平均油耗","lock" to "车锁状态","air" to "空调状态","engine" to "发动机状态","time" to "车况上报时间").apply {snapshot.keys().asSequence().filter {it.matches(Regex("[A-Za-z][A-Za-z0-9_]{0,70}"))}.sorted().forEach {put("raw:"+it,"原始车况 · "+it)}}
    private fun homeTagValue(key: String): String {
        val car=selected ?: return "未选择车辆"
        fun unit(v: String,u: String)=if(v=="—") "未上报" else "$v $u"
        return when(key) {
            "model"->VehicleModel.resolve(car) ?: "未上报";"alias"->carName(car);"vin"->car.optString("vin").takeLast(4)
            "fuel"->unit(VehiclePresentation.number(snapshot.opt("oilSurplus"),true),"%");"range"->unit(if(VehiclePresentation.electric(car)) VehiclePresentation.range(snapshot) else number("mileageSurplus"),"km")
            "odometer"->unit(number("odometer"),"km");"battery"->unit(VehiclePresentation.battery(snapshot),"%");"electricRange"->unit(VehiclePresentation.range(snapshot),"km");"average"->unit(VehiclePresentation.averageFuel(snapshot),"L/100km")
            "lock"->StatefulControl.state("LOCK",snapshot);"air"->StatefulControl.state("AIR",snapshot);"engine"->StatefulControl.state("ENGINE",snapshot);"time"->snapshot.optString("time").ifBlank {"未上报"}
            else->if(key.startsWith("raw:")) snapshot.opt(key.removePrefix("raw:"))?.takeIf {it!=JSONObject.NULL}?.toString()?.take(160) ?: "未上报" else "未上报"
        }
    }
    private fun homeCatalog(): Map<String,String> = linkedMapOf(
        "identity" to "车辆名称与切换","overview" to "综合车况卡","sticker" to "车辆贴纸","range" to "剩余续航","fuel" to "油量","battery" to "动力电池电量","electric_range" to "纯电续航","odometer" to "总里程","average" to "平均油耗","closures" to "门窗与尾箱状态","tyres" to "胎压与胎温","window_status" to "各车窗状态",
        "lock" to "车锁智能开关","air" to "空调智能开关","engine" to "发动机控制","find" to "鸣笛闪灯","window_close" to "关闭车窗","window_vent" to "车窗通风","window_open" to "打开车窗","climate" to "空调设置入口","tailgate" to "尾门设置入口","location" to "车辆位置入口","trip" to "行程记录入口","seat" to "座椅舒适入口","charge" to "QQ预约充电入口","data" to "车辆数据入口",
        "legacy_custom" to "原有自定义功能区","custom" to "自定义车控（完整操作库）","refresh" to "刷新车况","settings" to "设置与账号","theme" to "主题与显示","sticker_settings" to "更换车辆贴纸","alias" to "车辆别名","provider" to "切换车辆服务","updates" to "版本与更新","sponsor" to "赞助我","guide" to "操作引导","widgets" to "桌面小组件","shortcuts" to "桌面快捷操作","diagnostics" to "诊断与日志","time" to "车况上报时间","powertrain" to "动力类型","follow" to "作者主页"
    ).apply {homeControls(HomeBlock(kind="legacy_custom")).components().forEach {put("control:"+it.id,"独立车控 · "+it.title)};snapshot.keys().asSequence().filter {it.matches(Regex("[A-Za-z][A-Za-z0-9_]{0,70}"))}.sorted().forEach {put("data:"+it,"车况字段 · "+it)}}
    private fun homeBlock(block: HomeBlock,host: LinearLayout) {
        val car=selected ?: return;val platform=car.optString("platform");val enabled=canControl() && homeCanvas?.editing!=true
        fun unavailable() {ui.label(host,homeCatalog()[block.kind] ?: block.kind,15f,ui.white,true);ui.space(host,6);ui.label(host,"当前车辆或服务暂不支持",12f,ui.secondary)}
        fun entry(title: String,subtitle: String,icon: Int=R.drawable.ic_car,available: Boolean=true,control: Boolean=false,open: ()->Unit) {
            if(!available) {unavailable();return}
            host.addView(ui.listRow(title,subtitle,icon,if(control) enabled else !busy && homeCanvas?.editing!=true,open).apply {setPadding(0,ui.dp(4),0,ui.dp(4))})
        }
        fun capture(work: ()->Unit) {val old=root;root=host;try {work()} finally {root=old}}
        fun metric(value: String,unit: String,label: String) {ui.label(host,label,12f,ui.secondary);ui.space(host,10);ui.label(host,value+(if(value!="—") " $unit" else ""),24f,ui.white,true)}
        when(block.kind) {
            "identity"->entry(carName(car),"VIN 尾号 ${car.optString("vin").takeLast(4)} · 点击切换车辆") {chooseCar()}
            "overview"->capture {hero()}
            "tyres"->{val readings=TyreReading.from(snapshot);if(!getSharedPreferences("appearance",MODE_PRIVATE).getBoolean("showTyres",true)) entry("胎压与胎温","显示已关闭，点按前往主题与显示",R.drawable.ic_info) {startActivity(Intent(this,ThemeSettingsActivity::class.java))} else if(readings.none {it.hasData}) {ui.label(host,"胎压与胎温",16f,ui.white,true);ui.space(host,8);ui.label(host,"车辆暂未上报有效数据",12f,ui.secondary)} else capture {tyres()}}
            "sticker"->{host.addView(ImageView(this).apply {val image=VehicleStickers.load(this@MainActivity,provider,car.getString("vin"));if(image!=null)setImageBitmap(image) else setImageResource(R.drawable.car_side);scaleType=ImageView.ScaleType.FIT_CENTER;contentDescription="车辆贴纸"},LinearLayout.LayoutParams(-1,ui.dp(120)))}
            "range"->metric(if(VehiclePresentation.electric(car)) VehiclePresentation.range(snapshot) else number("mileageSurplus"),"km","剩余续航")
            "fuel"->metric(VehiclePresentation.number(snapshot.opt("oilSurplus"),true),"%","油量")
            "battery"->metric(VehiclePresentation.battery(snapshot),"%","动力电池")
            "electric_range"->metric(VehiclePresentation.range(snapshot),"km","纯电续航")
            "odometer"->metric(number("odometer"),"km","总里程")
            "average"->metric(VehiclePresentation.averageFuel(snapshot),"L/100km","平均油耗")
            "follow"->entry("作者主页","赏个关注",R.drawable.ic_person) {AuthorSupport.open(this)}
            "powertrain"->metric(when(VehiclePresentation.powertrain(car)) {"fuel"->"燃油";"hybrid"->"混动";"electric"->"纯电";else->"未上报"},"","动力类型")
            "time"->metric(snapshot.optString("time").ifBlank {"—"},"","车况上报时间")
            "closures"->entry(VehicleClosures.title(VehicleClosures.readings(snapshot,provider!="zhiyun")),"查看门窗与尾箱详情",R.drawable.ic_info) {closureDetails()}
            "window_status"->{ui.label(host,"车窗状态",15f,ui.white,true);ui.space(host,10);VehicleWindowStatusView.render(this,host,snapshot);if(VehicleWindows.readings(snapshot).isEmpty()) ui.label(host,"车辆暂未上报车窗状态",12f,ui.secondary)}
            "lock","air","engine","find"->{
                val group=when(block.kind) {"lock"->"LOCK";"air"->"AIR";else->"ENGINE"}
                if((block.kind=="engine" && (provider=="qq" || VehiclePresentation.electric(car))) || (block.kind=="find" && !VehiclePresentation.allows(Action.FIND,car))) {unavailable();return}
                if(block.kind=="find") host.addView(tile("鸣笛闪灯","快速寻车",R.drawable.ic_find,false,activeAction==Action.FIND) {if(enabled)request(Action.FIND)})
                else host.addView(tile((when(group) {"LOCK"->"车锁";"AIR"->"空调";else->"发动机"})+" · "+StatefulControl.state(group,snapshot),if(stsp() && group!="LOCK") "点按明确选择开关" else StatefulControl.hint(group,snapshot),when(group) {"LOCK"->R.drawable.ic_lock;"AIR"->R.drawable.ic_fan;else->R.drawable.ic_power},WidgetToggle.next(group,snapshot) in listOf(Action.UNLOCK,Action.AIR_OFF,Action.STOP),checkingGroup==group) {if(enabled) {if(stsp() && group=="AIR") climate() else if(stsp() && group=="ENGINE") engineOptions() else requestToggle(group)}}.also {if(group=="AIR") bindAirGesture(it)})
            }
            "window_close","window_vent","window_open"->{val action=when(block.kind) {"window_close"->Action.CLOSE;"window_vent"->Action.VENT;else->Action.OPEN};host.addView(ui.action(if(action==Action.CLOSE) "关窗" else if(action==Action.VENT) "通风" else "开窗",enabled=enabled && VehiclePresentation.allows(action,car)) {request(action)})}
            "climate"->entry("空调设置","温度与运行参数",R.drawable.ic_fan,true,true) {climate()}
            "tailgate"->entry(permissions.tailgateTitle,"查看本车可用操作",available=permissions.hasTailgate,control=true) {tailgate()}
            "location"->entry("车辆位置","应用内查看车辆位置",R.drawable.ic_location,platform in setOf("0","1","2","qq")) {location()}
            "trip"->entry("行程记录","最近行程与轨迹",R.drawable.ic_location,platform in setOf("0","1")) {startActivity(Intent(this,TripActivity::class.java).putExtra("vin",car.getString("vin")).putExtra("provider",provider).putExtra("preview",preview))}
            "seat"->entry("座椅舒适","加热与通风 · 按座位设置",available=platform in setOf("0","1","2"),control=true) {overlay=SeatComfortView.show(this,carName(car),enabled,::executeConfigured,selected!!.optString("platform"))}
            "charge"->entry("预约充电","每天单条计划",R.drawable.ic_power,provider=="qq") {startActivity(Intent(this,QQChargeActivity::class.java).putExtra("vin",car.getString("vin")).putExtra("preview",preview))}
            "data"->entry("车辆数据","车况、权限及其他数据",R.drawable.ic_info) {vehicleData()}
            "custom","legacy_custom"->homeControls(block).render(host,enabled)
            "refresh"->entry("刷新车况","读取最新云端快照",R.drawable.ic_refresh) {refresh()}
            "settings"->entry("设置与账号","应用与账号偏好",R.drawable.ic_person) {settings()}
            "provider"->entry("车辆服务",VehicleProviders.title(provider)) {chooseProvider()}
            "alias"->entry("车辆别名",carName(car)) {renameVehicle()}
            "sticker_settings"->entry("车辆贴纸","导入或恢复车辆图片") {startActivity(Intent(this,VehicleStickerActivity::class.java).putExtra("vin",car.getString("vin")).putExtra("provider",provider).putExtra("name",carName(car)))}
            "updates"->entry("版本与更新",updateSubtitle(),R.drawable.ic_download) {openUpdates()}
            "theme"->entry("主题与显示","主题色与胎压单位",R.drawable.ic_info) {startActivity(Intent(this,ThemeSettingsActivity::class.java))}
            "sponsor"->entry("赞助我","完全自愿") {startActivity(Intent(this,AuthorSponsorActivity::class.java))}
            "guide"->entry("操作引导","车控与组件使用说明",R.drawable.ic_info) {startActivity(Intent(this,ControlGuideActivity::class.java).putExtra("stsp",stsp()))}
            "widgets"->entry("桌面小组件","添加与编辑桌面组件") {startActivity(Intent(this,WidgetConfigureActivity::class.java))}
            "shortcuts"->entry("桌面快捷操作","长按图标操作菜单") {startActivity(Intent(this,HomeQuickActionsSettingsActivity::class.java).putExtra("preview",preview))}
            "diagnostics"->entry("诊断与日志","本机诊断设置",R.drawable.ic_info) {startActivity(Intent(this,DiagnosticActivity::class.java))}
            else->if(block.kind.startsWith("control:")) homeControls(block.copy(kind="legacy_custom")).renderComponent(block.kind.removePrefix("control:"),host,enabled) else if(block.kind.startsWith("data:")) {val field=block.kind.removePrefix("data:");val raw=snapshot.opt(field);ui.label(host,field,12f,ui.secondary);ui.space(host,8);ui.label(host,raw?.takeIf {it!=JSONObject.NULL}?.toString()?.take(300) ?: "未上报",16f);ui.space(host,6);ui.label(host,"服务端原值",10f,ui.secondary)} else unavailable()
        }
    }
    private fun executeConfigured(control: ConfiguredControl) {
        if(!canControl() || VehicleExecution.isBusy) return
        if(!permissions.allows(control)) {Toast.makeText(this,"当前车辆未开放该操作，请刷新车况",Toast.LENGTH_SHORT).show();return}
        if(runCatching {VehiclePresentation.configured(control,selected!!)}.isFailure) {Toast.makeText(this,"当前车型不支持此操作",Toast.LENGTH_SHORT).show();return}
        if(control.action==ConfiguredControl.QQ_CHARGE_PAGE) {startActivity(Intent(this,QQChargeActivity::class.java).putExtra("vin",selected!!.getString("vin")).putExtra("preview",preview));return}
        StatefulControl.group(control.action)?.let {requestToggle(it);return}
        ConfiguredControl.basics[control.action]?.let {request(it);return}
        val vin=selected!!.getString("vin");val boundProvider=provider;val boundAccount=if(preview) "preview" else service.accountTag();val generation=interactionGeneration
        fun current()=foreground && generation==interactionGeneration && selected?.optString("vin")==vin && provider==boundProvider && (preview || service.accountTag()==boundAccount)
        confirm("确认${control.title}？","将向 VIN 尾号 ${vin.takeLast(4)} 发送此操作。设置：${ControlParameterOptions.summary(control)}"+(if(stsp()) "\nSTSP实验适配，不设置运行时长，不承诺自动关闭。" else ""),"确认发送") {
            if(!canControl() || !current() || VehicleExecution.isBusy) return@confirm
            if(preview) {notice="演示：${control.title}，未发送指令";render();return@confirm}
            task("正在发送「${control.title}」…",{
                check(current()) {"账号、车辆或页面已变化，请重新确认"}
                service.submitConfigured(control,vin)
                val result=service.receipt(true);notice=control.title+"："+VehicleService.resultMessage(result);noticeKind=when(result.status) {"success"->"success";"failed"->"error";else->"pending"}
                try {snapshot=readSnapshot(vin)} catch(e: Exception) {if(e is SessionExpiredException) throw e;invalidateSnapshot(vin);notice+="；请刷新车况"}
            })
        }
    }
    /** 复制到剪贴板（车架号 / ICCID / 车牌等敏感信息走这里，不做任何上报）。 */
    private fun copyToClipboard(label: String,value: String) {
        val text=value.trim()
        if(text.isBlank() || text=="null") {Toast.makeText(this,"暂无可复制内容",Toast.LENGTH_SHORT).show();return}
        val manager=getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        manager.setPrimaryClip(android.content.ClipData.newPlainText(label,text))
        Toast.makeText(this,"已复制$label",Toast.LENGTH_SHORT).show()
    }
    /**
     * 车辆信息弹层（版式对齐解析包）：头部 → 明细行（车架号 / 车牌 / ICCID 可复制）→ 保养提醒入口 → 隐私提示。
     * 只展示车辆接口与车况回读真实下发的字段，取不到的写「未上报」，不填占位假值。
     */
    /** 车辆信息：字段与顺序照解析包 gx4（保养提醒 / 车牌 / 车架号 / 车型 / 车型代码 / 通道 / T-Box SN / ICCID / 购车时间 / 上次保养 / 预计下次保养）。 */
    private fun vehicleInfoSheet() {
        val car=selected ?: return
        overlay=showSheet("车辆信息") {body,dialog->
            val vin=car.optString("vin").trim()
            val plate=car.optString("licensenum").ifBlank {car.optString("licensePlate")}.ifBlank {snapshot.optString("licensePlate")}.trim()
            val head=ui.row().apply {gravity=Gravity.CENTER_VERTICAL}
            val headTexts=ui.column()
            ui.label(headTexts,carName(car),19f,ui.white,true)
            ui.space(headTexts,3)
            ui.label(headTexts,listOfNotNull(VehicleModel.variant(car)?.takeIf {it.isNotBlank()},plate.takeIf {it.isNotBlank()}).joinToString(" · ").ifBlank { "车辆信息以官方下发为准" },12f,ui.secondary)
            ui.weighted(head,headTexts)
            body.addView(head);ui.space(body,12)

            // 解析包 gx4：字段空就显示「—」，不隐藏、也不编造。
            fun infoRow(label: String,value: String,copyable: Boolean=false) {
                val row=ui.row().apply {gravity=Gravity.CENTER_VERTICAL;setPadding(0,ui.dp(11),0,ui.dp(11))}
                ui.weighted(row,ui.text(label,13f,ui.secondary))
                val blank=value.isBlank() || value=="null" || value=="—"
                row.addView(ui.text(if(blank) "—" else value,13.5f,if(blank) ui.secondary else ui.white,!blank).apply {gravity=Gravity.END})
                if(copyable && !blank) {
                    ui.gap(row,8)
                    val copy=ui.text("复制",11.5f,ui.mint,true)
                    row.addView(copy)
                    ui.interactive(copy) {copyToClipboard(label,value)}
                }
                body.addView(row);ui.line(body,0)
            }
            // 保养提醒（解析包中的首行，点按进保养设置）
            val history=runCatching {VehicleMaintenance.history(this,vin,car)}.getOrNull()
            val reminderRow=ui.row().apply {gravity=Gravity.CENTER_VERTICAL;setPadding(0,ui.dp(11),0,ui.dp(11))}
            ui.weighted(reminderRow,ui.text("保养提醒",13f,ui.secondary))
            reminderRow.addView(ui.text(maintenanceSummary(car),13.5f,ui.mint,true))
            ui.gap(reminderRow,6)
            reminderRow.addView(ui.icon(R.drawable.ic_chevron,12,ui.secondary))
            ui.interactive(reminderRow) {dialog.dismiss();maintenanceDetailDialog(car)}
            body.addView(reminderRow);ui.line(body,0)

            infoRow("车牌",if(plate.isBlank()) "未备案号牌" else plate,true)
            infoRow("车架号",vin,true)
            infoRow("车型",VehicleModel.resolve(car)?.replace("-","") ?: "")
            val modelCode=listOf("vehicleCode","modelCode","carType","typeCode").firstNotNullOfOrNull {key->car.optString(key).trim().takeIf {it.isNotBlank() && it!="null"}}
            infoRow("车型代码",modelCode ?: "")
            infoRow("通道",VehicleProviders.title(provider)+" · 平台 "+car.optString("platform").ifBlank {"—"})
            val tbox=listOf("tboxSn","tboxSN","sn","serialNumber").firstNotNullOfOrNull {key->car.optString(key).trim().takeIf {it.isNotBlank() && it!="null"}}
            infoRow("T-Box SN",tbox ?: "")
            infoRow("ICCID",snapshot.optString("iccid").trim(),true)
            infoRow("购车时间",history?.purchaseAtMs?.let {dayText(it)} ?: "")
            infoRow("上次保养",history?.lastKm?.let {String.format(java.util.Locale.ROOT,"%,d",it)+" km"+(history.lastAtMs?.let {ms->" · "+dayText(ms)} ?: "")} ?: "")
            val nextParts=listOfNotNull(history?.nextKm?.let {String.format(java.util.Locale.ROOT,"%,d",it)+" km"},history?.nextAtMs?.let {dayText(it)})
            infoRow("预计下次保养",nextParts.joinToString(" / "))
            infoRow("能源类型",energyLabel(car))
            infoRow("总里程",number("odometer").let {if(it=="—") "" else "$it km"})
            ui.space(body,14)
            ui.label(body,"车架号与 ICCID 属于敏感信息，只在本机显示，复制后请谨慎分享。",11f,ui.secondary)
        }
    }
    private fun dayText(ms: Long)=java.text.SimpleDateFormat("yyyy-MM-dd",java.util.Locale.CHINA).apply {timeZone=java.util.TimeZone.getTimeZone("Asia/Shanghai")}.format(java.util.Date(ms))
    private fun vehicleData() {
        val car=selected ?: return
        val platform=car.optString("platform");val keys=VehicleData.keys(car)
        val vin=car.getString("vin");val selectedProvider=provider
        val selectedService=if(preview) null else service
        val account=selectedService?.accountTag();val generation=interactionGeneration
        fun current()=foreground && generation==interactionGeneration && selected?.optString("vin")==vin && provider==selectedProvider && (preview || (loggedIn && service===selectedService && service.accountTag()==account))
        android.app.AlertDialog.Builder(this).setTitle("车辆数据").setItems(keys.map {VehicleData.titles.getValue(it)}.toTypedArray()) {_,index->
            val key=keys[index]
            if(selectedProvider=="jetour" && key=="location") {
                if(current()) location()
                return@setItems
            }
            if(key in setOf("driveLast","driveDetail") && platform in setOf("0","1")) {startActivity(Intent(this,TripActivity::class.java).putExtra("vin",vin).putExtra("provider",provider).putExtra("preview",preview));return@setItems}
            fun query(parameters: JSONObject) {
                if(!current()) {Toast.makeText(this,"车辆或登录状态已变化，请重新打开查询",Toast.LENGTH_SHORT).show();return}
                var text="";var trip: JSONObject?=null
                task("正在查询${VehicleData.titles[key]}…",{
                    val data=if(preview) previewVehicleData(key) else selectedService!!.readData(key,vin,parameters)
                    if(key in listOf("driveLast","driveDetail") && data is JSONObject) trip=data
                    val full=when(data) {is JSONObject->data.toString(2);is org.json.JSONArray->data.toString(2);null,JSONObject.NULL->"null";else->data.toString()}
                    text=full.take(64000)+(if(full.length>64000) "\n…显示已截断" else "")
                },{
                    if(current()) overlay=showSheet(VehicleData.titles.getValue(key)) {body,_->
                        ui.label(body,carName(car)+" · "+vin.takeLast(4),13f,ui.mint,true);ui.space(body,12)
                        if(preview) {ui.label(body,"演示数据 · 不请求真实车辆",12f,ui.secondary);ui.space(body,10)}
                        if(platform=="1" && key in VehicleData.dtspTrips) {ui.label(body,"只读查询，不修改记录开关。返回服务端原始字段，详情可能包含轨迹和起止时间。",12f,ui.secondary);ui.space(body,12)}
                        trip?.let {RecentTripView.render(this,body,it)}
                        body.addView(ui.text(text,12f,ui.secondary).apply {setTextIsSelectable(true)})
                    }
                })
            }
            if(platform=="1" && key in VehicleData.dtspTrips) {
                android.app.AlertDialog.Builder(this).setTitle(VehicleData.titles.getValue(key)).setMessage("仅查询记录设置或最近行程，不会开启记录或修改设置。详情可能包含轨迹和起止时间。未知角色权限不等于拒绝，查询结果以服务器返回为准。")
                    .setNegativeButton("取消",null).setPositiveButton("查询") {_,_->query(JSONObject())}.show()
            } else if(platform!="0" || key in listOf("state","permissions")) query(JSONObject()) else {
                val input=EditText(this).apply {hint="可留空；按需填写日期、分页等查询条件";setText("{}");maxLines=5}
                val dialog=android.app.AlertDialog.Builder(this).setTitle(VehicleData.titles.getValue(key)).setView(input).setNegativeButton("取消",null).setPositiveButton("查询",null).create()
                dialog.setOnShowListener {dialog.getButton(-1).setOnClickListener {try {val filters=JSONObject(input.text.toString());require(filters.toString().toByteArray().size<=65536 && !filters.has("vin") && !filters.has("seq"));dialog.dismiss();query(filters)} catch(_: Exception) {input.error="请填写有效查询条件，不能包含车辆或回执编号"}}};dialog.show()
            }
        }.show()
    }
    private fun previewVehicleData(key: String): Any = when(key) {
        "driveState"->JSONObject().put("demo",true).put("switchState","0").put("positionSwitchState","0")
        "driveLast"->JSONObject().put("demo",true).put("consumeTime","演示时长").put("distance","演示距离")
        "driveDetail"->JSONObject().put("demo",true).put("startTime","演示起点时间").put("endTime","演示终点时间").put("points",org.json.JSONArray().put(JSONObject().put("lon",121.5).put("lat",31.2)))
        else->snapshot
    }
    private fun hero() {
        val panel=ui.panel(18);panel.background=android.graphics.drawable.GradientDrawable(android.graphics.drawable.GradientDrawable.Orientation.TL_BR,intArrayOf(0xFF272E2D.toInt(),0xFF181E1F.toInt())).apply {cornerRadius=ui.dp(18).toFloat()}
        val status=ui.row();status.addView(ui.pill(when(snapshot.optString("doorLock")) {"0"->"已锁车";"1"->"未锁车";else->"锁车未知"},when(snapshot.optString("doorLock")) {"1"->ui.orange;"0"->ui.mint;else->ui.secondary}));ui.gap(status,8);status.addView(ui.pill(if(provider=="qq") "QQ车况" else if(VehiclePresentation.electric(selected!!)) "纯电驱动" else when(snapshot.optString("engineState")) {"0"->"已熄火";"1"->"运行中";else->"发动机未知"},ui.secondary));panel.addView(status);ui.space(panel,12)
        val closures=VehicleClosures.readings(snapshot,provider!="zhiyun")
        val closure=ui.listRow(VehicleClosures.title(closures),"",R.drawable.ic_info) {closureDetails()}.apply {minimumHeight=ui.dp(48);setPadding(0,ui.dp(10),0,0)}
        if(closures.any {it.state=="open"}) {
            (closure.getChildAt(0) as? ImageView)?.imageTintList=ColorStateList.valueOf(ui.orange)
            ((closure.getChildAt(2) as? LinearLayout)?.getChildAt(0) as? TextView)?.setTextColor(ui.orange)
        }

        val carRow=ui.row().apply {clipChildren=false;clipToPadding=false}
        val illustration=FrameLayout(this).apply {clipChildren=false;clipToPadding=false}
        illustration.addView(View(this).apply {background=getDrawable(R.drawable.vehicle_glow);importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO},FrameLayout.LayoutParams(ui.dp(172),ui.dp(172),Gravity.CENTER))
        illustration.addView(ImageView(this).apply {val sticker=VehicleStickers.load(this@MainActivity,provider,selected!!.getString("vin"));if(sticker!=null) setImageBitmap(sticker) else setImageResource(R.drawable.car_side);scaleType=ImageView.ScaleType.FIT_CENTER;contentDescription="车辆侧面示意图"},FrameLayout.LayoutParams(ui.dp(148),ui.dp(70),Gravity.CENTER))
        carRow.addView(illustration,LinearLayout.LayoutParams(ui.dp(148),ui.dp(88)))
        val details=ui.column().apply {gravity=Gravity.END};ui.label(details,when(selected!!.optString("platform")) {"0"->"NTSP 云端";"1"->"DTSP 云端";"2"->"STSP 实验适配";"zhiyun"->"智云互联";"qq"->"QQ · NTSP 车况";else->"暂不支持的平台"},12f,ui.mint,true).apply {gravity=Gravity.END}
        ui.space(details,8);ui.label(details,snapshot.optString("time").ifEmpty {"等待刷新"},11f,ui.secondary).apply {gravity=Gravity.END;maxLines=2}
        ui.weighted(carRow,details);panel.addView(carRow);ui.space(panel,12);ui.line(panel);ui.space(panel,16)
        val electric=provider=="qq" || VehiclePresentation.electric(selected!!)
        val average=VehiclePresentation.averageFuel(snapshot)
        val metricValues=(if(electric) listOf(Triple(VehiclePresentation.battery(snapshot),"%","电量"),Triple(VehiclePresentation.range(snapshot),"km","纯电续航"),Triple(number("odometer"),"km","总里程")) else listOf(Triple(number("mileageSurplus"),"km","续航"),Triple(VehiclePresentation.number(snapshot.opt("oilSurplus"),true),"%","油量"),Triple(number("odometer"),"km","总里程")) + if(!electric && average!="—") listOf(Triple(average,"L/100km","平均油耗")) else emptyList())
        val columns=if(metricValues.size>=4 && (resources.configuration.screenWidthDp<520 || resources.configuration.fontScale>1.15f)) 2 else minOf(metricValues.size,3)
        metricValues.chunked(columns).forEachIndexed {rowIndex,values->
            if(rowIndex>0) ui.space(panel,16)
            val metrics=ui.row()
            values.forEach { (value,unit,name) ->
            val metric=ui.column().apply {gravity=Gravity.CENTER}
            val combined=android.text.SpannableString("$value $unit").apply {
                setSpan(android.text.style.RelativeSizeSpan(.5f),value.length+1,length,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                setSpan(android.text.style.ForegroundColorSpan(ui.secondary),value.length+1,length,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            metric.addView(ui.text("",23f,ui.white,true).apply {text=combined;gravity=Gravity.CENTER;maxLines=1;setAutoSizeTextTypeUniformWithConfiguration(14,23,1,android.util.TypedValue.COMPLEX_UNIT_SP)},LinearLayout.LayoutParams(-1,ui.dp(32)))
            ui.space(metric,6);ui.label(metric,name,11f,ui.secondary).apply {gravity=Gravity.CENTER};ui.weighted(metrics,metric)
            }
            panel.addView(metrics)
        }
        ui.space(panel,14);ui.line(panel);panel.addView(closure)
        if(VehiclePresentation.electric(selected!!)) {
            snapshot.let {s->s.opt("electricitySurplus")?.toString()?.toDoubleOrNull()?.takeIf {it.isFinite() && it in 0.0..100.0}?.let {percent->
                ui.space(panel,12);panel.addView(ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply {max=100;progress=percent.toInt();progressTintList=ColorStateList.valueOf(if(percent<20) ui.orange else ui.mint);contentDescription="动力电池电量 $percent%"},LinearLayout.LayoutParams(-1,ui.dp(6)))
            }}
            val cltc=VehiclePresentation.number(snapshot.opt("electricitymileageCltc"));val wltc=VehiclePresentation.number(snapshot.opt("electricitymileageWltc"))
            if(cltc!="—" || wltc!="—") {ui.space(panel,10);ui.label(panel,listOfNotNull(if(cltc!="—") "CLTC $cltc km" else null,if(wltc!="—") "WLTC $wltc km" else null).joinToString("  ·  "),12f,ui.secondary)}
        }
        if(provider!="qq" && !VehiclePresentation.electric(selected!!) && (VehiclePresentation.battery(snapshot)!="—" || VehiclePresentation.range(snapshot)!="—")) {
            ui.space(panel,14);ui.label(panel,"动力电池 ${VehiclePresentation.battery(snapshot)}%  ·  纯电续航 ${VehiclePresentation.range(snapshot)} km",13f,ui.mint)
        }
        root.addView(panel)
    }
    private fun tyres() {
        val prefs=getSharedPreferences("appearance",MODE_PRIVATE)
        val readings=TyreReading.from(snapshot)
        if(!prefs.getBoolean("showTyres",true) || readings.none {it.hasData}) return
        ui.space(root,12);val panel=ui.panel(14);val unit=prefs.getString("pressureUnit","bar")?.takeIf {it in listOf("kPa","bar")} ?: "bar"
        val columns=if(resources.configuration.screenWidthDp<360 || resources.configuration.fontScale>1.15f) 2 else 4
        readings.chunked(columns).forEachIndexed {index,values->
            if(index>0) ui.space(panel,16)
            val row=ui.row()
            values.forEach {t->val cell=ui.column();ui.label(cell,t.title+(if(prefs.getBoolean("showTyreTemperature",true)) " · "+t.temperatureText else ""),10f,ui.secondary);ui.space(cell,6);ui.label(cell,t.pressureText(unit)+" "+unit,16f,if(t.warning==true)ui.orange else if(t.pressureKPa==null) ui.secondary else ui.mint,true);cell.contentDescription=t.title+"胎压 "+t.pressureText(unit)+" "+unit+(if(prefs.getBoolean("showTyreTemperature",true)) "，胎温 "+t.temperatureText else "");ui.weighted(row,cell)}
            panel.addView(row)
        };root.addView(panel)
    }
    private fun closureDetails() {
        val readings=VehicleClosures.readings(snapshot,provider!="zhiyun")
        overlay=showSheet("门窗与尾箱") {body,_->
            ui.label(body,VehicleClosures.title(readings),20f,if(readings.any {it.state=="open"}) ui.orange else ui.white,true);ui.space(body,12)
            ui.label(body,"已锁车只代表门锁状态，不保证车窗或尾箱已经关闭。这里展示最近上报车况，不根据控制指令推断结果。",14f,ui.secondary);ui.space(body,10)
            ui.label(body,"最近上报："+snapshot.optString("time").ifBlank {"未提供"},12f,ui.secondary);ui.space(body,16)
            readings.forEach {r->val row=ui.row();ui.weighted(row,ui.text(r.title,15f));row.addView(ui.text(r.label,14f,if(r.state=="open") ui.orange else ui.secondary));body.addView(row);ui.space(body,14)}
        }
    }
    private fun tile(title: String,subtitle: String,icon: Int,on: Boolean,loading: Boolean,badge: String="",accent: Int=ui.mint,click: ()->Unit): LinearLayout {
        val color=if(on) (if(accent==ui.orange) 0xFF3D3023.toInt() else ui.accentSurface) else ui.card
        val tile=ui.panel(16,color,16).apply {minimumHeight=ui.dp(112);background=ui.shape(color,16,if(on) Color.argb(150,Color.red(accent),Color.green(accent),Color.blue(accent)) else Color.TRANSPARENT)}
        val top=ui.row()
        if(loading) top.addView(ProgressBar(this).apply {indeterminateTintList=ColorStateList.valueOf(ui.mint)},LinearLayout.LayoutParams(ui.dp(26),ui.dp(26))) else top.addView(ui.icon(icon,26,if(icon==R.drawable.ic_fan && !on) ui.white else accent))
        ui.weighted(top,View(this),height=1);if(badge.isNotEmpty()) top.addView(ui.text(badge,14f,if(on) accent else ui.secondary,true).apply {tag="air-value"})
        tile.addView(top);ui.space(tile,13);tile.addView(ui.text(title,17f,ui.white,true).apply {tag="tile-title"});ui.space(tile,3);tile.addView(ui.text(if(loading) "正在执行，请等待车辆回执" else if(pending()!=null) "待确认 · 请查询原回执" else subtitle,11f,if(on) accent else ui.secondary).apply {tag="tile-subtitle";minLines=if(resources.configuration.fontScale>1.15f) 2 else 1;maxLines=2})
        ui.interactive(tile,canControl(),click);tile.contentDescription="$title，$subtitle";return tile
    }
    private fun equalizeTiles(row: LinearLayout) {
        row.viewTreeObserver.addOnGlobalLayoutListener(object: ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                val tiles=(0 until row.childCount).map {row.getChildAt(it)}.filterIsInstance<LinearLayout>()
                val height=tiles.maxOfOrNull {it.height} ?: 0
                if(height<=0) return
                row.viewTreeObserver.removeOnGlobalLayoutListener(this)
                tiles.forEach {it.minimumHeight=height}
            }
        })
    }
    private fun bindAirGesture(tile: View) {
        if(provider=="qq" || stsp()) return
        var startX=0f;var startY=0f;var dragging=false;var cancelled=false;var target=temperature
        val long=Runnable {if(canControl() && !cancelled) {dragging=true;target=temperature;tile.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);tile.parent.requestDisallowInterceptTouchEvent(true);tile.findViewWithTag<TextView>("tile-subtitle")?.text="左右滑动调温 · 松开发送"}}
        tile.setOnTouchListener {v,event ->
            if(!canControl()) return@setOnTouchListener false
            when(event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {startX=event.x;startY=event.y;dragging=false;cancelled=false;handler.postDelayed(long,350)}
                MotionEvent.ACTION_MOVE -> {
                    if(!dragging && kotlin.math.abs(event.y-startY)>ui.dp(9)) {cancelled=true;handler.removeCallbacks(long)}
                    if(dragging) {
                        val next=(temperature+((event.x-startX)/ui.dp(14)).roundToInt()).coerceIn(16,30)
                        if(next!=target) {target=next;v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)}
                        tile.findViewWithTag<TextView>("air-value")?.text="${target}°C"
                    }
                }
                MotionEvent.ACTION_UP -> {handler.removeCallbacks(long);v.parent.requestDisallowInterceptTouchEvent(false);if(dragging) {dragging=false;request(Action.AIR_ON,target,minutes)} else if(!cancelled) v.performClick()}
                MotionEvent.ACTION_CANCEL -> {handler.removeCallbacks(long);dragging=false;cancelled=true;tile.findViewWithTag<TextView>("air-value")?.text="${temperature}°C";tile.findViewWithTag<TextView>("tile-subtitle")?.text="点按开关 · 长按滑调";v.parent.requestDisallowInterceptTouchEvent(false)}
            };true
        }
        tile.isLongClickable=true
    }
    private fun number(key: String): String {val raw=snapshot.optString(key);val n=raw.toDoubleOrNull();return if(n!=null && n.isFinite() && n>=0 && n<9e15) raw else "—"}
    private fun quickControlEditor() {
        val car=selected ?: return
        val available=QuickControlCatalog.available(car,permissions).toSet()
        val chosen=QuickControlStore.load(this).toMutableList()
        ui.sheet(this,"自定义快捷控制") {body,dialog->
            ui.label(body,"每页 4 个 · 本车支持的功能才能添加，最多 12 项",12f,VStyle.sub(ui))
            ui.space(body,12)
            QuickControlCatalog.all.forEach {item->
                val row=ui.row().apply {gravity=Gravity.CENTER_VERTICAL;setPadding(0,ui.dp(10),0,ui.dp(10))}
                val texts=ui.column()
                ui.label(texts,item.title,15f,VStyle.text(ui),true)
                ui.space(texts,3)
                ui.label(texts,if(item.key in available) "本车支持" else "本车不支持",11.5f,VStyle.sub(ui))
                ui.weighted(row,texts)
                val check=CheckBox(this).apply {isChecked=item.key in chosen;isEnabled=item.key in available}
                check.setOnCheckedChangeListener {_,v->
                    if(v) {
                        if(item.key in chosen) return@setOnCheckedChangeListener
                        if(chosen.size>=12) {check.isChecked=false;Toast.makeText(this@MainActivity,"最多添加 12 项",Toast.LENGTH_SHORT).show();return@setOnCheckedChangeListener}
                        chosen.add(item.key)
                    } else chosen.remove(item.key)
                }
                row.addView(check)
                body.addView(row)
                body.addView(View(this).apply {background=ui.shape(VStyle.line(ui),1)},LinearLayout.LayoutParams(-1,1))
            }
            ui.space(body,18)
            body.addView(ui.action("保存",true) {
                QuickControlStore.save(this,chosen)
                dialog.dismiss();render()
            })
            ui.space(body,8)
            body.addView(ui.action("恢复默认 6 项",false) {
                QuickControlStore.save(this,QuickControlCatalog.defaults)
                dialog.dismiss();render()
            })
        }
    }
    private fun tyreSheet() {
        val proto=mapOf("0" to "ntsp","1" to "dtsp","2" to "stsp","qq" to "qq","zhiyun" to "zhiyun0300")[selected?.optString("platform")] ?: "ntsp"
        val readings=vehicleTyreReadings(proto)
        ui.sheet(this,"胎压") {body,_->
            ui.label(body,"四轮胎压与温度",12f,VStyle.sub(ui))
            ui.space(body,14)
            fun cell(reading: TyreReading?,title: String)=ui.panel(14).apply {
                addView(ui.text(title,12f,VStyle.sub(ui)))
                ui.space(this,6)
                val value=reading?.pressureKPa
                addView(ui.text(if(value==null) "未上报" else String.format(java.util.Locale.ROOT,"%.0f",value),24f,VStyle.text(ui),true))
                ui.space(this,2)
                addView(ui.text(if(value==null) "kPa" else "kPa · ${reading.temperatureText}",11f,VStyle.sub(ui)))
            }
            val indices=listOf("frontLeft" to "左前","frontRight" to "右前","backLeft" to "左后","backRight" to "右后")
            listOf(indices.take(2),indices.drop(2)).forEach {pair->
                val row=ui.row()
                pair.forEachIndexed {index,(id,title)->
                    if(index>0) ui.gap(row,10)
                    ui.weighted(row,cell(readings.firstOrNull {it.id==id},title))
                }
                body.addView(row);ui.space(body,10)
            }
            ui.space(body,6)
            ui.label(body,if(readings.any {it.hasData}) "数据来自车辆最近一次上报，单位 kPa（1 bar = 100 kPa）" else "本车暂未上报胎压数据",11.5f,VStyle.sub(ui))
        }
    }
    private fun windowState()=VehicleWindows.summary(snapshot) ?: "状态未知"
    /** 最近行程缓存：按 VIN 懒加载一次，失败静默（不打扰车控）。 */
    private var lastTrip: JSONObject?=null
    private var lastTripVin: String?=null
    private var lastTripLoading: String?=null
    private fun loadLastTrip(car: JSONObject) {
        if(preview) return
        val vin=car.optString("vin").takeIf {it.isNotBlank()} ?: return
        if(car.optString("platform") !in setOf("0","1")) {lastTrip=null;lastTripVin=vin;return}
        if(lastTripVin==vin || lastTripLoading==vin) return
        lastTripLoading=vin
        Executors.newSingleThreadExecutor().execute {
            val data=runCatching {service.readData("driveLast",vin,JSONObject())}.getOrNull()
            runOnUiThread {
                lastTrip=data as? JSONObject;lastTripVin=vin;lastTripLoading=null
                if(lastTrip!=null && loggedIn && studioTab!="profile") render()
            }
        }
    }
    /** 首页「最近行程」行：无数据时不渲染，避免占位。 */
    private fun recentTripRow(car: JSONObject): android.view.View? {
        val trip=lastTrip ?: return null
        if(lastTripVin!=car.optString("vin")) return null
        val distance=trip.optString("distance").ifBlank {trip.optString("mileage")}
        val minutes=trip.optString("consumeTime").ifBlank {trip.optString("duration")}
        val end=trip.optString("endTime").ifBlank {trip.optString("startTime")}
        val parts=ArrayList<String>()
        if(distance.isNotBlank()) parts+=distance+" 公里"
        if(minutes.isNotBlank()) parts+=minutes+" 分钟"
        if(end.isNotBlank()) {
            val ms=end.toLongOrNull()?.let {if(it<10_000_000_000L) it*1000 else it}
                ?: VehicleDataAge.date(end)
            parts+=if(ms!=null) java.text.SimpleDateFormat("MM-dd HH:mm",java.util.Locale.CHINA).format(java.util.Date(ms))
            else end.take(16)
        }
        if(parts.isEmpty()) return null
        return ui.listRow("最近行程",parts.joinToString(" · "),R.drawable.ic_location,!busy) {openTrips(car)}
    }
    private fun openTrips(car: JSONObject) {
        startActivity(Intent(this,TripActivity::class.java).putExtra("vin",car.optString("vin"))
            .putExtra("provider",provider).putExtra("preview",preview))
    }
    private fun carName(car: JSONObject): String {
        // 车型识别以官方接口下发的车系 / 车型字段为准，不同车主显示各自真实车型。
        return VehicleModel.displayName(this,provider,car.optString("vin"),car)
    }
    /** 车辆页能源类型文案：纯电 / 插电混动 / 燃油。 */
    private fun energyLabel(car: JSONObject)=when(VehiclePresentation.powertrain(car)) {
        "electric"->"纯电";"hybrid"->"插电混动";"fuel"->"燃油";else->"能源类型未上报"
    }
    private fun energyColor(car: JSONObject)=when(VehiclePresentation.powertrain(car)) {
        "electric"->VStyle.green(ui);"hybrid"->VStyle.blue(ui);"fuel"->VStyle.orange(ui);else->VStyle.faint(ui)
    }
    private var photoVin: String?=null
    /** 选择车辆照片：走系统图片选择器，落盘后重绘当前页。 */
    private fun pickVehiclePhoto(vin: String) {
        if(vin.isBlank()) {Toast.makeText(this,"还没有读到 VIN，稍后再试",Toast.LENGTH_SHORT).show();return}
        photoVin=vin
        try {startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {type="image/*";addCategory(Intent.CATEGORY_OPENABLE)},11093)}
        catch(_: Exception) {photoVin=null;Toast.makeText(this,"无法打开图片选择器",Toast.LENGTH_LONG).show()}
    }
    @Deprecated("Platform document picker callback") private fun saveVehiclePhoto(result: Int,data: Intent?) {
        val vin=photoVin;photoVin=null
        val uri=data?.data
        if(result!=RESULT_OK || uri==null || vin==null) return
        val io=Executors.newSingleThreadExecutor()
        io.execute {
            val outcome=runCatching {VehiclePhotoStore.save(this,vin,uri)}
            runOnUiThread {
                if(isDestroyed || isFinishing) return@runOnUiThread
                outcome.fold({ok->Toast.makeText(this,if(ok) "车辆照片已更新" else "这张图片无法使用",Toast.LENGTH_SHORT).show();render()},{Toast.makeText(this,it.message ?: "车辆照片保存失败",Toast.LENGTH_LONG).show()})
            }
            io.shutdown()
        }
    }
    private fun chooseProvider() {
        if(busy || VehicleExecution.isBusy) return
        overlay=showSheet("车辆服务") {body,dialog->
            listOf("chery","qq","zhiyun","jetour").forEach {next->body.addView(ui.listRow(VehicleProviders.title(next),if(next==provider) "当前服务" else "独立保存登录和待确认指令",R.drawable.ic_car) {
                dialog.dismiss();if(next!=provider) task("正在切换车辆服务…",{
                    val nextService=VehicleProviders.service(this,next)
                    check(preferences.edit().putString("vehicleProvider",next).commit())
                    service=nextService;ready=true;smsMode=true;secret="";deviceVerification=false;selected=null;cars=emptyList();snapshot=JSONObject();climateByVIN.clear();temperature=if(next=="qq") 25 else 24;minutes=if(next=="qq") 5 else 10;notice=""
                    if(preview) {seedPreview();loggedIn=!intent.getBooleanExtra("preview_login",false)} else {loggedIn=service.restore();if(loggedIn) loadCars()}
                })
            })}
        }
    }
    private fun renameVehicle() {
        val car=selected ?: return
        overlay=showSheet("车辆别名") {body,dialog->
            val field=entry("为爱车起个名字",InputType.TYPE_CLASS_TEXT).apply {setText(VehicleAliases.get(this@MainActivity,provider,car.getString("vin")) ?: "")};body.addView(field)
            ui.label(body,"仅修改本机显示名称，留空恢复原名。最多 30 字。",12f,ui.secondary);ui.space(body,16)
            body.addView(ui.action("保存名称") {val value=field.text.toString();dialog.dismiss();task("正在保存…",{VehicleAliases.set(this,provider,car.getString("vin"),value)})})
        }
    }
    private fun emptyGarage() {
        val panel=ui.panel(24);ui.label(panel,if(cars.isEmpty()) "还没有绑定车辆" else "选择一辆爱车",22f,ui.white,true);ui.space(panel,10);ui.label(panel,if(cars.isEmpty()) "请确认奇瑞账号已绑定车辆，然后重新加载。" else "多车账号需要先选择车辆，再查看车况和控制。",14f,ui.secondary);ui.space(panel,22)
        panel.addView(ui.action(if(cars.isEmpty()) "重新加载" else "选择车辆",true,!busy) {if(cars.isEmpty()) task("正在加载车辆…",{loadCars()}) else chooseCar()});root.addView(panel)
    }
    private fun pendingCard(ticket: CommandTicket) {
        val panel=ui.panel(15,0xFF352B20.toInt(),18);ui.label(panel,"指令结果待确认 · ${ticket.vin.takeLast(4)}",14f,ui.orange,true);ui.space(panel,6);ui.label(panel,if(ticket.seq.isBlank()) "未取得服务端回执编号，请先核实实际车况。" else "请查询原回执，确认前暂不发送新的车控。",12f,ui.secondary);ui.space(panel,10)
        panel.addView(ui.action("查询原回执",false,!busy && ticket.seq.isNotBlank()) {task("正在查询原指令…",{val result=service.receipt(false);if(result.status in listOf("success","failed")) {try {val fresh=readSnapshot(ticket.vin);if(selected?.optString("vin")==ticket.vin) snapshot=fresh} catch(e: SessionExpiredException) {throw e} catch(_: Exception) {invalidateSnapshot(ticket.vin)}};notice=VehicleService.resultMessage(result);noticeKind=when(result.status) {"success"->"success";"failed"->"error";else->"pending"}})});ui.space(panel,6)
        panel.addView(ui.action("处理旧记录",false,!busy) {
            confirm("仅清除本机跟踪记录？","请先核实 VIN 尾号 ${ticket.vin.takeLast(4)} 的实际车况。清除不会撤销、重发远端指令，也不代表执行成功。","已核实，仅清除") {
                task("正在清除本机记录…",{service.dismissPending(ticket);notice="本机旧记录已清除";noticeKind="info"})
            }
        });root.addView(panel);ui.space(root,14)
        if(provider=="qq") root.addView(ui.action("绑定已授权QQ车辆",false,!busy) {bindQQVehicle()})
    }
    private fun chooseCar() {
        if(busy) return
        overlay=showSheet("选择车辆") {body,dialog ->
            if(cars.isEmpty()) ui.label(body,"当前账号暂无绑定车辆",15f,ui.secondary)
            if(provider=="qq") {body.addView(ui.action("绑定已授权QQ车辆",false) {dialog.dismiss();bindQQVehicle()});ui.space(body,12)}
            cars.forEach {car ->
                body.addView(ui.listRow(carName(car),"VIN 尾号 ${car.optString("vin").takeLast(4)} · ${if(provider=="qq") "QQ" else if(car.optString("platform")=="1") "DTSP" else "NTSP"}",if(selected?.optString("vin")==car.optString("vin")) R.drawable.ic_check else R.drawable.ic_car) {
                    dialog.dismiss();selected=car;snapshot=JSONObject();notice="";val climate=climateByVIN[car.optString("vin")] ?: (if(provider=="qq") 25 to 5 else 24 to 10);temperature=climate.first;minutes=climate.second
                    if(preview) {snapshot=previewState();render(false)} else {render(false);refresh(false)}
                });ui.space(body,6)
                if(provider=="qq" && car.optBoolean("manualBinding")) body.addView(ui.action("移除尾号${car.optString("vin").takeLast(4)}的本地绑定",false,!busy) {
                    dialog.dismiss();confirm("移除本地QQ绑定？","只移除此App的手动VIN记录，不注销车辆、不修改服务端授权。","移除绑定") {if(provider=="qq") task("正在移除本地绑定…",{service.unbindLocalVehicle(car.getString("vin"));loadCars()})}
                })
            }
        }
    }
    private fun requestToggle(group: String,temp: Int=temperature,duration: Int=minutes) {
        if(!canControl() || VehicleExecution.isBusy) return
        if(group=="ENGINE" && VehiclePresentation.electric(selected!!)) return
        val vin=selected!!.getString("vin");val serviceProvider=provider
        val shown=JSONObject(snapshot.toString());val expected=WidgetToggle.next(group,shown)
        if(preview) {
            if(expected==null) {notice="状态未知，请先刷新车况";render();return}
            request(expected,temp,duration,group);return
        }
        if(bleControlTrusted && BleHomeBridge.isSessionReady(vin) && group in setOf("LOCK","ENGINE")) {
            val bleAction=expected ?: if(group=="LOCK") Action.UNLOCK else Action.START
            request(bleAction,temp,duration,null);return
        }
        val account=service.accountTag();val generation=interactionGeneration;var resolved: Action?=null
        checkingGroup=group
        task("正在核对${StatefulControl.titles.getValue(group)}状态…",{
            try {
                val fresh=readSnapshot(vin);snapshot=fresh;resolved=StatefulControl.resolve(group,shown,fresh)
                if(resolved==null) {notice=if(WidgetToggle.next(group,fresh)==null) "状态未知，未发送指令，请稍后刷新" else "车况已更新，请核对按钮后再次点击";noticeKind="info"}
            } finally {checkingGroup=""}
        },{
            if(foreground && generation==interactionGeneration && provider==serviceProvider && selected?.optString("vin")==vin && service.accountTag()==account) resolved?.let {request(it,temp,duration,group)}
        })
    }
    private fun request(action: Action,temp: Int=temperature,duration: Int=minutes,toggleGroup: String?=null) {
        if(provider=="zhiyun" && action==Action.AIR_OFF) {
            confirm("关闭智云空调？","关闭空调可能同时使发动机熄火。请确认车辆状态。","确认关闭") {sendRequest(action,temp,duration,true,toggleGroup)}
        } else sendRequest(action,temp,duration,toggleGroup=toggleGroup)
    }
    private fun sendRequest(action: Action,temp: Int,duration: Int,alreadyConfirmed: Boolean=false,toggleGroup: String?=null) {
        if(VehicleExecution.isBusy) {Toast.makeText(this,"车控正在执行，请稍候",Toast.LENGTH_SHORT).show();return}
        if(!canControl()) return
        if(!permissions.allows("basic:"+action.name) || !VehiclePresentation.allows(action,selected!!)) {Toast.makeText(this,"当前车型不支持此操作",Toast.LENGTH_SHORT).show();return}
        recordOp(action.title)
        val vin=selected!!.getString("vin");val boundProvider=provider;val boundAccount=if(preview) "preview" else service.accountTag();val generation=interactionGeneration
        val send=send@{
            if(!foreground || generation!=interactionGeneration || !canControl() || selected?.optString("vin")!=vin || provider!=boundProvider || (!preview && service.accountTag()!=boundAccount)) {notice="车辆或页面状态已变化，请处理原回执或重新点击操作";noticeKind="info";render();return@send}
            if(toggleGroup!=null && WidgetToggle.next(toggleGroup,snapshot)!=action) {notice="车况已变化，请重新点击开关";render();return@send}
            if(VehicleExecution.isBusy) {Toast.makeText(this,"车控正在执行，请稍候",Toast.LENGTH_SHORT).show();return@send}
            activeAction=action
            if(preview) performPreview(action,temp,duration)
            else if(bleControlTrusted && BleHomeBridge.isSessionReady(vin) && BleHomeBridge.supports(action)) {
                busy=true; operationTitle="蓝牙发送「${actionTitle(action)}」，等待车辆回执…"; render()
                val dispatched=BleHomeBridge.sendControl(vin,action) { ok, msg ->
                    runOnUiThread {
                        if(isDestroyed) return@runOnUiThread
                        busy=false; activeAction=null
                        if(ok) {
                            when(action) {
                                Action.LOCK -> snapshot.put("doorLock","0")
                                Action.UNLOCK -> snapshot.put("doorLock","1")
                                Action.START -> snapshot.put("engineState","1")
                                Action.STOP -> snapshot.put("engineState","0")
                                Action.CLOSE -> snapshot.put("windowStatus","0")
                                Action.VENT -> snapshot.put("windowStatus","2")
                                else -> Unit
                            }
                            notice="蓝牙离线 · $msg"; noticeKind="success"
                            render()
                        } else {
                            // 车辆对蓝牙控车帧可能静默丢弃（身份未确认、车端条件不满足），
                            // 这时必须转云端再发一次，否则用户只看到「已发送」，车却不动。
                            notice="蓝牙未确认：$msg，已转云端发送"; noticeKind="info"
                            bleControlTrusted=false
                            render()
                            cloudSend(action,temp,duration,toggleGroup)
                        }
                    }
                }
                if(!dispatched) {
                    busy=false; activeAction=null
                    notice="蓝牙通道不可用，已转云端发送"; noticeKind="info"; render()
                    cloudSend(action,temp,duration,toggleGroup)
                }
            } else cloudSend(action,temp,duration,toggleGroup)
        }
        if((preferences.getBoolean("confirm",true) || stsp() || provider=="jetour") && !alreadyConfirmed) {
            val hint=if(stsp()) "STSP实验适配：不设置空调/发动机运行时长，需自行确认关闭；车况可能是历史快照。"+(if(preview) "\n本次仅更新演示状态，不发送真实指令。" else "\n将向 VIN 尾号 ${vin.takeLast(4)} 发送真实操作。") else if(preview) "仅更新演示状态，不会发送真实指令。" else when(action) {
                Action.START -> "将远程启动发动机 15 分钟，请确认车辆停放在室外通风且安全的位置。"
                Action.UNLOCK -> "将远程解锁车门，请确认车辆周围安全。"
                Action.TAIL_OPEN -> "将远程打开尾门，请确认后方有足够空间。"
                Action.OPEN -> "将远程降下车窗，请确认天气和停车环境安全。"
                else -> "将向 VIN 尾号 ${vin.takeLast(4)} 发送真实车辆指令。"
            }
            confirm("确认${actionTitle(action)}？",hint,"确认发送",send)
        } else send()
    }
    /**
     * 云端车控：蓝牙那条路没拿到车辆回执时也走这里，保证「点了一定有车动作」。
     * 逻辑与原来的在线分支完全一致，只是抽出来复用。
     */
    private fun cloudSend(action: Action,temp: Int,duration: Int,toggleGroup: String?) {
        val vin=selected?.optString("vin").orEmpty()
        if(vin.isBlank() || !::service.isInitialized || provider=="zhiyun" && !preview && !ready) {
            busy=false;activeAction=null
            notice="车辆服务尚未就绪，请稍后重试";noticeKind="error";render();return
        }
        task("正在发送「${actionTitle(action)}」…",{
            DiagnosticLog.current?.record("command.trigger",JSONObject().put("action",action.name).put("vin",vin))
            if(toggleGroup!=null) {
                val fresh=readSnapshot(vin);snapshot=fresh
                check(WidgetToggle.next(toggleGroup,fresh)==action) {"车况已变化，未发送指令，请核对后重新点击开关。"}
            }
            service.submit(action,vin,temp,duration)
            runOnUiThread {if(!isDestroyed) {operationTitle="已受理，等待车辆最终回执…";render()}}
            val result=service.receipt(true);notice="${actionTitle(action)}："+VehicleService.resultMessage(result);noticeKind=when(result.status) {"success"->"success";"failed"->"error";else->"pending"}
            if(result.status=="success" && action==Action.AIR_ON) {temperature=temp;minutes=duration;climateByVIN[vin]=temp to duration}
            try {snapshot=readSnapshot(vin);lastRefreshAt=android.os.SystemClock.elapsedRealtime();refreshQueued=false} catch(e: Exception) {if(e is SessionExpiredException) throw e;invalidateSnapshot(vin);notice+="；车况可稍后刷新"}
        })
    }
    private fun performPreview(action: Action,temp: Int,duration: Int) {
        busy=true;operationTitle="演示：正在发送「${actionTitle(action)}」…";render()
        handler.postDelayed({
            when(action) {
                Action.LOCK -> snapshot.put("doorLock","0");Action.UNLOCK -> snapshot.put("doorLock","1")
                Action.START -> snapshot.put("engineState","1");Action.STOP -> snapshot.put("engineState","0")
                Action.AIR_ON -> {snapshot.put("airState","0");temperature=temp;minutes=duration;climateByVIN[selected!!.getString("vin")]=temp to duration}
                Action.AIR_OFF -> snapshot.put("airState","1")
                Action.CLOSE -> snapshot.put("windowStatus","0");Action.OPEN -> snapshot.put("windowStatus","1");Action.VENT -> snapshot.put("windowStatus","2")
                else -> Unit
            }
            if(action in listOf(Action.CLOSE,Action.OPEN,Action.VENT) && VehicleWindows.readings(snapshot).isNotEmpty()) {
                val value=when(action) {Action.CLOSE->"2";Action.OPEN->"open";else->"vent"}
                listOf("frontLeft","frontRight","backLeft","backRight").forEach {snapshot.put(it+"WindowState",value)}
            }
            snapshot=VehiclePresentation.snapshot(snapshot,selected!!.optString("platform"))
            busy=false;activeAction=null;notice="演示：${actionTitle(action)}成功";noticeKind="success";render()
        },700)
    }
    private fun showSheet(title: String,dismissible: Boolean=true,body: (LinearLayout,Dialog)->Unit): Dialog = ui.sheet(this,title,dismissible=dismissible,onDismiss={
        handler.postDelayed({if(!isDestroyed) {requestRefresh();maybeShowControlGuide()}},200)
    },body=body)
    private fun confirm(title: String,message: String,positive: String,send: ()->Unit) {
        overlay=showSheet(title) {body,dialog ->
            ui.label(body,message,15f,ui.secondary);ui.space(body,24)
            body.addView(ui.action(positive,true) {dialog.dismiss();send()});ui.space(body,8)
            body.addView(ui.action("取消") {dialog.dismiss();render()})
        }
        overlay?.setOnDismissListener {if(!isDestroyed && !busy) render()}
    }
    /**
     * 空调控制弹层（版式对齐解析包）：状态卡 → 温度旋钮 → 温度磁贴 → 滑杆 → 温度胶囊 → 双按钮。
     *
     * 只做协议真正支持的指令：开关空调（AIR_ON / AIR_OFF）、整数摄氏度、运行时长。
     * · 温度步进 1℃：协议 temperature 参数是整数，做 0.5℃ 会出现「界面变了、车没变」；
     * · 前除霜：现有车控目录里没有对应指令，故不设该按钮（不做假控件）；
     * · 空气净化：STSP 参数化指令，点击进入参数核对面板，非 STSP 车型如实置灰。
     * 旋钮 / 滑杆 / 胶囊三个入口单向联动到同一份 target，下发后以车况回读为准。
     */
    private fun climate() {
        if(VehicleExecution.isBusy) {Toast.makeText(this,"车控正在执行，请稍候",Toast.LENGTH_SHORT).show();return}
        if(!canControl()) return
        overlay=showSheet("空调控制") {body,dialog ->
            if(provider=="qq") {
                ui.label(body,"QQ当前仅开放已验证的25℃、5分钟空调参数。",14f,ui.secondary);ui.space(body,16)
                body.addView(ui.action(WidgetToggle.next("AIR",snapshot)?.title ?: "刷新空调状态",true) {dialog.dismiss();requestToggle("AIR",25,5)})
                return@showSheet
            }
            var target=temperature;var duration=minutes
            val airState=StatefulControl.state("AIR",snapshot)
            val airOn=airState=="已开启"
            val indoor=snapshot.optString("indoorTemp").ifBlank {snapshot.optString("inDoorTemp")}.takeIf {it.isNotBlank() && it!="null"}

            // ── 状态卡
            val stateCard=ui.row().apply {
                background=ui.shape(ui.tileSurface,16);setPadding(ui.dp(14),ui.dp(14),ui.dp(14),ui.dp(14));gravity=Gravity.CENTER_VERTICAL
            }
            stateCard.addView(ui.icon(R.drawable.ic_fan,20,ui.mint));ui.gap(stateCard,12)
            val stateTexts=ui.column()
            ui.label(stateTexts,when(airState){"已开启"->"空调已开启";"已关闭"->"空调已关闭";else->"空调状态待确认"},15f,ui.white,true)
            ui.space(stateTexts,3)
            ui.label(stateTexts,if(indoor!=null) "车内温度 $indoor℃" else "车内温度未知 · 需车辆已启动",12f,ui.secondary)
            ui.weighted(stateCard,stateTexts)
            body.addView(stateCard);ui.space(body,14)

            // ── 温度卡（大号数字 + 自绘圆环旋钮）
            var syncUi: (Int)->Unit = {}
            val tempCard=ui.column().apply {background=ui.shape(ui.tileSurface,16);setPadding(ui.dp(16),ui.dp(12),ui.dp(16),ui.dp(12))}
            val tempRow=ui.row().apply {gravity=Gravity.CENTER_VERTICAL}
            val tempCol=ui.column()
            ui.label(tempCol,"设定温度",12f,ui.secondary);ui.space(tempCol,2)
            val display=ui.text("$target",44f,ui.white,true).apply {typeface=Typeface.create("sans-serif-light",Typeface.BOLD)}
            tempCol.addView(display)
            ui.label(tempCol,"℃",12f,ui.secondary)
            ui.weighted(tempRow,tempCol)
            val dial=TemperatureDial(this).apply {
                value=target;accent=ui.mint;trackColor=ui.border;valueColor=ui.white;unitColor=ui.secondary
                onChanged={t->syncUi(t)}
            }
            tempRow.addView(dial,LinearLayout.LayoutParams(ui.dp(116),ui.dp(116)))
            tempCard.addView(tempRow)
            ui.space(tempCard,10)

            // ── 温度磁贴：一键降温 / 一键升温 / 运行时长
            val tiles=ui.row()
            fun nudgeTile(label: String,sub: String,icon: Int,work: ()->Unit): View {
                val cell=ui.column().apply {
                    gravity=Gravity.CENTER;background=ui.shape(ui.card,12,ui.border)
                    setPadding(0,ui.dp(10),0,ui.dp(10));contentDescription="$label，$sub"
                }
                cell.addView(ui.icon(icon,18,ui.mint))
                ui.space(cell,5)
                ui.label(cell,label,12f,ui.white,true).apply {gravity=Gravity.CENTER}
                ui.space(cell,1)
                ui.label(cell,sub,9.5f,ui.secondary).apply {gravity=Gravity.CENTER}
                ui.interactive(cell,canControl(),work)
                return cell
            }
            val durationNote=ui.text("运行时长 $duration 分钟（每次 ±5）",10.5f,ui.secondary)
            ui.weighted(tiles,nudgeTile("一键降温","−1℃",R.drawable.ic_minus){syncUi((target-1).coerceAtLeast(16))});ui.gap(tiles,8)
            ui.weighted(tiles,nudgeTile("一键升温","+1℃",R.drawable.ic_plus){syncUi((target+1).coerceAtMost(30))});ui.gap(tiles,8)
            ui.weighted(tiles,nudgeTile("运行时长","±5 分钟",R.drawable.ic_clock){duration=if(duration>=30) 5 else duration+5;durationNote.text="运行时长 $duration 分钟（每次 ±5）"})
            tempCard.addView(tiles)
            ui.space(tempCard,8);tempCard.addView(durationNote)
            body.addView(tempCard);ui.space(body,14)

            // ── 温度滑杆
            val seek=SeekBar(this).apply {
                max=14;progress=target-16
                progressTintList=ColorStateList.valueOf(ui.mint);thumbTintList=ColorStateList.valueOf(ui.mint)
                contentDescription="设定温度 16 至 30 摄氏度"
            }
            seek.setOnSeekBarChangeListener(object: SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?,p: Int,user: Boolean) {if(user) syncUi(p+16)}
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
            body.addView(seek)
            val bounds=ui.row();ui.weighted(bounds,ui.text("16℃",11f,ui.secondary));bounds.addView(ui.text("30℃",11f,ui.secondary))
            body.addView(bounds);ui.space(body,12)

            // ── 温度快捷胶囊
            val presets=ui.row()
            listOf(18,22,26).forEachIndexed {idx,t->
                val on=t==target
                val chip=ui.text("$t℃",12.5f,if(on) Color.WHITE else ui.white,on).apply {
                    gravity=Gravity.CENTER;setPadding(0,ui.dp(11),0,ui.dp(11))
                    background=ui.shape(if(on) ui.mint else ui.tileSurface,12,ui.border)
                }
                ui.interactive(chip,canControl()){syncUi(t)}
                if(idx>0) ui.gap(presets,8)
                ui.weighted(presets,chip)
            }
            body.addView(presets);ui.space(body,14)

            // ── 空气净化（STSP 参数化指令，需先核对参数）
            val purify=ui.row().apply {background=ui.shape(ui.tileSurface,16);setPadding(ui.dp(14),ui.dp(12),ui.dp(14),ui.dp(12));gravity=Gravity.CENTER_VERTICAL}
            purify.addView(ui.icon(R.drawable.ic_wind,18,if(stsp()) ui.mint else ui.secondary));ui.gap(purify,12)
            val purifyTexts=ui.column()
            ui.label(purifyTexts,"空气净化",14f,ui.white,true)
            ui.space(purifyTexts,2)
            ui.label(purifyTexts,if(stsp()) "STSP 参数化指令，点击核对参数后下发" else "当前协议未开放空气净化指令",11.5f,ui.secondary)
            ui.weighted(purify,purifyTexts)
            purify.addView(ui.icon(R.drawable.ic_chevron,13,ui.secondary))
            ui.interactive(purify,stsp()&&canControl()){dialog.dismiss();stspFeatures()}
            body.addView(purify);ui.space(body,16)

            // ── 底部双按钮：开/关空调 + 设为 N℃
            val buttons=ui.row()
            val toggleButton=ui.action(if(airOn) "关闭空调" else "开启空调",false,canControl()) {
                dialog.dismiss();if(airOn) request(Action.AIR_OFF) else request(Action.AIR_ON,target,duration)
            }
            ui.weighted(buttons,toggleButton);ui.gap(buttons,10)
            val applyButton=ui.action("设为 $target℃",true,canControl()) {dialog.dismiss();request(Action.AIR_ON,target,duration)}
            ui.weighted(buttons,applyButton)
            body.addView(buttons);ui.space(body,12)
            ui.label(body,"指令会真的发给车辆，执行结果以车况回读为准。温度在最终成功回执后才算生效。",11.5f,ui.secondary)

            // 三向联动：任一处改动都同步数字、滑杆、胶囊与「设为 N℃」
            syncUi={t->
                target=t.coerceIn(16,30)
                display.text="$target"
                if(seek.progress!=target-16) seek.progress=target-16
                applyButton.text="设为 $target℃"
            }
        }
    }
    private fun engineOptions() {
        overlay=showSheet("发动机控制") {body,dialog->
            ui.label(body,"STSP发动机状态待确认，请明确选择操作。运行时长由车辆决定，不承诺定时关闭。",14f,ui.orange);ui.space(body,20)
            body.addView(ui.action("启动发动机",true,canControl()) {dialog.dismiss();request(Action.START)});ui.space(body,10)
            body.addView(ui.action("熄火",false,canControl()) {dialog.dismiss();request(Action.STOP)})
        }
    }
    private fun zhiyunControl(action: String) {
        executeConfigured(ConfiguredControl(title=ConfiguredControl.extras.getValue(action),action=action))
    }
    private fun sunroof() {
        val car=selected ?: return
        if(!permissions.sunroof || !canControl()) return
        val type=car.optString("sunroofType").takeIf {it in setOf("0","1")} ?: "0"
        overlay=showSheet("天窗控制") {body,dialog->
            val options=listOf("1" to "zhiyun:sunroofOpen","2" to "zhiyun:sunroofVent","0" to "zhiyun:sunroofClose")
            options.forEach {(value,action)->
                val title=ConfiguredControl.extras.getValue(action)
                body.addView(ui.action(title,false,canControl()) {
                    dialog.dismiss()
                    if(provider=="zhiyun") zhiyunControl(action)
                    else executeConfigured(ConfiguredControl(title=title,action="sunroof",
                        parameters=JSONObject().put("skylightType",type).put("controlType",value)))
                })
                ui.space(body,8)
            }
        }
    }
    private fun tailgate() {
        if(!permissions.hasTailgate || !canControl()) return
        if(permissions.trunkUnlock && !permissions.tailgateOpen && !permissions.tailgateClose) {
            zhiyunControl("zhiyun:trunkUnlock")
            return
        }
        overlay=showSheet("尾门控制") {body,dialog ->
            ui.label(body,"操作前请确认车后方有足够空间。",14f,ui.secondary)
            fun option(title: String,work: ()->Unit) {
                ui.space(body,10)
                body.addView(ui.action(title,false,canControl()) {dialog.dismiss();work()})
            }
            if(permissions.tailgateOpen) option("打开尾门") {
                if(provider=="zhiyun") zhiyunControl("zhiyun:electricTailgateOpen") else request(Action.TAIL_OPEN)
            }
            if(permissions.tailgateClose) option("关闭尾门") {
                if(provider=="zhiyun") zhiyunControl("zhiyun:electricTailgateClose") else request(Action.TAIL_CLOSE)
            }
            if(permissions.trunkUnlock) option("仅解锁后备箱") {zhiyunControl("zhiyun:trunkUnlock")}
        }
    }
    private fun location() {
        val car=selected ?: return
        startActivity(Intent(this,VehicleMapActivity::class.java).putExtra("vin",car.getString("vin")).putExtra("provider",provider).putExtra("name",carName(car)).putExtra("preview",preview))
    }
    private fun openUpdates() {startActivity(Intent(this,AppUpdateActivity::class.java))}
    /** 「版本与更新」副标题：如实反映后台检查结果（有新版本 / 上次检查失败 / 已是最新）。 */
    private fun updateSubtitle(): String {
        UpdateDiscovery.offer?.let {return "发现新版本 ${it.version} · 点按查看"}
        UpdateDiscovery.lastFailure?.let {return "上次检查失败：$it"}
        if(UpdateDiscovery.checkedOnce) return "当前已是最新版本"
        return "更新内容与下载安装"
    }
    /** 「账号资料」副标题：服务通道 + 登录态。 */
    private fun accountSubtitle(): String {
        if(preview) return "本地演示 · 不联网"
        return VehicleProviders.title(provider)+" · "+(if(loggedIn) "已登录" else "需重新登录")
    }
    private fun accountDialog() {
        val installed=packageManager.getPackageInfo(packageName,0)
        ui.sheet(this,"账号资料") {body,dialog->
            fun info(title: String,value: String) {
                val row=ui.row().apply {gravity=Gravity.CENTER_VERTICAL;setPadding(0,ui.dp(11),0,ui.dp(11))}
                ui.weighted(row,ui.text(title,13.5f,VStyle.sub(ui)))
                row.addView(ui.text(value,13.5f,VStyle.text(ui),true))
                body.addView(row)
                body.addView(View(this).apply {background=ui.shape(VStyle.line(ui),1)},LinearLayout.LayoutParams(-1,1))
            }
            info("服务通道",if(preview) "本地演示" else VehicleProviders.title(provider))
            info("登录状态",if(loggedIn) "已登录 · 会话保存在本机" else "未登录")
            info("绑定车辆","${cars.size} 台")
            info("本机账号标识",if(preview) "—" else runCatching {service.accountTag().take(12)}.getOrDefault("—"))
            info("客户端","Android ${installed.versionName}")
            ui.space(body,14)
            ui.label(body,"密码只在登录时提交给官方服务器，本机不保存明文；会话可导出备份。",11.5f,VStyle.sub(ui))
            ui.space(body,14)
            body.addView(ui.action("会话备份 · 导出 / 导入",false,provider=="chery") {
                dialog.dismiss()
                ProfileExtras.sessionDialog(this,ui,provider,onRestored={task("正在恢复会话…",{loggedIn=service.restore();selected=null;cars=emptyList();snapshot=JSONObject();refreshSelected()})})
            })
        }
    }
    private fun disclaimerDialog() {
        ui.sheet(this,"免责声明") {body,_->
            ui.label(body,"v1 · 独立非官方客户端",11.5f,VStyle.sub(ui))
            ui.space(body,12)
            listOf(
                "本应用为第三方非官方客户端，与奇瑞汽车及相关公司无隶属、授权或合作关系。",
                "所有车控指令通过官方开放接口下发，执行结果以车辆实际状态为准；因网络、车辆状态或账号权限导致的失败，本应用不承担责任。",
                "账号会话仅保存在本机，可随时清除或导出备份，请勿在非本人设备上登录。",
                "使用本应用产生的一切后果（含违反官方协议的风险）由使用者自行承担。"
            ).forEachIndexed {idx,text->
                val row=ui.row()
                ui.label(row,"${idx+1}.",12.5f,VStyle.sub(ui))
                ui.gap(row,6)
                ui.weighted(row,ui.text(text,12.5f,VStyle.text(ui)).apply {setLineSpacing(0f,1.25f)})
                body.addView(row)
                ui.space(body,10)
            }
        }
    }
    private fun settings() {
        overlay=showSheet("设置与账号") {body,dialog ->
            profileContent(body,dialog)
        }
    }
    /**
     * 「我的」页：结构照解析包 rc3（设置主列表顺序）+ tq2（敬请期待 / 赞赏 / 页脚）。
     * 解析包自家的「准入与恢复码」「准入答题」「车控密码」属后端依赖模块，按约定不移植。
     */
    private fun profileContent(body: LinearLayout,dialog: Dialog?) {
            if(provider=="qq") {body.addView(ui.listRow("QQ车辆 VIN 绑定","暂不能自动获取车辆，请输入本人已授权车辆的17位VIN",R.drawable.ic_car,!busy && loggedIn) {dialog?.dismiss();bindQQVehicle()});ui.space(body,16)}
            val installed=packageManager.getPackageInfo(packageName,0)
            ui.label(body,"我的",28f,ui.white,true);ui.space(body,3)
            ui.label(body,"个人版 · 仅本人使用 · 数据只保存在本机",12f,ui.secondary);ui.space(body,16)
            // ── 用户资料卡（头像 / 账号 / 已登录胶囊 + 三列真实本机数据）
            // 解析包里的「积分 / 粉丝 / 认证车主」来自它自家后端，按约定不移植；
            // 三列换成我方真实可得的指标，绝不显示假数字。
            val me=ui.panel(16)
            val meRow=ui.row().apply {gravity=Gravity.CENTER_VERTICAL}
            val avatarBox=FrameLayout(this).apply {
                background=ui.shape(ui.tileSurface,999,ui.border)
                addView(ui.icon(R.drawable.ic_person,26,ui.white),FrameLayout.LayoutParams(ui.dp(26),ui.dp(26),Gravity.CENTER))
            }
            meRow.addView(avatarBox,LinearLayout.LayoutParams(ui.dp(56),ui.dp(56)))
            ui.gap(meRow,12)
            val meTexts=ui.column()
            ui.label(meTexts,if(preview) "本地演示" else VehicleProviders.title(provider)+"账号",17f,ui.white,true)
            ui.space(meTexts,3)
            ui.label(meTexts,"已同步 ${cars.size} 台车 · ${recentOps.size} 条操作记录",12f,ui.secondary)
            ui.weighted(meRow,meTexts)
            meRow.addView(ui.text(if(loggedIn) "已登录" else "未登录",11f,if(loggedIn) ui.ready else ui.secondary,true).apply {
                setPadding(ui.dp(9),ui.dp(4),ui.dp(9),ui.dp(4))
                background=ui.shape(if(loggedIn) Color.argb(36,Color.red(ui.ready),Color.green(ui.ready),Color.blue(ui.ready)) else ui.tileSurface,99)
            })
            me.addView(meRow);ui.space(me,12)
            ui.line(me,0)
            val alertSettingsNow=VehicleAlerts.settings(this)
            val alertOnCount=listOf(alertSettingsNow.tyre,alertSettingsNow.closure,alertSettingsNow.sunroof,alertSettingsNow.lock,alertSettingsNow.engine,alertSettingsNow.maintenance).count {it}
            val meStats=ui.row()
            listOf("在册车辆" to "${cars.size} 台","会话操作" to "${recentOps.size} 次","车况提醒" to "$alertOnCount 项").forEachIndexed {idx,(k,v)->
                if(idx>0) meStats.addView(View(this).apply {setBackgroundColor(ui.border)},LinearLayout.LayoutParams(ui.dp(1),ui.dp(28)))
                val col=ui.column().apply {gravity=Gravity.CENTER_HORIZONTAL;setPadding(0,ui.dp(10),0,0)}
                ui.label(col,v,16f,ui.white,true)
                ui.space(col,2)
                ui.label(col,k,11f,ui.secondary)
                ui.weighted(meStats,col)
            }
            me.addView(meStats)
            body.addView(me);ui.space(body,18)
            // ── 设置主列表：顺序与文案照搬解析包 rc3（账号资料 → … → 退出登录）
            val settingsCard=ui.panel(0,ui.card,16)
            var firstEntry=true
            fun entry(title: String,detail: String,icon: Int,enabled: Boolean=true,work: ()->Unit) {
                if(!firstEntry) ui.line(settingsCard,52)
                firstEntry=false
                settingsCard.addView(ui.listRow(title,detail,icon,enabled) {dialog?.dismiss();work()})
            }
            val appearanceNow=getSharedPreferences("appearance",MODE_PRIVATE).getString("displayMode","system")
            val modeLabel=when(appearanceNow) {"light"->"浅色";"dark"->"深色";else->"跟随系统"}
            val car=selected
            val photoCustom=car!=null && VehiclePhotoStore.file(this,car.optString("vin")).exists()
            entry("账号资料",accountSubtitle(),R.drawable.ic_person,!busy) {accountDialog()}
            entry("会话备份","导出 / 导入 · 换机免重复登录",R.drawable.ic_info,provider=="chery") {
                ProfileExtras.sessionDialog(this,ui,provider,onRestored={task("正在恢复会话…",{loggedIn=service.restore();selected=null;cars=emptyList();snapshot=JSONObject();refreshSelected()})})
            }
            entry("行程记录",when {
                car==null -> "请先绑定车辆"
                car.optString("platform") !in setOf("0","1") -> "本车暂不支持行程记录"
                else -> "最近行程与轨迹 · 官方接口读取"
            },R.drawable.ic_location,!busy && car!=null && car.optString("platform") in setOf("0","1")) {car?.let {openTrips(it)}}
            entry("诊断日志",runCatching {DiagnosticLog.current?.status()}.getOrNull() ?: "本机保存 · 默认关闭 · 可开关脱敏",R.drawable.ic_info) {startActivity(Intent(this,DiagnosticActivity::class.java))}
            entry("主题 / 皮肤","$modeLabel · 主题色、皮肤与首页显示",R.drawable.ic_info) {startActivity(Intent(this,ThemeSettingsActivity::class.java))}
            entry("车辆照片",when {car==null -> "请先绑定车辆";photoCustom -> "已自定义 · 点按更换";else -> "官方图 · 点按选择"},R.drawable.ic_car,!busy && car!=null) {pickVehiclePhoto(car?.optString("vin").orEmpty())}
            entry("桌面小组件","管理 / 添加",R.drawable.ic_car) {startActivity(Intent(this,WidgetConfigureActivity::class.java))}
            entry("免责声明","v1 · 非官方客户端，使用风险自担",R.drawable.ic_info) {disclaimerDialog()}
            entry("关于本应用",if(UpdateDiscovery.offer!=null) "Android ${installed.versionName} · 有新版" else "Android ${installed.versionName}",R.drawable.ic_download) {openUpdates()}
            entry("退出登录",if(preview) "退出演示，需重新进入" else "需重新登录",R.drawable.ic_person) {
                confirm("退出登录？","待确认指令会安全保留，重新登录后可继续查询。","退出登录") {
                    if(preview) {loggedIn=false;notice="";render(false)} else task("正在退出…",{service.logout();runCatching {garageCache.clear(provider)};loggedIn=false;selected=null;cars=emptyList();snapshot=JSONObject();notice="已退出登录，未确认指令已保留";noticeKind="info"})
                }
            }
            body.addView(settingsCard);ui.space(body,16)

            // ── 解析包 tq2：敬请期待 / 赞赏（都是静态文案，不含任何虚构数据）
            val future=ui.panel(16)
            ui.label(future,"敬请期待",13f,ui.secondary,true)
            ui.space(future,6)
            ui.label(future,"更多好玩功能",18f,ui.white,true)
            ui.space(future,4)
            ui.label(future,"新功能正在路上",12f,ui.secondary)
            body.addView(future);ui.space(body,12)
            val sponsor=ui.panel(16)
            ui.label(sponsor,"如果觉得软件好用，欢迎赞赏助力开发",12.5f,ui.secondary)
            ui.space(sponsor,12)
            sponsor.addView(ui.action("前往赞赏",false) {startActivity(Intent(this,AuthorSponsorActivity::class.java))})
            body.addView(sponsor);ui.space(body,14)
            ui.label(body,"${getString(R.string.app_name)} ${installed.versionName} · 个人版",11f,ui.secondary).apply {gravity=Gravity.CENTER}
            ui.space(body,20)
            // ── 以下为解析包没有、但本应用真实提供的功能，保留入口
            ui.label(body,"快捷触发方式",12f,ui.secondary,true);ui.space(body,8)
            val gestures=ui.panel(0,ui.card,16)
            listOf("holdEngine" to "启动 / 熄火","holdUnlock" to "解锁车门").forEachIndexed {idx,(key,title)->
                if(idx>0) ui.line(gestures,16)
                val isHold=preferences.getBoolean(key,true)
                val row=ui.row().apply {setPadding(ui.dp(16),ui.dp(12),ui.dp(14),ui.dp(12));minimumHeight=ui.dp(56)}
                ui.weighted(row,ui.text(title,15f,ui.white,true))
                val toggle=ui.text(if(isHold) "长按" else "点按",13f,ui.mint,true).apply {
                    gravity=Gravity.CENTER;minHeight=ui.dp(36);setPadding(ui.dp(14),ui.dp(6),ui.dp(14),ui.dp(6))
                    background=ui.shape(ui.tileSurface,10,ui.border)
                }
                ui.interactive(toggle) {preferences.edit().putBoolean(key,!isHold).apply();dialog?.dismiss();render()}
                row.addView(toggle)
                gestures.addView(row)
            }
            body.addView(gestures);ui.space(body,18)
            ui.label(body,"我的车辆",12f,ui.secondary,true);ui.space(body,8)
            if(cars.isNotEmpty()) {
                val carList=ui.panel(0,ui.card,16)
                cars.forEachIndexed {idx,car->
                    if(idx>0) ui.line(carList,52)
                    carList.addView(ui.listRow(carName(car),"VIN ···· "+car.optString("vin").takeLast(4),if(selected?.optString("vin")==car.optString("vin"))R.drawable.ic_check else R.drawable.ic_car,!busy) {
                        dialog?.dismiss();selected=car;snapshot=JSONObject();notice="";val climate=climateByVIN[car.optString("vin")] ?: (if(provider=="qq")25 to 5 else 24 to 10);temperature=climate.first;minutes=climate.second
                        if(preview) {snapshot=previewState();render(false)} else {render(false);refresh(false)}
                    })
                }
                body.addView(carList);ui.space(body,14)
            }
            val account=ui.panel(0,ui.card,16)
            account.addView(ui.listRow(if(preview) "本地演示" else VehicleProviders.title(provider)+"账号","${cars.size} 辆绑定车辆 · 切换爱车",R.drawable.ic_person) {dialog?.dismiss();chooseCar()});body.addView(account);ui.space(body,20)
            ui.label(body,"车辆",12f,ui.secondary,true);ui.space(body,8)
            val vehicleSettings=ui.panel(0,ui.card,16)
            vehicleSettings.addView(ui.listRow("车辆服务：${VehicleProviders.title(provider)}","切换奇瑞汽车 / QQ / 智云互联",R.drawable.ic_car) {dialog?.dismiss();chooseProvider()})
            if(selected!=null) {ui.line(vehicleSettings,52);vehicleSettings.addView(ui.listRow("车辆贴纸","更换首页车图 · 按车辆保存",R.drawable.ic_car) {dialog?.dismiss();startActivity(Intent(this,VehicleStickerActivity::class.java).putExtra("vin",selected!!.getString("vin")).putExtra("provider",provider).putExtra("name",carName(selected!!)))})}
            if(selected!=null) {ui.line(vehicleSettings,52);vehicleSettings.addView(ui.listRow("车辆别名",selected?.let {carName(it)} ?: "",R.drawable.ic_car) {dialog?.dismiss();renameVehicle()})}
            body.addView(vehicleSettings)
            ui.space(body,18)
            ui.label(body,"钥匙与权限",12f,ui.secondary,true);ui.space(body,8)
            val keyCard=ui.panel(0,ui.card,16)
            val keyProviderOk=provider=="chery"
            keyCard.addView(ui.listRow("蓝牙钥匙",
                if(!keyProviderOk) "仅奇瑞汽车账号支持蓝牙数字钥匙" else BleKeyStatus.of(this,selected?.optString("vin")).run {title+" · "+detail},
                R.drawable.ic_key_nearby,keyProviderOk && !busy) {
                dialog?.dismiss()
                val car=selected
                if(car==null) {notice="请先绑定车辆后再开通蓝牙钥匙";render()} else BleKeyStatus.open(this,car,carName(car))
            })
            ui.line(keyCard,52)
            keyCard.addView(ui.listRow("钥匙使用说明","激活条件 · 配对 · 靠近解锁 · 后台保活",R.drawable.ic_info) {dialog?.dismiss();bleKeyGuide()})
            body.addView(keyCard)
            ui.space(body,20)
            if(selected!=null) {
                ui.label(body,"实验功能",12f,ui.secondary,true);ui.space(body,8)
                val enabled=preferences.getBoolean("homeDiyEnabled",false)
                val diyCard=ui.panel(0,ui.card,16)
                diyCard.addView(Switch(this).apply {text="启用主页 DIY";setTextColor(ui.white);textSize=15f;minHeight=ui.dp(56);setPadding(ui.dp(16),ui.dp(12),ui.dp(14),ui.dp(12));thumbTintList=ColorStateList.valueOf(ui.mint);isChecked=enabled;isEnabled=!busy;setOnCheckedChangeListener {_,value->check(preferences.edit().putBoolean("homeDiyEnabled",value).commit());homeCanvas=null;homeRestore=null;dialog?.dismiss();render()}})
                ui.line(diyCard,16)
                diyCard.addView(ui.listRow("主页 DIY · 测试",if(enabled) "编辑布局、标签与条件样式" else "请先开启主页 DIY",R.drawable.ic_info,!busy && enabled) {dialog?.dismiss();openStudioDiy()})
                body.addView(diyCard);ui.space(body,6)
                ui.label(body,"默认关闭，使用原主页；开启后应用已保存的 DIY 布局。关闭不会删除配置。",12f,ui.secondary)
                ui.space(body,18)
            }
            ui.label(body,"交互偏好",12f,ui.secondary,true);ui.space(body,8)
            val confirmCard=ui.panel(0,ui.card,16)
            confirmCard.addView(Switch(this).apply {text="所有车控前均弹窗确认";setTextColor(ui.white);textSize=15f;minHeight=ui.dp(56);setPadding(ui.dp(16),ui.dp(12),ui.dp(14),ui.dp(12));isChecked=preferences.getBoolean("confirm",true);thumbTintList=ColorStateList.valueOf(ui.mint);setOnCheckedChangeListener {_,v->preferences.edit().putBoolean("confirm",v).apply()}})
            body.addView(confirmCard)
            ui.space(body,6);ui.label(body,"开启后，每次发送前确认；关闭后可一键发送车控。",12f,ui.secondary);ui.space(body,22)
            ui.label(body,"车辆工具",12f,ui.secondary,true);ui.space(body,8)
            val tools=ui.panel(0,ui.card,18)
            tools.addView(ui.listRow("计算器","工程模式密码计算器",R.drawable.ic_calculator) {dialog?.dismiss();startActivity(Intent(this,EngineeringPasswordActivity::class.java).putExtra("vin",selected?.optString("vin").orEmpty()))});ui.line(tools,52)
            tools.addView(ui.listRow("首页顶部自定义","上下位置 · 车况栏位标题与绑定字段",R.drawable.ic_grid) {dialog?.dismiss();openHomeTopLayoutEditor()});body.addView(tools);ui.space(body,22)
            ui.label(body,"操作与外观",12f,ui.secondary,true);ui.space(body,8)
            val look=ui.panel(0,ui.card,18)
            look.addView(ui.listRow("操作方式","单按钮开关、状态反馈与确认方式",R.drawable.ic_info) {dialog?.dismiss();startActivity(Intent(this,ControlGuideActivity::class.java).putExtra("stsp",stsp()))});body.addView(look);ui.space(body,22)
            ui.label(body,"桌面与小组件",12f,ui.secondary,true);ui.space(body,8)
            val desk=ui.panel(0,ui.card,18)
            desk.addView(ui.listRow("小组件后台刷新","可调间隔 · 最低10秒",R.drawable.ic_info) {dialog?.dismiss();startActivity(Intent(this,WidgetRefreshSettingsActivity::class.java))});ui.line(desk,52)
            desk.addView(ui.listRow("桌面快捷操作","长按 App 图标 · 自定义操作菜单",R.drawable.ic_car) {dialog?.dismiss();startActivity(Intent(this,HomeQuickActionsSettingsActivity::class.java).putExtra("preview",preview))});body.addView(desk);ui.space(body,22)
            ui.label(body,"数据与诊断",12f,ui.secondary,true);ui.space(body,8)
            val data=ui.panel(0,ui.card,18)
            data.addView(ui.listRow("原始车况数据","逐项查看各接口返回的原始 JSON",R.drawable.ic_grid) {dialog?.dismiss();vehicleData()});ui.line(data,52)
            data.addView(ui.listRow("复制脱敏日志","导出当前诊断日志到剪贴板",R.drawable.ic_info) {dialog?.dismiss();Toast.makeText(this,ProfileExtras.copyRedactedLog(this),Toast.LENGTH_SHORT).show()});body.addView(data);ui.space(body,22)
            ui.label(body,"关于",12f,ui.secondary,true);ui.space(body,8)
            val about=ui.panel(0,ui.card,18)
            about.addView(ui.listRow("版本与更新","Android ${installed.versionName} · ${updateSubtitle()}",R.drawable.ic_download) {dialog?.dismiss();openUpdates()});ui.line(about,52)
            about.addView(ui.listRow("关于本应用",if(UpdateDiscovery.offer!=null) "独立非官方客户端 · 有新版" else "独立非官方客户端 · 数据只在本机",R.drawable.ic_info) {dialog?.dismiss();ProfileExtras.aboutDialog(this,ui,installed.versionName.orEmpty(),if(android.os.Build.VERSION.SDK_INT>=28) installed.longVersionCode else installed.versionCode.toLong())});body.addView(about);ui.space(body,12)
            ui.label(body,"CheryVehicleSDK ${getString(R.string.vehicle_sdk_version)} · 独立非官方客户端",11f,ui.secondary).apply {gravity=Gravity.CENTER}
    }
    private fun openHomeTopLayoutEditor() {
        var config=HomeTopLayoutStore.load(this)
        overlay?.dismiss()
        overlay=showSheet("首页顶部自定义") { body, dialog ->
            fun rebuild() {
                body.removeAllViews()
                ui.label(body,"顶部组件上下位置",12f,ui.secondary,true);ui.space(body,8)
                val orderRow=ui.row().apply {background=ui.shape(ui.tileSurface,12,ui.border);setPadding(ui.dp(4),ui.dp(4),ui.dp(4),ui.dp(4))}
                listOf(false to "车况条在上 · 展台在下", true to "展台在上 · 车况条在下").forEachIndexed { idx, (carFirstVal, label) ->
                    if(idx>0) ui.gap(orderRow,4)
                    val active=config.carFirst==carFirstVal
                    val btn=ui.text(label,12f,if(active) ui.accentText else ui.secondary,active).apply {
                        gravity=Gravity.CENTER;setPadding(ui.dp(8),ui.dp(10),ui.dp(8),ui.dp(10))
                        background=if(active) ui.shape(ui.mint,10) else null
                        ui.interactive(this) { config=config.copy(carFirst=carFirstVal); HomeTopLayoutStore.save(this@MainActivity,config); rebuild(); render(false) }
                    }
                    ui.weighted(orderRow,btn)
                }
                body.addView(orderRow);ui.space(body,18)
                val hdr=ui.row()
                ui.weighted(hdr,ui.text("车况数据条栏位（${config.slots.size}/4）",12f,ui.secondary,true))
                if(config.slots.size<4) {
                    val addBtn=ui.text("+ 添加栏位",12f,ui.mint,true).apply {
                        setPadding(ui.dp(8),ui.dp(4),ui.dp(8),ui.dp(4))
                        ui.interactive(this) {
                            val next=config.slots + TelemetrySlotConfig("油耗","L","average_fuel",false)
                            config=config.copy(slots=next); HomeTopLayoutStore.save(this@MainActivity,config); rebuild(); render(false)
                        }
                    }
                    hdr.addView(addBtn)
                }
                body.addView(hdr);ui.space(body,8)
                val listCard=ui.panel(0,ui.tileSurface,16)
                config.slots.forEachIndexed { idx, slot ->
                    if(idx>0) ui.line(listCard,14)
                    val itemRow=ui.row().apply {setPadding(ui.dp(14),ui.dp(12),ui.dp(10),ui.dp(12))}
                    val info=ui.column()
                    val titleStr=(if(slot.title.isEmpty()) "自动标题" else slot.title)+(if(slot.unit.isEmpty()) "" else " · ${slot.unit}")
                    ui.label(info,"${idx+1}. $titleStr",14f,ui.white,true)
                    ui.space(info,3)
                    ui.label(info,HomeTopLayoutStore.displayName(slot.fieldKey),11f,ui.secondary)
                    ui.interactive(info) { editTelemetrySlot(idx, config) { updated -> config=updated; HomeTopLayoutStore.save(this@MainActivity,config); rebuild(); render(false) } }
                    ui.weighted(itemRow,info)
                    if(idx>0) {
                        val up=ui.text("↑",14f,ui.secondary,true).apply { setPadding(ui.dp(8),ui.dp(6),ui.dp(8),ui.dp(6)); ui.interactive(this) { val m=config.slots.toMutableList(); val tmp=m[idx]; m[idx]=m[idx-1]; m[idx-1]=tmp; config=config.copy(slots=m); HomeTopLayoutStore.save(this@MainActivity,config); rebuild(); render(false) } }
                        itemRow.addView(up)
                    }
                    if(idx<config.slots.size-1) {
                        val dn=ui.text("↓",14f,ui.secondary,true).apply { setPadding(ui.dp(8),ui.dp(6),ui.dp(8),ui.dp(6)); ui.interactive(this) { val m=config.slots.toMutableList(); val tmp=m[idx]; m[idx]=m[idx+1]; m[idx+1]=tmp; config=config.copy(slots=m); HomeTopLayoutStore.save(this@MainActivity,config); rebuild(); render(false) } }
                        itemRow.addView(dn)
                    }
                    if(config.slots.size>2) {
                        val del=ui.text("删",12f,ui.red,true).apply { setPadding(ui.dp(8),ui.dp(6),ui.dp(8),ui.dp(6)); ui.interactive(this) { val m=config.slots.toMutableList(); m.removeAt(idx); config=config.copy(slots=m); HomeTopLayoutStore.save(this@MainActivity,config); rebuild(); render(false) } }
                        itemRow.addView(del)
                    }
                    listCard.addView(itemRow)
                }
                body.addView(listCard);ui.space(body,18)
                ui.label(body,"车模四角标签（点击绑定车况字段）",12f,ui.secondary,true);ui.space(body,8)
                val badgeCard=ui.panel(0,ui.tileSurface,16)
                config.stageBadges.forEachIndexed { idx, b ->
                    if(idx>0) ui.line(badgeCard,14)
                    val bRow=ui.row().apply {setPadding(ui.dp(14),ui.dp(10),ui.dp(10),ui.dp(10))}
                    val bInfo=ui.column()
                    val titleStr=(if(b.title.isEmpty()) b.positionName else "${b.positionName} · ${b.title}")+(if(b.unit.isEmpty()) "" else " (${b.unit})")
                    ui.label(bInfo,titleStr,14f,if(b.enabled) ui.white else ui.secondary,true)
                    ui.space(bInfo,3)
                    ui.label(bInfo,HomeTopLayoutStore.displayName(b.fieldKey),11f,ui.secondary)
                    ui.interactive(bInfo) { editStageBadge(idx, config) { updated -> config=updated; HomeTopLayoutStore.save(this@MainActivity,config); rebuild(); render(false) } }
                    ui.weighted(bRow,bInfo)
                    val sw=Switch(this@MainActivity).apply {
                        isChecked=b.enabled; thumbTintList=ColorStateList.valueOf(ui.mint)
                        setOnCheckedChangeListener { _, checked ->
                            val m=config.stageBadges.toMutableList(); m[idx]=b.copy(enabled=checked)
                            config=config.copy(stageBadges=m); HomeTopLayoutStore.save(this@MainActivity,config); rebuild(); render(false)
                        }
                    }
                    bRow.addView(sw)
                    badgeCard.addView(bRow)
                }
                body.addView(badgeCard);ui.space(body,10)
                ui.label(body,"提示：点击任意栏位或角标可绑定常用字段或当前车辆最新原始 JSON 字段；长按首页车况条或车模角标也可直达此页。",11f,ui.secondary);ui.space(body,16)
                body.addView(ui.action("恢复默认布局") { HomeTopLayoutStore.reset(this@MainActivity); config=HomeTopLayoutConfig(); rebuild(); render(false) })
            }
            rebuild()
        }
    }
    private fun editTelemetrySlot(index: Int, current: HomeTopLayoutConfig, onSave: (HomeTopLayoutConfig)->Unit) {
        val slot=current.slots[index]
        val form=ui.column().apply { setPadding(ui.dp(18),ui.dp(12),ui.dp(18),ui.dp(6)) }
        ui.label(form,"自定义标题（留空用默认名）",12f,ui.secondary)
        val titleInput=EditText(this).apply { setText(slot.title); setSingleLine() }; form.addView(titleInput)
        ui.space(form,8)
        ui.label(form,"单位（如 %、km、V、℃，可留空）",12f,ui.secondary)
        val unitInput=EditText(this).apply { setText(slot.unit); setSingleLine() }; form.addView(unitInput)
        ui.space(form,8)
        val progressSwitch=Switch(this).apply { text="显示百分比进度条"; isChecked=slot.showProgress }; form.addView(progressSwitch)
        ui.space(form,8)
        ui.label(form,"绑定字段（选内置或填 raw:字段名）",12f,ui.secondary)
        val fieldInput=EditText(this).apply { setText(slot.fieldKey); setSingleLine() }; form.addView(fieldInput)
        ui.space(form,8)
        val pickPresetBtn=Button(this).apply {
            text="选择常用标准字段…"
            setOnClickListener {
                val labels=HomeTopLayoutStore.presets.map { it.name }.toTypedArray()
                android.app.AlertDialog.Builder(this@MainActivity).setTitle("选择常用字段").setItems(labels) { _, which ->
                    val p=HomeTopLayoutStore.presets[which]
                    fieldInput.setText(p.key); titleInput.setText(p.defaultTitle); unitInput.setText(p.defaultUnit); progressSwitch.isChecked=p.defaultProgress
                }.show()
            }
        }
        form.addView(pickPresetBtn)
        val rawPairs=HomeTopLayoutStore.rawScalarFields(snapshot)
        if(rawPairs.isNotEmpty()) {
            val pickRawBtn=Button(this).apply {
                text="从当前车辆原始 JSON 字段选择（${rawPairs.size} 项）…"
                setOnClickListener {
                    val labels=rawPairs.map { "${it.first} = ${it.second}" }.toTypedArray()
                    android.app.AlertDialog.Builder(this@MainActivity).setTitle("选择原始车况字段").setItems(labels) { _, which ->
                        val k=rawPairs[which].first
                        fieldInput.setText("raw:$k")
                        if(titleInput.text.toString().isBlank()) titleInput.setText(k)
                    }.show()
                }
            }
            form.addView(pickRawBtn)
        }
        val scrollWrap=ScrollView(this).apply { addView(form) }
        android.app.AlertDialog.Builder(this)
            .setTitle("编辑第 ${index+1} 栏车况")
            .setView(scrollWrap)
            .setNegativeButton("取消",null)
            .setPositiveButton("保存") { _, _ ->
                val fk=fieldInput.text.toString().trim().ifEmpty { slot.fieldKey }
                val updatedSlot=TelemetrySlotConfig(titleInput.text.toString().trim(), unitInput.text.toString().trim(), fk, progressSwitch.isChecked)
                val next=current.slots.toMutableList(); next[index]=updatedSlot
                onSave(current.copy(slots=next))
            }.show()
    }
    private fun editStageBadge(index: Int, current: HomeTopLayoutConfig, onSave: (HomeTopLayoutConfig)->Unit) {
        val b=current.stageBadges[index]
        val form=ui.column().apply { setPadding(ui.dp(18),ui.dp(12),ui.dp(18),ui.dp(6)) }
        val enabledSwitch=Switch(this).apply { text="显示此角标"; isChecked=b.enabled }; form.addView(enabledSwitch)
        ui.space(form,8)
        ui.label(form,"自定义标题（留空用默认名）",12f,ui.secondary)
        val titleInput=EditText(this).apply { setText(b.title); setSingleLine() }; form.addView(titleInput)
        ui.space(form,8)
        ui.label(form,"单位（如 ℃、V、km、%，可留空）",12f,ui.secondary)
        val unitInput=EditText(this).apply { setText(b.unit); setSingleLine() }; form.addView(unitInput)
        ui.space(form,8)
        ui.label(form,"绑定字段（默认 tyre:${b.id}，或填 raw:字段名）",12f,ui.secondary)
        val fieldInput=EditText(this).apply { setText(b.fieldKey); setSingleLine() }; form.addView(fieldInput)
        ui.space(form,8)
        form.addView(Button(this).apply {
            text="恢复默认胎压（自动兼容低压报警）"
            setOnClickListener { fieldInput.setText("tyre:${b.id}"); titleInput.setText(""); unitInput.setText("") }
        })
        form.addView(Button(this).apply {
            text="选择常用标准字段…"
            setOnClickListener {
                val labels=HomeTopLayoutStore.presets.map { it.name }.toTypedArray()
                android.app.AlertDialog.Builder(this@MainActivity).setTitle("选择常用字段").setItems(labels) { _, which ->
                    val p=HomeTopLayoutStore.presets[which]
                    fieldInput.setText(p.key); titleInput.setText(p.defaultTitle); unitInput.setText(p.defaultUnit)
                }.show()
            }
        })
        val rawPairs=HomeTopLayoutStore.rawScalarFields(snapshot)
        if(rawPairs.isNotEmpty()) {
            form.addView(Button(this).apply {
                text="从当前车辆原始 JSON 字段选择（${rawPairs.size} 项）…"
                setOnClickListener {
                    val labels=rawPairs.map { "${it.first} = ${it.second}" }.toTypedArray()
                    android.app.AlertDialog.Builder(this@MainActivity).setTitle("选择原始车况字段").setItems(labels) { _, which ->
                        val k=rawPairs[which].first
                        fieldInput.setText("raw:$k")
                        if(titleInput.text.toString().isBlank()) titleInput.setText(k)
                    }.show()
                }
            })
        }
        val scrollWrap=ScrollView(this).apply { addView(form) }
        android.app.AlertDialog.Builder(this)
            .setTitle("编辑${b.positionName}")
            .setView(scrollWrap)
            .setNegativeButton("取消",null)
            .setPositiveButton("保存") { _, _ ->
                val fk=fieldInput.text.toString().trim().ifEmpty { b.fieldKey }
                val updatedBadge=b.copy(enabled=enabledSwitch.isChecked, title=titleInput.text.toString().trim(), unit=unitInput.text.toString().trim(), fieldKey=fk)
                val next=current.stageBadges.toMutableList(); next[index]=updatedBadge
                onSave(current.copy(stageBadges=next))
            }.show()
    }
}

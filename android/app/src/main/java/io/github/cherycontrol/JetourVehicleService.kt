package io.github.cherycontrol
import android.content.Context
import io.github.cheryvehiclesdk.*
import org.json.JSONObject

class JetourVehicleService(private val context:Context):VehicleGateway {
 private val store=SecureStore(context)
 private val device=store.read("jetour.device") ?: java.util.UUID.randomUUID().toString().also {store.write("jetour.device",it)}
 private val transport=JetourDiagnosticTransport()
 private val account=JetourAccountClient(device,transport)
 private var session=store.read("jetour.session")?.let(::JSONObject)
 private var client:JetourSTSPClient?=null
 private var cars=listOf<JSONObject>()
 override var pending:CommandTicket?=store.read("jetour.ticket")?.let {val j=JSONObject(it);CommandTicket(j.getString("vin"),j.getString("seq"),j.getString("action"),accepted=j.optBoolean("accepted",true),platform=j.optInt("platform",2))};private set
 private fun save(t:CommandTicket) {pending=t;store.write("jetour.ticket",JSONObject().put("vin",t.vin).put("seq",t.seq).put("action",t.action).put("platform",t.platform).put("accepted",t.accepted).toString())}
 private fun clear() {store.write("jetour.ticket",null);pending=null}
 private fun c()=client ?: error("请重新登录捷途账号")
 override fun restore():Boolean {client=session?.let {JetourSTSPClient.fromSession(Config.bundled(context),it,transport)};return client!=null}
 override fun accountTag()=tag(session?.optString("local_phone").orEmpty())
 override fun login(phone:String,secret:String,sms:Boolean) {check(pending==null) {"请先处理未确认指令"};val next=if(sms)account.loginSMS(phone,secret) else account.login(phone,secret);next.put("local_phone",phone);store.write("jetour.session",next.toString());session=next;restore()}
 override fun sms(phone:String,slider:JSONObject?) {account.sendSMS(phone,slider)}
 override fun vehicles():List<JSONObject> {cars=c().vehicles().map {JSONObject(it.toString()).put("_jetourPlatform",it.optString("platform")).put("platform","2").put("vehicleName",listOf("vehicleName","carName","modelName","seriesName").map(it::optString).firstOrNull {n->n.isNotBlank()} ?: "我的捷途").put("_provider","jetour")};return cars}
 override fun state(vin:String):JSONObject {
  val row=vehicles().single {it.getString("vin")==vin}
  val raw=c().state(vin)
  return if(row.optString("_jetourPlatform")=="0") raw.put("_healthProtocol","ntsp") else JetourTelemetry.normalize(raw).put("_healthProtocol","stsp")
 }
 override fun mapLocation(vin:String)=VehicleLocation.parse(state(vin),vin).copy(source=VehicleLocationSource.JETOUR)
 override fun location(vin:String):Pair<Double,Double> {val s=state(vin);return s.getDouble("lat") to s.getDouble("lon")}
 override fun readData(key:String,vin:String,parameters:JSONObject):Any? {require(parameters.length()==0);return when(key){"state"->state(vin);"permissions"->c().permissions(vin);"scenes"->c().scenes(vin);else->error("捷途暂不支持该查询")}}
 override fun submit(action:Action,vin:String,temperature:Int,minutes:Int) {
  require(temperature in 16..30 && minutes in 5..30)
  val (name,params)=JetourControlMapping.basic(action,temperature,minutes)
  send(name,params,vin,action)
 }
 override fun submitConfigured(control:ConfiguredControl,vin:String) {
  ConfiguredControl.basics[control.action]?.let { require(control.parameters.length()==0);submit(it,vin,24,10);return }
  check(StatefulControl.group(control.action)==null) {"状态开关须先核对车况再执行"}
  send(control.action,control.parameters,vin,null,control)
 }
 @Synchronized private fun send(name:String,params:JSONObject,vin:String,basic:Action?=null,configured:ConfiguredControl?=null) {
  check(pending==null) {"请先处理未确认指令，禁止重复发送"}
  val row=vehicles().singleOrNull {it.optString("vin")==vin} ?: error("车辆不属于当前账号")
  if(basic!=null) VehiclePresentation.requireAction(basic,row) else VehiclePresentation.configured(configured!!,row)
  val code=store.read(codeKey(vin)).orEmpty()
  require(code.isEmpty() || Regex("[0-9]{6}").matches(code))
  try {
   val ticket=if(row.optString("_jetourPlatform")=="0") {
    check(code.isNotEmpty()) {"请先在车辆页面设置捷途六位控车密码"}
    c().verifyNTSPControlPassword(vin,code)
    c().submitNTSPCommand(vin,name,params,::save)
   } else {
    val model=JetourModelCode.resolve(vin,row) {c().permissions(vin)}
    val feature=STSPFeatureOptions.feature(name)
    if(feature!=null)c().submitFeature(vin,feature,STSPFeatureOptions.normalized(name,params),model,code,::save)
    else c().submitControl(vin,name,params,model,code,::save)
   }
   save(ticket)
  } catch(e:STSPException) {clear();throw e}
    catch(e:JetourNTSPException) {clear();throw e}
 }
 private fun codeKey(vin:String)="jetour.controlCode."+AppUpdateProtocol.digest((accountTag()+"|"+vin).toByteArray())
 fun setControlCode(vin:String,code:String?) {check(vehicles().any {it.optString("vin")==vin});require(code==null || Regex("[0-9]{6}").matches(code));store.write(codeKey(vin),code);DiagnosticLog.current?.record("jetour.control_code.saved",JSONObject().put("configured",code!=null).put("length",code?.length ?: 0))}
 override fun receipt(wait:Boolean):CommandResult {val t=pending ?: error("没有待确认指令");check(t.seq.isNotBlank()) {"未取得回执编号，请核实车况，禁止重发"};return (if(wait)c().waitForCommand(t) else c().commandResult(t)).also {if(it.status in setOf("success","failed"))clear()}}
 override fun dismissPending(expected:CommandTicket) {check(pending==expected);clear()}
 override fun logout() {store.write("jetour.session",null);session=null;client=null;cars=emptyList()}
 companion object {
  private fun tag(phone:String)=AppUpdateProtocol.digest((phone+"|jetour").toByteArray())
  fun storedAccount(store:CredentialStore):String? {
   val saved=store.read("jetour.session")?.let(::JSONObject) ?: return null
   if(saved.optString("sdk_token").isBlank()) return null
   return saved.optString("local_phone").takeIf {it.isNotBlank()}?.let(::tag)
  }
  @Volatile private var instance:JetourVehicleService?=null;@Synchronized fun shared(c:Context)=instance ?: JetourVehicleService(c.applicationContext).also {instance=it}}
}

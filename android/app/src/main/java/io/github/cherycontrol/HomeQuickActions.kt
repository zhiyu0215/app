package io.github.cherycontrol

import android.content.Context
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import org.json.JSONArray
import org.json.JSONObject

class HomeQuickActions(private val c: Context) {
 private val store=SecureStore(c)
 private val prefs=c.getSharedPreferences("home_quick_actions",Context.MODE_PRIVATE)
 val enabled get()=prefs.getBoolean("enabled",true)
 fun setEnabled(value: Boolean) {check(prefs.edit().putBoolean("enabled",value).commit());publish()}
 val showsVehicleName get()=prefs.getBoolean("showsVehicleName",true)
 fun setShowsVehicleName(value: Boolean) {check(prefs.edit().putBoolean("showsVehicleName",value).commit());publish()}
 fun subtitle(e: HomeQuickAction)=listOfNotNull(if(showsVehicleName) VehicleAliases.name(c,e.provider,e.vin,VehicleModel.DISPLAY_NAME) else null,e.vin.takeLast(4),VehicleProviders.title(e.provider)).joinToString(" · ")
 val configured get()=store.read("home.actions")!=null
 fun load(): List<HomeQuickAction> = runCatching {HomeQuickAction.decode(store.read("home.actions") ?: "[]")}.getOrDefault(emptyList())
 fun resolve(id: String)=if(enabled) load().singleOrNull {it.id==id} else null
 fun save(items: List<HomeQuickAction>) {require(items.size<=4 && items.map {it.id}.distinct().size==items.size);items.forEach {it.validate()};store.write("home.actions",JSONArray(items.map {it.json()}).toString());publish()}
 fun recommended(cars: List<JSONObject>,provider: String,account: String): List<HomeQuickAction> {
  val car=cars.firstOrNull {it.optString("platform") in listOf("0","1","zhiyun","qq")} ?: return emptyList()
  return listOf(Action.LOCK,Action.AIR_ON,Action.FIND,Action.CLOSE).filter {VehiclePresentation.allows(it,car)}.map {HomeQuickAction(title=it.title,provider=provider,account=account,vin=car.getString("vin"),vehicleName=car.optString("vehicleName").take(100),action=it,temperature=if(provider=="qq") 25 else 24,minutes=if(provider=="qq") 5 else 10)}
 }
 /** Invoked on the serialized vehicle executor; no network is sent while publishing menus. */
 fun synchronize(provider: String,cars: List<JSONObject>,service: VehicleGateway,loggedIn: Boolean) {
  if(!loggedIn) {publish(emptyList());return}
  if(!configured) save(recommended(cars,provider,service.accountTag()))
  publish(load().filter {it.provider!=provider || cars.any {car->it.matches(provider,service.accountTag(),car)}})
 }
 fun publish(items: List<HomeQuickAction> = load()) {
  val manager=c.getSystemService(ShortcutManager::class.java)
  val selected=if(enabled) items.take(minOf(4,manager.maxShortcutCountPerActivity)) else emptyList()
  val ids=selected.map {it.id}
  val obsolete=(manager.dynamicShortcuts+manager.pinnedShortcuts).filter {it.isEnabled && it.id !in ids}.map {it.id}.distinct()
  if(obsolete.isNotEmpty()) manager.disableShortcuts(obsolete,"此快捷操作已失效，请在 App 内重新配置")
  if(ids.isNotEmpty()) manager.enableShortcuts(ids)
  val shortcuts=selected.mapIndexed {index,e->ShortcutInfo.Builder(c,e.id).setActivity(android.content.ComponentName(c,MainActivity::class.java)).setShortLabel(e.title).setLongLabel("${e.title} · ${subtitle(e)}").setRank(index)
   .setIcon(Icon.createWithResource(c,when(e.action) {Action.LOCK->R.drawable.ic_lock;Action.UNLOCK->R.drawable.ic_unlock;Action.AIR_ON,Action.AIR_OFF->R.drawable.ic_fan;Action.FIND->R.drawable.ic_find;else->R.drawable.ic_car}))
   .setIntent(Intent(c,HomeQuickActionActivity::class.java).setAction("${c.packageName}.HOME_ACTION").putExtra("entry",e.id)).build()}
  fun signature(s: ShortcutInfo)=listOf(s.id,s.shortLabel?.toString(),s.longLabel?.toString(),s.rank.toString(),s.isEnabled.toString())
  if(manager.dynamicShortcuts.sortedBy {it.rank}.map(::signature)!=shortcuts.map(::signature)) manager.dynamicShortcuts=shortcuts
 }
}

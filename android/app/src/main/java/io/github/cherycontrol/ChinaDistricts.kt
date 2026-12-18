package io.github.cherycontrol

import android.content.Context

/**
 * 离线区县中心点反查。
 *
 * 解析包定位页的「位置」不是逆向地理编码接口，而是内置的 `res/raw/china_districts.csv`
 * 做最近区县匹配（`qs.e()` 读表 → `mm2.F(lat, lon, list)` 找最近区县中心）。
 * 表来源：AreaCity-JsSpider-StatsGov（MIT），坐标为高德 GCJ-02 区县中心点。
 * 这里照搬同一张表与同一算法：不联网、不需要逆地理 Key，也绝不编造门牌地址。
 */
object ChinaDistricts {
 data class Place(val label: String,val short: String,val latitude: Double,val longitude: Double)
 /** 解析包 mm2.F 的阈值是 5°（平方 25）；这里收紧到 0.5°（约 55km），避免把几百公里外的区县当成车辆位置。 */
 private const val MAX_DEGREES=0.5
 @Volatile private var cached: List<Place>?=null

 fun nearest(context: Context,latitude: Double,longitude: Double): Place? {
  if(latitude==0.0 && longitude==0.0) return null
  val list=load(context)
  if(list.isEmpty()) return null
  val cos=Math.cos(Math.toRadians(latitude))
  var best: Place?=null
  var bestDistance=Double.MAX_VALUE
  for(place in list) {
   val dx=(longitude-place.longitude)*cos
   val dy=latitude-place.latitude
   val distance=dx*dx+dy*dy
   if(distance<bestDistance) {bestDistance=distance;best=place}
  }
  return if(bestDistance<=MAX_DEGREES*MAX_DEGREES) best else null
 }

 /** 解析包 `mm2.F` 的取值口径：标签长度超过 6 个字时用短名（区县名），否则用完整标签（地市+区县）。 */
 fun display(place: Place): String=if(place.label.length>6) place.short else place.label

 private fun load(context: Context): List<Place> {
  cached?.let {return it}
  synchronized(this) {
   cached?.let {return it}
   val parsed=runCatching {
    context.assets.open("china_districts.csv").bufferedReader(Charsets.UTF_8).useLines {lines->
     lines.mapNotNull {line->
      val text=line.trim()
      if(text.isEmpty() || text.startsWith("#")) return@mapNotNull null
      val parts=text.split(',')
      if(parts.size<4) return@mapNotNull null
      val longitude=parts[2].toDoubleOrNull() ?: return@mapNotNull null
      val latitude=parts[3].toDoubleOrNull() ?: return@mapNotNull null
      Place(parts[0],parts[1],latitude,longitude)
     }.toList()
    }
   }.getOrDefault(emptyList())
   cached=parsed
   return parsed
  }
 }
}

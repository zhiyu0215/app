package io.github.cherycontrol
object VehicleData {
 val paths=linkedMapOf("charge" to "/asd/v1/vehicle/charge","driveRecords" to "/asd/v1/vehicle/drive/record","driveDay" to "/asd/v1/vehicle/drive/record/day","driveLast" to "/asd/v1/vehicle/drive/record/last","driveDetail" to "/asd/v1/vehicle/drive/record/last/detail","driveState" to "/asd/v1/vehicle/drive/record/state","inspection" to "/asd/v1/vehicle/inspection","location" to "/asd/v1/vehicle/location","theft" to "/asd/v1/vehicle/theft","travel" to "/asd/v1/vehicle/travel")
 val dtspTrips=setOf("driveState","driveLast","driveDetail")
 fun keys(platform: String): List<String> = when(platform) {"0"->titles.keys.filterNot {it=="scenes"};"1"->listOf("state","permissions","driveState","driveLast","driveDetail","maintenance","messages");"2"->listOf("state","permissions","maintenance","messages");"qq"->listOf("state","charge","location");"zhiyun"->listOf("state","permissions");else->emptyList()}
 fun keys(car: org.json.JSONObject): List<String> {
  if(car.optString("_provider")!="jetour") return keys(car.optString("platform"))
  return if(VehiclePresentation.jetourNtsp(car)) listOf("state","location")
   else listOf("state","permissions","scenes","location")
 }
 val titles=linkedMapOf("scenes" to "车辆场景","state" to "完整车况","permissions" to "车辆权限","charge" to "充电信息","driveRecords" to "行程记录","driveDay" to "每日行程","driveLast" to "最近行程","driveDetail" to "最近行程详情","driveState" to "行程状态","inspection" to "车辆检测报告","location" to "最近车辆位置","theft" to "防盗信息","travel" to "出行信息","maintenance" to "保养履历","messages" to "消息与提醒")
}

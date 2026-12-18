package io.github.cherycontrol

import io.github.cheryvehiclesdk.VehicleCapabilities
import org.json.JSONArray
import org.json.JSONObject

/** Only Zhiyun requires an explicit grant. Other providers may omit the list. */
data class VehiclePermissionProfile(
    val trunkUnlock: Boolean = false,
    val tailgateOpen: Boolean = true,
    val tailgateClose: Boolean = true,
    val sunroof: Boolean = true,
    val stspFeatures: Boolean = false
) {
    val hasTailgate get() = trunkUnlock || tailgateOpen || tailgateClose
    val tailgateTitle get() = when {
        tailgateOpen || tailgateClose -> "尾门开关"
        trunkUnlock -> "后备箱解锁"
        else -> "尾门控制"
    }

    fun allows(action: String, parameters: JSONObject? = null): Boolean = when (action) {
        "zhiyun:trunkUnlock" -> trunkUnlock
        "basic:TAIL_OPEN", "zhiyun:electricTailgateOpen" -> tailgateOpen
        "basic:TAIL_CLOSE", "zhiyun:electricTailgateClose" -> tailgateClose
        "tailgate" -> when (parameters?.optString("controlType")) {
            "1" -> tailgateOpen
            "0" -> tailgateClose
            else -> tailgateOpen || tailgateClose
        }
        "sunroof", "zhiyun:sunroofOpen", "zhiyun:sunroofVent", "zhiyun:sunroofClose" -> sunroof
        else -> stspFeatures || !action.startsWith(STSPFeatureOptions.PREFIX)
    }

    fun allows(control: ConfiguredControl) = allows(control.action, control.parameters)

    companion object {
        fun from(car: JSONObject, response: Any? = null): VehiclePermissionProfile {
            val body = (response as? JSONObject)?.takeIf {
                !it.has("vin") || it.isNull("vin") || it.optString("vin") == car.optString("vin")
            }
            return when (car.optString("platform")) {
                "zhiyun" -> {
                    fun granted(vararg ids: String) =
                        VehicleCapabilities.zhiyunPermission(body, listOf("2", *ids)) == true
                    VehiclePermissionProfile(
                        trunkUnlock = granted("205", "20502"),
                        tailgateOpen = granted("207", "20701"),
                        tailgateClose = granted("207", "20702"),
                        sunroof = granted("209") && car.optString("sunroofType") in setOf("0", "1")
                    )
                }
                "2" -> {
                    if (VehiclePresentation.jetourNtsp(car)) return VehiclePermissionProfile()
                    val functions = body?.optJSONArray("funs") ?: return VehiclePermissionProfile(stspFeatures = true)
                    val codes = (0 until functions.length()).mapNotNull {
                        (functions.optJSONObject(it)?.opt("cmdCode") as? String)?.trim()?.ifEmpty { null }
                    }.toSet()
                    if (codes.isEmpty()) return VehiclePermissionProfile(stspFeatures = true)
                    val tailgate = "00717" in codes
                    VehiclePermissionProfile(tailgateOpen = tailgate, tailgateClose = tailgate, sunroof = "00714" in codes, stspFeatures = true)
                }
                "0", "1" -> {
                    fun listed(id: String) = VehicleCapabilities.cheryPermissionListed(response as? JSONArray, id) != false
                    fun anyListed(vararg ids: String) = ids.any { VehicleCapabilities.cheryPermissionListed(response as? JSONArray, it) == true }
                    // 解析包 af2：天窗能力码为 20901(开) / 20902(翘起) / 20903(关)，任一存在即视为支持；
                    // 旧通道偶尔只下发 3 位分组码 209，一并兼容（原实现只查 209，导致有窗车被判成「本车未开通」）
                    VehiclePermissionProfile(tailgateOpen = listed("20701"), tailgateClose = listed("20702"),
                        sunroof = car.optString("platform") in setOf("0", "1") && (anyListed("20901", "20902", "20903") || listed("209")))
                }
                else -> VehiclePermissionProfile(tailgateOpen = false, tailgateClose = false, sunroof = false)
            }
        }
    }
}

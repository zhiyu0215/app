package io.github.cherycontrol

import android.content.Context
import org.json.JSONObject

/**
 * 车型识别。
 *
 * 车型名一律取自官方接口下发的车系 / 车型字段，让每位车主登录后看到自己真实的车型
 * （艾瑞泽8 显示艾瑞泽8，风云T9 显示风云T9，瑞虎8 显示瑞虎8），不做任何写死。
 * 用户在本机设置的车辆别名优先级最高，其次才是官方车型名。
 */
object VehicleModel {
    /** 未识别到车型时的兜底名称。 */
    const val FALLBACK = "我的爱车"

    /**
     * 官方车型字段优先级：车系 → 车型 → 通用车型名 → 描述性字段。
     * 不同服务端（奇瑞 / 捷途 / 智云 / QQ）下发的字段名不一致，这里按序取第一个有效值。
     */
    private val FIELDS = listOf(
        "seriesName", "series", "seriesTitle",
        "modelName", "model", "modelTitle", "modelsName",
        "vehicleName", "carName", "vehicleModel", "typeDesc"
    )

    private val VIN_PATTERN = Regex("^[A-HJ-NPR-Z0-9]{11,17}$")

    /** 清洗单个字段值：去掉空白、占位符与明显不是车型名的内容。 */
    private fun clean(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return null
        if (value.equals("null", true) || value == "-" || value == "—" || value == "未上报") return null
        if (value.all { it.isDigit() }) return null
        if (value.none { it.isLetter() }) return null
        if (VIN_PATTERN.matches(value.uppercase(java.util.Locale.US))) return null
        return value.take(40)
    }

    /** 从单条字符串解析车型名，供只缓存了名称的场景使用。 */
    fun resolveName(raw: String?): String? = clean(raw)

    /** 从车辆对象解析官方车型名，识别不到返回 null。 */
    fun resolve(car: JSONObject?): String? {
        if (car == null) return null
        for (field in FIELDS) clean(car.optString(field))?.let { return it }
        return null
    }

    /** 界面显示名称：用户别名 > 官方车型名 > 兜底文案。 */
    fun displayName(c: Context, provider: String, vin: String, car: JSONObject?): String =
        VehicleAliases.name(c, provider, vin, resolve(car) ?: FALLBACK)

    /** 已知车型名（字符串形式）的显示名称。 */
    fun displayName(c: Context, provider: String, vin: String, model: String?): String =
        VehicleAliases.name(c, provider, vin, clean(model) ?: FALLBACK)
}

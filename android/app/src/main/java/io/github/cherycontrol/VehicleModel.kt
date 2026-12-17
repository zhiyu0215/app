package io.github.cherycontrol

import android.content.Context
import org.json.JSONObject
import java.util.Locale

/**
 * 车型识别：与奇瑞官方字段语义保持一致。
 *
 * 官方（car-manage/list）与参考实现在取车名时使用的顺序是
 * `vehicleName → carName → modelName → typeDesc`，前一个为空才退到下一个；
 * 车系（seriesName / series / seriesTitle）在官方语义里是「车系」而不是完整车型，
 * 早期版本把它排在最前面，导致把「瑞虎8」当成车型名覆盖掉真实车型，看起来不准。
 *
 * 现在的策略：
 * 1. 先按官方顺序取完整车型名；
 * 2. 官方顺序都为空时，才用「车系 + 车型」拼装，再退到车系；
 * 3. 过滤技术代号（如 SQR6471T1E、T1E）、VIN、占位符与纯数字，避免把内部编号当车型显示；
 * 4. 用户在本机设置的车辆别名优先级最高。
 */
object VehicleModel {
    /** 未识别到车型时的兜底名称。 */
    const val FALLBACK = "我的爱车"

    /** 官方语义下的完整车型名，顺序不可调换。 */
    private val OFFICIAL = listOf("vehicleName", "carName", "modelName", "typeDesc")

    /** 车系字段：只在官方字段全空时参与，或用于拼装车型。 */
    private val SERIES = listOf("seriesName", "series", "seriesTitle", "carSeriesName")

    /** 其余可能的车型/描述字段，最后兜底。 */
    private val EXTRA = listOf("vehicleModel", "modelTitle", "modelsName", "model", "carTitle", "typeName")

    private val VIN_PATTERN = Regex("^[A-HJ-NPR-Z0-9]{11,17}$")

    /** 明显的内部技术代号：SQR6471T1E / T1E / M1E / 5X 之类。 */
    private val CODE_PATTERN = Regex("^(SQR[A-Z0-9]*|[A-Z]{1,3}\\d{1,2}[A-Z]?|[A-Z0-9]{4,})$")

    private val PLACEHOLDERS = setOf("null", "-", "—", "未上报", "未知", "未设置", "无", "unknown", "none")

    /** 清洗单个字段值：去掉空白、占位符、VIN、纯数字与明显不是车型名（技术代号）的内容。 */
    private fun clean(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return null
        if (value.lowercase(Locale.US) in PLACEHOLDERS) return null
        if (value.all { it.isDigit() }) return null
        if (value.none { it.isLetter() }) return null
        val upper = value.uppercase(Locale.US)
        if (VIN_PATTERN.matches(upper)) return null
        // 纯拉丁字母数字的组合才判定为代号；中文车型名不受影响
        if (value.none { it.code > 0x2E80 } && CODE_PATTERN.matches(upper)) return null
        return value.take(40)
    }

    private fun first(car: JSONObject, fields: List<String>): String? {
        for (field in fields) clean(if (car.has(field)) car.optString(field) else null)?.let { return it }
        return null
    }

    /** 从单条字符串解析车型名，供只缓存了名称的场景使用。 */
    fun resolveName(raw: String?): String? = clean(raw)

    /**
     * 从车辆对象解析官方车型名，识别不到返回 null。
     * 先走官方顺序；官方字段都没有时，才用「车系 车型」拼装，最后退到车系。
     */
    fun resolve(car: JSONObject?): String? {
        if (car == null) return null
        first(car, OFFICIAL)?.let { return it }
        val series = first(car, SERIES)
        val extra = first(car, EXTRA)
        if (series != null && extra != null) {
            if (series.contains(extra)) return series
            if (extra.contains(series)) return extra
            return "$series $extra".take(40)
        }
        return series ?: extra
    }

    /** 车系名（不含车型），供卡片第二行显示；识别不到返回 null。 */
    fun series(car: JSONObject?): String? {
        if (car == null) return null
        val name = first(car, SERIES) ?: return null
        val model = first(car, OFFICIAL) ?: return name
        if (model == name) return null
        if (model.startsWith(name)) return name
        return name
    }

    /** 界面显示名称：用户别名 > 官方车型名 > 兜底文案。 */
    fun displayName(c: Context, provider: String, vin: String, car: JSONObject?): String =
        VehicleAliases.name(c, provider, vin, resolve(car) ?: FALLBACK)

    /** 已知车型名（字符串形式）的显示名称。 */
    fun displayName(c: Context, provider: String, vin: String, model: String?): String =
        VehicleAliases.name(c, provider, vin, clean(model) ?: FALLBACK)
}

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
 * 1. 先按官方顺序取完整车型名（严格模式：过滤技术代号、VIN、占位符）；
 * 2. 严格模式全空时，才用「车系 + 车型」拼装，再退到车系；
 * 3. 仍然没有就放宽一次（保留 eQ1、T1E 这类短型号，宁可真名也不要兜底）；
 * 4. 用户在本机设置的车辆别名优先级最高。
 */
object VehicleModel {
    /** 未识别到车型时的兜底名称。 */
    const val FALLBACK = "我的爱车"

    /**
     * 官方语义下的完整车型名，顺序不可调换。
     * `standardName` 是奇瑞车列表（car-manage/list）下发的官方车型名——解析包 App
     * 就是只用它来显示车名（其 DTO 里根本没有 vehicleName/carName/modelName），
     * 缺少它会出现「M1E SQRF4J16C 730DHB 豪华型2」这类内部代号串被当成车名。
     */
    private val OFFICIAL = listOf("standardName", "vehicleName", "carName", "modelName", "typeDesc")

    /** 车系字段：只在官方字段全空时参与，或用于拼装车型。 */
    private val SERIES = listOf("seriesName", "series", "seriesTitle", "carSeriesName")

    /** 其余可能的车型/描述字段，最后兜底。 */
    private val EXTRA = listOf("vehicleModel", "modelTitle", "modelsName", "model", "carTitle", "typeName")

    private val VIN_PATTERN = Regex("^[A-HJ-NPR-Z0-9]{11,17}$")

    /** 明显的内部技术代号：SQR6471T1E 这类长编号。 */
    private val LONG_CODE = Regex("^SQR[A-Z0-9]{3,}$")

    private val PLACEHOLDERS = setOf("null", "-", "—", "未上报", "未知", "未设置", "无", "unknown", "none")

    /** 兜底清洗：只排除明显无效值（空、占位符、VIN、纯数字）。 */
    private fun base(raw: String?): String? {
        val value = raw?.trim().orEmpty()
        if (value.isEmpty()) return null
        if (value.lowercase(Locale.US) in PLACEHOLDERS) return null
        if (value.none { it.isLetter() }) return null
        if (VIN_PATTERN.matches(value.uppercase(Locale.US))) return null
        return value.take(40)
    }

    /** 严格清洗：在兜底清洗之上，再排除内部技术代号与纯拉丁编号。 */
    private fun strict(raw: String?): String? {
        val value = base(raw) ?: return null
        val hasCjk = value.any { it.code > 0x2E80 }
        if (hasCjk) return value                     // 中文车型名一律可信
        val upper = value.uppercase(Locale.US)
        if (LONG_CODE.matches(upper)) return null     // SQR6471T1E
        if (value.length >= 6 && value.none { it == ' ' }) return null  // 长串编号
        return value
    }

    private fun first(car: JSONObject, fields: List<String>, pick: (String?) -> String?): String? {
        for (field in fields) {
            if (!car.has(field)) continue
            pick(car.optString(field))?.let { return it }
        }
        return null
    }

    /** 从单条字符串解析车型名，供只缓存了名称的场景使用。 */
    fun resolveName(raw: String?): String? = strict(raw) ?: base(raw)

    /**
     * 从车辆对象解析官方车型名，识别不到返回 null。
     */
    fun resolve(car: JSONObject?): String? {
        if (car == null) return null
        // ① 官方顺序，严格模式
        first(car, OFFICIAL, ::strict)?.let { return it }
        // ② 车系 + 车型拼装（两者都可信时才拼）
        val series = first(car, SERIES, ::strict)
        val extra = first(car, EXTRA, ::strict)
        if (series != null && extra != null) {
            if (series.contains(extra)) return series
            if (extra.contains(series)) return extra
            return "$series $extra".take(40)
        }
        series?.let { return it }
        extra?.let { return it }
        // ③ 放宽一次：宁可显示真实短型号（eQ1 / T1E），也不要兜底成「我的爱车」
        first(car, OFFICIAL + SERIES + EXTRA, ::base)?.let { return it }
        return null
    }

    /** 车系名（不含车型），供卡片第二行显示；识别不到返回 null。 */
    fun series(car: JSONObject?): String? {
        if (car == null) return null
        val name = first(car, SERIES, ::strict) ?: return null
        val model = first(car, OFFICIAL, ::strict) ?: return name
        if (model == name) return null
        return name
    }

    /** 界面上「车型」一栏的细分级描述：与显示名相同或缺失时返回空串，避免同一行重复。 */
    fun variant(car: JSONObject?): String {
        if (car == null) return ""
        val name = resolve(car) ?: return ""
        // 官方 standardName 已经给出车名时，把 vehicleName 里的「配置」当作车型副标题；
        // 注意 detail 与车名相同/被车名包含时返回空串，避免两行显示同一个值。
        val detail = listOf("modelName", "typeDesc", "vehicleName", "carName")
            .firstNotNullOfOrNull { key -> strict(car.optString(key).takeIf { it.isNotBlank() }) }
        return when {
            detail == null -> ""
            detail == name -> ""
            name.contains(detail) -> ""
            else -> detail
        }
    }

    /** 界面显示名称：用户别名 > 官方车型名 > 兜底文案。 */
    fun displayName(c: Context, provider: String, vin: String, car: JSONObject?): String =
        VehicleAliases.name(c, provider, vin, resolve(car) ?: FALLBACK)

    /** 已知车型名（字符串形式）的显示名称。 */
    fun displayName(c: Context, provider: String, vin: String, model: String?): String =
        VehicleAliases.name(c, provider, vin, resolveName(model) ?: FALLBACK)
}

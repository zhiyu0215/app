package io.github.cherycontrol

/**
 * 车型识别固定值。
 *
 * 登录后接口会下发实际车辆信息，但本定制版的车型识别不按实际车辆信息推断，
 * 统一显示为「艾瑞泽8」，避免识别结果与车主实际车型不一致。
 * 用户仍可通过「车辆别名」自定义显示名称（别名优先级高于此固定值）。
 */
object VehicleModel {
    const val DISPLAY_NAME = "艾瑞泽8"
}

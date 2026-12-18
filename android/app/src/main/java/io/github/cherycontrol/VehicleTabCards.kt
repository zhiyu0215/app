package io.github.cherycontrol

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 「车辆」页的三块核心卡片，按参考 App 的版式还原：
 *  1. 车辆照片卡：112×76 照片 + 更换车辆照片 + 车名 + 车型 + 能源类型 + 在线状态
 *  2. 续航卡：纯电车型显示 续航 + 电量环；燃油 / 插混显示多能源数值
 *  3. 四宫格快捷入口：2×2 独立小卡（图标色块 + 标题 + 副标题）
 */
object VehicleTabCards {
    data class QuickEntry(
        val title: String,
        val subtitle: String,
        val icon: Int,
        val tint: Int,
        val soft: Int,
        val enabled: Boolean=true,
        val onClick: ()->Unit
    )

    private fun dot(ui: UiKit,color: Int)=View(ui.context).apply {
        background=ui.shape(color,99)
        layoutParams=LinearLayout.LayoutParams(ui.dp(6),ui.dp(6))
    }

    /**
     * 车况新鲜度小胶囊。
     * 文案由调用方给出（如「3 分钟前更新」），只有旧到 24 小时以上才传「离线」，
     * 避免把数据旧误报成车辆断网。
     */
    fun statusPill(ui: UiKit,ok: Boolean,label: String): TextView {
        val tint=if(ok) VStyle.green(ui) else VStyle.faint(ui)
        val bg=if(ok) VStyle.greenSoft(ui) else VStyle.sunken(ui)
        return ui.text("● $label",11f,tint,true).apply {
            background=ui.shape(bg,99)
            setPadding(ui.dp(9),ui.dp(4),ui.dp(9),ui.dp(4))
        }
    }

    /**
     * 车辆照片卡。
     * @param photo 用户自定义车辆照片，为空时用内置车辆侧视图
     */
    fun hero(
        ui: UiKit,
        name: String,
        model: String,
        plate: String,
        energyLabel: String,
        energyColor: Int,
        statusOk: Boolean,
        statusLabel: String,
        photo: Bitmap?,
        onPhoto: ()->Unit,
        onSwitch: ()->Unit
    ): LinearLayout {
        val card=ui.column().apply {
            background=ui.shape(VStyle.card(ui),20,ui.border)
            setPadding(ui.dp(16),ui.dp(14),ui.dp(16),ui.dp(16))
            if(ui.light) elevation=ui.dp(1).toFloat()
        }
        val top=ui.row().apply {gravity=Gravity.TOP}
        // ── 车辆照片 112×76，圆角 16，底部压一条「更换车辆照片」
        val frame=FrameLayout(ui.context).apply {
            background=ui.shape(VStyle.sunken(ui),16)
            clipToOutline=true
            contentDescription="更换车辆照片"
        }
        val picture=ImageView(ui.context).apply {
            if(photo!=null) {scaleType=ImageView.ScaleType.CENTER_CROP;setImageBitmap(photo)}
            else {scaleType=ImageView.ScaleType.FIT_CENTER;setImageResource(R.drawable.car_side);imageTintList=null}
            importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        frame.addView(picture,FrameLayout.LayoutParams(-1,-1))
        val barBg=GradientDrawable().apply {setColor(0x99000000.toInt());cornerRadius=0f}
        val bar=TextView(ui.context).apply {
            text="更换车辆照片";textSize=10f;setTextColor(Color.WHITE);gravity=Gravity.CENTER
            includeFontPadding=false;background=barBg
        }
        frame.addView(bar,FrameLayout.LayoutParams(-1,ui.dp(20),Gravity.BOTTOM))
        ui.interactive(frame) {onPhoto()}
        top.addView(frame,LinearLayout.LayoutParams(ui.dp(112),ui.dp(76)))
        ui.gap(top,14)

        val info=ui.column()
        ui.label(info,name,18f,VStyle.text(ui),true)
        val modelLine=listOfNotNull(model.takeIf {it.isNotBlank()},plate.takeIf {it.isNotBlank()}).joinToString(" · ")
        if(modelLine.isNotBlank()) {ui.space(info,6);ui.label(info,modelLine,13f,VStyle.sub(ui))}
        ui.space(info,10)
        val tags=ui.row()
        tags.addView(dot(ui,energyColor));ui.gap(tags,6)
        ui.label(tags,energyLabel.ifBlank {"车型未上报"},12f,VStyle.sub(ui));ui.gap(tags,10)
        tags.addView(statusPill(ui,statusOk,statusLabel))
        info.addView(tags)
        ui.weighted(top,info)
        card.addView(top)
        ui.space(card,12)
        // 切换车辆：整张卡下半部分留一条可点的浅色行，避免照片区与切换区域互相抢点击
        val switchRow=ui.row().apply {
            background=ui.shape(VStyle.sunken(ui),12)
            setPadding(ui.dp(12),ui.dp(9),ui.dp(12),ui.dp(9))
            contentDescription="切换车辆"
        }
        switchRow.addView(ui.icon(R.drawable.ic_car,15,VStyle.blue(ui)));ui.gap(switchRow,8)
        ui.label(switchRow,"切换车辆",12f,VStyle.text(ui),true)
        ui.weighted(switchRow,View(ui.context),weight=1f)
        switchRow.addView(ui.icon(R.drawable.ic_chevron,15,VStyle.faint(ui)))
        ui.interactive(switchRow) {onSwitch()}
        card.addView(switchRow)
        return card
    }

    /**
     * 续航 / 能源卡。
     * @param battery 动力电池百分比，-1 表示未上报
     */
    fun energy(ui: UiKit,electric: Boolean,rangeLabel: String,rangeValue: String,battery: Int,stats: List<Pair<String,String>>): LinearLayout {
        val card=ui.column().apply {
            background=ui.shape(VStyle.card(ui),20,ui.border)
            setPadding(ui.dp(16),ui.dp(16),ui.dp(16),ui.dp(16))
            if(ui.light) elevation=ui.dp(1).toFloat()
        }
        if(electric) {
            val row=ui.row()
            val left=ui.column()
            ui.label(left,rangeLabel,12f,VStyle.sub(ui))
            ui.space(left,6)
            val valueRow=ui.row()
            ui.label(valueRow,rangeValue,26f,VStyle.text(ui),true);ui.gap(valueRow,5)
            ui.label(valueRow,"km",12f,VStyle.sub(ui))
            left.addView(valueRow)
            ui.space(left,8)
            ui.label(left,"电池 "+if(battery<0) "未上报" else "$battery%",11f,VStyle.faint(ui))
            ui.weighted(row,left)
            val ring=VehicleBatteryRing(ui.context).apply {
                percent=battery
                tint=when {
                    battery<0 -> VStyle.faint(ui)
                    battery<=20 -> VStyle.red(ui)
                    else -> VStyle.green(ui)
                }
                track=VStyle.line(ui)
                caption="电量"
                captionColor=VStyle.faint(ui)
                valueColor=VStyle.text(ui)
            }
            row.addView(ring,LinearLayout.LayoutParams(ui.dp(62),ui.dp(62)))
            card.addView(row)
        } else {
            val row=ui.row()
            stats.take(4).forEachIndexed {index,item->
                if(index>0) {
                    ui.gap(row,10)
                    row.addView(View(ui.context).apply {setBackgroundColor(VStyle.line(ui))},LinearLayout.LayoutParams(ui.dp(1),ui.dp(34)))
                    ui.gap(row,10)
                }
                val col=ui.column()
                ui.label(col,item.first,11f,VStyle.sub(ui));ui.space(col,5)
                ui.label(col,item.second,17f,VStyle.text(ui),true)
                ui.weighted(row,col)
            }
            card.addView(row)
        }
        return card
    }

    /** 2×2 快捷入口，每格一张独立小卡。 */
    fun quickGrid(ui: UiKit,entries: List<QuickEntry>): LinearLayout {
        val wrap=ui.column()
        entries.chunked(2).forEachIndexed {rowIndex,chunk->
            if(rowIndex>0) ui.space(wrap,10)
            val line=ui.row()
            chunk.forEachIndexed {index,entry->
                if(index>0) ui.gap(line,10)
                ui.weighted(line,tile(ui,entry))
            }
            // 最后一行只有一格时补一个等宽占位，避免卡片被拉伸成整行
            if(chunk.size==1) {ui.gap(line,10);ui.weighted(line,View(ui.context))}
            wrap.addView(line)
        }
        return wrap
    }

    private fun tile(ui: UiKit,entry: QuickEntry): LinearLayout {
        val card=ui.column().apply {
            background=ui.shape(VStyle.card(ui),18,ui.border)
            setPadding(ui.dp(14),ui.dp(14),ui.dp(14),ui.dp(14))
            minimumHeight=ui.dp(104)
            if(ui.light) elevation=ui.dp(1).toFloat()
        }
        val iconBox=FrameLayout(ui.context).apply {background=ui.shape(entry.soft,11)}
        iconBox.addView(ui.icon(entry.icon,18,entry.tint),FrameLayout.LayoutParams(ui.dp(18),ui.dp(18),Gravity.CENTER))
        card.addView(iconBox,LinearLayout.LayoutParams(ui.dp(34),ui.dp(34)))
        ui.space(card,12)
        ui.label(card,entry.title,14f,VStyle.text(ui),true)
        if(entry.subtitle.isNotBlank()) {ui.space(card,4);ui.label(card,entry.subtitle,11f,VStyle.sub(ui))}
        ui.interactive(card,entry.enabled,entry.onClick)
        card.contentDescription="${entry.title}，${entry.subtitle}"
        return card
    }

    /** 保养卡：副标题文案与判定来自 VehicleMaintenance（移植自参考 App 的算法）。 */
    fun maintenance(ui: UiKit,status: MaintenanceStatus?,onOpen: ()->Unit): LinearLayout {
        val card=ui.column().apply {
            background=ui.shape(VStyle.card(ui),18,ui.border)
            setPadding(ui.dp(16),ui.dp(14),ui.dp(16),ui.dp(14))
            if(ui.light) elevation=ui.dp(1).toFloat()
        }
        val head=ui.row().apply {gravity=Gravity.CENTER_VERTICAL}
        val due=status?.due==true
        val tint=if(due) VStyle.orange(ui) else VStyle.blue(ui)
        val soft=if(due) VStyle.orangeSoft(ui) else VStyle.blueSoft(ui)
        val box=FrameLayout(ui.context).apply {background=ui.shape(soft,11)}
        box.addView(ui.icon(R.drawable.ic_info,18,tint),FrameLayout.LayoutParams(ui.dp(18),ui.dp(18),Gravity.CENTER))
        head.addView(box,LinearLayout.LayoutParams(ui.dp(34),ui.dp(34)))
        ui.gap(head,12)
        val texts=ui.column()
        ui.label(texts,status?.title ?: "保养计划",14f,VStyle.text(ui),true)
        ui.space(texts,4)
        ui.label(texts,status?.detail ?: "尚未设置本车保养里程与日期",11f,if(due) VStyle.orange(ui) else VStyle.sub(ui))
        ui.weighted(head,texts)
        val action=ui.text(if(status==null) "设置" else "提醒设置",12f,tint,true)
        head.addView(action)
        card.addView(head)
        ui.interactive(card,true,onOpen)
        card.contentDescription="保养，${status?.detail ?: "未设置"}"
        return card
    }

    /** 车况提醒列表：规则来自 VehicleAlerts（移植自参考 App 的车况判定）。 */
    fun alerts(ui: UiKit,alerts: List<VehicleAlert>,onOpen: ()->Unit): LinearLayout {
        val card=ui.column().apply {
            background=ui.shape(VStyle.card(ui),18,ui.border)
            setPadding(ui.dp(16),ui.dp(14),ui.dp(16),ui.dp(14))
            if(ui.light) elevation=ui.dp(1).toFloat()
        }
        val head=ui.row().apply {gravity=Gravity.CENTER_VERTICAL}
        ui.label(head,"车况提醒",14f,VStyle.text(ui),true)
        ui.weighted(head,View(ui.context))
        ui.label(head,if(alerts.isEmpty()) "一切正常" else "${alerts.size} 项",11f,if(alerts.isEmpty()) VStyle.green(ui) else VStyle.orange(ui),true)
        card.addView(head)

        if(alerts.isEmpty()) {
            ui.space(card,10)
            val row=ui.row().apply {gravity=Gravity.CENTER_VERTICAL}
            val dot=View(ui.context).apply {background=ui.shape(VStyle.green(ui),99)}
            row.addView(dot,LinearLayout.LayoutParams(ui.dp(6),ui.dp(6)))
            ui.gap(row,8)
            ui.label(row,"门窗已关 · 胎压正常 · 车已上锁",11f,VStyle.sub(ui))
            card.addView(row)
        } else {
            alerts.take(6).forEach {alert->
                ui.space(card,12)
                val row=ui.row().apply {gravity=Gravity.TOP}
                val tint=if(alert.level==VehicleAlert.Level.WARN) VStyle.orange(ui) else VStyle.sub(ui)
                val box=FrameLayout(ui.context).apply {background=ui.shape(if(alert.level==VehicleAlert.Level.WARN) VStyle.orangeSoft(ui) else VStyle.sunken(ui),9)}
                box.addView(ui.icon(alert.icon,14,tint),FrameLayout.LayoutParams(ui.dp(14),ui.dp(14),Gravity.CENTER))
                row.addView(box,LinearLayout.LayoutParams(ui.dp(26),ui.dp(26)))
                ui.gap(row,10)
                val texts=ui.column()
                ui.label(texts,alert.title,13f,VStyle.text(ui),true)
                ui.space(texts,3)
                ui.label(texts,alert.detail,11f,VStyle.sub(ui))
                ui.weighted(row,texts)
                card.addView(row)
            }
        }
        ui.interactive(card,true,onOpen)
        card.contentDescription="车况提醒，"+(if(alerts.isEmpty()) "一切正常" else alerts.joinToString("，") {it.title})
        return card
    }
}

package io.github.cherycontrol

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView

/** Isolated practice UI: no gateway, VIN, command queue or vehicle control callbacks. */
class ControlGuideActivity: Activity() {
 private val ui by lazy {UiKit(this)}
 private var step=0
 private var locked=true
 private var known=false
 private var air=false
 private var armed=false
 override fun onCreate(state: Bundle?) {
  super.onCreate(state)
  step=state?.getInt("step",0)?.coerceIn(0,3) ?: 0
  locked=state?.getBoolean("locked",true) ?: true;known=state?.getBoolean("known",false) ?: false
  air=state?.getBoolean("air",false) ?: false;armed=state?.getBoolean("armed",false) ?: false
  getSharedPreferences("control_guide",MODE_PRIVATE).edit().putBoolean("seen.v1",true).apply()
  ui.edgeToEdge(window)
  render()
 }
 override fun onSaveInstanceState(out: Bundle) {
  out.putInt("step",step);out.putBoolean("locked",locked);out.putBoolean("known",known);out.putBoolean("air",air);out.putBoolean("armed",armed);super.onSaveInstanceState(out)
 }
 private fun render() {
  val shell=ui.column().apply {setBackgroundColor(ui.bg)}
  val content=ui.column().apply {setPadding(ui.dp(24),ui.dp(20),ui.dp(24),ui.dp(24))}
  val header=ui.row();ui.weighted(header,ui.text("操作引导",23f,ui.white,true));header.addView(ui.iconButton(R.drawable.ic_close,"跳过引导") {finish()});content.addView(header)
  ui.space(content,18);content.addView(ui.pill("练习模式 · 不会控制真实车辆"));ui.space(content,24)
  ui.label(content,"${step+1} / 4",13f,ui.mint,true);ui.space(content,10)
  val title=listOf("一个按钮，自动切换开关","状态未知时，先刷新","调空调，先选温度和时长","小组件：看反馈，再确认")[step]
  ui.label(content,title,27f,ui.white,true);ui.space(content,14)
  val description=listOf(
   "按钮大字显示当前车况，下面的小字告诉你：点下去会做什么。试着点一下下面的车锁。",
   "智能开关没有可靠车况时，点按钮只刷新，不会猜测开关方向。刷新后看清新状态，再点才会操作。",
   "进入首页「空调控制」可调整温度和运行时长，再按提示开启或关闭。参数调整不等于已经发送。",
   "开启确认时，第一次点击显示确认提示，20 秒内再点同一操作才发送；不是快速双击。看见正在处理，请等待结果。"
  )[step]
  ui.label(content,description,16f,ui.secondary);ui.space(content,24)
  val demo=ui.panel(20)
  ui.label(demo,"试一试 · 仅本页演示",12f,ui.mint,true);ui.space(demo,16)
  when(step) {
   0->{ui.label(demo,if(locked) "当前：已锁车" else "当前：已解锁",22f,ui.white,true);ui.space(demo,14)
    demo.addView(ui.action(if(locked) "点按解锁（演示）" else "点按锁车（演示）",true) {locked=!locked;render()})
    ui.space(demo,12);ui.label(demo,"空调、发动机开关也是同样用法；车型不支持的能力不会提供。",13f,ui.secondary)}
   1->{ui.label(demo,if(!known) "空调状态未知" else if(air) "空调已开" else "空调已关",22f,ui.white,true);ui.space(demo,14)
    demo.addView(ui.action(if(!known) "点按刷新车况（演示）" else if(air) "点按关闭空调（演示）" else "点按开启空调（演示）",true) {if(!known) known=true else air=!air;render()})
    ui.space(demo,12);ui.label(demo,if(!known) "第一下只获取状态。" else "演示已取得状态。实际使用中，核对发现车况变化也会先更新按钮，请看清后再点。",13f,ui.secondary)}
   2->{val qq=VehicleProviders.active(this)=="qq";val stsp=intent.getBooleanExtra("stsp",false)
    ui.label(demo,if(qq) "QQ：25℃ · 5 分钟" else if(stsp) "STSP：明确选择开启或关闭" else "温度与时长 → 核对 → 发送",20f,ui.white,true);ui.space(demo,14)
    ui.label(demo,if(qq) "QQ 当前使用固定参数，暂不支持自由调温。" else if(stsp) "STSP空调状态待确认；请在面板中明确选择开启或关闭。可设置目标温度，不设置运行时长，不承诺自动关闭。" else "首页空调卡片也可长按、左右滑动调温；松手会发起开启空调操作。初次使用建议从「空调控制」面板操作。",15f,ui.secondary)
    ui.space(demo,14);ui.label(demo,"智云互联关闭空调可能同时熄火，操作时请阅读确认提示。",13f,ui.orange)}
   3->{ui.label(demo,if(armed) "等待你确认" else "空调已关闭",22f,ui.white,true);ui.space(demo,14)
    demo.addView(ui.action(if(armed) "再点确认开启（演示）" else "点按开启空调（演示）",true) {if(armed) {armed=false;android.widget.Toast.makeText(this,"演示完成，未发送真实控制",android.widget.Toast.LENGTH_SHORT).show()} else armed=true;render()})
    ui.space(demo,12);ui.label(demo,"这是确认流程练习。真实组件以底部文字和回执结果为准；有未确认指令时查询原回执，不要反复重发。",13f,ui.secondary)}
  }
  content.addView(demo);ui.space(content,24)
  ui.label(content,if(step==3) "自定义功能区点「编辑」添加操作；长按卡片编辑名称、大小和参数，可勾选或关闭车况联动。外观与排列中开启拖动编辑模式后，长按可拖动；自由位置保留留白，关闭则自动补位。开/关成对按钮可合并成智能开关。以后可在「设置与账号 → 操作引导」重看。" else "可随时跳过，以后在「设置与账号 → 操作引导」重新查看。",13f,ui.secondary)
  shell.addView(ScrollView(this).apply {addView(content)},LinearLayout.LayoutParams(-1,0,1f))
  val actions=ui.row().apply {setPadding(ui.dp(24),ui.dp(12),ui.dp(24),ui.dp(16));gravity=Gravity.CENTER}
  if(step>0) {ui.weighted(actions,ui.action("上一步") {step--;render()});ui.gap(actions,12)}
  ui.weighted(actions,ui.action(if(step==3) "完成，去使用" else "下一步",true) {if(step==3) finish() else {step++;render()}})
  shell.addView(actions);setContentView(shell);ui.fitSystemBars(this,shell)
 }
}

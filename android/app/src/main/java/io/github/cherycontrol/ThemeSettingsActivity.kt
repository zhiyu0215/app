package io.github.cherycontrol

import android.app.Activity
import android.os.Bundle
import android.content.res.ColorStateList
import android.widget.*

class ThemeSettingsActivity: Activity() {
 private val ui by lazy {UiKit(this)}
 private val prefs by lazy {getSharedPreferences("appearance",MODE_PRIVATE)}
 override fun onCreate(state: Bundle?) {super.onCreate(state);ui.edgeToEdge(window);render()}
 private fun render() {
  val body=ui.column().apply {setPadding(ui.dp(20),ui.dp(16),ui.dp(20),ui.dp(24))}
  val scroll=ScrollView(this).apply {setBackgroundColor(ui.bg);addView(body)};setContentView(scroll);ui.fitSystemBars(this,scroll)
  val header=ui.row();header.addView(ui.iconButton(R.drawable.ic_back,"返回设置") {finish()});ui.gap(header,12);header.addView(ui.text("主题与显示",23f,ui.white,true));body.addView(header);ui.space(body,24)
  ui.label(body,"主题色",18f,ui.white,true);ui.space(body,8)
  ui.label(body,"按钮、图标与选中态统一跟随主题色，保存在本机。浅色或深色可在“我的”中切换，橙色和红色告警保持原意。",14f,ui.secondary);ui.space(body,16)
  body.addView(ui.action("自定义调色板 · #"+AppTheme.hex(this),true) {
   WidgetColorPicker.show(this,ui.mint,{}, {AppTheme.save(this,it);render()}, {},title="主题调色板",sampleLabel="主题按钮预览",help="拖动色板调整颜色，也可填写 #RRGGBB。点击应用后保存。")
  });ui.space(body,12)
  val presets=listOf("薄荷" to "9EF0B5","海蓝" to "6DB8FF","紫罗兰" to "BD9BFF","樱粉" to "FF9CC5","琥珀" to "F4C267","青绿" to "4DDCC8")
  presets.chunked(3).forEach {items->val row=ui.row();items.forEach {(name,hex)->val c=android.graphics.Color.parseColor("#"+hex);ui.weighted(row,ui.action(name+(if(AppTheme.hex(this)==hex) " ✓" else "")) {AppTheme.save(this,hex);render()}.apply {setTextColor(c)});ui.gap(row,6)};body.addView(row);ui.space(body,8)}
  body.addView(ui.action("恢复默认薄荷色") {AppTheme.save(this,ThemeRGB.DEFAULT);render()});ui.space(body,24)
  val panel=ui.panel();ui.label(panel,"效果预览",16f,ui.white,true);ui.space(panel,12);panel.addView(ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply {max=100;progress=65;progressTintList=ColorStateList.valueOf(ui.mint)});ui.space(panel,16);panel.addView(ui.action("主题按钮预览",true) {});body.addView(panel);ui.space(body,24)
  ui.label(body,"胎压与胎温",18f,ui.white,true);ui.space(body,12)
  body.addView(Switch(this).apply {text="首页显示胎压";setTextColor(ui.white);isChecked=prefs.getBoolean("showTyres",true);thumbTintList=ColorStateList.valueOf(ui.mint);setOnCheckedChangeListener {_,v->prefs.edit().putBoolean("showTyres",v).apply()}})
  body.addView(Switch(this).apply {text="显示胎温";setTextColor(ui.white);isChecked=prefs.getBoolean("showTyreTemperature",true);setOnCheckedChangeListener {_,v->prefs.edit().putBoolean("showTyreTemperature",v).apply()}})
  ui.space(body,12);ui.label(body,"胎压单位",14f,ui.secondary)
  val group=RadioGroup(this).apply {orientation=RadioGroup.HORIZONTAL}
  listOf("kPa","bar").forEachIndexed {i,unit->group.addView(RadioButton(this).apply {id=100+i;text=unit;setTextColor(ui.white);buttonTintList=ColorStateList.valueOf(ui.mint);isChecked=prefs.getString("pressureUnit","bar")==unit})}
  group.setOnCheckedChangeListener {_,id->prefs.edit().putString("pressureUnit",if(id==101) "bar" else "kPa").apply()};body.addView(group)
  ui.space(body,12);ui.label(body,"仅在车辆上报有效胎压或胎温时显示。250 kPa = 2.5 bar，未上报值显示为 —。",13f,ui.secondary)
 }
}

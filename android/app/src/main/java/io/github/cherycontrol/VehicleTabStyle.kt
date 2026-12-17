package io.github.cherycontrol

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.net.Uri
import android.view.View
import java.io.File

/**
 * 车辆页配色：取自参考 App 的浅色方案（主色 #3E61E3 / 背景 #F3F4F7 / 文字 #101114），
 * 深色模式下换成同色系的暗部取值，保证本应用的深色外观仍然可用。
 */
object VStyle {
    fun card(ui: UiKit)=if(ui.light) 0xFFFFFFFF.toInt() else 0xFF181D26.toInt()
    fun sunken(ui: UiKit)=if(ui.light) 0xFFF3F4F7.toInt() else 0xFF11161E.toInt()
    fun line(ui: UiKit)=if(ui.light) 0xFFE4E4E8.toInt() else 0xFF2A3340.toInt()
    fun text(ui: UiKit)=if(ui.light) 0xFF101114.toInt() else 0xFFF5F7FA.toInt()
    fun sub(ui: UiKit)=if(ui.light) 0xFF6E7178.toInt() else 0xFF94A3B8.toInt()
    fun faint(ui: UiKit)=if(ui.light) 0xFF9A9DA4.toInt() else 0xFF6B7686.toInt()
    fun blue(ui: UiKit)=if(ui.light) 0xFF3E61E3.toInt() else 0xFF7C93FF.toInt()
    fun blueSoft(ui: UiKit)=if(ui.light) 0xFFE8EEFC.toInt() else 0xFF1B2540.toInt()
    fun green(ui: UiKit)=if(ui.light) 0xFF12B76A.toInt() else 0xFF34D399.toInt()
    fun greenSoft(ui: UiKit)=if(ui.light) 0xFFE7F8EF.toInt() else 0xFF14321F.toInt()
    fun orange(ui: UiKit)=if(ui.light) 0xFFD85A0F.toInt() else 0xFFFBBF24.toInt()
    fun orangeSoft(ui: UiKit)=if(ui.light) 0xFFFCEBDF.toInt() else 0xFF33260F.toInt()
    fun red(ui: UiKit)=if(ui.light) 0xFFD34848.toInt() else 0xFFF87171.toInt()
    fun redSoft(ui: UiKit)=if(ui.light) 0xFFFDECEC.toInt() else 0xFF3A1B1B.toInt()
}

/**
 * 圆形电量表：参考 App 车辆页右侧的电池环。
 * 未上报（percent < 0）时只画轨道与「—」。
 */
class VehicleBatteryRing(context: Context) : View(context) {
    var percent: Int=-1
        set(value) {field=value;invalidate()}
    var tint: Int=0xFF12B76A.toInt()
        set(value) {field=value;invalidate()}
    var track: Int=0xFFE9EBEF.toInt()
        set(value) {field=value;invalidate()}
    var caption: String="电量"
        set(value) {field=value;invalidate()}
    var captionColor: Int=0xFF6E7178.toInt()
        set(value) {field=value;invalidate()}
    var valueColor: Int=0xFF101114.toInt()
        set(value) {field=value;invalidate()}

    private val arc=Paint(Paint.ANTI_ALIAS_FLAG).apply {style=Paint.Style.STROKE;strokeCap=Paint.Cap.ROUND}
    private val valuePaint=Paint(Paint.ANTI_ALIAS_FLAG).apply {textAlign=Paint.Align.CENTER;typeface=android.graphics.Typeface.create("sans-serif-medium",android.graphics.Typeface.NORMAL)}
    private val captionPaint=Paint(Paint.ANTI_ALIAS_FLAG).apply {textAlign=Paint.Align.CENTER;typeface=android.graphics.Typeface.create("sans-serif",android.graphics.Typeface.NORMAL)}

    override fun onMeasure(widthMeasureSpec: Int,heightMeasureSpec: Int) {
        val size=resolveSize((56*density()).toInt(),widthMeasureSpec)
        setMeasuredDimension(size,size)
    }

    private fun density()=resources.displayMetrics.density

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val stroke=7f*density()
        val inset=stroke/2f+1f
        val box=RectF(inset,inset,width-inset,height-inset)
        arc.strokeWidth=stroke
        arc.color=track
        canvas.drawArc(box,0f,360f,false,arc)
        val pct=percent.coerceIn(0,100)
        if(percent>=0 && pct>0) {
            arc.color=tint
            canvas.drawArc(box,-90f,360f*(pct/100f),false,arc)
        }
        valuePaint.color=valueColor
        valuePaint.textSize=13f*density()
        val valueText=if(percent<0) "—" else "$pct%"
        captionPaint.color=captionColor
        captionPaint.textSize=9f*density()
        val cx=width/2f
        val valueY=height/2f+valuePaint.textSize*0.18f
        canvas.drawText(valueText,cx,valueY,valuePaint)
        canvas.drawText(caption,cx,height/2f+13f*density()+captionPaint.textSize*0.75f,captionPaint)
    }
}

/**
 * 车辆照片：用户从相册选一张图，按 VIN 存到应用私有目录，用于车辆页顶部的车辆照片卡。
 * 只保存一份压缩后的副本，避免原图体积过大拖慢列表滑动。
 */
object VehiclePhotoStore {
    private const val LIMIT=2*1024*1024
    private fun dir(context: Context)=File(context.filesDir,"vehicle-photos").apply {if(!exists()) mkdirs()}
    private fun key(vin: String)=vin.filter {it.isLetterOrDigit()}.takeLast(17).ifBlank {"default"}
    fun file(context: Context,vin: String)=File(dir(context),key(vin)+".jpg")
    fun has(context: Context,vin: String)=file(context,vin).let {it.exists() && it.length()>0}
    fun delete(context: Context,vin: String) {runCatching {file(context,vin).delete()}}
    fun load(context: Context,vin: String): Bitmap? {
        if(!has(context,vin)) return null
        return runCatching {
            val bounds=BitmapFactory.Options().apply {inJustDecodeBounds=true}
            BitmapFactory.decodeFile(file(context,vin).absolutePath,bounds)
            var sample=1
            while(bounds.outWidth/sample>720 || bounds.outHeight/sample>720) sample*=2
            BitmapFactory.decodeFile(file(context,vin).absolutePath,BitmapFactory.Options().apply {inSampleSize=sample})
        }.getOrNull()
    }
    /** 读取用户选择的图片并落盘；返回是否成功。调用方负责在后台线程执行。 */
    fun save(context: Context,vin: String,uri: Uri): Boolean {
        val bytes=context.contentResolver.openInputStream(uri)?.use {input->
            val out=java.io.ByteArrayOutputStream();val chunk=ByteArray(8192)
            while(true) {
                val n=input.read(chunk);if(n<0) break
                require(out.size()+n<=LIMIT) {"图片超过 2MB，请换一张"}
                out.write(chunk,0,n)
            };out.toByteArray()
        } ?: return false
        val decoded=BitmapFactory.decodeByteArray(bytes,0,bytes.size) ?: return false
        val longest=maxOf(decoded.width,decoded.height)
        val scaled=if(longest>1080) {
            val ratio=1080f/longest
            Bitmap.createScaledBitmap(decoded,(decoded.width*ratio).toInt().coerceAtLeast(1),(decoded.height*ratio).toInt().coerceAtLeast(1),true)
        } else decoded
        val target=file(context,vin)
        target.outputStream().use {scaled.compress(Bitmap.CompressFormat.JPEG,88,it)}
        if(scaled!==decoded) scaled.recycle()
        decoded.recycle()
        return target.exists() && target.length()>0
    }
    fun tintShape(ui: UiKit): android.graphics.drawable.GradientDrawable=ui.shape(VStyle.sunken(ui),16)

    /** 图片等比铺满圆角框，超出部分裁掉。 */
    fun cover(image: android.widget.ImageView,bitmap: Bitmap) {
        image.scaleType=android.widget.ImageView.ScaleType.CENTER_CROP
        image.setImageBitmap(bitmap)
    }

    fun placeholderColor(ui: UiKit)=VStyle.faint(ui) and 0x00FFFFFF or 0x33000000
    fun white(int: Int)=Color.argb(Color.alpha(int),Color.red(int),Color.green(int),Color.blue(int))
}

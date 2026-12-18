package io.github.cherycontrol

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.*

/** Shared native design tokens and accessible controls, matching the iOS garage. */
class UiKit(val context: Context) {
    val light get()=when(context.getSharedPreferences("appearance",Context.MODE_PRIVATE).getString("displayMode","system")) {"light"->true;"dark"->false;else->context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK != android.content.res.Configuration.UI_MODE_NIGHT_YES}
    val bg get()=if(light) 0xFFF4F6FA.toInt() else 0xFF0E1117.toInt()
    val card get()=if(light) Color.WHITE else 0xFF181D26.toInt()
    val tileSurface get()=if(light) 0xFFF3F5F9.toInt() else 0xFF212835.toInt()
    val border get()=if(light) 0x10000000 else 0x1EFFFFFF
    val ready get()=if(light) 0xFF17A866.toInt() else 0xFF34D399.toInt()
    val mint get()=if(context.getSharedPreferences("appearance",Context.MODE_PRIVATE).contains("accent")) AppTheme.color(context) else if(light) 0xFF2563EB.toInt() else 0xFF60A5FA.toInt()
    val accentSurface get()=Color.rgb((Color.red(card)*.84+Color.red(mint)*.16).toInt(),(Color.green(card)*.84+Color.green(mint)*.16).toInt(),(Color.blue(card)*.84+Color.blue(mint)*.16).toInt())
    val accentText get()=if(ThemeRGB.usesDarkText(String.format("%06X",mint and 0xFFFFFF))) Color.BLACK else Color.WHITE
    val secondary get()=if(light) 0xFF647082.toInt() else 0xFF94A3B8.toInt()
    val white get()=if(light) 0xFF111827.toInt() else Color.rgb(245,247,250)
    val orange get()=if(light) 0xFFD97706.toInt() else Color.rgb(251,191,36)
    val red get()=if(light) 0xFFDC2626.toInt() else Color.rgb(248,113,113)
    fun dp(n: Int)=(context.resources.displayMetrics.density*n).toInt()
    fun column()=LinearLayout(context).apply { orientation=LinearLayout.VERTICAL }
    fun row()=LinearLayout(context).apply { orientation=LinearLayout.HORIZONTAL;gravity=Gravity.CENTER_VERTICAL }
    fun text(value: String,size: Float=15f,color: Int=white,bold: Boolean=false)=TextView(context).apply {
        text=value;textSize=size;setTextColor(color);includeFontPadding=false
        typeface=Typeface.create(if(bold) "sans-serif-medium" else "sans-serif",Typeface.NORMAL)
        setLineSpacing(dp(3).toFloat(),1f)
    }
    fun icon(resource: Int,size: Int=24,color: Int=mint)=ImageView(context).apply {
        setImageResource(resource);imageTintList=ColorStateList.valueOf(color)
        layoutParams=LinearLayout.LayoutParams(dp(size),dp(size));importantForAccessibility=View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    fun spinnerAdapter(values: List<String>)=object:ArrayAdapter<String>(context,android.R.layout.simple_spinner_dropdown_item,values) {
        override fun getView(position:Int,recycled:View?,parent:ViewGroup):View=super.getView(position,recycled,parent).apply {(this as TextView).setTextColor(white);textSize=15f;setPadding(dp(14),dp(12),dp(14),dp(12));minimumHeight=dp(48);gravity=Gravity.CENTER_VERTICAL;val arrow=context.getDrawable(R.drawable.ic_down)?.mutate();arrow?.setTint(secondary);setCompoundDrawablesWithIntrinsicBounds(null,null,arrow,null);compoundDrawablePadding=dp(8)}
        override fun getDropDownView(position:Int,recycled:View?,parent:ViewGroup):View=super.getDropDownView(position,recycled,parent).apply {(this as TextView).setTextColor(white);textSize=15f;setBackgroundColor(card);setPadding(dp(16),dp(12),dp(16),dp(12));minimumHeight=dp(48);gravity=Gravity.CENTER_VERTICAL}
    }
    fun spinner(values: List<String> = emptyList())=Spinner(context).apply {
        background=shape(tileSurface,12,border)
        if(values.isNotEmpty()) adapter=spinnerAdapter(values)
    }
    fun shape(color: Int=card,radius: Int=16,border: Int=Color.TRANSPARENT)=GradientDrawable().apply {
        setColor(color);cornerRadius=dp(radius).toFloat()
        if(border!=Color.TRANSPARENT) setStroke(dp(1),border)
    }
    fun topShape(color: Int=card,radius: Int=26,border: Int=Color.TRANSPARENT)=GradientDrawable().apply {
        setColor(color)
        val r=dp(radius).toFloat()
        cornerRadii=floatArrayOf(r,r,r,r,0f,0f,0f,0f)
        if(border!=Color.TRANSPARENT) setStroke(dp(1),border)
    }
    fun skyBackdrop(): GradientDrawable = GradientDrawable(
        GradientDrawable.Orientation.TOP_BOTTOM,
        if(light) intArrayOf(0xFFCCE2FA.toInt(), 0xFFE3EFFC.toInt(), bg)
        else intArrayOf(0xFF12233E.toInt(), 0xFF10192A.toInt(), bg)
    )
    fun plateBadge(plate: String, electric: Boolean): TextView {
        val clean = plate.replace("·", "").replace(" ", "")
        val isGreen = electric || clean.length >= 8
        val display = if(clean.length >= 3) clean.substring(0, 2) + "·" + clean.substring(2) else clean
        val bgGrad = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            if(isGreen) intArrayOf(0xFFDCFCE7.toInt(), 0xFF34D399.toInt())
            else intArrayOf(0xFF2563EB.toInt(), 0xFF1D4ED8.toInt())
        ).apply {
            cornerRadius = dp(5).toFloat()
            setStroke(dp(1), if(isGreen) 0x55166534 else 0x99FFFFFF.toInt())
        }
        return text(display, 10.5f, if(isGreen) 0xFF064E3B.toInt() else Color.WHITE, true).apply {
            background = bgGrad
            setPadding(dp(7), dp(2), dp(7), dp(2))
            maxLines = 1
        }
    }
    fun panel(padding: Int=16,color: Int=card,radius: Int=20)=column().apply {
        background=shape(color,radius,border);setPadding(dp(padding),dp(padding),dp(padding),dp(padding))
        // 不启用 clipToOutline：卡片内容本来就在圆角内，裁剪会为每张卡片创建离屏图层，是滑动掉帧的主因。
        if(light) elevation=dp(2).toFloat()
    }
    fun space(parent: LinearLayout,height: Int) {parent.addView(View(context),LinearLayout.LayoutParams(1,dp(height)))}
    fun gap(parent: LinearLayout,width: Int) {parent.addView(View(context),LinearLayout.LayoutParams(dp(width),1))}
    fun line(parent: LinearLayout,start: Int=0) {parent.addView(View(context).apply {setBackgroundColor(if(light)0x18000000 else 0x18FFFFFF)},LinearLayout.LayoutParams(-1,dp(1)).apply {setMargins(dp(start),0,0,0)})}
    fun weighted(parent: LinearLayout,child: View,height: Int=-2,weight: Float=1f) { parent.addView(child,LinearLayout.LayoutParams(0,if(height<0) height else dp(height),weight)) }
    fun label(parent: LinearLayout,value: String,size: Float=15f,color: Int=white,bold: Boolean=false)=text(value,size,color,bold).also {parent.addView(it)}
    fun interactive(view: View,enabled: Boolean=true,click: ()->Unit) {
        val background=view.background ?: shape(Color.TRANSPARENT)
        view.background=RippleDrawable(ColorStateList.valueOf(Color.argb(34,Color.red(mint),Color.green(mint),Color.blue(mint))),background,null)
        view.accessibilityDelegate=object: View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View,info: android.view.accessibility.AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host,info)
                info.className=Button::class.java.name
            }
        }
        view.isEnabled=enabled;view.alpha=if(enabled) 1f else .42f;view.isFocusable=true;view.isClickable=true
        view.setOnTouchListener { v,event ->
            when(event.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(.975f).scaleY(.975f).setDuration(90).start()
                MotionEvent.ACTION_UP,MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).setDuration(130).start()
            };false
        }
        view.setOnClickListener {view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);click()}
    }
    fun action(title: String,primary: Boolean=false,enabled: Boolean=true,click: ()->Unit)=text(title,16f,if(primary) accentText else mint,true).apply {
        gravity=Gravity.CENTER;minHeight=dp(52);setPadding(dp(16),dp(12),dp(16),dp(12));background=shape(if(primary) mint else card,14,if(primary) Color.TRANSPARENT else border)
        interactive(this,enabled,click)
        layoutParams=LinearLayout.LayoutParams(-1,-2)
    }
    fun iconButton(resource: Int,label: String,enabled: Boolean=true,click: ()->Unit)=FrameLayout(context).apply {
        background=shape(card,14);contentDescription=label
        addView(icon(resource),FrameLayout.LayoutParams(dp(24),dp(24),Gravity.CENTER))
        layoutParams=LinearLayout.LayoutParams(dp(48),dp(48));interactive(this,enabled,click)
    }
    fun pill(title: String,color: Int=mint)=text(title,11f,color,true).apply {
        background=shape(Color.argb(28,Color.red(color),Color.green(color),Color.blue(color)),20)
        setPadding(dp(10),dp(5),dp(10),dp(5))
    }
    fun listRow(title: String,subtitle: String,resource: Int,enabled: Boolean=true,click: ()->Unit): LinearLayout = row().apply {
        setPadding(dp(16),dp(14),dp(14),dp(14));minimumHeight=dp(64)
        addView(icon(resource,23));gap(this,14)
        val labels=column();label(labels,title,15f,white,true)
        if(subtitle.isNotBlank()) {space(labels,4);label(labels,subtitle,12f,secondary)}
        weighted(this,labels);gap(this,10);addView(icon(R.drawable.ic_chevron,19,secondary))
        interactive(this,enabled,click)
        contentDescription="$title，$subtitle"
    }
    /**
     * 边到边，照解析包 `Theme.Hajirui` 的三条设置：状态栏和导航栏颜色都是透明、图标明暗跟随背景。
     * 另外补齐解析包靠 androidx 做掉的两件事：
     *  1. 关掉系统对比蒙层（`isNavigationBarContrastEnforced`），targetSdk 35 在 Android 15 上
     *     默认会给导航条压一层灰黑蒙层，看起来就是底部一条不沉浸的色带；
     *  2. `setDecorFitsSystemWindows(false)` 让内容一直画到屏幕边缘，再由 [padBarInsets] 给内容留白。
     */
    fun edgeToEdge(window: Window) {
        // 这里任何一句都不能让启动挂掉：系统栏 API 随版本差异很大，失败就保持默认外观。
        runCatching {
            window.statusBarColor=Color.TRANSPARENT
            window.navigationBarColor=Color.TRANSPARENT
            if(android.os.Build.VERSION.SDK_INT>=29) {
                window.isStatusBarContrastEnforced=false
                window.isNavigationBarContrastEnforced=false
            }
            if(android.os.Build.VERSION.SDK_INT>=30) {
                window.setDecorFitsSystemWindows(false)
                val paint= {window.insetsController?.setSystemBarsAppearance(iconsAppearance(),ICON_APPEARANCE_MASK)}
                paint()
                if(window.insetsController==null) window.decorView.post {runCatching {paint()}}
            } else window.decorView.systemUiVisibility=View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or legacyIconsFlags()
        }
    }
    /** 首页背景可能是深色车图也可能是浅色画布，图标明暗要跟着背景走。 */
    fun setBarIcons(lightBackground: Boolean) {
        barLightBackground=lightBackground
        val activity=context as? Activity ?: return
        if(android.os.Build.VERSION.SDK_INT>=30) activity.window.insetsController?.setSystemBarsAppearance(iconsAppearance(),ICON_APPEARANCE_MASK)
        else activity.window.decorView.systemUiVisibility=(activity.window.decorView.systemUiVisibility and LEGACY_ICONS_MASK.inv()) or legacyIconsFlags()
    }
    private var barLightBackground: Boolean?=null
    private fun iconsAppearance()=if(barLightBackground ?: light) ICON_APPEARANCE_MASK else 0
    private fun legacyIconsFlags()=if(barLightBackground ?: light) LEGACY_ICONS_MASK else 0
    /**
     * 把系统栏尺寸变成内边距：背景照样铺到屏幕边缘（这才是「沉浸」），内容挪进安全区。
     * top/bottom/horizontal 用来指明哪几边要留白——例如首页底部导航条自己留白，
     * 就让外层布局铺满、只给导航条容器加底部内边距，导航条底色才会一直延伸到最后一行像素。
     */
    fun padBarInsets(view: View,padTop: Boolean=true,padBottom: Boolean=true,padHorizontal: Boolean=true,padIme: Boolean=false,extraBottom: Int=0) {
        view.setOnApplyWindowInsetsListener {v,insets ->
            var start=0;var topInset=0;var end=0;var bottomInset=0
            if(android.os.Build.VERSION.SDK_INT>=30) {
                val bars=insets.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
                val navigation=insets.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom
                val keyboard=if(padIme) insets.getInsets(android.view.WindowInsets.Type.ime()).bottom else 0
                if(padHorizontal) {start=bars.left;end=bars.right}
                if(padTop) topInset=bars.top
                if(padBottom) bottomInset=maxOf(navigation,keyboard)+extraBottom
            } else {
                if(padHorizontal) {start=insets.systemWindowInsetLeft;end=insets.systemWindowInsetRight}
                if(padTop) topInset=insets.systemWindowInsetTop
                if(padBottom) bottomInset=insets.systemWindowInsetBottom+extraBottom
            }
            val base=insetBases.getOrPut(v) {intArrayOf(v.paddingLeft,v.paddingTop,v.paddingRight,v.paddingBottom)}
            val l=base[0]+start;val t=base[1]+topInset;val r=base[2]+end;val b=base[3]+bottomInset
            if(v.paddingLeft!=l || v.paddingTop!=t || v.paddingRight!=r || v.paddingBottom!=b) v.setPadding(l,t,r,b)
            insets
        }
        view.requestApplyInsets()
    }
    /** 整块内容都要留白时的快捷方式（历史调用点用这个）。 */
    fun fitSystemBars(activity: Activity,view: View,transparentTop: Boolean=false) {
        edgeToEdge(activity.window)
        padBarInsets(view)
    }
    fun sheet(activity: Activity,title: String,dismissible: Boolean=true,onDismiss: ()->Unit={},body: (LinearLayout,Dialog)->Unit): Dialog {
        val dialog=Dialog(activity)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val shell=column().apply {
            background=topShape(card,26,border)
            setPadding(dp(20),dp(16),dp(20),dp(28))
            clipToOutline=true
            if(light) elevation=dp(4).toFloat()
        }
        shell.addView(View(context).apply {background=shape(if(light) 0xFFCBD2DC.toInt() else 0xFF62696B.toInt(),3)},LinearLayout.LayoutParams(dp(36),dp(4)).apply {gravity=Gravity.CENTER_HORIZONTAL;bottomMargin=dp(16)})
        val header=row();weighted(header,text(title,20f,white,true));if(dismissible) header.addView(iconButton(R.drawable.ic_close,"关闭") {dialog.dismiss()});shell.addView(header);space(shell,16)
        val content=column().apply {setPadding(0,0,0,dp(12))};body(content,dialog)
        val scroll=ScrollView(context).apply {addView(content);isFillViewport=false;isVerticalScrollBarEnabled=false;overScrollMode=View.OVER_SCROLL_NEVER}
        shell.addView(scroll,LinearLayout.LayoutParams(-1,-2))
        var dragStart=0f
        val drag=View.OnTouchListener { view,event ->
            when(event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {dragStart=event.rawY;true}
                MotionEvent.ACTION_MOVE -> {shell.translationY=(event.rawY-dragStart).coerceAtLeast(0f);true}
                MotionEvent.ACTION_UP -> {if(shell.translationY>dp(95)) dialog.dismiss() else shell.animate().translationY(0f).setDuration(180).start();true}
                MotionEvent.ACTION_CANCEL -> {shell.animate().translationY(0f).setDuration(180).start();true}
                else -> false
            }
        }
        if(dismissible) {header.setOnTouchListener(drag);shell.getChildAt(0).setOnTouchListener(drag)}
        dialog.setCancelable(dismissible);dialog.setCanceledOnTouchOutside(dismissible)
        dialog.setOnDismissListener {onDismiss()}
        dialog.setContentView(shell)
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent);setGravity(Gravity.BOTTOM)
            setLayout(-1,-2);addFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND);attributes=attributes.apply {dimAmount=.6f}
            setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
        dialog.show()
        dialog.window?.let {window->
            // 弹层也走边到边：导航条透明后底部圆角卡片直接压在系统栏上，只有内容内缩
            edgeToEdge(window)
            window.setLayout(-1,-2)
            padBarInsets(shell,padBottom=true,padHorizontal=false)
        }
        shell.post {
            val cap=(activity.resources.displayMetrics.heightPixels*.87).toInt()
            if(shell.height>cap) scroll.layoutParams=scroll.layoutParams.apply {height=cap-header.height-dp(82)}
        }
        return dialog
    }
    private companion object {
        /** 每个 View 首次收到的内边距，insets 只做增量，避免重复叠加。 */
        val insetBases=java.util.WeakHashMap<View,IntArray>()
        /**
         * 字面量常量，别换回 `WindowInsetsController.APPEARANCE_LIGHT_*`：
         * 那个类 API 30 才存在，写在伴生对象初始化里会让 Android 11 以下加载 UiKit 时
         * 直接抛 NoClassDefFoundError —— 表现就是「点图标立刻退出」。
         * 0x08 = APPEARANCE_LIGHT_STATUS_BARS，0x10 = APPEARANCE_LIGHT_NAVIGATION_BARS，
         * 0x2000 = SYSTEM_UI_FLAG_LIGHT_STATUS_BAR，0x10 = SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR。
         */
        const val ICON_APPEARANCE_MASK=0x18
        const val LEGACY_ICONS_MASK=0x2010
    }
}

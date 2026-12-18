package io.github.cherycontrol

import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.*
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.*
import cn.wfsever.chery.blekey.*
import cn.wfsever.chery.blekey.protocol.*
import cn.wfsever.chery.blekey.provisioning.*
import cn.wfsever.chery.blekey.storage.*
import org.json.JSONObject
import java.util.concurrent.Executors

class BluetoothKeyActivity: Activity(), BleKeyForegroundService.StateObserver {
    private val ui by lazy { UiKit(this) }
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var busy = false
    @Volatile private var active = false
    private val events = java.util.ArrayDeque<String>()
    private var previousReport = ""
    private var exportReport = ""
    private var logText: TextView? = null
    private var logDialog: Dialog? = null
    private val logHandler = Handler(Looper.getMainLooper())
    private val connectionHandler = Handler(Looper.getMainLooper())
    private var provisioning: ProvisioningClient? = null
    private var identity: AndroidTargetIdentity? = null
    private var blobs: AndroidEncryptedBlobStore? = null
    private var materials: AuthorizedMaterialStore? = null
    private var bluetooth: CheryBleKeyClient? = null
    private var connectionGeneration = 0L
    private var car: JSONObject? = null
    private var phone = ""
    private var user = ""
    private var namespace = ""
    private var vin = ""
    private var carTitle = "当前车辆"

    // Live UI status state (read-only presentation)
    private var statusTitle = "未连接"
    private var statusDetail = "请先读取当前账号及车辆资料"
    private var pairingCode: String? = null
    private var stepLinked = false
    private var stepSession = false
    private var stepVerified = false
    private var isConnecting = false
    private var hasLocalKeyMaterial = false
    private var autoLoadedOnce = false
    private var resumed = false
    private var restoreTicket = 0L

    // Dynamic views updated on state change
    private var pairingBannerView: LinearLayout? = null
    private var pairingCodeText: TextView? = null
    private var heroIcon: ImageView? = null
    private var heroTitleView: TextView? = null
    private var heroDetailView: TextView? = null
    private var heroProgress: ProgressBar? = null
    private var primaryActionBtn: TextView? = null
    private var bleControlButtons = mutableListOf<TextView>()
    private var bleControlHint: TextView? = null
    private var keyStatusTitleView: TextView? = null
    private var keyStatusSubView: TextView? = null
    private var keyStatusDotView: View? = null
    private var autoReconnectBadge: TextView? = null
    private var batteryOptSubView: TextView? = null
    private var batteryOptBadge: TextView? = null
    private var notifPermSubView: TextView? = null
    private var notifPermBadge: TextView? = null
    private var proximityToggleBadge: TextView? = null
    private var proximityRssiText: TextView? = null
    private var proximityUnlockValue: TextView? = null
    private var proximityUnlockSeek: android.widget.SeekBar? = null
    private var proximityLockValue: TextView? = null
    private var proximityLockSeek: android.widget.SeekBar? = null
    private var proximityCalUnlockBtn: TextView? = null
    private var proximityCalLockBtn: TextView? = null
    private var proximityStatusView: TextView? = null
    private var updatingProximitySeek = false
    private var stepViews = mutableListOf<Triple<FrameLayout, TextView, TextView>>()
    private var stepLines = mutableListOf<View>()

    private val gate = AuthorizationGate { _, v ->
        check((active && !isFinishing) || BleKeyForegroundService.isRunning) { "请保持钥匙页面在前台或后台保活服务运行中" }
        check(getSharedPreferences("preferences", 0).getString("vehicleProvider", "chery") == "chery") { "当前账号非奇瑞通道" }
        val s = io.github.cheryvehiclesdk.Session.fromJson(CheryChannelStore(SecureStore(this), false).read("session") ?: error("请重新登录"))
        check(s.phone == phone && s.sdk.optString("dtspUserId") == user && (v == null || v == vin) && car?.optString("vin") == vin) { "账号或车辆已变化" }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        vin = intent.getStringExtra("vin").orEmpty()
        carTitle = intent.getStringExtra("name")?.takeIf { it.isNotBlank() } ?: "当前车辆"
        buildUi()
        restoreLiveForegroundSessionIfMatching()
    }

    override fun onBleSessionChanged() {
        if (isDestroyed) return
        refreshKeepAliveCard()
        refreshProximityCard()
        if (BleKeyForegroundService.liveVin == vin && vin.isNotBlank()) {
            bluetooth = BleKeyForegroundService.liveClient
            stepLinked = BleKeyForegroundService.liveStepLinked
            stepSession = BleKeyForegroundService.liveStepSession
            stepVerified = BleKeyForegroundService.liveStepVerified
            isConnecting = BleKeyForegroundService.liveConnecting
            pairingCode = BleKeyForegroundService.livePairingCode
            statusTitle = BleKeyForegroundService.liveTitle
            statusDetail = BleKeyForegroundService.liveDetail
            refreshHeroVisuals()
            BleKeyForegroundService.liveLastControlMsg?.let { msg ->
                bleControlHint?.text = msg
            }
        } else if (!BleKeyForegroundService.isRunning && (stepLinked || stepSession || stepVerified || isConnecting || bluetooth != null || autoPaused())) {
            bluetooth = null
            stepLinked = false
            stepSession = false
            stepVerified = false
            isConnecting = false
            pairingCode = null
            statusTitle = "已断开"
            statusDetail = if (autoPaused()) "已暂停无感连接，点击连接车辆可恢复" else "蓝牙钥匙后台保活已停止"
            refreshHeroVisuals()
        }
    }

    private fun restoreLiveForegroundSessionIfMatching() {
        if (BleKeyForegroundService.isRunning && BleKeyForegroundService.liveVin == vin && vin.isNotBlank()) {
            bluetooth = BleKeyForegroundService.liveClient
            stepLinked = BleKeyForegroundService.liveStepLinked
            stepSession = BleKeyForegroundService.liveStepSession
            stepVerified = BleKeyForegroundService.liveStepVerified
            isConnecting = BleKeyForegroundService.liveConnecting
            pairingCode = BleKeyForegroundService.livePairingCode
            statusTitle = BleKeyForegroundService.liveTitle
            statusDetail = BleKeyForegroundService.liveDetail
            refreshHeroVisuals()
        }
    }

    private fun buildUi() {
        val body = ui.column().apply { setPadding(ui.dp(14), ui.dp(8), ui.dp(14), ui.dp(24)) }
        val scroll = ScrollView(this).apply {
            setBackgroundColor(ui.bg)
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(body)
        }
        setContentView(scroll)
        ui.fitSystemBars(this, scroll)

        // Header bar
        val head = ui.row()
        head.addView(ui.iconButton(R.drawable.ic_back, "返回") { finish() })
        ui.gap(head, 9)
        val titleCol = ui.column()
        ui.label(titleCol, "数字钥匙", 19f, ui.white, true)
        ui.space(titleCol, 2)
        ui.label(titleCol, "实验功能 · 不提供适配", 10.5f, ui.secondary)
        ui.weighted(head, titleCol)
        body.addView(head)

        // Live Pairing Code Banner (visible when pairingCode != null)
        val pBanner = ui.row().apply {
            background = ui.shape(Color.argb(38, Color.red(ui.orange), Color.green(ui.orange), Color.blue(ui.orange)), 16, ui.orange)
            setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12))
            visibility = View.GONE
        }
        val pCol = ui.column()
        ui.label(pCol, "蓝牙系统配对码", 11f, ui.orange, true)
        ui.space(pCol, 2)
        val pText = ui.text("", 22f, ui.white, true)
        pCol.addView(pText)
        ui.weighted(pBanner, pCol)
        ui.label(pBanner, "请在弹窗输入", 11f, ui.secondary)
        pairingBannerView = pBanner
        pairingCodeText = pText
        body.addView(pBanner, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(12) })
        ui.space(body, 10)

        val hero = ui.panel(14, ui.card, 20)
        val vRow = ui.row()
        vRow.addView(ui.icon(R.drawable.ic_car, 15, ui.mint))
        ui.gap(vRow, 6)
        ui.weighted(vRow, ui.text(carTitle, 13f, ui.white, true).apply { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END })
        if (vin.isNotEmpty()) {
            val vinPill = ui.text("VIN ···· ${vin.takeLast(4)}", 11f, ui.secondary).apply {
                background = ui.shape(ui.tileSurface, 999)
                setPadding(ui.dp(9), ui.dp(3), ui.dp(9), ui.dp(3))
            }
            vRow.addView(vinPill)
        }
        hero.addView(vRow)
        ui.space(hero, 12)
        val statusRow = ui.row()
        heroIcon = ui.icon(R.drawable.ic_key_nearby, 42).apply {
            setPadding(ui.dp(9), ui.dp(9), ui.dp(9), ui.dp(9))
            statusRow.addView(this)
        }
        ui.gap(statusRow, 11)
        val status = ui.column()
        val titleRow = ui.row()
        heroTitleView = ui.text(statusTitle, 17f, ui.white, true).also { ui.weighted(titleRow, it) }
        heroProgress = ProgressBar(this).apply {
            visibility = View.GONE
            titleRow.addView(this, LinearLayout.LayoutParams(ui.dp(16), ui.dp(16)))
        }
        status.addView(titleRow)
        ui.space(status, 3)
        heroDetailView = ui.label(status, statusDetail, 12f, ui.secondary)
        ui.weighted(statusRow, status)
        hero.addView(statusRow)
        ui.space(hero, 14)

        val stepper = ui.row()
        stepViews.clear()
        stepLines.clear()
        val compact = resources.configuration.run { screenWidthDp / fontScale < 365 }
        val steps = if (compact) listOf("蓝牙", "会话", "校验") else listOf("蓝牙链路", "钥匙会话", "车辆校验")
        steps.forEachIndexed { idx, label ->
            if (idx > 0) {
                ui.gap(stepper, 6)
                val line = View(this).apply { setBackgroundColor(ui.border) }
                ui.weighted(stepper, line, height = 1)
                stepLines.add(line)
                ui.gap(stepper, 6)
            }
            val dotBg = FrameLayout(this)
            val dotMark = ui.text("${idx + 1}", 10f, ui.secondary, true).apply { gravity = Gravity.CENTER }
            dotBg.addView(dotMark, FrameLayout.LayoutParams(-1, -1))
            stepper.addView(dotBg, LinearLayout.LayoutParams(ui.dp(19), ui.dp(19)))
            ui.gap(stepper, 4)
            val txt = ui.label(stepper, label, 11f, ui.secondary)
            stepViews.add(Triple(dotBg, dotMark, txt))
        }
        hero.addView(stepper)
        ui.space(hero, 14)

        val connectBtn = ui.text("连接车辆", 16f, ui.accentText, true).apply {
            gravity = Gravity.CENTER
            minHeight = ui.dp(48)
            ui.interactive(this) {
                val keepAliveWaiting = BleKeyForegroundService.isRunning && BleKeyForegroundService.liveVin == vin && BleKeyForegroundService.liveReconnectWaiting
                if (isConnecting || stepLinked || stepSession || stepVerified || keepAliveWaiting) {
                    stopConnectionManually()
                } else if (!busy) {
                    restoreTicket++
                    if (!BleKeyForegroundService.hasPermissions(this@BluetoothKeyActivity)) {
                        requestPermissions(if (Build.VERSION.SDK_INT >= 31)
                            arrayOf(android.Manifest.permission.BLUETOOTH_SCAN, android.Manifest.permission.BLUETOOTH_CONNECT)
                            else arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION), 3)
                        return@interactive
                    }
                    ensureNotificationPermissionIfNeeded()
                    runWork("连接当前车辆") {
                        if (car == null) readAccountAndVehicle()
                        connectVehicle()
                    }
                }
            }
        }
        primaryActionBtn = connectBtn
        hero.addView(connectBtn, LinearLayout.LayoutParams(-1, -2))
        body.addView(hero)
        ui.space(body, 16)

        // Offline BLE Car Control Card
        ui.label(body, "离线蓝牙控车", 12f, ui.secondary, true)
        ui.space(body, 8)
        val bleCtrlCard = ui.panel(10, ui.card, 18)
        bleControlButtons.clear()
        val cmdRows = listOf(
            listOf(
                CheryBleKeyClient.ControlCommand.UNLOCK,
                CheryBleKeyClient.ControlCommand.LOCK,
                CheryBleKeyClient.ControlCommand.TRUNK_OPEN,
                CheryBleKeyClient.ControlCommand.FIND_CAR
            ),
            listOf(
                CheryBleKeyClient.ControlCommand.ENGINE_START,
                CheryBleKeyClient.ControlCommand.ENGINE_STOP,
                CheryBleKeyClient.ControlCommand.WINDOW_VENT,
                CheryBleKeyClient.ControlCommand.WINDOW_CLOSE
            )
        )
        cmdRows.forEachIndexed { rIdx, rowCmds ->
            val row = ui.row().apply { isBaselineAligned = false }
            if (rIdx > 0) ui.space(bleCtrlCard, 6)
            rowCmds.forEachIndexed { cIdx, cmd ->
                val btn = ui.text(cmd.title, 12f, ui.white, true).apply {
                    gravity = Gravity.CENTER
                    minHeight = ui.dp(48)
                    setPadding(ui.dp(2), ui.dp(5), ui.dp(2), ui.dp(5))
                    // Keep words and the run duration together when four columns get tight.
                    val wrapped = when (cmd) {
                        CheryBleKeyClient.ControlCommand.ENGINE_START -> cmd.title.replace(" ", "\n")
                        CheryBleKeyClient.ControlCommand.WINDOW_VENT -> "车窗\n通风"
                        else -> null
                    }
                    if (wrapped != null) {
                        contentDescription = cmd.title
                        addOnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
                            val available = right - left - paddingLeft - paddingRight
                            val label = if (paint.measureText(cmd.title) > available) wrapped else cmd.title
                            if (text != label) text = label
                        }
                    }
                    background = ui.shape(ui.tileSurface, 12, ui.border)
                    ui.interactive(this) { triggerBleControl(cmd) }
                }
                bleControlButtons.add(btn)
                val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f).apply {
                    if (cIdx > 0) leftMargin = ui.dp(6)
                }
                row.addView(btn, lp)
            }
            bleCtrlCard.addView(row)
        }
        ui.space(bleCtrlCard, 8)
        bleControlHint = ui.text("", 11f, ui.secondary).apply { gravity = Gravity.CENTER }
        bleCtrlCard.addView(bleControlHint)
        body.addView(bleCtrlCard)
        ui.space(body, 16)

        // Proximity RSSI Auto Unlock / Lock Card
        ui.label(body, "靠近解锁 / 远离上锁", 12f, ui.secondary, true)
        ui.space(body, 8)
        val proxCard = ui.panel(16, ui.card, 20)
        val proxHeader = ui.row()
        val proxTitleCol = ui.column()
        proxTitleCol.addView(ui.text("按蓝牙信号强度自动开关锁", 14.5f, ui.white, true))
        ui.space(proxTitleCol, 2)
        val proxRssi = ui.text("实时蓝牙信号：连接车辆后显示", 11.5f, ui.secondary)
        proximityRssiText = proxRssi
        proxTitleCol.addView(proxRssi)
        ui.weighted(proxHeader, proxTitleCol)
        ui.gap(proxHeader, 10)
        val proxBadge = ui.text("已关闭", 12f, ui.secondary, true).apply {
            setPadding(ui.dp(10), ui.dp(5), ui.dp(10), ui.dp(5))
            background = ui.shape(ui.tileSurface, 999)
        }
        proximityToggleBadge = proxBadge
        proxHeader.addView(proxBadge)
        ui.interactive(proxHeader) {
            val next = !BleKeyForegroundService.isProximityEnabled(this)
            BleKeyForegroundService.setProximityEnabled(this, next)
            refreshProximityCard()
            Toast.makeText(this, if (next) "已开启靠近解锁/远离上锁" else "已关闭靠近解锁/远离上锁", Toast.LENGTH_SHORT).show()
        }
        proxCard.addView(proxHeader)
        ui.space(proxCard, 12)

        // Unlock threshold slider (-78 .. -45 => progress 0 .. 33)
        val unlockHead = ui.row()
        unlockHead.addView(ui.text("靠近解锁阈值", 12.5f, ui.white, true))
        ui.gap(unlockHead, 8)
        val unlockVal = ui.text("≥ -62 dBm", 12.5f, ui.mint, true)
        proximityUnlockValue = unlockVal
        ui.weighted(unlockHead, unlockVal)
        val calUnlockBtn = ui.text("设为当前", 11.5f, ui.mint, true).apply {
            setPadding(ui.dp(10), ui.dp(4), ui.dp(10), ui.dp(4))
            background = ui.shape(Color.argb(28, Color.red(ui.mint), Color.green(ui.mint), Color.blue(ui.mint)), 999)
            ui.interactive(this) {
                val applied = BleKeyForegroundService.calibrateProximityUnlock(this@BluetoothKeyActivity)
                if (applied != null) {
                    refreshProximityCard()
                    Toast.makeText(this@BluetoothKeyActivity, "已将 $applied dBm 设为解锁阈值", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this@BluetoothKeyActivity, "请先连接车辆获取实时信号", Toast.LENGTH_SHORT).show()
                }
            }
        }
        proximityCalUnlockBtn = calUnlockBtn
        unlockHead.addView(calUnlockBtn)
        proxCard.addView(unlockHead)
        val unlockSeek = android.widget.SeekBar(this).apply {
            max = 33 // -78 + progress => [-78, -45]
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                    if (updatingProximitySeek || !fromUser) return
                    val rssi = -78 + progress
                    BleKeyForegroundService.setProximityUnlockRssi(this@BluetoothKeyActivity, rssi)
                    refreshProximityCard()
                }
                override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) {}
            })
        }
        proximityUnlockSeek = unlockSeek
        proxCard.addView(unlockSeek, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        ui.space(proxCard, 10)

        // Lock threshold slider (-95 .. -68 => progress 0 .. 27)
        val lockHead = ui.row()
        lockHead.addView(ui.text("远离上锁阈值", 12.5f, ui.white, true))
        ui.gap(lockHead, 8)
        val lockVal = ui.text("≤ -80 dBm", 12.5f, ui.orange, true)
        proximityLockValue = lockVal
        ui.weighted(lockHead, lockVal)
        val calLockBtn = ui.text("设为当前", 11.5f, ui.orange, true).apply {
            setPadding(ui.dp(10), ui.dp(4), ui.dp(10), ui.dp(4))
            background = ui.shape(Color.argb(28, Color.red(ui.orange), Color.green(ui.orange), Color.blue(ui.orange)), 999)
            ui.interactive(this) {
                val applied = BleKeyForegroundService.calibrateProximityLock(this@BluetoothKeyActivity)
                if (applied != null) {
                    refreshProximityCard()
                    Toast.makeText(this@BluetoothKeyActivity, "已将 $applied dBm 设为上锁阈值", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this@BluetoothKeyActivity, "请先连接车辆获取实时信号", Toast.LENGTH_SHORT).show()
                }
            }
        }
        proximityCalLockBtn = calLockBtn
        lockHead.addView(calLockBtn)
        proxCard.addView(lockHead)
        val lockSeek = android.widget.SeekBar(this).apply {
            max = 27 // -95 + progress => [-95, -68]
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: android.widget.SeekBar?, progress: Int, fromUser: Boolean) {
                    if (updatingProximitySeek || !fromUser) return
                    val rssi = -95 + progress
                    BleKeyForegroundService.setProximityLockRssi(this@BluetoothKeyActivity, rssi)
                    refreshProximityCard()
                }
                override fun onStartTrackingTouch(seekBar: android.widget.SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: android.widget.SeekBar?) {}
            })
        }
        proximityLockSeek = lockSeek
        proxCard.addView(lockSeek, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        ui.space(proxCard, 6)
        val proxStatus = ui.text("", 11f, ui.mint).apply { visibility = View.GONE }
        proximityStatusView = proxStatus
        proxCard.addView(proxStatus)
        proxCard.addView(ui.text("数值越大越近（如 -55 dBm 比 -80 dBm 更近），自动保持 ≥ 8 dBm 缓冲防抖，连续命中 2~3 秒触发，15 秒冷却且启动中不自动上锁。", 11f, ui.secondary))
        body.addView(proxCard)
        ui.space(body, 16)

        // Local Key Status & One-Tap Claim Card (mirrors iOS DigitalKeyView)
        ui.label(body, "本机钥匙", 12f, ui.secondary, true)
        ui.space(body, 8)
        val keyCard = ui.panel(16, ui.card, 20)
        val keyStatusRow = ui.row()
        val keyDot = View(this).apply { background = ui.shape(ui.secondary, 999) }
        keyStatusRow.addView(keyDot, LinearLayout.LayoutParams(ui.dp(8), ui.dp(8)).apply { rightMargin = ui.dp(8) })
        val keyCol = ui.column()
        val keyTitle = ui.text("正在检查本机钥匙…", 14f, ui.white, true)
        val keySub = ui.text("首次使用点下方一键准备并领取本机钥匙", 11.5f, ui.secondary)
        keyCol.addView(keyTitle)
        ui.space(keyCol, 2)
        keyCol.addView(keySub)
        ui.weighted(keyStatusRow, keyCol)
        keyStatusDotView = keyDot
        keyStatusTitleView = keyTitle
        keyStatusSubView = keySub
        keyCard.addView(keyStatusRow)
        ui.space(keyCard, 12)

        val keyBtnRow = ui.row()
        val oneTapClaimBtn = ui.text("一键领取本机钥匙", 13.5f, ui.mint, true).apply {
            gravity = Gravity.CENTER
            minHeight = ui.dp(42)
            background = ui.shape(Color.argb(28, Color.red(ui.mint), Color.green(ui.mint), Color.blue(ui.mint)), 13)
            ui.interactive(this) {
                if (!busy) runWork("一键领取本机钥匙") { oneTapPrepareAndClaim() }
            }
        }
        val refreshCarBtn = ui.text("更新车辆资料", 13.5f, ui.white, true).apply {
            gravity = Gravity.CENTER
            minHeight = ui.dp(42)
            background = ui.shape(ui.tileSurface, 13)
            ui.interactive(this) {
                if (!busy) runWork("更新车辆资料", autoConnectAfter = true) { readAccountAndVehicle() }
            }
        }
        ui.weighted(keyBtnRow, oneTapClaimBtn)
        ui.gap(keyBtnRow, 10)
        ui.weighted(keyBtnRow, refreshCarBtn)
        keyCard.addView(keyBtnRow)
        body.addView(keyCard)
        ui.space(body, 16)

        // Background Keep-Alive & Auto-Reconnect Card
        ui.label(body, "后台保活与自动重连", 12f, ui.secondary, true)
        ui.space(body, 8)
        val keepAliveCard = ui.panel(0, ui.card, 20)

        // Row 1: Auto-Reconnect Toggle
        val autoRow = ui.row().apply {
            setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(14))
        }
        val autoCol = ui.column()
        autoCol.addView(ui.text("无感连接", 14.5f, ui.white, true))
        ui.space(autoCol, 2)
        autoCol.addView(ui.text("打开 App 自动连接本机已有钥匙，近车时重连。手动断开后暂停。", 11.5f, ui.secondary))
        ui.weighted(autoRow, autoCol)
        ui.gap(autoRow, 10)
        val autoBadge = ui.text("已开启", 12f, ui.ready, true).apply {
            setPadding(ui.dp(10), ui.dp(5), ui.dp(10), ui.dp(5))
            background = ui.shape(Color.argb(32, Color.red(ui.ready), Color.green(ui.ready), Color.blue(ui.ready)), 999)
        }
        autoReconnectBadge = autoBadge
        autoRow.addView(autoBadge)
        ui.interactive(autoRow) {
            val next = !BleKeyForegroundService.isAutoReconnectEnabled(this) || autoPaused()
            restoreTicket++
            if (next && phone.isNotBlank()) BleKeyForegroundService.resumeAutoConnect(this,accountTag(),vin)
            BleKeyForegroundService.setAutoReconnectEnabled(this, next)
            if (next) tryAutoConnect()
            refreshKeepAliveCard()
            Toast.makeText(this, if (next) "已开启无感连接" else "已关闭无感连接", Toast.LENGTH_SHORT).show()
        }
        keepAliveCard.addView(autoRow)
        ui.line(keepAliveCard, 16)

        // Row 2: Battery Optimization Exemption
        val batRow = ui.row().apply {
            setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(14))
        }
        val batCol = ui.column()
        batCol.addView(ui.text("忽略电池优化（推荐）", 14.5f, ui.white, true))
        ui.space(batCol, 2)
        val batSub = ui.text("防止锁屏、息屏或切后台后系统清理蓝牙保活服务", 11.5f, ui.secondary)
        batCol.addView(batSub)
        ui.weighted(batRow, batCol)
        ui.gap(batRow, 10)
        val batBadge = ui.text("去设置", 12f, ui.orange, true).apply {
            setPadding(ui.dp(10), ui.dp(5), ui.dp(10), ui.dp(5))
            background = ui.shape(Color.argb(32, Color.red(ui.orange), Color.green(ui.orange), Color.blue(ui.orange)), 999)
        }
        batteryOptSubView = batSub
        batteryOptBadge = batBadge
        batRow.addView(batBadge)
        ui.interactive(batRow) { requestIgnoreBatteryOptimizations() }
        keepAliveCard.addView(batRow)

        if (Build.VERSION.SDK_INT >= 33) {
            ui.line(keepAliveCard, 16)
            val notifRow = ui.row().apply {
                setPadding(ui.dp(16), ui.dp(14), ui.dp(16), ui.dp(14))
            }
            val notifCol = ui.column()
            notifCol.addView(ui.text("保活通知与快捷控车", 14.5f, ui.white, true))
            ui.space(notifCol, 2)
            val nSub = ui.text("允许显示常驻保活通知，支持通知栏一键解锁/上锁", 11.5f, ui.secondary)
            notifCol.addView(nSub)
            ui.weighted(notifRow, notifCol)
            ui.gap(notifRow, 10)
            val nBadge = ui.text("去授权", 12f, ui.orange, true).apply {
                setPadding(ui.dp(10), ui.dp(5), ui.dp(10), ui.dp(5))
                background = ui.shape(Color.argb(32, Color.red(ui.orange), Color.green(ui.orange), Color.blue(ui.orange)), 999)
            }
            notifPermSubView = nSub
            notifPermBadge = nBadge
            notifRow.addView(nBadge)
            ui.interactive(notifRow) {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 2)
            }
            keepAliveCard.addView(notifRow)
        }

        body.addView(keepAliveCard)
        ui.space(body, 16)

        // Bottom Utilities Card (iOS style: all tools & reset unified inside one clean rounded card)
        ui.label(body, "工具与排障", 12f, ui.secondary, true)
        ui.space(body, 8)
        val diagCard = ui.panel(0, ui.card, 20)
        diagCard.addView(ui.listRow("申请蓝牙权限", "授予扫描与连接附近车辆权限", R.drawable.ic_settings) {
            requestPermissions(
                if (Build.VERSION.SDK_INT >= 31) arrayOf(android.Manifest.permission.BLUETOOTH_SCAN, android.Manifest.permission.BLUETOOTH_CONNECT)
                else arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION),
                1
            )
        })
        ui.line(diagCard, 52)
        diagCard.addView(ui.listRow("连接记录与反馈", "实时查看蓝牙连接日志", R.drawable.ic_info) { openLogs() })
        ui.line(diagCard, 52)
        diagCard.addView(ui.listRow("复制 / 导出诊断报告", "生成脱敏诊断文本用于排查问题", R.drawable.ic_download) {
            AlertDialog.Builder(this)
                .setTitle("诊断报告")
                .setItems(arrayOf("复制脱敏报告", "导出 TXT 文件")) { _, which ->
                    if (which == 0) copyReport() else exportLogs()
                }.show()
        })
        ui.line(diagCard, 52)
        diagCard.addView(ui.listRow("查看车型与连接配置", "只读枚举摘要，不含 VIN 或密钥", R.drawable.ic_car) {
            if (!busy) runWork("查看车型与连接配置") {
                if (car == null) readAccountAndVehicle()
                val current = car ?: throw BlePreparation.Failure(BlePreparationStage.LOCAL_CONTEXT, "READ_ACCOUNT_FIRST")
                val metadata = BlePreparation.step(BlePreparationStage.VEHICLE_METADATA, ::event) { BlePreparation.metadata(current) }
                val summary = BlePreparation.metadataSummary(metadata)
                event(summary)
                updateStatus("车型与连接配置", summary)
            }
        })
        ui.line(diagCard, 52)
        diagCard.addView(ui.listRow("切换配对方式（老车型兜底）", "云端未指定时默认方式 2；配对码报错可切方式 1", R.drawable.ic_lock) {
            if (!busy) {
                val current = loadPairCodeOverride()
                val items = arrayOf(
                    "自动（默认方式 2 · 双 SHA-256）" + if (current == null) " ✓" else "",
                    "强制方式 1（老车型固定密钥）" + if (current == 1) " ✓" else "",
                    "强制方式 2（主流双 SHA-256）" + if (current == 2) " ✓" else ""
                )
                AlertDialog.Builder(this)
                    .setTitle("选择配对方式")
                    .setItems(items) { _, which ->
                        val next = when (which) { 1 -> 1; 2 -> 2; else -> null }
                        savePairCodeOverride(next)
                        val label = when (next) { 1 -> "方式 1（老车型固定密钥）"; 2 -> "方式 2（双 SHA-256）"; else -> "自动（默认方式 2）" }
                        updateStatus("配对方式已切换", "当前本车使用：$label。重新点击「连接车辆」生效。")
                    }.show()
            }
        })
        ui.line(diagCard, 52)
        diagCard.addView(ui.listRow("清理本机钥匙资料", "清空本机密钥、身份与配对缓存（保留登录）", R.drawable.ic_refresh) {
            if (!busy) AlertDialog.Builder(this)
                .setTitle("清理本机蓝牙钥匙？")
                .setMessage("将停止连接，删除当前账号在本机的所有车辆钥匙材料、设备身份和登记会话。账号登录与云端钥匙保留，清理后可一键重新领取。")
                .setNegativeButton("取消", null)
                .setPositiveButton("清理并重新开始") { _, _ ->
                    connectionGeneration++
                    connectionHandler.removeCallbacksAndMessages(null)
                    captureReport(); bluetooth?.close(); bluetooth = null
                    BleKeyForegroundService.stopKeepAlive(this)
                    isConnecting = false; pairingCode = null; hasLocalKeyMaterial = false
                    stepLinked = false; stepSession = false; stepVerified = false
                    runWork("清理本机钥匙") { resetLocalKeyData() }
                }.show()
        })
        body.addView(diagCard)
        ui.space(body, 14)

        // Collapsible Advanced Manual Steps (①~⑤) for deep debugging
        val advancedContainer = ui.panel(0, ui.card, 20).apply { visibility = View.GONE }
        val setupActions = listOf(
            Triple("① 读取账号及车辆资料", "核对当前账号与本车授权", R.drawable.ic_car) to { readAccountAndVehicle() },
            Triple("② 创建本机身份", "生成设备独立密钥对（仅首次）", R.drawable.ic_person) to { createLocalIdentity() },
            Triple("③ 初始化钥匙服务", "向钥匙服务登记本机身份", R.drawable.ic_settings) to { initKeyService() },
            Triple("④ 查询领取状态", "检查云端是否允许下载本机钥匙", R.drawable.ic_info) to { queryClaimStatus() },
            Triple("⑤ 下载本机钥匙", "保存授权钥匙材料到本机加密存储", R.drawable.ic_download) to { downloadLocalKey() }
        )
        setupActions.forEachIndexed { idx, (meta, work) ->
            if (idx > 0) ui.line(advancedContainer, 52)
            advancedContainer.addView(ui.listRow(meta.first, meta.second, meta.third) {
                confirmAction(meta.first, work)
            })
        }
        val toggleAdvBtn = ui.text("展开高级分步排障（①~⑤）", 12f, ui.secondary, true).apply {
            gravity = Gravity.CENTER
            setPadding(0, ui.dp(8), 0, ui.dp(8))
            ui.interactive(this) {
                val show = advancedContainer.visibility != View.VISIBLE
                advancedContainer.visibility = if (show) View.VISIBLE else View.GONE
                text = if (show) "收起高级分步排障" else "展开高级分步排障（①~⑤）"
            }
        }
        body.addView(toggleAdvBtn, LinearLayout.LayoutParams(-1, -2))
        body.addView(advancedContainer)
        ui.space(body, 12)

        ui.label(
            body,
            "首次连接请在车旁完成系统配对。连接后支持后台保活、无感连接及通知栏一键解锁/上锁；建议开启「忽略电池优化」以提升锁屏稳定性。",
            11f,
            ui.secondary
        )

        refreshHeroVisuals()
        refreshKeepAliveCard()
    }

    private fun ensureNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            runCatching {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 2)
            }
        }
    }

    private fun isIgnoringBatteryOptimizations(): Boolean {
        if (Build.VERSION.SDK_INT < 23) return true
        val pm = getSystemService(PowerManager::class.java) ?: return true
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun requestIgnoreBatteryOptimizations() {
        if (Build.VERSION.SDK_INT < 23) return
        if (isIgnoringBatteryOptimizations()) {
            Toast.makeText(this, "已开启忽略电池优化，后台保活已就绪", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (_: Exception) {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
                Toast.makeText(this, "请在系统设置中为本应用关闭电池优化", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun accountTag() = AppUpdateProtocol.digest(phone.toByteArray())
    private fun autoPaused() = phone.isNotBlank() && BleKeyForegroundService.isPaused(this,accountTag(),vin)

    private fun refreshKeepAliveCard() {
        val autoOn = BleKeyForegroundService.isAutoReconnectEnabled(this)
        autoReconnectBadge?.apply {
            val paused = autoOn && autoPaused()
            text = if (paused) "已暂停" else if (autoOn) "已开启" else "已关闭"
            val c = if (paused) ui.orange else if (autoOn) ui.ready else ui.secondary
            setTextColor(c)
            background = ui.shape(Color.argb(32, Color.red(c), Color.green(c), Color.blue(c)), 999)
        }
        val batIgnored = isIgnoringBatteryOptimizations()
        batteryOptSubView?.text = if (batIgnored) "已豁免系统省电限制，锁屏与切后台不易断连" else "未豁免省电限制，锁屏后易被系统清理，建议点击开启"
        batteryOptBadge?.apply {
            text = if (batIgnored) "已开启" else "去开启"
            val c = if (batIgnored) ui.ready else ui.orange
            setTextColor(c)
            background = ui.shape(Color.argb(32, Color.red(c), Color.green(c), Color.blue(c)), 999)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            val granted = checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
            notifPermSubView?.text = if (granted) "已开启通知权限，通知栏可直接点击解锁/上锁" else "未授权通知权限，点击开启以展示保活状态与快捷按钮"
            notifPermBadge?.apply {
                text = if (granted) "已开启" else "去授权"
                val c = if (granted) ui.ready else ui.orange
                setTextColor(c)
                background = ui.shape(Color.argb(32, Color.red(c), Color.green(c), Color.blue(c)), 999)
            }
        }
        refreshProximityCard()
    }

    private fun refreshProximityCard() {
        val enabled = BleKeyForegroundService.isProximityEnabled(this)
        val unlockRssi = BleKeyForegroundService.getProximityUnlockRssi(this)
        val lockRssi = BleKeyForegroundService.getProximityLockRssi(this)
        val liveRssi = if (BleKeyForegroundService.liveVin == vin) BleKeyForegroundService.liveSmoothedRssi else null

        proximityToggleBadge?.apply {
            text = if (enabled) "已开启" else "已关闭"
            val c = if (enabled) ui.ready else ui.secondary
            setTextColor(c)
            background = ui.shape(if (enabled) Color.argb(32, Color.red(c), Color.green(c), Color.blue(c)) else ui.tileSurface, 999)
        }
        proximityRssiText?.apply {
            if (liveRssi != null) {
                val zone = when {
                    liveRssi >= unlockRssi -> "解锁区内"
                    liveRssi <= lockRssi -> "上锁区内"
                    else -> "缓冲区间"
                }
                text = "实时蓝牙信号：$liveRssi dBm · $zone"
                setTextColor(ui.mint)
            } else {
                text = if (stepSession || stepVerified) "实时蓝牙信号：正在读取…" else "实时蓝牙信号：连接车辆后显示"
                setTextColor(ui.secondary)
            }
        }
        proximityUnlockValue?.text = "≥ $unlockRssi dBm"
        proximityLockValue?.text = "≤ $lockRssi dBm"
        updatingProximitySeek = true
        proximityUnlockSeek?.progress = (unlockRssi + 78).coerceIn(0, 33)
        proximityLockSeek?.progress = (lockRssi + 95).coerceIn(0, 27)
        updatingProximitySeek = false
        proximityCalUnlockBtn?.alpha = if (liveRssi != null) 1f else 0.45f
        proximityCalLockBtn?.alpha = if (liveRssi != null) 1f else 0.45f
        val status = BleKeyForegroundService.liveProximityStatus
        proximityStatusView?.apply {
            visibility = if (status.isNotBlank()) View.VISIBLE else View.GONE
            text = status
        }
    }

    private fun stopConnectionManually() {
        restoreTicket++
        connectionGeneration++
        connectionHandler.removeCallbacksAndMessages(null)
        BleKeyForegroundService.stopKeepAlive(this, manual = true)
        bluetooth = null
        isConnecting = false
        stepLinked = false; stepSession = false; stepVerified = false
        pairingCode = null
        refreshKeepAliveCard()
        updateStatus("已断开", "已暂停无感连接，点击连接车辆可恢复")
    }

    private fun checkLocalKeyMaterialAvailable(): Boolean {
        val local = identity ?: return false
        val store = materials ?: return false
        return try {
            val mat = store.loadSessionMaterial(vin, phone, local)
            mat.destroy()
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun oneTapPrepareAndClaim() {
        if (car == null) readAccountAndVehicle()
        if (identity == null) createLocalIdentity()
        val client = checkNotNull(provisioning)
        if (blobs?.load("provisioning-session") == null) {
            updateStatus("正在初始化钥匙服务", "向云端登记本机数字钥匙身份…")
            try {
                client.initialize()
            } catch (e: cn.wfsever.chery.blekey.provisioning.ProvisioningFailure) {
                if (e.kind != "initialization-already-attempted") throw e
            }
        }
        hasLocalKeyMaterial = checkLocalKeyMaterialAvailable()
        if (hasLocalKeyMaterial) {
            updateStatus("本机钥匙已就绪", "本机已有可用钥匙材料，可直接靠近车辆点击「连接车辆」。")
            return
        }
        updateStatus("正在查询领取状态", "核对当前车辆授权状态…")
        val status = client.queryStatus(vin)
        saveRoleFromKeyType(this, vin, status.keyType)
        if (status.allowsDownload) {
            updateStatus("正在下载本机钥匙", "加密保存授权钥匙材料到本机…")
            try {
                client.download(vin, checkNotNull(materials))
            } catch (e: cn.wfsever.chery.blekey.provisioning.ProvisioningFailure) {
                if (e.kind != "existing-material") throw e
            }
            hasLocalKeyMaterial = checkLocalKeyMaterialAvailable()
            updateStatus("本机钥匙已就绪", "钥匙材料已加密保存到本机，请靠近车辆点击「连接车辆」。")
        } else {
            hasLocalKeyMaterial = checkLocalKeyMaterialAvailable()
            updateStatus(
                if (hasLocalKeyMaterial) "本机钥匙已就绪" else "当前无需重复领取",
                if (hasLocalKeyMaterial) "本机已有可用钥匙材料，可直接点击「连接车辆」。" else "云端当前未开放重复下载；如本机未保存钥匙请先核对授权状态。"
            )
        }
    }

    private fun confirmAction(label: String, work: () -> Unit) {
        if (busy) return
        AlertDialog.Builder(this)
            .setTitle(label)
            .setMessage("仅操作当前账号已授权车辆。请在安全停车状态下进行测试。")
            .setNegativeButton("取消", null)
            .setPositiveButton("继续") { _, _ -> runWork(label, work = work) }
            .show()
    }

    private fun readAccountAndVehicle() {
        val service = VehicleService(this)
        check(service.restore()) { "请先登录奇瑞账号" }
        val cars = service.vehicles()
        val found = cars.singleOrNull { it.optString("vin") == vin } ?: error("车辆不属于当前账号")
        val session = io.github.cheryvehiclesdk.Session.fromJson(CheryChannelStore(SecureStore(this), false).read("session") ?: error("无登录态"))
        check(session.sdk.optString("sdk_token").isNotEmpty() && session.sdk.optString("dtspUserId").isNotEmpty()) { "请刷新车辆列表以补齐钥匙登录信息" }
        val keepExistingLive = BleKeyForegroundService.isRunning && BleKeyForegroundService.liveVin == vin &&
            (BleKeyForegroundService.liveClient != null || BleKeyForegroundService.liveReconnectWaiting)
        if (!keepExistingLive) {
            connectionGeneration++
            connectionHandler.removeCallbacksAndMessages(null)
            captureReport(); bluetooth?.close(); bluetooth = null
        } else {
            bluetooth = BleKeyForegroundService.liveClient
        }
        provisioning = null
        car = found; phone = session.phone; user = session.sdk.getString("dtspUserId")
        namespace = "blekey." + AppUpdateProtocol.digest((phone + "|" + user).toByteArray())
        blobs = AndroidEncryptedBlobStore(this, namespace)
        identity = AndroidTargetIdentity.load(namespace, blobs!!)
        materials = AuthorizedMaterialStore(blobs!!, gate)
        if (identity != null) {
            provisioning = ProvisioningClient(CheryInterop.configuration(), ProvisioningCredentials(phone, user, session.sdk.getString("sdk_token")), identity!!, HttpsProvisioningTransport(), blobs!!, gate)
        }
        hasLocalKeyMaterial = checkLocalKeyMaterialAvailable()
        if (keepExistingLive) {
            runOnUiThread { if (!isDestroyed) onBleSessionChanged() }
        } else {
            updateStatus(
                if (hasLocalKeyMaterial) "已就绪" else "待领取本机钥匙",
                if (hasLocalKeyMaterial) "本机钥匙材料已就绪，靠近车辆点击「连接车辆」即可。" else "点击下方「一键领取本机钥匙」完成本机登记与领取。"
            )
        }
    }

    private fun resetLocalKeyData() {
        // Resolve the account independently so corrupt identity records cannot block recovery.
        val session = io.github.cheryvehiclesdk.Session.fromJson(
            CheryChannelStore(SecureStore(this), false).read("session") ?: error("请先登录"))
        val accountUser = session.sdk.optString("dtspUserId")
        check(session.phone.isNotBlank() && accountUser.isNotBlank()) { "请先刷新账号资料" }
        val currentNamespace = "blekey." + AppUpdateProtocol.digest((session.phone + "|" + accountUser).toByteArray())
        provisioning = null; materials = null; identity = null; blobs = null
        LocalBluetoothKeyReset.clear(this, currentNamespace)
        getSharedPreferences("chery_ble_ui_prefs", MODE_PRIVATE).edit().remove("ble_role_$vin").apply()
        car = null; phone = ""; user = ""; namespace = ""
        updateStatus("本机钥匙已清理", "从①读取账号及车辆资料开始，依次创建身份、初始化、查询并领取钥匙。")
    }

    private fun createLocalIdentity() {
        gate.requireAccess("create-identity", vin)
        check(identity == null) { "已有身份，不可覆盖" }
        identity = AndroidTargetIdentity.createExplicitly(namespace, checkNotNull(blobs))
        val s = io.github.cheryvehiclesdk.Session.fromJson(CheryChannelStore(SecureStore(this), false).read("session")!!)
        provisioning = ProvisioningClient(CheryInterop.configuration(), ProvisioningCredentials(phone, user, s.sdk.getString("sdk_token")), identity!!, HttpsProvisioningTransport(), blobs!!, gate)
        updateStatus("身份已创建", "本机身份已创建，请继续执行「③ 初始化钥匙服务」。")
    }

    private fun initKeyService() {
        checkNotNull(provisioning).initialize()
        updateStatus("初始化完成", "钥匙服务初始化完成，请继续查询领取状态。")
    }

    private fun queryClaimStatus() {
        val s = checkNotNull(provisioning).queryStatus(vin)
        saveRoleFromKeyType(this, vin, s.keyType)
        val roleTag = when (s.keyType) {
            1 -> "（车主钥匙）"
            2 -> "（被授权/分享钥匙）"
            else -> ""
        }
        updateStatus(
            if (s.allowsDownload) "允许领取钥匙$roleTag" else "无需重复领取$roleTag",
            if (s.allowsDownload) "云端允许领取，请点击「⑤ 下载本机钥匙」。" else "当前不允许下载；如已有本机材料可直接尝试连接车辆。"
        )
    }

    private fun downloadLocalKey() {
        checkNotNull(provisioning).download(vin, checkNotNull(materials))
        hasLocalKeyMaterial = checkLocalKeyMaterialAvailable()
        updateStatus("本机钥匙已保存", "本机钥匙材料已加密保存，请到车旁点击「连接车辆」。")
    }

    private fun connectVehicle() {
        fun <T> prepare(stage: BlePreparationStage, work: () -> T): T = BlePreparation.step(stage, ::event, work)
        val c = prepare(BlePreparationStage.LOCAL_CONTEXT) {
            car ?: throw BlePreparation.Failure(BlePreparationStage.LOCAL_CONTEXT, "READ_ACCOUNT_FIRST")
        }
        val target = BlePreparation.target(c,vin,loadPairCodeOverride(),::event) {
            val service = provisioning ?: throw BlePreparation.Failure(BlePreparationStage.CLOUD_IDENTIFIER, "SERVICE_NOT_INITIALIZED")
            service.readVehicleIdentity(vin).rawBLEIdentifier
        }
        val local = prepare(BlePreparationStage.LOCAL_IDENTITY) {
            identity ?: throw BlePreparation.Failure(BlePreparationStage.LOCAL_IDENTITY, "CREATE_IDENTITY_FIRST")
        }
        val material = prepare(BlePreparationStage.LOCAL_MATERIAL) {
            val store = materials ?: throw BlePreparation.Failure(BlePreparationStage.LOCAL_MATERIAL, "READ_ACCOUNT_FIRST")
            store.loadSessionMaterial(vin, phone, local)
        }
        fun n(k: String): Int? {
            if (c.has(k) && !c.isNull(k)) c.optString(k).toIntOrNull()?.let { return it }
            val customer = when (val rawCustomer = c.opt("customerData")) {
                is JSONObject -> rawCustomer
                is String -> runCatching { JSONObject(rawCustomer) }.getOrNull()
                else -> null
            }
            if (customer != null && customer.has(k) && !customer.isNull(k)) {
                customer.optString(k).toIntOrNull()?.let { return it }
            }
            return null
        }
        val explicitRole = n("role")?.takeIf { it in 0..1 }
        val savedKeyRole = loadSavedRole(this, vin)
        val resolvedRole = explicitRole ?: savedKeyRole ?: 0
        event(when {
            explicitRole != null -> "ACCOUNT_ROLE_CONTEXT_PRESENT role=$resolvedRole"
            savedKeyRole != null -> "ACCOUNT_ROLE_FROM_KEY_TYPE role=$resolvedRole"
            else -> "ACCOUNT_ROLE_DEFAULT_OWNER role=0"
        })
        val accountIdentity = runCatching {
            if (phone.matches(Regex("[0-9]{11}")) && user.isNotBlank()) {
                AccountIdentityContext(vin, phone, user, local.deviceId, resolvedRole)
            } else null
        }.getOrNull()
        val currentVin = vin
        val currentCarTitle = carTitle
        val currentPhone = phone
        val currentUser = user
        val currentNamespace = namespace
        val appCtx = applicationContext
        try {
            runOnUiThread {
                try {
                    prepare(BlePreparationStage.CLIENT_START) { gate.requireAccess("connect", currentVin) }
                    captureReport()
                    val client = launchAppScopedSession(
                        appCtx = appCtx,
                        target = target,
                        initialMaterial = material,
                        accountIdentity = accountIdentity,
                        vin = currentVin,
                        carTitle = currentCarTitle,
                        phone = currentPhone,
                        user = currentUser,
                        namespace = currentNamespace
                    )
                    BleKeyForegroundService.resumeAutoConnect(appCtx,AppUpdateProtocol.digest(currentPhone.toByteArray()),currentVin)
                    bluetooth = client
                    onBleSessionChanged()
                    event("CONNECTION_REQUEST_QUEUED")
                } catch (error: Exception) {
                    isConnecting = false
                    reportActionFailure("连接当前车辆", error as? BlePreparation.Failure
                        ?: BlePreparation.Failure(BlePreparationStage.CLIENT_START, BlePreparation.code(error)))
                } finally {
                    material.destroy()
                }
            }
        } catch (e: Exception) {
            material.destroy()
            throw e
        }
    }

    private fun updateStatus(title: String, detail: String) {
        statusTitle = title
        statusDetail = detail
        runOnUiThread {
            if (!isDestroyed) refreshHeroVisuals()
        }
    }

    private fun refreshHeroVisuals() {
        val sessionReady = stepVerified || stepSession
        val accent = when {
            sessionReady -> ui.ready
            isConnecting || busy -> ui.mint
            pairingCode != null -> ui.orange
            else -> ui.secondary
        }
        heroIcon?.background = ui.shape(Color.argb(if (sessionReady) 46 else 26,
            Color.red(accent), Color.green(accent), Color.blue(accent)), 14)
        heroIcon?.imageTintList = android.content.res.ColorStateList.valueOf(accent)
        heroTitleView?.text = statusTitle
        heroDetailView?.text = statusDetail
        heroProgress?.visibility = if (busy || (isConnecting && !sessionReady)) View.VISIBLE else View.GONE

        // Update Primary CTA Button (Connect vs Disconnect / Stop Keep-Alive)
        val keepAliveWaiting = BleKeyForegroundService.isRunning && BleKeyForegroundService.liveVin == vin && BleKeyForegroundService.liveReconnectWaiting
        val activeLink = isConnecting || stepLinked || stepSession || stepVerified || keepAliveWaiting
        primaryActionBtn?.apply {
            text = when {
                keepAliveWaiting -> "停止自动重连与保活"
                activeLink -> "断开连接"
                else -> "连接车辆"
            }
            setTextColor(if (activeLink) ui.white else ui.accentText)
            background = if (activeLink) {
                ui.shape(ui.tileSurface, 13, ui.border)
            } else {
                GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(ui.mint, Color.argb(220, Color.red(ui.mint), Color.green(ui.mint), Color.blue(ui.mint)))
                ).apply { cornerRadius = ui.dp(13).toFloat() }
            }
        }

        // Update Local Key Status Card
        keyStatusDotView?.background = ui.shape(if (hasLocalKeyMaterial) ui.ready else ui.orange, 999)
        keyStatusTitleView?.text = if (hasLocalKeyMaterial) "已保存本机数字钥匙" else if (car == null) "正在核对车辆资料…" else "尚未领取本机钥匙"
        keyStatusSubView?.text = if (hasLocalKeyMaterial) "钥匙材料已加密保存，可直接靠近车辆连接" else "点击下方「一键领取本机钥匙」自动完成登记与下载"

        pairingBannerView?.visibility = if (pairingCode.isNullOrBlank()) View.GONE else View.VISIBLE
        pairingCodeText?.text = pairingCode.orEmpty()

        val states = listOf(stepLinked, stepSession, stepVerified)
        stepViews.forEachIndexed { idx, (dotBg, dotMark, txt) ->
            val done = states[idx]
            val activeNow = !done && ((idx == 0 && isConnecting) || (idx == 1 && stepLinked) || (idx == 2 && stepSession))
            val c = when {
                done -> ui.ready
                activeNow -> ui.mint
                else -> ui.secondary
            }
            dotBg.background = ui.shape(if (done || activeNow) Color.argb(42, Color.red(c), Color.green(c), Color.blue(c)) else ui.tileSurface, 999)
            dotMark.text = if (done) "✓" else "${idx + 1}"
            dotMark.setTextColor(c)
            txt.setTextColor(if (done) ui.ready else if (activeNow) ui.white else ui.secondary)
        }
        stepLines.forEachIndexed { idx, line ->
            line.setBackgroundColor(if (states[idx]) ui.ready else ui.border)
        }
        val bleReady = (stepSession || stepVerified) && bluetooth != null
        bleControlButtons.forEach { btn ->
            btn.alpha = if (bleReady) 1f else 0.42f
        }
        bleControlHint?.text = if (bleReady) "加密会话已建立，可离线控车" else "连接车辆并建立加密会话后可用"
    }

    private fun triggerBleControl(command: CheryBleKeyClient.ControlCommand) {
        val client = bluetooth
        if (client == null || (!stepSession && !stepVerified)) {
            Toast.makeText(this, "请先点击「连接车辆」建立加密会话", Toast.LENGTH_SHORT).show()
            return
        }
        fun execute() {
            client.sendControlAwaitReceipt(command) { ok, msg ->
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                if (ok) bleControlHint?.text = "✓ $msg"
            }
        }
        if (command == CheryBleKeyClient.ControlCommand.ENGINE_START || command == CheryBleKeyClient.ControlCommand.TRUNK_OPEN) {
            AlertDialog.Builder(this)
                .setTitle("确认蓝牙${command.title}？")
                .setMessage("将通过近场蓝牙直接向车辆发送「${command.title}」指令，请确保车辆周围安全。")
                .setNegativeButton("取消", null)
                .setPositiveButton("确认执行") { _, _ -> execute() }
                .show()
        } else {
            execute()
        }
    }

    private fun report(): String = buildString {
        val info = packageManager.getPackageInfo(packageName, 0)
        appendLine("智联车控 Android ${info.versionName} / ${if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()}")
        appendLine("蓝牙钥匙 · 实验功能，不提供车型适配")
        synchronized(events) { events.forEach { appendLine(it) } }
        if (previousReport.isNotEmpty()) { appendLine("上一次连接记录"); appendLine(previousReport) }
        appendLine(bluetooth?.diagnostics?.export() ?: "当前未启动蓝牙连接")
    }

    private fun captureReport() { bluetooth?.diagnostics?.export()?.let { previousReport = it } }
    private fun event(code: String) { synchronized(events) { if (events.size >= 100) events.removeFirst(); events.add("${java.time.Instant.now()} $code") } }

    private fun copyReport() {
        (getSystemService(CLIPBOARD_SERVICE) as android.content.ClipboardManager)
            .setPrimaryClip(android.content.ClipData.newPlainText("蓝牙诊断报告", report()))
        Toast.makeText(this, "已复制脱敏报告", Toast.LENGTH_SHORT).show()
    }

    private fun exportLogs() {
        exportReport = report()
        startActivityForResult(
            android.content.Intent(android.content.Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(android.content.Intent.CATEGORY_OPENABLE)
                type = "text/plain"
                putExtra(android.content.Intent.EXTRA_TITLE, "chery-ble-diagnostics-${System.currentTimeMillis()}.txt")
            },
            71
        )
    }

    @Deprecated("Legacy document result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 71) {
            val snapshot = exportReport; exportReport = ""
            if (resultCode == RESULT_OK) data?.data?.let { uri ->
                worker.execute {
                    try {
                        contentResolver.openOutputStream(uri)?.use { it.write(snapshot.toByteArray(Charsets.UTF_8)) } ?: error("No output")
                        updateStatus("导出成功", "脱敏诊断报告已导出。")
                    } catch (_: Exception) {
                        updateStatus("导出失败", "报告导出失败，请重试或改用复制报告。")
                    }
                }
            }
        }
    }

    private fun pairOverridePrefs() = getSharedPreferences("chery_ble_ui_prefs", MODE_PRIVATE)
    private fun loadPairCodeOverride(): Int? {
        if (vin.isBlank()) return null
        val v = pairOverridePrefs().getInt("pair_override_$vin", 0)
        return if (v == 1 || v == 2) v else null
    }
    private fun savePairCodeOverride(type: Int?) {
        if (vin.isBlank()) return
        val editor = pairOverridePrefs().edit()
        if (type == 1 || type == 2) editor.putInt("pair_override_$vin", type)
        else editor.remove("pair_override_$vin")
        editor.apply()
    }

    private fun openLogs() {
        val text = TextView(this).apply { setPadding(ui.dp(18), ui.dp(14), ui.dp(18), ui.dp(14)); textSize = 12f; setTextColor(ui.white); setTextIsSelectable(true) }
        logText = text
        logDialog = AlertDialog.Builder(this)
            .setTitle("蓝牙诊断日志")
            .setView(ScrollView(this).apply { setBackgroundColor(ui.bg); addView(text) })
            .setPositiveButton("复制") { _, _ -> copyReport() }
            .setNeutralButton("导出") { _, _ -> exportLogs() }
            .setNegativeButton("关闭", null)
            .create().apply {
                setOnDismissListener { logHandler.removeCallbacksAndMessages(null); logText = null; logDialog = null }
                show()
            }
        logHandler.post(object : Runnable {
            override fun run() {
                logText?.text = report()
                if (logText != null) logHandler.postDelayed(this, 1000)
            }
        })
    }

    private fun reportActionFailure(label: String, error: Exception) {
        val code = BlePreparation.code(error)
        val stage = (error as? BlePreparation.Failure)?.stage?.name ?: "ACTION"
        event("ACTION_FAILED: $label stage=$stage code=$code")
        val guidance = when (code) {
            "READ_ACCOUNT_FIRST" -> "请先完成①读取账号及车辆资料。"
            "CREATE_IDENTITY_FIRST" -> "请先完成②创建本机身份。"
            "SERVICE_NOT_INITIALIZED" -> "请先完成③初始化钥匙服务。"
            "PAIRING_TYPE_MISSING", "NAME_CONFIGURATION_UNSUPPORTED", "TARGET_CONFIGURATION_INVALID" -> "车辆蓝牙配置缺失或当前SDK不支持，请导出诊断报告；重复领取钥匙不能补齐车型配置。"
            "IDENTIFIER_MISSING", "IDENTIFIER_INVALID", "IDENTIFIER_CONFLICT" -> "车辆蓝牙标识缺失、无效或冲突，请刷新车辆资料后导出诊断报告。"
            "BINDING_MISMATCH" -> "账号、车辆或设备身份与本机登记不一致，请核对当前账号和车辆。"
            "LOCAL_CRYPTO_FAILURE" -> "本机钥匙材料无法解密，请导出诊断报告。"
            else -> "操作未完成，请导出诊断报告。不会自动重试登记或下载。"
        }
        updateStatus("操作未完成", "$guidance\n错误：$stage / $code")
    }

    private fun runWork(label: String, autoConnectAfter: Boolean = false, work: () -> Unit) {
        busy = true
        runOnUiThread { if (!isDestroyed) refreshHeroVisuals() }
        event("ACTION_STARTED: $label")
        worker.execute {
            var completed = false
            try {
                work()
                completed = true
                event(if (label == "连接当前车辆") "ACTION_PREPARATION_FINISHED: $label" else "ACTION_FINISHED: $label")
            } catch (e: Exception) {
                reportActionFailure(label, e)
            } finally {
                busy = false
                runOnUiThread {
                    if (!isDestroyed) {
                        refreshHeroVisuals()
                        refreshKeepAliveCard()
                        if (completed && autoConnectAfter) tryAutoConnect()
                    }
                }
            }
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 3 && BleKeyForegroundService.hasPermissions(this) && !busy &&
            !isConnecting && !BleKeyForegroundService.isRunning) {
            runWork("连接当前车辆") {
                if (car == null) readAccountAndVehicle()
                connectVehicle()
            }
        }
        refreshKeepAliveCard()
    }

    private fun tryAutoConnect() {
        val vehicle = car ?: return
        if (!resumed || busy || !hasLocalKeyMaterial || phone.isBlank()) return
        val account = accountTag()
        if (!BleKeyForegroundService.canRestore(this,account,vin)) return
        val ticket = ++restoreTicket
        restoreWhenVisible(applicationContext,vehicle,carTitle,account) {
            resumed && !isFinishing && !isDestroyed && !busy && ticket == restoreTicket &&
                vehicle === car && account == accountTag()
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        active = true
        BleKeyForegroundService.registerObserver(this)
        restoreLiveForegroundSessionIfMatching()
        refreshKeepAliveCard()
        if (!autoLoadedOnce && car == null && !busy && vin.isNotEmpty()) {
            autoLoadedOnce = true
            runWork("自动加载车辆资料", autoConnectAfter = true) { readAccountAndVehicle() }
        } else tryAutoConnect()
    }

    override fun onPause() {
        resumed = false
        restoreTicket++
        BleKeyForegroundService.unregisterObserver(this)
        super.onPause()
    }

    override fun onStop() {
        active = false
        // 锁屏、切后台或放进口袋时保持已建立或正在重连的蓝牙钥匙会话不断开；
        // 仅在用户主动点「断开连接」时释放。
        val keepRunning = BleKeyForegroundService.isRunning && BleKeyForegroundService.liveVin == vin
        if (!keepRunning && !stepSession && !stepVerified && !isConnecting) {
            connectionGeneration++
            connectionHandler.removeCallbacksAndMessages(null)
            bluetooth?.stop()
        }
        super.onStop()
    }

    override fun onDestroy() {
        active = false; captureReport()
        BleKeyForegroundService.unregisterObserver(this)
        connectionHandler.removeCallbacksAndMessages(null)
        logHandler.removeCallbacksAndMessages(null)
        logDialog?.dismiss()
        val keepAlive = BleKeyForegroundService.isRunning && BleKeyForegroundService.liveVin == vin && !BleKeyForegroundService.userStopped
        if (!keepAlive) {
            connectionGeneration++
            bluetooth?.close()
            if (bluetooth != null && BleKeyForegroundService.liveClient === bluetooth) {
                BleKeyForegroundService.stopKeepAlive(this)
            }
        }
        worker.shutdown()
        super.onDestroy()
    }

    companion object {
        private val reconnectExecutor = Executors.newSingleThreadExecutor()
        private val main = Handler(Looper.getMainLooper())

        private fun logAuto(code: String) {
            DiagnosticLog.current?.record("ble.auto",JSONObject().put("result",code))
        }

        internal fun saveRoleFromKeyType(ctx: Context, vin: String, keyType: Int?) {
            val role = when (keyType) {
                1 -> 0 // 车主
                2 -> 1 // 被授权/分享钥匙
                else -> return
            }
            ctx.getSharedPreferences("chery_ble_ui_prefs", MODE_PRIVATE)
                .edit().putInt("ble_role_$vin", role).apply()
        }

        internal fun loadSavedRole(ctx: Context, vin: String): Int? {
            val v = ctx.getSharedPreferences("chery_ble_ui_prefs", MODE_PRIVATE)
                .getInt("ble_role_$vin", -1)
            return v.takeIf { it in 0..1 }
        }

        // Only use an already enrolled local key. The optional cloud operation reads metadata.
        internal fun restoreWhenVisible(ctx: Context, car: JSONObject, name: String, account: String,
                                        visible: () -> Boolean) {
            val vin = car.optString("vin")
            val service = BleKeyForegroundService
            val epoch = service.sessionGeneration
            fun current() = service.sessionGeneration == epoch && service.canRestore(ctx,account,vin)
            fun attempt(retry: Boolean) {
                if (!visible() || !current()) return
                reconnectExecutor.execute {
                    try {
                        if (!current()) return@execute
                        val session = io.github.cheryvehiclesdk.Session.fromJson(
                            CheryChannelStore(SecureStore(ctx),false).read("session") ?: return@execute)
                        val phone = session.phone
                        val user = session.sdk.optString("dtspUserId")
                        if (phone.isBlank() || user.isBlank() || AppUpdateProtocol.digest(phone.toByteArray()) != account) return@execute
                        val namespace = "blekey." + AppUpdateProtocol.digest((phone+"|"+user).toByteArray())
                        prepareSession(ctx,vin,name,phone,user,namespace,epoch,visible) { local, blobs, gate ->
                            val override = ctx.getSharedPreferences("chery_ble_ui_prefs",MODE_PRIVATE)
                                .getInt("pair_override_$vin",0).takeIf { it in 1..2 }
                            val target = BlePreparation.target(car,vin,override,{}) {
                                val credentials = ProvisioningCredentials(phone,user,session.sdk.getString("sdk_token"))
                                ProvisioningClient(CheryInterop.configuration(),credentials,local,
                                    HttpsProvisioningTransport(),blobs,gate).readVehicleIdentity(vin).rawBLEIdentifier
                            }
                            val customer = when(val value=car.opt("customerData")) {
                                is JSONObject -> value
                                is String -> value.takeIf { it.isNotBlank() }?.let(::JSONObject)
                                else -> null
                            }
                            val resolvedRole = (car.optString("role").toIntOrNull() ?: customer?.optString("role")?.toIntOrNull())
                                ?.takeIf { it in 0..1 }
                                ?: loadSavedRole(ctx, vin)
                                ?: 0
                            val accountIdentity = runCatching {
                                if (phone.matches(Regex("[0-9]{11}")) && user.isNotBlank()) {
                                    AccountIdentityContext(vin, phone, user, local.deviceId, resolvedRole)
                                } else null
                            }.getOrNull()
                            target to accountIdentity
                        }
                    } catch (error: Exception) {
                        val code = BlePreparation.code(error)
                        logAuto(code)
                        if (retry && error is BlePreparation.Failure &&
                            error.stage == BlePreparationStage.CLOUD_IDENTIFIER &&
                            code in setOf("IO_FAILURE","TRANSPORT_UNCERTAIN")) {
                            main.postDelayed({ attempt(false) }, 3000)
                        }
                    }
                }
            }
            attempt(true)
        }

        private fun checkAccount(ctx: Context, phone: String, user: String, vin: String, requested: String?) {
            check(ctx.getSharedPreferences("preferences",0).getString("vehicleProvider","chery") == "chery") { "当前账号非奇瑞通道" }
            val s = io.github.cheryvehiclesdk.Session.fromJson(
                CheryChannelStore(SecureStore(ctx),false).read("session") ?: error("请重新登录"))
            check(s.phone == phone && s.sdk.optString("dtspUserId") == user && (requested == null || requested == vin)) { "账号或车辆已变化" }
        }

        // Foreground restoration and service retries share the same key validation and main-thread commit.
        private fun prepareSession(
            ctx: Context, vin: String, name: String, phone: String, user: String, namespace: String,
            epoch: Long, visible: (() -> Boolean)?,
            resolve: (AndroidTargetIdentity, AndroidEncryptedBlobStore, AuthorizationGate) -> Pair<VehicleTarget,AccountIdentityContext?>
        ) {
            val service = BleKeyForegroundService
            val account = AppUpdateProtocol.digest(phone.toByteArray())
            fun eligible(): Boolean = if (visible != null) {
                epoch == service.sessionGeneration && service.canRestore(ctx,account,vin)
            } else {
                BleRetry.current(epoch,service.sessionGeneration,service.isAutoReconnectEnabled(ctx),service.userStopped) &&
                    service.hasPermissions(ctx) && service.isRunning && service.liveVin == vin &&
                    service.liveAccount == account && service.liveConnecting
            }
            val gate = AuthorizationGate { _, v ->
                check(eligible()) { "连接请求已取消" }
                checkAccount(ctx,phone,user,vin,v)
            }
            gate.requireAccess("connect",vin)
            val blobs = AndroidEncryptedBlobStore(ctx,namespace)
            val local = AndroidTargetIdentity.load(namespace,blobs) ?: run {
                if (visible != null) return
                error("本机身份缺失")
            }
            val prepared = AuthorizedMaterialStore(blobs,gate).loadSessionMaterial(vin,phone,local)
            try {
                val (target,identity) = resolve(local,blobs,gate)
                val posted = main.post {
                    try {
                        if (!eligible() || visible?.invoke() == false) return@post
                        gate.requireAccess("connect",vin)
                        launchAppScopedSession(ctx,target,prepared,identity,vin,name,phone,user,namespace)
                        logAuto("STARTED")
                    } catch (error: Exception) {
                        logAuto(BlePreparation.code(error))
                        if (service.sessionGeneration == epoch && service.isRunning) service.stopKeepAlive(ctx)
                    } finally {
                        prepared.destroy()
                    }
                }
                if (!posted) prepared.destroy()
            } catch (error: Exception) {
                prepared.destroy()
                throw error
            }
        }

        private fun launchAppScopedSession(
            appCtx: Context, target: VehicleTarget, initialMaterial: VerifiedSessionMaterial,
            accountIdentity: AccountIdentityContext?, vin: String, carTitle: String, phone: String,
            user: String, namespace: String
        ): CheryBleKeyClient {
            val service = BleKeyForegroundService
            val material = initialMaterial
            val thisGeneration = service.sessionGeneration + 1L
            val bgGate = AuthorizationGate { _, v ->
                check(service.sessionGeneration == thisGeneration && service.isRunning && !service.userStopped) { "蓝牙钥匙保活未启用" }
                checkAccount(appCtx,phone,user,vin,v)
            }
            BleKeyForegroundService.liveClient?.close()
            var linked = false
            var session = false
            var verified = false
            var connecting = true
            var code: String? = null

            val client = CheryBleKeyClient(appCtx, bgGate, object : CheryBleKeyClient.Listener {
                override fun onState(state: CheryBleKeyClient.State, message: String) {
                    if (BleKeyForegroundService.sessionGeneration != thisGeneration) return
                    when (state) {
                        CheryBleKeyClient.State.DISCOVERING,
                        CheryBleKeyClient.State.SUBSCRIBING,
                        CheryBleKeyClient.State.AUTHENTICATING -> {
                            linked = true; connecting = true
                        }
                        CheryBleKeyClient.State.SESSION_ESTABLISHED,
                        CheryBleKeyClient.State.IDENTITY_PENDING -> {
                            linked = true; session = true; connecting = false
                        }
                        CheryBleKeyClient.State.IDENTITY_CONFIRMED,
                        CheryBleKeyClient.State.AUTHENTICATED_STATUS -> {
                            linked = true; session = true; verified = true; connecting = false
                        }
                        CheryBleKeyClient.State.FAILED -> {
                            linked = false; session = false; verified = false; connecting = false; code = null
                            BleKeyForegroundService.handleUnexpectedDisconnect(appCtx, message)
                            return
                        }
                        CheryBleKeyClient.State.STOPPED,
                        CheryBleKeyClient.State.IDLE -> {
                            linked = false; session = false; verified = false; connecting = false; code = null
                            if (BleKeyForegroundService.userStopped) {
                                BleKeyForegroundService.syncState(appCtx, "已断开", message, false, false, false, false, null)
                            } else {
                                BleKeyForegroundService.handleUnexpectedDisconnect(appCtx, message)
                            }
                            return
                        }
                        else -> Unit
                    }
                    val title = when (state) {
                        CheryBleKeyClient.State.SCANNING -> "正在查找车辆"
                        CheryBleKeyClient.State.CONNECTING -> "正在连接车辆"
                        CheryBleKeyClient.State.DISCOVERING,
                        CheryBleKeyClient.State.SUBSCRIBING,
                        CheryBleKeyClient.State.AUTHENTICATING -> "正在验证钥匙"
                        CheryBleKeyClient.State.SESSION_ESTABLISHED -> "已建立加密会话"
                        CheryBleKeyClient.State.IDENTITY_PENDING -> "正在核验车辆身份"
                        CheryBleKeyClient.State.IDENTITY_CONFIRMED -> "车辆身份已确认"
                        CheryBleKeyClient.State.AUTHENTICATED_STATUS -> "已连接车辆"
                        CheryBleKeyClient.State.PAIRING_REQUIRED -> "等待系统配对"
                        else -> "正在连接车辆"
                    }
                    BleKeyForegroundService.syncState(appCtx, title, message, linked, session, verified, connecting, code)
                }

                override fun onPairingCode(pairingCodeValue: String?) {
                    if (BleKeyForegroundService.sessionGeneration != thisGeneration) return
                    val hadCode = code != null
                    code = pairingCodeValue
                    val title = if (pairingCodeValue != null) "等待系统配对" else BleKeyForegroundService.liveTitle
                    val detail = if (pairingCodeValue != null) "请在系统蓝牙弹窗中输入配对码：$pairingCodeValue"
                    else if (hadCode) "配对码已更新" else BleKeyForegroundService.liveDetail
                    BleKeyForegroundService.syncState(appCtx, title, detail, linked, session, verified, connecting, code)
                }

                override fun onIdentityResult(confirmed: Boolean, result: Int, reason: Int) {
                    if (BleKeyForegroundService.sessionGeneration != thisGeneration) return
                    if (confirmed) { linked = true; session = true; verified = true; connecting = false }
                    val title = if (confirmed) "已连接车辆" else "身份尚未确认"
                    val detail = if (confirmed) "车辆已确认本机身份（result=$result）；支持锁屏保活与通知栏控车。"
                    else "车辆身份尚未确认（result=$result, reason=$reason）。"
                    BleKeyForegroundService.syncState(appCtx, title, detail, linked, session, verified, connecting, code)
                }

                override fun onAuthenticatedStatus(plaintext: ByteArray) {
                    if (BleKeyForegroundService.sessionGeneration != thisGeneration) return
                    linked = true; session = true; verified = true; connecting = false
                    BleKeyForegroundService.onVehicleStatusPlaintext(plaintext)
                    BleKeyForegroundService.syncState(appCtx, "已连接车辆", "已收到车辆加密回传校验，后台保活与通知栏控车已就绪。", linked, session, verified, connecting, code)
                }

                override fun onRssiUpdated(rssi: Int) {
                    if (BleKeyForegroundService.sessionGeneration != thisGeneration) return
                    BleKeyForegroundService.onLiveRssi(appCtx, rssi)
                }
            })

            val account = AppUpdateProtocol.digest(phone.toByteArray())
            service.attachClient(vin, carTitle, client, thisGeneration, account) { ctx ->
                val expected = service.sessionGeneration
                reconnectExecutor.execute {
                    try {
                        prepareSession(ctx,vin,carTitle,phone,user,namespace,expected,null) { _,_,_ -> target to accountIdentity }
                    } catch (_: Exception) {
                        main.post {
                            if (expected == service.sessionGeneration && service.isRunning) {
                                // Repeated scans cannot fix a missing key or a changed account.
                                service.stopKeepAlive(ctx)
                            }
                        }
                    }
                }
            }
            try {
                service.syncState(appCtx,"正在连接车辆","正在扫描并建立近场蓝牙连接…",false,false,false,true,null)
                service.startKeepAlive(appCtx)
                client.connect(target,material,accountIdentity,monitorMillis=0L)
            } catch (error: Exception) {
                if (service.liveClient === client) service.stopKeepAlive(appCtx)
                throw error
            }
            return client
        }
    }
}

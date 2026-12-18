package io.github.cherycontrol

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.widget.Toast
import cn.wfsever.chery.blekey.CheryBleKeyClient
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Foreground keepalive & auto-reconnect service for the private BLE digital key session.
 * Owns the active CheryBleKeyClient lifecycle across screen lock, app switching,
 * and leaving BluetoothKeyActivity until the user explicitly disconnects.
 */
class BleKeyForegroundService : Service() {

    interface StateObserver {
        fun onBleSessionChanged()
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private var btReceiverRegistered = false

    private val btStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_ON) {
                onAppVisible(applicationContext,liveVin)
                return
            }
            if (intent?.action != BluetoothAdapter.ACTION_STATE_CHANGED) return
            val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
            when (state) {
                BluetoothAdapter.STATE_OFF, BluetoothAdapter.STATE_TURNING_OFF -> {
                    if (isRunning && !userStopped && (liveClient != null || liveConnecting)) {
                        handleUnexpectedDisconnect(applicationContext, "系统蓝牙已关闭", radioOff=true)
                    } else if (isRunning && liveReconnectWaiting) {
                        cancelScheduledReconnect()
                        showWaitingForRadio(applicationContext)
                    }
                }
                BluetoothAdapter.STATE_ON -> {
                    if (isRunning && !userStopped && isAutoReconnectEnabled(applicationContext) && liveReconnectWaiting) {
                        reconnectAttempt = 0
                        scheduleReconnect(applicationContext, 1500L)
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        activeService = this
        registerBtReceiver()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                pauseAutoConnect(this)
                userStopped = true
                cancelScheduledReconnect()
                releaseWakeLock()
                val old = liveClient
                clearSession()
                activeService = null
                old?.stop()
                old?.close()
                notifyObservers()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_UNLOCK -> {
                handleQuickControl(CheryBleKeyClient.ControlCommand.UNLOCK)
                return START_NOT_STICKY
            }
            ACTION_LOCK -> {
                handleQuickControl(CheryBleKeyClient.ControlCommand.LOCK)
                return START_NOT_STICKY
            }
            ACTION_RECONNECT_NOW -> {
                if (!userStopped && reconnectFactory != null) {
                    reconnectAttempt = 0
                    cancelScheduledReconnect()
                    acquireBriefWakeLock(25_000L)
                    triggerReconnectNow(applicationContext)
                }
                return START_NOT_STICKY
            }
        }
        // Process recreation has no authenticated client. Restore only from a visible garage.
        if (!isRunning || userStopped || reconnectFactory == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        refreshNotification()
        return START_NOT_STICKY
    }

    private fun refreshNotification() {
        if (liveConnecting) acquireBriefWakeLock(25_000L) else releaseWakeLock()
        promoteForeground(liveTitle,liveDetail)
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Keep the foreground keep-alive service running even if the user swipes the app away from Recents.
        if (isRunning && !userStopped) {
            promoteForeground(liveTitle, liveDetail)
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        releaseWakeLock()
        unregisterBtReceiver()
        if (activeService === this) {
            activeService = null
            val old = liveClient
            clearSession()
            old?.close()
            notifyObservers()
        }
        super.onDestroy()
    }

    private fun handleQuickControl(command: CheryBleKeyClient.ControlCommand) {
        val client = liveClient
        if (client == null || (!liveStepSession && !liveStepVerified && !client.sessionVerified)) {
            Toast.makeText(applicationContext, "蓝牙会话未就绪，请靠近车辆后重试", Toast.LENGTH_SHORT).show()
            if (!userStopped && reconnectFactory != null && !liveConnecting) {
                reconnectAttempt = 0
                triggerReconnectNow(applicationContext)
            }
            return
        }
        acquireBriefWakeLock(12_000L)
        client.sendControlAwaitReceipt(command) { ok, msg ->
            if (liveClient !== client) return@sendControlAwaitReceipt
            releaseWakeLock()
            Toast.makeText(applicationContext, msg, Toast.LENGTH_SHORT).show()
            liveLastControlMsg = if (ok) "✓ $msg" else msg
            if (isRunning) {
                promoteForeground(liveTitle, liveLastControlMsg ?: liveDetail)
            }
            notifyObservers()
        }
    }

    private fun registerBtReceiver() {
        if (btReceiverRegistered) return
        try {
            // These system-only broadcasts also come from the privileged Bluetooth process.
            val filter = IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED).apply { addAction(Intent.ACTION_SCREEN_ON) }
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(btStateReceiver, filter, RECEIVER_EXPORTED)
            } else {
                registerReceiver(btStateReceiver, filter)
            }
            btReceiverRegistered = true
        } catch (_: Exception) {
            btReceiverRegistered = false
        }
    }

    private fun unregisterBtReceiver() {
        if (!btReceiverRegistered) return
        try {
            unregisterReceiver(btStateReceiver)
        } catch (_: Exception) {
            // ignore
        }
        btReceiverRegistered = false
    }

    private fun acquireBriefWakeLock(timeoutMs: Long) {
        try {
            val pm = getSystemService(PowerManager::class.java) ?: return
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CheryControl:BleKeyKeepAlive").apply {
                    setReferenceCounted(false)
                }
            }
            wakeLock?.acquire(timeoutMs.coerceIn(3_000L, 30_000L))
        } catch (_: Exception) {
            // ignore if WakeLock denied
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
            // ignore
        }
    }

    private fun promoteForeground(title: String, detail: String) {
        ensureChannel()
        val notification = buildNotification(title, detail)
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (_: Exception) {
            try {
                startForeground(NOTIFICATION_ID, notification)
            } catch (_: Exception) {
                stopKeepAlive(this)
                stopSelf()
            }
        }
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                val ch = NotificationChannel(CHANNEL_ID, "蓝牙数字钥匙保活", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "保持近场蓝牙数字钥匙后台连接与自动重连，支持锁屏及通知栏快捷控车"
                    setShowBadge(false)
                }
                nm.createNotificationChannel(ch)
            }
        }
    }

    private fun buildNotification(title: String, detail: String): Notification {
        val openIntent = Intent(this, BluetoothKeyActivity::class.java).apply {
            putExtra("vin", liveVin)
            putExtra("name", liveCarTitle)
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or
            if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0
        val openPending = PendingIntent.getActivity(this, 1001, openIntent, pendingFlags)

        val stopIntent = Intent(this, BleKeyForegroundService::class.java).apply { action = ACTION_STOP }
        val stopPending = PendingIntent.getService(this, 1002, stopIntent, pendingFlags)

        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val carLabel = liveCarTitle.ifBlank { "当前车辆" }
        builder
            .setSmallIcon(R.drawable.ic_lock)
            .setContentTitle("蓝牙数字钥匙 · $carLabel")
            .setContentText("$title · $detail")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openPending)

        val sessionReady = (liveStepSession || liveStepVerified || liveClient?.sessionVerified == true)
        if (sessionReady) {
            val unlockIntent = Intent(this, BleKeyForegroundService::class.java).apply { action = ACTION_UNLOCK }
            val unlockPending = PendingIntent.getService(this, 1003, unlockIntent, pendingFlags)
            val lockIntent = Intent(this, BleKeyForegroundService::class.java).apply { action = ACTION_LOCK }
            val lockPending = PendingIntent.getService(this, 1004, lockIntent, pendingFlags)
            builder.addAction(Notification.Action.Builder(null, "解锁", unlockPending).build())
            builder.addAction(Notification.Action.Builder(null, "上锁", lockPending).build())
            builder.addAction(Notification.Action.Builder(null, "断开", stopPending).build())
        } else if (liveReconnectWaiting) {
            val reconnectIntent = Intent(this, BleKeyForegroundService::class.java).apply { action = ACTION_RECONNECT_NOW }
            val reconnectPending = PendingIntent.getService(this, 1005, reconnectIntent, pendingFlags)
            builder.addAction(Notification.Action.Builder(null, "立即重连", reconnectPending).build())
            builder.addAction(Notification.Action.Builder(null, "停止保活", stopPending).build())
        } else {
            builder.addAction(Notification.Action.Builder(null, "断开连接", stopPending).build())
        }
        return builder.build()
    }

    companion object {
        private const val CHANNEL_ID = "chery_ble_key_keepalive"
        private const val NOTIFICATION_ID = 4108
        private const val ACTION_START = "io.github.cherycontrol.BLE_KEY_START"
        private const val ACTION_STOP = "io.github.cherycontrol.BLE_KEY_STOP"
        private const val ACTION_UNLOCK = "io.github.cherycontrol.BLE_KEY_UNLOCK"
        private const val ACTION_LOCK = "io.github.cherycontrol.BLE_KEY_LOCK"
        private const val ACTION_RECONNECT_NOW = "io.github.cherycontrol.BLE_KEY_RECONNECT_NOW"
        @Volatile var liveAccount: String = ""
            private set
        private var lastAttemptAt = 0L
        private fun pauseKey(account: String, vin: String) =
            "paused_" + AppUpdateProtocol.digest((account+"|"+vin).toByteArray())
        private fun prefs(c: Context) = c.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        fun isPaused(c: Context, account: String, vin: String) =
            prefs(c).getBoolean(pauseKey(account,vin),false)
        fun canRestore(c: Context, account: String, vin: String) = BleRetry.canPrepare(
            account,vin,isAutoReconnectEnabled(c),isPaused(c,account,vin),isRunning,hasPermissions(c))
        private fun pauseAutoConnect(c: Context) {
            if (liveAccount.isNotBlank() && liveVin.isNotBlank())
                prefs(c).edit().putBoolean(pauseKey(liveAccount,liveVin),true).apply()
        }
        fun resumeAutoConnect(c: Context, account: String, vin: String) {
            prefs(c).edit().remove(pauseKey(account,vin)).apply()
        }

        fun hasPermissions(c: Context): Boolean {
            val permissions = if (Build.VERSION.SDK_INT >= 31)
                listOf(android.Manifest.permission.BLUETOOTH_SCAN, android.Manifest.permission.BLUETOOTH_CONNECT)
            else listOf(android.Manifest.permission.ACCESS_FINE_LOCATION)
            return permissions.all { c.checkSelfPermission(it)==android.content.pm.PackageManager.PERMISSION_GRANTED }
        }

        @android.annotation.SuppressLint("MissingPermission")
        fun radioEnabled(c: Context) = hasPermissions(c) && runCatching {
            c.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter?.isEnabled == true
        }.getOrDefault(false)

        fun onAppVisible(c: Context, vin: String) {
            if (isRunning && liveVin==vin && liveReconnectWaiting && radioEnabled(c) &&
                android.os.SystemClock.elapsedRealtime()-lastAttemptAt >= 6_000L) {
                scheduleReconnect(c, 350L)
            }
        }
        private const val PREFS_NAME = "chery_ble_ui_prefs"
        private const val KEY_AUTO_RECONNECT = "auto_reconnect_enabled"

        private val mainHandler = Handler(Looper.getMainLooper())
        private val observers = CopyOnWriteArraySet<StateObserver>()
        @Volatile private var activeService: BleKeyForegroundService? = null
        private var pendingReconnectRunnable: Runnable? = null

        @Volatile var isRunning: Boolean = false
        @Volatile var userStopped: Boolean = false
        @Volatile var liveClient: CheryBleKeyClient? = null
        @Volatile var liveVin: String = ""
        @Volatile var liveCarTitle: String = ""
        @Volatile var liveTitle: String = "蓝牙钥匙待命"
        @Volatile var liveDetail: String = "后台保活中"
        @Volatile var liveStepLinked: Boolean = false
        @Volatile var liveStepSession: Boolean = false
        @Volatile var liveStepVerified: Boolean = false
        @Volatile var liveConnecting: Boolean = false
        @Volatile var livePairingCode: String? = null
        @Volatile var liveReconnectWaiting: Boolean = false
        @Volatile var liveLastControlMsg: String? = null
        @Volatile var sessionGeneration: Long = 0L
        @Volatile private var reconnectAttempt: Int = 0
        @Volatile private var reconnectFactory: ((Context) -> Unit)? = null

        fun registerObserver(observer: StateObserver) {
            observers.add(observer)
        }

        fun isSessionReadyForVin(vin: String): Boolean {
            if (vin.isBlank() || liveVin != vin) return false
            val client = liveClient ?: return false
            return isRunning && (liveStepSession || liveStepVerified || client.sessionVerified)
        }

        fun sendHomeControl(vin: String, actionName: String, callback: (Boolean, String) -> Unit): Boolean {
            if (!isSessionReadyForVin(vin)) return false
            val client = liveClient ?: return false
            val cmd = when (actionName) {
                "LOCK" -> CheryBleKeyClient.ControlCommand.LOCK
                "UNLOCK" -> CheryBleKeyClient.ControlCommand.UNLOCK
                "FIND" -> CheryBleKeyClient.ControlCommand.FIND_CAR
                "START" -> CheryBleKeyClient.ControlCommand.ENGINE_START
                "STOP" -> CheryBleKeyClient.ControlCommand.ENGINE_STOP
                "VENT" -> CheryBleKeyClient.ControlCommand.WINDOW_VENT
                "CLOSE" -> CheryBleKeyClient.ControlCommand.WINDOW_CLOSE
                "TAIL_OPEN" -> CheryBleKeyClient.ControlCommand.TRUNK_OPEN
                else -> return false
            }
            activeService?.acquireBriefWakeLock(12_000L)
            // 必须等车辆回执：只写帧就当成功会掩盖「车辆根本没执行」。
            client.sendControlAwaitReceipt(cmd) { ok, msg ->
                activeService?.releaseWakeLock()
                liveLastControlMsg = if (ok) "✓ $msg" else msg
                if (isRunning) {
                    activeService?.promoteForeground(liveTitle, liveLastControlMsg ?: liveDetail)
                }
                notifyObservers()
                callback(ok, msg)
            }
            return true
        }

        fun unregisterObserver(observer: StateObserver) {
            observers.remove(observer)
        }

        fun notifyObservers() {
            mainHandler.post {
                observers.forEach { runCatching { it.onBleSessionChanged() } }
            }
        }

        fun isAutoReconnectEnabled(context: Context): Boolean =
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_AUTO_RECONNECT, true)

        fun setAutoReconnectEnabled(context: Context, enabled: Boolean) {
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_AUTO_RECONNECT, enabled).apply()
            if (!enabled) {
                if (liveReconnectWaiting || (liveConnecting && liveClient==null)) stopKeepAlive(context)
                else cancelScheduledReconnect()
            }
            notifyObservers()
        }

        fun attachClient(
            vin: String,
            carTitle: String,
            client: CheryBleKeyClient,
            generation: Long,
            account: String,
            onReconnect: ((Context) -> Unit)?
        ) {
            userStopped = false
            cancelScheduledReconnect()
            liveVin = vin
            liveCarTitle = carTitle
            isRunning = true
            liveAccount = account
            lastAttemptAt = android.os.SystemClock.elapsedRealtime()
            liveClient = client
            sessionGeneration = generation
            reconnectFactory = onReconnect
            liveReconnectWaiting = false
            liveLastControlMsg = null
        }

        fun syncState(
            context: Context,
            title: String,
            detail: String,
            linked: Boolean,
            session: Boolean,
            verified: Boolean,
            connecting: Boolean,
            pairingCode: String?,
            reconnectWaiting: Boolean = false
        ) {
            liveTitle = title
            liveDetail = detail
            liveStepLinked = linked
            liveStepSession = session
            liveStepVerified = verified
            liveConnecting = connecting
            livePairingCode = pairingCode
            liveReconnectWaiting = reconnectWaiting
            if (session || verified) {
                reconnectAttempt = 0
                cancelScheduledReconnect()
            }
            if (isRunning) activeService?.refreshNotification()
            notifyObservers()
        }

        private fun showWaitingForRadio(context: Context) {
            syncState(context,"蓝牙已关闭","打开系统蓝牙后自动恢复连接",false,false,false,false,null,true)
        }

        fun handleUnexpectedDisconnect(context: Context, reasonMessage: String, radioOff: Boolean=false) {
            val app = context.applicationContext
            if (userStopped || !isRunning) return
            sessionGeneration++
            val old = liveClient
            liveClient = null
            old?.close()
            cancelScheduledReconnect()
            if (!hasPermissions(app) || !isAutoReconnectEnabled(app) || reconnectFactory == null) {
                stopKeepAlive(app)
                liveTitle = "连接未完成"
                liveDetail = reasonMessage
                return
            }
            if (radioOff || !radioEnabled(app)) {
                showWaitingForRadio(app)
                return
            }
            val delay = BleRetry.delay(reconnectAttempt++,android.os.SystemClock.elapsedRealtime()-lastAttemptAt)
            syncState(app,"等待近车自动重连","靠近车辆后将自动连接 · ${(delay+999)/1000} 秒后重试",
                false,false,false,false,null,true)
            scheduleReconnect(app,delay)
        }

        private fun scheduleReconnect(context: Context, delayMs: Long) {
            cancelScheduledReconnect()
            val app = context.applicationContext
            val runnable = Runnable {
                pendingReconnectRunnable = null
                if (userStopped || !isRunning || !isAutoReconnectEnabled(app)) return@Runnable
                triggerReconnectNow(app)
            }
            pendingReconnectRunnable = runnable
            mainHandler.postDelayed(runnable, delayMs)
        }

        private fun triggerReconnectNow(context: Context) {
            val factory = reconnectFactory ?: return
            if (userStopped || !isRunning || liveConnecting || liveStepSession || !isAutoReconnectEnabled(context)) return
            if (!hasPermissions(context)) return stopKeepAlive(context)
            if (!radioEnabled(context)) return showWaitingForRadio(context)
            cancelScheduledReconnect()
            liveReconnectWaiting = false
            liveConnecting = true
            liveTitle = "正在自动重连车辆"
            liveDetail = "后台保活中，靠近车辆自动恢复连接…"
            activeService?.refreshNotification()
            notifyObservers()
            runCatching { factory(context.applicationContext) }.onFailure {
                handleUnexpectedDisconnect(context.applicationContext, "自动重连准备失败")
            }
        }

        fun cancelScheduledReconnect() {
            pendingReconnectRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingReconnectRunnable = null
        }

        fun startKeepAlive(context: Context) {
            if (activeService!=null) return
            val intent = Intent(context, BleKeyForegroundService::class.java).setAction(ACTION_START)
            try {
                context.startForegroundService(intent)
            } catch (error: Exception) {
                stopKeepAlive(context)
                throw error
            }
        }

        fun stopKeepAlive(context: Context, manual: Boolean = false) {
            if (manual) pauseAutoConnect(context)
            userStopped = true
            val old = liveClient
            clearSession()
            // A delayed onDestroy for this service must not invalidate a new vehicle's attempt.
            activeService = null
            old?.close()
            notifyObservers()
            context.stopService(Intent(context, BleKeyForegroundService::class.java))
        }

        private fun clearSession() {
            sessionGeneration++
            liveAccount = ""
            liveVin = ""
            liveCarTitle = ""
            liveTitle = "已断开"
            liveDetail = "蓝牙钥匙连接已停止"
            cancelScheduledReconnect()
            liveClient = null
            reconnectFactory = null
            reconnectAttempt = 0
            liveStepLinked = false
            liveStepSession = false
            liveStepVerified = false
            liveConnecting = false
            livePairingCode = null
            liveReconnectWaiting = false
            liveLastControlMsg = null
            liveSmoothedRssi = null
            resetProximityTracking()
            isRunning = false
        }

        // ── Proximity RSSI Auto Unlock / Lock ───────────────────────────────────
        private const val KEY_PROXIMITY_ENABLED = "proximity_enabled"
        private const val KEY_PROXIMITY_UNLOCK_RSSI = "proximity_unlock_rssi"
        private const val KEY_PROXIMITY_LOCK_RSSI = "proximity_lock_rssi"

        @Volatile var liveSmoothedRssi: Int? = null
            private set
        @Volatile var liveProximityStatus: String = ""
            private set

        private val rssiWindow = ArrayDeque<Int>()
        private var proximityZone = 0 // 0=unknown, 1=near, 2=far
        private var nearHitCount = 0
        private var farHitCount = 0
        private var lastProximityActionAtMs = 0L
        private var vehicleEngineRunningFromBle = false
        private var lastKnownLocked: Boolean? = null

        fun isProximityEnabled(context: Context): Boolean =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_PROXIMITY_ENABLED, false)

        fun setProximityEnabled(context: Context, enabled: Boolean) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putBoolean(KEY_PROXIMITY_ENABLED, enabled).apply()
            resetProximityTracking()
            notifyObservers()
        }

        fun getProximityUnlockRssi(context: Context): Int =
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getInt(KEY_PROXIMITY_UNLOCK_RSSI, -62).coerceIn(-78, -45)

        fun setProximityUnlockRssi(context: Context, rssi: Int) {
            val clamped = rssi.coerceIn(-78, -45)
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val lock = prefs.getInt(KEY_PROXIMITY_LOCK_RSSI, -80)
            val editor = prefs.edit().putInt(KEY_PROXIMITY_UNLOCK_RSSI, clamped)
            if (lock > clamped - 8) {
                editor.putInt(KEY_PROXIMITY_LOCK_RSSI, (clamped - 8).coerceIn(-95, -68))
            }
            editor.apply()
            notifyObservers()
        }

        fun getProximityLockRssi(context: Context): Int {
            val unlock = getProximityUnlockRssi(context)
            val maxAllowed = minOf(-68, unlock - 8)
            return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getInt(KEY_PROXIMITY_LOCK_RSSI, -80).coerceIn(-95, maxAllowed)
        }

        fun setProximityLockRssi(context: Context, rssi: Int) {
            val unlock = getProximityUnlockRssi(context)
            val maxAllowed = minOf(-68, unlock - 8)
            val clamped = rssi.coerceIn(-95, maxAllowed)
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putInt(KEY_PROXIMITY_LOCK_RSSI, clamped).apply()
            notifyObservers()
        }

        fun calibrateProximityUnlock(context: Context): Int? {
            val current = liveSmoothedRssi ?: return null
            val target = current.coerceIn(-78, -45)
            setProximityUnlockRssi(context, target)
            liveProximityStatus = "已将当前信号 $target dBm 设为靠近解锁阈值"
            notifyObservers()
            return target
        }

        fun calibrateProximityLock(context: Context): Int? {
            val current = liveSmoothedRssi ?: return null
            val maxAllowed = minOf(-68, getProximityUnlockRssi(context) - 8)
            val target = current.coerceIn(-95, maxAllowed)
            setProximityLockRssi(context, target)
            liveProximityStatus = "已将当前信号 $target dBm 设为远离上锁阈值"
            notifyObservers()
            return target
        }

        private fun resetProximityTracking() {
            rssiWindow.clear()
            proximityZone = 0
            nearHitCount = 0
            farHitCount = 0
            lastKnownLocked = null
        }

        fun onVehicleStatusPlaintext(plaintext: ByteArray) {
            if (plaintext.size <= 10) return
            var i = 8
            while (i + 2 <= plaintext.size) {
                val tag = plaintext[i].toInt() and 0xFF
                val len = plaintext[i + 1].toInt() and 0xFF
                i += 2
                if (i + len > plaintext.size) break
                if (tag == 0x50 && len >= 1) {
                    vehicleEngineRunningFromBle = (plaintext[i].toInt() and 0xFF) != 0
                    return
                }
                i += len
            }
        }

        fun onLiveRssi(context: Context, rawRssi: Int) {
            if (rawRssi == 127 || rawRssi >= -10 || rawRssi <= -110) return
            val client = liveClient ?: return
            if (!client.sessionVerified) return

            rssiWindow.addLast(rawRssi)
            while (rssiWindow.size > 3) rssiWindow.removeFirst()
            val avg = rssiWindow.sum() / rssiWindow.size
            liveSmoothedRssi = avg

            if (!isProximityEnabled(context)) {
                notifyObservers()
                return
            }

            val unlockThreshold = getProximityUnlockRssi(context)
            val lockThreshold = getProximityLockRssi(context)
            when {
                avg >= unlockThreshold -> {
                    nearHitCount++
                    farHitCount = 0
                }
                avg <= lockThreshold -> {
                    farHitCount++
                    nearHitCount = 0
                }
                else -> {
                    nearHitCount = 0
                    farHitCount = 0
                    if (proximityZone == 1 && avg <= unlockThreshold - 8) proximityZone = 0
                    else if (proximityZone == 2 && avg >= lockThreshold + 8) proximityZone = 0
                    notifyObservers()
                    return
                }
            }

            val nowMs = android.os.SystemClock.elapsedRealtime()
            if (nowMs - lastProximityActionAtMs < 15_000L) {
                notifyObservers()
                return
            }

            val nowLabel = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.getDefault())
                .format(java.util.Date())
            if (nearHitCount >= 2 && proximityZone != 1) {
                if (lastKnownLocked == false) {
                    proximityZone = 1
                    nearHitCount = 0
                    notifyObservers()
                    return
                }
                proximityZone = 1
                nearHitCount = 0
                lastProximityActionAtMs = nowMs
                liveProximityStatus = "靠近自动解锁（$avg dBm · $nowLabel）"
                activeService?.acquireBriefWakeLock(10_000L)
                client.sendControlAwaitReceipt(CheryBleKeyClient.ControlCommand.UNLOCK) { ok, _ ->
                    if (ok) lastKnownLocked = false
                    activeService?.releaseWakeLock()
                    if (isRunning) activeService?.refreshNotification()
                    notifyObservers()
                }
            } else if (farHitCount >= 3 && proximityZone != 2) {
                if (lastKnownLocked == true) {
                    proximityZone = 2
                    farHitCount = 0
                    notifyObservers()
                    return
                }
                if (vehicleEngineRunningFromBle) {
                    farHitCount = 0
                    liveProximityStatus = "检测到车辆启动中，已跳过远离自动上锁"
                    notifyObservers()
                    return
                }
                proximityZone = 2
                farHitCount = 0
                lastProximityActionAtMs = nowMs
                liveProximityStatus = "远离自动上锁（$avg dBm · $nowLabel）"
                activeService?.acquireBriefWakeLock(10_000L)
                client.sendControlAwaitReceipt(CheryBleKeyClient.ControlCommand.LOCK) { ok, _ ->
                    if (ok) lastKnownLocked = true
                    activeService?.releaseWakeLock()
                    if (isRunning) activeService?.refreshNotification()
                    notifyObservers()
                }
            }
            notifyObservers()
        }
    }
}

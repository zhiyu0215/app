@file:Suppress("MissingPermission", "DEPRECATION")
package cn.wfsever.chery.blekey

import android.Manifest
import android.bluetooth.*
import android.bluetooth.le.*
import android.content.Context
import android.content.pm.PackageManager
import android.os.*
import cn.wfsever.chery.blekey.protocol.*
import cn.wfsever.chery.blekey.provisioning.AuthorizationGate
import cn.wfsever.chery.blekey.storage.VerifiedSessionMaterial
import cn.wfsever.chery.blekey.transport.Advertisement
import cn.wfsever.chery.blekey.transport.SerialWriteQueue
import cn.wfsever.chery.blekey.transport.StatusNotificationBuffer
import cn.wfsever.chery.blekey.transport.TransmissionLimits
import cn.wfsever.chery.blekey.transport.ScanSelectionWindow
import java.io.Closeable
import java.util.UUID

/** Explicit foreground connection. No foreground service, automatic background scanning or controls. */
class CheryBleKeyClient(
    context: Context,
    private val gate: AuthorizationGate,
    private val listener: Listener,
    val diagnostics: DiagnosticLog = DiagnosticLog()
) : Closeable {
    interface Listener {
        fun onState(state: State, message: String) {}
        /** For display only; let the user complete the Android system pairing UI. Null clears it. */
        fun onPairingCode(code: String?) {}
        fun onIdentityResult(confirmed: Boolean, result: Int, reason: Int) {}
        /** Authenticated plaintext, with no claim of freshness or physical access. Do not log it. */
        fun onAuthenticatedStatus(plaintext: ByteArray) {}
        /** Live connected RSSI reading in dBm. */
        fun onRssiUpdated(rssi: Int) {}
    }
    enum class ControlCommand(val title: String, val tlvHex: String) {
        UNLOCK("解锁", "0103010101"),
        LOCK("上锁", "0103010100"),
        TRUNK_OPEN("开尾门", "0803010101"),
        FIND_CAR("寻车", "0203010101"),
        ENGINE_START("启动 15分", "060601010103010F"),
        ENGINE_STOP("熄火", "0606010100030105"),
        WINDOW_VENT("车窗通风", "0406010101030101"),
        WINDOW_CLOSE("关车窗", "0406010100030100")
    }

    enum class State {
        IDLE, SCANNING, CONNECTING, DISCOVERING, SUBSCRIBING, AUTHENTICATING,
        SESSION_ESTABLISHED, IDENTITY_PENDING, IDENTITY_CONFIRMED, AUTHENTICATED_STATUS,
        PAIRING_REQUIRED, FAILED, STOPPED
    }
    private val app = context.applicationContext
    private val thread = HandlerThread("CheryBleKey").apply { start() }
    private val worker = Handler(thread.looper)
    private val ui = Handler(Looper.getMainLooper())
    private val manager get() = app.getSystemService(BluetoothManager::class.java)
    private val writes = SerialWriteQueue()
    private val statusBuffer = StatusNotificationBuffer()
    private val selection = ScanSelectionWindow()
    private var generation = 0L
    private var linkEpoch = 0L
    @Volatile private var closed = false
    private var active = false
    private var target: VehicleTarget? = null
    private var material: SessionMaterial? = null
    private var identityPayload: ByteArray? = null
    private var identitySent = false
    private var identityConfirmed = false
    private var paired = false
    private var continuationUsed = false
    private var continuationPending = false
    private var pairingRequested = false
    private var pairingCode: String? = null
    private var lastWrittenCode: String? = null
    private var pairingWrites = 0
    private var candidate: BluetoothDevice? = null
    private var candidateAddress: String? = null
    private var targetFoundLogged = false
    private var gatt: BluetoothGatt? = null
    private var tx: BluetoothGattCharacteristic? = null
    private var rx: BluetoothGattCharacteristic? = null
    private var engine: ProtocolEngine? = null
    private var scanner: BluetoothLeScanner? = null
    private var scanCallback: ScanCallback? = null
    private var monitorMillis = 240_000L
    private var sessionOpenedAt = 0L
    private var identityReadyAfter = Long.MAX_VALUE
    private var mtu = 23
    private var minimumMtu = 23
    private var engineStarted = false
    private var subscriptionsReady = false
    private var subscriptionPending = 0
    private var gattRetryCount = 0
    @Volatile var sessionVerified: Boolean = false
        private set
    private val side = uuid("FFE1")
    private val response = uuid("FFF2")
    private val transmit = uuid("FFF1")
    private val cccd = uuid("2902")

    /**
     * Material must have been unwrapped for THIS Android identity, account and VIN.
     * Optional account payload must come from the current account's explicit DTSP role/context.
     * The method copies its input before returning. It never registers or downloads a key.
     */
    fun connect(target: VehicleTarget, material: VerifiedSessionMaterial,
                accountIdentity: AccountIdentityContext? = null, monitorMillis: Long = 240_000L) {
        check(!closed) { "Client closed" }
        target.validated()
        require(target.vin == material.vin) { "Material belongs to another vehicle" }
        require(monitorMillis == 0L || monitorMillis in 10_000..900_000) { "Monitor window out of range" }
        val identity = accountIdentity?.payload(target.vin,material.accountPhone,material.targetDeviceId)
        val root = material.rootKey
        val body = material.authorizationPayload
        val requiredMtu = TransmissionLimits.minimumMtu(body.size)
        val copy = try { SessionMaterial(root,body) } finally { root.fill(0); body.fill(0) }
        worker.post {
            if (closed) return@post
            teardown()
            generation++
            active = true
            this.target = target; this.material = copy; identityPayload = identity
            this.minimumMtu = requiredMtu
            this.monitorMillis = monitorMillis
            identitySent = false; identityConfirmed = false; paired = false; continuationUsed = false; continuationPending = false
            pairingRequested = false; pairingCode = null; pairingWrites = 0; lastWrittenCode = null
            candidate = null; candidateAddress = null; targetFoundLogged = false
            gattRetryCount = 0; sessionVerified = false
            if (!checkBluetooth()) return@post
            if (!authorized("connect",target.vin)) return@post
            startScan(generation)
        }
    }

    fun stop() { if (!closed) worker.post {
        generation++; teardown(); emit(State.STOPPED,"连接已停止。",DiagnosticLog.Event.STOPPED)
    } }

    private data class PendingControl(val title: String, val callback: (Boolean, String) -> Unit)
    private var pendingControl: PendingControl? = null
    private val IDENTITY_WAIT_MILLIS = 2_400L
    private val IDENTITY_POLL_MILLIS = 400L

    private fun finishControl(outcome: Outcome, reason: Int = 0) {
        val pending = pendingControl ?: return
        pendingControl = null
        val detail = when (outcome) {
            Outcome.CONFIRMED -> "车辆已确认"
            Outcome.PENDING -> "车辆处理中，请稍后刷新车况"
            Outcome.REJECTED -> "车辆拒绝执行" + when (reason) {
                0 -> "（车辆条件不满足）"
                1 -> "（控制器反馈失败）"
                2 -> "（车辆已通电）"
                3 -> "（车辆正在行驶）"
                4 -> "（车辆已通电并闭锁）"
                else -> "（原因码 $reason）"
            }
            else -> "未收到有效回执，请确认车辆状态"
        }
        ui.post { pending.callback(outcome == Outcome.CONFIRMED, "蓝牙「${pending.title}」$detail") }
        diagnostics.record(
            when (outcome) {
                Outcome.CONFIRMED -> DiagnosticLog.Event.CONTROL_CONFIRMED
                Outcome.REJECTED -> DiagnosticLog.Event.CONTROL_REJECTED
                else -> DiagnosticLog.Event.CONTROL_UNCONFIRMED
            },
            reason.takeIf { it != 0 }
        )
    }

    fun sendControl(command: ControlCommand, callback: (Boolean, String) -> Unit) =
        submitControl(command, false, callback)

    fun sendControlAwaitReceipt(command: ControlCommand, callback: (Boolean, String) -> Unit) =
        submitControl(command, true, callback)

    private fun submitControl(command: ControlCommand, waitForReceipt: Boolean, callback: (Boolean, String) -> Unit, waitedForIdentity: Long = 0L) {
        if (closed) { ui.post { callback(false, "蓝牙连接已关闭。") }; return }
        worker.post {
            val currentEngine = engine
            val awaitingIdentity = waitForReceipt && !identityConfirmed
            val usable = currentEngine != null && (currentEngine.state == EngineState.VERIFIED ||
                (awaitingIdentity && currentEngine.state == EngineState.ACCOUNT_PENDING))
            if (!active || gatt == null || !usable) {
                ui.post { callback(false, "请先建立蓝牙加密会话后再控车。") }
                return@post
            }
            if (awaitingIdentity) {
                // 车辆确认本机身份之前，控车帧会被静默丢弃（App 却以为发出去了）。
                // 这里先催一次身份消息，再最多等 2.4 秒，让指令与身份确认的时序对上。
                if (!identitySent) sendIdentityIfReady()
                if (waitedForIdentity < IDENTITY_WAIT_MILLIS) {
                    val round = generation
                    worker.postDelayed({
                        if (generation == round) submitControl(command, true, callback, waitedForIdentity + IDENTITY_POLL_MILLIS)
                        else ui.post { callback(false, "蓝牙连接已变化，请重新发起操作。") }
                    }, IDENTITY_POLL_MILLIS)
                    return@post
                }
            }
            val ready = engine
            if (ready == null || ready.state != EngineState.VERIFIED) {
                ui.post { callback(false, "车辆尚未完成身份确认，请稍后重试。") }
                return@post
            }
            if (!writes.isIdle) {
                ui.post { callback(false, "上一条蓝牙指令正在发送，请稍候。") }
                return@post
            }
            if (!authorized("ble-control", target?.vin)) {
                ui.post { callback(false, "当前操作未通过授权检查。") }
                return@post
            }
            try {
                val payload = hexBytes(command.tlvHex)
                val now = SystemClock.elapsedRealtime()
                if (waitForReceipt) {
                    // 先登记等待，再写入；否则回执可能早于登记到达而被丢掉。
                    pendingControl = PendingControl(command.title, callback)
                    val update = try { ready.sendControlAwaitReceipt(payload, now) }
                    catch (e: Exception) { pendingControl = null; throw e }
                    diagnostics.record(DiagnosticLog.Event.CONTROL_SENT)
                    apply(update)
                } else {
                    apply(ready.sendControlCommand(payload, now))
                    ui.post { callback(true, "蓝牙「${command.title}」指令已发送") }
                }
            } catch (_: Exception) {
                if (pendingControl != null) fail("蓝牙指令结果未确认", DiagnosticLog.Event.WRITE_FAILED)
                else ui.post { callback(false, "蓝牙「${command.title}」发送失败，请检查车辆状态。") }
            }
        }
    }

    private fun checkBluetooth(): Boolean {
        val permissions = if (Build.VERSION.SDK_INT >= 31)
            listOf(Manifest.permission.BLUETOOTH_SCAN,Manifest.permission.BLUETOOTH_CONNECT)
        else listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (permissions.any { app.checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }) {
            fail("请先授予蓝牙扫描和连接权限。",DiagnosticLog.Event.PERMISSION_MISSING); return false
        }
        if (manager?.adapter?.isEnabled != true) {
            fail("蓝牙不可用，请打开蓝牙后重试。",DiagnosticLog.Event.BLUETOOTH_UNAVAILABLE); return false
        }
        return true
    }
    private fun authorized(operation: String, vin: String?): Boolean = try {
        gate.requireAccess(operation,vin); true
    } catch (_: Exception) {
        fail("当前操作未通过接入方授权检查。",DiagnosticLog.Event.ACCESS_DENIED); false
    }

    private fun startScan(round: Long) {
        selection.begin(round)
        emit(State.SCANNING,"正在扫描本车广播，请靠近车辆。",DiagnosticLog.Event.SCAN_STARTED)
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                worker.post { if (isCurrent(round)) absorb(result) }
            }
            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach { onScanResult(0,it) }
            }
            override fun onScanFailed(errorCode: Int) { worker.post {
                if (isCurrent(round)) fail("蓝牙扫描失败，请稍后重试。",DiagnosticLog.Event.SCAN_FAILED)
            } }
        }
        scanCallback = callback
        try {
            scanner = manager?.adapter?.bluetoothLeScanner
            // Android suspends unfiltered scans while the screen is off. Filter on the
            // verified vehicle name, keeping the existing in-process match checks.
            val interactive = app.getSystemService(PowerManager::class.java)?.isInteractive != false
            val filters = if (interactive) emptyList() else {
                val name = checkNotNull(target).advertisedName
                listOf(name, name.lowercase(java.util.Locale.ROOT)).distinct().map {
                    ScanFilter.Builder().setDeviceName(it).build()
                }
            }
            checkNotNull(scanner).startScan(filters,ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).setReportDelay(0).build(),callback)
        } catch (_: Exception) { fail("无法开始扫描，请检查系统蓝牙权限。",DiagnosticLog.Event.SCAN_FAILED); return }
        // Preserve current advertisements for pairing refresh. No service filter: cars may omit FFF0 in AD.
        worker.postDelayed({ if (isCurrent(round) && selection.maySelect(round) && !continuationPending && gatt == null && candidate != null && pairingCode != null) connectCandidate(round) },2500)
        // If the vehicle broadcast matched by name but carries no 0xFF pairing seed (e.g. already bonded or idle adv),
        // proceed to GATT connect after a short grace window while keeping the scan active for any late pairing seed.
        worker.postDelayed({ if (isCurrent(round) && selection.maySelect(round) && !continuationPending && gatt == null && candidate != null) connectCandidate(round) },5000)
        worker.postDelayed({
            if (!isCurrent(round) || !selection.maySelect(round) || continuationPending || paired || gatt != null) return@postDelayed
            if (candidate == null) {
                fail("没有收到本车蓝牙广播。请靠近车辆，断开官方 App 或其他手机的蓝牙连接后重试。",DiagnosticLog.Event.TIMEOUT)
            } else connectCandidate(round)
        },12_000)
        worker.postDelayed({ if (isCurrent(round)) stopScan() },120_000)
    }

    private fun fallbackManufacturerPayload(record: ScanRecord): ByteArray? {
        val sparse = record.manufacturerSpecificData ?: return null
        if (sparse.size() != 1) return null
        val companyId = sparse.keyAt(0)
        val payload = sparse.valueAt(0) ?: return null
        return byteArrayOf((companyId and 0xff).toByte(), ((companyId ushr 8) and 0xff).toByte()) + payload
    }

    private fun absorb(result: ScanResult) {
        val current = target ?: return
        val record = result.scanRecord ?: return
        val deviceName = (record.deviceName ?: try { result.device.name } catch (_: SecurityException) { null })?.uppercase(java.util.Locale.ROOT)
        if (deviceName != current.advertisedName) return
        val address = result.device.address
        if (candidateAddress != null && address != candidateAddress) {
            fail("发现多个同名设备，已停止连接。请重新核对本车资料。",DiagnosticLog.Event.SCAN_FAILED); return
        }
        candidate = result.device; candidateAddress = address
        val manufacturer = Advertisement.manufacturerPayload(record.bytes) ?: fallbackManufacturerPayload(record)
        if (!targetFoundLogged) {
            targetFoundLogged = true
            diagnostics.record(DiagnosticLog.Event.TARGET_FOUND, manufacturer?.size ?: 0)
        }
        val isAllZeroNonce = manufacturer != null && manufacturer.size >= 4 &&
            manufacturer[0] == 0.toByte() && manufacturer[1] == 0.toByte() &&
            manufacturer[2] == 0.toByte() && manufacturer[3] == 0.toByte()
        val code = if (isAllZeroNonce) null else try { manufacturer?.let { PairCode.calculate(it,current) } } catch (_: Exception) { null }
        if (code == null) {
            if (!paired && pairingCode != null) {
                pairingCode = null
                displayCode(null)
                diagnostics.record(DiagnosticLog.Event.PAIRING_CODE_CLEARED)
            }
            return
        }
        if (paired) return
        if (pairingCode != code) {
            pairingCode = code
            displayCode(code)
            diagnostics.record(DiagnosticLog.Event.PAIRING_CODE_READY)
            // Updated seeds replace prior codes. Never send a code before the car requests one.
            if (pairingRequested) flushPairingCode()
        }
    }

    private fun connectCandidate(round: Long) {
        if (!isCurrent(round) || gatt != null || continuationPending) return
        val device = candidate ?: return
        if (!authorized("connect-gatt",target?.vin)) return
        selection.connectionStarted(round)
        emit(State.CONNECTING,"正在连接车辆。",DiagnosticLog.Event.CONNECTING)
        val callback = callback(round)
        try { gatt = device.connectGatt(app,false,callback,BluetoothDevice.TRANSPORT_LE,BluetoothDevice.PHY_LE_1M_MASK,worker) }
        catch (_: Exception) { fail("无法连接车辆。",DiagnosticLog.Event.DISCONNECTED); return }
        val current = gatt
        worker.postDelayed({ if (isCurrent(round) && gatt === current && engine == null && tx == null) fail("连接或服务发现超时。",DiagnosticLog.Event.TIMEOUT) },20_000)
    }

    private fun callback(round: Long) = object : BluetoothGattCallback() {
        private fun run(current: BluetoothGatt, block: () -> Unit) {
            worker.post { if (isCurrent(round) && gatt === current) {
                try { block() } catch (_: Exception) { fail("蓝牙处理失败，请导出连接记录。",DiagnosticLog.Event.PROTOCOL_FAILED) }
            } }
        }
        override fun onConnectionStateChange(current: BluetoothGatt, status: Int, newState: Int) = run(current) {
            if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                if (paired && !identitySent && !continuationUsed) {
                    continuationUsed = true
                    continuationPending = true
                    resetLink()
                    diagnostics.record(DiagnosticLog.Event.PAIRING_CONTINUATION)
                    worker.postDelayed({ if (isCurrent(round)) { continuationPending = false; connectCandidate(round) } },3000)
                } else if (!engineStarted && !identitySent && gattRetryCount < 1 && candidate != null) {
                    gattRetryCount++
                    resetLink()
                    emit(State.CONNECTING,"蓝牙链路波动，正在自动重试连接…",DiagnosticLog.Event.CONNECTING)
                    worker.postDelayed({ if (isCurrent(round)) connectCandidate(round) },900)
                } else fail(if (identitySent && !identityConfirmed)
                    "连接已断开，身份消息结果未知；本轮不会自动重发。" else "连接已断开。",DiagnosticLog.Event.DISCONNECTED)
            } else if (status != BluetoothGatt.GATT_SUCCESS) {
                if (!engineStarted && !identitySent && gattRetryCount < 1 && candidate != null) {
                    gattRetryCount++
                    resetLink()
                    emit(State.CONNECTING,"蓝牙连接状态异常（$status），正在重试…",DiagnosticLog.Event.CONNECTING)
                    worker.postDelayed({ if (isCurrent(round)) connectCandidate(round) },900)
                } else fail("车辆蓝牙连接失败。",DiagnosticLog.Event.DISCONNECTED)
            } else if (newState == BluetoothProfile.STATE_CONNECTED) {
                runCatching { current.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }
                emit(State.DISCOVERING,"已连接蓝牙，正在发现服务。",DiagnosticLog.Event.GATT_CONNECTED)
                if (!current.discoverServices()) fail("无法开始服务发现。",DiagnosticLog.Event.PROTOCOL_FAILED)
            }
        }
        override fun onServicesDiscovered(current: BluetoothGatt, status: Int) = run(current) {
            if (status != BluetoothGatt.GATT_SUCCESS) { fail("未能发现车辆服务。",DiagnosticLog.Event.PROTOCOL_FAILED); return@run }
            val all = current.services.flatMap { it.characteristics }
            fun unique(id: UUID): BluetoothGattCharacteristic? = all.filter { it.uuid == id }.singleOrNull()
            tx = unique(transmit); rx = unique(response)
            if (tx == null || rx == null || tx!!.properties and BluetoothGattCharacteristic.PROPERTY_WRITE == 0) {
                fail("车辆服务与当前协议不符。",DiagnosticLog.Event.PROTOCOL_FAILED); return@run
            }
            val channels = listOfNotNull(unique(side),rx)
            emit(State.SUBSCRIBING,"正在订阅车辆通知。",DiagnosticLog.Event.SERVICES_READY)
            subscriptionPending = channels.size
            channels.forEach { ch ->
                if (ch.properties and (BluetoothGattCharacteristic.PROPERTY_NOTIFY or BluetoothGattCharacteristic.PROPERTY_INDICATE) == 0 || !current.setCharacteristicNotification(ch,true)) {
                    fail("车辆通知通道不可用。",DiagnosticLog.Event.PROTOCOL_FAILED); return@run
                }
                val descriptor = ch.getDescriptor(cccd)
                if (descriptor == null) { fail("车辆通知配置缺失。",DiagnosticLog.Event.PROTOCOL_FAILED); return@run }
                val value = if (ch.properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                writes.enqueue("cccd:${ch.uuid}",value)
            }
            pump()
        }
        override fun onDescriptorWrite(current: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) = run(current) {
            val activeWrite = writes.active ?: return@run
            if (activeWrite.kind != "cccd:${descriptor.characteristic.uuid}") return@run
            writes.complete(activeWrite.id,status == BluetoothGatt.GATT_SUCCESS)
            if (status != BluetoothGatt.GATT_SUCCESS) { fail("订阅需要系统配对或未获允许，请完成配对后重试。",DiagnosticLog.Event.WRITE_FAILED); return@run }
            subscriptionPending--
            pump()
            if (subscriptionPending == 0) {
                subscriptionsReady = true
                diagnostics.record(DiagnosticLog.Event.NOTIFICATIONS_READY)
                // Negotiate before engine construction. Some material lengths cannot fit 15 fragments at MTU23.
                if (!current.requestMtu(185)) startEngine(round)
                worker.postDelayed({ if (isCurrent(round) && gatt === current) startEngine(round) },3000)
            }
        }
        override fun onMtuChanged(current: BluetoothGatt, value: Int, status: Int) = run(current) {
            if (status == BluetoothGatt.GATT_SUCCESS && !engineStarted) mtu = value.coerceIn(23,517)
            startEngine(round)
        }
        override fun onCharacteristicWrite(current: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) = run(current) {
            val activeWrite = writes.active ?: return@run
            if (characteristic.uuid != transmit || activeWrite.kind.startsWith("cccd:")) return@run
            writes.complete(activeWrite.id,status == BluetoothGatt.GATT_SUCCESS)
            if (status != BluetoothGatt.GATT_SUCCESS) { fail("车辆写入未获确认，请检查系统配对。",DiagnosticLog.Event.WRITE_FAILED); return@run }
            pump()
        }
        override fun onCharacteristicChanged(current: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33) handle(current,characteristic.uuid,characteristic.value?.clone() ?: return)
        }
        override fun onCharacteristicChanged(current: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) = handle(current,characteristic.uuid,value.clone())
        override fun onReadRemoteRssi(current: BluetoothGatt, rssi: Int, status: Int) = run(current) {
            if (status == BluetoothGatt.GATT_SUCCESS && sessionVerified) {
                ui.post { listener.onRssiUpdated(rssi) }
            }
        }
        private fun handle(current: BluetoothGatt, id: UUID, data: ByteArray) = run(current) {
            if (id == side) handlePairing(data)
            else if (id == response) {
                if (!statusBuffer.hasPending && data.size < 6) handlePairing(data)
                else if (engineStarted) {
                    try {
                        val packets = if (engine!!.isExpectedResponse(data)) listOf(data)
                            else if (statusBuffer.hasPending || data.firstOrNull() == 0x10.toByte()) statusBuffer.append(data)
                            else listOf(data)
                        packets.forEach { packet -> if (active) apply(engine!!.receive(packet,SystemClock.elapsedRealtime())) }
                    } catch (_: Exception) { fail("车辆协议校验未通过，已停止本次连接。",DiagnosticLog.Event.PROTOCOL_FAILED) }
                }
            }
        }
    }

    private fun startEngine(round: Long) {
        if (!isCurrent(round) || engineStarted || !subscriptionsReady || subscriptionPending != 0 || gatt == null || tx == null) return
        if (mtu < minimumMtu) { fail("车辆未协商到足够的蓝牙传输长度，请重新连接。",DiagnosticLog.Event.PROTOCOL_FAILED); return }
        engineStarted = true
        try {
            engine = ProtocolEngine(checkNotNull(target),checkNotNull(material),mtu,accountTimeoutMillis = 15_000)
            apply(engine!!.start(SystemClock.elapsedRealtime()))
            tick(round,linkEpoch)
        } catch (_: Exception) { fail("无法建立协议会话。",DiagnosticLog.Event.PROTOCOL_FAILED) }
    }
    private fun apply(update: EngineUpdate) {
        update.outbound.forEach { writes.enqueue("protocol",it) }
        update.events.forEach { event -> when (event) {
            is ProtocolEvent.Phase -> when (event.state) {
                EngineState.CAPABILITY -> emit(State.AUTHENTICATING,"正在查询车辆协议。",DiagnosticLog.Event.CAPABILITY)
                EngineState.AUTHENTICATION -> emit(State.AUTHENTICATING,"正在认证本机钥匙。",DiagnosticLog.Event.AUTHENTICATION)
                EngineState.SESSION -> emit(State.AUTHENTICATING,"正在建立加密会话。",DiagnosticLog.Event.SESSION)
                else -> Unit
            }
            ProtocolEvent.SessionVerified -> {
                sessionVerified = true
                gattRetryCount = 0
                sessionOpenedAt = SystemClock.elapsedRealtime()
                identityReadyAfter = sessionOpenedAt + 2000
                emit(State.SESSION_ESTABLISHED,"加密会话已建立；车辆是否允许开门仍需确认。",DiagnosticLog.Event.CRYPTO_SESSION_VERIFIED)
                flushPairingCode()
                val round = generation
                val link = linkEpoch
                worker.postDelayed({ if (isCurrent(round) && linkEpoch == link) sendIdentityIfReady() },2150)
            }
            is ProtocolEvent.ControlReceipt -> finishControl(event.outcome, event.reason)
            is ProtocolEvent.AccountReceipt -> {
                if (!event.reply.duplicate) {
                    identityConfirmed = event.reply.outcome == Outcome.CONFIRMED
                    val confirmed = identityConfirmed
                    ui.post { listener.onIdentityResult(confirmed,event.reply.result,event.reply.reason) }
                    if (confirmed) emit(State.IDENTITY_CONFIRMED,"车辆已确认本机身份，等待车辆状态。",DiagnosticLog.Event.IDENTITY_CONFIRMED)
                    else if (event.reply.outcome == Outcome.REJECTED) fail("车辆未接受本机身份，请导出连接记录。",DiagnosticLog.Event.IDENTITY_REJECTED)
                }
            }
            is ProtocolEvent.Status -> {
                diagnostics.record(DiagnosticLog.Event.VERIFIED_STATUS)
                val bytes = event.payload.clone()
                ui.post { listener.onAuthenticatedStatus(bytes) }
                emit(State.AUTHENTICATED_STATUS,"已收到通过完整性校验的车辆状态；实车开门请现场确认。",null)
            }
            ProtocolEvent.Ignored -> Unit
        } }
        pump()
    }
    private fun handlePairing(data: ByteArray) {
        if (data.size != 1) return
        val status = data[0].toInt() and 255
        when {
            status == 0x81 -> {
                paired = true; pairingCode = null; displayCode(null)
                diagnostics.record(DiagnosticLog.Event.VEHICLE_PAIRED)
                stopScan()
                val round = generation
                val link = linkEpoch
                worker.postDelayed({ if (isCurrent(round) && linkEpoch == link) sendIdentityIfReady() },1000)
            }
            status and 0xf0 == 0x40 -> {
                pairingRequested = true
                val msg = if (pairingCode != null) "请使用页面当前六位码，完成系统蓝牙配对。" else "车辆请求配对，正在等待本车配对广播…"
                emit(State.PAIRING_REQUIRED,msg,DiagnosticLog.Event.PAIRING_REQUESTED)
                flushPairingCode()
            }
            status and 0xf0 == 0x20 -> fail("车辆未通过本次配对，请重新连接。",DiagnosticLog.Event.PAIRING_FAILED)
        }
    }
    private fun sendIdentityIfReady() {
        val bytes = identityPayload ?: return
        if (SystemClock.elapsedRealtime() < identityReadyAfter || identitySent || !writes.isIdle || (pairingRequested && !paired) || engine?.state != EngineState.VERIFIED) return
        if (!authorized("account-identity",target?.vin)) return
        // Mark before first write: uncertain business operations must never replay on a reconnect.
        identitySent = true
        emit(State.IDENTITY_PENDING,"身份已发送，正在等待车辆确认。",DiagnosticLog.Event.IDENTITY_SENT)
        try { apply(engine!!.sendAccountIdentity(bytes,SystemClock.elapsedRealtime())) }
        catch (_: Exception) { fail("身份消息未能完成，本轮不会自动重发。",DiagnosticLog.Event.PROTOCOL_FAILED) }
    }
    private fun flushPairingCode() {
        if (!pairingRequested || paired || !writes.isIdle || engine?.state !in listOf(EngineState.VERIFIED,EngineState.ACCOUNT_PENDING)) return
        val code = pairingCode ?: return
        if (code == lastWrittenCode || pairingWrites >= 3) return
        lastWrittenCode = code; pairingWrites++
        writes.enqueue("pairing",PairCode.littleEndianBytes(code)); pump()
    }
    private fun pump() {
        val current = gatt ?: return
        val ticket = writes.begin() ?: run {
            if (writes.isIdle) {
                engine?.outboundAcknowledged(SystemClock.elapsedRealtime())
                flushPairingCode()
                sendIdentityIfReady()
            }
            return
        }
        val started = try {
            if (ticket.kind.startsWith("cccd:")) {
                val id = UUID.fromString(ticket.kind.substringAfter(':'))
                val descriptor = current.services.flatMap { it.characteristics }.firstOrNull { it.uuid == id }?.getDescriptor(cccd)
                    ?: throw IllegalStateException()
                if (Build.VERSION.SDK_INT >= 33) current.writeDescriptor(descriptor,ticket.value) == BluetoothStatusCodes.SUCCESS
                else { descriptor.value = ticket.value; current.writeDescriptor(descriptor) }
            } else {
                val ch = tx ?: throw IllegalStateException()
                if (Build.VERSION.SDK_INT >= 33) current.writeCharacteristic(ch,ticket.value,BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) == BluetoothStatusCodes.SUCCESS
                else { ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT; ch.value = ticket.value; current.writeCharacteristic(ch) }
            }
        } catch (_: Exception) { false }
        if (!started) { writes.complete(ticket.id,false); fail("车辆写入未能开始。",DiagnosticLog.Event.WRITE_FAILED); return }
        val round = generation
        worker.postDelayed({
            if (isCurrent(round) && gatt === current && writes.expire(ticket.id)) fail("车辆写入等待超时，已停止后续发送。",DiagnosticLog.Event.TIMEOUT)
        },if (!paired || ticket.kind == "pairing") 120_000 else 15_000)
    }
    private fun tick(round: Long, link: Long) {
        if (!isCurrent(round) || linkEpoch != link) return
        val now = SystemClock.elapsedRealtime()
        try { engine?.tick(now)?.let { apply(it) } }
        catch (_: Exception) { fail("车辆响应超时，已停止本次连接。",DiagnosticLog.Event.TIMEOUT); return }
        if (sessionVerified && !identitySent) sendIdentityIfReady()
        if (sessionVerified && writes.isIdle) {
            try { gatt?.readRemoteRssi() } catch (_: Exception) { }
        }
        if (monitorMillis > 0L && sessionOpenedAt > 0 && now - sessionOpenedAt >= monitorMillis) {
            teardown(); emit(State.STOPPED,"本次连接观察已结束。",DiagnosticLog.Event.STOPPED); return
        }
        worker.postDelayed({ tick(round,link) },1000)
    }
    private fun resetLink() {
        finishControl(Outcome.UNKNOWN)
        linkEpoch++
        sessionVerified = false
        engine?.cancel(); engine = null; engineStarted = false; sessionOpenedAt = 0
        identityReadyAfter = Long.MAX_VALUE
        statusBuffer.reset()
        writes.reset(); tx = null; rx = null; subscriptionPending = 0; subscriptionsReady = false; mtu = 23
        val old = gatt; gatt = null
        try { old?.disconnect(); old?.close() } catch (_: Exception) { }
    }
    private fun stopScan() {
        selection.cancel()
        try { scanCallback?.let { scanner?.stopScan(it) } } catch (_: Exception) { }
        scanner = null; scanCallback = null
    }
    private fun teardown() {
        active = false
        stopScan(); resetLink(); pairingCode = null; displayCode(null)
        material?.destroy(); material = null
        identityPayload?.fill(0); identityPayload = null
    }
    private fun fail(message: String, event: DiagnosticLog.Event) {
        teardown(); emit(State.FAILED,message,event)
    }
    private fun emit(state: State, message: String, event: DiagnosticLog.Event?) {
        event?.let { diagnostics.record(it) }
        ui.post { listener.onState(state,message) }
    }
    private fun displayCode(code: String?) { ui.post { listener.onPairingCode(code) } }
    private fun isCurrent(round: Long) = !closed && active && generation == round
    override fun close() {
        if (closed) return
        closed = true
        worker.post { generation++; teardown(); thread.quitSafely() }
    }
    private fun uuid(short: String): UUID = UUID.fromString("0000${short.lowercase()}-0000-1000-8000-00805f9b34fb")
}

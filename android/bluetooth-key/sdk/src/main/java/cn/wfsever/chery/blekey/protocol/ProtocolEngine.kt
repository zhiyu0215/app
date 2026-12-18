package cn.wfsever.chery.blekey.protocol

/**
 * Ported from our build265 SelfKeyChannel capability/auth/session flow and IngeekSessionDerivation.
 * Session verification additionally checks all 32 binding/nonce bytes, following native-derived verifier.
 * Capability stage FA/FB is only a phase gate. Cryptographic session and account acceptance are separate.
 * Status MAC authenticates bytes but legacy fixed-counter traffic cannot establish freshness.
 * No automatic login54, provisioning, vehicle commands, background lifecycle, or transport implementation.
 */

import java.security.MessageDigest
import java.security.SecureRandom
/** Caller-provisioned classic root key and complete authorized type02 body; never logged. */
class SessionMaterial(rootKey:ByteArray,authorizationPayload:ByteArray) {
    internal val rootKey=rootKey.copyOf()
    internal val authorizationPayload=authorizationPayload.copyOf()
    init {
        ensure(rootKey.size==16 || rootKey.size==32,"Invalid root key")
        ensure(authorizationPayload.size in 1..508,"Invalid authorization payload")
    }
    internal var destroyed = false
        private set
    /** Best-effort heap erasure; JCA/provider temporary copies are outside this object. */
    fun destroy() {
        rootKey.fill(0)
        authorizationPayload.fill(0)
        destroyed = true
    }
    override fun toString()="SessionMaterial([redacted])"
}
enum class EngineState {
    IDLE,CAPABILITY,AUTHENTICATION,SESSION,VERIFIED,ACCOUNT_PENDING,CONTROL_PENDING,CLOSED,FAILED
}
sealed class ProtocolEvent {
    data class Phase(val state:EngineState):ProtocolEvent()
    object SessionVerified:ProtocolEvent()
    data class ControlReceipt(val outcome: Outcome, val reason: Int): ProtocolEvent()
    data class AccountReceipt(val reply:PostAuthReply):ProtocolEvent()
    /** Only authenticated plaintext. This does not imply command or account success. */
    data class Status(val messageType:Int,val payload:ByteArray,val counterOffset:Int,val freshnessUnknown:Boolean=true):ProtocolEvent()
    object Ignored:ProtocolEvent()
}
data class EngineUpdate(val outbound:List<ByteArray> = emptyList(),val events:List<ProtocolEvent> = emptyList())
/** Single serialized connection only. Caller owns GATT/bond/UI/timers. No retries or vehicle controls. */
class ProtocolEngine(val target:VehicleTarget,private val material:SessionMaterial,private val mtu:Int=23,private val helloTimeoutMillis:Long=120000,private val phaseTimeoutMillis:Long=6000,private val entropy:(Int)->ByteArray={
    n->ByteArray(n).also {
        SecureRandom().nextBytes(it)
    }
},
    private val authenticationTimeoutMillis: Long = phaseTimeoutMillis,
    private val sessionTimeoutMillis: Long = phaseTimeoutMillis,
    private val accountTimeoutMillis: Long = phaseTimeoutMillis
) {
    var state=EngineState.IDLE
    private set
    private var deadline=0L
    private var awaitingWrites = false
    private var responseTimeoutMillis = phaseTimeoutMillis
    private var lastTime=Long.MIN_VALUE
    private val assembler=ResponseAssembler()
    private var challenge:ByteArray?=null
    private var nonce:ByteArray?=null
    private var local:ByteArray?=null
    private var statusReceiver:StatusReceiver?=null
    private var cipher:SessionCipher?=null
    private var receiveCounter:ByteArray?=null
    private var transaction:PostAuthTransaction?=null
    private data class PendingControl(val serial: Int, val action: Int)
    private var pendingControl: PendingControl? = null
    private var nextSerial=3
    init {
        target.validated()
        ensure(!material.destroyed,"Session material destroyed")
        ensure(mtu>9 && helloTimeoutMillis>0 && phaseTimeoutMillis>0 &&
            authenticationTimeoutMillis>0 && sessionTimeoutMillis>0 && accountTimeoutMillis>0,"Invalid configuration")
    }
    private fun clock(now:Long) {
        ensure(now>=lastTime,"Clock moved backwards")
        lastTime=now
    }
    private fun phase(s: EngineState): ProtocolEvent {
        // Returning outbound frames does not mean Android has written them yet.
        // The adapter acknowledges only after the complete serial write batch drains.
        state = s
        awaitingWrites = true
        responseTimeoutMillis = when (s) {
            EngineState.CAPABILITY -> helloTimeoutMillis
            EngineState.AUTHENTICATION -> authenticationTimeoutMillis
            EngineState.SESSION -> sessionTimeoutMillis
            EngineState.ACCOUNT_PENDING -> accountTimeoutMillis
            EngineState.CONTROL_PENDING -> 8_000L
            else -> throw ProtocolException("Phase has no outbound batch")
        }
        return ProtocolEvent.Phase(s)
    }

    /** Call only when all pending writes have received their GATT write acknowledgments.
     * Repeated idle notifications never extend an already armed response deadline.
     * Write/bond timeout is owned by the transport, not this response timer.
     */
    fun outboundAcknowledged(nowMillis: Long): EngineUpdate {
        clock(nowMillis)
        if (!awaitingWrites) return EngineUpdate()
        ensure(nowMillis <= Long.MAX_VALUE - responseTimeoutMillis, "Clock overflow")
        awaitingWrites = false
        deadline = nowMillis + responseTimeoutMillis
        return EngineUpdate()
    }

    fun start(nowMillis:Long):EngineUpdate {
        ensure(state==EngineState.IDLE,"Already started")
        ensure(!material.destroyed,"Session material destroyed")
        clock(nowMillis)
        return EngineUpdate(RequestFragmenter.fragment(hexBytes("011101000fff0000000f010001000101000000"),0xff,0,mtu),listOf(phase(EngineState.CAPABILITY)))
    }
    fun tick(nowMillis:Long):EngineUpdate {
        clock(nowMillis)
        if(!awaitingWrites && state in listOf(EngineState.CAPABILITY,EngineState.AUTHENTICATION,EngineState.SESSION,EngineState.ACCOUNT_PENDING,EngineState.CONTROL_PENDING) && nowMillis>=deadline) {
            cancel()
            state=EngineState.FAILED
            throw ProtocolException("Protocol timeout")
        }
        return EngineUpdate()
    }
    /** Structural routing hint only; never authentication or business success.
     * Does not touch state, clocks, deadlines, counters, or response assembly.
     * Even a true result still requires receive() and its cryptographic checks.
     */
    fun isExpectedResponse(packet: ByteArray): Boolean {
        if (packet.size !in 12..3000) return false
        val pending = when (state) {
            EngineState.CAPABILITY -> Pair(0, 0xff)
            EngineState.AUTHENTICATION -> Pair(1, 0x02)
            EngineState.SESSION -> Pair(2, 0x03)
            EngineState.ACCOUNT_PENDING -> Pair(transaction?.serial ?: return false, 0x04)
            EngineState.CONTROL_PENDING -> Pair(pendingControl?.serial ?: return false, 0x04)
            else -> return false
        }
        val frame = try { Frame.decode(packet) } catch (_: ProtocolException) { return false }
        if (frame.type != 0x90 && frame.type != 0x64) return false
        if (frame.payload.size < 6) return false
        if (be16(frame.payload, 0) != pending.first || frame.payload[2].u() != pending.second) return false
        return when (frame.command) {
            0xa1 -> frame.declaredLength == frame.payload.size
            in 0xf2..0xff -> frame.declaredLength in 1..32767 &&
                frame.declaredLength >= frame.payload.size - 6
            in 1..14 -> frame.declaredLength in 1..32767
            else -> false
        }
    }

    fun receive(packet:ByteArray,nowMillis:Long):EngineUpdate {
        try {
            tick(nowMillis)
            ensure(state!=EngineState.IDLE && state!=EngineState.CLOSED && state!=EngineState.FAILED,"Inactive engine")
            ensure(packet.size <= 3000,"Packet exceeds resource bound")
            val f=Frame.decode(packet)
            if(state==EngineState.CAPABILITY) {
                if(f.type!=0x90 || f.command!=0xa1) return EngineUpdate(events=listOf(ProtocolEvent.Ignored))
                ensure(f.declaredLength==f.payload.size && f.payload.size>=6 && f.payload[5].u()==0,"Invalid capability response")
                ensure(be16(f.payload,0)==0 && f.payload[2].u()==0xff,"Unrelated capability response")
                ensure(f.payload[3].u()==0xfa || f.payload[3].u()==0xfb,"Capability rejected")
                return EngineUpdate(RequestFragmenter.fragment(material.authorizationPayload,2,1,mtu),listOf(phase(EngineState.AUTHENTICATION)))
            }
            if(f.type!=0x90 && f.type!=0x64) {
                if(state in listOf(EngineState.VERIFIED,EngineState.ACCOUNT_PENDING,EngineState.CONTROL_PENDING) && f.type==0x10 && f.command==0xa1) {
                    ensure(f.declaredLength==f.payload.size,"Status length mismatch")
                    val opened=statusReceiver!!.open(f.payload) ?: return EngineUpdate(events=listOf(ProtocolEvent.Ignored))
                    return EngineUpdate(events=listOf(ProtocolEvent.Status(f.type,opened.plaintext,opened.counterOffset,opened.freshnessUnknown)))
                }
                return EngineUpdate(events=listOf(ProtocolEvent.Ignored))
            }
            ensure(f.payload.size>=6,"Short prefix")
            val prefix=ResponsePrefix(f.payload.copyOf(6))
            val expected=when(state) {
                EngineState.AUTHENTICATION->1
                EngineState.SESSION->2
                EngineState.ACCOUNT_PENDING->transaction!!.serial
                EngineState.CONTROL_PENDING->checkNotNull(pendingControl).serial
                else->return EngineUpdate(events=listOf(ProtocolEvent.Ignored))
            }
            val type=when(state) {
                EngineState.AUTHENTICATION->2
                EngineState.SESSION->3
                else->4
            }
            if(prefix.answerSerial!=expected || ((f.type==0x90 || state==EngineState.ACCOUNT_PENDING || state==EngineState.CONTROL_PENDING) && prefix.requestType!=type)) return EngineUpdate(events=listOf(ProtocolEvent.Ignored))
            val response=assembler.observe(packet)?:return EngineUpdate()
            if(state==EngineState.AUTHENTICATION) {
                ensure(response.content.size==32,"Challenge ciphertext width")
                val clear=Crypto.stripPadding(Crypto.aesCBC(material.rootKey,response.content,decrypt=true))
                ensure(clear.size==24,"Invalid challenge padding/width")
                val n=entropy(8)
                val l=entropy(32)
                ensure(n.size==8 && l.size==32,"Invalid entropy")
                challenge=clear
                nonce=n
                local=l
                val request=Crypto.aesCBC(material.rootKey,clear+n+l+byteArrayOf(0x80.toByte())+ByteArray(15))
                assembler.reset()
                return EngineUpdate(RequestFragmenter.fragment(request,3,2,mtu),listOf(phase(EngineState.SESSION)))
            }
            if(state==EngineState.SESSION) {
                ensure(response.content.size==80,"Session reply width")
                val reply=Crypto.stripPadding(Crypto.aesCBC(material.rootKey,response.content,decrypt=true))
                ensure(reply.size==64,"Invalid session padding/width")
                // Native-derived IngeekSessionDerivation checks all 32 binding/nonce bytes.
                // This is stricter than SelfKeyChannel's historical 24-byte comparison.
                ensure(MessageDigest.isEqual(reply.copyOf(32),challenge!!+nonce!!),"Session nonce/binding mismatch")
                val digest=sha256(reply.copyOfRange(32,64)+local!!+byteArrayOf(0,0,0,1))
                val key=if(material.rootKey.size==16) digest.copyOfRange(16,32) else digest
                val seed=nonce!!+challenge!!.copyOf(8)
                cipher=SessionCipher(key,seed)
                receiveCounter=seed.copyOf()
                statusReceiver=StatusReceiver(cipher!!,seed)
                challenge=null
                nonce=null
                local=null
                assembler.reset()
                state=EngineState.VERIFIED
                awaitingWrites = false
                return EngineUpdate(events=listOf(ProtocolEvent.Phase(state),ProtocolEvent.SessionVerified))
            }
            if (state == EngineState.CONTROL_PENDING) {
                val pending = checkNotNull(pendingControl)
                val body = checkNotNull(cipher).open(response.content, checkNotNull(receiveCounter))
                val (result, reason) = PostAuth.parseResult(body, pending.action)
                // 车辆固件存在两套结果码：SelfKeyChannel 用 1/0，账号事务用 f3/5a/3f。
                // 控车回执两种都可能出现，全部识别，避免「车已执行却报未确认」。
                val outcome = when (result) {
                    1, 0xf3 -> Outcome.CONFIRMED
                    0, 0x3f -> Outcome.REJECTED
                    0x5a -> Outcome.PENDING
                    else -> Outcome.UNKNOWN
                }
                pendingControl = null
                awaitingWrites = false
                state = EngineState.VERIFIED
                return EngineUpdate(events = listOf(ProtocolEvent.ControlReceipt(outcome, reason)))
            }
            val receipt=transaction!!.receive(response)
            if(transaction!!.complete) {
                state = EngineState.VERIFIED
                awaitingWrites = false
            }
            return EngineUpdate(events=listOf(ProtocolEvent.AccountReceipt(receipt)))
        } catch(e:Exception) {
            cancel()
            state=EngineState.FAILED
            throw e
        }
    }
    fun sendAccountIdentity(payload:ByteArray,nowMillis:Long):EngineUpdate {
        ensure(state==EngineState.VERIFIED,"Session not ready or transaction pending")
        ensure(payload.size>=2 && payload[0].u()==128 && payload[1].u()==payload.size-2,"Invalid account request")
        clock(nowMillis)
        val serial=nextSerial
        nextSerial=if(nextSerial==32767) 3 else nextSerial+1
        val sealed=cipher!!.seal(payload)
        transaction=PostAuthTransaction(PostAuthKind.ACCOUNT_IDENTITY,serial,cipher!!,receiveCounter!!)
        return EngineUpdate(RequestFragmenter.fragment(sealed,4,serial,mtu),listOf(phase(EngineState.ACCOUNT_PENDING)))
    }
    fun sendControlCommand(tlvPlaintext:ByteArray,nowMillis:Long):EngineUpdate {
        ensure(state==EngineState.VERIFIED,"Session not ready or transaction pending")
        ensure(tlvPlaintext.size in 3..239,"Invalid control payload")
        clock(nowMillis)
        val serial=nextSerial
        nextSerial=if(nextSerial==32767) 3 else nextSerial+1
        val sealed=cipher!!.seal(tlvPlaintext)
        return EngineUpdate(RequestFragmenter.fragment(sealed,4,serial,mtu))
    }
    /** Opt-in for clients that wait for the matching authenticated response. */
    internal fun sendControlAwaitReceipt(payload: ByteArray, nowMillis: Long): EngineUpdate {
        val serial = nextSerial
        val update = sendControlCommand(payload, nowMillis)
        pendingControl = PendingControl(serial, payload[0].u())
        return update.copy(events = listOf(phase(EngineState.CONTROL_PENDING)))
    }

    fun cancel() {
        assembler.reset()
        challenge=null
        nonce=null
        local=null
        cipher=null
        statusReceiver=null
        receiveCounter=null
        transaction=null
        pendingControl=null
        awaitingWrites = false
        state=EngineState.CLOSED
    }
}

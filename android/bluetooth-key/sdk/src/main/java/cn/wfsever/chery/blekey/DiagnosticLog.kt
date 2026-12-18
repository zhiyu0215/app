package cn.wfsever.chery.blekey

import java.time.Instant

/** Fixed event codes and counters only. Does not accept arbitrary wire/error text. */
class DiagnosticLog(private val maximumEntries: Int = 400) {
    private val entries = java.util.ArrayDeque<String>()
    init { require(maximumEntries in 1..2000) }
    @Synchronized fun record(event: Event, value: Int? = null) {
        if (entries.size >= maximumEntries) entries.removeFirst()
        entries.add("${Instant.now()} ${event.name}" + (value?.let { " count=$it" } ?: ""))
    }
    @Synchronized fun export(): String = buildString {
        appendLine("Chery BLE Key Android 0.1.0 / private test")
        appendLine("No account, VIN, device address, passcode, tokens, keys or wire packets included.")
        entries.forEach { appendLine(it) }
        appendLine("Bond/session/identity/status results do not establish physical unlock or starting.")
    }
    enum class Event {
        SCAN_STARTED, TARGET_FOUND, SCAN_FAILED, CONNECTING, GATT_CONNECTED,
        SERVICES_READY, NOTIFICATIONS_READY, PAIRING_CODE_READY, PAIRING_CODE_CLEARED,
        PAIRING_REQUESTED, PAIRING_FAILED, VEHICLE_PAIRED, OS_BONDED,
        PAIRING_CONTINUATION, CAPABILITY, AUTHENTICATION, SESSION,
        CRYPTO_SESSION_VERIFIED, IDENTITY_SENT, IDENTITY_CONFIRMED, IDENTITY_REJECTED,
        VERIFIED_STATUS, WRITE_FAILED, TIMEOUT, PROTOCOL_FAILED, ACCESS_DENIED,
        BLUETOOTH_UNAVAILABLE, PERMISSION_MISSING, STOPPED, DISCONNECTED,
        CONTROL_SENT, CONTROL_CONFIRMED, CONTROL_REJECTED, CONTROL_UNCONFIRMED
    }
}

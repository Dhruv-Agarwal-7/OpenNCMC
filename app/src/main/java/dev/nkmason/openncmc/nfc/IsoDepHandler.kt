package dev.nkmason.openncmc.nfc

import android.nfc.tech.IsoDep
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Single source of truth for transceive logs and the currently connected IsoDep.
 * All APDU I/O goes through [send] so every command/response is logged.
 */
class IsoDepHandler {

    data class LogEntry(
        val id: Long,
        val direction: Direction,
        val command: ByteArray,
        val response: ByteArray,
        val note: String,
        val timestampMs: Long
    ) {
        enum class Direction { COMMAND, RESPONSE, ERROR, INFO, EXPLAIN }
    }

    private val _logs = MutableStateFlow<List<LogEntry>>(emptyList())
    val logs: StateFlow<List<LogEntry>> = _logs.asStateFlow()

    private val _result = MutableStateFlow<BalanceReader.Result?>(null)
    val result: StateFlow<BalanceReader.Result?> = _result.asStateFlow()

    fun setResult(r: BalanceReader.Result?) {
        _result.value = r
    }

    private val _rechargeResult = MutableStateFlow<BalanceReader.RechargeResult?>(null)
    val rechargeResult: StateFlow<BalanceReader.RechargeResult?> = _rechargeResult.asStateFlow()

    fun setRechargeResult(r: BalanceReader.RechargeResult?) {
        _rechargeResult.value = r
    }

    @Volatile
    var isoDep: IsoDep? = null
        private set

    fun attach(isoDep: IsoDep?) {
        this.isoDep = isoDep
        if (isoDep == null) {
            info("Tag released")
        } else {
            info("Tag connected: ${isoDep.tag.id?.let(::bytes)} technologies=${isoDep.tag.techList.joinToString()}")
        }
    }

    private fun bytes(b: ByteArray?): String = b?.toHex() ?: ""

    private fun append(direction: LogEntry.Direction, command: ByteArray, response: ByteArray, note: String) {
        val entry = LogEntry(
            id = System.nanoTime(),
            direction = direction,
            command = command,
            response = response,
            note = note,
            timestampMs = System.currentTimeMillis()
        )
        _logs.update { (it + entry).takeLast(MAX_LOG_ENTRIES) }
    }

    fun info(message: String) {
        append(LogEntry.Direction.INFO, ByteArray(0), ByteArray(0), message)
    }

    fun error(message: String, throwable: Throwable? = null) {
        val text =
            if (throwable != null) "$message: ${throwable.javaClass.simpleName}: ${throwable.message}" else message
        append(LogEntry.Direction.ERROR, ByteArray(0), ByteArray(0), text)
        Log.w(TAG, text, throwable)
    }

    /**
     * Send one APDU command, log it, return the response.
     * Throws on tag missing or transceive failure.
     */
    fun send(command: ByteArray, note: String = "", explain: String = ""): ByteArray {
        if (explain.isNotEmpty()) append(LogEntry.Direction.EXPLAIN, ByteArray(0), ByteArray(0), explain)
        val tag: android.nfc.tech.IsoDep = isoDep ?: kotlin.error("IsoDep not connected")
        append(LogEntry.Direction.COMMAND, command, ByteArray(0), note)
        val resp = try {
            tag.transceive(command)
        } catch (t: Throwable) {
            append(LogEntry.Direction.ERROR, command, ByteArray(0), "transceive failed: ${t.message}")
            throw t
        }
        append(LogEntry.Direction.RESPONSE, ByteArray(0), resp, note)
        return resp
    }

    fun clearLogs() {
        _logs.value = emptyList()
    }

    companion object {
        private const val TAG = "OpenNCMC/IsoDep"
        const val MAX_LOG_ENTRIES = 500
    }
}

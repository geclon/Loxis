package com.gw7.netbridge.wifidrop

object WifiDropBleSignal {
    const val WAKE_REQUEST = "WFD:REQ"
    const val BLE_WAKE_REQUEST = "WFD:BLE_REQ"
    const val BLE_WAKE_PREFIX = "WFD:BLE|"
    const val SLEEP = "WFD:0"
    private val prefix = "WFD:".encodeToByteArray()

    data class Wake(val host: String, val port: Int, val token: String)

    data class BleWake(val token: String)

    fun parseBleWake(payload: ByteArray): BleWake? {
        val message = payload.decodeToString()
        if (!message.startsWith(BLE_WAKE_PREFIX)) return null
        val token = message.removePrefix(BLE_WAKE_PREFIX)
        if (token.isEmpty() || token.any { it !in '!'..'~' || it == '|' }) return null
        return BleWake(token)
    }

    data class DirectBleWake(val psm: Int, val token: String, val grant: String)

    // Only parse from the encrypted FeatureChannel, never KeepAlive.
    fun parseDirectBleWake(payload: ByteArray): DirectBleWake? {
        val fields = payload.decodeToString().split('|', limit = 5)
        if (fields.size != 4 || fields[0] != "WFD:BLE2") return null
        val psm = fields[1].toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        if (fields[1] != psm.toString()) return null
        val token = fields[2]
        if (token.isEmpty() || token.length > 64 || token.any { it !in '!'..'~' || it == '|' }) return null
        val grant = fields[3]
        if (!grant.matches(Regex("[0-9A-F]{8}-[0-9A-F]{4}-[0-9A-F]{4}-[0-9A-F]{4}-[0-9A-F]{12}"))) return null
        return DirectBleWake(psm, token, grant)
    }

    fun encodeBleWakeRequest(): ByteArray = BLE_WAKE_REQUEST.encodeToByteArray()

    internal fun hasPrefix(payload: ByteArray): Boolean =
        payload.size >= prefix.size && prefix.indices.all { payload[it] == prefix[it] }

    fun parseWake(payload: ByteArray): Wake? {
        val fields = payload.decodeToString().split('|', limit = 4)
        if (fields.size != 4 || fields[0] != "WFD:1") return null
        val (_, host, portText, token) = fields
        val octets = host.split('.', limit = 5)
        if (octets.size != 4 || octets.any { octet ->
                octet.length !in 1..3 || (octet.length > 1 && octet.startsWith('0')) ||
                    octet.any { it !in '0'..'9' } || octet.toInt() > 255
            }) return null
        val port = portText.toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
        if (portText != port.toString()) return null
        if (token.isEmpty() || token.any { it !in '!'..'~' || it == '|' }) return null
        return Wake(host, port, token)
    }

    fun isSleep(payload: ByteArray): Boolean = payload.decodeToString() == SLEEP

    fun encodeWakeRequest(): ByteArray = WAKE_REQUEST.encodeToByteArray()
}

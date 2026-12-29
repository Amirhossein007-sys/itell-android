package com.itellios.gateway

import java.io.ByteArrayOutputStream
import java.util.UUID

object Proto {
    val SERVICE_UUID: UUID = UUID.fromString("7e1a0001-5b8f-4c2a-9d3e-2f6a1b0c9d01")
    val CHAR_RX_UUID: UUID = UUID.fromString("7e1a0002-5b8f-4c2a-9d3e-2f6a1b0c9d01") // gateway -> iPhone (notify)
    val CHAR_TX_UUID: UUID = UUID.fromString("7e1a0003-5b8f-4c2a-9d3e-2f6a1b0c9d01") // iPhone -> gateway (write)
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    /** 16-bit UUID used only to carry the short gateway name in the scan response. */
    val NAME_SPACE_UUID: UUID = UUID.fromString("0000ffb0-0000-1000-8000-00805f9b34fb")

    const val HKDF_INFO = "itell-link-v1"
    const val FRAME_JSON = 0x01
    const val FRAME_LAN_AUDIO = 0x02
    const val FRAME_BLE_AUDIO = 0x03
    const val LAN_PORT = 8765
    const val MAX_CHUNKS = 250
}

/** Reassembles chunked BLE messages: [msgId][idx][total][flags][payload...] */
class ChunkAssembler {
    private class Entry(val total: Int) {
        val parts = arrayOfNulls<ByteArray>(total)
        var count = 0
        var updated = 0L
    }

    private val pending = HashMap<Int, Entry>()

    @Synchronized
    fun feed(data: ByteArray): ByteArray? {
        if (data.size < 4) return null
        val msgId = data[0].toInt() and 0xFF
        val idx = data[1].toInt() and 0xFF
        val total = data[2].toInt() and 0xFF
        if (total <= 0 || idx >= total || total > Proto.MAX_CHUNKS) return null
        prune()
        val entry = pending[msgId] ?: Entry(total).also { pending[msgId] = it }
        if (entry.total != total) {
            pending.remove(msgId)
            return null
        }
        if (entry.parts[idx] == null) {
            entry.parts[idx] = data.copyOfRange(4, data.size)
            entry.count++
        }
        entry.updated = System.currentTimeMillis()
        if (entry.count == total) {
            pending.remove(msgId)
            val out = ByteArrayOutputStream()
            for (i in 0 until total) out.write(entry.parts[i] ?: ByteArray(0))
            return out.toByteArray()
        }
        return null
    }

    private fun prune() {
        val cutoff = System.currentTimeMillis() - 10_000
        val it = pending.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value.updated < cutoff) it.remove()
        }
    }

    @Synchronized
    fun clear() {
        pending.clear()
    }
}

object Chunker {
    fun split(msgId: Int, payload: ByteArray, maxChunk: Int): List<ByteArray> {
        val chunk = maxChunk.coerceAtLeast(16)
        val total = ((payload.size + chunk - 1) / chunk).coerceAtLeast(1)
        if (total > Proto.MAX_CHUNKS) return emptyList()
        val list = ArrayList<ByteArray>(total)
        for (i in 0 until total) {
            val start = i * chunk
            val end = minOf(start + chunk, payload.size)
            val p = ByteArray(4 + (end - start))
            p[0] = msgId.toByte()
            p[1] = i.toByte()
            p[2] = total.toByte()
            p[3] = 0
            if (end > start) System.arraycopy(payload, start, p, 4, end - start)
            list.add(p)
        }
        return list
    }
}

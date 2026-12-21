/*
 * Bileklikteki uyku dosyalarının biçimi.
 * Copyright (C) Gadgetbridge contributors
 * Lisans: GNU AGPL v3 veya sonrası. https://www.gnu.org/licenses/agpl-3.0.html
 */
package dev.bandlab

import android.content.Context
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Süreler dakikadır; bilekliğin vermediği süre null kalır. Zamanlar saniyedir. */
data class SleepSession(
    val bed: Long,
    val wake: Long,
    val total: Int,
    val deep: Int?,
    val light: Int?,
    val rem: Int?,
    val awake: Int?,
)

/** Etkinlik türü 0; alt tür 8 uyku ayrıntısı, alt tür 3 uyku evreleri; ayrıntı türü 0. */
val RecordId.isSleep get() = type == 0 && detail == 0 && (subtype == 8 || subtype == 3)

object SleepRecords {
    /** Dosya: kimlik(7) + 0 + veri + CRC32(4). Tanınmayan sürüm ya da biçimde null döner. */
    fun parse(id: RecordId, data: ByteArray): SleepSession? = when (id.subtype) {
        8 -> details(id, data)
        3 -> stages(id, data)
        else -> null
    }?.takeIf { it.wake > it.bed && it.wake - it.bed < 24 * 3600 && it.total in 1..1440 }

    private fun details(id: RecordId, data: ByteArray): SleepSession? {
        if (id.version > 4 || data.size < 19 + 4) return null
        val end = data.size - 4
        val buffer = ByteBuffer.wrap(data, 0, end).order(ByteOrder.LITTLE_ENDIAN)
        buffer.position(8)
        val header = buffer.get().toInt() and 0xFF
        buffer.get() // uyanık mı
        val bed = buffer.int.toLong() and 0xFFFFFFFFL
        val wake = buffer.int.toLong() and 0xFFFFFFFFL
        var shift = 0
        if (id.version >= 4) {
            buffer.get() // uyku kalitesi
            shift = 1
        }

        // Nabız, SpO2 ve horlama blokları: birim(2) sayı(2) [ilk zaman(4)] değerler. Burada atlanır.
        fun skipBlock(present: Boolean, elementSize: Int): Boolean {
            if (!present) return true
            if (buffer.remaining() < 4) return false
            buffer.short
            val count = buffer.short.toInt() and 0xFFFF
            if (count > 0 && id.version >= 2) {
                if (buffer.remaining() < 4) return false
                buffer.int
            }
            val size = count * elementSize
            if (size > buffer.remaining()) return false
            buffer.position(buffer.position() + size)
            return true
        }
        if (!skipBlock((header and (1 shl (5 - shift))) != 0, 1)) return null
        if (!skipBlock((header and (1 shl (4 - shift))) != 0, 1)) return null
        if (id.version >= 3 && !skipBlock((header and (1 shl (3 - shift))) != 0, 4)) return null

        // Paket akışı: FB FA FC FF + başlık uzunluğu(1) + zaman(8) + eşlik(1) + tür(1) + uzunluk(2, büyük sonlu).
        var pos = buffer.position()
        var summary: SleepSession? = null
        while (pos + 17 <= end) {
            if (data[pos] != 0xFB.toByte() || data[pos + 1] != 0xFA.toByte() ||
                data[pos + 2] != 0xFC.toByte() || data[pos + 3] != 0xFF.toByte()
            ) {
                pos++
                continue
            }
            val type = data[pos + 14].toInt() and 0xFF
            val length = ((data[pos + 15].toInt() and 0xFF) shl 8) or (data[pos + 16].toInt() and 0xFF)
            val start = pos + 17
            if (type == 16 && length >= 13 && start + length <= end) {
                val body = ByteBuffer.wrap(data, start, length).order(ByteOrder.BIG_ENDIAN)
                body.get() // uyku sırası ve uyanma sayısı
                val sleep = body.short.toInt() and 0xFFFF
                val awake = body.short.toInt() and 0xFFFF
                val light = body.short.toInt() and 0xFFFF
                val rem = body.short.toInt() and 0xFFFF
                val deep = body.short.toInt() and 0xFFFF
                summary = SleepSession(bed, wake, sleep, deep, light, rem, awake)
            }
            pos = if (start + length <= end) start + length else start
        }
        // Özet paketi yoksa yalnızca yatma ve kalkma saatinden süre çıkarılır.
        return summary ?: SleepSession(bed, wake, ((wake - bed) / 60).toInt(), null, null, null, null)
    }

    private fun stages(id: RecordId, data: ByteArray): SleepSession? {
        if (id.version != 2 || data.size < 37 + 4) return null
        val buffer = ByteBuffer.wrap(data, 0, data.size - 4).order(ByteOrder.LITTLE_ENDIAN)
        fun short(at: Int) = buffer.getShort(at).toInt() and 0xFFFF
        fun int(at: Int) = buffer.getInt(at).toLong() and 0xFFFFFFFFL
        val total = short(15)
        val bed = int(17)
        val wake = int(21)
        if (bed == 0L || wake == 0L || total == 0) return null
        return SleepSession(bed, wake, total, short(28), short(30), short(32), short(34))
    }
}

/** Okunan uyku oturumları; uygulama kapansa da kalır, yalnızca bu telefonda durur. */
class SleepStore(context: Context) {
    private val preferences = context.getSharedPreferences("sleep", Context.MODE_PRIVATE)
    private val sessions = HashMap<String, SleepSession>()

    init {
        for (line in preferences.getStringSet("sessions", emptySet()).orEmpty()) {
            val part = line.split(',')
            if (part.size != 8) continue
            runCatching {
                fun optional(text: String) = text.toInt().takeIf { it >= 0 }
                sessions[part[0]] = SleepSession(
                    part[1].toLong(), part[2].toLong(), part[3].toInt(),
                    optional(part[4]), optional(part[5]), optional(part[6]), optional(part[7]),
                )
            }
        }
    }

    fun add(key: String, session: SleepSession) {
        sessions[key] = session
        val lines = sessions.map { (id, s) ->
            listOf(id, s.bed, s.wake, s.total, s.deep ?: -1, s.light ?: -1, s.rem ?: -1, s.awake ?: -1)
                .joinToString(",")
        }.toSet()
        preferences.edit().putStringSet("sessions", lines).apply()
    }

    /** En yeniden eskiye; aynı geceye ait iki dosyadan evre bilgisi olan tutulur. */
    fun all(): List<SleepSession> {
        val kept = ArrayList<SleepSession>()
        for (session in sessions.values.sortedByDescending { it.wake }) {
            val twin = kept.indexOfFirst { Math.abs(it.wake - session.wake) < 1800 }
            if (twin < 0) {
                kept.add(session)
            } else if (kept[twin].deep == null && session.deep != null) {
                kept[twin] = session
            }
        }
        return kept
    }
}

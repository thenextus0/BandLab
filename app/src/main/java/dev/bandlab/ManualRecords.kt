/*
 * Bileklikte elle yapılan ölçümlerin dosya biçimi.
 * Copyright (C) Gadgetbridge contributors
 * Lisans: GNU AGPL v3 veya sonrası. https://www.gnu.org/licenses/agpl-3.0.html
 */
package dev.bandlab

import java.nio.ByteBuffer
import java.nio.ByteOrder

enum class MeasurementKind(val code: Int, val title: String, private val range: IntRange) {
    HEART_RATE(1, "Nabız", 1..254),
    SPO2(2, "SpO2", 1..100),
    STRESS(3, "Stres", 1..100);

    fun accepts(value: Int) = value in range

    fun format(value: Int) = when (this) {
        HEART_RATE -> "$value bpm"
        SPO2 -> "%$value"
        STRESS -> "$value"
    }

    companion object {
        fun of(code: Int) = entries.firstOrNull { it.code == code }
    }
}

/** [time] saniye cinsindendir. */
data class Measurement(val time: Long, val kind: MeasurementKind, val value: Int)

val RecordId.isManual get() = type == 0 && subtype == 6 && detail == 0

object ManualRecords {
    /**
     * Dosya: kimlik(7) + 0 + veri + CRC32(4). Tanınmayan sürüm ya da biçimde null döner.
     * Sıcaklık gibi desteklemediğimiz ölçüm türleri atlanır.
     */
    fun parse(id: RecordId, data: ByteArray): List<Measurement>? {
        if (data.size < 13) return null
        val buffer = ByteBuffer.wrap(data, 8, data.size - 12).order(ByteOrder.LITTLE_ENDIAN)
        val result = ArrayList<Measurement>()
        fun add(time: Long, code: Int, value: Int) {
            val kind = MeasurementKind.of(code) ?: return
            if (kind.accepts(value)) result.add(Measurement(time, kind, value))
        }
        fun time() = buffer.int.toLong() and 0xFFFFFFFFL

        when (id.version) {
            // v1: başlık(1) + 6 baytlık kayıtlar: zaman(4) tür(1) değer(1)
            1 -> {
                if (!buffer.hasRemaining()) return null
                val header = buffer.get().toInt() and 0xFF
                if (header != 0xFF && header != 0xE0) return null
                if (buffer.remaining() % 6 != 0) return null
                while (buffer.hasRemaining()) {
                    val at = time()
                    add(at, buffer.get().toInt() and 0xFF, buffer.get().toInt() and 0xFF)
                }
            }
            // v2: zaman(4) + [değer uzunluğu: üst 4 bit | tür: alt 4 bit] + değer
            2 -> {
                while (buffer.remaining() >= 5) {
                    val at = time()
                    val descriptor = buffer.get().toInt() and 0xFF
                    val length = descriptor shr 4
                    if (length > buffer.remaining()) break
                    when (length) {
                        1 -> add(at, descriptor and 0x0F, buffer.get().toInt() and 0xFF)
                        2 -> add(at, descriptor and 0x0F, buffer.short.toInt() and 0xFFFF)
                        else -> buffer.position(buffer.position() + length)
                    }
                }
            }
            else -> return null
        }
        return result
    }
}

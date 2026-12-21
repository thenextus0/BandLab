/*
 * Bileklikteki aktivite kayıtlarının biçimi.
 * Copyright (C) Gadgetbridge contributors
 * Lisans: GNU AGPL v3 veya sonrası. https://www.gnu.org/licenses/agpl-3.0.html
 */
package dev.bandlab

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

/** 7 baytlık kayıt kimliği: zaman(4) saat dilimi(1) sürüm(1) bayraklar(1). */
class RecordId(val raw: ByteArray) {
    val timestamp = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
    val version = raw[5].toInt()
    val type = (raw[6].toInt() shr 7) and 1       // 0 aktivite, 1 spor
    val subtype = (raw[6].toInt() and 127) shr 2  // 0 günlük
    val detail = raw[6].toInt() and 3             // 0 ayrıntı, 1 özet

    val isDaily get() = type == 0 && subtype == 0

    companion object {
        fun list(data: ByteArray): List<RecordId> {
            require(data.size % 7 == 0) { "kayıt listesi 7'nin katı değil: ${data.size}" }
            return (data.indices step 7).map { RecordId(data.copyOfRange(it, it + 7)) }
        }
    }
}

/** Bir dakikalık kayıt. Ölçüm yoksa nabız, SpO2 ve stres null olur. [time] saniye cinsindendir. */
data class MinuteSample(
    val time: Long,
    val steps: Int,
    val distanceMeters: Int,
    val activeCalories: Int,
    val heartRate: Int?,
    val spo2: Int?,
    val stress: Int?,
)

/** Bir günün verisi. Dakikalık dosyalar henüz okunmadıysa [samples] boş, [complete] false olur. */
data class DayData(val date: String, val summarySteps: Int?, val samples: List<MinuteSample>, val complete: Boolean) {
    /** Dakikalık kayıtların bir kısmı eksikse günlük özet tercih edilir. */
    val steps: Int? get() =
        if (samples.isNotEmpty() && (complete || summarySteps == null)) samples.sumOf { it.steps } else summarySteps
    val distanceMeters: Int? get() = if (samples.isEmpty()) null else samples.sumOf { it.distanceMeters }
    val activeCalories: Int? get() = if (samples.isEmpty()) null else samples.sumOf { it.activeCalories }
}

object ActivityRecords {
    /** Dosya: kimlik(7) + 0 + başlık + veri + CRC32(4). */
    fun checksumOk(data: ByteArray): Boolean {
        if (data.size < 13) return false
        val expected = ByteBuffer.wrap(data, data.size - 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
        return CRC32().apply { update(data, 0, data.size - 4) }.value.toInt() == expected
    }

    private fun body(data: ByteArray): ByteBuffer =
        ByteBuffer.wrap(data, 8, data.size - 12).order(ByteOrder.LITTLE_ENDIAN)

    /** Dakika dakika kayıtları çözer. Tanınmayan sürümde null döner. */
    fun dailyDetails(id: RecordId, data: ByteArray): List<MinuteSample>? {
        val headerSize = when (id.version) {
            1, 2 -> 4
            3 -> 5
            4 -> 6
            else -> return null
        }
        val buffer = body(data)
        val header = ByteArray(headerSize).also { buffer.get(it) }
        val samples = ArrayList<MinuteSample>()
        while (buffer.hasRemaining()) {
            val start = buffer.position()
            var steps = 0
            var distance = 0
            var calories = 0
            var heartRate: Int? = null
            var spo2: Int? = null
            var stress: Int? = null
            var group = -1
            var bits = 0
            var value = 0

            fun nibble() = (header[group / 2].toInt() shr (if (group % 2 == 0) 4 else 0)) and 0x0F
            fun next(size: Int): Boolean {
                group++
                check(group < header.size * 2) { "kayıt başlığı kısa" }
                if (nibble() and 8 == 0) return false
                bits = size
                value = if (size == 8) buffer.get().toInt() and 0xFF else buffer.short.toInt() and 0xFFFF
                return true
            }
            fun has(index: Int) = nibble() and (1 shl (2 - index)) != 0
            fun field(index: Int, width: Int) = (value ushr (bits - index - width)) and ((1 shl width) - 1)

            var extraByte = false
            if (next(16)) {
                if (has(1)) extraByte = field(1, 1) == 1
                if (has(2)) steps = field(2, 14)
            }
            if (next(8) && has(1)) calories = field(2, 6)
            next(8)
            if (next(16) && has(0)) distance = field(0, 16) // metre
            if (next(8) && has(0)) heartRate = field(0, 8).takeIf { it in 1..254 }
            next(8) // enerji
            next(16)
            if (id.version >= 3) {
                if (next(8) && has(0)) spo2 = field(0, 8).takeIf { it in 1..100 }
                if (next(8) && has(0)) stress = field(0, 8).takeIf { it in 1..100 }
            }
            if (extraByte) buffer.get()
            if (id.version >= 4) {
                next(16)
                next(16)
            }
            // Başlıkta hiçbir alan yoksa dakika veri tüketmez; döngü sonsuza kadar sürerdi.
            if (buffer.position() == start) return null
            val time = id.timestamp + samples.size * 60L
            samples.add(MinuteSample(time, steps, distance, calories, heartRate, spo2, stress))
        }
        return samples
    }

    /** Günlük özetin ilk alanı adım sayısıdır (v3 = Smart Band 8 Active). */
    fun dailySummarySteps(id: RecordId, data: ByteArray): Int? {
        if (id.version != 3 && id.version != 4) return null
        val buffer = body(data)
        val header = ByteArray(3).also { buffer.get(it) }
        val steps = buffer.int
        return if (header[0].toInt() and 0x80 != 0) steps else null
    }
}

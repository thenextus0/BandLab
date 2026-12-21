/*
 * Saat yüzü yükleme: kurulum isteği, veri yükleme isteği ve 0055 kanalından parçalar.
 * Copyright (C) 2023-2024 Andreas Shimokawa, José Rebelo, Yoran Vulker
 * Lisans: GNU AGPL v3 veya sonrası. https://www.gnu.org/licenses/agpl-3.0.html
 */
package dev.bandlab

import android.os.Handler
import android.os.Looper
import dev.bandlab.Proto.num
import dev.bandlab.Proto.sub
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.CRC32

private const val STEP_TIMEOUT_MS = 15_000L

/** Yalnızca saat yüzü türü. Aynı protokolde yazılım (firmware) türü de var; bu kodda yok. */
private const val UPLOAD_TYPE_WATCHFACE = 16
private const val CMD_INSTALL = 4
private const val TYPE_DATA_UPLOAD = 22
private const val CMD_UPLOAD_START = 0
private const val DEFAULT_PART_SIZE = 2048

/**
 * Tek bir yükleme. Her adımda bilekliğin onayı beklenir; ret, beklenmeyen yanıt ya da
 * sessizlik olursa yükleme bırakılır. Bütün çağrılar ana iş parçacığındadır.
 */
class WatchfaceUpload(
    val faceId: String,
    private val file: ByteArray,
    private val keys: SessionKeys,
    /** Tek yazmada gönderilebilecek en çok bayt (MTU - 3). */
    private val maxWrite: Int,
    private val sendCommand: (ByteArray) -> Unit,
    private val writeData: (ByteArray) -> Unit,
    private val log: (String) -> Unit,
    private val progress: (Int) -> Unit,
    /** Bir kez çağrılır. [error] null ise bütün parçalar onaylanmıştır. */
    private val finished: (error: String?) -> Unit,
) {
    private enum class Step { INSTALL, REQUEST, SENDING, DONE }

    private val main = Handler(Looper.getMainLooper())
    private val timeout = Runnable { end("Bileklik yanıt vermedi (adım: $step).") }
    private var step = Step.INSTALL

    private var payload = ByteArray(0)
    private var partSize = 0
    private var totalParts = 0
    private var part = 0 // 1'den başlar
    private var cipher = ByteArray(0)
    private var chunked = false

    fun start() {
        log("YÜKLEME 1/3: kurulum isteği, yüz=$faceId, ${file.size} bayt")
        sendCommand(XiaomiAuth.command(TYPE_WATCHFACE, CMD_INSTALL) {
            message(6) { // Command.watchface
                message(6) { // Watchface.watchfaceInstallStart
                    string(1, faceId)
                    int(2, file.size)
                }
            }
        })
        arm()
    }

    fun onInstallReply(command: Map<Int, Any>) {
        if (step != Step.INSTALL) return
        val watchface = command.sub(6) ?: return end("Kurulum yanıtı boş.")
        val status = watchface.num(5) ?: 0
        log("YÜKLEME: kurulum durumu=$status")
        if (status != 0) {
            return end(if (status == 2) "Bu yüz bileklikte zaten yüklü." else "Bileklik kurulumu reddetti, durum=$status")
        }
        step = Step.REQUEST
        log("YÜKLEME 2/3: veri yükleme isteği")
        sendCommand(XiaomiAuth.command(TYPE_DATA_UPLOAD, CMD_UPLOAD_START) {
            message(24) { // Command.dataUpload
                message(1) { // DataUpload.dataUploadRequest
                    int(1, UPLOAD_TYPE_WATCHFACE)
                    bytes(2, md5())
                    int(3, file.size)
                }
            }
        })
        arm()
    }

    fun onUploadReply(command: Map<Int, Any>) {
        if (step != Step.REQUEST) return
        val ack = command.sub(24)?.sub(2) ?: return end("Yükleme yanıtı boş.")
        val error = ack.num(2) ?: 0
        val resume = ack.num(4) ?: 0
        val chunk = ack.num(5) ?: DEFAULT_PART_SIZE
        log("YÜKLEME: hata kodu=$error, devam konumu=$resume, parça boyu=$chunk")
        if (error != 0) return end("Bileklik yüklemeyi kabul etmedi, kod=$error")
        if (resume !in 0 until file.size) return end("Geçersiz devam konumu: $resume")
        if (chunk !in 64..65_536) return end("Geçersiz parça boyu: $chunk")

        // [0][tür][md5][boy][dosya] + CRC32
        val body = ByteBuffer.allocate(2 + 16 + 4 + file.size - resume).order(ByteOrder.LITTLE_ENDIAN)
            .put(0).put(UPLOAD_TYPE_WATCHFACE.toByte()).put(md5()).putInt(file.size)
            .put(file, resume, file.size - resume)
            .array()
        val crc = CRC32().apply { update(body) }.value.toInt()
        payload = body + ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(crc).array()
        partSize = chunk - 4
        totalParts = (payload.size + partSize - 1) / partSize
        step = Step.SENDING
        log("YÜKLEME 3/3: ${payload.size} bayt, $totalParts parça")
        part = 1
        sendPart()
    }

    private fun sendPart() {
        val from = (part - 1) * partSize
        val data = payload.copyOfRange(from, minOf(from + partSize, payload.size))
        val message = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(totalParts.toShort()).putShort(part.toShort()).array() + data
        // Bu kanalda sayaç artmaz: her parça 0 sayacıyla şifrelenir.
        cipher = keys.encrypt(message, 0)
        chunked = cipher.size + 6 > maxWrite
        if (chunked) {
            val count = (cipher.size + chunkData - 1) / chunkData
            writeData(
                ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN)
                    .putShort(0).put(0).put(1).putShort(count.toShort()).array(),
            )
        } else {
            writeData(byteArrayOf(0, 0, 2, 1, 0, 0) + cipher)
        }
        arm()
    }

    private val chunkData get() = maxWrite - 2

    private fun writeChunk(number: Int) {
        val from = (number - 1) * chunkData
        if (number < 1 || from >= cipher.size) return end("Bileklik olmayan bir parçayı istedi: $number")
        val header = byteArrayOf((number and 0xFF).toByte(), (number shr 8).toByte())
        writeData(header + cipher.copyOfRange(from, minOf(from + chunkData, cipher.size)))
    }

    /** 0055 kanalından gelen onaylar. */
    fun onData(value: ByteArray) {
        if (step != Step.SENDING) return
        if (value.size < 4 || value[0].toInt() != 0 || value[1].toInt() != 0) {
            return end("Yükleme kanalından beklenmeyen veri (${value.size} bayt).")
        }
        val kind = value[2].toInt()
        val code = value[3].toInt()
        when {
            kind == 1 && chunked && code == 1 -> { // başlayabilirsin
                val count = (cipher.size + chunkData - 1) / chunkData
                for (number in 1..count) writeChunk(number)
                arm()
            }
            kind == 1 && chunked && code == 0 -> partDone()
            kind == 1 && chunked && code == 5 && value.size >= 6 -> { // eksik parçalar
                val missing = ByteBuffer.wrap(value, 4, value.size - 4).order(ByteOrder.LITTLE_ENDIAN)
                while (step == Step.SENDING && missing.remaining() >= 2) writeChunk(missing.short.toInt())
                arm()
            }
            kind == 3 && !chunked && code == 0 -> partDone()
            else -> end("Bileklik parçayı reddetti (tür=$kind, kod=$code, parça=$part/$totalParts).")
        }
    }

    private fun partDone() {
        log("YÜKLEME: parça $part/$totalParts onaylandı")
        progress(part * 100 / totalParts)
        if (part == totalParts) return end(null)
        part++
        sendPart()
    }

    /** Oturum kapanırken çağrılır. */
    fun abort(reason: String) = end(reason)

    private fun md5() = MessageDigest.getInstance("MD5").digest(file)

    private fun arm() {
        if (step == Step.DONE) return
        main.removeCallbacks(timeout)
        main.postDelayed(timeout, STEP_TIMEOUT_MS)
    }

    private fun end(error: String?) {
        if (step == Step.DONE) return
        step = Step.DONE
        main.removeCallbacks(timeout)
        finished(error)
    }

    private companion object {
        const val TYPE_WATCHFACE = 4
    }
}

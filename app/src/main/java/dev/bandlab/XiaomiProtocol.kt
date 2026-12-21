/*
 * Xiaomi bileklik doğrulama ve mesaj biçimi.
 * Copyright (C) 2023-2024 Andreas Shimokawa, José Rebelo, Yoran Vulker
 * Lisans: GNU AGPL v3 veya sonrası. https://www.gnu.org/licenses/agpl-3.0.html
 */
package dev.bandlab

import org.bouncycastle.crypto.engines.AESEngine
import org.bouncycastle.crypto.modes.CCMBlockCipher
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.KeyParameter
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** İhtiyacımız kadar protobuf: varint, fixed32 ve uzunluk önekli alanlar. */
object Proto {
    class Writer {
        private val out = ByteArrayOutputStream()

        private fun raw(value: Long) {
            var v = value
            while (v and 0x7FL.inv() != 0L) {
                out.write(((v and 0x7F) or 0x80).toInt())
                v = v ushr 7
            }
            out.write(v.toInt())
        }

        fun int(field: Int, value: Int) = apply { raw((field shl 3).toLong()); raw(value.toLong()) }

        /** sint32: işaretli sayılar zigzag ile kodlanır. */
        fun sint(field: Int, value: Int) = int(field, (value shl 1) xor (value shr 31))

        fun float(field: Int, value: Float) = apply {
            raw(((field shl 3) or 5).toLong())
            out.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putFloat(value).array())
        }

        fun bytes(field: Int, value: ByteArray) = apply {
            raw(((field shl 3) or 2).toLong())
            raw(value.size.toLong())
            out.write(value)
        }

        fun string(field: Int, value: String) = bytes(field, value.toByteArray())

        fun message(field: Int, build: Writer.() -> Unit) = bytes(field, Writer().apply(build).done())

        fun done(): ByteArray = out.toByteArray()
    }

    /** Alan numarası -> değer (varint için Long, uzunluk önekli için ByteArray). Tekrarlanan alanda sonuncusu kalır. */
    fun parse(data: ByteArray): Map<Int, Any> =
        HashMap<Int, Any>().also { fields -> walk(data) { field, value -> fields[field] = value } }

    /** Tekrarlanan, uzunluk önekli bir alanın bütün değerleri. */
    fun repeated(data: ByteArray, field: Int): List<ByteArray> =
        ArrayList<ByteArray>().also { found ->
            walk(data) { number, value -> if (number == field && value is ByteArray) found.add(value) }
        }

    private fun walk(data: ByteArray, visit: (Int, Any) -> Unit) {
        var pos = 0
        fun varint(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                require(pos < data.size && shift < 64) { "bozuk protobuf" }
                val b = data[pos++].toInt()
                result = result or ((b and 0x7F).toLong() shl shift)
                if (b and 0x80 == 0) return result
                shift += 7
            }
        }
        fun take(n: Int): ByteArray {
            require(n >= 0 && pos + n <= data.size) { "bozuk protobuf" }
            return data.copyOfRange(pos, pos + n).also { pos += n }
        }
        while (pos < data.size) {
            val tag = varint().toInt()
            val value: Any = when (tag and 7) {
                0 -> varint()
                1 -> take(8)
                2 -> take(varint().toInt())
                5 -> take(4)
                else -> throw IllegalArgumentException("bilinmeyen protobuf tipi ${tag and 7}")
            }
            visit(tag ushr 3, value)
        }
    }

    fun Map<Int, Any>.sub(field: Int): Map<Int, Any>? = (this[field] as? ByteArray)?.let { parse(it) }
    fun Map<Int, Any>.num(field: Int): Int? = (this[field] as? Long)?.toInt()
    fun Map<Int, Any>.blob(field: Int): ByteArray? = this[field] as? ByteArray
    fun Map<Int, Any>.text(field: Int): String? = blob(field)?.toString(Charsets.UTF_8)
}

class SessionKeys(
    val decryptionKey: ByteArray,
    val encryptionKey: ByteArray,
    private val decryptionNonce: ByteArray,
    private val encryptionNonce: ByteArray,
) {
    private fun ccm(encrypt: Boolean, key: ByteArray, prefix: ByteArray, counter: Int, data: ByteArray): ByteArray {
        val nonce = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            .put(prefix).putInt(0).putInt(counter).array()
        val cipher = CCMBlockCipher.newInstance(AESEngine.newInstance())
        cipher.init(encrypt, AEADParameters(KeyParameter(key), 32, nonce))
        val out = ByteArray(cipher.getOutputSize(data.size))
        val written = cipher.processBytes(data, 0, data.size, out, 0)
        cipher.doFinal(out, written)
        return out
    }

    fun encrypt(data: ByteArray, counter: Int) = ccm(true, encryptionKey, encryptionNonce, counter, data)

    /** MAC tutmazsa istisna fırlatır; yani çözülebilen mesaj anahtarların doğru olduğunu gösterir. */
    fun decrypt(data: ByteArray) = ccm(false, decryptionKey, decryptionNonce, 0, data)
}

object XiaomiAuth {
    const val TYPE_AUTH = 1
    const val CMD_NONCE = 26
    const val CMD_AUTH = 27

    fun hmac(key: ByteArray, data: ByteArray): ByteArray =
        Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal(data)
        }

    fun deriveKeys(authKey: ByteArray, phoneNonce: ByteArray, watchNonce: ByteArray): SessionKeys {
        val prk = hmac(phoneNonce + watchNonce, authKey)
        val info = "miwear-auth".toByteArray()
        val material = ByteArrayOutputStream()
        var block = ByteArray(0)
        var counter = 1
        while (material.size() < 64) {
            block = hmac(prk, block + info + byteArrayOf(counter++.toByte()))
            material.write(block)
        }
        val m = material.toByteArray()
        return SessionKeys(
            decryptionKey = m.copyOfRange(0, 16),
            encryptionKey = m.copyOfRange(16, 32),
            decryptionNonce = m.copyOfRange(32, 36),
            encryptionNonce = m.copyOfRange(36, 40),
        )
    }

    fun command(type: Int, subtype: Int, body: Proto.Writer.() -> Unit = {}): ByteArray =
        Proto.Writer().int(1, type).int(2, subtype).apply(body).done()

    /** 1. adım: telefonun rastgele sayısını gönder. */
    fun nonceCommand(phoneNonce: ByteArray) = command(TYPE_AUTH, CMD_NONCE) {
        message(3) { message(30) { bytes(1, phoneNonce) } }
    }

    /** 2. adım: iki tarafın da anahtarı bildiğini kanıtla. */
    fun confirmCommand(
        keys: SessionKeys,
        phoneNonce: ByteArray,
        watchNonce: ByteArray,
        apiLevel: Int,
        phoneModel: String,
        region: String,
    ): ByteArray {
        val deviceInfo = Proto.Writer()
            .int(1, 0)
            .float(2, apiLevel.toFloat())
            .string(3, phoneModel)
            .int(4, 224)
            .string(5, region)
            .done()
        return command(TYPE_AUTH, CMD_AUTH) {
            message(3) {
                message(32) {
                    bytes(1, hmac(keys.encryptionKey, phoneNonce + watchNonce))
                    bytes(2, keys.encrypt(deviceInfo, 0))
                }
            }
        }
    }
}

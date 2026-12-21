/*
 * BLE oturumu ve paket çerçevesi (Xiaomi "protokol V1").
 * Copyright (C) 2023-2024 Andreas Shimokawa, José Rebelo, Yoran Vulker
 * Lisans: GNU AGPL v3 veya sonrası. https://www.gnu.org/licenses/agpl-3.0.html
 */
package dev.bandlab

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.format.DateFormat
import dev.bandlab.Proto.blob
import dev.bandlab.Proto.num
import dev.bandlab.Proto.sub
import dev.bandlab.Proto.text
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID

private fun uuid(short: String) = UUID.fromString("0000$short-0000-1000-8000-00805f9b34fb")

private val SERVICE = uuid("fe95")
private val CHAR_COMMAND_READ = uuid("0051")
private val CHAR_COMMAND_WRITE = uuid("0052")
private val CHAR_ACTIVITY = uuid("0053")
private val CHAR_UPLOAD = uuid("0055")
private val CCCD = uuid("2902")

private const val TYPE_SYSTEM = 2
private const val CMD_BATTERY = 1
private const val CMD_DEVICE_INFO = 2
private const val CMD_CLOCK = 3
private const val TYPE_HEALTH = 8
// Kayıt komutları. "Alındı" onayı (alt=5) yalnızca [BandSession.ackRecords] açıksa ve gün telefona
// saklandıktan sonra gönderilir; bileklik onaylanan dosyayı hafızasından siler.
private const val CMD_RECORDS_TODAY = 1
private const val CMD_RECORDS_PAST = 2
private const val CMD_RECORD_REQUEST = 3
private const val CMD_RECORD_ACK = 5
private const val RECORD_TIMEOUT_MS = 8_000L
private const val RECORD_REFRESH_MS = 60_000L
private const val CMD_REALTIME_START = 45
private const val CMD_REALTIME_STOP = 46
private const val CMD_REALTIME_EVENT = 47
private const val TIMEOUT_MS = 20_000L
private const val CHUNK_ACK_TIMEOUT_MS = 5_000L
private const val TYPE_WATCHFACE = 4
/** Listeleme, geçiş ve yükleme ([WatchfaceUpload]). Silme komutu yok. */
private const val CMD_WATCHFACE_LIST = 0
private const val CMD_WATCHFACE_SET = 1
private const val CMD_WATCHFACE_INSTALL = 4
private const val CMD_WATCHFACE_INSTALL_FINISH = 5
private const val TYPE_DATA_UPLOAD = 22
private const val CMD_UPLOAD_START = 0
/** Son parçadan sonra yüzü seçmeden önceki bekleme. */
private const val AFTER_UPLOAD_MS = 2_000L
private const val MAX_FACE_BYTES = 2_000_000
private val FACE_MAGIC = byteArrayOf(0xAF.toByte(), 0xAF.toByte(), 0xAF.toByte(), 0x02)

data class LiveStats(val heartRate: Int, val steps: Int, val calories: Int)

/** Bileklikte yüklü bir saat yüzü. */
data class Watchface(val id: String, val name: String, val active: Boolean)

/** Oturumun arayüze bildirdikleri. Hepsi ana iş parçacığında çağrılır. */
interface BandListener {
    fun onReady()
    fun onDeviceInfo(model: String, firmware: String)
    fun onBattery(percent: Int)
    fun onLive(stats: LiveStats)
    /** Bileklikte günlük kaydı olan tarihler (yyyy-MM-dd, eskiden yeniye). */
    fun onDays(dates: List<String>)

    /** Bu oturumun okuduğu günün verisi. Dönüş true ise gün telefona saklandı (bilekliğe onay gönderilebilir). */
    fun onDay(day: DayData): Boolean

    /** Bileklik bu güne ait okunabilir bir dosya göndermedi. */
    fun onDayFailed(date: String)

    /** Listedeki elle ölçüm dosyaları: dosya kimliği -> tarih. */
    fun onManualFiles(files: Map<String, String>)

    fun onMeasurements(fileKey: String, measurements: List<Measurement>)

    /** Bileklik çalan müziği soruyor. */
    fun onMusicRequest()

    fun onMusicButton(button: MusicButton, volume: Int)

    /** Bileklik hava durumu istiyor. */
    fun onWeatherRequest()

    /** Bileklikte yüklü saat yüzleri. */
    fun onWatchfaces(faces: List<Watchface>)

    /** Bilekliğin uyku dosyasından bir oturum çıktı. [fileKey] dosyanın kimliğidir. */
    fun onSleep(fileKey: String, session: SleepSession)

    /** Bilekliğin alarm listesi ve en çok alarm sayısı. */
    fun onAlarms(alarms: List<BandAlarm>, max: Int)

    /** Kullanıcı bilgisi yazma komutuna bilekliğin yanıtı. */
    fun onProfileReply(status: Int?)

    /** Saat yüzü yüklemesinin durumu. */
    fun onUpload(status: String, running: Boolean)

    /** Bağlantı kapandı. [reason] doluysa bir hata yüzündendir. */
    fun onClosed(reason: String?)
}

/**
 * Tüm durum ana iş parçacığında tutulur; GATT geri çağrıları oraya aktarılır.
 *
 * Her oturum tek bir günün kayıtlarını okur ([requestedDay], null ise en yeni gün): 8 Active'de
 * onay gönderilmeden bir bağlantıda başka bir günün dosyaları istenince yanıt gelmedi.
 * Başka gün için yeni oturum açılır; arada ne kadar bekleneceğine arayüz karar verir.
 */
@SuppressLint("MissingPermission")
@Suppress("DEPRECATION")
class BandSession(
    private val context: Context,
    private val authKey: ByteArray,
    private val log: (String) -> Unit,
    private val listener: BandListener,
    private val requestedDay: String? = null,
    /** true ise o günün elle ölçüm dosyası diğer dosyalardan önce istenir. */
    private val measurementsFirst: Boolean = false,
    /**
     * true ise çözülen her dosya için bilekliğe "aldım" onayı (alt tip 5) gönderilir; bileklik
     * onaylanan dosyayı kendi hafızasından silebilir. Kapalıyken kayıtlar bileklikte kalır;
     * ana ekran bu seçeneği Geliştirici sayfasındaki ayardan alır (varsayılan açık).
     */
    private val ackRecords: Boolean = false,
) {
    private val main = Handler(Looper.getMainLooper())
    private var gatt: BluetoothGatt? = null
    private val operations = ArrayDeque<Pair<String, (BluetoothGatt) -> Boolean>>()
    private var busy = false

    private val phoneNonce = ByteArray(16).also { SecureRandom().nextBytes(it) }
    private var keys: SessionKeys? = null
    private var authenticated = false
    private var sendIndex = 1 // 0 doğrulama adımında kullanılır
    private var mtu = 23

    private var lastLiveLine = ""
    /** Bu bağlantıda bilekliğin listelediği saat yüzleri. */
    private var watchfaces: List<Watchface> = emptyList()
    private var upload: WatchfaceUpload? = null
    /** Parçalı aktarım durumu her kanal için ayrıdır. */
    private class Incoming {
        var expected = 0
        val chunks = HashMap<Int, ByteArray>()
    }
    private val incoming = HashMap<UUID, Incoming>()

    /** Bir dosyadan okunanlar: özet dosyasından adım ya da ayrıntı dosyasından dakikalar. */
    private class FileData(val summarySteps: Int? = null, val minutes: List<MinuteSample>? = null)

    private val recordQueue = ArrayDeque<RecordId>()
    private var currentRecord: RecordId? = null
    private val recordData = ByteArrayOutputStream()
    private val listed = ArrayList<RecordId>()
    /** Bu oturumda okunan uyku dosyaları; her yenilemede yeniden istenmesin. */
    private val sleepRead = HashSet<String>()
    /** Dosya kimliği -> içerik. Aynı dosya yeniden okununca üzerine yazılır. */
    private val dayFiles = HashMap<String, FileData>()
    private var listing = false
    private var listLogged = false
    /** Bu bağlantıda okunan gün; ilk listede belirlenir. */
    private var sessionDay: String? = null
    private var realtimeStarted = false
    /** Okunmuş ama telefona henüz saklanmamış gün dosyaları; saklanınca onaylanır. */
    private val pendingAcks = ArrayList<RecordId>()
    private val refreshRecords = Runnable { requestRecords() }
    private val recordTimeout = Runnable {
        log("Kayıt yanıtı gelmedi, atlanıyor.")
        if (listing) queueAfterList() else finishRecord()
    }

    private val timeout = Runnable { fail("Zaman aşımı: bileklik yanıt vermedi.") }

    /** Parçalı gönderimde onay beklenen veri; o sırada gelen diğer mesajlar [outbox]'ta bekler. */
    private var chunking: ByteArray? = null
    private val outbox = ArrayDeque<ByteArray>()
    private val chunkTimeout = Runnable {
        log("Parçalı mesaj onaylanmadı, vazgeçildi.")
        chunkDone()
    }

    /** Doğrulanmış ve açık mı; komutlar yalnızca bu durumda gönderilir. */
    private val usable get() = gatt != null && authenticated

    fun start(device: BluetoothDevice) {
        log("--- Doğrulama oturumu başlıyor ---")
        val opened = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        if (opened == null) {
            // Bluetooth kapalıyken bağlantı hiç açılmaz; kapanışı bildir ki üst katman yeniden denesin.
            log("HATA: Bluetooth bağlantısı açılamadı (Bluetooth kapalı olabilir).")
            listener.onClosed("Bluetooth bağlantısı açılamadı.")
            return
        }
        gatt = opened
        main.postDelayed(timeout, TIMEOUT_MS)
    }

    /** Canlı akışı durdurup kısa süre sonra bağlantıyı kapatır. */
    fun stop() {
        if (gatt != null && authenticated) {
            send(XiaomiAuth.command(TYPE_HEALTH, CMD_REALTIME_STOP))
            main.postDelayed({ close() }, 500)
        } else {
            close()
        }
    }

    /** Bilekliğin saatini telefonun saatine ayarlar (her bağlantıda). */
    private fun setClock() {
        val now = Calendar.getInstance()
        // Saat dilimi farkları 15 dakikalık birimlerle gönderilir.
        val quarterHour = 15 * 60 * 1000
        send(XiaomiAuth.command(TYPE_SYSTEM, CMD_CLOCK) {
            message(4) { // Command.system
                message(4) { // System.clock
                    message(1) { // tarih
                        int(1, now.get(Calendar.YEAR))
                        int(2, now.get(Calendar.MONTH) + 1)
                        int(3, now.get(Calendar.DAY_OF_MONTH))
                    }
                    message(2) { // saat
                        int(1, now.get(Calendar.HOUR_OF_DAY))
                        int(2, now.get(Calendar.MINUTE))
                        int(3, now.get(Calendar.SECOND))
                        int(4, now.get(Calendar.MILLISECOND))
                    }
                    message(3) { // saat dilimi
                        sint(1, now.get(Calendar.ZONE_OFFSET) / quarterHour)
                        sint(2, now.get(Calendar.DST_OFFSET) / quarterHour)
                        string(3, now.timeZone.id)
                    }
                    int(4, if (DateFormat.is24HourFormat(context)) 0 else 1)
                }
            }
        })
        val sent = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).format(now.time)
        log("SAAT gönderildi: $sent (${now.timeZone.id})")
    }

    /** Bir sonraki dakikayı beklemeden kayıtları yeniden okur. Okuma sürüyorsa bir şey yapmaz. */
    fun refreshNow() {
        if (gatt == null || !authenticated) return
        requestRecords()
    }

    fun requestAlarms(): Boolean {
        if (!usable) return false
        send(BandMessages.alarmsGet())
        return true
    }

    /** Yeni alarm kurar; bileklik yanıtlayınca liste yeniden istenir. Var olan alarmlara dokunmaz. */
    fun createAlarm(hour: Int, minute: Int, repeat: Int, days: Int): Boolean {
        if (!usable || hour !in 0..23 || minute !in 0..59) return false
        send(BandMessages.alarmCreate(hour, minute, repeat, days))
        log("Alarm kurma komutu gönderildi.")
        return true
    }

    /** Adım hedefini ve kullanıcı bilgisini yazar. Yalnızca kullanıcının uygulamadaki onayıyla çağrılır. */
    fun sendProfile(profile: BandProfile): Boolean {
        if (!usable || upload != null) return false
        // Boy, kilo, doğum tarihi günlüğe yazılmaz.
        send(BandMessages.userInfo(profile))
        log("Kullanıcı bilgisi ve hedef komutu gönderildi.")
        return true
    }

    fun sendNotification(notification: BandNotification): Boolean {
        if (!usable) return false
        // İçerik günlüğe yazılmaz.
        send(
            BandMessages.notification(
                notification.copy(
                    app = notification.app.clip(24),
                    title = notification.title.clip(60),
                    body = notification.body.clip(200),
                ),
            ),
        )
        log("Bildirim gönderildi.")
        return true
    }

    fun sendMusic(state: MusicState): Boolean {
        if (!usable) return false
        send(BandMessages.music(state))
        return true
    }

    /** Konumu ekler (var olanlara dokunmaz), şu anki durumu ve günlük tahmini gönderir. */
    fun sendWeather(report: WeatherReport): Boolean {
        if (!usable) return false
        send(BandMessages.weatherAddLocation(report))
        send(BandMessages.weatherCurrent(report))
        send(BandMessages.weatherDaily(report))
        log("Hava durumu gönderiliyor (${report.days.size} günlük tahmin).")
        return true
    }

    /** Yalnızca bilekliğin listelediği bir yüze geçer. */
    fun setWatchface(id: String): Boolean {
        val face = watchfaces.firstOrNull { it.id == id }
        if (!usable || face == null || upload != null) return false
        send(XiaomiAuth.command(TYPE_WATCHFACE, CMD_WATCHFACE_SET) {
            message(6) { string(2, face.id) } // Command.watchface -> watchfaceId
        })
        log("Saat yüzü değiştiriliyor: ${face.name} (${face.id})")
        return true
    }

    /**
     * Saat yüzü dosyasını yükler ve bitince o yüzü seçer. Kayıt okuma sürerken ya da
     * yüz listesi gelmeden başlamaz. Başlayamazsa nedeni döner.
     */
    fun installWatchface(id: String, file: ByteArray): String? {
        val session = keys
        if (!usable || session == null) return "Bileklik bağlı değil."
        if (upload != null) return "Zaten bir yükleme sürüyor."
        if (listing || currentRecord != null) return "Kayıtlar okunuyor, birkaç saniye sonra tekrar dene."
        if (watchfaces.isEmpty()) return "Saat yüzü listesi henüz gelmedi."
        if (watchfaces.any { it.id == id }) return "Bu yüz bileklikte zaten yüklü."
        if (id.isEmpty() || !id.all(Char::isDigit)) return "Geçersiz yüz kimliği."
        if (file.size !in 0x1A..MAX_FACE_BYTES || !file.copyOf(4).contentEquals(FACE_MAGIC)) {
            return "Dosya 8 Active saat yüzü biçiminde değil."
        }
        // Yükleme sırasında kayıt yenileme ve canlı akış durur.
        main.removeCallbacks(refreshRecords)
        send(XiaomiAuth.command(TYPE_HEALTH, CMD_REALTIME_STOP))
        realtimeStarted = false
        upload = WatchfaceUpload(
            faceId = id,
            file = file,
            keys = session,
            maxWrite = mtu - 3,
            sendCommand = ::send,
            writeData = { write(CHAR_UPLOAD, it) },
            log = log,
            progress = { listener.onUpload("Yükleniyor: %$it", true) },
            finished = ::uploadFinished,
        )
        listener.onUpload("Yükleme başlıyor…", true)
        upload?.start()
        return null
    }

    private fun uploadFinished(error: String?) {
        val done = upload ?: return
        if (error != null) {
            upload = null
            log("YÜKLEME BAŞARISIZ: $error")
            listener.onUpload("Yükleme olmadı: $error", false)
            if (usable) pump()
            return
        }
        log("YÜKLEME: bütün parçalar onaylandı.")
        listener.onUpload("Dosya gönderildi, yüz seçiliyor…", true)
        main.postDelayed({
            if (upload !== done || !usable) return@postDelayed
            upload = null
            send(XiaomiAuth.command(TYPE_WATCHFACE, CMD_WATCHFACE_SET) {
                message(6) { string(2, done.faceId) }
            })
            listener.onUpload("Dosya gönderildi. Sonuç yüz listesinden kontrol ediliyor.", false)
            pump()
        }, AFTER_UPLOAD_MS)
    }

    fun close(reason: String? = null) {
        upload?.let {
            upload = null // uploadFinished bu durumda bir şey yapmaz
            it.abort("Bağlantı kapandı.")
            log("YÜKLEME YARIDA KALDI: bağlantı kapandı.")
            listener.onUpload("Yükleme yarıda kaldı: bağlantı kapandı.", false)
        }
        main.removeCallbacks(chunkTimeout)
        chunking = null
        outbox.clear()
        main.removeCallbacks(timeout)
        main.removeCallbacks(recordTimeout)
        main.removeCallbacks(refreshRecords)
        operations.clear()
        busy = false
        val open = gatt ?: return
        gatt = null
        open.disconnect()
        open.close()
        log("Oturum kapatıldı.")
        listener.onClosed(reason)
    }

    private fun fail(reason: String) {
        log("HATA: $reason")
        close(reason)
    }


    private fun enqueue(name: String, operation: (BluetoothGatt) -> Boolean) {
        operations.add(name to operation)
        runNext()
    }

    private fun runNext() {
        val g = gatt ?: return
        if (busy) return
        val (name, operation) = operations.removeFirstOrNull() ?: return
        busy = true
        if (!operation(g)) fail("GATT işlemi başlatılamadı: $name")
    }

    private fun operationDone(status: Int) {
        if (status != BluetoothGatt.GATT_SUCCESS) return fail("GATT işlemi başarısız, status=$status")
        busy = false
        runNext()
    }

    private fun characteristic(g: BluetoothGatt, id: UUID) = g.getService(SERVICE)?.getCharacteristic(id)

    private fun enableNotify(id: UUID) = enqueue("bildirim $id") { g ->
        val c = characteristic(g, id) ?: return@enqueue false
        val descriptor = c.getDescriptor(CCCD) ?: return@enqueue false
        if (!g.setCharacteristicNotification(c, true)) return@enqueue false
        descriptor.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        g.writeDescriptor(descriptor)
    }

    private fun write(id: UUID, data: ByteArray) = enqueue("yazma $id") { g ->
        val c = characteristic(g, id) ?: return@enqueue false
        c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        c.value = data
        g.writeCharacteristic(c)
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) = onMain(g) {
            log("Bağlantı durumu=$newState status=$status")
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                if (!g.requestMtu(512)) fail("MTU isteği başlatılamadı.")
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                close("Bağlantı koptu (status=$status).")
            }
        }

        override fun onMtuChanged(g: BluetoothGatt, newMtu: Int, status: Int) = onMain(g) {
            mtu = if (status == BluetoothGatt.GATT_SUCCESS) newMtu else 23
            log("MTU=$mtu")
            if (!g.discoverServices()) fail("Servis keşfi başlatılamadı.")
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = onMain(g) {
            if (characteristic(g, CHAR_COMMAND_READ) == null) return@onMain fail("Xiaomi servisi bulunamadı.")
            listOf(CHAR_COMMAND_WRITE, CHAR_COMMAND_READ, CHAR_ACTIVITY, CHAR_UPLOAD).forEach { enableNotify(it) }
            log("Adım 1: telefon nonce'u gönderiliyor")
            send(XiaomiAuth.nonceCommand(phoneNonce))
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) =
            onMain(g) { operationDone(status) }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) =
            onMain(g) { operationDone(status) }

        @Deprecated("Android 13 öncesi için")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < 33) {
                val value = c.value?.copyOf() ?: return
                onMain(g) { receive(c.uuid, value) }
            }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            val copy = value.copyOf()
            onMain(g) { receive(c.uuid, copy) }
        }
    }

    private fun onMain(g: BluetoothGatt, block: () -> Unit) {
        main.post { if (gatt === g) block() }
    }


    private fun send(command: ByteArray) {
        if (chunking != null) {
            outbox.add(command)
            return
        }
        val session = keys
        if (!authenticated || session == null) {
            val packet = byteArrayOf(0, 0, 2, 2) + command
            if (packet.size > mtu - 3) return fail("Paket ${packet.size} bayt, MTU=$mtu için büyük.")
            return write(CHAR_COMMAND_WRITE, packet)
        }
        val index = sendIndex++
        val encrypted = session.encrypt(command, index)
        if (encrypted.size + 6 <= mtu - 3) {
            val header = ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN)
                .putShort(0).put(2).put(1).putShort(index.toShort()).array()
            return write(CHAR_COMMAND_WRITE, header + encrypted)
        }
        // Tek pakete sığmıyor. Önce parça sayısı bildirilir; bileklik onaylayınca parçalar gider.
        val payload = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(index.toShort()).array() + encrypted
        val count = (payload.size + chunkSize - 1) / chunkSize
        chunking = payload
        write(
            CHAR_COMMAND_WRITE,
            ByteBuffer.allocate(6).order(ByteOrder.LITTLE_ENDIAN)
                .putShort(0).put(0).put(1).putShort(count.toShort()).array(),
        )
        main.postDelayed(chunkTimeout, CHUNK_ACK_TIMEOUT_MS)
    }

    /** Bir parçadaki veri: ATT başlığı (3) ve parça sırası (2) düşülür. */
    private val chunkSize get() = mtu - 5

    private fun handleSendAck(kind: Int) {
        val payload = chunking ?: return
        when (kind) {
            1 -> { // başlayabilirsin
                var number = 1
                var offset = 0
                while (offset < payload.size) {
                    val end = minOf(offset + chunkSize, payload.size)
                    val header = byteArrayOf((number and 0xFF).toByte(), (number shr 8).toByte())
                    write(CHAR_COMMAND_WRITE, header + payload.copyOfRange(offset, end))
                    offset = end
                    number++
                }
                main.removeCallbacks(chunkTimeout)
                main.postDelayed(chunkTimeout, CHUNK_ACK_TIMEOUT_MS)
            }
            0 -> { // hepsi alındı
                log("Parçalı mesaj bilekliğe ulaştı (${payload.size} bayt).")
                chunkDone()
            }
            else -> {
                log("Bileklik parçalı mesajı reddetti, kod=$kind")
                chunkDone()
            }
        }
    }

    private fun chunkDone() {
        main.removeCallbacks(chunkTimeout)
        chunking = null
        while (chunking == null && usable) send(outbox.removeFirstOrNull() ?: break)
    }

    private fun receive(from: UUID, value: ByteArray) {
        if (from == CHAR_UPLOAD) {
            upload?.onData(value)
            return
        }
        if (from != CHAR_COMMAND_READ && from != CHAR_COMMAND_WRITE && from != CHAR_ACTIVITY) return
        if (value.size < 3) return
        val buffer = ByteBuffer.wrap(value).order(ByteOrder.LITTLE_ENDIAN)
        val state = incoming.getOrPut(from) { Incoming() }
        val chunk = buffer.short.toInt()
        if (chunk != 0) {
            if (chunk < 1 || chunk > state.expected) return
            state.chunks[chunk] = value.copyOfRange(2, value.size)
            if (currentRecord != null) restartRecordTimeout()
            if (state.chunks.size == state.expected) {
                write(from, byteArrayOf(0, 0, 1, 0))
                val whole = ByteArrayOutputStream()
                for (i in 1..state.expected) whole.write(state.chunks.getValue(i))
                state.expected = 0
                state.chunks.clear()
                // Doğrulamadan sonra parçalı mesajlar şifrelidir.
                handlePayload(from, whole.toByteArray(), encrypted = authenticated)
            }
            return
        }
        when (value[2].toInt()) {
            0 -> { // parçalı aktarım başlıyor: [0000][00][şifreli?][adet]
                if (value.size < 6) return
                state.expected = (value[4].toInt() and 0xFF) or ((value[5].toInt() and 0xFF) shl 8)
                state.chunks.clear()
                write(from, byteArrayOf(0, 0, 1, 1))
            }
            1 -> handleSendAck(value.getOrNull(3)?.toInt() ?: return) // parçalı gönderimimizin onayı
            2 -> { // tek paketlik mesaj: [0000][02][şifreli?][veri]
                if (value.size < 4) return
                write(from, byteArrayOf(0, 0, 3, 0))
                handlePayload(from, value.copyOfRange(4, value.size), encrypted = value[3].toInt() == 1)
            }
            3 -> { // gönderdiğimiz mesajın onayı
                val result = value.getOrNull(3)?.toInt() ?: 0
                if (result != 0) log("Bileklik mesajı reddetti, kod=$result")
            }
        }
    }

    private fun handlePayload(from: UUID, payload: ByteArray, encrypted: Boolean) {
        runCatching {
            val plain = if (encrypted) {
                (keys ?: error("anahtar yokken şifreli mesaj")).decrypt(payload)
            } else {
                payload
            }
            if (from == CHAR_ACTIVITY) handleRecordPiece(plain) else handleCommand(Proto.parse(plain), encrypted)
        }.onFailure { fail("Mesaj işlenemedi: ${it.javaClass.simpleName} ${it.message}") }
    }

    private fun handleCommand(command: Map<Int, Any>, encrypted: Boolean) {
        val type = command.num(1)
        val subtype = command.num(2)
        if (type != TYPE_HEALTH) {
            val status = command.num(100)?.let { " durum=$it" }.orEmpty()
            log("Gelen komut tip=$type alt=$subtype şifreli=$encrypted$status")
        }
        when {
            type == TYPE_MUSIC && subtype == CMD_MUSIC_GET -> listener.onMusicRequest()

            type == TYPE_MUSIC && subtype == CMD_MUSIC_BUTTON -> {
                val (button, volume) = BandMessages.musicButton(command) ?: return
                log("Bileklikten müzik düğmesi: ${button.title}")
                listener.onMusicButton(button, volume)
            }

            type == TYPE_WEATHER && subtype == CMD_WEATHER_CONDITIONS_REQUEST -> listener.onWeatherRequest()

            type == TYPE_SCHEDULE && subtype == CMD_ALARMS_GET -> {
                val (alarms, max) = BandMessages.alarms(command) ?: return
                log("Bilekliğin alarm sayısı: ${alarms.size} / $max")
                listener.onAlarms(alarms, max)
            }

            type == TYPE_SCHEDULE && subtype == CMD_ALARMS_CREATE -> requestAlarms()

            type == XiaomiAuth.TYPE_AUTH && subtype == XiaomiAuth.CMD_NONCE -> onWatchNonce(command)

            type == XiaomiAuth.TYPE_AUTH && subtype == XiaomiAuth.CMD_AUTH -> {
                val status = command.sub(3)?.num(8) ?: command.num(100)
                if (keys == null) return fail("Beklenmeyen doğrulama yanıtı.")
                if (status != null && status != 0 && status != 1) return fail("Doğrulama reddedildi, durum=$status")
                authenticated = true
                log("DOĞRULAMA YANITI ALINDI (durum=$status). Şifreli pil sorgusu gönderiliyor.")
                send(XiaomiAuth.command(TYPE_SYSTEM, CMD_DEVICE_INFO))
                send(XiaomiAuth.command(TYPE_SYSTEM, CMD_BATTERY))
            }

            type == TYPE_SYSTEM && subtype == CMD_DEVICE_INFO -> {
                val info = command.sub(4)?.sub(3) ?: return
                // Seri numarası bilerek yazdırılmıyor.
                log("CİHAZ model=${info.text(4)} yazılım=${info.text(2)}")
                listener.onDeviceInfo(info.text(4).orEmpty(), info.text(2).orEmpty())
            }

            type == TYPE_SYSTEM && subtype == CMD_BATTERY -> {
                val battery = command.sub(4)?.sub(2)?.sub(1) ?: return fail("Pil yanıtı boş.")
                log("PİL %${battery.num(1)} (durum=${battery.num(2)})")
                battery.num(1)?.let(listener::onBattery)
                main.removeCallbacks(timeout)
                listener.onReady()
                log("=== BAŞARILI: veri bileklikten şifreli kanal üzerinden okundu ===")
                // Saat yanlışken listede bugüne ait kayıt yoktu; o yüzden listeden önce ayarlanır.
                setClock()
                send(XiaomiAuth.command(TYPE_WATCHFACE, CMD_WATCHFACE_LIST))
                requestRecords()
            }

            type == TYPE_WATCHFACE && subtype == CMD_WATCHFACE_LIST -> {
                // Command.watchface (6) -> watchfaceList (1) -> tekrarlanan WatchfaceInfo (1)
                val list = command.sub(6)?.blob(1) ?: return log("Saat yüzü listesi boş.")
                watchfaces = Proto.repeated(list, 1).map { Proto.parse(it) }.mapNotNull {
                    val id = it.text(1) ?: return@mapNotNull null
                    Watchface(id, it.text(2) ?: id, it.num(3) == 1)
                }
                log("Saat yüzü sayısı: ${watchfaces.size}")
                watchfaces.forEach { log("  YÜZ id=${it.id} ad=${it.name} etkin=${it.active}") }
                listener.onWatchfaces(watchfaces)
            }

            type == TYPE_WATCHFACE && subtype == CMD_WATCHFACE_SET -> {
                log("Saat yüzü yanıtı: onay=${command.sub(6)?.num(4)}")
                // Sonuç, bilekliğin yeni listesinden doğrulanır.
                send(XiaomiAuth.command(TYPE_WATCHFACE, CMD_WATCHFACE_LIST))
            }

            type == TYPE_WATCHFACE && subtype == CMD_WATCHFACE_INSTALL -> upload?.onInstallReply(command)

            type == TYPE_DATA_UPLOAD && subtype == CMD_UPLOAD_START -> upload?.onUploadReply(command)

            type == TYPE_WATCHFACE && subtype == CMD_WATCHFACE_INSTALL_FINISH -> {
                // Command.watchface (6) -> watchfaceInstallFinish (7). Alanların anlamı bilinmiyor.
                val finish = command.sub(6)?.sub(7)
                log("Kurulum sonu bildirimi: yüz=${finish?.text(1)} alan2=${finish?.num(2)} " +
                    "alan3=${finish?.num(3)} alan4=${finish?.num(4)}")
                if (upload == null) send(XiaomiAuth.command(TYPE_WATCHFACE, CMD_WATCHFACE_LIST))
            }

            type == TYPE_HEALTH && subtype == CMD_USER_INFO_SET -> {
                log("Kullanıcı bilgisi yanıtı: durum=${command.num(100)}")
                listener.onProfileReply(command.num(100))
            }

            type == TYPE_HEALTH && subtype == CMD_RECORDS_TODAY -> {
                if (!listing) return
                addRecordList("bugün", command)
                // Ardından geçmiş kayıtların listesi de istenir.
                send(XiaomiAuth.command(TYPE_HEALTH, CMD_RECORDS_PAST))
                restartRecordTimeout()
            }

            type == TYPE_HEALTH && subtype == CMD_RECORDS_PAST -> {
                if (!listing) return
                addRecordList("geçmiş", command)
                queueAfterList()
            }

            type == TYPE_HEALTH && subtype == CMD_REALTIME_EVENT -> {
                // Command.health (10) -> Health.realTimeStats (39)
                val stats = command.sub(10)?.sub(39) ?: return
                val live = LiveStats(
                    heartRate = stats.num(4) ?: 0,
                    steps = stats.num(1) ?: 0,
                    calories = stats.num(2) ?: 0,
                )
                // Saniyede bir geliyor; yalnızca değişince yaz. "ham" = alan numarası -> değer.
                val line = "CANLI nabız=${live.heartRate} adım=${live.steps} kalori=${live.calories} " +
                    "ham=${stats.toSortedMap()}"
                if (line != lastLiveLine) log(line)
                lastLiveLine = line
                listener.onLive(live)
            }
        }
    }


    private fun dateOf(seconds: Long): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date(seconds * 1000))

    /** Kayıt listesini ister; ilk bağlantıda ve sonra boşta kaldıkça dakikada bir çalışır. */
    private fun requestRecords() {
        if (listing || currentRecord != null || upload != null) return
        main.removeCallbacks(refreshRecords)
        listing = true
        listed.clear()
        log("Kayıt listesi isteniyor.")
        send(XiaomiAuth.command(TYPE_HEALTH, CMD_RECORDS_TODAY) {
            // Command.health (10) -> activitySyncRequestToday (5) -> alan 1 = 0
            message(10) { message(5) { int(1, 0) } }
        })
        restartRecordTimeout()
    }

    private fun addRecordList(name: String, command: Map<Int, Any>) {
        val ids = RecordId.list(command.sub(10)?.blob(2) ?: ByteArray(0))
        listed.addAll(ids)
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT)
        log("Kayıt listesi ($name): ${ids.size} dosya")
        // Dosya dökümü yalnızca bağlantının ilk okumasında yazılır.
        if (!listLogged) ids.sortedBy { it.timestamp }.forEach {
            log("  ${time.format(Date(it.timestamp * 1000))} tür=${it.type}/${it.subtype}/${it.detail} v${it.version}")
        }
    }

    private val RecordId.key get() = raw.joinToString("") { "%02x".format(it) }

    /**
     * Bir güne ait günlük ve elle ölçüm dosyaları. Sıra: dakikalık, elle ölçüm, özet;
     * [measurementsFirst] ise elle ölçüm en başa alınır.
     */
    private fun filesOf(date: String): List<RecordId> =
        listed.filter { (it.isDaily || it.isManual) && dateOf(it.timestamp) == date }
            .distinctBy { it.key }
            .sortedBy {
                when {
                    it.isManual -> if (measurementsFirst) -1 else 1
                    else -> it.detail * 2
                }
            }

    private fun queueAfterList() {
        main.removeCallbacks(recordTimeout)
        listing = false
        val dates = listed.filter { it.isDaily }.map { dateOf(it.timestamp) }.distinct().sorted()
        if (dates.isEmpty()) {
            log("Listede günlük kayıt yok.")
            return pump()
        }
        listLogged = true
        listener.onDays(dates)
        listener.onManualFiles(listed.filter { it.isManual }.associate { it.key to dateOf(it.timestamp) })
        val target = requestedDay ?: dates.last()
        val locked = sessionDay
        if (locked != null && locked != target) {
            return close("Yeni bir günün kaydı başladı; okumak için yeniden bağlan.")
        }
        if (locked == null) log("Kaydı olan gün sayısı: ${dates.size}, okunacak gün: $target")
        sessionDay = target
        recordQueue.clear()
        val dayFilesToRead = filesOf(target)
        // Uyku dosyaları gün dosyalarından önce okunur: sıranın sonu hep o günün dosyası olsun.
        if (dayFilesToRead.isNotEmpty()) {
            recordQueue.addAll(
                listed.filter { it.isSleep && it.key !in sleepRead }.distinctBy { it.key }.sortedBy { it.timestamp },
            )
        }
        recordQueue.addAll(dayFilesToRead)
        pump()
        // İstenen gün listede yoksa sessizce başka gün okunmaz. En sonda bildirilir.
        if (target !in dates) {
            log("$target bilekliğin listesinde yok.")
            listener.onDayFailed(target)
        }
    }

    private fun restartRecordTimeout() {
        main.removeCallbacks(recordTimeout)
        if (listing || currentRecord != null) main.postDelayed(recordTimeout, RECORD_TIMEOUT_MS)
    }

    /** Sıradaki dosyayı ister; sırada bir şey yoksa bir sonraki yenilemeyi kurar. */
    private fun pump() {
        if (listing || currentRecord != null) return
        main.removeCallbacks(refreshRecords)
        recordData.reset()
        val next = recordQueue.removeFirstOrNull()
        currentRecord = next
        if (next != null) {
            send(XiaomiAuth.command(TYPE_HEALTH, CMD_RECORD_REQUEST) { message(10) { bytes(2, next.raw) } })
            restartRecordTimeout()
        } else {
            startRealtime()
            main.postDelayed(refreshRecords, RECORD_REFRESH_MS)
        }
    }

    private fun startRealtime() {
        if (realtimeStarted) return
        realtimeStarted = true
        log("Canlı nabız akışı isteniyor.")
        send(XiaomiAuth.command(TYPE_HEALTH, CMD_REALTIME_START))
    }

    /** Geçerli dosya bitti (ya da yanıt gelmedi). Sırada dosya kalmadıysa gün bildirilir. */
    private fun finishRecord() {
        main.removeCallbacks(recordTimeout)
        val done = currentRecord ?: return
        currentRecord = null
        val last = recordQueue.isEmpty()
        if (last) startRealtime()
        pump()
        // En sonda bildirilir: dinleyici bu sırada oturumu kapatabilir.
        if (last) emitDay(dateOf(done.timestamp))
    }

    private fun emitDay(date: String) {
        val summaries = dayFiles.values.mapNotNull { it.summarySteps }
        val details = dayFiles.values.mapNotNull { it.minutes }
        val day = DayData(
            date = date,
            summarySteps = if (summaries.isEmpty()) null else summaries.sum(),
            samples = details.flatten().sortedBy { it.time },
            complete = details.size >= filesOf(date).count { it.isDaily && it.detail == 0 },
        )
        if (day.steps == null) {
            log("$date için kayıt okunamadı.")
            pendingAcks.clear()
            listener.onDayFailed(date)
        } else {
            log("GÜN $date adım=${day.steps} kcal=${day.activeCalories} mesafe=${day.distanceMeters} " +
                "dakika=${day.samples.size} tamam=${day.complete}")
            val saved = listener.onDay(day)
            if (saved) pendingAcks.forEach { ackRecord(it) }
            else log("Gün saklanmadı, kayıtlar bilekliğe onaylanmadı.")
        }
        pendingAcks.clear()
    }

    /** Parça: toplam(2) + sıra(2) + veri. */
    private fun handleRecordPiece(piece: ByteArray) {
        val record = currentRecord ?: return
        if (piece.size < 4) return
        val header = ByteBuffer.wrap(piece).order(ByteOrder.LITTLE_ENDIAN)
        val total = header.short.toInt()
        val number = header.short.toInt()
        if (number == 1) recordData.reset()
        recordData.write(piece, 4, piece.size - 4)
        restartRecordTimeout()
        if (number != total) return

        val data = recordData.toByteArray()
        if (!ActivityRecords.checksumOk(data) || !data.copyOfRange(0, 7).contentEquals(record.raw)) {
            // Süresi dolmuş eski bir isteğin geç yanıtı olabilir; zaman aşımı sırayı ilerletir.
            log("Kayıt bozuk ya da beklenmeyen dosya (${data.size} bayt).")
            return
        }
        runCatching {
            val date = dateOf(record.timestamp)
            if (record.isSleep) {
                sleepRead.add(record.key)
                val sleep = SleepRecords.parse(record, data)
                if (sleep == null) {
                    log("UYKU v${record.version} alt=${record.subtype} ${data.size} bayt: çözülemedi ya da süren uyku")
                } else {
                    log("UYKU v${record.version} alt=${record.subtype} ${data.size} bayt: ${sleep.total} dk")
                    listener.onSleep(record.key, sleep)
                }
            } else if (record.isManual) {
                val measured = ManualRecords.parse(record, data)
                if (measured == null) {
                    log("ELLE $date v${record.version} ${data.size} bayt: biçim tanınmadı")
                } else {
                    val counts = measured.groupingBy { it.kind.title }.eachCount()
                    log("ELLE $date v${record.version} ${data.size} bayt: ${measured.size} ölçüm $counts")
                    listener.onMeasurements(record.key, measured)
                }
            } else if (record.detail == 0) {
                val minutes = ActivityRecords.dailyDetails(record, data)
                if (minutes != null) {
                    dayFiles[record.key] = FileData(minutes = minutes)
                    val heart = minutes.mapNotNull { it.heartRate }
                    log("AYRINTI $date v${record.version} ${data.size} bayt: ${minutes.size} dk, " +
                        "adım=${minutes.sumOf { it.steps }}, nabız ${heart.size} dk " +
                        "(${heart.minOrNull()}-${heart.maxOrNull()}), " +
                        "SpO2 ${minutes.count { it.spo2 != null }} dk, stres ${minutes.count { it.stress != null }} dk")
                }
            } else if (record.detail == 1) {
                val steps = ActivityRecords.dailySummarySteps(record, data)
                log("ÖZET $date v${record.version} ${data.size} bayt: adım=$steps")
                if (steps != null) dayFiles[record.key] = FileData(summarySteps = steps)
            }
        }.onSuccess {
            // Gün dosyaları telefona saklandıktan sonra ([emitDay]), diğerleri hemen onaylanır.
            if (!record.isSleep && !record.isManual) pendingAcks.add(record) else ackRecord(record)
        }.onFailure { log("Kayıt çözülemedi: ${it.message}") }
        finishRecord()
    }

    /** Seçenek açıksa, sağlama toplamı ve çözümleme geçen dosyayı bilekliğe onaylar. */
    private fun ackRecord(record: RecordId) {
        if (!ackRecords) return
        log("Kayıt onaylanıyor: ${record.key}")
        send(XiaomiAuth.command(TYPE_HEALTH, CMD_RECORD_ACK) { message(10) { bytes(3, record.raw) } })
    }

    private fun onWatchNonce(command: Map<Int, Any>) {
        val verify = command.sub(3)?.sub(31) ?: return fail("Bileklik nonce göndermedi.")
        val watchNonce = verify.blob(1) ?: return fail("Bileklik nonce'u eksik.")
        val watchHmac = verify.blob(2) ?: return fail("Bileklik imzası eksik.")
        val session = XiaomiAuth.deriveKeys(authKey, phoneNonce, watchNonce)
        val expected = XiaomiAuth.hmac(session.decryptionKey, watchNonce + phoneNonce)
        if (!MessageDigest.isEqual(expected, watchHmac)) {
            return fail("İmza uyuşmadı: auth key bu bilekliğe ait değil.")
        }
        log("Adım 2: bileklik imzası doğru, auth key bu bilekliğe ait. Onay gönderiliyor.")
        keys = session
        send(
            XiaomiAuth.confirmCommand(
                session, phoneNonce, watchNonce,
                Build.VERSION.SDK_INT, Build.MODEL,
                Locale.getDefault().language.take(2).uppercase(Locale.ROOT),
            )
        )
    }
}

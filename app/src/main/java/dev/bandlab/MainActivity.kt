package dev.bandlab

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.PointF
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

private const val SCAN_MS = 15_000L
private const val RETRY_DELAY_MS = 2_000L
private const val AUTO_RECONNECT_DELAY_MS = 5_000L
private const val AUTO_RECONNECTS = 20
private const val COOLDOWN_MS = 30_000L
private const val ACK_RECORDS = "ack_records"
private const val NEXT_DAY_DELAY_MS = 500L
private const val LIVE_POINTS = 120
private const val LOG_LINES = 150

/** Ana ekran: bağlanır ve bileklikten gelen verileri gösterir. */
@SuppressLint("MissingPermission", "SetTextI18n")
class MainActivity : Activity() {
    private enum class State { IDLE, SEARCHING, CONNECTING, READY }

    private val main = Handler(Looper.getMainLooper())
    private val adapter by lazy { getSystemService(BluetoothManager::class.java).adapter }
    private val preferences by lazy { getSharedPreferences("bandlab", MODE_PRIVATE) }

    private var state = State.IDLE
    private var session: BandSession? = null
    private var scanCallback: ScanCallback? = null
    private var retriesLeft = 0
    /** Bağlantı kendiliğinden koparsa kalan otomatik yeniden bağlanma hakkı; kullanıcı keserse 0. */
    private var autoReconnectsLeft = 0
    private val liveHeart = ArrayDeque<Int>()
    private val logLines = ArrayDeque<String>()

    /** Kaydı olan günler (eskiden yeniye) ve okunanlar. Okunan günler telefonda saklanır. */
    private val store by lazy { DayStore(this) }
    private var days: List<String> = emptyList()
    /** Son bağlantıda bilekliğin listelediği günler; henüz bağlanılmadıysa boş. */
    private var bandDays: Set<String> = emptySet()
    private val dayCache = HashMap<String, StoredDay>()
    private val failedDays = HashSet<String>()
    /** null: her zaman en yeni gün gösterilir. */
    private var selectedDay: String? = null
    /** Açık (ya da açılacak) oturumun okuduğu gün; null en yeni gün. */
    private var sessionDay: String? = null
    private var lastDevice: BluetoothDevice? = null
    /** Açık oturum doğrulandı mı; öyleyse kapanışından sonra bekleme gerekir. */
    private var sessionUsed = false
    /** "Eksik günleri oku" sırasında bekleyen günler. */
    private val unreadQueue = ArrayDeque<String>()
    private var readingAll = false
    private lateinit var readAllButton: TextView
    private lateinit var dayLabel: TextView
    private lateinit var previousDay: TextView
    private lateinit var nextDay: TextView
    private lateinit var historyBars: DayBarsView

    private lateinit var statusView: TextView
    private lateinit var deviceView: TextView
    private lateinit var batteryView: TextView
    private lateinit var connectButton: TextView
    private lateinit var ring: StepRingView
    private lateinit var distanceView: TextView
    private lateinit var calorieView: TextView
    private lateinit var updatedView: TextView
    private lateinit var heartView: TextView
    private lateinit var ackButton: TextView
    private lateinit var heartRangeView: TextView
    private lateinit var liveChart: LineChartView
    private lateinit var dayChart: LineChartView
    private lateinit var hourBars: HourBarsView
    private lateinit var spo2View: TextView
    private lateinit var stressView: TextView
    private lateinit var refreshButton: TextView
    private lateinit var logView: TextView
    private lateinit var measurementList: TextView
    private lateinit var measurementButton: TextView
    private lateinit var faceList: LinearLayout
    /** Son bağlantıda bilekliğin listelediği saat yüzleri. */
    private var faces: List<Watchface> = emptyList()
    private lateinit var uploadButton: TextView
    private lateinit var uploadStatus: TextView
    private var uploading = false

    private val measurements by lazy { MeasurementStore(this) }
    /** Bileklikteki elle ölçüm dosyaları: dosya kimliği -> tarih (son bağlantıdaki liste). */
    private var manualFiles: Map<String, String> = emptyMap()
    /** Ölçüm dosyası önce istenecek gün ("Ölçümleri oku" ile); yoksa null. */
    private var measurementDay: String? = null
    private val sleepStore by lazy { SleepStore(this) }
    private val sleepCard by lazy { SleepCard(this) }
    private val weekCard by lazy { WeekCard(this) }
    private val compareCard by lazy { CompareCard(this, ::todayTotals, ::log) }
    private val goalCard by lazy {
        GoalCard(this, { session.takeIf { state == State.READY } }, { ring.goal }, ::log)
    }
    private val export by lazy {
        // Yalnızca sağlık kayıtları verilir; anahtar ve bileklik adresi CSV'ye giremez.
        ExportCard(this, { CsvExport.build(dayCache.values.map { it.day }, measurements.all(), sleepStore.all()) }, ::log)
    }
    private val alarms by lazy {
        AlarmCard(this, { session.takeIf { state == State.READY } }, ::log)
    }
    private val features by lazy {
        PhoneFeatures(this, { session.takeIf { state == State.READY } }, ::log)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        dayCache.putAll(store.load())
        days = dayCache.keys.sorted()
        setContentView(buildScreen())
        registerBackCallback()
        show(State.IDLE, "Bağlı değil")
        features.attach()
    }

    override fun onResume() {
        super.onResume()
        features.render() // Ayarlar'da verilen bildirim erişimi dönünce görünsün.
    }

    override fun onDestroy() {
        features.detach()
        disconnect()
        BandService.stop(this)
        super.onDestroy()
    }


    private lateinit var scroll: ScrollView
    private lateinit var home: LinearLayout
    private var openPage: LinearLayout? = null
    private lateinit var heartTile: TextView
    private lateinit var sleepTile: TextView

    private fun column() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(12), dp(16), dp(32))
    }

    private fun LinearLayout.put(view: View, top: Int = 12) =
        addView(view, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) })

    /** Alt sayfa: geri düğmeli başlık ve [fill] ile eklenen kartlar. */
    private fun page(title: String, fill: LinearLayout.() -> Unit): LinearLayout {
        val column = column()
        val bar = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        bar.addView(arrow("‹", "Geri") { showPage(null) }, LinearLayout.LayoutParams(dp(44), dp(44)))
        bar.addView(
            label(title, 22f, bold = true).apply { setPadding(dp(14), 0, 0, 0) },
            LinearLayout.LayoutParams(0, -2, 1f),
        )
        column.addView(bar)
        column.fill()
        return column
    }

    /** null: ana ekran. */
    private fun showPage(target: LinearLayout?) {
        openPage = target
        scroll.removeAllViews()
        scroll.addView(target ?: home)
        scroll.scrollTo(0, 0)
    }

    /** Geri: alt sayfadan ana ekrana döner, ana ekranda uygulamayı kapatır. */
    private fun handleBack() {
        if (openPage != null) showPage(null) else finish()
    }

    // Android 13+ (API 33+): geri hareketi yalnızca bu geri çağrısıyla gelir.
    private fun registerBackCallback() {
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                android.window.OnBackInvokedCallback { handleBack() }
            )
        }
    }

    // API 31-32 için eski geri tuşu yolu; 33+ üzerinde çağrılmaz.
    @SuppressLint("GestureBackNavigation")
    @Deprecated("API 33 öncesi geri tuşu.")
    override fun onBackPressed() = handleBack()

    private fun buildScreen(): View {
        val column = column()
        home = column
        val adder: (LinearLayout) -> Unit = { column.put(it) }

        // Alt sayfalar. Kartlar yalnızca bir kez kurulur; hangi sayfada olursa olsun güncellenir.
        val stepsPage = page("Adım geçmişi") {
            put(card {
                addView(label("Son 14 gün", 14f, Palette.muted))
                historyBars = DayBarsView(context) { index -> select(shownHistory()[index]) }
                addView(historyBars)
                addView(label("Tarihler bilekliğin o anki saatine göre.", 11f, Palette.muted))
                readAllButton = pill("Eksik günleri oku", Palette.track, Palette.text) { toggleReadAll() }
                addView(readAllButton, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
                addView(label("Bileklik her gün için ayrı bağlantı istiyor; gün başına yaklaşık 50 sn sürer.", 11f, Palette.muted))
            }, 16)
            put(card {
                addView(label("Saatlik adım", 14f, Palette.muted))
                hourBars = HourBarsView(context, Palette.steps)
                addView(hourBars)
            })
            compareCard.addCards { put(it) }
        }
        val weekPage = page("Haftalık özet") { weekCard.addCards { put(it, 16) } }
        val heartPage = page("Nabız") {
            put(card {
                addView(label("Canlı nabız", 14f, Palette.muted))
                heartView = label("-- bpm", 36f, Palette.heart, bold = true)
                addView(heartView)
                heartRangeView = label("Bağlanınca ölçüm başlar", 12f, Palette.muted)
                addView(heartRangeView)
                liveChart = LineChartView(context, Palette.heart, "Canlı nabız")
                addView(liveChart)
            }, 16)
            put(card {
                addView(label("Gün içi nabız (bileklik kaydı)", 14f, Palette.muted))
                dayChart = LineChartView(context, Palette.heart, "Gün içi nabız")
                addView(dayChart)
            })
        }
        val sleepPage = page("Uyku") { sleepCard.addCards { put(it, 16) } }
        val measurePage = page("Elle ölçümler") {
            put(card {
                measurementList = label("", 15f)
                addView(measurementList)
                measurementButton = pill("Ölçümleri oku", Palette.track, Palette.text) { readMeasurements() }
                addView(measurementButton, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
                addView(label("Bileklikte yaptığın nabız, SpO2 ve stres ölçümleri.", 11f, Palette.muted))
            }, 16)
        }
        val facePage = page("Saat yüzü") {
            put(card {
                faceList = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
                addView(faceList)
                uploadButton = pill("", Palette.track, Palette.text) { uploadFace() }
                addView(uploadButton, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
                uploadStatus = label("", 12f, Palette.muted)
                addView(uploadStatus)
                addView(label("Yüzler arasında geçiş yapar ve dosyadan yüz yükler; yüz silmez.", 11f, Palette.muted))
            }, 16)
        }
        val phonePage = page("Bildirim, müzik, hava") { features.addCards { put(it, 16) } }
        val alarmPage = page("Alarmlar") { alarms.addCards { put(it, 16) } }
        val settingsPage = page("Hedef ve veri") {
            goalCard.addCards { put(it, 16) }
            export.addCards { put(it) }
        }
        val devPage = page("Geliştirici") {
            logView = label("", 11f, Palette.muted).apply {
                setTextIsSelectable(true)
                visibility = View.GONE
            }
            put(pill("Günlüğü göster / gizle", Palette.card, Palette.text) {
                logView.visibility = if (logView.visibility == View.GONE) View.VISIBLE else View.GONE
            }, 16)
            ackButton = pill("", Palette.card, Palette.text) {
                preferences.edit().putBoolean(ACK_RECORDS, !preferences.getBoolean(ACK_RECORDS, true)).apply()
                renderAckButton()
            }
            renderAckButton()
            put(ackButton, 8)
            put(label(
                "Açıkken bir gün telefona saklandıktan sonra bileklikten silinir (bileklik hafızası dolmasın " +
                    "diye). Kapalıyken bağlantıda çoğu zaman yalnızca ilk dosya geliyor. Bir sonraki " +
                    "bağlantıdan itibaren geçerli.",
                11f, Palette.muted,
            ), 4)
            put(pill("BLE keşif araçları", Palette.card, Palette.text) {
                withPermissions {
                    disconnect()
                    startActivity(Intent(this@MainActivity, DiscoveryActivity::class.java))
                }
            }, 8)
            put(logView, 8)
        }

        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val titles = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titles.addView(label("BandLab", 28f, bold = true))
        statusView = label("", 14f, Palette.muted)
        titles.addView(statusView)
        deviceView = label("Xiaomi Smart Band 8 Active", 12f, Palette.muted)
        titles.addView(deviceView)
        header.addView(titles, LinearLayout.LayoutParams(0, -2, 1f))
        batteryView = label("Pil --", 15f, bold = true).apply {
            background = rounded(Palette.card, dp(18).toFloat())
            setPadding(dp(14), dp(8), dp(14), dp(8))
        }
        header.addView(batteryView)
        column.put(header, 0)

        val actions = LinearLayout(this)
        connectButton = pill("Bağlan", Palette.accent, Palette.background) {
            if (state != State.IDLE) return@pill disconnect()
            withPermissions {
                retriesLeft = 1
                sessionDay = selectedDay
                liveHeart.clear()
                openAfterCooldown.run()
            }
        }
        refreshButton = pill("Yenile", Palette.card, Palette.text) { session?.refreshNow() }
        actions.addView(connectButton, LinearLayout.LayoutParams(0, -2, 1f))
        actions.addView(refreshButton, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(10) })
        column.put(actions, 16)

        adder(card {
            val navigation = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
            previousDay = arrow("‹", "Önceki gün") { step(-1) }
            nextDay = arrow("›", "Sonraki gün") { step(1) }
            dayLabel = label("Bugün", 16f, bold = true).apply {
                gravity = Gravity.CENTER
                minHeight = dp(44)
                setOnClickListener { chooseDay() }
            }
            navigation.addView(previousDay, LinearLayout.LayoutParams(dp(44), dp(44)))
            navigation.addView(dayLabel, LinearLayout.LayoutParams(0, -2, 1f))
            navigation.addView(nextDay, LinearLayout.LayoutParams(dp(44), dp(44)))
            addView(navigation)
            ring = StepRingView(context).apply {
                goal = preferences.getInt("goal", 8000)
                isClickable = true
                setOnClickListener { chooseGoal() }
            }
            addView(ring)
            val stats = LinearLayout(context)
            distanceView = stat(stats, "Mesafe", Palette.blue)
            calorieView = stat(stats, "Aktif kalori", Palette.accent)
            addView(stats)
            updatedView = label("Hedefi değiştirmek için halkaya dokun", 12f, Palette.muted)
                .apply { gravity = Gravity.CENTER }
            addView(updatedView, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        })

        fun pair(first: LinearLayout, second: LinearLayout) = LinearLayout(this).apply {
            addView(first, LinearLayout.LayoutParams(0, -1, 1f).apply { marginEnd = dp(6) })
            addView(second, LinearLayout.LayoutParams(0, -1, 1f).apply { marginStart = dp(6) })
        }
        val (heartBox, heartValue) = tile("Nabız", Palette.heart, "son ölçüm") { showPage(heartPage) }
        val (sleepBox, sleepValue) = tile("Uyku", Palette.purple, "son gece") { showPage(sleepPage) }
        val (spo2Box, spo2Value) = tile("Kan oksijeni", Palette.blue, "son ölçüm") { showPage(measurePage) }
        val (stressBox, stressValue) = tile("Stres", Palette.accent, "son ölçüm") { showPage(measurePage) }
        heartTile = heartValue
        sleepTile = sleepValue
        spo2View = spo2Value
        stressView = stressValue
        column.put(pair(heartBox, sleepBox))
        column.put(pair(spo2Box, stressBox))

        fun section(title: String) = column.put(label(title, 13f, Palette.muted, bold = true).apply {
            setPadding(dp(6), 0, 0, 0)
        }, 24)
        fun open(title: String, hint: String, target: LinearLayout) = menuRow(title, hint) { showPage(target) }

        section("Veriler")
        column.put(menuCard(listOf(
            open("Adım geçmişi", "14 gün", stepsPage),
            open("Haftalık özet", "7 gün", weekPage),
            open("Nabız", "", heartPage),
            open("Uyku", "", sleepPage),
            open("Elle ölçümler", "", measurePage),
        )), 8)
        section("Bileklik")
        column.put(menuCard(listOf(
            open("Saat yüzü", "", facePage),
            open("Bildirim, müzik, hava", "", phonePage),
            open("Alarmlar", "", alarmPage),
        )), 8)
        section("Diğer")
        column.put(menuCard(listOf(
            open("Hedef ve veri", "", settingsPage),
            open("Geliştirici", "", devPage),
        )), 8)

        scroll = ScrollView(this).apply {
            setBackgroundColor(Palette.background)
            fitsSystemWindows = true
        }
        showPage(null)
        sleepCard.render(sleepStore.all())
        renderSleepTile()
        renderDay()
        renderMeasurements()
        renderFaces()
        features.render()
        alarms.render()
        goalCard.render()
        return scroll
    }

    private fun stat(row: LinearLayout, title: String, color: Int): TextView {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val value = label("--", 20f, color, bold = true).apply { gravity = Gravity.CENTER }
        box.addView(value)
        box.addView(label(title, 12f, Palette.muted).apply { gravity = Gravity.CENTER })
        row.addView(box, LinearLayout.LayoutParams(0, -2, 1f))
        return value
    }

    private fun chooseGoal() {
        val goals = intArrayOf(500, 2000, 5000, 8000, 10000, 12000)
        AlertDialog.Builder(this)
            .setTitle("Günlük adım hedefi (yalnızca bu uygulamada)")
            .setItems(goals.map { "$it adım" }.toTypedArray()) { _, index ->
                ring.goal = goals[index]
                preferences.edit().putInt("goal", goals[index]).apply()
            }
            .show()
    }

    private fun show(newState: State, message: String) {
        // Ön plan hizmeti bağlanmaya başlarken (ekran önde iken) açılır, bağlantı bitince kapanır.
        if (newState == State.IDLE) BandService.stop(this) else if (state == State.IDLE) BandService.start(this)
        state = newState
        statusView.text = message
        statusView.setTextColor(if (newState == State.READY) Palette.steps else Palette.muted)
        connectButton.text = when (newState) {
            State.IDLE -> "Bağlan"
            State.READY -> "Bağlantıyı kes"
            else -> "İptal"
        }
        refreshButton.isEnabled = newState == State.READY
        refreshButton.alpha = if (newState == State.READY) 1f else 0.4f
        features.render()
        alarms.render()
        goalCard.render()
        if (::measurementList.isInitialized) renderMeasurements()
        if (::faceList.isInitialized) renderFaces()
        // Gün değiştirirken kısa süreli yeniden bağlanmalarda ekran kapanmasın.
        if (newState != State.IDLE) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        renderDay()
    }

    private fun renderSleepTile() {
        val minutes = sleepStore.all().firstOrNull()?.total
        sleepTile.text = when {
            minutes == null -> "--"
            minutes >= 60 -> "${minutes / 60} sa ${minutes % 60} dk"
            else -> "$minutes dk"
        }
    }

    private fun renderAckButton() {
        val on = preferences.getBoolean(ACK_RECORDS, true)
        ackButton.text = if (on) "Okunan günü bileklikten sil: AÇIK" else "Okunan günü bileklikten sil: kapalı"
    }

    private fun showLive(stats: LiveStats) {
        // Nabız 0 gelirse henüz ölçüm yok demektir.
        if (stats.heartRate <= 0) return
        liveHeart.addLast(stats.heartRate)
        while (liveHeart.size > LIVE_POINTS) liveHeart.removeFirst()
        heartView.text = "${stats.heartRate} bpm"
        heartTile.text = "${stats.heartRate} bpm"
        heartRangeView.text = "Son ölçümler: en az ${liveHeart.minOf { it }}, en çok ${liveHeart.maxOf { it }}"
        liveChart.set(
            liveHeart.mapIndexed { i, v -> PointF(i.toFloat(), v.toFloat()) },
            0f, maxOf(liveHeart.size - 1, 30).toFloat(), Float.MAX_VALUE, "", "şimdi",
        )
    }


    private fun arrow(symbol: String, description: String, onClick: () -> Unit) =
        label(symbol, 28f, Palette.text, bold = true).apply {
            gravity = Gravity.CENTER
            contentDescription = description
            background = rounded(Palette.track, dp(22).toFloat())
            setOnClickListener { onClick() }
        }

    private fun currentDay(): String? = selectedDay ?: days.lastOrNull()

    private fun shownHistory(): List<String> = days.takeLast(14)

    private fun step(offset: Int) {
        val index = days.indexOf(currentDay()) + offset
        if (index in days.indices) select(days[index])
    }

    /** En yeni gün dışındaki bir günün bileklikten (yeniden) okunması gerekiyor mu? */
    private fun needsRead(date: String) = dayCache[date]?.isFinal != true && onBand(date)

    private fun onBand(date: String) = bandDays.isEmpty() || date in bandDays

    private fun select(date: String) {
        stopReadAll()
        selectedDay = date.takeIf { it != days.lastOrNull() }
        failedDays.remove(date)
        val target = selectedDay
        // Bağlantı bir günü okur; gerekiyorsa seçilen gün için yeniden bağlanılır.
        val otherDay = target != sessionDay && (target == null || needsRead(target))
        val incomplete = dayCache[date]?.day?.complete == false && onBand(date)
        if (state == State.READY && (otherDay || incomplete)) switchDay(target)
        renderDay()
    }

    private fun toggleReadAll() {
        if (readingAll) {
            stopReadAll()
            return renderDay()
        }
        unreadQueue.clear()
        unreadQueue.addAll(days.dropLast(1).filter(::needsRead).asReversed())
        if (unreadQueue.isEmpty()) return
        readingAll = true
        failedDays.clear()
        readNextDay.run()
    }

    private fun stopReadAll() {
        readingAll = false
        unreadQueue.clear()
        main.removeCallbacks(readNextDay)
    }

    private val readNextDay: Runnable = Runnable {
        val next = unreadQueue.removeFirstOrNull()
        if (next == null) readingAll = false
        // Sıra bitince en yeni güne dönülür.
        selectedDay = next
        switchDay(next)
    }

    /** "Eksik günleri oku" sürerken bu oturumun günü bittiyse sıradakine geçer. */
    private fun dayFinished(date: String) {
        if (readingAll && date == sessionDay) {
            main.removeCallbacks(readNextDay)
            main.postDelayed(readNextDay, NEXT_DAY_DELAY_MS)
        }
    }

    private fun chooseDay() {
        if (days.isEmpty()) return
        val newestFirst = days.asReversed()
        val names = newestFirst.map { date ->
            "${dayName(date)}  ·  ${dayCache[date]?.day?.steps?.let { "$it adım" } ?: "okunmadı"}"
        }
        AlertDialog.Builder(this)
            .setTitle("Gün seç")
            .setItems(names.toTypedArray()) { _, index -> select(newestFirst[index]) }
            .show()
    }

    private fun dayName(date: String): String {
        val parser = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)
        if (date == parser.format(Date())) return "Bugün"
        val parsed = parser.parse(date) ?: return date
        return SimpleDateFormat("d MMMM yyyy, EEE", Locale.forLanguageTag("tr-TR")).format(parsed)
    }

    private fun renderDay() {
        // show() ekran kurulurken de çağrılabilir.
        if (!::readAllButton.isInitialized) return
        val date = currentDay()
        val stored = date?.let { dayCache[it] }
        dayLabel.text = date?.let { dayName(it) } ?: "Henüz kayıt yok"
        val index = days.indexOf(date)
        for ((button, enabled) in listOf(previousDay to (index > 0), nextDay to (index in 0 until days.size - 1))) {
            button.isEnabled = enabled
            button.alpha = if (enabled) 1f else 0.3f
        }
        val loading = state != State.IDLE && sessionDay == selectedDay
        updatedView.text = when {
            date == null -> "Hedefi değiştirmek için halkaya dokun"
            !onBand(date) && stored?.day?.complete != true ->
                if (stored == null) "Bu gün artık bilekliğin listesinde yok"
                else "Yalnızca özet var · gün artık bilekliğin listesinde yok"
            stored?.day?.complete == true -> "Okundu: ${stored.readAt}"
            date in failedDays -> "Bileklik bu günün kaydını göndermedi"
            loading -> "Kayıt yükleniyor…"
            stored != null -> "Kayıt eksik okundu · yeniden okumak için güne dokun"
            else -> "Henüz okunmadı · bağlanıp güne dokun"
        }
        val shown = shownHistory()
        historyBars.set(
            shown.map { "${it.substring(8, 10)}.${it.substring(5, 7)}" },
            shown.map { dayCache[it]?.day?.steps },
            shown.indexOf(date),
        )
        val unread = days.dropLast(1).count(::needsRead)
        readAllButton.text = when {
            readingAll -> "Okumayı durdur (${unreadQueue.size + 1} gün kaldı)"
            unread > 0 -> "Eksik günleri oku ($unread)"
            else -> "Geçmiş günlerin hepsi okundu"
        }
        val usable = readingAll || (state == State.READY && unread > 0)
        readAllButton.isEnabled = usable
        readAllButton.alpha = if (usable) 1f else 0.4f
        showDay(stored?.day)
        weekCard.render(WeekSummary.lastSeven(dayCache.mapValues { it.value.day }))
    }

    /** Karşılaştırma için bugünün saklanan toplamları; bugün okunmadıysa null. */
    private fun todayTotals(): AppTotals? {
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(Date())
        val stored = dayCache[today] ?: return null
        val steps = stored.day.steps ?: return null
        return AppTotals(steps, stored.day.distanceMeters, stored.day.activeCalories, stored.readAt)
    }

    private fun showDay(day: DayData?) {
        val samples = day?.samples.orEmpty()
        ring.steps = day?.steps
        distanceView.text = day?.distanceMeters?.let { "$it m" } ?: "--"
        calorieView.text = day?.activeCalories?.let { "$it kcal" } ?: "--"

        // Gece yarısından itibaren dakika.
        val calendar = Calendar.getInstance()
        fun minuteOfDay(seconds: Long): Int {
            calendar.timeInMillis = seconds * 1000
            return calendar.get(Calendar.HOUR_OF_DAY) * 60 + calendar.get(Calendar.MINUTE)
        }
        fun clock(minute: Int) = String.format(Locale.ROOT, "%02d:%02d", minute / 60, minute % 60)

        val heart = samples.mapNotNull { s -> s.heartRate?.let { PointF(minuteOfDay(s.time).toFloat(), it.toFloat()) } }
        val first = heart.firstOrNull()?.x?.toInt() ?: 0
        val last = heart.lastOrNull()?.x?.toInt() ?: 0
        // Kısa kayıtlar da görünsün diye eksen verinin olduğu aralığa göre ölçeklenir.
        dayChart.set(heart, first.toFloat(), last.toFloat(), 10f, clock(first), clock(last))
        if (liveHeart.isEmpty()) heartTile.text = samples.lastOrNull { it.heartRate != null }?.heartRate?.let { "$it bpm" } ?: "--"

        val hourly = IntArray(24)
        samples.forEach { hourly[minuteOfDay(it.time) / 60] += it.steps }
        hourBars.set(hourly)

        val manual = day?.date ?: currentDay()
        val dateOf = SimpleDateFormat("yyyy-MM-dd", Locale.ROOT)
        val manualToday = measurements.all().filter { dateOf.format(Date(it.time * 1000)) == manual }
        fun last(kind: MeasurementKind, pick: (MinuteSample) -> Int?): CharSequence {
            val automatic = samples.mapNotNull { s -> pick(s)?.let { Measurement(s.time, kind, it) } }
            val newest = (automatic + manualToday.filter { it.kind == kind }).maxByOrNull { it.time } ?: return "--"
            return "${kind.format(newest.value)} · ${clock(minuteOfDay(newest.time))}"
        }
        spo2View.text = last(MeasurementKind.SPO2) { it.spo2 }
        stressView.text = last(MeasurementKind.STRESS) { it.stress }
    }


    private fun renderFaces() {
        renderUpload()
        faceList.removeAllViews()
        if (faces.isEmpty()) {
            faceList.addView(label("Liste bağlanınca gelir", 15f))
            return
        }
        val usable = state == State.READY
        faces.forEach { face ->
            val button = pill(
                if (face.active) "✓ ${face.name}" else face.name,
                if (face.active) Palette.accent else Palette.track,
                if (face.active) Palette.background else Palette.text,
            ) { session?.setWatchface(face.id) }
            button.isEnabled = usable && !face.active && !uploading
            button.alpha = if (usable) 1f else 0.4f
            faceList.addView(button, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        }
    }

    /** Yüklenecek dosya APK'da değildir; uygulamanın özel klasörüne ayrıca konur: upload/<kimlik>.bin */
    private fun uploadFile(): File? =
        File(filesDir, "upload").listFiles { f -> f.name.matches(Regex("[0-9]+[.]bin")) }
            ?.maxByOrNull { it.lastModified() }

    private fun renderUpload() {
        val file = uploadFile()
        uploadButton.visibility = if (file == null) View.GONE else View.VISIBLE
        if (file == null) return
        val id = file.name.removeSuffix(".bin")
        val installed = faces.any { it.id == id }
        uploadButton.text = if (installed) "$id bileklikte yüklü" else "Dosyadaki yüzü yükle ($id)"
        val usable = state == State.READY && faces.isNotEmpty() && !installed && !uploading
        uploadButton.isEnabled = usable
        uploadButton.alpha = if (usable) 1f else 0.4f
    }

    private fun uploadFace() {
        val file = uploadFile() ?: return
        val active = session ?: return
        val problem = active.installWatchface(file.name.removeSuffix(".bin"), file.readBytes())
        if (problem != null) uploadStatus.text = problem
    }


    private fun unreadManualDays(): List<String> =
        manualFiles.filterKeys { !measurements.wasRead(it) }.values.distinct().sorted()

    private fun renderMeasurements() {
        val format = SimpleDateFormat("d MMM yyyy HH:mm", Locale.forLanguageTag("tr-TR"))
        val recent = measurements.all().take(8)
        measurementList.text = if (recent.isEmpty()) {
            "Henüz okunan ölçüm yok"
        } else {
            recent.joinToString("\n") {
                "${it.kind.title}: ${it.kind.format(it.value)}  ·  ${format.format(Date(it.time * 1000))}"
            }
        }
        val unread = unreadManualDays().size
        measurementButton.text = if (unread > 0) "Eski ölçümleri oku ($unread gün)" else "Ölçümleri yenile"
        val usable = state == State.READY
        measurementButton.isEnabled = usable
        measurementButton.alpha = if (usable) 1f else 0.4f
    }

    /** Okunmamış eski ölçüm dosyası varsa o güne bağlanır; yoksa açık oturumu yeniler. */
    private fun readMeasurements() {
        val date = unreadManualDays().lastOrNull() ?: run {
            session?.refreshNow()
            return
        }
        stopReadAll()
        selectedDay = date.takeIf { it != days.lastOrNull() }
        failedDays.remove(date)
        measurementDay = date
        switchDay(selectedDay)
    }

    private fun log(line: String) {
        BandLog.write(this, line)
        main.post {
            logLines.addLast(line)
            while (logLines.size > LOG_LINES) logLines.removeFirst()
            logView.text = logLines.joinToString("\n")
        }
    }


    private var pending: (() -> Unit)? = null

    private fun withPermissions(action: () -> Unit) {
        val needed = arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (needed.isEmpty()) {
            if (adapter?.isEnabled == true) action() else show(State.IDLE, "Bluetooth kapalı, açıp tekrar dene")
        } else {
            pending = action
            requestPermissions(needed.toTypedArray(), 1)
        }
    }

    override fun onRequestPermissionsResult(code: Int, permissions: Array<out String>, results: IntArray) {
        val action = pending ?: return
        pending = null
        if (results.isNotEmpty() && results.all { it == PackageManager.PERMISSION_GRANTED }) withPermissions(action)
        else show(State.IDLE, "Bluetooth izni verilmedi")
    }


    /** Anahtar APK'ya gömülmez; uygulamanın özel klasöründeki authkey.txt dosyasından okunur. */
    private fun loadAuthKey(): ByteArray? {
        val file = File(filesDir, "authkey.txt")
        if (!file.exists()) return null
        val text = file.readText().trim().removePrefix("0x")
        if (!Regex("[0-9a-fA-F]{32}").matches(text)) return null
        return ByteArray(16) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    private val scanTimeout = Runnable {
        stopScan()
        log("Bileklik taramada bulunamadı.")
        show(State.IDLE, "Bileklik bulunamadı. Yakında mı, Mi Fitness kapalı mı?")
    }

    private val retry = Runnable { connect() }


    private fun cooldownLeft(): Long =
        (preferences.getLong("lastSync", 0) + COOLDOWN_MS - System.currentTimeMillis()).coerceIn(0, COOLDOWN_MS)

    private fun markSync() = preferences.edit().putLong("lastSync", System.currentTimeMillis()).apply()

    /** Doğrulanmış bir oturum bırakılırken bekleme süresi baştan başlar. */
    private fun endUsedSession() {
        if (sessionUsed) markSync()
        sessionUsed = false
    }

    /**
     * Bekleme bitince bağlanır; o sırada geri sayım gösterilir. Daha önce bulunan bilekliğe
     * taramadan bağlanılır (Android sık taramayı kısıtlıyor).
     */
    private val openAfterCooldown: Runnable = object : Runnable {
        override fun run() {
            val left = cooldownLeft()
            if (left > 0) {
                val message = "Bileklik yeni okumaya hazırlanıyor: ${(left + 999) / 1000} sn"
                // Her saniye bütün ekran yeniden çizilmesin.
                if (state == State.CONNECTING) statusView.text = message else show(State.CONNECTING, message)
                main.postDelayed(this, 1_000)
                return
            }
            val key = loadAuthKey()
            val device = lastDevice
            if (key != null && device != null) openSession(key, device) else connect()
        }
    }

    private fun switchDay(day: String?) {
        features.onDisconnected()
        sessionDay = day
        val closing = session
        session = null
        closing?.stop()
        endUsedSession()
        retriesLeft = 1
        main.removeCallbacks(retry)
        main.removeCallbacks(openAfterCooldown)
        openAfterCooldown.run()
        renderDay()
    }

    private fun connect() {
        val key = loadAuthKey() ?: return show(State.IDLE, "authkey.txt yok ya da biçimi yanlış")
        val scanner = adapter?.bluetoothLeScanner ?: return show(State.IDLE, "BLE tarayıcı yok")
        stopScan()
        show(State.SEARCHING, "Bileklik aranıyor…")
        log("--- Tarama başladı ---")
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (scanCallback !== this || !nameOf(result).contains("Band 8 Active", ignoreCase = true)) return
                stopScan()
                openSession(key, result.device)
            }

            override fun onScanFailed(errorCode: Int) {
                stopScan()
                show(State.IDLE, "Tarama hatası: $errorCode")
            }
        }
        scanCallback = callback
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanner.startScan(null, settings, callback)
        main.postDelayed(scanTimeout, SCAN_MS)
    }

    private fun stopScan() {
        main.removeCallbacks(scanTimeout)
        scanCallback?.let { runCatching { adapter.bluetoothLeScanner?.stopScan(it) } }
        scanCallback = null
    }

    private fun openSession(key: ByteArray, device: BluetoothDevice) {
        show(State.CONNECTING, "Bağlanılıyor ve doğrulanıyor…")
        lastDevice = device
        lateinit var opened: BandSession
        // Kapatılmış eski bir oturumdan gecikmeli gelen olaylar yok sayılır.
        fun current() = session === opened
        opened = BandSession(this, key, ::log, object : BandListener {
            private var ready = false

            override fun onReady() {
                if (!current()) return
                ready = true
                sessionUsed = true
                autoReconnectsLeft = AUTO_RECONNECTS
                show(State.READY, "Bağlı · doğrulandı")
            }

            override fun onDays(dates: List<String>) {
                if (!current()) return
                bandDays = dates.toSet()
                days = (dates + dayCache.keys).distinct().sorted()
                if (selectedDay !in days) selectedDay = null
                renderDay()
            }

            override fun onDeviceInfo(model: String, firmware: String) {
                if (current()) deviceView.text = "$model · yazılım $firmware"
            }

            override fun onBattery(percent: Int) {
                if (current()) batteryView.text = "Pil %$percent"
            }

            override fun onLive(stats: LiveStats) {
                if (current()) showLive(stats)
            }

            override fun onManualFiles(files: Map<String, String>) {
                if (!current()) return
                manualFiles = files
                renderMeasurements()
            }

            override fun onMeasurements(fileKey: String, measurements: List<Measurement>) {
                if (!current()) return
                runCatching { this@MainActivity.measurements.add(fileKey, measurements) }
                    .onFailure { log("Ölçümler saklanamadı: ${it.message}") }
                if (manualFiles[fileKey] == measurementDay) measurementDay = null
                renderMeasurements()
                renderDay()
            }

            override fun onMusicRequest() {
                if (current()) features.onMusicRequest()
            }

            override fun onMusicButton(button: MusicButton, volume: Int) {
                if (current()) features.onMusicButton(button, volume)
            }

            override fun onWeatherRequest() {
                if (current()) features.onWeatherRequest()
            }

            override fun onDay(day: DayData): Boolean {
                if (!current()) return false
                markSync() // uygulama zorla kapatılırsa bekleme son okumadan sayılır
                // Eldeki tam veri, eksik okunan yenisiyle ezilmez; o durumda bileklikten de silinmez.
                var saved = false
                if (day.complete || dayCache[day.date]?.day?.complete != true) {
                    val now = SimpleDateFormat("dd.MM HH:mm:ss", Locale.ROOT).format(Date())
                    val stored = StoredDay(day, now, closed = day.date != days.lastOrNull())
                    dayCache[day.date] = stored
                    saved = runCatching { store.save(stored) }
                        .onFailure { log("Gün saklanamadı: ${it.message}") }.isSuccess
                }
                failedDays.remove(day.date)
                renderDay()
                dayFinished(day.date)
                return saved
            }

            override fun onDayFailed(date: String) {
                if (!current()) return
                failedDays.add(date)
                renderDay()
                dayFinished(date)
            }

            override fun onWatchfaces(faces: List<Watchface>) {
                if (!current()) return
                this@MainActivity.faces = faces
                renderFaces()
            }

            override fun onSleep(fileKey: String, session: SleepSession) {
                if (!current()) return
                runCatching { sleepStore.add(fileKey, session) }.onFailure { log("Uyku saklanamadı: ${it.message}") }
                sleepCard.render(sleepStore.all())
                renderSleepTile()
            }

            override fun onAlarms(alarms: List<BandAlarm>, max: Int) {
                if (!current()) return
                this@MainActivity.alarms.onAlarms(alarms, max)
            }

            override fun onProfileReply(status: Int?) {
                if (current()) goalCard.onReply(status)
            }

            override fun onUpload(status: String, running: Boolean) {
                if (!current()) return
                uploading = running
                uploadStatus.text = status
                renderFaces()
            }

            override fun onClosed(reason: String?) {
                if (!current()) return
                if (uploading) uploadStatus.text = "Yükleme yarıda kaldı: bağlantı kapandı."
                uploading = false
                session = null
                features.onDisconnected()
                endUsedSession()
                if (!ready && retriesLeft > 0) {
                    retriesLeft--
                    show(State.CONNECTING, "Bağlanamadı, tekrar deneniyor…")
                    main.postDelayed(retry, RETRY_DELAY_MS)
                } else if (autoReconnectsLeft > 0 && lastDevice != null) {
                    // Kullanıcı kesmediği halde kopan bağlantı: sınırlı sayıda kendiliğinden yeniden bağlan.
                    autoReconnectsLeft--
                    log("Bağlantı koptu, yeniden bağlanılacak (kalan hak: $autoReconnectsLeft).")
                    show(State.CONNECTING, "Bağlantı koptu, yeniden bağlanılıyor…")
                    main.removeCallbacks(openAfterCooldown)
                    main.postDelayed(openAfterCooldown, AUTO_RECONNECT_DELAY_MS)
                } else {
                    stopReadAll()
                    show(State.IDLE, reason ?: "Bağlı değil")
                }
            }
        }, sessionDay, measurementDay != null && measurementDay == (sessionDay ?: days.lastOrNull()),
            preferences.getBoolean(ACK_RECORDS, true))
        session = opened
        opened.start(device)
    }

    private fun disconnect() {
        autoReconnectsLeft = 0
        main.removeCallbacks(retry)
        main.removeCallbacks(openAfterCooldown)
        stopReadAll()
        stopScan()
        features.onDisconnected()
        measurementDay = null
        val closing = session
        session = null
        if (uploading) uploadStatus.text = "Yükleme yarıda kesildi."
        uploading = false
        closing?.stop()
        endUsedSession()
        show(State.IDLE, "Bağlı değil")
    }
}

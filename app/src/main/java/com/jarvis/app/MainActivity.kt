package com.jarvis.app

import android.Manifest
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RadialGradient
import android.graphics.Shader
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

object Lg {
    private var done = false
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    fun file(c: Context) = File(c.filesDir, "log.txt")

    @Synchronized
    fun add(c: Context, s: String) {
        try {
            val f = file(c)
            if (f.exists() && f.length() > 30000) {
                f.writeText(f.readText().takeLast(10000))
            }
            f.appendText(fmt.format(Date()) + " " + s + "\n")
        } catch (e: Exception) {
        }
    }

    fun install(c: Context) {
        if (done) return
        done = true
        val app = c.applicationContext
        val old = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            add(app, "XATO: " + e.stackTraceToString().take(1500))
            old?.uncaughtException(t, e)
        }
    }
}

object Torch {
    fun set(c: Context, on: Boolean): Boolean {
        return try {
            val cm = c.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            val id = cm.cameraIdList.firstOrNull {
                val ch = cm.getCameraCharacteristics(it)
                ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true &&
                    ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            }
            if (id == null) {
                Lg.add(c, "Fonar topilmadi")
                false
            } else {
                cm.setTorchMode(id, on)
                true
            }
        } catch (e: Throwable) {
            Lg.add(c, "Fonar xatosi: $e")
            false
        }
    }
}

object Translit {
    private val pairs = listOf(
        "sh" to "ш", "ch" to "ч", "yo" to "ё", "yu" to "ю",
        "ya" to "я", "kh" to "х", "zh" to "ж", "ts" to "ц"
    )
    private val single = mapOf(
        'a' to "а", 'b' to "б", 'c' to "к", 'd' to "д", 'e' to "е", 'f' to "ф",
        'g' to "г", 'h' to "х", 'i' to "и", 'j' to "дж", 'k' to "к", 'l' to "л",
        'm' to "м", 'n' to "н", 'o' to "о", 'p' to "п", 'q' to "к", 'r' to "р",
        's' to "с", 't' to "т", 'u' to "у", 'v' to "в", 'w' to "в", 'x' to "кс",
        'y' to "й", 'z' to "з"
    )

    fun toRu(src: String): String {
        val s = src.trim()
        if (s.isEmpty()) return ""
        if (s.any { it in 'а'..'я' || it in 'А'..'Я' || it == 'ё' || it == 'Ё' }) return s
        val low = s.lowercase(Locale.ROOT)
            .replace("'", "")
            .replace("ʻ", "")
            .replace("’", "")
            .replace("‘", "")
            .replace("`", "")
        val sb = StringBuilder()
        var i = 0
        while (i < low.length) {
            var done = false
            if (i + 1 < low.length) {
                val two = low.substring(i, i + 2)
                val p = pairs.firstOrNull { it.first == two }
                if (p != null) {
                    sb.append(p.second)
                    i += 2
                    done = true
                }
            }
            if (!done) {
                val ch = low[i]
                sb.append(single[ch] ?: ch.toString())
                i++
            }
        }
        return sb.toString().replaceFirstChar { it.uppercase() }
    }
}

enum class Act {
    TORCH_ON, TORCH_OFF, TIME, BATTERY, VOL_UP, VOL_DOWN, GALLERY, CAMERA, WIFI
}

object Cmd {
    private val wakeWords = listOf(
        "джарви", "жарви", "джарве", "жарве", "джерви", "чарви", "дарвис"
    )
    private val torch = listOf("фонар", "фанар", "фонер", "фанер")
    private val offWords = listOf("выключ", "отключ", "погас", "потуш", "выруб", "убери")
    private val onWords = listOf("включ", "зажг", "засвет", "запал", "освети")

    private fun norm(raw: String): String = raw.lowercase(Locale.ROOT).replace('ё', 'е')

    fun hasWake(raw: String): Boolean {
        val c = norm(raw).replace(" ", "")
        return wakeWords.any { c.contains(it) }
    }

    fun noWake(a: Act): Boolean = a == Act.TORCH_ON || a == Act.TORCH_OFF

    fun parse(raw: String): Act? {
        val t = norm(raw)
        if (torch.any { t.contains(it) }) {
            if (offWords.any { t.contains(it) }) return Act.TORCH_OFF
            if (onWords.any { t.contains(it) }) return Act.TORCH_ON
            return null
        }
        val compact = t.replace(" ", "").replace("-", "")
        if (compact.contains("вайфай") || compact.contains("wifi") || compact.contains("интернет")) {
            return Act.WIFI
        }
        if (t.contains("время") || t.contains("времени") || t.contains("который час")) return Act.TIME
        if (t.contains("заряд") || t.contains("батаре") || t.contains("процент")) return Act.BATTERY
        if (t.contains("громче") || t.contains("прибавь")) return Act.VOL_UP
        if (t.contains("тише") || t.contains("убавь")) return Act.VOL_DOWN
        if (t.contains("галере")) return Act.GALLERY
        if (t.contains("камер")) return Act.CAMERA
        return null
    }
}

object CallCmd {
    private val no = listOf(
        "не бери", "не отвечай", "не надо", "сбрось", "сбросить",
        "отклони", "отклонить", "отбой", "отмена"
    )
    private val yes = listOf(
        "возьми", "возьмите", "ответь", "ответить", "прими",
        "принять", "бери", "отвечай"
    )

    fun parse(raw: String): Boolean? {
        val t = raw.lowercase(Locale.ROOT).replace('ё', 'е')
        if (no.any { t.contains(it) }) return false
        if (yes.any { t.contains(it) }) return true
        return null
    }
}

object CallBus {
    @Volatile
    var listener: ((String?) -> Unit)? = null

    @Volatile
    var endListener: (() -> Unit)? = null

    fun ring(name: String?) {
        listener?.invoke(name)
    }

    fun end() {
        endListener?.invoke()
    }
}

class CallReceiver : BroadcastReceiver() {
    companion object {
        @Volatile
        var announced = false

        @Volatile
        var seq = 0
    }

    override fun onReceive(c: Context, i: Intent) {
        if (i.action != TelephonyManager.ACTION_PHONE_STATE_CHANGED) return
        val state = i.getStringExtra(TelephonyManager.EXTRA_STATE)
        if (state == TelephonyManager.EXTRA_STATE_RINGING) {
            val number = i.getStringExtra(TelephonyManager.EXTRA_INCOMING_NUMBER)
            if (!number.isNullOrEmpty()) {
                if (!announced) {
                    announced = true
                    CallBus.ring(lookup(c, number))
                }
            } else {
                val id = ++seq
                Handler(Looper.getMainLooper()).postDelayed({
                    if (id == seq && !announced) {
                        announced = true
                        CallBus.ring(null)
                    }
                }, 1500)
            }
        } else {
            announced = false
            seq++
            CallBus.end()
        }
    }

    private fun lookup(c: Context, number: String): String? {
        try {
            val uri = Uri.withAppendedPath(
                ContactsContract.PhoneLookup.CONTENT_FILTER_URI,
                Uri.encode(number)
            )
            c.contentResolver.query(
                uri,
                arrayOf(ContactsContract.PhoneLookup.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cur ->
                if (cur.moveToFirst()) return cur.getString(0)
            }
        } catch (e: Exception) {
        }
        return null
    }
}

class OrbView(c: Context) : View(c) {
    private val glow = Paint(Paint.ANTI_ALIAS_FLAG)
    private val core = Paint(Paint.ANTI_ALIAS_FLAG)
    private var scale = 0.85f
    private var anim: ValueAnimator? = null

    fun start() {
        val a = ValueAnimator.ofFloat(0.8f, 1.0f)
        a.duration = 900
        a.repeatCount = ValueAnimator.INFINITE
        a.repeatMode = ValueAnimator.REVERSE
        a.addUpdateListener {
            scale = it.animatedValue as Float
            invalidate()
        }
        anim = a
        a.start()
    }

    fun stop() {
        anim?.cancel()
        anim = null
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = minOf(cx, cy) * scale
        glow.shader = RadialGradient(
            cx, cy, r,
            intArrayOf(Color.argb(170, 0, 200, 255), Color.argb(70, 0, 120, 255), Color.argb(0, 0, 80, 255)),
            floatArrayOf(0f, 0.6f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, r, glow)
        val rc = r * 0.55f
        core.shader = RadialGradient(
            cx, cy, rc,
            intArrayOf(Color.argb(255, 225, 250, 255), Color.argb(255, 0, 190, 255), Color.argb(220, 0, 110, 255)),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(cx, cy, rc, core)
    }
}

class ListenService : Service() {
    private var thread: Thread? = null

    @Volatile
    private var running = false
    private var wl: PowerManager.WakeLock? = null
    private var tts: TextToSpeech? = null

    @Volatile
    private var ttsReady = false

    @Volatile
    private var muteUntil = 0L

    @Volatile
    private var callUntil = 0L

    @Volatile
    private var ringPending = false

    @Volatile
    private var activeUntil = 0L

    @Volatile
    private var needReset = false
    private val main = Handler(Looper.getMainLooper())
    private var orb: OrbView? = null
    private var wm: WindowManager? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        Lg.install(this)
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel("jv", "Jarvis", NotificationManager.IMPORTANCE_LOW)
            )
            val n: Notification = NotificationCompat.Builder(this, "jv")
                .setContentTitle("Джарвис слушает")
                .setContentText("Скажите: Джарвис")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setOngoing(true)
                .build()
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(1, n)
            }
        } catch (e: Throwable) {
            Lg.add(this, "Xizmat xatosi: $e")
            stopSelf()
            return START_NOT_STICKY
        }
        initTts()
        CallBus.listener = { name -> onRing(name) }
        CallBus.endListener = {
            callUntil = 0L
            ringPending = false
            muteUntil = 0L
        }
        if (thread == null) {
            running = true
            thread = Thread { work() }
            thread?.start()
        }
        return START_STICKY
    }

    private fun name(): String {
        return getSharedPreferences("jv", MODE_PRIVATE).getString("name", "Мухаммад") ?: "Мухаммад"
    }

    private fun initTts() {
        if (tts != null) return
        tts = TextToSpeech(applicationContext) { st ->
            val t = tts
            if (st == TextToSpeech.SUCCESS && t != null) {
                val r = t.setLanguage(Locale("ru", "RU"))
                ttsReady = r >= TextToSpeech.LANG_AVAILABLE
                t.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {}

                    override fun onDone(utteranceId: String?) {
                        muteUntil = System.currentTimeMillis() + 500
                    }

                    override fun onError(utteranceId: String?) {
                        muteUntil = System.currentTimeMillis()
                    }
                })
                if (!ttsReady) Lg.add(this@ListenService, "Ruscha ovoz yo'q")
            } else {
                Lg.add(this@ListenService, "Ovoz (TTS) ishga tushmadi")
            }
        }
    }

    private fun say(s: String) {
        if (ttsReady) {
            muteUntil = System.currentTimeMillis() + 8000
            needReset = true
            tts?.speak(s, TextToSpeech.QUEUE_FLUSH, null, "jv")
        } else {
            Lg.add(this, "(ovoz yo'q) $s")
        }
    }

    private fun addOrbNow() {
        try {
            if (orb != null) return
            if (!Settings.canDrawOverlays(this)) {
                Lg.add(this, "Shar uchun 'Поверх других окон' ruxsati kerak")
                return
            }
            val w = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val v = OrbView(this)
            val size = (resources.displayMetrics.density * 220).toInt()
            val lp = WindowManager.LayoutParams(
                size, size,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT
            )
            lp.gravity = Gravity.CENTER
            w.addView(v, lp)
            wm = w
            orb = v
            v.start()
        } catch (e: Throwable) {
            Lg.add(this, "Shar xatosi: $e")
        }
    }

    private fun removeOrbNow() {
        try {
            val o = orb
            if (o != null) {
                o.stop()
                wm?.removeView(o)
            }
        } catch (e: Throwable) {
        }
        orb = null
    }

    private fun showOrb() {
        main.post { addOrbNow() }
    }

    private fun hideOrb() {
        main.post { removeOrbNow() }
    }

    private fun launch(i: Intent): Boolean {
        return try {
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(i)
            true
        } catch (e: Throwable) {
            Lg.add(this, "Ochilmadi: $e")
            false
        }
    }

    private fun doAct(a: Act): String {
        return when (a) {
            Act.TORCH_ON ->
                if (Torch.set(this, true)) "Фонарик включён" else "Не получилось включить фонарик"
            Act.TORCH_OFF ->
                if (Torch.set(this, false)) "Фонарик выключен" else "Не получилось выключить фонарик"
            Act.TIME -> {
                val c = Calendar.getInstance()
                "Сейчас " + c.get(Calendar.HOUR_OF_DAY) + " часов " + c.get(Calendar.MINUTE) + " минут"
            }
            Act.BATTERY -> {
                val bm = getSystemService(Context.BATTERY_SERVICE) as BatteryManager
                val p = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                "Заряд $p процентов"
            }
            Act.VOL_UP -> {
                val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                am.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI
                )
                "Громче"
            }
            Act.VOL_DOWN -> {
                val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                am.adjustStreamVolume(
                    AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI
                )
                "Тише"
            }
            Act.GALLERY -> {
                val g1 = Intent(Intent.ACTION_MAIN)
                g1.addCategory(Intent.CATEGORY_APP_GALLERY)
                val g2 = Intent(Intent.ACTION_VIEW, MediaStore.Images.Media.EXTERNAL_CONTENT_URI)
                if (launch(g1) || launch(g2)) "Открываю галерею" else "Не получилось открыть галерею"
            }
            Act.CAMERA -> {
                val c1 = Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA)
                if (launch(c1)) "Открываю камеру" else "Не получилось открыть камеру"
            }
            Act.WIFI -> {
                val w1 = if (Build.VERSION.SDK_INT >= 29) {
                    Intent(Settings.Panel.ACTION_INTERNET_CONNECTIVITY)
                } else {
                    Intent(Settings.ACTION_WIFI_SETTINGS)
                }
                if (launch(w1)) "Открываю вайфай" else "Не получилось открыть вайфай"
            }
        }
    }

    private fun handle(text: String) {
        val now = System.currentTimeMillis()
        val act = Cmd.parse(text)
        val wake = Cmd.hasWake(text)
        val active = now < activeUntil
        if (act != null && (active || wake || Cmd.noWake(act))) {
            if (active || wake) showOrb()
            val phrase = doAct(act)
            Lg.add(this, "BUYRUQ: $act")
            say(phrase)
            activeUntil = 0L
            main.postDelayed({ removeOrbNow() }, 4000)
            return
        }
        if (wake) {
            showOrb()
            activeUntil = now + 12000
            Lg.add(this, "Uyg'ondi")
            say("Слушаю, " + name())
            return
        }
        if (active) {
            say("Не понял команду")
            activeUntil = 0L
            main.postDelayed({ removeOrbNow() }, 2500)
        }
    }

    private fun onRing(name: String?) {
        val phrase = if (name == null) {
            "Звонок с неизвестного номера. Взять или сбросить?"
        } else {
            "Звонит $name. Взять или сбросить?"
        }
        Lg.add(this, "Qo'ng'iroq: " + (name ?: "noma'lum"))
        if (ttsReady) {
            muteUntil = System.currentTimeMillis() + 15000
            ringPending = true
            tts?.speak(phrase, TextToSpeech.QUEUE_FLUSH, null, "ring")
        } else {
            muteUntil = 0L
            ringPending = true
        }
    }

    @SuppressLint("MissingPermission")
    private fun answer(accept: Boolean) {
        try {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.ANSWER_PHONE_CALLS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                Lg.add(this, "Qo'ng'iroq ruxsati yo'q (1-tugma)")
                return
            }
            val tm = getSystemService(Context.TELECOM_SERVICE) as TelecomManager
            if (accept) {
                tm.acceptRingingCall()
                Lg.add(this, "BUYRUQ: qo'ng'iroq ko'tarildi")
            } else {
                if (Build.VERSION.SDK_INT >= 28) {
                    val ok = tm.endCall()
                    Lg.add(this, "BUYRUQ: qo'ng'iroq rad etildi ($ok)")
                } else {
                    Lg.add(this, "Rad etish Android 9 dan boshlab ishlaydi")
                }
            }
        } catch (e: Throwable) {
            Lg.add(this, "Qo'ng'iroq xatosi: $e")
        }
    }

    private fun makeCallRec(m: Model): Recognizer? {
        return try {
            val words = JSONArray(
                listOf(
                    "возьми", "ответь", "прими", "бери", "отвечай",
                    "не бери", "не отвечай", "сбрось", "отклони", "отбой", "[unk]"
                )
            )
            Recognizer(m, 16000f, words.toString())
        } catch (e: Throwable) {
            Lg.add(this, "Grammatika xatosi: $e")
            try {
                Recognizer(m, 16000f)
            } catch (e2: Throwable) {
                null
            }
        }
    }

    private fun loadModel(name: String): Model? {
        return try {
            val dst = File(filesDir, name)
            val ok = File(filesDir, "$name.ok")
            if (!ok.exists()) {
                Lg.add(this, "$name yoyilmoqda...")
                dst.deleteRecursively()
                copyAsset(name, dst)
                ok.writeText("1")
            }
            val m = Model(dst.absolutePath)
            Lg.add(this, "$name yuklandi")
            m
        } catch (e: Throwable) {
            Lg.add(this, "$name xatosi: $e")
            null
        }
    }

    private fun copyAsset(src: String, dst: File) {
        val list = assets.list(src)
        if (list != null && list.isNotEmpty()) {
            dst.mkdirs()
            for (n in list) copyAsset("$src/$n", File(dst, n))
        } else {
            try {
                dst.parentFile?.mkdirs()
                assets.open(src).use { i -> dst.outputStream().use { o -> i.copyTo(o) } }
            } catch (e: IOException) {
                dst.mkdirs()
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun work() {
        var mic: AudioRecord? = null
        var model: Model? = null
        var mainRec: Recognizer? = null
        var callRec: Recognizer? = null
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jarvis:listen")
            wl?.acquire()

            val ru = loadModel("model-ru")
            if (ru == null) {
                Lg.add(this, "Ruscha model yuklanmadi")
                stopSelf()
                return
            }
            model = ru
            val mr = Recognizer(ru, 16000f)
            mainRec = mr
            val cr = makeCallRec(ru)
            callRec = cr

            val min = AudioRecord.getMinBufferSize(
                16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val rec = AudioRecord(
                MediaRecorder.AudioSource.MIC, 16000,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                maxOf(min * 2, 16000)
            )
            mic = rec
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                Lg.add(this, "Mikrofon ochilmadi (ruxsat bormi?)")
                stopSelf()
                return
            }
            rec.startRecording()
            Lg.add(this, "Eshityapman, Джарвис deng")

            val prefs = getSharedPreferences("jv", MODE_PRIVATE)
            val buf = ShortArray(2000)
            while (running) {
                val n = rec.read(buf, 0, buf.size)
                if (n <= 0) {
                    Thread.sleep(50)
                    continue
                }
                val now = System.currentTimeMillis()
                if (activeUntil != 0L && now > activeUntil) {
                    activeUntil = 0L
                    hideOrb()
                }
                if (now < muteUntil) continue
                if (needReset) {
                    needReset = false
                    mr.reset()
                    cr?.reset()
                }
                val g = prefs.getInt("gain", 4)
                if (g > 1) {
                    for (i in 0 until n) {
                        val v = buf[i] * g
                        buf[i] = v.coerceIn(-32768, 32767).toShort()
                    }
                }

                if (ringPending) {
                    ringPending = false
                    cr?.reset()
                    callUntil = now + 45000
                    Lg.add(this, "Qo'ng'iroq buyrug'ini kutyapman")
                }
                if (now < callUntil) {
                    if (cr != null) {
                        val fin = cr.acceptWaveForm(buf, n)
                        val text = try {
                            if (fin) {
                                JSONObject(cr.result).optString("text")
                            } else {
                                JSONObject(cr.partialResult).optString("partial")
                            }
                        } catch (e: Exception) {
                            ""
                        }
                        if (text.isNotEmpty()) {
                            if (fin) Lg.add(this, "[qo'ng'iroq] $text")
                            val d = CallCmd.parse(text)
                            if (d != null) {
                                callUntil = 0L
                                answer(d)
                                cr.reset()
                            }
                        }
                    }
                    continue
                }

                val fin = mr.acceptWaveForm(buf, n)
                if (!fin) continue
                val text = try {
                    JSONObject(mr.result).optString("text")
                } catch (e: Exception) {
                    ""
                }
                if (text.isEmpty()) continue
                Lg.add(this, "[ru] $text")
                handle(text)
            }
        } catch (e: Throwable) {
            Lg.add(this, "Ishlash xatosi: $e")
        } finally {
            try {
                mic?.stop()
            } catch (e: Throwable) {
            }
            mic?.release()
            try {
                mainRec?.close()
            } catch (e: Throwable) {
            }
            try {
                callRec?.close()
            } catch (e: Throwable) {
            }
            try {
                model?.close()
            } catch (e: Throwable) {
            }
            if (wl?.isHeld == true) wl?.release()
        }
    }

    override fun onDestroy() {
        running = false
        CallBus.listener = null
        CallBus.endListener = null
        thread?.interrupt()
        removeOrbNow()
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (e: Throwable) {
        }
        Lg.add(this, "Xizmat to'xtadi")
        super.onDestroy()
    }
}

class MainActivity : AppCompatActivity() {
    private lateinit var info: TextView
    private lateinit var permText: TextView
    private lateinit var nameText: TextView
    private val h = Handler(Looper.getMainLooper())

    private val perms = arrayOf(
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.POST_NOTIFICATIONS,
        Manifest.permission.READ_PHONE_STATE,
        Manifest.permission.READ_CALL_LOG,
        Manifest.permission.READ_CONTACTS,
        Manifest.permission.ANSWER_PHONE_CALLS,
        Manifest.permission.CALL_PHONE,
        Manifest.permission.CAMERA
    )

    private val tick = object : Runnable {
        override fun run() {
            showLog()
            h.postDelayed(this, 1500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Lg.install(this)
        val prefs = getSharedPreferences("jv", MODE_PRIVATE)
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(48, 64, 48, 32)

        val hint = TextView(this)
        hint.text = "Скажите: Джарвис\nПотом: включи фонарик, сколько времени, какой заряд, открой галерею, открой камеру, открой вайфай, громче, тише"
        root.addView(hint)

        fun btn(t: String, a: () -> Unit) {
            val b = Button(this)
            b.text = t
            b.setOnClickListener { a() }
            root.addView(b)
        }

        val et = EditText(this)
        et.hint = "Ismingiz (lotin yoki kirill)"
        root.addView(et)
        nameText = TextView(this)
        root.addView(nameText)
        btn("Ismni saqlash") {
            val raw = et.text.toString()
            val ru = Translit.toRu(raw)
            prefs.edit().putString("name", if (ru.isEmpty()) "Мухаммад" else ru).apply()
            showLog()
        }

        btn("1. Ruxsat berish") {
            ActivityCompat.requestPermissions(this, perms, 1)
        }
        btn("2. Поверх других окон (shar uchun)") {
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                )
            } catch (e: Throwable) {
                Lg.add(this, "Sozlama ochilmadi: $e")
            }
        }
        btn("3. Batareya sozlamasi") {
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (e: Throwable) {
                Lg.add(this, "Sozlama ochilmadi: $e")
            }
        }
        btn("4. Boshlash") {
            try {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                    != PackageManager.PERMISSION_GRANTED
                ) {
                    Lg.add(this, "Avval ruxsat bering (1-tugma)")
                } else {
                    ContextCompat.startForegroundService(this, Intent(this, ListenService::class.java))
                }
            } catch (e: Throwable) {
                Lg.add(this, "Boshlash xatosi: $e")
            }
        }
        btn("5. To'xtatish") {
            stopService(Intent(this, ListenService::class.java))
        }
        btn("Qo'ng'iroqni sinash") {
            CallBus.ring("Anvar")
        }

        permText = TextView(this)
        root.addView(permText)

        val gainText = TextView(this)
        val start = prefs.getInt("gain", 4)
        gainText.text = "Mikrofon kuchaytirish: x$start"
        root.addView(gainText)
        val sb = SeekBar(this)
        sb.max = 9
        sb.progress = start - 1
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) {
                prefs.edit().putInt("gain", p + 1).apply()
                gainText.text = "Mikrofon kuchaytirish: x" + (p + 1)
            }

            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        root.addView(sb)

        btn("Logni tozalash") {
            Lg.file(this).delete()
            showLog()
        }
        info = TextView(this)
        root.addView(info)
        val sv = ScrollView(this)
        sv.addView(root)
        setContentView(sv)
    }

    override fun onResume() {
        super.onResume()
        h.post(tick)
    }

    override fun onPause() {
        h.removeCallbacks(tick)
        super.onPause()
    }

    private fun showLog() {
        val ok = perms.count {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
        val ov = if (Settings.canDrawOverlays(this)) "ha" else "yo'q"
        permText.text = "Ruxsatlar: $ok / ${perms.size}. Shar ruxsati: $ov"
        val nm = getSharedPreferences("jv", MODE_PRIVATE).getString("name", "Мухаммад")
        nameText.text = "Hozirgi ism: $nm"
        val f = Lg.file(this)
        info.text = if (f.exists()) f.readText().takeLast(2500) else "Log bo'sh"
    }
}

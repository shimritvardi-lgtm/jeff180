package com.jeff.assistant

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat

class JeffWakeWordService : Service() {

    private var speechRecognizer: SpeechRecognizer? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var isActive = true
    private var isPausedForOverlay = false
    private var recognizerComponents: List<ComponentName?> = listOf(null)
    private var recognizerIdx = 0
    private var consecutiveErrors = 0
    private var noMatchCount = 0
    private var listenCycleCount = 0
    private var listenLang = "he-IL"
    private var isSpeechStarted = false

    private val restartRunnable = Runnable { startListeningLoop() }
    private val watchdogRunnable = Runnable {
        if (!isActive || isPausedForOverlay) return@Runnable
        destroyRecognizer()
        if (isMediaPlaying()) {
            restartDelayed(750L)
            return@Runnable
        }
        if (recognizerComponents.size > 1) {
            recognizerIdx = (recognizerIdx + 1) % recognizerComponents.size
        }
        listenLang = "he-IL"
        startListeningLoop()
    }

    private fun isMediaPlaying(): Boolean {
        return try {
            val am = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            am?.isMusicActive == true
        } catch (_: Exception) {
            false
        }
    }

    private val overlayReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_OVERLAY_OPENED -> {
                    isPausedForOverlay = true
                    mainHandler.removeCallbacks(restartRunnable)
                    mainHandler.removeCallbacks(watchdogRunnable)
                    mainHandler.post {
                        destroyRecognizer()
                    }
                }
                ACTION_OVERLAY_CLOSED -> {
                    isPausedForOverlay = false
                    consecutiveErrors = 0
                    noMatchCount = 0
                    listenLang = "he-IL"
                    mainHandler.removeCallbacks(restartRunnable)
                    mainHandler.removeCallbacks(watchdogRunnable)
                    mainHandler.postDelayed(restartRunnable, 220L)
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (isPausedForOverlay && !JeffOverlayService.isRunning) {
            isPausedForOverlay = false
        }
        if (isActive && !isPausedForOverlay && speechRecognizer == null) {
            mainHandler.removeCallbacks(restartRunnable)
            mainHandler.post(restartRunnable)
        }
        return START_STICKY
    }

    override fun onCreate() {
        super.onCreate()
        if (!startForegroundNotification()) {
            stopSelf()
            return
        }
        refreshRecognizerCandidates()
        val filter = IntentFilter().apply {
            addAction(ACTION_OVERLAY_OPENED)
            addAction(ACTION_OVERLAY_CLOSED)
        }
        ContextCompat.registerReceiver(
            this,
            overlayReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        mainHandler.post { startListeningLoop() }
    }

    private fun refreshRecognizerCandidates() {
        val list = mutableListOf<ComponentName?>()
        try {
            val resolved = packageManager.queryIntentServices(
                Intent("android.speech.RecognitionService"),
                0
            )
            // Prefer Google Speech services first for accurate Hebrew & English recognition
            val sorted = resolved.sortedByDescending { ri ->
                val pkg = ri.serviceInfo?.packageName?.lowercase().orEmpty()
                when {
                    pkg.contains("google.android.tts") -> 100
                    pkg.contains("google.android.googlequicksearchbox") -> 90
                    pkg.contains("google.android.as") -> 85
                    pkg.contains("google") -> 75
                    pkg.contains("samsung") -> 40
                    else -> 10
                }
            }
            for (ri in sorted) {
                val si = ri.serviceInfo ?: continue
                list.add(ComponentName(si.packageName, si.name))
            }
        } catch (_: Exception) {
            // ignore query error
        }
        list.add(null) // system default fallback
        recognizerComponents = list.distinct()
        recognizerIdx = 0
    }

    private fun destroyRecognizer() {
        mainHandler.removeCallbacks(watchdogRunnable)
        try {
            speechRecognizer?.cancel()
        } catch (_: Exception) {
            // ignore
        }
        try {
            speechRecognizer?.destroy()
        } catch (_: Exception) {
            // ignore
        }
        speechRecognizer = null
    }

    private fun startForegroundNotification(): Boolean {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }

        val channelId = "jeff_wake_channel"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "בר מאזין ברקע",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(channel)
        }

        val summonIntent = Intent(this, JeffOverlayService::class.java)
        val pendingSummon = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(
                this,
                1,
                summonIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } else {
            PendingIntent.getService(
                this,
                1,
                summonIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        }

        val notification: Notification = NotificationCompat.Builder(this, channelId)
            .setContentTitle("בר פעיל ברקע")
            .setContentText("אמור \"היי בר\" ממסך הבית או מכל אפליקציה")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pendingSummon)
            .setOngoing(true)
            .build()

        return try {
            ServiceCompat.startForeground(
                this,
                101,
                notification,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                } else {
                    0
                }
            )
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun ensureRecognizer(): SpeechRecognizer? {
        if (speechRecognizer == null) {
            val comp = recognizerComponents.getOrNull(recognizerIdx)
            val created = try {
                if (comp != null) {
                    SpeechRecognizer.createSpeechRecognizer(this, comp)
                } else {
                    SpeechRecognizer.createSpeechRecognizer(this)
                }
            } catch (_: Exception) {
                try {
                    SpeechRecognizer.createSpeechRecognizer(this)
                } catch (_: Exception) {
                    null
                }
            } ?: return null

            created.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    consecutiveErrors = 0
                    isSpeechStarted = false
                    mainHandler.removeCallbacks(watchdogRunnable)
                    mainHandler.postDelayed(watchdogRunnable, 8500L)
                }
                override fun onBeginningOfSpeech() {
                    isSpeechStarted = true
                    mainHandler.removeCallbacks(watchdogRunnable)
                    mainHandler.postDelayed(watchdogRunnable, 5000L)
                }
                override fun onRmsChanged(rmsdB: Float) = Unit
                override fun onBufferReceived(buffer: ByteArray?) = Unit
                override fun onEndOfSpeech() {
                    mainHandler.removeCallbacks(watchdogRunnable)
                    mainHandler.postDelayed(watchdogRunnable, 2000L)
                }
                override fun onEvent(eventType: Int, params: Bundle?) = Unit

                override fun onPartialResults(partialResults: Bundle?) {
                    mainHandler.removeCallbacks(watchdogRunnable)
                    mainHandler.postDelayed(watchdogRunnable, if (isSpeechStarted) 4500L else 5500L)
                    checkResults(partialResults)
                }

                override fun onResults(results: Bundle?) {
                    mainHandler.removeCallbacks(watchdogRunnable)
                    consecutiveErrors = 0
                    noMatchCount = 0
                    listenLang = "he-IL"
                    checkResults(results)
                    if (!isPausedForOverlay && isActive) {
                        listenCycleCount++
                        if (listenCycleCount % 10 == 0) {
                            destroyRecognizer()
                        }
                        restartDelayed(120L)
                    }
                }

                override fun onError(error: Int) {
                    mainHandler.removeCallbacks(watchdogRunnable)
                    if (isPausedForOverlay || !isActive) return
                    consecutiveErrors++

                    val needsSwitch =
                        error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                            error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ||
                            error == SpeechRecognizer.ERROR_SERVER_DISCONNECTED ||
                            error == SpeechRecognizer.ERROR_CLIENT ||
                            error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS

                    if (needsSwitch) {
                        destroyRecognizer()
                        val nextIdx = if (recognizerComponents.isNotEmpty()) {
                            (recognizerIdx + 1) % recognizerComponents.size
                        } else {
                            0
                        }
                        val wrappedAround = nextIdx <= recognizerIdx
                        recognizerIdx = nextIdx
                        if ((error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                            error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE) &&
                            wrappedAround
                        ) {
                            listenLang = if (listenLang == "he-IL") "en-US" else "he-IL"
                        } else if (wrappedAround) {
                            listenLang = "he-IL"
                        }
                        restartDelayed((250L * consecutiveErrors.coerceAtMost(4)))
                        return
                    }

                    if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY ||
                        error == SpeechRecognizer.ERROR_AUDIO
                    ) {
                        destroyRecognizer()
                        restartDelayed(320L)
                        return
                    }

                    if (error == SpeechRecognizer.ERROR_NO_MATCH ||
                        error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT
                    ) {
                        noMatchCount++
                        if (noMatchCount >= 5) {
                            noMatchCount = 0
                            destroyRecognizer()
                        }
                        restartDelayed(180L)
                        return
                    }

                    // Network / server / rate-limit: recreate cleanly with gentle backoff
                    destroyRecognizer()
                    val delay = (260L * consecutiveErrors.coerceAtMost(5))
                    restartDelayed(delay)
                }
            })
            speechRecognizer = created
        }
        return speechRecognizer
    }

    private fun startListeningLoop() {
        if (isPausedForOverlay && !JeffOverlayService.isRunning) {
            isPausedForOverlay = false
        }
        if (!isActive || isPausedForOverlay) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.removeCallbacks(watchdogRunnable)

        // Pause microphone SpeechRecognizer while YouTube/video/music plays so media never stutters
        if (isMediaPlaying()) {
            destroyRecognizer()
            restartDelayed(750L)
            return
        }

        val recognizer = ensureRecognizer()
        if (recognizer == null) {
            if (recognizerComponents.size > 1) {
                recognizerIdx = (recognizerIdx + 1) % recognizerComponents.size
            }
            restartDelayed(450L)
            return
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, listenLang)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, listenLang)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 5)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 160L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 240L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 320L)
        }
        try {
            isSpeechStarted = false
            recognizer.startListening(intent)
            mainHandler.postDelayed(watchdogRunnable, 2200L)
        } catch (_: Exception) {
            destroyRecognizer()
            if (recognizerComponents.size > 1) {
                recognizerIdx = (recognizerIdx + 1) % recognizerComponents.size
            }
            restartDelayed(220L)
        }
    }

    private fun checkResults(bundle: Bundle?) {
        if (isPausedForOverlay) return
        val list = bundle?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION) ?: return
        val matched = list.any { text ->
            val norm = text.lowercase()
                .replace("'", "")
                .replace("׳", "")
                .replace("״", "")
                .replace("\"", "")
                .replace("-", "")
                .replace(",", "")
                .replace(".", "")
                .replace("!", "")
                .replace("?", "")
                .trim()
            val compact = norm.replace(" ", "")
            norm == "בר" ||
                norm == "באר" ||
                norm == "הבר" ||
                norm == "bar" ||
                norm.startsWith("בר ") ||
                norm.startsWith("באר ") ||
                norm.startsWith("הבר ") ||
                norm.startsWith("bar ") ||
                norm.startsWith("אי בר") ||
                compact == "איבר" ||
                compact == "איבאר" ||
                compact == "אייבור" ||
                compact == "אייור" ||
                compact.contains("הייבר") ||
                compact.contains("היבר") ||
                compact.contains("הייבאר") ||
                compact.contains("היבאר") ||
                compact.contains("הייבור") ||
                compact.contains("היבור") ||
                compact.contains("אייבר") ||
                compact.contains("אייבאר") ||
                compact.contains("הייבער") ||
                compact.contains("היבער") ||
                compact.contains("הייפאר") ||
                compact.contains("הייפר") ||
                compact.contains("היפר") ||
                compact.contains("הייוואר") ||
                compact.contains("הייור") ||
                compact.contains("היור") ||
                compact.contains("שלוםבר") ||
                compact.contains("שלוםבאר") ||
                compact.contains("heybar") ||
                compact.contains("hibar") ||
                compact.contains("heybarr") ||
                compact.contains("haybar") ||
                compact.contains("hebar") ||
                compact.contains("eybar") ||
                compact.contains("heyvar") ||
                compact.contains("heybear") ||
                compact.contains("hibear") ||
                compact.contains("heypar") ||
                compact.contains("hipar") ||
                compact.contains("heyber") ||
                compact.contains("hiber") ||
                compact == "ibar" ||
                compact == "abar"
        }
        if (matched && Settings.canDrawOverlays(this)) {
            isPausedForOverlay = true
            mainHandler.removeCallbacks(restartRunnable)
            mainHandler.removeCallbacks(watchdogRunnable)
            destroyRecognizer()
            try {
                val svcIntent = Intent(this, JeffOverlayService::class.java).apply {
                    putExtra("active_package", JeffAccessibilityService.currentPackage)
                }
                ContextCompat.startForegroundService(this, svcIntent)
            } catch (_: Exception) {
                isPausedForOverlay = false
                restartDelayed(280L)
            }
        }
    }

    private fun restartDelayed(delayMs: Long = 100L) {
        if (!isActive || isPausedForOverlay) return
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.postDelayed(restartRunnable, delayMs)
    }

    override fun onDestroy() {
        isActive = false
        mainHandler.removeCallbacks(restartRunnable)
        mainHandler.removeCallbacks(watchdogRunnable)
        try {
            unregisterReceiver(overlayReceiver)
        } catch (_: Exception) {
            // ignore
        }
        destroyRecognizer()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val ACTION_OVERLAY_OPENED = "com.jeff.assistant.OVERLAY_OPENED"
        const val ACTION_OVERLAY_CLOSED = "com.jeff.assistant.OVERLAY_CLOSED"
    }
}

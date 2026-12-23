package com.markgurevich.ankigate

import android.accessibilityservice.AccessibilityService
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.util.TypedValue
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.speech.tts.TextToSpeech
import android.text.Html
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.util.Locale
import java.util.zip.ZipFile
import org.json.JSONObject

class LockAccessibilityService : AccessibilityService() {
    private lateinit var prefs: GatePrefs
    private var foregroundPackage: String = ""
    private var overlay: View? = null
    private var currentCard: ScheduledCard? = null
    private var cardStartedAt: Long = 0L
    private var answerVisible = false
    private lateinit var progress: GateProgress
    private var ttsEngine: TextToSpeech? = null
    private var ttsReady = false
    private var pendingSpeech: PendingSpeech? = null
    private var gateAudioManager: AudioManager? = null
    private var gateAudioFocusRequest: AudioFocusRequest? = null
    private var hasGateAudioFocus = false

    private data class PendingSpeech(val language: String, val text: String, val speed: Float)

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS) hasGateAudioFocus = false
    }

    private val handler = Handler(Looper.getMainLooper())
    private var pendingForegroundPackage: String? = null
    private var pendingForegroundEventTime: Long = 0L
    private var lastAppliedForegroundEventTime: Long = 0L

    private val pendingForegroundUpdate = object : Runnable {
        override fun run() {
            val candidate = pendingForegroundPackage ?: return
            val eventTime = pendingForegroundEventTime
            pendingForegroundPackage = null

            if (eventTime < lastAppliedForegroundEventTime) return
            if (candidate != foregroundPackage) {
                foregroundPackage = candidate
                lastAppliedForegroundEventTime = eventTime
                enforceGate()
            }
        }
    }

    private val monitor = object : Runnable {
        override fun run() {
            if (::prefs.isInitialized && ::progress.isInitialized) enforceGate()
            handler.postDelayed(this, 900L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = GatePrefs(this)
        progress = GateProgress(prefs.reviewProgressCount, prefs.countedCardKeys())
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        handler.removeCallbacks(monitor)
        handler.post(monitor)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val nextPackage = event?.packageName?.toString()
        if (nextPackage.isNullOrBlank()) return

        val eventTime = event.eventTime
        if (nextPackage == packageName) {
            // When the overlay is absent, this is likely the actual Anki Gate activity
            // becoming foreground. Do not let the remembered Instagram package re-cover
            // the settings screen after the master switch is enabled.
            if (overlay == null && eventTime >= lastAppliedForegroundEventTime) {
                handler.removeCallbacks(pendingForegroundUpdate)
                pendingForegroundPackage = null
                foregroundPackage = packageName
                lastAppliedForegroundEventTime = eventTime
            }
            return
        }
        if (eventTime < lastAppliedForegroundEventTime) return

        // A later event for the already tracked app invalidates a queued transition away
        // from it. This prevents stale launcher/system events from briefly uncovering it.
        if (nextPackage == foregroundPackage) {
            handler.removeCallbacks(pendingForegroundUpdate)
            pendingForegroundPackage = null
            lastAppliedForegroundEventTime = maxOf(lastAppliedForegroundEventTime, eventTime)
            return
        }

        if (!isRealAppOrHomeWindow(nextPackage)) return

        // Window-state events can arrive in quick bursts for the same underlying app.
        // Apply a package change only after it remains the latest valid candidate briefly.
        if (pendingForegroundPackage != nextPackage) {
            pendingForegroundPackage = nextPackage
            pendingForegroundEventTime = eventTime
            handler.removeCallbacks(pendingForegroundUpdate)
            handler.postDelayed(pendingForegroundUpdate, FOREGROUND_DEBOUNCE_MS)
        } else {
            pendingForegroundEventTime = maxOf(pendingForegroundEventTime, eventTime)
        }
    }

    private fun isRealAppOrHomeWindow(candidatePackage: String): Boolean {
        // If it is an explicitly gated app, it is a valid foreground candidate even if
        // the package was installed by the device manufacturer.
        if (prefs.selectedPackages().contains(candidatePackage)) return true

        // Ignore status bars, permission overlays, and keyboards. Their window-state
        // events may occur while the user is still in the app being gated.
        if (candidatePackage in TRANSIENT_WINDOW_PACKAGES) return false

        val homePackage = try {
            packageManager.resolveActivity(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
                android.content.pm.PackageManager.MATCH_DEFAULT_ONLY
            )?.activityInfo?.packageName
        } catch (_: Exception) {
            null
        }
        if (!homePackage.isNullOrBlank() && candidatePackage == homePackage) return true

        // Settings and the app's own recovery paths are deliberately unblocked.
        if (GatePrefs.isAlwaysAllowedPackage(candidatePackage)) return true

        // For other packages, require an actual launcher activity rather than accepting
        // arbitrary transient windows from services or embedded UI.
        return try {
            packageManager.getLaunchIntentForPackage(candidatePackage) != null
        } catch (_: Exception) {
            false
        }
    }

    override fun onInterrupt() {
        // Do not remove the gate here: the regular monitor will continue enforcing it.
        // Removing it on an accessibility interruption causes a visible flash/reappear.
    }

    override fun onDestroy() {
        handler.removeCallbacks(monitor)
        handler.removeCallbacks(pendingForegroundUpdate)
        pendingForegroundPackage = null
        removeOverlay()
        ttsEngine?.stop()
        ttsEngine?.shutdown()
        ttsEngine = null
        super.onDestroy()
    }

    private fun enforceGate() {
        if (!prefs.blockingEnabled) {
            removeOverlay()
            return
        }

        val isMonitoredApp = foregroundPackage.isNotBlank() &&
            !GatePrefs.isAlwaysAllowedPackage(foregroundPackage) &&
            foregroundPackage != packageName &&
            prefs.selectedPackages().contains(foregroundPackage)

        if (!isMonitoredApp) {
            removeOverlay()
            return
        }

        if (System.currentTimeMillis() < prefs.unlockUntilMillis) {
            removeOverlay()
        } else if (overlay == null) {
            requestGateAudioFocus()
            pauseUnderlyingMedia()
            showLockScreen()
        }
    }

    private fun showLockScreen() {
        val root = newRoot()
        root.gravity = Gravity.CENTER

        root.addView(textView("ANKI GATE", 13f, ACCENT, true, Gravity.CENTER))
        addGap(root, 16)
        root.addView(textView("One batch before the scroll", 27f, Color.WHITE, true, Gravity.CENTER))
        addGap(root, 12)
        root.addView(textView(
            "Complete " + prefs.goalCount + " successful Anki reviews to unlock this app.",
            16f, TEXT_MUTED, false, Gravity.CENTER
        ))
        addGap(root, 18)

        val current = progress.successfulCount
        val progressLabel = if (current > 0) {
            "Progress saved: " + current + " / " + prefs.goalCount
        } else {
            "Again does not count. Good and Easy count once per card."
        }
        root.addView(textView(progressLabel, 14f, TEXT_MUTED, false, Gravity.CENTER))
        addGap(root, 28)

        root.addView(actionButton("Start reviewing", ACCENT) {
            startReview()
        }, centeredButtonParams())

        replaceOverlay(root)
    }

    private fun startReview() {
        try {
            currentCard = AnkiRepository.nextScheduledCard(this)
            if (currentCard == null) {
                showNoCardsScreen()
                return
            }
            cardStartedAt = System.currentTimeMillis()
            answerVisible = false
            showReviewScreen()
        } catch (e: Exception) {
            showReviewError(explainAnkiError(e))
        }
    }

    private fun showReviewScreen() {
        val card = currentCard ?: run {
            showLockScreen()
            return
        }

        val root = newRoot()
        root.gravity = Gravity.TOP

        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        top.addView(textView("ANKI REVIEW", 13f, ACCENT, true, Gravity.START),
            LinearLayout.LayoutParams(0, dp(42), 1f))
        top.addView(textView("Leave review", 13f, TEXT_MUTED, false, Gravity.END).apply {
            isClickable = true
            isFocusable = true
            setOnClickListener { leaveReview() }
        }, LinearLayout.LayoutParams(dp(112), dp(42)))
        root.addView(top)

        val status = "Successful cards: " + progress.successfulCount + " / " + prefs.goalCount
        root.addView(textView(status, 15f, TEXT_MUTED, false, Gravity.START))
        addGap(root, 10)

        val web = WebView(this).apply {
            setBackgroundColor(PANEL)
            isVerticalScrollBarEnabled = true
            isHorizontalScrollBarEnabled = false
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest
                ): WebResourceResponse? {
                    val requestUri = request.url
                    if (requestUri.host == MEDIA_HOST) {
                        val segments = requestUri.pathSegments
                        if (segments.firstOrNull() != "media" || segments.size != 2) {
                            return emptyMediaResponse()
                        }
                        val rangeHeader = request.requestHeaders.entries
                            .firstOrNull { it.key.equals("Range", ignoreCase = true) }?.value
                        return openMediaResponse(segments[1], rangeHeader)
                    }
                    // Keep card content offline: only local media handled by this service is allowed.
                    if (requestUri.scheme == "http" || requestUri.scheme == "https") {
                        return emptyMediaResponse()
                    }
                    return null
                }

                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest
                ): Boolean = openCardLink(request.url.toString())

                @Suppress("DEPRECATION")
                override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean =
                    url?.let(::openCardLink) ?: true
            }
            settings.javaScriptEnabled = false
            settings.domStorageEnabled = false
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.blockNetworkLoads = false
            settings.loadsImagesAutomatically = true
            settings.mediaPlaybackRequiresUserGesture = false
        }
        val html = if (answerVisible) card.answerHtml else card.questionHtml
        web.loadDataWithBaseURL(
            "https://ankigate.invalid/",
            cardHtml(html),
            "text/html",
            "UTF-8",
            null
        )
        root.addView(web, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ).apply {
            topMargin = dp(8)
            bottomMargin = dp(12)
        })

        if (!answerVisible) {
            root.addView(actionButton("Show answer", ACCENT) {
                answerVisible = true
                showReviewScreen()
            }, fullButtonParams())
        } else {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
            }
            addGradeButton(row, "Again", RED, 1)
            if (card.buttonCount >= 3) addGradeButton(row, "Hard", ORANGE, 2)
            addGradeButton(row, "Good", GREEN, 3)
            if (card.buttonCount >= 4) addGradeButton(row, "Easy", BLUE, 4)
            root.addView(row, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(58)
            ))
            addGap(root, 8)
            val countRule = if (prefs.countHard) "Hard, Good and Easy count once per card."
                else "Only Good and Easy count. Again and Hard do not."
            root.addView(textView(countRule, 12f, TEXT_MUTED, false, Gravity.CENTER))
        }

        replaceOverlay(root)
    }

    private fun addGradeButton(row: LinearLayout, label: String, color: Int, ease: Int) {
        val button = actionButton(label, color) { recordGrade(ease) }
        val lp = LinearLayout.LayoutParams(0, dp(52), 1f)
        lp.marginEnd = dp(5)
        if (row.childCount > 0) lp.marginStart = dp(5)
        row.addView(button, lp)
    }

    private fun recordGrade(ease: Int) {
        val card = currentCard ?: return
        try {
            AnkiRepository.answerCard(
                this,
                card,
                ease,
                System.currentTimeMillis() - cardStartedAt
            )

            progress.record(card.key, ease, prefs.countHard)
            prefs.saveReviewProgress(progress.successfulCount, progress.countedCardKeys)

            if (progress.successfulCount >= prefs.goalCount) {
                completeUnlock()
                return
            }

            currentCard = null
            startReview()
        } catch (e: Exception) {
            showReviewError(explainAnkiError(e))
        }
    }

    private fun completeUnlock() {
        val minutes = prefs.unlockMinutes
        prefs.unlockUntilMillis = System.currentTimeMillis() + minutes * 60_000L
        progress.reset()
        prefs.saveReviewProgress(0, emptySet())
        currentCard = null
        removeOverlay()
        Toast.makeText(this, "Unlocked for " + minutes + " minutes", Toast.LENGTH_SHORT).show()
    }

    private fun showNoCardsScreen() {
        val root = newRoot()
        root.gravity = Gravity.CENTER
        root.addView(textView("No scheduled cards", 25f, Color.WHITE, true, Gravity.CENTER))
        addGap(root, 14)
        root.addView(textView(
            "AnkiDroid has no available card in its currently selected deck. Select a deck with cards ready to review, then try again.",
            15f, TEXT_MUTED, false, Gravity.CENTER
        ))
        addGap(root, 24)
        root.addView(actionButton("Try again", ACCENT) { startReview() }, fullButtonParams())
        addGap(root, 10)
        root.addView(actionButton("Open AnkiDroid", PANEL_LIGHT) { openAnkiDroid() }, fullButtonParams())
        addGap(root, 10)
        root.addView(actionButton("Back", PANEL_LIGHT) { showLockScreen() }, fullButtonParams())
        replaceOverlay(root)
    }

    private fun showReviewError(message: String) {
        currentCard = null
        val root = newRoot()
        root.gravity = Gravity.CENTER
        root.addView(textView("Could not load Anki", 25f, Color.WHITE, true, Gravity.CENTER))
        addGap(root, 12)
        root.addView(textView(message, 14f, TEXT_MUTED, false, Gravity.CENTER))
        addGap(root, 22)
        root.addView(actionButton("Retry", ACCENT) { startReview() }, fullButtonParams())
        addGap(root, 10)
        root.addView(actionButton("Open AnkiDroid", PANEL_LIGHT) { openAnkiDroid() }, fullButtonParams())
        addGap(root, 10)
        root.addView(actionButton("Back to gate", PANEL_LIGHT) { showLockScreen() }, fullButtonParams())
        replaceOverlay(root)
    }

    private fun explainAnkiError(error: Exception): String {
        val raw = error.message.orEmpty()
        return when {
            !AnkiRepository.isInstalled(this) ->
                "Install AnkiDroid first. Your cards stay in AnkiDroid."
            error is SecurityException || raw.contains("permission", ignoreCase = true) ->
                "Open Anki Gate settings and tap Grant AnkiDroid API permission. Then enable AnkiDroid API in AnkiDroid → Settings → Advanced → Plugins, and retry."
            raw.contains("provider", ignoreCase = true) || raw.contains("authority", ignoreCase = true) ->
                "Open Anki Gate settings and tap Grant AnkiDroid API permission, then enable AnkiDroid API in AnkiDroid → Settings → Advanced → Plugins."
            raw.isBlank() ->
                "Check that AnkiDroid is installed, grant its API permission in Anki Gate settings, and enable AnkiDroid API in AnkiDroid → Settings → Advanced → Plugins."
            else ->
                raw.take(240) + "\n\nCheck Anki Gate's API permission and enable AnkiDroid API in AnkiDroid → Settings → Advanced → Plugins."
        }
    }

    private fun openAnkiDroid() {
        try {
            val launch = packageManager.getLaunchIntentForPackage("com.ichi2.anki")
            if (launch == null) {
                Toast.makeText(this, "AnkiDroid is not installed.", Toast.LENGTH_SHORT).show()
            } else {
                currentCard = null
                startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        } catch (_: Exception) {
            Toast.makeText(this, "Could not open AnkiDroid.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun pauseUnderlyingMedia() {
        try {
            val manager = getSystemService(AUDIO_SERVICE) as AudioManager
            val now = SystemClock.uptimeMillis()
            manager.dispatchMediaKeyEvent(
                KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 0)
            )
            manager.dispatchMediaKeyEvent(
                KeyEvent(now + 1, now + 1, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE, 0)
            )
        } catch (_: Exception) {
            // Some apps ignore media-button events; exclusive audio focus remains the fallback.
        }
    }

    private fun openCardLink(rawUrl: String): Boolean {
        val uri = try {
            Uri.parse(rawUrl)
        } catch (_: Exception) {
            return true
        }
        val scheme = uri.scheme?.lowercase().orEmpty()

        if (scheme == "ankigate-tts" && uri.host == "speak") {
            val language = uri.getQueryParameter("lang") ?: "ja-JP"
            val spokenText = uri.getQueryParameter("text").orEmpty()
            val speed = uri.getQueryParameter("speed")?.toFloatOrNull() ?: 1.0f
            speakText(language, spokenText, speed)
            return true
        }

        // Keep the card's local document and our intercepted media URLs inside WebView.
        if (uri.host == MEDIA_HOST || uri.host == "ankigate.invalid") return false
        if (scheme in setOf("", "javascript", "file", "content", "data", "blob", "about")) return true

        try {
            val intent = (if (scheme == "intent") {
                Intent.parseUri(rawUrl, Intent.URI_INTENT_SCHEME)
            } else {
                Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
            }).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

            if (intent.resolveActivity(packageManager) != null) {
                startActivity(intent)
            } else {
                val fallbackUrl = intent.getStringExtra("browser_fallback_url")
                if (!fallbackUrl.isNullOrBlank()) {
                    startActivity(
                        Intent(Intent.ACTION_VIEW, Uri.parse(fallbackUrl))
                            .addCategory(Intent.CATEGORY_BROWSABLE)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                } else {
                    Toast.makeText(this, "No installed app can open this card link.", Toast.LENGTH_SHORT).show()
                }
            }
        } catch (_: Exception) {
            Toast.makeText(this, "Could not open this card link.", Toast.LENGTH_SHORT).show()
        }
        return true
    }

    private fun speakText(language: String, text: String, speed: Float) {
        if (text.isBlank()) return
        pendingSpeech = PendingSpeech(language.replace('_', '-'), text.trim(), speed.coerceIn(0.5f, 2.0f))
        if (ttsEngine == null) {
            ttsEngine = TextToSpeech(this) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    ttsReady = true
                    speakPendingText()
                } else {
                    Toast.makeText(this, "Android text-to-speech is unavailable.", Toast.LENGTH_LONG).show()
                }
            }
        } else if (ttsReady) speakPendingText()
    }

    private fun speakPendingText() {
        val request = pendingSpeech ?: return
        pendingSpeech = null
        val engine = ttsEngine ?: return
        val result = engine.setLanguage(Locale.forLanguageTag(request.language))
        if (result == TextToSpeech.LANG_MISSING_DATA || result == TextToSpeech.LANG_NOT_SUPPORTED) {
            Toast.makeText(
                this,
                "No installed TTS voice for " + request.language + ". Install its voice data in Android text-to-speech settings.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        engine.setSpeechRate(request.speed)
        engine.speak(request.text, TextToSpeech.QUEUE_FLUSH, null, "anki-gate-tts-" + System.currentTimeMillis())
    }

    private fun requestGateAudioFocus() {
        val manager = getSystemService(AUDIO_SERVICE) as AudioManager
        gateAudioManager = manager
        if (gateAudioFocusRequest == null) {
            val attributes = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            gateAudioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(attributes)
                .setAcceptsDelayedFocusGain(false)
                .setOnAudioFocusChangeListener(audioFocusListener, handler)
                .setWillPauseWhenDucked(true)
                .build()
        }
        if (!hasGateAudioFocus) {
            hasGateAudioFocus =
                manager.requestAudioFocus(gateAudioFocusRequest!!) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }

    private fun abandonGateAudioFocus() {
        val manager = gateAudioManager
        val request = gateAudioFocusRequest
        if (manager != null && request != null && hasGateAudioFocus) {
            manager.abandonAudioFocusRequest(request)
        }
        hasGateAudioFocus = false
    }

    private fun leaveReview() {
        currentCard = null
        answerVisible = false
        if (!performGlobalAction(GLOBAL_ACTION_HOME)) {
            Toast.makeText(
                this,
                "Could not return to Home. Use your Android Home button or gesture.",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    @Suppress("DEPRECATION")
    private fun replaceOverlay(view: View) {
        // Use the system's normal available window bounds rather than estimating system bar sizes.
        removeOverlay(releaseAudioFocus = false)
        requestGateAudioFocus()
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            0,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

        try {
            wm.addView(view, params)
            overlay = view
        } catch (_: Exception) {
            overlay = null
            abandonGateAudioFocus()
            Toast.makeText(this, "Could not display the gate overlay.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun removeOverlay(releaseAudioFocus: Boolean = true) {
        val old = overlay
        if (old != null) {
            overlay = null
            try {
                (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(old)
            } catch (_: Exception) {
                // The system may already have removed the accessibility overlay.
            }
        }
        if (releaseAudioFocus) abandonGateAudioFocus()
    }

    private fun newRoot(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(22), dp(24), dp(22), dp(24))
        setBackgroundColor(BACKGROUND)
        isClickable = true
        isFocusable = true
    }

    private fun textView(
        text: String,
        size: Float,
        color: Int,
        bold: Boolean,
        gravity: Int
    ): TextView = TextView(this).apply {
        this.text = text
        textSize = size
        setTextColor(color)
        this.gravity = gravity
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        includeFontPadding = true
        setLineSpacing(dp(3).toFloat(), 1.0f)
    }

    private fun actionButton(
        label: String,
        background: Int,
        foreground: Int = Color.WHITE,
        action: () -> Unit
    ): TextView = TextView(this).apply {
        text = label
        textSize = 15f
        setTextColor(foreground)
        gravity = Gravity.CENTER
        setPadding(dp(14), dp(12), dp(14), dp(12))
        this.background = GradientDrawable().apply {
            setColor(background)
            cornerRadius = dp(14).toFloat()
        }
        isClickable = true
        isFocusable = true
        setOnClickListener { action() }
        contentDescription = label
    }

    private fun addGap(parent: LinearLayout, height: Int) {
        parent.addView(View(this), LinearLayout.LayoutParams(1, dp(height)))
    }

    private fun centeredButtonParams() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, dp(54)
    ).apply {
        leftMargin = dp(18)
        rightMargin = dp(18)
    }

    private fun fullButtonParams() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, dp(54)
    )

    private fun cardHtml(content: String): String {
        return "<!doctype html><html><head><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"/>" +
            "<style>html,body{margin:0;padding:0;background:#252936;color:#f6f7fb;font-family:sans-serif;" +
            "font-size:22px;line-height:1.6;overflow-wrap:anywhere}body{padding:20px}" +
            "img,video{max-width:100%;height:auto}audio{display:block;width:100%;max-width:100%;margin:14px 0}" +
            ".tts-button{display:inline-block;padding:10px 15px;margin:8px 0;border-radius:10px;background:#575ce5;color:white;text-decoration:none}" +
            ".audio-unavailable{font-size:16px;color:#ffcf8b;background:#34394a;padding:12px;border-radius:8px}" +
            "a{color:#a9adff}</style></head><body>" +
            rewriteMediaReferences(replaceSoundMarkers(replaceAnkiPlayMarkers(replaceTtsMarkers(content)))) + "</body></html>"
    }

    private fun replaceTtsMarkers(content: String): String {
        val ankiMarker = Regex("""(?is)\[anki:tts\s+([^\]]*)\](.*?)\[/anki:tts\]""")
        var updated = ankiMarker.replace(content) { match ->
            val options = match.groupValues[1]
            val rawText = match.groupValues[2]
            val spokenText = Html.fromHtml(rawText, Html.FROM_HTML_MODE_LEGACY).toString().trim()
            val language = Regex("""(?i)\blang\s*=\s*["']?([^\s"'\]]+)""")
                .find(options)?.groupValues?.get(1) ?: "ja-JP"
            val speed = Regex("""(?i)\bspeed\s*=\s*["']?([0-9.]+)""")
                .find(options)?.groupValues?.get(1) ?: "1.0"
            makeTtsButton(spokenText, language, speed)
        }

        // AnkiDroid-specific TTS markup is also common in shared note templates.
        val htmlTts = Regex("""(?is)<tts\b([^>]*)>(.*?)</tts\s*>""")
        updated = htmlTts.replace(updated) { match ->
            val attributes = match.groupValues[1]
            val service = Regex("""(?i)\bservice\s*=\s*["']?([^\s"'>]+)""")
                .find(attributes)?.groupValues?.get(1)
            if (!service.isNullOrBlank() && !service.equals("android", ignoreCase = true)) {
                match.value
            } else {
                val rawText = match.groupValues[2]
                val spokenText = Html.fromHtml(rawText, Html.FROM_HTML_MODE_LEGACY).toString().trim()
                val language = Regex("""(?i)\bvoice\s*=\s*["']?([^\s"'>]+)""")
                    .find(attributes)?.groupValues?.get(1)
                    ?: Regex("""(?i)\blang\s*=\s*["']?([^\s"'>]+)""")
                        .find(attributes)?.groupValues?.get(1)
                    ?: "ja-JP"
                val speed = Regex("""(?i)\bspeed\s*=\s*["']?([0-9.]+)""")
                    .find(attributes)?.groupValues?.get(1) ?: "1.0"
                makeTtsButton(spokenText, language, speed)
            }
        }
        return updated
    }

    private fun makeTtsButton(text: String, language: String, speed: String): String {
        if (text.isBlank()) return ""
        val link = Uri.Builder()
            .scheme("ankigate-tts")
            .authority("speak")
            .appendQueryParameter("lang", language)
            .appendQueryParameter("speed", speed)
            .appendQueryParameter("text", text)
            .build()
            .toString()
        return "<a class=\"tts-button\" href=\"" + htmlEscape(link) +
            "\">▶ Play speech</a>"
    }

    private fun rewriteMediaReferences(content: String): String {
        val srcPattern = Regex("""(?i)(src\s*=\s*["'])(?!https?://|data:|file:|content:)([^"']+)(["'])""")
        return srcPattern.replace(content) { match ->
            val fileName = match.groupValues[2].trim().removePrefix("./")
            if (fileName.isBlank() || fileName.contains("..") || fileName.startsWith("/")) {
                match.value
            } else {
                match.groupValues[1] + "https://" + MEDIA_HOST + "/media/" +
                    Uri.encode(fileName) + match.groupValues[3]
            }
        }
    }

    private fun replaceAnkiPlayMarkers(content: String): String {
        val marker = Regex("""(?i)\[anki:play:[qa]:\d+\]""")
        if (!marker.containsMatchIn(content)) return content

        val spokenText = extractPrimaryJapaneseText(content)
        val language = if (spokenText.isNotBlank()) "ja-JP" else "en-US"
        return marker.replace(content) {
            if (spokenText.isNotBlank()) makeTtsButton(spokenText, language, "1.0")
            else "<span class=\"audio-unavailable\">No text available for speech.</span>"
        }
    }

    private fun extractPrimaryJapaneseText(html: String): String {
        val cleanedHtml = html
            .replace(Regex("""(?is)<rt\b[^>]*>.*?</rt\s*>"""), " ")
            .replace(Regex("""(?is)<rp\b[^>]*>.*?</rp\s*>"""), " ")
            .replace(Regex("""(?is)<script\b[^>]*>.*?</script\s*>"""), " ")
            .replace(Regex("""(?is)<style\b[^>]*>.*?</style\s*>"""), " ")
            .replace(Regex("""(?i)\[sound:[^\]]+\]"""), " ")
            .replace(Regex("""(?i)\[anki:play:[^\]]+\]"""), " ")
        val visibleText = Html.fromHtml(cleanedHtml, Html.FROM_HTML_MODE_LEGACY)
            .toString()
            .replace(160.toChar(), ' ')
        val japanese = Regex("""[\u3040-\u30FF\u3400-\u9FFF\uF900-\uFAFFー々〆ヵヶ]+""")
        return japanese.find(visibleText)?.value.orEmpty()
    }

    private fun replaceSoundMarkers(content: String): String {
        val soundTag = Regex("""\[sound:([^\]]+)\]""", RegexOption.IGNORE_CASE)
        if (!soundTag.containsMatchIn(content)) return content

        // The media player URL is inaccessible for some protected AnkiDroid exports.
        // Use a real Android TTS button rather than a misleading 0:00 audio player.
        val spokenText = extractPrimaryJapaneseText(content)
        val language = if (spokenText.isNotBlank()) "ja-JP" else "en-US"
        var first = true
        return soundTag.replace(content) {
            if (first) {
                first = false
                if (spokenText.isNotBlank()) makeTtsButton(spokenText, language, "1.0")
                else "<span class=\"audio-unavailable\">Audio is unavailable and this card has no readable text for TTS.</span>"
            } else {
                ""
            }
        }
    }

    private fun openMediaResponse(fileName: String, rangeHeader: String?): WebResourceResponse {
        val file = resolveMediaFile(fileName) ?: return emptyMediaResponse()
        val length = file.length()
        if (length <= 0L) return emptyMediaResponse()

        val requestedRange = !rangeHeader.isNullOrBlank() && rangeHeader.startsWith("bytes=", ignoreCase = true)
        val range = if (requestedRange) parseMediaRange(rangeHeader!!, length) else null
        if (requestedRange && range == null) {
            return WebResourceResponse(
                audioMimeType(fileName), null, 416, "Range Not Satisfiable",
                mapOf("Content-Range" to "bytes */$length", "Content-Length" to "0", "Accept-Ranges" to "bytes"),
                ByteArrayInputStream(ByteArray(0))
            )
        }
        val start = range?.first ?: 0L
        val end = range?.last ?: length - 1L
        val responseLength = end - start + 1L
        val headers = linkedMapOf(
            "Content-Type" to audioMimeType(fileName),
            "Content-Length" to responseLength.toString(),
            "Accept-Ranges" to "bytes",
            "Cache-Control" to "no-store"
        )
        val status = if (range == null) 200 else 206
        val reason = if (range == null) "OK" else "Partial Content"
        if (range != null) headers["Content-Range"] = "bytes $start-$end/$length"

        val stream = FileInputStream(file)
        stream.channel.position(start)
        val limited = object : FilterInputStream(stream) {
            private var remaining = responseLength
            override fun read(): Int {
                if (remaining <= 0L) return -1
                val value = super.read()
                if (value >= 0) remaining--
                return value
            }
            @Throws(IOException::class)
            override fun read(buffer: ByteArray, offset: Int, count: Int): Int {
                if (remaining <= 0L) return -1
                val allowed = minOf(count.toLong(), remaining).toInt()
                val readCount = super.read(buffer, offset, allowed)
                if (readCount > 0) remaining -= readCount.toLong()
                return readCount
            }
        }
        return WebResourceResponse(audioMimeType(fileName), null, status, reason, headers, limited)
    }

    private fun parseMediaRange(header: String, length: Long): LongRange? {
        val match = Regex("""bytes=(\d*)-(\d*)""", RegexOption.IGNORE_CASE).matchEntire(header.trim()) ?: return null
        val startText = match.groupValues[1]
        val endText = match.groupValues[2]
        val start: Long
        val end: Long
        if (startText.isEmpty()) {
            val suffixLength = endText.toLongOrNull()?.takeIf { it > 0L } ?: return null
            start = (length - suffixLength).coerceAtLeast(0L)
            end = length - 1L
        } else {
            start = startText.toLongOrNull() ?: return null
            end = if (endText.isEmpty()) length - 1L else (endText.toLongOrNull() ?: return null)
        }
        if (start < 0L || start >= length || end < start) return null
        return start..end.coerceAtMost(length - 1L)
    }

    private fun resolveMediaFile(fileName: String): File? {
        val decodedName = Uri.decode(fileName)
        if (decodedName.isBlank() || decodedName.contains('/') || decodedName.contains("..")) return null

        val directCandidates = listOf(
            File("/storage/emulated/0/Android/data/com.ichi2.anki/files/AnkiDroid/collection.media", decodedName),
            File("/storage/emulated/0/AnkiDroid/collection.media", decodedName)
        )
        directCandidates.firstOrNull { it.isFile && it.canRead() }?.let { return it }

        val tree = prefs.mediaTreeUri
        if (tree.isNotBlank()) {
            try {
                val treeUri = Uri.parse(tree)
                val rootId = DocumentsContract.getTreeDocumentId(treeUri)
                val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, rootId)
                val projection = arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME
                )
                var found: Uri? = null
                contentResolver.query(children, projection, null, null, null)?.use { cursor ->
                    val idCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameCol = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    if (idCol >= 0 && nameCol >= 0) {
                        while (cursor.moveToNext()) {
                            if (Uri.decode(cursor.getString(nameCol)) == decodedName) {
                                found = DocumentsContract.buildDocumentUriUsingTree(treeUri, cursor.getString(idCol))
                                break
                            }
                        }
                    }
                }
                val source = found
                if (source != null) {
                    val cached = File(cacheDir, "anki_gate_tree_media_" + decodedName.hashCode() + "." +
                        decodedName.substringAfterLast('.', "bin"))
                    if (!cached.isFile || cached.length() == 0L) {
                        contentResolver.openInputStream(source)?.use { input ->
                            cached.outputStream().use { output -> input.copyTo(output) }
                        }
                    }
                    if (cached.isFile && cached.length() > 0L) return cached
                }
            } catch (_: Exception) { }
        }
        return resolveApkgMediaFile(decodedName)
    }

    private fun resolveApkgMediaFile(fileName: String): File? {
        val sourceUri = prefs.mediaApkgUri
        if (sourceUri.isBlank()) return null
        val wanted = Uri.decode(fileName)
        return try {
            val apkg = File(cacheDir, "anki_gate_media_fallback_" + sourceUri.hashCode() + ".apkg")
            if (!apkg.isFile || apkg.length() == 0L) {
                contentResolver.openInputStream(Uri.parse(sourceUri))?.use { input ->
                    apkg.outputStream().use { output -> input.copyTo(output) }
                } ?: return null
            }
            ZipFile(apkg).use { zip ->
                val mediaIndex = zip.getEntry("media")
                var stored: String? = null
                if (mediaIndex != null) {
                    val indexJson = zip.getInputStream(mediaIndex).bufferedReader(Charsets.UTF_8).use { it.readText() }
                    val index = JSONObject(indexJson)
                    val keys = index.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val value = Uri.decode(index.optString(key))
                        if (value == wanted && zip.getEntry(key) != null) {
                            stored = key
                            break
                        }
                        val mappedEntry = index.optString(key)
                        if (Uri.decode(key) == wanted && zip.getEntry(mappedEntry) != null) {
                            stored = mappedEntry
                            break
                        }
                    }
                }
                if (stored == null && zip.getEntry(wanted) != null) stored = wanted
                val entry = stored?.let { zip.getEntry(it) } ?: return null
                val extension = wanted.substringAfterLast('.', "bin").replace(Regex("[^A-Za-z0-9]"), "")
                val extracted = File(cacheDir, "anki_gate_cached_media_" + sourceUri.hashCode() + "_" +
                    wanted.hashCode() + "." + extension)
                if (!extracted.isFile || extracted.length() == 0L) {
                    zip.getInputStream(entry).use { input ->
                        extracted.outputStream().use { output -> input.copyTo(output) }
                    }
                }
                if (extracted.isFile && extracted.length() > 0L) extracted else null
            }
        } catch (_: Exception) { null }
    }

    private fun emptyMediaResponse(): WebResourceResponse =
        WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))

    private fun audioMimeType(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase()) {
        "mp3" -> "audio/mpeg"
        "m4a", "mp4", "aac" -> "audio/mp4"
        "wav" -> "audio/wav"
        "ogg", "oga", "opus" -> "audio/ogg"
        "flac" -> "audio/flac"
        "webm" -> "audio/webm"
        "png" -> "image/png"
        "jpg", "jpeg" -> "image/jpeg"
        "gif" -> "image/gif"
        "webp" -> "image/webp"
        "svg" -> "image/svg+xml"
        "avif" -> "image/avif"
        else -> "application/octet-stream"
    }

    private fun htmlEscape(value: String): String =
        value.replace("&", "&amp;")
            .replace("\"", "&quot;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    companion object {
        private const val FOREGROUND_DEBOUNCE_MS = 250L
        private const val MEDIA_HOST = "ankigate.invalid"
        private val TRANSIENT_WINDOW_PACKAGES = setOf(
            "com.android.systemui",
            "com.samsung.android.systemui",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller",
            "com.samsung.android.packageinstaller",
            "com.google.android.inputmethod.latin",
            "com.android.inputmethod.latin",
            "com.samsung.android.honeyboard",
            "com.touchtype.swiftkey",
            "com.microsoft.swiftkey"
        )

        private const val BACKGROUND = 0xFF171923.toInt()
        private const val PANEL = 0xFF252936.toInt()
        private const val PANEL_LIGHT = 0xFF34394A.toInt()
        private const val TEXT_MUTED = 0xFFB8BDCE.toInt()
        private const val ACCENT = 0xFF575CE5.toInt()
        private const val RED = 0xFFB43B47.toInt()
        private const val ORANGE = 0xFF9C6326.toInt()
        private const val GREEN = 0xFF21845D.toInt()
        private const val BLUE = 0xFF315FC6.toInt()
    }
}

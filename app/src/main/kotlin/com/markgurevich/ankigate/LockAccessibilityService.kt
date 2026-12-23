package com.markgurevich.ankigate

import android.accessibilityservice.AccessibilityService
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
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
import android.util.DisplayMetrics
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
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
                    if (requestUri.host != MEDIA_HOST) return null
                    val segments = requestUri.pathSegments
                    if (segments.firstOrNull() != "media" || segments.size != 2) {
                        return emptyMediaResponse()
                    }
                    return openMediaResponse(segments[1])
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
            settings.blockNetworkLoads = true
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

    private fun openCardLink(rawUrl: String): Boolean {
        val uri = try {
            Uri.parse(rawUrl)
        } catch (_: Exception) {
            return true
        }
        val scheme = uri.scheme?.lowercase().orEmpty()

        // Keep the card's local document and our intercepted media URLs inside WebView.
        if (uri.host == MEDIA_HOST || uri.host == "ankigate.invalid") return false
        if (scheme in setOf("", "javascript", "file", "content", "data", "blob", "about")) return true

        return try {
            val intent = if (scheme == "intent") {
                Intent.parseUri(rawUrl, Intent.URI_INTENT_SCHEME)
            } else {
                Intent(Intent.ACTION_VIEW, uri).addCategory(Intent.CATEGORY_BROWSABLE)
            }.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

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
        true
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

    private fun replaceOverlay(view: View) {
        removeOverlay()
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        // Size the accessibility window to the app-safe display area rather than drawing
        // over the system navigation area; Home/Back taps must remain available.
        @Suppress("DEPRECATION")
        val displayMetrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        (getSystemService(WINDOW_SERVICE) as WindowManager).defaultDisplay.getMetrics(displayMetrics)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            displayMetrics.heightPixels.coerceAtLeast(1),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            0,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
        }

        try {
            wm.addView(view, params)
            overlay = view
        } catch (e: Exception) {
            overlay = null
            Toast.makeText(this, "Could not display the gate overlay.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun removeOverlay() {
        val old = overlay ?: return
        overlay = null
        try {
            (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(old)
        } catch (_: Exception) {
            // The system may already have removed the accessibility overlay.
        }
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
            ".audio-unavailable{font-size:16px;color:#ffcf8b;background:#34394a;padding:12px;border-radius:8px}" +
            "a{color:#a9adff}</style></head><body>" +
            rewriteMediaReferences(replaceSoundMarkers(content)) + "</body></html>"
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

    private fun replaceSoundMarkers(content: String): String {
        val soundTag = Regex("""\[sound:([^\]]+)\]""", RegexOption.IGNORE_CASE)
        if (prefs.mediaTreeUri.isBlank() && prefs.mediaApkgUri.isBlank()) {
            return soundTag.replace(content) { match ->
                val name = htmlEscape(match.groupValues[1].trim())
                "<div class=\"audio-unavailable\">Audio file: " + name +
                    "<br/>To play audio, choose the collection.media folder or select an exported .apkg fallback in Anki Gate settings.</div>"
            }
        }

        var autoplayAssigned = false
        return soundTag.replace(content) { match ->
            val fileName = match.groupValues[1].trim()
            val autoPlay = if (!autoplayAssigned) {
                autoplayAssigned = true
                " autoplay"
            } else {
                ""
            }
            val url = "https://" + MEDIA_HOST + "/media/" + Uri.encode(fileName)
            "<audio controls" + autoPlay + " preload=\"auto\" src=\"" +
                htmlEscape(url) + "\">Audio playback is not supported.</audio>"
        }
    }

    private fun openMediaResponse(fileName: String): WebResourceResponse {
        val empty = { emptyMediaResponse() }
        if (fileName.isBlank() || fileName.contains('/') || fileName.contains("..")) return empty()

        val directCandidates = listOf(
            File("/storage/emulated/0/Android/data/com.ichi2.anki/files/AnkiDroid/collection.media", fileName),
            File("/storage/emulated/0/AnkiDroid/collection.media", fileName)
        )
        for (file in directCandidates) {
            try {
                if (file.isFile && file.canRead()) {
                    return WebResourceResponse(audioMimeType(fileName), null, FileInputStream(file))
                }
            } catch (_: Exception) { }
        }

        val savedTree = prefs.mediaTreeUri
        if (savedTree.isNotBlank()) {
            try {
                val treeUri = Uri.parse(savedTree)
                val rootDocumentId = DocumentsContract.getTreeDocumentId(treeUri)
                val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, rootDocumentId)
                val projection = arrayOf(
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME
                )
                var matchingDocumentUri: Uri? = null
                contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                    val idColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                    val nameColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    if (idColumn >= 0 && nameColumn >= 0) {
                        while (cursor.moveToNext()) {
                            if (cursor.getString(nameColumn) == fileName) {
                                matchingDocumentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, cursor.getString(idColumn))
                                break
                            }
                        }
                    }
                }
                val stream = matchingDocumentUri?.let { contentResolver.openInputStream(it) }
                if (stream != null) return WebResourceResponse(audioMimeType(fileName), null, stream)
            } catch (_: Exception) { }
        }
        return openApkgMediaResponse(fileName) ?: empty()
    }

    private fun openApkgMediaResponse(fileName: String): WebResourceResponse? {
        val savedApkg = prefs.mediaApkgUri
        if (savedApkg.isBlank()) return null
        return try {
            val cached = File(cacheDir, "anki_gate_media_fallback_" + savedApkg.hashCode() + ".apkg")
            if (!cached.isFile || cached.length() == 0L) {
                contentResolver.openInputStream(Uri.parse(savedApkg))?.use { input ->
                    cached.outputStream().use { output -> input.copyTo(output) }
                } ?: return null
            }
            ZipFile(cached).use { zip ->
                val mediaEntry = zip.getEntry("media") ?: return null
                val mediaJson = zip.getInputStream(mediaEntry).bufferedReader(Charsets.UTF_8).use { it.readText() }
                val mediaMap = JSONObject(mediaJson)
                var storedName: String? = null
                val keys = mediaMap.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    if (mediaMap.optString(key) == fileName) {
                        storedName = key
                        break
                    }
                }
                val entry = storedName?.let { zip.getEntry(it) } ?: return null
                val mediaCopy = File(cacheDir, "anki_gate_audio_" + fileName.hashCode() + "." + fileName.substringAfterLast('.', "bin"))
                zip.getInputStream(entry).use { input ->
                    mediaCopy.outputStream().use { output -> input.copyTo(output) }
                }
                WebResourceResponse(audioMimeType(fileName), null, FileInputStream(mediaCopy))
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

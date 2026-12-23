package com.markgurevich.ankigate

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import android.util.TypedValue

class MainActivity : Activity() {
    private lateinit var prefs: GatePrefs
    private lateinit var serviceStatus: TextView
    private lateinit var goalInput: EditText
    private lateinit var unlockInput: EditText
    private lateinit var countHardSwitch: Switch
    private lateinit var blockingSwitch: Switch
    private lateinit var mediaFolderStatus: TextView
    private val appBoxes = linkedMapOf<String, CheckBox>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = GatePrefs(this)
        buildScreen()
    }

    override fun onResume() {
        super.onResume()
        if (::serviceStatus.isInitialized) {
            updateServiceStatus()
        }
        if (::mediaFolderStatus.isInitialized) updateMediaFolderStatus()
    }

    private fun buildScreen() {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(BACKGROUND)
            isFillViewport = true
        }
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(24), dp(22), dp(30))
        }
        scroll.addView(page)
        setContentView(scroll)

        page.addView(text("ANKI GATE", 12f, ACCENT, true))
        addGap(page, 8)
        page.addView(text("Make scrolling something you earn.", 27f, TEXT_MAIN, true))
        addGap(page, 8)
        page.addView(text(
            "Selected apps stay covered until you complete a small batch of real AnkiDroid reviews.",
            15f, TEXT_SECONDARY, false
        ))
        addGap(page, 22)

        val controlCard = card()
        controlCard.addView(text("Master switch", 18f, TEXT_MAIN, true))
        addGap(controlCard, 8)
        blockingSwitch = Switch(this).apply {
            text = "Block selected apps"
            textSize = 15f
            setTextColor(TEXT_MAIN)
            isChecked = prefs.blockingEnabled
            buttonTintList = android.content.res.ColorStateList.valueOf(ACCENT)
            setOnCheckedChangeListener { _, enabled ->
                prefs.blockingEnabled = enabled
                Toast.makeText(
                    this@MainActivity,
                    if (enabled) "App blocking enabled" else "App blocking disabled",
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
        controlCard.addView(blockingSwitch)
        addGap(controlCard, 4)
        controlCard.addView(text(
            "This switch applies immediately. Leave it off while configuring or troubleshooting.",
            13f, TEXT_SECONDARY, false
        ))
        page.addView(controlCard)
        addGap(page, 16)

        val serviceCard = card()
        serviceStatus = text("Checking accessibility status…", 15f, TEXT_MAIN, true)
        serviceCard.addView(serviceStatus)
        addGap(serviceCard, 10)
        serviceCard.addView(button("Open Accessibility settings", ACCENT) {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }, fullButtonParams())
        addGap(serviceCard, 8)
        serviceCard.addView(text(
            "Enable “Anki Gate” in Installed apps / Accessibility. Android requires this permission so the gate can cover selected apps.",
            13f, TEXT_SECONDARY, false
        ))
        page.addView(serviceCard)
        addGap(page, 16)

        val goalCard = card()
        goalCard.addView(text("Unlock rules", 18f, TEXT_MAIN, true))
        addGap(goalCard, 14)
        goalInput = numberInput(prefs.goalCount.toString())
        goalCard.addView(inputRow("Successful cards per batch", goalInput))
        addGap(goalCard, 12)
        unlockInput = numberInput(prefs.unlockMinutes.toString())
        goalCard.addView(inputRow("Unlock time (minutes)", unlockInput))
        addGap(goalCard, 8)
        countHardSwitch = Switch(this).apply {
            text = "Count Hard as a success"
            textSize = 14f
            setTextColor(TEXT_MAIN)
            isChecked = prefs.countHard
            buttonTintList = android.content.res.ColorStateList.valueOf(ACCENT)
        }
        goalCard.addView(countHardSwitch)
        addGap(goalCard, 5)
        goalCard.addView(text(
            "Default: Again never counts; Good and Easy count once per card. Hard is optional.",
            13f, TEXT_SECONDARY, false
        ))
        page.addView(goalCard)
        addGap(page, 16)

        val appsCard = card()
        appsCard.addView(text("Apps to gate", 18f, TEXT_MAIN, true))
        addGap(appsCard, 4)
        appsCard.addView(text(
            "Choose distracting apps. AnkiDroid, Android Settings, launchers, and core system apps are kept available so you can recover the phone and continue reviewing.",
            13f, TEXT_SECONDARY, false
        ))
        addGap(appsCard, 10)

        val selected = prefs.selectedPackages()
        for (app in queryLaunchableApps()) {
            val checkBox = CheckBox(this).apply {
                text = app.label
                textSize = 15f
                setTextColor(TEXT_MAIN)
                isChecked = selected.contains(app.packageName)
                buttonTintList = android.content.res.ColorStateList.valueOf(ACCENT)
                setPadding(0, dp(2), 0, dp(2))
            }
            appBoxes[app.packageName] = checkBox
            appsCard.addView(checkBox)
        }
        if (appBoxes.isEmpty()) {
            appsCard.addView(text("No launchable apps found.", 14f, TEXT_SECONDARY, false))
        }
        page.addView(appsCard)
        addGap(page, 16)

        val ankiCard = card()
        ankiCard.addView(text("AnkiDroid connection", 18f, TEXT_MAIN, true))
        addGap(ankiCard, 8)
        ankiCard.addView(text(
            "Cards come from the deck currently selected in AnkiDroid, in AnkiDroid's own scheduled order. Reviews and grades are saved directly to your collection.",
            14f, TEXT_SECONDARY, false
        ))
        addGap(ankiCard, 10)
        ankiCard.addView(button("Grant AnkiDroid API permission", ACCENT) {
            requestAnkiPermission()
        }, fullButtonParams())
        addGap(ankiCard, 8)
        ankiCard.addView(button("Open AnkiDroid", PANEL) {
            openAnkiDroid()
        }, fullButtonParams())
        addGap(ankiCard, 8)
        ankiCard.addView(text(
            "Grant the Android permission here, then enable “AnkiDroid API” inside AnkiDroid → Settings → Advanced (Plugins).",
            13f, TEXT_SECONDARY, false
        ))
        addGap(ankiCard, 14)
        mediaFolderStatus = text(mediaFolderStatusMessage(), 13f, TEXT_SECONDARY, false)
        ankiCard.addView(mediaFolderStatus)
        addGap(ankiCard, 8)
        ankiCard.addView(button("Choose collection.media folder (if accessible)", PANEL) {
            chooseMediaFolder()
        }, fullButtonParams())
        addGap(ankiCard, 8)
        ankiCard.addView(button("Choose exported .apkg fallback", PANEL) {
            chooseMediaApkg()
        }, fullButtonParams())
        addGap(ankiCard, 8)
        ankiCard.addView(button("Test media access", PANEL) {
            Toast.makeText(this, mediaAccessDiagnostic(), Toast.LENGTH_LONG).show()
        }, fullButtonParams())
        page.addView(ankiCard)
        addGap(page, 20)

        page.addView(button("Save settings", ACCENT) {
            saveSettings()
        }, fullButtonParams())
        addGap(page, 10)
        page.addView(text(
            "All settings and review progress stay on this phone. Anki Gate does not upload your cards.",
            12f, TEXT_SECONDARY, false
        ))
    }

    private data class LaunchableApp(val packageName: String, val label: String)

    @Suppress("DEPRECATION")
    private fun queryLaunchableApps(): List<LaunchableApp> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val matches = packageManager.queryIntentActivities(intent, 0)
        val unique = linkedMapOf<String, LaunchableApp>()
        for (resolveInfo in matches) {
            val packageName = resolveInfo.activityInfo.packageName
            if (packageName == this.packageName || GatePrefs.isAlwaysAllowedPackage(packageName)) continue

            val appInfo = resolveInfo.activityInfo.applicationInfo
            val isBuiltInSystemApp =
                (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0
            if (isBuiltInSystemApp && packageName != GatePrefs.DEFAULT_BLOCKED_PACKAGE) continue

            if (!unique.containsKey(packageName)) {
                val label = resolveInfo.loadLabel(packageManager).toString()
                unique[packageName] = LaunchableApp(packageName, label)
            }
        }
        return unique.values.sortedBy { it.label.lowercase() }
    }

    private fun saveSettings() {
        val goal = goalInput.text.toString().trim().toIntOrNull()?.coerceIn(1, 200) ?: 10
        val minutes = unlockInput.text.toString().trim().toIntOrNull()?.coerceIn(1, 180) ?: 10
        prefs.goalCount = goal
        prefs.unlockMinutes = minutes
        prefs.countHard = countHardSwitch.isChecked
        prefs.blockingEnabled = blockingSwitch.isChecked
        prefs.setSelectedPackages(appBoxes.filterValues { it.isChecked }.keys)
        Toast.makeText(this, "Settings saved", Toast.LENGTH_SHORT).show()
        updateServiceStatus()
    }

    private fun updateServiceStatus() {
        val enabled = try {
            val enabledServices = Settings.Secure.getString(
                contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
            val expected = ComponentName(this, LockAccessibilityService::class.java).flattenToString()
            enabledServices.split(':').any { it.equals(expected, ignoreCase = true) }
        } catch (_: Exception) {
            false
        }

        serviceStatus.text = if (enabled) {
            "Blocking service is enabled"
        } else {
            "Blocking service is off — enable it below"
        }
        serviceStatus.setTextColor(if (enabled) GREEN else ORANGE)
    }

    private fun requestAnkiPermission() {
        if (!AnkiRepository.isInstalled(this)) {
            Toast.makeText(this, "Install AnkiDroid first.", Toast.LENGTH_SHORT).show()
            return
        }

        val permission = "com.ichi2.anki.permission.READ_WRITE_DATABASE"
        if (checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "AnkiDroid API permission is already granted.", Toast.LENGTH_SHORT).show()
        } else {
            requestPermissions(arrayOf(permission), REQUEST_ANKI_PERMISSION)
        }
    }

    @Deprecated("Deprecated in Android API; handled for compatibility with the minimum SDK")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_ANKI_PERMISSION) {
            val granted = grantResults.isNotEmpty() &&
                grantResults[0] == PackageManager.PERMISSION_GRANTED
            Toast.makeText(
                this,
                if (granted) "AnkiDroid API permission granted." else "Permission not granted; card reviews will not work yet.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun mediaFolderStatusMessage(): String = when {
        prefs.mediaApkgUri.isNotBlank() -> "An .apkg media fallback is selected. Re-export it after media changes."
        prefs.mediaTreeUri.isNotBlank() -> "A media folder URI is selected; direct AnkiDroid paths are also tested."
        else -> "Audio access will test AnkiDroid's configured path first. If Android blocks it, select an exported .apkg fallback."
    }

    private fun mediaAccessDiagnostic(): String {
        val configured = java.io.File("/storage/emulated/0/Android/data/com.ichi2.anki/files/AnkiDroid/collection.media")
        val legacy = java.io.File("/storage/emulated/0/AnkiDroid/collection.media")
        val configuredFiles = configured.list()?.size ?: -1
        val legacyFiles = legacy.list()?.size ?: -1
        return "Configured path: exists=" + configured.isDirectory + ", readable=" + configured.canRead() +
            ", files=" + configuredFiles + ". Legacy path: exists=" + legacy.isDirectory +
            ", readable=" + legacy.canRead() + ", files=" + legacyFiles +
            ". APKG fallback: " + if (prefs.mediaApkgUri.isBlank()) "not selected." else "selected."
    }

    private fun updateMediaFolderStatus() {
        if (::mediaFolderStatus.isInitialized) mediaFolderStatus.text = mediaFolderStatusMessage()
    }

    private fun chooseMediaFolder() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        try {
            startActivityForResult(intent, REQUEST_MEDIA_FOLDER)
        } catch (_: Exception) {
            Toast.makeText(this, "Could not open the folder picker.", Toast.LENGTH_SHORT).show()
        }
    }

    private fun chooseMediaApkg() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/octet-stream"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        try {
            startActivityForResult(intent, REQUEST_MEDIA_APKG)
        } catch (_: Exception) {
            Toast.makeText(this, "Could not open file picker.", Toast.LENGTH_SHORT).show()
        }
    }

    @Deprecated("Use Activity Result APIs when the project adopts AndroidX")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_MEDIA_FOLDER && requestCode != REQUEST_MEDIA_APKG) return
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) return
        try {
            val readFlags = data.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION
            contentResolver.takePersistableUriPermission(uri, readFlags)
            if (requestCode == REQUEST_MEDIA_FOLDER) {
                prefs.mediaTreeUri = uri.toString()
                Toast.makeText(this, "Anki media folder saved.", Toast.LENGTH_SHORT).show()
            } else {
                prefs.mediaApkgUri = uri.toString()
                Toast.makeText(this, "APKG fallback saved.", Toast.LENGTH_LONG).show()
            }
            updateMediaFolderStatus()
        } catch (_: Exception) {
            Toast.makeText(this, "Access could not be saved. Try selecting it again.", Toast.LENGTH_LONG).show()
        }
    }

    private fun openAnkiDroid() {
        val intent = packageManager.getLaunchIntentForPackage("com.ichi2.anki")
        if (intent == null) {
            Toast.makeText(this, "AnkiDroid is not installed.", Toast.LENGTH_SHORT).show()
        } else {
            startActivity(intent)
        }
    }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(16), dp(16), dp(16))
        background = GradientDrawable().apply {
            setColor(CARD)
            cornerRadius = dp(18).toFloat()
        }
    }

    private fun inputRow(label: String, input: EditText): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(text(label, 14f, TEXT_MAIN, false),
                LinearLayout.LayoutParams(0, dp(48), 1f))
            addView(input, LinearLayout.LayoutParams(dp(92), dp(48)))
        }

    private fun numberInput(value: String): EditText = EditText(this).apply {
        setText(value)
        inputType = InputType.TYPE_CLASS_NUMBER
        setSingleLine(true)
        textSize = 16f
        gravity = Gravity.CENTER
        setTextColor(TEXT_MAIN)
        setPadding(dp(8), 0, dp(8), 0)
        background = GradientDrawable().apply {
            setColor(BACKGROUND)
            cornerRadius = dp(10).toFloat()
            setStroke(dp(1), BORDER)
        }
    }

    private fun text(value: String, size: Float, color: Int, bold: Boolean): TextView =
        TextView(this).apply {
            text = value
            textSize = size
            setTextColor(color)
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
            setLineSpacing(dp(3).toFloat(), 1.0f)
        }

    private fun button(label: String, color: Int, action: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            textSize = 15f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                setColor(color)
                cornerRadius = dp(13).toFloat()
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { action() }
        }

    private fun addGap(parent: LinearLayout, height: Int) {
        parent.addView(View(this), LinearLayout.LayoutParams(1, dp(height)))
    }

    private fun fullButtonParams() = LinearLayout.LayoutParams(
        LinearLayout.LayoutParams.MATCH_PARENT, dp(50)
    )

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    companion object {
        private const val BACKGROUND = 0xFFF5F6FB.toInt()
        private const val CARD = 0xFFFFFFFF.toInt()
        private const val TEXT_MAIN = 0xFF1D2230.toInt()
        private const val TEXT_SECONDARY = 0xFF60687B.toInt()
        private const val BORDER = 0xFFD7DBE7.toInt()
        private const val ACCENT = 0xFF575CE5.toInt()
        private const val GREEN = 0xFF21845D.toInt()
        private const val ORANGE = 0xFF9C6326.toInt()
        private const val PANEL = 0xFF34394A.toInt()
        private const val REQUEST_ANKI_PERMISSION = 1101
        private const val REQUEST_MEDIA_FOLDER = 1102
        private const val REQUEST_MEDIA_APKG = 1103
    }
}

package com.markgurevich.ankigate

import android.content.Context

class GatePrefs(context: Context) {
    private val prefs = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    var goalCount: Int
        get() = prefs.getInt(KEY_GOAL, 10).coerceIn(1, 200)
        set(value) { prefs.edit().putInt(KEY_GOAL, value.coerceIn(1, 200)).apply() }

    var unlockMinutes: Int
        get() = prefs.getInt(KEY_UNLOCK_MINUTES, 10).coerceIn(1, 180)
        set(value) { prefs.edit().putInt(KEY_UNLOCK_MINUTES, value.coerceIn(1, 180)).apply() }

    var countHard: Boolean
        get() = prefs.getBoolean(KEY_COUNT_HARD, false)
        set(value) { prefs.edit().putBoolean(KEY_COUNT_HARD, value).apply() }

    // Start disabled on upgrade/install until the user deliberately enables blocking.
    var blockingEnabled: Boolean
        get() = prefs.getBoolean(KEY_BLOCKING_ENABLED, false)
        set(value) { prefs.edit().putBoolean(KEY_BLOCKING_ENABLED, value).apply() }

    var unlockUntilMillis: Long
        get() = prefs.getLong(KEY_UNLOCK_UNTIL, 0L)
        set(value) { prefs.edit().putLong(KEY_UNLOCK_UNTIL, value).apply() }

    var mediaTreeUri: String
        get() = prefs.getString(KEY_MEDIA_TREE_URI, "").orEmpty()
        set(value) { prefs.edit().putString(KEY_MEDIA_TREE_URI, value).apply() }

    var mediaApkgUri: String
        get() = prefs.getString(KEY_MEDIA_APKG_URI, "").orEmpty()
        set(value) { prefs.edit().putString(KEY_MEDIA_APKG_URI, value).apply() }

    val reviewProgressCount: Int
        get() = prefs.getInt(KEY_PROGRESS_COUNT, 0).coerceAtLeast(0)

    fun selectedPackages(): MutableSet<String> {
        val stored = prefs.getStringSet(KEY_SELECTED_PACKAGES, null)
            ?: setOf(DEFAULT_BLOCKED_PACKAGE)
        return stored.filterNot(::isAlwaysAllowedPackage).toMutableSet()
    }

    fun setSelectedPackages(packages: Set<String>) {
        prefs.edit()
            .putStringSet(KEY_SELECTED_PACKAGES, packages.filterNot(::isAlwaysAllowedPackage).toSet())
            .apply()
    }

    fun countedCardKeys(): MutableSet<String> =
        (prefs.getStringSet(KEY_COUNTED_KEYS, emptySet()) ?: emptySet()).toMutableSet()

    fun saveReviewProgress(count: Int, countedKeys: Set<String>) {
        prefs.edit()
            .putInt(KEY_PROGRESS_COUNT, count.coerceAtLeast(0))
            .putStringSet(KEY_COUNTED_KEYS, countedKeys.toSet())
            .apply()
    }

    companion object {
        private const val FILE = "anki_gate_preferences"
        private const val KEY_GOAL = "goal_count"
        private const val KEY_UNLOCK_MINUTES = "unlock_minutes"
        private const val KEY_COUNT_HARD = "count_hard"
        private const val KEY_BLOCKING_ENABLED = "blocking_enabled"
        private const val KEY_UNLOCK_UNTIL = "unlock_until_millis"
        private const val KEY_MEDIA_TREE_URI = "media_tree_uri"
        private const val KEY_MEDIA_APKG_URI = "media_apkg_uri"
        private const val KEY_PROGRESS_COUNT = "review_progress_count"
        private const val KEY_COUNTED_KEYS = "counted_card_keys"
        private const val KEY_SELECTED_PACKAGES = "selected_packages"

        const val DEFAULT_BLOCKED_PACKAGE = "com.instagram.android"

        private val ALWAYS_ALLOWED_PACKAGES = setOf(
            "com.ichi2.anki",
            "com.markgurevich.ankigate",
            "com.android.settings",
            "com.google.android.settings",
            "com.android.systemui",
            "com.android.launcher",
            "com.android.launcher3",
            "com.google.android.apps.nexuslauncher",
            "com.sec.android.app.launcher",
            "com.samsung.android.launcher",
            "com.android.permissioncontroller",
            "com.google.android.permissioncontroller",
            "com.android.packageinstaller",
            "com.google.android.packageinstaller"
        )

        fun isAlwaysAllowedPackage(packageName: String): Boolean =
            packageName in ALWAYS_ALLOWED_PACKAGES
    }
}

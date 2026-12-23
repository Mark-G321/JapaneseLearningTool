package com.markgurevich.ankigate

import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.database.Cursor

data class ScheduledCard(
    val noteId: Long,
    val ordinal: Int,
    val buttonCount: Int,
    val questionHtml: String,
    val answerHtml: String
) {
    val key: String get() = noteId.toString() + ":" + ordinal.toString()
}

object AnkiRepository {
    private const val BASE = "content://com.ichi2.anki.flashcards"
    private val scheduleUri: Uri = Uri.parse(BASE + "/schedule")

    fun isInstalled(context: Context): Boolean {
        return try {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo("com.ichi2.anki", 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
    }

    /**
     * Reads the next scheduled card from AnkiDroid's currently selected deck.
     * The provider determines order; this app does not create its own card queue.
     */
    fun nextScheduledCard(context: Context): ScheduledCard? {
        if (!isInstalled(context)) {
            throw IllegalStateException("AnkiDroid is not installed.")
        }

        val resolver = context.contentResolver
        val reviewCursor = resolver.query(scheduleUri, null, null, null, null)
            ?: throw IllegalStateException("AnkiDroid did not return its review schedule.")

        val metadata = reviewCursor.use { cursor ->
            if (!cursor.moveToFirst()) return null
            val noteId = cursor.longFrom("note_id", "_id")
                ?: throw IllegalStateException("AnkiDroid did not return a note ID.")
            val ordinal = cursor.intFrom("card_ord", "ord")
                ?: throw IllegalStateException("AnkiDroid did not return the card order.")
            val buttonCount = cursor.intFrom("button_count") ?: 4
            Triple(noteId, ordinal, buttonCount)
        }

        val noteId = metadata.first
        val ordinal = metadata.second
        val cardUri = Uri.parse(BASE + "/notes/" + noteId + "/cards/" + ordinal)
        val cardCursor = resolver.query(cardUri, null, null, null, null)
            ?: throw IllegalStateException("AnkiDroid could not load the card content.")

        return cardCursor.use { cursor ->
            if (!cursor.moveToFirst()) {
                throw IllegalStateException("The scheduled card no longer exists.")
            }
            val question = cursor.stringFrom("question")
                ?: cursor.stringFrom("question_simple")
                ?: ""
            val answer = cursor.stringFrom("answer")
                ?: cursor.stringFrom("answer_simple")
                ?: ""
            if (question.isBlank() && answer.isBlank()) {
                throw IllegalStateException("The card has no readable question or answer.")
            }
            ScheduledCard(noteId, ordinal, metadata.third, question, answer)
        }
    }

    /**
     * Records the chosen Anki ease directly through AnkiDroid's scheduling provider.
     */
    fun answerCard(context: Context, card: ScheduledCard, ease: Int, elapsedMillis: Long) {
        require(ease in 1..4) { "Unsupported Anki ease." }
        val values = ContentValues().apply {
            put("note_id", card.noteId)
            put("ord", card.ordinal)
            put("answer_ease", ease)
            put("time_taken", elapsedMillis.coerceAtLeast(1L))
        }
        val updated = context.contentResolver.update(scheduleUri, values, null, null)
        if (updated <= 0) {
            throw IllegalStateException("AnkiDroid did not save the review. Check API access in AnkiDroid settings.")
        }
    }

    private fun Cursor.columnIndex(vararg names: String): Int {
        for (name in names) {
            val index = getColumnIndex(name)
            if (index >= 0) return index
        }
        return -1
    }

    private fun Cursor.longFrom(vararg names: String): Long? {
        val index = columnIndex(*names)
        return if (index < 0 || isNull(index)) null else getLong(index)
    }

    private fun Cursor.intFrom(vararg names: String): Int? {
        val index = columnIndex(*names)
        return if (index < 0 || isNull(index)) null else getInt(index)
    }

    private fun Cursor.stringFrom(vararg names: String): String? {
        val index = columnIndex(*names)
        return if (index < 0 || isNull(index)) null else getString(index)
    }
}

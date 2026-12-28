package ru.example.meetingrecorder

import android.content.Context
import android.net.Uri
import android.util.AtomicFile
import org.json.JSONArray
import java.io.File
import java.security.MessageDigest
import kotlin.math.roundToLong

internal data class Passage(val ms: Long, val text: String)

internal class PassageBuilder {
    private val result = mutableListOf<Passage>()
    private val phrase = StringBuilder()
    private var start = 0L
    private var end = 0L

    fun accept(data: String) {
        val words = JSONArray(data)
        for (index in 0 until words.length()) {
            val word = words.getJSONObject(index)
            val text = word.getString("text")
            if (text.isBlank()) { flush(); continue }
            val ms = (word.getDouble("start") * 1000).roundToLong().coerceAtLeast(0)
            val join = word.optBoolean("join", false)
            if (!join && (ms - end > 1200 || phrase.length >= 180 || ms - start > 20_000)) flush()
            if (phrase.isEmpty()) start = ms else if (!join) phrase.append(' ')
            phrase.append(text)
            end = (word.getDouble("end") * 1000).roundToLong()
            if (text.last() in ".?!…") flush()
        }
    }

    private fun flush() {
        if (phrase.isNotEmpty()) result.add(Passage(start, phrase.toString()))
        phrase.clear()
    }

    fun build(): List<Passage> { flush(); return result }
}

/** Small, private time-coded documents. No transcripts in shared Music storage or backups. */
internal object Transcripts {
    fun key(uri: Uri): String = android.util.Base64.encodeToString(
        MessageDigest.getInstance("SHA-256").digest(uri.toString().toByteArray()),
        android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING
    )
    private fun document(app: Context, uri: Uri) =
        AtomicFile(File(app.noBackupFilesDir, "transcripts/${key(uri)}.json"))

    fun exists(app: Context, uri: Uri) = document(app, uri).baseFile.isFile

    /** Keep the previous text on a failed or empty re-transcription. */
    @Synchronized fun publish(app: Context, uri: Uri, rows: List<Passage>) {
        if (rows.none { it.text.isNotBlank() } && exists(app, uri)) {
            check(read(app, uri).none { it.text.isNotBlank() }) { "Новый текст пуст. Сохранён прежний текст" }
        }
        save(app, uri, rows)
    }

    @Synchronized fun save(app: Context, uri: Uri, rows: List<Passage>) {
        // Deletion and publication must not race. Never recreate text for a removed recording.
        if (uri.scheme == "file") {
            check(File(requireNotNull(uri.path)).isFile) { "Запись недоступна" }
        } else {
            app.contentResolver.openFileDescriptor(uri, "r")?.use { } ?: error("Запись недоступна")
        }
        val file = document(app, uri)
        val data = JSONArray()
        rows.forEach { data.put(JSONArray().put(it.ms).put(it.text)) }
        val out = file.startWrite()
        try {
            out.write(data.toString().toByteArray())
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
    }

    @Synchronized fun read(app: Context, uri: Uri): List<Passage> {
        val data = JSONArray(document(app, uri).readFully().toString(Charsets.UTF_8))
        return List(data.length()) { i ->
            val item = data.getJSONArray(i)
            Passage(item.getLong(0), item.getString(1))
        }
    }

    @Synchronized fun remove(app: Context, uri: Uri) = document(app, uri).delete()
}

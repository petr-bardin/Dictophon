package ru.example.meetingrecorder

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import androidx.work.Data
import androidx.work.workDataOf
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileNotFoundException
import java.util.Locale

internal enum class AsrProfile(val label: String) {
    MEETING("Совещание"), DICTATION("Диктовка"), LECTURE("Лекция")
}

internal data class AsrSettings(
    val profile: AsrProfile, val terms: List<String>, val retry: Boolean, val denoise: Boolean = false
) {
    // Keep a snapshot per queued recording. Editing another dictionary must not
    // change an already queued job, even after a process restart.
    fun workData(uri: String, title: String?): Data = workDataOf(
        "uri" to uri, "title" to title.orEmpty().take(100), "profile" to profile.name,
        "terms" to terms.joinToString("\n"), "retry" to retry, "denoise" to denoise
    )

    fun nativeConfig(title: String): String = JSONObject()
        .put("profile", profile.name).put("retry", retry).put("denoise", denoise)
        .put("terms", JSONArray(terms)).put("title", title).toString()
}

/** One small, atomic, private document. An explicitly empty list disables the preset. */
internal object AsrPreferences {
    private fun file(context: Context) = AtomicFile(File(context.noBackupFilesDir, "recognition.json"))

    private fun document(context: Context): JSONObject = try {
        JSONObject(file(context).readFully().toString(Charsets.UTF_8)).also { doc ->
            AsrProfile.valueOf(doc.getString("profile"))
            for (profile in AsrProfile.values()) {
                if (doc.has(profile.name)) parse(doc.getString(profile.name))
            }
        }
    } catch (_: FileNotFoundException) {
        JSONObject()
    } catch (_: Exception) {
        // Keep the original file untouched until the user explicitly saves.
        Log.w("aurel.asr", "Cannot read recognition settings, using presets")
        JSONObject()
    }

    fun defaults(context: Context, profile: AsrProfile): List<String> = when (profile) {
        AsrProfile.MEETING -> context.assets.open("asr/meeting.txt").bufferedReader().use { parse(it.readText()) }
        else -> emptyList()
    }

    fun parse(text: String): List<String> {
        val words = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }
            .distinctBy { it.lowercase(Locale.ROOT) }.toList()
        require(words.size <= 120) { "Допустимо до 120 слов или фраз" }
        require(words.all { it.length <= 64 }) { "Сократите длинные строки до 64 символов" }
        require(words.none { line -> line.any { it.isISOControl() && it != '\t' } }) {
            "Удалите управляющие символы из словаря"
        }
        // Reserve room for the URI, title and serialization overhead within WorkManager's 10 KiB.
        require(words.joinToString("\n").toByteArray().size <= 6400) {
            "Словарь слишком большой. Сократите список до 6400 байт"
        }
        return words
    }

    private fun lookup(context: Context, doc: JSONObject, profile: AsrProfile) =
        if (doc.has(profile.name)) parse(doc.getString(profile.name)) else defaults(context, profile)

    @Synchronized
    fun terms(context: Context, profile: AsrProfile) = lookup(context, document(context), profile)

    @Synchronized
    fun read(context: Context): AsrSettings {
        val doc = document(context)
        val profile = AsrProfile.valueOf(doc.optString("profile", AsrProfile.MEETING.name))
        return AsrSettings(profile, lookup(context, doc, profile), doc.optBoolean("retry", true),
            doc.optBoolean("denoise", false))
    }

    fun forJob(context: Context, data: Data): AsrSettings {
        // Work queued by AUREL 2.1 has no snapshot.
        val profile = data.getString("profile") ?: return read(context)
        return AsrSettings(AsrProfile.valueOf(profile), parse(requireNotNull(data.getString("terms"))),
            data.getBoolean("retry", true), data.getBoolean("denoise", false))
    }

    @Synchronized
    fun save(context: Context, settings: AsrSettings, dictionaries: Map<AsrProfile, List<String>> = emptyMap()) {
        val doc = document(context).put("profile", settings.profile.name).put("retry", settings.retry)
            .put("denoise", settings.denoise)
        for ((profile, terms) in dictionaries + (settings.profile to settings.terms)) {
            doc.put(profile.name, parse(terms.joinToString("\n")).joinToString("\n"))
        }
        val storage = file(context)
        val out = storage.startWrite()
        try {
            out.write(doc.toString().toByteArray())
            storage.finishWrite(out)
        } catch (e: Exception) {
            storage.failWrite(out)
            throw e
        }
    }
}

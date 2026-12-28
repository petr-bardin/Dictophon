package ru.example.meetingrecorder

import android.net.Uri
import androidx.work.workDataOf
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AsrSettingsTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Test fun denoisingIsOptInAndBelongsToTheQueuedRecording() {
        File(app.noBackupFilesDir, "recognition.json").writeText(
            """{"profile":"MEETING","retry":true,"MEETING":"Фасады"}""")
        val original = AsrPreferences.read(app)
        assertFalse(original.denoise)
        val oldJob = workDataOf("profile" to "MEETING", "terms" to "Фасады", "retry" to true)
        assertEquals(original, AsrPreferences.forJob(app, oldJob))
        val enabled = original.copy(denoise = true)
        val job = enabled.workData("content://audio/2", null)
        val actual = AsrPreferences.forJob(app, job)
        assertEquals(enabled, actual)
        assertTrue(JSONObject(actual.nativeConfig("")).getBoolean("denoise"))
        assertEquals(original, AsrPreferences.read(app))
    }

    @Test fun queuedJobUsesItsOwnProfileAfterPreferencesChange() {
        val settings = AsrPreferences.read(app)
        assertEquals(AsrProfile.MEETING, settings.profile)
        assertEquals(57, settings.terms.size)
        val data = settings.workData("content://audio/1", "Совещание")
        val custom = AsrSettings(AsrProfile.LECTURE, listOf("ГИС", "Фасады"), false, denoise = true)
        AsrPreferences.save(app, custom)
        assertEquals(settings, AsrPreferences.forJob(app, data))
        assertEquals(custom, AsrPreferences.forJob(app, workDataOf("uri" to "file:///old")))
        val cfg = JSONObject(custom.nativeConfig("Название \"в кавычках\""))
        assertEquals("LECTURE", cfg.getString("profile"))
        assertEquals("ГИС", cfg.getJSONArray("terms").getString(0))
        assertFalse(cfg.getBoolean("retry"))
    }

    @Test fun dictionarySupportsClearingAndValidation() {
        assertEquals(listOf("ГИП", "API"), AsrPreferences.parse("  ГИП  \n\nAPI\nгип"))
        assertThrows(IllegalArgumentException::class.java) { AsrPreferences.parse("Я".repeat(65)) }
        val terms = AsrPreferences.parse((1..120).joinToString("\n") { "Проект $it" })
        val data = AsrSettings(AsrProfile.MEETING, terms, true).workData("content://audio/1", "Архив")
        assertEquals(120, AsrPreferences.forJob(app, data).terms.size)
        val cleared = AsrPreferences.read(app).copy(terms = emptyList())
        AsrPreferences.save(app, cleared)
        assertEquals(cleared, AsrPreferences.read(app))
        assertEquals(57, AsrPreferences.defaults(app, AsrProfile.MEETING).size)
    }

    @Test fun corruptPreferencesDoNotBlockRecording() {
        File(app.noBackupFilesDir, "recognition.json").writeText("{")
        assertEquals(57, AsrPreferences.read(app).terms.size)
    }

    @Test fun emptyRetryLeavesPreviousTranscriptAndAudioIntact() {
        val audio = File(app.filesDir, "example.m4a").apply { writeText("sample") }
        val uri = Uri.fromFile(audio)
        val first = listOf(Passage(123, "Первый вариант"))
        Transcripts.publish(app, uri, first)
        assertThrows(IllegalStateException::class.java) { Transcripts.publish(app, uri, emptyList()) }
        assertEquals(first, Transcripts.read(app, uri))
        val second = listOf(Passage(120, "Второй вариант"))
        Transcripts.publish(app, uri, second)
        assertEquals(second, Transcripts.read(app, uri))
        assertEquals("sample", audio.readText())
    }
}

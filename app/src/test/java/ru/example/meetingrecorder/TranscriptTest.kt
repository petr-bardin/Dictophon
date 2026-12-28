package ru.example.meetingrecorder

import android.net.Uri
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TranscriptTest {
    @Test fun bundledModelsCanBeInflated() {
        val assets = RuntimeEnvironment.getApplication().assets
        for (name in listOf("en-ru-uk.tzf", "silero_vad.onnx")) {
            java.util.zip.GZIPInputStream(assets.open("asr/$name.pack").buffered()).use { stream ->
                val data = ByteArray(65536)
                var total = 0L
                while (true) {
                    val count = stream.read(data)
                    if (count < 0) break
                    total += count
                }
                assertEquals(if (name.endsWith(".tzf")) 38257705L else 2204103L, total)
            }
        }
    }

    @Test fun timingPunctuationAndPauseAcrossMultipleChunks() {
        val b = PassageBuilder()
        b.accept("""[{"text":"Добрый","start":1.123,"end":1.5}]""")
        b.accept("[]")
        b.accept("""[{"text":"день","start":1.6,"end":1.8},{"text":"!","join":true,"start":1.8,"end":1.8},
            {"text":"Раз","start":2.1,"end":2.5},{"text":"Два","start":4.0,"end":4.2}]""")
        assertEquals(listOf(Passage(1123,"Добрый день!"), Passage(2100,"Раз"), Passage(4000,"Два")), b.build())
    }

    @Test fun localTextIsPrivateAndDeletedWithAudio() {
        val context = RuntimeEnvironment.getApplication()
        val f = File(context.filesDir, "Архив 2.m4a").apply { writeBytes(byteArrayOf(1)) }
        val uri = Uri.fromFile(f)
        val rows = listOf(Passage(126000, "Совещание."))
        Transcripts.save(context, uri, rows)
        assertTrue(Transcripts.exists(context, uri))
        assertEquals(rows, Transcripts.read(context, uri))
        assertTrue(RecordingRepository.delete(context, uri))
        assertFalse(Transcripts.exists(context, uri))
        assertTrue(runCatching { Transcripts.save(context, uri, rows) }.isFailure)
        assertFalse(Transcripts.exists(context, uri))
    }
}

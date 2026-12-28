package ru.example.meetingrecorder

import android.net.Uri
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Optional end-to-end test. Supply a short Russian speech clip as files/smoke.m4a
 * in the debug sandbox. No audio is downloaded or bundled with the test.
 */
@RunWith(AndroidJUnit4::class)
class OfflineTest {
    @Test fun m4aThroughWorkManagerAndTinyAsr() {
        val app = InstrumentationRegistry.getInstrumentation().targetContext
        val source = File(app.filesDir, "smoke.m4a")
        assumeTrue(source.exists())
        val copy = RecordingRepository.createFile(app, "Тест")
        source.copyTo(copy)
        val uri = Uri.fromFile(copy)
        try {
            val manager = WorkManager.getInstance(app)
            assertTrue(TranscriptionWorker.enqueue(app, uri, "Тест"))
            val deadline = SystemClock.elapsedRealtime() + 240_000
            while (!Transcripts.exists(app, uri)) {
                val jobs = manager.getWorkInfosForUniqueWork(TranscriptionWorker.name(uri)).get()
                assertFalse("Worker failed", jobs.any { it.state == WorkInfo.State.FAILED })
                assertTrue("Recognition timed out", SystemClock.elapsedRealtime() < deadline)
                Thread.sleep(1000)
            }
            val rows = Transcripts.read(app, uri)
            assertTrue(rows.isNotEmpty())
            assertTrue(rows.any { row -> row.text.any { it in 'А'..'я' } })
            assertTrue(rows.zipWithNext().all { (a, b) -> a.ms <= b.ms })
            assertEquals(source.length(), copy.length())
        } finally {
            RecordingRepository.delete(app, uri)
        }
    }
}

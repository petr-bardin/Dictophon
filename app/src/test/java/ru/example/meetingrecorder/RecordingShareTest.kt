package ru.example.meetingrecorder

import android.content.Intent
import android.net.Uri
import org.junit.Assert.*
import org.junit.Test
import org.junit.Before
import android.content.pm.PackageManager
import android.provider.OpenableColumns
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import ru.example.meetingrecorder.RecordingShare.Mode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RecordingShareTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val rows = listOf(Passage(3000, "Добрый день!"), Passage(65000, "Начнём совещание."))
    private val authority get() = "${app.packageName}.share"
    private val shared get() = File(app.cacheDir, "shared_text")
    private lateinit var provider: RecordingFileProvider

    @Before fun attachProvider() {
        // Robolectric creates a new data directory for each case. Reattach as Android
        // does on process creation to refresh AndroidX FileProvider's cached paths.
        val info = requireNotNull(app.packageManager.resolveContentProvider(authority, PackageManager.GET_META_DATA))
        provider = RecordingFileProvider().apply { attachInfo(app, info) }
    }

    private fun item(parent: File = app.filesDir): Recording {
        val audio = File(parent, "recordings/Тест.m4a").apply {
            parentFile!!.mkdirs()
            writeBytes(byteArrayOf(1,2,3))
        }
        return Recording(1, "../Протокол/10:45", 0, 70, 3, Uri.fromFile(audio))
    }

    private fun assertFileGrant(intent: Intent, count: Int) {
        assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
        assertEquals(0, intent.flags and (Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION))
        val data = checkNotNull(intent.clipData)
        assertEquals(count, data.itemCount)
        for (i in 0 until count) {
            val uri = data.getItemAt(i).uri
            assertEquals("content", uri.scheme)
            assertEquals(authority, uri.authority)
            provider.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null).use {
                assertTrue(it.moveToFirst())
                assertEquals(uri.lastPathSegment, it.getString(0))
                assertTrue(it.getLong(1) > 0)
            }
        }
        assertFalse(intent.hasExtra(Intent.EXTRA_TEXT))
    }

    @Test fun privateAudioOnlyHasNoTextOrExtraCopies() {
        for (parent in listOf(app.filesDir, app.getExternalFilesDir(null)!!)) {
            val intent = RecordingShare.intent(app, item(parent), Mode.AUDIO, emptyList())
            assertEquals(Intent.ACTION_SEND, intent.action)
            assertEquals("audio/mp4", intent.type)
            assertFileGrant(intent, 1)
            assertEquals(intent.clipData!!.getItemAt(0).uri, intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
        }
        assertFalse(shared.exists())
        val info = app.packageManager.resolveContentProvider(authority,0)!!
        assertFalse(info.exported)
        assertTrue(info.grantUriPermissions)
    }

    @Test fun twoMixedAttachmentsPassThroughChooserInOrder() {
        val source = item()
        val intent = RecordingShare.intent(app, source, Mode.BOTH, rows)
        assertEquals(Intent.ACTION_SEND_MULTIPLE, intent.action)
        assertEquals("*/*", intent.type)
        assertFileGrant(intent, 2)
        val streams = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)!!
        assertEquals(listOf("Тест.m4a", "_Протокол_10_45.txt"), streams.map { it.lastPathSegment })
        val chooser = Intent.createChooser(intent, "Поделиться")
        assertFileGrant(chooser, 2)
        streams.forEachIndexed { index, uri -> assertEquals(uri, chooser.clipData!!.getItemAt(index).uri) }
        val text = shared.walk().single { it.isFile }
        assertEquals("00:03  Добрый день!\n01:05  Начнём совещание.\n", text.readText())
        RecordingShare.clear(app, source.uri)
        assertFalse(text.exists())
        assertTrue(File(source.uri.path!!).exists())
    }

    @Test fun independentTextSnapshotsAndCleanup() {
        val recording = item()
        val a = RecordingShare.intent(app, recording, Mode.TEXT_FILE, rows)
        val b = RecordingShare.intent(app, recording, Mode.TEXT_FILE, rows.drop(1))
        assertEquals(Intent.ACTION_SEND, a.action)
        assertEquals("text/plain", a.type)
        assertFileGrant(a, 1)
        assertNotEquals(a.clipData!!.getItemAt(0).uri, b.clipData!!.getItemAt(0).uri)
        RecordingShare.prune(app)
        assertEquals(2, shared.walk().count { it.isFile })
        RecordingShare.prune(app, System.currentTimeMillis() + 2 * 86_400_000L)
        assertEquals(0, shared.walk().count { it.isFile })
    }

    @Test fun textMessageAndLongAndEmptyTranscripts() {
        val intent = RecordingShare.intent(app, item(), Mode.MESSAGE, rows)
        assertEquals(Intent.ACTION_SEND, intent.action)
        assertEquals("text/plain", intent.type)
        assertEquals("Добрый день!\nНачнём совещание.",intent.getStringExtra(Intent.EXTRA_TEXT))
        assertFalse(intent.hasExtra(Intent.EXTRA_STREAM))
        assertEquals(listOf(Mode.AUDIO), RecordingShare.options(emptyList()))
        assertEquals(listOf(Mode.AUDIO), RecordingShare.options(listOf(Passage(0," "))))
        assertEquals(listOf(Mode.AUDIO,Mode.TEXT_FILE,Mode.BOTH), RecordingShare.options(listOf(Passage(0,"Ю".repeat(80_000)))))
    }

    @Test fun refusesMissingAndOutOfScopeFiles() {
        val f = File(app.filesDir,"private.m4a").apply { writeText("private") }
        val invalid = item().copy(uri = Uri.fromFile(f))
        assertTrue(runCatching { RecordingShare.intent(app, invalid, Mode.AUDIO, emptyList()) }.isFailure)
        f.delete()
        assertTrue(runCatching { RecordingShare.intent(app, invalid, Mode.BOTH, rows) }.isFailure)
    }
}

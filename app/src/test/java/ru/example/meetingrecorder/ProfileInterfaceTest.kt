package ru.example.meetingrecorder

import android.app.Dialog
import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.widget.CompoundButton
import android.widget.EditText
import androidx.work.Configuration
import androidx.work.WorkManager
import com.google.android.material.button.MaterialButtonToggleGroup
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h780dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ProfileInterfaceTest {
    private lateinit var service: ServiceController<RecordingService>
    private lateinit var screen: ActivityController<MainActivity>
    private val activity get() = screen.get()

    @Before fun start() {
        val app = RuntimeEnvironment.getApplication()
        if (runCatching { WorkManager.getInstance(app) }.isFailure) {
            WorkManager.initialize(app, Configuration.Builder().build())
        }
        service = Robolectric.buildService(RecordingService::class.java).create()
        shadowOf(app).setComponentNameAndServiceForBindService(
            ComponentName(app, RecordingService::class.java), service.get().onBind(Intent())
        )
        screen = Robolectric.buildActivity(MainActivity::class.java).setup()
    }

    @After fun stop() {
        screen.pause().stop().destroy()
        service.destroy()
    }

    private fun open(id: Int = R.id.btnAsrSettings): Dialog {
        assertTrue(activity.findViewById<View>(id).performClick())
        val manager = activity.supportFragmentManager
        manager.executePendingTransactions()
        val editor = manager.findFragmentByTag(AsrSettingsDialog.TAG) as AsrSettingsDialog
        return editor.requireDialog().also { assertTrue(it.isShowing) }
    }

    private fun Dialog.click(id: Int) {
        // Checkable controls can change state without an OnClickListener.
        val control = requireNotNull(findViewById<View>(id))
        assertTrue(control.isEnabled)
        control.performClick()
        activity.supportFragmentManager.executePendingTransactions()
    }

    private val Dialog.dictionary get() = requireNotNull(findViewById<EditText>(R.id.etDictionary))
    private val Dialog.retry get() = requireNotNull(findViewById<CompoundButton>(R.id.retryUnclear))
    private val Dialog.denoise get() = requireNotNull(findViewById<CompoundButton>(R.id.denoise))
    private val Dialog.profile get() =
        requireNotNull(findViewById<MaterialButtonToggleGroup>(R.id.profileGroup)).checkedButtonId

    @Test fun saveSeparateDictionariesAndReopenFromArchive() {
        val dialog = open()
        assertEquals(R.id.profileMeeting, dialog.profile)
        assertTrue(dialog.retry.isChecked)
        assertFalse(dialog.denoise.isChecked)
        assertTrue("ГИП" in dialog.dictionary.text.lines())
        capture(dialog)

        dialog.dictionary.setText("ГИП\nRevit")
        dialog.click(R.id.profileDictation)
        assertTrue(dialog.dictionary.text.isBlank())
        dialog.dictionary.setText("Пётр")
        dialog.click(R.id.profileLecture)
        dialog.dictionary.setText("Конструкция\nФундамент")
        dialog.click(R.id.retryUnclear)
        dialog.click(R.id.denoise)
        dialog.click(R.id.profileMeeting)
        assertEquals("ГИП\nRevit", dialog.dictionary.text.toString().trim())
        dialog.click(R.id.profileLecture)
        dialog.click(R.id.btnSaveAsr)
        assertFalse(dialog.isShowing)
        val saved = AsrPreferences.read(activity)
        assertEquals(AsrProfile.LECTURE, saved.profile)
        assertEquals(listOf("Конструкция", "Фундамент"), saved.terms)
        assertFalse(saved.retry)
        assertTrue(saved.denoise)
        assertEquals(listOf("Пётр"), AsrPreferences.terms(activity, AsrProfile.DICTATION))
        assertEquals(listOf("ГИП", "Revit"), AsrPreferences.terms(activity, AsrProfile.MEETING))

        activity.findViewById<View>(R.id.btnArchive).performClick()
        val reopened = open(R.id.btnArchiveAsr)
        assertEquals(R.id.profileLecture, reopened.profile)
        assertFalse(reopened.retry.isChecked)
        assertTrue(reopened.denoise.isChecked)
        assertEquals(saved.terms, reopened.dictionary.text.toString().trim().lines())
        reopened.click(R.id.btnCloseAsr)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.archiveScreen).visibility)
    }

    @Test fun invalidDictionaryAndCancelledEditsLeaveAllProfilesUnchanged() {
        val before = AsrPreferences.read(activity)
        val dialog = open()
        dialog.dictionary.setText("Черновик")
        dialog.click(R.id.denoise)
        dialog.click(R.id.profileDictation)
        dialog.click(R.id.retryUnclear)
        dialog.dictionary.setText((1..121).joinToString("\n") { "Термин $it" })
        dialog.click(R.id.btnSaveAsr)
        assertTrue(dialog.isShowing)
        assertFalse(dialog.dictionary.error.isNullOrBlank())
        dialog.click(R.id.btnCloseAsr)
        assertFalse(dialog.isShowing)
        assertEquals(before, AsrPreferences.read(activity))
        assertTrue(AsrPreferences.terms(activity, AsrProfile.DICTATION).isEmpty())
    }

    private fun capture(dialog: Dialog) {
        val root = requireNotNull(dialog.window).decorView
        root.measure(View.MeasureSpec.makeMeasureSpec(390, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(780, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, 390, 780)
        val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bitmap))
        val file = File("build/reports/aurel/profiles.png")
        file.parentFile!!.mkdirs()
        file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}

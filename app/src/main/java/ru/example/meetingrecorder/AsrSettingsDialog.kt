package ru.example.meetingrecorder

import android.net.Uri
import android.os.Bundle
import android.text.InputFilter
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.DialogFragment
import ru.example.meetingrecorder.databinding.DialogAsrSettingsBinding
import java.util.Locale

/** Keep edits local, including when switching profiles or rotating the phone. */
class AsrSettingsDialog : DialogFragment(R.layout.dialog_asr_settings) {
    private val drafts = mutableMapOf<AsrProfile, String>()
    private lateinit var selected: AsrProfile
    private var resetPrompt: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setStyle(STYLE_NO_TITLE, R.style.Theme_MeetingRecorder)
        val saved = AsrPreferences.read(requireContext())
        selected = AsrProfile.values().firstOrNull { it.name == savedInstanceState?.getString("profile") }
            ?: saved.profile
        for (profile in AsrProfile.values()) {
            drafts[profile] = savedInstanceState?.getString(profile.name)
                ?: AsrPreferences.terms(requireContext(), profile).joinToString("\n")
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val ui = DialogAsrSettingsBinding.bind(view)
        val context = requireContext()
        val uri = arguments?.getString("uri")?.let { Uri.parse(it) }
        val title = arguments?.getString("title")
        if (uri != null) {
            ui.targetRecording.text = getString(R.string.asr_target, title)
            ui.targetRecording.visibility = View.VISIBLE
            ui.profileHelp.setText(R.string.asr_target_note)
            ui.btnSaveAsr.setText(R.string.asr_save_start)
        }
        ui.btnCloseAsr.setOnClickListener { dismiss() }
        val saved = AsrPreferences.read(context)
        ui.retryUnclear.isChecked = saved.retry
        ui.denoise.isChecked = saved.denoise
        val buttons = mapOf(
            AsrProfile.MEETING to ui.profileMeeting,
            AsrProfile.DICTATION to ui.profileDictation,
            AsrProfile.LECTURE to ui.profileLecture
        )
        buttons.forEach { (profile, button) -> button.text = profile.label }
        val editor = ui.etDictionary
        fun reportError(message: String?) {
            ui.validationError.text = message
            ui.validationError.visibility = View.VISIBLE
        }
        // Reject oversized pastes without truncating the user's existing selection.
        editor.filters = arrayOf(InputFilter { _, start, end, previous, from, to ->
            if (previous.length - (to - from) + (end - start) <= 16_384) null
            else {
                editor.post { reportError(context.getString(R.string.asr_too_long)) }
                previous.subSequence(from, to)
            }
        })
        editor.doAfterTextChanged {
            val text = it.toString()
            drafts[selected] = text
            ui.validationError.visibility = View.GONE
            val count = text.lineSequence().map { line -> line.trim().lowercase(Locale.ROOT) }
                .filter { line -> line.isNotEmpty() }.distinct().count()
            ui.dictionaryHeading.text = getString(R.string.asr_dictionary, count)
        }
        ui.profileGroup.addOnButtonCheckedListener { _, id, checked ->
            if (!checked) return@addOnButtonCheckedListener
            selected = buttons.entries.first { it.value.id == id }.key
            ui.profileDescription.setText(when (selected) {
                AsrProfile.MEETING -> R.string.asr_for_meeting
                AsrProfile.DICTATION -> R.string.asr_for_dictation
                AsrProfile.LECTURE -> R.string.asr_for_lecture
            })
            editor.clearFocus()
            editor.error = null
            editor.setText(drafts.getValue(selected))
            editor.setSelection(0)
        }
        ui.profileGroup.check(buttons.getValue(selected).id)
        ui.btnAddTerm.setOnClickListener {
            editor.requestFocus()
            if (editor.text.isNotEmpty() && !editor.text.endsWith("\n")) editor.append("\n")
            editor.setSelection(editor.length())
            editor.post {
                context.getSystemService(InputMethodManager::class.java).showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT)
            }
        }
        ui.btnResetDictionary.setOnClickListener {
            resetPrompt = AlertDialog.Builder(context)
                .setTitle(R.string.asr_reset_prompt)
                .setMessage(getString(R.string.asr_reset_message, selected.label))
                .setNegativeButton(R.string.cancel, null)
                .setPositiveButton(R.string.asr_reset) { _, _ ->
                    editor.error = null
                    editor.setText(AsrPreferences.defaults(context, selected).joinToString("\n"))
                    editor.setSelection(0)
                }.show()
        }
        ui.btnSaveAsr.setOnClickListener {
            val dictionaries = mutableMapOf<AsrProfile, List<String>>()
            for ((profile, raw) in drafts) {
                try {
                    dictionaries[profile] = AsrPreferences.parse(raw)
                } catch (e: IllegalArgumentException) {
                    ui.profileGroup.check(buttons.getValue(profile).id)
                    editor.requestFocus()
                    editor.error = e.message
                    reportError(e.message)
                    return@setOnClickListener
                }
            }
            val settings = AsrSettings(selected, dictionaries.getValue(selected),
                ui.retryUnclear.isChecked, ui.denoise.isChecked)
            try {
                AsrPreferences.save(context, settings, dictionaries)
            } catch (_: Exception) {
                reportError(getString(R.string.asr_save_failed))
                return@setOnClickListener
            }
            val result = when {
                uri == null -> getString(R.string.asr_saved, selected.label)
                TranscriptionWorker.enqueue(context, uri, title) -> getString(R.string.asr_queued, selected.label)
                else -> getString(R.string.asr_error)
            }
            Toast.makeText(context, result, Toast.LENGTH_SHORT).show()
            dismiss()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("profile", selected.name)
        drafts.forEach { (profile, text) -> outState.putString(profile.name, text) }
    }

    override fun onStart() {
        super.onStart()
        requireDialog().window?.apply {
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            @Suppress("DEPRECATION")
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }
    }

    override fun onDestroyView() {
        resetPrompt?.dismiss()
        resetPrompt = null
        super.onDestroyView()
    }

    companion object {
        const val TAG = "asr.settings"

        internal fun forRecording(recording: Recording) = AsrSettingsDialog().apply {
            arguments = Bundle().apply {
                putString("uri", recording.uri.toString())
                putString("title", recording.title)
            }
        }
    }
}

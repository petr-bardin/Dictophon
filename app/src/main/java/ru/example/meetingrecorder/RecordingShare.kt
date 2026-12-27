package ru.example.meetingrecorder

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import java.io.Writer
import java.util.UUID

/** Only the three explicitly declared directories can produce shareable URIs. */
class RecordingFileProvider : FileProvider()

internal object RecordingShare {
    enum class Mode(val label: Int) {
        AUDIO(R.string.share_audio),
        MESSAGE(R.string.share_message),
        TEXT_FILE(R.string.share_txt),
        BOTH(R.string.share_both)
    }

    private const val MAX_MESSAGE_CHARS = 60_000
    private const val CACHE_TTL = 24 * 60 * 60 * 1000L

    fun options(rows: List<Passage>): List<Mode> = buildList {
        add(Mode.AUDIO)
        if (rows.any { it.text.isNotBlank() }) {
            // Inline text travels in a Binder transaction. Long meetings use TXT instead.
            if (rows.sumOf { it.text.length.toLong() + 1 } <= MAX_MESSAGE_CHARS) add(Mode.MESSAGE)
            add(Mode.TEXT_FILE)
            add(Mode.BOTH)
        }
    }

    fun writeText(writer: Writer, rows: List<Passage>) {
        rows.forEach { writer.appendLine("${RecordingRepository.formatDuration(it.ms / 1000)}  ${it.text}") }
    }

    private fun root(context: Context) = File(context.cacheDir, "shared_text")
    private fun folder(context: Context, uri: Uri) = File(root(context), Transcripts.key(uri))

    fun clear(context: Context, uri: Uri) {
        folder(context, uri).deleteRecursively()
    }

    fun prune(context: Context, now: Long = System.currentTimeMillis()) {
        root(context).listFiles()?.forEach { recording ->
            recording.listFiles()?.filter { it.lastModified() < now - CACHE_TTL }
                ?.forEach { it.deleteRecursively() }
            if (recording.list()?.isEmpty() == true) recording.delete()
        }
    }

    private fun shareable(context: Context, file: File): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.share", file)

    private fun audio(context: Context, uri: Uri): Uri = when (uri.scheme) {
        "content" -> {
            checkNotNull(context.contentResolver.openFileDescriptor(uri, "r")).close()
            uri
        }
        "file" -> {
            val file = File(requireNotNull(uri.path))
            check(file.isFile && file.canRead() && file.extension.equals("m4a", true))
            shareable(context, file)
        }
        else -> error("Неподдерживаемый источник аудио")
    }

    private fun textFile(context: Context, item: Recording, rows: List<Passage>): Uri {
        // Each chooser gets an immutable snapshot. The receiving app may read it later.
        val dir = File(folder(context, item.uri), UUID.randomUUID().toString())
        check(dir.mkdirs())
        try {
            val stem = item.title.replace(Regex("""[^\p{L}\p{N} .,_()-]"""), "_")
                .trim(' ', '.').take(60).ifBlank { "Расшифровка" }
            val file = File(dir, "$stem.txt")
            file.bufferedWriter(Charsets.UTF_8).use { writeText(it, rows) }
            return shareable(context, file)
        } catch (e: Exception) {
            dir.deleteRecursively()
            throw e
        }
    }

    /** Called on Dispatchers.IO. Only the user's chosen recipient gets read access. */
    fun intent(context: Context, item: Recording, mode: Mode, rows: List<Passage>): Intent {
        require(mode in options(rows))
        if (mode == Mode.MESSAGE) return Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, rows.joinToString("\n") { it.text })
        }

        val streams = arrayListOf<Uri>()
        if (mode != Mode.TEXT_FILE) streams.add(audio(context, item.uri))
        if (mode != Mode.AUDIO) streams.add(textFile(context, item, rows))
        val mixed = streams.size == 2
        val types = when (mode) {
            Mode.AUDIO -> arrayOf("audio/mp4")
            Mode.BOTH -> arrayOf("audio/mp4", "text/plain")
            else -> arrayOf("text/plain")
        }
        return Intent(if (mixed) Intent.ACTION_SEND_MULTIPLE else Intent.ACTION_SEND).apply {
            type = if (mixed) "*/*" else types.first()
            if (mixed) putParcelableArrayListExtra(Intent.EXTRA_STREAM, streams)
            else putExtra(Intent.EXTRA_STREAM, streams.first())
            clipData = ClipData(item.title, types, ClipData.Item(streams.first())).apply {
                streams.drop(1).forEach { addItem(ClipData.Item(it)) }
            }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
}

package ru.example.meetingrecorder

import android.content.Context
import android.net.Uri
import java.io.File
import java.util.zip.GZIPInputStream

/** A session belongs to exactly one decoding job. No network or microphone access. */
internal class AurelCore {
    init { System.loadLibrary("aurel_core") }

    private external fun create(model: String, vad: String, context: String, rate: Int, channels: Int): Long
    private external fun push(handle: Long, interleaved: FloatArray): String
    private external fun finish(handle: Long): String
    private external fun destroy(handle: Long)

    fun transcribe(app: Context, uri: Uri, title: String, settings: AsrSettings, progress: (Int) -> Unit): List<Passage> {
        val model = unpack(app, "en-ru-uk.tzf")
        val vad = unpack(app, "silero_vad.onnx")
        val builder = PassageBuilder()
        var handle = 0L
        var length = 0L
        try {
            AudioDecoder.decode(app, uri, { rate, channels, duration ->
                length = duration
                handle = create(model, vad, settings.nativeConfig(title), rate, channels)
                check(handle != 0L)
            }, { pcm, position ->
                progress(if (length > 0) (position * 100 / length).coerceIn(0, 99).toInt() else 0)
                builder.accept(push(handle, pcm))
            })
            builder.accept(finish(handle))
            return builder.build()
        } finally {
            if (handle != 0L) destroy(handle)
        }
    }

    // One worker at a time. Publish only after the gzip checksum succeeds.
    private fun unpack(app: Context, name: String): String {
        val dir = File(app.noBackupFilesDir, "tinyasr-39021c53").apply { mkdirs() }
        val model = File(dir, name)
        if (!model.isFile) {
            val tmp = File(dir, "$name.part")
            try {
                GZIPInputStream(app.assets.open("asr/$name.pack").buffered()).use { input ->
                    tmp.outputStream().buffered().use { input.copyTo(it, 65536) }
                }
                check(tmp.renameTo(model))
            } finally { tmp.delete() }
        }
        return model.absolutePath
    }
}

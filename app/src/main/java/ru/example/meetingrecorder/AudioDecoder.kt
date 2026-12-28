package ru.example.meetingrecorder

import android.content.ContentResolver
import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Blocking file decoder. Call on a worker thread. Callbacks may throw to cancel. */
object AudioDecoder {
    fun decode(
        context: Context,
        uri: Uri,
        onFormat: (rate: Int, channels: Int, durationUs: Long) -> Unit,
        onSamples: (pcm: FloatArray, positionUs: Long) -> Unit
    ) {
        val extractor = MediaExtractor()
        try {
            if (uri.scheme == ContentResolver.SCHEME_FILE) {
                extractor.setDataSource(requireNotNull(uri.path))
            } else {
                extractor.setDataSource(context, uri, null)
            }
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: error("В записи нет аудиодорожки")
            extractor.selectTrack(track)
            val input = extractor.getTrackFormat(track)
            val durationUs = if (input.containsKey(MediaFormat.KEY_DURATION)) {
                input.getLong(MediaFormat.KEY_DURATION).coerceAtLeast(0L)
            } else 0L
            val codec = MediaCodec.createDecoderByType(requireNotNull(input.getString(MediaFormat.KEY_MIME)))
            try {
                codec.configure(input, null, null, 0)
                codec.start()
                drain(extractor, codec, durationUs, onFormat, onSamples)
            } finally {
                codec.release()
            }
        } finally {
            extractor.release()
        }
    }

    private fun drain(
        extractor: MediaExtractor,
        codec: MediaCodec,
        durationUs: Long,
        onFormat: (Int, Int, Long) -> Unit,
        onSamples: (FloatArray, Long) -> Unit
    ) {
        val info = MediaCodec.BufferInfo()
        var batch: PcmBatch? = null
        var outputFormat: MediaFormat? = null
        var inputEnded = false
        var lastProgress = SystemClock.elapsedRealtime()
        while (true) {
            var advanced = false
            if (!inputEnded) {
                val slot = codec.dequeueInputBuffer(0L)
                if (slot >= 0) {
                    val buffer = checkNotNull(codec.getInputBuffer(slot))
                    buffer.clear()
                    val size = extractor.readSampleData(buffer, 0)
                    if (size < 0) {
                        codec.queueInputBuffer(slot, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputEnded = true
                    } else {
                        codec.queueInputBuffer(slot, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                    advanced = true
                }
            }

            val slot = codec.dequeueOutputBuffer(info, if (advanced) 0L else 10_000L)
            if (slot == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                outputFormat = codec.outputFormat
            } else if (slot >= 0) {
                try {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        // The decoded format (e.g. HE-AAC) can differ from the input track.
                        if (outputFormat != null || batch == null) {
                            val format = outputFormat ?: codec.getOutputFormat(slot)
                            val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                            val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                                format.getInteger(MediaFormat.KEY_PCM_ENCODING)
                            } else AudioFormat.ENCODING_PCM_16BIT
                            val current = batch
                            if (current == null) {
                                batch = PcmBatch(rate, channels, encoding)
                                onFormat(rate, channels, durationUs)
                            } else {
                                check(current.matches(rate, channels, encoding)) {
                                    "Формат звука изменился в середине записи"
                                }
                            }
                            outputFormat = null
                        }
                        checkNotNull(batch).append(checkNotNull(codec.getOutputBuffer(slot)), info.offset, info.size)
                    }
                } finally {
                    codec.releaseOutputBuffer(slot, false)
                }
                // A codec may set EOS on the final non-empty output buffer.
                val ended = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                batch?.emit(ended, onSamples)
                if (ended) {
                    check(batch != null) { "В записи нет звука для распознавания" }
                    return
                }
                advanced = true
            }
            val now = SystemClock.elapsedRealtime()
            if (advanced) lastProgress = now
            check(now - lastProgress < 30_000L) { "Аудиодекодер перестал отвечать" }
        }
    }
}

/** Collect approximately one second per JNI call. Timestamps follow the decoded sample clock. */
internal class PcmBatch(private val rate: Int, private val channels: Int, private val encoding: Int) {
    init {
        require(rate in 8_000..96_000 && channels in 1..2) { "Неподдерживаемая частота или число каналов" }
    }

    private val width = when (encoding) {
        AudioFormat.ENCODING_PCM_16BIT -> 2
        AudioFormat.ENCODING_PCM_FLOAT -> 4
        else -> error("Неподдерживаемый формат PCM")
    }
    private var samples = FloatArray(rate * channels)
    private var count = 0
    private var frames = 0L

    fun matches(rate: Int, channels: Int, encoding: Int) =
        this.rate == rate && this.channels == channels && this.encoding == encoding

    fun append(source: ByteBuffer, offset: Int, size: Int) {
        require(offset >= 0 && size >= 0 && offset <= source.capacity() - size)
        require(size % (width * channels) == 0) { "Неполный аудиокадр" }
        val end = count + size / width
        require(end <= 2_000_000) { "Слишком большой блок PCM" }
        if (end > samples.size) samples = samples.copyOf(maxOf(end, samples.size * 2))
        source.order(ByteOrder.nativeOrder())
        source.limit(offset + size)
        source.position(offset)
        if (width == 2) {
            for (i in count until end) samples[i] = source.short / 32768f
        } else {
            for (i in count until end) {
                val value = source.float
                samples[i] = if (value.isFinite()) value.coerceIn(-1f, 1f) else 0f
            }
        }
        count = end
    }

    fun emit(ended: Boolean, onSamples: (FloatArray, Long) -> Unit) {
        if (count == 0 || !ended && count < rate * channels) return
        frames += count / channels
        onSamples(samples.copyOf(count), frames * 1_000_000L / rate)
        count = 0
    }
}

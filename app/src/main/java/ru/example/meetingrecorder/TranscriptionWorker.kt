package ru.example.meetingrecorder

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class TranscriptionWorker(app: Context, params: WorkerParameters) : CoroutineWorker(app, params) {
    override suspend fun doWork(): Result = gate.withLock {
        val uri = Uri.parse(inputData.getString("uri") ?: return Result.failure())
        try {
            // Foreground execution permits longer recordings. A background start can be
            // restricted by Android, in which case standard WorkManager limits apply.
            try {
                setForeground(notification())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Foreground start unavailable", e)
            }
            withContext(Dispatchers.IO) {
                val job = currentCoroutineContext()
                var reported = -5
                val settings = AsrPreferences.forJob(applicationContext, inputData)
                val rows = AurelCore().transcribe(
                    applicationContext, uri, inputData.getString("title").orEmpty(), settings
                ) { percent ->
                    job.ensureActive()
                    if (percent >= reported + 5) {
                        setProgressAsync(workDataOf("progress" to percent))
                        reported = percent
                    }
                }
                job.ensureActive()
                Transcripts.publish(applicationContext, uri, rows)
            }
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: LinkageError) {
            Log.e(TAG, "Native ASR unavailable", e)
            Result.failure()
        } catch (e: Exception) {
            Log.e(TAG, "Offline transcription failed", e)
            Result.failure()
        }
    }

    private fun notification(): ForegroundInfo {
        val app = applicationContext
        if (Build.VERSION.SDK_INT >= 26) {
            app.getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(TAG, "Расшифровка", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notification = NotificationCompat.Builder(app, TAG)
            .setSmallIcon(R.drawable.ic_mic)
            .setOngoing(true).setSilent(true)
            .setContentTitle("AUREL · Расшифровка")
            .setContentText("Распознаём речь на устройстве")
            .addAction(0, "Отменить", WorkManager.getInstance(app).createCancelPendingIntent(id))
            .build()
        return ForegroundInfo(200, notification, if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)
    }

    companion object {
        const val TAG = "aurel.asr"
        private val gate = Mutex()
        fun name(uri: Uri) = "$TAG:${Transcripts.key(uri)}"

        fun enqueue(app: Context, uri: Uri, title: String?): Boolean = runCatching {
            val request = OneTimeWorkRequestBuilder<TranscriptionWorker>()
                .setInputData(AsrPreferences.read(app).workData(uri.toString(), title))
                .addTag(TAG).addTag(name(uri)).build()
            WorkManager.getInstance(app).enqueueUniqueWork(name(uri), ExistingWorkPolicy.KEEP, request)
        }.onFailure { Log.e(TAG, "Cannot enqueue ASR", it) }.isSuccess

        fun cancel(app: Context, uri: Uri) {
            runCatching { WorkManager.getInstance(app).cancelUniqueWork(name(uri)) }
                .onFailure { Log.w(TAG, "Cannot cancel ASR", it) }
        }
    }
}

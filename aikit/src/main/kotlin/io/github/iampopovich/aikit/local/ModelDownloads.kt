package io.github.iampopovich.aikit.local

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import io.github.iampopovich.aikit.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import java.util.concurrent.ConcurrentHashMap

/** [progress]: null = not downloading, -1 = downloading, the size is unknown. */
internal data class DownloadState(val installed: Boolean, val progress: Int?, val downloadedBytes: Long, val error: String?)

/**
 * Downloads through WorkManager, which survive leaving the screen. An interrupted one is never continued by itself: the
 * part stays, a notification says so, and the user resumes or deletes it.
 */
internal class ModelDownloads(private val context: Context, private val files: ModelFiles, private val owner: String) {
    private val changes = MutableStateFlow(0)
    private val work get() = WorkManager.getInstance(context)

    /** State of any model by its id; a new function after every change. */
    fun observe(): Flow<(id: String) -> DownloadState> = combine(changes, work.getWorkInfosByTagFlow(tag())) { _, infos -> { id -> state(id, infos.filter { tag(id) in it.tags }) } }

    private fun state(id: String, infos: List<WorkInfo>): DownloadState {
        val running = infos.firstOrNull { !it.state.isFinished }
        val installed = files.isInstalled(id)
        return DownloadState(
            installed = installed,
            progress = running?.progress?.getInt(KEY_PROGRESS, -1),
            downloadedBytes = running?.progress?.getLong(KEY_DONE, -1)?.takeIf { it >= 0 } ?: if (installed) 0 else files.partialBytes(id),
            error = if (running == null && !installed) infos.firstOrNull { it.state == WorkInfo.State.FAILED }?.outputData?.getString(KEY_ERROR) else null,
        )
    }

    fun start(id: String) {
        // The download continues from its part, so replacing a pending one loses nothing.
        work.enqueueUniqueWork(tag(id), ExistingWorkPolicy.REPLACE, request(owner, id))
        DownloadNotices.clearUnfinished(context, id)
    }

    fun cancel(id: String) {
        work.cancelUniqueWork(tag(id))
    }

    fun delete(id: String) {
        cancel(id)
        DownloadNotices.clearUnfinished(context, id)
        files.delete(id)
        work.pruneWork()
        changed()
    }

    fun changed() {
        changes.value++
    }

    fun isMetered(): Boolean = context.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered ?: true

    private fun tag(id: String? = null) = tag(owner, id)

    companion object {
        /** The worker is created by WorkManager and finds its kit here. No kit = the app was restarted, nothing is resumed. */
        val hosts = ConcurrentHashMap<String, LocalModels>()

        const val KEY_OWNER = "owner"
        const val KEY_ID = "id"
        const val KEY_PROGRESS = "progress"
        const val KEY_DONE = "done"
        const val KEY_ERROR = "error"

        fun tag(owner: String, id: String?) = "aikit-model:$owner" + id?.let { ":$it" }.orEmpty()

        /**
         * Expedited: starts while the user is still in the app and may therefore become a foreground service, which Android
         * 12+ forbids from the background. Without one the system stops a long download after about 10 minutes.
         */
        fun request(owner: String, id: String): OneTimeWorkRequest = OneTimeWorkRequestBuilder<ModelDownloadWorker>()
            .setInputData(workDataOf(KEY_OWNER to owner, KEY_ID to id))
            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .addTag(tag(owner, null))
            .addTag(tag(owner, id))
            .build()
    }
}

internal class ModelDownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    private val id = inputData.getString(ModelDownloads.KEY_ID).orEmpty()
    private val models: LocalModels? = ModelDownloads.hosts[inputData.getString(ModelDownloads.KEY_OWNER).orEmpty()]
    private val model = models?.find(id)

    override suspend fun doWork(): Result {
        val models = models
        val model = model
        // Another attempt = the first one was cut off (the process was killed): it stays as it was left.
        if (models == null || model == null || runAttemptCount > 0) {
            DownloadNotices.showUnfinished(applicationContext, id, model?.title ?: id)
            models?.downloads?.changed()
            return failure("interrupted")
        }
        return try {
            runCatching { setForeground(getForegroundInfo()) }.onFailure { Log.w(BenchService.TAG, "download without a foreground service: ${it.message}") }
            var lastPercent = -2
            var lastDone = 0L
            models.installer.install(model) { done, total ->
                val percent = total?.takeIf { it > 0 }?.let { (done * 100 / it).toInt().coerceIn(0, 100) } ?: -1
                // Every progress is a write to the database of WorkManager.
                if (percent != lastPercent || done - lastDone >= 4L shl 20) {
                    if (percent != lastPercent) runCatching { setForegroundAsync(DownloadNotices.foreground(applicationContext, model.title, percent)) }
                    lastPercent = percent
                    lastDone = done
                    setProgressAsync(workDataOf(ModelDownloads.KEY_PROGRESS to percent, ModelDownloads.KEY_DONE to done))
                }
            }
            Result.success()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(BenchService.TAG, "download of $id failed: ${e.message}")
            if (ModelInstaller.keepsPartial(e) && models.files.partialBytes(id) > 0) DownloadNotices.showUnfinished(applicationContext, id, model.title)
            failure(e.message ?: e.javaClass.simpleName)
        } finally {
            models.downloads.changed()
        }
    }

    private fun failure(why: String) = Result.failure(workDataOf(ModelDownloads.KEY_ERROR to why))

    override suspend fun getForegroundInfo(): ForegroundInfo = DownloadNotices.foreground(applicationContext, model?.title.orEmpty(), -1)
}

internal object DownloadNotices {
    private const val CHANNEL = "aikit_model_downloads"
    private const val PROGRESS_ID = 0x61690001
    private const val UNFINISHED_ID = 0x61690002

    private fun manager(context: Context) = context.getSystemService(NotificationManager::class.java)

    private fun builder(context: Context): NotificationCompat.Builder {
        manager(context)?.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.aikit_local_notif_channel), NotificationManager.IMPORTANCE_LOW))
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?.let { PendingIntent.getActivity(context, UNFINISHED_ID, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT) }
        return NotificationCompat.Builder(context, CHANNEL).setContentIntent(open)
    }

    fun foreground(context: Context, title: String, percent: Int): ForegroundInfo {
        val notification: Notification = builder(context)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(context.getString(R.string.aikit_local_notif_title, title))
            .setContentText(if (percent >= 0) "$percent %" else context.getString(R.string.aikit_local_notif_preparing))
            .setProgress(100, percent.coerceAtLeast(0), percent < 0)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        return if (Build.VERSION.SDK_INT >= 29) ForegroundInfo(PROGRESS_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(PROGRESS_ID, notification)
    }

    /** Without the permission nothing is shown: the model list offers to resume all the same. */
    fun showUnfinished(context: Context, id: String, title: String) {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val text = context.getString(R.string.aikit_local_notif_unfinished_text)
        val notification = builder(context)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(context.getString(R.string.aikit_local_notif_unfinished_title, title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .build()
        runCatching { manager(context)?.notify(id, UNFINISHED_ID, notification) }
    }

    fun clearUnfinished(context: Context, id: String) {
        runCatching { manager(context)?.cancel(id, UNFINISHED_ID) }
    }
}

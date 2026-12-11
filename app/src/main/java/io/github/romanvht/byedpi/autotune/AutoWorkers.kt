package io.github.romanvht.byedpi.autotune

import android.app.Notification
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import io.github.romanvht.byedpi.R
import io.github.romanvht.byedpi.utility.registerNotificationChannel

/** Фоновой автоматики больше нет: подбор запускается только кнопкой. */
object AutoScheduler {
    private const val TUNE = "auto_tune"

    /** Убирает периодическую проверку, оставшуюся от прошлых версий. */
    fun cancelLegacy(context: Context) {
        WorkManager.getInstance(context).cancelUniqueWork("auto_health")
    }

    fun tuneProblem(context: Context, problem: Problem) {
        val req = OneTimeWorkRequestBuilder<TuneWorker>()
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setInputData(workDataOf("problem" to problem.name))
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(TUNE, ExistingWorkPolicy.KEEP, req)
    }

    fun tuneNow(context: Context, full: Boolean) {
        val req = OneTimeWorkRequestBuilder<TuneWorker>()
            .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
            .setInputData(workDataOf("full" to full))
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(TUNE, ExistingWorkPolicy.KEEP, req)
    }
}

class TuneWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val problem = inputData.getString("problem")?.let { n -> Problem.values().firstOrNull { it.name == n } }
        if (problem != null) AutoTuner.runProblem(applicationContext, problem)
        else AutoTuner.run(applicationContext, inputData.getBoolean("full", false))
        return Result.success()
    }

    override suspend fun getForegroundInfo(): ForegroundInfo {
        val ctx = applicationContext
        registerNotificationChannel(ctx, "AutoTune", R.string.title_test)
        val n: Notification = NotificationCompat.Builder(ctx, "AutoTune")
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Подбор стратегии обхода")
            .setOngoing(true)
            .setSilent(true)
            .build()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ForegroundInfo(7, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            ForegroundInfo(7, n)
        }
    }
}

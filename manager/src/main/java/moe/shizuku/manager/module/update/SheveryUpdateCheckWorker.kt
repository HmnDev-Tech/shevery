package moe.shizuku.manager.module.update

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import moe.shizuku.manager.module.ModuleSettings
import moe.shizuku.manager.module.ModuleSettings.UpdateFrequency
import java.io.IOException
import java.util.concurrent.TimeUnit

class SheveryUpdateCheckWorker(
    context: Context,
    params: WorkerParameters
) : CoroutineWorker(context, params) {

    companion object {
        private const val MAX_ATTEMPTS = 3
        private const val JITTER_MS = 10 * 60 * 1000L // 10 min
    }

    override suspend fun doWork(): Result {
        val frequency = ModuleSettings.getAppUpdateFrequency()
        if (appUpdateIntervalDays(ModuleSettings.isAppUpdateAutoCheckEnabled(), frequency) == null) {
            return Result.success()
        }
        if (runAttemptCount >= MAX_ATTEMPTS) return Result.failure()

        val minIntervalMs = when (frequency) {
            UpdateFrequency.DAILY -> TimeUnit.HOURS.toMillis(20) + JITTER_MS
            UpdateFrequency.WEEKLY -> TimeUnit.DAYS.toMillis(6) + JITTER_MS
            UpdateFrequency.MANUAL -> return Result.success()
        }
        val lastWall = ModuleSettings.getAppLastCheckTime()
        if (lastWall > 0 && (System.currentTimeMillis() - lastWall) in 0L until minIntervalMs) {
            return Result.success()
        }

        val channel = ModuleSettings.getAppUpdateChannel()
        return try {
            val result = SheveryUpdateChecker.getInstance().checkAppUpdate(applicationContext, channel)
            // A periodic request might have been turned off while its HTTP call was active.
            if (appUpdateIntervalDays(
                    ModuleSettings.isAppUpdateAutoCheckEnabled(),
                    ModuleSettings.getAppUpdateFrequency()
                ) == null || !ModuleSettings.recordAppUpdateCheck(channel, result)
            ) {
                return Result.success()
            }
            when {
                result.error == null -> Result.success()
                result.retryable -> Result.retry()
                else -> Result.failure()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            Result.retry() // transient network failure
        } catch (e: Exception) {
            Result.failure() // permanent (parse error, 4xx, etc.)
        }
    }
}

package moe.shizuku.manager.module.update

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import moe.shizuku.manager.module.ModuleSettings
import moe.shizuku.manager.module.ModuleSettings.UpdateFrequency
import java.util.concurrent.TimeUnit

object SheveryAutoUpdateWorker {
    private const val WORK_NAME = "shevery_auto_update_check"

    fun maybeSchedule(context: Context) {
        // Defensive: never throw from Application.onCreate / BroadcastReceiver
        try {
            schedule(context)
        } catch (e: Exception) {
            android.util.Log.e("SheveryAutoUpdate", "Failed to schedule update check", e)
        }
    }

    private fun schedule(context: Context) {
        val workManager = WorkManager.getInstance(context)
        val frequencyDays = appUpdateIntervalDays(
            ModuleSettings.isAppUpdateAutoCheckEnabled(),
            ModuleSettings.getAppUpdateFrequency()
        )
        if (frequencyDays == null) {
            workManager.cancelUniqueWork(WORK_NAME)
            return
        }

        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val work = PeriodicWorkRequestBuilder<SheveryUpdateCheckWorker>(frequencyDays, TimeUnit.DAYS)
            .setConstraints(constraints)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.MINUTES)
            .addTag(WORK_NAME)
            .build()

        // UPDATE applies a changed frequency without resetting the existing enqueue time.
        workManager.enqueueUniquePeriodicWork(
            WORK_NAME,
            ExistingPeriodicWorkPolicy.UPDATE,
            work
        )
    }
}

internal fun appUpdateIntervalDays(enabled: Boolean, frequency: UpdateFrequency): Long? =
    if (!enabled) null else when (frequency) {
        UpdateFrequency.DAILY -> 1L
        UpdateFrequency.WEEKLY -> 7L
        UpdateFrequency.MANUAL -> null
    }

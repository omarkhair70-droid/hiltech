package com.hiltech.android.sync

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import java.util.concurrent.TimeUnit

object HiltechSyncScheduler {
    fun enqueueWhenConnected(context: Context, actorId: String) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        val request = OneTimeWorkRequestBuilder<HiltechSyncWorker>()
            .setConstraints(constraints)
            .setInputData(workDataOf(HiltechSyncWorker.ACTOR_ID_KEY to actorId))
            .setBackoffCriteria(
                BackoffPolicy.EXPONENTIAL,
                30,
                TimeUnit.SECONDS,
            )
            .build()

        WorkManager.getInstance(context.applicationContext).enqueueUniqueWork(
            "hiltech-field-execution-sync-" + actorId,
            // A capture submitted during replay needs a new pass after the current snapshot.
            ExistingWorkPolicy.APPEND_OR_REPLACE,
            request,
        )
    }
}

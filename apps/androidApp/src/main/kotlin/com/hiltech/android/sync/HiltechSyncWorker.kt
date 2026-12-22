package com.hiltech.android.sync

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.hiltech.android.HiltechApplication
import com.hiltech.android.field.AndroidEvidenceSyncOutcome
import com.hiltech.android.field.AndroidEngineeringTestSyncOutcome

class HiltechSyncWorker(
    appContext: Context,
    workerParams: WorkerParameters,
) : CoroutineWorker(appContext, workerParams) {
    override suspend fun doWork(): Result {
        val application = applicationContext as? HiltechApplication ?: return failure("SYNC_RUNTIME_UNAVAILABLE")
        val runtime = application.syncRuntime
        val actor = inputData.getString(ACTOR_ID_KEY)

        return when (val outcome = runtime.runOnce(actor)) {
            is AndroidSyncRunResult.Completed -> {
                // Only after online identity bootstrap and scoped command replay.
                val evidence = application.fieldEvidenceSyncRuntime.runOnce(actor)
                when (evidence) {
                    AndroidEvidenceSyncOutcome.Retry -> Result.retry()
                    AndroidEvidenceSyncOutcome.ReauthenticationRequired -> pausedForSignIn()
                    is AndroidEvidenceSyncOutcome.Completed -> {
                        // Engineering intents may reference locally captured Evidence.
                        // Evidence must reach authoritative READY first; only then can
                        // the test replay resolve a server Evidence ID and submit.
                        when (
                            val engineering =
                                application.fieldEngineeringTestSyncRuntime.runOnce(actor)
                        ) {
                            AndroidEngineeringTestSyncOutcome.Retry ->
                                Result.retry()

                            AndroidEngineeringTestSyncOutcome.ReauthenticationRequired ->
                                pausedForSignIn()

                            is AndroidEngineeringTestSyncOutcome.Completed -> {
                                // Completion must run last, after all potentially
                                // dependent field/Evidence/engineering intents.
                                when (val completion = runtime.replayCompletionOnce(actor)) {
                                    AndroidSyncRunResult.Retry -> Result.retry()
                                    AndroidSyncRunResult.ReauthenticationRequired ->
                                        pausedForSignIn()
                                    AndroidSyncRunResult.RuntimeNotConfigured ->
                                        failure("SYNC_RUNTIME_NOT_CONFIGURED")
                                    is AndroidSyncRunResult.Completed ->
                                        Result.success(
                                            workDataOf(
                                                ATTEMPTED_KEY to outcome.summary.attempted,
                                                APPLIED_KEY to outcome.summary.applied,
                                                CONFLICTS_KEY to outcome.summary.conflicts,
                                                TERMINAL_KEY to outcome.summary.terminal,
                                                EVIDENCE_READY_KEY to evidence.summary.ready,
                                                EVIDENCE_REVIEW_KEY to evidence.summary.reviewRequired,
                                                EVIDENCE_QUARANTINED_KEY to evidence.summary.quarantined,
                                                ENGINEERING_APPLIED_KEY to engineering.summary.applied,
                                                ENGINEERING_REVIEW_KEY to engineering.summary.reviewRequired,
                                                COMPLETION_APPLIED_KEY to completion.summary.applied,
                                                COMPLETION_CONFLICTS_KEY to completion.summary.conflicts,
                                            ),
                                        )
                                }
                            }
                        }
                    }
                }
            }

            AndroidSyncRunResult.Retry ->
                Result.retry()

            AndroidSyncRunResult.ReauthenticationRequired ->
                pausedForSignIn()

            AndroidSyncRunResult.RuntimeNotConfigured ->
                failure("SYNC_RUNTIME_NOT_CONFIGURED")
        }
    }

    private fun pausedForSignIn(): Result =
        // The WorkManager pass ended; local records still await the same actor.
        // A new sign-in can enqueue a pass without inheriting a failed prerequisite.
        Result.success(workDataOf(ERROR_CODE_KEY to "REAUTH_REQUIRED"))

    private fun failure(code: String): Result =
        Result.failure(
            workDataOf(
                ERROR_CODE_KEY to code,
            ),
        )

    companion object {
        const val ACTOR_ID_KEY = "hiltech_actor_id"
        const val ERROR_CODE_KEY = "hiltech_error_code"
        const val ATTEMPTED_KEY = "hiltech_attempted"
        const val APPLIED_KEY = "hiltech_applied"
        const val CONFLICTS_KEY = "hiltech_conflicts"
        const val TERMINAL_KEY = "hiltech_terminal"
        const val EVIDENCE_READY_KEY = "hiltech_evidence_ready"
        const val EVIDENCE_REVIEW_KEY = "hiltech_evidence_review"
        const val EVIDENCE_QUARANTINED_KEY = "hiltech_evidence_quarantined"
        const val ENGINEERING_APPLIED_KEY = "hiltech_engineering_applied"
        const val ENGINEERING_REVIEW_KEY = "hiltech_engineering_review"
        const val COMPLETION_APPLIED_KEY = "hiltech_completion_applied"
        const val COMPLETION_CONFLICTS_KEY = "hiltech_completion_conflicts"
    }
}

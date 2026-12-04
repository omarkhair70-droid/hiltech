package com.hiltech.android.field

import com.hiltech.android.identity.AndroidVerifiedSyncSession
import com.hiltech.android.sync.AndroidVerifiedSyncSessionProvider
import com.hiltech.android.sync.requiresSyncSignIn
import com.hiltech.shared.core.evidence.EvidenceApiClient
import com.hiltech.shared.core.evidence.EvidenceMetadataDto
import com.hiltech.shared.core.evidence.EvidenceUploadTargetDto
import com.hiltech.shared.core.evidence.FinalizeEvidenceRequestDto
import com.hiltech.shared.core.evidence.FinalizeEvidenceResponseDto
import com.hiltech.shared.core.evidence.ReserveEvidenceUploadRequestDto
import com.hiltech.shared.core.evidence.ReserveEvidenceUploadResponseDto
import com.hiltech.shared.core.field.FieldEvidenceBytes
import com.hiltech.shared.core.field.FieldEvidenceRemote
import com.hiltech.shared.core.field.FieldEvidenceReplaySummary
import com.hiltech.shared.core.field.FieldEvidenceUploadCoordinator
import com.hiltech.shared.core.local.HiltechLocalDatabase
import com.hiltech.shared.core.network.HiltechApiException
import com.hiltech.shared.core.work.FieldAssignedWorkApiClient
import com.hiltech.shared.core.work.TechnicianJobBundleDto
import kotlinx.coroutines.CancellationException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

sealed interface AndroidEvidenceSyncOutcome {
    data class Completed(val summary: FieldEvidenceReplaySummary) : AndroidEvidenceSyncOutcome
    data object Retry : AndroidEvidenceSyncOutcome
    data object ReauthenticationRequired : AndroidEvidenceSyncOutcome
}

internal class AndroidFieldEvidenceSyncRuntime(
    private val db: HiltechLocalDatabase,
    private val files: AndroidFieldEvidenceFiles,
    private val assignedWorkApi: (AndroidVerifiedSyncSession) -> FieldAssignedWorkApiClient,
    private val evidenceApi: (AndroidVerifiedSyncSession) -> EvidenceApiClient,
    private val sessionProvider: AndroidVerifiedSyncSessionProvider,
    private val installationId: String,
) {
    suspend fun runOnce(expectedActor: String? = null): AndroidEvidenceSyncOutcome {
        val session = try {
            sessionProvider.verify()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            return if (failure.requiresSyncSignIn()) {
                AndroidEvidenceSyncOutcome.ReauthenticationRequired
            } else AndroidEvidenceSyncOutcome.Retry
        }?.takeIf { expectedActor == null || expectedActor == it.actorId }
            ?: return AndroidEvidenceSyncOutcome.ReauthenticationRequired

        val assignedWork = assignedWorkApi(session)
        val evidence = evidenceApi(session)
        val remote = object : FieldEvidenceRemote {
            override suspend fun currentBundle(workOrderId: String, installationId: String): TechnicianJobBundleDto =
                assignedWork.jobBundle(workOrderId, installationId)
            override suspend fun reserve(request: ReserveEvidenceUploadRequestDto, installationId: String): ReserveEvidenceUploadResponseDto =
                evidence.reserve(request, installationId)
            override suspend fun upload(target: EvidenceUploadTargetDto, contentType: String, bytes: ByteArray) {
                if (session.currentAccessToken() == null) throw HiltechApiException(
                    code = "REAUTH_REQUIRED",
                    correlationId = null,
                    httpStatus = null,
                    retryable = false,
                    envelope = null,
                    message = "The HILTECH sync session changed.",
                )
                evidence.uploadBytes(target, contentType, bytes)
            }
            override suspend fun finalize(
                evidenceId: String, uploadSessionId: String, operationId: String,
                sha256: String, sizeBytes: Long, installationId: String,
            ): FinalizeEvidenceResponseDto = evidence.finalize(
                evidenceId, FinalizeEvidenceRequestDto(
                    operationId = operationId,
                    uploadSessionId = uploadSessionId,
                    expectedSha256 = sha256,
                    expectedSizeBytes = sizeBytes,
                ), installationId,
            )
            override suspend fun metadata(evidenceId: String, installationId: String): EvidenceMetadataDto =
                evidence.metadata(evidenceId, installationId)
        }
        val summary = FieldEvidenceUploadCoordinator(
            db = db, remote = remote,
            bytes = FieldEvidenceBytes { files.readAndVerify(it) },
            nowEpochMs = System::currentTimeMillis,
            formatEpochUtc = { epoch ->
                SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }.format(Date(epoch))
            },
        ).replayOnce(session.actorId, installationId)
        return when {
            summary.reauthenticationRequired -> AndroidEvidenceSyncOutcome.ReauthenticationRequired
            summary.retryable > 0 -> AndroidEvidenceSyncOutcome.Retry
            else -> AndroidEvidenceSyncOutcome.Completed(summary)
        }
    }
}

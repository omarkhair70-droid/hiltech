package com.hiltech.android.sync

import com.hiltech.android.identity.AndroidVerifiedSyncSession
import com.hiltech.shared.core.local.HiltechLocalDatabase
import com.hiltech.shared.core.network.HiltechApiException
import kotlinx.coroutines.CancellationException
import com.hiltech.shared.core.sync.AccessTokenProvider
import com.hiltech.shared.core.sync.CorrelationIdProvider
import com.hiltech.shared.core.sync.KtorPendingCommandTransport
import com.hiltech.shared.core.sync.NativeClientMetadata
import com.hiltech.shared.core.sync.PendingCommandReplayEngine
import com.hiltech.shared.core.sync.CommandReplayScope
import com.hiltech.shared.core.sync.ReplaySummary
import com.hiltech.shared.core.sync.TraceParentProvider
import io.ktor.client.HttpClient
import java.util.UUID

internal fun interface AndroidVerifiedSyncSessionProvider {
    suspend fun verify(): AndroidVerifiedSyncSession?
}

internal fun Exception.requiresSyncSignIn(): Boolean =
    this is HiltechApiException && (code == "REAUTH_REQUIRED" || httpStatus in setOf(401, 403, 404, 409))

sealed interface AndroidSyncRunResult {
    data class Completed(
        val summary: ReplaySummary,
    ) : AndroidSyncRunResult

    data object Retry : AndroidSyncRunResult
    data object ReauthenticationRequired : AndroidSyncRunResult
    data object RuntimeNotConfigured : AndroidSyncRunResult
}

internal class AndroidSyncRuntime(
    private val database: HiltechLocalDatabase,
    private val httpClient: HttpClient,
    private val apiBaseUrl: String,
    private val sessionProvider: AndroidVerifiedSyncSessionProvider,
    private val installationId: String,
    private val clientVersion: String,
) {
    suspend fun runOnce(expectedActor: String? = null): AndroidSyncRunResult {
        if (apiBaseUrl.isBlank()) {
            return AndroidSyncRunResult.RuntimeNotConfigured
        }

        val session = try {
            sessionProvider.verify()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            return if (failure.requiresSyncSignIn()) AndroidSyncRunResult.ReauthenticationRequired
            else AndroidSyncRunResult.Retry
        }?.takeIf { expectedActor == null || expectedActor == it.actorId }
            ?: return AndroidSyncRunResult.ReauthenticationRequired
        val verifiedActor = session.actorId

        // After a successful ONLINE bootstrap, a previously paused 401 intent
        // can be retried without altering its operationId or recorded payload.
        // Server still revalidates current assignment/authorization per command.
        database.pendingCommandDao().releaseReauthenticatedCommands(
            verifiedActor,
            installationId,
            System.currentTimeMillis(),
        )

        val transport = KtorPendingCommandTransport(
            client = httpClient,
            baseUrl = apiBaseUrl,
            tokenProvider = AccessTokenProvider { session.currentAccessToken() },
            correlationIdProvider = CorrelationIdProvider {
                UUID.randomUUID().toString()
            },
            traceParentProvider = TraceParentProvider { null },
            clientMetadata = NativeClientMetadata(
                platform = "android",
                version = clientVersion,
                installationId = installationId,
            ),
        )

        val summary = PendingCommandReplayEngine(
            database = database,
            transport = transport,
            replayScope = CommandReplayScope(verifiedActor, installationId),
            excludeCommandTypes = setOf("SubmitWorkCompletion"),
        ).replayOnce()

        if (
            database.pendingCommandDao()
                .pausedForReauthBeforeCompletion(verifiedActor, installationId) > 0
        ) {
            return AndroidSyncRunResult.ReauthenticationRequired
        }

        if (
            summary.retryable > 0 ||
            database.pendingCommandDao().earliestRetryBeforeCompletion(verifiedActor, installationId) != null
        ) {
            return AndroidSyncRunResult.Retry
        }

        return AndroidSyncRunResult.Completed(summary)
    }

    /**
     * Terminal replay stage, intentionally separate from field transitions.
     * Call this only after Evidence and engineering-test replay has completed.
     */
    suspend fun replayCompletionOnce(expectedActor: String? = null): AndroidSyncRunResult {
        if (apiBaseUrl.isBlank()) {
            return AndroidSyncRunResult.RuntimeNotConfigured
        }
        val session = try {
            sessionProvider.verify()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            return if (failure.requiresSyncSignIn()) AndroidSyncRunResult.ReauthenticationRequired
            else AndroidSyncRunResult.Retry
        }?.takeIf { expectedActor == null || expectedActor == it.actorId }
            ?: return AndroidSyncRunResult.ReauthenticationRequired
        val verifiedActor = session.actorId

        database.pendingCommandDao().releaseReauthenticatedCommands(
            verifiedActor,
            installationId,
            System.currentTimeMillis(),
        )

        val transport = KtorPendingCommandTransport(
            client = httpClient,
            baseUrl = apiBaseUrl,
            tokenProvider = AccessTokenProvider { session.currentAccessToken() },
            correlationIdProvider = CorrelationIdProvider {
                UUID.randomUUID().toString()
            },
            traceParentProvider = TraceParentProvider { null },
            clientMetadata = NativeClientMetadata(
                platform = "android",
                version = clientVersion,
                installationId = installationId,
            ),
        )
        val summary = PendingCommandReplayEngine(
            database = database,
            transport = transport,
            replayScope = CommandReplayScope(verifiedActor, installationId),
            includeCommandTypes = setOf("SubmitWorkCompletion"),
        ).replayOnce()

        if (
            database.pendingCommandDao()
                .pausedForReauthCount(verifiedActor, installationId) > 0
        ) {
            return AndroidSyncRunResult.ReauthenticationRequired
        }
        if (
            summary.retryable > 0 ||
            database.pendingCommandDao().earliestRetryAtForActor(
                verifiedActor,
                installationId,
            ) != null
        ) {
            return AndroidSyncRunResult.Retry
        }
        return AndroidSyncRunResult.Completed(summary)
    }
}

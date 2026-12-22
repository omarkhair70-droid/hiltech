package com.hiltech.shared.core.sync

import androidx.room3.withWriteTransaction
import com.hiltech.shared.core.local.ConflictRecordEntity
import com.hiltech.shared.core.local.HiltechLocalDatabase
import com.hiltech.shared.core.local.PendingCommandEntity
import com.hiltech.shared.core.local.PendingCommandStates
import kotlinx.coroutines.CancellationException
import kotlin.random.Random

data class CommandReplayScope(
    val actorIdentityId: String,
    val installationId: String,
)

sealed interface CommandTransportResult {
    data class Applied(
        val currentVersion: Long?,
        val correlationId: String?,
        val duplicateReplay: Boolean = false,
    ) : CommandTransportResult

    data class Retryable(
        val code: String,
        val correlationId: String? = null,
        val currentVersion: Long? = null,
        val retryAfterMs: Long? = null,
    ) : CommandTransportResult

    data class Conflict(
        val conflictType: String,
        val currentVersion: Long?,
        val safeServerStateJson: String,
        val allowedRecoveryActionsJson: String,
        val correlationId: String? = null,
    ) : CommandTransportResult

    data class Terminal(
        val code: String,
        val correlationId: String? = null,
        val currentVersion: Long? = null,
    ) : CommandTransportResult
}

fun interface PendingCommandTransport {
    suspend fun execute(command: PendingCommandEntity): CommandTransportResult
}

fun interface SyncClock {
    fun nowEpochMs(): Long
}

fun interface RetryJitterSource {
    fun fraction(): Double
}

object SystemSyncClock : SyncClock {
    override fun nowEpochMs(): Long = kotlin.time.Clock.System.now().toEpochMilliseconds()
}

object RandomRetryJitterSource : RetryJitterSource {
    override fun fraction(): Double = Random.nextDouble(from = -0.20, until = 0.20)
}

class FirstSliceRetryBackoffPolicy(
    private val jitterSource: RetryJitterSource = RandomRetryJitterSource,
) {
    private val baseDelaysMs = longArrayOf(
        30_000L,
        60_000L,
        120_000L,
        240_000L,
        480_000L,
        900_000L,
    )

    fun delayMs(nextRetryCount: Int): Long {
        require(nextRetryCount >= 1) { "nextRetryCount must be >= 1" }

        val index = (nextRetryCount - 1).coerceAtMost(baseDelaysMs.lastIndex)
        val fraction = jitterSource.fraction().coerceIn(-0.20, 0.20)
        return (baseDelaysMs[index] * (1.0 + fraction)).toLong().coerceAtLeast(1L)
    }
}

data class ReplaySummary(
    val considered: Int,
    val attempted: Int,
    val applied: Int,
    val retryable: Int,
    val conflicts: Int,
    val terminal: Int,
    val dependencyBlocked: Int,
)

class PendingCommandReplayEngine(
    private val database: HiltechLocalDatabase,
    private val transport: PendingCommandTransport,
    private val clock: SyncClock = SystemSyncClock,
    private val backoffPolicy: FirstSliceRetryBackoffPolicy = FirstSliceRetryBackoffPolicy(),
    private val replayScope: CommandReplayScope? = null,
    private val includeCommandTypes: Set<String>? = null,
    private val excludeCommandTypes: Set<String> = emptySet(),
) {
    suspend fun replayOnce(): ReplaySummary {
        val now = clock.nowEpochMs()
        val candidates = database.pendingCommandDao().listSyncable(now).filter { command ->
            (replayScope == null ||
                (command.actorUserIdentityId == replayScope.actorIdentityId &&
                    command.deviceId == replayScope.installationId)) &&
                (includeCommandTypes == null || command.commandType in includeCommandTypes) &&
                command.commandType !in excludeCommandTypes
        }

        var attempted = 0
        var applied = 0
        var retryable = 0
        var conflicts = 0
        var terminal = 0
        var dependencyBlocked = 0

        for (command in candidates) {
            if (!dependenciesApplied(command)) {
                dependencyBlocked += 1
                continue
            }

            attempted += 1

            val result = try {
                transport.execute(command)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                CommandTransportResult.Retryable(code = "NETWORK_EXCEPTION")
            }

            val appliedAt = clock.nowEpochMs()

            database.withWriteTransaction {
                when (result) {
                    is CommandTransportResult.Applied -> {
                        database.pendingCommandDao().updateSyncState(
                            operationId = command.operationId,
                            state = PendingCommandStates.APPLIED,
                            retryCount = command.retryCount,
                            nextRetryAtEpochMs = null,
                            lastAttemptAtEpochMs = appliedAt,
                            lastResultCode = if (result.duplicateReplay) "DUPLICATE_REPLAY" else "ACCEPTED",
                            lastServerVersion = result.currentVersion,
                            lastCorrelationId = result.correlationId,
                            updatedAtEpochMs = appliedAt,
                        )
                        applied += 1
                    }

                    is CommandTransportResult.Retryable -> {
                        val nextRetryCount = command.retryCount + 1
                        val retryDelay = result.retryAfterMs
                            ?: backoffPolicy.delayMs(nextRetryCount)

                        database.pendingCommandDao().updateSyncState(
                            operationId = command.operationId,
                            state = PendingCommandStates.RETRYABLE,
                            retryCount = nextRetryCount,
                            nextRetryAtEpochMs = appliedAt + retryDelay,
                            lastAttemptAtEpochMs = appliedAt,
                            lastResultCode = result.code,
                            lastServerVersion = result.currentVersion,
                            lastCorrelationId = result.correlationId,
                            updatedAtEpochMs = appliedAt,
                        )
                        retryable += 1
                    }

                    is CommandTransportResult.Conflict -> {
                        database.pendingCommandDao().updateSyncState(
                            operationId = command.operationId,
                            state = PendingCommandStates.CONFLICT,
                            retryCount = command.retryCount,
                            nextRetryAtEpochMs = null,
                            lastAttemptAtEpochMs = appliedAt,
                            lastResultCode = "VERSION_CONFLICT",
                            lastServerVersion = result.currentVersion,
                            lastCorrelationId = result.correlationId,
                            updatedAtEpochMs = appliedAt,
                        )

                        database.conflictDao().upsert(
                            ConflictRecordEntity(
                                id = command.operationId,
                                operationId = command.operationId,
                                commandType = command.commandType,
                                targetType = command.targetType,
                                targetId = command.targetId,
                                conflictType = result.conflictType,
                                baseVersion = command.baseVersion,
                                currentServerVersion = result.currentVersion,
                                safeServerStateJson = result.safeServerStateJson,
                                allowedRecoveryActionsJson = result.allowedRecoveryActionsJson,
                                detectedAtEpochMs = appliedAt,
                                resolvedAtEpochMs = null,
                                resolutionType = null,
                                resolutionOperationId = null,
                            ),
                        )

                        blockDependents(command, DependencyFailure.CONFLICT, appliedAt)
                        conflicts += 1
                    }

                    is CommandTransportResult.Terminal -> {
                        database.pendingCommandDao().updateSyncState(
                            operationId = command.operationId,
                            state = PendingCommandStates.FAILED_TERMINAL,
                            retryCount = command.retryCount,
                            nextRetryAtEpochMs = null,
                            lastAttemptAtEpochMs = appliedAt,
                            lastResultCode = result.code,
                            lastServerVersion = result.currentVersion,
                            lastCorrelationId = result.correlationId,
                            updatedAtEpochMs = appliedAt,
                        )
                        blockDependents(command, DependencyFailure.REJECTED, appliedAt)
                        terminal += 1
                    }
                }
            }
        }

        return ReplaySummary(
            considered = candidates.size,
            attempted = attempted,
            applied = applied,
            retryable = retryable,
            conflicts = conflicts,
            terminal = terminal,
            dependencyBlocked = dependencyBlocked,
        )
    }

    private suspend fun dependenciesApplied(command: PendingCommandEntity): Boolean {
        val edges = database.pendingCommandDependencyDao()
        val direct = edges.listDependencies(command.operationId)
        if (direct.isEmpty()) return true

        return database.withWriteTransaction {
            val seen = mutableSetOf(command.operationId)
            val remaining = ArrayDeque(direct)
            var waiting = command.operationId in direct
            while (remaining.isNotEmpty()) {
                val id = remaining.removeFirst()
                if (!seen.add(id)) continue

                val state = scopedCommand(command, id)?.state
                val failure = when (state) {
                    PendingCommandStates.CONFLICT, PendingCommandStates.BLOCKED_BY_CONFLICT ->
                        DependencyFailure.CONFLICT
                    PendingCommandStates.FAILED_TERMINAL, PendingCommandStates.CANCELLED_LOCAL ->
                        DependencyFailure.REJECTED
                    null -> DependencyFailure.UNAVAILABLE
                    else -> null
                }
                if (failure != null) {
                    val now = clock.nowEpochMs()
                    markDependencyFailure(command.operationId, failure, now)
                    blockDependents(command, failure, now)
                    return@withWriteTransaction false
                }
                if (state != PendingCommandStates.APPLIED) {
                    waiting = true
                    remaining.addAll(edges.listDependencies(id))
                }
            }
            !waiting
        }
    }

    private suspend fun blockDependents(
        command: PendingCommandEntity,
        failure: DependencyFailure,
        now: Long,
    ) {
        val edges = database.pendingCommandDependencyDao()
        val remaining = ArrayDeque(edges.listDirectDependents(command.operationId))
        val seen = mutableSetOf(command.operationId)
        while (remaining.isNotEmpty()) {
            val id = remaining.removeFirst()
            if (!seen.add(id) || scopedCommand(command, id) == null) continue
            if (markDependencyFailure(id, failure, now) != 0) {
                remaining.addAll(edges.listDirectDependents(id))
            }
        }
    }

    private suspend fun scopedCommand(command: PendingCommandEntity, id: String): PendingCommandEntity? =
        database.pendingCommandDao().get(id)?.takeIf {
            it.actorUserIdentityId == command.actorUserIdentityId && it.deviceId == command.deviceId
        }

    private suspend fun markDependencyFailure(id: String, failure: DependencyFailure, now: Long): Int =
        database.pendingCommandDao().markDependencyFailure(id, failure.state, failure.nameOnDisk, now)

    private enum class DependencyFailure(val state: String, val nameOnDisk: String) {
        CONFLICT(PendingCommandStates.BLOCKED_BY_CONFLICT, "BLOCKED_BY_CONFLICT"),
        REJECTED(PendingCommandStates.FAILED_TERMINAL, "DEPENDENCY_REJECTED"),
        UNAVAILABLE(PendingCommandStates.FAILED_TERMINAL, "DEPENDENCY_UNAVAILABLE"),
    }
}

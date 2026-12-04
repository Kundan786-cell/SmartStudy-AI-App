package com.example.data.db

import androidx.annotation.VisibleForTesting
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.lang.ref.ReferenceQueue
import java.lang.ref.WeakReference

/**
 * Lifecycle phase of a database replacement import on a single [AppDatabase] instance.
 */
enum class ImportPhase {
    IDLE,
    PENDING,
    ACTIVE
}

/**
 * Opaque, unforgeable session handle tying a pending/active import lifecycle to its originating
 * [DatabaseMutationCoordinator] instance.
 */
sealed interface ImportSession {
    val sessionId: Long
}

sealed class ImportBeginResult {
    data class Acquired(val session: ImportSession) : ImportBeginResult()
    data class RejectedAlreadyInProgress(val currentPhase: ImportPhase) : ImportBeginResult()
}

sealed class MutationResult<out T> {
    data class Success<T>(val value: T, val resultingGeneration: Long) : MutationResult<T>()
    sealed class Rejected : MutationResult<Nothing>() {
        data class ImportInProgress(val phase: ImportPhase) : Rejected()
        data class StaleGeneration(val expected: Long, val actual: Long) : Rejected()
    }
}

sealed class SnapshotReadResult<out T> {
    data class Available<T>(val value: T, val generation: Long) : SnapshotReadResult<T>()
    data class SuppressedImportInProgress(val phase: ImportPhase) : SnapshotReadResult<Nothing>()
}

/**
 * Per-[AppDatabase] coordinator serializing mutations, snapshot/export reads, and destructive
 * backup replacement transactions via a shared coroutine [Mutex] and monotonic generation counter.
 *
 * Security and ownership properties:
 * - Declared final with a `private constructor` accessible only to [Companion.forDatabase].
 * - Binds weakly via [WeakReference] to its exact [AppDatabase] (`===`), preventing cross-database
 *   misuse without creating a strong reference cycle that blocks garbage collection.
 * - Uses a caller-linked cancellable `blockJob` with an atomic completion handoff inside a
 *   [NonCancellable] Room transaction shell so cancellation before handoff rolls back SQLite while
 *   cancellation at or after the commit point cannot leave committed data with a stale generation.
 */
class DatabaseMutationCoordinator private constructor(database: AppDatabase) {

    private class OwnedImportSession(
        val owner: DatabaseMutationCoordinator,
        val ownerToken: Any,
        override val sessionId: Long
    ) : ImportSession

    private val databaseRef: WeakReference<AppDatabase> = WeakReference(database)
    private val instanceToken = Any()
    private val mutex = Mutex()
    private val _mutexReleaseSeq = MutableStateFlow(0L)

    private val _dbGeneration = MutableStateFlow(0L)
    val dbGeneration: StateFlow<Long> = _dbGeneration.asStateFlow()

    private val _importPhase = MutableStateFlow(ImportPhase.IDLE)
    val importPhase: StateFlow<ImportPhase> = _importPhase.asStateFlow()

    private val _importStateRevision = MutableStateFlow(0L)
    val importStateRevision: StateFlow<Long> = _importStateRevision.asStateFlow()

    private var activeSession: OwnedImportSession? = null
    private var nextImportSessionSeq: Long = 1L

    private suspend inline fun <T> withCoordinatorLock(block: () -> T): T {
        mutex.lock()
        return try {
            block()
        } finally {
            unlockCoordinatorLock()
        }
    }

    private fun unlockCoordinatorLock() {
        mutex.unlock()
        _mutexReleaseSeq.update { it + 1L }
    }

    private fun requireBoundDatabase(database: AppDatabase) {
        val bound = databaseRef.get()
        check(bound != null) {
            "Bound AppDatabase has been garbage collected; this coordinator is no longer valid."
        }
        require(database === bound) {
            "AppDatabase identity mismatch: coordinator cannot operate on a different AppDatabase instance."
        }
    }

    private fun isActiveOwnedSession(session: ImportSession): Boolean =
        session is OwnedImportSession &&
            session === activeSession &&
            session.owner === this &&
            session.ownerToken === instanceToken

    suspend fun beginImport(): ImportBeginResult {
        check(databaseRef.get() != null) {
            "Bound AppDatabase has been garbage collected; cannot begin import."
        }
        while (true) {
            val fastPhase = _importPhase.value
            if (fastPhase != ImportPhase.IDLE) {
                return ImportBeginResult.RejectedAlreadyInProgress(fastPhase)
            }

            val releaseSeqBeforeTry = _mutexReleaseSeq.value
            if (mutex.tryLock()) {
                try {
                    check(databaseRef.get() != null) {
                        "Bound AppDatabase has been garbage collected; cannot begin import."
                    }
                    val lockedPhase = _importPhase.value
                    if (lockedPhase != ImportPhase.IDLE) {
                        return ImportBeginResult.RejectedAlreadyInProgress(lockedPhase)
                    }
                    val session = OwnedImportSession(
                        owner = this,
                        ownerToken = instanceToken,
                        sessionId = nextImportSessionSeq++
                    )
                    activeSession = session
                    transitionImportPhaseLocked(ImportPhase.PENDING)
                    return ImportBeginResult.Acquired(session)
                } finally {
                    unlockCoordinatorLock()
                }
            }

            val phaseWhileLocked = _importPhase.value
            if (phaseWhileLocked != ImportPhase.IDLE) {
                return ImportBeginResult.RejectedAlreadyInProgress(phaseWhileLocked)
            }

            _mutexReleaseSeq.first { seq ->
                seq != releaseSeqBeforeTry || _importPhase.value != ImportPhase.IDLE
            }
        }
    }

    suspend fun <T> activateImportAndRunTransaction(
        database: AppDatabase,
        session: ImportSession,
        transactionBlock: suspend () -> T
    ): T = activateImportAndRunTransactionInternal(
        database = database,
        session = session,
        beforeCommitHandoffHook = null,
        transactionBlock = transactionBlock
    )

    @VisibleForTesting
    internal suspend fun <T> activateImportAndRunTransactionWithHandoffHookForTests(
        database: AppDatabase,
        session: ImportSession,
        beforeCommitHandoff: () -> Unit,
        transactionBlock: suspend () -> T
    ): T = activateImportAndRunTransactionInternal(
        database = database,
        session = session,
        beforeCommitHandoffHook = beforeCommitHandoff,
        transactionBlock = transactionBlock
    )

    private suspend fun <T> activateImportAndRunTransactionInternal(
        database: AppDatabase,
        session: ImportSession,
        beforeCommitHandoffHook: (() -> Unit)?,
        transactionBlock: suspend () -> T
    ): T {
        val callerContext = currentCoroutineContext()
        val callerJob = checkNotNull(callerContext[Job]) {
            "activateImportAndRunTransaction requires an active coroutine Job."
        }
        callerContext.ensureActive()
        requireBoundDatabase(database)

        return withCoordinatorLock {
            callerContext.ensureActive()
            requireBoundDatabase(database)
            check(isActiveOwnedSession(session) && _importPhase.value == ImportPhase.PENDING) {
                "Cannot activate import session ${session.sessionId} while phase=${_importPhase.value}."
            }

            transitionImportPhaseLocked(ImportPhase.ACTIVE)
            var committed = false
            try {
                withContext(NonCancellable) {
                    val txResult = database.withTransaction {
                        val blockJob = Job(parent = callerJob)
                        var handedOffToCommit = false
                        try {
                            val value = withContext(blockJob) {
                                currentCoroutineContext().ensureActive()
                                val innerResult = transactionBlock()
                                currentCoroutineContext().ensureActive()
                                innerResult
                            }

                            beforeCommitHandoffHook?.invoke()

                            if (!blockJob.complete() ||
                                !blockJob.isCompleted ||
                                blockJob.isCancelled
                            ) {
                                throw CancellationException("Import cancelled before commit handoff")
                            }
                            handedOffToCommit = true
                            value
                        } finally {
                            if (!handedOffToCommit) {
                                blockJob.cancel()
                            }
                        }
                    }

                    // Reached iff handoff won AND Room setTransactionSuccessful() + endTransaction() committed.
                    // Outer NonCancellable + held mutex ensure generation finalizes atomically before IDLE.
                    _dbGeneration.value = _dbGeneration.value + 1L
                    activeSession = null
                    transitionImportPhaseLocked(ImportPhase.IDLE)
                    committed = true
                    txResult
                }
            } finally {
                if (!committed) {
                    resetImportStateLocked(session)
                }
            }
        }
    }

    suspend fun endImportAfterFailureOrCancellation(session: ImportSession) {
        if (session !is OwnedImportSession ||
            session.owner !== this ||
            session.ownerToken !== instanceToken
        ) {
            return
        }
        withContext(NonCancellable) {
            withCoordinatorLock {
                resetImportStateLocked(session)
            }
        }
    }

    private fun resetImportStateLocked(session: ImportSession) {
        if (!isActiveOwnedSession(session)) {
            return
        }
        activeSession = null
        transitionImportPhaseLocked(ImportPhase.IDLE)
    }

    private fun transitionImportPhaseLocked(nextPhase: ImportPhase) {
        if (_importPhase.value == nextPhase) {
            return
        }
        _importPhase.value = nextPhase
        _importStateRevision.value = _importStateRevision.value + 1L
    }

    suspend fun <T> withMutation(
        database: AppDatabase,
        expectedGeneration: Long,
        block: suspend (currentGeneration: Long) -> T
    ): MutationResult<T> {
        requireBoundDatabase(database)
        return withCoordinatorLock {
            requireBoundDatabase(database)
            val phase = _importPhase.value
            if (phase != ImportPhase.IDLE) {
                return@withCoordinatorLock MutationResult.Rejected.ImportInProgress(phase)
            }
            val currentGen = _dbGeneration.value
            if (expectedGeneration != currentGen) {
                return@withCoordinatorLock MutationResult.Rejected.StaleGeneration(
                    expected = expectedGeneration,
                    actual = currentGen
                )
            }
            MutationResult.Success(value = block(currentGen), resultingGeneration = currentGen)
        }
    }

    internal suspend fun <T> withStartupSeed(
        database: AppDatabase,
        block: suspend (observedGeneration: Long) -> T
    ): MutationResult<T> {
        requireBoundDatabase(database)
        return withCoordinatorLock {
            requireBoundDatabase(database)
            val phase = _importPhase.value
            if (phase != ImportPhase.IDLE) {
                return@withCoordinatorLock MutationResult.Rejected.ImportInProgress(phase)
            }
            val currentGen = _dbGeneration.value
            MutationResult.Success(value = block(currentGen), resultingGeneration = currentGen)
        }
    }

    suspend fun <T> withNormalReadLock(
        database: AppDatabase,
        block: suspend (generation: Long) -> T
    ): SnapshotReadResult<T> {
        requireBoundDatabase(database)
        return withCoordinatorLock {
            requireBoundDatabase(database)
            val phase = _importPhase.value
            if (phase != ImportPhase.IDLE) {
                return@withCoordinatorLock SnapshotReadResult.SuppressedImportInProgress(phase)
            }
            val currentGen = _dbGeneration.value
            SnapshotReadResult.Available(value = block(currentGen), generation = currentGen)
        }
    }

    suspend fun <T> withPreImportSafetyReadLock(
        database: AppDatabase,
        session: ImportSession,
        block: suspend (generation: Long) -> T
    ): T {
        requireBoundDatabase(database)
        return withCoordinatorLock {
            requireBoundDatabase(database)
            check(isActiveOwnedSession(session) && _importPhase.value == ImportPhase.PENDING) {
                "Pre-import safety read is unauthorized for session ${session.sessionId} in phase ${_importPhase.value}."
            }
            block(_dbGeneration.value)
        }
    }

    companion object {
        private val lock = Any()
        private val refQueue = ReferenceQueue<AppDatabase>()
        private val entries = mutableListOf<CoordinatorEntry>()

        private class CoordinatorEntry(
            referent: AppDatabase,
            val coordinator: DatabaseMutationCoordinator,
            queue: ReferenceQueue<AppDatabase>
        ) : WeakReference<AppDatabase>(referent, queue)

        fun forDatabase(database: AppDatabase): DatabaseMutationCoordinator = synchronized(lock) {
            pruneCollectedEntriesLocked()
            val existing = entries.firstOrNull { it.get() === database }
            if (existing != null) {
                return@synchronized existing.coordinator
            }
            val created = DatabaseMutationCoordinator(database)
            entries.add(CoordinatorEntry(database, created, refQueue))
            created
        }

        private fun pruneCollectedEntriesLocked() {
            while (true) {
                val collected = refQueue.poll() ?: break
                entries.removeAll { it === collected || it.get() == null }
            }
            entries.removeAll { it.get() == null }
        }

        @VisibleForTesting
        internal fun isDatabaseRegisteredForTests(database: AppDatabase): Boolean = synchronized(lock) {
            pruneCollectedEntriesLocked()
            entries.any { it.get() === database }
        }

        @VisibleForTesting
        internal fun pruneCollectedEntriesForTests() = synchronized(lock) {
            pruneCollectedEntriesLocked()
        }
    }
}

/**
 * Stateless public facade delegating directly to [DatabaseMutationCoordinator.Companion].
 * Guarantees a single [DatabaseMutationCoordinator] per exact [AppDatabase] instance (`===`)
 * without holding state or bypassing coordinator construction controls.
 */
object DatabaseCoordinatorRegistry {

    fun forDatabase(database: AppDatabase): DatabaseMutationCoordinator =
        DatabaseMutationCoordinator.forDatabase(database)

    @VisibleForTesting
    internal fun isDatabaseRegisteredForTests(database: AppDatabase): Boolean =
        DatabaseMutationCoordinator.isDatabaseRegisteredForTests(database)

    @VisibleForTesting
    internal fun pruneCollectedEntriesForTests() =
        DatabaseMutationCoordinator.pruneCollectedEntriesForTests()
}

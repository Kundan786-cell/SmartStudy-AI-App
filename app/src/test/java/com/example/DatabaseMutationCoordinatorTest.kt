package com.example

import android.app.Application
import android.content.Context
import android.database.sqlite.SQLiteTransactionListener
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.data.db.AppDatabase
import com.example.data.db.DatabaseCoordinatorRegistry
import com.example.data.db.DatabaseMutationCoordinator
import com.example.data.db.ImportBeginResult
import com.example.data.db.ImportPhase
import com.example.data.db.ImportSession
import com.example.data.db.MutationResult
import com.example.data.db.SnapshotReadResult
import com.example.data.model.SubjectEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.lang.ref.WeakReference
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = Application::class)
class DatabaseMutationCoordinatorTest {

    private lateinit var context: Context
    private val openDatabases = mutableListOf<AppDatabase>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        openDatabases.forEach { db ->
            runCatching { db.close() }
        }
        openDatabases.clear()
    }

    private class TransactionLifecycleHooks(
        val armed: AtomicBoolean = AtomicBoolean(true),
        val onBeforeSetTransactionSuccessful: (() -> Unit)? = null,
        val onAfterCommitEndTransaction: (() -> Unit)? = null,
        val onAfterOutermostEndTransaction: ((committed: Boolean) -> Unit)? = null
    )

    private class HookedOpenHelperFactory(
        private val hooks: TransactionLifecycleHooks
    ) : SupportSQLiteOpenHelper.Factory {
        private val delegateFactory = FrameworkSQLiteOpenHelperFactory()

        override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
            val delegateHelper = delegateFactory.create(configuration)
            return HookedOpenHelper(delegateHelper, hooks)
        }
    }

    private class HookedOpenHelper(
        private val delegate: SupportSQLiteOpenHelper,
        private val hooks: TransactionLifecycleHooks
    ) : SupportSQLiteOpenHelper by delegate {
        private val wrappedDatabases =
            Collections.synchronizedMap(IdentityHashMap<SupportSQLiteDatabase, SupportSQLiteDatabase>())

        override val writableDatabase: SupportSQLiteDatabase
            get() = wrap(delegate.writableDatabase)

        override val readableDatabase: SupportSQLiteDatabase
            get() = wrap(delegate.readableDatabase)

        private fun wrap(raw: SupportSQLiteDatabase): SupportSQLiteDatabase =
            wrappedDatabases.getOrPut(raw) { HookedSQLiteDatabase(raw, hooks) }
    }

    private class HookedSQLiteDatabase(
        private val delegate: SupportSQLiteDatabase,
        private val hooks: TransactionLifecycleHooks
    ) : SupportSQLiteDatabase by delegate {

        private val txSuccessfulStack = ArrayDeque<Boolean>()

        override fun beginTransaction() {
            delegate.beginTransaction()
            txSuccessfulStack.addLast(false)
        }

        override fun beginTransactionNonExclusive() {
            delegate.beginTransactionNonExclusive()
            txSuccessfulStack.addLast(false)
        }

        override fun beginTransactionReadOnly() {
            delegate.beginTransactionReadOnly()
            txSuccessfulStack.addLast(false)
        }

        override fun beginTransactionWithListener(transactionListener: SQLiteTransactionListener) {
            delegate.beginTransactionWithListener(transactionListener)
            txSuccessfulStack.addLast(false)
        }

        override fun beginTransactionWithListenerNonExclusive(transactionListener: SQLiteTransactionListener) {
            delegate.beginTransactionWithListenerNonExclusive(transactionListener)
            txSuccessfulStack.addLast(false)
        }

        override fun beginTransactionWithListenerReadOnly(transactionListener: SQLiteTransactionListener) {
            delegate.beginTransactionWithListenerReadOnly(transactionListener)
            txSuccessfulStack.addLast(false)
        }

        override fun setTransactionSuccessful() {
            if (txSuccessfulStack.size == 1 && hooks.armed.get()) {
                hooks.onBeforeSetTransactionSuccessful?.invoke()
            }
            if (txSuccessfulStack.isNotEmpty()) {
                txSuccessfulStack[txSuccessfulStack.lastIndex] = true
            }
            delegate.setTransactionSuccessful()
        }

        override fun endTransaction() {
            val isOutermost = txSuccessfulStack.size == 1
            val markedSuccessful = if (txSuccessfulStack.isNotEmpty()) txSuccessfulStack.removeLast() else false
            delegate.endTransaction()
            if (isOutermost && hooks.armed.get()) {
                if (markedSuccessful) {
                    hooks.onAfterCommitEndTransaction?.invoke()
                }
                hooks.onAfterOutermostEndTransaction?.invoke(markedSuccessful)
            }
        }
    }

    private fun createInMemoryDb(hooks: TransactionLifecycleHooks? = null): AppDatabase {
        val builder = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
        if (hooks != null) {
            builder.openHelperFactory(HookedOpenHelperFactory(hooks))
        }
        return builder.build().also { openDatabases.add(it) }
    }

    private fun sampleSubject(id: String, name: String) = SubjectEntity(
        id = id,
        name = name,
        colorHex = "#3B82F6",
        iconName = "science",
        totalChapters = 10,
        completedChapters = 4,
        priorityScore = 5
    )

    @Test
    @Config(sdk = [26])
    fun `coordinator is final with private constructor, private session, and stateless registry`() {
        val coordClass = DatabaseMutationCoordinator::class.java
        assertTrue(
            "DatabaseMutationCoordinator must be final so even same-package code cannot subclass it",
            Modifier.isFinal(coordClass.modifiers)
        )
        assertFalse(
            "DatabaseMutationCoordinator must not be abstract",
            Modifier.isAbstract(coordClass.modifiers)
        )
        assertTrue(
            "DatabaseMutationCoordinator must expose zero non-synthetic public constructors",
            coordClass.constructors.none { !it.isSynthetic }
        )
        assertTrue(
            "All non-synthetic constructors on DatabaseMutationCoordinator must be private",
            coordClass.declaredConstructors
                .filterNot { it.isSynthetic }
                .all { Modifier.isPrivate(it.modifiers) }
        )
        assertTrue(
            "Any synthetic constructor on DatabaseMutationCoordinator must only be Kotlin DefaultConstructorMarker",
            coordClass.declaredConstructors
                .filter { Modifier.isPublic(it.modifiers) }
                .all { ctor ->
                    ctor.isSynthetic &&
                        ctor.parameterTypes.size == 2 &&
                        ctor.parameterTypes[0] == AppDatabase::class.java &&
                        ctor.parameterTypes[1].name == "kotlin.jvm.internal.DefaultConstructorMarker"
                }
        )

        val db = createInMemoryDb()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        assertSame(DatabaseMutationCoordinator::class.java, coordinator::class.java)
        assertSame(coordinator, DatabaseMutationCoordinator.forDatabase(db))

        val sessionClass = ImportSession::class.java
        assertTrue(
            "ImportSession must be abstract/sealed",
            Modifier.isAbstract(sessionClass.modifiers)
        )
        assertTrue(
            "ImportSession must expose zero constructors",
            sessionClass.declaredConstructors.isEmpty()
        )

        val acquiredSession = runBlocking {
            val res = coordinator.beginImport() as ImportBeginResult.Acquired
            coordinator.endImportAfterFailureOrCancellation(res.session)
            res.session
        }
        assertTrue(
            "Concrete ImportSession implementation must be private to DatabaseMutationCoordinator",
            Modifier.isPrivate(acquiredSession::class.java.modifiers)
        )

        val registryFields = DatabaseCoordinatorRegistry::class.java.declaredFields
            .filterNot { field ->
                field.name == "INSTANCE" ||
                    field.isSynthetic ||
                    (field.name == "\$stable" &&
                        Modifier.isStatic(field.modifiers) &&
                        Modifier.isFinal(field.modifiers))
            }
        assertTrue(
            "DatabaseCoordinatorRegistry facade must remain stateless (found: ${registryFields.map { it.name }})",
            registryFields.isEmpty()
        )
    }

    @Test
    @Config(sdk = [26])
    fun `registry exposes no reset API and preserves live database entries across pruning`() {
        val registryMethods = DatabaseCoordinatorRegistry::class.java.declaredMethods
        val companionMethods = DatabaseMutationCoordinator.Companion::class.java.declaredMethods
        assertTrue(
            "Registry and Companion must not expose any clear or reset method",
            (registryMethods.toList() + companionMethods.toList()).none {
                it.name.contains("clear", ignoreCase = true) ||
                    it.name.contains("reset", ignoreCase = true)
            }
        )

        val liveDb = createInMemoryDb()
        val coordBefore = DatabaseCoordinatorRegistry.forDatabase(liveDb)
        assertTrue(DatabaseCoordinatorRegistry.isDatabaseRegisteredForTests(liveDb))

        DatabaseCoordinatorRegistry.pruneCollectedEntriesForTests()

        assertTrue(DatabaseCoordinatorRegistry.isDatabaseRegisteredForTests(liveDb))
        assertSame(coordBefore, DatabaseCoordinatorRegistry.forDatabase(liveDb))
    }

    @Test
    @Config(sdk = [26])
    fun `same live database returns exact same coordinator instance`() {
        val db = createInMemoryDb()
        val first = DatabaseCoordinatorRegistry.forDatabase(db)
        val second = DatabaseCoordinatorRegistry.forDatabase(db)
        val direct = DatabaseMutationCoordinator.forDatabase(db)

        assertSame(first, second)
        assertSame(first, direct)
        assertTrue(DatabaseCoordinatorRegistry.isDatabaseRegisteredForTests(db))
    }

    @Test
    @Config(sdk = [26])
    fun `different database instances receive different coordinators`() {
        val db1 = createInMemoryDb()
        val db2 = createInMemoryDb()

        val coord1 = DatabaseCoordinatorRegistry.forDatabase(db1)
        val coord2 = DatabaseCoordinatorRegistry.forDatabase(db2)

        assertNotSame(coord1, coord2)
        assertTrue(DatabaseCoordinatorRegistry.isDatabaseRegisteredForTests(db1))
        assertTrue(DatabaseCoordinatorRegistry.isDatabaseRegisteredForTests(db2))
    }

    @Test
    @Config(sdk = [26])
    fun `concurrent registry lookups do not create duplicate coordinators`() = runBlocking {
        val db = createInMemoryDb()
        val results = (1..32).map {
            async(Dispatchers.Default) {
                DatabaseCoordinatorRegistry.forDatabase(db)
            }
        }.awaitAll()

        val canonical = results.first()
        assertTrue(results.all { it === canonical })
        assertTrue(DatabaseCoordinatorRegistry.isDatabaseRegisteredForTests(db))
    }

    @Test
    @Config(sdk = [26])
    fun `coordinator rejects mismatched database before phase change, generation increment, or block execution`() =
        runBlocking {
            val dbA = createInMemoryDb()
            val dbB = createInMemoryDb()
            val coordA = DatabaseCoordinatorRegistry.forDatabase(dbA)
            val coordB = DatabaseCoordinatorRegistry.forDatabase(dbB)

            // Cross-database rejection while IDLE across non-import lock methods
            var executed = false
            assertTrue(
                runCatching {
                    coordA.withMutation(dbB, expectedGeneration = 0L) {
                        executed = true
                        "bad"
                    }
                }.exceptionOrNull() is IllegalArgumentException
            )
            assertTrue(
                runCatching {
                    coordA.withStartupSeed(dbB) {
                        executed = true
                        "bad"
                    }
                }.exceptionOrNull() is IllegalArgumentException
            )
            assertTrue(
                runCatching {
                    coordA.withNormalReadLock(dbB) {
                        executed = true
                        "bad"
                    }
                }.exceptionOrNull() is IllegalArgumentException
            )
            assertFalse(executed)
            assertEquals(ImportPhase.IDLE, coordA.importPhase.value)
            assertEquals(0L, coordA.dbGeneration.value)

            // Cross-database rejection while PENDING across safety-read and transaction activation
            val sessionA = (coordA.beginImport() as ImportBeginResult.Acquired).session
            assertEquals(ImportPhase.PENDING, coordA.importPhase.value)

            assertTrue(
                runCatching {
                    coordA.withPreImportSafetyReadLock(dbB, sessionA) {
                        executed = true
                        "bad"
                    }
                }.exceptionOrNull() is IllegalArgumentException
            )
            assertTrue(
                runCatching {
                    coordA.activateImportAndRunTransaction(dbB, sessionA) {
                        executed = true
                        dbB.subjectDao().insertAll(listOf(sampleSubject("bad", "Bad")))
                    }
                }.exceptionOrNull() is IllegalArgumentException
            )
            assertFalse("Transaction block must never run for mismatched database", executed)
            assertEquals("Phase must remain PENDING without transitioning to ACTIVE", ImportPhase.PENDING, coordA.importPhase.value)
            assertEquals(0L, coordA.dbGeneration.value)
            assertTrue(dbB.subjectDao().getAllSubjectsSync().isEmpty())

            // Clean up coordA and confirm coordB remains completely independent & functional on dbB
            coordA.endImportAfterFailureOrCancellation(sessionA)
            assertEquals(ImportPhase.IDLE, coordA.importPhase.value)

            val sessionB = (coordB.beginImport() as ImportBeginResult.Acquired).session
            coordB.activateImportAndRunTransaction(dbB, sessionB) {
                dbB.subjectDao().insertAll(listOf(sampleSubject("bio", "Biology")))
            }
            assertEquals(1L, coordB.dbGeneration.value)
            assertEquals(ImportPhase.IDLE, coordB.importPhase.value)
            assertEquals(1, dbB.subjectDao().getAllSubjectsSync().size)
            assertEquals(0L, coordA.dbGeneration.value)
            assertTrue(dbA.subjectDao().getAllSubjectsSync().isEmpty())
        }

    @Test
    @Config(sdk = [26])
    fun `AppDatabase and coordinator are collected and stale coordinator rejects operations`() = runBlocking {
        val liveDb = createInMemoryDb()
        val liveCoord = DatabaseCoordinatorRegistry.forDatabase(liveDb)

        val (dbRef, coordRef) = allocateAndReleaseDatabaseAndCoordinator()
        var bothCollected = false
        for (attempt in 1..60) {
            System.gc()
            System.runFinalization()
            DatabaseCoordinatorRegistry.pruneCollectedEntriesForTests()
            if (dbRef.get() == null && coordRef.get() == null) {
                bothCollected = true
                break
            }
            ByteArray(128 * 1024)
            Thread.sleep(25)
        }

        assertNull("AppDatabase must not be retained by registry or coordinator", dbRef.get())
        assertNull("Coordinator must be collected after AppDatabase entry is pruned", coordRef.get())
        assertTrue("Expected both AppDatabase and Coordinator weak refs to clear", bothCollected)

        // Separate scenario: hold strong ref to staleCoord while its AppDatabase is collected
        val (staleDbRef, staleCoord) = allocateDatabaseAndKeepCoordinator()
        var staleDbCollected = false
        for (attempt in 1..60) {
            System.gc()
            System.runFinalization()
            DatabaseCoordinatorRegistry.pruneCollectedEntriesForTests()
            if (staleDbRef.get() == null) {
                staleDbCollected = true
                break
            }
            ByteArray(128 * 1024)
            Thread.sleep(25)
        }
        assertNull("AppDatabase must be collected even when coordinator reference is still held", staleDbRef.get())
        assertTrue(staleDbCollected)

        assertTrue(
            runCatching { staleCoord.beginImport() }.exceptionOrNull() is IllegalStateException
        )
        assertTrue(
            runCatching { staleCoord.withMutation(liveDb, 0L) { "bad" } }.exceptionOrNull() is IllegalStateException
        )
        assertTrue(
            runCatching { staleCoord.withNormalReadLock(liveDb) { "bad" } }.exceptionOrNull() is IllegalStateException
        )

        // Live database remains unaffected
        assertTrue(DatabaseCoordinatorRegistry.isDatabaseRegisteredForTests(liveDb))
        assertSame(liveCoord, DatabaseCoordinatorRegistry.forDatabase(liveDb))
    }

    private fun allocateAndReleaseDatabaseAndCoordinator(): Pair<WeakReference<AppDatabase>, WeakReference<DatabaseMutationCoordinator>> {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val coord = DatabaseCoordinatorRegistry.forDatabase(db)
        assertTrue(DatabaseCoordinatorRegistry.isDatabaseRegisteredForTests(db))
        val dbRef = WeakReference(db)
        val coordRef = WeakReference(coord)
        db.close()
        return dbRef to coordRef
    }

    private fun allocateDatabaseAndKeepCoordinator(): Pair<WeakReference<AppDatabase>, DatabaseMutationCoordinator> {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        val coord = DatabaseCoordinatorRegistry.forDatabase(db)
        val dbRef = WeakReference(db)
        db.close()
        return dbRef to coord
    }

    @Test
    @Config(sdk = [26])
    fun `generation increments exactly once after successful commit`() = runBlocking {
        val db = createInMemoryDb()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)

        val generationHistory = Collections.synchronizedList(mutableListOf<Long>())
        val phaseHistory = Collections.synchronizedList(mutableListOf<ImportPhase>())
        val collectJob = launch(kotlinx.coroutines.Dispatchers.Unconfined) {
            launch { coordinator.dbGeneration.collect { generationHistory.add(it) } }
            launch { coordinator.importPhase.collect { phaseHistory.add(it) } }
        }

        val session = (coordinator.beginImport() as ImportBeginResult.Acquired).session
        var generationSeenInsideTx = -1L
        var phaseSeenInsideTx: ImportPhase? = null

        val result = coordinator.activateImportAndRunTransaction(db, session) {
            phaseSeenInsideTx = coordinator.importPhase.value
            generationSeenInsideTx = coordinator.dbGeneration.value
            db.subjectDao().insertAll(listOf(sampleSubject("phys", "Physics")))
            "committed"
        }
        collectJob.cancel()

        assertEquals("committed", result)
        assertEquals(ImportPhase.ACTIVE, phaseSeenInsideTx)
        assertEquals(0L, generationSeenInsideTx)
        assertEquals(listOf(0L, 1L), generationHistory)
        assertEquals(listOf(ImportPhase.IDLE, ImportPhase.PENDING, ImportPhase.ACTIVE, ImportPhase.IDLE), phaseHistory)
        assertEquals(1, db.subjectDao().getAllSubjectsSync().size)
    }

    @Test
    @Config(sdk = [26])
    fun `transaction exception rolls back Room writes and leaves generation unchanged`() = runBlocking {
        val db = createInMemoryDb()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        db.subjectDao().insertAll(listOf(sampleSubject("base", "Baseline")))

        val generationHistory = Collections.synchronizedList(mutableListOf<Long>())
        val collectJob = launch(kotlinx.coroutines.Dispatchers.Unconfined) {
            coordinator.dbGeneration.collect { generationHistory.add(it) }
        }

        val session = (coordinator.beginImport() as ImportBeginResult.Acquired).session
        val thrown = runCatching {
            coordinator.activateImportAndRunTransaction(db, session) {
                db.subjectDao().insertAll(listOf(sampleSubject("chem", "Chemistry")))
                error("Simulated import constraint failure")
            }
        }.exceptionOrNull()
        collectJob.cancel()

        assertTrue(thrown is IllegalStateException)
        assertEquals(listOf(0L), generationHistory)
        assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
        assertEquals(listOf("base"), db.subjectDao().getAllSubjectsSync().map { it.id })
    }

    @Test
    @Config(sdk = [26])
    fun `cancellation before commit handoff rolls back SQLite and leaves generation unchanged`() = runBlocking {
        val db = createInMemoryDb()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        db.subjectDao().insertAll(listOf(sampleSubject("base", "Baseline")))

        val prepEntered = CompletableDeferred<Unit>()
        val pendingJob = launch(Dispatchers.Default) {
            val session = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            var succeeded = false
            try {
                prepEntered.complete(Unit)
                CompletableDeferred<Unit>().await()
                succeeded = true
            } finally {
                if (!succeeded) {
                    coordinator.endImportAfterFailureOrCancellation(session)
                }
            }
        }
        prepEntered.await()
        assertEquals(ImportPhase.PENDING, coordinator.importPhase.value)
        pendingJob.cancelAndJoin()
        assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)

        val txEntered = CompletableDeferred<Unit>()
        val activeJob = launch(Dispatchers.Default) {
            val session = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            var succeeded = false
            try {
                coordinator.activateImportAndRunTransaction(db, session) {
                    db.subjectDao().insertAll(listOf(sampleSubject("math", "Mathematics")))
                    txEntered.complete(Unit)
                    CompletableDeferred<Unit>().await()
                }
                succeeded = true
            } finally {
                if (!succeeded) {
                    coordinator.endImportAfterFailureOrCancellation(session)
                }
            }
        }
        txEntered.await()
        assertEquals(ImportPhase.ACTIVE, coordinator.importPhase.value)
        activeJob.cancelAndJoin()

        assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
        assertEquals(0L, coordinator.dbGeneration.value)
        assertEquals(listOf("base"), db.subjectDao().getAllSubjectsSync().map { it.id })
    }

    @Test
    @Config(sdk = [26])
    fun `cancellation immediately before handoff triggers Job complete false and rolls back transaction`() =
        runBlocking {
            val commitReached = AtomicBoolean(false)
            lateinit var hooks: TransactionLifecycleHooks
            hooks = TransactionLifecycleHooks(
                armed = AtomicBoolean(false),
                onAfterCommitEndTransaction = { commitReached.set(true) },
                onAfterOutermostEndTransaction = {
                    // Disarm immediately when the import transaction exits SQLite so Room's
                    // async InvalidationTracker housekeeping cannot fire after rollback.
                    hooks.armed.set(false)
                }
            )
            val db = createInMemoryDb(hooks)
            val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
            db.subjectDao().insertAll(listOf(sampleSubject("base", "Baseline")))

            // Verify JobImpl state-machine semantics directly:
            // 1. Cancelled before complete() -> complete() returns false
            val parentCancelledBefore = Job()
            val child1 = Job(parent = parentCancelledBefore)
            parentCancelledBefore.cancel()
            assertFalse(child1.complete())
            assertTrue(child1.isCancelled)

            // 2. Finishing(isCancelling = true) with an active sub-child -> complete() can return true while isCancelled == true
            val parentFinishingCancel = Job()
            val child2 = Job(parent = parentFinishingCancel)
            val grandchild = Job(parent = child2)
            parentFinishingCancel.cancel()
            assertTrue(child2.isCancelled)
            grandchild.complete()
            // Regardless of complete() boolean, guarded handoff (!complete() || !isCompleted || isCancelled) rejects it:
            val completedCleanly = child2.complete() && child2.isCompleted && !child2.isCancelled
            assertFalse(completedCleanly)

            // Deterministic cancellation injection at the exact handoff boundary inside Room transaction
            val generationHistory = Collections.synchronizedList(mutableListOf<Long>())
            val collectJob = launch(kotlinx.coroutines.Dispatchers.Unconfined) {
                coordinator.dbGeneration.collect { generationHistory.add(it) }
            }

            lateinit var jobRef: Job
            val thrown = CompletableDeferred<Throwable?>()
            val session = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            jobRef = launch(Dispatchers.Default, start = CoroutineStart.LAZY) {
                try {
                    coordinator.activateImportAndRunTransactionWithHandoffHookForTests(
                        database = db,
                        session = session,
                        beforeCommitHandoff = {
                            // Arm while inside the active SQLite transaction lock right before commit handoff.
                            hooks.armed.set(true)
                            jobRef.cancel()
                        }
                    ) {
                        db.subjectDao().insertAll(listOf(sampleSubject("new_subj", "New Subject")))
                    }
                    thrown.complete(null)
                } catch (t: Throwable) {
                    thrown.complete(t)
                } finally {
                    coordinator.endImportAfterFailureOrCancellation(session)
                }
            }
            jobRef.start()
            jobRef.join()
            hooks.armed.set(false)
            collectJob.cancel()

            assertTrue(
                "Cancellation at handoff must abort with CancellationException",
                thrown.await() is CancellationException
            )
            assertFalse("SQLite commit must never occur when handoff sees cancellation", commitReached.get())
            assertEquals(listOf(0L), generationHistory)
            assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
            assertEquals(listOf("base"), db.subjectDao().getAllSubjectsSync().map { it.id })
        }

    @Test
    @Config(sdk = [26])
    fun `successful handoff wins over cancellation before SQLite commit and finalizes generation atomically`() =
        runBlocking {
            lateinit var jobRef: Job
            val preCommitCancelFired = AtomicInteger(0)
            val phaseObservedAtPostCommit = CompletableDeferred<Pair<ImportPhase, Long>>()
            lateinit var hooks: TransactionLifecycleHooks
            hooks = TransactionLifecycleHooks(
                armed = AtomicBoolean(false),
                onBeforeSetTransactionSuccessful = {
                    preCommitCancelFired.incrementAndGet()
                    jobRef.cancel()
                },
                onAfterCommitEndTransaction = {
                    // Disarm immediately after the import transaction's commit so async InvalidationTracker
                    // housekeeping transactions do not re-trigger the hook.
                    hooks.armed.set(false)
                    // Immediately after SQLite commits, phase MUST still be ACTIVE (never IDLE with stale gen)
                    phaseObservedAtPostCommit.complete(
                        coordinatorPhaseSnapshot(openDatabases.last())
                    )
                }
            )
            val db = createInMemoryDb(hooks)
            val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)

            val generationHistory = Collections.synchronizedList(mutableListOf<Long>())
            val collectJob = launch(kotlinx.coroutines.Dispatchers.Unconfined) {
                coordinator.dbGeneration.collect { generationHistory.add(it) }
            }

            val session = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            val result = CompletableDeferred<Result<String>>()
            hooks.armed.set(true)
            jobRef = launch(Dispatchers.Default, start = CoroutineStart.LAZY) {
                val res = runCatching {
                    coordinator.activateImportAndRunTransaction(db, session) {
                        db.subjectDao().insertAll(listOf(sampleSubject("chem", "Chemistry")))
                        "committed-ok"
                    }
                }
                coordinator.endImportAfterFailureOrCancellation(session)
                result.complete(res)
            }
            jobRef.start()
            jobRef.join()
            hooks.armed.set(false)
            collectJob.cancel()

            assertEquals(1, preCommitCancelFired.get())
            assertEquals(ImportPhase.ACTIVE to 0L, phaseObservedAtPostCommit.await())
            assertEquals("committed-ok", result.await().getOrThrow())
            assertEquals(listOf(0L, 1L), generationHistory)
            assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
            assertEquals(listOf("chem"), db.subjectDao().getAllSubjectsSync().map { it.id })
        }

    @Test
    @Config(sdk = [26])
    fun `cancellation after SQLite commit cannot leave committed data with stale generation or let mutation sneak in`() =
        runBlocking {
            lateinit var jobRef: Job
            val txEntered = CompletableDeferred<Unit>()
            val allowBlockReturn = CompletableDeferred<Unit>()
            val postCommitObserved = CompletableDeferred<Triple<ImportPhase, Long, Boolean>>()
            lateinit var queuedMutation: kotlinx.coroutines.Deferred<MutationResult<String>>
            lateinit var hooks: TransactionLifecycleHooks
            hooks = TransactionLifecycleHooks(
                armed = AtomicBoolean(true),
                onAfterCommitEndTransaction = {
                    hooks.armed.set(false)
                    // Cancel caller right at Room's Boundary A/B return window after SQLite COMMIT
                    jobRef.cancel()
                    val coordinator = DatabaseCoordinatorRegistry.forDatabase(openDatabases.last())
                    postCommitObserved.complete(
                        Triple(
                            coordinator.importPhase.value,
                            coordinator.dbGeneration.value,
                            queuedMutation.isCompleted
                        )
                    )
                }
            )
            val db = createInMemoryDb(hooks)
            val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)

            val observedStates = Collections.synchronizedList(mutableListOf<Pair<ImportPhase, Long>>())
            val stateMonitor = launch(kotlinx.coroutines.Dispatchers.Unconfined) {
                coordinator.importPhase.collect { phase ->
                    observedStates.add(phase to coordinator.dbGeneration.value)
                }
            }

            val session = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            jobRef = launch(Dispatchers.Default, start = CoroutineStart.LAZY) {
                try {
                    coordinator.activateImportAndRunTransaction(db, session) {
                        db.subjectDao().insertAll(listOf(sampleSubject("eng", "English")))
                        txEntered.complete(Unit)
                        allowBlockReturn.await()
                    }
                } finally {
                    coordinator.endImportAfterFailureOrCancellation(session)
                }
            }
            jobRef.start()

            txEntered.await()
            var mutationExecuted = false
            queuedMutation = async(Dispatchers.Default) {
                coordinator.withMutation(db, expectedGeneration = 0L) {
                    mutationExecuted = true
                    "stale-write"
                }
            }

            allowBlockReturn.complete(Unit)
            jobRef.join()
            stateMonitor.cancel()

            val (phaseAtCommit, genAtCommit, mutationCompletedAtCommit) = postCommitObserved.await()
            assertEquals(ImportPhase.ACTIVE, phaseAtCommit)
            assertEquals(0L, genAtCommit)
            assertFalse("Mutation must still be blocked by mutex at SQLite commit point", mutationCompletedAtCommit)

            assertEquals(
                MutationResult.Rejected.StaleGeneration(expected = 0L, actual = 1L),
                queuedMutation.await()
            )
            assertFalse("Queued stale mutation must not execute after import commit", mutationExecuted)
            assertEquals(1L, coordinator.dbGeneration.value)
            assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
            assertEquals(listOf("eng"), db.subjectDao().getAllSubjectsSync().map { it.id })
            assertTrue(
                "Phase must transition IDLE only after generation reaches 1L",
                observedStates.last() == (ImportPhase.IDLE to 1L)
            )
        }

    private fun coordinatorPhaseSnapshot(db: AppDatabase): Pair<ImportPhase, Long> {
        val c = DatabaseCoordinatorRegistry.forDatabase(db)
        return c.importPhase.value to c.dbGeneration.value
    }

    @Test
    @Config(sdk = [26])
    fun `PENDING and ACTIVE cleanup restores IDLE and rejects subsequent wrong-session calls`() = runBlocking {
        val db = createInMemoryDb()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)

        val session1 = (coordinator.beginImport() as ImportBeginResult.Acquired).session
        assertEquals(ImportPhase.PENDING, coordinator.importPhase.value)

        coordinator.endImportAfterFailureOrCancellation(session1)
        assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
        assertEquals(0L, coordinator.dbGeneration.value)

        // Cleanup is idempotent and cannot re-activate session1
        coordinator.endImportAfterFailureOrCancellation(session1)
        val activateOld = runCatching {
            coordinator.activateImportAndRunTransaction(db, session1) { }
        }.exceptionOrNull()
        assertTrue(activateOld is IllegalStateException)

        // Cleanup after ACTIVE failure allows starting a fresh session
        val session2 = (coordinator.beginImport() as ImportBeginResult.Acquired).session
        runCatching {
            coordinator.activateImportAndRunTransaction(db, session2) {
                throw RuntimeException("Boom during ACTIVE")
            }
        }
        assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
        assertEquals(0L, coordinator.dbGeneration.value)

        coordinator.endImportAfterFailureOrCancellation(session2)
        val session3 = (coordinator.beginImport() as ImportBeginResult.Acquired).session
        coordinator.endImportAfterFailureOrCancellation(session3)
        assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
    }

    @Test
    @Config(sdk = [26])
    fun `expired, foreign, and forged ImportSession instances reject unauthorized operations`() = runBlocking {
        val db1 = createInMemoryDb()
        val db2 = createInMemoryDb()
        val coord1 = DatabaseCoordinatorRegistry.forDatabase(db1)
        val coord2 = DatabaseCoordinatorRegistry.forDatabase(db2)

        val expiredSession1 = (coord1.beginImport() as ImportBeginResult.Acquired).session
        coord1.endImportAfterFailureOrCancellation(expiredSession1)

        val activeSession2 = (coord1.beginImport() as ImportBeginResult.Acquired).session
        val foreignSession = (coord2.beginImport() as ImportBeginResult.Acquired).session
        assertEquals(1L, foreignSession.sessionId)
        assertEquals(1L, expiredSession1.sessionId)

        assertEquals(ImportBeginResult.RejectedAlreadyInProgress(ImportPhase.PENDING), coord1.beginImport())

        // Expired and foreign sessions cannot reset coord1's PENDING session2
        coord1.endImportAfterFailureOrCancellation(expiredSession1)
        coord1.endImportAfterFailureOrCancellation(foreignSession)
        assertEquals(ImportPhase.PENDING, coord1.importPhase.value)

        // Expired and foreign sessions cannot authorize safety read or transaction on coord1
        assertTrue(
            runCatching { coord1.withPreImportSafetyReadLock(db1, expiredSession1) { "bad" } }
                .exceptionOrNull() is IllegalStateException
        )
        assertTrue(
            runCatching { coord1.withPreImportSafetyReadLock(db1, foreignSession) { "bad" } }
                .exceptionOrNull() is IllegalStateException
        )
        assertTrue(
            runCatching { coord1.activateImportAndRunTransaction(db1, expiredSession1) { } }
                .exceptionOrNull() is IllegalStateException
        )
        assertTrue(
            runCatching { coord1.activateImportAndRunTransaction(db1, foreignSession) { } }
                .exceptionOrNull() is IllegalStateException
        )

        // Matching numeric sessionId from foreign coordinator is still rejected by referential/token identity
        coord2.endImportAfterFailureOrCancellation(foreignSession)
        val foreignSessionId2 = (coord2.beginImport() as ImportBeginResult.Acquired).session
        assertEquals(activeSession2.sessionId, foreignSessionId2.sessionId)
        coord1.endImportAfterFailureOrCancellation(foreignSessionId2)
        assertEquals(ImportPhase.PENDING, coord1.importPhase.value)
        assertTrue(
            runCatching { coord1.withPreImportSafetyReadLock(db1, foreignSessionId2) { "bad" } }
                .exceptionOrNull() is IllegalStateException
        )

        coord1.endImportAfterFailureOrCancellation(activeSession2)
        coord2.endImportAfterFailureOrCancellation(foreignSessionId2)
        assertEquals(ImportPhase.IDLE, coord1.importPhase.value)
        assertEquals(ImportPhase.IDLE, coord2.importPhase.value)
    }

    @Test
    @Config(sdk = [26])
    fun `mutations, startup seed, normal reads, and pre-import safety reads enforce locking and generation`() =
        runBlocking {
            val db = createInMemoryDb()
            val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)

            assertEquals(
                MutationResult.Success("ok-0", 0L),
                coordinator.withMutation(db, expectedGeneration = 0L) { gen -> "ok-$gen" }
            )
            assertEquals(
                MutationResult.Success("seed-0", 0L),
                coordinator.withStartupSeed(db) { gen -> "seed-$gen" }
            )
            assertEquals(
                SnapshotReadResult.Available("snapshot-0", 0L),
                coordinator.withNormalReadLock(db) { gen -> "snapshot-$gen" }
            )
            assertEquals(
                MutationResult.Rejected.StaleGeneration(expected = 1L, actual = 0L),
                coordinator.withMutation(db, expectedGeneration = 1L) { "nope" }
            )

            val session = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            assertEquals(
                MutationResult.Rejected.ImportInProgress(ImportPhase.PENDING),
                coordinator.withMutation(db, expectedGeneration = 0L) { "nope" }
            )
            assertEquals(
                MutationResult.Rejected.ImportInProgress(ImportPhase.PENDING),
                coordinator.withStartupSeed(db) { "nope" }
            )
            assertEquals(
                SnapshotReadResult.SuppressedImportInProgress(ImportPhase.PENDING),
                coordinator.withNormalReadLock(db) { "nope" }
            )
            assertEquals(
                "safety-gen-0",
                coordinator.withPreImportSafetyReadLock(db, session) { gen -> "safety-gen-$gen" }
            )

            val enteredTx = CompletableDeferred<Unit>()
            val allowTxCommit = CompletableDeferred<Unit>()
            val importJob = launch(Dispatchers.Default) {
                coordinator.activateImportAndRunTransaction(db, session) {
                    enteredTx.complete(Unit)
                    allowTxCommit.await()
                }
            }
            enteredTx.await()
            assertEquals(ImportPhase.ACTIVE, coordinator.importPhase.value)

            val queuedMutation = async(Dispatchers.Default) {
                coordinator.withMutation(db, expectedGeneration = 0L) { "stale-write" }
            }
            allowTxCommit.complete(Unit)
            importJob.join()

            assertEquals(
                MutationResult.Rejected.StaleGeneration(expected = 0L, actual = 1L),
                queuedMutation.await()
            )
            assertEquals(
                MutationResult.Success("ok-1", 1L),
                coordinator.withMutation(db, expectedGeneration = 1L) { "ok-1" }
            )
            assertTrue(
                runCatching { coordinator.withPreImportSafetyReadLock(db, session) { "nope" } }
                    .exceptionOrNull() is IllegalStateException
            )
        }

    @Test
    @Config(sdk = [26])
    fun `importStateRevision starts at zero and increments across beginImport, PENDING cleanup, ACTIVE rollback, and cancellation`() =
        runBlocking {
            val db = createInMemoryDb()
            val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)

            assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
            assertEquals(0L, coordinator.importStateRevision.value)
            assertEquals(0L, coordinator.dbGeneration.value)

            // Normal writes do not change importStateRevision
            assertEquals(
                MutationResult.Success("ok", 0L),
                coordinator.withMutation(db, expectedGeneration = 0L) { "ok" }
            )
            assertEquals(0L, coordinator.importStateRevision.value)

            // 1. IDLE -> PENDING increments revision, rejected beginImport does not
            val session1 = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            assertEquals(ImportPhase.PENDING, coordinator.importPhase.value)
            assertEquals(1L, coordinator.importStateRevision.value)
            assertEquals(0L, coordinator.dbGeneration.value)

            assertEquals(ImportBeginResult.RejectedAlreadyInProgress(ImportPhase.PENDING), coordinator.beginImport())
            assertEquals(1L, coordinator.importStateRevision.value)

            // 2. PENDING -> IDLE cleanup increments revision without changing dbGeneration
            coordinator.endImportAfterFailureOrCancellation(session1)
            assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
            assertEquals(2L, coordinator.importStateRevision.value)
            assertEquals(0L, coordinator.dbGeneration.value)

            // 3. PENDING -> ACTIVE -> IDLE rollback on exception increments revision at each transition
            val session2 = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            assertEquals(3L, coordinator.importStateRevision.value)

            var phaseInsideTx: ImportPhase? = null
            var revInsideTx = -1L
            val rollbackError = runCatching {
                coordinator.activateImportAndRunTransaction(db, session2) {
                    phaseInsideTx = coordinator.importPhase.value
                    revInsideTx = coordinator.importStateRevision.value
                    db.subjectDao().insertAll(listOf(sampleSubject("tmp", "Temp")))
                    error("rollback")
                }
            }.exceptionOrNull()

            assertTrue(rollbackError is IllegalStateException)
            assertEquals(ImportPhase.ACTIVE, phaseInsideTx)
            assertEquals(4L, revInsideTx)
            assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
            assertEquals(5L, coordinator.importStateRevision.value)
            assertEquals(0L, coordinator.dbGeneration.value)

            // 4. ACTIVE cancellation before commit handoff increments revision on transition back to IDLE
            val session3 = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            assertEquals(6L, coordinator.importStateRevision.value)

            val txEntered = CompletableDeferred<Unit>()
            val activeJob = launch(Dispatchers.Default) {
                try {
                    coordinator.activateImportAndRunTransaction(db, session3) {
                        txEntered.complete(Unit)
                        CompletableDeferred<Unit>().await()
                    }
                } finally {
                    coordinator.endImportAfterFailureOrCancellation(session3)
                }
            }
            txEntered.await()
            assertEquals(ImportPhase.ACTIVE, coordinator.importPhase.value)
            assertEquals(7L, coordinator.importStateRevision.value)

            activeJob.cancelAndJoin()
            assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
            assertEquals(8L, coordinator.importStateRevision.value)
            assertEquals(0L, coordinator.dbGeneration.value)
        }

    @Test
    @Config(sdk = [26])
    fun `successful ACTIVE commit increments revision and generation once and idempotent or stale cleanups are no-ops`() =
        runBlocking {
            val db1 = createInMemoryDb()
            val db2 = createInMemoryDb()
            val coord1 = DatabaseCoordinatorRegistry.forDatabase(db1)
            val coord2 = DatabaseCoordinatorRegistry.forDatabase(db2)

            val revisionSnapshots = Collections.synchronizedList(mutableListOf<Triple<Long, ImportPhase, Long>>())
            val collectJob = launch(Dispatchers.Unconfined) {
                coord1.importStateRevision.collect { rev ->
                    revisionSnapshots.add(
                        Triple(rev, coord1.importPhase.value, coord1.dbGeneration.value)
                    )
                }
            }

            val session1 = (coord1.beginImport() as ImportBeginResult.Acquired).session
            val foreignSession = (coord2.beginImport() as ImportBeginResult.Acquired).session

            // Stale / foreign cleanup and cross-DB rejection while PENDING must not increment revision
            coord1.endImportAfterFailureOrCancellation(foreignSession)
            runCatching { coord1.activateImportAndRunTransaction(db2, session1) { } }
            assertEquals(1L, coord1.importStateRevision.value)
            assertEquals(ImportPhase.PENDING, coord1.importPhase.value)

            try {
                coord1.activateImportAndRunTransaction(db1, session1) {
                    assertEquals(ImportPhase.ACTIVE, coord1.importPhase.value)
                    assertEquals(2L, coord1.importStateRevision.value)
                    assertEquals(0L, coord1.dbGeneration.value)
                    db1.subjectDao().insertAll(listOf(sampleSubject("bio", "Biology")))
                }
            } finally {
                // Redundant post-commit cleanup must not increment revision again
                coord1.endImportAfterFailureOrCancellation(session1)
            }
            collectJob.cancel()

            assertEquals(ImportPhase.IDLE, coord1.importPhase.value)
            assertEquals(3L, coord1.importStateRevision.value)
            assertEquals(1L, coord1.dbGeneration.value)
            assertEquals(
                listOf(
                    Triple(0L, ImportPhase.IDLE, 0L),
                    Triple(1L, ImportPhase.PENDING, 0L),
                    Triple(2L, ImportPhase.ACTIVE, 0L),
                    Triple(3L, ImportPhase.IDLE, 1L)
                ),
                revisionSnapshots
            )

            // Idempotent / expired session cleanup while IDLE is a no-op
            coord1.endImportAfterFailureOrCancellation(session1)
            coord1.endImportAfterFailureOrCancellation(foreignSession)
            assertEquals(3L, coord1.importStateRevision.value)
            assertEquals(1L, coord1.dbGeneration.value)

            // Subsequent session remains strictly monotonic across another commit
            val session2 = (coord1.beginImport() as ImportBeginResult.Acquired).session
            assertEquals(4L, coord1.importStateRevision.value)
            coord1.activateImportAndRunTransaction(db1, session2) {
                assertEquals(5L, coord1.importStateRevision.value)
            }
            assertEquals(6L, coord1.importStateRevision.value)
            assertEquals(2L, coord1.dbGeneration.value)

            coord2.endImportAfterFailureOrCancellation(foreignSession)
        }

    @Test
    @Config(sdk = [26])
    fun `conflated combined observer never misses final IDLE state after rapid failed or cancelled import`() =
        runBlocking {
            val db = createInMemoryDb()
            val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)

            val dispatcher = StandardTestDispatcher()
            val observed = mutableListOf<Triple<ImportPhase, Long, Long>>()
            val observerJob = launch(dispatcher) {
                combine(
                    coordinator.importPhase,
                    coordinator.importStateRevision,
                    coordinator.dbGeneration
                ) { phase, rev, gen ->
                    Triple(phase, rev, gen)
                }.distinctUntilChanged().collect { state ->
                    observed.add(state)
                }
            }

            // Deliver initial (IDLE, rev=0, gen=0)
            dispatcher.scheduler.runCurrent()
            assertEquals(listOf(Triple(ImportPhase.IDLE, 0L, 0L)), observed)

            // Perform rapid PENDING -> ACTIVE -> IDLE failure without dispatching observer in between
            val session1 = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            runCatching {
                coordinator.activateImportAndRunTransaction(db, session1) {
                    throw RuntimeException("abort")
                }
            }
            assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
            assertEquals(0L, coordinator.dbGeneration.value)

            // Even with intermediate PENDING/ACTIVE conflated, final IDLE still triggers due to revision increment
            dispatcher.scheduler.runCurrent()
            assertEquals(
                listOf(
                    Triple(ImportPhase.IDLE, 0L, 0L),
                    Triple(ImportPhase.IDLE, 3L, 0L)
                ),
                observed
            )

            // Also verify rapid IDLE -> PENDING -> IDLE conflation
            val session2 = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            coordinator.endImportAfterFailureOrCancellation(session2)
            dispatcher.scheduler.runCurrent()
            assertEquals(
                listOf(
                    Triple(ImportPhase.IDLE, 0L, 0L),
                    Triple(ImportPhase.IDLE, 3L, 0L),
                    Triple(ImportPhase.IDLE, 5L, 0L)
                ),
                observed
            )

            observerJob.cancel()
            dispatcher.scheduler.advanceUntilIdle()
        }

    @Test
    @Config(sdk = [26])
    fun `beginImport rejects immediately with ACTIVE while first import transaction remains paused`() =
        runBlocking {
            val db = createInMemoryDb()
            val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
            db.subjectDao().insertAll(listOf(sampleSubject("base", "Baseline")))

            val session1 = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            assertEquals(ImportPhase.PENDING, coordinator.importPhase.value)
            assertEquals(
                ImportBeginResult.RejectedAlreadyInProgress(ImportPhase.PENDING),
                coordinator.beginImport()
            )
            val revAfterPending = coordinator.importStateRevision.value

            val txEntered = CompletableDeferred<Unit>()
            val allowTxCommit = CompletableDeferred<Unit>()
            val firstImport = async(Dispatchers.Default) {
                coordinator.activateImportAndRunTransaction(db, session1) {
                    db.subjectDao().insertAll(listOf(sampleSubject("chem", "Chemistry")))
                    txEntered.complete(Unit)
                    allowTxCommit.await()
                    "committed"
                }
            }

            try {
                withTimeout(5_000L) { txEntered.await() }
                assertEquals(ImportPhase.ACTIVE, coordinator.importPhase.value)
                val revWhileActive = coordinator.importStateRevision.value
                assertTrue(revWhileActive > revAfterPending)

                // Must return immediately with ACTIVE without waiting on allowTxCommit
                val rejectedDuringActive = withTimeout(5_000L) {
                    coordinator.beginImport()
                }
                assertEquals(
                    ImportBeginResult.RejectedAlreadyInProgress(ImportPhase.ACTIVE),
                    rejectedDuringActive
                )
                assertEquals(ImportPhase.ACTIVE, coordinator.importPhase.value)
                assertEquals(revWhileActive, coordinator.importStateRevision.value)
                assertEquals(0L, coordinator.dbGeneration.value)
            } finally {
                allowTxCommit.complete(Unit)
            }

            assertEquals("committed", withTimeout(5_000L) { firstImport.await() })
            assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
            assertEquals(1L, coordinator.dbGeneration.value)
            assertEquals(listOf("base", "chem"), db.subjectDao().getAllSubjectsSync().map { it.id })

            val session2 = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            coordinator.endImportAfterFailureOrCancellation(session2)
            assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
        }

    @Test
    @Config(sdk = [26])
    fun `beginImport waits safely while IDLE mutation holds mutex and acquires only after mutation completes`() =
        runBlocking {
            val db = createInMemoryDb()
            val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
            val dispatcher = StandardTestDispatcher()

            val mutationEntered = CompletableDeferred<Unit>()
            val allowMutationFinish = CompletableDeferred<Unit>()
            var phaseInsideMutation: ImportPhase? = null

            val mutationJob = async(Dispatchers.Default) {
                coordinator.withMutation(db, expectedGeneration = 0L) {
                    mutationEntered.complete(Unit)
                    allowMutationFinish.await()
                    phaseInsideMutation = coordinator.importPhase.value
                    db.subjectDao().insertAll(listOf(sampleSubject("phy", "Physics")))
                    "mutated"
                }
            }

            val beginImportJob = try {
                withTimeout(5_000L) { mutationEntered.await() }
                assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)

                async(dispatcher) {
                    coordinator.beginImport()
                }.also { job ->
                    dispatcher.scheduler.runCurrent()
                    assertFalse("beginImport must wait while IDLE mutation holds mutex", job.isCompleted)
                    assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
                }
            } finally {
                allowMutationFinish.complete(Unit)
            }

            assertEquals(MutationResult.Success("mutated", 0L), withTimeout(5_000L) { mutationJob.await() })
            assertEquals(ImportPhase.IDLE, phaseInsideMutation)

            dispatcher.scheduler.advanceUntilIdle()
            val beginResult = withTimeout(5_000L) { beginImportJob.await() }
            assertTrue("Expected Acquired after mutation release, got $beginResult", beginResult is ImportBeginResult.Acquired)
            assertEquals(ImportPhase.PENDING, coordinator.importPhase.value)
            assertEquals(listOf("phy"), db.subjectDao().getAllSubjectsSync().map { it.id })

            coordinator.endImportAfterFailureOrCancellation((beginResult as ImportBeginResult.Acquired).session)
            assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
        }

    @Test
    @Config(sdk = [26])
    fun `concurrent beginImport callers under contention yield exactly one session`() =
        runBlocking {
            val db = createInMemoryDb()
            val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
            val dispatcher = StandardTestDispatcher()

            val seedEntered = CompletableDeferred<Unit>()
            val allowSeedFinish = CompletableDeferred<Unit>()

            val seedJob = async(dispatcher) {
                coordinator.withStartupSeed(db) {
                    seedEntered.complete(Unit)
                    allowSeedFinish.await()
                    "seeded"
                }
            }
            dispatcher.scheduler.runCurrent()
            assertTrue(seedEntered.isCompleted)

            val contenders = (1..8).map {
                async(dispatcher) {
                    coordinator.beginImport()
                }
            }
            dispatcher.scheduler.runCurrent()
            assertTrue(contenders.none { it.isCompleted })

            allowSeedFinish.complete(Unit)
            dispatcher.scheduler.advanceUntilIdle()

            assertEquals(MutationResult.Success("seeded", 0L), seedJob.await())
            val results = contenders.awaitAll()
            val acquired = results.filterIsInstance<ImportBeginResult.Acquired>()
            val rejected = results.filterIsInstance<ImportBeginResult.RejectedAlreadyInProgress>()

            assertEquals(1, acquired.size)
            assertEquals(7, rejected.size)
            assertTrue(rejected.all { it.currentPhase == ImportPhase.PENDING })
            assertEquals(ImportPhase.PENDING, coordinator.importPhase.value)
            assertEquals(1L, coordinator.importStateRevision.value)

            coordinator.endImportAfterFailureOrCancellation(acquired.single().session)
            assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
        }

    @Test
    @Config(sdk = [26])
    fun `cancelling beginImport waiter and ACTIVE import preserves lock release and recoverability`() =
        runBlocking {
            val db = createInMemoryDb()
            val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
            val dispatcher = StandardTestDispatcher()

            // 1. Cancel a beginImport() caller waiting behind an IDLE mutation
            val mutationEntered = CompletableDeferred<Unit>()
            val allowMutationFinish = CompletableDeferred<Unit>()
            val mutationJob = async(dispatcher) {
                coordinator.withMutation(db, expectedGeneration = 0L) {
                    mutationEntered.complete(Unit)
                    allowMutationFinish.await()
                    "ok"
                }
            }
            try {
                dispatcher.scheduler.runCurrent()
                assertTrue(mutationEntered.isCompleted)

                val waitingBegin = async(dispatcher) {
                    coordinator.beginImport()
                }
                dispatcher.scheduler.runCurrent()
                assertFalse(waitingBegin.isCompleted)

                waitingBegin.cancel()
                dispatcher.scheduler.runCurrent()
                withTimeout(5_000L) { waitingBegin.join() }
                assertTrue(waitingBegin.isCancelled)
                assertTrue(waitingBegin.isCompleted)
            } finally {
                allowMutationFinish.complete(Unit)
            }
            dispatcher.scheduler.advanceUntilIdle()

            assertEquals(MutationResult.Success("ok", 0L), withTimeout(5_000L) { mutationJob.await() })
            assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
            assertEquals(0L, coordinator.importStateRevision.value)

            // 2. Reject concurrently during ACTIVE, cancel ACTIVE import, and recover cleanly
            val session1 = (withTimeout(5_000L) {
                coordinator.beginImport()
            } as ImportBeginResult.Acquired).session
            val activeEntered = CompletableDeferred<Unit>()
            val activeJob = launch(Dispatchers.Default) {
                try {
                    coordinator.activateImportAndRunTransaction(db, session1) {
                        db.subjectDao().insertAll(listOf(sampleSubject("tmp", "Temporary")))
                        activeEntered.complete(Unit)
                        CompletableDeferred<Unit>().await()
                    }
                } finally {
                    coordinator.endImportAfterFailureOrCancellation(session1)
                }
            }

            withTimeout(5_000L) { activeEntered.await() }
            assertEquals(
                ImportBeginResult.RejectedAlreadyInProgress(ImportPhase.ACTIVE),
                withTimeout(5_000L) { coordinator.beginImport() }
            )

            withTimeout(5_000L) { activeJob.cancelAndJoin() }
            assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
            assertEquals(0L, coordinator.dbGeneration.value)
            assertTrue(db.subjectDao().getAllSubjectsSync().isEmpty())

            val session2 = withTimeout(5_000L) {
                coordinator.beginImport()
            } as ImportBeginResult.Acquired
            coordinator.activateImportAndRunTransaction(db, session2.session) {
                db.subjectDao().insertAll(listOf(sampleSubject("rec", "Recovered")))
            }
            assertEquals(1L, coordinator.dbGeneration.value)
            assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
            assertEquals(listOf("rec"), db.subjectDao().getAllSubjectsSync().map { it.id })
        }
}

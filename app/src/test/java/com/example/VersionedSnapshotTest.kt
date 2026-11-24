package com.example

import android.app.Application
import android.content.Context
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.ViewModelProvider
import androidx.room.Room
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.data.db.AppDatabase
import com.example.data.db.DatabaseCoordinatorRegistry
import com.example.data.db.ImportBeginResult
import com.example.data.db.ImportPhase
import com.example.data.db.SnapshotReadResult
import com.example.data.model.BacklogEntity
import com.example.data.model.ChapterEntity
import com.example.data.model.ChatMessageEntity
import com.example.data.model.StudyLogEntity
import com.example.data.model.SubjectEntity
import com.example.data.model.TaskEntity
import com.example.data.model.UserProfileEntity
import com.example.data.model.VersionedSnapshotState
import com.example.data.model.VersionedStudySnapshot
import com.example.data.repository.StudyRepository
import com.example.viewmodel.StudyViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = Application::class)
class VersionedSnapshotTest {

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

    private fun createInMemoryDatabase(
        openHelperFactory: SupportSQLiteOpenHelper.Factory? = null,
        queryExecutorThreads: Int = 2
    ): AppDatabase {
        val builder = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(Executors.newFixedThreadPool(queryExecutorThreads))
            .setTransactionExecutor(Executors.newFixedThreadPool(queryExecutorThreads))
        if (openHelperFactory != null) {
            builder.openHelperFactory(openHelperFactory)
        }
        return builder.build().also { openDatabases.add(it) }
    }

    private class ReadTransactionGateFactory(
        private val onNonExclusiveBegin: (() -> Unit)? = null
    ) : SupportSQLiteOpenHelper.Factory {
        private val delegateFactory = FrameworkSQLiteOpenHelperFactory()

        override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
            val delegateHelper = delegateFactory.create(configuration)
            return object : SupportSQLiteOpenHelper by delegateHelper {
                private val wrapped =
                    Collections.synchronizedMap(IdentityHashMap<SupportSQLiteDatabase, SupportSQLiteDatabase>())

                override val writableDatabase: SupportSQLiteDatabase
                    get() = wrap(delegateHelper.writableDatabase)

                override val readableDatabase: SupportSQLiteDatabase
                    get() = wrap(delegateHelper.readableDatabase)

                private fun wrap(raw: SupportSQLiteDatabase): SupportSQLiteDatabase =
                    wrapped.getOrPut(raw) {
                        object : SupportSQLiteDatabase by raw {
                            override fun beginTransaction() {
                                raw.beginTransaction()
                            }

                            override fun beginTransactionNonExclusive() {
                                onNonExclusiveBegin?.invoke()
                                raw.beginTransactionNonExclusive()
                            }
                        }
                    }
            }
        }
    }

    private suspend fun seedAllSevenTables(
        db: AppDatabase,
        tag: String = "Initial"
    ) {
        db.withTransaction {
            db.userProfileDao().insertOrUpdate(
                UserProfileEntity(
                    id = 1L,
                    displayName = "$tag Student",
                    onboardingCompleted = true,
                    lastActiveDate = "2026-03-10"
                )
            )
            db.subjectDao().insertAll(
                listOf(
                    SubjectEntity(
                        id = "physics",
                        name = "$tag Physics",
                        colorHex = "#3F51B5",
                        iconName = "bolt",
                        totalChapters = 10,
                        completedChapters = 2,
                        priorityScore = 5
                    )
                )
            )
            db.chapterDao().insertAll(
                listOf(
                    ChapterEntity(
                        id = "ch_${tag}_1",
                        subjectId = "physics",
                        name = "$tag Kinematics",
                        classLevel = "11",
                        weightageInTargetExam = "HIGH",
                        status = "THEORY_IN_PROGRESS",
                        confidenceLevel = 3
                    )
                )
            )
            val taskId = db.taskDao().insertTask(
                TaskEntity(
                    subjectId = "physics",
                    title = "$tag Task",
                    scheduledDate = "2026-03-10",
                    scheduledStartTime = "09:00",
                    estimatedMinutes = 60,
                    status = "PENDING"
                )
            )
            db.studyLogDao().insertLog(
                StudyLogEntity(
                    taskId = taskId,
                    subjectId = "physics",
                    sessionMinutes = 30,
                    sessionDate = "2026-03-10",
                    timestamp = 1_000L
                )
            )
            db.backlogDao().insertAll(
                listOf(
                    BacklogEntity(
                        id = "bl_${tag}_1",
                        subjectId = "physics",
                        chapterName = "$tag Optics",
                        topicTitle = "$tag Ray Optics",
                        urgency = "CRITICAL",
                        status = "UNRESOLVED",
                        createdAt = 2_000L
                    )
                )
            )
            db.chatDao().insertMessage(
                ChatMessageEntity(
                    role = "user",
                    content = "$tag question",
                    timestamp = 3_000L
                )
            )
        }
    }

    private suspend fun replaceAllTablesDuringActiveImport(
        db: AppDatabase,
        tag: String
    ) {
        db.clearAllTables()
        seedAllSevenTables(db, tag = tag)
    }

    private suspend fun awaitNextState(
        states: MutableList<VersionedSnapshotState>,
        startIndex: Int,
        pump: () -> Unit = {},
        predicate: (VersionedSnapshotState) -> Boolean
    ): Pair<Int, VersionedSnapshotState> {
        return withTimeout(5_000L) {
            var matched: Pair<Int, VersionedSnapshotState>? = null
            while (matched == null) {
                val snapshot = synchronized(states) { states.toList() }
                for (i in startIndex until snapshot.size) {
                    val candidate = snapshot[i]
                    if (predicate(candidate)) {
                        matched = i to candidate
                        break
                    }
                }
                if (matched == null) {
                    pump()
                    kotlinx.coroutines.delay(5L)
                }
            }
            matched
        }
    }

    private fun countRegisteredInvalidationObservers(db: AppDatabase): Int {
        val tracker = db.invalidationTracker
        val field = tracker.javaClass.declaredFields.firstOrNull {
            it.name == "observerMap" || it.name.contains("observer", ignoreCase = true)
        } ?: error("Could not locate observerMap field on ${tracker.javaClass.name}")
        field.isAccessible = true
        val mapObj = field.get(tracker)
            ?: error("observerMap field was null on ${tracker.javaClass.name}")
        return when (mapObj) {
            is Map<*, *> -> mapObj.size
            else -> {
                val sizeMethod = mapObj.javaClass.getMethod("size")
                (sizeMethod.invoke(mapObj) as Number).toInt()
            }
        }
    }

    // 1. Snapshot includes all seven tables.
    @Test
    fun readVersionedSnapshot_includesAllSevenTables() = runBlocking {
        val db = createInMemoryDatabase()
        seedAllSevenTables(db, tag = "SevenTable")
        val repository = StudyRepository(db, Dispatchers.IO)

        val result = repository.readVersionedSnapshot()
        assertTrue(result is SnapshotReadResult.Available)
        val snapshot = (result as SnapshotReadResult.Available).value

        assertEquals(0L, snapshot.generation)
        assertEquals("SevenTable Student", snapshot.userProfile?.displayName)
        assertEquals(listOf("SevenTable Physics"), snapshot.subjects.map { it.name })
        assertEquals(listOf("SevenTable Kinematics"), snapshot.chapters.map { it.name })
        assertEquals(listOf("SevenTable Task"), snapshot.tasks.map { it.title })
        assertEquals(listOf(30), snapshot.studyLogs.map { it.sessionMinutes })
        assertEquals(listOf("bl_SevenTable_1"), snapshot.backlogs.map { it.id })
        assertEquals(listOf("SevenTable question"), snapshot.chatMessages.map { it.content })
    }

    // 2. All table contents come from one consistent transaction (concurrent multi-table writes never produce mixed/torn snapshots).
    @Test
    fun readVersionedSnapshot_allTablesReadFromSingleConsistentTransaction() = runBlocking {
        val db = createInMemoryDatabase()
        seedAllSevenTables(db, tag = "Before")
        val repository = StudyRepository(db, Dispatchers.IO)

        val insideWriteTxPaused = CompletableDeferred<Unit>()
        val allowWriteTxFinish = CompletableDeferred<Unit>()

        val writeJob = launch(Dispatchers.IO) {
            db.withTransaction {
                db.userProfileDao().insertOrUpdate(
                    UserProfileEntity(
                        id = 1L,
                        displayName = "After Student",
                        onboardingCompleted = true,
                        lastActiveDate = "2026-03-11"
                    )
                )
                db.subjectDao().insertAll(
                    listOf(
                        SubjectEntity(
                            id = "physics",
                            name = "After Physics",
                            colorHex = "#3F51B5",
                            iconName = "bolt",
                            totalChapters = 10,
                            completedChapters = 9,
                            priorityScore = 5
                        )
                    )
                )
                insideWriteTxPaused.complete(Unit)
                allowWriteTxFinish.await()

                db.taskDao().insertTask(
                    TaskEntity(
                        subjectId = "physics",
                        title = "After Task",
                        scheduledDate = "2026-03-11",
                        scheduledStartTime = "10:00"
                    )
                )
                db.chatDao().insertMessage(
                    ChatMessageEntity(
                        role = "model",
                        content = "After reply",
                        timestamp = 9_000L
                    )
                )
            }
        }

        insideWriteTxPaused.await()

        // Launch concurrent snapshot read while write transaction is mid-flight in Room.
        val readDeferred = async(Dispatchers.IO) {
            repository.readVersionedSnapshot()
        }

        // Give the reader a moment to attempt entry, verify it cannot read a torn mix, then release write tx.
        kotlinx.coroutines.delay(50L)
        allowWriteTxFinish.complete(Unit)

        writeJob.join()
        val midRead = (readDeferred.await() as SnapshotReadResult.Available).value

        // Every read must be wholly "Before" OR wholly "After" across all tables — never torn.
        if (midRead.userProfile?.displayName == "After Student") {
            assertEquals("After Physics", midRead.subjects.single().name)
            assertTrue(midRead.tasks.any { it.title == "After Task" })
            assertTrue(midRead.chatMessages.any { it.content == "After reply" })
        } else {
            assertEquals("Before Student", midRead.userProfile?.displayName)
            assertEquals("Before Physics", midRead.subjects.single().name)
            assertFalse(midRead.tasks.any { it.title == "After Task" })
            assertFalse(midRead.chatMessages.any { it.content == "After reply" })
        }

        // Subsequent read definitely sees all "After" data consistently.
        val finalRead = (repository.readVersionedSnapshot() as SnapshotReadResult.Available).value
        assertEquals("After Student", finalRead.userProfile?.displayName)
        assertEquals("After Physics", finalRead.subjects.single().name)
        assertTrue(finalRead.tasks.any { it.title == "After Task" })
        assertTrue(finalRead.chatMessages.any { it.content == "After reply" })
    }

    // 3. Snapshot generation matches coordinator generation.
    @Test
    fun readVersionedSnapshot_generationMatchesCoordinatorGenerationAcrossImports() = runBlocking {
        val db = createInMemoryDatabase()
        seedAllSevenTables(db, tag = "Gen0")
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val repository = StudyRepository(db, Dispatchers.IO)

        val snap0 = (repository.readVersionedSnapshot() as SnapshotReadResult.Available).value
        assertEquals(0L, coordinator.dbGeneration.value)
        assertEquals(0L, snap0.generation)

        val session1 = (coordinator.beginImport() as ImportBeginResult.Acquired).session
        coordinator.activateImportAndRunTransaction(db, session1) {
            replaceAllTablesDuringActiveImport(db, "Gen1")
        }
        val snap1 = (repository.readVersionedSnapshot() as SnapshotReadResult.Available).value
        assertEquals(1L, coordinator.dbGeneration.value)
        assertEquals(1L, snap1.generation)
        assertEquals("Gen1 Student", snap1.userProfile?.displayName)

        val session2 = (coordinator.beginImport() as ImportBeginResult.Acquired).session
        coordinator.activateImportAndRunTransaction(db, session2) {
            replaceAllTablesDuringActiveImport(db, "Gen2")
        }
        val snap2 = (repository.readVersionedSnapshot() as SnapshotReadResult.Available).value
        assertEquals(2L, coordinator.dbGeneration.value)
        assertEquals(2L, snap2.generation)
        assertEquals("Gen2 Student", snap2.userProfile?.displayName)
    }

    // 4. Initial snapshot is emitted immediately without waiting for a Room mutation.
    @Test
    fun observeVersionedSnapshot_emitsInitialSnapshotImmediatelyWithoutMutation() = runBlocking {
        val db = createInMemoryDatabase()
        seedAllSevenTables(db, tag = "Immediate")
        val repository = StudyRepository(db, Dispatchers.IO)

        val collected = Collections.synchronizedList(mutableListOf<VersionedSnapshotState>())
        val collectJob = launch(UnconfinedTestDispatcher()) {
            repository.observeVersionedSnapshot().collect { collected.add(it) }
        }

        try {
            val (_, readyState) = awaitNextState(collected, 0) { it is VersionedSnapshotState.Ready }
            val ready = readyState as VersionedSnapshotState.Ready
            assertEquals(0L, ready.snapshot.generation)
            assertEquals("Immediate Student", ready.snapshot.userProfile?.displayName)
            assertEquals(1, ready.snapshot.tasks.size)
        } finally {
            collectJob.cancelAndJoin()
        }
    }

    // 5. Room invalidation triggers a refreshed snapshot across tables.
    @Test
    fun observeVersionedSnapshot_roomInvalidationTriggersRefreshedSnapshotAcrossTables() = runBlocking {
        val db = createInMemoryDatabase()
        seedAllSevenTables(db, tag = "Base")
        val repository = StudyRepository(db, Dispatchers.IO)

        val collected = Collections.synchronizedList(mutableListOf<VersionedSnapshotState>())
        val collectJob = launch(UnconfinedTestDispatcher()) {
            repository.observeVersionedSnapshot().collect { collected.add(it) }
        }

        try {
            val (firstIdx, _) = awaitNextState(collected, 0) { it is VersionedSnapshotState.Ready }

            // Mutate multiple tables after initial observation
            db.taskDao().insertTask(
                TaskEntity(
                    subjectId = "physics",
                    title = "Triggered Task",
                    scheduledDate = "2026-03-10",
                    scheduledStartTime = "14:00"
                )
            )
            db.backlogDao().insertBacklog(
                BacklogEntity(
                    id = "bl_triggered",
                    subjectId = "physics",
                    chapterName = "Electrostatics",
                    topicTitle = "Gauss Law",
                    urgency = "HIGH"
                )
            )
            db.chatDao().insertMessage(
                ChatMessageEntity(
                    role = "model",
                    content = "Triggered Reply",
                    timestamp = 9_500L
                )
            )

            val (_, refreshedState) = awaitNextState(collected, firstIdx + 1) { state ->
                state is VersionedSnapshotState.Ready &&
                    state.snapshot.tasks.any { it.title == "Triggered Task" } &&
                    state.snapshot.backlogs.any { it.id == "bl_triggered" } &&
                    state.snapshot.chatMessages.any { it.content == "Triggered Reply" }
            }
            val refreshed = refreshedState as VersionedSnapshotState.Ready
            assertEquals(0L, refreshed.snapshot.generation)
        } finally {
            collectJob.cancelAndJoin()
        }
    }

    // 6. Successful import refreshes snapshot with new generation.
    @Test
    fun observeVersionedSnapshot_successfulImportRefreshesWithNewGeneration() = runBlocking {
        val db = createInMemoryDatabase()
        seedAllSevenTables(db, tag = "BeforeImport")
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val repository = StudyRepository(db, Dispatchers.IO)

        val collected = Collections.synchronizedList(mutableListOf<VersionedSnapshotState>())
        val collectJob = launch(UnconfinedTestDispatcher()) {
            repository.observeVersionedSnapshot().collect { collected.add(it) }
        }

        try {
            val (initialIdx, firstReady) = awaitNextState(collected, 0) { it is VersionedSnapshotState.Ready }
            assertEquals(0L, (firstReady as VersionedSnapshotState.Ready).snapshot.generation)

            val session = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            val (pendingIdx, pendingState) = awaitNextState(collected, initialIdx + 1) {
                it is VersionedSnapshotState.SuppressedImportInProgress
            }
            assertEquals(
                ImportPhase.PENDING,
                (pendingState as VersionedSnapshotState.SuppressedImportInProgress).phase
            )

            coordinator.activateImportAndRunTransaction(db, session) {
                replaceAllTablesDuringActiveImport(db, "Imported")
            }

            val (_, postImportState) = awaitNextState(collected, pendingIdx + 1) { state ->
                state is VersionedSnapshotState.Ready && state.snapshot.generation == 1L
            }
            val importedReady = postImportState as VersionedSnapshotState.Ready
            assertEquals(1L, importedReady.snapshot.generation)
            assertEquals("Imported Student", importedReady.snapshot.userProfile?.displayName)
            assertEquals("Imported Task", importedReady.snapshot.tasks.single().title)
        } finally {
            collectJob.cancelAndJoin()
        }
    }

    // 7. Failed import recovers to unchanged generation with intact data even with no Room invalidation.
    @Test
    fun observeVersionedSnapshot_failedImportRecoversToUnchangedGenerationWithoutRoomInvalidation() = runBlocking {
        val db = createInMemoryDatabase()
        seedAllSevenTables(db, tag = "Intact")
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val repository = StudyRepository(db, Dispatchers.IO)

        val collected = Collections.synchronizedList(mutableListOf<VersionedSnapshotState>())
        val collectJob = launch(UnconfinedTestDispatcher()) {
            repository.observeVersionedSnapshot().collect { collected.add(it) }
        }

        try {
            val (initialIdx, _) = awaitNextState(collected, 0) { it is VersionedSnapshotState.Ready }

            val session = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            val (pendingIdx, _) = awaitNextState(collected, initialIdx + 1) {
                it == VersionedSnapshotState.SuppressedImportInProgress(ImportPhase.PENDING)
            }

            val failure = runCatching {
                coordinator.activateImportAndRunTransaction(db, session) {
                    db.taskDao().insertTask(
                        TaskEntity(
                            subjectId = "physics",
                            title = "ShouldRollback",
                            scheduledDate = "2026-03-10"
                        )
                    )
                    throw IllegalStateException("Simulated import failure")
                }
            }
            assertTrue(failure.isFailure)

            val (_, recoveredState) = awaitNextState(collected, pendingIdx + 1) {
                it is VersionedSnapshotState.Ready
            }
            val recovered = recoveredState as VersionedSnapshotState.Ready
            assertEquals(0L, coordinator.dbGeneration.value)
            assertEquals(0L, recovered.snapshot.generation)
            assertEquals("Intact Student", recovered.snapshot.userProfile?.displayName)
            assertFalse(recovered.snapshot.tasks.any { it.title == "ShouldRollback" })
            assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
        } finally {
            collectJob.cancelAndJoin()
        }
    }

    // 8. Cancelled import (PENDING -> IDLE and ACTIVE -> IDLE) recovers to unchanged generation.
    @Test
    fun observeVersionedSnapshot_cancelledImportInPendingAndActiveRecoversToUnchangedGeneration() = runBlocking {
        val db = createInMemoryDatabase()
        seedAllSevenTables(db, tag = "CancelIntact")
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val repository = StudyRepository(db, Dispatchers.IO)

        val collected = Collections.synchronizedList(mutableListOf<VersionedSnapshotState>())
        val collectJob = launch(UnconfinedTestDispatcher()) {
            repository.observeVersionedSnapshot().collect { collected.add(it) }
        }

        try {
            // Part A: PENDING -> IDLE cancellation (no Room invalidation fired)
            val (idx0, _) = awaitNextState(collected, 0) { it is VersionedSnapshotState.Ready }
            val sessionA = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            val (pendingIdxA, _) = awaitNextState(collected, idx0 + 1) {
                it == VersionedSnapshotState.SuppressedImportInProgress(ImportPhase.PENDING)
            }
            coordinator.endImportAfterFailureOrCancellation(sessionA)

            val (recoveredIdxA, recoveredStateA) = awaitNextState(collected, pendingIdxA + 1) {
                it is VersionedSnapshotState.Ready
            }
            assertEquals(0L, (recoveredStateA as VersionedSnapshotState.Ready).snapshot.generation)
            assertEquals("CancelIntact Student", recoveredStateA.snapshot.userProfile?.displayName)

            // Part B: ACTIVE -> IDLE coroutine cancellation
            val sessionB = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            val enteredActive = CompletableDeferred<Unit>()
            val neverCompletes = CompletableDeferred<Unit>()
            val importJob = launch(Dispatchers.IO) {
                coordinator.activateImportAndRunTransaction(db, sessionB) {
                    db.taskDao().insertTask(
                        TaskEntity(
                            subjectId = "physics",
                            title = "CancelledMidImport",
                            scheduledDate = "2026-03-10"
                        )
                    )
                    enteredActive.complete(Unit)
                    neverCompletes.await()
                }
            }

            enteredActive.await()
            val (activeIdxB, _) = awaitNextState(collected, recoveredIdxA + 1) {
                it == VersionedSnapshotState.SuppressedImportInProgress(ImportPhase.ACTIVE)
            }

            importJob.cancelAndJoin()
            assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
            assertEquals(0L, coordinator.dbGeneration.value)

            val (_, recoveredStateB) = awaitNextState(collected, activeIdxB + 1) {
                it is VersionedSnapshotState.Ready
            }
            val readyB = recoveredStateB as VersionedSnapshotState.Ready
            assertEquals(0L, readyB.snapshot.generation)
            assertEquals("CancelIntact Student", readyB.snapshot.userProfile?.displayName)
            assertFalse(readyB.snapshot.tasks.any { it.title == "CancelledMidImport" })
        } finally {
            collectJob.cancelAndJoin()
        }
    }

    // 9. Rapid PENDING -> ACTIVE -> IDLE transitions do not leave observer stuck in SuppressedImportInProgress.
    @Test
    fun observeVersionedSnapshot_rapidConflatedTransitionsRecoverViaImportStateRevision() = runBlocking {
        val db = createInMemoryDatabase()
        seedAllSevenTables(db, tag = "Rapid")
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val collectorDispatcher = StandardTestDispatcher()
        val repository = StudyRepository(db, Dispatchers.IO)

        val collected = Collections.synchronizedList(mutableListOf<VersionedSnapshotState>())
        val collectJob = launch(collectorDispatcher) {
            repository.observeVersionedSnapshot().collect { collected.add(it) }
        }
        val cleanupDone = CompletableDeferred<Unit>()
        collectJob.invokeOnCompletion { cleanupDone.complete(Unit) }

        suspend fun cancelAndAwaitCleanup() {
            collectJob.cancel()
            withTimeout(5_000L) {
                while (!cleanupDone.isCompleted) {
                    collectorDispatcher.scheduler.advanceUntilIdle()
                    kotlinx.coroutines.yield()
                }
            }
        }

        try {
            withTimeout(15_000L) {
                // Emit initial Ready(gen=0)
                val (idx0, _) = awaitNextState(
                    states = collected,
                    startIndex = 0,
                    pump = { collectorDispatcher.scheduler.runCurrent() }
                ) { it is VersionedSnapshotState.Ready }

                // Enter PENDING and pump collector so it visibly enters SuppressedImportInProgress(PENDING)
                val sessionFail = (coordinator.beginImport() as ImportBeginResult.Acquired).session
                val (pendingIdx, _) = awaitNextState(
                    states = collected,
                    startIndex = idx0 + 1,
                    pump = { collectorDispatcher.scheduler.runCurrent() }
                ) { it == VersionedSnapshotState.SuppressedImportInProgress(ImportPhase.PENDING) }

                // Without pumping collectorDispatcher: rapidly transition PENDING -> ACTIVE -> fail -> IDLE.
                // importPhase starts PENDING -> ACTIVE -> IDLE; dbGeneration stays 0L; no Room invalidation commits;
                // ONLY importStateRevision increases from 1L to 3L!
                val failResult = runCatching {
                    kotlinx.coroutines.withContext(Dispatchers.IO) {
                        coordinator.activateImportAndRunTransaction(db, sessionFail) {
                            throw IllegalStateException("Rapid failure before commit")
                        }
                    }
                }
                assertTrue(failResult.isFailure)
                assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
                assertEquals(0L, coordinator.dbGeneration.value)
                assertEquals(3L, coordinator.importStateRevision.value)

                // Resume paused collector dispatcher -> must NOT stay stuck in SuppressedImportInProgress!
                val (recoveredIdx, recoveredState) = awaitNextState(
                    states = collected,
                    startIndex = pendingIdx + 1,
                    pump = { collectorDispatcher.scheduler.advanceUntilIdle() }
                ) { it is VersionedSnapshotState.Ready }
                assertEquals(0L, (recoveredState as VersionedSnapshotState.Ready).snapshot.generation)
                assertEquals("Rapid Student", recoveredState.snapshot.userProfile?.displayName)

                // Second rapid test: full PENDING -> ACTIVE -> IDLE commit while collector is paused after PENDING
                val sessionSuccess = (coordinator.beginImport() as ImportBeginResult.Acquired).session
                val (pendingIdx2, _) = awaitNextState(
                    states = collected,
                    startIndex = recoveredIdx + 1,
                    pump = { collectorDispatcher.scheduler.runCurrent() }
                ) { it == VersionedSnapshotState.SuppressedImportInProgress(ImportPhase.PENDING) }

                kotlinx.coroutines.withContext(Dispatchers.IO) {
                    coordinator.activateImportAndRunTransaction(db, sessionSuccess) {
                        replaceAllTablesDuringActiveImport(db, "RapidCommitted")
                    }
                }

                val (_, committedState) = awaitNextState(
                    states = collected,
                    startIndex = pendingIdx2 + 1,
                    pump = { collectorDispatcher.scheduler.advanceUntilIdle() }
                ) { state ->
                    state is VersionedSnapshotState.Ready && state.snapshot.generation == 1L
                }
                assertEquals(
                    "RapidCommitted Student",
                    (committedState as VersionedSnapshotState.Ready).snapshot.userProfile?.displayName
                )
            }

            cancelAndAwaitCleanup()
            assertEquals(0, countRegisteredInvalidationObservers(db))
        } finally {
            cancelAndAwaitCleanup()
        }
    }

    // 10. No stale older-generation snapshot is emitted after a newer one (monotonicity + obsolete read cancellation).
    @Test
    fun observeVersionedSnapshot_neverEmitsStaleGenerationAndCancelsObsoleteRead() = runBlocking {
        // Part A: Armed transaction gate AFTER seeding intercepts only the intended gen=0 snapshot read
        // and verifies monotonic non-decreasing Ready generations across subsequent imports (0L -> 1L -> 2L).
        val gateArmed = AtomicBoolean(false)
        val interceptedReadCount = AtomicInteger(0)
        val firstReadEntered = CompletableDeferred<Unit>()
        val releaseFirstRead = CompletableDeferred<Unit>()
        val factory = ReadTransactionGateFactory(
            onNonExclusiveBegin = {
                if (gateArmed.compareAndSet(true, false)) {
                    interceptedReadCount.incrementAndGet()
                    firstReadEntered.complete(Unit)
                    runBlocking { releaseFirstRead.await() }
                }
            }
        )
        val db = createInMemoryDatabase(openHelperFactory = factory, queryExecutorThreads = 4)
        seedAllSevenTables(db, tag = "Obs0")
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val repository = StudyRepository(db, Dispatchers.IO)

        val collected = Collections.synchronizedList(mutableListOf<VersionedSnapshotState>())
        gateArmed.set(true)
        val collectJob = launch(UnconfinedTestDispatcher()) {
            repository.observeVersionedSnapshot().collect { collected.add(it) }
        }

        try {
            withTimeout(5_000L) {
                firstReadEntered.await()
            }
            assertEquals(1, interceptedReadCount.get())

            val importAttempt = async(Dispatchers.IO) {
                val session = (coordinator.beginImport() as ImportBeginResult.Acquired).session
                coordinator.activateImportAndRunTransaction(db, session) {
                    replaceAllTablesDuringActiveImport(db, "Obs1")
                }
            }

            releaseFirstRead.complete(Unit)
            withTimeout(5_000L) {
                importAttempt.await()
            }

            awaitNextState(collected, 0) { state ->
                state is VersionedSnapshotState.Ready && state.snapshot.generation == 1L
            }

            val session2 = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            coordinator.activateImportAndRunTransaction(db, session2) {
                replaceAllTablesDuringActiveImport(db, "Obs2")
            }

            awaitNextState(collected, 0) { state ->
                state is VersionedSnapshotState.Ready && state.snapshot.generation == 2L
            }

            val readyGenerations = synchronized(collected) {
                collected.filterIsInstance<VersionedSnapshotState.Ready>().map { it.snapshot.generation }
            }
            assertTrue(readyGenerations.contains(2L))
            assertEquals(readyGenerations.sorted(), readyGenerations)
        } finally {
            gateArmed.set(false)
            releaseFirstRead.complete(Unit)
            collectJob.cancelAndJoin()
        }

        // Part B: Obsolete gen=0 read paused pre-lock is cancelled cleanly by transformLatest when gen=1 import occurs,
        // and never emits a stale gen=0 snapshot after gen=1 even once its paused dispatcher unblocks.
        val dbObs = createInMemoryDatabase(queryExecutorThreads = 4)
        seedAllSevenTables(dbObs, tag = "ObsoleteBase")
        val obsCoordinator = DatabaseCoordinatorRegistry.forDatabase(dbObs)
        val gateNextReadDispatch = AtomicBoolean(false)
        val obsoleteReadPaused = CompletableDeferred<Unit>()
        val releaseObsoleteRead = CompletableDeferred<Unit>()
        val controlledIoDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                Dispatchers.IO.dispatch(context) {
                    if (gateNextReadDispatch.compareAndSet(true, false)) {
                        obsoleteReadPaused.complete(Unit)
                        runBlocking { releaseObsoleteRead.await() }
                    }
                    block.run()
                }
            }
        }
        val obsRepository = StudyRepository(dbObs, controlledIoDispatcher)
        val obsCollected = Collections.synchronizedList(mutableListOf<VersionedSnapshotState>())
        val obsCollectJob = launch(UnconfinedTestDispatcher()) {
            obsRepository.observeVersionedSnapshot().collect { obsCollected.add(it) }
        }

        try {
            val (baseIdx, _) = awaitNextState(obsCollected, 0) {
                it is VersionedSnapshotState.Ready && it.snapshot.generation == 0L
            }

            // Pause the next readVersionedSnapshot() dispatch triggered by a Room write
            gateNextReadDispatch.set(true)
            dbObs.taskDao().insertTask(
                TaskEntity(
                    subjectId = "physics",
                    title = "ObsoleteTriggerTask",
                    scheduledDate = "2026-03-10"
                )
            )
            withTimeout(5_000L) {
                obsoleteReadPaused.await()
            }

            // Supersede the paused gen=0 read with a committed gen=1 import while gen=0 read is still paused
            val obsSession = (obsCoordinator.beginImport() as ImportBeginResult.Acquired).session
            obsCoordinator.activateImportAndRunTransaction(dbObs, obsSession) {
                replaceAllTablesDuringActiveImport(dbObs, "SupersedingGen1")
            }

            // Unblock the paused thread so transformLatest completes cancelling the obsolete gen=0 coroutine
            // and proceeds to emit Ready(gen=1); the cancelled gen=0 read must never emit.
            releaseObsoleteRead.complete(Unit)

            val (gen1Idx, gen1State) = awaitNextState(obsCollected, baseIdx + 1) { state ->
                state is VersionedSnapshotState.Ready && state.snapshot.generation == 1L
            }
            assertEquals(
                "SupersedingGen1 Student",
                (gen1State as VersionedSnapshotState.Ready).snapshot.userProfile?.displayName
            )
            assertFalse(
                synchronized(obsCollected) {
                    obsCollected.filterIsInstance<VersionedSnapshotState.Ready>().any { ready ->
                        ready.snapshot.generation == 0L &&
                            ready.snapshot.tasks.any { it.title == "ObsoleteTriggerTask" }
                    }
                }
            )

            // Perform another table write at gen=1 and ensure no gen=0 emission ever appeared after gen=1
            dbObs.taskDao().insertTask(
                TaskEntity(
                    subjectId = "physics",
                    title = "PostImportGen1Task",
                    scheduledDate = "2026-03-10"
                )
            )
            awaitNextState(obsCollected, gen1Idx + 1) { state ->
                state is VersionedSnapshotState.Ready &&
                    state.snapshot.tasks.any { it.title == "PostImportGen1Task" }
            }

            val obsGenerations = synchronized(obsCollected) {
                obsCollected.filterIsInstance<VersionedSnapshotState.Ready>().map { it.snapshot.generation }
            }
            assertEquals(obsGenerations.sorted(), obsGenerations)
            assertFalse(obsGenerations.dropWhile { it < 1L }.any { it < 1L })
        } finally {
            gateNextReadDispatch.set(false)
            releaseObsoleteRead.complete(Unit)
            obsCollectJob.cancelAndJoin()
        }
    }

    // 11. Observer registration and cleanup do not leak.
    @Test
    fun observeVersionedSnapshot_andViewModelUnsubscribeCleanlyRemoveInvalidationObservers() = runBlocking {
        val db = createInMemoryDatabase()
        seedAllSevenTables(db, tag = "LeakCheck")
        val repository = StudyRepository(db, Dispatchers.IO)

        assertEquals(0, countRegisteredInvalidationObservers(db))

        // Direct Flow cancellation cleanup
        val job1 = launch(UnconfinedTestDispatcher()) {
            repository.observeVersionedSnapshot().collect {}
        }
        withTimeout(5_000L) {
            while (countRegisteredInvalidationObservers(db) == 0) {
                kotlinx.coroutines.delay(5L)
            }
        }
        assertEquals(1, countRegisteredInvalidationObservers(db))
        job1.cancelAndJoin()
        withTimeout(5_000L) {
            while (countRegisteredInvalidationObservers(db) != 0) {
                kotlinx.coroutines.delay(5L)
            }
        }
        assertEquals(0, countRegisteredInvalidationObservers(db))

        // ViewModel multiple subscribers share ONE observer, and ViewModelStore.clear() removes it completely
        val app = ApplicationProvider.getApplicationContext<Application>()
        val mainDispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        try {
            val viewModelStore = ViewModelStore()
            val owner = object : ViewModelStoreOwner {
                override val viewModelStore: ViewModelStore = viewModelStore
            }
            val vm = ViewModelProvider(
                owner,
                object : ViewModelProvider.Factory {
                    @Suppress("UNCHECKED_CAST")
                    override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
                        return StudyViewModel(app, repository, autoInitialize = false) as T
                    }
                }
            )[StudyViewModel::class.java]

            val subJobs = listOf(
                launch { vm.versionedSnapshotState.collect {} },
                launch { vm.userProfile.collect {} },
                launch { vm.subjects.collect {} },
                launch { vm.allTasks.collect {} },
                launch { vm.studyLogs.collect {} },
                launch { vm.backlogs.collect {} },
                launch { vm.chatMessages.collect {} }
            )

            withTimeout(5_000L) {
                while (vm.versionedSnapshotState.value !is VersionedSnapshotState.Ready) {
                    kotlinx.coroutines.delay(5L)
                }
            }
            // All 7 ViewModel subscribers share a SINGLE Room invalidation observer!
            assertEquals(1, countRegisteredInvalidationObservers(db))

            subJobs.forEach { it.cancelAndJoin() }
            // Clearing ViewModelStore cancels viewModelScope and cleans up immediately without waiting 5000ms
            viewModelStore.clear()
            withTimeout(5_000L) {
                while (countRegisteredInvalidationObservers(db) != 0) {
                    kotlinx.coroutines.delay(5L)
                }
            }
            assertEquals(0, countRegisteredInvalidationObservers(db))
        } finally {
            Dispatchers.resetMain()
        }
    }

    // 12. Suppression preserves last valid snapshot (userProfile, tasks, etc.) in StudyViewModel without clearing userProfile or triggering empty/onboarding state, and recovers cleanly afterward.
    @Test
    fun studyViewModel_suppressionPreservesLastValidSnapshotAndRecoversCleanly() = runBlocking {
        val db = createInMemoryDatabase()
        seedAllSevenTables(db, tag = "Alice")
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val repository = StudyRepository(db, Dispatchers.IO)
        val app = ApplicationProvider.getApplicationContext<Application>()

        val mainDispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val store = ViewModelStore()
        try {
            val owner = object : ViewModelStoreOwner {
                override val viewModelStore: ViewModelStore = store
            }
            val vm = ViewModelProvider(
                owner,
                object : ViewModelProvider.Factory {
                    @Suppress("UNCHECKED_CAST")
                    override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
                        return StudyViewModel(app, repository, autoInitialize = false) as T
                    }
                }
            )[StudyViewModel::class.java]

            val collectJobs = listOf(
                launch { vm.versionedSnapshotState.collect {} },
                launch { vm.userProfile.collect {} },
                launch { vm.subjects.collect {} },
                launch { vm.chapters.collect {} },
                launch { vm.tasksForToday.collect {} },
                launch { vm.allTasks.collect {} },
                launch { vm.backlogs.collect {} },
                launch { vm.studyLogs.collect {} },
                launch { vm.chatMessages.collect {} }
            )

            try {
                // Verify authoritative snapshot and all compatibility projections reach Alice (gen=0L)
                val initialReady = withTimeout(5_000L) {
                    vm.versionedSnapshotState.first {
                        it is VersionedSnapshotState.Ready && it.snapshot.generation == 0L
                    } as VersionedSnapshotState.Ready
                }
                assertEquals("Alice Student", initialReady.snapshot.userProfile?.displayName)
                assertEquals("Alice Task", initialReady.snapshot.tasks.single().title)

                val aliceProfile = withTimeout(5_000L) {
                    vm.userProfile.first { it?.displayName == "Alice Student" }
                }
                val aliceSubjects = withTimeout(5_000L) {
                    vm.subjects.first { it.singleOrNull()?.name == "Alice Physics" }
                }
                val aliceChapters = withTimeout(5_000L) {
                    vm.chapters.first { it.singleOrNull()?.name == "Alice Kinematics" }
                }
                val aliceTasks = withTimeout(5_000L) {
                    vm.allTasks.first { it.singleOrNull()?.title == "Alice Task" }
                }
                val aliceBacklogs = withTimeout(5_000L) {
                    vm.backlogs.first { it.singleOrNull()?.id == "bl_Alice_1" }
                }
                val aliceLogs = withTimeout(5_000L) {
                    vm.studyLogs.first { it.singleOrNull()?.taskId == aliceTasks.single().id }
                }
                val aliceMessages = withTimeout(5_000L) {
                    vm.chatMessages.first { it.singleOrNull()?.content == "Alice question" }
                }
                assertEquals(true, aliceProfile?.onboardingCompleted)
                assertEquals(1, aliceSubjects.size)
                assertEquals(1, aliceChapters.size)
                assertEquals(1, aliceBacklogs.size)
                assertEquals(30, aliceLogs.single().sessionMinutes)
                assertEquals(1, aliceMessages.size)

                // Phase 1: PENDING suppresses authoritative snapshot state while preserving compatibility projections
                val session = (coordinator.beginImport() as ImportBeginResult.Acquired).session
                withTimeout(5_000L) {
                    vm.versionedSnapshotState.first {
                        it == VersionedSnapshotState.SuppressedImportInProgress(ImportPhase.PENDING)
                    }
                }

                // UI must NOT flash null profile (loading spinner), onboarding=false, or empty lists!
                assertNotNull(vm.userProfile.value)
                assertEquals("Alice Student", vm.userProfile.value?.displayName)
                assertEquals(true, vm.userProfile.value?.onboardingCompleted)
                assertEquals("Alice Physics", vm.subjects.value.single().name)
                assertEquals("Alice Kinematics", vm.chapters.value.single().name)
                assertEquals("Alice Task", vm.allTasks.value.single().title)
                assertEquals("bl_Alice_1", vm.backlogs.value.single().id)
                assertEquals(30, vm.studyLogs.value.single().sessionMinutes)
                assertEquals("Alice question", vm.chatMessages.value.single().content)

                // Phase 2: ACTIVE mid-transaction keeps preserved data even after clearAllTables runs inside SQLite tx
                val insideActiveImport = CompletableDeferred<Unit>()
                val proceedActiveImport = CompletableDeferred<Unit>()
                val importJob = launch(Dispatchers.IO) {
                    coordinator.activateImportAndRunTransaction(db, session) {
                        replaceAllTablesDuringActiveImport(db, "Bob")
                        insideActiveImport.complete(Unit)
                        proceedActiveImport.await()
                    }
                }

                insideActiveImport.await()
                withTimeout(5_000L) {
                    vm.versionedSnapshotState.first {
                        it == VersionedSnapshotState.SuppressedImportInProgress(ImportPhase.ACTIVE)
                    }
                }

                // Still strictly preserved at Alice during uncommitted ACTIVE import!
                assertEquals("Alice Student", vm.userProfile.value?.displayName)
                assertEquals(true, vm.userProfile.value?.onboardingCompleted)
                assertEquals("Alice Physics", vm.subjects.value.single().name)
                assertEquals("Alice Kinematics", vm.chapters.value.single().name)
                assertEquals("Alice Task", vm.allTasks.value.single().title)
                assertEquals("bl_Alice_1", vm.backlogs.value.single().id)
                assertEquals(30, vm.studyLogs.value.single().sessionMinutes)
                assertEquals("Alice question", vm.chatMessages.value.single().content)

                // Phase 3: Commit import -> authoritative versionedSnapshotState atomically emits Bob at gen=1L,
                // and all compatibility projections converge cleanly to Bob's snapshot.
                proceedActiveImport.complete(Unit)
                importJob.join()

                val bobReady = withTimeout(5_000L) {
                    vm.versionedSnapshotState.first {
                        it is VersionedSnapshotState.Ready && it.snapshot.generation == 1L
                    } as VersionedSnapshotState.Ready
                }
                val bobSnapshot = bobReady.snapshot
                assertEquals(1L, bobSnapshot.generation)
                assertEquals("Bob Student", bobSnapshot.userProfile?.displayName)
                assertEquals(true, bobSnapshot.userProfile?.onboardingCompleted)
                assertEquals("Bob Physics", bobSnapshot.subjects.single().name)
                assertEquals("Bob Kinematics", bobSnapshot.chapters.single().name)
                assertEquals("Bob Task", bobSnapshot.tasks.single().title)
                assertEquals("bl_Bob_1", bobSnapshot.backlogs.single().id)
                assertEquals(bobSnapshot.tasks.single().id, bobSnapshot.studyLogs.single().taskId)
                assertEquals("Bob question", bobSnapshot.chatMessages.single().content)

                val bobProfile = withTimeout(5_000L) {
                    vm.userProfile.first { it?.displayName == "Bob Student" }
                }
                val bobSubjects = withTimeout(5_000L) {
                    vm.subjects.first { it.singleOrNull()?.name == "Bob Physics" }
                }
                val bobChapters = withTimeout(5_000L) {
                    vm.chapters.first { it.singleOrNull()?.name == "Bob Kinematics" }
                }
                val bobTasks = withTimeout(5_000L) {
                    vm.allTasks.first { it.singleOrNull()?.title == "Bob Task" }
                }
                val bobBacklogs = withTimeout(5_000L) {
                    vm.backlogs.first { it.singleOrNull()?.id == "bl_Bob_1" }
                }
                val bobLogs = withTimeout(5_000L) {
                    vm.studyLogs.first { it.singleOrNull()?.taskId == bobSnapshot.tasks.single().id }
                }
                val bobMessages = withTimeout(5_000L) {
                    vm.chatMessages.first { it.singleOrNull()?.content == "Bob question" }
                }
                assertEquals(true, bobProfile?.onboardingCompleted)
                assertEquals(1, bobSubjects.size)
                assertEquals(1, bobChapters.size)
                assertEquals(1, bobTasks.size)
                assertEquals(1, bobBacklogs.size)
                assertEquals(30, bobLogs.single().sessionMinutes)
                assertEquals(1, bobMessages.size)

                // Phase 4: Failed subsequent import stays suppressed temporarily, then recovers cleanly to Bob (gen=1L)
                val failedSession = (coordinator.beginImport() as ImportBeginResult.Acquired).session
                withTimeout(5_000L) {
                    vm.versionedSnapshotState.first {
                        it == VersionedSnapshotState.SuppressedImportInProgress(ImportPhase.PENDING)
                    }
                }
                assertEquals("Bob Student", vm.userProfile.value?.displayName)
                assertEquals("Bob Task", vm.allTasks.value.single().title)

                runCatching {
                    kotlinx.coroutines.withContext(Dispatchers.IO) {
                        coordinator.activateImportAndRunTransaction(db, failedSession) {
                            throw IllegalStateException("Secondary failure")
                        }
                    }
                }

                val recoveredBob = withTimeout(5_000L) {
                    vm.versionedSnapshotState.first { it is VersionedSnapshotState.Ready }
                        as VersionedSnapshotState.Ready
                }
                assertEquals(1L, recoveredBob.snapshot.generation)
                assertEquals("Bob Student", recoveredBob.snapshot.userProfile?.displayName)
                assertEquals("Bob Task", recoveredBob.snapshot.tasks.single().title)
                assertEquals("Bob Student", vm.userProfile.value?.displayName)
                assertEquals("Bob Task", vm.allTasks.value.single().title)
            } finally {
                collectJobs.forEach { it.cancelAndJoin() }
            }
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }
}

package com.example

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.data.db.AppDatabase
import com.example.data.db.DatabaseCoordinatorRegistry
import com.example.data.db.DatabaseMutationCoordinator
import com.example.data.db.ImportBeginResult
import com.example.data.db.ImportPhase
import com.example.data.db.MutationResult
import com.example.data.model.BacklogEntity
import com.example.data.model.ChapterEntity
import com.example.data.model.ChatMessageEntity
import com.example.data.model.StudyLogEntity
import com.example.data.model.SubjectEntity
import com.example.data.model.TaskEntity
import com.example.data.model.UserProfileEntity
import com.example.data.model.VersionedSnapshotState
import com.example.data.repository.StudyRepository
import com.example.ui.theme.MyApplicationTheme
import com.example.viewmodel.StudyViewModel
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = Application::class)
class StartupRecoveryViewModelTest {

    @get:Rule
    val composeTestRule = createComposeRule()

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

    private fun createDatabase(queryExecutorThreads: Int = 4): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(Executors.newFixedThreadPool(queryExecutorThreads))
            .setTransactionExecutor(Executors.newFixedThreadPool(queryExecutorThreads))
            .build()
            .also { openDatabases.add(it) }

    private class TrackingIoDispatcher : CoroutineDispatcher() {
        private val dispatchSeq = AtomicInteger(0)
        private val dispatchFinished = Channel<Unit>(Channel.UNLIMITED)

        val totalDispatches: Int
            get() = dispatchSeq.get()

        @Volatile
        var onBeforeDispatch: (suspend (dispatchNumber: Int) -> Unit)? = null

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            val number = dispatchSeq.incrementAndGet()
            Dispatchers.IO.dispatch(context) {
                try {
                    val hook = onBeforeDispatch
                    if (hook != null) {
                        runBlocking { hook(number) }
                    }
                    block.run()
                } finally {
                    dispatchFinished.trySend(Unit)
                }
            }
        }

        suspend fun awaitNextDispatchCompleted() {
            withTimeout(5_000L) {
                dispatchFinished.receive()
            }
        }
    }

    private suspend fun pumpUntil(
        mainDispatcher: TestDispatcher,
        ioDispatcher: TrackingIoDispatcher,
        stopPredicate: suspend () -> Boolean
    ) {
        withTimeout(5_000L) {
            mainDispatcher.scheduler.runCurrent()
            while (!stopPredicate()) {
                ioDispatcher.awaitNextDispatchCompleted()
                mainDispatcher.scheduler.runCurrent()
            }
        }
    }

    private suspend fun pumpStartupUntilIdleOrDone(
        job: Job,
        mainDispatcher: TestDispatcher,
        ioDispatcher: TrackingIoDispatcher,
        stopPredicate: suspend () -> Boolean = { job.isCompleted }
    ) = pumpUntil(mainDispatcher, ioDispatcher, stopPredicate)

    private fun createViewModel(
        store: ViewModelStore,
        repository: StudyRepository,
        autoInitialize: Boolean = true
    ): StudyViewModel {
        val app = context as Application
        return ViewModelProvider(
            object : ViewModelStoreOwner {
                override val viewModelStore: ViewModelStore = store
            },
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return StudyViewModel(app, repository, autoInitialize = autoInitialize) as T
                }
            }
        )[StudyViewModel::class.java]
    }

    private suspend fun seedUnreconciledDataset(
        db: AppDatabase,
        tag: String,
        today: LocalDate = LocalDate.now(),
        onboarded: Boolean = true
    ) {
        db.withTransaction {
            db.userProfileDao().insertOrUpdate(
                UserProfileEntity(
                    id = 1L,
                    displayName = "$tag Student",
                    onboardingCompleted = onboarded,
                    streakCurrent = 1,
                    streakLongest = 1,
                    lastActiveDate = today.minusDays(1).toString(),
                    productiveTimeSlots = "EARLY_MORNING,EVENING"
                )
            )
            db.subjectDao().insertAll(
                listOf(
                    SubjectEntity(
                        id = "physics",
                        name = "$tag Physics",
                        colorHex = "#3B82F6",
                        iconName = "atom",
                        totalChapters = 99,
                        completedChapters = 77,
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
                        status = "MASTERED",
                        confidenceLevel = 5
                    ),
                    ChapterEntity(
                        id = "ch_${tag}_2",
                        subjectId = "physics",
                        name = "$tag Optics",
                        classLevel = "12",
                        weightageInTargetExam = "HIGH",
                        status = "NOT_STARTED",
                        confidenceLevel = 2
                    )
                )
            )
            val taskId = db.taskDao().insertTask(
                TaskEntity(
                    subjectId = "physics",
                    chapterId = "ch_${tag}_2",
                    title = "$tag Task",
                    status = "PENDING",
                    scheduledDate = today.toString(),
                    scheduledStartTime = "09:00",
                    estimatedMinutes = 60,
                    actualMinutesSpent = 0
                )
            )
            db.studyLogDao().insertLog(
                StudyLogEntity(
                    taskId = taskId,
                    subjectId = "physics",
                    sessionMinutes = 25,
                    sessionDate = today.minusDays(1).toString(),
                    timestamp = 1_000L
                )
            )
            db.studyLogDao().insertLog(
                StudyLogEntity(
                    taskId = taskId,
                    subjectId = "physics",
                    sessionMinutes = 20,
                    sessionDate = today.toString(),
                    timestamp = 2_000L
                )
            )
            db.backlogDao().insertBacklog(
                BacklogEntity(
                    id = "bl_${tag}_1",
                    subjectId = "physics",
                    chapterName = "$tag Optics",
                    topicTitle = "$tag Ray Optics",
                    urgency = "HIGH",
                    status = "UNRESOLVED",
                    createdAt = 3_000L
                )
            )
            db.chatDao().insertMessage(
                ChatMessageEntity(
                    role = "user",
                    content = "$tag Question",
                    timestamp = 4_000L
                )
            )
        }
    }

    private suspend fun captureDatabaseSnapshot(db: AppDatabase): String = db.withTransaction {
        listOf(
            db.userProfileDao().getProfile(),
            db.subjectDao().getAllSubjectsSync(),
            db.chapterDao().getAllChaptersSync(),
            db.taskDao().getAllTasksSync(),
            db.studyLogDao().getAllLogsSync(),
            db.backlogDao().getAllBacklogsSync(),
            db.chatDao().getAllMessagesSync()
        ).joinToString("|")
    }

    // 1. Startup during PENDING import waits, then recovers using post-import generation without overwriting imported records.
    @Test
    fun startupDuringPendingImportWaitsAndReconcilesImportedDataAtPostImportGeneration() = runBlocking {
        val db = createDatabase()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val store = ViewModelStore()

        try {
            val session = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            assertEquals(ImportPhase.PENDING, coordinator.importPhase.value)

            val vm = createViewModel(store, repository, autoInitialize = true)
            val startupJob = checkNotNull(vm.startupJob)

            // Initial startup pass hits PENDING -> rejects, records ImportInProgress(PENDING), waits in awaitImportIdle()
            pumpStartupUntilIdleOrDone(startupJob, mainDispatcher, ioDispatcher) {
                vm.lastMutationRejection.value == MutationResult.Rejected.ImportInProgress(ImportPhase.PENDING)
            }
            assertTrue(startupJob.isActive)
            assertNull(db.userProfileDao().getProfile())

            // Commit import replacing DB with imported dataset needing subject & streak reconciliation
            withContext(Dispatchers.IO) {
                coordinator.activateImportAndRunTransaction(db, session) {
                    db.clearAllTables()
                    seedUnreconciledDataset(db, tag = "ImportedPending")
                }
            }
            assertEquals(1L, coordinator.dbGeneration.value)
            assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)

            // Recovery pass wakes via hot importPhase -> IDLE and reconciles at gen=1L
            pumpStartupUntilIdleOrDone(startupJob, mainDispatcher, ioDispatcher)

            assertTrue(startupJob.isCompleted)
            assertNull(vm.lastMutationRejection.value)
            assertEquals("ImportedPending Student", db.userProfileDao().getProfile()?.displayName)
            assertEquals(2, db.userProfileDao().getProfile()?.streakCurrent)
            val physics = db.subjectDao().getSubjectById("physics")!!
            assertEquals("ImportedPending Physics", physics.name)
            assertEquals(2, physics.totalChapters)
            assertEquals(1, physics.completedChapters)
            assertEquals(1, db.taskDao().getAllTasksSync().size)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 2. Startup during ACTIVE import serializes cleanly and completes against post-import data without seeding over it.
    @Test
    fun startupDuringActiveImportSerializesSafelyWithoutMutatingPreImportOrDefaultData() = runBlocking {
        val db = createDatabase()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val store = ViewModelStore()
        val insideActiveImport = CompletableDeferred<Unit>()
        val releaseActiveImport = CompletableDeferred<Unit>()

        try {
            val session = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            val importJob = launch(Dispatchers.IO) {
                coordinator.activateImportAndRunTransaction(db, session) {
                    db.clearAllTables()
                    seedUnreconciledDataset(db, tag = "ActiveImport")
                    insideActiveImport.complete(Unit)
                    releaseActiveImport.await()
                }
            }
            insideActiveImport.await()
            assertEquals(ImportPhase.ACTIVE, coordinator.importPhase.value)

            val seedEntered = CompletableDeferred<Unit>()
            ioDispatcher.onBeforeDispatch = { seq ->
                if (seq == 1) seedEntered.complete(Unit)
            }

            val vm = createViewModel(store, repository, autoInitialize = true)
            val startupJob = checkNotNull(vm.startupJob)
            mainDispatcher.scheduler.runCurrent()
            seedEntered.await()
            ioDispatcher.onBeforeDispatch = null
            assertTrue(startupJob.isActive)

            // Release ACTIVE import commit -> mutex transfers to serialized startup pass at gen=1L
            releaseActiveImport.complete(Unit)
            importJob.join()

            pumpStartupUntilIdleOrDone(startupJob, mainDispatcher, ioDispatcher)

            assertTrue(startupJob.isCompleted)
            assertNull(vm.lastMutationRejection.value)
            assertEquals(1L, coordinator.dbGeneration.value)
            assertEquals("ActiveImport Student", db.userProfileDao().getProfile()?.displayName)
            assertEquals(2, db.userProfileDao().getProfile()?.streakCurrent)
            assertEquals(2, db.subjectDao().getSubjectById("physics")?.totalChapters)
            assertEquals(1, db.subjectDao().getSubjectById("physics")?.completedChapters)
            assertEquals(1, db.taskDao().getAllTasksSync().size)
        } finally {
            ioDispatcher.onBeforeDispatch = null
            releaseActiveImport.complete(Unit)
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 3. PENDING import cancellation/failure returns coordinator to IDLE and recovery seeds the empty database.
    @Test
    fun pendingImportFailureOrCancellationTriggersRecoverySeedingOnEmptyDatabase() = runBlocking {
        val db = createDatabase()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val store = ViewModelStore()

        try {
            val session = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            val vm = createViewModel(store, repository, autoInitialize = true)
            val startupJob = checkNotNull(vm.startupJob)

            pumpStartupUntilIdleOrDone(startupJob, mainDispatcher, ioDispatcher) {
                vm.lastMutationRejection.value == MutationResult.Rejected.ImportInProgress(ImportPhase.PENDING)
            }
            assertNull(db.userProfileDao().getProfile())

            // Cancel PENDING import -> returns to IDLE at gen=0L without seeding
            withContext(Dispatchers.IO) {
                coordinator.endImportAfterFailureOrCancellation(session)
            }
            assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
            assertEquals(0L, coordinator.dbGeneration.value)

            pumpStartupUntilIdleOrDone(startupJob, mainDispatcher, ioDispatcher)

            assertTrue(startupJob.isCompleted)
            assertNull(vm.lastMutationRejection.value)
            assertNotNull(db.userProfileDao().getProfile())
            assertFalse(db.subjectDao().getAllSubjectsSync().isEmpty())
            assertFalse(db.chapterDao().getAllChaptersSync().isEmpty())
            assertFalse(db.taskDao().getAllTasksSync().isEmpty())
            assertFalse(db.backlogDao().getAllBacklogsSync().isEmpty())
            assertFalse(db.chatDao().getAllMessagesSync().isEmpty())
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 4. ACTIVE import failure rolls back uncommitted import writes and startup recovers at still-valid gen=0L.
    @Test
    fun activeImportFailureRollsBackAndStartupRecoversAtExistingGeneration() = runBlocking {
        val db = createDatabase()
        seedUnreconciledDataset(db, tag = "PreFailure")
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val store = ViewModelStore()
        val insideActive = CompletableDeferred<Unit>()
        val failActive = CompletableDeferred<Unit>()

        try {
            val session = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            val importJob = launch(Dispatchers.IO) {
                runCatching {
                    coordinator.activateImportAndRunTransaction(db, session) {
                        db.clearAllTables()
                        insideActive.complete(Unit)
                        failActive.await()
                        throw IllegalStateException("Simulated active import failure")
                    }
                }
            }
            insideActive.await()

            val seedEntered = CompletableDeferred<Unit>()
            ioDispatcher.onBeforeDispatch = { seq ->
                if (seq == 1) seedEntered.complete(Unit)
            }
            val vm = createViewModel(store, repository, autoInitialize = true)
            val startupJob = checkNotNull(vm.startupJob)
            mainDispatcher.scheduler.runCurrent()
            withTimeout(5_000L) {
                seedEntered.await()
            }
            ioDispatcher.onBeforeDispatch = null

            failActive.complete(Unit)
            withTimeout(5_000L) {
                importJob.join()
            }
            assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
            assertEquals(0L, coordinator.dbGeneration.value)

            pumpStartupUntilIdleOrDone(startupJob, mainDispatcher, ioDispatcher)

            assertTrue(startupJob.isCompleted)
            assertNull(vm.lastMutationRejection.value)
            assertEquals("PreFailure Student", db.userProfileDao().getProfile()?.displayName)
            assertEquals(2, db.userProfileDao().getProfile()?.streakCurrent)
            assertEquals(2, db.subjectDao().getSubjectById("physics")?.totalChapters)
            assertEquals(1, db.subjectDao().getSubjectById("physics")?.completedChapters)
        } finally {
            ioDispatcher.onBeforeDispatch = null
            failActive.complete(Unit)
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 5. Import preempting between initial seed and reconciliation rejects initial reconciliation and recovers at gen=1L.
    @Test
    fun importPreemptionBetweenSeedAndReconciliationRecoversAtPostImportGeneration() = runBlocking {
        val db = createDatabase()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val store = ViewModelStore()
        val pausedBeforeCounts = CompletableDeferred<Unit>()
        val releaseCounts = CompletableDeferred<Unit>()

        try {
            // Dispatches 1 & 2 are initializeDatabaseIfEmpty entry + withTransaction resume; dispatch 3 is reconcileSubjectCounts entry (mutex free).
            ioDispatcher.onBeforeDispatch = { seq ->
                if (seq == 3) {
                    pausedBeforeCounts.complete(Unit)
                    releaseCounts.await()
                }
            }

            val vm = createViewModel(store, repository, autoInitialize = true)
            val startupJob = checkNotNull(vm.startupJob)
            mainDispatcher.scheduler.runCurrent()
            // Drain dispatch #1 (seed entry) and dispatch #2 (withTransaction resume), then #3 pauses pre-reconcileSubjectCounts
            ioDispatcher.awaitNextDispatchCompleted()
            mainDispatcher.scheduler.runCurrent()
            ioDispatcher.awaitNextDispatchCompleted()
            mainDispatcher.scheduler.runCurrent()
            withTimeout(5_000L) {
                pausedBeforeCounts.await()
            }
            ioDispatcher.onBeforeDispatch = null

            // While paused between seed and reconcileSubjectCounts (mutex free), begin PENDING import
            val session = withTimeout(5_000L) {
                (coordinator.beginImport() as ImportBeginResult.Acquired).session
            }
            releaseCounts.complete(Unit)

            // reconcileSubjectCounts(0) sees PENDING -> rejects; recovery awaits IDLE
            pumpStartupUntilIdleOrDone(startupJob, mainDispatcher, ioDispatcher) {
                vm.lastMutationRejection.value == MutationResult.Rejected.ImportInProgress(ImportPhase.PENDING)
            }
            assertTrue(startupJob.isActive)

            // Commit import bumping gen 0 -> 1 with unreconciled imported data
            withContext(Dispatchers.IO) {
                coordinator.activateImportAndRunTransaction(db, session) {
                    db.clearAllTables()
                    seedUnreconciledDataset(db, tag = "PreemptedGen1")
                }
            }
            assertEquals(1L, coordinator.dbGeneration.value)

            // Recovery pass obtains resultingGeneration = 1L and reconciles imported data
            pumpStartupUntilIdleOrDone(startupJob, mainDispatcher, ioDispatcher)

            assertTrue(startupJob.isCompleted)
            assertNull(vm.lastMutationRejection.value)
            assertEquals("PreemptedGen1 Student", db.userProfileDao().getProfile()?.displayName)
            assertEquals(2, db.userProfileDao().getProfile()?.streakCurrent)
            assertEquals(2, db.subjectDao().getSubjectById("physics")?.totalChapters)
            assertEquals(1, db.subjectDao().getSubjectById("physics")?.completedChapters)
        } finally {
            ioDispatcher.onBeforeDispatch = null
            releaseCounts.complete(Unit)
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 6. Second import preempting the single recovery pass records rejection and terminates safely without looping.
    @Test
    fun secondImportPreemptingRecoveryStopsAfterBoundedSingleRecoveryPass() = runBlocking {
        val db = createDatabase()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val store = ViewModelStore()
        val recoveryEntered = CompletableDeferred<Unit>()
        val releaseRecovery = CompletableDeferred<Unit>()

        try {
            // Import #1 PENDING blocks initial startup pass (dispatch #1)
            val session1 = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            val vm = createViewModel(store, repository, autoInitialize = true)
            val startupJob = checkNotNull(vm.startupJob)

            pumpStartupUntilIdleOrDone(startupJob, mainDispatcher, ioDispatcher) {
                vm.lastMutationRejection.value == MutationResult.Rejected.ImportInProgress(ImportPhase.PENDING)
            }
            assertEquals(1, ioDispatcher.totalDispatches)

            // Arm gate on dispatch #2 (recovery pass entry) before Import #1 finishes
            ioDispatcher.onBeforeDispatch = { seq ->
                if (seq == 2) {
                    recoveryEntered.complete(Unit)
                    releaseRecovery.await()
                }
            }

            // Finish Import #1 -> wakes awaitImportIdle() into the single recovery pass
            withContext(Dispatchers.IO) {
                coordinator.activateImportAndRunTransaction(db, session1) {
                    db.clearAllTables()
                    seedUnreconciledDataset(db, tag = "ImportOne")
                }
            }
            mainDispatcher.scheduler.runCurrent()
            withTimeout(5_000L) {
                recoveryEntered.await()
            }
            ioDispatcher.onBeforeDispatch = null

            // Start Import #2 while recovery pass is starting -> preempts recovery pass!
            val session2 = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            releaseRecovery.complete(Unit)

            pumpStartupUntilIdleOrDone(startupJob, mainDispatcher, ioDispatcher)

            assertTrue(startupJob.isCompleted)
            assertEquals(
                MutationResult.Rejected.ImportInProgress(ImportPhase.PENDING),
                vm.lastMutationRejection.value
            )
            assertEquals(2, ioDispatcher.totalDispatches)

            // Complete Import #2 to IDLE -> startup must NOT resume or loop with a 3rd pass
            withContext(Dispatchers.IO) {
                coordinator.activateImportAndRunTransaction(db, session2) {
                    db.clearAllTables()
                    seedUnreconciledDataset(db, tag = "ImportTwo")
                }
            }
            mainDispatcher.scheduler.advanceUntilIdle()

            assertEquals(2, ioDispatcher.totalDispatches)
            assertEquals(
                MutationResult.Rejected.ImportInProgress(ImportPhase.PENDING),
                vm.lastMutationRejection.value
            )
            // Unreconciled ImportTwo values prove no 3rd startup pass executed
            assertEquals(99, db.subjectDao().getSubjectById("physics")?.totalChapters)
        } finally {
            ioDispatcher.onBeforeDispatch = null
            releaseRecovery.complete(Unit)
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 7. ViewModel recreation during PENDING import cancels old startup job cleanly and new ViewModel recovers once IDLE.
    @Test
    fun viewModelRecreationDuringImportCancelsOldScopeAndRecoversInNewViewModel() = runBlocking {
        val db = createDatabase()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val store1 = ViewModelStore()
        val store2 = ViewModelStore()

        try {
            val session = (coordinator.beginImport() as ImportBeginResult.Acquired).session

            val vm1 = createViewModel(store1, repository, autoInitialize = true)
            val job1 = checkNotNull(vm1.startupJob)
            pumpStartupUntilIdleOrDone(job1, mainDispatcher, ioDispatcher) {
                vm1.lastMutationRejection.value == MutationResult.Rejected.ImportInProgress(ImportPhase.PENDING)
            }
            assertTrue(job1.isActive)

            // Simulate configuration change / ViewModel recreation while import is still PENDING
            store1.clear()
            mainDispatcher.scheduler.runCurrent()
            assertTrue(job1.isCancelled)

            val vm2 = createViewModel(store2, repository, autoInitialize = true)
            val job2 = checkNotNull(vm2.startupJob)
            pumpStartupUntilIdleOrDone(job2, mainDispatcher, ioDispatcher) {
                vm2.lastMutationRejection.value == MutationResult.Rejected.ImportInProgress(ImportPhase.PENDING)
            }
            val dispatchesBeforeCommit = ioDispatcher.totalDispatches

            withContext(Dispatchers.IO) {
                coordinator.activateImportAndRunTransaction(db, session) {
                    db.clearAllTables()
                    seedUnreconciledDataset(db, tag = "RecreatedVm")
                }
            }

            pumpStartupUntilIdleOrDone(job2, mainDispatcher, ioDispatcher)

            assertTrue(job2.isCompleted)
            assertNull(vm2.lastMutationRejection.value)
            assertEquals("RecreatedVm Student", db.userProfileDao().getProfile()?.displayName)
            assertEquals(2, db.subjectDao().getSubjectById("physics")?.totalChapters)
            // Cancelled vm1 never ran recovery; only vm2 executed its single recovery pass (3 calls x 2 dispatches w/ withTransaction)
            assertEquals(
                MutationResult.Rejected.ImportInProgress(ImportPhase.PENDING),
                vm1.lastMutationRejection.value
            )
            assertEquals(dispatchesBeforeCommit + 6, ioDispatcher.totalDispatches)
        } finally {
            store1.clear()
            store2.clear()
            Dispatchers.resetMain()
        }
    }

    // 8. Already initialized and reconciled database remains idempotent and duplicate startup triggers create no extra job.
    @Test
    fun alreadyReconciledDatabaseRemainsIdempotentAndDuplicateInitDoesNotCreateExtraJob() = runBlocking {
        val db = createDatabase()
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val store1 = ViewModelStore()
        val store2 = ViewModelStore()

        try {
            // Initial ViewModel seeds and reconciles DB
            val vm1 = createViewModel(store1, repository, autoInitialize = true)
            val firstJob = checkNotNull(vm1.startupJob)
            vm1.ensureStartupInitialized()
            assertSame(firstJob, vm1.startupJob)
            pumpStartupUntilIdleOrDone(firstJob, mainDispatcher, ioDispatcher)
            assertNull(vm1.lastMutationRejection.value)
            val dispatchesAfterFirstInit = ioDispatcher.totalDispatches
            assertTrue(dispatchesAfterFirstInit > 0)

            // Repeated trigger on same VM must not spawn a second job
            vm1.ensureStartupInitialized()
            assertSame(firstJob, vm1.startupJob)
            assertEquals(dispatchesAfterFirstInit, ioDispatcher.totalDispatches)

            val baselineSnapshot = captureDatabaseSnapshot(db)

            // Fresh ViewModel startup against already seeded & reconciled DB introduces zero changes
            val vm2 = createViewModel(store2, repository, autoInitialize = true)
            val secondJob = checkNotNull(vm2.startupJob)
            pumpStartupUntilIdleOrDone(secondJob, mainDispatcher, ioDispatcher)
            assertNull(vm2.lastMutationRejection.value)
            assertEquals(baselineSnapshot, captureDatabaseSnapshot(db))
        } finally {
            store1.clear()
            store2.clear()
            Dispatchers.resetMain()
        }
    }

    // 9. Pomodoro start during PENDING and ACTIVE import rejects cleanly without timer start or generation fabrication.
    @Test
    fun startPomodoroDuringPendingAndActiveImportRejectsWithoutStartingTimerOrMutatingDb() = runBlocking {
        val db = createDatabase()
        seedUnreconciledDataset(db, tag = "PomBlocked")
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val repository = StudyRepository(db, Dispatchers.IO)
        val mainDispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val store = ViewModelStore()

        try {
            val vm = createViewModel(store, repository, autoInitialize = false)
            val collectJob = launch { vm.versionedSnapshotState.collect {} }
            try {
                val ready = withTimeout(5_000L) {
                    vm.versionedSnapshotState.first { it is VersionedSnapshotState.Ready }
                        as VersionedSnapshotState.Ready
                }
                val task = ready.snapshot.tasks.single()
                val displayedGeneration = ready.snapshot.generation
                val initialLogCount = db.studyLogDao().getAllLogsSync().size

                // A. PENDING import rejects immediately via hot coordinator.importPhase
                val pendingSession = (coordinator.beginImport() as ImportBeginResult.Acquired).session
                assertEquals(ImportPhase.PENDING, coordinator.importPhase.value)

                vm.startPomodoroForTask(
                    task,
                    expectedGeneration = displayedGeneration,
                    durationMinutes = 25
                )
                assertFalse(vm.hasActivePomodoroSession.value)
                assertFalse(vm.isPomodoroRunning.value)
                assertNull(vm.activePomodoroTask.value)
                assertEquals(
                    MutationResult.Rejected.ImportInProgress(ImportPhase.PENDING),
                    vm.lastMutationRejection.value
                )

                // Transition to ACTIVE import and hold mutex
                val insideActive = CompletableDeferred<Unit>()
                val releaseActive = CompletableDeferred<Unit>()
                val activeJob = launch(Dispatchers.IO) {
                    coordinator.activateImportAndRunTransaction(db, pendingSession) {
                        insideActive.complete(Unit)
                        releaseActive.await()
                    }
                }
                insideActive.await()
                assertEquals(ImportPhase.ACTIVE, coordinator.importPhase.value)

                // B. ACTIVE import also rejects immediately via hot coordinator.importPhase
                vm.startPomodoroForTask(
                    task,
                    expectedGeneration = displayedGeneration,
                    durationMinutes = null
                )
                assertFalse(vm.hasActivePomodoroSession.value)
                assertFalse(vm.isPomodoroRunning.value)
                assertNull(vm.activePomodoroTask.value)
                assertEquals(
                    MutationResult.Rejected.ImportInProgress(ImportPhase.ACTIVE),
                    vm.lastMutationRejection.value
                )

                releaseActive.complete(Unit)
                activeJob.join()
                withTimeout(5_000L) {
                    vm.versionedSnapshotState.first { it is VersionedSnapshotState.Ready }
                }
                assertEquals(initialLogCount, db.studyLogDao().getAllLogsSync().size)
            } finally {
                collectJob.cancelAndJoin()
            }
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 10. Cold-ViewModel Pomodoro start during Loading is rejected cleanly (no session, no log); Ready-state resolves duration & captures generation.
    @Test
    fun pomodoroColdViewModelRejectsDuringLoadingAndResolvesAfterReady() = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now()
        db.withTransaction {
            db.userProfileDao().insertOrUpdate(
                UserProfileEntity(
                    id = 1L,
                    displayName = "ColdVM Student",
                    onboardingCompleted = true,
                    lastActiveDate = today.toString()
                )
            )
            val taskId = db.taskDao().insertTask(
                TaskEntity(
                    subjectId = "physics",
                    title = "Cold Task",
                    status = "IN_PROGRESS",
                    scheduledDate = today.toString(),
                    estimatedMinutes = 60
                )
            )
            db.studyLogDao().insertLog(
                StudyLogEntity(
                    taskId = taskId,
                    subjectId = "physics",
                    sessionMinutes = 25,
                    sessionDate = today.toString(),
                    timestamp = 1_000L
                )
            )
        }
        val task = db.taskDao().getAllTasksSync().single()
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val store = ViewModelStore()

        try {
            // versionedSnapshotState is NOT collected -> stays Loading
            val coldVm = createViewModel(store, repository, autoInitialize = false)
            assertEquals(VersionedSnapshotState.Loading, coldVm.versionedSnapshotState.value)

            // Part A: Loading + durationMinutes == null MUST reject cleanly (no cold DB lookup, no session, no log)
            coldVm.startPomodoroForTask(task, expectedGeneration = 0L, durationMinutes = null)
            mainDispatcher.scheduler.advanceTimeBy(120_000L)
            mainDispatcher.scheduler.runCurrent()
            coldVm.finishPomodoroSession()
            mainDispatcher.scheduler.advanceUntilIdle()

            assertFalse(coldVm.hasActivePomodoroSession.value)
            assertFalse(coldVm.isPomodoroRunning.value)
            assertNull(coldVm.activePomodoroTask.value)
            assertEquals(0, ioDispatcher.totalDispatches)
            assertEquals(1, db.studyLogDao().getAllLogsSync().size)

            // Part B: Loading + explicit durationMinutes = 40 MUST also reject cleanly (no fabricated gen, no session, no log)
            coldVm.startPomodoroForTask(task, expectedGeneration = 0L, durationMinutes = 40)
            mainDispatcher.scheduler.advanceTimeBy(60_000L)
            mainDispatcher.scheduler.runCurrent()
            coldVm.finishPomodoroSession()
            mainDispatcher.scheduler.advanceUntilIdle()

            assertFalse(coldVm.hasActivePomodoroSession.value)
            assertFalse(coldVm.isPomodoroRunning.value)
            assertNull(coldVm.activePomodoroTask.value)
            assertEquals(1, db.studyLogDao().getAllLogsSync().size)

            // Part C: Once Ready, valid expectedGeneration resolves 35m duration from snapshot and records 2m session;
            // stale generation rejects cleanly.
            val collectJob = launch(start = CoroutineStart.UNDISPATCHED) {
                coldVm.versionedSnapshotState.collect {}
            }
            try {
                pumpUntil(mainDispatcher, ioDispatcher) {
                    coldVm.versionedSnapshotState.value is VersionedSnapshotState.Ready
                }
                val readySnapshot = (coldVm.versionedSnapshotState.value as VersionedSnapshotState.Ready).snapshot
                val gen = readySnapshot.generation

                // Stale expectedGeneration rejected before starting
                coldVm.startPomodoroForTask(task, expectedGeneration = gen + 1L, durationMinutes = 25)
                assertFalse(coldVm.hasActivePomodoroSession.value)
                assertNull(coldVm.activePomodoroTask.value)
                assertEquals(
                    MutationResult.Rejected.StaleGeneration(expected = gen + 1L, actual = gen),
                    coldVm.lastMutationRejection.value
                )

                // Valid Ready expectedGeneration starts with resolved 35m remaining and records 2m study log
                coldVm.startPomodoroForTask(task, expectedGeneration = gen, durationMinutes = null)
                assertTrue(coldVm.hasActivePomodoroSession.value)
                assertEquals(35 * 60, coldVm.pomodoroTotalSeconds.value)

                mainDispatcher.scheduler.advanceTimeBy(120_000L)
                mainDispatcher.scheduler.runCurrent()
                coldVm.finishPomodoroSession()
                pumpUntil(mainDispatcher, ioDispatcher) {
                    db.studyLogDao().getAllLogsSync().size == 2 &&
                        coldVm.lastMutationRejection.value == null
                }

                assertNull(coldVm.lastMutationRejection.value)
                val logsAfterFinish = db.studyLogDao().getAllLogsSync()
                assertEquals(2, logsAfterFinish.size)
                assertTrue(logsAfterFinish.any { it.taskId == task.id && it.sessionMinutes == 2 })
            } finally {
                collectJob.cancelAndJoin()
            }
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 11. If import commits after Pomodoro starts, finishing with captured pre-import generation is rejected with zero writes.
    @Test
    fun pomodoroStartImportRaceRejectsFinishWithCapturedPreImportGeneration() = runBlocking {
        val db = createDatabase()
        seedUnreconciledDataset(db, tag = "RacePre")
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val store = ViewModelStore()

        try {
            val vm = createViewModel(store, repository, autoInitialize = false)
            val collectJob = launch(start = CoroutineStart.UNDISPATCHED) {
                vm.versionedSnapshotState.collect {}
            }
            try {
                pumpUntil(mainDispatcher, ioDispatcher) {
                    vm.versionedSnapshotState.value is VersionedSnapshotState.Ready
                }
                val readySnapshot = (vm.versionedSnapshotState.value as VersionedSnapshotState.Ready).snapshot
                val task = readySnapshot.tasks.single()

                vm.startPomodoroForTask(
                    task,
                    expectedGeneration = readySnapshot.generation,
                    durationMinutes = 25
                )
                assertTrue(vm.hasActivePomodoroSession.value)
                mainDispatcher.scheduler.advanceTimeBy(120_000L)
                mainDispatcher.scheduler.runCurrent()

                // Intervening import commits generation 0 -> 1
                withContext(Dispatchers.IO) {
                    val session = (coordinator.beginImport() as ImportBeginResult.Acquired).session
                    coordinator.activateImportAndRunTransaction(db, session) {
                        db.clearAllTables()
                        seedUnreconciledDataset(db, tag = "RaceImported")
                    }
                }
                val postImportLogCount = db.studyLogDao().getAllLogsSync().size

                vm.finishPomodoroSession()
                pumpUntil(mainDispatcher, ioDispatcher) {
                    vm.lastMutationRejection.value != null
                }

                assertEquals(
                    MutationResult.Rejected.StaleGeneration(expected = 0L, actual = 1L),
                    vm.lastMutationRejection.value
                )
                assertEquals(postImportLogCount, db.studyLogDao().getAllLogsSync().size)
            } finally {
                collectJob.cancelAndJoin()
            }
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 12. MainActivity Pomodoro dialog opens only when hasActivePomodoroSession is true (rejected start stays closed).
    @Test
    fun mainActivityPomodoroDialogOpensOnAcceptedStartAndStaysClosedWhenRejectedDuringImport() {
        val db = createDatabase()
        runBlocking {
            seedUnreconciledDataset(db, tag = "UiGate", onboarded = true)
        }
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val repository = StudyRepository(db)
        val app = context as Application
        val viewModel = StudyViewModel(app, repository, autoInitialize = false)

        composeTestRule.setContent {
            MyApplicationTheme {
                SmartStudyApp(viewModel = viewModel)
            }
        }

        composeTestRule.waitUntil(timeoutMillis = 5_000L) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            composeTestRule.onAllNodesWithTag("dashboard_screen")
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithTag("dashboard_screen")
            .performScrollToNode(hasTestTag("start_pomodoro_next_up_button"))
        composeTestRule.onNodeWithTag("start_pomodoro_next_up_button").assertIsDisplayed()

        // Start PENDING import -> preserved snapshot keeps Dashboard button visible, but start must reject & NOT open dialog
        val session = runBlocking {
            (coordinator.beginImport() as ImportBeginResult.Acquired).session
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("start_pomodoro_next_up_button").performClick()
        composeTestRule.runOnIdle {
            assertFalse(viewModel.hasActivePomodoroSession.value)
            assertEquals(
                MutationResult.Rejected.ImportInProgress(ImportPhase.PENDING),
                viewModel.lastMutationRejection.value
            )
        }
        composeTestRule.onAllNodesWithTag("pomodoro_dialog").assertCountEquals(0)

        // Cancel import -> returns to IDLE -> clicking Start Pomodoro succeeds and opens dialog
        runBlocking {
            coordinator.endImportAfterFailureOrCancellation(session)
        }
        composeTestRule.waitUntil(timeoutMillis = 5_000L) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            viewModel.versionedSnapshotState.value is VersionedSnapshotState.Ready
        }

        composeTestRule.onNodeWithTag("start_pomodoro_next_up_button").performClick()
        composeTestRule.runOnIdle {
            assertTrue(viewModel.hasActivePomodoroSession.value)
        }
        composeTestRule.onNodeWithTag("pomodoro_dialog").assertIsDisplayed()
        composeTestRule.onNodeWithTag("pomodoro_dismiss_session_button")
            .performScrollTo()
            .performClick()
        composeTestRule.runOnIdle {
            assertFalse(viewModel.hasActivePomodoroSession.value)
        }
    }

    // 13. Full import completing between seed and reconciliation yields StaleGeneration and triggers single recovery at new generation while IDLE.
    @Test
    fun startupRecoveryTriggersForStaleGenerationBetweenSeedAndReconciliationAndRecoversAtPostImportGeneration() = runBlocking {
        val db = createDatabase()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val store = ViewModelStore()
        val pausedBeforeCounts = CompletableDeferred<Unit>()
        val releaseCounts = CompletableDeferred<Unit>()

        try {
            // Dispatches 1 & 2 are initializeDatabaseIfEmpty entry + withTransaction resume; dispatch 3 is reconcileSubjectCounts entry.
            ioDispatcher.onBeforeDispatch = { seq ->
                if (seq == 3) {
                    pausedBeforeCounts.complete(Unit)
                    releaseCounts.await()
                }
            }

            val vm = createViewModel(store, repository, autoInitialize = true)
            val startupJob = checkNotNull(vm.startupJob)
            mainDispatcher.scheduler.runCurrent()
            ioDispatcher.awaitNextDispatchCompleted()
            mainDispatcher.scheduler.runCurrent()
            ioDispatcher.awaitNextDispatchCompleted()
            mainDispatcher.scheduler.runCurrent()
            withTimeout(5_000L) {
                pausedBeforeCounts.await()
            }
            ioDispatcher.onBeforeDispatch = null

            // Complete an entire import (PENDING -> ACTIVE -> IDLE, gen 0 -> 1) before reconcileSubjectCounts(0) enters coordinator.
            withContext(Dispatchers.IO) {
                val session = (coordinator.beginImport() as ImportBeginResult.Acquired).session
                coordinator.activateImportAndRunTransaction(db, session) {
                    db.clearAllTables()
                    seedUnreconciledDataset(db, tag = "StaleBetweenSeed")
                }
            }
            assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
            assertEquals(1L, coordinator.dbGeneration.value)

            // Releasing reconcileSubjectCounts(0) yields Rejected.StaleGeneration(0, 1); recovery must run despite already-IDLE phase.
            releaseCounts.complete(Unit)
            pumpStartupUntilIdleOrDone(startupJob, mainDispatcher, ioDispatcher)

            assertTrue(startupJob.isCompleted)
            assertNull(vm.lastMutationRejection.value)
            assertEquals("StaleBetweenSeed Student", db.userProfileDao().getProfile()?.displayName)
            assertEquals(2, db.userProfileDao().getProfile()?.streakCurrent)
            assertEquals(2, db.subjectDao().getSubjectById("physics")?.totalChapters)
            assertEquals(1, db.subjectDao().getSubjectById("physics")?.completedChapters)
        } finally {
            ioDispatcher.onBeforeDispatch = null
            releaseCounts.complete(Unit)
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 14. Startup recovery classification is explicitly restricted to ImportInProgress and StaleGeneration under the sealed Rejected hierarchy.
    @Test
    fun startupRecoveryClassifierExplicitlyRestrictsRetryToApprovedRejectionSubtypes() = runBlocking {
        // MutationResult.Rejected is a sealed class whose only permitted subclasses are ImportInProgress and StaleGeneration,
        // so an unrelated Rejected subtype cannot exist without failing compilation of the exhaustive `when` in shouldAttemptStartupRecovery.
        val declaredRejectionSubtypes = MutationResult.Rejected::class.java.declaredClasses
            .map { it.simpleName }
            .toSet()
        assertEquals(setOf("ImportInProgress", "StaleGeneration"), declaredRejectionSubtypes)

        assertTrue(
            StudyViewModel.shouldAttemptStartupRecovery(
                MutationResult.Rejected.ImportInProgress(ImportPhase.PENDING)
            )
        )
        assertTrue(
            StudyViewModel.shouldAttemptStartupRecovery(
                MutationResult.Rejected.ImportInProgress(ImportPhase.ACTIVE)
            )
        )
        assertTrue(
            StudyViewModel.shouldAttemptStartupRecovery(
                MutationResult.Rejected.ImportInProgress(ImportPhase.IDLE)
            )
        )
        assertTrue(
            StudyViewModel.shouldAttemptStartupRecovery(
                MutationResult.Rejected.StaleGeneration(expected = 0L, actual = 1L)
            )
        )
        assertFalse(
            StudyViewModel.shouldAttemptStartupRecovery(
                MutationResult.Success(value = Unit, resultingGeneration = 0L)
            )
        )

        // End-to-end Success startup outcome executes only the initial pass (no recovery pass).
        val db = createDatabase()
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val store = ViewModelStore()
        try {
            val vm = createViewModel(store, repository, autoInitialize = true)
            val job = checkNotNull(vm.startupJob)
            pumpStartupUntilIdleOrDone(job, mainDispatcher, ioDispatcher)

            assertTrue(job.isCompleted)
            assertNull(vm.lastMutationRejection.value)
            // Single pass = 3 repository calls (seed, counts, streak) x 2 IO dispatches each = 6 total dispatches
            assertEquals(6, ioDispatcher.totalDispatches)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }
}

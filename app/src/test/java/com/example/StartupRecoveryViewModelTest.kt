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
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewModelScope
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
import com.example.data.repository.BacklogRecoveryManager
import com.example.data.repository.BacklogValidationResult
import com.example.data.repository.StudyRepository
import com.example.ui.theme.MyApplicationTheme
import com.example.viewmodel.PomodoroClock
import com.example.viewmodel.StudyViewModel
import com.example.viewmodel.SystemPomodoroClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainCoroutineDispatcher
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
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import android.content.Intent
import android.content.pm.ProviderInfo
import android.content.pm.ResolveInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import android.provider.OpenableColumns
import android.system.Os
import com.example.data.export.BackupCacheTempRegistry
import com.example.data.export.ExportBacklog
import com.example.data.export.ExportChapter
import com.example.data.export.ExportChatMessage
import com.example.data.export.ExportRecordCounts
import com.example.data.export.ExportStudyLog
import com.example.data.export.ExportSubject
import com.example.data.export.ExportTablesData
import com.example.data.export.ExportTask
import com.example.data.export.ExportUserProfile
import com.example.data.export.StudyDataExportDocument
import com.example.data.export.StudyDataExporter
import com.example.data.export.StudyDataImporter
import com.example.data.export.StudyExportResult
import com.example.data.export.StudyImportFailureReason
import com.example.data.export.StudyImportStageResult
import com.example.viewmodel.StudyImportUiState
import com.squareup.moshi.Moshi
import org.robolectric.Robolectric
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileNotFoundException
import java.io.FilterOutputStream
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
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
        autoInitialize: Boolean = true,
        savedStateHandle: SavedStateHandle = SavedStateHandle(),
        pomodoroClock: PomodoroClock = SystemPomodoroClock
    ): StudyViewModel {
        val app = context as Application
        return ViewModelProvider(
            object : ViewModelStoreOwner {
                override val viewModelStore: ViewModelStore = store
            },
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return StudyViewModel(
                        application = app,
                        repository = repository,
                        autoInitialize = autoInitialize,
                        savedStateHandle = savedStateHandle,
                        pomodoroClock = pomodoroClock
                    ) as T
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
            val coldVm = createViewModel(
                store = store,
                repository = repository,
                autoInitialize = false,
                pomodoroClock = PomodoroClock { mainDispatcher.scheduler.currentTime }
            )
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
            val vm = createViewModel(
                store = store,
                repository = repository,
                autoInitialize = false,
                pomodoroClock = PomodoroClock { mainDispatcher.scheduler.currentTime }
            )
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
                assertTrue("Rejected stale-generation finish must preserve active session", vm.hasActivePomodoroSession.value)
                assertEquals(23 * 60, vm.pomodoroRemainingSeconds.value)
                assertEquals(task.id, vm.activePomodoroTask.value?.id)
                assertFalse(vm.isSavingPomodoro.value)
                assertNotNull(vm.pomodoroSaveError.value)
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
        composeTestRule.waitUntil(timeoutMillis = 5_000L) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            composeTestRule.onAllNodesWithTag("mutation_rejection_snackbar_host")
                .fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText("Dismiss").performClick()
        composeTestRule.waitForIdle()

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

    // 15. Startup cleanup deletes orphaned import/export temp files without touching unrelated cache files, symlinks, or repository.ioDispatcher.
    @Test
    fun startupOrphanCleanup_removesOrphanedTempFilesWithoutTouchingUnrelatedCacheSymlinksOrStartupDispatches(): Unit = runBlocking {
        val db = createDatabase()
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val store = ViewModelStore()

        val importsDir = File(context.cacheDir, StudyDataImporter.IMPORTS_CACHE_DIR_NAME).apply {
            deleteRecursively()
            mkdirs()
        }
        context.cacheDir.listFiles()
            ?.filter { it.name.startsWith("smartstudy_export_") || it.name.startsWith("unrelated_") || it.name.startsWith("symlink_outside_") }
            ?.forEach { it.deleteRecursively() }

        val deadStage1 = File(importsDir, "staged_dead_orphan_1.json").apply { writeText("{\"orphan\":1}") }
        val deadStage2 = File(importsDir, "staged_dead_orphan_2.json").apply { writeText("{\"orphan\":2}") }
        val deadExport = File(context.cacheDir, "smartstudy_export_dead_orphan_1.json").apply { writeText("{\"export\":1}") }
        val unrelatedRootFile = File(context.cacheDir, "unrelated_cache.txt").apply { writeText("keep-root") }
        val unrelatedImportChild = File(importsDir, "unrelated_note.txt").apply { writeText("keep-imports-child") }

        val outsideDir = File(context.cacheDir, "symlink_outside_target_${System.nanoTime()}").apply { mkdirs() }
        val outsideSecret = File(outsideDir, "secret.json").apply { writeText("{\"secret\":true}") }
        val symlinkInImports = File(importsDir, "staged_symlink_escape.json")
        val symlinkInCache = File(context.cacheDir, "smartstudy_export_symlink_escape.json")
        val importSymlinkCreated = runCatching {
            java.nio.file.Files.createSymbolicLink(symlinkInImports.toPath(), outsideSecret.toPath())
            true
        }.getOrDefault(false)
        val exportSymlinkCreated = runCatching {
            java.nio.file.Files.createSymbolicLink(symlinkInCache.toPath(), outsideSecret.toPath())
            true
        }.getOrDefault(false)

        try {
            val vm = createViewModel(store, repository, autoInitialize = true)
            val startupJob = checkNotNull(vm.startupJob)
            val cleanupJob = checkNotNull(vm.startupOrphanCleanupJob)

            pumpStartupUntilIdleOrDone(startupJob, mainDispatcher, ioDispatcher)
            withTimeout(5_000L) { cleanupJob.join() }

            assertFalse("Orphan staged import 1 should be deleted", deadStage1.exists())
            assertFalse("Orphan staged import 2 should be deleted", deadStage2.exists())
            assertFalse("Orphan staged export should be deleted", deadExport.exists())

            assertTrue("Unrelated root cache file must remain intact", unrelatedRootFile.exists())
            assertTrue("Unrelated child inside imports dir must remain intact", unrelatedImportChild.exists())
            assertTrue("External target outside cache must remain untouched", outsideSecret.exists())
            if (importSymlinkCreated) {
                assertTrue("Symlink inside imports must not be followed/deleted", java.nio.file.Files.isSymbolicLink(symlinkInImports.toPath()))
            }
            if (exportSymlinkCreated) {
                assertTrue("Symlink inside cache must not be followed/deleted", java.nio.file.Files.isSymbolicLink(symlinkInCache.toPath()))
            }

            // Cleanup runs on its own cleanupDispatcher and never perturbs repository.ioDispatcher
            assertEquals(6, ioDispatcher.totalDispatches)
        } finally {
            store.clear()
            Dispatchers.resetMain()
            symlinkInImports.delete()
            symlinkInCache.delete()
            unrelatedRootFile.delete()
            importsDir.deleteRecursively()
            outsideDir.deleteRecursively()
        }
    }

    // 16. Startup cleanup protects active in-process staging, export temp files, and preserved previews while removing dead orphans.
    @Test
    fun startupOrphanCleanup_protectsActiveInProcessTempFilesAndPreservedPreviewsWhileRemovingDeadOrphans(): Unit = runBlocking {
        val db = createDatabase()
        seedUnreconciledDataset(db, tag = "OrphanGuard")
        val repository = StudyRepository(db, Dispatchers.IO)

        val importsDir = File(context.cacheDir, StudyDataImporter.IMPORTS_CACHE_DIR_NAME).apply {
            deleteRecursively()
            mkdirs()
        }
        context.cacheDir.listFiles()
            ?.filter { it.name.startsWith("smartstudy_export_") }
            ?.forEach { it.delete() }

        CleanupTestSafDocumentsProvider.reset()
        val providerInfo = ProviderInfo().apply {
            authority = CLEANUP_TEST_SAF_AUTHORITY
            packageName = context.packageName
            name = CleanupTestSafDocumentsProvider::class.java.name
            exported = true
            grantUriPermissions = true
            readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
            writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
        }
        Robolectric.buildContentProvider(CleanupTestSafDocumentsProvider::class.java).create(providerInfo)
        Shadows.shadowOf(context.packageManager).addResolveInfoForIntent(
            Intent(DocumentsContract.PROVIDER_INTERFACE),
            ResolveInfo().apply { this.providerInfo = providerInfo }
        )

        val validJsonBytes = buildMinimalBackupJson("Orphan Guard").toByteArray(Charsets.UTF_8)
        val previewReadyUri = CleanupTestSafDocumentsProvider.putImmediateDocument(
            docId = "preview_ready_doc",
            displayName = "preview_ready.json",
            content = validJsonBytes
        )
        val enteredStagingRead = CompletableDeferred<Unit>()
        val releaseStagingRead = CompletableDeferred<Unit>()
        val activeStagingUri = CleanupTestSafDocumentsProvider.putLatchedDocument(
            docId = "latched_staging_doc",
            displayName = "latched_staging.json",
            content = validJsonBytes,
            onBeforeComplete = {
                enteredStagingRead.complete(Unit)
                runBlocking { releaseStagingRead.await() }
            }
        )

        val enteredExportWrite = CompletableDeferred<Unit>()
        val releaseExportWrite = CompletableDeferred<Unit>()
        val exportOutDir = File(context.cacheDir, "export_dest_${System.nanoTime()}").apply { mkdirs() }
        val exportDestFile = File(exportOutDir, "backup_dest.json")
        val exporter = StudyDataExporter(
            database = db,
            cacheDir = context.cacheDir,
            appContext = context,
            ioDispatcher = Dispatchers.IO,
            outputStreamWrapper = { delegate ->
                object : FilterOutputStream(delegate) {
                    private var blockedOnce = false
                    override fun write(b: ByteArray, off: Int, len: Int) {
                        if (!blockedOnce) {
                            blockedOnce = true
                            enteredExportWrite.complete(Unit)
                            runBlocking { releaseExportWrite.await() }
                        }
                        out.write(b, off, len)
                    }
                }
            }
        )

        val importer = StudyDataImporter(cacheDir = context.cacheDir, ioDispatcher = Dispatchers.IO)
        val mainDispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val store = ViewModelStore()

        var previewResult: StudyImportStageResult.PreviewReady? = null
        var activeStageResult: StudyImportStageResult? = null
        try {
            // 1. Complete staging #1 so a live PreviewReady staged file sits in <cacheDir>/imports
            previewResult = importer.stageAndValidate(
                contentResolver = context.contentResolver,
                sourceUri = previewReadyUri
            ) as StudyImportStageResult.PreviewReady
            val previewFile = previewResult.preview.stagedFile
            assertTrue(previewFile.exists())

            // 2. Start active staging #2 and wait until stream copy is mid-flight with registered staged_*.json
            val activeStagingDeferred = launch(Dispatchers.IO) {
                activeStageResult = importer.stageAndValidate(
                    contentResolver = context.contentResolver,
                    sourceUri = activeStagingUri
                )
            }
            withTimeout(5_000L) { enteredStagingRead.await() }
            val activeStagingFiles = importsDir.listFiles()
                ?.filter { it.name.startsWith("staged_") && it.canonicalPath != previewFile.canonicalPath }
                .orEmpty()
            assertEquals("Expected 1 active in-flight staged file", 1, activeStagingFiles.size)
            val activeStagingFile = activeStagingFiles.single()

            // 3. Start active export and wait until staged export temp file is created and registered
            val exportJob = launch(Dispatchers.IO) {
                val res = exporter.exportToUri(context.contentResolver, Uri.fromFile(exportDestFile))
                assertTrue("Expected export success, got $res", res is StudyExportResult.Success)
            }
            withTimeout(5_000L) { enteredExportWrite.await() }
            val activeExportFiles = context.cacheDir.listFiles()
                ?.filter { it.name.startsWith("smartstudy_export_") && it.name.endsWith(".json") }
                .orEmpty()
            assertEquals("Expected 1 active in-flight export temp file", 1, activeExportFiles.size)
            val activeExportFile = activeExportFiles.single()

            // 4. Seed dead orphans from an assumed prior crashed process
            val deadImportOrphan = File(importsDir, "staged_dead_process_orphan.json").apply { writeText("dead-import") }
            val deadExportOrphan = File(context.cacheDir, "smartstudy_export_dead_process_orphan.json").apply { writeText("dead-export") }

            // 5. Launch StudyViewModel startup orphan cleanup -> must delete ONLY the dead orphans
            val vm = createViewModel(store, repository, autoInitialize = true)
            withTimeout(5_000L) { checkNotNull(vm.startupOrphanCleanupJob).join() }
            withTimeout(5_000L) { checkNotNull(vm.startupJob).join() }

            assertFalse("Dead import orphan must be cleaned", deadImportOrphan.exists())
            assertFalse("Dead export orphan must be cleaned", deadExportOrphan.exists())
            assertTrue("Live PreviewReady staged file must remain protected", previewFile.exists())
            assertTrue("Active mid-staging temp file must remain protected", activeStagingFile.exists())
            assertTrue("Active mid-export temp file must remain protected", activeExportFile.exists())

            // 6. Release active streams and confirm normal completion cleans up their own temps
            releaseStagingRead.complete(Unit)
            releaseExportWrite.complete(Unit)
            withTimeout(5_000L) { activeStagingDeferred.join() }
            withTimeout(5_000L) { exportJob.join() }

            assertFalse("Finished export should delete its staged temp file", activeExportFile.exists())
            val staged2 = activeStageResult as StudyImportStageResult.PreviewReady
            importer.cleanupStagedFile(previewResult.preview.stagedFile)
            importer.cleanupStagedFile(staged2.preview.stagedFile)
            assertFalse(previewFile.exists())
            assertFalse(staged2.preview.stagedFile.exists())

            // 7. Extra protected canonical path protects preserved retryable preview while cleaning remaining orphans
            val preservedFile = File(importsDir, "staged_preserved_retry.json").apply { writeText("preserved") }
            val secondDeadOrphan = File(importsDir, "staged_dead_second.json").apply { writeText("dead-2") }
            val removed = importer.cleanupOrphanedStagedFiles(setOf(preservedFile.canonicalPath))
            assertEquals(1, removed)
            assertTrue("Preserved preview path must survive sweep", preservedFile.exists())
            assertFalse("Unprotected dead orphan must be removed", secondDeadOrphan.exists())
            preservedFile.delete()
        } finally {
            releaseStagingRead.complete(Unit)
            releaseExportWrite.complete(Unit)
            previewResult?.let { runCatching { importer.cleanupStagedFile(it.preview.stagedFile) } }
            (activeStageResult as? StudyImportStageResult.PreviewReady)?.let {
                runCatching { importer.cleanupStagedFile(it.preview.stagedFile) }
            }
            CleanupTestSafDocumentsProvider.reset()
            store.clear()
            Dispatchers.resetMain()
            exportOutDir.deleteRecursively()
            importsDir.deleteRecursively()
        }
    }

    // 17. P3-01: UI-only import states report ImportPhase.IDLE (not synthetic PENDING); cleared VM emits no rejection.
    @Test
    fun pomodoroRejectionDuringUiOnlyImportStatesReportsIdlePhaseAndClearedVmEmitsNothing(): Unit = runBlocking {
        val db = createDatabase()
        seedUnreconciledDataset(db, tag = "P3Phase")
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val store = ViewModelStore()

        val importsDir = File(context.cacheDir, StudyDataImporter.IMPORTS_CACHE_DIR_NAME).apply {
            deleteRecursively()
            mkdirs()
        }
        CleanupTestSafDocumentsProvider.reset()
        val providerInfo = ProviderInfo().apply {
            authority = CLEANUP_TEST_SAF_AUTHORITY
            packageName = context.packageName
            name = CleanupTestSafDocumentsProvider::class.java.name
            exported = true
            grantUriPermissions = true
            readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
            writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
        }
        Robolectric.buildContentProvider(CleanupTestSafDocumentsProvider::class.java).create(providerInfo)
        Shadows.shadowOf(context.packageManager).addResolveInfoForIntent(
            Intent(DocumentsContract.PROVIDER_INTERFACE),
            ResolveInfo().apply { this.providerInfo = providerInfo }
        )

        val enteredStaging = CompletableDeferred<Unit>()
        val releaseStaging = CompletableDeferred<Unit>()
        val stagedUri = CleanupTestSafDocumentsProvider.putLatchedDocument(
            docId = "p3_phase_latched",
            displayName = "p3_phase.json",
            content = buildMinimalBackupJson("P3 Phase").toByteArray(Charsets.UTF_8),
            onBeforeComplete = {
                enteredStaging.complete(Unit)
                runBlocking { releaseStaging.await() }
            }
        )

        var collectJob: Job? = null
        try {
            val vm = createViewModel(store, repository, autoInitialize = false)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm.uiSnapshotState.value.displayedGeneration == 0L }
            val task = vm.uiSnapshotState.value.allTasks.single()

            // SelectingFile while coordinator phase is IDLE -> ImportInProgress(IDLE)
            assertTrue(vm.requestImportLaunch())
            assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
            vm.startPomodoroForTask(task, expectedGeneration = 0L, durationMinutes = 10)
            assertEquals(MutationResult.Rejected.ImportInProgress(ImportPhase.IDLE), vm.lastMutationRejection.value)
            vm.togglePomodoroPause()
            assertEquals(MutationResult.Rejected.ImportInProgress(ImportPhase.IDLE), vm.lastMutationRejection.value)

            // StagingAndValidating while coordinator phase is IDLE -> ImportInProgress(IDLE)
            vm.stageImportFromUri(stagedUri)
            withTimeout(5_000L) { enteredStaging.await() }
            mainDispatcher.scheduler.runCurrent()
            assertTrue(vm.importUiState.value is StudyImportUiState.StagingAndValidating)
            assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
            val prevEventId = vm.mutationRejectionNotice.value?.eventId ?: 0L
            vm.startPomodoroForTask(task, expectedGeneration = 0L, durationMinutes = 10)
            assertEquals(MutationResult.Rejected.ImportInProgress(ImportPhase.IDLE), vm.lastMutationRejection.value)
            assertTrue((vm.mutationRejectionNotice.value?.eventId ?: 0L) > prevEventId)

            // PreviewReady while coordinator phase is IDLE -> ImportInProgress(IDLE)
            releaseStaging.complete(Unit)
            pumpUntil(mainDispatcher, ioDispatcher) { vm.importUiState.value is StudyImportUiState.PreviewReady }
            assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
            val beforePreviewStartEventId = vm.mutationRejectionNotice.value!!.eventId
            vm.startPomodoroForTask(task, expectedGeneration = 0L, durationMinutes = 10)
            assertEquals(MutationResult.Rejected.ImportInProgress(ImportPhase.IDLE), vm.lastMutationRejection.value)
            assertTrue(vm.mutationRejectionNotice.value!!.eventId > beforePreviewStartEventId)

            vm.cancelPreview()
            vm.lastStagedCleanupJob?.join()

            // Cleared ViewModel must NOT emit rejection events or start a Pomodoro session
            val lastEventIdBeforeClear = vm.mutationRejectionNotice.value!!.eventId
            store.clear()
            vm.startPomodoroForTask(task, expectedGeneration = 0L, durationMinutes = 10)
            vm.togglePomodoroPause()
            assertFalse(vm.hasActivePomodoroSession.value)
            assertFalse(vm.isPomodoroRunning.value)
            assertEquals(lastEventIdBeforeClear, vm.mutationRejectionNotice.value?.eventId)
        } finally {
            releaseStaging.complete(Unit)
            collectJob?.cancelAndJoin()
            CleanupTestSafDocumentsProvider.reset()
            store.clear()
            Dispatchers.resetMain()
            importsDir.deleteRecursively()
        }
    }

    // 18. P3-02: Countdown reaching zero during SelectingFile, StagingAndValidating, or PreviewReady preserves session & commits once on explicit finish after cancel.
    @Test
    fun pomodoroCountdownZeroDuringImportUiStatesPreservesSessionBlocksWriteAndRecordsOnceAfterCancel(): Unit = runBlocking {
        val db = createDatabase()
        seedUnreconciledDataset(db, tag = "P3Timer")
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val store = ViewModelStore()

        val importsDir = File(context.cacheDir, StudyDataImporter.IMPORTS_CACHE_DIR_NAME).apply {
            deleteRecursively()
            mkdirs()
        }
        CleanupTestSafDocumentsProvider.reset()
        val providerInfo = ProviderInfo().apply {
            authority = CLEANUP_TEST_SAF_AUTHORITY
            packageName = context.packageName
            name = CleanupTestSafDocumentsProvider::class.java.name
            exported = true
            grantUriPermissions = true
            readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
            writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
        }
        Robolectric.buildContentProvider(CleanupTestSafDocumentsProvider::class.java).create(providerInfo)
        Shadows.shadowOf(context.packageManager).addResolveInfoForIntent(
            Intent(DocumentsContract.PROVIDER_INTERFACE),
            ResolveInfo().apply { this.providerInfo = providerInfo }
        )

        val enteredStaging = CompletableDeferred<Unit>()
        val releaseStaging = CompletableDeferred<Unit>()
        val latchedUri = CleanupTestSafDocumentsProvider.putLatchedDocument(
            docId = "p3_timer_latched",
            displayName = "p3_timer.json",
            content = buildMinimalBackupJson("P3 Timer").toByteArray(Charsets.UTF_8),
            onBeforeComplete = {
                enteredStaging.complete(Unit)
                runBlocking { releaseStaging.await() }
            }
        )
        val immediateUri = CleanupTestSafDocumentsProvider.putImmediateDocument(
            docId = "p3_timer_immediate",
            displayName = "p3_timer_immediate.json",
            content = buildMinimalBackupJson("P3 Timer Immediate").toByteArray(Charsets.UTF_8)
        )

        var collectJob: Job? = null
        try {
            val vm = createViewModel(
                store = store,
                repository = repository,
                autoInitialize = false,
                pomodoroClock = PomodoroClock { mainDispatcher.scheduler.currentTime }
            )
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm.uiSnapshotState.value.displayedGeneration == 0L }
            val task = vm.uiSnapshotState.value.allTasks.single()
            val baselineLogs = db.studyLogDao().getAllLogsSync().size

            // Part A: Zero reached during SelectingFile preserves session without DB write
            vm.startPomodoroForTask(task, expectedGeneration = 0L, durationMinutes = 1)
            mainDispatcher.scheduler.advanceTimeBy(30_000L)
            mainDispatcher.scheduler.runCurrent()
            assertTrue(vm.requestImportLaunch())
            assertTrue(vm.importUiState.value is StudyImportUiState.SelectingFile)
            val dispatchesBeforeZeroSelect = ioDispatcher.totalDispatches

            mainDispatcher.scheduler.advanceTimeBy(35_000L)
            mainDispatcher.scheduler.runCurrent()
            assertFalse(vm.isPomodoroRunning.value)
            assertEquals(0, vm.pomodoroRemainingSeconds.value)
            assertEquals(60, vm.pomodoroTotalSeconds.value)
            assertTrue(vm.hasActivePomodoroSession.value)
            assertEquals(task.id, vm.activePomodoroTask.value?.id)
            assertEquals("physics", vm.activePomodoroSubjectId.value)
            assertTrue(StudyViewModel.isPomodoroSessionVisible(vm.hasActivePomodoroSession.value, vm.isPomodoroRunning.value, vm.activePomodoroTask.value, vm.pomodoroRemainingSeconds.value, vm.pomodoroTotalSeconds.value))
            assertTrue(vm.importUiState.value is StudyImportUiState.SelectingFile)
            assertEquals(dispatchesBeforeZeroSelect, ioDispatcher.totalDispatches)
            assertEquals(baselineLogs, db.studyLogDao().getAllLogsSync().size)

            // Return to Idle via picker cancel -> explicit finish records once cleanly
            vm.onImportPickerCancelled()
            vm.finishPomodoroSession()
            withTimeout(5_000L) {
                while (db.studyLogDao().getAllLogsSync().size != baselineLogs + 1 ||
                    vm.uiSnapshotState.value.snapshot?.studyLogs?.size != baselineLogs + 1
                ) {
                    mainDispatcher.scheduler.runCurrent()
                    kotlinx.coroutines.yield()
                }
            }
            val logsAfterFirstFinish = db.studyLogDao().getAllLogsSync()
            assertEquals(baselineLogs + 1, logsAfterFirstFinish.size)
            assertFalse(vm.hasActivePomodoroSession.value)
            // Repeated finish call must not duplicate
            val dispatchesAfterFinish = ioDispatcher.totalDispatches
            vm.finishPomodoroSession()
            mainDispatcher.scheduler.runCurrent()
            assertEquals(dispatchesAfterFinish, ioDispatcher.totalDispatches)
            assertEquals(baselineLogs + 1, db.studyLogDao().getAllLogsSync().size)

            // Part B: Zero reached during StagingAndValidating preserves session & does not cancel staging
            vm.startPomodoroForTask(task, expectedGeneration = 0L, durationMinutes = 1)
            mainDispatcher.scheduler.advanceTimeBy(30_000L)
            mainDispatcher.scheduler.runCurrent()
            vm.stageImportFromUri(latchedUri)
            withTimeout(5_000L) { enteredStaging.await() }
            mainDispatcher.scheduler.runCurrent()
            assertTrue(vm.importUiState.value is StudyImportUiState.StagingAndValidating)
            mainDispatcher.scheduler.advanceTimeBy(35_000L)
            mainDispatcher.scheduler.runCurrent()
            assertFalse(vm.isPomodoroRunning.value)
            assertEquals(0, vm.pomodoroRemainingSeconds.value)
            assertTrue(vm.hasActivePomodoroSession.value)
            assertEquals(task.id, vm.activePomodoroTask.value?.id)
            assertTrue(vm.importUiState.value is StudyImportUiState.StagingAndValidating)
            assertEquals(baselineLogs + 1, db.studyLogDao().getAllLogsSync().size)

            // Transition to PreviewReady; confirm must hit retryable ACTIVE_POMODORO_SESSION
            releaseStaging.complete(Unit)
            pumpUntil(mainDispatcher, ioDispatcher) { vm.importUiState.value is StudyImportUiState.PreviewReady }
            val stagedFileFromStaging = (vm.importUiState.value as StudyImportUiState.PreviewReady).sessionPreview.preview.stagedFile
            assertTrue(stagedFileFromStaging.exists())

            vm.confirmStagedImport(expectedGeneration = 0L)
            pumpUntil(mainDispatcher, ioDispatcher) { vm.importUiState.value is StudyImportUiState.Error }
            val errState = vm.importUiState.value as StudyImportUiState.Error
            assertEquals(StudyImportFailureReason.ACTIVE_POMODORO_SESSION, errState.errorState.reason)
            assertTrue(errState.errorState.isRetryable)
            assertTrue(errState.errorState.stagedFilePreserved)
            assertNotNull(errState.preservedPreview)
            assertTrue(stagedFileFromStaging.exists())
            vm.dismissImportFeedback()
            vm.lastStagedCleanupJob?.join()
            vm.dismissPomodoro()

            // Part C: Zero reached during PreviewReady & direct finish during PreviewReady preserves state + commits once after cancel
            vm.startPomodoroForTask(task, expectedGeneration = 0L, durationMinutes = 1)
            mainDispatcher.scheduler.advanceTimeBy(30_000L)
            mainDispatcher.scheduler.runCurrent()
            vm.stageImportFromUri(immediateUri)
            pumpUntil(mainDispatcher, ioDispatcher) { vm.importUiState.value is StudyImportUiState.PreviewReady }
            val stagedFilePreview = (vm.importUiState.value as StudyImportUiState.PreviewReady).sessionPreview.preview.stagedFile

            mainDispatcher.scheduler.advanceTimeBy(35_000L)
            mainDispatcher.scheduler.runCurrent()
            assertFalse(vm.isPomodoroRunning.value)
            assertEquals(0, vm.pomodoroRemainingSeconds.value)
            assertTrue(vm.hasActivePomodoroSession.value)
            assertEquals(task.id, vm.activePomodoroTask.value?.id)
            assertTrue(vm.importUiState.value is StudyImportUiState.PreviewReady)
            assertTrue(stagedFilePreview.exists())
            assertEquals(baselineLogs + 1, db.studyLogDao().getAllLogsSync().size)

            // Direct finish during PreviewReady rejects with ImportInProgress(IDLE) without wiping session or staged preview
            vm.finishPomodoroSession()
            assertEquals(MutationResult.Rejected.ImportInProgress(ImportPhase.IDLE), vm.lastMutationRejection.value)
            assertTrue(vm.hasActivePomodoroSession.value)
            assertEquals(0, vm.pomodoroRemainingSeconds.value)
            assertEquals(task.id, vm.activePomodoroTask.value?.id)
            assertTrue(vm.importUiState.value is StudyImportUiState.PreviewReady)
            assertTrue(stagedFilePreview.exists())

            // Cancelling Preview allows finishing once cleanly; repeated finish does not duplicate
            vm.cancelPreview()
            vm.lastStagedCleanupJob?.join()
            assertFalse(stagedFilePreview.exists())
            assertEquals(StudyImportUiState.Idle, vm.importUiState.value)

            vm.finishPomodoroSession()
            pumpUntil(mainDispatcher, ioDispatcher) {
                db.studyLogDao().getAllLogsSync().size == baselineLogs + 2 &&
                    !vm.hasActivePomodoroSession.value &&
                    !vm.isSavingPomodoro.value
            }
            assertEquals(baselineLogs + 2, db.studyLogDao().getAllLogsSync().size)
            assertFalse(vm.hasActivePomodoroSession.value)
            vm.finishPomodoroSession()
            mainDispatcher.scheduler.runCurrent()
            assertEquals(baselineLogs + 2, db.studyLogDao().getAllLogsSync().size)
            assertEquals(0L, coordinator.dbGeneration.value)
        } finally {
            releaseStaging.complete(Unit)
            collectJob?.cancelAndJoin()
            CleanupTestSafDocumentsProvider.reset()
            store.clear()
            Dispatchers.resetMain()
            importsDir.deleteRecursively()
        }
    }

    // 19. P3-02: Pausing, resetting, or dismissing mid-tick causes zero extra countdown decrements.
    @Test
    fun pomodoroPauseResetAndDismissRacesCauseZeroExtraDecrement(): Unit = runBlocking {
        val db = createDatabase()
        seedUnreconciledDataset(db, tag = "P3Tick")
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val store = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm = createViewModel(
                store = store,
                repository = repository,
                autoInitialize = false,
                pomodoroClock = PomodoroClock { mainDispatcher.scheduler.currentTime }
            )
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm.uiSnapshotState.value.displayedGeneration == 0L }
            val task = vm.uiSnapshotState.value.allTasks.single()

            vm.startPomodoroForTask(task, expectedGeneration = 0L, durationMinutes = 5)
            mainDispatcher.scheduler.advanceTimeBy(1_500L)
            mainDispatcher.scheduler.runCurrent()
            assertEquals(299, vm.pomodoroRemainingSeconds.value)

            vm.togglePomodoroPause()
            mainDispatcher.scheduler.advanceTimeBy(2_000L)
            mainDispatcher.scheduler.runCurrent()
            assertFalse(vm.isPomodoroRunning.value)
            assertEquals(299, vm.pomodoroRemainingSeconds.value)

            vm.togglePomodoroPause()
            mainDispatcher.scheduler.advanceTimeBy(1_500L)
            mainDispatcher.scheduler.runCurrent()
            assertEquals(298, vm.pomodoroRemainingSeconds.value)

            vm.resetPomodoro()
            mainDispatcher.scheduler.advanceTimeBy(2_000L)
            mainDispatcher.scheduler.runCurrent()
            assertFalse(vm.isPomodoroRunning.value)
            assertEquals(300, vm.pomodoroRemainingSeconds.value)

            vm.togglePomodoroPause()
            mainDispatcher.scheduler.advanceTimeBy(500L)
            mainDispatcher.scheduler.runCurrent()
            vm.dismissPomodoro()
            mainDispatcher.scheduler.advanceTimeBy(2_000L)
            mainDispatcher.scheduler.runCurrent()
            assertFalse(vm.hasActivePomodoroSession.value)
            assertEquals(300, vm.pomodoroRemainingSeconds.value)
        } finally {
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 20. P3-04: Cleanup scope reports ordinary exceptions, preserves existing temp registry entries, unregisters absent files, and propagates cancellation cleanly.
    @Test
    fun stagedCleanupExceptionHandlingContainsErrorsReconcilesRegistryAndPropagatesCancellation(): Unit = runBlocking {
        val db = createDatabase()
        seedUnreconciledDataset(db, tag = "P3Cleanup")
        val ioDispatcher = TrackingIoDispatcher()
        val throwOnCleanup = AtomicBoolean(false)
        val repository = StudyRepository(
            database = db,
            ioDispatcher = ioDispatcher,
            aiResponseProvider = { Result.failure(IllegalStateException("AI Mentor disabled")) },
            importerFactory = { cacheDir ->
                if (throwOnCleanup.get()) {
                    throw IllegalStateException("Simulated cleanup exception")
                }
                StudyDataImporter(cacheDir = cacheDir, ioDispatcher = ioDispatcher)
            }
        )
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val store = ViewModelStore()

        val importsDir = File(context.cacheDir, StudyDataImporter.IMPORTS_CACHE_DIR_NAME).apply {
            deleteRecursively()
            mkdirs()
        }
        CleanupTestSafDocumentsProvider.reset()
        val providerInfo = ProviderInfo().apply {
            authority = CLEANUP_TEST_SAF_AUTHORITY
            packageName = context.packageName
            name = CleanupTestSafDocumentsProvider::class.java.name
            exported = true
            grantUriPermissions = true
            readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
            writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
        }
        Robolectric.buildContentProvider(CleanupTestSafDocumentsProvider::class.java).create(providerInfo)
        Shadows.shadowOf(context.packageManager).addResolveInfoForIntent(
            Intent(DocumentsContract.PROVIDER_INTERFACE),
            ResolveInfo().apply { this.providerInfo = providerInfo }
        )

        val uriExisting = CleanupTestSafDocumentsProvider.putImmediateDocument(
            docId = "p3_cleanup_existing",
            displayName = "p3_cleanup_existing.json",
            content = buildMinimalBackupJson("Cleanup Existing").toByteArray(Charsets.UTF_8)
        )
        val uriAbsent = CleanupTestSafDocumentsProvider.putImmediateDocument(
            docId = "p3_cleanup_absent",
            displayName = "p3_cleanup_absent.json",
            content = buildMinimalBackupJson("Cleanup Absent").toByteArray(Charsets.UTF_8)
        )
        val uriCancel = CleanupTestSafDocumentsProvider.putImmediateDocument(
            docId = "p3_cleanup_cancel",
            displayName = "p3_cleanup_cancel.json",
            content = buildMinimalBackupJson("Cleanup Cancel").toByteArray(Charsets.UTF_8)
        )

        val reportedFailures = mutableListOf<Throwable>()
        var collectJob: Job? = null
        var vmRef: StudyViewModel? = null
        try {
            val vm = createViewModel(store, repository, autoInitialize = false)
            vmRef = vm
            vm.cleanupFailureListener = { throwable -> reportedFailures.add(throwable) }
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm.uiSnapshotState.value.displayedGeneration == 0L }

            // Part A: Existing staged file remains registered when cleanup throws
            vm.stageImportFromUri(uriExisting)
            pumpUntil(mainDispatcher, ioDispatcher) { vm.importUiState.value is StudyImportUiState.PreviewReady }
            val existingFile = (vm.importUiState.value as StudyImportUiState.PreviewReady).sessionPreview.preview.stagedFile
            assertTrue(existingFile.exists())
            assertTrue(existingFile.canonicalPath in BackupCacheTempRegistry.snapshotForTests())

            val dispatchesBeforeCancel1 = ioDispatcher.totalDispatches
            throwOnCleanup.set(true)
            vm.cancelPreview()
            withTimeout(5_000L) { checkNotNull(vm.lastStagedCleanupJob).join() }

            assertTrue("launchStagedFileCleanup must keep using repository.ioDispatcher", ioDispatcher.totalDispatches > dispatchesBeforeCancel1)
            assertEquals(1, reportedFailures.size)
            assertTrue(reportedFailures[0] is IllegalStateException)
            assertTrue("Existing file must stay registered in BackupCacheTempRegistry", existingFile.canonicalPath in BackupCacheTempRegistry.snapshotForTests())
            existingFile.delete()
            BackupCacheTempRegistry.unregister(existingFile)

            // Part B: Absent staged file is unregistered even when cleanup throws
            throwOnCleanup.set(false)
            vm.stageImportFromUri(uriAbsent)
            pumpUntil(mainDispatcher, ioDispatcher) { vm.importUiState.value is StudyImportUiState.PreviewReady }
            val absentFile = (vm.importUiState.value as StudyImportUiState.PreviewReady).sessionPreview.preview.stagedFile
            assertTrue(absentFile.canonicalPath in BackupCacheTempRegistry.snapshotForTests())
            assertTrue(absentFile.delete())

            throwOnCleanup.set(true)
            vm.cancelPreview()
            withTimeout(5_000L) { checkNotNull(vm.lastStagedCleanupJob).join() }

            assertEquals(2, reportedFailures.size)
            assertFalse("Absent file must be unregistered even on cleanup error", absentFile.canonicalPath in BackupCacheTempRegistry.snapshotForTests())

            // Part C: Cancellation propagates cleanly without invoking failure listener
            throwOnCleanup.set(false)
            vm.stageImportFromUri(uriCancel)
            pumpUntil(mainDispatcher, ioDispatcher) { vm.importUiState.value is StudyImportUiState.PreviewReady }
            val cancelFile = (vm.importUiState.value as StudyImportUiState.PreviewReady).sessionPreview.preview.stagedFile

            val cleanupStarted = CompletableDeferred<Unit>()
            val allowCleanupResume = CompletableDeferred<Unit>()
            ioDispatcher.onBeforeDispatch = {
                if (!cleanupStarted.isCompleted) {
                    cleanupStarted.complete(Unit)
                    allowCleanupResume.await()
                }
            }
            vm.cancelPreview()
            val cleanupJob = checkNotNull(vm.lastStagedCleanupJob)
            withTimeout(5_000L) { cleanupStarted.await() }
            cleanupJob.cancel()
            allowCleanupResume.complete(Unit)
            withTimeout(5_000L) { cleanupJob.join() }

            assertTrue(cleanupJob.isCancelled)
            assertEquals("Cancellation must NOT be reported as a cleanup failure", 2, reportedFailures.size)
            ioDispatcher.onBeforeDispatch = null
            cancelFile.delete()
            BackupCacheTempRegistry.unregister(cancelFile)
        } finally {
            ioDispatcher.onBeforeDispatch = null
            vmRef?.cleanupFailureListener = null
            throwOnCleanup.set(false)
            collectJob?.cancelAndJoin()
            BackupCacheTempRegistry.clearForTests()
            CleanupTestSafDocumentsProvider.reset()
            store.clear()
            Dispatchers.resetMain()
            importsDir.deleteRecursively()
        }
    }

    private fun buildMinimalBackupJson(displayName: String): String {
        val today = LocalDate.now().toString()
        val doc = StudyDataExportDocument(
            formatVersion = 1,
            formatId = StudyDataExportDocument.FORMAT_ID,
            exportedAt = "2026-12-01T10:00:00Z",
            exportedAtEpochMillis = 1_796_119_200_000L,
            roomSchemaVersion = 2,
            recordCounts = ExportRecordCounts(1, 1, 1, 1, 1, 1, 1),
            data = ExportTablesData(
                userProfiles = listOf(
                    ExportUserProfile(
                        id = 1L,
                        displayName = displayName,
                        grade = "12",
                        stream = "PCM",
                        targetExams = "JEE_MAIN",
                        targetYear = 2027,
                        schoolOrCoaching = "Allen",
                        dailyTargetHours = 8.0f,
                        productiveTimeSlots = "MORNING",
                        breakPreferenceMinutes = 15,
                        streakCurrent = 3,
                        streakLongest = 5,
                        lastActiveDate = today,
                        onboardingCompleted = true
                    )
                ),
                subjects = listOf(ExportSubject("physics", "Physics", "#3B82F6", "bolt", 1, 0, 5)),
                chapters = listOf(ExportChapter("ch1", "physics", "Electrostatics", "12", "HIGH", "NOT_STARTED", 3, "")),
                tasks = listOf(
                    ExportTask(
                        id = 1L,
                        subjectId = "physics",
                        chapterId = "ch1",
                        title = "Gauss Law PYQs",
                        description = "",
                        taskType = "PROBLEM_SOLVING",
                        priority = "HIGH",
                        status = "PENDING",
                        scheduledDate = today,
                        scheduledStartTime = "10:00",
                        estimatedMinutes = 45,
                        actualMinutesSpent = 0,
                        isBacklog = false,
                        backlogReferenceId = null,
                        createdAt = 1_000L,
                        completedAt = null
                    )
                ),
                backlogs = listOf(
                    ExportBacklog("bl1", "physics", "Electrostatics", "Capacitors", "HIGH", "MODERATE", 2.0f, 0f, "UNRESOLVED", null, "MISSED_DEADLINE", 2_000L)
                ),
                studyLogs = listOf(ExportStudyLog(1L, 1L, "physics", 30, today, 3_000L)),
                chatMessages = listOf(ExportChatMessage(1L, "user", "Explain dipole", 4_000L))
            )
        )
        return Moshi.Builder().build().adapter(StudyDataExportDocument::class.java).serializeNulls().toJson(doc)
    }

    companion object {
        private const val CLEANUP_TEST_SAF_AUTHORITY = "com.example.test.phase2c.cleanup.saf.documents"
    }

    class CleanupTestSafDocumentsProvider : DocumentsProvider() {
        data class Entry(
            val docId: String,
            val displayName: String,
            val file: File,
            val contentLength: Long,
            val onBeforeComplete: (() -> Unit)? = null
        )

        override fun onCreate(): Boolean = true

        override fun queryRoots(projection: Array<out String>?): Cursor =
            MatrixCursor(projection ?: arrayOf(DocumentsContract.Root.COLUMN_ROOT_ID))

        override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
            val entry = entries[documentId] ?: throw FileNotFoundException("Missing doc $documentId")
            val cols = projection ?: arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                OpenableColumns.DISPLAY_NAME,
                OpenableColumns.SIZE,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            )
            val cursor = MatrixCursor(cols)
            val row = cols.map<String, Any?> { col ->
                when (col) {
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID -> entry.docId
                    OpenableColumns.DISPLAY_NAME -> entry.displayName
                    OpenableColumns.SIZE -> entry.contentLength
                    DocumentsContract.Document.COLUMN_MIME_TYPE -> "application/json"
                    else -> null
                }
            }.toTypedArray()
            cursor.addRow(row)
            return cursor
        }

        override fun queryChildDocuments(
            parentDocumentId: String?,
            projection: Array<out String>?,
            sortOrder: String?
        ): Cursor = MatrixCursor(projection ?: arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID))

        override fun openDocument(
            documentId: String,
            mode: String,
            signal: CancellationSignal?
        ): ParcelFileDescriptor {
            val entry = entries[documentId] ?: throw FileNotFoundException("Missing doc $documentId")
            entry.onBeforeComplete?.invoke()
            return ParcelFileDescriptor.open(entry.file, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        companion object {
            private val entries = ConcurrentHashMap<String, Entry>()
            private fun rootDir(): File = File(
                ApplicationProvider.getApplicationContext<Context>().cacheDir,
                "phase2c_cleanup_saf_provider"
            ).apply { mkdirs() }

            fun reset() {
                entries.values.forEach { it.file.delete() }
                entries.clear()
            }

            fun putImmediateDocument(docId: String, displayName: String, content: ByteArray): Uri {
                val file = File(rootDir(), "$docId.json").apply {
                    parentFile?.mkdirs()
                    writeBytes(content)
                }
                entries[docId] = Entry(
                    docId = docId,
                    displayName = displayName,
                    file = file,
                    contentLength = content.size.toLong(),
                    onBeforeComplete = null
                )
                return DocumentsContract.buildDocumentUri(CLEANUP_TEST_SAF_AUTHORITY, docId)
            }

            fun putLatchedDocument(
                docId: String,
                displayName: String,
                content: ByteArray,
                onBeforeComplete: () -> Unit
            ): Uri {
                val file = File(rootDir(), "$docId.json").apply {
                    parentFile?.mkdirs()
                    writeBytes(content)
                }
                entries[docId] = Entry(
                    docId = docId,
                    displayName = displayName,
                    file = file,
                    contentLength = content.size.toLong(),
                    onBeforeComplete = onBeforeComplete
                )
                return DocumentsContract.buildDocumentUri(CLEANUP_TEST_SAF_AUTHORITY, docId)
            }
        }
    }

    // ---- Phase 3A.1 Pomodoro Lifecycle Hardening Regression Tests ----

    @Test
    fun pomodoroActiveSessionRestoresAcrossProcessRecreationAndAdvancesWithClock(): Unit = runBlocking {
        val db = createDatabase()
        seedUnreconciledDataset(db, tag = "RestoreActive")
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val savedState = SavedStateHandle()
        val clockTime = AtomicLongLike(10_000L)
        val clock = PomodoroClock { clockTime.value }

        val store1 = ViewModelStore()
        val store2 = ViewModelStore()
        var collect1: Job? = null
        var collect2: Job? = null
        try {
            val vm1 = createViewModel(store1, repository, autoInitialize = false, savedStateHandle = savedState, pomodoroClock = clock)
            collect1 = launch(start = CoroutineStart.UNDISPATCHED) { vm1.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm1.uiSnapshotState.value.displayedGeneration == 0L }
            val task = vm1.uiSnapshotState.value.allTasks.single()
            val baselineIds = db.studyLogDao().getAllLogsSync().map { it.id }.toSet()

            vm1.startPomodoroForTask(task, expectedGeneration = 0L, durationMinutes = 10)
            clockTime.value += 30_000L
            mainDispatcher.scheduler.advanceTimeBy(30_000L)
            mainDispatcher.scheduler.runCurrent()
            assertEquals(570, vm1.pomodoroRemainingSeconds.value)

            // Simulate process death: discard old VM while keeping SavedStateHandle and advance clock 90s while dead
            collect1.cancelAndJoin()
            collect1 = null
            store1.clear()
            clockTime.value += 90_000L

            val vm2 = createViewModel(store2, repository, autoInitialize = false, savedStateHandle = savedState, pomodoroClock = clock)
            assertTrue(vm2.hasActivePomodoroSession.value)
            assertTrue(vm2.isPomodoroRunning.value)
            assertEquals(600, vm2.pomodoroTotalSeconds.value)
            assertEquals(480, vm2.pomodoroRemainingSeconds.value)
            assertEquals("physics", vm2.activePomodoroSubjectId.value)
            // Task must remain detached until first Ready snapshot validates its fingerprint
            assertNull(vm2.activePomodoroTask.value)

            collect2 = launch(start = CoroutineStart.UNDISPATCHED) { vm2.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm2.activePomodoroTask.value != null }
            assertEquals(task.id, vm2.activePomodoroTask.value?.id)
            assertTrue(vm2.isPomodoroRunning.value)
            assertEquals(480, vm2.pomodoroRemainingSeconds.value)

            // Finish saves exact elapsed minutes (2 minutes) once
            vm2.finishPomodoroSession()
            pumpUntil(mainDispatcher, ioDispatcher) {
                !vm2.hasActivePomodoroSession.value && !vm2.isSavingPomodoro.value
            }
            val newLogs = db.studyLogDao().getAllLogsSync().filter { it.id !in baselineIds }
            assertEquals(1, newLogs.size)
            assertEquals(task.id, newLogs.single().taskId)
            assertEquals("physics", newLogs.single().subjectId)
            assertEquals(2, newLogs.single().sessionMinutes)
        } finally {
            collect1?.cancelAndJoin()
            collect2?.cancelAndJoin()
            store1.clear()
            store2.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun pomodoroPausedAndTasklessSessionsRestoreCleanlyWithoutDrifting(): Unit = runBlocking {
        val db = createDatabase()
        seedUnreconciledDataset(db, tag = "RestorePaused")
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val clockTime = AtomicLongLike(5_000L)
        val clock = PomodoroClock { clockTime.value }

        val pausedState = SavedStateHandle()
        val tasklessState = SavedStateHandle()
        val stores = mutableListOf<ViewModelStore>()
        val jobs = mutableListOf<Job>()
        try {
            val baselineIds = db.studyLogDao().getAllLogsSync().map { it.id }.toSet()
            // A) Paused task session stays paused with exact remaining seconds across 5-minute clock jump
            val s1 = ViewModelStore().also(stores::add)
            val vm1 = createViewModel(s1, repository, autoInitialize = false, savedStateHandle = pausedState, pomodoroClock = clock)
            jobs += launch(start = CoroutineStart.UNDISPATCHED) { vm1.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm1.uiSnapshotState.value.displayedGeneration == 0L }
            val task = vm1.uiSnapshotState.value.allTasks.single()

            vm1.startPomodoroForTask(task, expectedGeneration = 0L, durationMinutes = 25)
            clockTime.value += 60_000L
            mainDispatcher.scheduler.advanceTimeBy(60_000L)
            mainDispatcher.scheduler.runCurrent()
            vm1.togglePomodoroPause()
            assertFalse(vm1.isPomodoroRunning.value)
            assertEquals(24 * 60, vm1.pomodoroRemainingSeconds.value)

            jobs.removeAt(0).cancelAndJoin()
            s1.clear()
            clockTime.value += 300_000L

            val s2 = ViewModelStore().also(stores::add)
            val vm2 = createViewModel(s2, repository, autoInitialize = false, savedStateHandle = pausedState, pomodoroClock = clock)
            jobs += launch(start = CoroutineStart.UNDISPATCHED) { vm2.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm2.activePomodoroTask.value != null }
            assertFalse(vm2.isPomodoroRunning.value)
            assertTrue(vm2.hasActivePomodoroSession.value)
            assertEquals(24 * 60, vm2.pomodoroRemainingSeconds.value)
            assertEquals(task.id, vm2.activePomodoroTask.value?.id)

            // B) Taskless session restores with null task and general subject
            jobs.removeAt(0).cancelAndJoin()
            s2.clear()
            val s3 = ViewModelStore().also(stores::add)
            val vm3 = createViewModel(s3, repository, autoInitialize = false, savedStateHandle = tasklessState, pomodoroClock = clock)
            jobs += launch(start = CoroutineStart.UNDISPATCHED) { vm3.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm3.uiSnapshotState.value.displayedGeneration == 0L }
            vm3.startPomodoroForTask(null, expectedGeneration = 0L, durationMinutes = 15)
            clockTime.value += 60_000L
            mainDispatcher.scheduler.advanceTimeBy(60_000L)
            mainDispatcher.scheduler.runCurrent()
            assertNull(vm3.activePomodoroTask.value)
            assertEquals("general", vm3.activePomodoroSubjectId.value)

            jobs.removeAt(0).cancelAndJoin()
            s3.clear()
            clockTime.value += 60_000L

            val s4 = ViewModelStore().also(stores::add)
            val vm4 = createViewModel(s4, repository, autoInitialize = false, savedStateHandle = tasklessState, pomodoroClock = clock)
            jobs += launch(start = CoroutineStart.UNDISPATCHED) { vm4.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm4.uiSnapshotState.value.displayedGeneration == 0L }
            assertTrue(vm4.hasActivePomodoroSession.value)
            assertTrue(vm4.isPomodoroRunning.value)
            assertNull(vm4.activePomodoroTask.value)
            assertEquals("general", vm4.activePomodoroSubjectId.value)
            assertEquals(13 * 60, vm4.pomodoroRemainingSeconds.value)

            vm4.finishPomodoroSession()
            pumpUntil(mainDispatcher, ioDispatcher) { !vm4.hasActivePomodoroSession.value && !vm4.isSavingPomodoro.value }
            val newLogs = db.studyLogDao().getAllLogsSync().filter { it.id !in baselineIds }
            assertEquals(1, newLogs.size)
            val saved = newLogs.single()
            assertNull(saved.taskId)
            assertEquals("general", saved.subjectId)
            assertEquals(2, saved.sessionMinutes)
        } finally {
            jobs.forEach { it.cancelAndJoin() }
            stores.forEach { it.clear() }
            Dispatchers.resetMain()
        }
    }

    @Test
    fun pomodoroTaskFingerprintMismatchDetachesAndRebindsToNewProcessGeneration(): Unit = runBlocking {
        val db1 = createDatabase()
        seedUnreconciledDataset(db1, tag = "FpMatch")
        val io1 = TrackingIoDispatcher()
        val repo1 = StudyRepository(db1, io1)

        // Separate fresh DB simulating a new process whose coordinator starts at gen 0 and advances to gen 2
        val db2 = createDatabase()
        seedUnreconciledDataset(db2, tag = "FpReplaced")
        val coord2 = DatabaseCoordinatorRegistry.forDatabase(db2)
        repeat(2) { idx ->
            val session = (coord2.beginImport() as ImportBeginResult.Acquired).session
            coord2.activateImportAndRunTransaction(db2, session) {
                db2.clearAllTables()
                seedUnreconciledDataset(db2, tag = "FpGen${idx + 1}")
            }
        }
        val io2 = TrackingIoDispatcher()
        val repo2 = StudyRepository(db2, io2)

        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val clockTime = AtomicLongLike(1_000L)
        val clock = PomodoroClock { clockTime.value }
        val savedState = SavedStateHandle()
        val store1 = ViewModelStore()
        val store2 = ViewModelStore()
        var c1: Job? = null
        var c2: Job? = null
        try {
            val vm1 = createViewModel(store1, repo1, autoInitialize = false, savedStateHandle = savedState, pomodoroClock = clock)
            c1 = launch(start = CoroutineStart.UNDISPATCHED) { vm1.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, io1) { vm1.uiSnapshotState.value.displayedGeneration == 0L }
            val originalTask = vm1.uiSnapshotState.value.allTasks.single()

            vm1.startPomodoroForTask(originalTask, expectedGeneration = 0L, durationMinutes = 5)
            clockTime.value += 120_000L
            mainDispatcher.scheduler.advanceTimeBy(120_000L)
            mainDispatcher.scheduler.runCurrent()

            c1.cancelAndJoin()
            c1 = null
            store1.clear()

            val db2BaselineIds = db2.studyLogDao().getAllLogsSync().map { it.id }.toSet()
            // Restore into the new process repo (generation = 2, same task id = 1 but different title/createdAt)
            val vm2 = createViewModel(store2, repo2, autoInitialize = false, savedStateHandle = savedState, pomodoroClock = clock)
            c2 = launch(start = CoroutineStart.UNDISPATCHED) { vm2.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, io2) { vm2.uiSnapshotState.value.displayedGeneration == 2L }

            assertTrue(vm2.hasActivePomodoroSession.value)
            assertNull("Fingerprint mismatch must detach task", vm2.activePomodoroTask.value)
            assertEquals("physics", vm2.activePomodoroSubjectId.value)
            assertEquals(180, vm2.pomodoroRemainingSeconds.value)

            // Finish must succeed against the rebound generation (2L), saving a detached log with taskId = null
            vm2.finishPomodoroSession()
            pumpUntil(mainDispatcher, io2) { !vm2.hasActivePomodoroSession.value && !vm2.isSavingPomodoro.value }
            val newLogs = db2.studyLogDao().getAllLogsSync().filter { it.id !in db2BaselineIds }
            assertEquals(1, newLogs.size)
            assertNull(newLogs.single().taskId)
            assertEquals("physics", newLogs.single().subjectId)
            assertEquals(2, newLogs.single().sessionMinutes)
            assertEquals(2L, coord2.dbGeneration.value)
        } finally {
            c1?.cancelAndJoin()
            c2?.cancelAndJoin()
            store1.clear()
            store2.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun pomodoroClockRollBackAndBackgroundResumeRefreshBehaveSafely(): Unit = runBlocking {
        val db = createDatabase()
        seedUnreconciledDataset(db, tag = "ResumeRefresh")
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val clockTime = AtomicLongLike(50_000L)
        val clock = PomodoroClock { clockTime.value }
        val savedState = SavedStateHandle()
        val store1 = ViewModelStore()
        val store2 = ViewModelStore()
        var c1: Job? = null
        var c2: Job? = null
        try {
            val baselineIds = db.studyLogDao().getAllLogsSync().map { it.id }.toSet()
            val vm1 = createViewModel(store1, repository, autoInitialize = false, savedStateHandle = savedState, pomodoroClock = clock)
            c1 = launch(start = CoroutineStart.UNDISPATCHED) { vm1.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm1.uiSnapshotState.value.displayedGeneration == 0L }
            val task = vm1.uiSnapshotState.value.allTasks.single()

            vm1.startPomodoroForTask(task, expectedGeneration = 0L, durationMinutes = 5)
            // Simulate background/Doze: advance monotonic clock by 90s WITHOUT advancing coroutine scheduler
            clockTime.value += 90_000L
            assertEquals(300, vm1.pomodoroRemainingSeconds.value)
            vm1.refreshPomodoroCountdown()
            assertEquals(210, vm1.pomodoroRemainingSeconds.value)
            assertTrue(vm1.isPomodoroRunning.value)

            // Simulate reboot / clock rollback during process recreation -> safely restores as paused
            c1.cancelAndJoin()
            c1 = null
            store1.clear()
            clockTime.value = 1_000L

            val vm2 = createViewModel(store2, repository, autoInitialize = false, savedStateHandle = savedState, pomodoroClock = clock)
            c2 = launch(start = CoroutineStart.UNDISPATCHED) { vm2.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm2.uiSnapshotState.value.displayedGeneration == 0L }
            assertTrue(vm2.hasActivePomodoroSession.value)
            assertFalse("Clock rollback must restore safely paused", vm2.isPomodoroRunning.value)
            assertEquals(210, vm2.pomodoroRemainingSeconds.value)

            // Jump past deadline after resuming & verify immediate refresh auto-finishes once when import is idle
            vm2.togglePomodoroPause()
            assertTrue(vm2.isPomodoroRunning.value)
            clockTime.value += 220_000L
            vm2.refreshPomodoroCountdown()
            pumpUntil(mainDispatcher, ioDispatcher) { !vm2.hasActivePomodoroSession.value && !vm2.isSavingPomodoro.value }
            val newLogs = db.studyLogDao().getAllLogsSync().filter { it.id !in baselineIds }
            assertEquals(1, newLogs.size)
            assertEquals(5, newLogs.single().sessionMinutes)
        } finally {
            c1?.cancelAndJoin()
            c2?.cancelAndJoin()
            store1.clear()
            store2.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun pomodoroFinishDuringImportPreservesRunningTimerAndState(): Unit = runBlocking {
        val db = createDatabase()
        seedUnreconciledDataset(db, tag = "ImportFinishGuard")
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val clock = PomodoroClock { mainDispatcher.scheduler.currentTime }
        val store = ViewModelStore()
        var collectJob: Job? = null
        try {
            val baselineCount = db.studyLogDao().getAllLogsSync().size
            val vm = createViewModel(store, repository, autoInitialize = false, pomodoroClock = clock)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm.uiSnapshotState.value.displayedGeneration == 0L }
            val task = vm.uiSnapshotState.value.allTasks.single()

            vm.startPomodoroForTask(task, expectedGeneration = 0L, durationMinutes = 10)
            mainDispatcher.scheduler.advanceTimeBy(60_000L)
            mainDispatcher.scheduler.runCurrent()
            assertTrue(vm.isPomodoroRunning.value)
            assertTrue(vm.requestImportLaunch())
            assertTrue(vm.importUiState.value is StudyImportUiState.SelectingFile)

            val dispatchesBefore = ioDispatcher.totalDispatches
            vm.finishPomodoroSession()
            assertEquals(MutationResult.Rejected.ImportInProgress(ImportPhase.IDLE), vm.lastMutationRejection.value)
            assertTrue("Running timer must NOT stop on import rejection", vm.isPomodoroRunning.value)
            assertTrue(vm.hasActivePomodoroSession.value)
            assertEquals(task.id, vm.activePomodoroTask.value?.id)
            assertEquals("physics", vm.activePomodoroSubjectId.value)
            assertEquals(540, vm.pomodoroRemainingSeconds.value)
            assertEquals(dispatchesBefore, ioDispatcher.totalDispatches)
            assertEquals(baselineCount, db.studyLogDao().getAllLogsSync().size)
        } finally {
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun pomodoroRepositoryExceptionPreservesRetryableSessionAndDuplicateFinishIsSingleFlight(): Unit = runBlocking {
        val db = createDatabase()
        seedUnreconciledDataset(db, tag = "SingleFlight")
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val clock = PomodoroClock { mainDispatcher.scheduler.currentTime }
        val savedState = SavedStateHandle()
        val store = ViewModelStore()
        var collectJob: Job? = null
        try {
            val baselineIds = db.studyLogDao().getAllLogsSync().map { it.id }.toSet()
            val vm = createViewModel(store, repository, autoInitialize = false, savedStateHandle = savedState, pomodoroClock = clock)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm.uiSnapshotState.value.displayedGeneration == 0L }
            val task = vm.uiSnapshotState.value.allTasks.single()

            // A) Repository SQLite exception preserves session and allows retry
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_study_log_insert BEFORE INSERT ON study_logs BEGIN SELECT RAISE(ABORT, 'forced_failure'); END"
            )
            vm.startPomodoroForTask(task, expectedGeneration = 0L, durationMinutes = 10)
            mainDispatcher.scheduler.advanceTimeBy(120_000L)
            mainDispatcher.scheduler.runCurrent()

            vm.finishPomodoroSession()
            pumpUntil(mainDispatcher, ioDispatcher) {
                !vm.isSavingPomodoro.value && vm.pomodoroSaveError.value != null
            }
            assertTrue("Session must be preserved after repository exception", vm.hasActivePomodoroSession.value)
            assertEquals(task.id, vm.activePomodoroTask.value?.id)
            assertEquals("physics", vm.activePomodoroSubjectId.value)
            assertEquals(480, vm.pomodoroRemainingSeconds.value)
            assertEquals(baselineIds.size, db.studyLogDao().getAllLogsSync().size)

            // Drop trigger -> duplicate finish calls produce exactly ONE in-flight repository operation
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_study_log_insert")
            val enteredSave = CompletableDeferred<Unit>()
            val releaseSave = CompletableDeferred<Unit>()
            val saveDispatches = AtomicInteger(0)
            val dispatchStartCount = ioDispatcher.totalDispatches
            ioDispatcher.onBeforeDispatch = { dispatchNum ->
                if (dispatchNum == dispatchStartCount + 1) {
                    saveDispatches.incrementAndGet()
                    enteredSave.complete(Unit)
                    releaseSave.await()
                }
            }

            vm.finishPomodoroSession()
            mainDispatcher.scheduler.runCurrent()
            assertTrue(vm.isSavingPomodoro.value)
            assertTrue(vm.hasActivePomodoroSession.value)
            withTimeout(5_000L) { enteredSave.await() }

            // Duplicate finish, pause, reset, and dismiss while in-flight must be ignored
            vm.finishPomodoroSession()
            vm.finishPomodoroSession()
            vm.togglePomodoroPause()
            vm.resetPomodoro()
            vm.dismissPomodoro()
            mainDispatcher.scheduler.runCurrent()
            assertEquals(1, saveDispatches.get())
            assertTrue(vm.hasActivePomodoroSession.value)
            assertTrue(vm.isSavingPomodoro.value)

            releaseSave.complete(Unit)
            pumpUntil(mainDispatcher, ioDispatcher) {
                !vm.isSavingPomodoro.value && !vm.hasActivePomodoroSession.value
            }
            ioDispatcher.onBeforeDispatch = null
            val newLogs = db.studyLogDao().getAllLogsSync().filter { it.id !in baselineIds }
            assertEquals(1, newLogs.size)
            assertEquals(task.id, newLogs.single().taskId)
            assertEquals(2, newLogs.single().sessionMinutes)
            val committedId = savedState.get<String>("pomodoro_last_committed_session_id")
            assertNotNull(committedId)

            // Re-restoring the already-committed session ID clears instead of double-committing
            savedState["pomodoro_has_active_session"] = true
            savedState["pomodoro_session_id"] = committedId
            savedState["pomodoro_total_seconds"] = 600
            savedState["pomodoro_remaining_seconds"] = 480
            val s2 = ViewModelStore()
            try {
                val vmAfterCommit = createViewModel(s2, repository, autoInitialize = false, savedStateHandle = savedState, pomodoroClock = clock)
                assertFalse(vmAfterCommit.hasActivePomodoroSession.value)
                assertEquals(baselineIds.size + 1, db.studyLogDao().getAllLogsSync().size)
            } finally {
                s2.clear()
            }
        } finally {
            ioDispatcher.onBeforeDispatch = null
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    private class AtomicLongLike(@Volatile var value: Long)

    @Test
    fun taskDialog_saveStaysOpenWhilePendingPreventsDuplicatesAndClosesOnlyOnConfirmedSuccess(): Unit = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now()
        seedUnreconciledDataset(db, tag = "TaskSaveGate", today = today)
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val store = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm.uiSnapshotState.value.displayedGeneration == 0L }

            val targetDate = today.plusDays(1).toString()
            vm.openCreateTaskDialog(expectedGeneration = 0L, date = targetDate, time = "10:00")
            vm.updateTaskDraftTitle("Electromagnetism Notes")
            vm.updateTaskDraftDescription("NCERT Ch 6")
            vm.updateTaskDraftSubject("physics")
            vm.updateTaskDraftPriority("HIGH")
            vm.updateTaskDraftDuration("45")

            val enteredSave = CompletableDeferred<Unit>()
            val releaseSave = CompletableDeferred<Unit>()
            val saveDispatches = AtomicInteger(0)
            val dispatchBaseline = ioDispatcher.totalDispatches
            ioDispatcher.onBeforeDispatch = { num ->
                if (num == dispatchBaseline + 1) {
                    saveDispatches.incrementAndGet()
                    enteredSave.complete(Unit)
                    releaseSave.await()
                }
            }

            vm.submitTaskDialog()
            mainDispatcher.scheduler.runCurrent()

            // Must remain open with isSaving = true while repository write is in flight.
            val pendingState = vm.taskDialogState.value
            assertNotNull(pendingState)
            assertTrue(pendingState!!.isSaving)
            assertEquals("Electromagnetism Notes", pendingState.draft.title)
            withTimeout(5_000L) { enteredSave.await() }

            // Duplicate taps and dismissal requests while saving must be ignored.
            vm.submitTaskDialog()
            vm.submitTaskDialog()
            vm.requestDismissTaskDialog()
            vm.confirmDiscardTaskDialog()
            mainDispatcher.scheduler.runCurrent()
            assertEquals(1, saveDispatches.get())
            assertNotNull(vm.taskDialogState.value)
            assertTrue(vm.taskDialogState.value!!.isSaving)

            releaseSave.complete(Unit)
            pumpUntil(mainDispatcher, ioDispatcher) { vm.taskDialogState.value == null }
            ioDispatcher.onBeforeDispatch = null

            assertEquals(targetDate, vm.selectedDate.value)
            assertEquals("10:00", vm.selectedSlotTime.value)
            val inserted = db.taskDao().getAllTasksSync().filter { it.title == "Electromagnetism Notes" }
            assertEquals(1, inserted.size)
            assertEquals(45, inserted.single().estimatedMinutes)
            assertEquals("HIGH", inserted.single().priority)
        } finally {
            ioDispatcher.onBeforeDispatch = null
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun taskDialog_rejectedStaleGenerationAndImportKeepDialogAndAllDraftFields(): Unit = runBlocking {
        val db = createDatabase()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val today = LocalDate.now()
        seedUnreconciledDataset(db, tag = "TaskReject", today = today)
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val store = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm.uiSnapshotState.value.displayedGeneration == 0L }

            val previousDate = vm.selectedDate.value
            vm.openCreateTaskDialog(expectedGeneration = 0L, date = today.plusDays(2).toString(), time = "14:30")
            vm.updateTaskDraftTitle("Keep My Stale Draft")
            vm.updateTaskDraftDescription("Detailed notes")
            vm.updateTaskDraftDuration("90")
            vm.updateTaskDraftPriority("CRITICAL")
            val expectedDraft = vm.taskDialogState.value!!.draft

            // A) Stale generation after import commits (gen 0 -> 1) MUST NOT auto-rebind live dialog.
            val acquired = coordinator.beginImport() as ImportBeginResult.Acquired
            coordinator.activateImportAndRunTransaction(db, acquired.session) {
                db.userProfileDao().insertOrUpdate(
                    UserProfileEntity(
                        id = 1L,
                        displayName = "Imported Gen1",
                        onboardingCompleted = true,
                        lastActiveDate = today.toString()
                    )
                )
            }
            pumpUntil(mainDispatcher, ioDispatcher) { vm.uiSnapshotState.value.displayedGeneration == 1L }
            assertEquals(0L, vm.taskDialogState.value?.capturedGeneration)

            vm.submitTaskDialog()
            pumpUntil(mainDispatcher, ioDispatcher) {
                val s = vm.taskDialogState.value
                s != null && !s.isSaving && s.persistenceError != null
            }
            val staleState = vm.taskDialogState.value!!
            assertFalse(staleState.isSaving)
            assertEquals(expectedDraft, staleState.draft)
            assertEquals(
                MutationResult.Rejected.StaleGeneration(expected = 0L, actual = 1L),
                vm.lastMutationRejection.value
            )
            assertTrue(staleState.persistenceError!!.contains("changed", ignoreCase = true))
            assertFalse(db.taskDao().getAllTasksSync().any { it.title == "Keep My Stale Draft" })

            // B) ImportInProgress while dialog is open rejects and keeps draft intact.
            vm.confirmDiscardTaskDialog()
            vm.openCreateTaskDialog(expectedGeneration = 1L, date = previousDate, time = "11:00")
            vm.updateTaskDraftTitle("Import Blocked Draft")
            val draftDuringImport = vm.taskDialogState.value!!.draft
            val activeImport = coordinator.beginImport() as ImportBeginResult.Acquired
            try {
                vm.submitTaskDialog()
                pumpUntil(mainDispatcher, ioDispatcher) {
                    val s = vm.taskDialogState.value
                    s != null && !s.isSaving && s.persistenceError != null
                }
                val importRejectedState = vm.taskDialogState.value!!
                assertEquals(draftDuringImport, importRejectedState.draft)
                assertEquals(
                    MutationResult.Rejected.ImportInProgress(ImportPhase.PENDING),
                    vm.lastMutationRejection.value
                )
                assertTrue(importRejectedState.persistenceError!!.contains("import", ignoreCase = true))
            } finally {
                coordinator.endImportAfterFailureOrCancellation(activeImport.session)
            }
        } finally {
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun taskDialog_repositoryExceptionKeepsDraftAndShowsInlineError(): Unit = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now()
        seedUnreconciledDataset(db, tag = "TaskRepoErr", today = today)
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val store = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm.uiSnapshotState.value.displayedGeneration == 0L }

            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_task_insert BEFORE INSERT ON tasks BEGIN SELECT RAISE(ABORT, 'disk_full'); END"
            )

            vm.openCreateTaskDialog(expectedGeneration = 0L, date = today.toString(), time = "16:00")
            vm.updateTaskDraftTitle("Important Draft")
            vm.updateTaskDraftDescription("Must survive SQLite error")
            val draftBeforeSave = vm.taskDialogState.value!!.draft

            vm.submitTaskDialog()
            pumpUntil(mainDispatcher, ioDispatcher) {
                val s = vm.taskDialogState.value
                s != null && !s.isSaving && s.persistenceError != null
            }
            val afterError = vm.taskDialogState.value!!
            assertFalse(afterError.isSaving)
            assertEquals(draftBeforeSave, afterError.draft)
            assertTrue(afterError.persistenceError!!.contains("disk_full"))

            // Dropping trigger lets retry succeed cleanly.
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_task_insert")
            vm.submitTaskDialog()
            pumpUntil(mainDispatcher, ioDispatcher) { vm.taskDialogState.value == null }
            assertTrue(db.taskDao().getAllTasksSync().any { it.title == "Important Draft" })
        } finally {
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun taskDialog_cancellationIsRethrownAndLeavesNoFalseError(): Unit = runBlocking {
        // Use a single transaction executor thread so holding a Room transaction deterministically
        // suspends repository.addTask inside acquireTransactionThread without SQLite busy failures.
        val db = createDatabase(queryExecutorThreads = 1)
        val today = LocalDate.now()
        seedUnreconciledDataset(db, tag = "TaskCancel", today = today)
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val store = ViewModelStore()
        var collectJob: Job? = null
        var blockerJob: Job? = null
        val lockAcquired = CompletableDeferred<Unit>()
        val releaseLock = CompletableDeferred<Unit>()

        try {
            val vm = createViewModel(store, repository, autoInitialize = false)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm.uiSnapshotState.value.displayedGeneration == 0L }

            vm.openCreateTaskDialog(expectedGeneration = 0L, date = today.toString(), time = "12:00")
            vm.updateTaskDraftTitle("Cancelled Save Draft")
            val draftBefore = vm.taskDialogState.value!!.draft

            // Hold Room's single transaction slot so addTask suspends genuinely in flight.
            blockerJob = launch(Dispatchers.IO) {
                db.withTransaction {
                    lockAcquired.complete(Unit)
                    releaseLock.await()
                }
            }
            withTimeout(5_000L) { lockAcquired.await() }

            val enteredSave = CompletableDeferred<Unit>()
            val saveDispatchNum = ioDispatcher.totalDispatches + 1
            ioDispatcher.onBeforeDispatch = { num ->
                if (num == saveDispatchNum) {
                    enteredSave.complete(Unit)
                }
            }

            vm.submitTaskDialog()
            mainDispatcher.scheduler.runCurrent()

            val saveJob = vm.saveTaskJob
            assertNotNull("Expected active saveTaskJob after submitTaskDialog()", saveJob)
            assertTrue("Expected saveTaskJob to be active while suspended in repository", saveJob!!.isActive)
            assertTrue("Expected dialog isSaving while save is in flight", vm.taskDialogState.value!!.isSaving)

            withTimeout(5_000L) { enteredSave.await() }
            // Wait until the IO dispatch of addTask reaches its suspension point inside Room.
            ioDispatcher.awaitNextDispatchCompleted()
            assertTrue("saveTaskJob must still be active suspended at Room transaction lock", saveJob.isActive)

            val completionCause = CompletableDeferred<Throwable?>()
            saveJob.invokeOnCompletion { cause -> completionCause.complete(cause) }

            val cancelException = kotlinx.coroutines.CancellationException("in_flight_cancel")
            saveJob.cancel(cancelException)

            // Wait deterministically for cancellation propagation on Main without delay polling.
            withTimeout(5_000L) {
                mainDispatcher.scheduler.runCurrent()
                while (!completionCause.isCompleted) {
                    mainDispatcher.scheduler.advanceUntilIdle()
                    Thread.yield()
                }
            }
            val actualCause = completionCause.await()
            assertTrue("saveTaskJob must be cancelled", saveJob.isCancelled)
            assertTrue(
                "Expected CancellationException to propagate through saveTaskJob, got $actualCause",
                actualCause is kotlinx.coroutines.CancellationException
            )
            assertEquals("in_flight_cancel", actualCause?.message)

            releaseLock.complete(Unit)
            blockerJob.join()
            mainDispatcher.scheduler.runCurrent()

            val afterCancel = vm.taskDialogState.value!!
            assertFalse(afterCancel.isSaving)
            assertNull("Cancellation must never produce a false persistence error", afterCancel.persistenceError)
            assertEquals(draftBefore, afterCancel.draft)
            assertNull(vm.saveTaskJob)
            assertFalse(db.taskDao().getAllTasksSync().any { it.title == "Cancelled Save Draft" })
        } finally {
            ioDispatcher.onBeforeDispatch = null
            releaseLock.complete(Unit)
            blockerJob?.cancelAndJoin()
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun taskDialog_freshViewModelRestoresCreateAndEditDraftsWaitsForReadyAndHandlesMissingTask(): Unit = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now()
        seedUnreconciledDataset(db, tag = "TaskRestore", today = today)
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)

        // 1. Create mode restoration across fresh ViewModel + SavedStateHandle bundle.
        val savedState1 = SavedStateHandle()
        val store1 = ViewModelStore()
        var collectJob1: Job? = null
        val savedBundle = try {
            val vm1 = createViewModel(store1, repository, autoInitialize = false, savedStateHandle = savedState1)
            collectJob1 = launch(start = CoroutineStart.UNDISPATCHED) { vm1.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm1.uiSnapshotState.value.displayedGeneration == 0L }

            vm1.openCreateTaskDialog(expectedGeneration = 0L, date = today.plusDays(3).toString(), time = "17:15")
            vm1.updateTaskDraftTitle("Restored Create Title")
            vm1.updateTaskDraftDescription("Restored notes")
            vm1.updateTaskDraftSubject("physics")
            vm1.updateTaskDraftType("REVISION")
            vm1.updateTaskDraftPriority("HIGH")
            vm1.updateTaskDraftDuration("75")
            vm1.toggleTaskDraftEndTimeRange()
            vm1.updateTaskDraftEndTime("18:30")
            vm1.setTaskDatePickerVisible(true)
            assertNull(savedState1.get<Long>("task_dialog_captured_generation"))
            assertNull(savedState1.get<Boolean>("task_dialog_is_saving"))
            savedState1.savedStateProvider().saveState()
        } finally {
            collectJob1?.cancelAndJoin()
            store1.clear()
        }

        // Advance DB generation while process is dead so stale pre-death gen=0 cannot be reused.
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val acquired = coordinator.beginImport() as ImportBeginResult.Acquired
        coordinator.activateImportAndRunTransaction(db, acquired.session) {
            db.userProfileDao().insertOrUpdate(
                UserProfileEntity(id = 1L, displayName = "Fresh Gen1", onboardingCompleted = true, lastActiveDate = today.toString())
            )
            db.subjectDao().insertAll(
                listOf(
                    SubjectEntity(
                        id = "physics",
                        name = "Physics",
                        colorHex = "#6366F1",
                        iconName = "atom",
                        totalChapters = 10,
                        completedChapters = 0,
                        priorityScore = 5
                    )
                )
            )
        }

        val savedState2 = SavedStateHandle.createHandle(savedBundle, null)
        val store2 = ViewModelStore()
        var collectJob2: Job? = null
        try {
            val vm2 = createViewModel(store2, repository, autoInitialize = false, savedStateHandle = savedState2)
            val restored = vm2.taskDialogState.value!!
            assertFalse(restored.isEditMode)
            assertFalse(restored.isSaving)
            assertNull("Restored dialog must never trust pre-death generation", restored.capturedGeneration)
            assertTrue(restored.awaitingGenerationRebind)
            assertEquals("Restored Create Title", restored.draft.title)
            assertEquals("Restored notes", restored.draft.description)
            assertEquals("physics", restored.draft.subjectId)
            assertEquals("REVISION", restored.draft.taskType)
            assertEquals("HIGH", restored.draft.priority)
            assertEquals("75", restored.draft.durationText)
            assertTrue(restored.draft.useEndTimeRange)
            assertEquals("18:30", restored.draft.endTimeText)
            assertTrue(restored.showDatePicker)
            assertTrue(restored.isDirty)

            // Saving before Ready snapshot must be blocked and keep draft.
            vm2.submitTaskDialog()
            assertNotNull(vm2.taskDialogState.value?.persistenceError)

            collectJob2 = launch(start = CoroutineStart.UNDISPATCHED) { vm2.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm2.taskDialogState.value?.awaitingGenerationRebind == false }
            val rebound = vm2.taskDialogState.value!!
            assertEquals(1L, rebound.capturedGeneration)
            assertEquals("Restored Create Title", rebound.draft.title)
            assertNull(rebound.persistenceError)
        } finally {
            collectJob2?.cancelAndJoin()
            store2.clear()
        }

        // 2. Edit mode restoration when task is missing/deleted must prevent saving against wrong row.
        val taskId = db.taskDao().insertTask(
            TaskEntity(
                subjectId = "physics",
                title = "Original Edit Target",
                scheduledDate = today.toString(),
                scheduledStartTime = "09:00",
                estimatedMinutes = 60,
                createdAt = 123456L
            )
        )
        val editTask = db.taskDao().getTaskById(taskId)!!
        val editState1 = SavedStateHandle()
        val editStore1 = ViewModelStore()
        var editCollect1: Job? = null
        val editBundle = try {
            val vm = createViewModel(editStore1, repository, autoInitialize = false, savedStateHandle = editState1)
            editCollect1 = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm.uiSnapshotState.value.displayedGeneration == 1L }
            vm.openEditTaskDialog(editTask, expectedGeneration = 1L)
            vm.updateTaskDraftTitle("Edited Before Death")
            editState1.savedStateProvider().saveState()
        } finally {
            editCollect1?.cancelAndJoin()
            editStore1.clear()
        }

        // Delete target task before recreation.
        db.taskDao().deleteTask(editTask)

        val editState2 = SavedStateHandle.createHandle(editBundle, null)
        val editStore2 = ViewModelStore()
        var editCollect2: Job? = null
        try {
            val vm = createViewModel(editStore2, repository, autoInitialize = false, savedStateHandle = editState2)
            assertTrue(vm.taskDialogState.value!!.awaitingGenerationRebind)
            assertTrue(vm.taskDialogState.value!!.isEditMode)
            editCollect2 = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm.taskDialogState.value?.awaitingGenerationRebind == false }
            val missingState = vm.taskDialogState.value!!
            assertTrue(missingState.isEditingTaskMissing)
            assertNull(missingState.capturedGeneration)
            assertEquals("Edited Before Death", missingState.draft.title)
            assertNotNull(missingState.persistenceError)

            vm.submitTaskDialog()
            assertFalse(db.taskDao().getAllTasksSync().any { it.id == editTask.id || it.title == "Edited Before Death" })
            assertEquals(1, db.taskDao().getAllTasksSync().size)
        } finally {
            editCollect2?.cancelAndJoin()
            editStore2.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun taskDialog_dirtyDismissRequestsConfirmationCleanDismissesAndDiscardClearsSavedState(): Unit = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now()
        seedUnreconciledDataset(db, tag = "TaskDirty", today = today)
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val savedState = SavedStateHandle()
        val store = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false, savedStateHandle = savedState)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm.uiSnapshotState.value.displayedGeneration == 0L }

            // Clean dialog dismisses immediately without confirmation.
            vm.openCreateTaskDialog(expectedGeneration = 0L, date = today.toString(), time = "08:00")
            assertFalse(vm.taskDialogState.value!!.isDirty)
            assertEquals(true, savedState.get<Boolean>("task_dialog_open"))
            vm.requestDismissTaskDialog()
            assertNull(vm.taskDialogState.value)
            assertNull(savedState.get<Boolean>("task_dialog_open"))
            assertNull(savedState.get<String>("task_draft_title"))

            // Dirty dialog requests confirmation, Keep Editing preserves draft, Discard clears SavedStateHandle.
            vm.openCreateTaskDialog(expectedGeneration = 0L, date = today.toString(), time = "08:00")
            vm.updateTaskDraftTitle("Unsaved Draft")
            assertTrue(vm.taskDialogState.value!!.isDirty)
            vm.requestDismissTaskDialog()
            assertTrue(vm.taskDialogState.value!!.showDiscardConfirmation)
            assertEquals("Unsaved Draft", vm.taskDialogState.value!!.draft.title)

            vm.cancelDiscardTaskDialog()
            assertFalse(vm.taskDialogState.value!!.showDiscardConfirmation)
            assertEquals("Unsaved Draft", vm.taskDialogState.value!!.draft.title)

            vm.requestDismissTaskDialog()
            assertTrue(vm.taskDialogState.value!!.showDiscardConfirmation)
            vm.confirmDiscardTaskDialog()
            assertNull(vm.taskDialogState.value)
            assertNull(savedState.get<Boolean>("task_dialog_open"))
            assertNull(savedState.get<String>("task_draft_title"))
        } finally {
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun taskDialog_concurrentPomodoroMinutesCompletionAndDeletionAreHandledAtomically(): Unit = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now()
        seedUnreconciledDataset(db, tag = "TaskConcurrency", today = today)
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val store = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm.uiSnapshotState.value.displayedGeneration == 0L }

            val initialTask = vm.uiSnapshotState.value.allTasks.single()
            assertEquals(0, initialTask.actualMinutesSpent)
            assertEquals("PENDING", initialTask.status)

            // Open Edit Task dialog at gen=0 capturing stale actualMinutesSpent=0 and status=PENDING.
            vm.openEditTaskDialog(initialTask, expectedGeneration = 0L)
            val newDate = today.plusDays(4).toString()
            vm.updateTaskDraftTitle("Updated Electrostatics Title")
            vm.updateTaskDraftDate(newDate)

            // Concurrent same-generation Pomodoro study log AND completion occur while dialog is open.
            val pomoResult = repository.recordStudySession(
                taskId = initialTask.id,
                subjectId = initialTask.subjectId,
                minutes = 25,
                expectedGeneration = 0L,
                today = today
            )
            assertTrue(pomoResult is MutationResult.Success)
            val toggleResult = repository.toggleTaskCompletion(
                taskId = initialTask.id,
                expectedGeneration = 0L,
                today = today
            )
            assertTrue(toggleResult is MutationResult.Success)
            val completedBeforeEdit = db.taskDao().getTaskById(initialTask.id)!!
            assertEquals(25, completedBeforeEdit.actualMinutesSpent)
            assertEquals("COMPLETED", completedBeforeEdit.status)
            assertNotNull(completedBeforeEdit.completedAt)

            // Now save the stale edit dialog -> MUST merge onto latest DB row inside transaction.
            vm.submitTaskDialog()
            pumpUntil(mainDispatcher, ioDispatcher) { vm.taskDialogState.value == null }

            val finalTask = db.taskDao().getTaskById(initialTask.id)!!
            assertEquals("Updated Electrostatics Title", finalTask.title)
            assertEquals(newDate, finalTask.scheduledDate)
            assertEquals(25, finalTask.actualMinutesSpent)
            assertEquals("COMPLETED", finalTask.status)
            assertEquals(completedBeforeEdit.completedAt, finalTask.completedAt)
            assertEquals(initialTask.createdAt, finalTask.createdAt)

            // Concurrent deletion before edit transaction must NOT recreate task and must show error.
            vm.openEditTaskDialog(finalTask, expectedGeneration = 0L)
            vm.updateTaskDraftTitle("Should Not Recreate")
            val deleteResult = repository.deleteTask(finalTask.id, expectedGeneration = 0L)
            assertTrue(deleteResult is MutationResult.Success)

            vm.submitTaskDialog()
            pumpUntil(mainDispatcher, ioDispatcher) {
                val s = vm.taskDialogState.value
                s != null && !s.isSaving && s.isEditingTaskMissing
            }
            val missingAfterDelete = vm.taskDialogState.value!!
            assertTrue(missingAfterDelete.isEditingTaskMissing)
            assertEquals("Should Not Recreate", missingAfterDelete.draft.title)
            assertNotNull(missingAfterDelete.persistenceError)
            assertNull(db.taskDao().getTaskById(initialTask.id))
        } finally {
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun taskDialog_staleCompletedSaveDoesNotOverwriteClearedOrReplacedSession(): Unit = runBlocking {
        val db = createDatabase()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val today = LocalDate.now()
        seedUnreconciledDataset(db, tag = "TaskStaleSession", today = today)
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val store = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm.uiSnapshotState.value.displayedGeneration == 0L }

            val initialDate = vm.selectedDate.value
            val initialTime = vm.selectedSlotTime.value

            // Seed a known mutation rejection so we can prove an old save never clears or overwrites it.
            val existingTask = vm.uiSnapshotState.value.allTasks.single()
            vm.openCreateTaskDialog(expectedGeneration = 0L, date = initialDate, time = initialTime)
            vm.updateTaskDraftTitle("Seed Rejection")
            val acquired0 = coordinator.beginImport() as ImportBeginResult.Acquired
            try {
                vm.submitTaskDialog()
                pumpUntil(mainDispatcher, ioDispatcher) {
                    val s = vm.taskDialogState.value
                    s != null && !s.isSaving && s.persistenceError != null
                }
            } finally {
                coordinator.endImportAfterFailureOrCancellation(acquired0.session)
            }
            pumpUntil(mainDispatcher, ioDispatcher) {
                vm.versionedSnapshotState.value is VersionedSnapshotState.Ready &&
                    vm.uiSnapshotState.value.displayedGeneration == 0L
            }
            val seededRejection = vm.lastMutationRejection.value
            assertEquals(
                MutationResult.Rejected.ImportInProgress(ImportPhase.PENDING),
                seededRejection
            )

            // A) Create session cleared by requestImportLaunch() while old save is in flight.
            val staleCreateDate = today.plusDays(7).toString()
            val staleCreateTime = "21:45"
            vm.confirmDiscardTaskDialog()
            vm.openCreateTaskDialog(expectedGeneration = 0L, date = initialDate, time = initialTime)
            vm.updateTaskDraftDate(staleCreateDate)
            vm.updateTaskDraftStartTime(staleCreateTime)
            vm.updateTaskDraftTitle("Old Session Create")

            val enteredCreateSave = CompletableDeferred<Unit>()
            val releaseCreateSave = CompletableDeferred<Unit>()
            val createDispatchNum = ioDispatcher.totalDispatches + 1
            ioDispatcher.onBeforeDispatch = { num ->
                if (num == createDispatchNum) {
                    enteredCreateSave.complete(Unit)
                    releaseCreateSave.await()
                }
            }

            try {
                vm.submitTaskDialog()
                val oldCreateJob = vm.saveTaskJob
                assertNotNull("Expected active saveTaskJob for create save", oldCreateJob)
                mainDispatcher.scheduler.runCurrent()
                withTimeout(5_000L) { enteredCreateSave.await() }

                val createDone = CompletableDeferred<Unit>()
                oldCreateJob!!.invokeOnCompletion { createDone.complete(Unit) }
                // Import flow clears the dialog session while the old save is still pending.
                assertTrue(vm.requestImportLaunch())
                assertNull(vm.taskDialogState.value)
                releaseCreateSave.complete(Unit)
                withTimeout(5_000L) {
                    mainDispatcher.scheduler.runCurrent()
                    while (!createDone.isCompleted) {
                        mainDispatcher.scheduler.advanceUntilIdle()
                        Thread.yield()
                    }
                }
                mainDispatcher.scheduler.runCurrent()
            } finally {
                releaseCreateSave.complete(Unit)
                ioDispatcher.onBeforeDispatch = null
            }

            assertNull(vm.taskDialogState.value)
            assertEquals(initialDate, vm.selectedDate.value)
            assertEquals(initialTime, vm.selectedSlotTime.value)
            assertEquals(seededRejection, vm.lastMutationRejection.value)

            // Cancel picker so we can test session replacement cleanly.
            vm.onImportPickerCancelled()

            // B) Edit session replaced by a brand-new dialog session while old edit save is in flight.
            val staleEditDate = today.plusDays(9).toString()
            val staleEditTime = "22:30"
            val replacementDate = today.plusDays(1).toString()
            val replacementTime = "09:15"
            vm.openEditTaskDialog(existingTask, expectedGeneration = 0L)
            vm.updateTaskDraftDate(staleEditDate)
            vm.updateTaskDraftStartTime(staleEditTime)
            vm.updateTaskDraftTitle("Old Session Edit")

            val enteredEditSave = CompletableDeferred<Unit>()
            val releaseEditSave = CompletableDeferred<Unit>()
            val editDispatchNum = ioDispatcher.totalDispatches + 1
            ioDispatcher.onBeforeDispatch = { num ->
                if (num == editDispatchNum) {
                    enteredEditSave.complete(Unit)
                    releaseEditSave.await()
                }
            }

            val replacementSessionId: String
            try {
                vm.submitTaskDialog()
                val oldEditJob = vm.saveTaskJob
                assertNotNull("Expected active saveTaskJob for edit save", oldEditJob)
                mainDispatcher.scheduler.runCurrent()
                withTimeout(5_000L) { enteredEditSave.await() }

                val editDone = CompletableDeferred<Unit>()
                oldEditJob!!.invokeOnCompletion { editDone.complete(Unit) }
                // Replace dialog with a new session using distinct date/time.
                vm.openCreateTaskDialog(expectedGeneration = 0L, date = replacementDate, time = replacementTime)
                replacementSessionId = vm.taskDialogState.value!!.sessionId
                vm.updateTaskDraftTitle("Replacement Session Draft")

                releaseEditSave.complete(Unit)
                withTimeout(5_000L) {
                    mainDispatcher.scheduler.runCurrent()
                    while (!editDone.isCompleted) {
                        mainDispatcher.scheduler.advanceUntilIdle()
                        Thread.yield()
                    }
                }
                mainDispatcher.scheduler.runCurrent()
            } finally {
                releaseEditSave.complete(Unit)
                ioDispatcher.onBeforeDispatch = null
            }

            val afterOldEdit = vm.taskDialogState.value!!
            assertEquals(replacementSessionId, afterOldEdit.sessionId)
            assertEquals("Replacement Session Draft", afterOldEdit.draft.title)
            assertEquals(replacementDate, vm.selectedDate.value)
            assertEquals(replacementTime, vm.selectedSlotTime.value)
            assertEquals(seededRejection, vm.lastMutationRejection.value)
        } finally {
            ioDispatcher.onBeforeDispatch = null
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun taskDialog_freshViewModelRestoresExistingEditTaskMergesConcurrentUpdatesAndPreventsDuplicates(): Unit = runBlocking {
        val db = createDatabase()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val today = LocalDate.now()
        seedUnreconciledDataset(db, tag = "TaskExistingEditRestore", today = today)
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)

        // 1. Open edit dialog on existing task, mutate editor fields, and persist SavedStateHandle bundle.
        val savedState1 = SavedStateHandle()
        val store1 = ViewModelStore()
        var collectJob1: Job? = null
        val initialTask: TaskEntity
        val newScheduledDate = today.plusDays(3).toString()
        val editBundle = try {
            val vm1 = createViewModel(store1, repository, autoInitialize = false, savedStateHandle = savedState1)
            collectJob1 = launch(start = CoroutineStart.UNDISPATCHED) { vm1.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm1.uiSnapshotState.value.displayedGeneration == 0L }

            initialTask = vm1.uiSnapshotState.value.allTasks.single()
            assertEquals(0, initialTask.actualMinutesSpent)
            assertEquals("PENDING", initialTask.status)

            vm1.openEditTaskDialog(initialTask, expectedGeneration = 0L)
            vm1.updateTaskDraftTitle("Restored Edited Title")
            vm1.updateTaskDraftDescription("Restored edited details")
            vm1.updateTaskDraftPriority("CRITICAL")
            vm1.updateTaskDraftDuration("90")
            vm1.updateTaskDraftDate(newScheduledDate)
            savedState1.savedStateProvider().saveState()
        } finally {
            collectJob1?.cancelAndJoin()
            store1.clear()
        }

        // 2. While process is dead, update non-editor fields (Pomodoro minutes & completion status).
        val pomoResult = repository.recordStudySession(
            taskId = initialTask.id,
            subjectId = initialTask.subjectId,
            minutes = 35,
            expectedGeneration = 0L,
            today = today
        )
        assertTrue(pomoResult is MutationResult.Success)
        val toggleResult = repository.toggleTaskCompletion(
            taskId = initialTask.id,
            expectedGeneration = 0L,
            today = today
        )
        assertTrue(toggleResult is MutationResult.Success)
        val updatedBeforeRestore = db.taskDao().getTaskById(initialTask.id)!!
        assertEquals(35, updatedBeforeRestore.actualMinutesSpent)
        assertEquals("COMPLETED", updatedBeforeRestore.status)
        assertNotNull(updatedBeforeRestore.completedAt)

        // 3. Recreate fresh ViewModel from SavedStateHandle bundle and wait for first Ready snapshot.
        val savedState2 = SavedStateHandle.createHandle(editBundle, null)
        val store2 = ViewModelStore()
        var collectJob2: Job? = null
        try {
            val vm2 = createViewModel(store2, repository, autoInitialize = false, savedStateHandle = savedState2)
            val preReady = vm2.taskDialogState.value!!
            assertTrue(preReady.isEditMode)
            assertTrue(preReady.awaitingGenerationRebind)
            assertFalse(preReady.isEditingTaskMissing)
            assertNull(preReady.capturedGeneration)
            assertEquals("Restored Edited Title", preReady.draft.title)

            // Saving before Ready snapshot must be refused and keep the draft.
            vm2.submitTaskDialog()
            assertNotNull(vm2.taskDialogState.value?.persistenceError)

            collectJob2 = launch(start = CoroutineStart.UNDISPATCHED) { vm2.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm2.taskDialogState.value?.awaitingGenerationRebind == false }

            val rebound = vm2.taskDialogState.value!!
            assertFalse(rebound.isEditingTaskMissing)
            assertEquals(initialTask.id, rebound.editingTaskId)
            assertEquals(initialTask.createdAt, rebound.editingTaskCreatedAt)
            assertEquals(0L, rebound.capturedGeneration)
            assertEquals("Restored Edited Title", rebound.draft.title)
            assertEquals("Restored edited details", rebound.draft.description)
            assertEquals("CRITICAL", rebound.draft.priority)
            assertEquals("90", rebound.draft.durationText)
            assertEquals(newScheduledDate, rebound.draft.scheduledDate)
            assertNull(rebound.persistenceError)

            // Save restored draft -> must apply editor changes and preserve latest non-editor DB fields.
            vm2.submitTaskDialog()
            pumpUntil(mainDispatcher, ioDispatcher) { vm2.taskDialogState.value == null }

            val allTasks = db.taskDao().getAllTasksSync()
            assertEquals(1, allTasks.size)
            val merged = allTasks.single()
            assertEquals(initialTask.id, merged.id)
            assertEquals("Restored Edited Title", merged.title)
            assertEquals("Restored edited details", merged.description)
            assertEquals("CRITICAL", merged.priority)
            assertEquals(90, merged.estimatedMinutes)
            assertEquals(newScheduledDate, merged.scheduledDate)
            assertEquals(35, merged.actualMinutesSpent)
            assertEquals("COMPLETED", merged.status)
            assertEquals(updatedBeforeRestore.completedAt, merged.completedAt)
            assertEquals(initialTask.createdAt, merged.createdAt)
        } finally {
            collectJob2?.cancelAndJoin()
            store2.clear()
        }

        // 4. Verify stale pre-death generation is never accepted after generation advances (0 -> 1).
        val savedState3 = SavedStateHandle()
        val store3 = ViewModelStore()
        var collectJob3: Job? = null
        val staleBundle = try {
            val vm3 = createViewModel(store3, repository, autoInitialize = false, savedStateHandle = savedState3)
            collectJob3 = launch(start = CoroutineStart.UNDISPATCHED) { vm3.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm3.uiSnapshotState.value.displayedGeneration == 0L }
            val currentTask = db.taskDao().getTaskById(initialTask.id)!!
            vm3.openEditTaskDialog(currentTask, expectedGeneration = 0L)
            vm3.updateTaskDraftTitle("Edited Before Gen Bump")
            savedState3.savedStateProvider().saveState()
        } finally {
            collectJob3?.cancelAndJoin()
            store3.clear()
        }

        val acquired = coordinator.beginImport() as ImportBeginResult.Acquired
        coordinator.activateImportAndRunTransaction(db, acquired.session) {
            db.userProfileDao().insertOrUpdate(
                UserProfileEntity(id = 1L, displayName = "Gen1 User", onboardingCompleted = true, lastActiveDate = today.toString())
            )
        }

        val savedState4 = SavedStateHandle.createHandle(staleBundle, null)
        val store4 = ViewModelStore()
        var collectJob4: Job? = null
        try {
            val vm4 = createViewModel(store4, repository, autoInitialize = false, savedStateHandle = savedState4)
            assertNull(vm4.taskDialogState.value?.capturedGeneration)
            collectJob4 = launch(start = CoroutineStart.UNDISPATCHED) { vm4.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm4.taskDialogState.value?.awaitingGenerationRebind == false }
            assertEquals(1L, vm4.taskDialogState.value?.capturedGeneration)
            assertFalse(vm4.taskDialogState.value!!.isEditingTaskMissing)

            vm4.submitTaskDialog()
            pumpUntil(mainDispatcher, ioDispatcher) { vm4.taskDialogState.value == null }
            assertEquals(1, db.taskDao().getAllTasksSync().size)
            assertEquals("Edited Before Gen Bump", db.taskDao().getTaskById(initialTask.id)!!.title)
            assertEquals(35, db.taskDao().getTaskById(initialTask.id)!!.actualMinutesSpent)
        } finally {
            collectJob4?.cancelAndJoin()
            store4.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun backlogDialog_saveStaysOpenWhilePendingPreventsDuplicatesAndClosesOnlyOnConfirmedSuccess(): Unit = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now()
        seedUnreconciledDataset(db, tag = "BacklogSaveGate", today = today)
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val store = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm.uiSnapshotState.value.displayedGeneration == 0L }

            vm.openAddBacklogDialog(expectedGeneration = 0L)
            vm.updateBacklogDraftSubject("physics")
            vm.updateBacklogDraftChapter("Electromagnetism")
            vm.updateBacklogDraftTopic("Faraday Law")
            vm.updateBacklogDraftUrgency("CRITICAL")
            vm.updateBacklogDraftDifficulty("HARD")
            vm.updateBacklogDraftEstimatedHours(4.5f)
            vm.updateBacklogDraftReason("UNATTENDED_COACHING")

            val enteredSave = CompletableDeferred<Unit>()
            val releaseSave = CompletableDeferred<Unit>()
            val saveDispatches = AtomicInteger(0)
            val dispatchBaseline = ioDispatcher.totalDispatches
            ioDispatcher.onBeforeDispatch = { num ->
                if (num == dispatchBaseline + 1) {
                    saveDispatches.incrementAndGet()
                    enteredSave.complete(Unit)
                    releaseSave.await()
                }
            }

            vm.submitBacklogDialog()
            mainDispatcher.scheduler.runCurrent()

            val pendingState = vm.backlogDialogState.value
            assertNotNull(pendingState)
            assertTrue(pendingState!!.isSaving)
            assertEquals("Electromagnetism", pendingState.draft.chapter)
            assertEquals("Faraday Law", pendingState.draft.topic)
            withTimeout(5_000L) { enteredSave.await() }

            // Duplicate taps and dismiss/discard requests while saving must be ignored.
            vm.submitBacklogDialog()
            vm.submitBacklogDialog()
            vm.requestDismissBacklogDialog()
            vm.confirmDiscardBacklogDialog()
            mainDispatcher.scheduler.runCurrent()
            assertEquals(1, saveDispatches.get())
            assertNotNull(vm.backlogDialogState.value)
            assertTrue(vm.backlogDialogState.value!!.isSaving)

            releaseSave.complete(Unit)
            pumpUntil(mainDispatcher, ioDispatcher) { vm.backlogDialogState.value == null }
            ioDispatcher.onBeforeDispatch = null

            val inserted = db.backlogDao().getAllBacklogsSync().filter { it.topicTitle == "Faraday Law" }
            assertEquals(1, inserted.size)
            val row = inserted.single()
            assertTrue(row.id.startsWith("bl_"))
            assertEquals("physics", row.subjectId)
            assertEquals("Electromagnetism", row.chapterName)
            assertEquals("CRITICAL", row.urgency)
            assertEquals("HARD", row.difficulty)
            assertEquals(4.5f, row.estimatedHoursToClear)
            assertEquals("UNATTENDED_COACHING", row.createdReason)
        } finally {
            ioDispatcher.onBeforeDispatch = null
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun backlogRecoveryManager_buildBacklogEntityGeneratesCollisionResistantUuidsAndHonorsExplicitId(): Unit {
        val valid = BacklogRecoveryManager.validateBacklogInput(
            subjectId = "physics",
            chapterName = "Optics",
            topicTitle = "Snell Law",
            urgency = "HIGH",
            difficulty = "MODERATE",
            estimatedHours = 2.0f,
            createdReason = "MISSED_DEADLINE"
        ) as BacklogValidationResult.Valid

        val ids = (1..25).map {
            BacklogRecoveryManager.buildBacklogEntity(valid).id
        }
        assertEquals("Expected 25 distinct UUID-backed backlog IDs", 25, ids.toSet().size)
        val uuidPattern = Regex("^bl_[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
        ids.forEach { id ->
            assertTrue("Expected UUID backlog ID, got $id", uuidPattern.matches(id))
        }

        val explicit = BacklogRecoveryManager.buildBacklogEntity(
            valid = valid,
            id = "custom_bl_42",
            createdAt = 999L
        )
        assertEquals("custom_bl_42", explicit.id)
        assertEquals(999L, explicit.createdAt)
    }

    @Test
    fun backlogDialog_rejectedStaleGenerationAndImportKeepDialogAndAllDraftFields(): Unit = runBlocking {
        val db = createDatabase()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val today = LocalDate.now()
        seedUnreconciledDataset(db, tag = "BacklogReject", today = today)
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val savedState = SavedStateHandle()
        val store = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false, savedStateHandle = savedState)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm.uiSnapshotState.value.displayedGeneration == 0L }

            vm.openAddBacklogDialog(expectedGeneration = 0L)
            vm.updateBacklogDraftChapter("Kinetic Theory")
            vm.updateBacklogDraftTopic("Maxwell Distribution")
            vm.updateBacklogDraftUrgency("HIGH")
            vm.updateBacklogDraftDifficulty("HARD")
            vm.updateBacklogDraftEstimatedHours(3.5f)
            val expectedDraft = vm.backlogDialogState.value!!.draft

            // A) Stale generation after import commits (gen 0 -> 1) MUST NOT auto-rebind live dialog.
            val acquired = coordinator.beginImport() as ImportBeginResult.Acquired
            coordinator.activateImportAndRunTransaction(db, acquired.session) {
                db.userProfileDao().insertOrUpdate(
                    UserProfileEntity(
                        id = 1L,
                        displayName = "Imported Gen1",
                        onboardingCompleted = true,
                        lastActiveDate = today.toString()
                    )
                )
            }
            pumpUntil(mainDispatcher, ioDispatcher) { vm.uiSnapshotState.value.displayedGeneration == 1L }
            assertEquals(0L, vm.backlogDialogState.value?.capturedGeneration)

            vm.submitBacklogDialog()
            pumpUntil(mainDispatcher, ioDispatcher) {
                val s = vm.backlogDialogState.value
                s != null && !s.isSaving && s.persistenceError != null
            }
            val staleState = vm.backlogDialogState.value!!
            assertFalse(staleState.isSaving)
            assertEquals(expectedDraft, staleState.draft)
            assertEquals(
                MutationResult.Rejected.StaleGeneration(expected = 0L, actual = 1L),
                vm.lastMutationRejection.value
            )
            assertTrue(staleState.persistenceError!!.contains("changed", ignoreCase = true))
            assertEquals(staleState.persistenceError, savedState.get<String>("backlog_persistence_error"))
            assertFalse(db.backlogDao().getAllBacklogsSync().any { it.topicTitle == "Maxwell Distribution" })

            // B) ImportInProgress while dialog is open rejects and keeps draft intact.
            vm.confirmDiscardBacklogDialog()
            vm.openAddBacklogDialog(expectedGeneration = 1L)
            vm.updateBacklogDraftChapter("Semiconductors")
            vm.updateBacklogDraftTopic("Zener Diode")
            val draftDuringImport = vm.backlogDialogState.value!!.draft
            val activeImport = coordinator.beginImport() as ImportBeginResult.Acquired
            try {
                vm.submitBacklogDialog()
                pumpUntil(mainDispatcher, ioDispatcher) {
                    val s = vm.backlogDialogState.value
                    s != null && !s.isSaving && s.persistenceError != null
                }
                val importRejectedState = vm.backlogDialogState.value!!
                assertEquals(draftDuringImport, importRejectedState.draft)
                assertEquals(
                    MutationResult.Rejected.ImportInProgress(ImportPhase.PENDING),
                    vm.lastMutationRejection.value
                )
                assertTrue(importRejectedState.persistenceError!!.contains("import", ignoreCase = true))
                assertEquals(importRejectedState.persistenceError, savedState.get<String>("backlog_persistence_error"))
            } finally {
                coordinator.endImportAfterFailureOrCancellation(activeImport.session)
            }
        } finally {
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun backlogDialog_repositoryExceptionKeepsDraftAndShowsInlineError(): Unit = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now()
        seedUnreconciledDataset(db, tag = "BacklogRepoErr", today = today)
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val savedState = SavedStateHandle()
        val store = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false, savedStateHandle = savedState)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm.uiSnapshotState.value.displayedGeneration == 0L }

            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_backlog_insert BEFORE INSERT ON backlogs BEGIN SELECT RAISE(ABORT, 'disk_full'); END"
            )

            vm.openAddBacklogDialog(expectedGeneration = 0L)
            vm.updateBacklogDraftChapter("Gravitation")
            vm.updateBacklogDraftTopic("Escape Velocity")
            val draftBeforeSave = vm.backlogDialogState.value!!.draft

            vm.submitBacklogDialog()
            pumpUntil(mainDispatcher, ioDispatcher) {
                val s = vm.backlogDialogState.value
                s != null && !s.isSaving && s.persistenceError != null
            }
            val afterError = vm.backlogDialogState.value!!
            assertFalse(afterError.isSaving)
            assertEquals(draftBeforeSave, afterError.draft)
            assertTrue(afterError.persistenceError!!.contains("disk_full"))
            assertEquals(afterError.persistenceError, savedState.get<String>("backlog_persistence_error"))

            db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_backlog_insert")
            vm.submitBacklogDialog()
            pumpUntil(mainDispatcher, ioDispatcher) { vm.backlogDialogState.value == null }
            val inserted = db.backlogDao().getAllBacklogsSync().filter { it.topicTitle == "Escape Velocity" }
            assertEquals(1, inserted.size)
        } finally {
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun backlogDialog_cancellationIsRethrownAndLeavesNoFalseError(): Unit = runBlocking {
        val db = createDatabase(queryExecutorThreads = 1)
        val today = LocalDate.now()
        seedUnreconciledDataset(db, tag = "BacklogCancel", today = today)
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val store = ViewModelStore()
        var collectJob: Job? = null
        var blockerJob: Job? = null
        val lockAcquired = CompletableDeferred<Unit>()
        val releaseLock = CompletableDeferred<Unit>()

        try {
            val vm = createViewModel(store, repository, autoInitialize = false)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm.uiSnapshotState.value.displayedGeneration == 0L }

            vm.openAddBacklogDialog(expectedGeneration = 0L)
            vm.updateBacklogDraftChapter("SHM")
            vm.updateBacklogDraftTopic("Damped Oscillations")
            val draftBefore = vm.backlogDialogState.value!!.draft

            blockerJob = launch(Dispatchers.IO) {
                db.withTransaction {
                    lockAcquired.complete(Unit)
                    releaseLock.await()
                }
            }
            withTimeout(5_000L) { lockAcquired.await() }

            val enteredSave = CompletableDeferred<Unit>()
            val saveDispatchNum = ioDispatcher.totalDispatches + 1
            ioDispatcher.onBeforeDispatch = { num ->
                if (num == saveDispatchNum) {
                    enteredSave.complete(Unit)
                }
            }

            vm.submitBacklogDialog()
            mainDispatcher.scheduler.runCurrent()

            val saveJob = vm.saveBacklogJob
            assertNotNull("Expected active saveBacklogJob after submitBacklogDialog()", saveJob)
            assertTrue("Expected saveBacklogJob to be active while suspended in repository", saveJob!!.isActive)
            assertTrue("Expected dialog isSaving while save is in flight", vm.backlogDialogState.value!!.isSaving)

            withTimeout(5_000L) { enteredSave.await() }
            ioDispatcher.awaitNextDispatchCompleted()
            assertTrue("saveBacklogJob must still be active suspended at Room transaction lock", saveJob.isActive)

            val completionCause = CompletableDeferred<Throwable?>()
            saveJob.invokeOnCompletion { cause -> completionCause.complete(cause) }

            val cancelException = kotlinx.coroutines.CancellationException("in_flight_backlog_cancel")
            saveJob.cancel(cancelException)

            withTimeout(5_000L) {
                mainDispatcher.scheduler.runCurrent()
                while (!completionCause.isCompleted) {
                    mainDispatcher.scheduler.advanceUntilIdle()
                    Thread.yield()
                }
            }
            val actualCause = completionCause.await()
            assertTrue("saveBacklogJob must be cancelled", saveJob.isCancelled)
            assertTrue(
                "Expected CancellationException to propagate through saveBacklogJob, got $actualCause",
                actualCause is kotlinx.coroutines.CancellationException
            )
            assertEquals("in_flight_backlog_cancel", actualCause?.message)

            releaseLock.complete(Unit)
            blockerJob.join()
            mainDispatcher.scheduler.runCurrent()

            val afterCancel = vm.backlogDialogState.value!!
            assertFalse(afterCancel.isSaving)
            assertNull("Cancellation must never produce a false persistence error", afterCancel.persistenceError)
            assertEquals(draftBefore, afterCancel.draft)
            assertNull(vm.saveBacklogJob)
            assertFalse(db.backlogDao().getAllBacklogsSync().any { it.topicTitle == "Damped Oscillations" })
        } finally {
            ioDispatcher.onBeforeDispatch = null
            releaseLock.complete(Unit)
            blockerJob?.cancelAndJoin()
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun backlogDialog_freshViewModelRestoresDraftErrorsAndDiscardStateWaitsForReadyAndRebindsAcrossGenBump(): Unit = runBlocking {
        val db = createDatabase()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val today = LocalDate.now()
        seedUnreconciledDataset(db, tag = "BacklogRestore", today = today)
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)

        // Part A: Full draft + baseline + discard confirmation restored across gen 0 -> 1 bump.
        val savedState1 = SavedStateHandle()
        val store1 = ViewModelStore()
        var collectJob1: Job? = null
        val savedBundle = try {
            val vm1 = createViewModel(store1, repository, autoInitialize = false, savedStateHandle = savedState1)
            collectJob1 = launch(start = CoroutineStart.UNDISPATCHED) { vm1.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm1.uiSnapshotState.value.displayedGeneration == 0L }

            vm1.openAddBacklogDialog(expectedGeneration = 0L)
            vm1.updateBacklogDraftSubject("physics")
            vm1.updateBacklogDraftChapter("Fluid Mechanics")
            vm1.updateBacklogDraftTopic("Bernoulli Principle")
            vm1.updateBacklogDraftUrgency("CRITICAL")
            vm1.updateBacklogDraftDifficulty("HARD")
            vm1.updateBacklogDraftEstimatedHours(5.0f)
            vm1.updateBacklogDraftReason("UNATTENDED_COACHING")
            vm1.requestDismissBacklogDialog()
            assertTrue(vm1.backlogDialogState.value!!.showDiscardConfirmation)
            assertNull(savedState1.get<Long>("backlog_dialog_captured_generation"))
            assertNull(savedState1.get<Boolean>("backlog_dialog_is_saving"))
            savedState1.savedStateProvider().saveState()
        } finally {
            collectJob1?.cancelAndJoin()
            store1.clear()
        }

        val acquired = coordinator.beginImport() as ImportBeginResult.Acquired
        coordinator.activateImportAndRunTransaction(db, acquired.session) {
            db.userProfileDao().insertOrUpdate(
                UserProfileEntity(id = 1L, displayName = "Fresh Gen1", onboardingCompleted = true, lastActiveDate = today.toString())
            )
            db.subjectDao().insertAll(
                listOf(
                    SubjectEntity(
                        id = "physics",
                        name = "Physics",
                        colorHex = "#6366F1",
                        iconName = "atom",
                        totalChapters = 10,
                        completedChapters = 0,
                        priorityScore = 5
                    )
                )
            )
        }

        val savedState2 = SavedStateHandle.createHandle(savedBundle, null)
        val store2 = ViewModelStore()
        var collectJob2: Job? = null
        try {
            val vm2 = createViewModel(store2, repository, autoInitialize = false, savedStateHandle = savedState2)
            val restored = vm2.backlogDialogState.value!!
            assertFalse(restored.isSaving)
            assertNull("Restored dialog must never trust pre-death generation", restored.capturedGeneration)
            assertTrue(restored.awaitingGenerationRebind)
            assertTrue(restored.isDirty)
            assertTrue(restored.showDiscardConfirmation)
            assertEquals("physics", restored.draft.subjectId)
            assertEquals("Fluid Mechanics", restored.draft.chapter)
            assertEquals("Bernoulli Principle", restored.draft.topic)
            assertEquals("CRITICAL", restored.draft.urgency)
            assertEquals("HARD", restored.draft.difficulty)
            assertEquals(5.0f, restored.draft.estimatedHours)
            assertEquals("UNATTENDED_COACHING", restored.draft.reason)

            // Saving before Ready snapshot must be blocked and preserve draft.
            vm2.submitBacklogDialog()
            assertNotNull(vm2.backlogDialogState.value?.persistenceError)

            collectJob2 = launch(start = CoroutineStart.UNDISPATCHED) { vm2.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm2.backlogDialogState.value?.awaitingGenerationRebind == false }
            val rebound = vm2.backlogDialogState.value!!
            assertEquals(1L, rebound.capturedGeneration)
            assertEquals("Bernoulli Principle", rebound.draft.topic)

            vm2.cancelDiscardBacklogDialog()
            vm2.submitBacklogDialog()
            pumpUntil(mainDispatcher, ioDispatcher) { vm2.backlogDialogState.value == null }
            assertEquals(1, db.backlogDao().getAllBacklogsSync().count { it.topicTitle == "Bernoulli Principle" })
        } finally {
            collectJob2?.cancelAndJoin()
            store2.clear()
        }

        // Part B: Validation errors and persistence error survive process recreation.
        val errState1 = SavedStateHandle()
        val errStore1 = ViewModelStore()
        var errCollect1: Job? = null
        val errBundle = try {
            val vm = createViewModel(errStore1, repository, autoInitialize = false, savedStateHandle = errState1)
            errCollect1 = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm.uiSnapshotState.value.displayedGeneration == 1L }
            vm.openAddBacklogDialog(expectedGeneration = 1L)
            vm.submitBacklogDialog()
            val withValidation = vm.backlogDialogState.value!!
            assertTrue(withValidation.validationErrors.isNotEmpty())
            errState1.set("backlog_persistence_error", "Transient DB error")
            errState1.savedStateProvider().saveState()
        } finally {
            errCollect1?.cancelAndJoin()
            errStore1.clear()
        }

        val errState2 = SavedStateHandle.createHandle(errBundle, null)
        val errStore2 = ViewModelStore()
        try {
            val vm = createViewModel(errStore2, repository, autoInitialize = false, savedStateHandle = errState2)
            val restored = vm.backlogDialogState.value!!
            assertTrue(restored.validationErrors.isNotEmpty())
            assertEquals("Transient DB error", restored.persistenceError)
            assertTrue(restored.awaitingGenerationRebind)
            assertNull(restored.capturedGeneration)
            assertFalse(restored.isSaving)
        } finally {
            errStore2.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun backlogDialog_staleInFlightSaveCannotClearReplacementOrClobberRejectionState(): Unit = runBlocking {
        val db = createDatabase()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val today = LocalDate.now()
        seedUnreconciledDataset(db, tag = "BacklogSessionGuard", today = today)
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val store = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) { vm.uiSnapshotState.value.displayedGeneration == 0L }

            // Seed a non-null lastMutationRejection via an import-in-progress rejection.
            vm.openAddBacklogDialog(expectedGeneration = 0L)
            vm.updateBacklogDraftChapter("Waves")
            vm.updateBacklogDraftTopic("Seed Rejection")
            val seedImport = coordinator.beginImport() as ImportBeginResult.Acquired
            try {
                vm.submitBacklogDialog()
                pumpUntil(mainDispatcher, ioDispatcher) { vm.lastMutationRejection.value != null }
            } finally {
                coordinator.endImportAfterFailureOrCancellation(seedImport.session)
            }
            val seededRejection = vm.lastMutationRejection.value
            assertEquals(MutationResult.Rejected.ImportInProgress(ImportPhase.PENDING), seededRejection)
            pumpUntil(mainDispatcher, ioDispatcher) {
                vm.versionedSnapshotState.value is VersionedSnapshotState.Ready
            }

            // A) Old save completes after requestImportLaunch() cleared the dialog.
            vm.openAddBacklogDialog(expectedGeneration = 0L)
            vm.updateBacklogDraftChapter("Modern Physics")
            vm.updateBacklogDraftTopic("Old Cleared Save")

            val enteredFirst = CompletableDeferred<Unit>()
            val releaseFirst = CompletableDeferred<Unit>()
            val firstDispatchNum = ioDispatcher.totalDispatches + 1
            ioDispatcher.onBeforeDispatch = { num ->
                if (num == firstDispatchNum) {
                    enteredFirst.complete(Unit)
                    releaseFirst.await()
                }
            }

            try {
                vm.submitBacklogDialog()
                val oldJob = vm.saveBacklogJob
                assertNotNull(oldJob)
                mainDispatcher.scheduler.runCurrent()
                withTimeout(5_000L) { enteredFirst.await() }

                val firstDone = CompletableDeferred<Unit>()
                oldJob!!.invokeOnCompletion { firstDone.complete(Unit) }

                assertTrue(vm.requestImportLaunch())
                assertNull(vm.backlogDialogState.value)

                releaseFirst.complete(Unit)
                withTimeout(5_000L) {
                    mainDispatcher.scheduler.runCurrent()
                    while (!firstDone.isCompleted) {
                        mainDispatcher.scheduler.advanceUntilIdle()
                        Thread.yield()
                    }
                }
                mainDispatcher.scheduler.runCurrent()
            } finally {
                releaseFirst.complete(Unit)
                ioDispatcher.onBeforeDispatch = null
            }

            assertNull(vm.backlogDialogState.value)
            assertEquals(seededRejection, vm.lastMutationRejection.value)
            vm.onImportPickerCancelled()

            // B) Old save completes after dialog was replaced by a brand-new session.
            vm.openAddBacklogDialog(expectedGeneration = 0L)
            vm.updateBacklogDraftChapter("Nuclear Physics")
            vm.updateBacklogDraftTopic("Old Replaced Save")

            val enteredSecond = CompletableDeferred<Unit>()
            val releaseSecond = CompletableDeferred<Unit>()
            val secondDispatchNum = ioDispatcher.totalDispatches + 1
            ioDispatcher.onBeforeDispatch = { num ->
                if (num == secondDispatchNum) {
                    enteredSecond.complete(Unit)
                    releaseSecond.await()
                }
            }

            val replacementSessionId: String
            try {
                vm.submitBacklogDialog()
                val oldJob = vm.saveBacklogJob
                assertNotNull(oldJob)
                mainDispatcher.scheduler.runCurrent()
                withTimeout(5_000L) { enteredSecond.await() }

                val secondDone = CompletableDeferred<Unit>()
                oldJob!!.invokeOnCompletion { secondDone.complete(Unit) }

                vm.openAddBacklogDialog(expectedGeneration = 0L)
                replacementSessionId = vm.backlogDialogState.value!!.sessionId
                vm.updateBacklogDraftChapter("Atoms")
                vm.updateBacklogDraftTopic("Replacement Session Draft")

                releaseSecond.complete(Unit)
                withTimeout(5_000L) {
                    mainDispatcher.scheduler.runCurrent()
                    while (!secondDone.isCompleted) {
                        mainDispatcher.scheduler.advanceUntilIdle()
                        Thread.yield()
                    }
                }
                mainDispatcher.scheduler.runCurrent()
            } finally {
                releaseSecond.complete(Unit)
                ioDispatcher.onBeforeDispatch = null
            }

            val afterOld = vm.backlogDialogState.value!!
            assertEquals(replacementSessionId, afterOld.sessionId)
            assertEquals("Atoms", afterOld.draft.chapter)
            assertEquals("Replacement Session Draft", afterOld.draft.topic)
            assertEquals(seededRejection, vm.lastMutationRejection.value)
        } finally {
            ioDispatcher.onBeforeDispatch = null
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun markBacklogCleared_atomicPreservesConcurrentUpdatesHandlesNotFoundAndPreventsDuplicates(): Unit = runBlocking {
        val db = createDatabase()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val today = LocalDate.now()
        seedUnreconciledDataset(db, tag = "BacklogClearAtomic", today = today)

        val initialBacklog = BacklogEntity(
            id = "bl_atomic_1",
            subjectId = "physics",
            chapterName = "Mechanics",
            topicTitle = "Initial Topic",
            urgency = "LOW",
            difficulty = "EASY",
            estimatedHoursToClear = 2.0f,
            recoveredHours = 0f,
            status = "UNRESOLVED",
            scheduledRecoveryDate = null,
            createdReason = "MISSED_DEADLINE",
            createdAt = 1000L
        )
        val deletedTarget = BacklogEntity(
            id = "bl_deleted_2",
            subjectId = "physics",
            chapterName = "Optics",
            topicTitle = "Deleted Target",
            urgency = "HIGH",
            difficulty = "HARD",
            estimatedHoursToClear = 3.0f,
            recoveredHours = 0f,
            status = "UNRESOLVED",
            scheduledRecoveryDate = null,
            createdReason = "MANUAL_ENTRY",
            createdAt = 2000L
        )
        db.backlogDao().insertAll(listOf(initialBacklog, deletedTarget))

        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        val mainDispatchSignal = Channel<Unit>(Channel.UNLIMITED)
        val signalingMainDispatcher = object : MainCoroutineDispatcher() {
            override val immediate: MainCoroutineDispatcher get() = this
            override fun isDispatchNeeded(context: CoroutineContext): Boolean =
                mainDispatcher.isDispatchNeeded(context)
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                mainDispatcher.dispatch(context, block)
                mainDispatchSignal.trySend(Unit)
            }
        }
        suspend fun awaitMainUntil(predicate: () -> Boolean) {
            withTimeout(5_000L) {
                mainDispatcher.scheduler.runCurrent()
                while (!predicate()) {
                    mainDispatchSignal.receive()
                    mainDispatcher.scheduler.runCurrent()
                }
            }
        }
        Dispatchers.setMain(signalingMainDispatcher)
        val store = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            pumpUntil(mainDispatcher, ioDispatcher) {
                val backlogs = vm.uiSnapshotState.value.snapshot?.backlogs.orEmpty()
                vm.uiSnapshotState.value.displayedGeneration == 0L &&
                    backlogs.any { it.id == "bl_atomic_1" } &&
                    backlogs.any { it.id == "bl_deleted_2" }
            }

            // Generate a recovery plan referencing bl_atomic_1 and bl_deleted_2.
            vm.generateBacklogRecoveryPlan(expectedGeneration = 0L)
            pumpUntil(mainDispatcher, ioDispatcher) { vm.generatedRecoveryPlan.value != null }
            assertTrue(vm.generatedRecoveryPlan.value!!.scheduledItems.any { it.backlogId == "bl_atomic_1" })

            // Part A: Hold clear in flight, update backlog concurrently, fire duplicate clear taps.
            val enteredClear = CompletableDeferred<Unit>()
            val releaseClear = CompletableDeferred<Unit>()
            val clearDispatches = AtomicInteger(0)
            val dispatchBaseline = ioDispatcher.totalDispatches
            ioDispatcher.onBeforeDispatch = { num ->
                if (num == dispatchBaseline + 1) {
                    clearDispatches.incrementAndGet()
                    enteredClear.complete(Unit)
                    releaseClear.await()
                }
            }

            vm.markBacklogCleared(initialBacklog.id, expectedGeneration = 0L)
            mainDispatcher.scheduler.runCurrent()
            withTimeout(5_000L) { enteredClear.await() }

            // Duplicate tap while clear is in flight must be ignored.
            vm.markBacklogCleared(initialBacklog.id, expectedGeneration = 0L)
            vm.markBacklogCleared(initialBacklog.id, expectedGeneration = 0L)
            mainDispatcher.scheduler.runCurrent()
            assertEquals(1, clearDispatches.get())

            // Concurrent same-generation update modifies topic, urgency, and estimated hours.
            db.backlogDao().updateBacklog(
                initialBacklog.copy(
                    topicTitle = "Concurrent Updated Topic",
                    urgency = "CRITICAL",
                    estimatedHoursToClear = 5.5f
                )
            )

            releaseClear.complete(Unit)
            pumpUntil(mainDispatcher, ioDispatcher) {
                db.backlogDao().getBacklogById("bl_atomic_1")?.status == "CLEARED"
            }
            ioDispatcher.onBeforeDispatch = null

            val cleared = db.backlogDao().getBacklogById("bl_atomic_1")!!
            assertEquals("CLEARED", cleared.status)
            assertEquals(5.5f, cleared.recoveredHours)
            assertEquals(5.5f, cleared.estimatedHoursToClear)
            assertEquals("Concurrent Updated Topic", cleared.topicTitle)
            assertEquals("CRITICAL", cleared.urgency)
            pumpUntil(mainDispatcher, ioDispatcher) { vm.generatedRecoveryPlan.value == null }

            // Part B: Re-generate plan for bl_deleted_2, seed lastMutationRejection, delete bl_deleted_2, then clear.
            vm.generateBacklogRecoveryPlan(expectedGeneration = 0L)
            pumpUntil(mainDispatcher, ioDispatcher) { vm.generatedRecoveryPlan.value != null }
            val planBeforeDelete = vm.generatedRecoveryPlan.value!!
            assertTrue(planBeforeDelete.scheduledItems.any { it.backlogId == "bl_deleted_2" })

            // Seed a rejection state so we can prove NotFound does NOT clear it.
            val seedImport = coordinator.beginImport() as ImportBeginResult.Acquired
            try {
                vm.markBacklogCleared(deletedTarget.id, expectedGeneration = 0L)
                pumpUntil(mainDispatcher, ioDispatcher) { vm.lastMutationRejection.value != null }
            } finally {
                coordinator.endImportAfterFailureOrCancellation(seedImport.session)
            }
            val seededRejection = vm.lastMutationRejection.value
            assertEquals(MutationResult.Rejected.ImportInProgress(ImportPhase.PENDING), seededRejection)
            pumpUntil(mainDispatcher, ioDispatcher) {
                vm.versionedSnapshotState.value is VersionedSnapshotState.Ready
            }

            // Delete target row concurrently, then invoke markBacklogCleared -> BacklogClearResult.NotFound.
            db.backlogDao().deleteBacklog(deletedTarget)
            awaitMainUntil {
                vm.uiSnapshotState.value.snapshot?.backlogs?.none { it.id == "bl_deleted_2" } == true
            }
            val directNotFound = repository.markBacklogCleared("bl_deleted_2", expectedGeneration = 0L)
            assertEquals(
                MutationResult.Success(
                    value = BacklogRecoveryManager.BacklogClearResult.NotFound,
                    resultingGeneration = 0L
                ),
                directNotFound
            )

            // Synchronize directly on the Job launched by vm.markBacklogCleared(...) so assertions
            // run only after the repository NotFound call AND the ViewModel's Main continuation
            // (including its when-branch and finally cleanup) have completed.
            val jobsBeforeClear = vm.viewModelScope.coroutineContext[Job]!!.children.toSet()
            val dispatchesBeforeVmClear = ioDispatcher.totalDispatches
            vm.markBacklogCleared(deletedTarget.id, expectedGeneration = 0L)
            val launchedClearJobs = vm.viewModelScope.coroutineContext[Job]!!.children
                .filterNot { it in jobsBeforeClear }
                .toList()
            assertEquals(
                "Expected vm.markBacklogCleared() to launch exactly one coroutine",
                1,
                launchedClearJobs.size
            )
            val vmClearJob = launchedClearJobs.single()
            val vmClearCompletion = CompletableDeferred<Throwable?>()
            vmClearJob.invokeOnCompletion { cause -> vmClearCompletion.complete(cause) }

            awaitMainUntil { vmClearCompletion.isCompleted }
            assertNull(
                "Expected ViewModel markBacklogCleared() NotFound coroutine to complete without error",
                vmClearCompletion.await()
            )
            assertTrue("Expected ViewModel markBacklogCleared() job to be completed", vmClearJob.isCompleted)
            assertFalse("Expected ViewModel markBacklogCleared() job not to be cancelled", vmClearJob.isCancelled)
            assertTrue(
                "Expected ViewModel markBacklogCleared() to execute on IO dispatcher",
                ioDispatcher.totalDispatches > dispatchesBeforeVmClear
            )

            assertNull(db.backlogDao().getBacklogById("bl_deleted_2"))
            assertEquals(planBeforeDelete, vm.generatedRecoveryPlan.value)
            assertEquals(seededRejection, vm.lastMutationRejection.value)
        } finally {
            ioDispatcher.onBeforeDispatch = null
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    private fun createSignalingMain(
        delegate: TestDispatcher = StandardTestDispatcher(),
        signal: Channel<Unit> = Channel(Channel.UNLIMITED)
    ): Pair<MainCoroutineDispatcher, suspend (() -> Boolean) -> Unit> {
        val dispatcher = object : MainCoroutineDispatcher() {
            override val immediate: MainCoroutineDispatcher get() = this
            override fun isDispatchNeeded(context: CoroutineContext): Boolean =
                delegate.isDispatchNeeded(context)
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                delegate.dispatch(context, block)
                signal.trySend(Unit)
            }
        }
        val awaitUntil: suspend (() -> Boolean) -> Unit = { predicate ->
            withTimeout(5_000L) {
                delegate.scheduler.runCurrent()
                while (!predicate()) {
                    signal.receive()
                    delegate.scheduler.runCurrent()
                }
            }
        }
        return dispatcher to awaitUntil
    }

    @Test
    fun onboarding_draftSurvivesFreshViewModelRecreationAndRebindsGeneration() = runBlocking {
        val db = createDatabase()
        seedUnreconciledDataset(db, tag = "OnboardRestore", today = LocalDate.now())
        val baseProfile = db.userProfileDao().getProfile()!!
        db.userProfileDao().insertOrUpdate(
            baseProfile.copy(
                displayName = "Student",
                schoolOrCoaching = "Self-Study",
                targetYear = 2026,
                onboardingCompleted = false
            )
        )

        val sharedHandle = SavedStateHandle()
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val store1 = ViewModelStore()
        val store2 = ViewModelStore()
        var collectJob1: Job? = null
        var collectJob2: Job? = null

        try {
            val vm1 = createViewModel(store1, repository, autoInitialize = false, savedStateHandle = sharedHandle)
            collectJob1 = launch(start = CoroutineStart.UNDISPATCHED) { vm1.uiSnapshotState.collect {} }
            awaitMainUntil { vm1.onboardingState.value?.capturedGeneration == 0L }

            val originalSessionId = vm1.onboardingState.value!!.sessionId
            vm1.updateOnboardingName("Riya Verma")
            vm1.updateOnboardingCoaching("Allen Kota")
            vm1.updateOnboardingGrade("Dropper")
            vm1.updateOnboardingStream("PCB")
            vm1.toggleOnboardingExam("NEET")
            vm1.updateOnboardingTargetYear(2029)
            vm1.updateOnboardingDailyHours(9.5f)
            assertFalse(sharedHandle.contains("onboarding_is_saving"))
            assertFalse(sharedHandle.contains("onboarding_captured_generation"))

            collectJob1.cancelAndJoin()
            collectJob1 = null
            store1.clear()

            // Fresh ViewModel with same SavedStateHandle simulates process recreation.
            val vm2 = createViewModel(store2, repository, autoInitialize = false, savedStateHandle = sharedHandle)
            val beforeReady = vm2.onboardingState.value!!
            assertEquals(originalSessionId, beforeReady.sessionId)
            assertNull(beforeReady.capturedGeneration)
            assertTrue(beforeReady.awaitingGenerationRebind)
            assertFalse(beforeReady.isSaving)
            assertEquals("Riya Verma", beforeReady.draft.displayName)
            assertEquals("Allen Kota", beforeReady.draft.coaching)
            assertEquals("Dropper", beforeReady.draft.grade)
            assertEquals("PCB", beforeReady.draft.stream)
            assertTrue(beforeReady.draft.targetExams.contains("NEET"))
            assertEquals(2029, beforeReady.draft.targetYear)
            assertEquals(9.5f, beforeReady.draft.dailyHours, 0.001f)

            // Submitting before first Ready snapshot keeps draft and blocks write.
            vm2.submitOnboarding()
            assertNotNull(vm2.onboardingState.value?.persistenceError)
            assertNull(vm2.saveOnboardingJob)

            // First Ready snapshot rebinds generation WITHOUT overwriting restored draft.
            collectJob2 = launch(start = CoroutineStart.UNDISPATCHED) { vm2.uiSnapshotState.collect {} }
            awaitMainUntil { vm2.onboardingState.value?.awaitingGenerationRebind == false }
            val afterReady = vm2.onboardingState.value!!
            assertEquals(0L, afterReady.capturedGeneration)
            assertEquals("Riya Verma", afterReady.draft.displayName)
            assertEquals("Allen Kota", afterReady.draft.coaching)
            assertEquals(2029, afterReady.draft.targetYear)
            assertEquals(9.5f, afterReady.draft.dailyHours, 0.001f)
        } finally {
            collectJob1?.cancelAndJoin()
            collectJob2?.cancelAndJoin()
            store1.clear()
            store2.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun onboarding_unrelatedProfileEmissionDoesNotOverwriteActiveDraft() = runBlocking {
        val db = createDatabase()
        seedUnreconciledDataset(db, tag = "OnboardUnrelated", today = LocalDate.now())
        val baseProfile = db.userProfileDao().getProfile()!!
        db.userProfileDao().insertOrUpdate(
            baseProfile.copy(
                displayName = "Student",
                streakCurrent = 2,
                streakLongest = 5,
                onboardingCompleted = false
            )
        )

        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val store = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            awaitMainUntil { vm.onboardingState.value?.capturedGeneration == 0L }

            vm.updateOnboardingName("Kabir In Progress")
            vm.updateOnboardingCoaching("FIITJEE")
            vm.updateOnboardingDailyHours(8.0f)

            // Simulate unrelated background streak update emitting a new UserProfileEntity.
            val currentDbProfile = db.userProfileDao().getProfile()!!
            db.userProfileDao().insertOrUpdate(
                currentDbProfile.copy(
                    streakCurrent = 11,
                    streakLongest = 20,
                    lastActiveDate = "2026-12-19"
                )
            )
            awaitMainUntil { vm.uiSnapshotState.value.snapshot?.userProfile?.streakCurrent == 11 }

            val draft = vm.onboardingState.value!!.draft
            assertEquals("Kabir In Progress", draft.displayName)
            assertEquals("FIITJEE", draft.coaching)
            assertEquals(8.0f, draft.dailyHours, 0.001f)
        } finally {
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun onboarding_atomicSavePreservesConcurrentSameGenerationStreakAndUnrelatedFields() = runBlocking {
        val db = createDatabase()
        seedUnreconciledDataset(db, tag = "OnboardAtomic", today = LocalDate.now())
        val baseProfile = db.userProfileDao().getProfile()!!
        db.userProfileDao().insertOrUpdate(
            baseProfile.copy(
                displayName = "Student",
                streakCurrent = 1,
                streakLongest = 3,
                productiveTimeSlots = "EARLY_MORNING",
                breakPreferenceMinutes = 15,
                lastActiveDate = "2026-12-10",
                onboardingCompleted = false
            )
        )

        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val store = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            awaitMainUntil { vm.onboardingState.value?.capturedGeneration == 0L }

            vm.updateOnboardingName("Ananya Rao")
            vm.updateOnboardingCoaching("Self-Study")
            vm.updateOnboardingGrade("12")
            vm.updateOnboardingStream("PCM")
            vm.updateOnboardingTargetYear(2027)
            vm.updateOnboardingDailyHours(7.5f)

            val enteredSave = CompletableDeferred<Unit>()
            val releaseSave = CompletableDeferred<Unit>()
            val saveDispatchBaseline = ioDispatcher.totalDispatches
            ioDispatcher.onBeforeDispatch = { num ->
                if (num == saveDispatchBaseline + 1) {
                    enteredSave.complete(Unit)
                    releaseSave.await()
                }
            }

            // First submit starts save; duplicate submit must be ignored.
            vm.submitOnboarding()
            awaitMainUntil { vm.onboardingState.value?.isSaving == true }
            val firstJob = vm.saveOnboardingJob!!
            vm.submitOnboarding()
            assertSame(firstJob, vm.saveOnboardingJob)
            withTimeout(5_000L) { enteredSave.await() }

            // Concurrent same-generation streak & preference update commits before save finishes.
            val latestBeforeSave = db.userProfileDao().getProfile()!!
            db.userProfileDao().insertOrUpdate(
                latestBeforeSave.copy(
                    streakCurrent = 9,
                    streakLongest = 14,
                    productiveTimeSlots = "LATE_NIGHT",
                    breakPreferenceMinutes = 25,
                    lastActiveDate = "2026-12-19"
                )
            )

            releaseSave.complete(Unit)
            val completion = CompletableDeferred<Throwable?>()
            firstJob.invokeOnCompletion { cause -> completion.complete(cause) }
            awaitMainUntil { completion.isCompleted }
            ioDispatcher.onBeforeDispatch = null

            assertNull(completion.await())
            assertEquals(1L, vm.onboardingCompletedEvent.value)
            assertNull(vm.onboardingState.value)

            val persisted = db.userProfileDao().getProfile()!!
            assertTrue(persisted.onboardingCompleted)
            assertEquals("Ananya Rao", persisted.displayName)
            assertEquals(2027, persisted.targetYear)
            assertEquals(7.5f, persisted.dailyTargetHours, 0.001f)
            // Latest concurrent unrelated fields preserved atomically.
            assertEquals(9, persisted.streakCurrent)
            assertEquals(14, persisted.streakLongest)
            assertEquals("LATE_NIGHT", persisted.productiveTimeSlots)
            assertEquals(25, persisted.breakPreferenceMinutes)
            assertEquals("2026-12-19", persisted.lastActiveDate)
        } finally {
            ioDispatcher.onBeforeDispatch = null
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun onboarding_rejectsImportInProgressStaleGenerationAndProfileNotFoundWhilePreservingDraft() = runBlocking {
        val db = createDatabase()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        seedUnreconciledDataset(db, tag = "OnboardReject", today = LocalDate.now())
        val baseProfile = db.userProfileDao().getProfile()!!
        db.userProfileDao().insertOrUpdate(
            baseProfile.copy(displayName = "Student", onboardingCompleted = false)
        )

        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val store = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            awaitMainUntil { vm.onboardingState.value?.capturedGeneration == 0L }

            vm.updateOnboardingName("Meera Draft")
            vm.updateOnboardingCoaching("Aakash")

            // 1. ImportInProgress rejection preserves draft and never emits completion event.
            val importSession = coordinator.beginImport() as ImportBeginResult.Acquired
            try {
                vm.submitOnboarding()
                val job = vm.saveOnboardingJob!!
                val done = CompletableDeferred<Throwable?>()
                job.invokeOnCompletion { done.complete(it) }
                awaitMainUntil { done.isCompleted }
                assertNull(done.await())
            } finally {
                coordinator.endImportAfterFailureOrCancellation(importSession.session)
            }
            assertEquals(0L, vm.onboardingCompletedEvent.value)
            assertFalse(vm.onboardingState.value!!.isSaving)
            assertEquals("Meera Draft", vm.onboardingState.value!!.draft.displayName)
            assertTrue(vm.onboardingState.value!!.persistenceError!!.contains("import", ignoreCase = true))

            // 2. ProfileNotFound typed result preserves draft and does not navigate.
            db.userProfileDao().deleteAll()
            vm.retryOnboardingSave()
            val notFoundJob = vm.saveOnboardingJob!!
            val notFoundDone = CompletableDeferred<Throwable?>()
            notFoundJob.invokeOnCompletion { notFoundDone.complete(it) }
            awaitMainUntil { notFoundDone.isCompleted }
            assertNull(notFoundDone.await())
            assertEquals(0L, vm.onboardingCompletedEvent.value)
            assertEquals("Meera Draft", vm.onboardingState.value!!.draft.displayName)
            assertTrue(vm.onboardingState.value!!.persistenceError!!.contains("could not be found", ignoreCase = true))

            // Restore profile row and advance generation to trigger StaleGeneration rejection.
            val commitSession = coordinator.beginImport() as ImportBeginResult.Acquired
            coordinator.activateImportAndRunTransaction(db, commitSession.session) {
                db.userProfileDao().insertOrUpdate(baseProfile.copy(displayName = "Student", onboardingCompleted = false))
            }

            vm.retryOnboardingSave()
            val staleJob = vm.saveOnboardingJob!!
            val staleDone = CompletableDeferred<Throwable?>()
            staleJob.invokeOnCompletion { staleDone.complete(it) }
            awaitMainUntil { staleDone.isCompleted }
            assertNull(staleDone.await())
            assertEquals(0L, vm.onboardingCompletedEvent.value)
            assertEquals("Meera Draft", vm.onboardingState.value!!.draft.displayName)
            assertTrue(vm.onboardingState.value!!.persistenceError!!.contains("changed", ignoreCase = true))
        } finally {
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun onboarding_persistenceExceptionRetryAndCancellationBehaveSafely() = runBlocking {
        val db = createDatabase()
        seedUnreconciledDataset(db, tag = "OnboardErr", today = LocalDate.now())
        val baseProfile = db.userProfileDao().getProfile()!!
        db.userProfileDao().insertOrUpdate(
            baseProfile.copy(displayName = "Student", onboardingCompleted = false)
        )

        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val store = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            awaitMainUntil { vm.onboardingState.value?.capturedGeneration == 0L }

            vm.updateOnboardingName("Rohan Retry")
            vm.updateOnboardingCoaching("Self-Study")

            // 1. Persistence exception inside Room transaction preserves draft and exposes retry.
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_profile_insert BEFORE INSERT ON user_profile BEGIN SELECT RAISE(ABORT, 'disk_full_onboarding'); END"
            )
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_profile_update BEFORE UPDATE ON user_profile BEGIN SELECT RAISE(ABORT, 'disk_full_onboarding'); END"
            )
            vm.submitOnboarding()
            val errJob = vm.saveOnboardingJob!!
            val errDone = CompletableDeferred<Throwable?>()
            errJob.invokeOnCompletion { errDone.complete(it) }
            awaitMainUntil { errDone.isCompleted }
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_profile_insert")
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_profile_update")

            assertNull(errDone.await())
            assertEquals(0L, vm.onboardingCompletedEvent.value)
            assertFalse(vm.onboardingState.value!!.isSaving)
            assertEquals("Rohan Retry", vm.onboardingState.value!!.draft.displayName)
            assertTrue(vm.onboardingState.value!!.persistenceError!!.contains("disk_full_onboarding"))

            // 2. CancellationException is rethrown (job cancelled) and cleans up isSaving.
            val enteredCancel = CompletableDeferred<Unit>()
            val releaseCancel = CompletableDeferred<Unit>()
            val cancelBaseline = ioDispatcher.totalDispatches
            ioDispatcher.onBeforeDispatch = { num ->
                if (num == cancelBaseline + 1) {
                    enteredCancel.complete(Unit)
                    releaseCancel.await()
                }
            }
            vm.retryOnboardingSave()
            awaitMainUntil { vm.onboardingState.value?.isSaving == true }
            val cancelJob = vm.saveOnboardingJob!!
            val cancelDone = CompletableDeferred<Throwable?>()
            cancelJob.invokeOnCompletion { cancelDone.complete(it) }
            withTimeout(5_000L) { enteredCancel.await() }
            cancelJob.cancel()
            releaseCancel.complete(Unit)
            awaitMainUntil { cancelDone.isCompleted }
            ioDispatcher.onBeforeDispatch = null

            assertTrue(cancelJob.isCancelled)
            assertTrue(cancelDone.await() is kotlinx.coroutines.CancellationException)
            assertFalse(vm.onboardingState.value!!.isSaving)
            assertEquals(0L, vm.onboardingCompletedEvent.value)

            // 3. Subsequent retry succeeds and triggers completion event.
            vm.retryOnboardingSave()
            val okJob = vm.saveOnboardingJob!!
            val okDone = CompletableDeferred<Throwable?>()
            okJob.invokeOnCompletion { okDone.complete(it) }
            awaitMainUntil { okDone.isCompleted }
            assertNull(okDone.await())
            assertEquals(1L, vm.onboardingCompletedEvent.value)
            assertNull(vm.onboardingState.value)
            assertTrue(db.userProfileDao().getProfile()!!.onboardingCompleted)
            assertEquals("Rohan Retry", db.userProfileDao().getProfile()!!.displayName)
        } finally {
            ioDispatcher.onBeforeDispatch = null
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun onboarding_importLifecycleClearsDraftAndBlocksStaleSaveCompletion() = runBlocking {
        val db = createDatabase()
        seedUnreconciledDataset(db, tag = "OnboardImport", today = LocalDate.now())
        val baseProfile = db.userProfileDao().getProfile()!!
        db.userProfileDao().insertOrUpdate(
            baseProfile.copy(displayName = "Student", onboardingCompleted = false)
        )

        val sharedHandle = SavedStateHandle()
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val store = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false, savedStateHandle = sharedHandle)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            awaitMainUntil { vm.onboardingState.value?.capturedGeneration == 0L }

            vm.updateOnboardingName("Pre-Import Draft")
            vm.updateOnboardingCoaching("Pre-Import Coaching")

            val enteredSave = CompletableDeferred<Unit>()
            val releaseSave = CompletableDeferred<Unit>()
            val baseline = ioDispatcher.totalDispatches
            ioDispatcher.onBeforeDispatch = { num ->
                if (num == baseline + 1) {
                    enteredSave.complete(Unit)
                    releaseSave.await()
                }
            }

            vm.submitOnboarding()
            awaitMainUntil { vm.onboardingState.value?.isSaving == true }
            val staleJob = vm.saveOnboardingJob!!
            val staleDone = CompletableDeferred<Throwable?>()
            staleJob.invokeOnCompletion { staleDone.complete(it) }
            withTimeout(5_000L) { enteredSave.await() }

            // Import launch invalidates active onboarding draft & SavedStateHandle keys and cancels save job.
            assertTrue(vm.requestImportLaunch())
            assertNull(vm.onboardingState.value)
            assertFalse(sharedHandle.contains("onboarding_draft_active"))
            assertFalse(sharedHandle.contains("onboarding_draft_name"))

            releaseSave.complete(Unit)
            awaitMainUntil { staleDone.isCompleted }
            ioDispatcher.onBeforeDispatch = null

            // Stale completion must NOT emit onboardingCompletedEvent.
            assertEquals(0L, vm.onboardingCompletedEvent.value)
            assertNull(vm.onboardingState.value)
        } finally {
            ioDispatcher.onBeforeDispatch = null
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun onboarding_validationExplicitlyHandlesYearExamsBlankFieldsAndNonFiniteHours() = runBlocking {
        val db = createDatabase()
        seedUnreconciledDataset(db, tag = "OnboardValidate", today = LocalDate.now())
        val baseProfile = db.userProfileDao().getProfile()!!
        db.userProfileDao().insertOrUpdate(
            baseProfile.copy(
                displayName = "Imported Student",
                schoolOrCoaching = "Resonance",
                targetExams = "JEE_ADVANCED,BITSAT",
                targetYear = 2029,
                dailyTargetHours = 8.5f,
                onboardingCompleted = false
            )
        )

        val sharedHandle = SavedStateHandle(
            mapOf(
                "onboarding_draft_active" to true,
                "onboarding_session_id" to "sess_invalid_1",
                "onboarding_draft_name" to "   ",
                "onboarding_draft_grade" to "12",
                "onboarding_draft_stream" to "PCM",
                "onboarding_draft_exams" to arrayListOf<String>(),
                "onboarding_draft_year" to 2019,
                "onboarding_draft_hours" to Float.NaN,
                "onboarding_draft_coaching" to "   "
            )
        )
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val store = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false, savedStateHandle = sharedHandle)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            awaitMainUntil { vm.onboardingState.value?.capturedGeneration == 0L }

            val dispatchBaseline = ioDispatcher.totalDispatches
            vm.submitOnboarding()
            val errors = vm.onboardingState.value!!.validationErrors
            assertEquals(5, errors.size)
            assertTrue(errors.any { it.contains("name", ignoreCase = true) })
            assertTrue(errors.any { it.contains("school or coaching", ignoreCase = true) })
            assertTrue(errors.any { it.contains("target exam", ignoreCase = true) })
            assertTrue(errors.any { it.contains("2020 and 2100") })
            assertTrue(errors.any { it.contains("4.0 and 14.0") })
            assertEquals(dispatchBaseline, ioDispatcher.totalDispatches)
            assertEquals(0L, vm.onboardingCompletedEvent.value)

            // Out-of-range finite hours also rejected.
            vm.updateOnboardingDailyHours(2.0f)
            vm.submitOnboarding()
            assertTrue(vm.onboardingState.value!!.validationErrors.any { it.contains("4.0 and 14.0") })
            vm.updateOnboardingDailyHours(16.0f)
            vm.submitOnboarding()
            assertTrue(vm.onboardingState.value!!.validationErrors.any { it.contains("4.0 and 14.0") })

            // Legitimate imported year outside 2026..2028 (e.g. 2029) is preserved and accepted.
            val importedDraft = StudyViewModel.onboardingDraftFromProfile(db.userProfileDao().getProfile()!!)
            assertEquals(2029, importedDraft.targetYear)
            assertEquals(listOf("JEE_ADVANCED", "BITSAT"), importedDraft.targetExams)
            assertTrue(StudyViewModel.validateOnboardingDraft(importedDraft).isEmpty())
        } finally {
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun onboarding_staleGenerationInvalidatesSessionBlocksResubmitAndPreventsAutoRebindEvenAcrossRecreation() = runBlocking {
        val db = createDatabase()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        seedUnreconciledDataset(db, tag = "OnboardStaleInvalid", today = LocalDate.now())
        val baseProfile = db.userProfileDao().getProfile()!!
        db.userProfileDao().insertOrUpdate(
            baseProfile.copy(displayName = "Student", onboardingCompleted = false)
        )

        val sharedHandle = SavedStateHandle()
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val store1 = ViewModelStore()
        val store2 = ViewModelStore()
        var collectJob1: Job? = null
        var collectJob2: Job? = null

        try {
            val vm1 = createViewModel(store1, repository, autoInitialize = false, savedStateHandle = sharedHandle)
            collectJob1 = launch(start = CoroutineStart.UNDISPATCHED) { vm1.uiSnapshotState.collect {} }
            awaitMainUntil { vm1.onboardingState.value?.capturedGeneration == 0L }

            val oldSessionId = vm1.onboardingState.value!!.sessionId
            vm1.updateOnboardingName("Pre-Import Draft")
            vm1.updateOnboardingCoaching("Old Coaching")

            // Advance dataset generation to 1 with a new post-import profile.
            val commitSession = coordinator.beginImport() as ImportBeginResult.Acquired
            coordinator.activateImportAndRunTransaction(db, commitSession.session) {
                db.userProfileDao().insertOrUpdate(
                    baseProfile.copy(
                        displayName = "Post-Import Aspirant",
                        schoolOrCoaching = "New Coaching",
                        targetYear = 2029,
                        onboardingCompleted = false
                    )
                )
            }
            awaitMainUntil { vm1.uiSnapshotState.value.snapshot?.generation == 1L }

            // Old draft must NOT auto-rebind to generation 1.
            assertEquals(0L, vm1.onboardingState.value!!.capturedGeneration)
            assertFalse(vm1.onboardingState.value!!.isSessionInvalidated)

            // Submitting triggers StaleGeneration and invalidates the old session.
            vm1.submitOnboarding()
            val staleJob = vm1.saveOnboardingJob!!
            val staleDone = CompletableDeferred<Throwable?>()
            staleJob.invokeOnCompletion { staleDone.complete(it) }
            awaitMainUntil { staleDone.isCompleted }
            assertNull(staleDone.await())

            val invalidated = vm1.onboardingState.value!!
            assertTrue(invalidated.isSessionInvalidated)
            assertFalse(invalidated.awaitingGenerationRebind)
            assertFalse(invalidated.isSaving)
            assertEquals(oldSessionId, invalidated.sessionId)
            assertEquals(0L, invalidated.capturedGeneration)
            assertEquals("Pre-Import Draft", invalidated.draft.displayName)
            assertEquals("Old Coaching", invalidated.draft.coaching)
            assertTrue(invalidated.persistenceError!!.contains("cannot safely be retried", ignoreCase = true))
            assertEquals(true, sharedHandle.get<Boolean>("onboarding_session_invalidated"))
            assertEquals(0L, vm1.onboardingCompletedEvent.value)

            // Old draft cannot be edited or resubmitted using the stale generation.
            val dispatchBaseline = ioDispatcher.totalDispatches
            vm1.updateOnboardingName("Should Be Ignored")
            vm1.submitOnboarding()
            assertEquals("Pre-Import Draft", vm1.onboardingState.value!!.draft.displayName)
            assertNull(vm1.saveOnboardingJob)
            assertEquals(dispatchBaseline, ioDispatcher.totalDispatches)
            assertEquals(0L, vm1.onboardingCompletedEvent.value)
            assertEquals("Post-Import Aspirant", db.userProfileDao().getProfile()!!.displayName)
            assertFalse(db.userProfileDao().getProfile()!!.onboardingCompleted)

            // Even across process recreation, invalidated session must NOT auto-rebind to generation 1.
            collectJob1.cancelAndJoin()
            collectJob1 = null
            store1.clear()

            val vm2 = createViewModel(store2, repository, autoInitialize = false, savedStateHandle = sharedHandle)
            val restored = vm2.onboardingState.value!!
            assertTrue(restored.isSessionInvalidated)
            assertFalse(restored.awaitingGenerationRebind)
            assertNull(restored.capturedGeneration)
            assertEquals(oldSessionId, restored.sessionId)
            assertEquals("Pre-Import Draft", restored.draft.displayName)

            collectJob2 = launch(start = CoroutineStart.UNDISPATCHED) { vm2.uiSnapshotState.collect {} }
            awaitMainUntil { vm2.uiSnapshotState.value.snapshot?.generation == 1L }

            val afterReady = vm2.onboardingState.value!!
            assertTrue(afterReady.isSessionInvalidated)
            assertFalse(afterReady.awaitingGenerationRebind)
            assertNull(afterReady.capturedGeneration)

            val recreatedDispatchBaseline = ioDispatcher.totalDispatches
            vm2.submitOnboarding()
            assertNull(vm2.saveOnboardingJob)
            assertEquals(recreatedDispatchBaseline, ioDispatcher.totalDispatches)
            assertEquals(0L, vm2.onboardingCompletedEvent.value)
        } finally {
            collectJob1?.cancelAndJoin()
            collectJob2?.cancelAndJoin()
            store1.clear()
            store2.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun onboarding_staleSessionRestartRejectsDuringImportThenCreatesFreshSessionAndSaves() = runBlocking {
        val db = createDatabase()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        seedUnreconciledDataset(db, tag = "OnboardStaleRestart", today = LocalDate.now())
        val baseProfile = db.userProfileDao().getProfile()!!
        db.userProfileDao().insertOrUpdate(
            baseProfile.copy(displayName = "Student", onboardingCompleted = false)
        )

        val sharedHandle = SavedStateHandle()
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val store = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false, savedStateHandle = sharedHandle)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            awaitMainUntil { vm.onboardingState.value?.capturedGeneration == 0L }

            val oldSessionId = vm.onboardingState.value!!.sessionId
            vm.updateOnboardingName("Pre-Import Name")
            vm.updateOnboardingCoaching("Old Institute")

            // Advance dataset generation to 1.
            val commitSession = coordinator.beginImport() as ImportBeginResult.Acquired
            coordinator.activateImportAndRunTransaction(db, commitSession.session) {
                db.userProfileDao().insertOrUpdate(
                    baseProfile.copy(
                        displayName = "Post-Import Student",
                        schoolOrCoaching = "New Institute",
                        targetYear = 2029,
                        dailyTargetHours = 8.0f,
                        onboardingCompleted = false
                    )
                )
            }
            awaitMainUntil { vm.uiSnapshotState.value.snapshot?.generation == 1L }

            vm.submitOnboarding()
            val staleJob = vm.saveOnboardingJob!!
            val staleDone = CompletableDeferred<Throwable?>()
            staleJob.invokeOnCompletion { staleDone.complete(it) }
            awaitMainUntil { staleDone.isCompleted }
            assertNull(staleDone.await())
            assertTrue(vm.onboardingState.value!!.isSessionInvalidated)

            // Active import must reject explicit restart and preserve the stale draft for review.
            val blockedImport = coordinator.beginImport() as ImportBeginResult.Acquired
            try {
                assertFalse(vm.restartOnboardingFromLatestProfile())
                val stillInvalid = vm.onboardingState.value!!
                assertTrue(stillInvalid.isSessionInvalidated)
                assertEquals(oldSessionId, stillInvalid.sessionId)
                assertEquals("Pre-Import Name", stillInvalid.draft.displayName)
                assertTrue(stillInvalid.persistenceError!!.contains("import", ignoreCase = true))
            } finally {
                coordinator.endImportAfterFailureOrCancellation(blockedImport.session)
            }

            awaitMainUntil { vm.versionedSnapshotState.value is VersionedSnapshotState.Ready }

            // Explicit restart creates a fresh session with a new sessionId and latest Ready generation.
            assertTrue(vm.restartOnboardingFromLatestProfile())
            val fresh = vm.onboardingState.value!!
            assertNotEquals(oldSessionId, fresh.sessionId)
            assertFalse(fresh.isSessionInvalidated)
            assertFalse(fresh.awaitingGenerationRebind)
            assertEquals(1L, fresh.capturedGeneration)
            assertNull(fresh.persistenceError)
            assertEquals("Post-Import Student", fresh.draft.displayName)
            assertEquals("New Institute", fresh.draft.coaching)
            assertEquals(2029, fresh.draft.targetYear)
            assertEquals(8.0f, fresh.draft.dailyHours, 0.001f)
            assertFalse(sharedHandle.contains("onboarding_session_invalidated"))
            assertEquals(0L, vm.onboardingCompletedEvent.value)

            // New session can save successfully against generation 1.
            vm.updateOnboardingName("Fresh Confirmed Name")
            vm.submitOnboarding()
            val freshJob = vm.saveOnboardingJob!!
            val freshDone = CompletableDeferred<Throwable?>()
            freshJob.invokeOnCompletion { freshDone.complete(it) }
            awaitMainUntil { freshDone.isCompleted }
            assertNull(freshDone.await())

            assertEquals(1L, vm.onboardingCompletedEvent.value)
            assertNull(vm.onboardingState.value)
            val saved = db.userProfileDao().getProfile()!!
            assertTrue(saved.onboardingCompleted)
            assertEquals("Fresh Confirmed Name", saved.displayName)
            assertEquals(2029, saved.targetYear)
        } finally {
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun onboarding_retryAfterStaleDelegatesToFreshRestartWithoutResubmittingOldDraft() = runBlocking {
        val db = createDatabase()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        seedUnreconciledDataset(db, tag = "OnboardRetryStale", today = LocalDate.now())
        val baseProfile = db.userProfileDao().getProfile()!!
        db.userProfileDao().insertOrUpdate(
            baseProfile.copy(displayName = "Student", onboardingCompleted = false)
        )

        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val store = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            awaitMainUntil { vm.onboardingState.value?.capturedGeneration == 0L }

            val oldSessionId = vm.onboardingState.value!!.sessionId
            vm.updateOnboardingName("Old Stale Draft")

            val commitSession = coordinator.beginImport() as ImportBeginResult.Acquired
            coordinator.activateImportAndRunTransaction(db, commitSession.session) {
                db.userProfileDao().insertOrUpdate(
                    baseProfile.copy(
                        displayName = "Imported Ready Name",
                        schoolOrCoaching = "Imported Coaching",
                        onboardingCompleted = false
                    )
                )
            }
            awaitMainUntil { vm.uiSnapshotState.value.snapshot?.generation == 1L }

            vm.submitOnboarding()
            val staleJob = vm.saveOnboardingJob!!
            val staleDone = CompletableDeferred<Throwable?>()
            staleJob.invokeOnCompletion { staleDone.complete(it) }
            awaitMainUntil { staleDone.isCompleted }
            assertNull(staleDone.await())
            assertTrue(vm.onboardingState.value!!.isSessionInvalidated)

            // Calling retryOnboardingSave() (wired to UI restart button) must NOT resubmit old draft.
            val dispatchBaseline = ioDispatcher.totalDispatches
            vm.retryOnboardingSave()
            val fresh = vm.onboardingState.value!!
            assertEquals(dispatchBaseline, ioDispatcher.totalDispatches)
            assertNull(vm.saveOnboardingJob)
            assertNotEquals(oldSessionId, fresh.sessionId)
            assertFalse(fresh.isSessionInvalidated)
            assertEquals(1L, fresh.capturedGeneration)
            assertEquals("Imported Ready Name", fresh.draft.displayName)
            assertEquals(0L, vm.onboardingCompletedEvent.value)
            assertFalse(db.userProfileDao().getProfile()!!.onboardingCompleted)
        } finally {
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun onboarding_oldSessionCompletionAndFinallyCannotMutateActiveNewSession() = runBlocking {
        val db = createDatabase()
        seedUnreconciledDataset(db, tag = "OnboardOldSessionIso", today = LocalDate.now())
        val baseProfile = db.userProfileDao().getProfile()!!
        db.userProfileDao().insertOrUpdate(
            baseProfile.copy(displayName = "Student", onboardingCompleted = false)
        )

        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val store = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            awaitMainUntil { vm.onboardingState.value?.capturedGeneration == 0L }

            val session1Id = vm.onboardingState.value!!.sessionId
            vm.updateOnboardingName("Session One Draft")

            val enteredJob1 = CompletableDeferred<Unit>()
            val releaseJob1 = CompletableDeferred<Unit>()
            val enteredJob2 = CompletableDeferred<Unit>()
            val releaseJob2 = CompletableDeferred<Unit>()
            val baseline = ioDispatcher.totalDispatches
            ioDispatcher.onBeforeDispatch = { num ->
                when (num) {
                    baseline + 1 -> {
                        enteredJob1.complete(Unit)
                        releaseJob1.await()
                    }
                    baseline + 2 -> {
                        enteredJob2.complete(Unit)
                        releaseJob2.await()
                    }
                }
            }

            // Start session 1 save and pause it before its DB transaction runs.
            vm.submitOnboarding()
            awaitMainUntil { vm.onboardingState.value?.isSaving == true }
            val job1 = vm.saveOnboardingJob!!
            val job1Done = CompletableDeferred<Throwable?>()
            job1.invokeOnCompletion { job1Done.complete(it) }
            withTimeout(5_000L) { enteredJob1.await() }

            // Invalidate session 1 via import launch lifecycle and start fresh session 2.
            assertTrue(vm.requestImportLaunch())
            vm.onImportPickerCancelled()
            vm.ensureOnboardingDraftInitialized()
            val session2Id = vm.onboardingState.value!!.sessionId
            assertNotEquals(session1Id, session2Id)
            vm.updateOnboardingName("Session Two Draft")

            // Start session 2 save and pause it while job1 completes.
            vm.submitOnboarding()
            awaitMainUntil { vm.onboardingState.value?.isSaving == true }
            val job2 = vm.saveOnboardingJob!!
            val job2Done = CompletableDeferred<Throwable?>()
            job2.invokeOnCompletion { job2Done.complete(it) }
            withTimeout(5_000L) { enteredJob2.await() }

            // Release old job1 first; its catch/finally must not mutate session2 or clear job2.
            releaseJob1.complete(Unit)
            awaitMainUntil { job1Done.isCompleted }
            assertTrue(job1.isCancelled)
            assertTrue(job1Done.await() is kotlinx.coroutines.CancellationException)

            val session2MidSave = vm.onboardingState.value!!
            assertEquals(session2Id, session2MidSave.sessionId)
            assertTrue(session2MidSave.isSaving)
            assertSame(job2, vm.saveOnboardingJob)
            assertEquals("Session Two Draft", session2MidSave.draft.displayName)
            assertNull(session2MidSave.persistenceError)
            assertEquals(0L, vm.onboardingCompletedEvent.value)

            // Now release job2 and verify session 2 commits cleanly.
            releaseJob2.complete(Unit)
            awaitMainUntil { job2Done.isCompleted }
            ioDispatcher.onBeforeDispatch = null
            assertNull(job2Done.await())

            assertEquals(1L, vm.onboardingCompletedEvent.value)
            assertNull(vm.onboardingState.value)
            val persisted = db.userProfileDao().getProfile()!!
            assertTrue(persisted.onboardingCompleted)
            assertEquals("Session Two Draft", persisted.displayName)
        } finally {
            ioDispatcher.onBeforeDispatch = null
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // ---- Phase 3B.3.6: Settings Draft Safety & Atomic Profile Mutation Tests ----

    @Test
    fun settings_submitAndLegacyUpdatePreserveConcurrentSameGenerationProfileFields() = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now()
        seedUnreconciledDataset(db, tag = "SettingsAtomicSave", today = today)
        val baseProfile = db.userProfileDao().getProfile()!!
        db.userProfileDao().insertOrUpdate(
            baseProfile.copy(
                displayName = "Original Name",
                schoolOrCoaching = "Original Coaching",
                dailyTargetHours = 6.5f,
                grade = "12",
                stream = "PCM",
                targetExams = "JEE_MAIN,BITSAT",
                targetYear = 2027,
                productiveTimeSlots = "EARLY_MORNING",
                breakPreferenceMinutes = 10,
                streakCurrent = 3,
                streakLongest = 7,
                lastActiveDate = "2026-01-01",
                onboardingCompleted = true
            )
        )

        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val store = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            awaitMainUntil { vm.uiSnapshotState.value.snapshot?.generation == 0L }

            vm.ensureSettingsDraftInitialized()
            vm.updateSettingsName("Updated Draft Name")
            vm.updateSettingsCoaching("Resonance Kota")
            vm.updateSettingsDailyHours(9.0f)

            // Concurrent same-generation update touches non-Settings profile fields while Settings save is paused pre-tx.
            val enteredSave = CompletableDeferred<Unit>()
            val releaseSave = CompletableDeferred<Unit>()
            val baseline1 = ioDispatcher.totalDispatches
            ioDispatcher.onBeforeDispatch = { num ->
                if (num == baseline1 + 1) {
                    enteredSave.complete(Unit)
                    releaseSave.await()
                }
            }

            vm.submitSettingsProfile()
            awaitMainUntil { vm.settingsState.value?.isSaving == true }
            val saveJob1 = vm.saveSettingsJob!!
            val saveDone1 = CompletableDeferred<Throwable?>()
            saveJob1.invokeOnCompletion { saveDone1.complete(it) }
            withTimeout(5_000L) { enteredSave.await() }

            val concurrent = db.userProfileDao().getProfile()!!
            db.userProfileDao().insertOrUpdate(
                concurrent.copy(
                    streakCurrent = 12,
                    streakLongest = 25,
                    lastActiveDate = today.toString(),
                    productiveTimeSlots = "EVENING,LATE_NIGHT",
                    breakPreferenceMinutes = 20
                )
            )

            releaseSave.complete(Unit)
            awaitMainUntil { saveDone1.isCompleted }
            ioDispatcher.onBeforeDispatch = null
            assertNull(saveDone1.await())

            val saved1 = db.userProfileDao().getProfile()!!
            assertEquals("Updated Draft Name", saved1.displayName)
            assertEquals("Resonance Kota", saved1.schoolOrCoaching)
            assertEquals(9.0f, saved1.dailyTargetHours, 0.001f)
            assertEquals(12, saved1.streakCurrent)
            assertEquals(25, saved1.streakLongest)
            assertEquals(today.toString(), saved1.lastActiveDate)
            assertEquals("EVENING,LATE_NIGHT", saved1.productiveTimeSlots)
            assertEquals(20, saved1.breakPreferenceMinutes)
            assertEquals("JEE_MAIN,BITSAT", saved1.targetExams)
            assertEquals(2027, saved1.targetYear)
            assertTrue(saved1.onboardingCompleted)
            assertEquals(1L, vm.settingsSavedEvent.value)
            assertFalse(vm.settingsState.value!!.isDirty)
            assertFalse(vm.settingsState.value!!.isSaving)

            // Legacy updateProfileSettings() also uses atomic profile mutation and preserves concurrent fields.
            val enteredLegacy = CompletableDeferred<Unit>()
            val releaseLegacy = CompletableDeferred<Unit>()
            val baseline2 = ioDispatcher.totalDispatches
            ioDispatcher.onBeforeDispatch = { num ->
                if (num == baseline2 + 1) {
                    enteredLegacy.complete(Unit)
                    releaseLegacy.await()
                }
            }

            vm.updateProfileSettings(
                displayName = "Legacy Atomic Name",
                schoolOrCoaching = "Allen Kota",
                dailyHours = 8.0f,
                expectedGeneration = 0L
            )
            val legacyJob = vm.saveSettingsJob!!
            val legacyDone = CompletableDeferred<Throwable?>()
            legacyJob.invokeOnCompletion { legacyDone.complete(it) }
            awaitMainUntil { enteredLegacy.isCompleted }
            withTimeout(5_000L) { enteredLegacy.await() }

            val concurrent2 = db.userProfileDao().getProfile()!!
            db.userProfileDao().insertOrUpdate(
                concurrent2.copy(
                    streakCurrent = 13,
                    streakLongest = 26,
                    lastActiveDate = "2026-12-20",
                    productiveTimeSlots = "EARLY_MORNING,AFTERNOON",
                    breakPreferenceMinutes = 15
                )
            )

            releaseLegacy.complete(Unit)
            awaitMainUntil { legacyDone.isCompleted }
            ioDispatcher.onBeforeDispatch = null
            assertNull(legacyDone.await())

            val saved2 = db.userProfileDao().getProfile()!!
            assertEquals("Legacy Atomic Name", saved2.displayName)
            assertEquals("Allen Kota", saved2.schoolOrCoaching)
            assertEquals(8.0f, saved2.dailyTargetHours, 0.001f)
            assertEquals(13, saved2.streakCurrent)
            assertEquals(26, saved2.streakLongest)
            assertEquals("2026-12-20", saved2.lastActiveDate)
            assertEquals("EARLY_MORNING,AFTERNOON", saved2.productiveTimeSlots)
            assertEquals(15, saved2.breakPreferenceMinutes)
            assertEquals(2L, vm.settingsSavedEvent.value)
        } finally {
            ioDispatcher.onBeforeDispatch = null
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun settings_resetOnboardingAndLegacyResetPreserveConcurrentProfileFields() = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now()
        seedUnreconciledDataset(db, tag = "SettingsAtomicReset", today = today)
        val baseProfile = db.userProfileDao().getProfile()!!
        db.userProfileDao().insertOrUpdate(
            baseProfile.copy(
                displayName = "Keep Me",
                schoolOrCoaching = "FIITJEE",
                dailyTargetHours = 7.5f,
                streakCurrent = 5,
                streakLongest = 9,
                onboardingCompleted = true
            )
        )

        val sharedHandle = SavedStateHandle()
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val store = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false, savedStateHandle = sharedHandle)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            awaitMainUntil { vm.uiSnapshotState.value.snapshot?.generation == 0L }

            vm.ensureSettingsDraftInitialized()
            vm.updateSettingsName("Dirty Unsaved Draft")

            val enteredReset = CompletableDeferred<Unit>()
            val releaseReset = CompletableDeferred<Unit>()
            val baseline1 = ioDispatcher.totalDispatches
            ioDispatcher.onBeforeDispatch = { num ->
                if (num == baseline1 + 1) {
                    enteredReset.complete(Unit)
                    releaseReset.await()
                }
            }

            assertTrue(vm.requestResetOnboardingFromSettings())
            awaitMainUntil { vm.settingsState.value?.isResettingOnboarding == true }
            val resetJob1 = vm.resetOnboardingJob!!
            val resetDone1 = CompletableDeferred<Throwable?>()
            resetJob1.invokeOnCompletion { resetDone1.complete(it) }
            withTimeout(5_000L) { enteredReset.await() }

            // Draft must remain present until Room confirms Updated.
            assertEquals("Dirty Unsaved Draft", vm.settingsState.value?.draft?.displayName)

            val concurrent = db.userProfileDao().getProfile()!!
            db.userProfileDao().insertOrUpdate(
                concurrent.copy(
                    streakCurrent = 14,
                    streakLongest = 30,
                    lastActiveDate = today.toString(),
                    productiveTimeSlots = "LATE_NIGHT",
                    breakPreferenceMinutes = 25
                )
            )

            releaseReset.complete(Unit)
            awaitMainUntil { resetDone1.isCompleted }
            ioDispatcher.onBeforeDispatch = null
            assertNull(resetDone1.await())

            val afterReset1 = db.userProfileDao().getProfile()!!
            assertFalse(afterReset1.onboardingCompleted)
            assertEquals("Keep Me", afterReset1.displayName)
            assertEquals("FIITJEE", afterReset1.schoolOrCoaching)
            assertEquals(7.5f, afterReset1.dailyTargetHours, 0.001f)
            assertEquals(14, afterReset1.streakCurrent)
            assertEquals(30, afterReset1.streakLongest)
            assertEquals(today.toString(), afterReset1.lastActiveDate)
            assertEquals("LATE_NIGHT", afterReset1.productiveTimeSlots)
            assertEquals(25, afterReset1.breakPreferenceMinutes)
            assertNull(vm.settingsState.value)
            assertTrue(sharedHandle.keys().none { it.startsWith("settings_") })

            // Re-enable onboarding and verify legacy resetOnboarding() also preserves concurrent updates.
            db.userProfileDao().insertOrUpdate(afterReset1.copy(onboardingCompleted = true))
            awaitMainUntil { vm.uiSnapshotState.value.snapshot?.userProfile?.onboardingCompleted == true }

            val enteredLegacy = CompletableDeferred<Unit>()
            val releaseLegacy = CompletableDeferred<Unit>()
            val baseline2 = ioDispatcher.totalDispatches
            ioDispatcher.onBeforeDispatch = { num ->
                if (num == baseline2 + 1) {
                    enteredLegacy.complete(Unit)
                    releaseLegacy.await()
                }
            }

            vm.resetOnboarding(expectedGeneration = 0L)
            val legacyJob = vm.resetOnboardingJob!!
            val legacyDone = CompletableDeferred<Throwable?>()
            legacyJob.invokeOnCompletion { legacyDone.complete(it) }
            awaitMainUntil { enteredLegacy.isCompleted }
            withTimeout(5_000L) { enteredLegacy.await() }

            val concurrent2 = db.userProfileDao().getProfile()!!
            db.userProfileDao().insertOrUpdate(concurrent2.copy(streakCurrent = 15, breakPreferenceMinutes = 12))

            releaseLegacy.complete(Unit)
            awaitMainUntil { legacyDone.isCompleted }
            ioDispatcher.onBeforeDispatch = null
            assertNull(legacyDone.await())

            val afterReset2 = db.userProfileDao().getProfile()!!
            assertFalse(afterReset2.onboardingCompleted)
            assertEquals(15, afterReset2.streakCurrent)
            assertEquals(12, afterReset2.breakPreferenceMinutes)
        } finally {
            ioDispatcher.onBeforeDispatch = null
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun settings_profileNotFoundRejectsSaveAndResetWithoutFabricatingDefaultRow() = runBlocking {
        val db = createDatabase()
        seedUnreconciledDataset(db, tag = "SettingsNotFound", today = LocalDate.now())
        val baseProfile = db.userProfileDao().getProfile()!!
        db.userProfileDao().insertOrUpdate(baseProfile.copy(onboardingCompleted = true))

        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val store = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            awaitMainUntil { vm.uiSnapshotState.value.snapshot?.generation == 0L }

            vm.ensureSettingsDraftInitialized()
            vm.updateSettingsName("Missing Profile Draft")
            vm.updateSettingsCoaching("Some Coaching")

            // Delete profile row directly inside Room before mutation executes.
            db.userProfileDao().deleteAll()
            assertNull(db.userProfileDao().getProfile())

            // Save fails gracefully without inserting a fabricated default row.
            vm.submitSettingsProfile()
            val saveJob = vm.saveSettingsJob!!
            val saveDone = CompletableDeferred<Throwable?>()
            saveJob.invokeOnCompletion { saveDone.complete(it) }
            awaitMainUntil { saveDone.isCompleted }
            assertNull(saveDone.await())

            assertNull(db.userProfileDao().getProfile())
            assertEquals(0L, vm.settingsSavedEvent.value)
            val afterSave = vm.settingsState.value!!
            assertFalse(afterSave.isSaving)
            assertEquals("Missing Profile Draft", afterSave.draft.displayName)
            assertTrue(afterSave.persistenceError!!.contains("could not be found", ignoreCase = true))

            // Reset Onboarding also fails gracefully and preserves the draft without inserting a row.
            assertTrue(vm.requestResetOnboardingFromSettings())
            val resetJob = vm.resetOnboardingJob!!
            val resetDone = CompletableDeferred<Throwable?>()
            resetJob.invokeOnCompletion { resetDone.complete(it) }
            awaitMainUntil { resetDone.isCompleted }
            assertNull(resetDone.await())

            assertNull(db.userProfileDao().getProfile())
            val afterReset = vm.settingsState.value!!
            assertFalse(afterReset.isResettingOnboarding)
            assertEquals("Missing Profile Draft", afterReset.draft.displayName)
            assertTrue(afterReset.persistenceError!!.contains("could not be found", ignoreCase = true))
        } finally {
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun settings_staleGenerationInvalidatesSessionBlocksResubmitAndPreventsAutoRebindAcrossRecreation() = runBlocking {
        val db = createDatabase()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        seedUnreconciledDataset(db, tag = "SettingsStaleInvalid", today = LocalDate.now())
        val baseProfile = db.userProfileDao().getProfile()!!
        db.userProfileDao().insertOrUpdate(
            baseProfile.copy(
                displayName = "Old Student",
                schoolOrCoaching = "Old Coaching",
                dailyTargetHours = 6.5f,
                onboardingCompleted = true
            )
        )

        val sharedHandle = SavedStateHandle()
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val store1 = ViewModelStore()
        val store2 = ViewModelStore()
        var collectJob1: Job? = null
        var collectJob2: Job? = null

        try {
            val vm1 = createViewModel(store1, repository, autoInitialize = false, savedStateHandle = sharedHandle)
            collectJob1 = launch(start = CoroutineStart.UNDISPATCHED) { vm1.uiSnapshotState.collect {} }
            awaitMainUntil { vm1.uiSnapshotState.value.snapshot?.generation == 0L }

            vm1.ensureSettingsDraftInitialized()
            val oldSessionId = vm1.settingsState.value!!.sessionId
            vm1.updateSettingsName("Pre-Import Settings Draft")
            vm1.updateSettingsCoaching("Pre-Import Institute")

            // Advance dataset generation to 1 with a new post-import profile.
            val commitSession = coordinator.beginImport() as ImportBeginResult.Acquired
            coordinator.activateImportAndRunTransaction(db, commitSession.session) {
                db.userProfileDao().insertOrUpdate(
                    baseProfile.copy(
                        displayName = "Post-Import Student",
                        schoolOrCoaching = "Post-Import Institute",
                        dailyTargetHours = 8.0f,
                        onboardingCompleted = true
                    )
                )
            }
            awaitMainUntil { vm1.uiSnapshotState.value.snapshot?.generation == 1L }

            // Old draft must NOT auto-rebind to generation 1.
            assertEquals(0L, vm1.settingsState.value!!.capturedGeneration)
            assertFalse(vm1.settingsState.value!!.isSessionInvalidated)

            // Submitting triggers StaleGeneration and invalidates the old session.
            vm1.submitSettingsProfile()
            val staleJob = vm1.saveSettingsJob!!
            val staleDone = CompletableDeferred<Throwable?>()
            staleJob.invokeOnCompletion { staleDone.complete(it) }
            awaitMainUntil { staleDone.isCompleted }
            assertNull(staleDone.await())

            val invalidated = vm1.settingsState.value!!
            assertTrue(invalidated.isSessionInvalidated)
            assertFalse(invalidated.awaitingGenerationRebind)
            assertFalse(invalidated.isSaving)
            assertEquals(oldSessionId, invalidated.sessionId)
            assertEquals(0L, invalidated.capturedGeneration)
            assertEquals("Pre-Import Settings Draft", invalidated.draft.displayName)
            assertEquals("Pre-Import Institute", invalidated.draft.schoolOrCoaching)
            assertTrue(invalidated.persistenceError!!.contains("cannot safely be retried", ignoreCase = true))
            assertEquals(true, sharedHandle.get<Boolean>("settings_session_invalidated"))
            assertEquals(0L, vm1.settingsSavedEvent.value)

            // Old draft cannot be edited, resubmitted, or used to reset onboarding.
            val dispatchBaseline = ioDispatcher.totalDispatches
            vm1.updateSettingsName("Blocked Edit")
            vm1.submitSettingsProfile()
            assertFalse(vm1.requestResetOnboardingFromSettings())
            assertEquals("Pre-Import Settings Draft", vm1.settingsState.value!!.draft.displayName)
            assertNull(vm1.saveSettingsJob)
            assertNull(vm1.resetOnboardingJob)
            assertEquals(dispatchBaseline, ioDispatcher.totalDispatches)
            assertEquals("Post-Import Student", db.userProfileDao().getProfile()!!.displayName)
            assertTrue(db.userProfileDao().getProfile()!!.onboardingCompleted)

            // Even across process recreation, invalidated session must NOT auto-rebind to generation 1.
            collectJob1.cancelAndJoin()
            collectJob1 = null
            store1.clear()

            val vm2 = createViewModel(store2, repository, autoInitialize = false, savedStateHandle = sharedHandle)
            val restored = vm2.settingsState.value!!
            assertTrue(restored.isSessionInvalidated)
            assertFalse(restored.awaitingGenerationRebind)
            assertNull(restored.capturedGeneration)
            assertEquals(oldSessionId, restored.sessionId)
            assertEquals("Pre-Import Settings Draft", restored.draft.displayName)

            collectJob2 = launch(start = CoroutineStart.UNDISPATCHED) { vm2.uiSnapshotState.collect {} }
            awaitMainUntil { vm2.uiSnapshotState.value.snapshot?.generation == 1L }

            val afterReady = vm2.settingsState.value!!
            assertTrue(afterReady.isSessionInvalidated)
            assertFalse(afterReady.awaitingGenerationRebind)
            assertNull(afterReady.capturedGeneration)

            val recreatedBaseline = ioDispatcher.totalDispatches
            vm2.submitSettingsProfile()
            assertNull(vm2.saveSettingsJob)
            assertEquals(recreatedBaseline, ioDispatcher.totalDispatches)
            assertEquals(0L, vm2.settingsSavedEvent.value)
        } finally {
            collectJob1?.cancelAndJoin()
            collectJob2?.cancelAndJoin()
            store1.clear()
            store2.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun settings_staleSessionRestartRejectsDuringImportAndWithoutReadyThenCreatesFreshSessionAndRetryDelegatesSafely() = runBlocking {
        val db = createDatabase()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        seedUnreconciledDataset(db, tag = "SettingsStaleRestart", today = LocalDate.now())
        val baseProfile = db.userProfileDao().getProfile()!!
        db.userProfileDao().insertOrUpdate(
            baseProfile.copy(
                displayName = "Old Student",
                schoolOrCoaching = "Old Coaching",
                dailyTargetHours = 6.5f,
                onboardingCompleted = true
            )
        )

        val sharedHandle = SavedStateHandle()
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val store1 = ViewModelStore()
        val store2 = ViewModelStore()
        var collectJob1: Job? = null
        var collectJob2: Job? = null

        try {
            val vm1 = createViewModel(store1, repository, autoInitialize = false, savedStateHandle = sharedHandle)
            collectJob1 = launch(start = CoroutineStart.UNDISPATCHED) { vm1.uiSnapshotState.collect {} }
            awaitMainUntil { vm1.uiSnapshotState.value.snapshot?.generation == 0L }

            vm1.ensureSettingsDraftInitialized()
            val oldSessionId = vm1.settingsState.value!!.sessionId
            vm1.updateSettingsName("Stale Draft")

            val commitSession = coordinator.beginImport() as ImportBeginResult.Acquired
            coordinator.activateImportAndRunTransaction(db, commitSession.session) {
                db.userProfileDao().insertOrUpdate(
                    baseProfile.copy(
                        displayName = "Imported Ready Name",
                        schoolOrCoaching = "Imported Coaching",
                        dailyTargetHours = 8.5f,
                        onboardingCompleted = true
                    )
                )
            }
            awaitMainUntil { vm1.uiSnapshotState.value.snapshot?.generation == 1L }

            vm1.submitSettingsProfile()
            val staleJob = vm1.saveSettingsJob!!
            val staleDone = CompletableDeferred<Throwable?>()
            staleJob.invokeOnCompletion { staleDone.complete(it) }
            awaitMainUntil { staleDone.isCompleted }
            assertNull(staleDone.await())
            assertTrue(vm1.settingsState.value!!.isSessionInvalidated)

            // Active import rejects reload and preserves stale draft.
            val blockedImport = coordinator.beginImport() as ImportBeginResult.Acquired
            try {
                assertFalse(vm1.restartSettingsFromLatestProfile())
                assertTrue(vm1.settingsState.value!!.isSessionInvalidated)
                assertEquals(oldSessionId, vm1.settingsState.value!!.sessionId)
                assertEquals("Stale Draft", vm1.settingsState.value!!.draft.displayName)
                assertTrue(vm1.settingsState.value!!.persistenceError!!.contains("import", ignoreCase = true))
            } finally {
                coordinator.endImportAfterFailureOrCancellation(blockedImport.session)
            }
            awaitMainUntil { vm1.versionedSnapshotState.value is VersionedSnapshotState.Ready }

            // Fresh VM before Ready snapshot arrives rejects reload cleanly.
            collectJob1.cancelAndJoin()
            collectJob1 = null
            store1.clear()
            val vm2 = createViewModel(store2, repository, autoInitialize = false, savedStateHandle = sharedHandle)
            assertFalse(vm2.restartSettingsFromLatestProfile())
            assertTrue(vm2.settingsState.value!!.isSessionInvalidated)
            assertTrue(vm2.settingsState.value!!.persistenceError!!.contains("not ready", ignoreCase = true))

            collectJob2 = launch(start = CoroutineStart.UNDISPATCHED) { vm2.uiSnapshotState.collect {} }
            awaitMainUntil { vm2.uiSnapshotState.value.snapshot?.generation == 1L }

            // retrySettingsSave() on invalidated session delegates safely to restart without submitting old draft.
            val dispatchBaseline = ioDispatcher.totalDispatches
            vm2.retrySettingsSave()
            val fresh = vm2.settingsState.value!!
            assertEquals(dispatchBaseline, ioDispatcher.totalDispatches)
            assertNull(vm2.saveSettingsJob)
            assertNotEquals(oldSessionId, fresh.sessionId)
            assertFalse(fresh.isSessionInvalidated)
            assertFalse(fresh.awaitingGenerationRebind)
            assertEquals(1L, fresh.capturedGeneration)
            assertNull(fresh.persistenceError)
            assertEquals("Imported Ready Name", fresh.draft.displayName)
            assertEquals("Imported Coaching", fresh.draft.schoolOrCoaching)
            assertEquals(8.5f, fresh.draft.dailyHours, 0.001f)
            assertFalse(sharedHandle.contains("settings_session_invalidated"))

            // Saving on the fresh session succeeds against generation 1.
            vm2.updateSettingsName("Fresh Saved Name")
            vm2.submitSettingsProfile()
            val okJob = vm2.saveSettingsJob!!
            val okDone = CompletableDeferred<Throwable?>()
            okJob.invokeOnCompletion { okDone.complete(it) }
            awaitMainUntil { okDone.isCompleted }
            assertNull(okDone.await())
            assertEquals(1L, vm2.settingsSavedEvent.value)
            assertEquals("Fresh Saved Name", db.userProfileDao().getProfile()!!.displayName)
        } finally {
            collectJob1?.cancelAndJoin()
            collectJob2?.cancelAndJoin()
            store1.clear()
            store2.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun settings_importRejectionSqliteExceptionCancellationRetryAndDuplicateSubmitSingleFlight() = runBlocking {
        val db = createDatabase()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        seedUnreconciledDataset(db, tag = "SettingsLifecycle", today = LocalDate.now())
        val baseProfile = db.userProfileDao().getProfile()!!
        db.userProfileDao().insertOrUpdate(
            baseProfile.copy(
                displayName = "Base Student",
                schoolOrCoaching = "Base Coaching",
                dailyTargetHours = 6.5f,
                onboardingCompleted = true
            )
        )

        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val store = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            awaitMainUntil { vm.uiSnapshotState.value.snapshot?.generation == 0L }

            vm.ensureSettingsDraftInitialized()
            vm.updateSettingsName("Resilient Draft")
            vm.updateSettingsCoaching("Self Study")

            // 1. ImportInProgress preserves draft and exposes recoverable retry error.
            val importSession = coordinator.beginImport() as ImportBeginResult.Acquired
            try {
                vm.submitSettingsProfile()
                val impJob = vm.saveSettingsJob!!
                val impDone = CompletableDeferred<Throwable?>()
                impJob.invokeOnCompletion { impDone.complete(it) }
                awaitMainUntil { impDone.isCompleted }
                assertNull(impDone.await())
                assertFalse(vm.settingsState.value!!.isSessionInvalidated)
                assertFalse(vm.settingsState.value!!.isSaving)
                assertEquals("Resilient Draft", vm.settingsState.value!!.draft.displayName)
                assertTrue(vm.settingsState.value!!.persistenceError!!.contains("import", ignoreCase = true))
            } finally {
                coordinator.endImportAfterFailureOrCancellation(importSession.session)
            }
            awaitMainUntil { vm.versionedSnapshotState.value is VersionedSnapshotState.Ready }

            // 2. SQLite ABORT exception preserves draft and exposes retry error.
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_settings_insert BEFORE INSERT ON user_profile BEGIN SELECT RAISE(ABORT, 'disk_full_settings'); END"
            )
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_settings_update BEFORE UPDATE ON user_profile BEGIN SELECT RAISE(ABORT, 'disk_full_settings'); END"
            )
            vm.retrySettingsSave()
            val errJob = vm.saveSettingsJob!!
            val errDone = CompletableDeferred<Throwable?>()
            errJob.invokeOnCompletion { errDone.complete(it) }
            awaitMainUntil { errDone.isCompleted }
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_settings_insert")
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_settings_update")

            assertNull(errDone.await())
            assertEquals(0L, vm.settingsSavedEvent.value)
            assertFalse(vm.settingsState.value!!.isSaving)
            assertEquals("Resilient Draft", vm.settingsState.value!!.draft.displayName)
            assertTrue(vm.settingsState.value!!.persistenceError!!.contains("disk_full_settings"))

            // 3. CancellationException propagates and resets isSaving.
            val enteredCancel = CompletableDeferred<Unit>()
            val releaseCancel = CompletableDeferred<Unit>()
            val cancelBaseline = ioDispatcher.totalDispatches
            ioDispatcher.onBeforeDispatch = { num ->
                if (num == cancelBaseline + 1) {
                    enteredCancel.complete(Unit)
                    releaseCancel.await()
                }
            }
            vm.retrySettingsSave()
            awaitMainUntil { vm.settingsState.value?.isSaving == true }
            val cancelJob = vm.saveSettingsJob!!
            val cancelDone = CompletableDeferred<Throwable?>()
            cancelJob.invokeOnCompletion { cancelDone.complete(it) }
            withTimeout(5_000L) { enteredCancel.await() }
            cancelJob.cancel()
            releaseCancel.complete(Unit)
            awaitMainUntil { cancelDone.isCompleted }
            ioDispatcher.onBeforeDispatch = null

            assertTrue(cancelJob.isCancelled)
            assertTrue(cancelDone.await() is kotlinx.coroutines.CancellationException)
            assertFalse(vm.settingsState.value!!.isSaving)
            assertEquals(0L, vm.settingsSavedEvent.value)

            // 4. Duplicate submitSettingsProfile() is strictly single-flight.
            val enteredOk = CompletableDeferred<Unit>()
            val releaseOk = CompletableDeferred<Unit>()
            val okBaseline = ioDispatcher.totalDispatches
            ioDispatcher.onBeforeDispatch = { num ->
                if (num == okBaseline + 1) {
                    enteredOk.complete(Unit)
                    releaseOk.await()
                }
            }
            vm.submitSettingsProfile()
            awaitMainUntil { vm.settingsState.value?.isSaving == true }
            val firstJob = vm.saveSettingsJob!!
            val firstDone = CompletableDeferred<Throwable?>()
            firstJob.invokeOnCompletion { firstDone.complete(it) }
            withTimeout(5_000L) { enteredOk.await() }

            vm.submitSettingsProfile()
            assertSame(firstJob, vm.saveSettingsJob)
            assertEquals(okBaseline + 1, ioDispatcher.totalDispatches)

            releaseOk.complete(Unit)
            awaitMainUntil { firstDone.isCompleted }
            ioDispatcher.onBeforeDispatch = null
            assertNull(firstDone.await())

            assertEquals(1L, vm.settingsSavedEvent.value)
            assertFalse(vm.settingsState.value!!.isDirty)
            assertEquals("Resilient Draft", db.userProfileDao().getProfile()!!.displayName)
        } finally {
            ioDispatcher.onBeforeDispatch = null
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun settings_recreationRestoresDraftBaselineDirtyWithoutTransientFlagsAndIgnoresUnrelatedProfileEmissions() = runBlocking {
        val db = createDatabase()
        seedUnreconciledDataset(db, tag = "SettingsRestore", today = LocalDate.now())
        val baseProfile = db.userProfileDao().getProfile()!!
        db.userProfileDao().insertOrUpdate(
            baseProfile.copy(
                displayName = "Original Name",
                schoolOrCoaching = "Original Coaching",
                dailyTargetHours = 6.5f,
                onboardingCompleted = true
            )
        )

        val sharedHandle = SavedStateHandle()
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val store1 = ViewModelStore()
        val store2 = ViewModelStore()
        var collectJob1: Job? = null
        var collectJob2: Job? = null

        try {
            val vm1 = createViewModel(store1, repository, autoInitialize = false, savedStateHandle = sharedHandle)
            collectJob1 = launch(start = CoroutineStart.UNDISPATCHED) { vm1.uiSnapshotState.collect {} }
            awaitMainUntil { vm1.uiSnapshotState.value.snapshot?.generation == 0L }

            vm1.ensureSettingsDraftInitialized()
            val sessionId = vm1.settingsState.value!!.sessionId
            vm1.updateSettingsName("Edited Name")
            vm1.updateSettingsDailyHours(8.5f)
            assertTrue(vm1.settingsState.value!!.isDirty)

            // Verify transient flags and capturedGeneration are NOT persisted.
            assertFalse(sharedHandle.keys().any { it.contains("saving", ignoreCase = true) })
            assertFalse(sharedHandle.keys().any { it.contains("resetting", ignoreCase = true) })
            assertFalse(sharedHandle.keys().any { it.contains("generation", ignoreCase = true) })

            // Unrelated UserProfileEntity emission must NOT overwrite dirty Settings draft.
            db.userProfileDao().insertOrUpdate(
                baseProfile.copy(
                    displayName = "Background Name",
                    schoolOrCoaching = "Background Coaching",
                    dailyTargetHours = 9.0f,
                    streakCurrent = 42,
                    onboardingCompleted = true
                )
            )
            awaitMainUntil { vm1.uiSnapshotState.value.snapshot?.userProfile?.streakCurrent == 42 }
            assertEquals("Edited Name", vm1.settingsState.value!!.draft.displayName)
            assertEquals(8.5f, vm1.settingsState.value!!.draft.dailyHours, 0.001f)
            assertEquals("Original Name", vm1.settingsState.value!!.baselineDraft.displayName)
            assertTrue(vm1.settingsState.value!!.isDirty)

            // Simulate process recreation.
            collectJob1.cancelAndJoin()
            collectJob1 = null
            store1.clear()

            val vm2 = createViewModel(store2, repository, autoInitialize = false, savedStateHandle = sharedHandle)
            val preReady = vm2.settingsState.value!!
            assertEquals(sessionId, preReady.sessionId)
            assertEquals("Edited Name", preReady.draft.displayName)
            assertEquals("Original Coaching", preReady.draft.schoolOrCoaching)
            assertEquals(8.5f, preReady.draft.dailyHours, 0.001f)
            assertEquals("Original Name", preReady.baselineDraft.displayName)
            assertTrue(preReady.isDirty)
            assertFalse(preReady.isSaving)
            assertFalse(preReady.isResettingOnboarding)
            assertNull(preReady.capturedGeneration)
            assertTrue(preReady.awaitingGenerationRebind)

            collectJob2 = launch(start = CoroutineStart.UNDISPATCHED) { vm2.uiSnapshotState.collect {} }
            awaitMainUntil { vm2.settingsState.value?.capturedGeneration == 0L }

            val postReady = vm2.settingsState.value!!
            assertFalse(postReady.awaitingGenerationRebind)
            assertEquals("Edited Name", postReady.draft.displayName)
            assertEquals("Original Name", postReady.baselineDraft.displayName)
            assertTrue(postReady.isDirty)
        } finally {
            collectJob1?.cancelAndJoin()
            collectJob2?.cancelAndJoin()
            store1.clear()
            store2.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun settings_importCleanupCancelsActiveJobsRemovesAllKeysAndOldJobCannotMutateNewSession() = runBlocking {
        val db = createDatabase()
        seedUnreconciledDataset(db, tag = "SettingsSessionIso", today = LocalDate.now())
        val baseProfile = db.userProfileDao().getProfile()!!
        db.userProfileDao().insertOrUpdate(baseProfile.copy(onboardingCompleted = true))

        val sharedHandle = SavedStateHandle()
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val store = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false, savedStateHandle = sharedHandle)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            awaitMainUntil { vm.uiSnapshotState.value.snapshot?.generation == 0L }

            vm.ensureSettingsDraftInitialized()
            val session1Id = vm.settingsState.value!!.sessionId
            vm.updateSettingsName("Session One Draft")
            vm.setSettingsDiscardConfirmationVisible(true)
            assertTrue(sharedHandle.keys().any { it.startsWith("settings_") })

            val enteredJob1 = CompletableDeferred<Unit>()
            val releaseJob1 = CompletableDeferred<Unit>()
            val enteredJob2 = CompletableDeferred<Unit>()
            val releaseJob2 = CompletableDeferred<Unit>()
            val baseline = ioDispatcher.totalDispatches
            ioDispatcher.onBeforeDispatch = { num ->
                when (num) {
                    baseline + 1 -> {
                        enteredJob1.complete(Unit)
                        releaseJob1.await()
                    }
                    baseline + 2 -> {
                        enteredJob2.complete(Unit)
                        releaseJob2.await()
                    }
                }
            }

            vm.submitSettingsProfile()
            awaitMainUntil { vm.settingsState.value?.isSaving == true }
            val job1 = vm.saveSettingsJob!!
            val job1Done = CompletableDeferred<Throwable?>()
            job1.invokeOnCompletion { job1Done.complete(it) }
            withTimeout(5_000L) { enteredJob1.await() }

            // Import launch cancels job1 and removes ALL settings_* SavedStateHandle keys.
            assertTrue(vm.requestImportLaunch())
            assertNull(vm.settingsState.value)
            assertTrue(
                "Expected all settings_* SavedStateHandle keys removed, found: ${sharedHandle.keys().filter { it.startsWith("settings_") }}",
                sharedHandle.keys().none { it.startsWith("settings_") }
            )

            vm.onImportPickerCancelled()
            vm.ensureSettingsDraftInitialized()
            val session2Id = vm.settingsState.value!!.sessionId
            assertNotEquals(session1Id, session2Id)
            vm.updateSettingsName("Session Two Draft")

            vm.submitSettingsProfile()
            awaitMainUntil { vm.settingsState.value?.isSaving == true }
            val job2 = vm.saveSettingsJob!!
            val job2Done = CompletableDeferred<Throwable?>()
            job2.invokeOnCompletion { job2Done.complete(it) }
            withTimeout(5_000L) { enteredJob2.await() }

            // Release old job1 first; its catch/finally must NOT mutate session2 or clear job2.
            releaseJob1.complete(Unit)
            awaitMainUntil { job1Done.isCompleted }
            assertTrue(job1.isCancelled)
            assertTrue(job1Done.await() is kotlinx.coroutines.CancellationException)

            val midSave = vm.settingsState.value!!
            assertEquals(session2Id, midSave.sessionId)
            assertTrue(midSave.isSaving)
            assertSame(job2, vm.saveSettingsJob)
            assertEquals("Session Two Draft", midSave.draft.displayName)
            assertEquals(0L, vm.settingsSavedEvent.value)

            releaseJob2.complete(Unit)
            awaitMainUntil { job2Done.isCompleted }
            ioDispatcher.onBeforeDispatch = null
            assertNull(job2Done.await())

            assertEquals(1L, vm.settingsSavedEvent.value)
            assertEquals("Session Two Draft", db.userProfileDao().getProfile()!!.displayName)
        } finally {
            ioDispatcher.onBeforeDispatch = null
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun settings_saveAndResetOnboardingAreMutuallyExclusiveInBothDirections() = runBlocking {
        val db = createDatabase()
        seedUnreconciledDataset(db, tag = "SettingsMutex", today = LocalDate.now())
        val baseProfile = db.userProfileDao().getProfile()!!
        db.userProfileDao().insertOrUpdate(baseProfile.copy(onboardingCompleted = true))

        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val store = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            awaitMainUntil { vm.uiSnapshotState.value.snapshot?.generation == 0L }

            vm.ensureSettingsDraftInitialized()
            vm.updateSettingsName("Mutex Draft")

            // Direction 1: Active save blocks reset onboarding.
            val enteredSave = CompletableDeferred<Unit>()
            val releaseSave = CompletableDeferred<Unit>()
            val baseline1 = ioDispatcher.totalDispatches
            ioDispatcher.onBeforeDispatch = { num ->
                if (num == baseline1 + 1) {
                    enteredSave.complete(Unit)
                    releaseSave.await()
                }
            }
            vm.submitSettingsProfile()
            awaitMainUntil { vm.settingsState.value?.isSaving == true }
            val saveJob = vm.saveSettingsJob!!
            val saveDone = CompletableDeferred<Throwable?>()
            saveJob.invokeOnCompletion { saveDone.complete(it) }
            withTimeout(5_000L) { enteredSave.await() }

            assertFalse(vm.requestResetOnboardingFromSettings())
            assertNull(vm.resetOnboardingJob)
            assertFalse(vm.settingsState.value!!.isResettingOnboarding)
            vm.resetOnboarding(expectedGeneration = 0L)
            assertNull(vm.resetOnboardingJob)

            releaseSave.complete(Unit)
            awaitMainUntil { saveDone.isCompleted }
            ioDispatcher.onBeforeDispatch = null
            assertNull(saveDone.await())
            assertTrue(db.userProfileDao().getProfile()!!.onboardingCompleted)

            // Direction 2: Active reset onboarding blocks Settings save.
            val enteredReset = CompletableDeferred<Unit>()
            val releaseReset = CompletableDeferred<Unit>()
            val baseline2 = ioDispatcher.totalDispatches
            ioDispatcher.onBeforeDispatch = { num ->
                if (num == baseline2 + 1) {
                    enteredReset.complete(Unit)
                    releaseReset.await()
                }
            }
            vm.updateSettingsName("Blocked While Resetting")
            assertTrue(vm.requestResetOnboardingFromSettings())
            awaitMainUntil { vm.settingsState.value?.isResettingOnboarding == true }
            val resetJob = vm.resetOnboardingJob!!
            val resetDone = CompletableDeferred<Throwable?>()
            resetJob.invokeOnCompletion { resetDone.complete(it) }
            withTimeout(5_000L) { enteredReset.await() }

            val dispatchDuringReset = ioDispatcher.totalDispatches
            vm.submitSettingsProfile()
            assertNull(vm.saveSettingsJob)
            assertFalse(vm.settingsState.value!!.isSaving)
            vm.updateProfileSettings("No", "Way", 7.0f, expectedGeneration = 0L)
            assertNull(vm.saveSettingsJob)
            assertEquals(dispatchDuringReset, ioDispatcher.totalDispatches)

            releaseReset.complete(Unit)
            awaitMainUntil { resetDone.isCompleted }
            ioDispatcher.onBeforeDispatch = null
            assertNull(resetDone.await())
            assertFalse(db.userProfileDao().getProfile()!!.onboardingCompleted)
            assertEquals("Mutex Draft", db.userProfileDao().getProfile()!!.displayName)
        } finally {
            ioDispatcher.onBeforeDispatch = null
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun settings_validationRejectsBlankFieldsAndNonFiniteOrOutOfRangeHours() = runBlocking {
        val db = createDatabase()
        seedUnreconciledDataset(db, tag = "SettingsValidate", today = LocalDate.now())
        val baseProfile = db.userProfileDao().getProfile()!!
        db.userProfileDao().insertOrUpdate(
            baseProfile.copy(
                displayName = "Valid Name",
                schoolOrCoaching = "Valid Coaching",
                dailyTargetHours = 7.0f,
                onboardingCompleted = true
            )
        )

        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val store = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            awaitMainUntil { vm.uiSnapshotState.value.snapshot?.generation == 0L }

            vm.ensureSettingsDraftInitialized()
            vm.updateSettingsName("   ")
            vm.updateSettingsCoaching("   ")
            vm.updateSettingsDailyHours(Float.NaN)

            val baseline = ioDispatcher.totalDispatches
            vm.submitSettingsProfile()
            val errors = vm.settingsState.value!!.validationErrors
            assertEquals(3, errors.size)
            assertTrue(errors.any { it.contains("name", ignoreCase = true) })
            assertTrue(errors.any { it.contains("school or coaching", ignoreCase = true) })
            assertTrue(errors.any { it.contains("4.0 and 14.0") })
            assertEquals(baseline, ioDispatcher.totalDispatches)
            assertEquals(0L, vm.settingsSavedEvent.value)

            vm.updateSettingsDailyHours(Float.POSITIVE_INFINITY)
            vm.submitSettingsProfile()
            assertTrue(vm.settingsState.value!!.validationErrors.any { it.contains("4.0 and 14.0") })

            vm.updateSettingsDailyHours(2.0f)
            vm.submitSettingsProfile()
            assertTrue(vm.settingsState.value!!.validationErrors.any { it.contains("4.0 and 14.0") })

            vm.updateSettingsDailyHours(16.0f)
            vm.submitSettingsProfile()
            assertTrue(vm.settingsState.value!!.validationErrors.any { it.contains("4.0 and 14.0") })
            assertEquals(baseline, ioDispatcher.totalDispatches)
        } finally {
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // ---- Phase 3B.3.8: Settings P2 Remediation Regression Tests ----

    @Test
    fun settings_resetStartedWithNoSessionDoesNotClearOrMutateLaterSession() = runBlocking {
        val db = createDatabase()
        seedUnreconciledDataset(db, tag = "ResetNoSessionIso", today = LocalDate.now())
        val baseProfile = db.userProfileDao().getProfile()!!
        db.userProfileDao().insertOrUpdate(
            baseProfile.copy(
                displayName = "Base Student",
                schoolOrCoaching = "Base Coaching",
                onboardingCompleted = true
            )
        )

        val sharedHandle = SavedStateHandle()
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val store = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false, savedStateHandle = sharedHandle)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            awaitMainUntil { vm.uiSnapshotState.value.snapshot?.generation == 0L }
            assertNull(vm.settingsState.value)

            // 1. requestResetOnboardingFromSettings() started with _settingsState.value == null
            val entered1 = CompletableDeferred<Unit>()
            val release1 = CompletableDeferred<Unit>()
            val baseline1 = ioDispatcher.totalDispatches
            ioDispatcher.onBeforeDispatch = { num ->
                if (num == baseline1 + 1) {
                    entered1.complete(Unit)
                    release1.await()
                }
            }

            assertTrue(vm.requestResetOnboardingFromSettings())
            val job1 = vm.resetOnboardingJob!!
            val done1 = CompletableDeferred<Throwable?>()
            job1.invokeOnCompletion { done1.complete(it) }
            awaitMainUntil { entered1.isCompleted }
            withTimeout(5_000L) { entered1.await() }

            // Open a new Settings session while the no-session reset is in flight.
            vm.ensureSettingsDraftInitialized()
            vm.updateSettingsName("New Session Draft")
            val session1 = vm.settingsState.value!!
            val keys1 = sharedHandle.keys().filter { it.startsWith("settings_") }.associateWith { sharedHandle.get<Any>(it) }
            assertTrue(keys1.isNotEmpty())

            release1.complete(Unit)
            awaitMainUntil { done1.isCompleted }
            ioDispatcher.onBeforeDispatch = null
            assertNull(done1.await())

            // DB reset committed, yet the newer Settings session and its SavedStateHandle keys remain untouched.
            assertFalse(db.userProfileDao().getProfile()!!.onboardingCompleted)
            assertEquals(session1, vm.settingsState.value)
            assertEquals(session1.sessionId, vm.settingsState.value!!.sessionId)
            assertEquals("New Session Draft", vm.settingsState.value!!.draft.displayName)
            assertEquals("Base Student", vm.settingsState.value!!.baselineDraft.displayName)
            assertEquals(keys1, sharedHandle.keys().filter { it.startsWith("settings_") }.associateWith { sharedHandle.get<Any>(it) })
            assertNull(vm.lastMutationRejection.value)

            // 2. Legacy resetOnboarding() started with _settingsState.value == null
            vm.discardSettingsDraft()
            assertNull(vm.settingsState.value)
            db.userProfileDao().insertOrUpdate(db.userProfileDao().getProfile()!!.copy(onboardingCompleted = true))
            awaitMainUntil { vm.uiSnapshotState.value.snapshot?.userProfile?.onboardingCompleted == true }

            val entered2 = CompletableDeferred<Unit>()
            val release2 = CompletableDeferred<Unit>()
            val baseline2 = ioDispatcher.totalDispatches
            ioDispatcher.onBeforeDispatch = { num ->
                if (num == baseline2 + 1) {
                    entered2.complete(Unit)
                    release2.await()
                }
            }

            vm.resetOnboarding(expectedGeneration = 0L)
            val job2 = vm.resetOnboardingJob!!
            val done2 = CompletableDeferred<Throwable?>()
            job2.invokeOnCompletion { done2.complete(it) }
            awaitMainUntil { entered2.isCompleted }
            withTimeout(5_000L) { entered2.await() }

            vm.ensureSettingsDraftInitialized()
            vm.updateSettingsName("Legacy Later Session")
            val session2 = vm.settingsState.value!!
            val keys2 = sharedHandle.keys().filter { it.startsWith("settings_") }.associateWith { sharedHandle.get<Any>(it) }

            release2.complete(Unit)
            awaitMainUntil { done2.isCompleted }
            ioDispatcher.onBeforeDispatch = null
            assertNull(done2.await())

            assertFalse(db.userProfileDao().getProfile()!!.onboardingCompleted)
            assertEquals(session2, vm.settingsState.value)
            assertEquals(session2.sessionId, vm.settingsState.value!!.sessionId)
            assertEquals("Legacy Later Session", vm.settingsState.value!!.draft.displayName)
            assertEquals(keys2, sharedHandle.keys().filter { it.startsWith("settings_") }.associateWith { sharedHandle.get<Any>(it) })
            assertNull(vm.lastMutationRejection.value)
        } finally {
            ioDispatcher.onBeforeDispatch = null
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun settings_resetRejectionStartedWithNoSessionDoesNotMutateLaterSession() = runBlocking {
        val db = createDatabase()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        seedUnreconciledDataset(db, tag = "ResetNoSessionRej", today = LocalDate.now())
        val baseProfile = db.userProfileDao().getProfile()!!
        db.userProfileDao().insertOrUpdate(
            baseProfile.copy(
                displayName = "Original Student",
                schoolOrCoaching = "Original Coaching",
                onboardingCompleted = true
            )
        )

        val sharedHandle = SavedStateHandle()
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val store = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false, savedStateHandle = sharedHandle)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            awaitMainUntil { vm.uiSnapshotState.value.snapshot?.generation == 0L }
            assertNull(vm.settingsState.value)

            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val baseline = ioDispatcher.totalDispatches
            ioDispatcher.onBeforeDispatch = { num ->
                if (num == baseline + 1) {
                    entered.complete(Unit)
                    release.await()
                }
            }

            assertTrue(vm.requestResetOnboardingFromSettings())
            val resetJob = vm.resetOnboardingJob!!
            val resetDone = CompletableDeferred<Throwable?>()
            resetJob.invokeOnCompletion { resetDone.complete(it) }
            awaitMainUntil { entered.isCompleted }
            withTimeout(5_000L) { entered.await() }

            // Advance generation so the paused reset will be rejected with StaleGeneration.
            val commitSession = coordinator.beginImport() as ImportBeginResult.Acquired
            coordinator.activateImportAndRunTransaction(db, commitSession.session) {
                db.userProfileDao().insertOrUpdate(
                    baseProfile.copy(
                        displayName = "Post-Import Student",
                        schoolOrCoaching = "Post-Import Coaching",
                        onboardingCompleted = true
                    )
                )
            }
            awaitMainUntil { vm.uiSnapshotState.value.snapshot?.generation == 1L }

            // Open a fresh Settings session at generation 1 while the old no-session reset is still paused.
            vm.ensureSettingsDraftInitialized()
            vm.updateSettingsName("Fresh Gen1 Draft")
            val newSession = vm.settingsState.value!!
            assertEquals(1L, newSession.capturedGeneration)

            release.complete(Unit)
            awaitMainUntil { resetDone.isCompleted }
            ioDispatcher.onBeforeDispatch = null
            assertNull(resetDone.await())

            // Rejection outcome is recorded, yet the new session is NOT invalidated or given a persistenceError.
            assertTrue(vm.lastMutationRejection.value is MutationResult.Rejected.StaleGeneration)
            assertEquals(newSession, vm.settingsState.value)
            assertFalse(vm.settingsState.value!!.isSessionInvalidated)
            assertNull(vm.settingsState.value!!.persistenceError)
            assertEquals("Fresh Gen1 Draft", vm.settingsState.value!!.draft.displayName)
            assertTrue(db.userProfileDao().getProfile()!!.onboardingCompleted)
        } finally {
            ioDispatcher.onBeforeDispatch = null
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun settings_legacyUpdateProfileSettingsEnforcesSessionIsolationEventScopingInvalidationAndErrors() = runBlocking {
        val db = createDatabase()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        seedUnreconciledDataset(db, tag = "LegacySettingsSafe", today = LocalDate.now())
        val baseProfile = db.userProfileDao().getProfile()!!
        db.userProfileDao().insertOrUpdate(
            baseProfile.copy(
                displayName = "Initial Name",
                schoolOrCoaching = "Initial Coaching",
                dailyTargetHours = 6.5f,
                onboardingCompleted = true
            )
        )

        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val store = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            awaitMainUntil { vm.uiSnapshotState.value.snapshot?.generation == 0L }

            // 1. No-session legacy call with no session opened later emits event and persists.
            vm.updateProfileSettings("NoSession Saved", "Allen", 7.5f, expectedGeneration = 0L)
            val noSessionJob = vm.saveSettingsJob!!
            val noSessionDone = CompletableDeferred<Throwable?>()
            noSessionJob.invokeOnCompletion { noSessionDone.complete(it) }
            awaitMainUntil { noSessionDone.isCompleted }
            assertNull(noSessionDone.await())
            assertEquals(1L, vm.settingsSavedEvent.value)
            assertEquals("NoSession Saved", db.userProfileDao().getProfile()!!.displayName)

            // 2. No-session legacy call where a new session opens mid-flight does NOT mutate it or emit event.
            val enteredIso = CompletableDeferred<Unit>()
            val releaseIso = CompletableDeferred<Unit>()
            val isoBaseline = ioDispatcher.totalDispatches
            ioDispatcher.onBeforeDispatch = { num ->
                if (num == isoBaseline + 1) {
                    enteredIso.complete(Unit)
                    releaseIso.await()
                }
            }
            vm.updateProfileSettings("NoSession Concurrent", "FIITJEE", 8.0f, expectedGeneration = 0L)
            val isoJob = vm.saveSettingsJob!!
            val isoDone = CompletableDeferred<Throwable?>()
            isoJob.invokeOnCompletion { isoDone.complete(it) }
            awaitMainUntil { enteredIso.isCompleted }
            withTimeout(5_000L) { enteredIso.await() }

            vm.ensureSettingsDraftInitialized()
            vm.updateSettingsName("Active New Draft")
            val openedSession = vm.settingsState.value!!

            releaseIso.complete(Unit)
            awaitMainUntil { isoDone.isCompleted }
            ioDispatcher.onBeforeDispatch = null
            assertNull(isoDone.await())
            assertEquals(1L, vm.settingsSavedEvent.value)
            assertEquals(openedSession, vm.settingsState.value)
            assertEquals("Active New Draft", vm.settingsState.value!!.draft.displayName)
            assertEquals("NoSession Concurrent", db.userProfileDao().getProfile()!!.displayName)

            // 3. Active-session legacy call marks isSaving, blocks duplicates, surfaces SQLite error, and cleans up cancellation.
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_legacy_insert BEFORE INSERT ON user_profile BEGIN SELECT RAISE(ABORT, 'legacy_disk_full'); END"
            )
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_legacy_update BEFORE UPDATE ON user_profile BEGIN SELECT RAISE(ABORT, 'legacy_disk_full'); END"
            )
            vm.updateProfileSettings("Will Fail", "Coaching", 7.0f, expectedGeneration = 0L)
            assertTrue(vm.settingsState.value!!.isSaving)
            val errJob = vm.saveSettingsJob!!
            val errDone = CompletableDeferred<Throwable?>()
            errJob.invokeOnCompletion { errDone.complete(it) }
            // Duplicate call while active is ignored.
            vm.updateProfileSettings("Duplicate", "Coaching", 9.0f, expectedGeneration = 0L)
            assertSame(errJob, vm.saveSettingsJob)
            awaitMainUntil { errDone.isCompleted }
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_legacy_insert")
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_legacy_update")

            assertNull(errDone.await())
            assertFalse(vm.settingsState.value!!.isSaving)
            assertEquals("Active New Draft", vm.settingsState.value!!.draft.displayName)
            assertTrue(vm.settingsState.value!!.persistenceError!!.contains("legacy_disk_full"))
            assertEquals(1L, vm.settingsSavedEvent.value)

            // CancellationException rethrown and isSaving cleared.
            val enteredCancel = CompletableDeferred<Unit>()
            val releaseCancel = CompletableDeferred<Unit>()
            val cancelBaseline = ioDispatcher.totalDispatches
            ioDispatcher.onBeforeDispatch = { num ->
                if (num == cancelBaseline + 1) {
                    enteredCancel.complete(Unit)
                    releaseCancel.await()
                }
            }
            vm.updateProfileSettings("Cancel Me", "Coaching", 7.0f, expectedGeneration = 0L)
            assertTrue(vm.settingsState.value!!.isSaving)
            val cancelJob = vm.saveSettingsJob!!
            val cancelDone = CompletableDeferred<Throwable?>()
            cancelJob.invokeOnCompletion { cancelDone.complete(it) }
            awaitMainUntil { enteredCancel.isCompleted }
            withTimeout(5_000L) { enteredCancel.await() }
            cancelJob.cancel()
            releaseCancel.complete(Unit)
            awaitMainUntil { cancelDone.isCompleted }
            ioDispatcher.onBeforeDispatch = null
            assertTrue(cancelDone.await() is kotlinx.coroutines.CancellationException)
            assertFalse(vm.settingsState.value!!.isSaving)

            // 4. Legacy call against an invalidated session is rejected without saving.
            val commitSession = coordinator.beginImport() as ImportBeginResult.Acquired
            coordinator.activateImportAndRunTransaction(db, commitSession.session) {
                db.userProfileDao().insertOrUpdate(
                    baseProfile.copy(displayName = "Post-Import", schoolOrCoaching = "New", onboardingCompleted = true)
                )
            }
            awaitMainUntil { vm.uiSnapshotState.value.snapshot?.generation == 1L }
            vm.submitSettingsProfile()
            val staleJob = vm.saveSettingsJob!!
            val staleDone = CompletableDeferred<Throwable?>()
            staleJob.invokeOnCompletion { staleDone.complete(it) }
            awaitMainUntil { staleDone.isCompleted }
            assertTrue(vm.settingsState.value!!.isSessionInvalidated)

            val dispatchBeforeBlocked = ioDispatcher.totalDispatches
            vm.updateProfileSettings("Should Not Save", "Old", 8.0f, expectedGeneration = 1L)
            assertNull(vm.saveSettingsJob)
            assertEquals(dispatchBeforeBlocked, ioDispatcher.totalDispatches)
            assertEquals("Post-Import", db.userProfileDao().getProfile()!!.displayName)
            assertEquals(1L, vm.settingsSavedEvent.value)
        } finally {
            ioDispatcher.onBeforeDispatch = null
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun settings_legacyResetOnboardingBlocksInvalidatedSessionMarksBusyAndSurfacesErrors() = runBlocking {
        val db = createDatabase()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        seedUnreconciledDataset(db, tag = "LegacyResetSafe", today = LocalDate.now())
        val baseProfile = db.userProfileDao().getProfile()!!
        db.userProfileDao().insertOrUpdate(
            baseProfile.copy(
                displayName = "Initial Name",
                schoolOrCoaching = "Initial Coaching",
                onboardingCompleted = true
            )
        )

        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val store = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            awaitMainUntil { vm.uiSnapshotState.value.snapshot?.generation == 0L }

            vm.ensureSettingsDraftInitialized()
            vm.updateSettingsName("Keep Draft On Error")

            // 1. SQLite error marks busy while running, surfaces error, preserves draft, clears busy.
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_legacy_reset_insert BEFORE INSERT ON user_profile BEGIN SELECT RAISE(ABORT, 'reset_disk_full'); END"
            )
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_legacy_reset_update BEFORE UPDATE ON user_profile BEGIN SELECT RAISE(ABORT, 'reset_disk_full'); END"
            )
            vm.resetOnboarding(expectedGeneration = 0L)
            assertTrue(vm.settingsState.value!!.isResettingOnboarding)
            val errJob = vm.resetOnboardingJob!!
            val errDone = CompletableDeferred<Throwable?>()
            errJob.invokeOnCompletion { errDone.complete(it) }
            // Duplicate reset while in flight is ignored.
            vm.resetOnboarding(expectedGeneration = 0L)
            assertSame(errJob, vm.resetOnboardingJob)
            awaitMainUntil { errDone.isCompleted }
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_legacy_reset_insert")
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_legacy_reset_update")

            assertNull(errDone.await())
            assertFalse(vm.settingsState.value!!.isResettingOnboarding)
            assertEquals("Keep Draft On Error", vm.settingsState.value!!.draft.displayName)
            assertTrue(vm.settingsState.value!!.persistenceError!!.contains("reset_disk_full"))
            assertTrue(db.userProfileDao().getProfile()!!.onboardingCompleted)

            // 2. CancellationException rethrown and isResettingOnboarding cleared.
            val enteredCancel = CompletableDeferred<Unit>()
            val releaseCancel = CompletableDeferred<Unit>()
            val cancelBaseline = ioDispatcher.totalDispatches
            ioDispatcher.onBeforeDispatch = { num ->
                if (num == cancelBaseline + 1) {
                    enteredCancel.complete(Unit)
                    releaseCancel.await()
                }
            }
            vm.resetOnboarding(expectedGeneration = 0L)
            assertTrue(vm.settingsState.value!!.isResettingOnboarding)
            val cancelJob = vm.resetOnboardingJob!!
            val cancelDone = CompletableDeferred<Throwable?>()
            cancelJob.invokeOnCompletion { cancelDone.complete(it) }
            awaitMainUntil { enteredCancel.isCompleted }
            withTimeout(5_000L) { enteredCancel.await() }
            cancelJob.cancel()
            releaseCancel.complete(Unit)
            awaitMainUntil { cancelDone.isCompleted }
            ioDispatcher.onBeforeDispatch = null
            assertTrue(cancelDone.await() is kotlinx.coroutines.CancellationException)
            assertFalse(vm.settingsState.value!!.isResettingOnboarding)

            // 3. Invalidated session blocks legacy resetOnboarding().
            val commitSession = coordinator.beginImport() as ImportBeginResult.Acquired
            coordinator.activateImportAndRunTransaction(db, commitSession.session) {
                db.userProfileDao().insertOrUpdate(
                    baseProfile.copy(displayName = "Post-Import", onboardingCompleted = true)
                )
            }
            awaitMainUntil { vm.uiSnapshotState.value.snapshot?.generation == 1L }
            vm.submitSettingsProfile()
            val staleJob = vm.saveSettingsJob!!
            val staleDone = CompletableDeferred<Throwable?>()
            staleJob.invokeOnCompletion { staleDone.complete(it) }
            awaitMainUntil { staleDone.isCompleted }
            assertTrue(vm.settingsState.value!!.isSessionInvalidated)

            val dispatchBeforeBlocked = ioDispatcher.totalDispatches
            vm.resetOnboarding(expectedGeneration = 1L)
            assertNull(vm.resetOnboardingJob)
            assertEquals(dispatchBeforeBlocked, ioDispatcher.totalDispatches)
            assertTrue(db.userProfileDao().getProfile()!!.onboardingCompleted)
        } finally {
            ioDispatcher.onBeforeDispatch = null
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // ---- Phase 3B.4: Planner selectedDate & Tasks Filter Persistence Tests ----

    @Test
    fun planner_selectedDateValidatesPersistsRestoresAndHandlesCorruptedSavedState(): Unit = runBlocking {
        val db = createDatabase()
        seedUnreconciledDataset(db, tag = "PlannerDateRestore", today = LocalDate.now())
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val sharedHandle = SavedStateHandle()
        val store1 = ViewModelStore()
        val store2 = ViewModelStore()
        val store3 = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm1 = createViewModel(store1, repository, autoInitialize = false, savedStateHandle = sharedHandle)
            val initialToday = vm1.todayDate.value
            val validTarget = "2027-01-15"

            // Accepts trimmed valid ISO date and persists it.
            vm1.setSelectedDate("  $validTarget  ")
            assertEquals(validTarget, vm1.selectedDate.value)
            assertEquals(validTarget, sharedHandle.get<String>("planner_selected_date"))

            // Rejects blank, malformed, and impossible calendar dates without changing state.
            vm1.setSelectedDate("")
            vm1.setSelectedDate("not-a-date")
            vm1.setSelectedDate("2026-02-30")
            assertEquals(validTarget, vm1.selectedDate.value)
            assertEquals(validTarget, sharedHandle.get<String>("planner_selected_date"))

            // Recreate ViewModel -> selectedDate survives.
            val vm2 = createViewModel(store2, repository, autoInitialize = false, savedStateHandle = sharedHandle)
            assertEquals(validTarget, vm2.selectedDate.value)

            // Corrupted SavedStateHandle value falls back cleanly to todayDate and cleans key.
            val corruptHandle = SavedStateHandle(mapOf("planner_selected_date" to "2026-13-99"))
            val vm3 = createViewModel(store3, repository, autoInitialize = false, savedStateHandle = corruptHandle)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm3.uiSnapshotState.collect {} }
            awaitMainUntil { vm3.uiSnapshotState.value.snapshot?.generation == 0L }
            assertEquals(initialToday, vm3.selectedDate.value)
            assertNull(corruptHandle.get<String>("planner_selected_date"))
        } finally {
            collectJob?.cancelAndJoin()
            store1.clear()
            store2.clear()
            store3.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun tasksFilter_persistsRestoresClearsPrunesStaleSubjectAndResetsOnImport(): Unit = runBlocking {
        val db = createDatabase()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        seedUnreconciledDataset(db, tag = "TasksFilterPersist", today = LocalDate.now())
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val sharedHandle = SavedStateHandle()
        val store1 = ViewModelStore()
        val store2 = ViewModelStore()
        val store3 = ViewModelStore()
        var collectJob1: Job? = null
        var collectJob2: Job? = null
        var collectJob3: Job? = null

        val context = ApplicationProvider.getApplicationContext<Context>()
        CleanupTestSafDocumentsProvider.reset()
        val providerInfo = ProviderInfo().apply {
            authority = CLEANUP_TEST_SAF_AUTHORITY
            packageName = context.packageName
            name = CleanupTestSafDocumentsProvider::class.java.name
            exported = true
            grantUriPermissions = true
            readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
            writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
        }
        Robolectric.buildContentProvider(CleanupTestSafDocumentsProvider::class.java).create(providerInfo)
        Shadows.shadowOf(context.packageManager).addResolveInfoForIntent(
            Intent(DocumentsContract.PROVIDER_INTERFACE),
            ResolveInfo().apply { this.providerInfo = providerInfo }
        )

        try {
            val vm1 = createViewModel(store1, repository, autoInitialize = false, savedStateHandle = sharedHandle)
            collectJob1 = launch(start = CoroutineStart.UNDISPATCHED) { vm1.uiSnapshotState.collect {} }
            awaitMainUntil { vm1.uiSnapshotState.value.snapshot?.generation == 0L }

            val firstSubjectId = vm1.uiSnapshotState.value.snapshot!!.subjects.first().id
            vm1.setSelectedDate("2027-02-20")
            vm1.setTasksCategoryFilter("THEORY")
            vm1.setTasksSubjectFilter(firstSubjectId)
            assertEquals("THEORY", vm1.tasksFilterState.value.selectedCategory)
            assertEquals(firstSubjectId, vm1.tasksFilterState.value.selectedSubjectId)
            assertEquals("THEORY", sharedHandle.get<String>("tasks_filter_category"))
            assertEquals(firstSubjectId, sharedHandle.get<String>("tasks_filter_subject_id"))

            // Unknown subject ID is ignored safely.
            vm1.setTasksSubjectFilter("does_not_exist")
            assertNull(vm1.tasksFilterState.value.selectedSubjectId)
            assertNull(sharedHandle.get<String>("tasks_filter_subject_id"))

            // Re-apply valid subject and recreate ViewModel -> both category & subject survive.
            vm1.setTasksSubjectFilter(firstSubjectId)
            collectJob1.cancelAndJoin()
            collectJob1 = null

            val vm2 = createViewModel(store2, repository, autoInitialize = false, savedStateHandle = sharedHandle)
            collectJob2 = launch(start = CoroutineStart.UNDISPATCHED) { vm2.uiSnapshotState.collect {} }
            awaitMainUntil { vm2.uiSnapshotState.value.snapshot?.generation == 0L }
            assertEquals("THEORY", vm2.tasksFilterState.value.selectedCategory)
            assertEquals(firstSubjectId, vm2.tasksFilterState.value.selectedSubjectId)
            assertEquals("2027-02-20", vm2.selectedDate.value)

            // Real backup import resets both selectedDate and tasksFilterState (+ SavedStateHandle keys).
            val backupUri = CleanupTestSafDocumentsProvider.putImmediateDocument(
                docId = "phase3b4_import_reset",
                displayName = "phase3b4_reset.json",
                content = buildMinimalBackupJson("Phase3B4 Import").toByteArray(Charsets.UTF_8)
            )
            assertTrue(vm2.requestImportLaunch())
            vm2.stageImportFromUri(backupUri)
            awaitMainUntil { vm2.importUiState.value is StudyImportUiState.PreviewReady }
            vm2.confirmStagedImport(expectedGeneration = 0L)
            awaitMainUntil { vm2.importUiState.value is StudyImportUiState.Succeeded }

            val todayStr = LocalDate.now().toString()
            assertEquals(todayStr, vm2.todayDate.value)
            assertEquals(todayStr, vm2.selectedDate.value)
            assertEquals(todayStr, sharedHandle.get<String>("planner_selected_date"))
            assertEquals("ALL", vm2.tasksFilterState.value.selectedCategory)
            assertNull(vm2.tasksFilterState.value.selectedSubjectId)
            assertNull(sharedHandle.get<String>("tasks_filter_category"))
            assertNull(sharedHandle.get<String>("tasks_filter_subject_id"))
            collectJob2.cancelAndJoin()
            collectJob2 = null

            // Corrupted category and removed subject restored from SavedStateHandle are cleaned safely.
            val staleHandle = SavedStateHandle(
                mapOf(
                    "tasks_filter_category" to "BOGUS_TYPE",
                    "tasks_filter_subject_id" to "removed_subject"
                )
            )
            val commitSession = coordinator.beginImport() as ImportBeginResult.Acquired
            coordinator.activateImportAndRunTransaction(db, commitSession.session) {
                db.subjectDao().deleteAll()
                db.subjectDao().insertAll(
                    listOf(
                        SubjectEntity(
                            id = "only_remaining",
                            name = "Remaining",
                            colorHex = "#123456",
                            iconName = "book",
                            totalChapters = 5,
                            completedChapters = 0,
                            priorityScore = 3
                        )
                    )
                )
            }
            val vm3 = createViewModel(store3, repository, autoInitialize = false, savedStateHandle = staleHandle)
            collectJob3 = launch(start = CoroutineStart.UNDISPATCHED) { vm3.uiSnapshotState.collect {} }
            awaitMainUntil {
                vm3.uiSnapshotState.value.snapshot?.subjects?.singleOrNull()?.id == "only_remaining"
            }
            assertEquals("ALL", vm3.tasksFilterState.value.selectedCategory)
            assertNull(vm3.tasksFilterState.value.selectedSubjectId)
            assertNull(staleHandle.get<String>("tasks_filter_category"))
            assertNull(staleHandle.get<String>("tasks_filter_subject_id"))
        } finally {
            collectJob1?.cancelAndJoin()
            collectJob2?.cancelAndJoin()
            collectJob3?.cancelAndJoin()
            store1.clear()
            store2.clear()
            store3.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun subjectsFilter_persistsRestoresHandlesCorruptKeysPrunesAndResetsOnImport(): Unit = runBlocking {
        val db = createDatabase()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val today = LocalDate.now()
        seedUnreconciledDataset(db, tag = "SubjectsFilterPersist", today = today)
        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val sharedHandle = SavedStateHandle()
        val store1 = ViewModelStore()
        val store2 = ViewModelStore()
        val store3 = ViewModelStore()
        val store4 = ViewModelStore()
        var collectJob1: Job? = null
        var collectJob2: Job? = null
        var collectJob3: Job? = null
        var collectJob4: Job? = null

        val context = ApplicationProvider.getApplicationContext<Context>()
        CleanupTestSafDocumentsProvider.reset()
        val providerInfo = ProviderInfo().apply {
            authority = CLEANUP_TEST_SAF_AUTHORITY
            packageName = context.packageName
            name = CleanupTestSafDocumentsProvider::class.java.name
            exported = true
            grantUriPermissions = true
            readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
            writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
        }
        Robolectric.buildContentProvider(CleanupTestSafDocumentsProvider::class.java).create(providerInfo)
        Shadows.shadowOf(context.packageManager).addResolveInfoForIntent(
            Intent(DocumentsContract.PROVIDER_INTERFACE),
            ResolveInfo().apply { this.providerInfo = providerInfo }
        )

        fun buildBackupJsonWithTwoSubjects(displayName: String): String {
            val todayStr = today.toString()
            val doc = StudyDataExportDocument(
                formatVersion = 1,
                formatId = StudyDataExportDocument.FORMAT_ID,
                exportedAt = "2026-12-01T10:00:00Z",
                exportedAtEpochMillis = 1_796_119_200_000L,
                roomSchemaVersion = 2,
                recordCounts = ExportRecordCounts(1, 2, 2, 1, 1, 1, 1),
                data = ExportTablesData(
                    userProfiles = listOf(
                        ExportUserProfile(
                            id = 1L,
                            displayName = displayName,
                            grade = "12",
                            stream = "PCM",
                            targetExams = "JEE_MAIN",
                            targetYear = 2027,
                            schoolOrCoaching = "Allen",
                            dailyTargetHours = 8.0f,
                            productiveTimeSlots = "MORNING",
                            breakPreferenceMinutes = 15,
                            streakCurrent = 3,
                            streakLongest = 5,
                            lastActiveDate = todayStr,
                            onboardingCompleted = true
                        )
                    ),
                    // Intentionally put "imported_first" before "physics" so stale pre-import
                    // "physics" would wrongly stick if reset ran before the new snapshot arrived.
                    subjects = listOf(
                        ExportSubject("imported_first", "Imported First", "#10B981", "book", 1, 0, 5),
                        ExportSubject("physics", "Physics", "#3B82F6", "bolt", 1, 0, 4)
                    ),
                    chapters = listOf(
                        ExportChapter("ch_imp_1", "imported_first", "Genetics", "12", "HIGH", "NOT_STARTED", 3, ""),
                        ExportChapter("ch_phys_1", "physics", "Electrostatics", "12", "HIGH", "NOT_STARTED", 3, "")
                    ),
                    tasks = listOf(
                        ExportTask(
                            id = 1L,
                            subjectId = "imported_first",
                            chapterId = "ch_imp_1",
                            title = "Imported Task",
                            description = "",
                            taskType = "THEORY",
                            priority = "HIGH",
                            status = "PENDING",
                            scheduledDate = todayStr,
                            scheduledStartTime = "10:00",
                            estimatedMinutes = 45,
                            actualMinutesSpent = 0,
                            isBacklog = false,
                            backlogReferenceId = null,
                            createdAt = 1_000L,
                            completedAt = null
                        )
                    ),
                    backlogs = listOf(
                        ExportBacklog("bl1", "imported_first", "Genetics", "DNA", "HIGH", "MODERATE", 2.0f, 0f, "UNRESOLVED", null, "MISSED_DEADLINE", 2_000L)
                    ),
                    studyLogs = listOf(ExportStudyLog(1L, 1L, "imported_first", 30, todayStr, 3_000L)),
                    chatMessages = listOf(ExportChatMessage(1L, "user", "Explain genetics", 4_000L))
                )
            )
            return Moshi.Builder().build().adapter(StudyDataExportDocument::class.java).serializeNulls().toJson(doc)
        }

        try {
            // 1. Seed a second subject so we verify non-first persistence & physics-specific reset.
            db.subjectDao().insertAll(
                listOf(
                    SubjectEntity("physics", "Physics", "#3B82F6", "bolt", 5, 0, 4)
                )
            )
            val vm1 = createViewModel(store1, repository, autoInitialize = false, savedStateHandle = sharedHandle)
            collectJob1 = launch(start = CoroutineStart.UNDISPATCHED) { vm1.uiSnapshotState.collect {} }
            awaitMainUntil {
                vm1.uiSnapshotState.value.snapshot?.subjects?.any { it.id == "physics" } == true
            }

            vm1.setSubjectsFilterSubject("physics")
            vm1.setSubjectsClassLevelFilter("12")
            assertEquals("physics", vm1.subjectsFilterState.value.selectedSubjectId)
            assertEquals("12", vm1.subjectsFilterState.value.selectedClassLevel)
            assertEquals("physics", sharedHandle.get<String>("subjects_filter_subject_id"))
            assertEquals("12", sharedHandle.get<String>("subjects_filter_class_level"))

            // Unknown subject ID is ignored while a ready snapshot is known.
            vm1.setSubjectsFilterSubject("does_not_exist")
            assertEquals("physics", vm1.subjectsFilterState.value.selectedSubjectId)
            assertEquals("physics", sharedHandle.get<String>("subjects_filter_subject_id"))

            collectJob1.cancelAndJoin()
            collectJob1 = null

            // 2. Recreate ViewModel with shared SavedStateHandle -> subject & class survive.
            val vm2 = createViewModel(store2, repository, autoInitialize = false, savedStateHandle = sharedHandle)
            collectJob2 = launch(start = CoroutineStart.UNDISPATCHED) { vm2.uiSnapshotState.collect {} }
            awaitMainUntil { vm2.versionedSnapshotState.value is VersionedSnapshotState.Ready }
            assertEquals("physics", vm2.subjectsFilterState.value.selectedSubjectId)
            assertEquals("12", vm2.subjectsFilterState.value.selectedClassLevel)

            // 3. Writes during SuppressedImportInProgress are ignored without corrupting state.
            val firstSubjectId = vm2.uiSnapshotState.value.snapshot!!.subjects.first().id
            val beginResult = coordinator.beginImport() as ImportBeginResult.Acquired
            awaitMainUntil {
                vm2.versionedSnapshotState.value is VersionedSnapshotState.SuppressedImportInProgress
            }
            vm2.setSubjectsFilterSubject(firstSubjectId)
            vm2.setSubjectsClassLevelFilter("11")
            assertEquals("physics", vm2.subjectsFilterState.value.selectedSubjectId)
            assertEquals("12", vm2.subjectsFilterState.value.selectedClassLevel)
            coordinator.endImportAfterFailureOrCancellation(beginResult.session)
            awaitMainUntil { vm2.versionedSnapshotState.value is VersionedSnapshotState.Ready }

            // 4. Import-ordering regression: backup contains ["imported_first", "physics"].
            // Pre-import selection was "physics" + "12". Post-import MUST resolve to "imported_first" + "ALL".
            val backupUri = CleanupTestSafDocumentsProvider.putImmediateDocument(
                docId = "phase3b5_import_order",
                displayName = "phase3b5_order.json",
                content = buildBackupJsonWithTwoSubjects("Phase3B5 Import").toByteArray(Charsets.UTF_8)
            )
            assertTrue(vm2.requestImportLaunch())
            vm2.stageImportFromUri(backupUri)
            awaitMainUntil {
                vm2.importUiState.value is StudyImportUiState.PreviewReady ||
                    vm2.importUiState.value is StudyImportUiState.Error
            }
            val stagedState = vm2.importUiState.value
            assertTrue(
                "Expected PreviewReady but got $stagedState",
                stagedState is StudyImportUiState.PreviewReady
            )
            val currentGen = (vm2.versionedSnapshotState.value as VersionedSnapshotState.Ready).snapshot.generation
            vm2.confirmStagedImport(expectedGeneration = currentGen)
            awaitMainUntil {
                vm2.importUiState.value is StudyImportUiState.Succeeded &&
                    vm2.uiSnapshotState.value.snapshot?.subjects?.map { it.id } == listOf("imported_first", "physics")
            }
            assertEquals("imported_first", vm2.subjectsFilterState.value.selectedSubjectId)
            assertEquals("ALL", vm2.subjectsFilterState.value.selectedClassLevel)
            assertEquals("imported_first", sharedHandle.get<String>("subjects_filter_subject_id"))
            assertNull(sharedHandle.get<String>("subjects_filter_class_level"))

            // 5. Deleting the currently selected subject during a live Ready snapshot falls back cleanly.
            val delSession = coordinator.beginImport() as ImportBeginResult.Acquired
            coordinator.activateImportAndRunTransaction(db, delSession.session) {
                db.chapterDao().deleteAll()
                db.taskDao().deleteAll()
                db.backlogDao().deleteAll()
                db.studyLogDao().deleteAll()
                db.subjectDao().deleteAll()
                db.subjectDao().insertAll(
                    listOf(
                        SubjectEntity("remaining_sub", "Remaining Subject", "#123456", "book", 2, 0, 3)
                    )
                )
            }
            awaitMainUntil {
                vm2.uiSnapshotState.value.snapshot?.subjects?.singleOrNull()?.id == "remaining_sub"
            }
            assertEquals("remaining_sub", vm2.subjectsFilterState.value.selectedSubjectId)
            assertEquals("remaining_sub", sharedHandle.get<String>("subjects_filter_subject_id"))
            collectJob2.cancelAndJoin()
            collectJob2 = null

            // 6. Corrupted SavedStateHandle values are normalized or cleaned safely.
            val normalizedHandle = SavedStateHandle(
                mapOf(
                    "subjects_filter_subject_id" to "  remaining_sub  ",
                    "subjects_filter_class_level" to " 11 "
                )
            )
            val vm3 = createViewModel(store3, repository, autoInitialize = false, savedStateHandle = normalizedHandle)
            collectJob3 = launch(start = CoroutineStart.UNDISPATCHED) { vm3.uiSnapshotState.collect {} }
            awaitMainUntil { vm3.versionedSnapshotState.value is VersionedSnapshotState.Ready }
            assertEquals("remaining_sub", vm3.subjectsFilterState.value.selectedSubjectId)
            assertEquals("11", vm3.subjectsFilterState.value.selectedClassLevel)
            assertEquals("remaining_sub", normalizedHandle.get<String>("subjects_filter_subject_id"))
            assertEquals("11", normalizedHandle.get<String>("subjects_filter_class_level"))
            collectJob3.cancelAndJoin()
            collectJob3 = null

            val corruptHandle = SavedStateHandle(
                mapOf(
                    "subjects_filter_subject_id" to "   ",
                    "subjects_filter_class_level" to "BOGUS"
                )
            )
            val vm4 = createViewModel(store4, repository, autoInitialize = false, savedStateHandle = corruptHandle)
            collectJob4 = launch(start = CoroutineStart.UNDISPATCHED) { vm4.uiSnapshotState.collect {} }
            awaitMainUntil { vm4.versionedSnapshotState.value is VersionedSnapshotState.Ready }
            assertEquals("remaining_sub", vm4.subjectsFilterState.value.selectedSubjectId)
            assertEquals("ALL", vm4.subjectsFilterState.value.selectedClassLevel)
            assertEquals("remaining_sub", corruptHandle.get<String>("subjects_filter_subject_id"))
            assertNull(corruptHandle.get<String>("subjects_filter_class_level"))
        } finally {
            collectJob1?.cancelAndJoin()
            collectJob2?.cancelAndJoin()
            collectJob3?.cancelAndJoin()
            collectJob4?.cancelAndJoin()
            store1.clear()
            store2.clear()
            store3.clear()
            store4.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun chapterMutations_clampRejectStaleHandleDbErrorContinueQueueAndIgnoreDeleted(): Unit = runBlocking {
        val db = createDatabase()
        seedUnreconciledDataset(db, tag = "ChapterProgressGuard", today = LocalDate.now())
        val subjectId = db.subjectDao().getAllSubjectsSync().first().id
        val chapter = ChapterEntity(
            id = "ch_guard_1",
            subjectId = subjectId,
            name = "Thermodynamics",
            classLevel = "11",
            weightageInTargetExam = "HIGH",
            status = "NOT_STARTED",
            confidenceLevel = 3,
            keyFormulaSummary = "dU = dQ - dW"
        )
        db.chapterDao().insertAll(listOf(chapter))

        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val store = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            awaitMainUntil {
                vm.uiSnapshotState.value.snapshot?.chapters?.any { it.id == "ch_guard_1" } == true
            }

            // 1. Stale generation rejected without mutating DB or emitting chapterUpdateErrorNotice.
            vm.setChapterConfidence("ch_guard_1", 5, expectedGeneration = 99L)
            vm.advanceChapterStatus("ch_guard_1", expectedGeneration = 99L)
            val afterStale = db.chapterDao().getChapterByIdSync("ch_guard_1")!!
            assertEquals("NOT_STARTED", afterStale.status)
            assertEquals(3, afterStale.confidenceLevel)
            assertNull(vm.chapterUpdateErrorNotice.value)
            assertTrue(vm.lastMutationRejection.value is MutationResult.Rejected.StaleGeneration)

            // 2. Confidence clamping [1, 5].
            vm.setChapterConfidence("ch_guard_1", 0, expectedGeneration = 0L)
            awaitMainUntil {
                vm.uiSnapshotState.value.snapshot?.chapters?.firstOrNull { it.id == "ch_guard_1" }?.confidenceLevel == 1
            }
            vm.setChapterConfidence("ch_guard_1", 9, expectedGeneration = 0L)
            awaitMainUntil {
                vm.uiSnapshotState.value.snapshot?.chapters?.firstOrNull { it.id == "ch_guard_1" }?.confidenceLevel == 5
            }
            assertEquals(5, db.chapterDao().getChapterByIdSync("ch_guard_1")!!.confidenceLevel)

            // 3. Deleted chapter ID is a silent no-op with no error notice (sentinel confirms both completed in FIFO).
            vm.setChapterConfidence("deleted_ch_id", 4, expectedGeneration = 0L)
            vm.advanceChapterStatus("deleted_ch_id", expectedGeneration = 0L)
            vm.setChapterConfidence("ch_guard_1", 4, expectedGeneration = 0L)
            awaitMainUntil {
                vm.uiSnapshotState.value.snapshot?.chapters?.firstOrNull { it.id == "ch_guard_1" }?.confidenceLevel == 4
            }
            vm.setChapterConfidence("ch_guard_1", 5, expectedGeneration = 0L)
            awaitMainUntil {
                vm.uiSnapshotState.value.snapshot?.chapters?.firstOrNull { it.id == "ch_guard_1" }?.confidenceLevel == 5
            }
            assertNull(vm.chapterUpdateErrorNotice.value)

            // 4. Non-fatal SQLite ABORT error emits one-shot notice, releases mutex, and queued Tap 2 succeeds.
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_chapter_update BEFORE UPDATE ON chapters BEGIN SELECT RAISE(ABORT, 'disk_full_chapter'); END"
            )
            val enteredFail = CompletableDeferred<Unit>()
            val releaseFail = CompletableDeferred<Unit>()
            val enteredTap2 = CompletableDeferred<Unit>()
            val releaseTap2 = CompletableDeferred<Unit>()
            val failBaseline = ioDispatcher.totalDispatches
            ioDispatcher.onBeforeDispatch = { num ->
                if (num == failBaseline + 1) {
                    enteredFail.complete(Unit)
                    releaseFail.await()
                } else if (num > failBaseline + 1 && vm.chapterUpdateErrorNotice.value != null) {
                    if (enteredTap2.complete(Unit)) {
                        releaseTap2.await()
                    }
                }
            }
            vm.advanceChapterStatus("ch_guard_1", expectedGeneration = 0L)
            awaitMainUntil { ioDispatcher.totalDispatches >= failBaseline + 1 }
            withTimeout(5_000L) { enteredFail.await() }
            // Queue Tap 2 behind Tap 1 while the DB trigger fails Tap 1.
            vm.advanceChapterStatus("ch_guard_1", expectedGeneration = 0L)
            releaseFail.complete(Unit)
            // Tap 1 hits SQLite ABORT, emits notice, releases mutex; Tap 2 enters IO dispatch and pauses.
            awaitMainUntil { vm.chapterUpdateErrorNotice.value != null }
            withTimeout(5_000L) { enteredTap2.await() }
            val notice = vm.chapterUpdateErrorNotice.value!!
            assertEquals("Couldn't save chapter progress. Please try again.", notice.message)
            // Wrong eventId does not clear; matching eventId clears.
            vm.acknowledgeChapterUpdateError(notice.eventId - 1L)
            assertNotNull(vm.chapterUpdateErrorNotice.value)
            vm.acknowledgeChapterUpdateError(notice.eventId)
            assertNull(vm.chapterUpdateErrorNotice.value)

            // Drop trigger before queued Tap 2 executes its UPDATE so Tap 2 succeeds deterministically.
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_chapter_update")
            ioDispatcher.onBeforeDispatch = null
            releaseTap2.complete(Unit)
            awaitMainUntil {
                vm.uiSnapshotState.value.snapshot?.chapters?.firstOrNull { it.id == "ch_guard_1" }?.status == "THEORY_IN_PROGRESS"
            }
            val afterTap2 = db.chapterDao().getChapterByIdSync("ch_guard_1")!!
            assertEquals("THEORY_IN_PROGRESS", afterTap2.status)
            assertEquals(5, afterTap2.confidenceLevel)
            assertNull(vm.chapterUpdateErrorNotice.value)
        } finally {
            ioDispatcher.onBeforeDispatch = null
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun chapterMutations_serializeRapidConfidenceAndStatusUpdatesInFifoOrder(): Unit = runBlocking {
        val db = createDatabase()
        seedUnreconciledDataset(db, tag = "ChapterFifo", today = LocalDate.now())
        val subjectId = db.subjectDao().getAllSubjectsSync().first().id
        val chapter = ChapterEntity(
            id = "ch_fifo_1",
            subjectId = subjectId,
            name = "Optics",
            classLevel = "12",
            weightageInTargetExam = "HIGH",
            status = "NOT_STARTED",
            confidenceLevel = 2,
            keyFormulaSummary = "1/f = 1/v - 1/u"
        )
        db.chapterDao().insertAll(listOf(chapter))

        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val store = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            awaitMainUntil {
                vm.uiSnapshotState.value.snapshot?.chapters?.any { it.id == "ch_fifo_1" } == true
            }

            // Scenario 1: confidence 2 -> 5 followed immediately by status advance preserves both.
            val entered1 = CompletableDeferred<Unit>()
            val release1 = CompletableDeferred<Unit>()
            val base1 = ioDispatcher.totalDispatches
            ioDispatcher.onBeforeDispatch = { num ->
                if (num == base1 + 1) {
                    entered1.complete(Unit)
                    release1.await()
                }
            }
            vm.setChapterConfidence("ch_fifo_1", 5, expectedGeneration = 0L)
            vm.advanceChapterStatus("ch_fifo_1", expectedGeneration = 0L)
            withTimeout(5_000L) { entered1.await() }
            release1.complete(Unit)
            awaitMainUntil {
                vm.uiSnapshotState.value.snapshot?.chapters?.firstOrNull { it.id == "ch_fifo_1" }?.let {
                    it.confidenceLevel == 5 && it.status == "THEORY_IN_PROGRESS"
                } == true
            }
            ioDispatcher.onBeforeDispatch = null
            val afterS1 = db.chapterDao().getChapterByIdSync("ch_fifo_1")!!
            assertEquals(5, afterS1.confidenceLevel)
            assertEquals("THEORY_IN_PROGRESS", afterS1.status)

            // Scenario 2: two rapid status advances move THEORY_IN_PROGRESS -> PRACTICE_PENDING -> REVISION_PENDING.
            val entered2 = CompletableDeferred<Unit>()
            val release2 = CompletableDeferred<Unit>()
            val base2 = ioDispatcher.totalDispatches
            ioDispatcher.onBeforeDispatch = { num ->
                if (num == base2 + 1) {
                    entered2.complete(Unit)
                    release2.await()
                }
            }
            vm.advanceChapterStatus("ch_fifo_1", expectedGeneration = 0L)
            vm.advanceChapterStatus("ch_fifo_1", expectedGeneration = 0L)
            withTimeout(5_000L) { entered2.await() }
            release2.complete(Unit)
            awaitMainUntil {
                vm.uiSnapshotState.value.snapshot?.chapters?.firstOrNull { it.id == "ch_fifo_1" }?.status == "REVISION_PENDING"
            }
            ioDispatcher.onBeforeDispatch = null
            assertEquals("REVISION_PENDING", db.chapterDao().getChapterByIdSync("ch_fifo_1")!!.status)
            assertEquals(5, db.chapterDao().getChapterByIdSync("ch_fifo_1")!!.confidenceLevel)

            // Scenario 3: two rapid confidence updates (4 then 3) strictly preserve FIFO last-tap-wins (3).
            val entered3 = CompletableDeferred<Unit>()
            val release3 = CompletableDeferred<Unit>()
            val base3 = ioDispatcher.totalDispatches
            ioDispatcher.onBeforeDispatch = { num ->
                if (num == base3 + 1) {
                    entered3.complete(Unit)
                    release3.await()
                }
            }
            vm.setChapterConfidence("ch_fifo_1", 4, expectedGeneration = 0L)
            vm.setChapterConfidence("ch_fifo_1", 3, expectedGeneration = 0L)
            withTimeout(5_000L) { entered3.await() }
            release3.complete(Unit)
            awaitMainUntil {
                vm.uiSnapshotState.value.snapshot?.chapters?.firstOrNull { it.id == "ch_fifo_1" }?.confidenceLevel == 3
            }
            ioDispatcher.onBeforeDispatch = null
            assertEquals(3, db.chapterDao().getChapterByIdSync("ch_fifo_1")!!.confidenceLevel)
            assertEquals("REVISION_PENDING", db.chapterDao().getChapterByIdSync("ch_fifo_1")!!.status)
        } finally {
            ioDispatcher.onBeforeDispatch = null
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun chapterMutations_importBetweenQueuedUpdatesAndViewModelClearCancelSafely(): Unit = runBlocking {
        val db = createDatabase()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        seedUnreconciledDataset(db, tag = "ChapterImportQueue", today = LocalDate.now())
        val subjectId = db.subjectDao().getAllSubjectsSync().first().id
        val chapter = ChapterEntity(
            id = "ch_queue_1",
            subjectId = subjectId,
            name = "Waves",
            classLevel = "11",
            weightageInTargetExam = "MEDIUM",
            status = "NOT_STARTED",
            confidenceLevel = 2,
            keyFormulaSummary = "v = f * lambda"
        )
        db.chapterDao().insertAll(listOf(chapter))

        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val store1 = ViewModelStore()
        val store2 = ViewModelStore()
        var collectJob1: Job? = null
        var collectJob2: Job? = null

        try {
            val vm1 = createViewModel(store1, repository, autoInitialize = false)
            collectJob1 = launch(start = CoroutineStart.UNDISPATCHED) { vm1.uiSnapshotState.collect {} }
            awaitMainUntil {
                vm1.uiSnapshotState.value.snapshot?.chapters?.any { it.id == "ch_queue_1" } == true
            }

            // Scenario 5: import starts between Tap 1 and queued Tap 2 -> Tap 2 rejected without mutating DB.
            // Because StandardTestDispatcher is not pumped after queueing Tap 1 + Tap 2, Tap 1 commits
            // confidence=5 and releases coordinator.mutex on IO while still holding chapterMutationMutex
            // awaiting Main resumption — so beginImport() executes strictly between Tap 1 and Tap 2.
            vm1.setChapterConfidence("ch_queue_1", 5, expectedGeneration = 0L)
            vm1.advanceChapterStatus("ch_queue_1", expectedGeneration = 0L)
            withTimeout(5_000L) {
                while (db.chapterDao().getChapterByIdSync("ch_queue_1")?.confidenceLevel != 5) {
                    kotlinx.coroutines.yield()
                }
            }
            val importSession = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            awaitMainUntil { vm1.lastMutationRejection.value is MutationResult.Rejected.ImportInProgress }
            coordinator.endImportAfterFailureOrCancellation(importSession)

            val afterImportBlock = db.chapterDao().getChapterByIdSync("ch_queue_1")!!
            assertEquals(5, afterImportBlock.confidenceLevel)
            assertEquals("NOT_STARTED", afterImportBlock.status)
            assertNotNull(vm1.mutationRejectionNotice.value)

            collectJob1.cancelAndJoin()
            collectJob1 = null

            // Scenario 10: ViewModel clear cancels queued Tap 2 and releases lock cleanly without error notice.
            val vm2 = createViewModel(store2, repository, autoInitialize = false)
            collectJob2 = launch(start = CoroutineStart.UNDISPATCHED) { vm2.uiSnapshotState.collect {} }
            awaitMainUntil {
                vm2.uiSnapshotState.value.snapshot?.chapters?.any { it.id == "ch_queue_1" } == true
            }
            val enteredCancel = CompletableDeferred<Unit>()
            val releaseCancel = CompletableDeferred<Unit>()
            val cancelBaseline = ioDispatcher.totalDispatches
            ioDispatcher.onBeforeDispatch = { num ->
                if (num == cancelBaseline + 1) {
                    enteredCancel.complete(Unit)
                    releaseCancel.await()
                }
            }
            vm2.setChapterConfidence("ch_queue_1", 1, expectedGeneration = 0L)
            vm2.advanceChapterStatus("ch_queue_1", expectedGeneration = 0L)
            withTimeout(5_000L) { enteredCancel.await() }
            store2.clear()
            releaseCancel.complete(Unit)
            ioDispatcher.onBeforeDispatch = null
            ioDispatcher.awaitNextDispatchCompleted()

            assertNull(vm2.chapterUpdateErrorNotice.value)
            val afterCancel = db.chapterDao().getChapterByIdSync("ch_queue_1")!!
            assertEquals(5, afterCancel.confidenceLevel)
            assertEquals("NOT_STARTED", afterCancel.status)
            // Verify coordinator lock is completely released after ViewModel clear and follow-up mutation succeeds.
            val checkSession = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            coordinator.endImportAfterFailureOrCancellation(checkSession)
            val followUp = repository.advanceChapterStatus("ch_queue_1", expectedGeneration = 0L)
            assertEquals(MutationResult.Success(true, 0L), followUp)
            val afterFollowUp = db.chapterDao().getChapterByIdSync("ch_queue_1")!!
            assertEquals(5, afterFollowUp.confidenceLevel)
            assertEquals("THEORY_IN_PROGRESS", afterFollowUp.status)
        } finally {
            ioDispatcher.onBeforeDispatch = null
            collectJob1?.cancelAndJoin()
            collectJob2?.cancelAndJoin()
            store1.clear()
            store2.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun taskMutations_serializeDoubleToggleToggleDeleteAndDeleteToggleInFifoOrder(): Unit = runBlocking {
        val db = createDatabase(queryExecutorThreads = 4)
        val today = LocalDate.now()
        seedUnreconciledDataset(db, tag = "TaskFifo", today = today)
        db.openHelper.writableDatabase.execSQL(
            "CREATE TABLE test_task_events (seq INTEGER PRIMARY KEY AUTOINCREMENT, new_status TEXT NOT NULL)"
        )
        db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER trg_task_status AFTER UPDATE OF status ON tasks " +
                "BEGIN INSERT INTO test_task_events(new_status) VALUES (NEW.status); END"
        )
        fun readTaskEventStatuses(): List<String> {
            val out = mutableListOf<String>()
            db.openHelper.readableDatabase.query("SELECT new_status FROM test_task_events ORDER BY seq ASC").use { c ->
                while (c.moveToNext()) out.add(c.getString(0))
            }
            return out
        }
        fun clearTaskEvents() {
            db.openHelper.writableDatabase.execSQL("DELETE FROM test_task_events")
        }

        val taskA = db.taskDao().insertTask(
            TaskEntity(subjectId = "physics", title = "Double Toggle", scheduledDate = today.toString(), estimatedMinutes = 30)
        )
        val taskB = db.taskDao().insertTask(
            TaskEntity(subjectId = "physics", title = "Toggle Then Delete", scheduledDate = today.toString(), estimatedMinutes = 40)
        )
        val taskC = db.taskDao().insertTask(
            TaskEntity(subjectId = "physics", title = "Delete Then Toggle", scheduledDate = today.toString(), estimatedMinutes = 50)
        )
        val sentinelId = db.taskDao().insertTask(
            TaskEntity(subjectId = "physics", title = "Sentinel", scheduledDate = today.toString(), estimatedMinutes = 15)
        )

        val repository = StudyRepository(db, Dispatchers.IO)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val store = ViewModelStore()
        var collectJob: Job? = null
        var blockerJob: Job? = null
        var blockerRelease: CompletableDeferred<Unit>? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            awaitMainUntil {
                vm.uiSnapshotState.value.snapshot?.tasks?.any { it.id == sentinelId } == true
            }

            // Scenario 6: rapid double-toggle executes PENDING -> COMPLETED -> PENDING in strict FIFO order.
            val entered1 = CompletableDeferred<Unit>()
            val release1 = CompletableDeferred<Unit>().also { blockerRelease = it }
            blockerJob = launch(Dispatchers.IO) {
                db.withTransaction {
                    entered1.complete(Unit)
                    release1.await()
                }
            }
            withTimeout(5_000L) { entered1.await() }
            vm.toggleTask(taskA, expectedGeneration = 0L)
            vm.toggleTask(taskA, expectedGeneration = 0L)
            release1.complete(Unit)
            blockerJob.join()
            blockerJob = null
            awaitMainUntil { readTaskEventStatuses().size >= 2 }
            assertEquals(listOf("COMPLETED", "PENDING"), readTaskEventStatuses())
            assertEquals("PENDING", db.taskDao().getTaskById(taskA)!!.status)
            assertTrue(db.studyLogDao().getAllLogsSync().none { it.taskId == taskA })
            clearTaskEvents()

            // Scenario 7: toggle followed by delete runs toggle first (creates log) then delete (detaches log & removes row).
            val entered2 = CompletableDeferred<Unit>()
            val release2 = CompletableDeferred<Unit>().also { blockerRelease = it }
            blockerJob = launch(Dispatchers.IO) {
                db.withTransaction {
                    entered2.complete(Unit)
                    release2.await()
                }
            }
            withTimeout(5_000L) { entered2.await() }
            vm.toggleTask(taskB, expectedGeneration = 0L)
            vm.deleteTask(taskB, expectedGeneration = 0L)
            release2.complete(Unit)
            blockerJob.join()
            blockerJob = null
            awaitMainUntil {
                vm.uiSnapshotState.value.snapshot?.tasks?.none { it.id == taskB } == true
            }
            assertEquals(listOf("COMPLETED"), readTaskEventStatuses())
            assertNull(db.taskDao().getTaskById(taskB))
            val detachedLogs = db.studyLogDao().getAllLogsSync().filter { it.sessionMinutes == 40 && it.taskId == null }
            assertEquals(1, detachedLogs.size)
            assertTrue(db.studyLogDao().getLogsForTask(taskB).isEmpty())
            clearTaskEvents()

            // Scenario 8: delete followed by toggle removes task first; queued toggle is a safe no-op with zero phantom log.
            val logsBeforeC = db.studyLogDao().getAllLogsSync()
            val profileBeforeC = db.userProfileDao().getProfile()
            val entered3 = CompletableDeferred<Unit>()
            val release3 = CompletableDeferred<Unit>().also { blockerRelease = it }
            blockerJob = launch(Dispatchers.IO) {
                db.withTransaction {
                    entered3.complete(Unit)
                    release3.await()
                }
            }
            withTimeout(5_000L) { entered3.await() }
            vm.deleteTask(taskC, expectedGeneration = 0L)
            vm.toggleTask(taskC, expectedGeneration = 0L)
            vm.toggleTask(sentinelId, expectedGeneration = 0L)
            release3.complete(Unit)
            blockerJob.join()
            blockerJob = null
            awaitMainUntil {
                vm.uiSnapshotState.value.snapshot?.tasks?.firstOrNull { it.id == sentinelId }?.status == "COMPLETED"
            }
            assertNull(db.taskDao().getTaskById(taskC))
            assertTrue(db.studyLogDao().getLogsForTask(taskC).isEmpty())
            assertTrue(db.studyLogDao().getAllLogsSync().none { it.sessionMinutes == 50 })
            assertEquals(logsBeforeC.size + 1, db.studyLogDao().getAllLogsSync().size) // only sentinel log added
            assertEquals(profileBeforeC?.streakCurrent, db.userProfileDao().getProfile()?.streakCurrent)
            assertNull(vm.taskUpdateErrorNotice.value)
            assertNull(vm.lastMutationRejection.value)
            assertEquals(listOf("COMPLETED"), readTaskEventStatuses())
        } finally {
            blockerRelease?.complete(Unit)
            blockerJob?.cancelAndJoin()
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun taskMutations_abortErrorRecoversQueueAndPreservesPomodoroUntilSuccessfulDelete(): Unit = runBlocking {
        val db = createDatabase(queryExecutorThreads = 4)
        val today = LocalDate.now()
        seedUnreconciledDataset(db, tag = "TaskAbortPomo", today = today)
        val pomoTaskId = db.taskDao().insertTask(
            TaskEntity(subjectId = "physics", title = "Pomo Delete Target", scheduledDate = today.toString(), estimatedMinutes = 25)
        )
        val otherTaskId = db.taskDao().insertTask(
            TaskEntity(subjectId = "chemistry", title = "Other Pomo Task", scheduledDate = today.toString(), estimatedMinutes = 25)
        )
        val pomoTask = db.taskDao().getTaskById(pomoTaskId)!!
        val otherTask = db.taskDao().getTaskById(otherTaskId)!!

        val repository = StudyRepository(db, Dispatchers.IO)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val store = ViewModelStore()
        var collectJob: Job? = null
        var blockerJob: Job? = null
        var blockerRelease: CompletableDeferred<Unit>? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            awaitMainUntil {
                vm.uiSnapshotState.value.snapshot?.tasks?.any { it.id == otherTaskId } == true
            }

            // Start Pomodoro on pomoTaskId.
            vm.startPomodoroForTask(pomoTask, expectedGeneration = 0L, durationMinutes = 25)
            assertEquals(pomoTaskId, vm.activePomodoroTask.value?.id)

            // Scenario 11a: SQLite ABORT on DELETE emits one-shot notice, preserves task & active Pomodoro, releases mutex.
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_task_delete BEFORE DELETE ON tasks BEGIN SELECT RAISE(ABORT, 'disk_full_delete'); END"
            )
            vm.deleteTask(pomoTaskId, expectedGeneration = 0L)
            awaitMainUntil { vm.taskUpdateErrorNotice.value != null }
            val deleteNotice = vm.taskUpdateErrorNotice.value!!
            assertEquals("Couldn't delete task. Please try again.", deleteNotice.message)
            vm.acknowledgeTaskUpdateError(deleteNotice.eventId - 1L)
            assertNotNull(vm.taskUpdateErrorNotice.value)
            vm.acknowledgeTaskUpdateError(deleteNotice.eventId)
            assertNull(vm.taskUpdateErrorNotice.value)
            assertNotNull("Failed delete must keep task row", db.taskDao().getTaskById(pomoTaskId))
            assertEquals("Failed delete must preserve active Pomodoro task", pomoTaskId, vm.activePomodoroTask.value?.id)

            // Drop trigger; follow-up delete while user switches Pomodoro to otherTask must NOT detach otherTask!
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_task_delete")
            val enteredSwitch = CompletableDeferred<Unit>()
            val releaseSwitch = CompletableDeferred<Unit>().also { blockerRelease = it }
            blockerJob = launch(Dispatchers.IO) {
                db.withTransaction {
                    enteredSwitch.complete(Unit)
                    releaseSwitch.await()
                }
            }
            withTimeout(5_000L) { enteredSwitch.await() }
            vm.deleteTask(pomoTaskId, expectedGeneration = 0L)
            vm.startPomodoroForTask(otherTask, expectedGeneration = 0L, durationMinutes = 25)
            releaseSwitch.complete(Unit)
            blockerJob.join()
            blockerJob = null
            awaitMainUntil {
                vm.uiSnapshotState.value.snapshot?.tasks?.none { it.id == pomoTaskId } == true
            }
            assertNull(db.taskDao().getTaskById(pomoTaskId))
            assertEquals("Delayed delete must NOT detach unrelated Pomodoro task", otherTaskId, vm.activePomodoroTask.value?.id)
            assertNull(vm.taskUpdateErrorNotice.value)

            // Scenario 11b: SQLite ABORT on toggle UPDATE emits notice and releases mutex for queued/subsequent toggle.
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_task_update BEFORE UPDATE ON tasks BEGIN SELECT RAISE(ABORT, 'disk_full_update'); END"
            )
            vm.toggleTask(otherTaskId, expectedGeneration = 0L)
            awaitMainUntil { vm.taskUpdateErrorNotice.value != null }
            val toggleNotice = vm.taskUpdateErrorNotice.value!!
            assertEquals("Couldn't update task status. Please try again.", toggleNotice.message)
            vm.acknowledgeTaskUpdateError(toggleNotice.eventId)
            assertNull(vm.taskUpdateErrorNotice.value)
            assertEquals("PENDING", db.taskDao().getTaskById(otherTaskId)!!.status)
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_task_update")

            // Follow-up toggle succeeds cleanly; deleting active otherTask after success detaches Pomodoro cleanly.
            vm.toggleTask(otherTaskId, expectedGeneration = 0L)
            awaitMainUntil {
                vm.uiSnapshotState.value.snapshot?.tasks?.firstOrNull { it.id == otherTaskId }?.status == "COMPLETED"
            }
            vm.deleteTask(otherTaskId, expectedGeneration = 0L)
            awaitMainUntil {
                vm.uiSnapshotState.value.snapshot?.tasks?.none { it.id == otherTaskId } == true &&
                    vm.activePomodoroTask.value == null
            }
            assertNull(db.taskDao().getTaskById(otherTaskId))
            assertNull(vm.activePomodoroTask.value)
            assertNull(vm.taskUpdateErrorNotice.value)
        } finally {
            blockerRelease?.complete(Unit)
            blockerJob?.cancelAndJoin()
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun taskMutations_importBetweenQueuedOpsAndViewModelClearPreservePomodoroAndReleaseLock(): Unit = runBlocking {
        val db = createDatabase(queryExecutorThreads = 4)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val today = LocalDate.now()
        seedUnreconciledDataset(db, tag = "TaskImportClear", today = today)
        val firstDeleteId = db.taskDao().insertTask(
            TaskEntity(subjectId = "physics", title = "First Delete", scheduledDate = today.toString(), estimatedMinutes = 20)
        )
        val pomoTaskId = db.taskDao().insertTask(
            TaskEntity(subjectId = "physics", title = "Protected Pomo Task", scheduledDate = today.toString(), estimatedMinutes = 30)
        )
        val pomoTask = db.taskDao().getTaskById(pomoTaskId)!!

        val repository = StudyRepository(db, Dispatchers.IO)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val store1 = ViewModelStore()
        val store2 = ViewModelStore()
        var collectJob1: Job? = null
        var collectJob2: Job? = null
        var blockerJob: Job? = null
        var blockerRelease: CompletableDeferred<Unit>? = null

        try {
            // Scenario 9: import starts between queued Tap 1 (delete firstDeleteId) and Tap 2 (delete pomoTaskId).
            val vm1 = createViewModel(store1, repository, autoInitialize = false)
            collectJob1 = launch(start = CoroutineStart.UNDISPATCHED) { vm1.uiSnapshotState.collect {} }
            awaitMainUntil {
                vm1.uiSnapshotState.value.snapshot?.tasks?.any { it.id == pomoTaskId } == true
            }
            vm1.startPomodoroForTask(pomoTask, expectedGeneration = 0L, durationMinutes = 25)

            // Do not pump StandardTestDispatcher after queueing Tap 1 + Tap 2: Tap 1 commits deletion of
            // firstDeleteId and releases coordinator.mutex while awaiting Main resumption holding taskMutationMutex.
            vm1.deleteTask(firstDeleteId, expectedGeneration = 0L)
            vm1.deleteTask(pomoTaskId, expectedGeneration = 0L)
            withTimeout(5_000L) {
                while (db.taskDao().getTaskById(firstDeleteId) != null) {
                    kotlinx.coroutines.yield()
                }
            }
            val importSession = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            awaitMainUntil { vm1.lastMutationRejection.value is MutationResult.Rejected.ImportInProgress }
            coordinator.endImportAfterFailureOrCancellation(importSession)

            assertNull(db.taskDao().getTaskById(firstDeleteId))
            assertNotNull("Import-rejected queued delete must keep task", db.taskDao().getTaskById(pomoTaskId))
            assertEquals("Import-rejected queued delete must NOT detach Pomodoro", pomoTaskId, vm1.activePomodoroTask.value?.id)
            assertNotNull(vm1.mutationRejectionNotice.value)
            assertNull(vm1.taskUpdateErrorNotice.value)

            collectJob1.cancelAndJoin()
            collectJob1 = null

            // Scenario 12: ViewModel.clear() cancels queued delete & toggle cleanly without detaching Pomodoro or leaking lock.
            val vm2 = createViewModel(store2, repository, autoInitialize = false)
            collectJob2 = launch(start = CoroutineStart.UNDISPATCHED) { vm2.uiSnapshotState.collect {} }
            awaitMainUntil {
                vm2.uiSnapshotState.value.snapshot?.tasks?.any { it.id == pomoTaskId } == true
            }
            vm2.startPomodoroForTask(pomoTask, expectedGeneration = 0L, durationMinutes = 25)
            val logsBeforeClear = db.studyLogDao().getAllLogsSync()

            val enteredClear = CompletableDeferred<Unit>()
            val releaseClear = CompletableDeferred<Unit>().also { blockerRelease = it }
            blockerJob = launch(Dispatchers.IO) {
                db.withTransaction {
                    enteredClear.complete(Unit)
                    releaseClear.await()
                }
            }
            withTimeout(5_000L) { enteredClear.await() }
            vm2.deleteTask(pomoTaskId, expectedGeneration = 0L)
            vm2.toggleTask(pomoTaskId, expectedGeneration = 0L)
            store2.clear()
            releaseClear.complete(Unit)
            blockerJob.join()
            blockerJob = null

            assertNull(vm2.taskUpdateErrorNotice.value)
            assertEquals("Cancelled delete must NOT detach Pomodoro", pomoTaskId, vm2.activePomodoroTask.value?.id)
            assertNotNull(db.taskDao().getTaskById(pomoTaskId))
            assertEquals("PENDING", db.taskDao().getTaskById(pomoTaskId)!!.status)
            assertEquals(logsBeforeClear, db.studyLogDao().getAllLogsSync())

            // Coordinator lock is completely free and follow-up toggle succeeds cleanly.
            val checkSession = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            coordinator.endImportAfterFailureOrCancellation(checkSession)
            assertEquals(MutationResult.Success(true, 0L), repository.toggleTaskCompletion(pomoTaskId, 0L, today))
            assertEquals("COMPLETED", db.taskDao().getTaskById(pomoTaskId)!!.status)
        } finally {
            blockerRelease?.complete(Unit)
            blockerJob?.cancelAndJoin()
            collectJob1?.cancelAndJoin()
            collectJob2?.cancelAndJoin()
            store1.clear()
            store2.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun backlogApplyAndClear_doubleTapQueuedInvalidationMissedOnlyAndZeroChangeClear(): Unit = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now()
        val yesterday = today.minusDays(1)
        seedUnreconciledDataset(db, tag = "BacklogApplyRace", today = today)

        val bl1 = BacklogEntity(
            id = "bl_race_1",
            subjectId = "physics",
            chapterName = "Mechanics",
            topicTitle = "Race Target 1",
            estimatedHoursToClear = 2.0f,
            status = "UNRESOLVED",
            createdAt = 1000L
        )
        val blMissedOnly = BacklogEntity(
            id = "bl_missed_only",
            subjectId = "chemistry",
            chapterName = "Kinetics",
            topicTitle = "Missed Only Target",
            estimatedHoursToClear = 1.0f,
            status = "SCHEDULED",
            scheduledRecoveryDate = yesterday.toString(),
            createdAt = 2000L
        )
        val blCleared = BacklogEntity(
            id = "bl_cleared_plan",
            subjectId = "physics",
            chapterName = "Waves",
            topicTitle = "Already Cleared",
            estimatedHoursToClear = 1.0f,
            recoveredHours = 1.0f,
            status = "CLEARED",
            createdAt = 3000L
        )
        db.backlogDao().insertAll(listOf(bl1, blMissedOnly, blCleared))
        val overdueTaskId = db.taskDao().insertTask(
            TaskEntity(
                subjectId = "chemistry",
                title = "Missed Only Overdue",
                status = "PENDING",
                scheduledDate = yesterday.toString(),
                estimatedMinutes = 60,
                actualMinutesSpent = 0,
                isBacklog = true,
                backlogReferenceId = blMissedOnly.id
            )
        )

        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val store = ViewModelStore()
        var collectJob: Job? = null
        var blockerJob: Job? = null
        var blockerRelease: CompletableDeferred<Unit>? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            awaitMainUntil {
                vm.uiSnapshotState.value.snapshot?.backlogs?.any { it.id == blCleared.id } == true
            }

            // 1. Double-tap applyRecoveryPlan before Main advances sets isCommittingPlan synchronously and commits once.
            vm.generateBacklogRecoveryPlan(expectedGeneration = 0L)
            awaitMainUntil { vm.generatedRecoveryPlan.value != null && !vm.isAiLoading.value }

            val jobsBeforeDoubleTap = vm.viewModelScope.coroutineContext[Job]!!.children.toSet()
            val cleanCalls = AtomicInteger(0)
            vm.applyRecoveryPlan { cleanCalls.incrementAndGet() }
            assertTrue("Expected synchronous isCommittingPlan = true", vm.isCommittingPlan.value)
            vm.applyRecoveryPlan { cleanCalls.incrementAndGet() }
            val spawnedApplyJobs = vm.viewModelScope.coroutineContext[Job]!!.children.filterNot { it in jobsBeforeDoubleTap }.toList()
            assertEquals("Double-tap applyRecoveryPlan must launch exactly one job", 1, spawnedApplyJobs.size)
            awaitMainUntil { !vm.isCommittingPlan.value }
            assertEquals(1, cleanCalls.get())
            assertNull(vm.generatedRecoveryPlan.value)
            assertNull(vm.backlogUpdateErrorNotice.value)

            // 2. Re-generate plan and verify markBacklogCleared on missedTaskIdsByBacklog-only backlog invalidates it.
            val missedOnlyPlan = com.example.data.repository.BacklogRecoveryPlanResult(
                scheduledItems = emptyList(),
                missedTaskIdsByBacklog = mapOf(blMissedOnly.id to listOf(overdueTaskId)),
                planningDate = today.toString()
            )
            val planField = StudyViewModel::class.java.getDeclaredField("_generatedRecoveryPlan").apply { isAccessible = true }
            val planGenField = StudyViewModel::class.java.getDeclaredField("_generatedRecoveryPlanGeneration").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            (planField.get(vm) as kotlinx.coroutines.flow.MutableStateFlow<com.example.data.repository.BacklogRecoveryPlanResult?>).value = missedOnlyPlan
            planGenField.set(vm, 0L)

            vm.markBacklogCleared(blMissedOnly.id, expectedGeneration = 0L)
            awaitMainUntil { vm.generatedRecoveryPlan.value == null }
            assertEquals("CLEARED", db.backlogDao().getBacklogById(blMissedOnly.id)?.status)
            assertNull("Expected plan referencing missedTaskIdsByBacklog to be invalidated", vm.generatedRecoveryPlan.value)

            // 3. Queue markBacklogCleared then applyRecoveryPlan behind a DB blocker -> clear wins FIFO, apply skips stale plan.
            val blRace2 = BacklogEntity(
                id = "bl_race_2",
                subjectId = "physics",
                chapterName = "Optics",
                topicTitle = "Queued Clear Wins",
                estimatedHoursToClear = 2.0f,
                status = "UNRESOLVED",
                createdAt = 4000L
            )
            db.backlogDao().insertAll(listOf(blRace2))
            awaitMainUntil { vm.uiSnapshotState.value.snapshot?.backlogs?.any { it.id == blRace2.id } == true }
            vm.generateBacklogRecoveryPlan(expectedGeneration = 0L)
            awaitMainUntil { vm.generatedRecoveryPlan.value != null && !vm.isAiLoading.value }

            val enteredBlocker = CompletableDeferred<Unit>()
            val releaseBlocker = CompletableDeferred<Unit>().also { blockerRelease = it }
            blockerJob = launch(Dispatchers.IO) {
                db.withTransaction {
                    enteredBlocker.complete(Unit)
                    releaseBlocker.await()
                }
            }
            withTimeout(5_000L) { enteredBlocker.await() }

            val staleApplyCleanCalls = AtomicInteger(0)
            vm.markBacklogCleared(blRace2.id, expectedGeneration = 0L)
            vm.applyRecoveryPlan { staleApplyCleanCalls.incrementAndGet() }
            assertTrue(vm.isCommittingPlan.value)
            releaseBlocker.complete(Unit)
            blockerJob.join()
            blockerJob = null

            awaitMainUntil { !vm.isCommittingPlan.value && vm.generatedRecoveryPlan.value == null }
            assertEquals("CLEARED", db.backlogDao().getBacklogById(blRace2.id)!!.status)
            assertTrue("Stale queued apply must insert zero tasks for bl_race_2", db.taskDao().getTasksForBacklogSync(blRace2.id).isEmpty())
            assertEquals(0, staleApplyCleanCalls.get())

            // 4. Dismiss plan while applyRecoveryPlan is queued behind addBacklog -> dismissed plan must not commit.
            val blRace3 = BacklogEntity(
                id = "bl_race_3",
                subjectId = "physics",
                chapterName = "Thermal",
                topicTitle = "Dismissed While Queued",
                estimatedHoursToClear = 2.0f,
                status = "UNRESOLVED",
                createdAt = 5000L
            )
            db.backlogDao().insertAll(listOf(blRace3))
            awaitMainUntil { vm.uiSnapshotState.value.snapshot?.backlogs?.any { it.id == blRace3.id } == true }
            vm.generateBacklogRecoveryPlan(expectedGeneration = 0L)
            awaitMainUntil { vm.generatedRecoveryPlan.value != null && !vm.isAiLoading.value }

            val enteredDismissBlocker = CompletableDeferred<Unit>()
            val releaseDismissBlocker = CompletableDeferred<Unit>().also { blockerRelease = it }
            blockerJob = launch(Dispatchers.IO) {
                db.withTransaction {
                    enteredDismissBlocker.complete(Unit)
                    releaseDismissBlocker.await()
                }
            }
            withTimeout(5_000L) { enteredDismissBlocker.await() }

            val dismissedApplyCleanCalls = AtomicInteger(0)
            vm.addBacklog("physics", "Atoms", "Queued Ahead Of Apply", "HIGH", "MODERATE", 1.5f, "MANUAL_ENTRY", 0L)
            vm.applyRecoveryPlan { dismissedApplyCleanCalls.incrementAndGet() }
            vm.dismissRecoveryPlan()
            releaseDismissBlocker.complete(Unit)
            blockerJob.join()
            blockerJob = null

            awaitMainUntil { !vm.isCommittingPlan.value }
            assertTrue(db.taskDao().getTasksForBacklogSync(blRace3.id).isEmpty())
            assertEquals(0, dismissedApplyCleanCalls.get())

            // 5. All-zero successful commit (plan references only already-CLEARED backlog) clears stale plan without navigation.
            val allClearedPlan = com.example.data.repository.BacklogRecoveryPlanResult(
                scheduledItems = listOf(
                    com.example.data.repository.BacklogPlanItem(
                        backlogId = blCleared.id,
                        dayOffset = 1,
                        dateString = today.plusDays(1).toString(),
                        subjectId = "physics",
                        topicTitle = "Already Cleared",
                        allocatedMinutes = 45,
                        startTime = "18:00",
                        recommendedSlot = "Evening",
                        priority = "HIGH"
                    )
                ),
                planningDate = today.toString()
            )
            @Suppress("UNCHECKED_CAST")
            (planField.get(vm) as kotlinx.coroutines.flow.MutableStateFlow<com.example.data.repository.BacklogRecoveryPlanResult?>).value = allClearedPlan
            planGenField.set(vm, 0L)

            val zeroChangeCleanCalls = AtomicInteger(0)
            vm.applyRecoveryPlan { zeroChangeCleanCalls.incrementAndGet() }
            awaitMainUntil { !vm.isCommittingPlan.value }
            assertNull("All-zero non-failure commit must clear stale plan", vm.generatedRecoveryPlan.value)
            assertEquals(0, zeroChangeCleanCalls.get())
            assertNotNull(vm.backlogCommitResult.value)
            assertFalse(vm.backlogCommitResult.value!!.hasPartialFailure)
            assertEquals(0, vm.backlogCommitResult.value!!.createdTasksCount)
            assertTrue(db.taskDao().getTasksForBacklogSync(blCleared.id).isEmpty())
        } finally {
            blockerRelease?.complete(Unit)
            blockerJob?.cancelAndJoin()
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun backlogDialogSave_serializesFifoAndKeepsInlineErrorWithoutSnackbar(): Unit = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now()
        seedUnreconciledDataset(db, tag = "BacklogDialogFifo", today = today)
        val blQueued = BacklogEntity(
            id = "bl_fifo_clear",
            subjectId = "physics",
            chapterName = "Mechanics",
            topicTitle = "FIFO Clear First",
            estimatedHoursToClear = 2.0f,
            status = "UNRESOLVED",
            createdAt = 1000L
        )
        db.backlogDao().insertAll(listOf(blQueued))

        val ioDispatcher = TrackingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val store = ViewModelStore()
        var collectJob: Job? = null
        var blockerJob: Job? = null
        var blockerRelease: CompletableDeferred<Unit>? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            awaitMainUntil {
                vm.uiSnapshotState.value.snapshot?.backlogs?.any { it.id == blQueued.id } == true
            }

            // 1. Dialog save queues FIFO behind markBacklogCleared on backlogMutationMutex.
            val enteredBlocker = CompletableDeferred<Unit>()
            val releaseBlocker = CompletableDeferred<Unit>().also { blockerRelease = it }
            blockerJob = launch(Dispatchers.IO) {
                db.withTransaction {
                    enteredBlocker.complete(Unit)
                    releaseBlocker.await()
                }
            }
            withTimeout(5_000L) { enteredBlocker.await() }

            vm.openAddBacklogDialog(expectedGeneration = 0L)
            vm.updateBacklogDraftSubject("physics")
            vm.updateBacklogDraftChapter("Electrodynamics")
            vm.updateBacklogDraftTopic("Maxwell Equations")
            vm.updateBacklogDraftUrgency("HIGH")
            vm.updateBacklogDraftDifficulty("HARD")
            vm.updateBacklogDraftEstimatedHours(2.5f)
            vm.updateBacklogDraftReason("MANUAL_ENTRY")

            val dispatchesBeforeQueue = ioDispatcher.totalDispatches
            vm.markBacklogCleared(blQueued.id, expectedGeneration = 0L)
            vm.submitBacklogDialog()
            assertNotNull("Expected active saveBacklogJob queued behind clear", vm.saveBacklogJob)
            // Only markBacklogCleared should have dispatched to IO while mutex is held.
            assertEquals(1, ioDispatcher.totalDispatches - dispatchesBeforeQueue)

            releaseBlocker.complete(Unit)
            blockerJob.join()
            blockerJob = null

            awaitMainUntil {
                vm.backlogDialogState.value == null &&
                    vm.uiSnapshotState.value.snapshot?.backlogs?.any {
                        it.id == blQueued.id && it.status == "CLEARED"
                    } == true
            }
            assertEquals("CLEARED", db.backlogDao().getBacklogById(blQueued.id)?.status)
            assertTrue(db.backlogDao().getAllBacklogsSync().any { it.topicTitle == "Maxwell Equations" })
            assertNull(vm.backlogUpdateErrorNotice.value)

            // 2. Dialog DB failure retains draft & inline persistenceError and emits NO BacklogUpdateErrorNotice.
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_backlog_dialog_insert BEFORE INSERT ON backlogs BEGIN SELECT RAISE(ABORT, 'disk_full_insert'); END"
            )
            vm.openAddBacklogDialog(expectedGeneration = 0L)
            vm.updateBacklogDraftSubject("physics")
            vm.updateBacklogDraftChapter("Magnetism")
            vm.updateBacklogDraftTopic("Biot Savart")
            vm.updateBacklogDraftUrgency("CRITICAL")
            vm.updateBacklogDraftDifficulty("HARD")
            vm.updateBacklogDraftEstimatedHours(3.0f)
            vm.updateBacklogDraftReason("MANUAL_ENTRY")
            vm.submitBacklogDialog()

            awaitMainUntil {
                val s = vm.backlogDialogState.value
                s != null && !s.isSaving && s.persistenceError != null
            }
            val failedDialog = vm.backlogDialogState.value!!
            assertEquals("Biot Savart", failedDialog.draft.topic)
            assertTrue(failedDialog.persistenceError!!.contains("disk_full_insert"))
            assertNull("Dialog failure must NOT emit BacklogUpdateErrorNotice", vm.backlogUpdateErrorNotice.value)
        } finally {
            blockerRelease?.complete(Unit)
            blockerJob?.cancelAndJoin()
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun backlogClearAndMutations_cleanupOnCancelSurfaceErrorsAckAndClearOnImport(): Unit = runBlocking {
        val db = createDatabase()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val today = LocalDate.now()
        seedUnreconciledDataset(db, tag = "BacklogErrorsCancel", today = today)
        val blTarget = BacklogEntity(
            id = "bl_err_1",
            subjectId = "physics",
            chapterName = "Optics",
            topicTitle = "Error Target",
            estimatedHoursToClear = 2.0f,
            status = "UNRESOLVED",
            createdAt = 1000L
        )
        db.backlogDao().insertAll(listOf(blTarget))

        val repository = StudyRepository(db, Dispatchers.IO)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val store = ViewModelStore()
        var collectJob: Job? = null
        var blockerJob: Job? = null
        var blockerRelease: CompletableDeferred<Unit>? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            awaitMainUntil {
                vm.uiSnapshotState.value.snapshot?.backlogs?.any { it.id == blTarget.id } == true
            }

            // 1. Cancel active markBacklogCleared job while suspended -> must NOT leak inFlightClearBacklogIds or emit notice.
            val enteredCancelBlocker = CompletableDeferred<Unit>()
            val releaseCancelBlocker = CompletableDeferred<Unit>().also { blockerRelease = it }
            blockerJob = launch(Dispatchers.IO) {
                db.withTransaction {
                    enteredCancelBlocker.complete(Unit)
                    releaseCancelBlocker.await()
                }
            }
            withTimeout(5_000L) { enteredCancelBlocker.await() }

            val jobsBefore = vm.viewModelScope.coroutineContext[Job]!!.children.toSet()
            vm.markBacklogCleared(blTarget.id, expectedGeneration = 0L)
            val clearJob = vm.viewModelScope.coroutineContext[Job]!!.children.single { it !in jobsBefore }
            clearJob.cancel()
            releaseCancelBlocker.complete(Unit)
            blockerJob.join()
            blockerJob = null
            awaitMainUntil { clearJob.isCompleted }

            assertTrue(clearJob.isCancelled)
            assertNull(vm.backlogUpdateErrorNotice.value)
            assertEquals("UNRESOLVED", db.backlogDao().getBacklogById(blTarget.id)!!.status)

            // Follow-up clear on SAME id proves inFlightClearBacklogIds did not leak.
            vm.markBacklogCleared(blTarget.id, expectedGeneration = 0L)
            awaitMainUntil {
                vm.uiSnapshotState.value.snapshot?.backlogs?.any {
                    it.id == blTarget.id && it.status == "CLEARED"
                } == true
            }
            assertEquals("CLEARED", db.backlogDao().getBacklogById(blTarget.id)?.status)

            // 2. SQLite ABORT failures on addBacklog and markBacklogCleared emit unique monotonic eventIds.
            val blErr2 = BacklogEntity(
                id = "bl_err_2",
                subjectId = "physics",
                chapterName = "Waves",
                topicTitle = "Abort Clear Target",
                estimatedHoursToClear = 2.0f,
                status = "UNRESOLVED",
                createdAt = 2000L
            )
            db.backlogDao().insertAll(listOf(blErr2))
            awaitMainUntil { vm.uiSnapshotState.value.snapshot?.backlogs?.any { it.id == blErr2.id } == true }

            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_bl_insert BEFORE INSERT ON backlogs BEGIN SELECT RAISE(ABORT, 'disk_full_add'); END"
            )
            vm.addBacklog("physics", "Mechanics", "Should Fail", "HIGH", "MODERATE", 1.5f, "MANUAL_ENTRY", 0L)
            awaitMainUntil { vm.backlogUpdateErrorNotice.value != null }
            val addNotice = vm.backlogUpdateErrorNotice.value!!
            assertEquals("Couldn't save backlog. Please try again.", addNotice.message)

            // Stale ack must NOT dismiss current notice.
            vm.acknowledgeBacklogUpdateError(addNotice.eventId - 1L)
            assertNotNull(vm.backlogUpdateErrorNotice.value)
            vm.acknowledgeBacklogUpdateError(addNotice.eventId)
            assertNull(vm.backlogUpdateErrorNotice.value)
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_bl_insert")

            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_bl_update BEFORE UPDATE ON backlogs BEGIN SELECT RAISE(ABORT, 'disk_full_clear'); END"
            )
            vm.markBacklogCleared(blErr2.id, expectedGeneration = 0L)
            awaitMainUntil { vm.backlogUpdateErrorNotice.value != null }
            val clearNotice = vm.backlogUpdateErrorNotice.value!!
            assertTrue(clearNotice.eventId > addNotice.eventId)
            assertEquals("Couldn't clear backlog. Please try again.", clearNotice.message)

            // clearTransientUiStateAfterImport() must clear backlogUpdateErrorNotice.
            val clearTransientMethod = StudyViewModel::class.java.getDeclaredMethod(
                "clearTransientUiStateAfterImport",
                java.lang.Long::class.java
            ).apply { isAccessible = true }
            clearTransientMethod.invoke(vm, 1L)
            assertNull(vm.backlogUpdateErrorNotice.value)
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_bl_update")

            // 3. Cancelled scope does not leak inFlightClearBacklogIds or throw or emit notice.
            val cancelledStore = ViewModelStore()
            val cancelledVm = createViewModel(cancelledStore, repository, autoInitialize = false)
            cancelledStore.clear()
            cancelledVm.markBacklogCleared(blErr2.id, expectedGeneration = 0L)
            assertNull(cancelledVm.backlogUpdateErrorNotice.value)
            val inFlightField = StudyViewModel::class.java.getDeclaredField("inFlightClearBacklogIds").apply { isAccessible = true }
            assertTrue((inFlightField.get(cancelledVm) as Set<*>).isEmpty())

            // 4. Non-fatal error in generateBacklogRecoveryPlan resets isAiLoading and emits BacklogUpdateErrorNotice.
            val failReadDb = createDatabase()
            seedUnreconciledDataset(failReadDb, tag = "PlanFailRead", today = today)
            val failReadStore = ViewModelStore()
            val failReadVm = createViewModel(failReadStore, StudyRepository(failReadDb, Dispatchers.IO), autoInitialize = false)
            val failCollectJob = launch(start = CoroutineStart.UNDISPATCHED) { failReadVm.uiSnapshotState.collect {} }
            try {
                awaitMainUntil {
                    failReadVm.versionedSnapshotState.value is VersionedSnapshotState.Ready
                }
                failReadDb.openHelper.writableDatabase.execSQL("DROP TABLE user_profile")
                failReadVm.generateBacklogRecoveryPlan(expectedGeneration = 0L)
                awaitMainUntil {
                    failReadVm.backlogUpdateErrorNotice.value != null && !failReadVm.isAiLoading.value
                }
                assertEquals("Couldn't generate recovery plan. Please try again.", failReadVm.backlogUpdateErrorNotice.value!!.message)
            } finally {
                failCollectJob.cancelAndJoin()
                failReadStore.clear()
                failReadDb.close()
            }

            // 5. Closed DB inside commitPlan's per-backlog transaction is isolated as partial failure (retains plan, skips onCleanSuccess, emits no BacklogUpdateErrorNotice).
            val failApplyDb = createDatabase()
            seedUnreconciledDataset(failApplyDb, tag = "PlanFailApply", today = today)
            failApplyDb.backlogDao().insertAll(
                listOf(
                    BacklogEntity(
                        id = "bl_fail_apply",
                        subjectId = "physics",
                        chapterName = "Modern",
                        topicTitle = "Apply Error Target",
                        estimatedHoursToClear = 2.0f,
                        status = "UNRESOLVED",
                        createdAt = 1000L
                    )
                )
            )
            val failApplyStore = ViewModelStore()
            val failApplyVm = createViewModel(failApplyStore, StudyRepository(failApplyDb, Dispatchers.IO), autoInitialize = false)
            val failApplyCollectJob = launch(start = CoroutineStart.UNDISPATCHED) { failApplyVm.uiSnapshotState.collect {} }
            try {
                awaitMainUntil {
                    failApplyVm.versionedSnapshotState.value is VersionedSnapshotState.Ready &&
                        failApplyVm.uiSnapshotState.value.snapshot?.backlogs?.any { it.id == "bl_fail_apply" } == true
                }
                failApplyVm.generateBacklogRecoveryPlan(expectedGeneration = 0L)
                awaitMainUntil { failApplyVm.generatedRecoveryPlan.value != null && !failApplyVm.isAiLoading.value }
                // Closed DB inside store.withBacklogTransaction is isolated as partial failure by commitPlan; plan stays retained for retry.
                failApplyDb.close()
                val failApplyCleanCalls = AtomicInteger(0)
                failApplyVm.applyRecoveryPlan { failApplyCleanCalls.incrementAndGet() }
                awaitMainUntil {
                    failApplyVm.backlogCommitResult.value != null && !failApplyVm.isCommittingPlan.value
                }
                assertEquals(0, failApplyCleanCalls.get())
                assertTrue(failApplyVm.backlogCommitResult.value!!.hasPartialFailure)
                assertNotNull("Partial failure must retain recovery plan for retry", failApplyVm.generatedRecoveryPlan.value)
                assertNull("Per-backlog partial failure must not emit BacklogUpdateErrorNotice", failApplyVm.backlogUpdateErrorNotice.value)
            } finally {
                failApplyCollectJob.cancelAndJoin()
                failApplyStore.clear()
            }

            // 6. CancellationException inside queued applyRecoveryPlan propagates cleanly, resets isCommittingPlan, skips navigation & notice.
            val blCancelApply = BacklogEntity(
                id = "bl_cancel_apply",
                subjectId = "physics",
                chapterName = "Waves",
                topicTitle = "Cancel Apply Target",
                estimatedHoursToClear = 2.0f,
                status = "UNRESOLVED",
                createdAt = 3000L
            )
            db.backlogDao().insertAll(listOf(blCancelApply))
            awaitMainUntil { vm.uiSnapshotState.value.snapshot?.backlogs?.any { it.id == blCancelApply.id } == true }
            vm.generateBacklogRecoveryPlan(expectedGeneration = 0L)
            awaitMainUntil { vm.generatedRecoveryPlan.value != null && !vm.isAiLoading.value }

            val enteredApplyBlocker = CompletableDeferred<Unit>()
            val releaseApplyBlocker = CompletableDeferred<Unit>().also { blockerRelease = it }
            blockerJob = launch(Dispatchers.IO) {
                db.withTransaction {
                    enteredApplyBlocker.complete(Unit)
                    releaseApplyBlocker.await()
                }
            }
            withTimeout(5_000L) { enteredApplyBlocker.await() }

            val jobsBeforeApplyCancel = vm.viewModelScope.coroutineContext[Job]!!.children.toSet()
            val cancelledApplyCleanCalls = AtomicInteger(0)
            vm.applyRecoveryPlan { cancelledApplyCleanCalls.incrementAndGet() }
            assertTrue(vm.isCommittingPlan.value)
            val applyJob = vm.viewModelScope.coroutineContext[Job]!!.children.single { it !in jobsBeforeApplyCancel }
            applyJob.cancel()
            releaseApplyBlocker.complete(Unit)
            blockerJob.join()
            blockerJob = null
            awaitMainUntil { applyJob.isCompleted && !vm.isCommittingPlan.value }

            assertTrue(applyJob.isCancelled)
            assertEquals(0, cancelledApplyCleanCalls.get())
            assertNull(vm.backlogUpdateErrorNotice.value)
            assertTrue(db.taskDao().getTasksForBacklogSync(blCancelApply.id).isEmpty())

            // Ensure coordinator remains healthy and free.
            val importSession = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            coordinator.endImportAfterFailureOrCancellation(importSession)
        } finally {
            blockerRelease?.complete(Unit)
            blockerJob?.cancelAndJoin()
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun applyRecoveryPlan_outerCatchPublishesNoticeAndPropagatesCancellationAndFatalErrors(): Unit = runBlocking {
        val db = createDatabase()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val today = LocalDate.now()
        seedUnreconciledDataset(db, tag = "ApplyOuterCatch", today = today)

        val backlog = BacklogEntity(
            id = "bl_outer_catch",
            subjectId = "physics",
            chapterName = "Optics",
            topicTitle = "Outer Catch Target",
            estimatedHoursToClear = 2.0f,
            status = "UNRESOLVED",
            createdAt = 1000L
        )
        db.backlogDao().insertAll(listOf(backlog))

        val sampleItem = com.example.data.repository.BacklogPlanItem(
            backlogId = backlog.id,
            dayOffset = 1,
            dateString = today.plusDays(1).toString(),
            subjectId = "physics",
            topicTitle = "Outer Catch Target",
            allocatedMinutes = 45,
            startTime = "18:00",
            recommendedSlot = "Evening",
            priority = "HIGH"
        )

        class ThrowingCommitPlanList(
            private val item: com.example.data.repository.BacklogPlanItem,
            private val throwCount: AtomicInteger,
            private val failureProvider: () -> Throwable
        ) : AbstractList<com.example.data.repository.BacklogPlanItem>() {
            override val size: Int = 1
            override fun get(index: Int): com.example.data.repository.BacklogPlanItem =
                if (index == 0) item else throw IndexOutOfBoundsException("index=$index")

            // Called at BacklogRecoveryManager.commitPlan line 1335 (planItems.groupBy),
            // strictly outside the per-backlog try/catch boundary.
            override fun iterator(): Iterator<com.example.data.repository.BacklogPlanItem> {
                throwCount.incrementAndGet()
                throw failureProvider()
            }
        }

        val repository = StudyRepository(db, Dispatchers.IO)
        val (signalingMain, awaitMainUntil) = createSignalingMain()
        Dispatchers.setMain(signalingMain)
        val store = ViewModelStore()
        var collectJob: Job? = null

        try {
            val vm = createViewModel(store, repository, autoInitialize = false)
            collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }
            awaitMainUntil {
                vm.versionedSnapshotState.value is VersionedSnapshotState.Ready &&
                    vm.uiSnapshotState.value.snapshot?.backlogs?.any { it.id == backlog.id } == true
            }

            val planField = StudyViewModel::class.java.getDeclaredField("_generatedRecoveryPlan").apply { isAccessible = true }
            val planGenField = StudyViewModel::class.java.getDeclaredField("_generatedRecoveryPlanGeneration").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val planFlow = planField.get(vm) as kotlinx.coroutines.flow.MutableStateFlow<com.example.data.repository.BacklogRecoveryPlanResult?>

            fun stagePlan(plan: com.example.data.repository.BacklogRecoveryPlanResult) {
                planFlow.value = null
                planFlow.value = plan
                planGenField.set(vm, 0L)
            }

            // 1. Non-fatal exception escaping commitPlan reaches applyRecoveryPlan's outer catch.
            val nonFatalThrows1 = AtomicInteger(0)
            val nonFatalPlan1 = com.example.data.repository.BacklogRecoveryPlanResult(
                scheduledItems = ThrowingCommitPlanList(sampleItem, nonFatalThrows1) {
                    IllegalStateException("injected_outer_non_fatal_1")
                },
                planningDate = today.toString()
            )
            stagePlan(nonFatalPlan1)

            val jobsBefore1 = vm.viewModelScope.coroutineContext[Job]!!.children.toSet()
            val cleanCalls1 = AtomicInteger(0)
            vm.applyRecoveryPlan { cleanCalls1.incrementAndGet() }
            assertTrue("Expected synchronous isCommittingPlan = true", vm.isCommittingPlan.value)
            val applyJob1 = vm.viewModelScope.coroutineContext[Job]!!.children.single { it !in jobsBefore1 }
            awaitMainUntil { applyJob1.isCompleted && !vm.isCommittingPlan.value }

            assertEquals("Expected exception thrown once inside commitPlan", 1, nonFatalThrows1.get())
            assertTrue(applyJob1.isCompleted)
            assertFalse(applyJob1.isCancelled)
            assertFalse(vm.isCommittingPlan.value)
            assertEquals(0, cleanCalls1.get())
            assertNull(vm.backlogCommitResult.value)
            assertTrue("Expected plan retained after outer non-fatal failure", vm.generatedRecoveryPlan.value === nonFatalPlan1)

            val notice1 = vm.backlogUpdateErrorNotice.value
            assertNotNull("Expected BacklogUpdateErrorNotice from applyRecoveryPlan outer catch", notice1)
            assertTrue("Expected positive eventId", notice1!!.eventId > 0L)
            assertEquals("Couldn't apply recovery plan. Please try again.", notice1.message)

            // Stale ack must not clear active notice; matching ack must clear it.
            vm.acknowledgeBacklogUpdateError(notice1.eventId - 1L)
            assertNotNull(vm.backlogUpdateErrorNotice.value)
            vm.acknowledgeBacklogUpdateError(notice1.eventId)
            assertNull(vm.backlogUpdateErrorNotice.value)

            // Second consecutive non-fatal failure must advance eventId monotonically.
            val nonFatalThrows2 = AtomicInteger(0)
            val nonFatalPlan2 = com.example.data.repository.BacklogRecoveryPlanResult(
                scheduledItems = ThrowingCommitPlanList(sampleItem, nonFatalThrows2) {
                    IllegalStateException("injected_outer_non_fatal_2")
                },
                planningDate = today.toString()
            )
            stagePlan(nonFatalPlan2)

            val jobsBefore2 = vm.viewModelScope.coroutineContext[Job]!!.children.toSet()
            val cleanCalls2 = AtomicInteger(0)
            vm.applyRecoveryPlan { cleanCalls2.incrementAndGet() }
            val applyJob2 = vm.viewModelScope.coroutineContext[Job]!!.children.single { it !in jobsBefore2 }
            awaitMainUntil { applyJob2.isCompleted && !vm.isCommittingPlan.value }

            assertEquals(1, nonFatalThrows2.get())
            assertEquals(0, cleanCalls2.get())
            val notice2 = vm.backlogUpdateErrorNotice.value
            assertNotNull(notice2)
            assertTrue("Expected strictly increasing eventId", notice2!!.eventId > notice1.eventId)
            assertEquals("Couldn't apply recovery plan. Please try again.", notice2.message)
            vm.acknowledgeBacklogUpdateError(notice2.eventId)
            assertNull(vm.backlogUpdateErrorNotice.value)

            // 2. CancellationException escaping commitPlan propagates without emitting BacklogUpdateErrorNotice.
            val cancelThrows = AtomicInteger(0)
            val cancelPlan = com.example.data.repository.BacklogRecoveryPlanResult(
                scheduledItems = ThrowingCommitPlanList(sampleItem, cancelThrows) {
                    kotlinx.coroutines.CancellationException("injected_outer_cancel")
                },
                planningDate = today.toString()
            )
            stagePlan(cancelPlan)

            val jobsBeforeCancel = vm.viewModelScope.coroutineContext[Job]!!.children.toSet()
            val cancelCleanCalls = AtomicInteger(0)
            vm.applyRecoveryPlan { cancelCleanCalls.incrementAndGet() }
            assertTrue(vm.isCommittingPlan.value)
            val cancelJob = vm.viewModelScope.coroutineContext[Job]!!.children.single { it !in jobsBeforeCancel }
            val cancelCauseDeferred = CompletableDeferred<Throwable?>()
            cancelJob.invokeOnCompletion { cause -> cancelCauseDeferred.complete(cause) }
            awaitMainUntil { cancelCauseDeferred.isCompleted && !vm.isCommittingPlan.value }

            assertEquals(1, cancelThrows.get())
            assertTrue(cancelJob.isCancelled)
            assertTrue(
                "Expected CancellationException cause, got ${cancelCauseDeferred.await()}",
                cancelCauseDeferred.await() is kotlinx.coroutines.CancellationException
            )
            assertFalse(vm.isCommittingPlan.value)
            assertEquals(0, cancelCleanCalls.get())
            assertNull(vm.backlogCommitResult.value)
            assertNull("Cancellation must not emit BacklogUpdateErrorNotice", vm.backlogUpdateErrorNotice.value)
            assertTrue(vm.generatedRecoveryPlan.value === cancelPlan)

            // 3. Fatal JVM errors escaping commitPlan are rethrown and never converted to BacklogUpdateErrorNotice.
            // Use a dedicated ViewModel with a scoped CoroutineExceptionHandler on its viewModelScope so
            // rethrown fatal errors are captured directly without leaking into kotlinx.coroutines.test's
            // global ExceptionCollector during full-suite execution.
            val fatalErrors: List<Throwable> = listOf(
                OutOfMemoryError("fatal_outer_oom"),
                ThreadDeath(),
                LinkageError("fatal_outer_linkage")
            )
            val fatalStore = ViewModelStore()
            val fatalVm = createViewModel(fatalStore, repository, autoInitialize = false)
            val fatalCollectJob = launch(start = CoroutineStart.UNDISPATCHED) { fatalVm.uiSnapshotState.collect {} }
            val scope = fatalVm.viewModelScope
            val scopeContextField = scope.javaClass.getDeclaredField("coroutineContext").apply { isAccessible = true }
            val originalScopeContext = scopeContextField.get(scope) as CoroutineContext
            val currentUncaughtTarget = AtomicReference<CompletableDeferred<Throwable>?>(null)
            val scopedFatalHandler = kotlinx.coroutines.CoroutineExceptionHandler { _, throwable ->
                currentUncaughtTarget.get()?.complete(throwable)
            }
            scopeContextField.set(scope, originalScopeContext + scopedFatalHandler)
            try {
                awaitMainUntil {
                    fatalVm.versionedSnapshotState.value is VersionedSnapshotState.Ready &&
                        fatalVm.uiSnapshotState.value.snapshot?.backlogs?.any { it.id == backlog.id } == true
                }
                @Suppress("UNCHECKED_CAST")
                val fatalPlanFlow = planField.get(fatalVm) as kotlinx.coroutines.flow.MutableStateFlow<com.example.data.repository.BacklogRecoveryPlanResult?>

                for (fatal in fatalErrors) {
                    val uncaughtDeferred = CompletableDeferred<Throwable>()
                    currentUncaughtTarget.set(uncaughtDeferred)

                    val fatalThrows = AtomicInteger(0)
                    val fatalPlan = com.example.data.repository.BacklogRecoveryPlanResult(
                        scheduledItems = ThrowingCommitPlanList(sampleItem, fatalThrows) { fatal },
                        planningDate = today.toString()
                    )
                    fatalPlanFlow.value = null
                    fatalPlanFlow.value = fatalPlan
                    planGenField.set(fatalVm, 0L)

                    val jobsBeforeFatal = fatalVm.viewModelScope.coroutineContext[Job]!!.children.toSet()
                    val fatalCleanCalls = AtomicInteger(0)
                    fatalVm.applyRecoveryPlan { fatalCleanCalls.incrementAndGet() }
                    val fatalJob = fatalVm.viewModelScope.coroutineContext[Job]!!.children.single { it !in jobsBeforeFatal }
                    val fatalCauseDeferred = CompletableDeferred<Throwable?>()
                    fatalJob.invokeOnCompletion { cause -> fatalCauseDeferred.complete(cause) }
                    awaitMainUntil { fatalCauseDeferred.isCompleted && !fatalVm.isCommittingPlan.value }

                    assertEquals(1, fatalThrows.get())
                    val jobCause = fatalCauseDeferred.await()
                    assertTrue(
                        "Expected ${fatal::class.java.simpleName} job cause, got $jobCause",
                        jobCause === fatal ||
                            (jobCause != null && jobCause::class.java == fatal::class.java && jobCause.message == fatal.message)
                    )
                    val uncaught = if (uncaughtDeferred.isCompleted) uncaughtDeferred.await() else null
                    assertTrue(
                        "Expected scoped CoroutineExceptionHandler to receive ${fatal::class.java.simpleName}, got $uncaught",
                        uncaught === fatal ||
                            (uncaught != null && uncaught::class.java == fatal::class.java && uncaught.message == fatal.message)
                    )
                    assertFalse(fatalVm.isCommittingPlan.value)
                    assertEquals(0, fatalCleanCalls.get())
                    assertNull(fatalVm.backlogCommitResult.value)
                    assertNull(
                        "${fatal::class.java.simpleName} must not emit BacklogUpdateErrorNotice",
                        fatalVm.backlogUpdateErrorNotice.value
                    )
                    assertTrue(fatalVm.generatedRecoveryPlan.value === fatalPlan)
                }
            } finally {
                currentUncaughtTarget.set(null)
                scopeContextField.set(scope, originalScopeContext)
                fatalCollectJob.cancelAndJoin()
                fatalStore.clear()
            }

            // Coordinator mutex must remain unlocked and healthy after all outer-catch exceptions.
            val importSession = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            coordinator.endImportAfterFailureOrCancellation(importSession)
        } finally {
            collectJob?.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }
}

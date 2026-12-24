package com.example

import android.app.Application
import android.content.Context
import android.os.Looper
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.SaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.data.ai.AiMentorUnavailableException
import com.example.data.ai.GeminiClient
import com.example.data.db.AppDatabase
import com.example.data.db.DatabaseCoordinatorRegistry
import com.example.data.db.DatabaseMutationCoordinator
import com.example.data.db.ImportBeginResult
import com.example.data.db.ImportPhase
import com.example.data.db.ImportSession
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
import com.example.data.repository.TaskValidationResult
import com.example.ui.screens.AiMentorScreen
import com.example.ui.screens.PlannerScreen
import com.example.ui.screens.SubjectsScreen
import com.example.ui.theme.MyApplicationTheme
import com.example.viewmodel.PomodoroClock
import com.example.viewmodel.StudyUiSnapshotState
import com.example.viewmodel.StudyViewModel
import com.example.viewmodel.SystemPomodoroClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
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
import com.example.data.export.StudyDataImporter
import com.example.viewmodel.StudyImportUiState
import com.squareup.moshi.Moshi
import android.app.Dialog
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import org.robolectric.Robolectric
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.io.File
import java.io.FileNotFoundException
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = Application::class)
class MainActivityAtomicSnapshotTest {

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

    private class CountingIoDispatcher : CoroutineDispatcher() {
        val dispatchCount = AtomicInteger(0)

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            dispatchCount.incrementAndGet()
            Dispatchers.IO.dispatch(context, block)
        }
    }

    private fun createViewModel(
        repository: StudyRepository,
        store: ViewModelStore = ViewModelStore(),
        savedStateHandle: SavedStateHandle = SavedStateHandle(),
        pomodoroClock: PomodoroClock = SystemPomodoroClock
    ): Pair<StudyViewModel, ViewModelStore> {
        val app = context as Application
        val owner = object : ViewModelStoreOwner {
            override val viewModelStore: ViewModelStore = store
        }
        val vm = ViewModelProvider(
            owner,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return StudyViewModel(
                        application = app,
                        repository = repository,
                        autoInitialize = false,
                        savedStateHandle = savedStateHandle,
                        pomodoroClock = pomodoroClock
                    ) as T
                }
            }
        )[StudyViewModel::class.java]
        return vm to store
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

    private suspend fun seedDataset(
        db: AppDatabase,
        tag: String,
        onboardingCompleted: Boolean = true,
        today: String = LocalDate.now().toString(),
        taskMinutesEstimated: Int = 60,
        loggedMinutes: Int = 25,
        extraBacklogs: Int = 1
    ): Long {
        var insertedTaskId = 0L
        db.withTransaction {
            db.userProfileDao().insertOrUpdate(
                UserProfileEntity(
                    id = 1L,
                    displayName = "$tag Student",
                    grade = "12th",
                    stream = "PCM",
                    targetExams = "JEE",
                    targetYear = 2027,
                    dailyTargetHours = 6.0f,
                    onboardingCompleted = onboardingCompleted,
                    lastActiveDate = today
                )
            )
            db.subjectDao().insertAll(
                listOf(
                    SubjectEntity(
                        id = "physics",
                        name = "$tag Physics",
                        colorHex = "#3F51B5",
                        iconName = "bolt",
                        totalChapters = 1,
                        completedChapters = 0,
                        priorityScore = 5
                    ),
                    SubjectEntity(
                        id = "chemistry",
                        name = "$tag Chemistry",
                        colorHex = "#009688",
                        iconName = "science",
                        totalChapters = 1,
                        completedChapters = 0,
                        priorityScore = 4
                    )
                )
            )
            db.chapterDao().insertAll(
                listOf(
                    ChapterEntity(
                        id = "ch_${tag}_1",
                        subjectId = "physics",
                        name = "$tag Rotational Motion",
                        classLevel = "11",
                        weightageInTargetExam = "HIGH",
                        status = "THEORY_IN_PROGRESS",
                        confidenceLevel = 3
                    )
                )
            )
            insertedTaskId = db.taskDao().insertTask(
                TaskEntity(
                    subjectId = "physics",
                    title = "$tag Daily Task",
                    description = "$tag description",
                    taskType = "PRACTICE",
                    priority = "HIGH",
                    scheduledDate = today,
                    scheduledStartTime = "09:00",
                    estimatedMinutes = taskMinutesEstimated,
                    actualMinutesSpent = loggedMinutes,
                    status = "PENDING"
                )
            )
            if (loggedMinutes > 0) {
                db.studyLogDao().insertLog(
                    StudyLogEntity(
                        taskId = insertedTaskId,
                        subjectId = "physics",
                        sessionMinutes = loggedMinutes,
                        sessionDate = today,
                        timestamp = 1_000L
                    )
                )
            }
            val backlogs = (1..extraBacklogs).map { idx ->
                BacklogEntity(
                    id = "bl_${tag}_$idx",
                    subjectId = "physics",
                    chapterName = "$tag Optics $idx",
                    topicTitle = "$tag Ray Optics $idx",
                    urgency = "CRITICAL",
                    difficulty = "HARD",
                    estimatedHoursToClear = 2.0f,
                    status = "UNRESOLVED",
                    createdAt = 2_000L + idx
                )
            }
            if (backlogs.isNotEmpty()) {
                db.backlogDao().insertAll(backlogs)
            }
            db.chatDao().insertMessage(
                ChatMessageEntity(
                    role = "user",
                    content = "$tag question",
                    timestamp = 3_000L
                )
            )
        }
        return insertedTaskId
    }

    private suspend fun replaceDatasetDuringImport(
        db: AppDatabase,
        coordinator: DatabaseMutationCoordinator,
        tag: String,
        today: String = LocalDate.now().toString(),
        extraBacklogs: Int = 2,
        insideTxHook: (suspend () -> Unit)? = null
    ): Long {
        val session = (coordinator.beginImport() as ImportBeginResult.Acquired).session
        var newTaskId = 0L
        coordinator.activateImportAndRunTransaction(db, session) {
            db.clearAllTables()
            newTaskId = seedDataset(
                db = db,
                tag = tag,
                today = today,
                loggedMinutes = 40,
                extraBacklogs = extraBacklogs
            )
            insideTxHook?.invoke()
        }
        return newTaskId
    }

    // 1. All UI projections come from the exact same snapshot generation.
    // 2. PENDING import preserves the last valid snapshot.
    // 3. ACTIVE import preserves the last valid snapshot.
    // 4. Successful import atomically publishes the new generation.
    @Test
    fun uiSnapshotState_usesSameGenerationPreservesAcrossPendingAndActiveImportsAndPublishesAtomically() = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now().toString()
        val aliceTaskId = seedDataset(db, tag = "Alice", today = today, loggedMinutes = 25, extraBacklogs = 1)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val repository = StudyRepository(db)

        val mainDispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val (vm, store) = createViewModel(repository)
        val collectJob = launch { vm.uiSnapshotState.collect {} }

        try {
            val aliceUi = withTimeout(5_000L) {
                vm.uiSnapshotState.first { it.displayedGeneration == 0L && it.snapshot != null }
            }
            assertEquals(VersionedSnapshotState.Ready(aliceUi.snapshot!!), aliceUi.snapshotState)
            assertFalse(aliceUi.isImportInProgress)
            assertEquals("Alice Student", aliceUi.snapshot?.userProfile?.displayName)
            assertEquals(listOf(aliceTaskId), aliceUi.tasksForToday.map { it.id })
            assertEquals(listOf(aliceTaskId), aliceUi.tasksForSelectedDate.map { it.id })
            assertEquals(listOf(aliceTaskId), aliceUi.allTasks.map { it.id })
            assertEquals(setOf(aliceTaskId), aliceUi.allLoggedTaskIds)
            assertEquals(mapOf(aliceTaskId to 25), aliceUi.loggedMinutesByTaskId)
            assertEquals(listOf(25), aliceUi.studyLogsForToday.map { it.sessionMinutes })
            assertEquals(1, aliceUi.activeBacklogsCount)

            // PENDING import preserves Alice snapshot and all derived fields
            val session = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            val pendingUi = withTimeout(5_000L) {
                vm.uiSnapshotState.first {
                    it.snapshotState == VersionedSnapshotState.SuppressedImportInProgress(ImportPhase.PENDING)
                }
            }
            assertTrue(pendingUi.isImportInProgress)
            assertEquals(0L, pendingUi.displayedGeneration)
            assertEquals("Alice Student", pendingUi.snapshot?.userProfile?.displayName)
            assertEquals(listOf(aliceTaskId), pendingUi.tasksForToday.map { it.id })
            assertEquals(mapOf(aliceTaskId to 25), pendingUi.loggedMinutesByTaskId)
            assertEquals(1, pendingUi.activeBacklogsCount)

            // ACTIVE import replacing tables inside uncommitted SQLite transaction still preserves Alice snapshot
            val insideActiveTx = CompletableDeferred<Unit>()
            val releaseActiveTx = CompletableDeferred<Unit>()
            var bobTaskId = 0L
            val importJob = launch(Dispatchers.IO) {
                coordinator.activateImportAndRunTransaction(db, session) {
                    db.clearAllTables()
                    bobTaskId = seedDataset(db, tag = "Bob", today = today, loggedMinutes = 40, extraBacklogs = 3)
                    insideActiveTx.complete(Unit)
                    releaseActiveTx.await()
                }
            }

            insideActiveTx.await()
            val activeUi = withTimeout(5_000L) {
                vm.uiSnapshotState.first {
                    it.snapshotState == VersionedSnapshotState.SuppressedImportInProgress(ImportPhase.ACTIVE)
                }
            }
            assertTrue(activeUi.isImportInProgress)
            assertEquals(0L, activeUi.displayedGeneration)
            assertEquals("Alice Student", activeUi.snapshot?.userProfile?.displayName)
            assertEquals(listOf(aliceTaskId), activeUi.allTasks.map { it.id })
            assertEquals(setOf(aliceTaskId), activeUi.allLoggedTaskIds)
            assertEquals(mapOf(aliceTaskId to 25), activeUi.loggedMinutesByTaskId)
            assertEquals(1, activeUi.activeBacklogsCount)

            // Commit import -> atomic transition to Bob (generation 1L)
            releaseActiveTx.complete(Unit)
            importJob.join()

            val bobUi = withTimeout(5_000L) {
                vm.uiSnapshotState.first {
                    !it.isImportInProgress && it.displayedGeneration == 1L
                }
            }
            assertEquals(VersionedSnapshotState.Ready(bobUi.snapshot!!), bobUi.snapshotState)
            assertEquals("Bob Student", bobUi.snapshot?.userProfile?.displayName)
            assertEquals(listOf(bobTaskId), bobUi.tasksForToday.map { it.id })
            assertEquals(listOf(bobTaskId), bobUi.tasksForSelectedDate.map { it.id })
            assertEquals(listOf(bobTaskId), bobUi.allTasks.map { it.id })
            assertEquals(setOf(bobTaskId), bobUi.allLoggedTaskIds)
            assertEquals(mapOf(bobTaskId to 40), bobUi.loggedMinutesByTaskId)
            assertEquals(listOf(40), bobUi.studyLogsForToday.map { it.sessionMinutes })
            assertEquals(3, bobUi.activeBacklogsCount)
        } finally {
            collectJob.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 5. Failed import restores consistent observation.
    // 6. Cancelled import restores consistent observation.
    @Test
    fun uiSnapshotState_restoresConsistentObservationAfterCancelledAndFailedImports() = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now().toString()
        seedDataset(db, tag = "Base", today = today)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val repository = StudyRepository(db)

        val mainDispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val (vm, store) = createViewModel(repository)
        val collectJob = launch { vm.uiSnapshotState.collect {} }

        try {
            withTimeout(5_000L) {
                vm.uiSnapshotState.first { it.displayedGeneration == 0L }
            }

            // Cancelled import
            val cancelSession = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            withTimeout(5_000L) {
                vm.uiSnapshotState.first { it.isImportInProgress }
            }
            coordinator.endImportAfterFailureOrCancellation(cancelSession)
            val afterCancel = withTimeout(5_000L) {
                vm.uiSnapshotState.first {
                    !it.isImportInProgress && it.snapshotState is VersionedSnapshotState.Ready
                }
            }
            assertEquals(0L, afterCancel.displayedGeneration)
            assertEquals("Base Student", afterCancel.snapshot?.userProfile?.displayName)

            // Failed import during ACTIVE SQLite transaction
            val failSession = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            withTimeout(5_000L) {
                vm.uiSnapshotState.first { it.isImportInProgress }
            }
            runCatching {
                withContext(Dispatchers.IO) {
                    coordinator.activateImportAndRunTransaction(db, failSession) {
                        db.clearAllTables()
                        throw IllegalStateException("Simulated import failure")
                    }
                }
            }
            val afterFailure = withTimeout(5_000L) {
                vm.uiSnapshotState.first {
                    !it.isImportInProgress && it.snapshotState is VersionedSnapshotState.Ready
                }
            }
            assertEquals(0L, afterFailure.displayedGeneration)
            assertEquals("Base Student", afterFailure.snapshot?.userProfile?.displayName)

            // Post-failure strict mutation succeeds and propagates cleanly
            vm.createTask(
                subjectId = "physics",
                title = "PostFailureTask",
                description = "",
                taskType = "PRACTICE",
                priority = "MEDIUM",
                scheduledDate = today,
                scheduledStartTime = "14:00",
                estimatedMinutes = 30,
                expectedGeneration = 0L
            )
            val updatedUi = withTimeout(5_000L) {
                vm.uiSnapshotState.first { state ->
                    state.allTasks.any { it.title == "PostFailureTask" }
                }
            }
            assertEquals(0L, updatedUi.displayedGeneration)
            assertEquals(2, updatedUi.allTasks.size)
        } finally {
            collectJob.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 7. Every strict UI action rejects stale generations.
    // 8. Every strict UI action rejects import suppression.
    @Test
    fun allFifteenStrictUiActions_rejectStaleGenerationAndImportSuppressionWithoutMutatingDbOrState() = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now().toString()
        seedDataset(db, tag = "Gen0", today = today)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val ioDispatcher = CountingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)

        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val (vm, store) = createViewModel(repository)
        val collectJob = launch { vm.uiSnapshotState.collect {} }

        try {
            withTimeout(5_000L) {
                while (vm.uiSnapshotState.value.displayedGeneration != 0L) {
                    mainDispatcher.scheduler.runCurrent()
                    kotlinx.coroutines.yield()
                }
            }

            // Advance DB to generation 1L
            replaceDatasetDuringImport(db, coordinator, tag = "Gen1", today = today, extraBacklogs = 2)
            withTimeout(5_000L) {
                while (vm.uiSnapshotState.value.displayedGeneration != 1L) {
                    mainDispatcher.scheduler.runCurrent()
                    kotlinx.coroutines.yield()
                }
            }

            val gen1Snapshot = vm.uiSnapshotState.value.snapshot!!
            val gen1Task = gen1Snapshot.tasks.single()
            val gen1Chapter = gen1Snapshot.chapters.single()
            val gen1Backlog = gen1Snapshot.backlogs.first()
            val dispatchesBeforeStale = ioDispatcher.dispatchCount.get()

            fun assertAllRejected(expectedRejection: MutationResult.Rejected, passedGeneration: Long) {
                val actions: List<Pair<String, () -> Unit>> = listOf(
                    "saveOnboarding" to {
                        vm.saveOnboarding("Hacker", "11th", "PCB", listOf("NEET"), 2028, 8f, "X", passedGeneration)
                    },
                    "updateProfileSettings" to {
                        vm.updateProfileSettings("Hacker", "X", 8f, passedGeneration)
                    },
                    "resetOnboarding" to {
                        vm.resetOnboarding(passedGeneration)
                    },
                    "createTask" to {
                        vm.createTask("physics", "StaleTask", "", "PRACTICE", "HIGH", today, "11:00", 30, passedGeneration)
                    },
                    "toggleTask" to {
                        vm.toggleTask(gen1Task.id, passedGeneration)
                    },
                    "deleteTask" to {
                        vm.deleteTask(gen1Task.id, passedGeneration)
                    },
                    "addBacklog" to {
                        vm.addBacklog("physics", "Electrostatics", "Gauss Law", "CRITICAL", "HARD", 2f, "MISSED_DEADLINE", passedGeneration)
                    },
                    "markBacklogCleared" to {
                        vm.markBacklogCleared(gen1Backlog.id, passedGeneration)
                    },
                    "setChapterConfidence" to {
                        vm.setChapterConfidence(gen1Chapter.id, 5, passedGeneration)
                    },
                    "advanceChapterStatus" to {
                        vm.advanceChapterStatus(gen1Chapter.id, passedGeneration)
                    },
                    "sendChatMessage" to {
                        vm.sendChatMessage("Stale question", passedGeneration)
                    },
                    "clearChat" to {
                        vm.clearChat(passedGeneration)
                    },
                    "openCreateTaskDialog" to {
                        vm.openCreateTaskDialog(expectedGeneration = passedGeneration, date = today)
                    },
                    "openEditTaskDialog" to {
                        vm.openEditTaskDialog(gen1Task, passedGeneration)
                    },
                    "generateBacklogRecoveryPlan" to {
                        vm.generateBacklogRecoveryPlan(passedGeneration)
                    },
                    "startPomodoroForTask" to {
                        vm.startPomodoroForTask(gen1Task, expectedGeneration = passedGeneration, durationMinutes = 25)
                    }
                )
                assertEquals(16, actions.size)
                actions.forEach { (name, invokeAction) ->
                    invokeAction()
                    mainDispatcher.scheduler.runCurrent()
                    assertEquals(
                        "Action '$name' did not record expected rejection",
                        expectedRejection,
                        vm.lastMutationRejection.value
                    )
                    assertNull("Action '$name' must not open taskDialogState", vm.taskDialogState.value)
                    assertFalse("Action '$name' must not start Pomodoro", vm.hasActivePomodoroSession.value)
                    assertNull("Action '$name' must not set recovery plan", vm.generatedRecoveryPlan.value)
                    assertFalse("Action '$name' must not leave AI loading true", vm.isAiLoading.value)
                }
            }

            // Part A: All 15 strict UI actions reject stale generation 0L when DB is at 1L
            assertAllRejected(MutationResult.Rejected.StaleGeneration(expected = 0L, actual = 1L), passedGeneration = 0L)
            assertEquals(dispatchesBeforeStale, ioDispatcher.dispatchCount.get())

            // Verify gen=1 DB state remained untouched across all 7 tables
            assertEquals("Gen1 Student", db.userProfileDao().getProfile()?.displayName)
            assertEquals(true, db.userProfileDao().getProfile()?.onboardingCompleted)
            assertEquals(listOf(gen1Task), db.taskDao().getAllTasksSync())
            assertEquals(2, db.backlogDao().getAllBacklogsSync().size)
            assertTrue(db.backlogDao().getAllBacklogsSync().none { it.status == "CLEARED" })
            assertEquals("THEORY_IN_PROGRESS", db.chapterDao().getAllChaptersSync().single().status)
            assertEquals(listOf("Gen1 question"), db.chatDao().getAllMessagesSync().map { it.content })

            // Part B: All 15 strict UI actions reject ImportInProgress during PENDING import
            val session = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            mainDispatcher.scheduler.runCurrent()
            val dispatchesBeforeImport = ioDispatcher.dispatchCount.get()

            assertAllRejected(MutationResult.Rejected.ImportInProgress(ImportPhase.PENDING), passedGeneration = 1L)
            assertEquals(dispatchesBeforeImport, ioDispatcher.dispatchCount.get())

            coordinator.endImportAfterFailureOrCancellation(session)
        } finally {
            collectJob.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 9. Missing displayed generation cannot initiate a strict UI action.
    @Test
    fun missingDisplayedGeneration_cannotInitiateStrictActionOrOpenDialog() = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now().toString()
        seedDataset(db, tag = "Cold", today = today)
        val ioDispatcher = CountingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)

        val (vm, store) = createViewModel(repository)
        try {
            // Part A: While ViewModel is Loading (no displayed generation yet), strict actions do not mutate or open dialogs
            assertEquals(VersionedSnapshotState.Loading, vm.uiSnapshotState.value.snapshotState)
            assertNull(vm.uiSnapshotState.value.displayedGeneration)

            val dbTask = db.taskDao().getAllTasksSync().single()
            var callbackExecuted = false
            val dispatched = dispatchWithDisplayedGeneration(vm.uiSnapshotState.value.displayedGeneration) { gen ->
                callbackExecuted = true
                vm.openCreateTaskDialog(expectedGeneration = gen, date = today)
            }
            assertFalse(dispatched)
            assertFalse(callbackExecuted)

            // Even if called directly during Loading, strict methods never manufacture a generation or launch writes
            vm.openCreateTaskDialog(expectedGeneration = 0L, date = today)
            vm.startPomodoroForTask(dbTask, expectedGeneration = 0L, durationMinutes = 25)
            vm.toggleTask(dbTask.id, expectedGeneration = 0L)
            mainDispatcher.scheduler.runCurrent()
            assertNull(vm.taskDialogState.value)
            assertFalse(vm.hasActivePomodoroSession.value)
            assertEquals(0, ioDispatcher.dispatchCount.get())

            // Part B: Even when ViewModel has Ready(0L), null displayedGeneration cannot fall back to current generation
            val collectJob = launch { vm.uiSnapshotState.collect {} }
            try {
                withTimeout(5_000L) {
                    while (vm.uiSnapshotState.value.displayedGeneration != 0L) {
                        mainDispatcher.scheduler.runCurrent()
                        kotlinx.coroutines.yield()
                    }
                }
                val dispatchesWhileReady = ioDispatcher.dispatchCount.get()
                var strictInvoked = false
                val dispatchedNull = dispatchWithDisplayedGeneration(null) { gen ->
                    strictInvoked = true
                    vm.toggleTask(dbTask.id, expectedGeneration = gen)
                }
                assertFalse(dispatchedNull)
                assertFalse(strictInvoked)
                assertEquals(dispatchesWhileReady, ioDispatcher.dispatchCount.get())
                assertEquals("PENDING", db.taskDao().getTaskById(dbTask.id)?.status)
            } finally {
                collectJob.cancelAndJoin()
            }
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 10. Stale deletion does not delete the task.
    // 11. Stale deletion does not detach the active Pomodoro task.
    // 12. Stale deletion preserves the active Pomodoro session.
    @Test
    fun staleGenerationDeleteTask_rejectsBeforeDetachingActivePomodoroAndPreservesDbAndSession() = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now().toString()
        val activeTaskId = seedDataset(db, tag = "Pomo", today = today, loggedMinutes = 0)
        val activeTask = db.taskDao().getTaskById(activeTaskId)!!
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val ioDispatcher = CountingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)

        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val (vm, store) = createViewModel(
            repository = repository,
            pomodoroClock = PomodoroClock { mainDispatcher.scheduler.currentTime }
        )
        val collectJob = launch { vm.uiSnapshotState.collect {} }

        try {
            withTimeout(5_000L) {
                while (vm.uiSnapshotState.value.displayedGeneration != 0L) {
                    mainDispatcher.scheduler.runCurrent()
                    kotlinx.coroutines.yield()
                }
            }

            // Start Pomodoro at generation 0L and advance 1 minute
            vm.startPomodoroForTask(activeTask, expectedGeneration = 0L, durationMinutes = 25)
            mainDispatcher.scheduler.advanceTimeBy(60_000L)
            mainDispatcher.scheduler.runCurrent()

            assertTrue(vm.hasActivePomodoroSession.value)
            assertTrue(vm.isPomodoroRunning.value)
            assertEquals(activeTaskId, vm.activePomodoroTask.value?.id)
            assertEquals("physics", vm.activePomodoroSubjectId.value)
            assertEquals(25 * 60, vm.pomodoroTotalSeconds.value)
            assertEquals(24 * 60, vm.pomodoroRemainingSeconds.value)

            // Import advances coordinator generation 0L -> 1L while keeping activeTaskId in DB
            val session = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            coordinator.activateImportAndRunTransaction(db, session) {
                // Keep task row intact in gen=1L so any accidental deletion would be observable in Room
            }
            withTimeout(5_000L) {
                while (vm.uiSnapshotState.value.displayedGeneration != 1L) {
                    mainDispatcher.scheduler.runCurrent()
                    kotlinx.coroutines.yield()
                }
            }

            val dispatchesBeforeDelete = ioDispatcher.dispatchCount.get()

            // Simulate user click on stale gen=0L delete button
            vm.deleteTask(activeTask.id, expectedGeneration = 0L)
            mainDispatcher.scheduler.runCurrent()

            // Verify zero IO write dispatch, task still in DB, active task still attached, session unchanged, rejection recorded
            assertEquals(dispatchesBeforeDelete, ioDispatcher.dispatchCount.get())
            assertNotNull("Stale delete must keep task in Room", db.taskDao().getTaskById(activeTaskId))
            assertEquals(activeTaskId, vm.activePomodoroTask.value?.id)
            assertEquals("physics", vm.activePomodoroSubjectId.value)
            assertTrue(vm.hasActivePomodoroSession.value)
            assertTrue(vm.isPomodoroRunning.value)
            assertEquals(25 * 60, vm.pomodoroTotalSeconds.value)
            assertEquals(24 * 60, vm.pomodoroRemainingSeconds.value)
            assertEquals(
                MutationResult.Rejected.StaleGeneration(expected = 0L, actual = 1L),
                vm.lastMutationRejection.value
            )

            // Companion check: PENDING import also rejects before detaching active Pomodoro task
            val pendingSession = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            mainDispatcher.scheduler.runCurrent()
            vm.deleteTask(activeTask.id, expectedGeneration = 1L)
            mainDispatcher.scheduler.runCurrent()

            assertNotNull(db.taskDao().getTaskById(activeTaskId))
            assertEquals(activeTaskId, vm.activePomodoroTask.value?.id)
            assertTrue(vm.hasActivePomodoroSession.value)
            assertEquals(
                MutationResult.Rejected.ImportInProgress(ImportPhase.PENDING),
                vm.lastMutationRejection.value
            )

            coordinator.endImportAfterFailureOrCancellation(pendingSession)
            vm.dismissPomodoro()
        } finally {
            collectJob.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 13. Pomodoro start rejects stale and import-suppressed generations.
    // 14. Pomodoro cached study-log calculations work without collecting legacy studyLogs.
    @Test
    fun pomodoroStrictStart_rejectsStaleAndImportAndComputesCachedDurationWithoutCollectingLegacyStudyLogs() = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now().toString()
        val taskId = seedDataset(
            db,
            tag = "Duration",
            today = today,
            taskMinutesEstimated = 60,
            loggedMinutes = 25
        )
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val ioDispatcher = CountingIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)

        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val (vm, store) = createViewModel(repository)
        // Only collect uiSnapshotState — intentionally NEVER collect legacy vm.studyLogs!
        val collectJob = launch { vm.uiSnapshotState.collect {} }

        try {
            withTimeout(5_000L) {
                while (vm.uiSnapshotState.value.displayedGeneration != 0L) {
                    mainDispatcher.scheduler.runCurrent()
                    kotlinx.coroutines.yield()
                }
            }
            assertTrue("Legacy studyLogs StateFlow stays uncollected", vm.studyLogs.value.isEmpty())

            val task = vm.uiSnapshotState.value.allTasks.single { it.id == taskId }
            val dispatchesBeforeStart = ioDispatcher.dispatchCount.get()

            // Start Pomodoro strictly with displayedGeneration = 0L: computes 60 - 25 = 35m from atomic snapshot synchronously!
            vm.startPomodoroForTask(task, expectedGeneration = 0L)
            assertTrue(vm.hasActivePomodoroSession.value)
            assertEquals(35 * 60, vm.pomodoroTotalSeconds.value)
            assertEquals(35 * 60, vm.pomodoroRemainingSeconds.value)
            mainDispatcher.scheduler.runCurrent()
            // No cold DB query needed because atomic snapshot already loaded studyLogs
            assertEquals(dispatchesBeforeStart, ioDispatcher.dispatchCount.get())
            vm.dismissPomodoro()

            // Reject during PENDING import
            val pendingSession = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            mainDispatcher.scheduler.runCurrent()
            vm.startPomodoroForTask(task, expectedGeneration = 0L)
            assertFalse(vm.hasActivePomodoroSession.value)
            assertEquals(MutationResult.Rejected.ImportInProgress(ImportPhase.PENDING), vm.lastMutationRejection.value)
            coordinator.endImportAfterFailureOrCancellation(pendingSession)

            // Advance generation 0L -> 1L and verify stale start (expectedGeneration = 0L) rejects
            replaceDatasetDuringImport(db, coordinator, tag = "Gen1", today = today)
            withTimeout(5_000L) {
                while (vm.uiSnapshotState.value.displayedGeneration != 1L) {
                    mainDispatcher.scheduler.runCurrent()
                    kotlinx.coroutines.yield()
                }
            }

            vm.startPomodoroForTask(task, expectedGeneration = 0L)
            assertFalse(vm.hasActivePomodoroSession.value)
            assertEquals(MutationResult.Rejected.StaleGeneration(expected = 0L, actual = 1L), vm.lastMutationRejection.value)
        } finally {
            collectJob.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 15. Observer count remains exactly one under the verified collection combinations.
    // 16. Observer cleanup occurs after collectors stop and ViewModel teardown.
    @Test
    fun invalidationObserverCount_isExactlyOneAcrossCollectionsAndCleansUpOnTimeoutAndTeardown() = runBlocking {
        val db = createDatabase()
        seedDataset(db, tag = "Obs")
        val repository = StudyRepository(db)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)

        try {
            assertEquals(0, countRegisteredInvalidationObservers(db))

            // Case A: Only uiSnapshotState collected -> 1 observer; virtual 5000ms expiration -> 0 observers (no 10s chaining)
            val (vm1, store1) = createViewModel(repository)
            val uiJob = launch { vm1.uiSnapshotState.collect {} }
            withTimeout(5_000L) {
                while (vm1.uiSnapshotState.value.displayedGeneration != 0L) {
                    mainDispatcher.scheduler.runCurrent()
                    kotlinx.coroutines.yield()
                }
            }
            assertEquals(1, countRegisteredInvalidationObservers(db))

            uiJob.cancelAndJoin()
            // Still alive just before 5000ms WhileSubscribed grace window expires
            mainDispatcher.scheduler.advanceTimeBy(4_900L)
            mainDispatcher.scheduler.runCurrent()
            assertEquals(1, countRegisteredInvalidationObservers(db))

            // Drops to 0 immediately once the single 5000ms upstream timeout finishes (proving uiSnapshotState uses stopTimeoutMillis = 0L)
            mainDispatcher.scheduler.advanceTimeBy(200L)
            mainDispatcher.scheduler.runCurrent()
            withTimeout(5_000L) {
                while (countRegisteredInvalidationObservers(db) != 0) {
                    kotlinx.coroutines.yield()
                }
            }
            assertEquals(0, countRegisteredInvalidationObservers(db))
            store1.clear()

            // Case B: uiSnapshotState + ALL 10 legacy compatibility StateFlows collected together -> still ONLY 1 observer
            val (vm2, store2) = createViewModel(repository)
            val allJobs = listOf(
                launch { vm2.uiSnapshotState.collect {} },
                launch { vm2.userProfile.collect {} },
                launch { vm2.subjects.collect {} },
                launch { vm2.chapters.collect {} },
                launch { vm2.tasksForToday.collect {} },
                launch { vm2.studyLogsForToday.collect {} },
                launch { vm2.tasksForSelectedDate.collect {} },
                launch { vm2.allTasks.collect {} },
                launch { vm2.backlogs.collect {} },
                launch { vm2.studyLogs.collect {} },
                launch { vm2.chatMessages.collect {} }
            )
            withTimeout(5_000L) {
                while (vm2.uiSnapshotState.value.displayedGeneration != 0L) {
                    mainDispatcher.scheduler.runCurrent()
                    kotlinx.coroutines.yield()
                }
            }
            assertEquals(1, countRegisteredInvalidationObservers(db))

            allJobs.forEach { it.cancelAndJoin() }
            store2.clear()
            withTimeout(5_000L) {
                while (countRegisteredInvalidationObservers(db) != 0) {
                    kotlinx.coroutines.yield()
                }
            }
            assertEquals(0, countRegisteredInvalidationObservers(db))
        } finally {
            Dispatchers.resetMain()
        }
    }

    // 17. MainActivity retains its loading screen behavior and does not flash loading during an import when a valid snapshot exists.
    @Test
    fun mainActivity_retainsLoadingGateInitiallyAndNeverFlashesLoadingDuringPendingOrActiveImport() {
        val db = createDatabase()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val repository = StudyRepository(db)
        val (vm, store) = createViewModel(repository)

        try {
            // Hold a PENDING import before seeding so initial state stays without a profile and renders loading gate
            val initialSession = runBlocking {
                (coordinator.beginImport() as ImportBeginResult.Acquired).session
            }

            composeTestRule.setContent {
                MyApplicationTheme {
                    SmartStudyApp(viewModel = vm)
                }
            }

            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("loading_profile_indicator")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("loading_profile_indicator").assertIsDisplayed()

            // Cancel initial hold & seed Alice (gen=0L) -> Dashboard renders with Alice & 1 observer
            val today = LocalDate.now().toString()
            runBlocking {
                coordinator.endImportAfterFailureOrCancellation(initialSession)
                seedDataset(db, tag = "Alice", today = today, extraBacklogs = 1)
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("dashboard_screen")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(1, countRegisteredInvalidationObservers(db))
            composeTestRule.onAllNodesWithTag("loading_profile_indicator").assertCountEquals(0)
            composeTestRule.onNodeWithText("Namaste, Alice Student", substring = true).assertIsDisplayed()

            // Begin PENDING import -> loading indicator MUST NOT flash; Alice stays rendered
            val importSession = runBlocking {
                (coordinator.beginImport() as ImportBeginResult.Acquired).session
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.uiSnapshotState.value.isImportInProgress
            }
            composeTestRule.waitForIdle()
            composeTestRule.onAllNodesWithTag("loading_profile_indicator").assertCountEquals(0)
            composeTestRule.onNodeWithTag("dashboard_screen").assertIsDisplayed()
            composeTestRule.onNodeWithText("Namaste, Alice Student", substring = true).assertIsDisplayed()

            // ACTIVE import mid-transaction replacing tables with Bob -> STILL no loading flash & STILL Alice
            val insideActive = CompletableDeferred<Unit>()
            val releaseActive = CompletableDeferred<Unit>()
            val importJob = runBlocking {
                val job = kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                    coordinator.activateImportAndRunTransaction(db, importSession) {
                        db.clearAllTables()
                        seedDataset(db, tag = "Bob", today = today, extraBacklogs = 2)
                        insideActive.complete(Unit)
                        releaseActive.await()
                    }
                }
                insideActive.await()
                job
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.uiSnapshotState.value.snapshotState ==
                    VersionedSnapshotState.SuppressedImportInProgress(ImportPhase.ACTIVE)
            }
            composeTestRule.waitForIdle()
            composeTestRule.onAllNodesWithTag("loading_profile_indicator").assertCountEquals(0)
            composeTestRule.onNodeWithText("Namaste, Alice Student", substring = true).assertIsDisplayed()
            composeTestRule.onAllNodesWithText("Namaste, Bob Student", substring = true).assertCountEquals(0)

            // Commit ACTIVE import -> Bob renders atomically without loading flash
            releaseActive.complete(Unit)
            runBlocking { importJob.join() }

            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithText("Namaste, Bob Student", substring = true)
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onAllNodesWithTag("loading_profile_indicator").assertCountEquals(0)
            composeTestRule.onNodeWithText("Namaste, Bob Student", substring = true).assertIsDisplayed()
        } finally {
            store.clear()
        }
    }

    // 18. MainActivity callbacks propagate the displayed generation (stale rendered callback rejects when DB moves ahead).
    @Test
    fun mainActivity_callbacksPropagateDisplayedGenerationAndRejectStaleFrameClickBeforeRecomposition() {
        val db = createDatabase()
        val today = LocalDate.now().toString()
        val aliceTaskId = runBlocking {
            seedDataset(db, tag = "Alice", today = today, loggedMinutes = 0)
        }
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val repository = StudyRepository(db)
        val (vm, store) = createViewModel(repository)

        try {
            composeTestRule.setContent {
                MyApplicationTheme {
                    SmartStudyApp(viewModel = vm)
                }
            }

            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("dashboard_screen")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("dashboard_screen")
                .performScrollToNode(hasTestTag("task_checkbox_$aliceTaskId"))

            // Capture the exact onClick semantics action bound in the gen=0L rendered Compose tree
            val staleToggleAction = composeTestRule.onNodeWithTag("task_checkbox_$aliceTaskId")
                .fetchSemanticsNode()
                .config[SemanticsActions.OnClick]
                .action!!

            // Pause Compose frame auto-advance, commit import 0L -> 1L so ViewModel reaches Ready(1L),
            // and invoke the stale gen=0L UI callback BEFORE Compose recomposes the gen=1L frame.
            composeTestRule.mainClock.autoAdvance = false
            runBlocking {
                replaceDatasetDuringImport(db, coordinator, tag = "Bob", today = today)
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                val state = vm.versionedSnapshotState.value
                state is VersionedSnapshotState.Ready && state.snapshot.generation == 1L
            }

            composeTestRule.runOnUiThread {
                staleToggleAction.invoke()
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle()

            // MainActivity's gen=0L callback passed expectedGeneration=0L and was cleanly rejected as StaleGeneration(0L, 1L)
            assertEquals(
                MutationResult.Rejected.StaleGeneration(expected = 0L, actual = 1L),
                vm.lastMutationRejection.value
            )
            val bobTask = runBlocking { db.taskDao().getAllTasksSync().single() }
            assertEquals("PENDING", bobTask.status)

            // Also verify PENDING import rejection through rendered UI Pomodoro & Backlog callbacks
            composeTestRule.mainClock.autoAdvance = true
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.uiSnapshotState.value.snapshot?.userProfile?.displayName == "Bob Student"
            }
            composeTestRule.waitForIdle()

            val pendingSession = runBlocking {
                (coordinator.beginImport() as ImportBeginResult.Acquired).session
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.uiSnapshotState.value.isImportInProgress
            }

            composeTestRule.onNodeWithTag("dashboard_screen")
                .performScrollToNode(hasTestTag("start_pomodoro_next_up_button"))
            composeTestRule.onNodeWithTag("start_pomodoro_next_up_button").performClick()
            composeTestRule.runOnIdle {
                assertFalse(vm.hasActivePomodoroSession.value)
                assertEquals(
                    MutationResult.Rejected.ImportInProgress(ImportPhase.PENDING),
                    vm.lastMutationRejection.value
                )
            }
            composeTestRule.onAllNodesWithTag("pomodoro_dialog").assertCountEquals(0)

            runBlocking { coordinator.endImportAfterFailureOrCancellation(pendingSession) }
        } finally {
            store.clear()
        }
    }

    // 19. Successful UI actions continue to work.
    // 20. Existing navigation, Dashboard, Planner, Tasks, Subjects, Backlog and AI Mentor functionality remains intact.
    @Test
    fun mainActivity_navigationOnboardingAndSuccessfulUiActionsWorkAcrossAllScreens() {
        val db = createDatabase()
        val today = LocalDate.now().toString()
        val initialTaskId = runBlocking {
            seedDataset(
                db = db,
                tag = "Aryan",
                onboardingCompleted = false,
                today = today,
                taskMinutesEstimated = 60,
                loggedMinutes = 25,
                extraBacklogs = 1
            )
        }
        val repository = StudyRepository(
            database = db,
            aiResponseProvider = { Result.success("Deterministic academic explanation") }
        )
        val (vm, store) = createViewModel(repository)

        try {
            composeTestRule.setContent {
                MyApplicationTheme {
                    SmartStudyApp(viewModel = vm)
                }
            }

            // Onboarding flow -> complete with displayedGeneration=0L
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("onboarding_screen")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("name_input").performTextReplacement("Aryan Updated")
            composeTestRule.onNodeWithTag("launch_command_center_button")
                .performScrollTo()
                .performClick()

            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("dashboard_screen")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithText("Namaste, Aryan Updated", substring = true).assertIsDisplayed()

            // Dashboard: start Pomodoro using cached 35:00 remaining (60 - 25), verify dialog opens, then dismiss
            composeTestRule.onNodeWithTag("dashboard_screen")
                .performScrollToNode(hasTestTag("start_pomodoro_next_up_button"))
            composeTestRule.onNodeWithTag("start_pomodoro_next_up_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("pomodoro_dialog")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("pomodoro_dialog").assertIsDisplayed()
            assertEquals(35 * 60, vm.pomodoroTotalSeconds.value)
            composeTestRule.onAllNodesWithText("35:00")[0].assertIsDisplayed()
            composeTestRule.onNodeWithTag("pomodoro_dismiss_session_button")
                .performScrollTo()
                .performClick()
            composeTestRule.waitForIdle()
            assertFalse(vm.hasActivePomodoroSession.value)

            // Dashboard: toggle task completion
            composeTestRule.onNodeWithTag("dashboard_screen")
                .performScrollToNode(hasTestTag("task_checkbox_$initialTaskId"))
            composeTestRule.onNodeWithTag("task_checkbox_$initialTaskId").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.uiSnapshotState.value.allTasks.firstOrNull { it.id == initialTaskId }?.status == "COMPLETED"
            }

            // Planner: open Create Task Dialog and save a new task
            composeTestRule.onNodeWithTag("nav_planner").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("planner_screen")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("add_task_fab").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("create_task_dialog")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("new_task_title_input").performTextReplacement("Planner Atomic Task")
            composeTestRule.onNodeWithTag("save_new_task_button")
                .performScrollTo()
                .performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.uiSnapshotState.value.allTasks.any { it.title == "Planner Atomic Task" }
            }

            // Tasks tab: renders tasks atomically
            val plannerTask = vm.uiSnapshotState.value.allTasks.single { it.title == "Planner Atomic Task" }
            composeTestRule.onNodeWithTag("nav_tasks").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("tasks_screen")
                    .fetchSemanticsNodes().isNotEmpty() &&
                    (composeTestRule.onAllNodesWithTag("task_card_${plannerTask.id}").fetchSemanticsNodes().isNotEmpty() ||
                        composeTestRule.onAllNodesWithTag("task_card_$initialTaskId").fetchSemanticsNodes().isNotEmpty())
            }
            if (composeTestRule.onAllNodesWithTag("task_card_${plannerTask.id}").fetchSemanticsNodes().isEmpty()) {
                composeTestRule.onNode(
                    SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and
                        hasAnyAncestor(hasTestTag("tasks_screen"))
                ).performScrollToNode(hasTestTag("task_card_${plannerTask.id}"))
            }
            composeTestRule.onNodeWithTag("task_card_${plannerTask.id}").assertIsDisplayed()
            composeTestRule.onNodeWithText("Planner Atomic Task").assertIsDisplayed()

            // Backlogs tab: clear backlog & verify badge count updates cleanly
            composeTestRule.onNodeWithTag("nav_backlogs").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("backlog_screen")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            val backlogListNode = composeTestRule.onNode(
                SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and
                    hasAnyAncestor(hasTestTag("backlog_screen"))
            )
            backlogListNode.performScrollToNode(hasTestTag("clear_backlog_button_bl_Aryan_1"))
            backlogListNode.performTouchInput { swipeUp() }
            composeTestRule.onNodeWithTag("clear_backlog_button_bl_Aryan_1").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.uiSnapshotState.value.activeBacklogsCount == 0
            }

            // AI Mentor tab: fails closed truthfully, preserves existing chat history, disables sending, allows clearing chat
            composeTestRule.onNodeWithTag("nav_ai_mentor").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("ai_mentor_screen")
                    .fetchSemanticsNodes().isNotEmpty() &&
                    composeTestRule.onAllNodesWithText("Aryan question")
                        .fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("ai_mentor_status_text").assertIsDisplayed()
            composeTestRule.onNodeWithTag("ai_mentor_unavailable_banner").assertIsDisplayed()
            composeTestRule.onNodeWithText(GeminiClient.UNAVAILABLE_MESSAGE).assertIsDisplayed()
            composeTestRule.onNodeWithText("Aryan question").assertIsDisplayed()
            composeTestRule.onNodeWithTag("chat_input_field").assertIsNotEnabled()
            composeTestRule.onNodeWithTag("send_chat_button").assertIsNotEnabled()
            composeTestRule.onNodeWithTag("clear_chat_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.uiSnapshotState.value.snapshot?.chatMessages?.isEmpty() == true
            }

            // Subjects, Analytics, Settings TopAppBar shortcuts
            composeTestRule.onNodeWithTag("topbar_subjects_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("subjects_screen")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("topbar_analytics_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("analytics_screen")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("topbar_settings_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("settings_screen")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("settings_screen")
                .performScrollToNode(hasTestTag("settings_ai_status_card"))
            composeTestRule.onNodeWithTag("settings_ai_status_badge").assertIsDisplayed()
            composeTestRule.onNodeWithText("UNAVAILABLE").assertIsDisplayed()
            composeTestRule.onNodeWithTag("settings_screen")
                .performScrollToNode(hasTestTag("settings_name_input"))
            composeTestRule.onNodeWithTag("settings_name_input").performTextReplacement("Aryan Final")
            composeTestRule.onNodeWithTag("settings_screen")
                .performScrollToNode(hasTestTag("save_profile_button"))
            composeTestRule.onNodeWithTag("save_profile_button")
                .performScrollTo()
                .assertIsDisplayed()
                .performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.uiSnapshotState.value.snapshot?.userProfile?.displayName == "Aryan Final"
            }
        } finally {
            store.clear()
        }
    }

    @Test
    fun aiMentorContainment_failClosedViewModelWithoutLeakingSecretsOrSwallowingCancellation() = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now().toString()
        seedDataset(db = db, tag = "Containment", today = today)
        val prodRepo = StudyRepository(db)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val (vm, store) = createViewModel(prodRepo)
        val collectJob = launch { vm.uiSnapshotState.collect {} }

        try {
            withTimeout(5_000L) {
                while (vm.uiSnapshotState.value.displayedGeneration != 0L) {
                    mainDispatcher.scheduler.runCurrent()
                    kotlinx.coroutines.yield()
                }
            }

            val initialMessages = db.chatDao().getAllMessagesSync()
            vm.sendChatMessage("Derive Carnot efficiency", expectedGeneration = 0L)
            withTimeout(5_000L) {
                while (vm.aiMentorError.value == null || vm.isAiLoading.value) {
                    mainDispatcher.scheduler.runCurrent()
                    kotlinx.coroutines.yield()
                }
            }

            assertFalse(vm.isAiLoading.value)
            assertEquals(GeminiClient.UNAVAILABLE_MESSAGE, vm.aiMentorError.value)
            assertEquals(initialMessages, db.chatDao().getAllMessagesSync())

            vm.dismissAiMentorError()
            assertNull(vm.aiMentorError.value)
        } finally {
            collectJob.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }

        // Verify cancellation inside suspended AI request does not produce an error or fake fallback
        val cancelDb = createDatabase()
        seedDataset(db = cancelDb, tag = "CancelAi", today = today)
        val enteredAi = CompletableDeferred<Unit>()
        val cancelRepo = StudyRepository(
            database = cancelDb,
            ioDispatcher = Dispatchers.IO,
            aiResponseProvider = {
                enteredAi.complete(Unit)
                kotlinx.coroutines.awaitCancellation()
            }
        )
        val cancelDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(cancelDispatcher)
        val (cancelVm, cancelStore) = createViewModel(cancelRepo)
        val cancelCollect = launch { cancelVm.uiSnapshotState.collect {} }
        try {
            withTimeout(5_000L) {
                while (cancelVm.uiSnapshotState.value.displayedGeneration != 0L) {
                    cancelDispatcher.scheduler.runCurrent()
                    kotlinx.coroutines.yield()
                }
            }
            cancelVm.sendChatMessage("Cancelled question", expectedGeneration = 0L)
            withTimeout(5_000L) {
                while (!enteredAi.isCompleted) {
                    cancelDispatcher.scheduler.runCurrent()
                    kotlinx.coroutines.yield()
                }
            }
            cancelStore.clear()
            cancelDispatcher.scheduler.runCurrent()
            assertNull(cancelVm.aiMentorError.value)
            assertFalse(cancelDb.chatDao().getAllMessagesSync().any { it.role == "model" })
        } finally {
            cancelCollect.cancelAndJoin()
            cancelStore.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aiMentorScreen_displaysTruthfulUnavailableBannerDisablesInputAndPreservesHistory() {
        var cleared = false
        composeTestRule.setContent {
            MyApplicationTheme {
                AiMentorScreen(
                    messages = listOf(
                        ChatMessageEntity(id = 1L, role = "model", content = "Saved historical mentor message")
                    ),
                    isAiLoading = false,
                    onSendMessage = {},
                    onClearChat = { cleared = true }
                )
            }
        }
        composeTestRule.onNodeWithTag("ai_mentor_status_text").assertIsDisplayed()
        composeTestRule.onNodeWithTag("ai_mentor_unavailable_banner").assertIsDisplayed()
        composeTestRule.onNodeWithText(GeminiClient.UNAVAILABLE_MESSAGE).assertIsDisplayed()
        composeTestRule.onNodeWithText("Saved historical mentor message").assertIsDisplayed()
        composeTestRule.onNodeWithTag("chat_input_field").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("send_chat_button").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("clear_chat_button").performClick()
        assertTrue(cleared)
    }

    @Test
    fun aiMentorScreen_rendersPendingErrorAndIndependentRecoveryControlsWithoutClearingInput() {
        var aiMentorError by mutableStateOf<String?>(null)
        var pendingPrompt by mutableStateOf<String?>("Explain Gauss Law")
        var failedPrompt by mutableStateOf<String?>(null)
        var isAiLoading by mutableStateOf(true)
        var dismissErrorCalls = 0
        var retryCalls = 0
        var discardCalls = 0

        composeTestRule.setContent {
            MyApplicationTheme {
                AiMentorScreen(
                    messages = emptyList(),
                    isAiLoading = isAiLoading,
                    aiMentorError = aiMentorError,
                    pendingChatPrompt = pendingPrompt,
                    failedChatPrompt = failedPrompt,
                    onSendMessage = {},
                    onRetryFailedMessage = { retryCalls++ },
                    onDismissError = {
                        dismissErrorCalls++
                        aiMentorError = null
                    },
                    onDismissFailedPrompt = {
                        discardCalls++
                        failedPrompt = null
                    },
                    onClearChat = {},
                    isAiAvailable = true
                )
            }
        }
        composeTestRule.waitForIdle()

        // 1. Pending prompt displayed once with loading indication and disabled submission
        composeTestRule.onNodeWithTag("ai_mentor_pending_prompt_card").assertIsDisplayed()
        composeTestRule.onAllNodesWithText("Explain Gauss Law").assertCountEquals(1)
        composeTestRule.onNodeWithTag("ai_mentor_loading_indicator").assertIsDisplayed()
        composeTestRule.onNodeWithTag("ai_mentor_send_blocked_notice").assertIsDisplayed()
        composeTestRule.onNodeWithTag("chat_input_field").performTextInput("Draft while pending")
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("chat_input_field").assertTextContains("Draft while pending")
        composeTestRule.onNodeWithTag("send_chat_button").assertIsNotEnabled()

        // 2. Failure state: error banner + failed recovery card appear; draft input is NOT cleared
        composeTestRule.runOnIdle {
            pendingPrompt = null
            isAiLoading = false
            aiMentorError = GeminiClient.UNAVAILABLE_MESSAGE
            failedPrompt = "Explain Gauss Law"
        }
        composeTestRule.waitForIdle()

        composeTestRule.onAllNodesWithTag("ai_mentor_pending_prompt_card").assertCountEquals(0)
        composeTestRule.onNodeWithTag("ai_mentor_error_banner").assertIsDisplayed()
        composeTestRule.onNodeWithText(GeminiClient.UNAVAILABLE_MESSAGE).assertIsDisplayed()
        composeTestRule.onNodeWithTag("ai_mentor_failed_prompt_card").assertIsDisplayed()
        composeTestRule.onAllNodesWithText("Explain Gauss Law").assertCountEquals(1)
        composeTestRule.onNodeWithTag("ai_mentor_retry_button").assertIsDisplayed().assertIsEnabled()
        composeTestRule.onNodeWithTag("ai_mentor_discard_button").assertIsDisplayed().assertIsEnabled()
        composeTestRule.onNodeWithTag("send_chat_button").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("chat_input_field").assertTextContains("Draft while pending")

        // 3. Dismissing error banner keeps Retry/Discard card visible, submission blocked, and draft intact
        composeTestRule.onNodeWithTag("ai_mentor_dismiss_error_button").performClick()
        composeTestRule.waitForIdle()

        assertEquals(1, dismissErrorCalls)
        composeTestRule.onAllNodesWithTag("ai_mentor_error_banner").assertCountEquals(0)
        composeTestRule.onNodeWithTag("ai_mentor_failed_prompt_card").assertIsDisplayed()
        composeTestRule.onNodeWithTag("ai_mentor_retry_button").assertIsDisplayed().assertIsEnabled()
        composeTestRule.onNodeWithTag("ai_mentor_discard_button").assertIsDisplayed().assertIsEnabled()
        composeTestRule.onNodeWithTag("ai_mentor_send_blocked_notice").assertIsDisplayed()
        composeTestRule.onNodeWithTag("send_chat_button").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("chat_input_field").assertTextContains("Draft while pending")

        // 4. Retry & Discard invoke their respective callbacks and clearing failed prompt re-enables send
        composeTestRule.onNodeWithTag("ai_mentor_retry_button").performClick()
        composeTestRule.waitForIdle()
        assertEquals(1, retryCalls)

        composeTestRule.onNodeWithTag("ai_mentor_discard_button").performClick()
        composeTestRule.waitForIdle()
        assertEquals(1, discardCalls)
        composeTestRule.onAllNodesWithTag("ai_mentor_failed_prompt_card").assertCountEquals(0)
        composeTestRule.onAllNodesWithTag("ai_mentor_send_blocked_notice").assertCountEquals(0)
        composeTestRule.onNodeWithTag("chat_input_field").assertTextContains("Draft while pending")
        composeTestRule.onNodeWithTag("send_chat_button").assertIsEnabled()
    }

    @Test
    fun aiMentorScreen_wiredToViewModelDrivesErrorDismissalRetryDiscardAndNonClearingInput() = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now().toString()
        seedDataset(db = db, tag = "WiredUi", today = today)

        val callCount = AtomicInteger(0)
        val firstAttemptFailed = CompletableDeferred<Unit>()
        val retryEntered = CompletableDeferred<Unit>()
        val releaseRetry = CompletableDeferred<Result<String>>()
        val repo = StudyRepository(
            database = db,
            ioDispatcher = Dispatchers.IO,
            aiResponseProvider = { prompt ->
                when (callCount.incrementAndGet()) {
                    1 -> {
                        firstAttemptFailed.complete(Unit)
                        Result.failure(AiMentorUnavailableException())
                    }
                    2 -> {
                        retryEntered.complete(Unit)
                        releaseRetry.await()
                    }
                    else -> Result.failure(AiMentorUnavailableException())
                }
            }
        )
        val (vm, store) = createViewModel(repo)

        try {
            composeTestRule.setContent {
                val uiState by vm.uiSnapshotState.collectAsStateWithLifecycle()
                val isAiLoading by vm.isAiLoading.collectAsStateWithLifecycle()
                val aiMentorError by vm.aiMentorError.collectAsStateWithLifecycle()
                val pendingChatPrompt by vm.pendingChatPrompt.collectAsStateWithLifecycle()
                val failedChatPrompt by vm.failedChatPrompt.collectAsStateWithLifecycle()
                val displayedGeneration = uiState.displayedGeneration
                val messages = uiState.snapshot?.chatMessages.orEmpty()

                MyApplicationTheme {
                    AiMentorScreen(
                        messages = messages,
                        isAiLoading = isAiLoading,
                        aiMentorError = aiMentorError,
                        pendingChatPrompt = pendingChatPrompt,
                        failedChatPrompt = failedChatPrompt,
                        onSendMessage = { text ->
                            dispatchWithDisplayedGeneration(displayedGeneration) { gen ->
                                vm.sendChatMessage(text, expectedGeneration = gen)
                            }
                        },
                        onRetryFailedMessage = {
                            dispatchWithDisplayedGeneration(displayedGeneration) { gen ->
                                vm.retryFailedChatMessage(expectedGeneration = gen)
                            }
                        },
                        onDismissError = { vm.dismissAiMentorError() },
                        onDismissFailedPrompt = { vm.dismissFailedChatPrompt() },
                        onClearChat = {
                            dispatchWithDisplayedGeneration(displayedGeneration) { gen ->
                                vm.clearChat(expectedGeneration = gen)
                            }
                        },
                        isAiAvailable = true
                    )
                }
            }

            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.uiSnapshotState.value.displayedGeneration == 0L
            }

            // Send initial message from UI -> fails with AiMentorUnavailableException
            composeTestRule.onNodeWithTag("chat_input_field").performTextInput("Derive Bohr radius")
            composeTestRule.onNodeWithTag("send_chat_button").performClick()

            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                firstAttemptFailed.isCompleted &&
                    !vm.isAiLoading.value &&
                    vm.aiMentorError.value != null &&
                    vm.failedChatPrompt.value == "Derive Bohr radius"
            }
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("ai_mentor_error_banner").assertIsDisplayed()
            composeTestRule.onNodeWithTag("ai_mentor_failed_prompt_card").assertIsDisplayed()

            // Type next draft while failed card is present -> send disabled, draft kept
            composeTestRule.onNodeWithTag("chat_input_field").performTextInput("Next question draft")
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("send_chat_button").assertIsNotEnabled()
            composeTestRule.onNodeWithTag("chat_input_field").assertTextContains("Next question draft")

            // Dismiss error banner -> banner disappears, failed recovery card stays, send remains disabled
            composeTestRule.onNodeWithTag("ai_mentor_dismiss_error_button").performClick()
            composeTestRule.waitForIdle()
            assertNull(vm.aiMentorError.value)
            assertEquals("Derive Bohr radius", vm.failedChatPrompt.value)
            composeTestRule.onAllNodesWithTag("ai_mentor_error_banner").assertCountEquals(0)
            composeTestRule.onNodeWithTag("ai_mentor_failed_prompt_card").assertIsDisplayed()
            composeTestRule.onNodeWithTag("send_chat_button").assertIsNotEnabled()

            // Tap Retry -> transitions to pending prompt bubble, preserves draft input, commits on completion
            composeTestRule.onNodeWithTag("ai_mentor_retry_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                retryEntered.isCompleted && vm.pendingChatPrompt.value == "Derive Bohr radius"
            }
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("ai_mentor_pending_prompt_card").assertIsDisplayed()
            composeTestRule.onNodeWithTag("send_chat_button").assertIsNotEnabled()
            composeTestRule.onNodeWithTag("chat_input_field").assertTextContains("Next question draft")

            releaseRetry.complete(Result.success("r_n = 0.529 * n^2 / Z Angstrom"))
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                !vm.isAiLoading.value &&
                    vm.pendingChatPrompt.value == null &&
                    vm.uiSnapshotState.value.snapshot?.chatMessages?.any {
                        it.content == "r_n = 0.529 * n^2 / Z Angstrom"
                    } == true
            }
            composeTestRule.waitForIdle()

            // Draft in composer is now submittable again; submit it -> fails (#3), then Discard clears failed state
            composeTestRule.onNodeWithTag("send_chat_button").assertIsEnabled().performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                !vm.isAiLoading.value && vm.failedChatPrompt.value == "Next question draft"
            }
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("ai_mentor_failed_prompt_card").assertIsDisplayed()

            composeTestRule.onNodeWithTag("ai_mentor_discard_button").performClick()
            composeTestRule.waitForIdle()
            assertNull(vm.failedChatPrompt.value)
            assertNull(vm.aiMentorError.value)
            composeTestRule.onAllNodesWithTag("ai_mentor_failed_prompt_card").assertCountEquals(0)
            composeTestRule.onAllNodesWithTag("ai_mentor_error_banner").assertCountEquals(0)
            assertEquals(3, callCount.get())
        } finally {
            releaseRetry.complete(Result.success("cleanup"))
            store.clear()
        }
    }

    @Test
    fun smartStudyApp_aiMentorWiringPreservesFailClosedContainmentAndSurfacesLifecycleErrors() {
        val db = createDatabase()
        runBlocking {
            seedDataset(db = db, tag = "AppWired", onboardingCompleted = true)
        }
        val prodRepo = StudyRepository(db)
        val (vm, store) = createViewModel(prodRepo)

        try {
            composeTestRule.setContent {
                MyApplicationTheme {
                    SmartStudyApp(viewModel = vm)
                }
            }

            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("dashboard_screen")
                    .fetchSemanticsNodes().isNotEmpty()
            }

            composeTestRule.onNodeWithTag("nav_ai_mentor").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("ai_mentor_screen")
                    .fetchSemanticsNodes().isNotEmpty() &&
                    composeTestRule.onAllNodesWithText("AppWired question")
                        .fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.waitForIdle()

            // Existing fail-closed containment UI intact
            composeTestRule.onNodeWithTag("ai_mentor_status_text").assertIsDisplayed()
            composeTestRule.onNodeWithTag("ai_mentor_unavailable_banner").assertIsDisplayed()
            composeTestRule.onNodeWithText("AppWired question").assertIsDisplayed()
            composeTestRule.onNodeWithTag("chat_input_field").assertIsNotEnabled()
            composeTestRule.onNodeWithTag("send_chat_button").assertIsNotEnabled()

            // Triggering ViewModel send surfaces aiMentorError & failedChatPrompt through SmartStudyApp wiring
            composeTestRule.runOnUiThread {
                vm.sendChatMessage("Blocked containment prompt", expectedGeneration = 0L)
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                !vm.isAiLoading.value &&
                    vm.aiMentorError.value == GeminiClient.UNAVAILABLE_MESSAGE &&
                    vm.failedChatPrompt.value == "Blocked containment prompt"
            }
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("ai_mentor_chat_list")
                .performScrollToNode(hasTestTag("ai_mentor_failed_prompt_card"))
            composeTestRule.onNodeWithTag("ai_mentor_failed_prompt_card").assertIsDisplayed()
            composeTestRule.onNodeWithText("Blocked containment prompt").assertIsDisplayed()

            composeTestRule.onNodeWithTag("ai_mentor_chat_list")
                .performScrollToNode(hasTestTag("ai_mentor_error_banner"))
            composeTestRule.onNodeWithTag("ai_mentor_error_banner").assertIsDisplayed()

            // Dismiss error banner via SmartStudyApp wiring -> recovery card persists; Discard clears it
            composeTestRule.onNodeWithTag("ai_mentor_dismiss_error_button").performClick()
            composeTestRule.waitForIdle()
            assertNull(vm.aiMentorError.value)
            composeTestRule.onAllNodesWithTag("ai_mentor_error_banner").assertCountEquals(0)
            composeTestRule.onNodeWithTag("ai_mentor_chat_list")
                .performScrollToNode(hasTestTag("ai_mentor_failed_prompt_card"))
            composeTestRule.onNodeWithTag("ai_mentor_failed_prompt_card").assertIsDisplayed()

            composeTestRule.onNodeWithTag("ai_mentor_discard_button").performClick()
            composeTestRule.waitForIdle()
            assertNull(vm.failedChatPrompt.value)
            composeTestRule.onAllNodesWithTag("ai_mentor_failed_prompt_card").assertCountEquals(0)
        } finally {
            store.clear()
        }
    }

    @Test
    fun aiMentorScreen_disablesSuggestionChipsAndBlocksSendWhilePromptPending() {
        var sendCalls = 0
        composeTestRule.setContent {
            MyApplicationTheme {
                AiMentorScreen(
                    messages = emptyList(),
                    isAiLoading = true,
                    pendingChatPrompt = "Explain Gauss Law",
                    failedChatPrompt = null,
                    onSendMessage = { sendCalls++ },
                    onClearChat = {},
                    isAiAvailable = true
                )
            }
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("ai_mentor_pending_prompt_card").assertIsDisplayed()
        val pendingCdNode = composeTestRule
            .onNodeWithContentDescription("Message sending in progress")
            .assertIsDisplayed()
            .fetchSemanticsNode()
        val pendingMergedTextNode = composeTestRule
            .onNodeWithText("Sending…")
            .assertIsDisplayed()
            .fetchSemanticsNode()
        assertEquals(pendingCdNode.id, pendingMergedTextNode.id)
        composeTestRule.onNodeWithText("Sending…", useUnmergedTree = true).assertIsDisplayed()

        val firstChip = composeTestRule.onNodeWithText("Lenz's Law & Faraday JEE problems")
        firstChip.assertIsDisplayed().assertIsNotEnabled()
        firstChip.performClick()
        composeTestRule.onNodeWithTag("send_chat_button").assertIsNotEnabled()
        composeTestRule.waitForIdle()

        assertEquals(0, sendCalls)
        composeTestRule.onNodeWithTag("ai_mentor_pending_prompt_card").assertIsDisplayed()
    }

    @Test
    fun aiMentorScreen_disablesSuggestionChipsWhileFailedPromptUnresolved(): Unit = runBlocking {
        val db = createDatabase()
        seedDataset(db = db, tag = "ChipFailed", today = LocalDate.now().toString())
        val callCount = AtomicInteger(0)
        val firstAttemptDone = CompletableDeferred<Unit>()
        val repo = StudyRepository(
            database = db,
            ioDispatcher = Dispatchers.IO,
            aiResponseProvider = {
                callCount.incrementAndGet()
                firstAttemptDone.complete(Unit)
                Result.failure(AiMentorUnavailableException())
            }
        )
        val (vm, store) = createViewModel(repo)

        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        var activeImportSession: ImportSession? = null

        try {
            composeTestRule.setContent {
                val uiState by vm.uiSnapshotState.collectAsStateWithLifecycle()
                val isAiLoading by vm.isAiLoading.collectAsStateWithLifecycle()
                val aiMentorError by vm.aiMentorError.collectAsStateWithLifecycle()
                val pendingChatPrompt by vm.pendingChatPrompt.collectAsStateWithLifecycle()
                val failedChatPrompt by vm.failedChatPrompt.collectAsStateWithLifecycle()
                val displayedGeneration = uiState.displayedGeneration

                MyApplicationTheme {
                    AiMentorScreen(
                        messages = uiState.snapshot?.chatMessages.orEmpty(),
                        isAiLoading = isAiLoading,
                        aiMentorError = aiMentorError,
                        pendingChatPrompt = pendingChatPrompt,
                        failedChatPrompt = failedChatPrompt,
                        onSendMessage = { text ->
                            dispatchWithDisplayedGeneration(displayedGeneration) { gen ->
                                vm.sendChatMessage(text, expectedGeneration = gen)
                            }
                        },
                        onRetryFailedMessage = {
                            dispatchWithDisplayedGeneration(displayedGeneration) { gen ->
                                vm.retryFailedChatMessage(expectedGeneration = gen)
                            }
                        },
                        onDismissError = { vm.dismissAiMentorError() },
                        onDismissFailedPrompt = { vm.dismissFailedChatPrompt() },
                        onClearChat = {},
                        isAiAvailable = true,
                        isImportInProgress = uiState.isImportInProgress
                    )
                }
            }

            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.uiSnapshotState.value.displayedGeneration == 0L
            }

            // Trigger suggestion chip #1 -> fails and populates unresolved failed prompt
            composeTestRule.onNodeWithText("Lenz's Law & Faraday JEE problems").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                firstAttemptDone.isCompleted &&
                    !vm.isAiLoading.value &&
                    vm.failedChatPrompt.value == "Lenz's Law & Faraday JEE problems"
            }
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("ai_mentor_failed_prompt_card").assertIsDisplayed()
            composeTestRule.onNodeWithTag("ai_mentor_retry_button").assertIsDisplayed().assertIsEnabled()
            composeTestRule.onNodeWithTag("ai_mentor_discard_button").assertIsDisplayed().assertIsEnabled()
            composeTestRule.onNodeWithTag("ai_mentor_send_blocked_notice").assertIsDisplayed()

            // Suggestion chip #2 is disabled and clicking cannot replace unresolved failed prompt
            val secondChip = composeTestRule.onNodeWithText("Aldol vs Cannizzaro comparison")
            secondChip.assertIsDisplayed().assertIsNotEnabled()
            secondChip.performClick()
            composeTestRule.waitForIdle()

            assertEquals(1, callCount.get())
            assertEquals("Lenz's Law & Faraday JEE problems", vm.failedChatPrompt.value)
            composeTestRule.onNodeWithTag("ai_mentor_failed_prompt_card").assertIsDisplayed()
            assertEquals(1, db.chatDao().getAllMessagesSync().size)

            // Active import disables Retry & Discard while preserving failed recovery state
            val session = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            activeImportSession = session
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.uiSnapshotState.value.isImportInProgress
            }
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("ai_mentor_retry_button").assertIsNotEnabled()
            composeTestRule.onNodeWithTag("ai_mentor_discard_button").assertIsNotEnabled()
            composeTestRule.onNodeWithText("Waiting for backup restore to finish before sending.")
                .assertIsDisplayed()

            coordinator.endImportAfterFailureOrCancellation(session)
            activeImportSession = null
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                !vm.uiSnapshotState.value.isImportInProgress
            }
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("ai_mentor_retry_button").assertIsEnabled()
            composeTestRule.onNodeWithTag("ai_mentor_discard_button").assertIsEnabled()
        } finally {
            activeImportSession?.let { session ->
                runCatching { coordinator.endImportAfterFailureOrCancellation(session) }
            }
            store.clear()
        }
    }

    @Test
    fun aiMentorScreen_compactHeightLongHistoryKeepsErrorBannerDiscoverable() {
        val longHistory = (1..20).map { idx ->
            ChatMessageEntity(
                id = idx.toLong(),
                role = if (idx % 2 == 1) "user" else "model",
                content = "Long history message $idx"
            )
        }
        var aiMentorError by mutableStateOf<String?>(null)
        var failedPrompt by mutableStateOf<String?>(null)

        composeTestRule.setContent {
            MyApplicationTheme {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(360.dp)
                ) {
                    AiMentorScreen(
                        messages = longHistory,
                        isAiLoading = false,
                        aiMentorError = aiMentorError,
                        failedChatPrompt = failedPrompt,
                        onSendMessage = {},
                        onDismissError = { aiMentorError = null },
                        onDismissFailedPrompt = { failedPrompt = null },
                        onClearChat = {},
                        isAiAvailable = true
                    )
                }
            }
        }
        composeTestRule.waitForIdle()

        // Composer is visible and usable at compact height
        composeTestRule.onNodeWithTag("chat_input_field").assertIsDisplayed().assertIsEnabled()
        composeTestRule.onNodeWithTag("send_chat_button").assertIsDisplayed()

        // Trigger error + failed recovery in same frame on long history
        composeTestRule.runOnIdle {
            aiMentorError = GeminiClient.UNAVAILABLE_MESSAGE
            failedPrompt = "Unsent compact prompt"
        }
        composeTestRule.waitForIdle()

        // Auto-scroll keeps error banner directly discoverable at bottom without scrolling past 20 items
        composeTestRule.onNodeWithTag("ai_mentor_error_banner").assertIsDisplayed()
        composeTestRule.onAllNodesWithText("Long history message 1").assertCountEquals(0)

        // Failed recovery card is immediately reachable right below error banner; composer stays pinned
        composeTestRule.onNodeWithTag("ai_mentor_chat_list")
            .performScrollToNode(hasTestTag("ai_mentor_failed_prompt_card"))
        composeTestRule.onNodeWithTag("ai_mentor_failed_prompt_card").assertIsDisplayed()
        composeTestRule.onNodeWithText("Unsent compact prompt").assertIsDisplayed()
        composeTestRule.onNodeWithTag("ai_mentor_retry_button").assertIsEnabled()
        composeTestRule.onNodeWithTag("ai_mentor_discard_button").assertIsEnabled()
        composeTestRule.onNodeWithTag("chat_input_field").assertIsDisplayed()

        // Scroll 1 item to dismiss error banner -> failed recovery card remains, no jump back to item 1
        composeTestRule.onNodeWithTag("ai_mentor_chat_list")
            .performScrollToNode(hasTestTag("ai_mentor_error_banner"))
        composeTestRule.onNodeWithTag("ai_mentor_dismiss_error_button").performClick()
        composeTestRule.waitForIdle()

        composeTestRule.onAllNodesWithTag("ai_mentor_error_banner").assertCountEquals(0)
        composeTestRule.onAllNodesWithText("Long history message 1").assertCountEquals(0)
        composeTestRule.onNodeWithTag("ai_mentor_chat_list")
            .performScrollToNode(hasTestTag("ai_mentor_failed_prompt_card"))
        composeTestRule.onNodeWithTag("ai_mentor_failed_prompt_card").assertIsDisplayed()
    }

    @Test
    fun aiMentorScreen_preservesDraftWhenSendBlockedByActiveImport(): Unit = runBlocking {
        val db = createDatabase()
        seedDataset(db = db, tag = "ImportDraft", today = LocalDate.now().toString())
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val callCount = AtomicInteger(0)
        val repo = StudyRepository(
            database = db,
            ioDispatcher = Dispatchers.IO,
            aiResponseProvider = {
                callCount.incrementAndGet()
                Result.success("Unused")
            }
        )
        val (vm, store) = createViewModel(repo)
        var activeImportSession: ImportSession? = null

        try {
            composeTestRule.setContent {
                val uiState by vm.uiSnapshotState.collectAsStateWithLifecycle()
                val isAiLoading by vm.isAiLoading.collectAsStateWithLifecycle()
                val aiMentorError by vm.aiMentorError.collectAsStateWithLifecycle()
                val pendingChatPrompt by vm.pendingChatPrompt.collectAsStateWithLifecycle()
                val failedChatPrompt by vm.failedChatPrompt.collectAsStateWithLifecycle()
                val displayedGeneration = uiState.displayedGeneration

                MyApplicationTheme {
                    AiMentorScreen(
                        messages = uiState.snapshot?.chatMessages.orEmpty(),
                        isAiLoading = isAiLoading,
                        aiMentorError = aiMentorError,
                        pendingChatPrompt = pendingChatPrompt,
                        failedChatPrompt = failedChatPrompt,
                        onSendMessage = { text ->
                            dispatchWithDisplayedGeneration(displayedGeneration) { gen ->
                                vm.sendChatMessage(text, expectedGeneration = gen)
                            }
                        },
                        onRetryFailedMessage = {
                            dispatchWithDisplayedGeneration(displayedGeneration) { gen ->
                                vm.retryFailedChatMessage(expectedGeneration = gen)
                            }
                        },
                        onDismissError = { vm.dismissAiMentorError() },
                        onDismissFailedPrompt = { vm.dismissFailedChatPrompt() },
                        onClearChat = {},
                        isAiAvailable = true,
                        isImportInProgress = uiState.isImportInProgress
                    )
                }
            }

            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.uiSnapshotState.value.displayedGeneration == 0L
            }

            composeTestRule.onNodeWithTag("chat_input_field")
                .performTextInput("Active import physics draft")
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("send_chat_button").assertIsEnabled()

            // Begin active import -> sending & chips disabled, notice shown, draft preserved, 0 provider calls
            val session = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            activeImportSession = session
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.uiSnapshotState.value.isImportInProgress
            }
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("send_chat_button").assertIsNotEnabled()
            composeTestRule.onNodeWithText("Lenz's Law & Faraday JEE problems").assertIsNotEnabled()
            composeTestRule.onNodeWithTag("ai_mentor_send_blocked_notice").assertIsDisplayed()
            composeTestRule.onNodeWithTag("chat_input_field")
                .assertTextContains("Active import physics draft")
            assertEquals(0, callCount.get())
            assertNull(vm.pendingChatPrompt.value)
            assertNull(vm.failedChatPrompt.value)

            // Ending import restores send eligibility while keeping the draft intact
            coordinator.endImportAfterFailureOrCancellation(session)
            activeImportSession = null
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                !vm.uiSnapshotState.value.isImportInProgress
            }
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("chat_input_field")
                .assertTextContains("Active import physics draft")
            composeTestRule.onNodeWithTag("send_chat_button").assertIsEnabled()
            composeTestRule.onAllNodesWithTag("ai_mentor_send_blocked_notice").assertCountEquals(0)
        } finally {
            activeImportSession?.let { session ->
                runCatching { coordinator.endImportAfterFailureOrCancellation(session) }
            }
            store.clear()
        }
    }

    @Test
    fun aiMentorScreen_preservesUnsentDraftAcrossSavedStateRestoration() {
        val restorationTester = StateRestorationTester(composeTestRule)
        restorationTester.setContent {
            MyApplicationTheme {
                AiMentorScreen(
                    messages = emptyList(),
                    isAiLoading = false,
                    onSendMessage = {},
                    onClearChat = {},
                    isAiAvailable = true
                )
            }
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("chat_input_field")
            .performTextInput("Saved draft across rotation")
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("chat_input_field")
            .assertTextContains("Saved draft across rotation")
        composeTestRule.onNodeWithTag("send_chat_button").assertIsEnabled()

        restorationTester.emulateSavedInstanceStateRestore()
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("chat_input_field")
            .assertTextContains("Saved draft across rotation")
        composeTestRule.onNodeWithTag("send_chat_button").assertIsEnabled()
    }

    @Test
    fun aiMentorScreen_compactHeightLongHistoryWithPendingPromptKeepsRecoveryVisible(): Unit = runBlocking {
        val db = createDatabase()
        seedDataset(db = db, tag = "CompactPending", today = LocalDate.now().toString())
        db.withTransaction {
            db.chatDao().clearHistory()
            (1..20).forEach { idx ->
                db.chatDao().insertMessage(
                    ChatMessageEntity(
                        role = if (idx % 2 == 1) "user" else "model",
                        content = "Long history message $idx",
                        timestamp = 10_000L + idx
                    )
                )
            }
        }

        val callCount = AtomicInteger(0)
        val attempt1Entered = CompletableDeferred<Unit>()
        val releaseAttempt1 = CompletableDeferred<Result<String>>()
        val retryEntered = CompletableDeferred<Unit>()
        val releaseRetry = CompletableDeferred<Result<String>>()

        val repo = StudyRepository(
            database = db,
            ioDispatcher = Dispatchers.IO,
            aiResponseProvider = {
                when (callCount.incrementAndGet()) {
                    1 -> {
                        attempt1Entered.complete(Unit)
                        releaseAttempt1.await()
                    }
                    2 -> {
                        retryEntered.complete(Unit)
                        releaseRetry.await()
                    }
                    else -> Result.success("Unexpected extra call")
                }
            }
        )
        val (vm, store) = createViewModel(repo)

        try {
            composeTestRule.setContent {
                val uiState by vm.uiSnapshotState.collectAsStateWithLifecycle()
                val isAiLoading by vm.isAiLoading.collectAsStateWithLifecycle()
                val aiMentorError by vm.aiMentorError.collectAsStateWithLifecycle()
                val pendingChatPrompt by vm.pendingChatPrompt.collectAsStateWithLifecycle()
                val failedChatPrompt by vm.failedChatPrompt.collectAsStateWithLifecycle()
                val displayedGeneration = uiState.displayedGeneration

                MyApplicationTheme {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(360.dp)
                    ) {
                        AiMentorScreen(
                            messages = uiState.snapshot?.chatMessages.orEmpty(),
                            isAiLoading = isAiLoading,
                            aiMentorError = aiMentorError,
                            pendingChatPrompt = pendingChatPrompt,
                            failedChatPrompt = failedChatPrompt,
                            onSendMessage = { text ->
                                dispatchWithDisplayedGeneration(displayedGeneration) { gen ->
                                    vm.sendChatMessage(text, expectedGeneration = gen)
                                }
                            },
                            onRetryFailedMessage = {
                                dispatchWithDisplayedGeneration(displayedGeneration) { gen ->
                                    vm.retryFailedChatMessage(expectedGeneration = gen)
                                }
                            },
                            onDismissError = { vm.dismissAiMentorError() },
                            onDismissFailedPrompt = { vm.dismissFailedChatPrompt() },
                            onClearChat = {},
                            isAiAvailable = true,
                            isImportInProgress = uiState.isImportInProgress
                        )
                    }
                }
            }

            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.uiSnapshotState.value.displayedGeneration == 0L &&
                    vm.uiSnapshotState.value.snapshot?.chatMessages?.size == 20
            }
            composeTestRule.waitForIdle()

            // Long history auto-scrolls to bottom while keeping composer visible & enabled
            composeTestRule.onNodeWithTag("chat_input_field").assertIsDisplayed().assertIsEnabled()
            composeTestRule.onNodeWithTag("send_chat_button").assertIsDisplayed()
            composeTestRule.onAllNodesWithText("Long history message 1").assertCountEquals(0)

            // Submit a prompt -> enters pending state at compact height
            composeTestRule.onNodeWithTag("chat_input_field")
                .performTextInput("Compact pending doubt")
            composeTestRule.onNodeWithTag("send_chat_button").assertIsEnabled().performClick()

            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                attempt1Entered.isCompleted &&
                    vm.isAiLoading.value &&
                    vm.pendingChatPrompt.value == "Compact pending doubt"
            }
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("ai_mentor_chat_list")
                .performScrollToNode(hasTestTag("ai_mentor_pending_prompt_card"))
            composeTestRule.onNodeWithTag("ai_mentor_pending_prompt_card").assertIsDisplayed()
            composeTestRule.onAllNodesWithText("Compact pending doubt").assertCountEquals(1)
            val pendingCdNode = composeTestRule
                .onNodeWithContentDescription("Message sending in progress")
                .assertIsDisplayed()
                .fetchSemanticsNode()
            val pendingMergedTextNode = composeTestRule
                .onNodeWithText("Sending…")
                .assertIsDisplayed()
                .fetchSemanticsNode()
            assertEquals(pendingCdNode.id, pendingMergedTextNode.id)
            composeTestRule.onNodeWithTag("chat_input_field").assertIsDisplayed()
            composeTestRule.onNodeWithTag("send_chat_button").assertIsNotEnabled()
            composeTestRule.onAllNodesWithText("Long history message 1").assertCountEquals(0)

            // Fail pending attempt -> error banner and failed recovery card surface cleanly without scroll reset
            releaseAttempt1.complete(Result.failure(AiMentorUnavailableException()))
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                !vm.isAiLoading.value &&
                    vm.pendingChatPrompt.value == null &&
                    vm.aiMentorError.value == GeminiClient.UNAVAILABLE_MESSAGE &&
                    vm.failedChatPrompt.value == "Compact pending doubt"
            }
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("ai_mentor_error_banner").assertIsDisplayed()
            composeTestRule.onAllNodesWithText("Long history message 1").assertCountEquals(0)

            composeTestRule.onNodeWithTag("ai_mentor_chat_list")
                .performScrollToNode(hasTestTag("ai_mentor_failed_prompt_card"))
            composeTestRule.onNodeWithTag("ai_mentor_failed_prompt_card").assertIsDisplayed()
            composeTestRule.onAllNodesWithText("Compact pending doubt").assertCountEquals(1)
            composeTestRule.onNodeWithTag("ai_mentor_retry_button").assertIsEnabled()
            composeTestRule.onNodeWithTag("ai_mentor_discard_button").assertIsEnabled()

            // Dismiss error banner -> stays at bottom with failed recovery card intact
            composeTestRule.onNodeWithTag("ai_mentor_chat_list")
                .performScrollToNode(hasTestTag("ai_mentor_error_banner"))
            composeTestRule.onNodeWithTag("ai_mentor_dismiss_error_button").performClick()
            composeTestRule.waitForIdle()

            assertNull(vm.aiMentorError.value)
            composeTestRule.onAllNodesWithTag("ai_mentor_error_banner").assertCountEquals(0)
            composeTestRule.onAllNodesWithText("Long history message 1").assertCountEquals(0)
            composeTestRule.onNodeWithTag("ai_mentor_chat_list")
                .performScrollToNode(hasTestTag("ai_mentor_failed_prompt_card"))
            composeTestRule.onNodeWithTag("ai_mentor_failed_prompt_card").assertIsDisplayed()

            // Retry -> enters pending once, then commits user + model messages without duplicating prompt
            composeTestRule.onNodeWithTag("ai_mentor_retry_button")
                .performScrollTo()
                .assertIsDisplayed()
                .performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                retryEntered.isCompleted && vm.pendingChatPrompt.value == "Compact pending doubt"
            }
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("ai_mentor_chat_list")
                .performScrollToNode(hasTestTag("ai_mentor_pending_prompt_card"))
            composeTestRule.onNodeWithTag("ai_mentor_pending_prompt_card").assertIsDisplayed()
            composeTestRule.onAllNodesWithText("Compact pending doubt").assertCountEquals(1)

            releaseRetry.complete(Result.success("Resolved compact reply"))
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                !vm.isAiLoading.value &&
                    vm.pendingChatPrompt.value == null &&
                    vm.uiSnapshotState.value.snapshot?.chatMessages?.size == 22
            }
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("chat_input_field").assertIsDisplayed()
            composeTestRule.onAllNodesWithText("Long history message 1").assertCountEquals(0)
            assertEquals(2, callCount.get())
            assertEquals(1, db.chatDao().getAllMessagesSync().count { it.content == "Compact pending doubt" })
        } finally {
            releaseAttempt1.complete(Result.failure(AiMentorUnavailableException()))
            releaseRetry.complete(Result.failure(AiMentorUnavailableException()))
            store.clear()
        }
    }

    @Test
    fun mainActivity_mutationRejectionSnackbarDisplaysDismissesAndHandlesRotationWithoutReplay(): Unit = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now().toString()
        val aliceTaskId = seedDataset(db, tag = "SnackAlice", today = today, loggedMinutes = 0)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val repository = StudyRepository(db)
        val (vm, store) = createViewModel(repository)
        val restorationTester = StateRestorationTester(composeTestRule)
        var pendingSession: ImportSession? = null

        try {
            restorationTester.setContent {
                MyApplicationTheme {
                    SmartStudyApp(viewModel = vm)
                }
            }

            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("dashboard_screen")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("dashboard_screen")
                .performScrollToNode(hasTestTag("task_checkbox_$aliceTaskId"))

            val staleToggleAction = composeTestRule.onNodeWithTag("task_checkbox_$aliceTaskId")
                .fetchSemanticsNode()
                .config[SemanticsActions.OnClick]
                .action!!

            // Pause autoAdvance to trigger StaleGeneration cleanly and hold the Snackbar open across recreation
            composeTestRule.mainClock.autoAdvance = false
            replaceDatasetDuringImport(db, coordinator, tag = "SnackBob", today = today)
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.mainClock.advanceTimeBy(16L)
                val state = vm.versionedSnapshotState.value
                state is VersionedSnapshotState.Ready && state.snapshot.generation == 1L
            }

            composeTestRule.runOnUiThread {
                staleToggleAction.invoke()
            }
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            composeTestRule.mainClock.advanceTimeBy(200L)

            val firstNotice = checkNotNull(vm.mutationRejectionNotice.value)
            assertEquals(
                MutationResult.Rejected.StaleGeneration(expected = 0L, actual = 1L),
                firstNotice.rejection
            )
            assertEquals(firstNotice.rejection, vm.lastMutationRejection.value)

            val expectedStaleText = context.getString(R.string.mutation_rejected_stale_generation, 0L)
            composeTestRule.onNodeWithTag("mutation_rejection_snackbar_host").assertIsDisplayed()
            composeTestRule.onNodeWithText(expectedStaleText).assertIsDisplayed()
            composeTestRule.onNodeWithText("Dismiss").assertIsDisplayed()

            // Simulate rotation / recreation BEFORE user dismisses -> LaunchedEffect cancelled without ack, so Snackbar survives
            restorationTester.emulateSavedInstanceStateRestore()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            composeTestRule.mainClock.advanceTimeBy(200L)

            assertEquals(firstNotice.eventId, vm.mutationRejectionNotice.value?.eventId)
            composeTestRule.onNodeWithText(expectedStaleText).assertIsDisplayed()

            // Clicking Dismiss finishes showSnackbar -> acknowledges eventId while preserving lastMutationRejection
            composeTestRule.onNodeWithText("Dismiss").performClick()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            composeTestRule.mainClock.advanceTimeBy(300L)

            assertNull(vm.mutationRejectionNotice.value)
            assertEquals(
                MutationResult.Rejected.StaleGeneration(expected = 0L, actual = 1L),
                vm.lastMutationRejection.value
            )
            composeTestRule.onAllNodesWithText(expectedStaleText).assertCountEquals(0)

            // Recreating after acknowledgement must NOT replay the old StaleGeneration Snackbar
            restorationTester.emulateSavedInstanceStateRestore()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            composeTestRule.mainClock.advanceTimeBy(200L)
            composeTestRule.onAllNodesWithText(expectedStaleText).assertCountEquals(0)

            // Now acquire an active import and trigger ImportInProgress twice to verify auto-dismiss + distinct eventId replay
            composeTestRule.mainClock.autoAdvance = true
            pendingSession = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.uiSnapshotState.value.isImportInProgress
            }

            val expectedImportRejectedText = context.getString(R.string.mutation_rejected_import_in_progress)
            composeTestRule.onNodeWithTag("dashboard_screen")
                .performScrollToNode(hasTestTag("start_pomodoro_next_up_button"))
            composeTestRule.waitForIdle()
            composeTestRule.mainClock.autoAdvance = false
            composeTestRule.onNodeWithTag("start_pomodoro_next_up_button").performClick()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            composeTestRule.mainClock.advanceTimeBy(200L)

            val importNotice1 = checkNotNull(vm.mutationRejectionNotice.value)
            assertTrue(importNotice1.eventId > firstNotice.eventId)
            assertEquals(
                MutationResult.Rejected.ImportInProgress(ImportPhase.PENDING),
                importNotice1.rejection
            )
            composeTestRule.onNodeWithText(expectedImportRejectedText).assertIsDisplayed()

            // Let SnackbarDuration.Short expire -> notice is acknowledged automatically
            composeTestRule.mainClock.advanceTimeBy(5_000L)
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            composeTestRule.mainClock.advanceTimeBy(200L)
            assertNull(vm.mutationRejectionNotice.value)
            composeTestRule.onAllNodesWithText(expectedImportRejectedText).assertCountEquals(0)

            // Clicking blocked Pomodoro action a second time emits a fresh eventId and shows Snackbar again
            composeTestRule.onNodeWithTag("start_pomodoro_next_up_button").performClick()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            composeTestRule.mainClock.advanceTimeBy(200L)

            val importNotice2 = checkNotNull(vm.mutationRejectionNotice.value)
            assertTrue(importNotice2.eventId > importNotice1.eventId)
            composeTestRule.onNodeWithText(expectedImportRejectedText).assertIsDisplayed()
        } finally {
            composeTestRule.mainClock.autoAdvance = true
            pendingSession?.let { runCatching { coordinator.endImportAfterFailureOrCancellation(it) } }
            store.clear()
        }
    }

    @Test
    fun mainActivity_pomodoroPillAndDialogAreIsolatedAcrossImportStatesAndRecoverRetryPath(): Unit = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now().toString()
        seedDataset(db, tag = "PomoIso", today = today, loggedMinutes = 0)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val repository = StudyRepository(db)
        val (vm, store) = createViewModel(repository)
        val restorationTester = StateRestorationTester(composeTestRule)
        val importsDir = File(context.cacheDir, StudyDataImporter.IMPORTS_CACHE_DIR_NAME).apply {
            deleteRecursively()
        }

        SnapshotTestSafDocumentsProvider.reset()
        val providerInfo = ProviderInfo().apply {
            authority = SNAPSHOT_TEST_SAF_AUTHORITY
            packageName = context.packageName
            name = SnapshotTestSafDocumentsProvider::class.java.name
            exported = true
            grantUriPermissions = true
            readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
            writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
        }
        Robolectric.buildContentProvider(SnapshotTestSafDocumentsProvider::class.java).create(providerInfo)
        Shadows.shadowOf(context.packageManager).addResolveInfoForIntent(
            Intent(DocumentsContract.PROVIDER_INTERFACE),
            ResolveInfo().apply { this.providerInfo = providerInfo }
        )

        val enteredStaging = CompletableDeferred<Unit>()
        val releaseStaging = CompletableDeferred<Unit>()
        val backupUri = SnapshotTestSafDocumentsProvider.putLatchedDocument(
            docId = "pomo_isolation_backup",
            displayName = "pomo_isolation.json",
            content = buildTestBackupJson(displayName = "Pomo Restored", today = today).toByteArray(Charsets.UTF_8),
            onBeforeComplete = {
                enteredStaging.complete(Unit)
                runBlocking { releaseStaging.await() }
            }
        )

        try {
            restorationTester.setContent {
                MyApplicationTheme {
                    SmartStudyApp(viewModel = vm)
                }
            }

            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("dashboard_screen")
                    .fetchSemanticsNodes().isNotEmpty()
            }

            // 1. Start Pomodoro, pause it, and minimize dialog so Pomodoro pill sits active/paused in TopAppBar
            composeTestRule.onNodeWithTag("dashboard_screen")
                .performScrollToNode(hasTestTag("start_pomodoro_next_up_button"))
            composeTestRule.onNodeWithTag("start_pomodoro_next_up_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("pomodoro_dialog")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("pomodoro_play_pause_button").performClick()
            composeTestRule.onNodeWithTag("close_pomodoro_button").performClick()
            composeTestRule.waitForIdle()

            assertTrue(vm.hasActivePomodoroSession.value)
            assertFalse(vm.isPomodoroRunning.value)
            composeTestRule.onAllNodesWithTag("pomodoro_dialog").assertCountEquals(0)
            composeTestRule.onNodeWithTag("pomodoro_active_pill").assertIsDisplayed().assertIsEnabled()

            // Navigate to Settings so Import UI states render in full workflow
            composeTestRule.onNodeWithTag("topbar_settings_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("settings_screen")
                    .fetchSemanticsNodes().isNotEmpty()
            }

            // 2. SelectingFile: pill is disabled, dialog suppressed, new start/resume blocked, timer kept intact
            composeTestRule.runOnUiThread {
                assertTrue(vm.requestImportLaunch())
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.importUiState.value is StudyImportUiState.SelectingFile
            }
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("pomodoro_active_pill").assertIsDisplayed().assertIsNotEnabled()
            composeTestRule.onAllNodesWithTag("pomodoro_dialog").assertCountEquals(0)
            composeTestRule.runOnUiThread {
                vm.togglePomodoroPause()
                vm.startPomodoroForTask(null, expectedGeneration = 0L)
            }
            composeTestRule.waitForIdle()
            assertFalse(vm.isPomodoroRunning.value)
            assertTrue(vm.hasActivePomodoroSession.value)

            // 3. StagingAndValidating: pill stays disabled, dialog suppressed, resume still blocked
            composeTestRule.runOnUiThread {
                vm.stageImportFromUri(backupUri)
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                enteredStaging.isCompleted && vm.importUiState.value is StudyImportUiState.StagingAndValidating
            }
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("pomodoro_active_pill").assertIsDisplayed().assertIsNotEnabled()
            composeTestRule.onAllNodesWithTag("pomodoro_dialog").assertCountEquals(0)
            composeTestRule.runOnUiThread { vm.togglePomodoroPause() }
            assertFalse(vm.isPomodoroRunning.value)

            // 4. PreviewReady + Activity recreation: ImportPreviewDialog shows, PomodoroDialog does NOT pop over it
            releaseStaging.complete(Unit)
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.importUiState.value is StudyImportUiState.PreviewReady &&
                    composeTestRule.onAllNodesWithTag("import_preview_dialog").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("import_preview_dialog").assertIsDisplayed()
            composeTestRule.onNodeWithTag("import_preview_pomodoro_warning")
                .performScrollTo()
                .assertIsDisplayed()
            composeTestRule.onNodeWithTag("pomodoro_active_pill").assertIsDisplayed().assertIsNotEnabled()
            composeTestRule.onAllNodesWithTag("pomodoro_dialog").assertCountEquals(0)

            // Emulate Activity recreation while PreviewReady + activePomodoroTask != null
            restorationTester.emulateSavedInstanceStateRestore()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("import_preview_dialog").assertIsDisplayed()
            composeTestRule.onAllNodesWithTag("pomodoro_dialog").assertCountEquals(0)
            composeTestRule.onNodeWithTag("pomodoro_active_pill").assertIsDisplayed().assertIsNotEnabled()
            assertTrue(vm.hasActivePomodoroSession.value)

            // 5. Importing / Confirm with active Pomodoro -> transitions to retryable ACTIVE_POMODORO_SESSION Error
            composeTestRule.onNodeWithTag("import_preview_confirm_button")
                .performScrollTo()
                .performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                val err = vm.importUiState.value as? StudyImportUiState.Error
                err?.preservedPreview != null && !vm.uiSnapshotState.value.isImportInProgress
            }
            composeTestRule.waitForIdle()

            // Verify Importing itself is also covered by isImportOwningModalUi
            val preservedPreview = (vm.importUiState.value as StudyImportUiState.Error).preservedPreview!!
            assertTrue(
                isImportOwningModalUi(
                    StudyImportUiState.Importing(preservedPreview),
                    isImportInProgress = true
                )
            )

            // In Error recovery state, pomodoro_active_pill RE-ENABLES so user can dismiss Pomodoro and Retry
            composeTestRule.onNodeWithTag("settings_screen").performScrollToNode(hasTestTag("import_error_card"))
            composeTestRule.onNodeWithTag("import_error_card").assertIsDisplayed()
            composeTestRule.onNodeWithTag("pomodoro_active_pill").assertIsDisplayed().assertIsEnabled()

            composeTestRule.onNodeWithTag("pomodoro_active_pill").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("pomodoro_dialog")
                    .fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("pomodoro_dismiss_session_button")
                .performScrollTo()
                .performClick()
            composeTestRule.waitForIdle()
            assertFalse(vm.hasActivePomodoroSession.value)
            composeTestRule.onAllNodesWithTag("pomodoro_dialog").assertCountEquals(0)
            val snackbarDismissMatcher =
                hasAnyAncestor(hasTestTag("mutation_rejection_snackbar_host")) and hasText("Dismiss")
            composeTestRule.onAllNodes(snackbarDismissMatcher).fetchSemanticsNodes().let { nodes ->
                if (nodes.isNotEmpty()) {
                    composeTestRule.onNode(snackbarDismissMatcher).performClick()
                    composeTestRule.waitForIdle()
                }
            }

            // Retry import now succeeds atomically
            composeTestRule.onNodeWithTag("settings_screen").performScrollToNode(hasTestTag("import_error_retry_button"))
            composeTestRule.onNodeWithTag("import_error_retry_button")
                .performScrollTo()
                .performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.importUiState.value !is StudyImportUiState.Importing
            }
            assertTrue(
                "Expected Succeeded at generation 1, got uiState=${vm.importUiState.value}, gen=${coordinator.dbGeneration.value}",
                vm.importUiState.value is StudyImportUiState.Succeeded &&
                    coordinator.dbGeneration.value == 1L
            )
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("settings_screen").performScrollToNode(hasTestTag("import_success_banner"))
            composeTestRule.onNodeWithTag("import_success_banner").assertIsDisplayed()
        } finally {
            releaseStaging.complete(Unit)
            SnapshotTestSafDocumentsProvider.reset()
            store.clear()
            importsDir.deleteRecursively()
        }
    }

    @Test
    fun mainActivity_dismissedPomodoroDialogStaysDismissedAcrossRecreationAndOpensForNewOrRestartedSession(): Unit = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now().toString()
        val task1Id = seedDataset(db, tag = "P3Recreate", today = today, loggedMinutes = 0)
        val task2Id = withContext(Dispatchers.IO) {
            db.taskDao().insertTask(
                TaskEntity(
                    subjectId = "chemistry",
                    title = "Organic Mechanisms Second Task",
                    description = "Second Pomodoro target",
                    taskType = "PROBLEM_SOLVING",
                    priority = "MEDIUM",
                    status = "PENDING",
                    scheduledDate = today,
                    scheduledStartTime = "14:00",
                    estimatedMinutes = 30
                )
            )
        }
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val repository = StudyRepository(db)
        val (vm, store) = createViewModel(repository)
        val restorationTester = StateRestorationTester(composeTestRule)
        val importsDir = File(context.cacheDir, StudyDataImporter.IMPORTS_CACHE_DIR_NAME).apply {
            deleteRecursively()
            mkdirs()
        }

        SnapshotTestSafDocumentsProvider.reset()
        val providerInfo = ProviderInfo().apply {
            authority = SNAPSHOT_TEST_SAF_AUTHORITY
            packageName = context.packageName
            name = SnapshotTestSafDocumentsProvider::class.java.name
            exported = true
            grantUriPermissions = true
            readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
            writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
        }
        Robolectric.buildContentProvider(SnapshotTestSafDocumentsProvider::class.java).create(providerInfo)
        Shadows.shadowOf(context.packageManager).addResolveInfoForIntent(
            Intent(DocumentsContract.PROVIDER_INTERFACE),
            ResolveInfo().apply { this.providerInfo = providerInfo }
        )
        val backupUri = SnapshotTestSafDocumentsProvider.putLatchedDocument(
            docId = "p3_recreate_preview_doc",
            displayName = "p3_recreate.json",
            content = buildTestBackupJson(displayName = "P3 Recreate", today = today).toByteArray(Charsets.UTF_8),
            onBeforeComplete = {}
        )

        try {
            restorationTester.setContent {
                MyApplicationTheme {
                    SmartStudyApp(viewModel = vm)
                }
            }

            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("dashboard_screen")
                    .fetchSemanticsNodes().isNotEmpty()
            }

            val task2 = vm.uiSnapshotState.value.allTasks.single { it.id == task2Id }

            // 1. Start Task 1 via UI -> dialog opens; recreating while OPEN keeps dialog open
            composeTestRule.onNodeWithTag("dashboard_screen")
                .performScrollToNode(hasTestTag("start_pomodoro_next_up_button"))
            composeTestRule.onNodeWithTag("start_pomodoro_next_up_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("pomodoro_dialog").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(task1Id, vm.activePomodoroTask.value?.id)

            restorationTester.emulateSavedInstanceStateRestore()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("pomodoro_dialog").assertIsDisplayed()

            // 2. Dismiss/minimize dialog -> recreating while DISMISSED keeps dialog dismissed & pill active
            composeTestRule.onNodeWithTag("close_pomodoro_button").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onAllNodesWithTag("pomodoro_dialog").assertCountEquals(0)
            composeTestRule.onNodeWithTag("pomodoro_active_pill").assertIsDisplayed()
            assertTrue(vm.hasActivePomodoroSession.value)

            restorationTester.emulateSavedInstanceStateRestore()
            composeTestRule.waitForIdle()
            composeTestRule.onAllNodesWithTag("pomodoro_dialog").assertCountEquals(0)
            composeTestRule.onNodeWithTag("pomodoro_active_pill").assertIsDisplayed()
            assertTrue(vm.hasActivePomodoroSession.value)
            assertEquals(task1Id, vm.activePomodoroTask.value?.id)

            // 3. Tapping active Pomodoro pill reopens dialog; dismissing & recreating again keeps it closed
            composeTestRule.onNodeWithTag("pomodoro_active_pill").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("pomodoro_dialog").assertIsDisplayed()
            composeTestRule.onNodeWithTag("close_pomodoro_button").performClick()
            composeTestRule.waitForIdle()
            restorationTester.emulateSavedInstanceStateRestore()
            composeTestRule.waitForIdle()
            composeTestRule.onAllNodesWithTag("pomodoro_dialog").assertCountEquals(0)

            // 4. Starting a genuinely new task (Task 2) opens dialog automatically
            composeTestRule.runOnUiThread {
                vm.startPomodoroForTask(task2, expectedGeneration = 0L)
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("pomodoro_dialog").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("pomodoro_dialog").assertIsDisplayed()
            assertEquals(task2Id, vm.activePomodoroTask.value?.id)

            // Minimize Task 2 & navigate to Settings -> PreviewReady -> Error(ACTIVE_POMODORO_SESSION) + recreation never pops dialog over Import UI
            composeTestRule.onNodeWithTag("close_pomodoro_button").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("topbar_settings_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("settings_screen").fetchSemanticsNodes().isNotEmpty()
            }

            composeTestRule.runOnUiThread {
                vm.stageImportFromUri(backupUri)
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("import_preview_dialog").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("import_preview_confirm_button").performScrollTo().performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.importUiState.value is StudyImportUiState.Error && !vm.uiSnapshotState.value.isImportInProgress
            }
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("settings_screen").performScrollToNode(hasTestTag("import_error_card"))
            composeTestRule.onNodeWithTag("import_error_card").assertIsDisplayed()

            restorationTester.emulateSavedInstanceStateRestore()
            composeTestRule.waitForIdle()
            composeTestRule.onAllNodesWithTag("pomodoro_dialog").assertCountEquals(0)
            composeTestRule.onNodeWithTag("pomodoro_active_pill").assertIsDisplayed().assertIsEnabled()

            // Clear import error and switch back to Dashboard
            composeTestRule.onNodeWithTag("import_error_dismiss_button").performScrollTo().performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("nav_dashboard").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("dashboard_screen").fetchSemanticsNodes().isNotEmpty()
            }

            // 5. Same-task restart after session dismissal opens dialog cleanly, and same-task UI restart while minimized also opens dialog
            composeTestRule.onNodeWithTag("pomodoro_active_pill").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("pomodoro_dismiss_session_button").performScrollTo().performClick()
            composeTestRule.waitForIdle()
            assertFalse(vm.hasActivePomodoroSession.value)

            composeTestRule.onNodeWithTag("dashboard_screen")
                .performScrollToNode(hasTestTag("start_pomodoro_next_up_button"))
            composeTestRule.onNodeWithTag("start_pomodoro_next_up_button").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("pomodoro_dialog").assertIsDisplayed()
            assertEquals(task1Id, vm.activePomodoroTask.value?.id)

            // Minimize Task 1, then restart same Task 1 from Dashboard UI while active & minimized -> opens dialog cleanly
            composeTestRule.onNodeWithTag("close_pomodoro_button").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onAllNodesWithTag("pomodoro_dialog").assertCountEquals(0)

            composeTestRule.onNodeWithTag("start_pomodoro_next_up_button").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("pomodoro_dialog").assertIsDisplayed()

            // Dismiss again and recreate -> remains dismissed
            composeTestRule.onNodeWithTag("close_pomodoro_button").performClick()
            composeTestRule.waitForIdle()
            restorationTester.emulateSavedInstanceStateRestore()
            composeTestRule.waitForIdle()
            composeTestRule.onAllNodesWithTag("pomodoro_dialog").assertCountEquals(0)
            assertEquals(0L, coordinator.dbGeneration.value)
        } finally {
            SnapshotTestSafDocumentsProvider.reset()
            store.clear()
            importsDir.deleteRecursively()
        }
    }

    @Test
    fun mainActivity_uiOnlyImportSnackbarPreservesMessageWithIdleImportPhase(): Unit = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now().toString()
        seedDataset(db, tag = "P3SnackUi", today = today, loggedMinutes = 0)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val repository = StudyRepository(db)
        val (vm, store) = createViewModel(repository)

        try {
            composeTestRule.setContent {
                MyApplicationTheme {
                    SmartStudyApp(viewModel = vm)
                }
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("dashboard_screen")
                    .fetchSemanticsNodes().isNotEmpty()
            }

            assertTrue(vm.requestImportLaunch())
            assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
            composeTestRule.waitForIdle()

            composeTestRule.onNodeWithTag("dashboard_screen")
                .performScrollToNode(hasTestTag("start_pomodoro_next_up_button"))
            composeTestRule.waitForIdle()
            composeTestRule.mainClock.autoAdvance = false
            composeTestRule.onNodeWithTag("start_pomodoro_next_up_button").performClick()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            composeTestRule.mainClock.advanceTimeBy(200L)

            val expectedImportRejectedText = context.getString(R.string.mutation_rejected_import_in_progress)
            assertEquals(
                MutationResult.Rejected.ImportInProgress(ImportPhase.IDLE),
                vm.lastMutationRejection.value
            )
            assertFalse(vm.hasActivePomodoroSession.value)
            composeTestRule.onAllNodesWithTag("pomodoro_dialog").assertCountEquals(0)
            composeTestRule.onNodeWithTag("mutation_rejection_snackbar_host").assertIsDisplayed()
            composeTestRule.onNodeWithText(expectedImportRejectedText).assertIsDisplayed()
        } finally {
            composeTestRule.mainClock.autoAdvance = true
            vm.onImportPickerCancelled()
            store.clear()
        }
    }

    private fun buildTestBackupJson(displayName: String, today: String): String {
        val doc = StudyDataExportDocument(
            formatVersion = 1,
            formatId = StudyDataExportDocument.FORMAT_ID,
            exportedAt = "2026-12-02T08:00:00Z",
            exportedAtEpochMillis = 1_796_198_400_000L,
            roomSchemaVersion = 2,
            recordCounts = ExportRecordCounts(1, 1, 1, 1, 0, 0, 0),
            data = ExportTablesData(
                userProfiles = listOf(
                    ExportUserProfile(
                        id = 1L,
                        displayName = displayName,
                        grade = "12",
                        stream = "PCM",
                        targetExams = "JEE_MAIN",
                        targetYear = 2027,
                        schoolOrCoaching = "FIITJEE",
                        dailyTargetHours = 7.0f,
                        productiveTimeSlots = "MORNING",
                        breakPreferenceMinutes = 15,
                        streakCurrent = 4,
                        streakLongest = 6,
                        lastActiveDate = today,
                        onboardingCompleted = true
                    )
                ),
                subjects = listOf(ExportSubject("physics", "Physics", "#3B82F6", "bolt", 1, 0, 5)),
                chapters = listOf(ExportChapter("ch1", "physics", "Electrostatics", "12", "HIGH", "NOT_STARTED", 3, "")),
                tasks = listOf(
                    ExportTask(
                        id = 10L,
                        subjectId = "physics",
                        chapterId = "ch1",
                        title = "Restored Capacitor Practice",
                        description = "",
                        taskType = "PROBLEM_SOLVING",
                        priority = "HIGH",
                        status = "PENDING",
                        scheduledDate = today,
                        scheduledStartTime = "09:30",
                        estimatedMinutes = 45,
                        actualMinutesSpent = 0,
                        isBacklog = false,
                        backlogReferenceId = null,
                        createdAt = 10_000L,
                        completedAt = null
                    )
                ),
                backlogs = emptyList(),
                studyLogs = emptyList(),
                chatMessages = emptyList()
            )
        )
        return Moshi.Builder().build().adapter(StudyDataExportDocument::class.java).serializeNulls().toJson(doc)
    }

    companion object {
        private const val SNAPSHOT_TEST_SAF_AUTHORITY = "com.example.test.phase2c.snapshot.saf.documents"
    }

    class SnapshotTestSafDocumentsProvider : DocumentsProvider() {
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
                "phase2c_snapshot_saf_provider"
            ).apply { mkdirs() }

            fun reset() {
                entries.values.forEach { it.file.delete() }
                entries.clear()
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
                return DocumentsContract.buildDocumentUri(SNAPSHOT_TEST_SAF_AUTHORITY, docId)
            }
        }
    }

    @Test
    fun mainActivity_noActiveSessionPreventsOrphanPomodoroDialogAfterRecreation(): Unit = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now().toString()
        seedDataset(db, tag = "NoOrphan", today = today, loggedMinutes = 0)
        val repository = StudyRepository(db)
        val savedState = SavedStateHandle()
        val (vm, store) = createViewModel(repository = repository, savedStateHandle = savedState)
        val restorationTester = StateRestorationTester(composeTestRule)
        try {
            restorationTester.setContent {
                MyApplicationTheme {
                    SmartStudyApp(viewModel = vm)
                }
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("dashboard_screen").fetchSemanticsNodes().isNotEmpty()
            }
            assertFalse(vm.hasActivePomodoroSession.value)
            composeTestRule.onAllNodesWithTag("pomodoro_dialog").assertCountEquals(0)
            composeTestRule.onAllNodesWithTag("pomodoro_active_pill").assertCountEquals(0)

            // Even after saved-instance-state recreation with no active session, no orphan dialog renders
            restorationTester.emulateSavedInstanceStateRestore()
            composeTestRule.waitForIdle()
            assertFalse(vm.hasActivePomodoroSession.value)
            composeTestRule.onAllNodesWithTag("pomodoro_dialog").assertCountEquals(0)
            composeTestRule.onAllNodesWithTag("pomodoro_active_pill").assertCountEquals(0)
        } finally {
            store.clear()
        }
    }

    @Test
    fun mainActivity_pomodoroDialogStaysOpenAfterRejectedFinishAndClosesAfterSuccess(): Unit = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now().toString()
        val taskId = seedDataset(db, tag = "DialogFinish", today = today, loggedMinutes = 0)
        val task = db.taskDao().getTaskById(taskId)!!
        val repository = StudyRepository(db)
        val fakeClockMs = java.util.concurrent.atomic.AtomicLong(1_000L)
        val fakeClock = PomodoroClock { fakeClockMs.get() }
        val (vm, store) = createViewModel(repository = repository, pomodoroClock = fakeClock)
        try {
            composeTestRule.setContent {
                MyApplicationTheme {
                    SmartStudyApp(viewModel = vm)
                }
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("dashboard_screen").fetchSemanticsNodes().isNotEmpty()
            }

            // Start 5m Pomodoro and jump clock forward 2 minutes via ON_RESUME refresh
            composeTestRule.runOnUiThread {
                vm.startPomodoroForTask(task, expectedGeneration = 0L, durationMinutes = 5)
                fakeClockMs.addAndGet(120_000L)
                vm.refreshPomodoroCountdown()
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("pomodoro_dialog").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(180, vm.pomodoroRemainingSeconds.value)

            // Force DB insert failure -> Finish keeps dialog OPEN and surfaces inline error
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_dialog_finish BEFORE INSERT ON study_logs BEGIN SELECT RAISE(ABORT, 'forced_ui_failure'); END"
            )
            composeTestRule.onNodeWithTag("pomodoro_finish_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                !vm.isSavingPomodoro.value && vm.pomodoroSaveError.value != null
            }
            composeTestRule.onNodeWithTag("pomodoro_dialog").assertIsDisplayed()
            composeTestRule.onNodeWithTag("pomodoro_error_message").assertIsDisplayed()
            assertTrue(vm.hasActivePomodoroSession.value)
            assertEquals(0, db.studyLogDao().getAllLogsSync().size)

            // Drop trigger -> retry Finish closes dialog ONLY after confirmed Room persistence
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_dialog_finish")
            composeTestRule.onNodeWithTag("pomodoro_finish_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                !vm.hasActivePomodoroSession.value &&
                    composeTestRule.onAllNodesWithTag("pomodoro_dialog").fetchSemanticsNodes().isEmpty()
            }
            composeTestRule.onAllNodesWithTag("pomodoro_dialog").assertCountEquals(0)
            val savedLogs = db.studyLogDao().getAllLogsSync()
            assertEquals(1, savedLogs.size)
            assertEquals(taskId, savedLogs.single().taskId)
            assertEquals(2, savedLogs.single().sessionMinutes)
        } finally {
            store.clear()
        }
    }

    @Test
    fun mainActivity_minimizedTaskBoundPomodoroStaysMinimizedAcrossProcessRecreation(): Unit = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now().toString()
        val taskId = seedDataset(db, tag = "MinimizedRestore", today = today, loggedMinutes = 0)
        val task = db.taskDao().getTaskById(taskId)!!
        val repository1 = StudyRepository(db)
        val fakeClockMs = java.util.concurrent.atomic.AtomicLong(10_000L)
        val fakeClock = PomodoroClock { fakeClockMs.get() }
        val savedState1 = SavedStateHandle()
        val (vm1, store1) = createViewModel(
            repository = repository1,
            savedStateHandle = savedState1,
            pomodoroClock = fakeClock
        )

        val gatedDispatcher = object : CoroutineDispatcher() {
            private val released = java.util.concurrent.atomic.AtomicBoolean(false)
            private val pending = java.util.concurrent.ConcurrentLinkedQueue<Pair<CoroutineContext, Runnable>>()

            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (released.get()) {
                    Dispatchers.IO.dispatch(context, block)
                    return
                }
                pending.add(context to block)
                if (released.get()) {
                    drain()
                }
            }

            fun release() {
                released.set(true)
                drain()
            }

            private fun drain() {
                while (true) {
                    val next = pending.poll() ?: break
                    Dispatchers.IO.dispatch(next.first, next.second)
                }
            }
        }

        val registry1 = SaveableStateRegistry(restoredValues = null) { true }
        var showApp by mutableStateOf(true)
        var currentVm by mutableStateOf(vm1)
        var currentRegistry by mutableStateOf(registry1)
        var store2: ViewModelStore? = null

        try {
            composeTestRule.setContent {
                if (showApp) {
                    CompositionLocalProvider(LocalSaveableStateRegistry provides currentRegistry) {
                        MyApplicationTheme {
                            SmartStudyApp(viewModel = currentVm)
                        }
                    }
                }
            }

            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("dashboard_screen").fetchSemanticsNodes().isNotEmpty()
            }

            // 1. Start a task-bound active Pomodoro session and verify auto-open.
            composeTestRule.runOnUiThread {
                vm1.startPomodoroForTask(task, expectedGeneration = 0L, durationMinutes = 10)
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("pomodoro_dialog").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(taskId, vm1.activePomodoroTask.value?.id)

            // 2. Minimize/dismiss the dialog via the close button.
            composeTestRule.onNodeWithTag("close_pomodoro_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("pomodoro_dialog").fetchSemanticsNodes().isEmpty() &&
                    composeTestRule.onAllNodesWithTag("pomodoro_active_pill").fetchSemanticsNodes().isNotEmpty()
            }

            // 3. Save both Compose rememberSaveable state and ViewModel SavedStateHandle bundle.
            val savedUiState = composeTestRule.runOnUiThread {
                registry1.performSave()
            }
            val savedVmBundle = savedState1.savedStateProvider().saveState()
            composeTestRule.runOnUiThread {
                showApp = false
            }
            composeTestRule.waitForIdle()
            store1.clear()

            // Advance monotonic clock while process is dead.
            fakeClockMs.addAndGet(30_000L)

            // 4. Create a genuinely fresh StudyViewModel with the saved bundle and a gated snapshot dispatcher.
            val savedState2 = SavedStateHandle.createHandle(savedVmBundle, null)
            assertTrue(savedState2.get<Boolean>("pomodoro_has_active_session") == true)
            val repository2 = StudyRepository(db, gatedDispatcher)
            val (vm2, createdStore2) = createViewModel(
                repository = repository2,
                savedStateHandle = savedState2,
                pomodoroClock = fakeClock
            )
            store2 = createdStore2

            // 5. Verify restored session initially has no rebound task.
            assertTrue(vm2.hasActivePomodoroSession.value)
            assertTrue(vm2.isPomodoroRunning.value)
            assertNull(vm2.activePomodoroTask.value)

            val registry2 = SaveableStateRegistry(restoredValues = savedUiState) { true }
            composeTestRule.runOnUiThread {
                currentVm = vm2
                currentRegistry = registry2
                showApp = true
            }
            composeTestRule.waitForIdle()

            // While snapshot is still loading (activePomodoroTask == null), dialog must stay closed.
            assertNull(vm2.activePomodoroTask.value)
            composeTestRule.onAllNodesWithTag("pomodoro_dialog").assertCountEquals(0)

            // 6. Release gated dispatcher to deliver Ready snapshot containing the matching task.
            gatedDispatcher.release()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm2.activePomodoroTask.value?.id == taskId &&
                    composeTestRule.onAllNodesWithTag("dashboard_screen").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.waitForIdle()

            // 7 & 8. Verify the task is rebound AND the dialog remains minimized.
            assertEquals(taskId, vm2.activePomodoroTask.value?.id)
            assertEquals(570, vm2.pomodoroRemainingSeconds.value)
            composeTestRule.onAllNodesWithTag("pomodoro_dialog").assertCountEquals(0)
            composeTestRule.onNodeWithTag("pomodoro_active_pill").assertIsDisplayed()

            // 9. Explicit user interaction with the Pomodoro pill still reopens the dialog.
            composeTestRule.onNodeWithTag("pomodoro_active_pill").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("pomodoro_dialog").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("pomodoro_dialog").assertIsDisplayed()
        } finally {
            gatedDispatcher.release()
            store1.clear()
            store2?.clear()
        }
    }

    @Test
    fun mainActivity_taskDialogDraftSurvivesProcessRecreationAndSubjectsUpdateKeepsSelectedSubject(): Unit = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now().toString()
        seedDataset(db, tag = "TaskUiRestore", today = today, loggedMinutes = 0)
        // Ensure a second subject exists so we can verify subject selection isn't reset by subjects emission.
        db.subjectDao().insertAll(
            listOf(
                SubjectEntity(
                    id = "chemistry",
                    name = "Chemistry",
                    colorHex = "#10B981",
                    iconName = "science",
                    totalChapters = 10,
                    completedChapters = 0,
                    priorityScore = 4
                )
            )
        )
        val repository1 = StudyRepository(db)
        val savedState1 = SavedStateHandle()
        val (vm1, store1) = createViewModel(
            repository = repository1,
            savedStateHandle = savedState1
        )
        val registry1 = SaveableStateRegistry(restoredValues = null) { true }
        var showApp by mutableStateOf(true)
        var currentVm by mutableStateOf(vm1)
        var currentRegistry by mutableStateOf(registry1)
        var store2: ViewModelStore? = null

        try {
            composeTestRule.setContent {
                if (showApp) {
                    CompositionLocalProvider(LocalSaveableStateRegistry provides currentRegistry) {
                        MyApplicationTheme {
                            SmartStudyApp(viewModel = currentVm)
                        }
                    }
                }
            }

            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("dashboard_screen").fetchSemanticsNodes().isNotEmpty()
            }

            composeTestRule.runOnUiThread {
                vm1.openCreateTaskDialog(expectedGeneration = 0L, date = today, time = "15:00")
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("create_task_dialog").fetchSemanticsNodes().isNotEmpty()
            }

            composeTestRule.onNodeWithTag("new_task_title_input").performTextReplacement("Organic Reaction Mechanisms")
            composeTestRule.onNodeWithText("Task Type").performScrollTo()
            composeTestRule.onNodeWithTag("subject_chip_chemistry").performScrollTo().performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm1.taskDialogState.value?.draft?.subjectId == "chemistry"
            }
            assertEquals("chemistry", vm1.taskDialogState.value?.draft?.subjectId)

            // Updating subjects list in Room must NOT reset user's selected subject.
            db.subjectDao().insertAll(
                listOf(
                    SubjectEntity(
                        id = "biology",
                        name = "Biology",
                        colorHex = "#F59E0B",
                        iconName = "biotech",
                        totalChapters = 10,
                        completedChapters = 0,
                        priorityScore = 3
                    )
                )
            )
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("subject_chip_biology").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals("chemistry", vm1.taskDialogState.value?.draft?.subjectId)
            assertEquals("Organic Reaction Mechanisms", vm1.taskDialogState.value?.draft?.title)

            // Simulate process death and fresh ViewModel recreation with saved bundle.
            val savedUiState = composeTestRule.runOnUiThread { registry1.performSave() }
            val savedVmBundle = savedState1.savedStateProvider().saveState()
            composeTestRule.runOnUiThread { showApp = false }
            composeTestRule.waitForIdle()
            store1.clear()

            val savedState2 = SavedStateHandle.createHandle(savedVmBundle, null)
            val (vm2, createdStore2) = createViewModel(
                repository = StudyRepository(db),
                savedStateHandle = savedState2
            )
            store2 = createdStore2
            val registry2 = SaveableStateRegistry(restoredValues = savedUiState) { true }
            composeTestRule.runOnUiThread {
                currentVm = vm2
                currentRegistry = registry2
                showApp = true
            }

            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("create_task_dialog").fetchSemanticsNodes().isNotEmpty() &&
                    vm2.taskDialogState.value?.awaitingGenerationRebind == false
            }
            assertEquals("Organic Reaction Mechanisms", vm2.taskDialogState.value?.draft?.title)
            assertEquals("chemistry", vm2.taskDialogState.value?.draft?.subjectId)
            composeTestRule.onNodeWithTag("new_task_title_input").assertTextContains("Organic Reaction Mechanisms")

            // Dirty Cancel requests discard confirmation; Keep Editing keeps draft; Discard clears dialog.
            composeTestRule.onNodeWithTag("cancel_task_dialog_button").performScrollTo().performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("task_discard_confirmation_dialog").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("keep_editing_task_button").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onAllNodesWithTag("task_discard_confirmation_dialog").assertCountEquals(0)
            assertEquals("Organic Reaction Mechanisms", vm2.taskDialogState.value?.draft?.title)

            composeTestRule.onNodeWithTag("cancel_task_dialog_button").performScrollTo().performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("confirm_discard_task_button").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("confirm_discard_task_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("create_task_dialog").fetchSemanticsNodes().isEmpty()
            }
            assertNull(vm2.taskDialogState.value)
            assertNull(savedState2.get<Boolean>("task_dialog_open"))
        } finally {
            store1.clear()
            store2?.clear()
        }
    }

    private class GateableIoDispatcher : CoroutineDispatcher() {
        private val seq = AtomicInteger(0)

        @Volatile
        var gateOnNextDispatch: Pair<CompletableDeferred<Unit>, CompletableDeferred<Unit>>? = null

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            seq.incrementAndGet()
            val gate = gateOnNextDispatch
            if (gate != null) {
                gateOnNextDispatch = null
                Dispatchers.IO.dispatch(context) {
                    gate.first.complete(Unit)
                    runBlocking { gate.second.await() }
                    block.run()
                }
            } else {
                Dispatchers.IO.dispatch(context, block)
            }
        }
    }

    private fun latestShownDialog(): Dialog {
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val shown = ShadowDialog.getShownDialogs().filter { it.isShowing }
        assertTrue("Expected a visible Dialog window", shown.isNotEmpty())
        return shown.last()
    }

    private fun triggerDialogBackPress(dialog: Dialog) {
        composeTestRule.runOnUiThread {
            val now = SystemClock.uptimeMillis()
            dialog.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0))
            dialog.dispatchKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0))
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    private fun triggerDialogOutsideTap(dialog: Dialog) {
        composeTestRule.runOnUiThread {
            val decor = dialog.window?.decorView ?: error("Dialog has no window decorView")
            val now = SystemClock.uptimeMillis()
            val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, -50f, -50f, 0)
            val up = MotionEvent.obtain(now, now, MotionEvent.ACTION_UP, -50f, -50f, 0)
            try {
                decor.dispatchTouchEvent(down)
                decor.dispatchTouchEvent(up)
            } finally {
                down.recycle()
                up.recycle()
            }
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }

    @Test
    fun mainActivity_taskDialogShowsPersistenceErrorAndDisablesSaveWhileSaving(): Unit = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now().toString()
        seedDataset(db, tag = "TaskUiSaveErr", today = today, loggedMinutes = 0)
        val ioDispatcher = GateableIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (vm, store) = createViewModel(repository = repository)

        try {
            composeTestRule.setContent {
                MyApplicationTheme {
                    SmartStudyApp(viewModel = vm)
                }
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("dashboard_screen").fetchSemanticsNodes().isNotEmpty()
            }

            // Force SQLite error on first insert attempt to verify error + retry after pending save.
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_ui_task_insert BEFORE INSERT ON tasks BEGIN SELECT RAISE(ABORT, 'ui_forced_error'); END"
            )

            composeTestRule.runOnUiThread {
                vm.openCreateTaskDialog(expectedGeneration = 0L, date = today, time = "16:30")
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("create_task_dialog").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("new_task_title_input").performTextReplacement("Retry After Failure")

            // Hold the first repository save in flight using a controllable gate.
            val enteredFirstSave = CompletableDeferred<Unit>()
            val releaseFirstSave = CompletableDeferred<Unit>()
            ioDispatcher.gateOnNextDispatch = enteredFirstSave to releaseFirstSave

            composeTestRule.onNodeWithTag("save_new_task_button").performScrollTo().performClick()
            withTimeout(5_000L) { enteredFirstSave.await() }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("task_saving_indicator").fetchSemanticsNodes().isNotEmpty()
            }

            // While saving: indicator visible, Save/Cancel/inputs disabled, Back & outside-tap blocked.
            composeTestRule.onNodeWithTag("task_saving_indicator").assertIsDisplayed()
            composeTestRule.onNodeWithTag("save_new_task_button").assertIsNotEnabled()
            composeTestRule.onNodeWithTag("cancel_task_dialog_button").assertIsNotEnabled()
            composeTestRule.onNodeWithTag("new_task_title_input").assertIsNotEnabled()

            val dialogDuringFirstSave = latestShownDialog()
            triggerDialogBackPress(dialogDuringFirstSave)
            triggerDialogOutsideTap(dialogDuringFirstSave)
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("create_task_dialog").assertIsDisplayed()
            composeTestRule.onAllNodesWithTag("task_discard_confirmation_dialog").assertCountEquals(0)
            assertTrue(vm.taskDialogState.value?.isSaving == true)

            // Release first save -> SQLite trigger fails it, draft stays intact, controls re-enable.
            releaseFirstSave.complete(Unit)
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("task_persistence_error").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("create_task_dialog").assertIsDisplayed()
            composeTestRule.onNodeWithTag("new_task_title_input").assertTextContains("Retry After Failure")
            composeTestRule.onNodeWithTag("task_persistence_error").assertIsDisplayed()
            composeTestRule.onNodeWithTag("save_new_task_button").assertIsEnabled()
            composeTestRule.onNodeWithTag("cancel_task_dialog_button").assertIsEnabled()

            // Drop trigger, hold retry save pending, verify controls disable again, then succeed.
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_ui_task_insert")
            val enteredRetrySave = CompletableDeferred<Unit>()
            val releaseRetrySave = CompletableDeferred<Unit>()
            ioDispatcher.gateOnNextDispatch = enteredRetrySave to releaseRetrySave

            composeTestRule.onNodeWithTag("save_new_task_button").performScrollTo().performClick()
            withTimeout(5_000L) { enteredRetrySave.await() }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("task_saving_indicator").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("save_new_task_button").assertIsNotEnabled()
            releaseRetrySave.complete(Unit)

            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("create_task_dialog").fetchSemanticsNodes().isEmpty()
            }
            assertEquals(1, db.taskDao().getAllTasksSync().count { it.title == "Retry After Failure" })
        } finally {
            ioDispatcher.gateOnNextDispatch = null
            store.clear()
        }
    }

    @Test
    fun mainActivity_taskDialogBackAndOutsideDismissalBehavior(): Unit = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now().toString()
        seedDataset(db, tag = "TaskUiDismiss", today = today, loggedMinutes = 0)
        val ioDispatcher = GateableIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val savedState = SavedStateHandle()
        val (vm, store) = createViewModel(repository = repository, savedStateHandle = savedState)

        try {
            composeTestRule.setContent {
                MyApplicationTheme {
                    SmartStudyApp(viewModel = vm)
                }
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("dashboard_screen").fetchSemanticsNodes().isNotEmpty()
            }

            // 1. Clean dialog: Back press closes immediately and clears persisted state.
            composeTestRule.runOnUiThread {
                vm.openCreateTaskDialog(expectedGeneration = 0L, date = today, time = "09:00")
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("create_task_dialog").fetchSemanticsNodes().isNotEmpty()
            }
            triggerDialogBackPress(latestShownDialog())
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("create_task_dialog").fetchSemanticsNodes().isEmpty()
            }
            assertNull(vm.taskDialogState.value)
            assertNull(savedState.get<Boolean>("task_dialog_open"))

            // 2. Clean dialog: outside tap closes immediately and clears persisted state.
            composeTestRule.runOnUiThread {
                vm.openCreateTaskDialog(expectedGeneration = 0L, date = today, time = "10:00")
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("create_task_dialog").fetchSemanticsNodes().isNotEmpty()
            }
            triggerDialogOutsideTap(latestShownDialog())
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("create_task_dialog").fetchSemanticsNodes().isEmpty()
            }
            assertNull(vm.taskDialogState.value)
            assertNull(savedState.get<Boolean>("task_dialog_open"))

            // 3. Dirty dialog: Back press opens discard confirmation; Keep Editing preserves draft.
            composeTestRule.runOnUiThread {
                vm.openCreateTaskDialog(expectedGeneration = 0L, date = today, time = "11:00")
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("create_task_dialog").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("new_task_title_input").performTextReplacement("Dirty Dismiss Draft")
            assertTrue(vm.taskDialogState.value!!.isDirty)

            triggerDialogBackPress(latestShownDialog())
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("task_discard_confirmation_dialog").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("keep_editing_task_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("task_discard_confirmation_dialog").fetchSemanticsNodes().isEmpty()
            }
            composeTestRule.onNodeWithTag("create_task_dialog").assertIsDisplayed()
            assertEquals("Dirty Dismiss Draft", vm.taskDialogState.value?.draft?.title)

            // 4. Dirty dialog: outside tap opens discard confirmation; Confirm Discard closes & clears SavedStateHandle.
            triggerDialogOutsideTap(latestShownDialog())
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("task_discard_confirmation_dialog").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("confirm_discard_task_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("create_task_dialog").fetchSemanticsNodes().isEmpty()
            }
            assertNull(vm.taskDialogState.value)
            assertNull(savedState.get<Boolean>("task_dialog_open"))
            assertNull(savedState.get<String>("task_draft_title"))

            // 5. Saving dialog: Back press and outside tap cannot close or trigger discard confirmation.
            composeTestRule.runOnUiThread {
                vm.openCreateTaskDialog(expectedGeneration = 0L, date = today, time = "14:00")
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("create_task_dialog").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("new_task_title_input").performTextReplacement("Saving Guard Draft")
            val enteredSave = CompletableDeferred<Unit>()
            val releaseSave = CompletableDeferred<Unit>()
            ioDispatcher.gateOnNextDispatch = enteredSave to releaseSave

            composeTestRule.onNodeWithTag("save_new_task_button").performScrollTo().performClick()
            withTimeout(5_000L) { enteredSave.await() }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("task_saving_indicator").fetchSemanticsNodes().isNotEmpty()
            }

            val savingDialog = latestShownDialog()
            triggerDialogBackPress(savingDialog)
            triggerDialogOutsideTap(savingDialog)
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("create_task_dialog").assertIsDisplayed()
            composeTestRule.onAllNodesWithTag("task_discard_confirmation_dialog").assertCountEquals(0)
            assertTrue(vm.taskDialogState.value?.isSaving == true)

            releaseSave.complete(Unit)
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("create_task_dialog").fetchSemanticsNodes().isEmpty()
            }
            assertTrue(db.taskDao().getAllTasksSync().any { it.title == "Saving Guard Draft" })
        } finally {
            ioDispatcher.gateOnNextDispatch = null
            store.clear()
        }
    }

    @Test
    fun mainActivity_backlogDialogShowsPersistenceErrorAndDisablesSaveWhileSaving(): Unit = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now().toString()
        seedDataset(db, tag = "BacklogUiSaveErr", today = today, loggedMinutes = 0, extraBacklogs = 0)
        val ioDispatcher = GateableIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (vm, store) = createViewModel(repository = repository)

        try {
            composeTestRule.setContent {
                MyApplicationTheme {
                    SmartStudyApp(viewModel = vm)
                }
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("dashboard_screen").fetchSemanticsNodes().isNotEmpty()
            }

            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_ui_backlog_insert BEFORE INSERT ON backlogs BEGIN SELECT RAISE(ABORT, 'ui_backlog_error'); END"
            )

            composeTestRule.runOnUiThread {
                vm.openAddBacklogDialog(expectedGeneration = 0L)
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("add_backlog_dialog").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("backlog_chapter_input").performTextReplacement("Rotational Dynamics")
            composeTestRule.onNodeWithTag("backlog_topic_input").performTextReplacement("Parallel Axis Theorem")

            val enteredFirstSave = CompletableDeferred<Unit>()
            val releaseFirstSave = CompletableDeferred<Unit>()
            ioDispatcher.gateOnNextDispatch = enteredFirstSave to releaseFirstSave

            composeTestRule.onNodeWithTag("save_backlog_button").performScrollTo().performClick()
            withTimeout(5_000L) { enteredFirstSave.await() }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("backlog_saving_indicator").fetchSemanticsNodes().isNotEmpty()
            }

            // While saving: indicator visible, Save/Cancel/inputs disabled, Back & outside-tap blocked.
            composeTestRule.onNodeWithTag("backlog_saving_indicator").assertIsDisplayed()
            composeTestRule.onNodeWithTag("save_backlog_button").assertIsNotEnabled()
            composeTestRule.onNodeWithTag("backlog_cancel_button").assertIsNotEnabled()
            composeTestRule.onNodeWithTag("backlog_chapter_input").assertIsNotEnabled()
            composeTestRule.onNodeWithTag("backlog_topic_input").assertIsNotEnabled()

            val dialogDuringSave = latestShownDialog()
            triggerDialogBackPress(dialogDuringSave)
            triggerDialogOutsideTap(dialogDuringSave)
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("add_backlog_dialog").assertIsDisplayed()
            composeTestRule.onAllNodesWithTag("backlog_discard_confirmation_dialog").assertCountEquals(0)
            assertTrue(vm.backlogDialogState.value?.isSaving == true)

            // Release first save -> SQLite trigger fails it, draft stays intact, controls re-enable.
            releaseFirstSave.complete(Unit)
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("backlog_persistence_error").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("add_backlog_dialog").assertIsDisplayed()
            composeTestRule.onNodeWithTag("backlog_chapter_input").assertTextContains("Rotational Dynamics")
            composeTestRule.onNodeWithTag("backlog_topic_input").assertTextContains("Parallel Axis Theorem")
            composeTestRule.onNodeWithTag("backlog_persistence_error").assertIsDisplayed()
            composeTestRule.onNodeWithTag("save_backlog_button").assertIsEnabled()
            composeTestRule.onNodeWithTag("backlog_cancel_button").assertIsEnabled()
            composeTestRule.onNodeWithTag("backlog_chapter_input").assertIsEnabled()
            composeTestRule.onNodeWithTag("backlog_topic_input").assertIsEnabled()

            // Drop trigger, hold retry pending, verify disabled again, then succeed with exactly 1 row.
            db.openHelper.writableDatabase.execSQL("DROP TRIGGER fail_ui_backlog_insert")
            val enteredRetrySave = CompletableDeferred<Unit>()
            val releaseRetrySave = CompletableDeferred<Unit>()
            ioDispatcher.gateOnNextDispatch = enteredRetrySave to releaseRetrySave

            composeTestRule.onNodeWithTag("save_backlog_button").performScrollTo().performClick()
            withTimeout(5_000L) { enteredRetrySave.await() }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("backlog_saving_indicator").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("save_backlog_button").assertIsNotEnabled()
            releaseRetrySave.complete(Unit)

            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("add_backlog_dialog").fetchSemanticsNodes().isEmpty()
            }
            val matches = db.backlogDao().getAllBacklogsSync().filter {
                it.chapterName == "Rotational Dynamics" && it.topicTitle == "Parallel Axis Theorem"
            }
            assertEquals(1, matches.size)
            assertTrue(matches.single().id.startsWith("bl_"))
        } finally {
            ioDispatcher.gateOnNextDispatch = null
            store.clear()
        }
    }

    @Test
    fun mainActivity_backlogDialogBackAndOutsideDismissalBehavior(): Unit = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now().toString()
        seedDataset(db, tag = "BacklogUiDismiss", today = today, loggedMinutes = 0, extraBacklogs = 0)
        val ioDispatcher = GateableIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val savedState = SavedStateHandle()
        val (vm, store) = createViewModel(repository = repository, savedStateHandle = savedState)

        try {
            composeTestRule.setContent {
                MyApplicationTheme {
                    SmartStudyApp(viewModel = vm)
                }
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("dashboard_screen").fetchSemanticsNodes().isNotEmpty()
            }

            // 1. Clean dialog: Back press closes immediately and clears persisted state.
            composeTestRule.runOnUiThread { vm.openAddBacklogDialog(expectedGeneration = 0L) }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("add_backlog_dialog").fetchSemanticsNodes().isNotEmpty()
            }
            triggerDialogBackPress(latestShownDialog())
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("add_backlog_dialog").fetchSemanticsNodes().isEmpty()
            }
            assertNull(vm.backlogDialogState.value)
            assertNull(savedState.get<Boolean>("backlog_dialog_open"))

            // 2. Clean dialog: outside tap closes immediately and clears persisted state.
            composeTestRule.runOnUiThread { vm.openAddBacklogDialog(expectedGeneration = 0L) }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("add_backlog_dialog").fetchSemanticsNodes().isNotEmpty()
            }
            triggerDialogOutsideTap(latestShownDialog())
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("add_backlog_dialog").fetchSemanticsNodes().isEmpty()
            }
            assertNull(vm.backlogDialogState.value)
            assertNull(savedState.get<Boolean>("backlog_dialog_open"))

            // 3. Dirty dialog: Back press opens discard confirmation; Keep Editing preserves all draft fields.
            composeTestRule.runOnUiThread { vm.openAddBacklogDialog(expectedGeneration = 0L) }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("add_backlog_dialog").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("backlog_chapter_input").performTextReplacement("Wave Optics")
            composeTestRule.onNodeWithTag("backlog_topic_input").performTextReplacement("Young Double Slit")
            assertTrue(vm.backlogDialogState.value!!.isDirty)

            triggerDialogBackPress(latestShownDialog())
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("backlog_discard_confirmation_dialog").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("keep_editing_backlog_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("backlog_discard_confirmation_dialog").fetchSemanticsNodes().isEmpty()
            }
            composeTestRule.onNodeWithTag("add_backlog_dialog").assertIsDisplayed()
            assertEquals("Wave Optics", vm.backlogDialogState.value?.draft?.chapter)
            assertEquals("Young Double Slit", vm.backlogDialogState.value?.draft?.topic)

            // 4. Dirty dialog: outside tap opens discard confirmation; Confirm Discard clears ALL SavedStateHandle keys.
            triggerDialogOutsideTap(latestShownDialog())
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("backlog_discard_confirmation_dialog").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("confirm_discard_backlog_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("add_backlog_dialog").fetchSemanticsNodes().isEmpty()
            }
            assertNull(vm.backlogDialogState.value)
            assertTrue("Expected all backlog SavedStateHandle keys removed", savedState.keys().none { it.startsWith("backlog_") })

            // 5. Saving dialog: Back press and outside tap cannot close or trigger discard confirmation.
            composeTestRule.runOnUiThread { vm.openAddBacklogDialog(expectedGeneration = 0L) }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("add_backlog_dialog").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("backlog_chapter_input").performTextReplacement("Magnetism")
            composeTestRule.onNodeWithTag("backlog_topic_input").performTextReplacement("Biot Savart Law")

            val enteredSave = CompletableDeferred<Unit>()
            val releaseSave = CompletableDeferred<Unit>()
            ioDispatcher.gateOnNextDispatch = enteredSave to releaseSave

            composeTestRule.onNodeWithTag("save_backlog_button").performScrollTo().performClick()
            withTimeout(5_000L) { enteredSave.await() }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("backlog_saving_indicator").fetchSemanticsNodes().isNotEmpty()
            }

            val savingDialog = latestShownDialog()
            triggerDialogBackPress(savingDialog)
            triggerDialogOutsideTap(savingDialog)
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("add_backlog_dialog").assertIsDisplayed()
            composeTestRule.onAllNodesWithTag("backlog_discard_confirmation_dialog").assertCountEquals(0)
            assertTrue(vm.backlogDialogState.value?.isSaving == true)

            releaseSave.complete(Unit)
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("add_backlog_dialog").fetchSemanticsNodes().isEmpty()
            }
            assertTrue(db.backlogDao().getAllBacklogsSync().any { it.topicTitle == "Biot Savart Law" })
        } finally {
            ioDispatcher.gateOnNextDispatch = null
            store.clear()
        }
    }

    @Test
    fun mainActivity_backlogDialogDraftSurvivesProcessRecreationAndSubjectsUpdateKeepsSelectedSubject(): Unit = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now().toString()
        seedDataset(db, tag = "BacklogUiRestore", today = today, loggedMinutes = 0, extraBacklogs = 0)
        db.subjectDao().insertAll(
            listOf(
                SubjectEntity(
                    id = "chemistry",
                    name = "Chemistry",
                    colorHex = "#10B981",
                    iconName = "science",
                    totalChapters = 10,
                    completedChapters = 0,
                    priorityScore = 4
                )
            )
        )
        val savedState1 = SavedStateHandle()
        val (vm1, store1) = createViewModel(
            repository = StudyRepository(db),
            savedStateHandle = savedState1
        )
        val registry1 = SaveableStateRegistry(restoredValues = null) { true }
        var showApp by mutableStateOf(true)
        var currentVm by mutableStateOf(vm1)
        var currentRegistry by mutableStateOf(registry1)
        var store2: ViewModelStore? = null

        try {
            composeTestRule.setContent {
                if (showApp) {
                    CompositionLocalProvider(LocalSaveableStateRegistry provides currentRegistry) {
                        MyApplicationTheme {
                            SmartStudyApp(viewModel = currentVm)
                        }
                    }
                }
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("dashboard_screen").fetchSemanticsNodes().isNotEmpty()
            }

            composeTestRule.runOnUiThread { vm1.openAddBacklogDialog(expectedGeneration = 0L) }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("add_backlog_dialog").fetchSemanticsNodes().isNotEmpty()
            }

            composeTestRule.onNodeWithTag("backlog_chapter_input").performTextReplacement("Electrostatics")
            composeTestRule.onNodeWithTag("backlog_topic_input").performTextReplacement("Gauss Law Applications")
            composeTestRule.onNodeWithTag("backlog_subject_chip_chemistry").performScrollTo().performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm1.backlogDialogState.value?.draft?.subjectId == "chemistry"
            }

            // Adding a new subject in Room must NOT reset the user's selected subject.
            db.subjectDao().insertAll(
                listOf(
                    SubjectEntity(
                        id = "biology",
                        name = "Biology",
                        colorHex = "#F59E0B",
                        iconName = "biotech",
                        totalChapters = 10,
                        completedChapters = 0,
                        priorityScore = 3
                    )
                )
            )
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("backlog_subject_chip_biology").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals("chemistry", vm1.backlogDialogState.value?.draft?.subjectId)
            assertEquals("Electrostatics", vm1.backlogDialogState.value?.draft?.chapter)
            assertEquals("Gauss Law Applications", vm1.backlogDialogState.value?.draft?.topic)

            // Simulate process death and fresh ViewModel recreation with saved bundle.
            val savedUiState = composeTestRule.runOnUiThread { registry1.performSave() }
            val savedVmBundle = savedState1.savedStateProvider().saveState()
            composeTestRule.runOnUiThread { showApp = false }
            composeTestRule.waitForIdle()
            store1.clear()

            val savedState2 = SavedStateHandle.createHandle(savedVmBundle, null)
            val (vm2, createdStore2) = createViewModel(
                repository = StudyRepository(db),
                savedStateHandle = savedState2
            )
            store2 = createdStore2
            val registry2 = SaveableStateRegistry(restoredValues = savedUiState) { true }
            composeTestRule.runOnUiThread {
                currentVm = vm2
                currentRegistry = registry2
                showApp = true
            }

            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("add_backlog_dialog").fetchSemanticsNodes().isNotEmpty() &&
                    vm2.backlogDialogState.value?.awaitingGenerationRebind == false
            }
            assertEquals("Electrostatics", vm2.backlogDialogState.value?.draft?.chapter)
            assertEquals("Gauss Law Applications", vm2.backlogDialogState.value?.draft?.topic)
            assertEquals("chemistry", vm2.backlogDialogState.value?.draft?.subjectId)
            composeTestRule.onNodeWithTag("backlog_chapter_input").assertTextContains("Electrostatics")
            composeTestRule.onNodeWithTag("backlog_topic_input").assertTextContains("Gauss Law Applications")
        } finally {
            store1.clear()
            store2?.clear()
        }
    }

    @Test
    fun mainActivity_backlogDialogShowsEmptyAndMissingSubjectNotices(): Unit = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now().toString()
        seedDataset(db, tag = "BacklogUiSubjects", today = today, loggedMinutes = 0, extraBacklogs = 0)
        db.subjectDao().insertAll(
            listOf(
                SubjectEntity(
                    id = "chemistry",
                    name = "Chemistry",
                    colorHex = "#10B981",
                    iconName = "science",
                    totalChapters = 10,
                    completedChapters = 0,
                    priorityScore = 4
                )
            )
        )
        val (vm, store) = createViewModel(repository = StudyRepository(db))

        try {
            composeTestRule.setContent {
                MyApplicationTheme {
                    SmartStudyApp(viewModel = vm)
                }
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("dashboard_screen").fetchSemanticsNodes().isNotEmpty()
            }

            composeTestRule.runOnUiThread { vm.openAddBacklogDialog(expectedGeneration = 0L) }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("add_backlog_dialog").fetchSemanticsNodes().isNotEmpty()
            }

            composeTestRule.onNodeWithTag("backlog_chapter_input").performTextReplacement("Thermodynamics")
            composeTestRule.onNodeWithTag("backlog_topic_input").performTextReplacement("Entropy")
            composeTestRule.onNodeWithTag("backlog_subject_chip_chemistry").performScrollTo().performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.backlogDialogState.value?.draft?.subjectId == "chemistry"
            }

            // Remove selected subject while keeping physics -> missing-subject warning appears and blocks submit.
            val physicsOnly = db.subjectDao().getSubjectById("physics")!!
            db.withTransaction {
                db.subjectDao().deleteAll()
                db.subjectDao().insertAll(listOf(physicsOnly))
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("backlog_missing_subject_warning").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("backlog_missing_subject_warning").assertIsDisplayed()
            composeTestRule.onNodeWithTag("save_backlog_button").performScrollTo().performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("backlog_validation_error").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("backlog_validation_error").assertIsDisplayed()

            // Remove all subjects -> empty subjects notice appears and draft stays intact.
            db.subjectDao().deleteAll()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("backlog_no_subjects_notice").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("backlog_no_subjects_notice").performScrollTo().assertIsDisplayed()
            assertEquals("Thermodynamics", vm.backlogDialogState.value?.draft?.chapter)
            assertEquals("Entropy", vm.backlogDialogState.value?.draft?.topic)
            assertEquals("chemistry", vm.backlogDialogState.value?.draft?.subjectId)
        } finally {
            store.clear()
        }
    }

    @Test
    fun onboardingScreen_defersDashboardNavigationOnRejectionPreservesImportedYearAndIsolatesBackHandler() = runBlocking {
        val db = createDatabase()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val today = LocalDate.now().toString()
        seedDataset(db = db, tag = "OnboardUi", today = today)
        val baseProfile = db.userProfileDao().getProfile()!!
        db.userProfileDao().insertOrUpdate(
            baseProfile.copy(
                displayName = "Student",
                schoolOrCoaching = "Resonance",
                targetExams = "JEE_MAIN,BITSAT",
                targetYear = 2029,
                dailyTargetHours = 8.0f,
                onboardingCompleted = false
            )
        )
        val (vm, store) = createViewModel(repository = StudyRepository(db))

        try {
            composeTestRule.setContent {
                MyApplicationTheme {
                    SmartStudyApp(viewModel = vm)
                }
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("onboarding_screen").fetchSemanticsNodes().isNotEmpty()
            }

            // Imported year 2029 outside 2026..2028 is rendered and selectable.
            composeTestRule.onNodeWithTag("onboarding_year_2029")
                .performScrollTo()
                .assertIsDisplayed()
            composeTestRule.onNodeWithTag("onboarding_exam_BITSAT")
                .performScrollTo()
                .assertIsDisplayed()

            // Blank name triggers inline validation error without leaving onboarding.
            composeTestRule.onNodeWithTag("launch_command_center_button")
                .performScrollTo()
                .performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("onboarding_validation_errors").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("onboarding_screen").assertIsDisplayed()
            assertEquals(0L, vm.onboardingCompletedEvent.value)

            // Fill valid name and reject save via ImportInProgress -> stays on Onboarding with Retry.
            composeTestRule.onNodeWithTag("name_input")
                .performScrollTo()
                .performTextReplacement("Ishaan Verma")
            val importSession = coordinator.beginImport() as ImportBeginResult.Acquired
            try {
                composeTestRule.onNodeWithTag("launch_command_center_button")
                    .performScrollTo()
                    .performClick()
                composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                    vm.onboardingState.value?.persistenceError != null
                }
            } finally {
                coordinator.endImportAfterFailureOrCancellation(importSession.session)
            }
            assertEquals(0L, vm.onboardingCompletedEvent.value)
            assertEquals("Ishaan Verma", vm.onboardingState.value?.draft?.displayName)

            // Wait for Ready snapshot after import release, dismiss snackbar overlay if present, then tap Retry.
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.versionedSnapshotState.value is VersionedSnapshotState.Ready
            }
            val dismissNodes = composeTestRule.onAllNodesWithText("Dismiss").fetchSemanticsNodes()
            if (dismissNodes.isNotEmpty()) {
                composeTestRule.onNodeWithText("Dismiss").performClick()
                composeTestRule.waitForIdle()
            }
            composeTestRule.onNodeWithTag("onboarding_persistence_error")
                .performScrollTo()
                .assertIsDisplayed()
            composeTestRule.onNodeWithTag("onboarding_retry_button")
                .performScrollTo()
                .assertIsDisplayed()
                .performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("dashboard_screen").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals(1L, vm.onboardingCompletedEvent.value)
            val saved = db.userProfileDao().getProfile()!!
            assertTrue(saved.onboardingCompleted)
            assertEquals("Ishaan Verma", saved.displayName)
            assertEquals(2029, saved.targetYear)
            assertEquals("JEE_MAIN,BITSAT", saved.targetExams)
        } finally {
            store.clear()
        }
    }

    @Test
    fun onboardingScreen_backPressWhileIdleDoesNotCrashOrCorruptStateAfterReRunFromSettings() = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now().toString()
        seedDataset(db = db, tag = "OnboardBack", today = today)
        val (vm, store) = createViewModel(repository = StudyRepository(db))

        var backDispatcher: androidx.activity.OnBackPressedDispatcher? = null
        var fellThroughToActivityBack = 0
        try {
            composeTestRule.setContent {
                MyApplicationTheme {
                    val owner = androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current
                    androidx.compose.runtime.DisposableEffect(owner) {
                        backDispatcher = owner?.onBackPressedDispatcher
                        val sentinel = object : androidx.activity.OnBackPressedCallback(true) {
                            override fun handleOnBackPressed() {
                                fellThroughToActivityBack++
                            }
                        }
                        owner?.onBackPressedDispatcher?.addCallback(sentinel)
                        onDispose { sentinel.remove() }
                    }
                    SmartStudyApp(viewModel = vm)
                }
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("dashboard_screen").fetchSemanticsNodes().isNotEmpty()
            }

            // Open Settings and trigger Re-run Onboarding.
            composeTestRule.onNodeWithTag("topbar_settings_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("settings_screen").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("settings_screen")
                .performScrollToNode(hasTestTag("reset_onboarding_button"))
            composeTestRule.onNodeWithTag("reset_onboarding_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("onboarding_screen").fetchSemanticsNodes().isNotEmpty()
            }

            // BackHandler from main shell must NOT be registered while behind the Onboarding gate.
            composeTestRule.runOnUiThread {
                backDispatcher!!.onBackPressed()
            }
            composeTestRule.waitForIdle()
            assertEquals(1, fellThroughToActivityBack)
            assertFalse(db.userProfileDao().getProfile()!!.onboardingCompleted)
            assertNotNull(vm.onboardingState.value)
        } finally {
            store.clear()
        }
    }

    // ---- Phase 3B.3.6: Settings Compose UI Draft Safety Tests ----

    @Test
    fun settingsScreen_editsSurviveProfileEmissionsAndDirtyNavigationRequiresConfirmation() = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now().toString()
        seedDataset(db = db, tag = "SettingsUiDirtyNav", today = today)
        val baseProfile = db.userProfileDao().getProfile()!!
        db.userProfileDao().insertOrUpdate(
            baseProfile.copy(
                displayName = "Original Name",
                schoolOrCoaching = "Original Coaching",
                dailyTargetHours = 6.5f,
                onboardingCompleted = true
            )
        )
        val (vm, store) = createViewModel(repository = StudyRepository(db))
        var backDispatcher: androidx.activity.OnBackPressedDispatcher? = null

        try {
            composeTestRule.setContent {
                MyApplicationTheme {
                    val owner = androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current
                    androidx.compose.runtime.DisposableEffect(owner) {
                        backDispatcher = owner?.onBackPressedDispatcher
                        onDispose {}
                    }
                    SmartStudyApp(viewModel = vm)
                }
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("dashboard_screen").fetchSemanticsNodes().isNotEmpty()
            }

            // Open Settings and edit fields.
            composeTestRule.onNodeWithTag("topbar_settings_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("settings_screen").fetchSemanticsNodes().isNotEmpty() &&
                    vm.settingsState.value != null
            }
            composeTestRule.onNodeWithTag("settings_screen")
                .performScrollToNode(hasTestTag("settings_name_input"))
            composeTestRule.onNodeWithTag("settings_name_input").performTextReplacement("Dirty Draft Name")
            composeTestRule.onNodeWithTag("settings_screen")
                .performScrollToNode(hasTestTag("settings_coaching_input"))
            composeTestRule.onNodeWithTag("settings_coaching_input").performTextReplacement("Dirty Coaching")
            assertTrue(vm.settingsState.value!!.isDirty)

            // Unrelated Room profile emission must NOT overwrite Settings draft.
            db.userProfileDao().insertOrUpdate(
                baseProfile.copy(
                    displayName = "Background Profile",
                    schoolOrCoaching = "Background Coaching",
                    dailyTargetHours = 8.0f,
                    streakCurrent = 99,
                    onboardingCompleted = true
                )
            )
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.uiSnapshotState.value.snapshot?.userProfile?.streakCurrent == 99
            }
            composeTestRule.onNodeWithTag("settings_name_input").assertTextContains("Dirty Draft Name")
            composeTestRule.onNodeWithTag("settings_coaching_input").assertTextContains("Dirty Coaching")

            // 1. Dirty Back press opens discard dialog; Keep Editing preserves draft.
            composeTestRule.runOnUiThread { backDispatcher!!.onBackPressed() }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("settings_discard_dialog").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("settings_discard_cancel_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("settings_discard_dialog").fetchSemanticsNodes().isEmpty()
            }
            composeTestRule.onNodeWithTag("settings_screen").assertIsDisplayed()
            composeTestRule.onNodeWithTag("settings_name_input").assertTextContains("Dirty Draft Name")

            // 2. Dirty top-bar Analytics navigation confirms and lands on Analytics screen.
            composeTestRule.onNodeWithTag("topbar_analytics_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("settings_discard_dialog").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("settings_discard_confirm_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("analytics_screen").fetchSemanticsNodes().isNotEmpty()
            }
            assertNull(vm.settingsState.value)

            // 3. Re-enter Settings, dirty again, test bottom-nav Planner confirmation -> lands on Planner.
            composeTestRule.onNodeWithTag("topbar_settings_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("settings_screen").fetchSemanticsNodes().isNotEmpty() &&
                    vm.settingsState.value != null
            }
            composeTestRule.onNodeWithTag("settings_screen")
                .performScrollToNode(hasTestTag("settings_name_input"))
            composeTestRule.onNodeWithTag("settings_name_input").performTextReplacement("Leave To Planner")
            composeTestRule.onNodeWithTag("nav_planner").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("settings_discard_dialog").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("settings_discard_confirm_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("planner_screen").fetchSemanticsNodes().isNotEmpty()
            }
            assertNull(vm.settingsState.value)

            // 4. Re-enter Settings, dirty again, Back Confirm navigates to Dashboard.
            composeTestRule.onNodeWithTag("topbar_settings_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("settings_screen").fetchSemanticsNodes().isNotEmpty() &&
                    vm.settingsState.value != null
            }
            composeTestRule.onNodeWithTag("settings_screen")
                .performScrollToNode(hasTestTag("settings_name_input"))
            composeTestRule.onNodeWithTag("settings_name_input").performTextReplacement("Leave To Dashboard")
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.settingsState.value?.draft?.displayName == "Leave To Dashboard" &&
                    vm.settingsState.value?.isDirty == true
            }
            composeTestRule.waitForIdle()
            composeTestRule.runOnUiThread { backDispatcher!!.onBackPressed() }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("settings_discard_dialog").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("settings_discard_confirm_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("dashboard_screen").fetchSemanticsNodes().isNotEmpty()
            }
            assertNull(vm.settingsState.value)
        } finally {
            store.clear()
        }
    }

    @Test
    fun settingsScreen_blocksNavWhileSavingShowsSnackbarAfterCommitAndHandlesValidation() = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now().toString()
        seedDataset(db = db, tag = "SettingsUiSaveFlow", today = today)
        val baseProfile = db.userProfileDao().getProfile()!!
        db.userProfileDao().insertOrUpdate(
            baseProfile.copy(
                displayName = "Initial Student",
                schoolOrCoaching = "Initial Coaching",
                dailyTargetHours = 6.5f,
                onboardingCompleted = true
            )
        )
        val ioDispatcher = GateableIoDispatcher()
        val repository = StudyRepository(db, ioDispatcher)
        val (vm, store) = createViewModel(repository = repository)
        var backDispatcher: androidx.activity.OnBackPressedDispatcher? = null

        try {
            composeTestRule.setContent {
                MyApplicationTheme {
                    val owner = androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current
                    androidx.compose.runtime.DisposableEffect(owner) {
                        backDispatcher = owner?.onBackPressedDispatcher
                        onDispose {}
                    }
                    SmartStudyApp(viewModel = vm)
                }
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("dashboard_screen").fetchSemanticsNodes().isNotEmpty()
            }

            composeTestRule.onNodeWithTag("topbar_settings_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("settings_screen").fetchSemanticsNodes().isNotEmpty() &&
                    vm.settingsState.value != null
            }

            // 1. Validation: blank name and coaching display settings_validation_errors without writing to Room.
            composeTestRule.onNodeWithTag("settings_screen")
                .performScrollToNode(hasTestTag("settings_name_input"))
            composeTestRule.onNodeWithTag("settings_name_input").performTextReplacement("   ")
            composeTestRule.onNodeWithTag("settings_screen")
                .performScrollToNode(hasTestTag("settings_coaching_input"))
            composeTestRule.onNodeWithTag("settings_coaching_input").performTextReplacement("   ")
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.settingsState.value?.draft?.schoolOrCoaching == "   "
            }
            composeTestRule.onNodeWithTag("settings_screen")
                .performScrollToNode(hasTestTag("save_profile_button"))
            composeTestRule.onNodeWithTag("save_profile_button")
                .performScrollTo()
                .assertIsDisplayed()
                .performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.settingsState.value?.validationErrors?.isNotEmpty() == true &&
                    composeTestRule.onAllNodesWithTag("settings_validation_errors").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("settings_validation_errors").assertIsDisplayed()
            assertEquals("Initial Student", db.userProfileDao().getProfile()!!.displayName)
            assertEquals(0L, vm.settingsSavedEvent.value)

            // 2. Valid edit with paused IO -> Back & nav blocked, saving indicator visible, no premature snackbar.
            composeTestRule.onNodeWithTag("settings_screen")
                .performScrollToNode(hasTestTag("settings_name_input"))
            composeTestRule.onNodeWithTag("settings_name_input").performTextReplacement("Confirmed Student")
            composeTestRule.onNodeWithTag("settings_screen")
                .performScrollToNode(hasTestTag("settings_coaching_input"))
            composeTestRule.onNodeWithTag("settings_coaching_input").performTextReplacement("Allen Kota")

            val enteredSave = CompletableDeferred<Unit>()
            val releaseSave = CompletableDeferred<Unit>()
            ioDispatcher.gateOnNextDispatch = enteredSave to releaseSave

            composeTestRule.onNodeWithTag("settings_screen")
                .performScrollToNode(hasTestTag("save_profile_button"))
            composeTestRule.onNodeWithTag("save_profile_button")
                .performScrollTo()
                .assertIsDisplayed()
                .performClick()
            withTimeout(5_000L) { enteredSave.await() }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("settings_saving_indicator").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("save_profile_button").assertIsNotEnabled()
            composeTestRule.onNodeWithTag("settings_name_input").assertIsNotEnabled()
            composeTestRule.onNodeWithTag("settings_coaching_input").assertIsNotEnabled()
            composeTestRule.onAllNodesWithText("Profile changes saved.").assertCountEquals(0)

            // Back and tab switches are blocked while saving.
            composeTestRule.runOnUiThread { backDispatcher!!.onBackPressed() }
            composeTestRule.onNodeWithTag("topbar_analytics_button").performClick()
            composeTestRule.onNodeWithTag("nav_planner").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("settings_screen").assertIsDisplayed()
            composeTestRule.onAllNodesWithTag("settings_discard_dialog").assertCountEquals(0)

            // Release save -> snackbar appears strictly after confirmed Room persistence.
            releaseSave.complete(Unit)
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithText("Profile changes saved.").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals("Confirmed Student", db.userProfileDao().getProfile()!!.displayName)
            assertEquals("Allen Kota", db.userProfileDao().getProfile()!!.schoolOrCoaching)
            assertEquals(1L, vm.settingsSavedEvent.value)
            assertFalse(vm.settingsState.value!!.isDirty)
        } finally {
            ioDispatcher.gateOnNextDispatch = null
            store.clear()
        }
    }

    @Test
    fun settingsScreen_resetOnboardingConfirmsWhenDirtyAndKeepsDraftWhenResetFails() = runBlocking {
        val db = createDatabase()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val today = LocalDate.now().toString()
        seedDataset(db = db, tag = "SettingsUiReset", today = today)
        val baseProfile = db.userProfileDao().getProfile()!!
        db.userProfileDao().insertOrUpdate(
            baseProfile.copy(
                displayName = "Keep Name",
                schoolOrCoaching = "Keep Coaching",
                dailyTargetHours = 6.5f,
                onboardingCompleted = true
            )
        )
        val (vm, store) = createViewModel(repository = StudyRepository(db))

        try {
            composeTestRule.setContent {
                MyApplicationTheme {
                    SmartStudyApp(viewModel = vm)
                }
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("dashboard_screen").fetchSemanticsNodes().isNotEmpty()
            }

            composeTestRule.onNodeWithTag("topbar_settings_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("settings_screen").fetchSemanticsNodes().isNotEmpty() &&
                    vm.settingsState.value != null
            }

            composeTestRule.onNodeWithTag("settings_screen")
                .performScrollToNode(hasTestTag("settings_name_input"))
            composeTestRule.onNodeWithTag("settings_name_input").performTextReplacement("Dirty Before Reset")

            // Clicking Re-run Onboarding while dirty requires confirmation.
            composeTestRule.onNodeWithTag("settings_screen")
                .performScrollToNode(hasTestTag("reset_onboarding_button"))
            composeTestRule.onNodeWithTag("reset_onboarding_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("settings_discard_dialog").fetchSemanticsNodes().isNotEmpty()
            }

            // If reset is rejected (import active), draft must remain intact!
            val importSession = coordinator.beginImport() as ImportBeginResult.Acquired
            try {
                composeTestRule.onNodeWithTag("settings_discard_confirm_button").performClick()
                composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                    Shadows.shadowOf(Looper.getMainLooper()).idle()
                    vm.settingsState.value?.persistenceError != null
                }
            } finally {
                coordinator.endImportAfterFailureOrCancellation(importSession.session)
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.versionedSnapshotState.value is VersionedSnapshotState.Ready
            }
            assertEquals("Dirty Before Reset", vm.settingsState.value?.draft?.displayName)
            assertTrue(db.userProfileDao().getProfile()!!.onboardingCompleted)

            // Confirming reset when healthy navigates to Onboarding and clears the Settings draft.
            val dismissNodes = composeTestRule.onAllNodesWithText("Dismiss").fetchSemanticsNodes()
            if (dismissNodes.isNotEmpty()) {
                composeTestRule.onNodeWithText("Dismiss").performClick()
                composeTestRule.waitForIdle()
            }
            composeTestRule.onNodeWithTag("settings_screen")
                .performScrollToNode(hasTestTag("reset_onboarding_button"))
            composeTestRule.onNodeWithTag("reset_onboarding_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("settings_discard_dialog").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("settings_discard_confirm_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("onboarding_screen").fetchSemanticsNodes().isNotEmpty()
            }
            assertNull(vm.settingsState.value)
            assertFalse(db.userProfileDao().getProfile()!!.onboardingCompleted)
        } finally {
            store.clear()
        }
    }

    @Test
    fun settingsScreen_invalidatedSessionShowsReloadLatestAndImportLaunchClearsDraftAndKeys() = runBlocking {
        val db = createDatabase()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val today = LocalDate.now().toString()
        seedDataset(db = db, tag = "SettingsUiStale", today = today)
        val baseProfile = db.userProfileDao().getProfile()!!
        db.userProfileDao().insertOrUpdate(
            baseProfile.copy(
                displayName = "Original Student",
                schoolOrCoaching = "Original Coaching",
                dailyTargetHours = 6.5f,
                onboardingCompleted = true
            )
        )
        val savedState = SavedStateHandle()
        val (vm, store) = createViewModel(repository = StudyRepository(db), savedStateHandle = savedState)

        try {
            composeTestRule.setContent {
                MyApplicationTheme {
                    SmartStudyApp(viewModel = vm)
                }
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("dashboard_screen").fetchSemanticsNodes().isNotEmpty()
            }

            composeTestRule.onNodeWithTag("topbar_settings_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("settings_screen").fetchSemanticsNodes().isNotEmpty() &&
                    vm.settingsState.value != null
            }
            composeTestRule.onNodeWithTag("settings_screen")
                .performScrollToNode(hasTestTag("settings_name_input"))
            composeTestRule.onNodeWithTag("settings_name_input").performTextReplacement("Stale UI Draft")

            // Advance dataset generation to 1.
            val commitSession = coordinator.beginImport() as ImportBeginResult.Acquired
            coordinator.activateImportAndRunTransaction(db, commitSession.session) {
                db.userProfileDao().insertOrUpdate(
                    baseProfile.copy(
                        displayName = "Post-Import Name",
                        schoolOrCoaching = "Post-Import Coaching",
                        dailyTargetHours = 8.0f,
                        onboardingCompleted = true
                    )
                )
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.uiSnapshotState.value.snapshot?.generation == 1L
            }

            // Saving triggers StaleGeneration and renders invalidated UI (Reload Latest, not Retry).
            composeTestRule.onNodeWithTag("settings_screen")
                .performScrollToNode(hasTestTag("save_profile_button"))
            composeTestRule.onNodeWithTag("save_profile_button")
                .performScrollTo()
                .assertIsDisplayed()
                .performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.settingsState.value?.isSessionInvalidated == true &&
                    composeTestRule.onAllNodesWithTag("settings_reload_latest_button").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("settings_reload_latest_button")
                .performScrollTo()
                .assertIsDisplayed()
            composeTestRule.onAllNodesWithTag("settings_retry_button").assertCountEquals(0)
            composeTestRule.onNodeWithTag("save_profile_button")
                .performScrollTo()
                .assertIsNotEnabled()
            composeTestRule.onNodeWithText("Session Outdated").assertIsDisplayed()
            composeTestRule.onNodeWithTag("settings_name_input").assertIsNotEnabled()

            // Clicking Reload Latest discards stale draft and loads post-import profile.
            composeTestRule.onNodeWithTag("settings_reload_latest_button")
                .performScrollTo()
                .performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.settingsState.value?.isSessionInvalidated == false &&
                    vm.settingsState.value?.draft?.displayName == "Post-Import Name"
            }
            composeTestRule.onNodeWithTag("settings_screen")
                .performScrollToNode(hasTestTag("settings_name_input"))
            composeTestRule.onNodeWithTag("settings_name_input").assertTextContains("Post-Import Name")

            // Import launch clears Settings draft state and removes all settings_* SavedStateHandle keys.
            assertTrue(savedState.keys().any { it.startsWith("settings_") })
            composeTestRule.runOnUiThread { assertTrue(vm.requestImportLaunch()) }
            composeTestRule.waitForIdle()
            assertNull(vm.settingsState.value)
            assertTrue(
                "Expected all settings_* SavedStateHandle keys removed",
                savedState.keys().none { it.startsWith("settings_") }
            )
        } finally {
            store.clear()
        }
    }

    @Test
    fun settingsScreen_invalidatedSessionDisablesResetOnboardingButtonWhileReloadRemainsAvailable(): Unit = runBlocking {
        val db = createDatabase()
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val today = LocalDate.now().toString()
        seedDataset(db = db, tag = "SettingsUiStaleResetBtn", today = today)
        val baseProfile = db.userProfileDao().getProfile()!!
        db.userProfileDao().insertOrUpdate(
            baseProfile.copy(
                displayName = "Original Student",
                schoolOrCoaching = "Original Coaching",
                dailyTargetHours = 6.5f,
                onboardingCompleted = true
            )
        )
        val (vm, store) = createViewModel(repository = StudyRepository(db))

        try {
            composeTestRule.setContent {
                MyApplicationTheme {
                    SmartStudyApp(viewModel = vm)
                }
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("dashboard_screen").fetchSemanticsNodes().isNotEmpty()
            }

            composeTestRule.onNodeWithTag("topbar_settings_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("settings_screen").fetchSemanticsNodes().isNotEmpty() &&
                    vm.settingsState.value != null
            }

            composeTestRule.onNodeWithTag("settings_screen")
                .performScrollToNode(hasTestTag("settings_name_input"))
            composeTestRule.onNodeWithTag("settings_name_input").performTextReplacement("Stale Draft")

            // Advance dataset generation to 1 so saving triggers StaleGeneration invalidation.
            val commitSession = coordinator.beginImport() as ImportBeginResult.Acquired
            coordinator.activateImportAndRunTransaction(db, commitSession.session) {
                db.userProfileDao().insertOrUpdate(
                    baseProfile.copy(
                        displayName = "Post-Import Student",
                        schoolOrCoaching = "Post-Import Coaching",
                        dailyTargetHours = 8.0f,
                        onboardingCompleted = true
                    )
                )
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.uiSnapshotState.value.snapshot?.generation == 1L
            }

            composeTestRule.onNodeWithTag("settings_screen")
                .performScrollToNode(hasTestTag("save_profile_button"))
            composeTestRule.onNodeWithTag("save_profile_button")
                .performScrollTo()
                .assertIsDisplayed()
                .performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.settingsState.value?.isSessionInvalidated == true &&
                    composeTestRule.onAllNodesWithTag("settings_reload_latest_button").fetchSemanticsNodes().isNotEmpty()
            }

            // Reload Latest remains visible and enabled.
            composeTestRule.onNodeWithTag("settings_reload_latest_button")
                .performScrollTo()
                .assertIsDisplayed()
                .assertIsEnabled()

            // Re-run Onboarding button must be disabled and clicking it cannot trigger reset or navigate.
            composeTestRule.onNodeWithTag("settings_screen")
                .performScrollToNode(hasTestTag("reset_onboarding_button"))
            composeTestRule.onNodeWithTag("reset_onboarding_button")
                .performScrollTo()
                .assertIsDisplayed()
                .assertIsNotEnabled()
                .performClick()
            composeTestRule.waitForIdle()

            assertNull(vm.resetOnboardingJob)
            assertTrue(db.userProfileDao().getProfile()!!.onboardingCompleted)
            assertTrue(vm.settingsState.value!!.isSessionInvalidated)
            composeTestRule.onNodeWithTag("settings_screen").assertIsDisplayed()
            composeTestRule.onAllNodesWithTag("onboarding_screen").assertCountEquals(0)
        } finally {
            store.clear()
        }
    }

    // ---- Phase 3B.4: Planner Date & TasksScreen Filter Polish UI Tests ----

    @Test
    fun plannerScreen_liveTodayDatePrevNextBoundariesDistantDateHourIndicatorAndEmptyBanner(): Unit = runBlocking {
        var selectedDate by mutableStateOf("2026-12-31")
        var todayDate by mutableStateOf("2026-12-31")
        var currentHour by mutableStateOf(9)
        var tasks by mutableStateOf<List<TaskEntity>>(emptyList())
        var clickedSlot: Pair<String, String>? = null

        composeTestRule.setContent {
            MyApplicationTheme {
                PlannerScreen(
                    selectedDate = selectedDate,
                    todayDate = todayDate,
                    currentHourOverride = currentHour,
                    onSelectDate = { selectedDate = it },
                    tasks = tasks,
                    onToggleTask = {},
                    onStartPomodoro = {},
                    onAddTaskClick = {},
                    onAddTaskAtSlot = { d, t -> clickedSlot = d to t }
                )
            }
        }
        composeTestRule.waitForIdle()

        // Viewing today: Today button disabled, current-hour indicator on 09, empty-day banner visible, slot tappable.
        composeTestRule.onNodeWithTag("planner_today_button").assertIsNotEnabled()
        composeTestRule.onNodeWithTag("date_chip_2026-12-31").assertIsSelected()
        composeTestRule.onNodeWithTag("planner_empty_day_banner").assertIsDisplayed()
        composeTestRule.onNodeWithTag("planner_timeline_list")
            .performScrollToNode(hasTestTag("planner_current_hour_indicator_09"))
        composeTestRule.onNodeWithTag("planner_current_hour_indicator_09").assertIsDisplayed()

        // Advancing live hour moves indicator to 14 without reopening Planner.
        composeTestRule.runOnIdle { currentHour = 14 }
        composeTestRule.waitForIdle()
        composeTestRule.onAllNodesWithTag("planner_current_hour_indicator_09").assertCountEquals(0)
        composeTestRule.onNodeWithTag("planner_timeline_list")
            .performScrollToNode(hasTestTag("planner_current_hour_indicator_14"))
        composeTestRule.onNodeWithTag("planner_current_hour_indicator_14").assertIsDisplayed()

        // Empty slot remains tappable even with empty-day banner shown.
        composeTestRule.onNodeWithTag("planner_timeline_list")
            .performScrollToNode(hasTestTag("empty_slot_08"))
        composeTestRule.onNodeWithTag("empty_slot_08").performClick()
        assertEquals("2026-12-31" to "08:00", clickedSlot)

        // Next day crosses year boundary (2026-12-31 -> 2027-01-01), header shows year, Today button enables.
        composeTestRule.onNodeWithTag("planner_next_day_button").performClick()
        composeTestRule.waitForIdle()
        assertEquals("2027-01-01", selectedDate)
        composeTestRule.onNodeWithTag("planner_header_date").assertTextContains("2027", substring = true)
        composeTestRule.onNodeWithTag("planner_today_button").assertIsEnabled()

        // Previous day crosses back to 2026-12-31.
        composeTestRule.onNodeWithTag("planner_prev_day_button").performClick()
        composeTestRule.waitForIdle()
        assertEquals("2026-12-31", selectedDate)

        // Leap day boundary: 2024-02-28 -> 2024-02-29 -> 2024-03-01.
        composeTestRule.runOnIdle { selectedDate = "2024-02-28" }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("planner_next_day_button").performClick()
        composeTestRule.waitForIdle()
        assertEquals("2024-02-29", selectedDate)
        composeTestRule.onNodeWithTag("date_chip_2024-02-29").assertIsDisplayed().assertIsSelected()
        composeTestRule.onNodeWithTag("planner_header_date").assertTextContains("2024", substring = true)
        composeTestRule.onNodeWithTag("planner_next_day_button").performClick()
        composeTestRule.waitForIdle()
        assertEquals("2024-03-01", selectedDate)

        // Advancing todayDate past midnight updates Today button target to the new day.
        composeTestRule.runOnIdle { todayDate = "2027-01-01" }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("planner_today_button").assertIsEnabled().performClick()
        composeTestRule.waitForIdle()
        assertEquals("2027-01-01", selectedDate)

        // Adding a task hides the empty-day banner.
        composeTestRule.runOnIdle {
            tasks = listOf(
                TaskEntity(
                    id = 701L,
                    subjectId = "physics",
                    title = "Optics Review",
                    scheduledDate = "2027-01-01",
                    scheduledStartTime = "08:00"
                )
            )
        }
        composeTestRule.waitForIdle()
        composeTestRule.onAllNodesWithTag("planner_empty_day_banner").assertCountEquals(0)
        composeTestRule.onNodeWithTag("planner_timeline_list")
            .performScrollToNode(hasTestTag("timeline_task_701"))
        composeTestRule.onNodeWithTag("timeline_task_701").assertIsDisplayed()
    }

    @Test
    fun plannerScreen_datePickerDialogSurvivesStateRestoration() {
        val restorationTester = StateRestorationTester(composeTestRule)
        restorationTester.setContent {
            MyApplicationTheme {
                PlannerScreen(
                    selectedDate = "2026-06-15",
                    todayDate = "2026-06-15",
                    currentHourOverride = 10,
                    onSelectDate = {},
                    tasks = emptyList(),
                    onToggleTask = {},
                    onStartPomodoro = {},
                    onAddTaskClick = {}
                )
            }
        }
        composeTestRule.onNodeWithTag("planner_date_picker_button").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Cancel").assertIsDisplayed()

        restorationTester.emulateSavedInstanceStateRestore()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Cancel").assertIsDisplayed()
        composeTestRule.onNodeWithText("Cancel").performClick()
    }

    @Test
    fun tasksScreen_filtersPersistAcrossTabsClearEmptyStatesCountWordingAndNonClickableBadge(): Unit = runBlocking {
        val db = createDatabase()
        val today = LocalDate.now().toString()
        seedDataset(db = db, tag = "TasksFilterUi", today = today)
        val seededTasks = db.taskDao().getAllTasksSync()
        val firstTask = seededTasks.first()
        db.taskDao().updateTask(
            firstTask.copy(
                title = "Physics Theory Completed",
                subjectId = "physics",
                taskType = "THEORY",
                status = "COMPLETED"
            )
        )
        db.taskDao().insertTask(
            TaskEntity(
                subjectId = "chemistry",
                title = "Chem Revision Task",
                taskType = "REVISION",
                priority = "HIGH",
                status = "PENDING",
                scheduledDate = today,
                scheduledStartTime = "11:00"
            )
        )
        val (vm, store) = createViewModel(repository = StudyRepository(db))

        try {
            composeTestRule.setContent {
                MyApplicationTheme {
                    SmartStudyApp(viewModel = vm)
                }
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("dashboard_screen").fetchSemanticsNodes().isNotEmpty()
            }

            // Navigate to Tasks tab.
            composeTestRule.onNodeWithTag("nav_tasks").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("tasks_screen").fetchSemanticsNodes().isNotEmpty()
            }
            // Count label says "2 tasks", never "active".
            composeTestRule.onNodeWithTag("tasks_count_label").assertTextContains("2 tasks", substring = false)
            composeTestRule.onAllNodesWithTag("tasks_clear_filters_button").assertCountEquals(0)

            // Task-type badge is NOT clickable.
            composeTestRule.onAllNodes(
                hasTestTag("task_type_badge_${firstTask.id}") and hasClickAction()
            ).assertCountEquals(0)

            // Combined filter: THEORY + Physics -> 1 matching task ("Showing 1 of 2 tasks").
            composeTestRule.onNodeWithTag("tasks_category_chip_THEORY").performClick()
            composeTestRule.onNodeWithTag("tasks_subject_chip_physics").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("tasks_count_label").assertTextContains("Showing 1 of 2 tasks")
            composeTestRule.onNodeWithTag("tasks_clear_filters_button").assertIsDisplayed()

            // Switch to Planner and back -> filters persist.
            composeTestRule.onNodeWithTag("nav_planner").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("planner_screen").fetchSemanticsNodes().isNotEmpty()
            }
            // Confirm PlannerScreen has NO filter controls introduced.
            composeTestRule.onAllNodesWithTag("tasks_category_chip_THEORY").assertCountEquals(0)
            composeTestRule.onAllNodesWithTag("tasks_clear_filters_button").assertCountEquals(0)

            composeTestRule.onNodeWithTag("nav_tasks").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("tasks_screen").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals("THEORY", vm.tasksFilterState.value.selectedCategory)
            assertEquals("physics", vm.tasksFilterState.value.selectedSubjectId)
            composeTestRule.onNodeWithTag("tasks_count_label").assertTextContains("Showing 1 of 2 tasks")

            // Combined filter with zero matches (MOCK_TEST + Physics) -> filtered empty state + Clear Filters.
            composeTestRule.onNodeWithTag("tasks_category_chip_MOCK_TEST").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("tasks_empty_filtered").assertIsDisplayed()
            composeTestRule.onNodeWithTag("tasks_empty_clear_filters_button")
                .performScrollTo()
                .assertIsDisplayed()
                .performClick()
            composeTestRule.waitForIdle()
            assertEquals("ALL", vm.tasksFilterState.value.selectedCategory)
            assertNull(vm.tasksFilterState.value.selectedSubjectId)
            composeTestRule.onNodeWithTag("tasks_count_label").assertTextContains("2 tasks", substring = false)
            composeTestRule.onAllNodesWithTag("tasks_empty_filtered").assertCountEquals(0)
            composeTestRule.onAllNodesWithTag("tasks_clear_filters_button").assertCountEquals(0)
        } finally {
            store.clear()
        }
    }

    @Test
    fun subjectsScreen_physicsAbsentFallbackEmptyStatesAndClassReset() {
        var subjectsState by mutableStateOf(emptyList<SubjectEntity>())
        var chaptersState by mutableStateOf(emptyList<ChapterEntity>())
        var selectedSubjectId by mutableStateOf<String?>("physics")
        var selectedClassLevel by mutableStateOf("ALL")

        composeTestRule.setContent {
            MyApplicationTheme {
                SubjectsScreen(
                    subjects = subjectsState,
                    chapters = chaptersState,
                    onSetChapterConfidence = { _, _ -> },
                    onAdvanceChapterStatus = { _ -> },
                    selectedSubjectId = selectedSubjectId,
                    selectedClassLevel = selectedClassLevel,
                    onSelectSubject = { selectedSubjectId = it },
                    onSelectClassLevel = { selectedClassLevel = it }
                )
            }
        }

        // Empty State 1: no subjects at all.
        composeTestRule.onNodeWithTag("subjects_empty_no_subjects").assertIsDisplayed()

        // Fallback when hardcoded "physics" is absent: auto-selects first subject ("chemistry").
        // Empty State 2: valid subject with no chapters.
        composeTestRule.runOnIdle {
            subjectsState = listOf(
                SubjectEntity("chemistry", "Chemistry", "#06B6D4", "flask", 1, 0, 5),
                SubjectEntity("biology", "Biology", "#10B981", "leaf", 1, 0, 4)
            )
            chaptersState = emptyList()
        }
        composeTestRule.onNodeWithTag("subject_tab_chemistry").assertIsSelected()
        composeTestRule.onNodeWithTag("subjects_empty_no_chapters").assertIsDisplayed()

        // Empty State 3: class filter excludes all chapters -> "Show All Classes" resets to ALL.
        composeTestRule.runOnIdle {
            chaptersState = listOf(
                ChapterEntity(
                    id = "ch_chem_11",
                    subjectId = "chemistry",
                    name = "Atomic Structure",
                    classLevel = "11",
                    weightageInTargetExam = "HIGH",
                    status = "NOT_STARTED",
                    confidenceLevel = 3,
                    keyFormulaSummary = "E = h * nu"
                )
            )
            selectedClassLevel = "12"
        }
        composeTestRule.onNodeWithTag("subjects_empty_class_filter").assertIsDisplayed()
        composeTestRule.onNodeWithTag("subjects_screen")
            .performScrollToNode(hasTestTag("subjects_reset_class_filter_button"))
        composeTestRule.onNodeWithTag("subjects_reset_class_filter_button")
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)
            .performClick()
        composeTestRule.waitForIdle()
        assertEquals("ALL", selectedClassLevel)
        composeTestRule.onNodeWithTag("subjects_screen")
            .performScrollToNode(hasTestTag("chapter_card_ch_chem_11"))
        composeTestRule.onNodeWithTag("chapter_card_ch_chem_11").assertIsDisplayed()
    }

    @Test
    fun subjectsScreen_persistsAcrossTabsAndRestoresAccordionState() {
        val db = createDatabase()
        runBlocking {
            db.userProfileDao().insertOrUpdate(
                UserProfileEntity(
                    id = 1L,
                    displayName = "Aarav",
                    grade = "12th",
                    stream = "PCM",
                    targetExams = "JEE",
                    targetYear = 2027,
                    dailyTargetHours = 6.0f,
                    onboardingCompleted = true,
                    lastActiveDate = LocalDate.now().toString()
                )
            )
            db.subjectDao().insertAll(
                listOf(
                    SubjectEntity("chemistry", "Chemistry", "#06B6D4", "flask", 1, 0, 5),
                    SubjectEntity("biology", "Biology", "#10B981", "leaf", 1, 0, 4)
                )
            )
            db.chapterDao().insertAll(
                listOf(
                    ChapterEntity("ch_c1", "chemistry", "Bonding", "11", "HIGH", "NOT_STARTED", 3, "VSEPR"),
                    ChapterEntity("ch_b1", "biology", "Cell Biology", "12", "HIGH", "NOT_STARTED", 4, "ATP synthase")
                )
            )
        }
        val (vm, store) = createViewModel(repository = StudyRepository(db))
        val restorationTester = StateRestorationTester(composeTestRule)

        try {
            restorationTester.setContent {
                MyApplicationTheme {
                    SmartStudyApp(viewModel = vm)
                }
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("dashboard_screen").fetchSemanticsNodes().isNotEmpty()
            }

            // Navigate via topbar Subjects button.
            composeTestRule.onNodeWithTag("topbar_subjects_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("subjects_screen").fetchSemanticsNodes().isNotEmpty()
            }

            // Select Biology, filter Class 12, and expand formula sheet.
            composeTestRule.onNodeWithTag("subject_tab_biology").performClick()
            composeTestRule.onNodeWithTag("subjects_screen")
                .performScrollToNode(hasTestTag("subjects_class_chip_12"))
            composeTestRule.onNodeWithTag("subjects_class_chip_12").performClick()
            composeTestRule.onNodeWithTag("subjects_screen")
                .performScrollToNode(hasTestTag("chapter_expand_button_ch_b1"))
            composeTestRule.onNodeWithTag("chapter_expand_button_ch_b1").performClick()
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("subjects_screen")
                .performScrollToNode(hasTestTag("chapter_formula_sheet_ch_b1"))
            composeTestRule.onNodeWithTag("chapter_formula_sheet_ch_b1").assertIsDisplayed()

            // Switch to Planner and back to Subjects -> ViewModel preserves subject & class filter.
            composeTestRule.onNodeWithTag("nav_planner").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("planner_screen").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("topbar_subjects_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("subjects_screen").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals("biology", vm.subjectsFilterState.value.selectedSubjectId)
            assertEquals("12", vm.subjectsFilterState.value.selectedClassLevel)
            composeTestRule.onNodeWithTag("subjects_screen")
                .performScrollToNode(hasTestTag("subjects_tab_row"))
            composeTestRule.onNodeWithTag("subject_tab_biology").assertIsSelected()
            composeTestRule.onNodeWithTag("subjects_screen")
                .performScrollToNode(hasTestTag("chapter_card_ch_b1"))
            composeTestRule.onNodeWithTag("chapter_card_ch_b1").assertIsDisplayed()

            // Re-expand if needed after tab disposal and verify StateRestorationTester preserves accordion.
            if (composeTestRule.onAllNodesWithTag("chapter_formula_sheet_ch_b1").fetchSemanticsNodes().isEmpty()) {
                composeTestRule.onNodeWithTag("subjects_screen")
                    .performScrollToNode(hasTestTag("chapter_expand_button_ch_b1"))
                composeTestRule.onNodeWithTag("chapter_expand_button_ch_b1").performClick()
                composeTestRule.waitForIdle()
            }
            composeTestRule.onNodeWithTag("subjects_screen")
                .performScrollToNode(hasTestTag("chapter_formula_sheet_ch_b1"))
            composeTestRule.onNodeWithTag("chapter_formula_sheet_ch_b1").assertIsDisplayed()
            restorationTester.emulateSavedInstanceStateRestore()
            composeTestRule.waitForIdle()
            assertEquals("biology", vm.subjectsFilterState.value.selectedSubjectId)
            assertEquals("12", vm.subjectsFilterState.value.selectedClassLevel)
            composeTestRule.onNodeWithTag("subjects_screen")
                .performScrollToNode(hasTestTag("chapter_formula_sheet_ch_b1"))
            composeTestRule.onNodeWithTag("chapter_formula_sheet_ch_b1").assertIsDisplayed()
        } finally {
            store.clear()
        }
    }

    @Test
    fun subjectsScreen_interactionsAccessibilityNonClickableBadgeAndCompactLayout() {
        val subjects = listOf(
            SubjectEntity("sub1", "Physics", "#3B82F6", "bolt", 1, 0, 5),
            SubjectEntity("sub2", "Chemistry", "#06B6D4", "flask", 1, 0, 4),
            SubjectEntity("sub3", "Mathematics", "#8B5CF6", "functions", 1, 0, 4),
            SubjectEntity("sub4", "Biology", "#10B981", "leaf", 1, 0, 3),
            SubjectEntity("sub5", "Computer Science", "#6366F1", "code", 1, 0, 2)
        )
        var chapter by mutableStateOf(
            ChapterEntity(
                id = "ch_compact_1",
                subjectId = "sub1",
                name = "Rotational Motion",
                classLevel = "11",
                weightageInTargetExam = "HIGH",
                status = "NOT_STARTED",
                confidenceLevel = 2,
                keyFormulaSummary = "tau = I * alpha"
            )
        )
        val recordedRatings = mutableListOf<Int>()
        val recordedStatuses = mutableListOf<String>()

        composeTestRule.setContent {
            MyApplicationTheme {
                Box(modifier = Modifier.width(320.dp).height(640.dp)) {
                    SubjectsScreen(
                        subjects = subjects,
                        chapters = listOf(chapter),
                        onSetChapterConfidence = { id, rating ->
                            assertEquals(chapter.id, id)
                            recordedRatings.add(rating)
                            chapter = chapter.copy(confidenceLevel = rating)
                        },
                        onAdvanceChapterStatus = { id ->
                            assertEquals(chapter.id, id)
                            val nextStatus = StudyRepository.nextChapterStatus(chapter.status)
                            recordedStatuses.add(nextStatus)
                            chapter = chapter.copy(status = nextStatus)
                        }
                    )
                }
            }
        }

        // Scrollable LazyRow supports 5 subjects on compact 320.dp width.
        composeTestRule.onNodeWithTag("subject_tab_sub1")
            .assertIsSelected()
            .assertHeightIsAtLeast(48.dp)
        composeTestRule.onNodeWithTag("subjects_tab_row")
            .performScrollToNode(hasTestTag("subject_tab_sub5"))
        composeTestRule.onNodeWithTag("subject_tab_sub5")
            .assertIsDisplayed()
            .assertHeightIsAtLeast(48.dp)

        // Class badge is strictly non-clickable.
        composeTestRule.onNodeWithTag("subjects_screen")
            .performScrollToNode(hasTestTag("chapter_card_ch_compact_1"))
        composeTestRule.onAllNodes(
            hasTestTag("chapter_class_badge_ch_compact_1") and hasClickAction()
        ).assertCountEquals(0)

        // Expand/collapse contentDescription toggles dynamically.
        composeTestRule.onNodeWithTag("subjects_screen")
            .performScrollToNode(hasTestTag("chapter_expand_button_ch_compact_1"))
        composeTestRule.onNodeWithContentDescription("Expand formula sheet for Rotational Motion")
            .assertIsDisplayed()
            .performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("subjects_screen")
            .performScrollToNode(hasTestTag("chapter_formula_sheet_ch_compact_1"))
        composeTestRule.onNodeWithTag("chapter_formula_sheet_ch_compact_1").assertIsDisplayed()
        composeTestRule.onNodeWithContentDescription("Collapse formula sheet for Rotational Motion")
            .assertIsDisplayed()

        // Star buttons 1..5 have >= 48dp touch targets and pass exact rating.
        (1..5).forEach { star ->
            composeTestRule.onNodeWithTag("subjects_screen")
                .performScrollToNode(hasTestTag("chapter_confidence_star_ch_compact_1_$star"))
            composeTestRule.onNodeWithTag("chapter_confidence_star_ch_compact_1_$star")
                .assertWidthIsAtLeast(48.dp)
                .assertHeightIsAtLeast(48.dp)
                .performClick()
            composeTestRule.waitForIdle()
        }
        assertEquals(listOf(1, 2, 3, 4, 5), recordedRatings.take(5))
        composeTestRule.onNodeWithTag("chapter_confidence_star_ch_compact_1_5").assertIsSelected()

        // Status button has >= 48dp touch target and cycles through all 5 statuses.
        recordedStatuses.clear()
        composeTestRule.onNodeWithTag("subjects_screen")
            .performScrollToNode(hasTestTag("chapter_status_button_ch_compact_1"))
        repeat(5) {
            composeTestRule.onNodeWithTag("chapter_status_button_ch_compact_1")
                .assertHeightIsAtLeast(48.dp)
                .performClick()
            composeTestRule.waitForIdle()
        }
        assertEquals(
            listOf(
                "THEORY_IN_PROGRESS",
                "PRACTICE_PENDING",
                "REVISION_PENDING",
                "MASTERED",
                "NOT_STARTED"
            ),
            recordedStatuses
        )
    }

    @Test
    fun subjectsScreen_mainActivityWiresIndependentConfidenceAndStatusIntents() {
        val db = createDatabase()
        runBlocking {
            db.userProfileDao().insertOrUpdate(
                UserProfileEntity(
                    id = 1L,
                    displayName = "Aarav",
                    grade = "12th",
                    stream = "PCM",
                    targetExams = "JEE",
                    targetYear = 2027,
                    dailyTargetHours = 6.0f,
                    onboardingCompleted = true,
                    lastActiveDate = LocalDate.now().toString()
                )
            )
            db.subjectDao().insertAll(
                listOf(
                    SubjectEntity("physics", "Physics", "#3B82F6", "bolt", 1, 0, 5)
                )
            )
            db.chapterDao().insertAll(
                listOf(
                    ChapterEntity("ch_wire_1", "physics", "Electrostatics", "12", "HIGH", "NOT_STARTED", 2, "E = kq/r^2")
                )
            )
        }
        val (vm, store) = createViewModel(repository = StudyRepository(db))

        try {
            composeTestRule.setContent {
                MyApplicationTheme {
                    SmartStudyApp(viewModel = vm)
                }
            }
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("dashboard_screen").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("topbar_subjects_button").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("subjects_screen").fetchSemanticsNodes().isNotEmpty()
            }

            composeTestRule.onNodeWithTag("subjects_screen")
                .performScrollToNode(hasTestTag("chapter_confidence_star_ch_wire_1_5"))
            composeTestRule.onNodeWithTag("chapter_confidence_star_ch_wire_1_5").performClick()
            composeTestRule.onNodeWithTag("subjects_screen")
                .performScrollToNode(hasTestTag("chapter_status_button_ch_wire_1"))
            composeTestRule.onNodeWithTag("chapter_status_button_ch_wire_1").performClick()

            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                val ch = runBlocking { db.chapterDao().getChapterByIdSync("ch_wire_1") }
                val starSelected = runCatching {
                    composeTestRule.onNodeWithTag("chapter_confidence_star_ch_wire_1_5").assertIsSelected()
                    true
                }.getOrDefault(false)
                val statusUpdated = runCatching {
                    composeTestRule.onNodeWithTag("chapter_status_button_ch_wire_1").assertTextContains("In Theory")
                    true
                }.getOrDefault(false)
                ch?.confidenceLevel == 5 && ch.status == "THEORY_IN_PROGRESS" && starSelected && statusUpdated
            }
            composeTestRule.onNodeWithTag("chapter_confidence_star_ch_wire_1_5").assertIsSelected()
            composeTestRule.onNodeWithTag("chapter_status_button_ch_wire_1").assertTextContains("In Theory")
        } finally {
            store.clear()
        }
    }

    @Test
    @Config(sdk = [36], application = Application::class, qualifiers = "w411dp-h891dp")
    fun taskScreens_mainActivityWiresIdBasedToggleAndDeleteAcrossDashboardPlannerAndTasks() {
        val db = createDatabase()
        val today = LocalDate.now().toString()
        val taskId = runBlocking {
            db.userProfileDao().insertOrUpdate(
                UserProfileEntity(
                    id = 1L,
                    displayName = "Aarav",
                    grade = "12th",
                    stream = "PCM",
                    targetExams = "JEE",
                    targetYear = 2027,
                    dailyTargetHours = 6.0f,
                    onboardingCompleted = true,
                    lastActiveDate = today
                )
            )
            db.subjectDao().insertAll(
                listOf(SubjectEntity("physics", "Physics", "#3B82F6", "bolt", 1, 0, 5))
            )
            db.taskDao().insertTask(
                TaskEntity(
                    subjectId = "physics",
                    title = "Wired Task Item",
                    status = "PENDING",
                    scheduledDate = today,
                    scheduledStartTime = "08:00",
                    estimatedMinutes = 30
                )
            )
        }
        val (vm, store) = createViewModel(repository = StudyRepository(db))

        try {
            composeTestRule.setContent {
                MyApplicationTheme {
                    SmartStudyApp(viewModel = vm)
                }
            }

            // 1. DashboardScreen toggle: PENDING -> COMPLETED
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("dashboard_screen").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("dashboard_screen")
                .performScrollToNode(hasTestTag("task_checkbox_$taskId"))
            composeTestRule.onNodeWithTag("task_checkbox_$taskId").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                runBlocking { db.taskDao().getTaskById(taskId)?.status == "COMPLETED" }
            }

            // 2. PlannerScreen toggle: COMPLETED -> PENDING
            composeTestRule.onNodeWithTag("nav_planner").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("planner_screen").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("planner_timeline_list")
                .performScrollToNode(hasTestTag("timeline_task_$taskId"))
            composeTestRule.onNode(
                hasAnyAncestor(hasTestTag("timeline_task_$taskId")) and
                    androidx.compose.ui.test.isToggleable()
            ).performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                runBlocking { db.taskDao().getTaskById(taskId)?.status == "PENDING" }
            }

            // 3. TasksScreen toggle (PENDING -> COMPLETED) and delete
            composeTestRule.onNodeWithTag("nav_tasks").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("tasks_screen").fetchSemanticsNodes().isNotEmpty() &&
                    composeTestRule.onAllNodesWithTag("task_card_$taskId").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNode(
                hasAnyAncestor(hasTestTag("task_card_$taskId")) and
                    androidx.compose.ui.test.isToggleable()
            ).performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                runBlocking { db.taskDao().getTaskById(taskId)?.status == "COMPLETED" } &&
                    composeTestRule.onAllNodes(
                        hasAnyAncestor(hasTestTag("task_card_$taskId")) and
                            hasContentDescription("Pomodoro")
                    ).fetchSemanticsNodes().isEmpty()
            }
            composeTestRule.waitForIdle()
            val deleteNode = composeTestRule.onNode(
                hasAnyAncestor(hasTestTag("task_card_$taskId")) and
                    hasContentDescription("Delete")
            )
            deleteNode.assertIsDisplayed()
            deleteNode.performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                runBlocking { db.taskDao().getTaskById(taskId) == null }
            }
            assertNull(vm.taskDialogState.value)
            assertNull(vm.lastMutationRejection.value)
            assertNull(vm.taskUpdateErrorNotice.value)
            val remainingLogs = runBlocking { db.studyLogDao().getAllLogsSync() }
            assertEquals(1, remainingLogs.size)
            assertNull(remainingLogs.single().taskId)
        } finally {
            store.clear()
        }
    }

    @Test
    @Config(sdk = [36], application = Application::class, qualifiers = "w411dp-h891dp")
    fun backlogScreen_mainActivityWiresIdBasedClearAndSnackbarErrorAck() {
        val db = createDatabase()
        val today = LocalDate.now().toString()
        runBlocking {
            db.userProfileDao().insertOrUpdate(
                UserProfileEntity(
                    id = 1L,
                    displayName = "Aarav",
                    grade = "12th",
                    stream = "PCM",
                    targetExams = "JEE",
                    targetYear = 2027,
                    dailyTargetHours = 6.0f,
                    onboardingCompleted = true,
                    lastActiveDate = today
                )
            )
            db.subjectDao().insertAll(
                listOf(SubjectEntity("physics", "Physics", "#3B82F6", "bolt", 1, 0, 5))
            )
            db.backlogDao().insertAll(
                listOf(
                    BacklogEntity(
                        id = "bl_wire_1",
                        subjectId = "physics",
                        chapterName = "Mechanics",
                        topicTitle = "Wire Clear Success",
                        urgency = "HIGH",
                        difficulty = "MODERATE",
                        estimatedHoursToClear = 2.0f,
                        recoveredHours = 0f,
                        status = "UNRESOLVED",
                        createdReason = "MANUAL_ENTRY",
                        createdAt = 1000L
                    ),
                    BacklogEntity(
                        id = "bl_wire_2",
                        subjectId = "physics",
                        chapterName = "Optics",
                        topicTitle = "Wire Clear Error",
                        urgency = "CRITICAL",
                        difficulty = "HARD",
                        estimatedHoursToClear = 3.0f,
                        recoveredHours = 0f,
                        status = "UNRESOLVED",
                        createdReason = "MANUAL_ENTRY",
                        createdAt = 2000L
                    )
                )
            )
        }
        val (vm, store) = createViewModel(repository = StudyRepository(db))

        try {
            composeTestRule.setContent {
                MyApplicationTheme {
                    SmartStudyApp(viewModel = vm)
                }
            }

            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("nav_backlogs").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNodeWithTag("nav_backlogs").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("backlog_screen").fetchSemanticsNodes().isNotEmpty()
            }
            val backlogList = hasAnyAncestor(hasTestTag("backlog_screen")) and hasScrollAction()
            composeTestRule.onNode(backlogList)
                .performScrollToNode(hasTestTag("backlog_item_bl_wire_1"))
            composeTestRule.onNode(backlogList).performTouchInput { swipeUp(startY = height * 0.7f, endY = height * 0.25f) }
            composeTestRule.waitForIdle()
            composeTestRule.onNodeWithTag("clear_backlog_button_bl_wire_1").assertIsDisplayed().performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                runBlocking { db.backlogDao().getBacklogById("bl_wire_1")?.status == "CLEARED" }
            }
            assertNull(vm.lastMutationRejection.value)
            assertNull(vm.backlogUpdateErrorNotice.value)

            // 2. Non-fatal SQLite ABORT error surfaces Snackbar and Dismiss acknowledges eventId.
            db.openHelper.writableDatabase.execSQL(
                "CREATE TRIGGER fail_backlog_wire_update BEFORE UPDATE ON backlogs BEGIN SELECT RAISE(ABORT, 'disk_full_backlog'); END"
            )
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeTestRule.onAllNodesWithTag("backlog_item_bl_wire_2").fetchSemanticsNodes().isNotEmpty()
            }
            composeTestRule.onNode(backlogList)
                .performScrollToNode(hasTestTag("backlog_item_bl_wire_2"))
            composeTestRule.onNodeWithTag("clear_backlog_button_bl_wire_2").assertIsDisplayed().performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.backlogUpdateErrorNotice.value != null &&
                    composeTestRule.onAllNodesWithText("Couldn't clear backlog. Please try again.").fetchSemanticsNodes().isNotEmpty()
            }
            assertEquals("UNRESOLVED", runBlocking { db.backlogDao().getBacklogById("bl_wire_2")?.status })
            composeTestRule.onNodeWithText("Dismiss").performClick()
            composeTestRule.waitUntil(timeoutMillis = 5_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                vm.backlogUpdateErrorNotice.value == null
            }
        } finally {
            store.clear()
        }
    }
}


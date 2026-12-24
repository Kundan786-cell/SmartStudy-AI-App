package com.example

import android.app.Application
import android.content.Context
import android.content.pm.ApplicationInfo
import android.database.sqlite.SQLiteConstraintException
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.room.Room
import androidx.room.migration.Migration
import androidx.room.testing.MigrationTestHelper
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.data.db.AppDatabase
import com.example.data.db.MutationResult
import com.example.data.db.SnapshotReadResult
import com.example.data.model.BacklogEntity
import com.example.data.model.ChapterEntity
import com.example.data.model.ChatMessageEntity
import com.example.data.model.StudyLogEntity
import com.example.data.model.SubjectEntity
import com.example.data.model.TaskEntity
import com.example.data.model.UserProfileEntity
import com.example.data.model.VersionedSnapshotState
import com.example.data.repository.BacklogCommitStore
import com.example.data.repository.BacklogRecoveryManager
import com.example.data.repository.StudyRepository
import com.example.data.repository.StudyStatsCalculator
import com.example.data.repository.SyllabusData
import com.example.data.repository.TaskValidationResult
import com.example.ui.screens.DashboardScreen
import com.example.ui.screens.PlannerScreen
import com.example.ui.screens.TasksScreen
import com.example.ui.theme.MyApplicationTheme
import com.example.viewmodel.PomodoroClock
import com.example.viewmodel.StudyViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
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
import org.robolectric.annotation.Config
import org.xmlpull.v1.XmlPullParser
import java.io.File
import java.time.LocalDate

@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = Application::class)
class RoomDataIntegrityTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    private lateinit var database: AppDatabase
    private lateinit var repository: StudyRepository

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        repository = StudyRepository(database)
    }

    @After
    fun tearDown() {
        database.close()
    }

    private suspend fun currentGeneration(repo: StudyRepository = repository): Long {
        val snapshot = repo.readVersionedSnapshot()
        check(snapshot is SnapshotReadResult.Available) {
            "Expected available snapshot for generation lookup, got $snapshot"
        }
        return snapshot.generation
    }

    private fun <T> MutationResult<T>.requireSuccess(): T {
        check(this is MutationResult.Success) { "Expected MutationResult.Success, got $this" }
        return value
    }

    private fun <T> SnapshotReadResult<T>.requireAvailable(): T {
        check(this is SnapshotReadResult.Available) { "Expected SnapshotReadResult.Available, got $this" }
        return value
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private suspend fun CoroutineScope.awaitViewModelReady(
        viewModel: StudyViewModel,
        mainDispatcher: TestDispatcher
    ): Job {
        val collectorJob = launch { viewModel.versionedSnapshotState.collect {} }
        withTimeout(5_000L) {
            while (viewModel.versionedSnapshotState.value !is VersionedSnapshotState.Ready) {
                mainDispatcher.scheduler.runCurrent()
                kotlinx.coroutines.delay(5L)
            }
        }
        return collectorJob
    }

    @Test
    fun atomicInitializationRollsBackCompletelyOnMidSeedFailureAndNeverReseedsExistingStudentData() = runBlocking {
        // 1. Failure during initialization must roll back ALL seeded rows atomically
        val result = runCatching {
            repository.initializeDatabaseIfEmptyInternal {
                throw IllegalStateException("Simulated mid-initialization crash")
            }
        }
        assertTrue("Expected simulated seed failure", result.isFailure)
        assertNull(database.userProfileDao().getProfile())
        assertTrue(database.subjectDao().getAllSubjectsSync().isEmpty())
        assertTrue(database.chapterDao().getAllChaptersSync().isEmpty())
        assertTrue(database.taskDao().getTasksFromDateSync("1970-01-01").isEmpty())
        assertTrue(database.backlogDao().getAllBacklogs().first().isEmpty())
        assertTrue(database.studyLogDao().getAllLogsSync().isEmpty())
        assertTrue(database.chatDao().getAllMessages().first().isEmpty())

        // 2. Successful initialization populates all tables atomically with aligned counts
        repository.initializeDatabaseIfEmpty().requireSuccess()
        val seededProfile = database.userProfileDao().getProfile()
        assertNotNull(seededProfile)
        val seededSubjects = database.subjectDao().getAllSubjectsSync().associateBy { it.id }
        val seededChapters = database.chapterDao().getAllChaptersSync()
        assertEquals(22, seededChapters.size)
        assertEquals(9, seededSubjects.getValue("physics").totalChapters)
        assertEquals(3, seededSubjects.getValue("physics").completedChapters)
        assertEquals(6, seededSubjects.getValue("chemistry").totalChapters)
        assertEquals(2, seededSubjects.getValue("chemistry").completedChapters)
        assertEquals(5, seededSubjects.getValue("mathematics").totalChapters)
        assertEquals(2, seededSubjects.getValue("mathematics").completedChapters)
        assertEquals(2, seededSubjects.getValue("biology").totalChapters)
        assertEquals(1, seededSubjects.getValue("biology").completedChapters)

        // 3. Customize student profile and insert custom task; calling initializeDatabaseIfEmpty again must NOT reseed
        repository.updateProfile(
            seededProfile!!.copy(displayName = "Aryan Custom", onboardingCompleted = true),
            expectedGeneration = currentGeneration()
        ).requireSuccess()
        val customTaskId = repository.addTask(
            TaskEntity(
                subjectId = "physics",
                title = "Student Custom Task",
                scheduledDate = "2026-03-10",
                scheduledStartTime = "19:00",
                estimatedMinutes = 45
            ),
            expectedGeneration = currentGeneration()
        ).requireSuccess()

        repository.initializeDatabaseIfEmpty().requireSuccess()
        val preservedProfile = database.userProfileDao().getProfile()
        assertEquals("Aryan Custom", preservedProfile?.displayName)
        assertTrue(preservedProfile?.onboardingCompleted == true)
        assertEquals("Student Custom Task", database.taskDao().getTaskById(customTaskId)?.title)
    }

    @Test
    fun dashboardCrossDayStudyHoursDoNotDoubleCountPriorDayPomodoroLogsInRoom() = runBlocking {
        val yesterday = LocalDate.of(2026, 3, 9)
        val today = LocalDate.of(2026, 3, 10)

        database.userProfileDao().insertOrUpdate(
            UserProfileEntity(id = 1L, displayName = "Aryan", onboardingCompleted = true, lastActiveDate = yesterday.toString())
        )
        val taskId = repository.addTask(
            TaskEntity(
                subjectId = "physics",
                title = "Cross-Day Numericals",
                status = "PENDING",
                scheduledDate = today.toString(),
                scheduledStartTime = "08:00",
                estimatedMinutes = 60,
                actualMinutesSpent = 0
            ),
            expectedGeneration = currentGeneration()
        ).requireSuccess()

        // Studied 25m yesterday via Pomodoro against task scheduled for today
        repository.recordStudySession(taskId, "physics", 25, expectedGeneration = currentGeneration(), today = yesterday).requireSuccess()
        // Student marks the task completed today without a new today session
        val taskAfterYesterday = database.taskDao().getTaskById(taskId)!!
        repository.toggleTaskCompletion(taskAfterYesterday.id, expectedGeneration = currentGeneration(), today = today).requireSuccess()

        val todayTasks = database.taskDao().getTasksForDate(today.toString()).first()
        val todayLogs = database.studyLogDao().getLogsForDate(today.toString()).first()
        val allLogs = database.studyLogDao().getAllLogsSync()
        val allLoggedTaskIds = allLogs.mapNotNull { it.taskId }.toHashSet()

        assertTrue("No study log should be duplicated for today", todayLogs.isEmpty())
        assertEquals(
            "Dashboard today total must be 0m because 25m was logged yesterday",
            0,
            StudyStatsCalculator.calculateTotalStudyMinutes(todayTasks, todayLogs, allLoggedTaskIds)
        )
        assertEquals(
            "Analytics overall total must remain 25m",
            25,
            StudyStatsCalculator.calculateTotalStudyMinutes(
                database.taskDao().getAllTasks().first(),
                allLogs
            )
        )
    }

    @Test
    fun sameDayPendingAndInProgressBacklogTasksPreventDuplicateReplanningInRoom() = runBlocking {
        val today = LocalDate.of(2026, 3, 10)
        database.userProfileDao().insertOrUpdate(
            UserProfileEntity(
                id = 1L,
                productiveTimeSlots = "EARLY_MORNING,EVENING",
                onboardingCompleted = true,
                lastActiveDate = today.toString()
            )
        )
        val backlog = BacklogEntity(
            id = "bl_room_sameday",
            subjectId = "chemistry",
            chapterName = "Equilibrium",
            topicTitle = "Buffer Solutions",
            urgency = "HIGH",
            difficulty = "MODERATE",
            estimatedHoursToClear = 2.0f, // 120m
            recoveredHours = 0f,
            status = "SCHEDULED"
        )
        database.backlogDao().insertBacklog(backlog)

        // Existing today recovery work: 60m PENDING + 30m IN_PROGRESS = 90m already active today
        repository.addTask(
            TaskEntity(
                subjectId = "chemistry",
                title = "Backlog Recovery: Today Part 1",
                status = "PENDING",
                scheduledDate = today.toString(),
                scheduledStartTime = "06:00",
                estimatedMinutes = 60,
                isBacklog = true,
                backlogReferenceId = backlog.id
            ),
            expectedGeneration = currentGeneration()
        ).requireSuccess()
        repository.addTask(
            TaskEntity(
                subjectId = "chemistry",
                title = "Backlog Recovery: Today Part 2",
                status = "IN_PROGRESS",
                scheduledDate = today.toString(),
                scheduledStartTime = "18:00",
                estimatedMinutes = 30,
                isBacklog = true,
                backlogReferenceId = backlog.id
            ),
            expectedGeneration = currentGeneration()
        ).requireSuccess()

        val plan = repository.generateBacklogRecoveryPlan(
            backlogs = listOf(backlog),
            dailyBufferHours = 2.0f,
            today = today
        ).requireAvailable()

        assertEquals(30, plan.totalPlannedMinutes)
        assertEquals(1, plan.scheduledItems.size)
        assertEquals(today.plusDays(1).toString(), plan.scheduledItems[0].dateString)
    }

    @Test
    fun safeTaskDeletionInRoomPreservesStudyLogsAndReconcilesLinkedBacklog() = runBlocking {
        val backlog = BacklogEntity(
            id = "bl_room_delete",
            subjectId = "mathematics",
            chapterName = "Calculus",
            topicTitle = "Definite Integrals",
            urgency = "HIGH",
            difficulty = "MODERATE",
            estimatedHoursToClear = 2.0f,
            recoveredHours = 0f,
            status = "SCHEDULED",
            scheduledRecoveryDate = "2026-03-11"
        )
        database.backlogDao().insertBacklog(backlog)

        val task1Id = repository.addTask(
            TaskEntity(
                subjectId = "mathematics",
                title = "Backlog Recovery: Slot 1",
                status = "PENDING",
                scheduledDate = "2026-03-11",
                scheduledStartTime = "06:00",
                estimatedMinutes = 60,
                isBacklog = true,
                backlogReferenceId = backlog.id
            ),
            expectedGeneration = currentGeneration()
        ).requireSuccess()
        val task2Id = repository.addTask(
            TaskEntity(
                subjectId = "mathematics",
                title = "Backlog Recovery: Slot 2",
                status = "PENDING",
                scheduledDate = "2026-03-13",
                scheduledStartTime = "06:00",
                estimatedMinutes = 60,
                isBacklog = true,
                backlogReferenceId = backlog.id
            ),
            expectedGeneration = currentGeneration()
        ).requireSuccess()
        database.studyLogDao().insertLog(
            StudyLogEntity(
                taskId = task1Id,
                subjectId = "mathematics",
                sessionMinutes = 35,
                sessionDate = "2026-03-10"
            )
        )

        // Delete task 1: log is preserved with taskId = null; backlog updates scheduledRecoveryDate -> 2026-03-13
        val task1 = database.taskDao().getTaskById(task1Id)!!
        repository.deleteTask(task1.id, expectedGeneration = currentGeneration()).requireSuccess()

        assertNull(database.taskDao().getTaskById(task1Id))
        val logsAfterDelete = database.studyLogDao().getAllLogsSync()
        assertEquals(1, logsAfterDelete.size)
        assertNull("Detached historical log must clear dangling taskId", logsAfterDelete[0].taskId)
        assertEquals(35, logsAfterDelete[0].sessionMinutes)
        assertEquals("2026-03-10", logsAfterDelete[0].sessionDate)

        val backlogAfterFirstDelete = database.backlogDao().getBacklogById(backlog.id)!!
        assertEquals("SCHEDULED", backlogAfterFirstDelete.status)
        assertEquals("2026-03-13", backlogAfterFirstDelete.scheduledRecoveryDate)

        // Delete remaining task 2: backlog reverts cleanly from SCHEDULED -> UNRESOLVED with null date
        val task2 = database.taskDao().getTaskById(task2Id)!!
        repository.deleteTask(task2.id, expectedGeneration = currentGeneration()).requireSuccess()

        val backlogAfterSecondDelete = database.backlogDao().getBacklogById(backlog.id)!!
        assertEquals("UNRESOLVED", backlogAfterSecondDelete.status)
        assertNull(backlogAfterSecondDelete.scheduledRecoveryDate)
    }

    @Test
    fun subjectChapterCountsStayConsistentOnReconciliationAndChapterUpdatesWithoutLosingStudentProgress() = runBlocking {
        // Simulate an existing pre-fix database with stale hardcoded subject totals (14/4) and custom student chapter progress
        val customChapters = SyllabusData.getDefaultChapters().map { chapter ->
            if (chapter.id == "phy_11_nlm") chapter.copy(status = "MASTERED", confidenceLevel = 5) else chapter
        }
        database.subjectDao().insertAll(
            listOf(
                SubjectEntity("physics", "Physics", "#3B82F6", "atom", totalChapters = 14, completedChapters = 4, priorityScore = 5),
                SubjectEntity("chemistry", "Chemistry", "#06B6D4", "flask", totalChapters = 16, completedChapters = 6, priorityScore = 4),
                SubjectEntity("mathematics", "Mathematics", "#8B5CF6", "calculator", totalChapters = 16, completedChapters = 5, priorityScore = 5),
                SubjectEntity("biology", "Biology", "#10B981", "dna", totalChapters = 10, completedChapters = 3, priorityScore = 3)
            )
        )
        database.chapterDao().insertAll(customChapters)

        repository.reconcileSubjectCounts(expectedGeneration = currentGeneration()).requireSuccess()

        val reconciledPhysics = database.subjectDao().getSubjectById("physics")!!
        assertEquals(9, reconciledPhysics.totalChapters)
        assertEquals("Must reflect actual mastered count including student's custom phy_11_nlm", 4, reconciledPhysics.completedChapters)

        val preservedStudentChapter = database.chapterDao().getChaptersForSubjectSync("physics")
            .first { it.id == "phy_11_nlm" }
        assertEquals("MASTERED", preservedStudentChapter.status)
        assertEquals(5, preservedStudentChapter.confidenceLevel)

        // Transition another physics chapter to MASTERED via targeted chapter methods -> subject count increments atomically
        val wepChapter = database.chapterDao().getChaptersForSubjectSync("physics")
            .first { it.id == "phy_11_wep" }
        repository.setChapterStatus(wepChapter.id, "MASTERED", expectedGeneration = currentGeneration()).requireSuccess()
        repository.updateChapterConfidence(wepChapter.id, 5, expectedGeneration = currentGeneration()).requireSuccess()

        val updatedPhysics = database.subjectDao().getSubjectById("physics")!!
        assertEquals(9, updatedPhysics.totalChapters)
        assertEquals(5, updatedPhysics.completedChapters)

        // Revert phy_11_wep back -> subject count decrements atomically while preserving confidence
        repository.setChapterStatus(wepChapter.id, "REVISION_PENDING", expectedGeneration = currentGeneration()).requireSuccess()
        assertEquals(5, database.chapterDao().getChapterByIdSync(wepChapter.id)!!.confidenceLevel)
        repository.updateChapterConfidence(wepChapter.id, 4, expectedGeneration = currentGeneration()).requireSuccess()
        val revertedPhysics = database.subjectDao().getSubjectById("physics")!!
        assertEquals(4, revertedPhysics.completedChapters)
        assertEquals(4, database.chapterDao().getChapterByIdSync(wepChapter.id)!!.confidenceLevel)
    }

    @Test
    fun overduePendingWithZeroStudyTimeReconcilesToMissedOnlyOnCommitInRoom() = runBlocking {
        val yesterday = LocalDate.of(2026, 3, 9)
        val today = LocalDate.of(2026, 3, 10)
        database.userProfileDao().insertOrUpdate(
            UserProfileEntity(
                id = 1L,
                productiveTimeSlots = "EARLY_MORNING",
                onboardingCompleted = true,
                lastActiveDate = yesterday.toString()
            )
        )
        val backlog = BacklogEntity(
            id = "bl_room_overdue_pending",
            subjectId = "physics",
            chapterName = "Electrostatics",
            topicTitle = "Gauss Law",
            urgency = "HIGH",
            difficulty = "MODERATE",
            estimatedHoursToClear = 2.0f, // 120m total
            recoveredHours = 1.0f, // 60m already recovered previously -> 60m remaining
            status = "PARTIALLY_RECOVERED",
            scheduledRecoveryDate = yesterday.toString()
        )
        database.backlogDao().insertBacklog(backlog)

        val overdueTaskId = repository.addTask(
            TaskEntity(
                subjectId = "physics",
                title = "Backlog Recovery: Gauss Law",
                status = "PENDING",
                scheduledDate = yesterday.toString(),
                scheduledStartTime = "06:00",
                estimatedMinutes = 60,
                actualMinutesSpent = 0,
                isBacklog = true,
                backlogReferenceId = backlog.id
            ),
            expectedGeneration = currentGeneration()
        ).requireSuccess()

        // 1. Preview generation MUST NOT mutate task status in Room
        val previewPlan = repository.generateBacklogRecoveryPlan(
            backlogs = listOf(backlog),
            dailyBufferHours = 1.5f,
            today = today
        ).requireAvailable()
        assertEquals(1, previewPlan.scheduledItems.size)
        assertEquals(60, previewPlan.totalPlannedMinutes)
        assertEquals("PENDING", database.taskDao().getTaskById(overdueTaskId)?.status)

        // 2. Commit marks old task MISSED, creates 1 replacement (60m), preserves existing recoveredHours (1.0f)
        val commitResult = repository.commitBacklogPlanToTasks(previewPlan, expectedGeneration = currentGeneration()).requireSuccess()
        assertFalse(commitResult.hasPartialFailure)
        assertEquals(1, commitResult.createdTasksCount)
        assertEquals(1, commitResult.reconciledMissedTasksCount)

        val oldTaskAfterCommit = database.taskDao().getTaskById(overdueTaskId)!!
        assertEquals("MISSED", oldTaskAfterCommit.status)

        val allBacklogTasks = database.taskDao().getTasksForBacklogSync(backlog.id)
        val activeTasks = allBacklogTasks.filter { it.status == "PENDING" || it.status == "IN_PROGRESS" }
        assertEquals(1, activeTasks.size)
        assertEquals(60, activeTasks[0].estimatedMinutes)
        assertEquals(today.plusDays(1).toString(), activeTasks[0].scheduledDate)

        val updatedBacklog = database.backlogDao().getBacklogById(backlog.id)!!
        assertEquals(1.0f, updatedBacklog.recoveredHours, 0.001f)
        assertEquals("SCHEDULED", updatedBacklog.status)
        assertEquals(today.plusDays(1).toString(), updatedBacklog.scheduledRecoveryDate)

        // 3. Replanning again does NOT create duplicate recovery work
        val secondPlan = repository.generateBacklogRecoveryPlan(
            backlogs = listOf(updatedBacklog),
            dailyBufferHours = 1.5f,
            today = today
        ).requireAvailable()
        assertTrue(secondPlan.scheduledItems.isEmpty())
    }

    @Test
    fun overdueInProgressAndPartialPomodoroTasksRescheduleInPlaceWithoutDoubleCountingInRoom() = runBlocking {
        val yesterday = LocalDate.of(2026, 3, 9)
        val today = LocalDate.of(2026, 3, 10)
        database.userProfileDao().insertOrUpdate(
            UserProfileEntity(
                id = 1L,
                productiveTimeSlots = "EARLY_MORNING,EVENING",
                onboardingCompleted = true,
                lastActiveDate = yesterday.toString()
            )
        )

        // Case 1: Overdue IN_PROGRESS with 0 actual minutes
        val backlogInProgress = BacklogEntity(
            id = "bl_room_inprog",
            subjectId = "mathematics",
            chapterName = "Matrices",
            topicTitle = "Inverse & Rank",
            estimatedHoursToClear = 1.0f, // 60m
            recoveredHours = 0f,
            status = "SCHEDULED",
            scheduledRecoveryDate = yesterday.toString()
        )
        database.backlogDao().insertBacklog(backlogInProgress)
        val inProgressTaskId = repository.addTask(
            TaskEntity(
                subjectId = "mathematics",
                title = "Backlog Recovery: Inverse & Rank",
                status = "IN_PROGRESS",
                scheduledDate = yesterday.toString(),
                scheduledStartTime = "06:00",
                estimatedMinutes = 60,
                actualMinutesSpent = 0,
                isBacklog = true,
                backlogReferenceId = backlogInProgress.id
            ),
            expectedGeneration = currentGeneration()
        ).requireSuccess()

        // Case 2: Overdue task with 25m Pomodoro logged yesterday (StudyLogEntity + actualMinutesSpent = 25)
        val backlogPartial = BacklogEntity(
            id = "bl_room_partial_log",
            subjectId = "physics",
            chapterName = "Optics",
            topicTitle = "Prism Dispersion",
            estimatedHoursToClear = 1.0f, // 60m total
            recoveredHours = 0f,
            status = "SCHEDULED",
            scheduledRecoveryDate = yesterday.toString()
        )
        database.backlogDao().insertBacklog(backlogPartial)
        val partialTaskId = repository.addTask(
            TaskEntity(
                subjectId = "physics",
                title = "Backlog Recovery: Prism Dispersion",
                status = "PENDING",
                scheduledDate = yesterday.toString(),
                scheduledStartTime = "18:00",
                estimatedMinutes = 60,
                actualMinutesSpent = 0,
                isBacklog = true,
                backlogReferenceId = backlogPartial.id
            ),
            expectedGeneration = currentGeneration()
        ).requireSuccess()
        repository.recordStudySession(partialTaskId, "physics", 25, expectedGeneration = currentGeneration(), today = yesterday).requireSuccess()

        // Case 3: Overdue PENDING task with actualMinutesSpent = 0 BUT historical StudyLogEntity = 20m
        val backlogLogOnly = BacklogEntity(
            id = "bl_room_log_only",
            subjectId = "chemistry",
            chapterName = "Kinetics",
            topicTitle = "First Order Rate",
            estimatedHoursToClear = 1.0f,
            recoveredHours = 0f,
            status = "SCHEDULED",
            scheduledRecoveryDate = yesterday.toString()
        )
        database.backlogDao().insertBacklog(backlogLogOnly)
        val logOnlyTaskId = repository.addTask(
            TaskEntity(
                subjectId = "chemistry",
                title = "Backlog Recovery: First Order Rate",
                status = "PENDING",
                scheduledDate = yesterday.toString(),
                scheduledStartTime = "07:00",
                estimatedMinutes = 60,
                actualMinutesSpent = 0,
                isBacklog = true,
                backlogReferenceId = backlogLogOnly.id
            ),
            expectedGeneration = currentGeneration()
        ).requireSuccess()
        database.studyLogDao().insertLog(
            StudyLogEntity(
                taskId = logOnlyTaskId,
                subjectId = "chemistry",
                sessionMinutes = 20,
                sessionDate = yesterday.toString()
            )
        )

        val plan = repository.generateBacklogRecoveryPlan(
            backlogs = listOf(backlogInProgress, backlogPartial, backlogLogOnly),
            dailyBufferHours = 3.0f,
            today = today
        ).requireAvailable()

        assertTrue("None of the 3 partial/in-progress tasks may be marked MISSED", plan.missedTaskIdsByBacklog.isEmpty())
        assertEquals(3, plan.scheduledItems.size)
        assertEquals(
            setOf(inProgressTaskId, partialTaskId, logOnlyTaskId),
            plan.scheduledItems.mapNotNull { it.rescheduleTaskId }.toSet()
        )

        val commitResult = repository.commitBacklogPlanToTasks(plan, expectedGeneration = currentGeneration()).requireSuccess()
        assertFalse(commitResult.hasPartialFailure)
        assertEquals(0, commitResult.createdTasksCount)
        assertEquals(3, commitResult.rescheduledTasksCount)

        // Verify original IDs, actualMinutesSpent, and StudyLogEntity rows preserved in Room
        val resInProg = database.taskDao().getTaskById(inProgressTaskId)!!
        assertEquals("IN_PROGRESS", resInProg.status)
        assertEquals(today.plusDays(1).toString(), resInProg.scheduledDate)

        val resPartial = database.taskDao().getTaskById(partialTaskId)!!
        assertEquals(25, resPartial.actualMinutesSpent)
        assertEquals(today.plusDays(1).toString(), resPartial.scheduledDate)
        assertEquals(1, database.studyLogDao().getLogsForTask(partialTaskId).size)

        val resLogOnly = database.taskDao().getTaskById(logOnlyTaskId)!!
        assertEquals("PENDING", resLogOnly.status)
        assertEquals(today.plusDays(1).toString(), resLogOnly.scheduledDate)
        assertEquals(1, database.studyLogDao().getLogsForTask(logOnlyTaskId).size)

        // Finish remaining 35m Pomodoro on partialTask today and mark completed -> CLEARED without double counting
        repository.recordStudySession(partialTaskId, "physics", 35, expectedGeneration = currentGeneration(), today = today).requireSuccess()
        val refreshedPartial = database.taskDao().getTaskById(partialTaskId)!!
        assertEquals(60, refreshedPartial.actualMinutesSpent)
        repository.toggleTaskCompletion(refreshedPartial.id, expectedGeneration = currentGeneration(), today = today).requireSuccess()

        val clearedBacklog = database.backlogDao().getBacklogById(backlogPartial.id)!!
        assertEquals("CLEARED", clearedBacklog.status)
        assertEquals(1.0f, clearedBacklog.recoveredHours, 0.001f)

        val logsForPartial = database.studyLogDao().getLogsForTask(partialTaskId)
        assertEquals(listOf(25, 35), logsForPartial.map { it.sessionMinutes })
        assertEquals(
            60,
            StudyStatsCalculator.calculateTotalStudyMinutes(
                tasks = listOf(database.taskDao().getTaskById(partialTaskId)!!),
                studyLogs = logsForPartial
            )
        )
    }

    @Test
    fun roomTransactionRollsBackOverdueReconciliationWhenCommitFails() = runBlocking {
        val yesterday = LocalDate.of(2026, 3, 9)
        val today = LocalDate.of(2026, 3, 10)
        database.userProfileDao().insertOrUpdate(
            UserProfileEntity(
                id = 1L,
                productiveTimeSlots = "EARLY_MORNING",
                onboardingCompleted = true,
                lastActiveDate = yesterday.toString()
            )
        )
        val backlog = BacklogEntity(
            id = "bl_room_tx_rollback",
            subjectId = "physics",
            chapterName = "Waves",
            topicTitle = "Standing Waves",
            estimatedHoursToClear = 1.0f,
            status = "SCHEDULED",
            scheduledRecoveryDate = yesterday.toString()
        )
        database.backlogDao().insertBacklog(backlog)

        val overdueId = repository.addTask(
            TaskEntity(
                subjectId = "physics",
                title = "Backlog Recovery: Standing Waves",
                status = "PENDING",
                scheduledDate = yesterday.toString(),
                scheduledStartTime = "06:00",
                estimatedMinutes = 60,
                actualMinutesSpent = 0,
                isBacklog = true,
                backlogReferenceId = backlog.id
            ),
            expectedGeneration = currentGeneration()
        ).requireSuccess()

        val plan = repository.generateBacklogRecoveryPlan(
            backlogs = listOf(backlog),
            dailyBufferHours = 1.5f,
            today = today
        ).requireAvailable()

        // Real Room transaction store that fails during insertTask AFTER overdue task was marked MISSED
        val failingRoomStore = object : BacklogCommitStore {
            override suspend fun <T> withBacklogTransaction(block: suspend () -> T): T =
                database.withTransaction { block() }

            override suspend fun getBacklogById(backlogId: String) =
                database.backlogDao().getBacklogById(backlogId)

            override suspend fun getTasksForBacklog(backlogId: String) =
                database.taskDao().getTasksForBacklogSync(backlogId)

            override suspend fun getTaskById(taskId: Long) =
                database.taskDao().getTaskById(taskId)

            override suspend fun updateTask(task: TaskEntity) =
                database.taskDao().updateTask(task)

            override suspend fun getLogsForTask(taskId: Long) =
                database.studyLogDao().getLogsForTask(taskId)

            override suspend fun insertTask(task: TaskEntity): Long =
                throw IllegalStateException("Simulated SQLite failure during replacement insert")

            override suspend fun updateBacklog(backlog: BacklogEntity) =
                database.backlogDao().updateBacklog(backlog)
        }

        val commitResult = BacklogRecoveryManager.commitPlan(
            planItems = plan.scheduledItems,
            unscheduledBacklogIds = emptySet(),
            store = failingRoomStore,
            missedTaskIdsByBacklog = plan.missedTaskIdsByBacklog,
            referenceDate = today
        )

        assertTrue(commitResult.hasPartialFailure)
        val tasksAfterRollback = database.taskDao().getTasksForBacklogSync(backlog.id)
        assertEquals(1, tasksAfterRollback.size)
        assertEquals("PENDING", database.taskDao().getTaskById(overdueId)?.status)
        val backlogAfterRollback = database.backlogDao().getBacklogById(backlog.id)!!
        assertEquals("SCHEDULED", backlogAfterRollback.status)
        assertEquals(yesterday.toString(), backlogAfterRollback.scheduledRecoveryDate)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun activePomodoroTaskDeletionPreservesTimerAndSavesDetachedLogWithNullTaskIdInRoom() = runBlocking {
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        var snapshotCollectorJob: Job? = null
        try {
            val today = LocalDate.now()
            val yesterday = today.minusDays(1)
            database.userProfileDao().insertOrUpdate(
                UserProfileEntity(
                    id = 1L,
                    displayName = "Aryan",
                    streakCurrent = 2,
                    streakLongest = 4,
                    lastActiveDate = yesterday.toString(),
                    onboardingCompleted = true
                )
            )
            val activeTaskId = repository.addTask(
                TaskEntity(
                    subjectId = "chemistry",
                    title = "Organic Mechanisms Drill",
                    status = "PENDING",
                    scheduledDate = today.toString(),
                    scheduledStartTime = "10:00",
                    estimatedMinutes = 25
                ),
                expectedGeneration = currentGeneration()
            ).requireSuccess()
            val otherTaskId = repository.addTask(
                TaskEntity(
                    subjectId = "mathematics",
                    title = "Unrelated Integral Task",
                    status = "PENDING",
                    scheduledDate = today.toString(),
                    scheduledStartTime = "12:00",
                    estimatedMinutes = 30
                ),
                expectedGeneration = currentGeneration()
            ).requireSuccess()
            val activeTask = database.taskDao().getTaskById(activeTaskId)!!
            val otherTask = database.taskDao().getTaskById(otherTaskId)!!

            val app = ApplicationProvider.getApplicationContext<Application>()
            val fakeClock = PomodoroClock { mainDispatcher.scheduler.currentTime }
            val viewModel = StudyViewModel(
                application = app,
                repository = repository,
                autoInitialize = false,
                pomodoroClock = fakeClock
            )
            snapshotCollectorJob = awaitViewModelReady(viewModel, mainDispatcher)
            val displayedGeneration = (viewModel.versionedSnapshotState.value as VersionedSnapshotState.Ready)
                .snapshot.generation

            // Start 25m Pomodoro on activeTask and let 2 minutes elapse
            viewModel.startPomodoroForTask(
                activeTask,
                expectedGeneration = displayedGeneration,
                durationMinutes = 25
            )
            mainDispatcher.scheduler.advanceTimeBy(120_000L)
            mainDispatcher.scheduler.runCurrent()

            assertTrue(viewModel.isPomodoroRunning.value)
            assertEquals(25 * 60, viewModel.pomodoroTotalSeconds.value)
            assertEquals(23 * 60, viewModel.pomodoroRemainingSeconds.value)
            assertEquals(activeTaskId, viewModel.activePomodoroTask.value?.id)
            assertEquals("chemistry", viewModel.activePomodoroSubjectId.value)

            // Deleting a DIFFERENT task must not affect the active Pomodoro session
            viewModel.deleteTask(otherTask.id, expectedGeneration = displayedGeneration)
            mainDispatcher.scheduler.runCurrent()
            assertEquals(activeTaskId, viewModel.activePomodoroTask.value?.id)
            assertEquals("chemistry", viewModel.activePomodoroSubjectId.value)
            assertTrue(viewModel.isPomodoroRunning.value)
            assertEquals(23 * 60, viewModel.pomodoroRemainingSeconds.value)

            // Delete the ACTIVE Pomodoro task -> timer keeps running, remaining/total preserved, subject preserved,
            // and task detaches strictly after the Room delete transaction succeeds.
            viewModel.deleteTask(activeTask.id, expectedGeneration = displayedGeneration)
            withTimeout(5_000L) {
                while (database.taskDao().getTaskById(activeTaskId) != null ||
                    viewModel.activePomodoroTask.value != null
                ) {
                    mainDispatcher.scheduler.runCurrent()
                    kotlinx.coroutines.yield()
                }
            }
            assertNull("Deleted task should be removed from Room", database.taskDao().getTaskById(activeTaskId))
            assertNull("Active task association must be detached", viewModel.activePomodoroTask.value)
            assertEquals("chemistry", viewModel.activePomodoroSubjectId.value)
            assertTrue("Running timer must NOT stop", viewModel.isPomodoroRunning.value)
            assertEquals(25 * 60, viewModel.pomodoroTotalSeconds.value)
            assertEquals(23 * 60, viewModel.pomodoroRemainingSeconds.value)

            // Finish the Pomodoro session after deletion and await confirmed persistence
            viewModel.finishPomodoroSession()
            withTimeout(5_000L) {
                while (database.studyLogDao().getAllLogsSync().isEmpty() ||
                    viewModel.hasActivePomodoroSession.value ||
                    viewModel.isSavingPomodoro.value
                ) {
                    mainDispatcher.scheduler.runCurrent()
                    kotlinx.coroutines.yield()
                }
            }
            val savedLogs: List<StudyLogEntity> = database.studyLogDao().getAllLogsSync()
            assertEquals(1, savedLogs.size)
            assertNull("Detached Pomodoro log must have taskId = null", savedLogs[0].taskId)
            assertEquals("chemistry", savedLogs[0].subjectId)
            assertEquals(2, savedLogs[0].sessionMinutes)
            assertEquals(today.toString(), savedLogs[0].sessionDate)

            // Profile streak must still increment normally
            val updatedProfile = database.userProfileDao().getProfile()!!
            assertEquals(3, updatedProfile.streakCurrent)
            assertEquals(today.toString(), updatedProfile.lastActiveDate)
        } finally {
            snapshotCollectorJob?.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun repositoryRecordStudySessionHandlesDeletedTaskRaceAndPreservesOrdinaryPomodoroSessions() = runBlocking {
        val today = LocalDate.of(2026, 3, 10)
        database.userProfileDao().insertOrUpdate(
            UserProfileEntity(
                id = 1L,
                streakCurrent = 1,
                streakLongest = 1,
                lastActiveDate = "2026-03-09",
                onboardingCompleted = true
            )
        )
        val existingTaskId = repository.addTask(
            TaskEntity(
                subjectId = "physics",
                title = "Rotational Mechanics",
                status = "PENDING",
                scheduledDate = today.toString(),
                scheduledStartTime = "09:00",
                estimatedMinutes = 60,
                actualMinutesSpent = 0
            ),
            expectedGeneration = currentGeneration()
        ).requireSuccess()

        // 1. Concurrent deletion race: taskId 4242L no longer exists in Room -> log saved with taskId = null & preserved subject
        repository.recordStudySession(
            taskId = 4242L,
            subjectId = "biology",
            minutes = 30,
            expectedGeneration = currentGeneration(),
            today = today
        ).requireSuccess()

        // 2. Ordinary Pomodoro session for an existing task still keeps taskId, updates actualMinutesSpent, and updates streak
        repository.recordStudySession(
            taskId = existingTaskId,
            subjectId = "physics",
            minutes = 25,
            expectedGeneration = currentGeneration(),
            today = today
        ).requireSuccess()

        val logs = database.studyLogDao().getAllLogsSync()
        assertEquals(2, logs.size)

        val detachedLog = logs.first { it.subjectId == "biology" }
        assertNull(detachedLog.taskId)
        assertEquals(30, detachedLog.sessionMinutes)
        assertEquals(today.toString(), detachedLog.sessionDate)

        val normalLog = logs.first { it.subjectId == "physics" }
        assertEquals(existingTaskId, normalLog.taskId)
        assertEquals(25, normalLog.sessionMinutes)

        val updatedExistingTask = database.taskDao().getTaskById(existingTaskId)!!
        assertEquals(25, updatedExistingTask.actualMinutesSpent)

        val updatedProfile = database.userProfileDao().getProfile()!!
        assertEquals(2, updatedProfile.streakCurrent)
        assertEquals(2, updatedProfile.streakLongest)
        assertEquals(today.toString(), updatedProfile.lastActiveDate)
    }

    @Test
    fun roomRescheduledPartialTaskWithHistoricalLogAvoidsConflictUsesRemainingPomodoroAndNoOverCredit() = runBlocking {
        val yesterday = LocalDate.of(2026, 3, 9)
        val today = LocalDate.of(2026, 3, 10)
        val day1 = today.plusDays(1).toString()
        val day2 = today.plusDays(2).toString()

        database.userProfileDao().insertOrUpdate(
            UserProfileEntity(
                id = 1L,
                productiveTimeSlots = "EARLY_MORNING",
                onboardingCompleted = true,
                lastActiveDate = yesterday.toString()
            )
        )
        val backlog = BacklogEntity(
            id = "bl_room_fix1_fix2",
            subjectId = "physics",
            chapterName = "Rotational Mechanics",
            topicTitle = "Rolling Without Slipping",
            estimatedHoursToClear = 2.0f, // 120m total
            recoveredHours = 0f,
            status = "SCHEDULED",
            scheduledRecoveryDate = yesterday.toString()
        )
        database.backlogDao().insertBacklog(backlog)

        // Overdue task has estimatedMinutes = 60, actualMinutesSpent = 0, and a 25m historical StudyLogEntity
        val partialTaskId = repository.addTask(
            TaskEntity(
                subjectId = "physics",
                title = "Backlog Recovery: Rolling Without Slipping",
                status = "PENDING",
                scheduledDate = yesterday.toString(),
                scheduledStartTime = "06:00",
                estimatedMinutes = 60,
                actualMinutesSpent = 0,
                isBacklog = true,
                backlogReferenceId = backlog.id
            ),
            expectedGeneration = currentGeneration()
        ).requireSuccess()
        database.studyLogDao().insertLog(
            StudyLogEntity(
                taskId = partialTaskId,
                subjectId = "physics",
                sessionMinutes = 25,
                sessionDate = yesterday.toString(),
                timestamp = 10_000L
            )
        )
        // Occupy 05:00 so 06:00 is chosen; existing task at 06:40 must NOT collide with 06:00..06:35 (35m remaining)
        repository.addTask(
            TaskEntity(
                subjectId = "chemistry",
                title = "Existing 05:00 Warmup",
                status = "PENDING",
                scheduledDate = day1,
                scheduledStartTime = "05:00",
                estimatedMinutes = 30
            ),
            expectedGeneration = currentGeneration()
        ).requireSuccess()
        repository.addTask(
            TaskEntity(
                subjectId = "mathematics",
                title = "Existing 06:40 Drill",
                status = "PENDING",
                scheduledDate = day1,
                scheduledStartTime = "06:40",
                estimatedMinutes = 30
            ),
            expectedGeneration = currentGeneration()
        ).requireSuccess()

        val initialPlan = repository.generateBacklogRecoveryPlan(
            backlogs = listOf(backlog),
            dailyBufferHours = 1.5f, // 90m/day
            today = today
        ).requireAvailable()
        assertTrue(initialPlan.missedTaskIdsByBacklog.isEmpty())
        val rescheduledItem = initialPlan.scheduledItems.first { it.rescheduleTaskId == partialTaskId }
        assertEquals(35, rescheduledItem.allocatedMinutes)
        assertEquals(day1, rescheduledItem.dateString)
        assertEquals("06:00", rescheduledItem.startTime)

        val commitResult = repository.commitBacklogPlanToTasks(initialPlan, expectedGeneration = currentGeneration()).requireSuccess()
        assertFalse(commitResult.hasPartialFailure)
        assertEquals(1, commitResult.rescheduledTasksCount)
        assertEquals(1, commitResult.createdTasksCount)

        // Verify committed task keeps original estimatedMinutes = 60 in Room and backlog date = day1
        val persistedPartial = database.taskDao().getTaskById(partialTaskId)!!
        assertEquals(60, persistedPartial.estimatedMinutes)
        assertEquals(0, persistedPartial.actualMinutesSpent)
        assertEquals(day1, persistedPartial.scheduledDate)
        assertEquals(day1, database.backlogDao().getBacklogById(backlog.id)?.scheduledRecoveryDate)

        // Subsequent replanning queries logs for futureAndTodayTasks -> reserves 35m and creates ZERO duplicates
        val secondPlan = repository.generateBacklogRecoveryPlan(
            backlogs = listOf(database.backlogDao().getBacklogById(backlog.id)!!),
            dailyBufferHours = 1.5f,
            today = today
        ).requireAvailable()
        assertTrue(secondPlan.scheduledItems.isEmpty())

        // Pomodoro default uses remaining 35m (using 25m logged)
        assertEquals(
            35,
            BacklogRecoveryManager.resolvePomodoroDurationMinutes(persistedPartial, loggedMinutes = 25)
        )

        // Record remaining 35m Pomodoro -> complete task -> credits 60m (1.0f), NOT 35m or 95m
        repository.recordStudySession(partialTaskId, "physics", 35, expectedGeneration = currentGeneration(), today = today).requireSuccess()
        val afterPomodoroTask = database.taskDao().getTaskById(partialTaskId)!!
        assertEquals(35, afterPomodoroTask.actualMinutesSpent)

        repository.toggleTaskCompletion(afterPomodoroTask.id, expectedGeneration = currentGeneration(), today = today).requireSuccess()
        val updatedBacklog = database.backlogDao().getBacklogById(backlog.id)!!
        assertEquals(1.0f, updatedBacklog.recoveredHours, 0.001f)
        assertEquals("PARTIALLY_RECOVERED", updatedBacklog.status)
        // Scheduled recovery date advances to the remaining active replacement task date
        val remainingActiveTask = database.taskDao().getTasksForBacklogSync(backlog.id)
            .single { it.status == "PENDING" || it.status == "IN_PROGRESS" }
        assertEquals(remainingActiveTask.scheduledDate, updatedBacklog.scheduledRecoveryDate)
        assertTrue(updatedBacklog.scheduledRecoveryDate == day1 || updatedBacklog.scheduledRecoveryDate == day2)
        assertEquals(listOf(25, 35), database.studyLogDao().getLogsForTask(partialTaskId).map { it.sessionMinutes }.sorted())
    }

    @Test
    fun roomSafeUncompletionPreservesHistoricalLogsAndReversesOnlyTaskCredit() = runBlocking {
        val yesterday = LocalDate.of(2026, 3, 9)
        val today = LocalDate.of(2026, 3, 10)
        database.userProfileDao().insertOrUpdate(
            UserProfileEntity(
                id = 1L,
                onboardingCompleted = true,
                lastActiveDate = yesterday.toString()
            )
        )
        val backlog = BacklogEntity(
            id = "bl_room_fix3",
            subjectId = "chemistry",
            chapterName = "Chemical Bonding",
            topicTitle = "MOT",
            estimatedHoursToClear = 2.0f,
            recoveredHours = 0.5f, // 30m from Task A
            status = "PARTIALLY_RECOVERED",
            scheduledRecoveryDate = today.toString()
        )
        database.backlogDao().insertBacklog(backlog)

        repository.addTask(
            TaskEntity(
                subjectId = "chemistry",
                title = "Task A (Completed)",
                status = "COMPLETED",
                scheduledDate = yesterday.toString(),
                estimatedMinutes = 30,
                actualMinutesSpent = 30,
                isBacklog = true,
                backlogReferenceId = backlog.id
            ),
            expectedGeneration = currentGeneration()
        ).requireSuccess()
        val taskBId = repository.addTask(
            TaskEntity(
                subjectId = "chemistry",
                title = "Task B (Historical Log, 0 actualMinutesSpent)",
                status = "PENDING",
                scheduledDate = today.toString(),
                scheduledStartTime = "18:00",
                estimatedMinutes = 60,
                actualMinutesSpent = 0,
                isBacklog = true,
                backlogReferenceId = backlog.id
            ),
            expectedGeneration = currentGeneration()
        ).requireSuccess()
        database.studyLogDao().insertLog(
            StudyLogEntity(
                taskId = taskBId,
                subjectId = "chemistry",
                sessionMinutes = 60,
                sessionDate = yesterday.toString(),
                timestamp = 25_000L
            )
        )

        val taskB = database.taskDao().getTaskById(taskBId)!!
        repository.toggleTaskCompletion(taskB.id, expectedGeneration = currentGeneration(), today = today).requireSuccess()
        assertEquals(1.5f, database.backlogDao().getBacklogById(backlog.id)!!.recoveredHours, 0.001f)

        // Uncheck Task B -> historical log MUST remain in SQLite; only Task B's 60m is reversed
        repository.toggleTaskCompletion(taskBId, expectedGeneration = currentGeneration(), today = today).requireSuccess()
        val preservedLogs = database.studyLogDao().getLogsForTask(taskBId)
        assertEquals(1, preservedLogs.size)
        assertEquals(60, preservedLogs[0].sessionMinutes)
        assertEquals(yesterday.toString(), preservedLogs[0].sessionDate)

        val backlogAfterUncheck = database.backlogDao().getBacklogById(backlog.id)!!
        assertEquals(0.5f, backlogAfterUncheck.recoveredHours, 0.001f)
        assertEquals("PARTIALLY_RECOVERED", backlogAfterUncheck.status)
        assertEquals(today.toString(), backlogAfterUncheck.scheduledRecoveryDate)

        // Re-check Task B -> exact credit restored once
        repository.toggleTaskCompletion(taskBId, expectedGeneration = currentGeneration(), today = today).requireSuccess()
        assertEquals(1.5f, database.backlogDao().getBacklogById(backlog.id)!!.recoveredHours, 0.001f)
        assertEquals(1, database.studyLogDao().getLogsForTask(taskBId).size)
    }

    @Test
    fun roomScheduledRecoveryDateAdvancesAndClearsDeterministically() = runBlocking {
        val today = LocalDate.of(2026, 3, 10)
        database.userProfileDao().insertOrUpdate(UserProfileEntity(id = 1L, onboardingCompleted = true))
        val backlog = BacklogEntity(
            id = "bl_room_fix5",
            subjectId = "mathematics",
            chapterName = "Matrices",
            topicTitle = "Eigenvalues",
            estimatedHoursToClear = 3.0f, // 180m -> 3 x 30m leaves PARTIALLY_RECOVERED (90m)
            recoveredHours = 0f,
            status = "SCHEDULED",
            scheduledRecoveryDate = "2026-03-12"
        )
        database.backlogDao().insertBacklog(backlog)

        repository.addTask(
            TaskEntity(
                subjectId = "mathematics",
                title = "Missed Earlier",
                status = "MISSED",
                scheduledDate = "2026-03-08",
                estimatedMinutes = 30,
                isBacklog = true,
                backlogReferenceId = backlog.id
            ),
            expectedGeneration = currentGeneration()
        ).requireSuccess()
        val id12 = repository.addTask(
            TaskEntity(
                subjectId = "mathematics",
                title = "Session 12",
                status = "PENDING",
                scheduledDate = "2026-03-12",
                estimatedMinutes = 30,
                isBacklog = true,
                backlogReferenceId = backlog.id
            ),
            expectedGeneration = currentGeneration()
        ).requireSuccess()
        val id14 = repository.addTask(
            TaskEntity(
                subjectId = "mathematics",
                title = "Session 14",
                status = "IN_PROGRESS",
                scheduledDate = "2026-03-14",
                estimatedMinutes = 30,
                isBacklog = true,
                backlogReferenceId = backlog.id
            ),
            expectedGeneration = currentGeneration()
        ).requireSuccess()
        val id16 = repository.addTask(
            TaskEntity(
                subjectId = "mathematics",
                title = "Session 16",
                status = "PENDING",
                scheduledDate = "2026-03-16",
                estimatedMinutes = 30,
                isBacklog = true,
                backlogReferenceId = backlog.id
            ),
            expectedGeneration = currentGeneration()
        ).requireSuccess()

        repository.toggleTaskCompletion(id12, expectedGeneration = currentGeneration(), today = today).requireSuccess()
        assertEquals("2026-03-14", database.backlogDao().getBacklogById(backlog.id)!!.scheduledRecoveryDate)

        repository.toggleTaskCompletion(id12, expectedGeneration = currentGeneration(), today = today).requireSuccess()
        assertEquals("2026-03-12", database.backlogDao().getBacklogById(backlog.id)!!.scheduledRecoveryDate)

        repository.toggleTaskCompletion(id12, expectedGeneration = currentGeneration(), today = today).requireSuccess()
        repository.toggleTaskCompletion(id14, expectedGeneration = currentGeneration(), today = today).requireSuccess()
        assertEquals("2026-03-16", database.backlogDao().getBacklogById(backlog.id)!!.scheduledRecoveryDate)

        repository.toggleTaskCompletion(id16, expectedGeneration = currentGeneration(), today = today).requireSuccess()
        val exhaustedActive = database.backlogDao().getBacklogById(backlog.id)!!
        assertEquals("PARTIALLY_RECOVERED", exhaustedActive.status)
        assertNull(exhaustedActive.scheduledRecoveryDate)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun pausedZeroElapsedDetachedPomodoroRemainsVisibleAndDismissibleInViewModel() = runBlocking {
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        var snapshotCollectorJob: Job? = null
        try {
            val today = LocalDate.now()
            database.userProfileDao().insertOrUpdate(
                UserProfileEntity(
                    id = 1L,
                    displayName = "Aryan",
                    streakCurrent = 1,
                    streakLongest = 1,
                    lastActiveDate = today.minusDays(1).toString(),
                    onboardingCompleted = true
                )
            )
            val taskId = repository.addTask(
                TaskEntity(
                    subjectId = "physics",
                    title = "Gravitation PYQs",
                    status = "PENDING",
                    scheduledDate = today.toString(),
                    scheduledStartTime = "06:00",
                    estimatedMinutes = 60,
                    actualMinutesSpent = 25
                ),
                expectedGeneration = currentGeneration()
            ).requireSuccess()
            val task = database.taskDao().getTaskById(taskId)!!
            val app = ApplicationProvider.getApplicationContext<Application>()
            val fakeClock = PomodoroClock { mainDispatcher.scheduler.currentTime }
            val viewModel = StudyViewModel(
                application = app,
                repository = repository,
                autoInitialize = false,
                pomodoroClock = fakeClock
            )
            snapshotCollectorJob = awaitViewModelReady(viewModel, mainDispatcher)
            val displayedGeneration = (viewModel.versionedSnapshotState.value as VersionedSnapshotState.Ready)
                .snapshot.generation

            // Default Pomodoro duration uses 35m remaining instead of full 60m
            viewModel.startPomodoroForTask(task, expectedGeneration = displayedGeneration)
            assertEquals(35 * 60, viewModel.pomodoroTotalSeconds.value)
            assertEquals(35 * 60, viewModel.pomodoroRemainingSeconds.value)
            assertTrue(viewModel.hasActivePomodoroSession.value)

            // Immediately pause at 0s elapsed -> delete associated task
            viewModel.togglePomodoroPause()
            assertFalse(viewModel.isPomodoroRunning.value)
            assertEquals(35 * 60, viewModel.pomodoroRemainingSeconds.value)

            viewModel.deleteTask(task.id, expectedGeneration = displayedGeneration)
            withTimeout(5_000L) {
                while (database.taskDao().getTaskById(taskId) != null ||
                    viewModel.activePomodoroTask.value != null
                ) {
                    mainDispatcher.scheduler.runCurrent()
                    kotlinx.coroutines.yield()
                }
            }

            assertNull(viewModel.activePomodoroTask.value)
            assertEquals("physics", viewModel.activePomodoroSubjectId.value)
            assertTrue(viewModel.hasActivePomodoroSession.value)
            assertTrue(
                StudyViewModel.isPomodoroSessionVisible(
                    hasActiveSession = viewModel.hasActivePomodoroSession.value,
                    isRunning = viewModel.isPomodoroRunning.value,
                    activeTask = viewModel.activePomodoroTask.value,
                    remainingSeconds = viewModel.pomodoroRemainingSeconds.value,
                    totalSeconds = viewModel.pomodoroTotalSeconds.value
                )
            )

            // Resume & record 1 minute -> finish clears session visibility after Room persistence completes
            viewModel.togglePomodoroPause()
            mainDispatcher.scheduler.advanceTimeBy(60_000L)
            mainDispatcher.scheduler.runCurrent()
            viewModel.finishPomodoroSession()
            withTimeout(5_000L) {
                while (database.studyLogDao().getAllLogsSync().isEmpty() ||
                    viewModel.hasActivePomodoroSession.value ||
                    viewModel.isSavingPomodoro.value
                ) {
                    mainDispatcher.scheduler.runCurrent()
                    kotlinx.coroutines.yield()
                }
            }

            assertFalse(viewModel.hasActivePomodoroSession.value)
            assertFalse(
                StudyViewModel.isPomodoroSessionVisible(
                    hasActiveSession = viewModel.hasActivePomodoroSession.value,
                    isRunning = viewModel.isPomodoroRunning.value,
                    activeTask = viewModel.activePomodoroTask.value,
                    remainingSeconds = viewModel.pomodoroRemainingSeconds.value,
                    totalSeconds = viewModel.pomodoroTotalSeconds.value
                )
            )

            val logs: List<StudyLogEntity> = database.studyLogDao().getAllLogsSync()
            assertEquals(1, logs.size)
            assertNull(logs[0].taskId)
            assertEquals("physics", logs[0].subjectId)
            assertEquals(1, logs[0].sessionMinutes)

            // Also verify explicit dismiss from paused 0s-elapsed detached session clears visibility cleanly
            val secondTaskId = repository.addTask(
                TaskEntity(
                    subjectId = "biology",
                    title = "Genetics",
                    status = "PENDING",
                    scheduledDate = today.toString(),
                    estimatedMinutes = 25
                ),
                expectedGeneration = currentGeneration()
            ).requireSuccess()
            val secondTask = database.taskDao().getTaskById(secondTaskId)!!
            val secondGeneration = (viewModel.versionedSnapshotState.value as VersionedSnapshotState.Ready)
                .snapshot.generation
            viewModel.startPomodoroForTask(secondTask, expectedGeneration = secondGeneration)
            viewModel.togglePomodoroPause()
            viewModel.deleteTask(secondTask.id, expectedGeneration = secondGeneration)
            withTimeout(5_000L) {
                while (database.taskDao().getTaskById(secondTaskId) != null ||
                    viewModel.activePomodoroTask.value != null
                ) {
                    mainDispatcher.scheduler.runCurrent()
                    kotlinx.coroutines.yield()
                }
            }
            assertNull(viewModel.activePomodoroTask.value)
            assertTrue(viewModel.hasActivePomodoroSession.value)

            viewModel.dismissPomodoro()
            assertFalse(viewModel.hasActivePomodoroSession.value)
            assertFalse(
                StudyViewModel.isPomodoroSessionVisible(
                    hasActiveSession = viewModel.hasActivePomodoroSession.value,
                    isRunning = viewModel.isPomodoroRunning.value,
                    activeTask = viewModel.activePomodoroTask.value,
                    remainingSeconds = viewModel.pomodoroRemainingSeconds.value,
                    totalSeconds = viewModel.pomodoroTotalSeconds.value
                )
            )
        } finally {
            snapshotCollectorJob?.cancel()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun composeUiDisplaysRemainingPlannerDurationAndPausedZeroElapsedDetachedPomodoroPill() {
        val today = LocalDate.now()
        val seededTask = runBlocking {
            database.userProfileDao().insertOrUpdate(
                UserProfileEntity(
                    id = 1L,
                    displayName = "Aryan",
                    onboardingCompleted = true,
                    lastActiveDate = today.toString()
                )
            )
            val id = repository.addTask(
                TaskEntity(
                    subjectId = "chemistry",
                    title = "Electrochemistry Partial",
                    status = "IN_PROGRESS",
                    scheduledDate = today.toString(),
                    scheduledStartTime = "00:00",
                    estimatedMinutes = 60,
                    actualMinutesSpent = 25
                ),
                expectedGeneration = currentGeneration()
            ).requireSuccess()
            database.taskDao().getTaskById(id)!!
        }

        val app = ApplicationProvider.getApplicationContext<Application>()
        val viewModel = StudyViewModel(app, repository, autoInitialize = false)

        // Start & immediately pause at 0s elapsed, then delete the task BEFORE closing dialog
        composeTestRule.setContent {
            MyApplicationTheme {
                SmartStudyApp(viewModel = viewModel)
            }
        }

        composeTestRule.waitUntil(timeoutMillis = 5_000L) {
            composeTestRule.onAllNodesWithTag("main_app_scaffold").fetchSemanticsNodes().isNotEmpty()
        }

        // Navigate to Planner tab and verify remaining duration ("35 mins left (25/60m)") renders for 00:00 task
        composeTestRule.onNodeWithTag("nav_planner").performClick()
        composeTestRule.waitUntil(timeoutMillis = 5_000L) {
            composeTestRule.onAllNodesWithTag("timeline_task_${seededTask.id}").fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithText("35 mins left (25/60m)", substring = true).assertIsDisplayed()

        // Launch Pomodoro from ViewModel, immediately pause at 0s elapsed, close modal, delete task -> pill must stay visible
        composeTestRule.runOnIdle {
            val readyGeneration = (viewModel.versionedSnapshotState.value as VersionedSnapshotState.Ready)
                .snapshot.generation
            viewModel.startPomodoroForTask(
                seededTask,
                expectedGeneration = readyGeneration,
                durationMinutes = 35
            )
            viewModel.togglePomodoroPause()
        }
        composeTestRule.waitUntil(timeoutMillis = 5_000L) {
            composeTestRule.onAllNodesWithTag("pomodoro_dialog").fetchSemanticsNodes().isNotEmpty()
        }
        composeTestRule.onNodeWithTag("close_pomodoro_button").performClick()

        composeTestRule.runOnIdle {
            val readyGeneration = (viewModel.versionedSnapshotState.value as VersionedSnapshotState.Ready)
                .snapshot.generation
            viewModel.deleteTask(seededTask.id, expectedGeneration = readyGeneration)
        }
        composeTestRule.waitForIdle()

        // TopAppBar pill MUST still be visible with remaining 35:00 and reopenable with preserved CHEMISTRY badge & Dismiss Session
        composeTestRule.onNodeWithTag("pomodoro_active_pill").assertIsDisplayed()
        composeTestRule.onNodeWithText("35:00").assertIsDisplayed()
        composeTestRule.onNodeWithTag("pomodoro_active_pill").performClick()

        composeTestRule.onNodeWithTag("pomodoro_dialog").assertIsDisplayed()
        composeTestRule.onNodeWithText("Subject Focus Session").assertIsDisplayed()
        composeTestRule.onNodeWithText("PAUSED").assertIsDisplayed()

        composeTestRule.onNodeWithTag("pomodoro_dismiss_session_button")
            .performScrollTo()
            .performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("pomodoro_active_pill").assertDoesNotExist()
    }

    @Test
    fun roomZeroRemainingTasksNeverRescheduleOrBlockFutureSlots() = runBlocking {
        val today = LocalDate.of(2026, 3, 10)
        val day1 = today.plusDays(1).toString()
        database.userProfileDao().insertOrUpdate(
            UserProfileEntity(
                id = 1L,
                onboardingCompleted = true,
                productiveTimeSlots = "EARLY_MORNING",
                lastActiveDate = today.toString()
            )
        )
        val coveredBacklog = BacklogEntity(
            id = "bl_room_rem_fix1_cov",
            subjectId = "physics",
            chapterName = "Electrostatics",
            topicTitle = "Electric Flux",
            estimatedHoursToClear = 1.0f,
            recoveredHours = 0f,
            status = "SCHEDULED",
            scheduledRecoveryDate = today.minusDays(1).toString()
        )
        val openBacklog = BacklogEntity(
            id = "bl_room_rem_fix1_open",
            subjectId = "chemistry",
            chapterName = "Solutions",
            topicTitle = "Henry Law",
            estimatedHoursToClear = 0.5f,
            recoveredHours = 0f,
            status = "UNRESOLVED"
        )
        database.backlogDao().insertAll(listOf(coveredBacklog, openBacklog))

        // Overdue IN_PROGRESS task already has 75m logged against 60m estimate (remaining = 0)
        val overdueOverStudiedId = repository.addTask(
            TaskEntity(
                subjectId = "physics",
                title = "Backlog Recovery: Electric Flux",
                status = "IN_PROGRESS",
                scheduledDate = today.minusDays(1).toString(),
                scheduledStartTime = "06:00",
                estimatedMinutes = 60,
                actualMinutesSpent = 25,
                isBacklog = true,
                backlogReferenceId = coveredBacklog.id
            ),
            expectedGeneration = currentGeneration()
        ).requireSuccess()
        database.studyLogDao().insertLog(
            StudyLogEntity(
                taskId = overdueOverStudiedId,
                subjectId = "physics",
                sessionMinutes = 75,
                sessionDate = today.minusDays(1).toString(),
                timestamp = 10_000L
            )
        )

        // Future 05:00 task (first sorted EARLY_MORNING slot) has 60m logged against 60m estimate -> reserves 0m, must not cause false overlap
        val futureZeroRemainingId = repository.addTask(
            TaskEntity(
                subjectId = "biology",
                title = "Future Fulfilled Task",
                status = "PENDING",
                scheduledDate = day1,
                scheduledStartTime = "05:00",
                estimatedMinutes = 60,
                actualMinutesSpent = 0
            ),
            expectedGeneration = currentGeneration()
        ).requireSuccess()
        database.studyLogDao().insertLog(
            StudyLogEntity(
                taskId = futureZeroRemainingId,
                subjectId = "biology",
                sessionMinutes = 60,
                sessionDate = today.toString(),
                timestamp = 20_000L
            )
        )

        val plan = repository.generateBacklogRecoveryPlan(
            backlogs = listOf(coveredBacklog, openBacklog),
            dailyBufferHours = 1.5f,
            today = today
        ).requireAvailable()
        assertTrue(plan.missedTaskIdsByBacklog.isEmpty())
        assertTrue(plan.scheduledItems.none { it.rescheduleTaskId == overdueOverStudiedId })
        assertEquals(1, plan.scheduledItems.size)
        assertEquals(openBacklog.id, plan.scheduledItems.single().backlogId)
        assertEquals("05:00", plan.scheduledItems.single().startTime)
        assertEquals(day1, plan.scheduledItems.single().dateString)
        assertEquals(0, plan.conflictSkippedSlotsCount)

        val commit = repository.commitBacklogPlanToTasks(plan, expectedGeneration = currentGeneration()).requireSuccess()
        assertEquals(1, commit.createdTasksCount)
        assertEquals(0, commit.rescheduledTasksCount)

        val persistedOverdue = database.taskDao().getTaskById(overdueOverStudiedId)!!
        assertEquals("IN_PROGRESS", persistedOverdue.status)
        assertEquals(today.minusDays(1).toString(), persistedOverdue.scheduledDate)
        assertEquals(25, persistedOverdue.actualMinutesSpent)
        assertEquals(60, persistedOverdue.estimatedMinutes)
        assertEquals(listOf(75), database.studyLogDao().getLogsForTask(overdueOverStudiedId).map { it.sessionMinutes })

        // Replanning immediately after commit creates zero duplicates
        val replan = repository.generateBacklogRecoveryPlan(
            backlogs = database.backlogDao().getActiveBacklogs().first(),
            dailyBufferHours = 1.5f,
            today = today
        ).requireAvailable()
        assertTrue(replan.scheduledItems.isEmpty())
    }

    @Test
    fun composeScreensRenderConsistentDurationLabelsWithHistoricalLogs() {
        val today = LocalDate.of(2026, 3, 10)
        val todayStr = today.toString()
        val partialHistoricalTask = TaskEntity(
            id = 501L,
            subjectId = "physics",
            title = "Partial Historical Task",
            status = "PENDING",
            scheduledDate = todayStr,
            scheduledStartTime = "06:00",
            estimatedMinutes = 60,
            actualMinutesSpent = 0
        )
        val zeroRemainingTask = TaskEntity(
            id = 502L,
            subjectId = "chemistry",
            title = "Zero Remaining Task",
            status = "PENDING",
            scheduledDate = todayStr,
            scheduledStartTime = "09:00",
            estimatedMinutes = 60,
            actualMinutesSpent = 0
        )
        val completedTask = TaskEntity(
            id = 503L,
            subjectId = "mathematics",
            title = "Completed Task",
            status = "COMPLETED",
            scheduledDate = todayStr,
            scheduledStartTime = "14:00",
            estimatedMinutes = 60,
            actualMinutesSpent = 60
        )
        val loggedByTask = mapOf(
            501L to 25,
            502L to 60,
            503L to 60
        )
        val allTasks = listOf(partialHistoricalTask, zeroRemainingTask, completedTask)

        var activeTab by androidx.compose.runtime.mutableStateOf(0)
        composeTestRule.setContent {
            MyApplicationTheme {
                when (activeTab) {
                    0 -> DashboardScreen(
                        profile = UserProfileEntity(id = 1L, displayName = "Aryan", onboardingCompleted = true),
                        tasks = allTasks,
                        todayStudyLogs = emptyList(),
                        allLoggedTaskIds = loggedByTask.keys,
                        loggedMinutesByTaskId = loggedByTask,
                        backlogs = emptyList(),
                        chapters = emptyList(),
                        onToggleTask = {},
                        onStartPomodoro = {},
                        onNavigateToBacklogs = {},
                        onNavigateToAiMentor = {},
                        onNavigateToPlanner = {},
                        onAddTaskClick = {}
                    )
                    1 -> PlannerScreen(
                        selectedDate = todayStr,
                        onSelectDate = {},
                        tasks = allTasks,
                        loggedMinutesByTaskId = loggedByTask,
                        onToggleTask = {},
                        onStartPomodoro = {},
                        onAddTaskClick = {},
                        onAddTaskAtSlot = { _, _ -> },
                        onEditTask = {}
                    )
                    else -> TasksScreen(
                        tasks = allTasks,
                        subjects = SyllabusData.getDefaultSubjects(),
                        loggedMinutesByTaskId = loggedByTask,
                        onToggleTask = {},
                        onDeleteTask = {},
                        onStartPomodoro = {},
                        onOpenCreateTask = {},
                        onEditTask = {}
                    )
                }
            }
        }

        // Dashboard: Next Up uses detailed ("35 mins left (25/60m)"); list items use compact ("35m left (25/60m)", "60/60m studied", "60m done")
        composeTestRule.onNodeWithTag("dashboard_screen")
            .performScrollToNode(hasText("35 mins left (25/60m)", substring = true))
        composeTestRule.onNodeWithText("35 mins left (25/60m)", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithTag("dashboard_screen")
            .performScrollToNode(hasTestTag("task_item_501"))
        composeTestRule.onNodeWithText("35m left (25/60m)", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithTag("dashboard_screen")
            .performScrollToNode(hasTestTag("task_item_502"))
        composeTestRule.onNodeWithText("60/60m studied", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithTag("dashboard_screen")
            .performScrollToNode(hasTestTag("task_item_503"))
        composeTestRule.onNodeWithText("60m done", substring = true).assertIsDisplayed()

        // Switch to Planner
        composeTestRule.runOnIdle { activeTab = 1 }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("planner_timeline_list")
            .performScrollToNode(hasTestTag("timeline_task_501"))
        composeTestRule.onNodeWithText("35 mins left (25/60m)", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithTag("planner_timeline_list")
            .performScrollToNode(hasTestTag("timeline_task_502"))
        composeTestRule.onNodeWithText("60/60m studied", substring = true).assertIsDisplayed()
        composeTestRule.onNodeWithTag("planner_timeline_list")
            .performScrollToNode(hasTestTag("timeline_task_503"))
        composeTestRule.onNodeWithText("60 mins", substring = true).assertIsDisplayed()

        // Switch to TasksScreen
        composeTestRule.runOnIdle { activeTab = 2 }
        composeTestRule.waitForIdle()
        val tasksListMatcher = SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange)
        composeTestRule.onNode(tasksListMatcher).performScrollToNode(hasTestTag("task_card_501"))
        composeTestRule.onNodeWithText("35m left (25/60m)", substring = true).assertIsDisplayed()
        composeTestRule.onNode(tasksListMatcher).performScrollToNode(hasTestTag("task_card_502"))
        composeTestRule.onNodeWithText("60/60m studied", substring = true).assertIsDisplayed()
        composeTestRule.onNode(tasksListMatcher).performScrollToNode(hasTestTag("task_card_503"))
        composeTestRule.onNodeWithText("60m done", substring = true).assertIsDisplayed()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun roomManualTaskDateEditRecalculatesBacklogScheduledDateViaRepositoryAndViewModel() = runBlocking {
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        var snapshotCollectorJob: Job? = null
        try {
            database.userProfileDao().insertOrUpdate(
                UserProfileEntity(id = 1L, onboardingCompleted = true, lastActiveDate = "2026-03-10")
            )
            val backlog = BacklogEntity(
                id = "bl_room_rem_fix3",
                subjectId = "physics",
                chapterName = "Optics",
                topicTitle = "Diffraction",
                estimatedHoursToClear = 3.0f,
                recoveredHours = 0.5f,
                status = "PARTIALLY_RECOVERED",
                scheduledRecoveryDate = "2026-03-11"
            )
            database.backlogDao().insertBacklog(backlog)

            val completedId = repository.addTask(
                TaskEntity(
                    subjectId = "physics",
                    title = "Completed Opt 1",
                    status = "COMPLETED",
                    scheduledDate = "2026-03-09",
                    estimatedMinutes = 30,
                    actualMinutesSpent = 30,
                    isBacklog = true,
                    backlogReferenceId = backlog.id
                ),
                expectedGeneration = currentGeneration()
            ).requireSuccess()
            val earliestId = repository.addTask(
                TaskEntity(
                    subjectId = "physics",
                    title = "Active Opt A",
                    status = "PENDING",
                    scheduledDate = "2026-03-11",
                    scheduledStartTime = "06:00",
                    estimatedMinutes = 60,
                    isBacklog = true,
                    backlogReferenceId = backlog.id
                ),
                expectedGeneration = currentGeneration()
            ).requireSuccess()
            val secondId = repository.addTask(
                TaskEntity(
                    subjectId = "physics",
                    title = "Active Opt B",
                    status = "IN_PROGRESS",
                    scheduledDate = "2026-03-14",
                    scheduledStartTime = "07:00",
                    estimatedMinutes = 60,
                    isBacklog = true,
                    backlogReferenceId = backlog.id
                ),
                expectedGeneration = currentGeneration()
            ).requireSuccess()
            val regularId = repository.addTask(
                TaskEntity(
                    subjectId = "chemistry",
                    title = "Normal Study",
                    status = "PENDING",
                    scheduledDate = "2026-03-10",
                    scheduledStartTime = "09:00",
                    estimatedMinutes = 30,
                    isBacklog = false,
                    backlogReferenceId = null
                ),
                expectedGeneration = currentGeneration()
            ).requireSuccess()

            // 1. Move earliest active task later via repository.updateTask -> shifts to 2026-03-14
            val taskA = database.taskDao().getTaskById(earliestId)!!
            repository.updateTask(taskA.copy(scheduledDate = "2026-03-18"), expectedGeneration = currentGeneration()).requireSuccess()
            var updatedBacklog = database.backlogDao().getBacklogById(backlog.id)!!
            assertEquals("2026-03-14", updatedBacklog.scheduledRecoveryDate)
            assertEquals(0.5f, updatedBacklog.recoveredHours, 0.001f)
            assertEquals("PARTIALLY_RECOVERED", updatedBacklog.status)

            // 2. Move Active Opt B earlier via StudyViewModel dialog flow -> shifts to 2026-03-12
            val app = ApplicationProvider.getApplicationContext<Application>()
            val viewModel = StudyViewModel(app, repository, autoInitialize = false)
            snapshotCollectorJob = awaitViewModelReady(viewModel, mainDispatcher)
            val displayedGeneration = (viewModel.versionedSnapshotState.value as VersionedSnapshotState.Ready)
                .snapshot.generation
            val taskB = database.taskDao().getTaskById(secondId)!!
            viewModel.openEditTaskDialog(taskB, expectedGeneration = displayedGeneration)
            viewModel.saveTaskFromDialog(
                TaskValidationResult.Valid(
                    subjectId = taskB.subjectId,
                    title = taskB.title,
                    description = taskB.description,
                    taskType = taskB.taskType,
                    priority = taskB.priority,
                    scheduledDate = "2026-03-12",
                    scheduledStartTime = "07:00",
                    estimatedMinutes = taskB.estimatedMinutes
                )
            )
            mainDispatcher.scheduler.runCurrent()
            repeat(50) {
                val b = database.backlogDao().getBacklogById(backlog.id)!!
                if (b.scheduledRecoveryDate == "2026-03-12") return@repeat
                Thread.sleep(20)
            }
            updatedBacklog = database.backlogDao().getBacklogById(backlog.id)!!
            assertEquals("2026-03-12", updatedBacklog.scheduledRecoveryDate)

            // 3. Completed task & ordinary task edits leave backlog recovery date unchanged
            val completedTask = database.taskDao().getTaskById(completedId)!!
            repository.updateTask(completedTask.copy(scheduledDate = "2026-03-01"), expectedGeneration = currentGeneration()).requireSuccess()
            val regularTask = database.taskDao().getTaskById(regularId)!!
            repository.updateTask(regularTask.copy(scheduledDate = "2026-03-02"), expectedGeneration = currentGeneration()).requireSuccess()
            assertEquals("2026-03-12", database.backlogDao().getBacklogById(backlog.id)!!.scheduledRecoveryDate)
        } finally {
            snapshotCollectorJob?.cancel()
            Dispatchers.resetMain()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun startPomodoroForTaskResolvesHistoricalLoggedMinutesWithAndWithoutCollectedStudyLogs() = runBlocking {
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        try {
            val today = LocalDate.of(2026, 3, 10)
            database.userProfileDao().insertOrUpdate(
                UserProfileEntity(id = 1L, onboardingCompleted = true, lastActiveDate = today.toString())
            )

            // Case 1: estimated=60, actual=0, logged=25 -> 35m (2100s)
            val taskHistOnlyId = repository.addTask(
                TaskEntity(
                    subjectId = "physics",
                    title = "Historical Only Partial",
                    status = "PENDING",
                    scheduledDate = today.toString(),
                    estimatedMinutes = 60,
                    actualMinutesSpent = 0
                ),
                expectedGeneration = currentGeneration()
            ).requireSuccess()
            database.studyLogDao().insertLog(
                StudyLogEntity(
                    taskId = taskHistOnlyId,
                    subjectId = "physics",
                    sessionMinutes = 25,
                    sessionDate = today.minusDays(1).toString(),
                    timestamp = 1_000L
                )
            )

            // Case 2: estimated=60, actual=25, logged=25 -> 35m (2100s)
            val taskBothPartialId = repository.addTask(
                TaskEntity(
                    subjectId = "chemistry",
                    title = "Actual & Logged Partial",
                    status = "IN_PROGRESS",
                    scheduledDate = today.toString(),
                    estimatedMinutes = 60,
                    actualMinutesSpent = 25
                ),
                expectedGeneration = currentGeneration()
            ).requireSuccess()
            database.studyLogDao().insertLog(
                StudyLogEntity(
                    taskId = taskBothPartialId,
                    subjectId = "chemistry",
                    sessionMinutes = 25,
                    sessionDate = today.minusDays(1).toString(),
                    timestamp = 2_000L
                )
            )

            // Case 3: estimated=60, actual=35, logged=60 -> remaining=0 -> 15m (900s) wrap-up, NOT 25m or 60m
            val taskZeroRemId = repository.addTask(
                TaskEntity(
                    subjectId = "mathematics",
                    title = "Zero Remaining By Logged",
                    status = "IN_PROGRESS",
                    scheduledDate = today.toString(),
                    estimatedMinutes = 60,
                    actualMinutesSpent = 35
                ),
                expectedGeneration = currentGeneration()
            ).requireSuccess()
            database.studyLogDao().insertLog(
                StudyLogEntity(
                    taskId = taskZeroRemId,
                    subjectId = "mathematics",
                    sessionMinutes = 60,
                    sessionDate = today.minusDays(1).toString(),
                    timestamp = 3_000L
                )
            )

            val taskHistOnly = database.taskDao().getTaskById(taskHistOnlyId)!!
            val taskBothPartial = database.taskDao().getTaskById(taskBothPartialId)!!
            val taskZeroRem = database.taskDao().getTaskById(taskZeroRemId)!!

            val app = ApplicationProvider.getApplicationContext<Application>()

            // A) Cold ViewModel in Loading state -> rejects Pomodoro start (both default and explicit duration)
            //    with zero active session and zero study logs written.
            val coldVm = StudyViewModel(app, repository, autoInitialize = false)
            assertEquals(VersionedSnapshotState.Loading, coldVm.versionedSnapshotState.value)

            coldVm.startPomodoroForTask(taskHistOnly, expectedGeneration = 0L)
            mainDispatcher.scheduler.advanceTimeBy(120_000L)
            mainDispatcher.scheduler.runCurrent()
            coldVm.finishPomodoroSession()
            mainDispatcher.scheduler.advanceUntilIdle()
            assertFalse(coldVm.hasActivePomodoroSession.value)
            assertFalse(coldVm.isPomodoroRunning.value)
            assertNull(coldVm.activePomodoroTask.value)
            assertEquals(3, database.studyLogDao().getAllLogsSync().size)

            coldVm.startPomodoroForTask(taskHistOnly, expectedGeneration = 0L, durationMinutes = 40)
            mainDispatcher.scheduler.advanceTimeBy(60_000L)
            mainDispatcher.scheduler.runCurrent()
            coldVm.finishPomodoroSession()
            mainDispatcher.scheduler.advanceUntilIdle()
            assertFalse(coldVm.hasActivePomodoroSession.value)
            assertFalse(coldVm.isPomodoroRunning.value)
            assertNull(coldVm.activePomodoroTask.value)
            assertEquals(3, database.studyLogDao().getAllLogsSync().size)

            // B) Collected versionedSnapshotState (Ready) -> resolves historical logged duration synchronously
            //    and rejects stale-generation starts cleanly.
            val warmVm = StudyViewModel(app, repository, autoInitialize = false)
            val collectJob = launch { warmVm.versionedSnapshotState.collect {} }
            repeat(100) {
                mainDispatcher.scheduler.runCurrent()
                val ready = warmVm.versionedSnapshotState.value as? VersionedSnapshotState.Ready
                if (ready != null && ready.snapshot.studyLogs.size == 3) return@repeat
                kotlinx.coroutines.delay(20)
            }
            val readySnapshot = (warmVm.versionedSnapshotState.value as VersionedSnapshotState.Ready).snapshot
            assertEquals(3, readySnapshot.studyLogs.size)
            val readyGen = readySnapshot.generation

            warmVm.startPomodoroForTask(taskHistOnly, expectedGeneration = readyGen)
            assertTrue(warmVm.hasActivePomodoroSession.value)
            assertEquals(35 * 60, warmVm.pomodoroTotalSeconds.value)
            assertEquals(35 * 60, warmVm.pomodoroRemainingSeconds.value)
            warmVm.dismissPomodoro()

            warmVm.startPomodoroForTask(taskBothPartial, expectedGeneration = readyGen)
            assertEquals(35 * 60, warmVm.pomodoroTotalSeconds.value)
            warmVm.dismissPomodoro()

            assertEquals(0, BacklogRecoveryManager.resolveRemainingTaskMinutes(taskZeroRem, 60))
            warmVm.startPomodoroForTask(taskZeroRem, expectedGeneration = readyGen)
            assertEquals(15 * 60, warmVm.pomodoroTotalSeconds.value)
            warmVm.dismissPomodoro()

            // Explicit durationMinutes override must win on Ready snapshot
            warmVm.startPomodoroForTask(taskHistOnly, expectedGeneration = readyGen, durationMinutes = 40)
            assertEquals(40 * 60, warmVm.pomodoroTotalSeconds.value)
            warmVm.dismissPomodoro()

            // Stale expectedGeneration on Ready snapshot must reject without starting session
            warmVm.startPomodoroForTask(taskHistOnly, expectedGeneration = readyGen + 1L, durationMinutes = 25)
            assertFalse(warmVm.hasActivePomodoroSession.value)
            assertNull(warmVm.activePomodoroTask.value)
            assertEquals(
                MutationResult.Rejected.StaleGeneration(expected = readyGen + 1L, actual = readyGen),
                warmVm.lastMutationRejection.value
            )

            collectJob.cancel()
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun roomFileBackedCloseReopenAndPostCompletionEditUncompleteSyntheticLogCleanly() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbFile = File(context.cacheDir, "smartstudy_remediation_fix5_${System.nanoTime()}.db")
        val today = LocalDate.of(2026, 3, 10)

        try {
            // Session 1: Create backlog + task, complete unstudied task, edit estimatedMinutes, then close DB
            val db1 = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath)
                .allowMainThreadQueries()
                .build()
            val repo1 = StudyRepository(db1)
            db1.userProfileDao().insertOrUpdate(
                UserProfileEntity(
                    id = 1L,
                    onboardingCompleted = true,
                    streakCurrent = 1,
                    streakLongest = 1,
                    lastActiveDate = today.minusDays(1).toString()
                )
            )
            val backlog = BacklogEntity(
                id = "bl_file_fix5",
                subjectId = "physics",
                chapterName = "Alternating Current",
                topicTitle = "LCR Resonance",
                estimatedHoursToClear = 2.0f, // 120m
                recoveredHours = 0.5f, // 30m unrelated prior progress
                status = "PARTIALLY_RECOVERED",
                scheduledRecoveryDate = today.toString()
            )
            db1.backlogDao().insertBacklog(backlog)
            val taskId = repo1.addTask(
                TaskEntity(
                    subjectId = "physics",
                    title = "Backlog Recovery: LCR Resonance",
                    status = "PENDING",
                    scheduledDate = today.toString(),
                    scheduledStartTime = "06:00",
                    estimatedMinutes = 60,
                    actualMinutesSpent = 0,
                    isBacklog = true,
                    backlogReferenceId = backlog.id
                ),
                expectedGeneration = currentGeneration(repo1)
            ).requireSuccess()
            repo1.toggleTaskCompletion(taskId, expectedGeneration = currentGeneration(repo1), today = today).requireSuccess()
            val completedInDb1 = db1.taskDao().getTaskById(taskId)!!
            assertNotNull(completedInDb1.completedAt)
            assertEquals(1.5f, db1.backlogDao().getBacklogById(backlog.id)!!.recoveredHours, 0.001f)
            assertEquals(listOf(60), db1.studyLogDao().getLogsForTask(taskId).map { it.sessionMinutes })

            // Edit estimatedMinutes post-completion from 60 -> 45
            repo1.updateTask(completedInDb1.copy(estimatedMinutes = 45), expectedGeneration = currentGeneration(repo1)).requireSuccess()
            db1.close()

            // Session 2: Reopen file-backed DB and uncomplete -> synthetic 60m log removed, 0.5h preserved
            val db2 = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath)
                .allowMainThreadQueries()
                .build()
            try {
                val repo2 = StudyRepository(db2)
                val reopenedTask = db2.taskDao().getTaskById(taskId)!!
                assertEquals(45, reopenedTask.estimatedMinutes)
                repo2.toggleTaskCompletion(reopenedTask.id, expectedGeneration = currentGeneration(repo2), today = today).requireSuccess()

                assertTrue(
                    "Synthetic completion log must be deleted cleanly after DB reopen and duration edit",
                    db2.studyLogDao().getLogsForTask(taskId).isEmpty()
                )
                val backlogAfterUncomplete = db2.backlogDao().getBacklogById(backlog.id)!!
                assertEquals(0.5f, backlogAfterUncomplete.recoveredHours, 0.001f)
                assertEquals("PARTIALLY_RECOVERED", backlogAfterUncomplete.status)

                // Re-completing credits the updated 45m (0.75h -> 1.25h total) cleanly
                repo2.toggleTaskCompletion(taskId, expectedGeneration = currentGeneration(repo2), today = today).requireSuccess()
                assertEquals(listOf(45), db2.studyLogDao().getLogsForTask(taskId).map { it.sessionMinutes })
                assertEquals(1.25f, db2.backlogDao().getBacklogById(backlog.id)!!.recoveredHours, 0.001f)
            } finally {
                db2.close()
            }
        } finally {
            dbFile.delete()
            File("${dbFile.absolutePath}-wal").delete()
            File("${dbFile.absolutePath}-shm").delete()
        }
    }

    @Test
    fun roomSameDayGenuineAndHistoricalLogsArePreservedAcrossRepeatedUncompletion() = runBlocking {
        val yesterday = LocalDate.of(2026, 3, 9)
        val today = LocalDate.of(2026, 3, 10)
        database.userProfileDao().insertOrUpdate(
            UserProfileEntity(id = 1L, onboardingCompleted = true, lastActiveDate = yesterday.toString())
        )
        val backlog = BacklogEntity(
            id = "bl_room_rem_preserve",
            subjectId = "chemistry",
            chapterName = "Aldehydes",
            topicTitle = "Cannizzaro & Aldol",
            estimatedHoursToClear = 2.0f,
            recoveredHours = 0.25f, // 15m unrelated progress
            status = "PARTIALLY_RECOVERED",
            scheduledRecoveryDate = today.toString()
        )
        database.backlogDao().insertBacklog(backlog)

        // Task 1: Same-day genuine Pomodoro session (actualMinutesSpent > 0)
        val pomodoroTaskId = repository.addTask(
            TaskEntity(
                subjectId = "chemistry",
                title = "Pomodoro Studied Task",
                status = "PENDING",
                scheduledDate = today.toString(),
                estimatedMinutes = 60,
                actualMinutesSpent = 0,
                isBacklog = true,
                backlogReferenceId = backlog.id
            ),
            expectedGeneration = currentGeneration()
        ).requireSuccess()
        repository.recordStudySession(pomodoroTaskId, "chemistry", 30, expectedGeneration = currentGeneration(), today = today).requireSuccess()
        repository.toggleTaskCompletion(pomodoroTaskId, expectedGeneration = currentGeneration(), today = today).requireSuccess()
        assertEquals(0.75f, database.backlogDao().getBacklogById(backlog.id)!!.recoveredHours, 0.001f)
        repository.toggleTaskCompletion(pomodoroTaskId, expectedGeneration = currentGeneration(), today = today).requireSuccess()
        assertEquals(listOf(30), database.studyLogDao().getLogsForTask(pomodoroTaskId).map { it.sessionMinutes })
        assertEquals(0.25f, database.backlogDao().getBacklogById(backlog.id)!!.recoveredHours, 0.001f)

        // Task 2: Same-day historical log + yesterday historical log while actualMinutesSpent == 0
        val multiLogTaskId = repository.addTask(
            TaskEntity(
                subjectId = "chemistry",
                title = "Multi-Historical Log Task",
                status = "PENDING",
                scheduledDate = today.toString(),
                estimatedMinutes = 60,
                actualMinutesSpent = 0,
                isBacklog = true,
                backlogReferenceId = backlog.id
            ),
            expectedGeneration = currentGeneration()
        ).requireSuccess()
        database.studyLogDao().insertLog(
            StudyLogEntity(
                taskId = multiLogTaskId,
                subjectId = "chemistry",
                sessionMinutes = 20,
                sessionDate = yesterday.toString(),
                timestamp = 5_000L
            )
        )
        database.studyLogDao().insertLog(
            StudyLogEntity(
                taskId = multiLogTaskId,
                subjectId = "chemistry",
                sessionMinutes = 25,
                sessionDate = today.toString(),
                timestamp = 6_000L
            )
        )

        repeat(2) {
            repository.toggleTaskCompletion(multiLogTaskId, expectedGeneration = currentGeneration(), today = today).requireSuccess()
            assertEquals(1.0f, database.backlogDao().getBacklogById(backlog.id)!!.recoveredHours, 0.001f)
            repository.toggleTaskCompletion(multiLogTaskId, expectedGeneration = currentGeneration(), today = today).requireSuccess()
            assertEquals(0.25f, database.backlogDao().getBacklogById(backlog.id)!!.recoveredHours, 0.001f)
            assertEquals(listOf(20, 25), database.studyLogDao().getLogsForTask(multiLogTaskId).map { it.sessionMinutes }.sorted())
        }

        // Task 3: Single same-day non-completion log with actualMinutesSpent == 0 (timestamp != completedAt)
        val sameDayExternalLogTaskId = repository.addTask(
            TaskEntity(
                subjectId = "biology",
                title = "Same-Day Pre-Logged Task",
                status = "PENDING",
                scheduledDate = today.toString(),
                estimatedMinutes = 40,
                actualMinutesSpent = 0
            ),
            expectedGeneration = currentGeneration()
        ).requireSuccess()
        database.studyLogDao().insertLog(
            StudyLogEntity(
                taskId = sameDayExternalLogTaskId,
                subjectId = "biology",
                sessionMinutes = 40,
                sessionDate = today.toString(),
                timestamp = 123_456L
            )
        )
        repository.toggleTaskCompletion(sameDayExternalLogTaskId, expectedGeneration = currentGeneration(), today = today).requireSuccess()
        repository.toggleTaskCompletion(sameDayExternalLogTaskId, expectedGeneration = currentGeneration(), today = today).requireSuccess()
        assertEquals(listOf(40), database.studyLogDao().getLogsForTask(sameDayExternalLogTaskId).map { it.sessionMinutes })
    }

    @Test
    fun roomFileBackedCrossDayAndPostCompletionPomodoroPreservesGenuineLogsAndReversesExactCredit() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbFile = File(context.cacheDir, "smartstudy_synth_crossday_${System.nanoTime()}.db")
        val day1 = LocalDate.of(2026, 3, 10)
        val day2 = LocalDate.of(2026, 3, 11)

        try {
            // Session 1 (Day 1): Complete unstudied 60m task, edit estimatedMinutes -> 45, record genuine 25m Pomodoro, close DB
            val db1 = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath)
                .allowMainThreadQueries()
                .build()
            val repo1 = StudyRepository(db1)
            db1.userProfileDao().insertOrUpdate(
                UserProfileEntity(
                    id = 1L,
                    onboardingCompleted = true,
                    streakCurrent = 1,
                    streakLongest = 1,
                    lastActiveDate = day1.minusDays(1).toString()
                )
            )
            val backlog = BacklogEntity(
                id = "bl_room_synth_crossday",
                subjectId = "physics",
                chapterName = "Nuclei",
                topicTitle = "Binding Energy",
                estimatedHoursToClear = 3.0f, // 180m
                recoveredHours = 0.5f, // 30m from another task
                status = "PARTIALLY_RECOVERED",
                scheduledRecoveryDate = day1.toString()
            )
            db1.backlogDao().insertBacklog(backlog)
            val taskId = repo1.addTask(
                TaskEntity(
                    subjectId = "physics",
                    title = "Backlog Recovery: Binding Energy",
                    status = "PENDING",
                    scheduledDate = day1.toString(),
                    scheduledStartTime = "06:00",
                    estimatedMinutes = 60,
                    actualMinutesSpent = 0,
                    isBacklog = true,
                    backlogReferenceId = backlog.id
                ),
                expectedGeneration = currentGeneration(repo1)
            ).requireSuccess()

            // Complete on Day 1 -> synthetic 60m log + completedAt persisted
            repo1.toggleTaskCompletion(taskId, expectedGeneration = currentGeneration(repo1), today = day1).requireSuccess()
            val completedDay1 = db1.taskDao().getTaskById(taskId)!!
            val completedAtTimestamp = completedDay1.completedAt!!
            assertEquals(1.5f, db1.backlogDao().getBacklogById(backlog.id)!!.recoveredHours, 0.001f)
            assertEquals(listOf(60), db1.studyLogDao().getLogsForTask(taskId).map { it.sessionMinutes })

            // Edit estimatedMinutes post-completion (60 -> 45) & record genuine 25m Pomodoro afterward
            repo1.updateTask(completedDay1.copy(estimatedMinutes = 45), expectedGeneration = currentGeneration(repo1)).requireSuccess()
            repo1.recordStudySession(taskId, "physics", 25, expectedGeneration = currentGeneration(repo1), today = day1).requireSuccess()
            assertEquals(2, db1.studyLogDao().getLogsForTask(taskId).size)
            assertEquals(1.5f + 25f / 60f, db1.backlogDao().getBacklogById(backlog.id)!!.recoveredHours, 0.001f)
            db1.close()

            // Session 2 (Day 2, after midnight & app restart): reopen DB and uncomplete
            val db2 = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath)
                .allowMainThreadQueries()
                .build()
            try {
                val repo2 = StudyRepository(db2)
                val reopened = db2.taskDao().getTaskById(taskId)!!
                assertEquals(45, reopened.estimatedMinutes)
                assertEquals(25, reopened.actualMinutesSpent)

                repo2.toggleTaskCompletion(reopened.id, expectedGeneration = currentGeneration(repo2), today = day2).requireSuccess()
                val logsAfterUncomplete = db2.studyLogDao().getLogsForTask(taskId)
                assertEquals(1, logsAfterUncomplete.size)
                assertEquals(25, logsAfterUncomplete.single().sessionMinutes)
                assertTrue(logsAfterUncomplete.single().timestamp != completedAtTimestamp)
                assertEquals(0.5f, db2.backlogDao().getBacklogById(backlog.id)!!.recoveredHours, 0.001f)
                assertEquals("PARTIALLY_RECOVERED", db2.backlogDao().getBacklogById(backlog.id)!!.status)

                // Repeated completion & uncompletion preserves genuine 25m Pomodoro and never duplicates logs/credit
                repeat(2) {
                    repo2.toggleTaskCompletion(taskId, expectedGeneration = currentGeneration(repo2), today = day2).requireSuccess()
                    assertEquals(listOf(25), db2.studyLogDao().getLogsForTask(taskId).map { it.sessionMinutes })
                    assertEquals(0.5f + 25f / 60f, db2.backlogDao().getBacklogById(backlog.id)!!.recoveredHours, 0.001f)

                    repo2.toggleTaskCompletion(taskId, expectedGeneration = currentGeneration(repo2), today = day2).requireSuccess()
                    assertEquals(listOf(25), db2.studyLogDao().getLogsForTask(taskId).map { it.sessionMinutes })
                    assertEquals(0.5f, db2.backlogDao().getBacklogById(backlog.id)!!.recoveredHours, 0.001f)
                }
            } finally {
                db2.close()
            }
        } finally {
            dbFile.delete()
            File("${dbFile.absolutePath}-wal").delete()
            File("${dbFile.absolutePath}-shm").delete()
        }
    }

    @Test
    fun roomCrossDayPlainUnstudiedCompletionRevertsSyntheticLogAndStreakCleanly() = runBlocking {
        val day1 = LocalDate.of(2026, 3, 10)
        val day2 = LocalDate.of(2026, 3, 11)
        val day0 = day1.minusDays(1)
        database.userProfileDao().insertOrUpdate(
            UserProfileEntity(
                id = 1L,
                onboardingCompleted = true,
                streakCurrent = 1,
                streakLongest = 1,
                lastActiveDate = day0.toString()
            )
        )
        database.studyLogDao().insertLog(
            StudyLogEntity(
                taskId = null,
                subjectId = "mathematics",
                sessionMinutes = 30,
                sessionDate = day0.toString(),
                timestamp = 1_000L
            )
        )
        val taskId = repository.addTask(
            TaskEntity(
                subjectId = "biology",
                title = "Human Reproduction Review",
                status = "PENDING",
                scheduledDate = day1.toString(),
                estimatedMinutes = 50,
                actualMinutesSpent = 0
            ),
            expectedGeneration = currentGeneration()
        ).requireSuccess()

        // Complete on Day 1 -> streak = 2, 1 synthetic 50m log
        repository.toggleTaskCompletion(taskId, expectedGeneration = currentGeneration(), today = day1).requireSuccess()
        assertEquals(listOf(50), database.studyLogDao().getLogsForTask(taskId).map { it.sessionMinutes })
        assertEquals(2, database.userProfileDao().getProfile()!!.streakCurrent)
        assertEquals(day1.toString(), database.userProfileDao().getProfile()!!.lastActiveDate)

        // Uncomplete on Day 2 -> Day 1 synthetic log removed & streak restored cleanly to Day 0
        repository.toggleTaskCompletion(taskId, expectedGeneration = currentGeneration(), today = day2).requireSuccess()
        assertTrue(database.studyLogDao().getLogsForTask(taskId).isEmpty())
        assertEquals(1, database.userProfileDao().getProfile()!!.streakCurrent)
        assertEquals(day0.toString(), database.userProfileDao().getProfile()!!.lastActiveDate)
    }

    @Test
    fun roomV1SchemaBaselineAndPopulatedDatabaseSurviveReopenWithoutDestructiveFallback() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()

        // 1. Verify exported Room v1 schema JSON exists in test resources and covers all 7 entities
        val schemaStream = requireNotNull(
            javaClass.classLoader?.getResourceAsStream("com.example.data.db.AppDatabase/1.json")
        ) {
            "Expected exported Room schema com.example.data.db.AppDatabase/1.json in test resources"
        }
        val schemaJson = schemaStream.bufferedReader().use { it.readText() }
        val rootJson = org.json.JSONObject(schemaJson)
        val dbJson = rootJson.getJSONObject("database")
        assertEquals(1, dbJson.getInt("version"))
        val entitiesJson = dbJson.getJSONArray("entities")
        val exportedTables = (0 until entitiesJson.length())
            .map { idx -> entitiesJson.getJSONObject(idx).getString("tableName") }
            .toSet()
        assertEquals(
            setOf(
                "user_profile",
                "subjects",
                "chapters",
                "tasks",
                "backlogs",
                "study_logs",
                "chat_messages"
            ),
            exportedTables
        )

        // 2. Verify populated v1 file-backed database preserves all 7 entity tables across close/reopen
        val dbFile = File(context.cacheDir, "smartstudy_v1_baseline_${System.nanoTime()}.db")
        val today = LocalDate.of(2026, 3, 15)
        try {
            val db1 = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath)
                .allowMainThreadQueries()
                .build()
            val repo1 = StudyRepository(db1)

            val expectedProfile = UserProfileEntity(
                id = 1L,
                displayName = "Aarav Sharma",
                grade = "12",
                stream = "PCM",
                targetExams = "JEE_MAIN,JEE_ADV",
                targetYear = 2026,
                schoolOrCoaching = "Resonance",
                dailyTargetHours = 8.0f,
                productiveTimeSlots = "EARLY_MORNING,EVENING",
                breakPreferenceMinutes = 15,
                streakCurrent = 4,
                streakLongest = 7,
                lastActiveDate = today.toString(),
                onboardingCompleted = true
            )
            val expectedSubjects = listOf(
                SubjectEntity("physics", "Physics", "#3B82F6", "atom", 1, 1, 5)
            )
            val expectedChapters = listOf(
                com.example.data.model.ChapterEntity(
                    id = "phy_11_kinematics",
                    subjectId = "physics",
                    name = "Kinematics",
                    classLevel = "11",
                    weightageInTargetExam = "HIGH",
                    status = "MASTERED",
                    confidenceLevel = 5,
                    keyFormulaSummary = "v = u + at"
                )
            )
            val expectedBacklog = BacklogEntity(
                id = "bl_v1_baseline",
                subjectId = "physics",
                chapterName = "Rotational Motion",
                topicTitle = "Torque & Angular Momentum",
                urgency = "CRITICAL",
                difficulty = "HARD",
                estimatedHoursToClear = 3.0f,
                recoveredHours = 1.0f,
                status = "PARTIALLY_RECOVERED",
                scheduledRecoveryDate = today.plusDays(1).toString(),
                createdReason = "MANUAL_ENTRY",
                createdAt = 1_700_000_000_000L
            )
            db1.userProfileDao().insertOrUpdate(expectedProfile)
            db1.subjectDao().insertAll(expectedSubjects)
            db1.chapterDao().insertAll(expectedChapters)
            db1.backlogDao().insertBacklog(expectedBacklog)

            val taskId = repo1.addTask(
                TaskEntity(
                    subjectId = "physics",
                    chapterId = "phy_11_kinematics",
                    title = "Completed Mock Review",
                    description = "Full kinematics revision",
                    taskType = "REVISION",
                    priority = "HIGH",
                    status = "COMPLETED",
                    scheduledDate = today.toString(),
                    scheduledStartTime = "07:00",
                    estimatedMinutes = 60,
                    actualMinutesSpent = 60,
                    isBacklog = true,
                    backlogReferenceId = expectedBacklog.id,
                    createdAt = 1_700_000_100_000L,
                    completedAt = 1_700_000_200_000L
                ),
                expectedGeneration = currentGeneration(repo1)
            ).requireSuccess()
            db1.studyLogDao().insertLog(
                StudyLogEntity(
                    taskId = taskId,
                    subjectId = "physics",
                    sessionMinutes = 60,
                    sessionDate = today.toString(),
                    timestamp = 1_700_000_200_000L
                )
            )
            db1.studyLogDao().insertLog(
                StudyLogEntity(
                    taskId = null,
                    subjectId = "physics",
                    sessionMinutes = 30,
                    sessionDate = today.minusDays(1).toString(),
                    timestamp = 1_699_900_000_000L
                )
            )
            db1.chatDao().insertMessage(
                com.example.data.model.ChatMessageEntity(
                    role = "user",
                    content = "Explain parallel axis theorem",
                    timestamp = 1_700_000_300_000L
                )
            )
            db1.close()

            // Reopen existing DB with MIGRATION_1_2 registered and confirm initialization does not overwrite & all records remain intact
            val db2 = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath)
                .addMigrations(AppDatabase.MIGRATION_1_2)
                .allowMainThreadQueries()
                .build()
            try {
                assertEquals(2, db2.openHelper.readableDatabase.version)
                val repo2 = StudyRepository(db2)
                repo2.initializeDatabaseIfEmpty().requireSuccess()

                assertEquals(expectedProfile, db2.userProfileDao().getProfile())
                assertEquals(expectedSubjects, db2.subjectDao().getAllSubjectsSync())
                assertEquals(expectedChapters, db2.chapterDao().getAllChaptersSync())
                assertEquals(expectedBacklog, db2.backlogDao().getBacklogById(expectedBacklog.id))

                val reopenedTask = db2.taskDao().getTaskById(taskId)
                assertNotNull(reopenedTask)
                assertEquals("COMPLETED", reopenedTask!!.status)
                assertEquals(1_700_000_200_000L, reopenedTask.completedAt)
                assertEquals(60, reopenedTask.actualMinutesSpent)

                val reopenedLogs = db2.studyLogDao().getAllLogsSync()
                assertEquals(2, reopenedLogs.size)
                assertEquals(90, reopenedLogs.sumOf { it.sessionMinutes })
                assertTrue(reopenedLogs.any { it.taskId == taskId && it.sessionMinutes == 60 })
                assertTrue(reopenedLogs.any { it.taskId == null && it.sessionMinutes == 30 })

                val reopenedChats = db2.chatDao().getAllMessages().first()
                assertEquals(1, reopenedChats.size)
                assertEquals("Explain parallel axis theorem", reopenedChats.single().content)
            } finally {
                db2.close()
            }
        } finally {
            dbFile.delete()
            File("${dbFile.absolutePath}-wal").delete()
            File("${dbFile.absolutePath}-shm").delete()
        }
    }

    @Test
    fun roomTaskInsertCollisionAbortsAndDoesNotOverwriteExistingTask() = runBlocking {
        val originalId = repository.addTask(
            TaskEntity(
                subjectId = "physics",
                title = "Rotational Motion PYQs",
                description = "Keep original task intact",
                status = "COMPLETED",
                scheduledDate = "2026-03-10",
                scheduledStartTime = "08:00",
                estimatedMinutes = 60,
                actualMinutesSpent = 50,
                completedAt = 9_999L
            ),
            expectedGeneration = currentGeneration()
        ).requireSuccess()
        assertTrue(originalId > 0L)

        // Single insertTask collision must abort and preserve original row
        val singleCollision = runCatching {
            database.taskDao().insertTask(
                TaskEntity(
                    id = originalId,
                    subjectId = "chemistry",
                    title = "Overwritten Task",
                    status = "PENDING",
                    scheduledDate = "2026-03-11",
                    estimatedMinutes = 15,
                    actualMinutesSpent = 0
                )
            )
        }
        assertTrue(singleCollision.exceptionOrNull() is SQLiteConstraintException)

        // Bulk insertTasks collision must also abort without overwriting original row
        val bulkCollision = runCatching {
            database.taskDao().insertTasks(
                listOf(
                    TaskEntity(
                        id = originalId,
                        subjectId = "mathematics",
                        title = "Bulk Overwrite",
                        status = "PENDING",
                        scheduledDate = "2026-03-12",
                        estimatedMinutes = 30
                    )
                )
            )
        }
        assertTrue(bulkCollision.exceptionOrNull() is SQLiteConstraintException)

        val preserved = database.taskDao().getTaskById(originalId)!!
        assertEquals("Rotational Motion PYQs", preserved.title)
        assertEquals("COMPLETED", preserved.status)
        assertEquals(50, preserved.actualMinutesSpent)
        assertEquals(9_999L, preserved.completedAt)

        // Legitimate edit via updateTask continues to work normally
        repository.updateTask(preserved.copy(title = "Updated Rotational PYQs"), expectedGeneration = currentGeneration()).requireSuccess()
        val edited = database.taskDao().getTaskById(originalId)!!
        assertEquals("Updated Rotational PYQs", edited.title)
        assertEquals("COMPLETED", edited.status)
        assertEquals(9_999L, edited.completedAt)
    }

    @Test
    fun roomStudyLogInsertCollisionAbortsAndPreservesHistoricalLog() = runBlocking {
        database.studyLogDao().insertLog(
            StudyLogEntity(
                taskId = null,
                subjectId = "physics",
                sessionMinutes = 45,
                sessionDate = "2026-03-09",
                timestamp = 5_000L
            )
        )
        val existingLog = database.studyLogDao().getAllLogsSync().single()
        assertTrue(existingLog.id > 0L)

        // Colliding StudyLogEntity primary key must abort and never overwrite historical session
        val logCollision = runCatching {
            database.studyLogDao().insertLog(
                StudyLogEntity(
                    id = existingLog.id,
                    taskId = 999L,
                    subjectId = "chemistry",
                    sessionMinutes = 5,
                    sessionDate = "2026-03-10",
                    timestamp = 6_000L
                )
            )
        }
        assertTrue(logCollision.exceptionOrNull() is SQLiteConstraintException)

        val logsAfter = database.studyLogDao().getAllLogsSync()
        assertEquals(1, logsAfter.size)
        val preserved = logsAfter.single()
        assertEquals(existingLog.id, preserved.id)
        assertNull(preserved.taskId)
        assertEquals("physics", preserved.subjectId)
        assertEquals(45, preserved.sessionMinutes)
        assertEquals("2026-03-09", preserved.sessionDate)
        assertEquals(5_000L, preserved.timestamp)

        // Backlog & Chat single-row creation collisions also abort, while UserProfile upsert still works
        database.backlogDao().insertBacklog(
            BacklogEntity(
                id = "bl_abort_check",
                subjectId = "physics",
                chapterName = "Optics",
                topicTitle = "Wave Optics"
            )
        )
        val backlogCollision = runCatching {
            database.backlogDao().insertBacklog(
                BacklogEntity(
                    id = "bl_abort_check",
                    subjectId = "chemistry",
                    chapterName = "Overwritten",
                    topicTitle = "Overwritten"
                )
            )
        }
        assertTrue(backlogCollision.exceptionOrNull() is SQLiteConstraintException)
        assertEquals("Optics", database.backlogDao().getBacklogById("bl_abort_check")!!.chapterName)

        database.chatDao().insertMessage(
            ChatMessageEntity(role = "user", content = "Original question", timestamp = 1_000L)
        )
        val existingChat = database.chatDao().getAllMessages().first().single()
        val chatCollision = runCatching {
            database.chatDao().insertMessage(
                ChatMessageEntity(
                    id = existingChat.id,
                    role = "model",
                    content = "Overwritten reply",
                    timestamp = 2_000L
                )
            )
        }
        assertTrue(chatCollision.exceptionOrNull() is SQLiteConstraintException)
        assertEquals("Original question", database.chatDao().getAllMessages().first().single().content)

        // Intentional profile upsert continues to update singleton profile cleanly
        database.userProfileDao().insertOrUpdate(UserProfileEntity(id = 1L, displayName = "First Name"))
        database.userProfileDao().insertOrUpdate(UserProfileEntity(id = 1L, displayName = "Updated Name"))
        assertEquals("Updated Name", database.userProfileDao().getProfile()!!.displayName)
    }

    @Test
    fun roomBacklogDeletionRejectsLinkedTasksAndProgressWhileAllowingEmptyUnlinkedDelete() = runBlocking {
        val backlogWithTask = BacklogEntity(
            id = "bl_linked_guard",
            subjectId = "physics",
            chapterName = "Electrostatics",
            topicTitle = "Gauss Law",
            estimatedHoursToClear = 2.0f,
            recoveredHours = 0f,
            status = "SCHEDULED",
            scheduledRecoveryDate = "2026-03-11"
        )
        val backlogWithProgress = BacklogEntity(
            id = "bl_progress_guard",
            subjectId = "chemistry",
            chapterName = "Thermodynamics",
            topicTitle = "Entropy",
            estimatedHoursToClear = 3.0f,
            recoveredHours = 1.0f,
            status = "PARTIALLY_RECOVERED"
        )
        val clearedBacklog = BacklogEntity(
            id = "bl_cleared_guard",
            subjectId = "mathematics",
            chapterName = "Matrices",
            topicTitle = "Determinants",
            estimatedHoursToClear = 2.0f,
            recoveredHours = 2.0f,
            status = "CLEARED"
        )
        val unlinkedEmptyBacklog = BacklogEntity(
            id = "bl_empty_deletable",
            subjectId = "biology",
            chapterName = "Genetics",
            topicTitle = "Linkage",
            estimatedHoursToClear = 1.0f,
            recoveredHours = 0f,
            status = "UNRESOLVED"
        )
        database.backlogDao().insertAll(
            listOf(backlogWithTask, backlogWithProgress, clearedBacklog, unlinkedEmptyBacklog)
        )

        val linkedTaskId = repository.addTask(
            TaskEntity(
                subjectId = "physics",
                title = "Backlog Recovery: Gauss Law",
                status = "PENDING",
                scheduledDate = "2026-03-11",
                scheduledStartTime = "06:00",
                estimatedMinutes = 60,
                isBacklog = true,
                backlogReferenceId = backlogWithTask.id
            ),
            expectedGeneration = currentGeneration()
        ).requireSuccess()
        database.studyLogDao().insertLog(
            StudyLogEntity(
                taskId = linkedTaskId,
                subjectId = "physics",
                sessionMinutes = 25,
                sessionDate = "2026-03-10",
                timestamp = 7_000L
            )
        )

        // 1. Deleting a backlog that still has linked tasks must be rejected with zero data loss
        val linkedDeleteAttempt = runCatching { repository.deleteBacklog(backlogWithTask, expectedGeneration = currentGeneration()) }
        assertTrue(linkedDeleteAttempt.exceptionOrNull() is IllegalStateException)
        assertNotNull(database.backlogDao().getBacklogById(backlogWithTask.id))
        val preservedTask = database.taskDao().getTaskById(linkedTaskId)
        assertNotNull(preservedTask)
        assertEquals(backlogWithTask.id, preservedTask!!.backlogReferenceId)
        assertEquals(1, database.studyLogDao().getLogsForTask(linkedTaskId).size)

        // 2. Deleting a backlog with recoveredHours or CLEARED status must be rejected to preserve progress
        val progressDeleteAttempt = runCatching { repository.deleteBacklog(backlogWithProgress, expectedGeneration = currentGeneration()) }
        assertTrue(progressDeleteAttempt.exceptionOrNull() is IllegalStateException)
        assertEquals(1.0f, database.backlogDao().getBacklogById(backlogWithProgress.id)!!.recoveredHours, 0.001f)

        val clearedDeleteAttempt = runCatching { repository.deleteBacklog(clearedBacklog, expectedGeneration = currentGeneration()) }
        assertTrue(clearedDeleteAttempt.exceptionOrNull() is IllegalStateException)
        assertEquals("CLEARED", database.backlogDao().getBacklogById(clearedBacklog.id)!!.status)

        // 3. Deleting an unlinked zero-progress backlog succeeds transactionally without harming other rows
        repository.deleteBacklog(unlinkedEmptyBacklog, expectedGeneration = currentGeneration()).requireSuccess()
        assertNull(database.backlogDao().getBacklogById(unlinkedEmptyBacklog.id))
        assertNotNull(database.backlogDao().getBacklogById(backlogWithTask.id))
        assertNotNull(database.backlogDao().getBacklogById(backlogWithProgress.id))
        assertNotNull(database.backlogDao().getBacklogById(clearedBacklog.id))
        assertNotNull(database.taskDao().getTaskById(linkedTaskId))
        assertEquals(1, database.studyLogDao().getLogsForTask(linkedTaskId).size)
    }

    private data class IndexMetadata(
        val unique: Int,
        val columns: List<String>
    )

    private data class FullDatabaseSnapshot(
        val profiles: List<UserProfileEntity>,
        val subjects: List<SubjectEntity>,
        val chapters: List<ChapterEntity>,
        val backlogs: List<BacklogEntity>,
        val tasks: List<TaskEntity>,
        val studyLogs: List<StudyLogEntity>,
        val chatMessages: List<ChatMessageEntity>
    )

    private fun readCustomIndexMetadata(
        db: SupportSQLiteDatabase,
        tableName: String
    ): Map<String, IndexMetadata> {
        val allowedTables = setOf(
            "user_profile",
            "subjects",
            "chapters",
            "tasks",
            "backlogs",
            "study_logs",
            "chat_messages"
        )
        val allowedCustomIndices = setOf(
            "idx_chapters_subject_id",
            "idx_tasks_scheduled_date",
            "idx_tasks_backlog_reference_id",
            "idx_tasks_status_scheduled_date",
            "idx_study_logs_task_id",
            "idx_study_logs_session_date"
        )
        require(tableName in allowedTables) { "Unexpected table identifier: $tableName" }

        val customIndices = mutableListOf<Pair<String, Int>>()
        db.query("PRAGMA index_list(`$tableName`)").use { cursor ->
            val nameIdx = cursor.getColumnIndexOrThrow("name")
            val uniqueIdx = cursor.getColumnIndexOrThrow("unique")
            while (cursor.moveToNext()) {
                val indexName = cursor.getString(nameIdx)
                if (!indexName.startsWith("sqlite_autoindex_")) {
                    require(indexName in allowedCustomIndices) {
                        "Unexpected custom index identifier: $indexName on $tableName"
                    }
                    customIndices.add(indexName to cursor.getInt(uniqueIdx))
                }
            }
        }

        val result = linkedMapOf<String, IndexMetadata>()
        for ((indexName, uniqueFlag) in customIndices) {
            val cols = mutableListOf<Pair<Int, String>>()
            db.query("PRAGMA index_info(`$indexName`)").use { infoCursor ->
                val seqIdx = infoCursor.getColumnIndexOrThrow("seqno")
                val colNameIdx = infoCursor.getColumnIndexOrThrow("name")
                while (infoCursor.moveToNext()) {
                    cols.add(infoCursor.getInt(seqIdx) to infoCursor.getString(colNameIdx))
                }
            }
            result[indexName] = IndexMetadata(
                unique = uniqueFlag,
                columns = cols.sortedBy { it.first }.map { it.second }
            )
        }
        return result
    }

    private fun assertExpectedV2Indices(db: SupportSQLiteDatabase) {
        val expectedIndicesByTable = mapOf(
            "user_profile" to emptyMap(),
            "subjects" to emptyMap(),
            "chapters" to mapOf(
                "idx_chapters_subject_id" to IndexMetadata(unique = 0, columns = listOf("subjectId"))
            ),
            "tasks" to mapOf(
                "idx_tasks_scheduled_date" to IndexMetadata(unique = 0, columns = listOf("scheduledDate")),
                "idx_tasks_backlog_reference_id" to IndexMetadata(unique = 0, columns = listOf("backlogReferenceId")),
                "idx_tasks_status_scheduled_date" to IndexMetadata(
                    unique = 0,
                    columns = listOf("status", "scheduledDate")
                )
            ),
            "backlogs" to emptyMap(),
            "study_logs" to mapOf(
                "idx_study_logs_task_id" to IndexMetadata(unique = 0, columns = listOf("taskId")),
                "idx_study_logs_session_date" to IndexMetadata(unique = 0, columns = listOf("sessionDate"))
            ),
            "chat_messages" to emptyMap()
        )
        expectedIndicesByTable.forEach { (table, expectedMeta) ->
            assertEquals(
                "SQLite index metadata mismatch on table $table",
                expectedMeta,
                readCustomIndexMetadata(db, table)
            )
        }
    }

    private fun readForeignKeyCount(db: SupportSQLiteDatabase, tableName: String): Int {
        val allowedTables = setOf(
            "user_profile",
            "subjects",
            "chapters",
            "tasks",
            "backlogs",
            "study_logs",
            "chat_messages"
        )
        require(tableName in allowedTables) { "Unexpected table identifier: $tableName" }
        db.query("PRAGMA foreign_key_list(`$tableName`)").use { cursor ->
            return cursor.count
        }
    }

    private fun readIntegrityCheck(db: SupportSQLiteDatabase): String {
        db.query("PRAGMA integrity_check").use { cursor ->
            assertTrue(cursor.moveToFirst())
            return cursor.getString(0)
        }
    }

    private fun readFullSnapshotFromSqlite(db: SupportSQLiteDatabase): FullDatabaseSnapshot {
        val profiles = mutableListOf<UserProfileEntity>()
        db.query(
            """
            SELECT id, displayName, grade, stream, targetExams, targetYear,
                   schoolOrCoaching, dailyTargetHours, productiveTimeSlots,
                   breakPreferenceMinutes, streakCurrent, streakLongest,
                   lastActiveDate, onboardingCompleted
            FROM user_profile ORDER BY id ASC
            """.trimIndent()
        ).use { c ->
            while (c.moveToNext()) {
                profiles.add(
                    UserProfileEntity(
                        id = c.getLong(0),
                        displayName = c.getString(1),
                        grade = c.getString(2),
                        stream = c.getString(3),
                        targetExams = c.getString(4),
                        targetYear = c.getInt(5),
                        schoolOrCoaching = c.getString(6),
                        dailyTargetHours = c.getFloat(7),
                        productiveTimeSlots = c.getString(8),
                        breakPreferenceMinutes = c.getInt(9),
                        streakCurrent = c.getInt(10),
                        streakLongest = c.getInt(11),
                        lastActiveDate = c.getString(12),
                        onboardingCompleted = c.getInt(13) != 0
                    )
                )
            }
        }

        val subjects = mutableListOf<SubjectEntity>()
        db.query(
            """
            SELECT id, name, colorHex, iconName, totalChapters, completedChapters, priorityScore
            FROM subjects ORDER BY id ASC
            """.trimIndent()
        ).use { c ->
            while (c.moveToNext()) {
                subjects.add(
                    SubjectEntity(
                        id = c.getString(0),
                        name = c.getString(1),
                        colorHex = c.getString(2),
                        iconName = c.getString(3),
                        totalChapters = c.getInt(4),
                        completedChapters = c.getInt(5),
                        priorityScore = c.getInt(6)
                    )
                )
            }
        }

        val chapters = mutableListOf<ChapterEntity>()
        db.query(
            """
            SELECT id, subjectId, name, classLevel, weightageInTargetExam,
                   status, confidenceLevel, keyFormulaSummary
            FROM chapters ORDER BY id ASC
            """.trimIndent()
        ).use { c ->
            while (c.moveToNext()) {
                chapters.add(
                    ChapterEntity(
                        id = c.getString(0),
                        subjectId = c.getString(1),
                        name = c.getString(2),
                        classLevel = c.getString(3),
                        weightageInTargetExam = c.getString(4),
                        status = c.getString(5),
                        confidenceLevel = c.getInt(6),
                        keyFormulaSummary = c.getString(7)
                    )
                )
            }
        }

        val backlogs = mutableListOf<BacklogEntity>()
        db.query(
            """
            SELECT id, subjectId, chapterName, topicTitle, urgency, difficulty,
                   estimatedHoursToClear, recoveredHours, status, scheduledRecoveryDate,
                   createdReason, createdAt
            FROM backlogs ORDER BY id ASC
            """.trimIndent()
        ).use { c ->
            while (c.moveToNext()) {
                backlogs.add(
                    BacklogEntity(
                        id = c.getString(0),
                        subjectId = c.getString(1),
                        chapterName = c.getString(2),
                        topicTitle = c.getString(3),
                        urgency = c.getString(4),
                        difficulty = c.getString(5),
                        estimatedHoursToClear = c.getFloat(6),
                        recoveredHours = c.getFloat(7),
                        status = c.getString(8),
                        scheduledRecoveryDate = if (c.isNull(9)) null else c.getString(9),
                        createdReason = c.getString(10),
                        createdAt = c.getLong(11)
                    )
                )
            }
        }

        val tasks = mutableListOf<TaskEntity>()
        db.query(
            """
            SELECT id, subjectId, chapterId, title, description, taskType, priority,
                   status, scheduledDate, scheduledStartTime, estimatedMinutes,
                   actualMinutesSpent, isBacklog, backlogReferenceId, createdAt, completedAt
            FROM tasks ORDER BY id ASC
            """.trimIndent()
        ).use { c ->
            while (c.moveToNext()) {
                tasks.add(
                    TaskEntity(
                        id = c.getLong(0),
                        subjectId = c.getString(1),
                        chapterId = if (c.isNull(2)) null else c.getString(2),
                        title = c.getString(3),
                        description = c.getString(4),
                        taskType = c.getString(5),
                        priority = c.getString(6),
                        status = c.getString(7),
                        scheduledDate = c.getString(8),
                        scheduledStartTime = if (c.isNull(9)) null else c.getString(9),
                        estimatedMinutes = c.getInt(10),
                        actualMinutesSpent = c.getInt(11),
                        isBacklog = c.getInt(12) != 0,
                        backlogReferenceId = if (c.isNull(13)) null else c.getString(13),
                        createdAt = c.getLong(14),
                        completedAt = if (c.isNull(15)) null else c.getLong(15)
                    )
                )
            }
        }

        val studyLogs = mutableListOf<StudyLogEntity>()
        db.query(
            """
            SELECT id, taskId, subjectId, sessionMinutes, sessionDate, timestamp
            FROM study_logs ORDER BY id ASC
            """.trimIndent()
        ).use { c ->
            while (c.moveToNext()) {
                studyLogs.add(
                    StudyLogEntity(
                        id = c.getLong(0),
                        taskId = if (c.isNull(1)) null else c.getLong(1),
                        subjectId = c.getString(2),
                        sessionMinutes = c.getInt(3),
                        sessionDate = c.getString(4),
                        timestamp = c.getLong(5)
                    )
                )
            }
        }

        val chatMessages = mutableListOf<ChatMessageEntity>()
        db.query(
            """
            SELECT id, role, content, timestamp
            FROM chat_messages ORDER BY id ASC
            """.trimIndent()
        ).use { c ->
            while (c.moveToNext()) {
                chatMessages.add(
                    ChatMessageEntity(
                        id = c.getLong(0),
                        role = c.getString(1),
                        content = c.getString(2),
                        timestamp = c.getLong(3)
                    )
                )
            }
        }

        return FullDatabaseSnapshot(
            profiles = profiles,
            subjects = subjects,
            chapters = chapters,
            backlogs = backlogs,
            tasks = tasks,
            studyLogs = studyLogs,
            chatMessages = chatMessages
        )
    }

    private suspend fun readFullSnapshotFromDaos(db: AppDatabase): FullDatabaseSnapshot {
        val profile = listOfNotNull(db.userProfileDao().getProfile())
        val subjects = db.subjectDao().getAllSubjectsSync().sortedBy { it.id }
        val chapters = db.chapterDao().getAllChaptersSync().sortedBy { it.id }
        val backlogs = db.backlogDao().getAllBacklogs().first().sortedBy { it.id }
        val tasks = db.taskDao().getAllTasks().first().sortedBy { it.id }
        val studyLogs = db.studyLogDao().getAllLogsSync().sortedBy { it.id }
        val chatMessages = db.chatDao().getAllMessages().first().sortedBy { it.id }
        return FullDatabaseSnapshot(
            profiles = profile,
            subjects = subjects,
            chapters = chapters,
            backlogs = backlogs,
            tasks = tasks,
            studyLogs = studyLogs,
            chatMessages = chatMessages
        )
    }

    @Test
    fun roomMigration1To2PreservesAllStudentDataAndCreatesExpectedIndices() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "smartstudy_mig_1_to_2_${System.nanoTime()}.db"
        val helper = MigrationTestHelper(
            InstrumentationRegistry.getInstrumentation(),
            AppDatabase::class.java
        )
        val allTables = listOf(
            "user_profile",
            "subjects",
            "chapters",
            "tasks",
            "backlogs",
            "study_logs",
            "chat_messages"
        )

        val expectedSnapshot = FullDatabaseSnapshot(
            profiles = listOf(
                UserProfileEntity(
                    id = 1L,
                    displayName = "Ananya Verma",
                    grade = "12",
                    stream = "PCM",
                    targetExams = "JEE_MAIN,JEE_ADV",
                    targetYear = 2026,
                    schoolOrCoaching = "Allen Career Institute",
                    dailyTargetHours = 7.5f,
                    productiveTimeSlots = "EARLY_MORNING,EVENING",
                    breakPreferenceMinutes = 10,
                    streakCurrent = 5,
                    streakLongest = 12,
                    lastActiveDate = "2026-03-14",
                    onboardingCompleted = true
                )
            ),
            subjects = listOf(
                SubjectEntity("chemistry", "Chemistry", "#10B981", "flask", 12, 4, 4),
                SubjectEntity("physics", "Physics", "#3B82F6", "atom", 10, 3, 5)
            ),
            chapters = listOf(
                ChapterEntity(
                    id = "chem_12_electrochem",
                    subjectId = "chemistry",
                    name = "Electrochemistry",
                    classLevel = "12",
                    weightageInTargetExam = "HIGH",
                    status = "PRACTICE_PENDING",
                    confidenceLevel = 3,
                    keyFormulaSummary = "E = E0 - (0.059/n)logQ"
                ),
                ChapterEntity(
                    id = "phy_11_kinematics",
                    subjectId = "physics",
                    name = "Kinematics",
                    classLevel = "11",
                    weightageInTargetExam = "HIGH",
                    status = "MASTERED",
                    confidenceLevel = 5,
                    keyFormulaSummary = "v = u + at"
                )
            ),
            backlogs = listOf(
                BacklogEntity(
                    id = "bl_cleared_2",
                    subjectId = "chemistry",
                    chapterName = "Chemical Kinetics",
                    topicTitle = "First Order Reactions",
                    urgency = "MODERATE",
                    difficulty = "MODERATE",
                    estimatedHoursToClear = 2.0f,
                    recoveredHours = 2.0f,
                    status = "CLEARED",
                    scheduledRecoveryDate = null,
                    createdReason = "MISSED_DEADLINE",
                    createdAt = 1773100000000L
                ),
                BacklogEntity(
                    id = "bl_partial_1",
                    subjectId = "physics",
                    chapterName = "Rotational Motion",
                    topicTitle = "Moment of Inertia",
                    urgency = "CRITICAL",
                    difficulty = "HARD",
                    estimatedHoursToClear = 3.0f,
                    recoveredHours = 1.5f,
                    status = "PARTIALLY_RECOVERED",
                    scheduledRecoveryDate = "2026-03-16",
                    createdReason = "MANUAL_ENTRY",
                    createdAt = 1773000000000L
                )
            ),
            tasks = listOf(
                TaskEntity(
                    id = 101L,
                    subjectId = "physics",
                    chapterId = null,
                    title = "Backlog Recovery: Moment of Inertia",
                    description = "Solve HCV Q1-Q30",
                    taskType = "PROBLEM_SOLVING",
                    priority = "CRITICAL",
                    status = "PENDING",
                    scheduledDate = "2026-03-16",
                    scheduledStartTime = null,
                    estimatedMinutes = 90,
                    actualMinutesSpent = 30,
                    isBacklog = true,
                    backlogReferenceId = "bl_partial_1",
                    createdAt = 1773200000000L,
                    completedAt = null
                ),
                TaskEntity(
                    id = 102L,
                    subjectId = "physics",
                    chapterId = "phy_11_kinematics",
                    title = "Relative Motion Drills",
                    description = "Timed problem set",
                    taskType = "REVISION",
                    priority = "HIGH",
                    status = "IN_PROGRESS",
                    scheduledDate = "2026-03-15",
                    scheduledStartTime = "18:00",
                    estimatedMinutes = 60,
                    actualMinutesSpent = 25,
                    isBacklog = false,
                    backlogReferenceId = null,
                    createdAt = 1773300000000L,
                    completedAt = null
                ),
                TaskEntity(
                    id = 103L,
                    subjectId = "chemistry",
                    chapterId = "chem_12_electrochem",
                    title = "Nernst Equation Numericals",
                    description = "Cleared backlog slot",
                    taskType = "PROBLEM_SOLVING",
                    priority = "MEDIUM",
                    status = "COMPLETED",
                    scheduledDate = "2026-03-14",
                    scheduledStartTime = "20:00",
                    estimatedMinutes = 50,
                    actualMinutesSpent = 50,
                    isBacklog = true,
                    backlogReferenceId = "bl_cleared_2",
                    createdAt = 1773400000000L,
                    completedAt = 1773500000000L
                )
            ),
            studyLogs = listOf(
                StudyLogEntity(
                    id = 201L,
                    taskId = 102L,
                    subjectId = "physics",
                    sessionMinutes = 25,
                    sessionDate = "2026-03-15",
                    timestamp = 1773560000000L
                ),
                StudyLogEntity(
                    id = 202L,
                    taskId = null,
                    subjectId = "mathematics",
                    sessionMinutes = 45,
                    sessionDate = "2026-03-13",
                    timestamp = 1773400000000L
                ),
                StudyLogEntity(
                    id = 203L,
                    taskId = 103L,
                    subjectId = "chemistry",
                    sessionMinutes = 50,
                    sessionDate = "2026-03-14",
                    timestamp = 1773500000000L
                )
            ),
            chatMessages = listOf(
                ChatMessageEntity(
                    id = 301L,
                    role = "user",
                    content = "How do I derive parallel axis theorem?",
                    timestamp = 1773550000000L
                ),
                ChatMessageEntity(
                    id = 302L,
                    role = "model",
                    content = "Integrate r_perp^2 dm about the displaced axis.",
                    timestamp = 1773550005000L
                )
            )
        )

        try {
            // 1. Create authentic Room v1 database from exported 1.json and seed all 7 tables
            val v1Db = helper.createDatabase(dbName, 1)
            v1Db.execSQL(
                """
                INSERT INTO user_profile (
                    id, displayName, grade, stream, targetExams, targetYear,
                    schoolOrCoaching, dailyTargetHours, productiveTimeSlots,
                    breakPreferenceMinutes, streakCurrent, streakLongest,
                    lastActiveDate, onboardingCompleted
                ) VALUES (
                    1, 'Ananya Verma', '12', 'PCM', 'JEE_MAIN,JEE_ADV', 2026,
                    'Allen Career Institute', 7.5, 'EARLY_MORNING,EVENING',
                    10, 5, 12, '2026-03-14', 1
                )
                """.trimIndent()
            )
            v1Db.execSQL(
                """
                INSERT INTO subjects (id, name, colorHex, iconName, totalChapters, completedChapters, priorityScore)
                VALUES
                    ('physics', 'Physics', '#3B82F6', 'atom', 10, 3, 5),
                    ('chemistry', 'Chemistry', '#10B981', 'flask', 12, 4, 4)
                """.trimIndent()
            )
            v1Db.execSQL(
                """
                INSERT INTO chapters (id, subjectId, name, classLevel, weightageInTargetExam, status, confidenceLevel, keyFormulaSummary)
                VALUES
                    ('phy_11_kinematics', 'physics', 'Kinematics', '11', 'HIGH', 'MASTERED', 5, 'v = u + at'),
                    ('chem_12_electrochem', 'chemistry', 'Electrochemistry', '12', 'HIGH', 'PRACTICE_PENDING', 3, 'E = E0 - (0.059/n)logQ')
                """.trimIndent()
            )
            v1Db.execSQL(
                """
                INSERT INTO backlogs (
                    id, subjectId, chapterName, topicTitle, urgency, difficulty,
                    estimatedHoursToClear, recoveredHours, status, scheduledRecoveryDate,
                    createdReason, createdAt
                ) VALUES
                    ('bl_partial_1', 'physics', 'Rotational Motion', 'Moment of Inertia', 'CRITICAL', 'HARD', 3.0, 1.5, 'PARTIALLY_RECOVERED', '2026-03-16', 'MANUAL_ENTRY', 1773000000000),
                    ('bl_cleared_2', 'chemistry', 'Chemical Kinetics', 'First Order Reactions', 'MODERATE', 'MODERATE', 2.0, 2.0, 'CLEARED', NULL, 'MISSED_DEADLINE', 1773100000000)
                """.trimIndent()
            )
            v1Db.execSQL(
                """
                INSERT INTO tasks (
                    id, subjectId, chapterId, title, description, taskType, priority,
                    status, scheduledDate, scheduledStartTime, estimatedMinutes,
                    actualMinutesSpent, isBacklog, backlogReferenceId, createdAt, completedAt
                ) VALUES
                    (101, 'physics', NULL, 'Backlog Recovery: Moment of Inertia', 'Solve HCV Q1-Q30', 'PROBLEM_SOLVING', 'CRITICAL', 'PENDING', '2026-03-16', NULL, 90, 30, 1, 'bl_partial_1', 1773200000000, NULL),
                    (102, 'physics', 'phy_11_kinematics', 'Relative Motion Drills', 'Timed problem set', 'REVISION', 'HIGH', 'IN_PROGRESS', '2026-03-15', '18:00', 60, 25, 0, NULL, 1773300000000, NULL),
                    (103, 'chemistry', 'chem_12_electrochem', 'Nernst Equation Numericals', 'Cleared backlog slot', 'PROBLEM_SOLVING', 'MEDIUM', 'COMPLETED', '2026-03-14', '20:00', 50, 50, 1, 'bl_cleared_2', 1773400000000, 1773500000000)
                """.trimIndent()
            )
            v1Db.execSQL(
                """
                INSERT INTO study_logs (id, taskId, subjectId, sessionMinutes, sessionDate, timestamp)
                VALUES
                    (201, 102, 'physics', 25, '2026-03-15', 1773560000000),
                    (202, NULL, 'mathematics', 45, '2026-03-13', 1773400000000),
                    (203, 103, 'chemistry', 50, '2026-03-14', 1773500000000)
                """.trimIndent()
            )
            v1Db.execSQL(
                """
                INSERT INTO chat_messages (id, role, content, timestamp)
                VALUES
                    (301, 'user', 'How do I derive parallel axis theorem?', 1773550000000),
                    (302, 'model', 'Integrate r_perp^2 dm about the displaced axis.', 1773550005000)
                """.trimIndent()
            )

            assertEquals(1, v1Db.version)
            val preMigrationSnapshot = readFullSnapshotFromSqlite(v1Db)
            assertEquals(expectedSnapshot, preMigrationSnapshot)
            allTables.forEach { table ->
                assertEquals(emptyMap<String, IndexMetadata>(), readCustomIndexMetadata(v1Db, table))
                assertEquals(0, readForeignKeyCount(v1Db, table))
            }
            v1Db.close()

            // 2. Run actual Room MIGRATION_1_2 and validate schema against exported 2.json
            val migratedDb = helper.runMigrationsAndValidate(
                dbName,
                2,
                true,
                AppDatabase.MIGRATION_1_2
            )
            assertEquals(2, migratedDb.version)
            assertEquals("ok", readIntegrityCheck(migratedDb))
            allTables.forEach { table ->
                assertEquals(0, readForeignKeyCount(migratedDb, table))
            }
            assertExpectedV2Indices(migratedDb)
            assertEquals(preMigrationSnapshot, readFullSnapshotFromSqlite(migratedDb))
            migratedDb.close()

            // 3. Reopen migrated file through real AppDatabase (first open + restart) & compare full DAO snapshots
            val reopenedDb1 = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
                .addMigrations(AppDatabase.MIGRATION_1_2)
                .allowMainThreadQueries()
                .build()
            try {
                val sqlite1 = reopenedDb1.openHelper.readableDatabase
                assertEquals(2, sqlite1.version)
                assertEquals("ok", readIntegrityCheck(sqlite1))
                assertExpectedV2Indices(sqlite1)

                val repo1 = StudyRepository(reopenedDb1)
                repo1.initializeDatabaseIfEmpty().requireSuccess()

                assertEquals(preMigrationSnapshot, readFullSnapshotFromDaos(reopenedDb1))
                assertEquals(preMigrationSnapshot, readFullSnapshotFromSqlite(sqlite1))

                // Explicitly verify both chapters (including chem_12_electrochem) & indexed DAO queries
                assertEquals(
                    listOf("chem_12_electrochem"),
                    reopenedDb1.chapterDao().getChaptersForSubjectSync("chemistry").map { it.id }
                )
                assertEquals(
                    listOf("phy_11_kinematics"),
                    reopenedDb1.chapterDao().getChaptersForSubjectSync("physics").map { it.id }
                )
                assertEquals(listOf(101L), reopenedDb1.taskDao().getTasksForBacklogSync("bl_partial_1").map { it.id })
                assertEquals(listOf(101L), reopenedDb1.taskDao().getOverdueActiveBacklogTasksSync("2026-03-17").map { it.id })
                assertEquals(listOf(201L), reopenedDb1.studyLogDao().getLogsForTask(102L).map { it.id })
                assertEquals(listOf(203L), reopenedDb1.studyLogDao().getLogsForDate("2026-03-14").first().map { it.id })
            } finally {
                reopenedDb1.close()
            }

            // Simulate closing and reopening the database again (second app launch)
            val reopenedDb2 = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
                .addMigrations(AppDatabase.MIGRATION_1_2)
                .allowMainThreadQueries()
                .build()
            try {
                val sqlite2 = reopenedDb2.openHelper.readableDatabase
                assertEquals(2, sqlite2.version)
                assertEquals("ok", readIntegrityCheck(sqlite2))
                assertExpectedV2Indices(sqlite2)
                assertEquals(preMigrationSnapshot, readFullSnapshotFromDaos(reopenedDb2))
                assertEquals(preMigrationSnapshot, readFullSnapshotFromSqlite(sqlite2))
            } finally {
                reopenedDb2.close()
            }
        } finally {
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun roomFailingMigrationTransactionRollsBackSchemaAndPreservesV1Data() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val failDbName = "smartstudy_mig_fail_rollback_${System.nanoTime()}.db"
        val helper = MigrationTestHelper(
            InstrumentationRegistry.getInstrumentation(),
            AppDatabase::class.java
        )
        val allTables = listOf(
            "user_profile",
            "subjects",
            "chapters",
            "tasks",
            "backlogs",
            "study_logs",
            "chat_messages"
        )

        val expectedPreFailSnapshot = FullDatabaseSnapshot(
            profiles = listOf(
                UserProfileEntity(
                    id = 1L,
                    displayName = "Rollback Student",
                    grade = "12",
                    stream = "PCB",
                    targetExams = "NEET",
                    targetYear = 2026,
                    schoolOrCoaching = "Self",
                    dailyTargetHours = 6.5f,
                    productiveTimeSlots = "EARLY_MORNING",
                    breakPreferenceMinutes = 10,
                    streakCurrent = 9,
                    streakLongest = 14,
                    lastActiveDate = "2026-03-14",
                    onboardingCompleted = true
                )
            ),
            subjects = listOf(
                SubjectEntity("biology", "Biology", "#22C55E", "leaf", 8, 2, 5)
            ),
            chapters = listOf(
                ChapterEntity(
                    id = "bio_12_genetics",
                    subjectId = "biology",
                    name = "Genetics",
                    classLevel = "12",
                    weightageInTargetExam = "HIGH",
                    status = "THEORY_IN_PROGRESS",
                    confidenceLevel = 3,
                    keyFormulaSummary = "3:1 monohybrid ratio"
                )
            ),
            backlogs = listOf(
                BacklogEntity(
                    id = "bl_rollback_1",
                    subjectId = "biology",
                    chapterName = "Molecular Basis of Inheritance",
                    topicTitle = "Lac Operon",
                    urgency = "HIGH",
                    difficulty = "HARD",
                    estimatedHoursToClear = 2.5f,
                    recoveredHours = 1.0f,
                    status = "PARTIALLY_RECOVERED",
                    scheduledRecoveryDate = null,
                    createdReason = "MISSED_DEADLINE",
                    createdAt = 1773350000000L
                )
            ),
            tasks = listOf(
                TaskEntity(
                    id = 501L,
                    subjectId = "biology",
                    chapterId = "bio_12_genetics",
                    title = "Mendel Laws Notes",
                    description = "Complete NCERT summary",
                    taskType = "THEORY",
                    priority = "HIGH",
                    status = "COMPLETED",
                    scheduledDate = "2026-03-14",
                    scheduledStartTime = "09:00",
                    estimatedMinutes = 45,
                    actualMinutesSpent = 45,
                    isBacklog = false,
                    backlogReferenceId = null,
                    createdAt = 1773400000000L,
                    completedAt = 1773405000000L
                ),
                TaskEntity(
                    id = 502L,
                    subjectId = "biology",
                    chapterId = null,
                    title = "Lac Operon Revision",
                    description = "",
                    taskType = "REVISION",
                    priority = "CRITICAL",
                    status = "PENDING",
                    scheduledDate = "2026-03-15",
                    scheduledStartTime = null,
                    estimatedMinutes = 60,
                    actualMinutesSpent = 15,
                    isBacklog = true,
                    backlogReferenceId = "bl_rollback_1",
                    createdAt = 1773410000000L,
                    completedAt = null
                )
            ),
            studyLogs = listOf(
                StudyLogEntity(
                    id = 601L,
                    taskId = 501L,
                    subjectId = "biology",
                    sessionMinutes = 45,
                    sessionDate = "2026-03-14",
                    timestamp = 1773405000000L
                ),
                StudyLogEntity(
                    id = 602L,
                    taskId = null,
                    subjectId = "biology",
                    sessionMinutes = 20,
                    sessionDate = "2026-03-13",
                    timestamp = 1773320000000L
                )
            ),
            chatMessages = listOf(
                ChatMessageEntity(
                    id = 701L,
                    role = "user",
                    content = "Summarize incomplete dominance.",
                    timestamp = 1773406000000L
                ),
                ChatMessageEntity(
                    id = 702L,
                    role = "model",
                    content = "Heterozygotes show an intermediate phenotype (1:2:1).",
                    timestamp = 1773406005000L
                )
            )
        )

        try {
            val v1Db = helper.createDatabase(failDbName, 1)
            v1Db.execSQL(
                """
                INSERT INTO user_profile (
                    id, displayName, grade, stream, targetExams, targetYear,
                    schoolOrCoaching, dailyTargetHours, productiveTimeSlots,
                    breakPreferenceMinutes, streakCurrent, streakLongest,
                    lastActiveDate, onboardingCompleted
                ) VALUES (
                    1, 'Rollback Student', '12', 'PCB', 'NEET', 2026,
                    'Self', 6.5, 'EARLY_MORNING', 10, 9, 14, '2026-03-14', 1
                )
                """.trimIndent()
            )
            v1Db.execSQL(
                "INSERT INTO subjects (id, name, colorHex, iconName, totalChapters, completedChapters, priorityScore) VALUES ('biology', 'Biology', '#22C55E', 'leaf', 8, 2, 5)"
            )
            v1Db.execSQL(
                "INSERT INTO chapters (id, subjectId, name, classLevel, weightageInTargetExam, status, confidenceLevel, keyFormulaSummary) VALUES ('bio_12_genetics', 'biology', 'Genetics', '12', 'HIGH', 'THEORY_IN_PROGRESS', 3, '3:1 monohybrid ratio')"
            )
            v1Db.execSQL(
                """
                INSERT INTO backlogs (
                    id, subjectId, chapterName, topicTitle, urgency, difficulty,
                    estimatedHoursToClear, recoveredHours, status, scheduledRecoveryDate,
                    createdReason, createdAt
                ) VALUES (
                    'bl_rollback_1', 'biology', 'Molecular Basis of Inheritance', 'Lac Operon',
                    'HIGH', 'HARD', 2.5, 1.0, 'PARTIALLY_RECOVERED', NULL, 'MISSED_DEADLINE', 1773350000000
                )
                """.trimIndent()
            )
            v1Db.execSQL(
                """
                INSERT INTO tasks (
                    id, subjectId, chapterId, title, description, taskType, priority,
                    status, scheduledDate, scheduledStartTime, estimatedMinutes,
                    actualMinutesSpent, isBacklog, backlogReferenceId, createdAt, completedAt
                ) VALUES
                    (501, 'biology', 'bio_12_genetics', 'Mendel Laws Notes', 'Complete NCERT summary', 'THEORY', 'HIGH', 'COMPLETED', '2026-03-14', '09:00', 45, 45, 0, NULL, 1773400000000, 1773405000000),
                    (502, 'biology', NULL, 'Lac Operon Revision', '', 'REVISION', 'CRITICAL', 'PENDING', '2026-03-15', NULL, 60, 15, 1, 'bl_rollback_1', 1773410000000, NULL)
                """.trimIndent()
            )
            v1Db.execSQL(
                """
                INSERT INTO study_logs (id, taskId, subjectId, sessionMinutes, sessionDate, timestamp)
                VALUES
                    (601, 501, 'biology', 45, '2026-03-14', 1773405000000),
                    (602, NULL, 'biology', 20, '2026-03-13', 1773320000000)
                """.trimIndent()
            )
            v1Db.execSQL(
                """
                INSERT INTO chat_messages (id, role, content, timestamp)
                VALUES
                    (701, 'user', 'Summarize incomplete dominance.', 1773406000000),
                    (702, 'model', 'Heterozygotes show an intermediate phenotype (1:2:1).', 1773406005000)
                """.trimIndent()
            )
            val preFailSnapshot = readFullSnapshotFromSqlite(v1Db)
            assertEquals(expectedPreFailSnapshot, preFailSnapshot)
            v1Db.close()

            val failingMigration = object : Migration(1, 2) {
                override fun migrate(db: SupportSQLiteDatabase) {
                    db.execSQL(
                        "CREATE INDEX IF NOT EXISTS `idx_chapters_subject_id` ON `chapters` (`subjectId`)"
                    )
                    throw IllegalStateException("Simulated v1->v2 migration crash")
                }
            }

            val migrationResult = runCatching {
                helper.runMigrationsAndValidate(failDbName, 2, true, failingMigration)
            }
            assertTrue(migrationResult.exceptionOrNull() is IllegalStateException)

            // Inspect the isolated file directly at v1 to confirm SQLite transaction rolled back cleanly
            fun openRawV1Helper(): SupportSQLiteOpenHelper {
                return FrameworkSQLiteOpenHelperFactory().create(
                    SupportSQLiteOpenHelper.Configuration.builder(context)
                        .name(failDbName)
                        .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                            override fun onCreate(db: SupportSQLiteDatabase) {
                                throw AssertionError("Existing v1 DB should not trigger onCreate")
                            }

                            override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) {
                                throw AssertionError("Unexpected version upgrade during inspection")
                            }
                        })
                        .build()
                )
            }

            val rawHelper1 = openRawV1Helper()
            try {
                val rawDb = rawHelper1.readableDatabase
                assertEquals(1, rawDb.version)
                assertEquals("ok", readIntegrityCheck(rawDb))
                allTables.forEach { table ->
                    assertEquals(emptyMap<String, IndexMetadata>(), readCustomIndexMetadata(rawDb, table))
                    assertEquals(0, readForeignKeyCount(rawDb, table))
                }
                assertEquals(preFailSnapshot, readFullSnapshotFromSqlite(rawDb))
            } finally {
                rawHelper1.close()
            }

            // Reopen and query the rolled-back v1 database a second time to verify continued usability
            val rawHelper2 = openRawV1Helper()
            try {
                val reopenedRawDb = rawHelper2.writableDatabase
                assertEquals(1, reopenedRawDb.version)
                assertEquals("ok", readIntegrityCheck(reopenedRawDb))
                assertEquals(preFailSnapshot, readFullSnapshotFromSqlite(reopenedRawDb))
            } finally {
                rawHelper2.close()
            }
        } finally {
            context.deleteDatabase(failDbName)
        }
    }

    @Test
    fun roomFreshV2InstallInitializesAllTablesCleanly() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val freshDbName = "smartstudy_fresh_v2_${System.nanoTime()}.db"
        val freshDb = Room.databaseBuilder(context, AppDatabase::class.java, freshDbName)
            .addMigrations(AppDatabase.MIGRATION_1_2)
            .allowMainThreadQueries()
            .build()
        try {
            val sqliteDb = freshDb.openHelper.writableDatabase
            assertEquals(2, sqliteDb.version)
            assertEquals("ok", readIntegrityCheck(sqliteDb))
            assertExpectedV2Indices(sqliteDb)
            listOf(
                "user_profile",
                "subjects",
                "chapters",
                "tasks",
                "backlogs",
                "study_logs",
                "chat_messages"
            ).forEach { table ->
                assertEquals(0, readForeignKeyCount(sqliteDb, table))
            }

            val freshRepo = StudyRepository(freshDb)
            freshRepo.initializeDatabaseIfEmpty().requireSuccess()

            assertNotNull(freshDb.userProfileDao().getProfile())
            assertTrue(freshDb.subjectDao().getAllSubjectsSync().isNotEmpty())
            assertTrue(freshDb.chapterDao().getAllChaptersSync().isNotEmpty())
            assertTrue(freshDb.taskDao().getAllTasks().first().isNotEmpty())
        } finally {
            freshDb.close()
            context.deleteDatabase(freshDbName)
        }
    }

    @Test
    fun osBackupPolicyManifestDisablesAutoBackupAndWiresBothRuleFiles() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appInfo = context.packageManager.getApplicationInfo(context.packageName, 0)

        assertEquals("com.aistudio.smartstudy.kxvpqm", context.packageName)
        assertEquals(0, appInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP)
        assertNull(appInfo.backupAgentName)

        var foundApplicationTag = false
        var allowBackupAttr: Boolean? = null
        var fullBackupContentResId = 0
        var dataExtractionRulesResId = 0

        context.assets.openXmlResourceParser("AndroidManifest.xml").use { parser ->
            val androidNs = "http://schemas.android.com/apk/res/android"
            var eventType = parser.eventType
            while (eventType != XmlPullParser.END_DOCUMENT) {
                if (eventType == XmlPullParser.START_TAG && parser.name == "application") {
                    foundApplicationTag = true
                    allowBackupAttr = parser.getAttributeBooleanValue(androidNs, "allowBackup", true)
                    fullBackupContentResId = parser.getAttributeResourceValue(androidNs, "fullBackupContent", 0)
                    dataExtractionRulesResId = parser.getAttributeResourceValue(androidNs, "dataExtractionRules", 0)
                    break
                }
                eventType = parser.next()
            }
        }

        assertTrue("Expected <application> in merged AndroidManifest.xml", foundApplicationTag)
        assertEquals(false, allowBackupAttr)
        assertEquals(R.xml.backup_rules, fullBackupContentResId)
        assertEquals(R.xml.data_extraction_rules, dataExtractionRulesResId)
    }

    @Test
    fun api24To30BackupRulesExplicitlyExcludeAllStorageDomainsWithoutIncludes() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val expectedDomains = setOf(
            "root",
            "file",
            "database",
            "sharedpref",
            "external",
            "device_root",
            "device_file",
            "device_database",
            "device_sharedpref"
        )
        val excludedPathsByDomain = mutableMapOf<String, MutableList<String>>()
        var rootTagName: String? = null
        var includeCount = 0

        context.resources.getXml(R.xml.backup_rules).use { parser ->
            var eventType = parser.eventType
            while (eventType != XmlPullParser.END_DOCUMENT) {
                if (eventType == XmlPullParser.START_TAG) {
                    if (rootTagName == null) {
                        rootTagName = parser.name
                    }
                    when (parser.name) {
                        "include" -> includeCount++
                        "exclude" -> {
                            val domain = parser.getAttributeValue(null, "domain")
                            val path = parser.getAttributeValue(null, "path")
                            assertNotNull("Exclude rule must define domain", domain)
                            assertNotNull("Exclude rule must define path", path)
                            excludedPathsByDomain.getOrPut(domain) { mutableListOf() }.add(path)
                        }
                    }
                }
                eventType = parser.next()
            }
        }

        assertEquals("full-backup-content", rootTagName)
        assertEquals("No <include> elements allowed in backup_rules.xml", 0, includeCount)
        assertEquals(expectedDomains, excludedPathsByDomain.keys)
        expectedDomains.forEach { domain ->
            assertTrue(
                "Expected path='.' exclusion for domain '$domain' in backup_rules.xml",
                excludedPathsByDomain[domain]?.contains(".") == true
            )
        }
    }

    @Test
    fun api31PlusDataExtractionRulesExplicitlyExcludeCloudBackupAndDeviceTransferWithoutIncludes() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val expectedDomains = setOf(
            "root",
            "file",
            "database",
            "sharedpref",
            "external",
            "device_root",
            "device_file",
            "device_database",
            "device_sharedpref"
        )
        var rootTagName: String? = null
        var hasCloudBackup = false
        var hasDeviceTransfer = false
        var disableIfNoEncryptionCapabilities: String? = null
        var totalIncludeCount = 0
        var orphanExcludeCount = 0
        val cloudExcludes = mutableMapOf<String, MutableList<String>>()
        val d2dExcludes = mutableMapOf<String, MutableList<String>>()

        var currentSection: String? = null
        context.resources.getXml(R.xml.data_extraction_rules).use { parser ->
            var eventType = parser.eventType
            while (eventType != XmlPullParser.END_DOCUMENT) {
                when (eventType) {
                    XmlPullParser.START_TAG -> {
                        if (rootTagName == null) {
                            rootTagName = parser.name
                        }
                        when (parser.name) {
                            "cloud-backup" -> {
                                hasCloudBackup = true
                                currentSection = "cloud-backup"
                                disableIfNoEncryptionCapabilities = parser.getAttributeValue(
                                    null,
                                    "disableIfNoEncryptionCapabilities"
                                )
                            }
                            "device-transfer" -> {
                                hasDeviceTransfer = true
                                currentSection = "device-transfer"
                            }
                            "include" -> totalIncludeCount++
                            "exclude" -> {
                                val domain = parser.getAttributeValue(null, "domain")
                                val path = parser.getAttributeValue(null, "path")
                                assertNotNull("Exclude rule must define domain", domain)
                                assertNotNull("Exclude rule must define path", path)
                                when (currentSection) {
                                    "cloud-backup" -> cloudExcludes.getOrPut(domain) { mutableListOf() }.add(path)
                                    "device-transfer" -> d2dExcludes.getOrPut(domain) { mutableListOf() }.add(path)
                                    else -> orphanExcludeCount++
                                }
                            }
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        if (parser.name == "cloud-backup" || parser.name == "device-transfer") {
                            currentSection = null
                        }
                    }
                }
                eventType = parser.next()
            }
        }

        assertEquals("data-extraction-rules", rootTagName)
        assertTrue("Expected <cloud-backup> section", hasCloudBackup)
        assertTrue("Expected <device-transfer> section", hasDeviceTransfer)
        assertEquals("true", disableIfNoEncryptionCapabilities)
        assertEquals("No <include> elements allowed in data_extraction_rules.xml", 0, totalIncludeCount)
        assertEquals(0, orphanExcludeCount)
        assertEquals(expectedDomains, cloudExcludes.keys)
        assertEquals(expectedDomains, d2dExcludes.keys)
        expectedDomains.forEach { domain ->
            assertTrue(
                "Expected path='.' exclusion for domain '$domain' in <cloud-backup>",
                cloudExcludes[domain]?.contains(".") == true
            )
            assertTrue(
                "Expected path='.' exclusion for domain '$domain' in <device-transfer>",
                d2dExcludes[domain]?.contains(".") == true
            )
        }
    }

    @Test
    fun deletedTaskToggleAndDeleteLeaveNoPhantomLogsStreakOrBacklogMutationsInRoom() = runBlocking {
        val today = LocalDate.of(2026, 3, 21)
        val initialProfile = UserProfileEntity(
            id = 1L,
            displayName = "NoPhantom",
            onboardingCompleted = true,
            streakCurrent = 3,
            streakLongest = 6,
            lastActiveDate = today.minusDays(1).toString()
        )
        database.userProfileDao().insertOrUpdate(initialProfile)
        val backlog = BacklogEntity(
            id = "bl_room_deleted_task",
            subjectId = "physics",
            chapterName = "Waves",
            topicTitle = "Beats",
            estimatedHoursToClear = 2.0f,
            recoveredHours = 0.0f,
            status = "SCHEDULED",
            scheduledRecoveryDate = today.toString()
        )
        database.backlogDao().insertBacklog(backlog)

        val normalTaskId = repository.addTask(
            TaskEntity(
                subjectId = "physics",
                title = "Normal Deleted Task",
                scheduledDate = today.toString(),
                estimatedMinutes = 45
            ),
            expectedGeneration = currentGeneration()
        ).requireSuccess()
        val backlogTaskId = repository.addTask(
            TaskEntity(
                subjectId = "physics",
                title = "Backlog Deleted Task",
                scheduledDate = today.toString(),
                estimatedMinutes = 60,
                isBacklog = true,
                backlogReferenceId = backlog.id
            ),
            expectedGeneration = currentGeneration()
        ).requireSuccess()

        // Delete both tasks in Room.
        assertEquals(true, repository.deleteTask(normalTaskId, currentGeneration()).requireSuccess())
        assertEquals(true, repository.deleteTask(backlogTaskId, currentGeneration()).requireSuccess())
        val backlogAfterDeletes = database.backlogDao().getBacklogById(backlog.id)!!
        val profileBeforeToggles = database.userProfileDao().getProfile()!!
        val logsBeforeToggles = database.studyLogDao().getAllLogsSync()

        // Toggle deleted normal task -> no-op, zero phantom logs, streak untouched.
        assertEquals(
            MutationResult.Success(false, currentGeneration()),
            repository.toggleTaskCompletion(normalTaskId, currentGeneration(), today)
        )
        // Toggle deleted backlog task -> no-op, zero phantom logs, backlog untouched.
        assertEquals(
            MutationResult.Success(false, currentGeneration()),
            repository.toggleTaskCompletion(backlogTaskId, currentGeneration(), today)
        )
        // Delete missing task -> no-op.
        assertEquals(
            MutationResult.Success(false, currentGeneration()),
            repository.deleteTask(backlogTaskId, currentGeneration())
        )

        assertEquals(logsBeforeToggles, database.studyLogDao().getAllLogsSync())
        assertEquals(profileBeforeToggles, database.userProfileDao().getProfile())
        assertEquals(backlogAfterDeletes, database.backlogDao().getBacklogById(backlog.id))
    }
}

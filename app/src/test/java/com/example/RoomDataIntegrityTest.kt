package com.example

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.room.withTransaction
import com.example.data.db.AppDatabase
import com.example.data.model.BacklogEntity
import com.example.data.model.StudyLogEntity
import com.example.data.model.SubjectEntity
import com.example.data.model.TaskEntity
import com.example.data.model.UserProfileEntity
import com.example.data.repository.BacklogCommitStore
import com.example.data.repository.BacklogRecoveryManager
import com.example.data.repository.StudyRepository
import com.example.data.repository.StudyStatsCalculator
import com.example.data.repository.SyllabusData
import com.example.viewmodel.StudyViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.LocalDate

@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = Application::class)
class RoomDataIntegrityTest {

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
        repository.initializeDatabaseIfEmpty()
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
        repository.updateProfile(seededProfile!!.copy(displayName = "Aryan Custom", onboardingCompleted = true))
        val customTaskId = repository.addTask(
            TaskEntity(
                subjectId = "physics",
                title = "Student Custom Task",
                scheduledDate = "2026-03-10",
                scheduledStartTime = "19:00",
                estimatedMinutes = 45
            )
        )

        repository.initializeDatabaseIfEmpty()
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
            )
        )

        // Studied 25m yesterday via Pomodoro against task scheduled for today
        repository.recordStudySession(taskId, "physics", 25, today = yesterday)
        // Student marks the task completed today without a new today session
        val taskAfterYesterday = database.taskDao().getTaskById(taskId)!!
        repository.toggleTaskCompletion(taskAfterYesterday, today = today)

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
            )
        )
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
            )
        )

        val plan = repository.generateBacklogRecoveryPlan(
            backlogs = listOf(backlog),
            dailyBufferHours = 2.0f,
            today = today
        )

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
            )
        )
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
            )
        )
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
        repository.deleteTask(task1)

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
        repository.deleteTask(task2)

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

        repository.reconcileSubjectCounts()

        val reconciledPhysics = database.subjectDao().getSubjectById("physics")!!
        assertEquals(9, reconciledPhysics.totalChapters)
        assertEquals("Must reflect actual mastered count including student's custom phy_11_nlm", 4, reconciledPhysics.completedChapters)

        val preservedStudentChapter = database.chapterDao().getChaptersForSubjectSync("physics")
            .first { it.id == "phy_11_nlm" }
        assertEquals("MASTERED", preservedStudentChapter.status)
        assertEquals(5, preservedStudentChapter.confidenceLevel)

        // Transition another physics chapter to MASTERED via updateChapterStatus -> subject count increments atomically
        val wepChapter = database.chapterDao().getChaptersForSubjectSync("physics")
            .first { it.id == "phy_11_wep" }
        repository.updateChapterStatus(wepChapter.copy(status = "MASTERED", confidenceLevel = 5))

        val updatedPhysics = database.subjectDao().getSubjectById("physics")!!
        assertEquals(9, updatedPhysics.totalChapters)
        assertEquals(5, updatedPhysics.completedChapters)

        // Revert phy_11_wep back -> subject count decrements atomically
        repository.updateChapterStatus(wepChapter.copy(status = "REVISION_PENDING", confidenceLevel = 4))
        val revertedPhysics = database.subjectDao().getSubjectById("physics")!!
        assertEquals(4, revertedPhysics.completedChapters)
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
            )
        )

        // 1. Preview generation MUST NOT mutate task status in Room
        val previewPlan = repository.generateBacklogRecoveryPlan(
            backlogs = listOf(backlog),
            dailyBufferHours = 1.5f,
            today = today
        )
        assertEquals(1, previewPlan.scheduledItems.size)
        assertEquals(60, previewPlan.totalPlannedMinutes)
        assertEquals("PENDING", database.taskDao().getTaskById(overdueTaskId)?.status)

        // 2. Commit marks old task MISSED, creates 1 replacement (60m), preserves existing recoveredHours (1.0f)
        val commitResult = repository.commitBacklogPlanToTasks(previewPlan)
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
        )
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
            )
        )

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
            )
        )
        repository.recordStudySession(partialTaskId, "physics", 25, today = yesterday)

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
            )
        )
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
        )

        assertTrue("None of the 3 partial/in-progress tasks may be marked MISSED", plan.missedTaskIdsByBacklog.isEmpty())
        assertEquals(3, plan.scheduledItems.size)
        assertEquals(
            setOf(inProgressTaskId, partialTaskId, logOnlyTaskId),
            plan.scheduledItems.mapNotNull { it.rescheduleTaskId }.toSet()
        )

        val commitResult = repository.commitBacklogPlanToTasks(plan)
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
        repository.recordStudySession(partialTaskId, "physics", 35, today = today)
        val refreshedPartial = database.taskDao().getTaskById(partialTaskId)!!
        assertEquals(60, refreshedPartial.actualMinutesSpent)
        repository.toggleTaskCompletion(refreshedPartial, today = today)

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
            )
        )

        val plan = repository.generateBacklogRecoveryPlan(
            backlogs = listOf(backlog),
            dailyBufferHours = 1.5f,
            today = today
        )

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
                )
            )
            val otherTaskId = repository.addTask(
                TaskEntity(
                    subjectId = "mathematics",
                    title = "Unrelated Integral Task",
                    status = "PENDING",
                    scheduledDate = today.toString(),
                    scheduledStartTime = "12:00",
                    estimatedMinutes = 30
                )
            )
            val activeTask = database.taskDao().getTaskById(activeTaskId)!!
            val otherTask = database.taskDao().getTaskById(otherTaskId)!!

            val app = ApplicationProvider.getApplicationContext<Application>()
            val viewModel = StudyViewModel(app, repository, autoInitialize = false)

            // Start 25m Pomodoro on activeTask and let 2 minutes elapse
            viewModel.startPomodoroForTask(activeTask, durationMinutes = 25)
            mainDispatcher.scheduler.advanceTimeBy(120_000L)
            mainDispatcher.scheduler.runCurrent()

            assertTrue(viewModel.isPomodoroRunning.value)
            assertEquals(25 * 60, viewModel.pomodoroTotalSeconds.value)
            assertEquals(23 * 60, viewModel.pomodoroRemainingSeconds.value)
            assertEquals(activeTaskId, viewModel.activePomodoroTask.value?.id)
            assertEquals("chemistry", viewModel.activePomodoroSubjectId.value)

            // Deleting a DIFFERENT task must not affect the active Pomodoro session
            viewModel.deleteTask(otherTask)
            mainDispatcher.scheduler.runCurrent()
            assertEquals(activeTaskId, viewModel.activePomodoroTask.value?.id)
            assertEquals("chemistry", viewModel.activePomodoroSubjectId.value)
            assertTrue(viewModel.isPomodoroRunning.value)
            assertEquals(23 * 60, viewModel.pomodoroRemainingSeconds.value)

            // Delete the ACTIVE Pomodoro task -> timer keeps running, remaining/total preserved, subject preserved, task detached
            viewModel.deleteTask(activeTask)
            mainDispatcher.scheduler.runCurrent()
            assertNull("Active task association must be detached", viewModel.activePomodoroTask.value)
            assertEquals("chemistry", viewModel.activePomodoroSubjectId.value)
            assertTrue("Running timer must NOT stop", viewModel.isPomodoroRunning.value)
            assertEquals(25 * 60, viewModel.pomodoroTotalSeconds.value)
            assertEquals(23 * 60, viewModel.pomodoroRemainingSeconds.value)

            // Wait for Room deletion coroutine on IO before finishing session
            var deleted = false
            repeat(50) {
                if (database.taskDao().getTaskById(activeTaskId) == null) {
                    deleted = true
                    return@repeat
                }
                Thread.sleep(20)
            }
            assertTrue("Deleted task should be removed from Room", deleted)

            // Finish the Pomodoro session after deletion
            viewModel.finishPomodoroSession()
            mainDispatcher.scheduler.runCurrent()

            var savedLogs: List<StudyLogEntity> = emptyList()
            repeat(50) {
                savedLogs = database.studyLogDao().getAllLogsSync()
                if (savedLogs.isNotEmpty()) return@repeat
                Thread.sleep(20)
            }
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
            )
        )

        // 1. Concurrent deletion race: taskId 4242L no longer exists in Room -> log saved with taskId = null & preserved subject
        repository.recordStudySession(
            taskId = 4242L,
            subjectId = "biology",
            minutes = 30,
            today = today
        )

        // 2. Ordinary Pomodoro session for an existing task still keeps taskId, updates actualMinutesSpent, and updates streak
        repository.recordStudySession(
            taskId = existingTaskId,
            subjectId = "physics",
            minutes = 25,
            today = today
        )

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
}

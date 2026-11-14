package com.example

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.data.db.AppDatabase
import com.example.data.model.BacklogEntity
import com.example.data.model.StudyLogEntity
import com.example.data.model.SubjectEntity
import com.example.data.model.TaskEntity
import com.example.data.model.UserProfileEntity
import com.example.data.repository.StudyRepository
import com.example.data.repository.StudyStatsCalculator
import com.example.data.repository.SyllabusData
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
}

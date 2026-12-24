package com.example

import androidx.lifecycle.Lifecycle
import com.example.data.model.BacklogEntity
import com.example.data.model.ChapterEntity
import com.example.data.model.StudyLogEntity
import com.example.data.model.SubjectEntity
import com.example.data.model.TaskEntity
import com.example.data.model.UserProfileEntity
import com.example.data.repository.BacklogCommitStore
import com.example.data.repository.BacklogPlanItem
import com.example.data.repository.BacklogRecoveryManager
import com.example.data.repository.BacklogValidationResult
import com.example.data.repository.MilestoneId
import com.example.data.repository.StudyStatsCalculator
import com.example.data.repository.StudyTaskSyncStore
import com.example.data.repository.SyllabusData
import com.example.data.repository.TaskPlannerManager
import com.example.data.repository.TaskValidationResult
import com.example.ui.screens.formatPlannerTaskDurationLabel
import com.example.viewmodel.StudyViewModel
import com.example.viewmodel.SubjectsFilterState
import com.example.viewmodel.TasksFilterState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale

class SmartStudyLogicTest {

    @Test
    fun testDefaultSubjectsArePopulated() {
        val subjects = SyllabusData.getDefaultSubjects()
        assertTrue(subjects.isNotEmpty())
        assertTrue(subjects.any { it.id == "physics" })
        assertTrue(subjects.any { it.id == "chemistry" })
        assertTrue(subjects.any { it.id == "mathematics" })
        assertTrue(subjects.any { it.id == "biology" })
    }

    @Test
    fun testDefaultChaptersHaveHighYieldWeightage() {
        val chapters = SyllabusData.getDefaultChapters()
        assertTrue(chapters.size >= 10)
        val highWeightage = chapters.filter { it.weightageInTargetExam == "HIGH" }
        assertTrue("Should have multiple high weightage chapters", highWeightage.isNotEmpty())
    }

    @Test
    fun testInitialTasksHaveValidDatesAndDurations() {
        val tasks = SyllabusData.getInitialTasks()
        assertTrue(tasks.isNotEmpty())
        tasks.forEach { task ->
            assertTrue("Estimated minutes must be positive", task.estimatedMinutes > 0)
            assertNotNull(task.title)
        }
    }

    @Test
    fun testBacklogsCalculation() {
        val backlogs = SyllabusData.getInitialBacklogs()
        val totalHours = backlogs.sumOf { it.estimatedHoursToClear.toDouble() }
        assertTrue("Total backlog hours should be calculated", totalHours > 0)
    }

    @Test
    fun testInitialProfileRequiresOnboarding() {
        val profile = SyllabusData.getInitialProfile(today = "2026-03-01")
        assertFalse("Fresh install profile must require onboarding", profile.onboardingCompleted)
        assertEquals(1, profile.streakCurrent)
        assertEquals(1, profile.streakLongest)
        assertEquals("2026-03-01", profile.lastActiveDate)
    }

    @Test
    fun testSaveOnboardingPreservesStreaksAndPreferences() {
        val existing = UserProfileEntity(
            id = 1L,
            displayName = "Old Name",
            streakCurrent = 9,
            streakLongest = 14,
            productiveTimeSlots = "EARLY_MORNING,LATE_NIGHT",
            breakPreferenceMinutes = 15,
            lastActiveDate = "2026-02-28",
            onboardingCompleted = false
        )

        val updated = StudyViewModel.applyOnboarding(
            current = existing,
            displayName = "  Aryan Sharma  ",
            grade = "11",
            stream = "PCMB",
            targetExams = listOf("NEET", "CBSE"),
            targetYear = 2027,
            dailyHours = 8.0f,
            coaching = "  Allen Career  ",
            today = "2026-03-01"
        )

        assertTrue(updated.onboardingCompleted)
        assertEquals("Aryan Sharma", updated.displayName)
        assertEquals("11", updated.grade)
        assertEquals("PCMB", updated.stream)
        assertEquals("NEET,CBSE", updated.targetExams)
        assertEquals(2027, updated.targetYear)
        assertEquals(8.0f, updated.dailyTargetHours, 0.001f)
        assertEquals("Allen Career", updated.schoolOrCoaching)
        assertEquals(9, updated.streakCurrent)
        assertEquals(14, updated.streakLongest)
        assertEquals("EARLY_MORNING,LATE_NIGHT", updated.productiveTimeSlots)
        assertEquals(15, updated.breakPreferenceMinutes)
        assertEquals("2026-02-28", updated.lastActiveDate)
    }

    @Test
    fun testSaveOnboardingUsesSensibleDefaultsWhenBlank() {
        val updated = StudyViewModel.applyOnboarding(
            current = null,
            displayName = "   ",
            grade = "12",
            stream = "PCM",
            targetExams = emptyList(),
            targetYear = 2026,
            dailyHours = 6.5f,
            coaching = "",
            today = "2026-03-01"
        )

        assertTrue(updated.onboardingCompleted)
        assertEquals("Aspirant", updated.displayName)
        assertEquals("Self-Study", updated.schoolOrCoaching)
        assertEquals("CBSE", updated.targetExams)
        assertEquals("2026-03-01", updated.lastActiveDate)
    }

    @Test
    fun testSettingsUpdatePreservesAcademicAndStreakFields() {
        val existing = UserProfileEntity(
            id = 1L,
            displayName = "Aryan",
            grade = "12",
            stream = "PCM",
            targetExams = "JEE_MAIN,JEE_ADVANCED",
            targetYear = 2026,
            schoolOrCoaching = "FIITJEE",
            dailyTargetHours = 6.5f,
            streakCurrent = 5,
            streakLongest = 12,
            lastActiveDate = "2026-03-01",
            onboardingCompleted = true
        )

        val updated = StudyViewModel.applyProfileSettings(
            current = existing,
            displayName = "Aryan S.",
            schoolOrCoaching = "Self-Study",
            dailyHours = 9.0f
        )

        assertEquals("Aryan S.", updated.displayName)
        assertEquals("Self-Study", updated.schoolOrCoaching)
        assertEquals(9.0f, updated.dailyTargetHours, 0.001f)
        assertEquals("12", updated.grade)
        assertEquals("PCM", updated.stream)
        assertEquals("JEE_MAIN,JEE_ADVANCED", updated.targetExams)
        assertEquals(5, updated.streakCurrent)
        assertEquals(12, updated.streakLongest)
        assertTrue(updated.onboardingCompleted)
    }

    @Test
    fun testResetOnboardingPreservesProfileDataForPreFill() {
        val existing = UserProfileEntity(
            id = 1L,
            displayName = "Meera",
            grade = "Dropper",
            stream = "PCB",
            targetExams = "NEET",
            targetYear = 2027,
            schoolOrCoaching = "Aakash",
            dailyTargetHours = 10.0f,
            streakCurrent = 7,
            streakLongest = 10,
            onboardingCompleted = true
        )

        val reset = StudyViewModel.applyResetOnboarding(existing)

        assertFalse(reset.onboardingCompleted)
        assertEquals("Meera", reset.displayName)
        assertEquals("Dropper", reset.grade)
        assertEquals("PCB", reset.stream)
        assertEquals("NEET", reset.targetExams)
        assertEquals(2027, reset.targetYear)
        assertEquals("Aakash", reset.schoolOrCoaching)
        assertEquals(7, reset.streakCurrent)
        assertEquals(10, reset.streakLongest)
    }

    @Test
    fun testAnalyticsDoesNotDoubleCountCompletedTaskWithStudyLog() {
        val tasks = listOf(
            TaskEntity(
                id = 10L,
                subjectId = "physics",
                title = "Rotational Mechanics PYQs",
                status = "COMPLETED",
                scheduledDate = "2026-03-01",
                estimatedMinutes = 60,
                actualMinutesSpent = 0
            )
        )
        val logs = listOf(
            StudyLogEntity(
                id = 1L,
                taskId = 10L,
                subjectId = "physics",
                sessionMinutes = 60,
                sessionDate = "2026-03-01"
            )
        )

        val totalMinutes = StudyStatsCalculator.calculateTotalStudyMinutes(tasks, logs)
        assertEquals("Completed task + its study log must count once (60m)", 60, totalMinutes)
    }

    @Test
    fun testAnalyticsCombinesPomodoroStandaloneAndLegacyCompletedTasksWithoutDoubleCount() {
        val tasks = listOf(
            // Task with 25m Pomodoro logged (later marked completed)
            TaskEntity(
                id = 1L,
                subjectId = "physics",
                title = "Electrostatics",
                status = "COMPLETED",
                scheduledDate = "2026-03-01",
                estimatedMinutes = 60,
                actualMinutesSpent = 25
            ),
            // Legacy completed task without study log
            TaskEntity(
                id = 2L,
                subjectId = "chemistry",
                title = "Coordination Compounds",
                status = "COMPLETED",
                scheduledDate = "2026-03-01",
                estimatedMinutes = 50,
                actualMinutesSpent = 55
            ),
            // Pending task with no study yet
            TaskEntity(
                id = 3L,
                subjectId = "mathematics",
                title = "Vectors",
                status = "PENDING",
                scheduledDate = "2026-03-01",
                estimatedMinutes = 45,
                actualMinutesSpent = 0
            )
        )
        val logs = listOf(
            StudyLogEntity(id = 101L, taskId = 1L, subjectId = "physics", sessionMinutes = 25, sessionDate = "2026-03-01"),
            StudyLogEntity(id = 102L, taskId = null, subjectId = "general", sessionMinutes = 20, sessionDate = "2026-03-01")
        )

        // 25 (Task 1 Pomodoro) + 20 (Standalone Pomodoro) + 55 (Task 2 legacy fallback) = 100
        val totalMinutes = StudyStatsCalculator.calculateTotalStudyMinutes(tasks, logs)
        assertEquals(100, totalMinutes)
    }

    @Test
    fun testStreakIncrementsOnConsecutiveDaysAndDoesNotInflateSameDay() {
        val day1 = LocalDate.of(2026, 3, 1)
        val day2 = LocalDate.of(2026, 3, 2)
        val day3 = LocalDate.of(2026, 3, 3)

        var profile = UserProfileEntity(
            id = 1L,
            streakCurrent = 1,
            streakLongest = 1,
            lastActiveDate = day1.toString()
        )
        val logs = mutableListOf(
            StudyLogEntity(id = 1L, taskId = 1L, subjectId = "physics", sessionMinutes = 45, sessionDate = day1.toString()),
            StudyLogEntity(id = 2L, taskId = 2L, subjectId = "chemistry", sessionMinutes = 30, sessionDate = day1.toString())
        )

        // Second log on same day must keep streakCurrent = 1
        profile = StudyStatsCalculator.applyStreakOnStudyRecorded(profile, logs, day1)
        assertEquals(1, profile.streakCurrent)
        assertEquals(1, profile.streakLongest)

        // Activity on Day 2 increments streak to 2
        logs.add(StudyLogEntity(id = 3L, taskId = 3L, subjectId = "mathematics", sessionMinutes = 60, sessionDate = day2.toString()))
        profile = StudyStatsCalculator.applyStreakOnStudyRecorded(profile, logs, day2)
        assertEquals(2, profile.streakCurrent)
        assertEquals(2, profile.streakLongest)
        assertEquals(day2.toString(), profile.lastActiveDate)

        // Activity on Day 3 increments streak to 3
        logs.add(StudyLogEntity(id = 4L, taskId = 4L, subjectId = "physics", sessionMinutes = 40, sessionDate = day3.toString()))
        profile = StudyStatsCalculator.applyStreakOnStudyRecorded(profile, logs, day3)
        assertEquals(3, profile.streakCurrent)
        assertEquals(3, profile.streakLongest)
        assertEquals(day3.toString(), profile.lastActiveDate)
    }

    @Test
    fun testStreakResetsAfterMissedDayWhilePreservingLongest() {
        val day3 = LocalDate.of(2026, 3, 3)
        val day4 = LocalDate.of(2026, 3, 4)
        val day5 = LocalDate.of(2026, 3, 5)

        val logs = listOf(
            StudyLogEntity(id = 1L, taskId = 1L, subjectId = "physics", sessionMinutes = 45, sessionDate = "2026-03-01"),
            StudyLogEntity(id = 2L, taskId = 2L, subjectId = "physics", sessionMinutes = 45, sessionDate = "2026-03-02"),
            StudyLogEntity(id = 3L, taskId = 3L, subjectId = "physics", sessionMinutes = 45, sessionDate = day3.toString())
        )
        val activeProfile = UserProfileEntity(
            id = 1L,
            streakCurrent = 3,
            streakLongest = 3,
            lastActiveDate = day3.toString()
        )

        // On Day 4 (1-day grace period before studying today), streak stays alive at 3
        val onDay4 = StudyStatsCalculator.reconcileProfileStreak(activeProfile, logs, day4)
        assertEquals(3, onDay4.streakCurrent)
        assertEquals(3, onDay4.streakLongest)

        // On Day 5 (missed all of Day 4), streak resets to 0 while longest stays 3
        val onDay5 = StudyStatsCalculator.reconcileProfileStreak(activeProfile, logs, day5)
        assertEquals(0, onDay5.streakCurrent)
        assertEquals(3, onDay5.streakLongest)

        // Studying on Day 5 restarts current streak at 1 while longest stays 3
        val logsDay5 = logs + StudyLogEntity(id = 4L, taskId = 4L, subjectId = "chemistry", sessionMinutes = 30, sessionDate = day5.toString())
        val restarted = StudyStatsCalculator.applyStreakOnStudyRecorded(onDay5, logsDay5, day5)
        assertEquals(1, restarted.streakCurrent)
        assertEquals(3, restarted.streakLongest)
        assertEquals(day5.toString(), restarted.lastActiveDate)
    }

    @Test
    fun testStreakRevertsWhenUncheckingOnlyTaskOfDay() {
        val day1 = LocalDate.of(2026, 3, 1)
        val day2 = LocalDate.of(2026, 3, 2)

        val day1Log = StudyLogEntity(id = 1L, taskId = 1L, subjectId = "physics", sessionMinutes = 45, sessionDate = day1.toString())
        val profileAfterDay2Task = UserProfileEntity(
            id = 1L,
            streakCurrent = 2,
            streakLongest = 2,
            lastActiveDate = day2.toString()
        )

        // After unchecking Day 2's only task, only Day 1's log remains
        val reverted = StudyStatsCalculator.applyStreakAfterLogRemoval(
            profile = profileAfterDay2Task,
            remainingLogs = listOf(day1Log),
            today = day2
        )

        assertEquals(1, reverted.streakCurrent)
        assertEquals(day1.toString(), reverted.lastActiveDate)
    }

    @Test
    fun testCalculateStreakFromLogsHandlesHistoricalRuns() {
        val today = LocalDate.of(2026, 3, 10)
        val logs = listOf(
            // Older 4-day streak: Mar 1..4
            StudyLogEntity(subjectId = "physics", sessionMinutes = 30, sessionDate = "2026-03-01"),
            StudyLogEntity(subjectId = "physics", sessionMinutes = 30, sessionDate = "2026-03-02"),
            StudyLogEntity(subjectId = "physics", sessionMinutes = 30, sessionDate = "2026-03-03"),
            StudyLogEntity(subjectId = "physics", sessionMinutes = 30, sessionDate = "2026-03-04"),
            // Recent 2-day streak ending yesterday: Mar 8..9
            StudyLogEntity(subjectId = "chemistry", sessionMinutes = 45, sessionDate = "2026-03-08"),
            StudyLogEntity(subjectId = "mathematics", sessionMinutes = 50, sessionDate = "2026-03-09")
        )

        val (current, longest) = StudyStatsCalculator.calculateStreakFromLogs(logs, today)
        assertEquals(2, current)
        assertEquals(4, longest)
    }

    @Test
    fun testCreateTaskFromSelectedPlannerSlotAndPreserveDateTime() {
        // User picks future date & 14:00 slot on Planner
        val slotDialog = StudyViewModel.resolveCreateDialogState(
            currentSelectedDate = "2026-03-01",
            currentSelectedTime = "08:00",
            requestedDate = "2026-03-05",
            requestedTime = "14:00"
        )
        assertEquals("2026-03-05", slotDialog.initialDate)
        assertEquals("14:00", slotDialog.initialTime)
        assertEquals(null, slotDialog.editingTask)

        // Later opening creation from Tasks tab without explicit time preserves selectedDate & selectedSlotTime
        val preservedDialog = StudyViewModel.resolveCreateDialogState(
            currentSelectedDate = slotDialog.initialDate,
            currentSelectedTime = slotDialog.initialTime,
            requestedDate = slotDialog.initialDate,
            requestedTime = null
        )
        assertEquals("2026-03-05", preservedDialog.initialDate)
        assertEquals("14:00", preservedDialog.initialTime)

        val validation = TaskPlannerManager.validateTaskInput(
            title = "Electrostatics Numericals",
            description = "Irodov selected problems",
            subjectId = "physics",
            taskType = "PROBLEM_SOLVING",
            priority = "HIGH",
            scheduledDate = slotDialog.initialDate,
            scheduledStartTime = slotDialog.initialTime,
            estimatedMinutes = 60
        )
        assertTrue(validation is TaskValidationResult.Valid)
        val newTask = TaskPlannerManager.buildNewTask(validation as TaskValidationResult.Valid)
        assertEquals("2026-03-05", newTask.scheduledDate)
        assertEquals("14:00", newTask.scheduledStartTime)
    }

    @Test
    fun testEarlyMorningAndLateNightTasksAreCreatedAndVisibleInPlanner() {
        val targetDate = "2026-03-06"
        val otherDate = "2026-03-07"

        val midnightValid = TaskPlannerManager.validateTaskInput(
            title = "Midnight Revision",
            description = "",
            subjectId = "chemistry",
            taskType = "REVISION",
            priority = "MEDIUM",
            scheduledDate = targetDate,
            scheduledStartTime = "00:00",
            estimatedMinutes = 30
        ) as TaskValidationResult.Valid

        val earlyMorningValid = TaskPlannerManager.validateTaskInput(
            title = "5:59 AM Formula Drill",
            description = "",
            subjectId = "physics",
            taskType = "THEORY",
            priority = "LOW",
            scheduledDate = targetDate,
            scheduledStartTime = "05:59",
            estimatedMinutes = 45
        ) as TaskValidationResult.Valid

        val earlyMorningEarlier = TaskPlannerManager.validateTaskInput(
            title = "5:10 AM Warmup",
            description = "",
            subjectId = "mathematics",
            taskType = "PROBLEM_SOLVING",
            priority = "HIGH",
            scheduledDate = targetDate,
            scheduledStartTime = "05:10",
            estimatedMinutes = 30
        ) as TaskValidationResult.Valid

        val lateNightValid = TaskPlannerManager.validateTaskInput(
            title = "11:59 PM Flashcards",
            description = "",
            subjectId = "biology",
            taskType = "REVISION",
            priority = "LOW",
            scheduledDate = targetDate,
            scheduledStartTime = "23:59",
            estimatedMinutes = 20
        ) as TaskValidationResult.Valid

        val otherDayValid = TaskPlannerManager.validateTaskInput(
            title = "Next Day 00:00 Task",
            description = "",
            subjectId = "physics",
            taskType = "THEORY",
            priority = "MEDIUM",
            scheduledDate = otherDate,
            scheduledStartTime = "00:00",
            estimatedMinutes = 30
        ) as TaskValidationResult.Valid

        val tasks = listOf(
            TaskPlannerManager.buildNewTask(midnightValid).copy(id = 1L),
            TaskPlannerManager.buildNewTask(earlyMorningValid).copy(id = 2L),
            TaskPlannerManager.buildNewTask(earlyMorningEarlier).copy(id = 3L),
            TaskPlannerManager.buildNewTask(lateNightValid).copy(id = 4L),
            TaskPlannerManager.buildNewTask(otherDayValid).copy(id = 5L)
        )

        val hour0 = TaskPlannerManager.tasksForHourSlot(tasks, targetDate, 0)
        assertEquals(1, hour0.size)
        assertEquals("00:00", hour0[0].scheduledStartTime)

        val hour5 = TaskPlannerManager.tasksForHourSlot(tasks, targetDate, 5)
        assertEquals(2, hour5.size)
        assertEquals("05:10", hour5[0].scheduledStartTime)
        assertEquals("05:59", hour5[1].scheduledStartTime)

        val hour23 = TaskPlannerManager.tasksForHourSlot(tasks, targetDate, 23)
        assertEquals(1, hour23.size)
        assertEquals("23:59", hour23[0].scheduledStartTime)

        // Date boundary isolation
        val nextDayHour0 = TaskPlannerManager.tasksForHourSlot(tasks, otherDate, 0)
        assertEquals(1, nextDayHour0.size)
        assertEquals(5L, nextDayHour0[0].id)
    }

    @Test
    fun testEditingTaskPreservesIdAndAssociatedMetadataWithoutDuplication() {
        val original = TaskEntity(
            id = 42L,
            subjectId = "physics",
            chapterId = "phy_11_rotational",
            title = "Old Title",
            description = "Old notes",
            taskType = "THEORY",
            priority = "MEDIUM",
            status = "PENDING",
            scheduledDate = "2026-03-01",
            scheduledStartTime = "08:00",
            estimatedMinutes = 60,
            actualMinutesSpent = 25,
            isBacklog = true,
            backlogReferenceId = "bl_rotational_dynamics",
            createdAt = 1700000000000L,
            completedAt = null
        )

        val editDialog = StudyViewModel.resolveEditDialogState(
            task = original,
            fallbackDate = "2026-03-02",
            fallbackTime = "10:00"
        )
        assertEquals("2026-03-01", editDialog.initialDate)
        assertEquals("08:00", editDialog.initialTime)
        assertEquals(original, editDialog.editingTask)

        val validEdit = TaskPlannerManager.validateTaskInput(
            title = "Updated Rotational Dynamics PYQs",
            description = "Updated notes",
            subjectId = "mathematics",
            taskType = "PROBLEM_SOLVING",
            priority = "LOW",
            scheduledDate = "2026-03-03",
            scheduledStartTime = "05:30",
            estimatedMinutes = 90
        ) as TaskValidationResult.Valid

        val edited = TaskPlannerManager.applyTaskEdit(original, validEdit)
        assertEquals(42L, edited.id)
        assertEquals("Updated Rotational Dynamics PYQs", edited.title)
        assertEquals("2026-03-03", edited.scheduledDate)
        assertEquals("05:30", edited.scheduledStartTime)
        assertEquals("LOW", edited.priority)
        assertEquals(90, edited.estimatedMinutes)
        assertEquals("phy_11_rotational", edited.chapterId)
        assertEquals(25, edited.actualMinutesSpent)
        assertTrue(edited.isBacklog)
        assertEquals("bl_rotational_dynamics", edited.backlogReferenceId)
        assertEquals(1700000000000L, edited.createdAt)
    }

    @Test
    fun testEditingCompletedTaskPreservesCompletionHistoryAndStudyLogs() {
        val completedTask = TaskEntity(
            id = 77L,
            subjectId = "chemistry",
            title = "Aldol Condensation Notes",
            taskType = "THEORY",
            priority = "HIGH",
            status = "COMPLETED",
            scheduledDate = "2026-03-01",
            scheduledStartTime = "10:30",
            estimatedMinutes = 50,
            actualMinutesSpent = 50,
            completedAt = 1700005000000L
        )
        val existingLogs = listOf(
            StudyLogEntity(
                id = 5L,
                taskId = 77L,
                subjectId = "chemistry",
                sessionMinutes = 50,
                sessionDate = "2026-03-01"
            )
        )

        val validEdit = TaskPlannerManager.validateTaskInput(
            title = "Aldol & Cannizzaro Reaction Notes",
            description = "Revised mechanisms",
            subjectId = "chemistry",
            taskType = "REVISION",
            priority = "MEDIUM",
            scheduledDate = "2026-03-01",
            scheduledStartTime = "11:00",
            estimatedMinutes = 45
        ) as TaskValidationResult.Valid

        val edited = TaskPlannerManager.applyTaskEdit(completedTask, validEdit)
        assertEquals(77L, edited.id)
        assertEquals("COMPLETED", edited.status)
        assertEquals(1700005000000L, edited.completedAt)
        assertEquals(50, edited.actualMinutesSpent)
        // Study log linkage and analytics total remain completely intact
        assertEquals(50, StudyStatsCalculator.calculateTotalStudyMinutes(listOf(edited), existingLogs))
    }

    @Test
    fun testAllPriorityLevelsLowMediumHighAreAccepted() {
        listOf("LOW", "MEDIUM", "HIGH").forEach { priority ->
            val result = TaskPlannerManager.validateTaskInput(
                title = "Task $priority",
                description = "",
                subjectId = "physics",
                taskType = "THEORY",
                priority = priority,
                scheduledDate = "2026-03-01",
                scheduledStartTime = "07:00",
                estimatedMinutes = 45
            )
            assertTrue("Priority $priority should be valid", result is TaskValidationResult.Valid)
            assertEquals(priority, (result as TaskValidationResult.Valid).priority)
        }
    }

    @Test
    fun testInvalidOrMissingTaskDetailsAreRejected() {
        // Missing / blank title
        val blankTitle = TaskPlannerManager.validateTaskInput(
            title = "   ",
            description = "",
            subjectId = "physics",
            taskType = "THEORY",
            priority = "MEDIUM",
            scheduledDate = "2026-03-01",
            scheduledStartTime = "08:00",
            estimatedMinutes = 60
        )
        assertTrue(blankTitle is TaskValidationResult.Invalid)

        // Invalid date format
        val invalidDate = TaskPlannerManager.validateTaskInput(
            title = "Valid Title",
            description = "",
            subjectId = "physics",
            taskType = "THEORY",
            priority = "MEDIUM",
            scheduledDate = "01-03-2026",
            scheduledStartTime = "08:00",
            estimatedMinutes = 60
        )
        assertTrue(invalidDate is TaskValidationResult.Invalid)

        // Invalid clock times (24:00, 12:60)
        val invalidHour = TaskPlannerManager.validateTaskInput(
            title = "Valid Title",
            description = "",
            subjectId = "physics",
            taskType = "THEORY",
            priority = "MEDIUM",
            scheduledDate = "2026-03-01",
            scheduledStartTime = "24:00",
            estimatedMinutes = 60
        )
        assertTrue(invalidHour is TaskValidationResult.Invalid)

        // Invalid time range (endTime <= startTime)
        val invalidRange = TaskPlannerManager.validateTaskInput(
            title = "Valid Title",
            description = "",
            subjectId = "physics",
            taskType = "THEORY",
            priority = "HIGH",
            scheduledDate = "2026-03-01",
            scheduledStartTime = "14:00",
            estimatedMinutes = 60,
            endTime = "13:30"
        )
        assertTrue(invalidRange is TaskValidationResult.Invalid)
        assertTrue((invalidRange as TaskValidationResult.Invalid).errors.any { it.contains("End time") })

        // Invalid duration (<= 0 or > 720)
        val zeroDuration = TaskPlannerManager.validateTaskInput(
            title = "Valid Title",
            description = "",
            subjectId = "physics",
            taskType = "THEORY",
            priority = "LOW",
            scheduledDate = "2026-03-01",
            scheduledStartTime = "08:00",
            estimatedMinutes = 0
        )
        assertTrue(zeroDuration is TaskValidationResult.Invalid)
    }

    @Test
    fun testLast7DaysStudyAggregationIncludesZeroMinuteDaysAndUpdates() {
        val today = LocalDate.of(2026, 3, 10) // Window: Mar 4 .. Mar 10
        val initialLogs = listOf(
            StudyLogEntity(id = 1L, taskId = 1L, subjectId = "physics", sessionMinutes = 45, sessionDate = "2026-03-04"),
            StudyLogEntity(id = 2L, taskId = 2L, subjectId = "chemistry", sessionMinutes = 30, sessionDate = "2026-03-04"),
            StudyLogEntity(id = 3L, taskId = null, subjectId = "mathematics", sessionMinutes = 90, sessionDate = "2026-03-07"),
            StudyLogEntity(id = 4L, taskId = 3L, subjectId = "biology", sessionMinutes = 25, sessionDate = "2026-03-10")
        )

        val points = StudyStatsCalculator.calculateLast7DaysStudy(initialLogs, today, Locale.US)
        assertEquals(7, points.size)
        assertEquals(LocalDate.of(2026, 3, 4), points.first().date)
        assertEquals(LocalDate.of(2026, 3, 10), points.last().date)

        // Multi-session sum on Mar 4 = 75m; Mar 5, 6, 8, 9 = 0m; Mar 7 = 90m; Mar 10 = 25m
        assertEquals(listOf(75, 0, 0, 90, 0, 0, 25), points.map { it.totalMinutes })
        assertEquals("0h", StudyStatsCalculator.formatCompactMinutes(points[1].totalMinutes))
        assertEquals("25m", StudyStatsCalculator.formatCompactMinutes(points[6].totalMinutes))

        // Recording a new study session on Mar 10 immediately updates the 7-day chart point
        val updatedLogs = initialLogs + StudyLogEntity(
            id = 5L,
            taskId = 4L,
            subjectId = "physics",
            sessionMinutes = 65,
            sessionDate = "2026-03-10"
        )
        val updatedPoints = StudyStatsCalculator.calculateLast7DaysStudy(updatedLogs, today, Locale.US)
        assertEquals(90, updatedPoints.last().totalMinutes)
        assertEquals("1.5h", StudyStatsCalculator.formatCompactMinutes(updatedPoints.last().totalMinutes))
    }

    @Test
    fun testLast7DaysCalendarDateBoundariesAcrossMonthAndLeapYear() {
        val today = LocalDate.of(2024, 3, 2) // Window: 2024-02-25 .. 2024-03-02 (includes Feb 29 leap day)
        val logs = listOf(
            // Outside window (8 days prior -> Feb 24) - must be excluded
            StudyLogEntity(id = 1L, subjectId = "physics", sessionMinutes = 120, sessionDate = "2024-02-24"),
            // Boundary start (Feb 25) - must be included
            StudyLogEntity(id = 2L, subjectId = "physics", sessionMinutes = 50, sessionDate = "2024-02-25"),
            // Leap day (Feb 29) - must be included
            StudyLogEntity(id = 3L, subjectId = "chemistry", sessionMinutes = 60, sessionDate = "2024-02-29"),
            // Boundary end (Mar 2) - must be included
            StudyLogEntity(id = 4L, subjectId = "mathematics", sessionMinutes = 40, sessionDate = "2024-03-02"),
            // Future date (Mar 3) - must be excluded
            StudyLogEntity(id = 5L, subjectId = "physics", sessionMinutes = 180, sessionDate = "2024-03-03"),
            // Malformed or negative defensive cases
            StudyLogEntity(id = 6L, subjectId = "physics", sessionMinutes = 90, sessionDate = "invalid-date"),
            StudyLogEntity(id = 7L, subjectId = "physics", sessionMinutes = -15, sessionDate = "2024-03-01")
        )

        val points = StudyStatsCalculator.calculateLast7DaysStudy(logs, today, Locale.US)
        assertEquals(
            listOf(
                LocalDate.of(2024, 2, 25),
                LocalDate.of(2024, 2, 26),
                LocalDate.of(2024, 2, 27),
                LocalDate.of(2024, 2, 28),
                LocalDate.of(2024, 2, 29),
                LocalDate.of(2024, 3, 1),
                LocalDate.of(2024, 3, 2)
            ),
            points.map { it.date }
        )
        assertEquals(listOf(50, 0, 0, 0, 60, 0, 40), points.map { it.totalMinutes })
    }

    @Test
    fun testEmptyStudyLogDatabaseStateProducesZeroChartAndAllLockedMilestones() {
        val today = LocalDate.of(2026, 3, 10)
        val zeroProfile = UserProfileEntity(
            id = 1L,
            streakCurrent = 0,
            streakLongest = 0,
            lastActiveDate = ""
        )

        val weekly = StudyStatsCalculator.calculateLast7DaysStudy(emptyList(), today, Locale.US)
        assertEquals(7, weekly.size)
        assertTrue("All 7 days should have 0 minutes", weekly.all { it.totalMinutes == 0 })

        val totalMinutes = StudyStatsCalculator.calculateTotalStudyMinutes(emptyList(), emptyList())
        assertEquals(0, totalMinutes)

        val milestones = StudyStatsCalculator.evaluateMilestones(
            profile = zeroProfile,
            chapters = emptyList(),
            tasks = emptyList(),
            studyLogs = emptyList(),
            today = today
        )
        assertEquals(6, milestones.size)
        assertTrue("No milestones may unlock on empty database", milestones.none { it.isUnlocked })
    }

    @Test
    fun testMilestoneBadgesUnlockOnlyWhenActualConditionsAreSatisfied() {
        val today = LocalDate.of(2026, 3, 10)

        // Partial progress: 2 sessions, 4 completed tasks, 2-day streak, 0 mastered chapters, 120 mins (2.0h)
        val partialLogs = listOf(
            StudyLogEntity(id = 1L, taskId = 1L, subjectId = "physics", sessionMinutes = 60, sessionDate = "2026-03-09"),
            StudyLogEntity(id = 2L, taskId = 2L, subjectId = "chemistry", sessionMinutes = 60, sessionDate = "2026-03-10")
        )
        val partialTasks = (1L..4L).map { idx ->
            TaskEntity(
                id = idx,
                subjectId = "physics",
                title = "Task $idx",
                status = "COMPLETED",
                scheduledDate = "2026-03-10",
                estimatedMinutes = 30
            )
        } + TaskEntity(
            id = 5L,
            subjectId = "physics",
            title = "Pending Task",
            status = "PENDING",
            scheduledDate = "2026-03-10",
            estimatedMinutes = 60
        )
        val partialChapters = listOf(
            ChapterEntity(
                id = "c1",
                subjectId = "physics",
                name = "Kinematics",
                classLevel = "11",
                weightageInTargetExam = "HIGH",
                status = "THEORY_IN_PROGRESS",
                confidenceLevel = 3
            )
        )
        val partialProfile = UserProfileEntity(id = 1L, streakCurrent = 2, streakLongest = 2)

        val partialMilestones = StudyStatsCalculator.evaluateMilestones(
            profile = partialProfile,
            chapters = partialChapters,
            tasks = partialTasks,
            studyLogs = partialLogs,
            today = today
        ).associateBy { it.id }

        assertTrue(partialMilestones.getValue(MilestoneId.FIRST_STUDY_SESSION).isUnlocked)
        assertFalse(partialMilestones.getValue(MilestoneId.FIVE_STUDY_SESSIONS).isUnlocked)
        assertEquals("2/5 sessions", partialMilestones.getValue(MilestoneId.FIVE_STUDY_SESSIONS).progressLabel)
        assertFalse(partialMilestones.getValue(MilestoneId.TEN_COMPLETED_TASKS).isUnlocked)
        assertEquals("4/10 tasks", partialMilestones.getValue(MilestoneId.TEN_COMPLETED_TASKS).progressLabel)
        assertFalse(partialMilestones.getValue(MilestoneId.SEVEN_DAY_STREAK).isUnlocked)
        assertEquals("Best: 2/7 days", partialMilestones.getValue(MilestoneId.SEVEN_DAY_STREAK).progressLabel)
        assertFalse(partialMilestones.getValue(MilestoneId.FIRST_MASTERED_CHAPTER).isUnlocked)
        assertFalse(partialMilestones.getValue(MilestoneId.TEN_HOURS_STUDY).isUnlocked)

        // Full milestone satisfaction: 7 consecutive days (7 logs >= 600 mins), 10 completed tasks, 1 mastered chapter
        val fullLogs = (0L..6L).map { offset ->
            StudyLogEntity(
                id = offset + 1,
                taskId = offset + 1,
                subjectId = "physics",
                sessionMinutes = 90, // 7 * 90 = 630 mins (10.5h)
                sessionDate = today.minusDays(offset).toString()
            )
        }
        val tenCompletedTasks = (1L..10L).map { idx ->
            TaskEntity(
                id = idx,
                subjectId = "physics",
                title = "Completed $idx",
                status = "COMPLETED",
                scheduledDate = today.toString(),
                estimatedMinutes = 60
            )
        }
        val masteredChapters = listOf(
            ChapterEntity(
                id = "c1",
                subjectId = "physics",
                name = "Kinematics",
                classLevel = "11",
                weightageInTargetExam = "HIGH",
                status = "MASTERED",
                confidenceLevel = 5
            )
        )

        val unlockedMilestones = StudyStatsCalculator.evaluateMilestones(
            profile = UserProfileEntity(id = 1L, streakCurrent = 7, streakLongest = 7),
            chapters = masteredChapters,
            tasks = tenCompletedTasks,
            studyLogs = fullLogs,
            today = today
        )
        assertTrue("All 6 milestones should unlock when all criteria are satisfied", unlockedMilestones.all { it.isUnlocked })
    }

    @Test
    fun testTenHoursMilestoneDoesNotDoubleCountCompletedTaskWithMatchingStudyLog() {
        val today = LocalDate.of(2026, 3, 10)
        // A 5-hour completed task THAT ALSO has a 5-hour study log must total 5.0h (300m), NOT 10.0h (600m)
        val tasks = listOf(
            TaskEntity(
                id = 50L,
                subjectId = "physics",
                title = "Full Mock Paper + Review",
                status = "COMPLETED",
                scheduledDate = today.toString(),
                estimatedMinutes = 300,
                actualMinutesSpent = 300
            )
        )
        val logs = listOf(
            StudyLogEntity(
                id = 1L,
                taskId = 50L,
                subjectId = "physics",
                sessionMinutes = 300,
                sessionDate = today.toString()
            )
        )

        val totalMinutes = StudyStatsCalculator.calculateTotalStudyMinutes(tasks, logs)
        assertEquals(300, totalMinutes)

        val milestones = StudyStatsCalculator.evaluateMilestones(
            profile = UserProfileEntity(id = 1L, streakCurrent = 1, streakLongest = 1),
            chapters = emptyList(),
            tasks = tasks,
            studyLogs = logs,
            today = today
        ).associateBy { it.id }

        assertFalse(
            "10-hour milestone must stay locked when task + matching log only represent 5.0h",
            milestones.getValue(MilestoneId.TEN_HOURS_STUDY).isUnlocked
        )
        assertEquals("5.0/10.0h", milestones.getValue(MilestoneId.TEN_HOURS_STUDY).progressLabel)
    }

    @Test
    fun testDateRolloverDetectsMidnightChangeAndShiftsWeeklyChartWindow() {
        val beforeMidnight = LocalDateTime.of(2026, 3, 10, 23, 59, 45)
        val utcZone = ZoneId.of("UTC")
        assertEquals(15_000L, StudyViewModel.millisUntilNextMidnight(beforeMidnight, utcZone))

        // Same day does not trigger redundant refresh; new day triggers refresh
        assertFalse(StudyViewModel.shouldRefreshTodayDate("2026-03-10", LocalDate.of(2026, 3, 10)))
        assertTrue(StudyViewModel.shouldRefreshTodayDate("2026-03-10", LocalDate.of(2026, 3, 11)))

        val logs = listOf(
            StudyLogEntity(id = 1L, subjectId = "physics", sessionMinutes = 60, sessionDate = "2026-03-04"),
            StudyLogEntity(id = 2L, subjectId = "chemistry", sessionMinutes = 45, sessionDate = "2026-03-10")
        )
        val day10Window = StudyStatsCalculator.calculateLast7DaysStudy(logs, LocalDate.of(2026, 3, 10), Locale.US)
        assertEquals(LocalDate.of(2026, 3, 4), day10Window.first().date)
        assertEquals(60, day10Window.first().totalMinutes)
        assertEquals(45, day10Window.last().totalMinutes)

        // After midnight rollover to Mar 11, Mar 4 rolls out and Mar 11 enters with 0 minutes
        val day11Window = StudyStatsCalculator.calculateLast7DaysStudy(logs, LocalDate.of(2026, 3, 11), Locale.US)
        assertEquals(LocalDate.of(2026, 3, 5), day11Window.first().date)
        assertEquals(LocalDate.of(2026, 3, 11), day11Window.last().date)
        assertEquals(listOf(0, 0, 0, 0, 0, 45, 0), day11Window.map { it.totalMinutes })
    }

    @Test
    fun testAppResumeLifecycleTriggersDateRefreshOnlyOnResume() {
        assertTrue(StudyViewModel.shouldRefreshOnLifecycleEvent(Lifecycle.Event.ON_RESUME))
        assertFalse(StudyViewModel.shouldRefreshOnLifecycleEvent(Lifecycle.Event.ON_CREATE))
        assertFalse(StudyViewModel.shouldRefreshOnLifecycleEvent(Lifecycle.Event.ON_START))
        assertFalse(StudyViewModel.shouldRefreshOnLifecycleEvent(Lifecycle.Event.ON_PAUSE))
        assertFalse(StudyViewModel.shouldRefreshOnLifecycleEvent(Lifecycle.Event.ON_STOP))
        assertFalse(StudyViewModel.shouldRefreshOnLifecycleEvent(Lifecycle.Event.ON_DESTROY))

        // Simulating app resume 2 days later reconciles stale current streak while preserving longest
        val staleProfile = UserProfileEntity(
            id = 1L,
            streakCurrent = 4,
            streakLongest = 7,
            lastActiveDate = "2026-03-08"
        )
        val logs = listOf(
            StudyLogEntity(id = 1L, subjectId = "physics", sessionMinutes = 50, sessionDate = "2026-03-08")
        )
        val resumeDate = LocalDate.of(2026, 3, 10)
        assertTrue(StudyViewModel.shouldRefreshTodayDate("2026-03-08", resumeDate))
        val reconciled = StudyStatsCalculator.reconcileProfileStreak(staleProfile, logs, resumeDate)
        assertEquals(0, reconciled.streakCurrent)
        assertEquals(7, reconciled.streakLongest)
    }

    @Test
    fun testHistoricalSevenDayStreakMilestoneRemainsUnlockedAndRequiresActualSevenDayStreak() {
        val today = LocalDate.of(2026, 3, 20)

        // User previously achieved a 7-day streak, later broke current streak (streakCurrent = 0, streakLongest = 7)
        val brokenCurrentButEarnedProfile = UserProfileEntity(
            id = 1L,
            streakCurrent = 0,
            streakLongest = 7,
            lastActiveDate = "2026-03-10"
        )
        val unlockedMilestones = StudyStatsCalculator.evaluateMilestones(
            profile = brokenCurrentButEarnedProfile,
            chapters = emptyList(),
            tasks = emptyList(),
            studyLogs = emptyList(),
            today = today
        ).associateBy { it.id }

        val sevenDayBadge = unlockedMilestones.getValue(MilestoneId.SEVEN_DAY_STREAK)
        assertTrue("Historical 7-day streak must remain unlocked when streakCurrent = 0", sevenDayBadge.isUnlocked)
        assertEquals("Best: 7/7 days", sevenDayBadge.progressLabel)
        assertTrue(sevenDayBadge.description.contains("best", ignoreCase = true))

        // 8 non-consecutive study days (6-day run + gap + 2-day run) must NOT unlock 7-day streak
        val nonConsecutiveLogs = listOf(
            "2026-03-01", "2026-03-02", "2026-03-03", "2026-03-04", "2026-03-05", "2026-03-06",
            "2026-03-08", "2026-03-09"
        ).mapIndexed { idx, date ->
            StudyLogEntity(id = idx + 1L, subjectId = "physics", sessionMinutes = 40, sessionDate = date)
        }
        val sixDayProfile = UserProfileEntity(id = 1L, streakCurrent = 0, streakLongest = 6)
        val lockedMilestones = StudyStatsCalculator.evaluateMilestones(
            profile = sixDayProfile,
            chapters = emptyList(),
            tasks = emptyList(),
            studyLogs = nonConsecutiveLogs,
            today = today
        ).associateBy { it.id }

        val lockedSevenDay = lockedMilestones.getValue(MilestoneId.SEVEN_DAY_STREAK)
        assertFalse("Non-consecutive 8 study days (max 6-day run) must NOT unlock 7-day streak", lockedSevenDay.isUnlocked)
        assertEquals("Best: 6/7 days", lockedSevenDay.progressLabel)
    }

    @Test
    fun testLegacyUnpaddedTimesAndNullScheduledTimesSortChronologically() {
        val dayNew = "2026-03-12"
        val dayOld = "2026-03-11"

        val inputTasks = listOf(
            TaskEntity(id = 1L, subjectId = "physics", title = "10:00 Task", scheduledDate = dayNew, scheduledStartTime = "10:00", status = "COMPLETED", actualMinutesSpent = 45),
            TaskEntity(id = 2L, subjectId = "chemistry", title = "NULL Time Task", scheduledDate = dayNew, scheduledStartTime = null),
            TaskEntity(id = 3L, subjectId = "mathematics", title = "Legacy 8:00 Task", scheduledDate = dayNew, scheduledStartTime = "8:00"),
            TaskEntity(id = 4L, subjectId = "physics", title = "05:15 Early Task", scheduledDate = dayNew, scheduledStartTime = "05:15"),
            TaskEntity(id = 5L, subjectId = "biology", title = "Flexible String Task", scheduledDate = dayNew, scheduledStartTime = "Flexible"),
            TaskEntity(id = 6L, subjectId = "chemistry", title = "Legacy 9:30 Task", scheduledDate = dayNew, scheduledStartTime = "9:30"),
            TaskEntity(id = 7L, subjectId = "physics", title = "Older Day Null Time", scheduledDate = dayOld, scheduledStartTime = null),
            TaskEntity(id = 8L, subjectId = "mathematics", title = "Older Day 8:00", scheduledDate = dayOld, scheduledStartTime = "8:00")
        )

        val sorted = TaskPlannerManager.sortTasksChronologically(inputTasks)

        // Newer date first: 05:15 -> 8:00 -> 9:30 -> 10:00 -> Flexible (id 5) -> NULL (id 2), then older date: 8:00 -> NULL
        assertEquals(
            listOf(4L, 3L, 6L, 1L, 5L, 2L, 8L, 7L),
            sorted.map { it.id }
        )
        // Verify original record properties remain untouched
        val completedTask = sorted.first { it.id == 1L }
        assertEquals("COMPLETED", completedTask.status)
        assertEquals(45, completedTask.actualMinutesSpent)
    }

    // ==================== PHASE 1, TASK 5: BACKLOG RECOVERY CENTER TESTS ====================

    private class FakeBacklogCommitStore(
        initialBacklogs: List<BacklogEntity>,
        initialTasks: List<TaskEntity> = emptyList(),
        initialLogs: List<StudyLogEntity> = emptyList(),
        var failPredicate: (TaskEntity) -> Boolean = { false },
        var throwPredicate: (TaskEntity) -> Boolean = { false },
        var updateFailPredicate: (TaskEntity) -> Boolean = { false }
    ) : BacklogCommitStore {
        val backlogsMap = initialBacklogs.associateBy { it.id }.toMutableMap()
        val tasksList = initialTasks.toMutableList()
        val logsList = initialLogs.toMutableList()
        private var nextTaskId = (initialTasks.maxOfOrNull { it.id } ?: 0L) + 1L

        override suspend fun <T> withBacklogTransaction(block: suspend () -> T): T {
            val backlogsSnapshot = backlogsMap.toMap()
            val tasksSnapshot = tasksList.toList()
            val logsSnapshot = logsList.toList()
            val nextIdSnapshot = nextTaskId
            return try {
                block()
            } catch (t: Throwable) {
                backlogsMap.clear()
                backlogsMap.putAll(backlogsSnapshot)
                tasksList.clear()
                tasksList.addAll(tasksSnapshot)
                logsList.clear()
                logsList.addAll(logsSnapshot)
                nextTaskId = nextIdSnapshot
                throw t
            }
        }

        override suspend fun getBacklogById(backlogId: String): BacklogEntity? = backlogsMap[backlogId]

        override suspend fun getTasksForBacklog(backlogId: String): List<TaskEntity> =
            tasksList.filter { it.backlogReferenceId == backlogId }

        override suspend fun getTaskById(taskId: Long): TaskEntity? =
            tasksList.firstOrNull { it.id == taskId }

        override suspend fun updateTask(task: TaskEntity) {
            if (updateFailPredicate(task)) {
                throw IllegalStateException("Simulated updateTask error")
            }
            val idx = tasksList.indexOfFirst { it.id == task.id }
            if (idx >= 0) {
                tasksList[idx] = task
            }
        }

        override suspend fun getLogsForTask(taskId: Long): List<StudyLogEntity> =
            logsList.filter { it.taskId == taskId }

        override suspend fun insertTask(task: TaskEntity): Long {
            if (throwPredicate(task)) {
                throw IllegalStateException("Simulated database write error")
            }
            if (failPredicate(task)) {
                return -1L
            }
            val assignedId = nextTaskId++
            tasksList.add(task.copy(id = assignedId))
            return assignedId
        }

        override suspend fun updateBacklog(backlog: BacklogEntity) {
            backlogsMap[backlog.id] = backlog
        }
    }

    @Test
    fun testBacklogValidationRejectsInvalidInputsAndPreservesUserSelections() {
        val blankChapter = BacklogRecoveryManager.validateBacklogInput(
            subjectId = "physics",
            chapterName = "   ",
            topicTitle = "Rolling Motion",
            urgency = "CRITICAL",
            difficulty = "HARD",
            estimatedHours = 2.0f,
            createdReason = "UNATTENDED_COACHING"
        )
        assertTrue(blankChapter is BacklogValidationResult.Invalid)

        val blankTopic = BacklogRecoveryManager.validateBacklogInput(
            subjectId = "physics",
            chapterName = "Rotational Dynamics",
            topicTitle = "",
            urgency = "MODERATE",
            difficulty = "EASY",
            estimatedHours = 1.5f,
            createdReason = "MANUAL_ENTRY"
        )
        assertTrue(blankTopic is BacklogValidationResult.Invalid)

        val invalidEnumsAndHours = BacklogRecoveryManager.validateBacklogInput(
            subjectId = "chemistry",
            chapterName = "Electrochemistry",
            topicTitle = "Nernst Equation",
            urgency = "SUPER_HIGH",
            difficulty = "IMPOSSIBLE",
            estimatedHours = 0.0f,
            createdReason = "UNKNOWN"
        )
        assertTrue(invalidEnumsAndHours is BacklogValidationResult.Invalid)
        assertEquals(4, (invalidEnumsAndHours as BacklogValidationResult.Invalid).errors.size)

        val valid = BacklogRecoveryManager.validateBacklogInput(
            subjectId = "chemistry",
            chapterName = "  Electrochemistry  ",
            topicTitle = "  Nernst Equation & Conductance  ",
            urgency = "CRITICAL",
            difficulty = "HARD",
            estimatedHours = 3.5f,
            createdReason = "UNATTENDED_COACHING"
        )
        assertTrue(valid is BacklogValidationResult.Valid)
        val built = BacklogRecoveryManager.buildBacklogEntity(valid as BacklogValidationResult.Valid, id = "bl_custom_1")
        assertEquals("chemistry", built.subjectId)
        assertEquals("Electrochemistry", built.chapterName)
        assertEquals("Nernst Equation & Conductance", built.topicTitle)
        assertEquals("CRITICAL", built.urgency)
        assertEquals("HARD", built.difficulty)
        assertEquals(3.5f, built.estimatedHoursToClear, 0.001f)
        assertEquals("UNATTENDED_COACHING", built.createdReason)
        assertEquals("UNRESOLVED", built.status)
    }

    @Test
    fun testBacklogPlannerPrioritizesUrgencyAndDifficulty() {
        val startDate = LocalDate.of(2026, 3, 10)
        val backlogs = listOf(
            BacklogEntity(id = "bl_mod_easy", subjectId = "biology", chapterName = "Ch1", topicTitle = "Moderate Easy", urgency = "MODERATE", difficulty = "EASY", estimatedHoursToClear = 1.0f, createdAt = 1L),
            BacklogEntity(id = "bl_crit_mod", subjectId = "chemistry", chapterName = "Ch2", topicTitle = "Critical Moderate", urgency = "CRITICAL", difficulty = "MODERATE", estimatedHoursToClear = 1.0f, createdAt = 2L),
            BacklogEntity(id = "bl_crit_hard", subjectId = "physics", chapterName = "Ch3", topicTitle = "Critical Hard", urgency = "CRITICAL", difficulty = "HARD", estimatedHoursToClear = 1.5f, createdAt = 3L),
            BacklogEntity(id = "bl_high_hard", subjectId = "mathematics", chapterName = "Ch4", topicTitle = "High Hard", urgency = "HIGH", difficulty = "HARD", estimatedHoursToClear = 1.0f, createdAt = 4L)
        )

        val plan = BacklogRecoveryManager.generateRecoveryPlan(
            backlogs = backlogs,
            dailyBufferHours = 2.0f,
            productiveTimeSlotsCsv = "EARLY_MORNING,EVENING",
            startDate = startDate
        )

        val backlogOrder = plan.scheduledItems.map { it.backlogId }.distinct()
        assertEquals(
            listOf("bl_crit_hard", "bl_crit_mod", "bl_high_hard", "bl_mod_easy"),
            backlogOrder
        )
        // HARD backlog uses <= 45m sessions and CRITICAL priority
        val firstHardItem = plan.scheduledItems.first { it.backlogId == "bl_crit_hard" }
        assertEquals(45, firstHardItem.allocatedMinutes)
        assertEquals("CRITICAL", firstHardItem.priority)
        // MODERATE urgency maps to MEDIUM task priority
        val modEasyItem = plan.scheduledItems.first { it.backlogId == "bl_mod_easy" }
        assertEquals("MEDIUM", modEasyItem.priority)
    }

    @Test
    fun testBacklogPlannerRespectsDailyBufferAndCalculatesDailyWorkloadTotals() {
        val startDate = LocalDate.of(2026, 3, 10)
        val backlogs = listOf(
            BacklogEntity(id = "bl_1", subjectId = "physics", chapterName = "Optics", topicTitle = "Ray Optics", urgency = "HIGH", difficulty = "MODERATE", estimatedHoursToClear = 3.5f)
        )

        val plan = BacklogRecoveryManager.generateRecoveryPlan(
            backlogs = backlogs,
            dailyBufferHours = 1.5f, // max 90m/day
            productiveTimeSlotsCsv = "EARLY_MORNING,EVENING,LATE_NIGHT",
            startDate = startDate
        )

        assertTrue(plan.unscheduledItems.isEmpty())
        assertEquals(210, plan.totalPlannedMinutes) // 3.5h = 210m
        assertEquals(plan.scheduledItems.sumOf { it.allocatedMinutes }, plan.totalPlannedMinutes)
        assertTrue(
            "Every day's planned minutes must respect the 90m daily buffer cap",
            plan.dailyWorkloads.all { it.plannedMinutes <= 90 }
        )
        assertEquals(listOf(90, 90, 30), plan.dailyWorkloads.map { it.plannedMinutes })
    }

    @Test
    fun testBacklogPlannerUsesConfiguredProductiveSlotsAndAvoidsExistingTaskConflicts() {
        val startDate = LocalDate.of(2026, 3, 10)
        val day1 = "2026-03-11"
        val backlog = BacklogEntity(
            id = "bl_slots",
            subjectId = "mathematics",
            chapterName = "Vectors",
            topicTitle = "3D Lines",
            urgency = "HIGH",
            difficulty = "MODERATE",
            estimatedHoursToClear = 2.0f
        )

        // Student only studies MORNING (09:00, 10:00, 11:00) and LATE_NIGHT (21:00, 22:00, 23:00).
        // Existing active task occupies 09:00-10:00; MISSED task at 10:00 should NOT block 10:00.
        val existingTasks = listOf(
            TaskEntity(id = 1L, subjectId = "physics", title = "Mock Test", scheduledDate = day1, scheduledStartTime = "09:00", estimatedMinutes = 60, status = "PENDING"),
            TaskEntity(id = 2L, subjectId = "chemistry", title = "Skipped Old Task", scheduledDate = day1, scheduledStartTime = "10:00", estimatedMinutes = 60, status = "MISSED")
        )

        val plan = BacklogRecoveryManager.generateRecoveryPlan(
            backlogs = listOf(backlog),
            dailyBufferHours = 2.0f,
            productiveTimeSlotsCsv = "MORNING,LATE_NIGHT",
            existingTasks = existingTasks,
            startDate = startDate
        )

        assertEquals(2, plan.scheduledItems.size)
        assertEquals(1, plan.conflictSkippedSlotsCount)
        assertTrue(plan.warningMessage?.contains("Shifted around 1 conflicting") == true)
        assertEquals("10:00", plan.scheduledItems[0].startTime)
        assertEquals("11:00", plan.scheduledItems[1].startTime)
        assertTrue(plan.scheduledItems.all { it.startTime in setOf("09:00", "10:00", "11:00", "21:00", "22:00", "23:00") })
    }

    @Test
    fun testBacklogPlannerSubtractsRecoveredHours() {
        val startDate = LocalDate.of(2026, 3, 10)
        val backlog = BacklogEntity(
            id = "bl_partial",
            subjectId = "physics",
            chapterName = "Rotational",
            topicTitle = "Torque & Angular Momentum",
            urgency = "HIGH",
            difficulty = "MODERATE",
            estimatedHoursToClear = 4.0f,
            recoveredHours = 2.5f // only 1.5h = 90m left
        )

        val plan = BacklogRecoveryManager.generateRecoveryPlan(
            backlogs = listOf(backlog),
            dailyBufferHours = 2.0f,
            startDate = startDate
        )

        assertEquals(90, plan.totalPlannedMinutes)
        assertTrue(plan.unscheduledItems.isEmpty())
    }

    @Test
    fun testBacklogPlannerSchedulesBeyondTenDaysWithoutTruncation() {
        val startDate = LocalDate.of(2026, 3, 10)
        val backlogs = listOf(
            BacklogEntity(id = "bl_big_1", subjectId = "physics", chapterName = "Mechanics", topicTitle = "Full Revision", urgency = "CRITICAL", difficulty = "MODERATE", estimatedHoursToClear = 8.0f),
            BacklogEntity(id = "bl_big_2", subjectId = "chemistry", chapterName = "Organic", topicTitle = "Mechanisms", urgency = "HIGH", difficulty = "MODERATE", estimatedHoursToClear = 7.0f)
        )

        // Total = 15.0h at 1.0h/day => requires 15 days (> 10 days!)
        val plan = BacklogRecoveryManager.generateRecoveryPlan(
            backlogs = backlogs,
            dailyBufferHours = 1.0f,
            startDate = startDate
        )

        assertEquals(900, plan.totalPlannedMinutes)
        assertTrue(plan.unscheduledItems.isEmpty())
        assertEquals(15, plan.scheduledItems.maxOf { it.dayOffset })
        assertEquals(15, plan.dailyWorkloads.size)
    }

    @Test
    fun testZeroDailyBufferReportsUnscheduledItemsAndWarningWithoutInventingSlots() {
        val backlogs = listOf(
            BacklogEntity(id = "bl_1", subjectId = "physics", chapterName = "Waves", topicTitle = "Doppler Effect", urgency = "HIGH", difficulty = "MODERATE", estimatedHoursToClear = 2.0f)
        )

        val plan = BacklogRecoveryManager.generateRecoveryPlan(
            backlogs = backlogs,
            dailyBufferHours = 0.0f
        )

        assertTrue(plan.scheduledItems.isEmpty())
        assertEquals(0, plan.totalPlannedMinutes)
        assertEquals(1, plan.unscheduledItems.size)
        assertEquals(120, plan.unscheduledItems[0].unscheduledMinutes)
        assertTrue(plan.unscheduledItems[0].reason.contains("0h"))
        assertNotNull(plan.warningMessage)
    }

    @Test
    fun testInsufficientCapacityReportsUnscheduledRemainderAndReasons() {
        val startDate = LocalDate.of(2026, 3, 10)
        val backlogs = listOf(
            BacklogEntity(id = "bl_huge", subjectId = "mathematics", chapterName = "Calculus", topicTitle = "Integration Mega Backlog", urgency = "HIGH", difficulty = "MODERATE", estimatedHoursToClear = 10.0f)
        )

        // 5 planning days * 1.0h/day = 5.0h capacity => 5.0h scheduled, 5.0h unscheduled
        val plan = BacklogRecoveryManager.generateRecoveryPlan(
            backlogs = backlogs,
            dailyBufferHours = 1.0f,
            startDate = startDate,
            maxPlanningDays = 5
        )

        assertEquals(300, plan.totalPlannedMinutes)
        assertEquals(300, plan.totalUnscheduledMinutes)
        assertEquals(1, plan.unscheduledItems.size)
        assertEquals("bl_huge", plan.unscheduledItems[0].backlogId)
        assertEquals(300, plan.unscheduledItems[0].unscheduledMinutes)
        assertTrue(plan.unscheduledItems[0].reason.contains("5-day"))
        assertNotNull(plan.warningMessage)
    }

    @Test
    fun testEmptyOrClearedBacklogsProduceEmptyRecoveryPlan() {
        val clearedOnly = listOf(
            BacklogEntity(id = "bl_done", subjectId = "biology", chapterName = "Genetics", topicTitle = "Mendel Laws", status = "CLEARED", estimatedHoursToClear = 3.0f, recoveredHours = 3.0f)
        )

        val emptyPlan = BacklogRecoveryManager.generateRecoveryPlan(emptyList(), dailyBufferHours = 1.5f)
        assertTrue(emptyPlan.scheduledItems.isEmpty())
        assertTrue(emptyPlan.unscheduledItems.isEmpty())
        assertEquals(0, emptyPlan.totalPlannedMinutes)
        assertNull(emptyPlan.warningMessage)

        val clearedPlan = BacklogRecoveryManager.generateRecoveryPlan(clearedOnly, dailyBufferHours = 1.5f)
        assertTrue(clearedPlan.scheduledItems.isEmpty())
        assertTrue(clearedPlan.unscheduledItems.isEmpty())
        assertEquals(0, clearedPlan.totalPlannedMinutes)
    }

    @Test
    fun testCommitPlanSetsBacklogReferenceIdUpdatesStatusAndPreservesExistingData() = runBlocking {
        val startDate = LocalDate.of(2026, 3, 10)
        val existingTask = TaskEntity(
            id = 99L,
            subjectId = "physics",
            title = "Existing Student Task",
            status = "COMPLETED",
            scheduledDate = "2026-03-10",
            scheduledStartTime = "08:00",
            estimatedMinutes = 45,
            actualMinutesSpent = 45
        )
        val backlogFull = BacklogEntity(
            id = "bl_full",
            subjectId = "chemistry",
            chapterName = "Aldehydes",
            topicTitle = "Aldol Condensation",
            urgency = "CRITICAL",
            difficulty = "MODERATE",
            estimatedHoursToClear = 2.0f,
            createdReason = "UNATTENDED_COACHING"
        )
        val backlogPartial = BacklogEntity(
            id = "bl_part",
            subjectId = "mathematics",
            chapterName = "Matrices",
            topicTitle = "Eigen & Adjoint",
            urgency = "HIGH",
            difficulty = "MODERATE",
            estimatedHoursToClear = 4.0f
        )

        val plan = BacklogRecoveryManager.generateRecoveryPlan(
            backlogs = listOf(backlogFull, backlogPartial),
            dailyBufferHours = 2.0f,
            startDate = startDate,
            maxPlanningDays = 2 // 4.0h max capacity => bl_full (2h) completes, bl_part (4h) only gets 2h
        )
        assertEquals(1, plan.unscheduledItems.size)
        assertEquals("bl_part", plan.unscheduledItems[0].backlogId)

        val store = FakeBacklogCommitStore(
            initialBacklogs = listOf(backlogFull, backlogPartial),
            initialTasks = listOf(existingTask)
        )
        val result = BacklogRecoveryManager.commitPlan(
            planItems = plan.scheduledItems,
            unscheduledBacklogIds = plan.unscheduledItems.map { it.backlogId }.toSet(),
            store = store
        )

        assertFalse(result.hasPartialFailure)
        assertEquals(4, result.createdTasksCount)
        assertEquals(1, result.scheduledBacklogsCount)
        assertEquals(1, result.partiallyConvertedBacklogsCount)

        // Original backlog fields preserved; status updated cleanly
        val savedFull = store.backlogsMap.getValue("bl_full")
        assertEquals("SCHEDULED", savedFull.status)
        assertEquals("2026-03-11", savedFull.scheduledRecoveryDate)
        assertEquals("UNATTENDED_COACHING", savedFull.createdReason)
        assertEquals(2.0f, savedFull.estimatedHoursToClear, 0.001f)

        val savedPart = store.backlogsMap.getValue("bl_part")
        assertEquals("PARTIALLY_RECOVERED", savedPart.status)
        assertEquals("2026-03-12", savedPart.scheduledRecoveryDate)

        // All newly created tasks reference their parent backlogId
        val createdTasks = store.tasksList.filter { it.id != 99L }
        assertEquals(4, createdTasks.size)
        assertTrue(createdTasks.all { it.isBacklog && !it.backlogReferenceId.isNullOrBlank() })

        // Pre-existing completed task untouched
        val preserved = store.tasksList.first { it.id == 99L }
        assertEquals("COMPLETED", preserved.status)
        assertEquals(45, preserved.actualMinutesSpent)
    }

    @Test
    fun testCommitPlanPreventsDuplicatesOnDoubleCommit() = runBlocking {
        val backlog = BacklogEntity(
            id = "bl_dup",
            subjectId = "physics",
            chapterName = "SHM",
            topicTitle = "Spring Block Systems",
            urgency = "HIGH",
            difficulty = "MODERATE",
            estimatedHoursToClear = 2.0f
        )
        val plan = BacklogRecoveryManager.generateRecoveryPlan(
            backlogs = listOf(backlog),
            dailyBufferHours = 1.0f,
            startDate = LocalDate.of(2026, 3, 10)
        )

        val store = FakeBacklogCommitStore(initialBacklogs = listOf(backlog))
        val first = BacklogRecoveryManager.commitPlan(plan.scheduledItems, emptySet(), store)
        val second = BacklogRecoveryManager.commitPlan(plan.scheduledItems, emptySet(), store)

        assertEquals(2, first.createdTasksCount)
        assertEquals(0, first.skippedDuplicatesCount)
        assertEquals(0, second.createdTasksCount)
        assertEquals(2, second.skippedDuplicatesCount)
        assertEquals(2, store.tasksList.size)
    }

    @Test
    fun testCommitPlanPartialFailureDoesNotMarkFailingBacklogAsScheduled() = runBlocking {
        val failingBacklog = BacklogEntity(
            id = "bl_fail",
            subjectId = "physics",
            chapterName = "Waves",
            topicTitle = "Organ Pipes",
            urgency = "CRITICAL",
            difficulty = "MODERATE",
            estimatedHoursToClear = 2.0f
        )
        val healthyBacklog = BacklogEntity(
            id = "bl_ok",
            subjectId = "chemistry",
            chapterName = "Solutions",
            topicTitle = "Raoult's Law",
            urgency = "MODERATE",
            difficulty = "MODERATE",
            estimatedHoursToClear = 1.0f
        )
        val planItems = listOf(
            BacklogPlanItem("bl_fail", 1, "2026-03-11", "physics", "Waves: Organ Pipes", 60, "06:00", "06:00 - Early Morning", "CRITICAL"),
            BacklogPlanItem("bl_fail", 2, "2026-03-12", "physics", "Waves: Organ Pipes", 60, "06:00", "06:00 - Early Morning", "CRITICAL"),
            BacklogPlanItem("bl_ok", 3, "2026-03-13", "chemistry", "Solutions: Raoult's Law", 60, "06:00", "06:00 - Early Morning", "MEDIUM")
        )

        // Fail ONLY the second chunk of bl_fail -> transaction rolls back ALL tasks & status for bl_fail,
        // while bl_ok commits atomically in its own isolated transaction.
        val store = FakeBacklogCommitStore(
            initialBacklogs = listOf(failingBacklog, healthyBacklog),
            failPredicate = { it.backlogReferenceId == "bl_fail" && it.scheduledDate == "2026-03-12" }
        )

        val result = BacklogRecoveryManager.commitPlan(planItems, emptySet(), store)

        assertTrue(result.hasPartialFailure)
        assertEquals(1, result.createdTasksCount) // only bl_ok committed
        assertEquals(2, result.failedItemsCount) // both items of failing backlog rolled back
        assertEquals("UNRESOLVED", store.backlogsMap.getValue("bl_fail").status)
        assertEquals(0, store.tasksList.count { it.backlogReferenceId == "bl_fail" })
        assertEquals("SCHEDULED", store.backlogsMap.getValue("bl_ok").status)
        assertEquals(1, store.tasksList.count { it.backlogReferenceId == "bl_ok" })

        // Retrying the exact same plan once transient DB issue clears creates bl_fail cleanly without duplicating bl_ok
        store.failPredicate = { false }
        val retryResult = BacklogRecoveryManager.commitPlan(planItems, emptySet(), store)
        assertFalse(retryResult.hasPartialFailure)
        assertEquals(2, retryResult.createdTasksCount)
        assertEquals(1, retryResult.skippedDuplicatesCount)
        assertEquals("SCHEDULED", store.backlogsMap.getValue("bl_fail").status)
        assertEquals("SCHEDULED", store.backlogsMap.getValue("bl_ok").status)
        assertEquals(3, store.tasksList.size)
    }

    @Test
    fun testRegeneratingPlanExcludesAlreadyPendingScheduledBacklogsButReschedulesMissedSlots() {
        val startDate = LocalDate.of(2026, 3, 10)
        val scheduledBacklog = BacklogEntity(
            id = "bl_sched",
            subjectId = "physics",
            chapterName = "Kinematics",
            topicTitle = "Projectile Motion",
            urgency = "HIGH",
            difficulty = "MODERATE",
            estimatedHoursToClear = 2.0f,
            status = "SCHEDULED"
        )
        val unresolvedBacklog = BacklogEntity(
            id = "bl_new",
            subjectId = "chemistry",
            chapterName = "Thermodynamics",
            topicTitle = "Entropy",
            urgency = "HIGH",
            difficulty = "MODERATE",
            estimatedHoursToClear = 1.0f,
            status = "UNRESOLVED"
        )
        val tasks = listOf(
            TaskEntity(id = 1L, subjectId = "physics", title = "Recovery 1", scheduledDate = "2026-03-11", scheduledStartTime = "06:00", estimatedMinutes = 60, status = "PENDING", isBacklog = true, backlogReferenceId = "bl_sched"),
            TaskEntity(id = 2L, subjectId = "physics", title = "Recovery 2", scheduledDate = "2026-03-12", scheduledStartTime = "06:00", estimatedMinutes = 60, status = "MISSED", isBacklog = true, backlogReferenceId = "bl_sched")
        )

        // bl_sched has 120m total, 60m PENDING, 60m MISSED -> 60m needs rescheduling; bl_new needs 60m
        val plan = BacklogRecoveryManager.generateRecoveryPlan(
            backlogs = listOf(scheduledBacklog, unresolvedBacklog),
            dailyBufferHours = 2.0f,
            productiveTimeSlotsCsv = "EARLY_MORNING",
            existingTasks = tasks,
            startDate = startDate
        )

        assertEquals(120, plan.totalPlannedMinutes)
        assertEquals(2, plan.scheduledItems.size)
        // Avoids occupied 06:00 on 2026-03-11 (which is PENDING), schedules around it cleanly
        assertFalse(plan.scheduledItems.any { it.dateString == "2026-03-11" && it.startTime == "06:00" })
    }

    @Test
    fun testCompletingSingleRecoveredTaskUpdatesRecoveredHoursUsingActualDuration() {
        val scheduledBacklog = BacklogEntity(
            id = "bl_comp_1",
            subjectId = "physics",
            chapterName = "Rotational Motion",
            topicTitle = "Rolling Dynamics",
            urgency = "CRITICAL",
            difficulty = "HARD",
            estimatedHoursToClear = 3.0f,
            recoveredHours = 0f,
            status = "SCHEDULED"
        )

        // Task with actualMinutesSpent > 0 (e.g. Pomodoro 45m) must use actual 45m (0.75h), NOT estimated 60m
        val pomodoroTask = TaskEntity(
            id = 10L,
            subjectId = "physics",
            title = "Backlog Recovery: Rolling Dynamics",
            status = "PENDING",
            scheduledDate = "2026-03-11",
            scheduledStartTime = "06:00",
            estimatedMinutes = 60,
            actualMinutesSpent = 45,
            isBacklog = true,
            backlogReferenceId = "bl_comp_1"
        )
        val afterFirst = BacklogRecoveryManager.applyTaskCompletionToBacklog(
            backlog = scheduledBacklog,
            task = pomodoroTask,
            markingCompleted = true,
            remainingActiveTasksCount = 2
        )
        assertEquals(0.75f, afterFirst.recoveredHours, 0.001f)
        assertEquals("PARTIALLY_RECOVERED", afterFirst.status)

        // Task with actualMinutesSpent == 0 must fall back to estimatedMinutes (60m = 1.0h)
        val estimatedOnlyTask = TaskEntity(
            id = 11L,
            subjectId = "physics",
            title = "Backlog Recovery: Rolling Dynamics",
            status = "PENDING",
            scheduledDate = "2026-03-12",
            scheduledStartTime = "06:00",
            estimatedMinutes = 60,
            actualMinutesSpent = 0,
            isBacklog = true,
            backlogReferenceId = "bl_comp_1"
        )
        val afterSecond = BacklogRecoveryManager.applyTaskCompletionToBacklog(
            backlog = afterFirst,
            task = estimatedOnlyTask,
            markingCompleted = true,
            remainingActiveTasksCount = 1
        )
        assertEquals(1.75f, afterSecond.recoveredHours, 0.001f)
        assertEquals("PARTIALLY_RECOVERED", afterSecond.status)
    }

    @Test
    fun testCompletingMultipleRecoveryTasksPreventsDoubleCountingAndClearsBacklog() {
        var backlog = BacklogEntity(
            id = "bl_multi_clear",
            subjectId = "chemistry",
            chapterName = "Aldehydes",
            topicTitle = "Cannizzaro & Aldol",
            urgency = "HIGH",
            difficulty = "MODERATE",
            estimatedHoursToClear = 2.0f,
            recoveredHours = 0f,
            status = "SCHEDULED"
        )
        val task1 = TaskEntity(
            id = 21L,
            subjectId = "chemistry",
            title = "Session 1",
            status = "PENDING",
            scheduledDate = "2026-03-11",
            scheduledStartTime = "06:00",
            estimatedMinutes = 60,
            actualMinutesSpent = 60,
            isBacklog = true,
            backlogReferenceId = backlog.id
        )
        val task2 = TaskEntity(
            id = 22L,
            subjectId = "chemistry",
            title = "Session 2",
            status = "PENDING",
            scheduledDate = "2026-03-12",
            scheduledStartTime = "06:00",
            estimatedMinutes = 60,
            actualMinutesSpent = 0,
            isBacklog = true,
            backlogReferenceId = backlog.id
        )

        // Complete task1 -> 1.0h recovered, PARTIALLY_RECOVERED
        backlog = BacklogRecoveryManager.applyTaskCompletionToBacklog(backlog, task1, markingCompleted = true, remainingActiveTasksCount = 1)
        assertEquals(1.0f, backlog.recoveredHours, 0.001f)
        assertEquals("PARTIALLY_RECOVERED", backlog.status)

        // Toggle task1 back to PENDING then re-complete -> no double counting (still 1.0h)
        backlog = BacklogRecoveryManager.applyTaskCompletionToBacklog(backlog, task1.copy(status = "COMPLETED"), markingCompleted = false, remainingActiveTasksCount = 2)
        assertEquals(0.0f, backlog.recoveredHours, 0.001f)
        assertEquals("SCHEDULED", backlog.status)

        backlog = BacklogRecoveryManager.applyTaskCompletionToBacklog(backlog, task1, markingCompleted = true, remainingActiveTasksCount = 1)
        assertEquals(1.0f, backlog.recoveredHours, 0.001f)

        // Analytics study log check: 1 log for task1 = 60m (no double counting with task.actualMinutesSpent)
        val logs = listOf(StudyLogEntity(id = 1L, taskId = 21L, subjectId = "chemistry", sessionMinutes = 60, sessionDate = "2026-03-11"))
        assertEquals(60, StudyStatsCalculator.calculateTotalStudyMinutes(listOf(task1.copy(status = "COMPLETED")), logs))

        // Complete task2 -> 2.0h recovered -> status automatically becomes CLEARED
        backlog = BacklogRecoveryManager.applyTaskCompletionToBacklog(backlog, task2, markingCompleted = true, remainingActiveTasksCount = 0)
        assertEquals(2.0f, backlog.recoveredHours, 0.001f)
        assertEquals("CLEARED", backlog.status)
    }

    @Test
    fun testCompletedRecoveryWorkIsNeverScheduledAgainOnRegeneration() {
        val startDate = LocalDate.of(2026, 3, 10)
        val backlogBefore = BacklogEntity(
            id = "bl_no_repeat",
            subjectId = "physics",
            chapterName = "Optics",
            topicTitle = "Wave Optics YDSE",
            urgency = "HIGH",
            difficulty = "MODERATE",
            estimatedHoursToClear = 2.0f,
            recoveredHours = 0f,
            status = "SCHEDULED"
        )
        val completedTask = TaskEntity(
            id = 31L,
            subjectId = "physics",
            title = "Session 1",
            status = "COMPLETED",
            scheduledDate = "2026-03-11",
            scheduledStartTime = "06:00",
            estimatedMinutes = 60,
            actualMinutesSpent = 60,
            isBacklog = true,
            backlogReferenceId = backlogBefore.id
        )
        val remainingPendingTask = TaskEntity(
            id = 32L,
            subjectId = "physics",
            title = "Session 2",
            status = "PENDING",
            scheduledDate = "2026-03-12",
            scheduledStartTime = "06:00",
            estimatedMinutes = 60,
            isBacklog = true,
            backlogReferenceId = backlogBefore.id
        )

        // Case A: Task 1 completed, Task 2 still PENDING -> 0m unscheduled, nothing re-scheduled
        val partialBacklog = BacklogRecoveryManager.applyTaskCompletionToBacklog(
            backlog = backlogBefore,
            task = completedTask,
            markingCompleted = true,
            remainingActiveTasksCount = 1
        )
        val planWithPending = BacklogRecoveryManager.generateRecoveryPlan(
            backlogs = listOf(partialBacklog),
            dailyBufferHours = 1.5f,
            existingTasks = listOf(completedTask, remainingPendingTask),
            startDate = startDate
        )
        assertTrue("Completed + pending work covering all hours must not schedule duplicates", planWithPending.scheduledItems.isEmpty())

        // Case B: Task 2 also completed -> backlog CLEARED -> 0m scheduled forever
        val clearedBacklog = BacklogRecoveryManager.applyTaskCompletionToBacklog(
            backlog = partialBacklog,
            task = remainingPendingTask,
            markingCompleted = true,
            remainingActiveTasksCount = 0
        )
        assertEquals("CLEARED", clearedBacklog.status)
        val planAfterCleared = BacklogRecoveryManager.generateRecoveryPlan(
            backlogs = listOf(clearedBacklog),
            dailyBufferHours = 1.5f,
            existingTasks = listOf(completedTask, remainingPendingTask.copy(status = "COMPLETED")),
            startDate = startDate
        )
        assertTrue(planAfterCleared.scheduledItems.isEmpty())
        assertTrue(planAfterCleared.unscheduledItems.isEmpty())
    }

    @Test
    fun testSixtyDayPlanningHorizonPreservesUnscheduledMinutesAndIdentifiesLimitInWarning() {
        val startDate = LocalDate.of(2026, 3, 10)
        // 70 hours of backlog at 1.0h/day exceeds DEFAULT_MAX_PLANNING_DAYS (60 days = 60h capacity)
        val hugeBacklog = BacklogEntity(
            id = "bl_70h",
            subjectId = "mathematics",
            chapterName = "Full Calculus & Algebra",
            topicTitle = "Complete Backlog Catch-up",
            urgency = "CRITICAL",
            difficulty = "MODERATE",
            estimatedHoursToClear = 70.0f
        )

        val plan = BacklogRecoveryManager.generateRecoveryPlan(
            backlogs = listOf(hugeBacklog),
            dailyBufferHours = 1.0f,
            startDate = startDate
        )

        assertEquals(BacklogRecoveryManager.DEFAULT_MAX_PLANNING_DAYS, 60)
        assertEquals(60 * 60, plan.totalPlannedMinutes) // 3600m fitted in 60 days
        assertEquals(10 * 60, plan.totalUnscheduledMinutes) // 600m preserved as unscheduled
        assertEquals(1, plan.unscheduledItems.size)
        assertEquals("bl_70h", plan.unscheduledItems[0].backlogId)
        assertEquals(600, plan.unscheduledItems[0].unscheduledMinutes)
        assertTrue(plan.unscheduledItems[0].reason.contains("60-day"))
        assertTrue(plan.warningMessage?.contains("60-day planning horizon") == true)
    }

    private class FakeStudyTaskSyncStore(
        initialTasks: List<TaskEntity> = emptyList(),
        initialBacklogs: List<BacklogEntity> = emptyList(),
        initialLogs: List<StudyLogEntity> = emptyList(),
        initialProfile: UserProfileEntity? = UserProfileEntity(id = 1L, lastActiveDate = "2026-03-10")
    ) : StudyTaskSyncStore {
        val tasksMap = initialTasks.associateBy { it.id }.toMutableMap()
        val backlogsMap = initialBacklogs.associateBy { it.id }.toMutableMap()
        val logsList = initialLogs.toMutableList()
        var currentProfile: UserProfileEntity? = initialProfile
        private var nextLogId = (initialLogs.maxOfOrNull { it.id } ?: 0L) + 1L

        override suspend fun <T> withTransaction(block: suspend () -> T): T {
            val tasksSnap = tasksMap.toMap()
            val backlogsSnap = backlogsMap.toMap()
            val logsSnap = logsList.toList()
            val profileSnap = currentProfile
            val logIdSnap = nextLogId
            return try {
                block()
            } catch (t: Throwable) {
                tasksMap.clear(); tasksMap.putAll(tasksSnap)
                backlogsMap.clear(); backlogsMap.putAll(backlogsSnap)
                logsList.clear(); logsList.addAll(logsSnap)
                currentProfile = profileSnap
                nextLogId = logIdSnap
                throw t
            }
        }

        override suspend fun getTaskById(taskId: Long): TaskEntity? = tasksMap[taskId]

        override suspend fun updateTask(task: TaskEntity) {
            tasksMap[task.id] = task
        }

        override suspend fun deleteTask(task: TaskEntity) {
            tasksMap.remove(task.id)
        }

        override suspend fun getLogsForTask(taskId: Long): List<StudyLogEntity> =
            logsList.filter { it.taskId == taskId }

        override suspend fun getAllLogs(): List<StudyLogEntity> = logsList.toList()

        override suspend fun insertLog(log: StudyLogEntity) {
            val id = if (log.id == 0L) nextLogId++ else log.id
            logsList.add(log.copy(id = id))
        }

        override suspend fun detachLogsFromTask(taskId: Long) {
            for (i in logsList.indices) {
                if (logsList[i].taskId == taskId) {
                    logsList[i] = logsList[i].copy(taskId = null)
                }
            }
        }

        override suspend fun deleteLogById(logId: Long) {
            if (logId > 0L) {
                logsList.removeAll { it.id == logId }
            }
        }

        override suspend fun getProfile(): UserProfileEntity? = currentProfile

        override suspend fun saveProfile(profile: UserProfileEntity) {
            currentProfile = profile
        }

        override suspend fun getBacklogById(backlogId: String): BacklogEntity? = backlogsMap[backlogId]

        override suspend fun getTasksForBacklog(backlogId: String): List<TaskEntity> =
            tasksMap.values.filter { it.backlogReferenceId == backlogId }

        override suspend fun updateBacklog(backlog: BacklogEntity) {
            backlogsMap[backlog.id] = backlog
        }

        override suspend fun deleteBacklog(backlog: BacklogEntity) {
            backlogsMap.remove(backlog.id)
        }
    }

    @Test
    fun testCompletedBacklogTaskAdditionalPomodoroAddsFiftyMinutesTotalAndClearsBacklog() = runBlocking {
        val today = LocalDate.of(2026, 3, 10)
        // Backlog requires 50 minutes (50/60f hours) so two 25m sessions clear it completely
        val backlog = BacklogEntity(
            id = "bl_pom_clear",
            subjectId = "physics",
            chapterName = "Kinematics",
            topicTitle = "Graphs & Relative Motion",
            urgency = "HIGH",
            difficulty = "MODERATE",
            estimatedHoursToClear = 50f / 60f,
            recoveredHours = 0f,
            status = "SCHEDULED"
        )
        val task = TaskEntity(
            id = 101L,
            subjectId = "physics",
            title = "Backlog Recovery: Kinematics",
            status = "PENDING",
            scheduledDate = today.toString(),
            scheduledStartTime = "06:00",
            estimatedMinutes = 25,
            actualMinutesSpent = 0,
            isBacklog = true,
            backlogReferenceId = backlog.id
        )
        val store = FakeStudyTaskSyncStore(
            initialTasks = listOf(task),
            initialBacklogs = listOf(backlog)
        )

        // Step 1: Complete the backlog task with 25 minutes
        BacklogRecoveryManager.toggleTaskCompletion(store, task.id, today)

        val afterCompleteBacklog = store.backlogsMap.getValue(backlog.id)
        assertEquals(25f / 60f, afterCompleteBacklog.recoveredHours, 0.001f)
        assertEquals("PARTIALLY_RECOVERED", afterCompleteBacklog.status)
        assertEquals(1, store.logsList.size)
        assertEquals(25, store.logsList[0].sessionMinutes)

        // Step 2: Record another 25-minute Pomodoro session against the already-COMPLETED task
        BacklogRecoveryManager.recordStudySession(store, task.id, "physics", 25, today)

        val afterPomodoroTask = store.tasksMap.getValue(task.id)
        val afterPomodoroBacklog = store.backlogsMap.getValue(backlog.id)

        // Must be 50 minutes (not 25m and not 75m), study logs contain both 25m sessions once, and backlog is CLEARED
        assertEquals("COMPLETED", afterPomodoroTask.status)
        assertEquals(25, afterPomodoroTask.actualMinutesSpent)
        assertEquals(50f / 60f, afterPomodoroBacklog.recoveredHours, 0.001f)
        assertEquals("CLEARED", afterPomodoroBacklog.status)
        assertEquals(2, store.logsList.size)
        assertEquals(listOf(25, 25), store.logsList.map { it.sessionMinutes })
        assertEquals(50, StudyStatsCalculator.calculateTotalStudyMinutes(listOf(afterPomodoroTask), store.logsList))
    }

    @Test
    fun testCompletedBacklogTaskUncompletionAndRecompletionDoNotDoubleCountAdditionalPomodoro() = runBlocking {
        val today = LocalDate.of(2026, 3, 10)
        // Part A: Pomodoro 25m -> Complete (25m) -> Additional Pomodoro 25m (50m total) -> Uncomplete -> Recomplete
        val backlogA = BacklogEntity(
            id = "bl_roundtrip_a",
            subjectId = "chemistry",
            chapterName = "Equilibrium",
            topicTitle = "Ionic pH Curves",
            estimatedHoursToClear = 2.0f, // 120m
            recoveredHours = 0f,
            status = "SCHEDULED"
        )
        val taskA = TaskEntity(
            id = 201L,
            subjectId = "chemistry",
            title = "Backlog Recovery: Equilibrium",
            status = "PENDING",
            scheduledDate = today.toString(),
            scheduledStartTime = "06:00",
            estimatedMinutes = 25,
            actualMinutesSpent = 0,
            isBacklog = true,
            backlogReferenceId = backlogA.id
        )
        val storeA = FakeStudyTaskSyncStore(
            initialTasks = listOf(taskA),
            initialBacklogs = listOf(backlogA)
        )

        // 1. First 25m Pomodoro before completion -> actualMinutesSpent = 25, 1 study log
        BacklogRecoveryManager.recordStudySession(storeA, taskA.id, "chemistry", 25, today)
        assertEquals(0f, storeA.backlogsMap.getValue(backlogA.id).recoveredHours, 0.001f)

        // 2. Complete task -> 25m credited to backlog, still 1 study log
        BacklogRecoveryManager.toggleTaskCompletion(storeA, taskA.id, today)
        assertEquals(25f / 60f, storeA.backlogsMap.getValue(backlogA.id).recoveredHours, 0.001f)
        assertEquals(1, storeA.logsList.size)

        // 3. Second 25m Pomodoro while COMPLETED -> ONLY +25m added (total 50m, NOT +50m = 75m!)
        BacklogRecoveryManager.recordStudySession(storeA, taskA.id, "chemistry", 25, today)
        assertEquals(50, storeA.tasksMap.getValue(taskA.id).actualMinutesSpent)
        assertEquals(50f / 60f, storeA.backlogsMap.getValue(backlogA.id).recoveredHours, 0.001f)
        assertEquals("PARTIALLY_RECOVERED", storeA.backlogsMap.getValue(backlogA.id).status)
        assertEquals(listOf(25, 25), storeA.logsList.map { it.sessionMinutes })

        // 4. Uncomplete then re-complete -> both study logs preserved, recoveredHours stays 50m (never 75m or 100m!)
        BacklogRecoveryManager.toggleTaskCompletion(storeA, taskA.id, today)
        assertEquals("PENDING", storeA.tasksMap.getValue(taskA.id).status)
        assertEquals(0f, storeA.backlogsMap.getValue(backlogA.id).recoveredHours, 0.001f)
        assertEquals(2, storeA.logsList.size)

        BacklogRecoveryManager.toggleTaskCompletion(storeA, taskA.id, today)
        assertEquals("COMPLETED", storeA.tasksMap.getValue(taskA.id).status)
        assertEquals(50f / 60f, storeA.backlogsMap.getValue(backlogA.id).recoveredHours, 0.001f)
        assertEquals(2, storeA.logsList.size)
        assertEquals(50, StudyStatsCalculator.calculateTotalStudyMinutes(listOf(storeA.tasksMap.getValue(taskA.id)), storeA.logsList))

        // Part B: Completed directly at 25m (no prior Pomodoro) -> 25m Pomodoro while COMPLETED -> Uncomplete -> Recomplete
        val backlogB = backlogA.copy(id = "bl_roundtrip_b")
        val taskB = taskA.copy(id = 202L, backlogReferenceId = backlogB.id)
        val storeB = FakeStudyTaskSyncStore(
            initialTasks = listOf(taskB),
            initialBacklogs = listOf(backlogB)
        )
        BacklogRecoveryManager.toggleTaskCompletion(storeB, taskB.id, today)
        BacklogRecoveryManager.recordStudySession(storeB, taskB.id, "chemistry", 25, today)
        assertEquals(50f / 60f, storeB.backlogsMap.getValue(backlogB.id).recoveredHours, 0.001f)

        BacklogRecoveryManager.toggleTaskCompletion(storeB, taskB.id, today)
        assertEquals(0f, storeB.backlogsMap.getValue(backlogB.id).recoveredHours, 0.001f)
        assertEquals(listOf(25), storeB.logsList.map { it.sessionMinutes })

        BacklogRecoveryManager.toggleTaskCompletion(storeB, taskB.id, today)
        assertEquals(25f / 60f, storeB.backlogsMap.getValue(backlogB.id).recoveredHours, 0.001f)
        assertEquals(listOf(25), storeB.logsList.map { it.sessionMinutes })
    }

    @Test
    fun testOrdinaryNonBacklogTaskPomodoroAfterCompletionDoesNotTouchBacklogs() = runBlocking {
        val today = LocalDate.of(2026, 3, 10)
        val existingBacklog = BacklogEntity(
            id = "bl_unrelated",
            subjectId = "physics",
            chapterName = "Waves",
            topicTitle = "Beats",
            estimatedHoursToClear = 2.0f,
            recoveredHours = 0.5f,
            status = "PARTIALLY_RECOVERED"
        )
        val normalTask = TaskEntity(
            id = 301L,
            subjectId = "mathematics",
            title = "Regular Definite Integral Drill",
            status = "PENDING",
            scheduledDate = today.toString(),
            scheduledStartTime = "09:00",
            estimatedMinutes = 25,
            actualMinutesSpent = 0,
            isBacklog = false,
            backlogReferenceId = null
        )
        val store = FakeStudyTaskSyncStore(
            initialTasks = listOf(normalTask),
            initialBacklogs = listOf(existingBacklog)
        )

        BacklogRecoveryManager.toggleTaskCompletion(store, normalTask.id, today)
        BacklogRecoveryManager.recordStudySession(store, normalTask.id, "mathematics", 25, today)

        val updatedTask = store.tasksMap.getValue(normalTask.id)
        val unchangedBacklog = store.backlogsMap.getValue(existingBacklog.id)

        assertEquals("COMPLETED", updatedTask.status)
        assertEquals(25, updatedTask.actualMinutesSpent)
        assertEquals(listOf(25, 25), store.logsList.map { it.sessionMinutes })
        assertEquals(0.5f, unchangedBacklog.recoveredHours, 0.001f)
        assertEquals("PARTIALLY_RECOVERED", unchangedBacklog.status)
    }

    @Test
    fun testDashboardCrossDayStudyMinutesDoNotDoubleCountPriorDayLogs() {
        val yesterday = "2026-03-09"
        val today = "2026-03-10"

        val taskCompletedTodayWithYesterdayPomodoro = TaskEntity(
            id = 401L,
            subjectId = "physics",
            title = "Cross-Day Rotational Task",
            status = "COMPLETED",
            scheduledDate = today,
            scheduledStartTime = "08:00",
            estimatedMinutes = 60,
            actualMinutesSpent = 25
        )
        val taskWithYesterdayAndTodayPomodoros = TaskEntity(
            id = 402L,
            subjectId = "chemistry",
            title = "Cross-Day Organic Task",
            status = "COMPLETED",
            scheduledDate = today,
            scheduledStartTime = "10:00",
            estimatedMinutes = 60,
            actualMinutesSpent = 55
        )
        val legacyTodayCompletedTaskWithoutAnyLog = TaskEntity(
            id = 403L,
            subjectId = "mathematics",
            title = "Legacy Completed Today",
            status = "COMPLETED",
            scheduledDate = today,
            scheduledStartTime = "15:00",
            estimatedMinutes = 40,
            actualMinutesSpent = 0
        )

        val allTasks = listOf(
            taskCompletedTodayWithYesterdayPomodoro,
            taskWithYesterdayAndTodayPomodoros,
            legacyTodayCompletedTaskWithoutAnyLog
        )
        val yesterdayLogs = listOf(
            StudyLogEntity(id = 1L, taskId = 401L, subjectId = "physics", sessionMinutes = 25, sessionDate = yesterday),
            StudyLogEntity(id = 2L, taskId = 402L, subjectId = "chemistry", sessionMinutes = 25, sessionDate = yesterday)
        )
        val todayLogs = listOf(
            StudyLogEntity(id = 3L, taskId = 402L, subjectId = "chemistry", sessionMinutes = 30, sessionDate = today)
        )
        val allLogs = yesterdayLogs + todayLogs
        val allLoggedTaskIds = allLogs.mapNotNull { it.taskId }.toHashSet()

        // Today's Dashboard: 30m (today's Pomodoro on task 402) + 40m (legacy fallback on unlogged task 403) = 70m.
        // Task 401's 25m from yesterday MUST NOT be re-counted via fallback today.
        val dashboardMinutes = StudyStatsCalculator.calculateTotalStudyMinutes(
            tasks = allTasks,
            studyLogs = todayLogs,
            allLoggedTaskIds = allLoggedTaskIds
        )
        assertEquals(70, dashboardMinutes)

        // Overall Analytics: 25 + 25 + 30 (logs) + 40 (legacy unlogged task 403) = 120m.
        val analyticsMinutes = StudyStatsCalculator.calculateTotalStudyMinutes(allTasks, allLogs)
        assertEquals(120, analyticsMinutes)
    }

    @Test
    fun testDefaultSubjectsMatchActualDefaultChaptersPerSubject() {
        val defaultChapters = SyllabusData.getDefaultChapters()
        val defaultSubjects = SyllabusData.getDefaultSubjects(defaultChapters)

        val expectedTotals = mapOf(
            "physics" to (9 to 3),
            "chemistry" to (6 to 2),
            "mathematics" to (5 to 2),
            "biology" to (2 to 1)
        )

        assertEquals(4, defaultSubjects.size)
        defaultSubjects.forEach { subject ->
            val (expectedTotal, expectedMastered) = expectedTotals.getValue(subject.id)
            assertEquals("Total chapters mismatch for ${subject.id}", expectedTotal, subject.totalChapters)
            assertEquals("Mastered chapters mismatch for ${subject.id}", expectedMastered, subject.completedChapters)
        }
    }

    @Test
    fun testSameDayPendingAndInProgressBacklogTasksPreventDuplicateReplanning() {
        val today = LocalDate.of(2026, 3, 10)
        val backlog = BacklogEntity(
            id = "bl_same_day",
            subjectId = "physics",
            chapterName = "Optics",
            topicTitle = "Interference & Diffraction",
            urgency = "HIGH",
            difficulty = "MODERATE",
            estimatedHoursToClear = 2.0f, // 120m
            recoveredHours = 0f,
            status = "SCHEDULED"
        )
        val todayPending = TaskEntity(
            id = 501L,
            subjectId = "physics",
            title = "Backlog Recovery: Today Pending",
            status = "PENDING",
            scheduledDate = today.toString(),
            scheduledStartTime = "06:00",
            estimatedMinutes = 60,
            isBacklog = true,
            backlogReferenceId = backlog.id
        )
        val todayInProgress = TaskEntity(
            id = 502L,
            subjectId = "physics",
            title = "Backlog Recovery: Today In Progress",
            status = "IN_PROGRESS",
            scheduledDate = today.toString(),
            scheduledStartTime = "18:00",
            estimatedMinutes = 30,
            isBacklog = true,
            backlogReferenceId = backlog.id
        )

        val plan = BacklogRecoveryManager.generateRecoveryPlan(
            backlogs = listOf(backlog),
            dailyBufferHours = 2.0f,
            productiveTimeSlotsCsv = "EARLY_MORNING",
            existingTasks = listOf(todayPending, todayInProgress),
            startDate = today
        )

        // 120m total - (60m pending today + 30m in_progress today) = only 30m remaining to schedule tomorrow
        assertEquals(30, plan.totalPlannedMinutes)
        assertEquals(1, plan.scheduledItems.size)
        assertEquals("2026-03-11", plan.scheduledItems[0].dateString)
    }

    @Test
    fun testSafeTaskDeletionPreservesHistoricalStudyLogsAndReconcilesBacklogStatus() = runBlocking {
        val scheduledBacklog = BacklogEntity(
            id = "bl_delete_sync",
            subjectId = "mathematics",
            chapterName = "Vectors",
            topicTitle = "Skew Lines",
            estimatedHoursToClear = 2.0f,
            recoveredHours = 0f,
            status = "SCHEDULED",
            scheduledRecoveryDate = "2026-03-11"
        )
        val taskDay1 = TaskEntity(
            id = 601L,
            subjectId = "mathematics",
            title = "Recovery Day 1",
            status = "PENDING",
            scheduledDate = "2026-03-11",
            scheduledStartTime = "06:00",
            estimatedMinutes = 60,
            isBacklog = true,
            backlogReferenceId = scheduledBacklog.id
        )
        val taskDay2 = TaskEntity(
            id = 602L,
            subjectId = "mathematics",
            title = "Recovery Day 2",
            status = "IN_PROGRESS",
            scheduledDate = "2026-03-13",
            scheduledStartTime = "06:00",
            estimatedMinutes = 60,
            isBacklog = true,
            backlogReferenceId = scheduledBacklog.id
        )
        val historicalLog = StudyLogEntity(
            id = 901L,
            taskId = 602L,
            subjectId = "mathematics",
            sessionMinutes = 25,
            sessionDate = "2026-03-10"
        )
        val store = FakeStudyTaskSyncStore(
            initialTasks = listOf(taskDay1, taskDay2),
            initialBacklogs = listOf(scheduledBacklog),
            initialLogs = listOf(historicalLog)
        )

        // Delete Day 1 task -> backlog stays SCHEDULED and shifts scheduledRecoveryDate to Day 2
        BacklogRecoveryManager.deleteTaskSafely(store, taskDay1.id)
        val afterFirstDelete = store.backlogsMap.getValue(scheduledBacklog.id)
        assertEquals("SCHEDULED", afterFirstDelete.status)
        assertEquals("2026-03-13", afterFirstDelete.scheduledRecoveryDate)

        // Delete Day 2 task -> no active tasks left -> reverts to UNRESOLVED, scheduledRecoveryDate = null,
        // and historical StudyLogEntity is preserved with taskId = null!
        BacklogRecoveryManager.deleteTaskSafely(store, taskDay2.id)
        val afterSecondDelete = store.backlogsMap.getValue(scheduledBacklog.id)
        assertEquals("UNRESOLVED", afterSecondDelete.status)
        assertNull(afterSecondDelete.scheduledRecoveryDate)
        assertEquals(1, store.logsList.size)
        assertNull(store.logsList[0].taskId)
        assertEquals(25, store.logsList[0].sessionMinutes)
        assertEquals("2026-03-10", store.logsList[0].sessionDate)
    }

    @Test
    fun testOverduePendingZeroStudyBacklogTaskReconcilesToMissedOnlyOnCommitWithoutDuplicateWork() = runBlocking {
        val today = LocalDate.of(2026, 3, 10)
        val backlog = BacklogEntity(
            id = "bl_overdue_pending",
            subjectId = "physics",
            chapterName = "Rotational Motion",
            topicTitle = "Torque",
            estimatedHoursToClear = 1.0f, // 60m
            recoveredHours = 0f,
            status = "SCHEDULED",
            scheduledRecoveryDate = "2026-03-09"
        )
        val overdueTask = TaskEntity(
            id = 701L,
            subjectId = "physics",
            title = "Backlog Recovery: Rotational Motion: Torque",
            status = "PENDING",
            scheduledDate = "2026-03-09",
            scheduledStartTime = "06:00",
            estimatedMinutes = 60,
            actualMinutesSpent = 0,
            isBacklog = true,
            backlogReferenceId = backlog.id
        )

        val plan = BacklogRecoveryManager.generateRecoveryPlan(
            backlogs = listOf(backlog),
            dailyBufferHours = 1.5f,
            productiveTimeSlotsCsv = "EARLY_MORNING",
            existingTasks = listOf(overdueTask),
            startDate = today
        )

        // Preview generates 60m replacement and queues overdue task for MISSED reconciliation without mutating yet
        assertEquals(1, plan.scheduledItems.size)
        assertNull(plan.scheduledItems[0].rescheduleTaskId)
        assertEquals(60, plan.totalPlannedMinutes)
        assertEquals(listOf(701L), plan.missedTaskIdsByBacklog[backlog.id])

        val store = FakeBacklogCommitStore(
            initialBacklogs = listOf(backlog),
            initialTasks = listOf(overdueTask)
        )
        val commitResult = BacklogRecoveryManager.commitPlan(
            planItems = plan.scheduledItems,
            unscheduledBacklogIds = emptySet(),
            store = store,
            missedTaskIdsByBacklog = plan.missedTaskIdsByBacklog,
            referenceDate = today
        )

        assertFalse(commitResult.hasPartialFailure)
        assertEquals(1, commitResult.createdTasksCount)
        assertEquals(1, commitResult.reconciledMissedTasksCount)

        val oldTaskAfterCommit = store.tasksList.first { it.id == 701L }
        val newTasksAfterCommit = store.tasksList.filter { it.id != 701L }
        assertEquals("MISSED", oldTaskAfterCommit.status)
        assertEquals(1, newTasksAfterCommit.size)
        assertEquals("2026-03-11", newTasksAfterCommit[0].scheduledDate)
        assertEquals(60, newTasksAfterCommit[0].estimatedMinutes)
        assertEquals("2026-03-11", store.backlogsMap.getValue(backlog.id).scheduledRecoveryDate)

        // Replanning after commit finds zero remaining unscheduled work (no duplicate task)
        val secondPlan = BacklogRecoveryManager.generateRecoveryPlan(
            backlogs = listOf(store.backlogsMap.getValue(backlog.id)),
            dailyBufferHours = 1.5f,
            productiveTimeSlotsCsv = "EARLY_MORNING",
            existingTasks = store.tasksList,
            startDate = today
        )
        assertTrue(secondPlan.scheduledItems.isEmpty())
        assertTrue(secondPlan.missedTaskIdsByBacklog.isEmpty())
    }

    @Test
    fun testOverduePartialAndInProgressTasksRescheduleInPlacePreservingProgressAndPreventingDoubleCount() = runBlocking {
        val today = LocalDate.of(2026, 3, 10)
        val backlog = BacklogEntity(
            id = "bl_overdue_partial",
            subjectId = "chemistry",
            chapterName = "Thermodynamics",
            topicTitle = "Entropy",
            estimatedHoursToClear = 2.0f, // 120m total
            recoveredHours = 0f,
            status = "SCHEDULED",
            scheduledRecoveryDate = "2026-03-09"
        )
        val overdueInProgressTask = TaskEntity(
            id = 801L,
            subjectId = "chemistry",
            title = "Backlog Recovery: Thermodynamics: Entropy",
            status = "IN_PROGRESS",
            scheduledDate = "2026-03-09",
            scheduledStartTime = "06:00",
            estimatedMinutes = 60,
            actualMinutesSpent = 25,
            isBacklog = true,
            backlogReferenceId = backlog.id
        )
        val partialLog = StudyLogEntity(
            id = 950L,
            taskId = 801L,
            subjectId = "chemistry",
            sessionMinutes = 25,
            sessionDate = "2026-03-09"
        )

        val plan = BacklogRecoveryManager.generateRecoveryPlan(
            backlogs = listOf(backlog),
            dailyBufferHours = 2.0f,
            productiveTimeSlotsCsv = "EARLY_MORNING",
            existingTasks = listOf(overdueInProgressTask),
            startDate = today,
            taskIdsWithStudyLogs = setOf(801L),
            loggedMinutesByTaskId = mapOf(801L to 25)
        )

        // Task 801 rescheduled (35m remaining) + 60m new task for uncovered 2nd hour = 95m
        assertTrue(plan.missedTaskIdsByBacklog.isEmpty())
        assertEquals(2, plan.scheduledItems.size)
        val rescheduledItem = plan.scheduledItems.first { it.rescheduleTaskId == 801L }
        val newItem = plan.scheduledItems.first { it.rescheduleTaskId == null }
        assertEquals(35, rescheduledItem.allocatedMinutes)
        assertEquals(60, newItem.allocatedMinutes)
        assertEquals(95, plan.totalPlannedMinutes)

        val store = FakeBacklogCommitStore(
            initialBacklogs = listOf(backlog),
            initialTasks = listOf(overdueInProgressTask),
            initialLogs = listOf(partialLog)
        )
        val commitResult = BacklogRecoveryManager.commitPlan(
            planItems = plan.scheduledItems,
            unscheduledBacklogIds = emptySet(),
            store = store,
            missedTaskIdsByBacklog = plan.missedTaskIdsByBacklog,
            referenceDate = today
        )

        assertEquals(1, commitResult.rescheduledTasksCount)
        assertEquals(1, commitResult.createdTasksCount)
        assertEquals(2, store.tasksList.size)

        val preservedTask = store.tasksList.first { it.id == 801L }
        assertEquals("IN_PROGRESS", preservedTask.status)
        assertEquals(25, preservedTask.actualMinutesSpent)
        assertEquals("2026-03-11", preservedTask.scheduledDate)
        assertEquals(1, store.logsList.count { it.taskId == 801L })
    }

    @Test
    fun testFailedCommitRollsBackMissedReconciliationAndRescheduledTasksAtomically() = runBlocking {
        val today = LocalDate.of(2026, 3, 10)
        val failingBacklog = BacklogEntity(
            id = "bl_rollback",
            subjectId = "physics",
            chapterName = "Optics",
            topicTitle = "Lens Maker Formula",
            estimatedHoursToClear = 1.0f,
            status = "SCHEDULED",
            scheduledRecoveryDate = "2026-03-09"
        )
        val overduePending = TaskEntity(
            id = 851L,
            subjectId = "physics",
            title = "Old Missed Attempt",
            status = "PENDING",
            scheduledDate = "2026-03-09",
            scheduledStartTime = "06:00",
            estimatedMinutes = 60,
            actualMinutesSpent = 0,
            isBacklog = true,
            backlogReferenceId = failingBacklog.id
        )

        val plan = BacklogRecoveryManager.generateRecoveryPlan(
            backlogs = listOf(failingBacklog),
            dailyBufferHours = 1.5f,
            productiveTimeSlotsCsv = "EARLY_MORNING",
            existingTasks = listOf(overduePending),
            startDate = today
        )

        val store = FakeBacklogCommitStore(
            initialBacklogs = listOf(failingBacklog),
            initialTasks = listOf(overduePending),
            throwPredicate = { it.backlogReferenceId == failingBacklog.id }
        )

        val result = BacklogRecoveryManager.commitPlan(
            planItems = plan.scheduledItems,
            unscheduledBacklogIds = emptySet(),
            store = store,
            missedTaskIdsByBacklog = plan.missedTaskIdsByBacklog,
            referenceDate = today
        )

        assertTrue(result.hasPartialFailure)
        assertEquals(0, result.createdTasksCount)
        assertEquals(0, result.reconciledMissedTasksCount)
        // Old task MUST remain PENDING (not partially marked MISSED) and backlog unchanged
        assertEquals("PENDING", store.tasksList.single().status)
        assertEquals("SCHEDULED", store.backlogsMap.getValue(failingBacklog.id).status)
        assertEquals("2026-03-09", store.backlogsMap.getValue(failingBacklog.id).scheduledRecoveryDate)
    }

    @Test
    fun testRecordStudySessionClearsDanglingTaskIdWhilePreservingSubjectMinutesAndStreak() = runBlocking {
        val today = LocalDate.of(2026, 3, 10)
        val store = FakeStudyTaskSyncStore(
            initialTasks = emptyList(), // Task was deleted concurrently or earlier
            initialProfile = UserProfileEntity(
                id = 1L,
                streakCurrent = 2,
                streakLongest = 4,
                lastActiveDate = "2026-03-09"
            )
        )

        BacklogRecoveryManager.recordStudySession(
            store = store,
            taskId = 9999L, // Non-existent task ID
            subjectId = "physics",
            minutes = 25,
            today = today
        )

        assertEquals(1, store.logsList.size)
        val savedLog = store.logsList.single()
        assertNull("Non-existent taskId must be cleared to null", savedLog.taskId)
        assertEquals("physics", savedLog.subjectId)
        assertEquals(25, savedLog.sessionMinutes)
        assertEquals(today.toString(), savedLog.sessionDate)
        assertEquals(3, store.currentProfile?.streakCurrent)
        assertEquals(4, store.currentProfile?.streakLongest)
        assertEquals(today.toString(), store.currentProfile?.lastActiveDate)
    }

    // ========================
    // Task 6A.2 Regression Tests
    // ========================

    @Test
    fun testFix1RescheduledPartialTaskUsesConsistentRemainingDurationAndPomodoroDefaults() = runBlocking {
        val today = LocalDate.of(2026, 3, 10)
        val day1 = "2026-03-11"
        val backlog = BacklogEntity(
            id = "bl_fix1",
            subjectId = "physics",
            chapterName = "Electrostatics",
            topicTitle = "Gauss Law",
            estimatedHoursToClear = 1.0f, // 60m
            recoveredHours = 0f,
            status = "SCHEDULED",
            scheduledRecoveryDate = "2026-03-09"
        )
        val overduePartial = TaskEntity(
            id = 1001L,
            subjectId = "physics",
            title = "Backlog Recovery: Electrostatics: Gauss Law",
            status = "IN_PROGRESS",
            scheduledDate = "2026-03-09",
            scheduledStartTime = "06:00",
            estimatedMinutes = 60,
            actualMinutesSpent = 25,
            isBacklog = true,
            backlogReferenceId = backlog.id
        )
        // Occupy 05:00 so 06:00 is evaluated; existing task at 06:40 must NOT conflict with 06:00..06:35 (35m remaining)
        val taskAt0500 = TaskEntity(
            id = 1000L,
            subjectId = "chemistry",
            title = "Early Review",
            status = "PENDING",
            scheduledDate = day1,
            scheduledStartTime = "05:00",
            estimatedMinutes = 30
        )
        val taskAt0640 = TaskEntity(
            id = 1002L,
            subjectId = "mathematics",
            title = "Morning Calculus",
            status = "PENDING",
            scheduledDate = day1,
            scheduledStartTime = "06:40",
            estimatedMinutes = 30
        )

        val initialPlan = BacklogRecoveryManager.generateRecoveryPlan(
            backlogs = listOf(backlog),
            dailyBufferHours = 1.0f, // 60m daily buffer
            productiveTimeSlotsCsv = "EARLY_MORNING",
            existingTasks = listOf(overduePartial, taskAt0500, taskAt0640),
            startDate = today,
            taskIdsWithStudyLogs = setOf(1001L),
            loggedMinutesByTaskId = mapOf(1001L to 25)
        )

        assertEquals(1, initialPlan.scheduledItems.size)
        val rescheduledItem = initialPlan.scheduledItems.single()
        assertEquals(1001L, rescheduledItem.rescheduleTaskId)
        assertEquals(35, rescheduledItem.allocatedMinutes)
        assertEquals(day1, rescheduledItem.dateString)
        assertEquals("06:00", rescheduledItem.startTime)
        assertEquals(1, initialPlan.conflictSkippedSlotsCount) // 05:00 skipped once; 06:00..06:35 fits before 06:40

        // Commit reschedule and verify original estimatedMinutes (60) and actualMinutesSpent (25) remain intact
        val commitStore = FakeBacklogCommitStore(
            initialBacklogs = listOf(backlog),
            initialTasks = listOf(overduePartial, taskAt0500, taskAt0640)
        )
        val commitResult = BacklogRecoveryManager.commitPlan(
            planItems = initialPlan.scheduledItems,
            store = commitStore,
            referenceDate = today
        )
        assertEquals(1, commitResult.rescheduledTasksCount)
        val committedTask = commitStore.tasksList.first { it.id == 1001L }
        assertEquals(60, committedTask.estimatedMinutes)
        assertEquals(25, committedTask.actualMinutesSpent)
        assertEquals(day1, committedTask.scheduledDate)
        assertEquals("06:00", committedTask.scheduledStartTime)

        // Replanning same backlog after commit produces zero duplicates
        val replanSame = BacklogRecoveryManager.generateRecoveryPlan(
            backlogs = listOf(commitStore.backlogsMap.getValue(backlog.id)),
            dailyBufferHours = 1.0f,
            productiveTimeSlotsCsv = "EARLY_MORNING",
            existingTasks = commitStore.tasksList,
            startDate = today,
            taskIdsWithStudyLogs = setOf(1001L),
            loggedMinutesByTaskId = mapOf(1001L to 25)
        )
        assertTrue(replanSame.scheduledItems.isEmpty())

        // Verify Planner & Pomodoro helpers reflect 35m remaining duration
        assertEquals("35 mins left (25/60m)", formatPlannerTaskDurationLabel(committedTask, 25))
        assertEquals("60 mins", formatPlannerTaskDurationLabel(committedTask.copy(actualMinutesSpent = 0), 0))
        assertEquals("60 mins", formatPlannerTaskDurationLabel(committedTask.copy(status = "COMPLETED", actualMinutesSpent = 60), 60))
        assertEquals(35, BacklogRecoveryManager.resolvePomodoroDurationMinutes(committedTask, 25))
        assertEquals(60, BacklogRecoveryManager.resolvePomodoroDurationMinutes(committedTask.copy(actualMinutesSpent = 0), 0))
        assertEquals(15, BacklogRecoveryManager.resolvePomodoroDurationMinutes(committedTask.copy(actualMinutesSpent = 60), 60))
        assertEquals(25, BacklogRecoveryManager.resolvePomodoroDurationMinutes(null, 0))

        // Verify subsequent replanning reserves 35m (NOT 60m) for a partial task placed at 06:20:
        // [06:20, 06:55) leaves 07:00 free on day1, whereas [06:20, 07:20) would block 07:00 and push to day2.
        val taskAt0620 = committedTask.copy(scheduledStartTime = "06:20")
        val taskAt0600 = TaskEntity(
            id = 1003L,
            subjectId = "chemistry",
            title = "Quick Warmup",
            status = "PENDING",
            scheduledDate = day1,
            scheduledStartTime = "06:00",
            estimatedMinutes = 15
        )
        val secondBacklog = BacklogEntity(
            id = "bl_fix1_second",
            subjectId = "chemistry",
            chapterName = "Kinetics",
            topicTitle = "Rate Law",
            estimatedHoursToClear = 0.5f // 30m
        )
        val secondPlan = BacklogRecoveryManager.generateRecoveryPlan(
            backlogs = listOf(commitStore.backlogsMap.getValue(backlog.id), secondBacklog),
            dailyBufferHours = 1.0f,
            productiveTimeSlotsCsv = "EARLY_MORNING",
            existingTasks = listOf(taskAt0500, taskAt0600, taskAt0620),
            startDate = today,
            taskIdsWithStudyLogs = setOf(1001L),
            loggedMinutesByTaskId = mapOf(1001L to 25)
        )
        assertEquals(1, secondPlan.scheduledItems.size)
        assertEquals(day1, secondPlan.scheduledItems.single().dateString)
        assertEquals("07:00", secondPlan.scheduledItems.single().startTime)
        assertEquals(2, secondPlan.conflictSkippedSlotsCount) // 05:00 & 06:00 skipped; 07:00 succeeds!
    }

    @Test
    fun testFix2HistoricalLogsAndNewPomodoroCreditExactTotalWithoutDoubleCounting() = runBlocking {
        val yesterday = LocalDate.of(2026, 3, 9)
        val today = LocalDate.of(2026, 3, 10)

        // Subcase A: 1.0h backlog, task has 25m historical StudyLogEntity and actualMinutesSpent = 0, then 35m Pomodoro -> complete
        val backlog1h = BacklogEntity(
            id = "bl_fix2_1h",
            subjectId = "physics",
            chapterName = "Optics",
            topicTitle = "Refraction",
            estimatedHoursToClear = 1.0f,
            recoveredHours = 0f,
            status = "SCHEDULED",
            scheduledRecoveryDate = today.toString()
        )
        val task1 = TaskEntity(
            id = 1101L,
            subjectId = "physics",
            title = "Backlog Recovery: Optics",
            status = "PENDING",
            scheduledDate = today.toString(),
            scheduledStartTime = "06:00",
            estimatedMinutes = 60,
            actualMinutesSpent = 0,
            isBacklog = true,
            backlogReferenceId = backlog1h.id
        )
        val historicalLog1 = StudyLogEntity(
            id = 1L,
            taskId = 1101L,
            subjectId = "physics",
            sessionMinutes = 25,
            sessionDate = yesterday.toString(),
            timestamp = 1_000L
        )
        val store1 = FakeStudyTaskSyncStore(
            initialTasks = listOf(task1),
            initialBacklogs = listOf(backlog1h),
            initialLogs = listOf(historicalLog1)
        )

        // Record remaining 35m Pomodoro today
        BacklogRecoveryManager.recordStudySession(store1, task1.id, "physics", 35, today)
        assertEquals(35, store1.tasksMap.getValue(task1.id).actualMinutesSpent)
        assertEquals(listOf(25, 35), store1.logsList.map { it.sessionMinutes })

        // Complete task -> must credit maxOf(35, 60) = 60m = 1.0f (NOT 35m, NOT 85m, NOT 95m)
        BacklogRecoveryManager.toggleTaskCompletion(store1, task1.id, today)
        val cleared = store1.backlogsMap.getValue(backlog1h.id)
        assertEquals(1.0f, cleared.recoveredHours, 0.001f)
        assertEquals("CLEARED", cleared.status)
        assertEquals(listOf(25, 35), store1.logsList.map { it.sessionMinutes })

        // Subcase B: 2.0h backlog -> transitions cleanly to PARTIALLY_RECOVERED (1.0h remaining), zero duplicate replanning
        val backlog2h = backlog1h.copy(id = "bl_fix2_2h", estimatedHoursToClear = 2.0f)
        val task2 = task1.copy(id = 1102L, backlogReferenceId = backlog2h.id)
        val historicalLog2 = historicalLog1.copy(id = 2L, taskId = 1102L)
        val store2 = FakeStudyTaskSyncStore(
            initialTasks = listOf(task2),
            initialBacklogs = listOf(backlog2h),
            initialLogs = listOf(historicalLog2)
        )

        BacklogRecoveryManager.recordStudySession(store2, task2.id, "physics", 35, today)
        BacklogRecoveryManager.toggleTaskCompletion(store2, task2.id, today)
        val partial = store2.backlogsMap.getValue(backlog2h.id)
        assertEquals(1.0f, partial.recoveredHours, 0.001f)
        assertEquals("PARTIALLY_RECOVERED", partial.status)
        assertNull(partial.scheduledRecoveryDate)

        // Repeated uncompletion/recompletion stays exact at 60m credited and 60m left to plan
        BacklogRecoveryManager.toggleTaskCompletion(store2, task2.id, today)
        assertEquals(0f, store2.backlogsMap.getValue(backlog2h.id).recoveredHours, 0.001f)
        assertEquals(listOf(25, 35), store2.logsList.map { it.sessionMinutes })

        BacklogRecoveryManager.toggleTaskCompletion(store2, task2.id, today)
        val recompleted = store2.backlogsMap.getValue(backlog2h.id)
        assertEquals(1.0f, recompleted.recoveredHours, 0.001f)
        assertEquals("PARTIALLY_RECOVERED", recompleted.status)

        val followUpPlan = BacklogRecoveryManager.generateRecoveryPlan(
            backlogs = listOf(recompleted),
            dailyBufferHours = 1.5f,
            productiveTimeSlotsCsv = "EARLY_MORNING",
            existingTasks = store2.tasksMap.values.toList(),
            startDate = today,
            taskIdsWithStudyLogs = setOf(1102L),
            loggedMinutesByTaskId = mapOf(1102L to 60)
        )
        assertEquals(60, followUpPlan.totalPlannedMinutes)
        assertEquals(1, followUpPlan.scheduledItems.size)
    }

    @Test
    fun testFix3UncompletionNeverDeletesHistoricalLogsEvenWhenActualMinutesSpentIsZero() = runBlocking {
        val yesterday = LocalDate.of(2026, 3, 9)
        val today = LocalDate.of(2026, 3, 10)

        // Part A: Backlog task with unrelated existing recovery progress (30m from Task A) + historical same-day/yesterday logs
        val backlog = BacklogEntity(
            id = "bl_fix3",
            subjectId = "chemistry",
            chapterName = "Thermodynamics",
            topicTitle = "Gibbs Free Energy",
            estimatedHoursToClear = 2.0f, // 120m
            recoveredHours = 0.5f, // 30m from another completed task
            status = "PARTIALLY_RECOVERED",
            scheduledRecoveryDate = today.toString()
        )
        val taskA = TaskEntity(
            id = 1201L,
            subjectId = "chemistry",
            title = "Part 1",
            status = "COMPLETED",
            scheduledDate = yesterday.toString(),
            estimatedMinutes = 30,
            actualMinutesSpent = 30,
            isBacklog = true,
            backlogReferenceId = backlog.id
        )
        val taskB = TaskEntity(
            id = 1202L,
            subjectId = "chemistry",
            title = "Part 2",
            status = "PENDING",
            scheduledDate = today.toString(),
            scheduledStartTime = "06:00",
            estimatedMinutes = 60,
            actualMinutesSpent = 0, // zero actualMinutesSpent, yet has historical log!
            isBacklog = true,
            backlogReferenceId = backlog.id
        )
        val sameDayHistoricalLog = StudyLogEntity(
            id = 10L,
            taskId = taskB.id,
            subjectId = "chemistry",
            sessionMinutes = 60,
            sessionDate = today.toString(),
            timestamp = System.currentTimeMillis()
        )
        val store = FakeStudyTaskSyncStore(
            initialTasks = listOf(taskA, taskB),
            initialBacklogs = listOf(backlog),
            initialLogs = listOf(sameDayHistoricalLog)
        )

        // Complete Task B -> credits +60m -> 90m (1.5h)
        BacklogRecoveryManager.toggleTaskCompletion(store, taskB.id, today)
        assertEquals(1.5f, store.backlogsMap.getValue(backlog.id).recoveredHours, 0.001f)
        assertEquals(1, store.logsList.size) // no duplicate log created

        // Uncomplete Task B -> MUST preserve sameDayHistoricalLog AND only reverse Task B's 60m credit (leaving Task A's 0.5h)
        BacklogRecoveryManager.toggleTaskCompletion(store, taskB.id, today)
        assertEquals("PENDING", store.tasksMap.getValue(taskB.id).status)
        assertEquals(1, store.logsList.size)
        assertEquals(60, store.logsList[0].sessionMinutes)
        assertEquals(0.5f, store.backlogsMap.getValue(backlog.id).recoveredHours, 0.001f)
        assertEquals("PARTIALLY_RECOVERED", store.backlogsMap.getValue(backlog.id).status)
        assertEquals(today.toString(), store.backlogsMap.getValue(backlog.id).scheduledRecoveryDate)

        // Re-complete Task B -> restores 1.5h once without duplication
        BacklogRecoveryManager.toggleTaskCompletion(store, taskB.id, today)
        assertEquals(1.5f, store.backlogsMap.getValue(backlog.id).recoveredHours, 0.001f)
        assertEquals(1, store.logsList.size)

        // Part B: Normal non-backlog tasks:
        // 1) With historical yesterday log and actualMinutesSpent == 0 -> preserved on uncomplete
        val normalHistoricalTask = TaskEntity(
            id = 1203L,
            subjectId = "mathematics",
            title = "Vectors Practice",
            status = "PENDING",
            scheduledDate = today.toString(),
            estimatedMinutes = 45,
            actualMinutesSpent = 0
        )
        val yesterdayLog = StudyLogEntity(
            id = 20L,
            taskId = normalHistoricalTask.id,
            subjectId = "mathematics",
            sessionMinutes = 45,
            sessionDate = yesterday.toString(),
            timestamp = 50_000L
        )
        // 2) Normal unstudied task -> completion creates synthetic log, uncompletion reverts ONLY that synthetic log
        val normalUnstudiedTask = TaskEntity(
            id = 1204L,
            subjectId = "physics",
            title = "Quick Revision",
            status = "PENDING",
            scheduledDate = today.toString(),
            estimatedMinutes = 20,
            actualMinutesSpent = 0
        )
        val normalStore = FakeStudyTaskSyncStore(
            initialTasks = listOf(normalHistoricalTask, normalUnstudiedTask),
            initialLogs = listOf(yesterdayLog)
        )
        BacklogRecoveryManager.toggleTaskCompletion(normalStore, normalHistoricalTask.id, today)
        BacklogRecoveryManager.toggleTaskCompletion(normalStore, normalHistoricalTask.id, today)
        assertEquals(1, normalStore.logsList.count { it.taskId == normalHistoricalTask.id })

        BacklogRecoveryManager.toggleTaskCompletion(normalStore, normalUnstudiedTask.id, today)
        assertEquals(1, normalStore.logsList.count { it.taskId == normalUnstudiedTask.id })
        BacklogRecoveryManager.toggleTaskCompletion(normalStore, normalUnstudiedTask.id, today)
        assertEquals(0, normalStore.logsList.count { it.taskId == normalUnstudiedTask.id })
    }

    @Test
    fun testFix4PomodoroSessionVisibilityCoversPausedZeroElapsedDetachedAndDismissedStates() {
        assertTrue(
            StudyViewModel.isPomodoroSessionVisible(
                hasActiveSession = true,
                isRunning = false,
                activeTask = null,
                remainingSeconds = 1500,
                totalSeconds = 1500
            )
        )
        assertFalse(
            StudyViewModel.isPomodoroSessionVisible(
                hasActiveSession = false,
                isRunning = false,
                activeTask = null,
                remainingSeconds = 1500,
                totalSeconds = 1500
            )
        )
    }

    @Test
    fun testFix5BacklogScheduledRecoveryDateAdvancesAndClearsDeterministically() = runBlocking {
        val today = LocalDate.of(2026, 3, 10)
        val backlog = BacklogEntity(
            id = "bl_fix5",
            subjectId = "physics",
            chapterName = "Current Electricity",
            topicTitle = "Kirchhoff Circuits",
            estimatedHoursToClear = 4.0f, // 240m -> stays PARTIALLY_RECOVERED after 3 x 60m tasks
            recoveredHours = 0f,
            status = "SCHEDULED",
            scheduledRecoveryDate = "2026-03-11"
        )
        val missedOld = TaskEntity(
            id = 1300L,
            subjectId = "physics",
            title = "Old Missed",
            status = "MISSED",
            scheduledDate = "2026-03-08",
            estimatedMinutes = 60,
            isBacklog = true,
            backlogReferenceId = backlog.id
        )
        val taskMar11 = TaskEntity(
            id = 1301L,
            subjectId = "physics",
            title = "Day 1",
            status = "PENDING",
            scheduledDate = "2026-03-11",
            estimatedMinutes = 60,
            isBacklog = true,
            backlogReferenceId = backlog.id
        )
        val taskMar13 = TaskEntity(
            id = 1302L,
            subjectId = "physics",
            title = "Day 2",
            status = "IN_PROGRESS",
            scheduledDate = "2026-03-13",
            estimatedMinutes = 60,
            isBacklog = true,
            backlogReferenceId = backlog.id
        )
        val taskMar16 = TaskEntity(
            id = 1303L,
            subjectId = "physics",
            title = "Day 3",
            status = "PENDING",
            scheduledDate = "2026-03-16",
            estimatedMinutes = 60,
            isBacklog = true,
            backlogReferenceId = backlog.id
        )
        val store = FakeStudyTaskSyncStore(
            initialTasks = listOf(missedOld, taskMar11, taskMar13, taskMar16),
            initialBacklogs = listOf(backlog)
        )

        // Complete 2026-03-11 -> earliest active shifts to 2026-03-13
        BacklogRecoveryManager.toggleTaskCompletion(store, taskMar11.id, today)
        assertEquals("2026-03-13", store.backlogsMap.getValue(backlog.id).scheduledRecoveryDate)
        assertEquals("PARTIALLY_RECOVERED", store.backlogsMap.getValue(backlog.id).status)

        // Complete 2026-03-13 -> earliest active shifts to 2026-03-16
        BacklogRecoveryManager.toggleTaskCompletion(store, taskMar13.id, today)
        assertEquals("2026-03-16", store.backlogsMap.getValue(backlog.id).scheduledRecoveryDate)

        // Uncomplete 2026-03-13 -> earliest active shifts back to 2026-03-13
        BacklogRecoveryManager.toggleTaskCompletion(store, taskMar13.id, today)
        assertEquals("2026-03-13", store.backlogsMap.getValue(backlog.id).scheduledRecoveryDate)

        // Re-complete 2026-03-13 and complete 2026-03-16 -> no active tasks remain -> scheduledRecoveryDate clears to null
        BacklogRecoveryManager.toggleTaskCompletion(store, taskMar13.id, today)
        BacklogRecoveryManager.toggleTaskCompletion(store, taskMar16.id, today)
        val finalBacklog = store.backlogsMap.getValue(backlog.id)
        assertEquals("PARTIALLY_RECOVERED", finalBacklog.status)
        assertEquals(3.0f, finalBacklog.recoveredHours, 0.001f)
        assertNull(finalBacklog.scheduledRecoveryDate)
    }

    // =========================================
    // Task 6A.2 Final Remediation Tests
    // =========================================

    @Test
    fun testRemediationFix1ZeroRemainingOverduePendingAndOverStudiedTasksNeverRescheduleOrConflict() = runBlocking {
        val today = LocalDate.of(2026, 3, 10)
        val day1 = "2026-03-11"

        // Case A: Backlog with overdue PENDING task (actual=0, logged=60 == estimated=60) and IN_PROGRESS task (logged=75 > estimated=60)
        val backlogCovered = BacklogEntity(
            id = "bl_rem_fix1_covered",
            subjectId = "physics",
            chapterName = "Wave Optics",
            topicTitle = "Interference",
            estimatedHoursToClear = 2.0f, // 120m
            recoveredHours = 0f,
            status = "SCHEDULED",
            scheduledRecoveryDate = "2026-03-08"
        )
        val pendingFullByLog = TaskEntity(
            id = 1401L,
            subjectId = "physics",
            title = "Backlog Recovery: Interference Pt 1",
            status = "PENDING",
            scheduledDate = "2026-03-08",
            scheduledStartTime = "06:00",
            estimatedMinutes = 60,
            actualMinutesSpent = 0,
            isBacklog = true,
            backlogReferenceId = backlogCovered.id
        )
        val inProgressOverStudied = TaskEntity(
            id = 1402L,
            subjectId = "physics",
            title = "Backlog Recovery: Interference Pt 2",
            status = "IN_PROGRESS",
            scheduledDate = "2026-03-09",
            scheduledStartTime = "06:00",
            estimatedMinutes = 60,
            actualMinutesSpent = 25,
            isBacklog = true,
            backlogReferenceId = backlogCovered.id
        )
        val pendingFullByActualAndLog = TaskEntity(
            id = 1403L,
            subjectId = "chemistry",
            title = "Backlog Recovery: Solutions",
            status = "PENDING",
            scheduledDate = "2026-03-08",
            scheduledStartTime = "07:00",
            estimatedMinutes = 45,
            actualMinutesSpent = 45,
            isBacklog = true,
            backlogReferenceId = "bl_rem_fix1_exact"
        )
        val backlogExact = BacklogEntity(
            id = "bl_rem_fix1_exact",
            subjectId = "chemistry",
            chapterName = "Solutions",
            topicTitle = "Raoult Law",
            estimatedHoursToClear = 0.75f,
            recoveredHours = 0f,
            status = "SCHEDULED",
            scheduledRecoveryDate = "2026-03-08"
        )
        // Future zero-remaining task sitting at 05:00 (first sorted EARLY_MORNING candidate) MUST NOT block 05:00 slot
        val futureZeroRemainingAt0500 = TaskEntity(
            id = 1404L,
            subjectId = "biology",
            title = "Zero Remaining Future Task",
            status = "IN_PROGRESS",
            scheduledDate = day1,
            scheduledStartTime = "05:00",
            estimatedMinutes = 60,
            actualMinutesSpent = 0
        )
        val newBacklogRemainder = BacklogEntity(
            id = "bl_rem_fix1_open",
            subjectId = "mathematics",
            chapterName = "Differential Equations",
            topicTitle = "Linear ODE",
            estimatedHoursToClear = 0.5f // 30m uncovered
        )

        val loggedByTask = mapOf(
            1401L to 60,
            1402L to 75,
            1403L to 45,
            1404L to 60
        )
        val loggedTaskIds = loggedByTask.keys

        assertEquals(0, BacklogRecoveryManager.resolveRemainingTaskMinutes(pendingFullByLog, 60))
        assertEquals(0, BacklogRecoveryManager.resolveRemainingTaskMinutes(inProgressOverStudied, 75))
        assertEquals(0, BacklogRecoveryManager.resolveRemainingTaskMinutes(pendingFullByActualAndLog, 45))
        assertFalse(
            BacklogRecoveryManager.shouldMarkOverduePendingAsMissed(
                pendingFullByLog,
                today,
                loggedTaskIds,
                loggedByTask
            )
        )

        val plan = BacklogRecoveryManager.generateRecoveryPlan(
            backlogs = listOf(backlogCovered, backlogExact, newBacklogRemainder),
            dailyBufferHours = 1.5f,
            productiveTimeSlotsCsv = "EARLY_MORNING",
            existingTasks = listOf(
                pendingFullByLog,
                inProgressOverStudied,
                pendingFullByActualAndLog,
                futureZeroRemainingAt0500
            ),
            startDate = today,
            taskIdsWithStudyLogs = loggedTaskIds,
            loggedMinutesByTaskId = loggedByTask
        )

        assertTrue("Zero-remaining tasks must never be marked MISSED", plan.missedTaskIdsByBacklog.isEmpty())
        assertTrue(
            "Zero-remaining tasks must never be rescheduled",
            plan.scheduledItems.none { it.rescheduleTaskId != null }
        )
        assertEquals(1, plan.scheduledItems.size)
        val scheduledOpen = plan.scheduledItems.single()
        assertEquals(newBacklogRemainder.id, scheduledOpen.backlogId)
        assertEquals(30, scheduledOpen.allocatedMinutes)
        assertEquals(day1, scheduledOpen.dateString)
        assertEquals("05:00", scheduledOpen.startTime)
        assertEquals(0, plan.conflictSkippedSlotsCount)

        // Commit and replan -> preserves statuses, actuals, estimated, and produces zero duplicates
        val commitStore = FakeBacklogCommitStore(
            initialBacklogs = listOf(backlogCovered, backlogExact, newBacklogRemainder),
            initialTasks = listOf(
                pendingFullByLog,
                inProgressOverStudied,
                pendingFullByActualAndLog,
                futureZeroRemainingAt0500
            )
        )
        val commitResult = BacklogRecoveryManager.commitPlan(
            planItems = plan.scheduledItems,
            store = commitStore,
            missedTaskIdsByBacklog = plan.missedTaskIdsByBacklog,
            referenceDate = today
        )
        assertEquals(1, commitResult.createdTasksCount)
        assertEquals(0, commitResult.rescheduledTasksCount)
        assertEquals("PENDING", commitStore.tasksList.first { it.id == 1401L }.status)
        assertEquals("IN_PROGRESS", commitStore.tasksList.first { it.id == 1402L }.status)
        assertEquals(25, commitStore.tasksList.first { it.id == 1402L }.actualMinutesSpent)
        assertEquals(60, commitStore.tasksList.first { it.id == 1402L }.estimatedMinutes)

        val replan = BacklogRecoveryManager.generateRecoveryPlan(
            backlogs = commitStore.backlogsMap.values.toList(),
            dailyBufferHours = 1.5f,
            productiveTimeSlotsCsv = "EARLY_MORNING",
            existingTasks = commitStore.tasksList,
            startDate = today,
            taskIdsWithStudyLogs = loggedTaskIds,
            loggedMinutesByTaskId = loggedByTask
        )
        assertTrue(replan.scheduledItems.isEmpty())
        assertTrue(replan.missedTaskIdsByBacklog.isEmpty())
    }

    @Test
    fun testRemediationFix2FormatTaskDurationLabelCoversRemainingZeroStudiedCompletedAndUnstudied() {
        val base = TaskEntity(
            id = 1501L,
            subjectId = "physics",
            title = "Rotational Motion",
            status = "PENDING",
            scheduledDate = "2026-03-10",
            estimatedMinutes = 60,
            actualMinutesSpent = 0
        )

        // 35m remaining out of 60m with historical log only (actualMinutesSpent == 0)
        assertEquals(
            "35 mins left (25/60m)",
            BacklogRecoveryManager.formatTaskDurationLabel(base, loggedMinutes = 25, compact = false)
        )
        assertEquals(
            "35m left (25/60m)",
            BacklogRecoveryManager.formatTaskDurationLabel(base, loggedMinutes = 25, compact = true)
        )

        // 35m remaining out of 60m with actualMinutesSpent == 25 & logged == 25
        val partialActual = base.copy(status = "IN_PROGRESS", actualMinutesSpent = 25)
        assertEquals(
            "35 mins left (25/60m)",
            BacklogRecoveryManager.formatTaskDurationLabel(partialActual, loggedMinutes = 25, compact = false)
        )
        assertEquals(
            "35m left (25/60m)",
            BacklogRecoveryManager.formatTaskDurationLabel(partialActual, loggedMinutes = 25, compact = true)
        )

        // 0m remaining out of 60m (must NOT show "60 mins" or "60m" as remaining)
        assertEquals(
            "60/60m studied",
            BacklogRecoveryManager.formatTaskDurationLabel(base, loggedMinutes = 60, compact = false)
        )
        assertEquals(
            "60/60m studied",
            BacklogRecoveryManager.formatTaskDurationLabel(base, loggedMinutes = 60, compact = true)
        )
        assertEquals(
            "75/60m studied",
            BacklogRecoveryManager.formatTaskDurationLabel(base.copy(actualMinutesSpent = 35), loggedMinutes = 75, compact = true)
        )

        // Completed task
        val completed = base.copy(status = "COMPLETED", actualMinutesSpent = 60)
        assertEquals(
            "60 mins",
            BacklogRecoveryManager.formatTaskDurationLabel(completed, loggedMinutes = 60, compact = false)
        )
        assertEquals(
            "60m done",
            BacklogRecoveryManager.formatTaskDurationLabel(completed, loggedMinutes = 60, compact = true)
        )

        // Unstudied active task
        assertEquals(
            "60 mins",
            BacklogRecoveryManager.formatTaskDurationLabel(base, loggedMinutes = 0, compact = false)
        )
        assertEquals(
            "60m",
            BacklogRecoveryManager.formatTaskDurationLabel(base, loggedMinutes = 0, compact = true)
        )
    }

    @Test
    fun testRemediationFix3UpdateTaskSafelyRecalculatesBacklogDateAndRollsBackOnFailure() = runBlocking {
        val backlog = BacklogEntity(
            id = "bl_rem_fix3",
            subjectId = "physics",
            chapterName = "Waves",
            topicTitle = "Doppler Effect",
            estimatedHoursToClear = 3.0f,
            recoveredHours = 0.5f,
            status = "PARTIALLY_RECOVERED",
            scheduledRecoveryDate = "2026-03-11"
        )
        val completedTask = TaskEntity(
            id = 1601L,
            subjectId = "physics",
            title = "Completed Chunk",
            status = "COMPLETED",
            scheduledDate = "2026-03-09",
            estimatedMinutes = 30,
            actualMinutesSpent = 30,
            isBacklog = true,
            backlogReferenceId = backlog.id
        )
        val earliestTask = TaskEntity(
            id = 1602L,
            subjectId = "physics",
            title = "Chunk A",
            status = "PENDING",
            scheduledDate = "2026-03-11",
            estimatedMinutes = 60,
            isBacklog = true,
            backlogReferenceId = backlog.id
        )
        val secondTask = TaskEntity(
            id = 1603L,
            subjectId = "physics",
            title = "Chunk B",
            status = "IN_PROGRESS",
            scheduledDate = "2026-03-14",
            estimatedMinutes = 60,
            isBacklog = true,
            backlogReferenceId = backlog.id
        )
        val missedTask = TaskEntity(
            id = 1604L,
            subjectId = "physics",
            title = "Missed Chunk",
            status = "MISSED",
            scheduledDate = "2026-03-07",
            estimatedMinutes = 60,
            isBacklog = true,
            backlogReferenceId = backlog.id
        )
        val regularTask = TaskEntity(
            id = 1605L,
            subjectId = "chemistry",
            title = "Daily NCERT Read",
            status = "PENDING",
            scheduledDate = "2026-03-10",
            estimatedMinutes = 30,
            isBacklog = false,
            backlogReferenceId = null
        )

        val store = FakeStudyTaskSyncStore(
            initialTasks = listOf(completedTask, earliestTask, secondTask, missedTask, regularTask),
            initialBacklogs = listOf(backlog)
        )

        // Move earliest active task to 2026-03-18 -> shifts to 2026-03-14
        BacklogRecoveryManager.updateTaskSafely(store, earliestTask.copy(scheduledDate = "2026-03-18"))
        assertEquals("2026-03-14", store.backlogsMap.getValue(backlog.id).scheduledRecoveryDate)
        assertEquals(0.5f, store.backlogsMap.getValue(backlog.id).recoveredHours, 0.001f)
        assertEquals("PARTIALLY_RECOVERED", store.backlogsMap.getValue(backlog.id).status)

        // Move Chunk B earlier to 2026-03-12 -> shifts to 2026-03-12
        BacklogRecoveryManager.updateTaskSafely(store, secondTask.copy(scheduledDate = "2026-03-12"))
        assertEquals("2026-03-12", store.backlogsMap.getValue(backlog.id).scheduledRecoveryDate)

        // Completed / Missed / Ordinary task date changes must not touch backlog date
        BacklogRecoveryManager.updateTaskSafely(store, completedTask.copy(scheduledDate = "2026-03-06"))
        BacklogRecoveryManager.updateTaskSafely(store, missedTask.copy(scheduledDate = "2026-03-05"))
        BacklogRecoveryManager.updateTaskSafely(store, regularTask.copy(scheduledDate = "2026-03-01"))
        assertEquals("2026-03-12", store.backlogsMap.getValue(backlog.id).scheduledRecoveryDate)

        // Rollback verification when updateBacklog throws mid-transaction
        val failingStore = object : StudyTaskSyncStore by store {
            override suspend fun updateBacklog(backlog: BacklogEntity) {
                throw IllegalStateException("Simulated backlog write failure")
            }
        }
        val err = runCatching {
            BacklogRecoveryManager.updateTaskSafely(
                failingStore,
                store.tasksMap.getValue(secondTask.id).copy(scheduledDate = "2026-03-25")
            )
        }
        assertTrue(err.isFailure)
        assertEquals("2026-03-12", store.tasksMap.getValue(secondTask.id).scheduledDate)
        assertEquals("2026-03-12", store.backlogsMap.getValue(backlog.id).scheduledRecoveryDate)
    }

    @Test
    fun testRemediationFix5PostCompletionEstimatedMinutesEditStillReversesExactSyntheticLogAndBacklogCredit() = runBlocking {
        val today = LocalDate.of(2026, 3, 10)
        val backlog = BacklogEntity(
            id = "bl_rem_fix5",
            subjectId = "mathematics",
            chapterName = "Complex Numbers",
            topicTitle = "De Moivre Theorem",
            estimatedHoursToClear = 2.0f, // 120m
            recoveredHours = 0.5f, // 30m unrelated prior progress
            status = "PARTIALLY_RECOVERED",
            scheduledRecoveryDate = today.toString()
        )
        val task = TaskEntity(
            id = 1701L,
            subjectId = "mathematics",
            title = "Backlog Recovery: De Moivre",
            status = "PENDING",
            scheduledDate = today.toString(),
            estimatedMinutes = 60,
            actualMinutesSpent = 0,
            isBacklog = true,
            backlogReferenceId = backlog.id
        )
        val store = FakeStudyTaskSyncStore(
            initialTasks = listOf(task),
            initialBacklogs = listOf(backlog)
        )

        // 1. Complete unstudied 60m task -> creates 60m synthetic log with timestamp == completedAt, backlog = 1.5h
        BacklogRecoveryManager.toggleTaskCompletion(store, task.id, today)
        val completedTask = store.tasksMap.getValue(task.id)
        assertNotNull(completedTask.completedAt)
        assertEquals(1, store.logsList.size)
        assertEquals(60, store.logsList.single().sessionMinutes)
        assertEquals(completedTask.completedAt, store.logsList.single().timestamp)
        assertEquals(1.5f, store.backlogsMap.getValue(backlog.id).recoveredHours, 0.001f)

        // 2. Edit estimatedMinutes from 60 to 45 while completed (leaving completedAt untouched)
        BacklogRecoveryManager.updateTaskSafely(store, completedTask.copy(estimatedMinutes = 45))

        // 3. Uncomplete -> synthetic 60m log MUST still be deleted and backlog credit reversed by 60m (-1.0h -> 0.5h),
        //    even though estimatedMinutes is now 45 != 60!
        BacklogRecoveryManager.toggleTaskCompletion(store, task.id, today)
        assertTrue("Synthetic 60m completion log must be deleted", store.logsList.isEmpty())
        assertNull(store.tasksMap.getValue(task.id).completedAt)
        assertEquals(0.5f, store.backlogsMap.getValue(backlog.id).recoveredHours, 0.001f)
        assertEquals("PARTIALLY_RECOVERED", store.backlogsMap.getValue(backlog.id).status)

        // 4. Re-complete -> now credits 45m (0.75h -> 1.25h) cleanly with zero duplicates
        BacklogRecoveryManager.toggleTaskCompletion(store, task.id, today)
        assertEquals(1, store.logsList.size)
        assertEquals(45, store.logsList.single().sessionMinutes)
        assertEquals(1.25f, store.backlogsMap.getValue(backlog.id).recoveredHours, 0.001f)
    }

    @Test
    fun testSyntheticCompletionLogCrossDayAndPostCompletionPomodoroPreservesGenuineLogs() = runBlocking {
        val day1 = LocalDate.of(2026, 3, 10)
        val day2 = LocalDate.of(2026, 3, 11)
        val backlog = BacklogEntity(
            id = "bl_synth_final",
            subjectId = "physics",
            chapterName = "Semiconductors",
            topicTitle = "Zener Diode",
            estimatedHoursToClear = 3.0f, // 180m
            recoveredHours = 0.5f, // 30m unrelated prior recovery progress
            status = "PARTIALLY_RECOVERED",
            scheduledRecoveryDate = day1.toString()
        )
        val task = TaskEntity(
            id = 1801L,
            subjectId = "physics",
            title = "Backlog Recovery: Zener Diode",
            status = "PENDING",
            scheduledDate = day1.toString(),
            estimatedMinutes = 60,
            actualMinutesSpent = 0,
            isBacklog = true,
            backlogReferenceId = backlog.id
        )
        val store = FakeStudyTaskSyncStore(
            initialTasks = listOf(task),
            initialBacklogs = listOf(backlog),
            initialProfile = UserProfileEntity(
                id = 1L,
                streakCurrent = 1,
                streakLongest = 1,
                lastActiveDate = day1.minusDays(1).toString()
            )
        )

        // 1. Day 1: Complete unstudied 60m task -> synthetic 60m log (timestamp == completedAt), backlog = 1.5h, streak = 2
        BacklogRecoveryManager.toggleTaskCompletion(store, task.id, day1)
        val completedDay1 = store.tasksMap.getValue(task.id)
        val synthCompletedAt = completedDay1.completedAt!!
        assertEquals(1, store.logsList.size)
        assertEquals(synthCompletedAt, store.logsList.single().timestamp)
        assertEquals(day1.toString(), store.logsList.single().sessionDate)
        assertEquals(1.5f, store.backlogsMap.getValue(backlog.id).recoveredHours, 0.001f)
        assertEquals(2, store.currentProfile?.streakCurrent)

        // 2. Edit estimatedMinutes (60 -> 45) & record genuine 25m Pomodoro AFTER completion on Day 1
        BacklogRecoveryManager.updateTaskSafely(store, completedDay1.copy(estimatedMinutes = 45))
        BacklogRecoveryManager.recordStudySession(store, task.id, "physics", 25, day1)
        assertEquals(2, store.logsList.size)
        assertEquals(25, store.tasksMap.getValue(task.id).actualMinutesSpent)
        assertEquals(1.5f + 25f / 60f, store.backlogsMap.getValue(backlog.id).recoveredHours, 0.001f)

        // 3. Day 2 (after midnight): Uncomplete -> ONLY synthetic 60m log (timestamp == completedAt) is removed!
        //    Genuine 25m Pomodoro log MUST remain intact and unrelated 0.5h backlog credit preserved!
        BacklogRecoveryManager.toggleTaskCompletion(store, task.id, day2)
        assertEquals("PENDING", store.tasksMap.getValue(task.id).status)
        assertNull(store.tasksMap.getValue(task.id).completedAt)
        assertEquals(1, store.logsList.size)
        assertEquals(25, store.logsList.single().sessionMinutes)
        assertTrue(store.logsList.single().timestamp != synthCompletedAt)
        assertEquals(0.5f, store.backlogsMap.getValue(backlog.id).recoveredHours, 0.001f)

        // 4. Re-complete and repeat uncomplete/re-complete -> no duplicate logs, exact 25m genuine credit + 0.5h unrelated
        repeat(2) {
            BacklogRecoveryManager.toggleTaskCompletion(store, task.id, day2)
            assertEquals(1, store.logsList.size)
            assertEquals(25, store.logsList.single().sessionMinutes)
            assertEquals(0.5f + 25f / 60f, store.backlogsMap.getValue(backlog.id).recoveredHours, 0.001f)

            BacklogRecoveryManager.toggleTaskCompletion(store, task.id, day2)
            assertEquals(1, store.logsList.size)
            assertEquals(0.5f, store.backlogsMap.getValue(backlog.id).recoveredHours, 0.001f)
        }
    }

    @Test
    fun testSyntheticIdentificationNeverDeletesMultipleGenuineLogsOrCollidesWithTimestamp() = runBlocking {
        val day1 = LocalDate.of(2026, 3, 10)
        val day2 = LocalDate.of(2026, 3, 11)
        val task = TaskEntity(
            id = 1802L,
            subjectId = "chemistry",
            title = "Chemical Kinetics",
            status = "PENDING",
            scheduledDate = day2.toString(),
            estimatedMinutes = 60,
            actualMinutesSpent = 0
        )
        // Multiple genuine historical logs including matching date and matching duration (60m), timestamps == now/recent
        val now = System.currentTimeMillis()
        val store = FakeStudyTaskSyncStore(
            initialTasks = listOf(task),
            initialLogs = listOf(
                StudyLogEntity(id = 1L, taskId = task.id, subjectId = "chemistry", sessionMinutes = 30, sessionDate = day1.toString(), timestamp = now - 5_000L),
                StudyLogEntity(id = 2L, taskId = task.id, subjectId = "chemistry", sessionMinutes = 60, sessionDate = day2.toString(), timestamp = now)
            )
        )

        // Completing a task with existing genuine logs bumps completedAt away from now and inserts NO synthetic log
        BacklogRecoveryManager.toggleTaskCompletion(store, task.id, day2)
        val completed = store.tasksMap.getValue(task.id)
        assertNotNull(completed.completedAt)
        assertTrue(store.logsList.none { it.timestamp == completed.completedAt })
        assertEquals(2, store.logsList.size)

        // Uncompleting on Day 2+ preserves ALL genuine logs despite matching date/duration
        BacklogRecoveryManager.toggleTaskCompletion(store, completed.id, day2.plusDays(1))
        assertEquals(2, store.logsList.size)
        assertEquals(listOf(30, 60), store.logsList.map { it.sessionMinutes }.sorted())
    }

    // ==================== PHASE 3B.4: PLANNER DATE, SORTING & FILTER LOGIC ====================

    @Test
    fun testFilterAndSortTasksForDateUsesNumericTimeAndTrimmedIsoDates() {
        val targetDate = "2026-03-15"
        val tasks = listOf(
            TaskEntity(id = 10L, subjectId = "physics", title = "10:00", scheduledDate = targetDate, scheduledStartTime = "10:00"),
            TaskEntity(id = 2L, subjectId = "chemistry", title = "NULL time", scheduledDate = " $targetDate ", scheduledStartTime = null),
            TaskEntity(id = 5L, subjectId = "mathematics", title = "8:00 unpadded", scheduledDate = targetDate, scheduledStartTime = "8:00"),
            TaskEntity(id = 3L, subjectId = "biology", title = "05:30 early", scheduledDate = targetDate, scheduledStartTime = "05:30"),
            TaskEntity(id = 1L, subjectId = "physics", title = "Flexible", scheduledDate = targetDate, scheduledStartTime = "Flexible"),
            TaskEntity(id = 4L, subjectId = "chemistry", title = "08:00 tie", scheduledDate = targetDate, scheduledStartTime = "08:00"),
            TaskEntity(id = 99L, subjectId = "physics", title = "Other day", scheduledDate = "2026-03-16", scheduledStartTime = "06:00")
        )

        val result = StudyViewModel.filterAndSortTasksForDate(tasks, "  $targetDate  ")
        // 05:30 (3) -> 08:00 (4) -> 8:00 (5) -> 10:00 (10) -> Flexible (1) -> null (2)
        assertEquals(listOf(3L, 4L, 5L, 10L, 1L, 2L), result.map { it.id })
    }

    @Test
    fun testMillisUntilNextHourHandlesNormalMidnightAndDstTransitions() {
        val utc = ZoneId.of("UTC")
        assertEquals(
            15 * 60_000L,
            StudyViewModel.millisUntilNextHour(LocalDateTime.of(2026, 3, 15, 10, 45, 0), utc)
        )
        assertEquals(
            60 * 60_000L,
            StudyViewModel.millisUntilNextHour(LocalDateTime.of(2026, 3, 15, 10, 0, 0), utc)
        )
        assertEquals(
            1_000L,
            StudyViewModel.millisUntilNextHour(LocalDateTime.of(2026, 3, 15, 23, 59, 59), utc)
        )

        // US Eastern spring forward: 2026-03-08 01:30 EST -> next real hour is 03:00 EDT (30 min away)
        val ny = ZoneId.of("America/New_York")
        assertEquals(
            30 * 60_000L,
            StudyViewModel.millisUntilNextHour(LocalDateTime.of(2026, 3, 8, 1, 30, 0), ny)
        )
        // US Eastern fall back: 2026-11-01 01:30 EDT -> next real hour is 01:00 EST (30 min away)
        assertEquals(
            30 * 60_000L,
            StudyViewModel.millisUntilNextHour(LocalDateTime.of(2026, 11, 1, 1, 30, 0), ny)
        )
    }

    @Test
    fun testTasksFilterStateHasActiveFiltersAndPrunesStaleSubjects() {
        val subjects = listOf(
            SubjectEntity(id = "physics", name = "Physics", colorHex = "#000000", iconName = "atom", totalChapters = 10, completedChapters = 0, priorityScore = 5),
            SubjectEntity(id = "chemistry", name = "Chemistry", colorHex = "#000000", iconName = "flask", totalChapters = 10, completedChapters = 0, priorityScore = 4)
        )

        val defaultState = TasksFilterState()
        assertFalse(defaultState.hasActiveFilters)

        val categoryOnly = TasksFilterState(selectedCategory = "THEORY", selectedSubjectId = null)
        assertTrue(categoryOnly.hasActiveFilters)
        assertEquals(categoryOnly, StudyViewModel.resolveTasksFilterWithSubjects(categoryOnly, subjects))

        val validSubject = TasksFilterState(selectedCategory = "ALL", selectedSubjectId = "physics")
        assertTrue(validSubject.hasActiveFilters)
        assertEquals(validSubject, StudyViewModel.resolveTasksFilterWithSubjects(validSubject, subjects))

        val staleSubject = TasksFilterState(selectedCategory = "REVISION", selectedSubjectId = "removed_subject")
        val pruned = StudyViewModel.resolveTasksFilterWithSubjects(staleSubject, subjects)
        assertEquals("REVISION", pruned.selectedCategory)
        assertNull(pruned.selectedSubjectId)
        assertTrue(pruned.hasActiveFilters)
    }

    @Test
    fun testResolveSubjectsFilterFallbackEmptyAndClassValidation() {
        val subjects = listOf(
            SubjectEntity(id = "chemistry", name = "Chemistry", colorHex = "#000000", iconName = "flask", totalChapters = 10, completedChapters = 0, priorityScore = 5),
            SubjectEntity(id = "biology", name = "Biology", colorHex = "#000000", iconName = "leaf", totalChapters = 8, completedChapters = 0, priorityScore = 4)
        )

        // Empty subjects always resolves to null subject while normalizing class level.
        val emptyResolved = StudyViewModel.resolveSubjectsFilter(
            SubjectsFilterState(selectedSubjectId = "physics", selectedClassLevel = "INVALID"),
            emptyList()
        )
        assertNull(emptyResolved.selectedSubjectId)
        assertEquals("ALL", emptyResolved.selectedClassLevel)

        // Missing hardcoded "physics" falls back deterministically to the first available subject.
        val noPhysicsResolved = StudyViewModel.resolveSubjectsFilter(
            SubjectsFilterState(selectedSubjectId = "physics", selectedClassLevel = "11"),
            subjects
        )
        assertEquals("chemistry", noPhysicsResolved.selectedSubjectId)
        assertEquals("11", noPhysicsResolved.selectedClassLevel)

        // Valid non-first subject is preserved without jumping back to index 0.
        val validNonFirst = StudyViewModel.resolveSubjectsFilter(
            SubjectsFilterState(selectedSubjectId = "biology", selectedClassLevel = " 12 "),
            subjects
        )
        assertEquals("biology", validNonFirst.selectedSubjectId)
        assertEquals("12", validNonFirst.selectedClassLevel)

        // Blank, deleted, or whitespace-only subject ID falls back to the first available subject.
        val staleResolved = StudyViewModel.resolveSubjectsFilter(
            SubjectsFilterState(selectedSubjectId = "deleted_subject", selectedClassLevel = " "),
            subjects
        )
        assertEquals("chemistry", staleResolved.selectedSubjectId)
        assertEquals("ALL", staleResolved.selectedClassLevel)

        val blankSubject = StudyViewModel.resolveSubjectsFilter(
            SubjectsFilterState(selectedSubjectId = "   ", selectedClassLevel = "13"),
            subjects
        )
        assertEquals("chemistry", blankSubject.selectedSubjectId)
        assertEquals("ALL", blankSubject.selectedClassLevel)
    }

    @Test
    fun testToggleAndDeleteDeletedTasksAreStrictNoOpsWithoutPhantomLogsOrBacklogMutations() = runBlocking {
        val today = LocalDate.of(2026, 3, 20)
        val initialProfile = UserProfileEntity(
            id = 1L,
            streakCurrent = 2,
            streakLongest = 5,
            lastActiveDate = today.minusDays(1).toString()
        )
        val backlog = BacklogEntity(
            id = "bl_deleted_task",
            subjectId = "physics",
            chapterName = "Optics",
            topicTitle = "Lens Formula",
            estimatedHoursToClear = 2.0f,
            recoveredHours = 0.0f,
            status = "SCHEDULED",
            scheduledRecoveryDate = today.toString()
        )
        val store = FakeStudyTaskSyncStore(
            initialProfile = initialProfile,
            initialTasks = emptyList(),
            initialBacklogs = listOf(backlog),
            initialLogs = emptyList()
        )

        // Scenario 1: toggling a deleted normal task returns false with zero logs and untouched streak.
        assertFalse(BacklogRecoveryManager.toggleTaskCompletion(store, taskId = 9001L, today = today))
        assertTrue(store.logsList.isEmpty())
        assertEquals(initialProfile, store.currentProfile)

        // Scenario 2: toggling a deleted backlog task returns false with zero backlog mutation.
        assertFalse(BacklogRecoveryManager.toggleTaskCompletion(store, taskId = 9002L, today = today))
        assertTrue(store.logsList.isEmpty())
        assertEquals(initialProfile, store.currentProfile)
        assertEquals(backlog, store.backlogsMap.getValue(backlog.id))

        // Scenario 4: deleting a missing task returns false without side effects.
        assertFalse(BacklogRecoveryManager.deleteTaskSafely(store, taskId = 9003L))
        assertTrue(store.logsList.isEmpty())
        assertEquals(initialProfile, store.currentProfile)
        assertEquals(backlog, store.backlogsMap.getValue(backlog.id))
    }
}

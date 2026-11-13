package com.example

import androidx.lifecycle.Lifecycle
import com.example.data.model.ChapterEntity
import com.example.data.model.StudyLogEntity
import com.example.data.model.TaskEntity
import com.example.data.model.UserProfileEntity
import com.example.data.repository.MilestoneId
import com.example.data.repository.StudyStatsCalculator
import com.example.data.repository.SyllabusData
import com.example.data.repository.TaskPlannerManager
import com.example.data.repository.TaskValidationResult
import com.example.viewmodel.StudyViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
}

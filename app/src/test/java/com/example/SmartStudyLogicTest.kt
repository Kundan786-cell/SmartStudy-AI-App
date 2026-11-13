package com.example

import com.example.data.model.StudyLogEntity
import com.example.data.model.TaskEntity
import com.example.data.model.UserProfileEntity
import com.example.data.repository.StudyStatsCalculator
import com.example.data.repository.SyllabusData
import com.example.viewmodel.StudyViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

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
}

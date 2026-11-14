package com.example.data.repository

import com.example.data.model.ChapterEntity
import com.example.data.model.StudyLogEntity
import com.example.data.model.TaskEntity
import com.example.data.model.UserProfileEntity
import java.time.LocalDate
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale

data class DailyStudyPoint(
    val date: LocalDate,
    val dayLabel: String,
    val totalMinutes: Int
) {
    val hours: Float get() = totalMinutes / 60f
}

enum class MilestoneId {
    FIRST_STUDY_SESSION,
    FIVE_STUDY_SESSIONS,
    TEN_COMPLETED_TASKS,
    SEVEN_DAY_STREAK,
    FIRST_MASTERED_CHAPTER,
    TEN_HOURS_STUDY
}

data class MilestoneBadgeState(
    val id: MilestoneId,
    val title: String,
    val description: String,
    val isUnlocked: Boolean,
    val progressLabel: String
)

object StudyStatsCalculator {

    const val TEN_HOURS_MINUTES = 600

    /**
     * Computes total studied minutes without double-counting:
     * - Sums all recorded [studyLogs] (each task completion or Pomodoro session logs once).
     * - Falls back to [tasks] only for COMPLETED tasks that have no matching entry in [allLoggedTaskIds]
     *   (which defaults to [studyLogs] task IDs, or all historical logged task IDs when viewing a single day)
     *   so prior-day StudyLog records are never re-counted into today's total via fallback.
     */
    fun calculateTotalStudyMinutes(
        tasks: List<TaskEntity>,
        studyLogs: List<StudyLogEntity>,
        allLoggedTaskIds: Set<Long> = studyLogs.mapNotNull { it.taskId }.toHashSet()
    ): Int {
        val loggedMinutes = studyLogs.sumOf { it.sessionMinutes.coerceAtLeast(0) }
        val unloggedCompletedMinutes = tasks
            .filter { it.status == "COMPLETED" && it.id !in allLoggedTaskIds }
            .sumOf { task ->
                val minutes = if (task.actualMinutesSpent > 0) task.actualMinutesSpent else task.estimatedMinutes
                minutes.coerceAtLeast(0)
            }
        return loggedMinutes + unloggedCompletedMinutes
    }

    /**
     * Aggregates recorded [studyLogs] across the last 7 local calendar days ending on [today]
     * (inclusive window: `[today.minusDays(6), today]`). Days with no sessions are included with 0 minutes.
     */
    fun calculateLast7DaysStudy(
        studyLogs: List<StudyLogEntity>,
        today: LocalDate = LocalDate.now(),
        locale: Locale = Locale.getDefault()
    ): List<DailyStudyPoint> {
        val startDate = today.minusDays(6)
        val minutesByDate = mutableMapOf<LocalDate, Int>()

        for (log in studyLogs) {
            val parsedDate = parseLocalDateOrNull(log.sessionDate) ?: continue
            if (!parsedDate.isBefore(startDate) && !parsedDate.isAfter(today)) {
                val safeMinutes = log.sessionMinutes.coerceAtLeast(0)
                minutesByDate[parsedDate] = (minutesByDate[parsedDate] ?: 0) + safeMinutes
            }
        }

        return (0L..6L).map { offset ->
            val dayDate = startDate.plusDays(offset)
            DailyStudyPoint(
                date = dayDate,
                dayLabel = dayDate.dayOfWeek.getDisplayName(TextStyle.SHORT, locale),
                totalMinutes = minutesByDate[dayDate] ?: 0
            )
        }
    }

    /**
     * Formats study minutes cleanly for compact chart labels (`0h`, `45m`, `1h`, `1.5h`).
     */
    fun formatCompactMinutes(minutes: Int): String {
        val safe = minutes.coerceAtLeast(0)
        return when {
            safe == 0 -> "0h"
            safe < 60 -> "${safe}m"
            safe % 60 == 0 -> "${safe / 60}h"
            else -> String.format(Locale.US, "%.1fh", safe / 60f)
        }
    }

    /**
     * Evaluates aspirant milestone badges strictly from persisted records.
     * Reuses [calculateTotalStudyMinutes] and [calculateStreakFromLogs] to avoid double counting.
     */
    fun evaluateMilestones(
        profile: UserProfileEntity?,
        chapters: List<ChapterEntity>,
        tasks: List<TaskEntity>,
        studyLogs: List<StudyLogEntity>,
        today: LocalDate = LocalDate.now()
    ): List<MilestoneBadgeState> {
        val completedSessions = studyLogs.count { it.sessionMinutes > 0 }
        val completedTasks = tasks.count { it.status == "COMPLETED" }
        val masteredChapters = chapters.count { it.status == "MASTERED" }
        val totalStudyMinutes = calculateTotalStudyMinutes(tasks, studyLogs)
        val (_, logLongestStreak) = calculateStreakFromLogs(studyLogs, today)
        val bestStreak = maxOf(
            logLongestStreak,
            profile?.streakCurrent ?: 0,
            profile?.streakLongest ?: 0
        )
        val totalHours = totalStudyMinutes / 60f

        return listOf(
            MilestoneBadgeState(
                id = MilestoneId.FIRST_STUDY_SESSION,
                title = "First Study Session",
                description = "Complete 1 study session",
                isUnlocked = completedSessions >= 1,
                progressLabel = "${minOf(completedSessions, 1)}/1 session"
            ),
            MilestoneBadgeState(
                id = MilestoneId.FIVE_STUDY_SESSIONS,
                title = "5 Study Sessions",
                description = "Log 5 focus sessions",
                isUnlocked = completedSessions >= 5,
                progressLabel = "${minOf(completedSessions, 5)}/5 sessions"
            ),
            MilestoneBadgeState(
                id = MilestoneId.TEN_COMPLETED_TASKS,
                title = "10 Completed Tasks",
                description = "Finish 10 study tasks",
                isUnlocked = completedTasks >= 10,
                progressLabel = "${minOf(completedTasks, 10)}/10 tasks"
            ),
            MilestoneBadgeState(
                id = MilestoneId.SEVEN_DAY_STREAK,
                title = "7-Day Study Streak",
                description = "Reach a 7-day best streak",
                isUnlocked = bestStreak >= 7,
                progressLabel = "Best: ${minOf(bestStreak, 7)}/7 days"
            ),
            MilestoneBadgeState(
                id = MilestoneId.FIRST_MASTERED_CHAPTER,
                title = "First Mastered Chapter",
                description = "Master 1 syllabus chapter",
                isUnlocked = masteredChapters >= 1,
                progressLabel = "${minOf(masteredChapters, 1)}/1 chapter"
            ),
            MilestoneBadgeState(
                id = MilestoneId.TEN_HOURS_STUDY,
                title = "10 Hours Studied",
                description = "Record 10h of study",
                isUnlocked = totalStudyMinutes >= TEN_HOURS_MINUTES,
                progressLabel = "${String.format(Locale.US, "%.1f", minOf(totalHours, 10f))}/10.0h"
            )
        )
    }

    /**
     * Returns Pair(currentStreak, longestStreak) derived strictly from [studyLogs] dates
     * that have positive total minutes studied.
     * Current streak remains alive during [today] if [today] or yesterday has study logs.
     */
    fun calculateStreakFromLogs(
        studyLogs: List<StudyLogEntity>,
        today: LocalDate = LocalDate.now()
    ): Pair<Int, Int> {
        val activeDates = studyLogs
            .groupBy { it.sessionDate }
            .mapNotNull { (dateStr, logs) ->
                val totalMinutes = logs.sumOf { it.sessionMinutes.coerceAtLeast(0) }
                if (totalMinutes > 0) parseLocalDateOrNull(dateStr) else null
            }
            .toSet()

        if (activeDates.isEmpty()) return 0 to 0

        val sortedDates = activeDates.sorted()
        var longest = 1
        var run = 1
        for (i in 1 until sortedDates.size) {
            if (sortedDates[i - 1].plusDays(1) == sortedDates[i]) {
                run++
                if (run > longest) longest = run
            } else {
                run = 1
            }
        }

        val anchor = when {
            today in activeDates -> today
            today.minusDays(1) in activeDates -> today.minusDays(1)
            else -> null
        }

        var current = 0
        if (anchor != null) {
            var cursor: LocalDate = anchor
            while (cursor in activeDates) {
                current++
                cursor = cursor.minusDays(1)
            }
        }

        return current to longest
    }

    /**
     * Reconciles streak state on app launch or date rollover:
     * - Keeps streak alive across a 1-day gap (yesterday -> today grace period).
     * - Resets stale current streak when 2+ days passed without activity.
     */
    fun reconcileProfileStreak(
        profile: UserProfileEntity,
        studyLogs: List<StudyLogEntity>,
        today: LocalDate = LocalDate.now()
    ): UserProfileEntity {
        val (logCurrent, logLongest) = calculateStreakFromLogs(studyLogs, today)
        val lastActive = parseLocalDateOrNull(profile.lastActiveDate)
        val daysSinceLastActive = lastActive?.let { ChronoUnit.DAYS.between(it, today) }

        val nextCurrent = when {
            daysSinceLastActive == null -> logCurrent
            daysSinceLastActive in 0L..1L -> maxOf(profile.streakCurrent, logCurrent)
            daysSinceLastActive > 1L -> logCurrent
            else -> maxOf(profile.streakCurrent, logCurrent)
        }
        val nextLongest = maxOf(profile.streakLongest, nextCurrent, logLongest)

        return profile.copy(
            streakCurrent = nextCurrent,
            streakLongest = nextLongest
        )
    }

    /**
     * Updates streak when study activity is recorded on [activityDate].
     * Same-day activity never inflates streak twice; consecutive-day activity increments by 1.
     */
    fun applyStreakOnStudyRecorded(
        profile: UserProfileEntity,
        studyLogs: List<StudyLogEntity>,
        activityDate: LocalDate = LocalDate.now()
    ): UserProfileEntity {
        val (logCurrent, logLongest) = calculateStreakFromLogs(studyLogs, activityDate)
        val lastActive = parseLocalDateOrNull(profile.lastActiveDate)
        val diff = lastActive?.let { ChronoUnit.DAYS.between(it, activityDate) }

        val nextCurrent = when {
            diff == null -> maxOf(1, logCurrent)
            diff == 0L -> maxOf(if (profile.streakCurrent <= 0) 1 else profile.streakCurrent, logCurrent)
            diff == 1L -> maxOf(profile.streakCurrent + 1, logCurrent)
            diff > 1L -> maxOf(1, logCurrent)
            else -> maxOf(profile.streakCurrent, logCurrent)
        }
        val nextLongest = maxOf(profile.streakLongest, nextCurrent, logLongest)
        val nextLastActive = if (lastActive == null || !activityDate.isBefore(lastActive)) {
            activityDate.toString()
        } else {
            profile.lastActiveDate
        }

        return profile.copy(
            streakCurrent = nextCurrent,
            streakLongest = nextLongest,
            lastActiveDate = nextLastActive
        )
    }

    /**
     * Reverts same-day streak increment if unchecking a task removes all study logs for [today].
     */
    fun applyStreakAfterLogRemoval(
        profile: UserProfileEntity,
        remainingLogs: List<StudyLogEntity>,
        today: LocalDate = LocalDate.now()
    ): UserProfileEntity {
        val (logCurrent, logLongest) = calculateStreakFromLogs(remainingLogs, today)
        val todayStr = today.toString()
        val hasTodayLogs = remainingLogs.any { it.sessionDate == todayStr && it.sessionMinutes > 0 }

        if (hasTodayLogs) {
            val nextCurrent = maxOf(profile.streakCurrent, logCurrent)
            return profile.copy(
                streakCurrent = nextCurrent,
                streakLongest = maxOf(profile.streakLongest, nextCurrent, logLongest)
            )
        }

        if (profile.lastActiveDate == todayStr) {
            val yesterdayStr = today.minusDays(1).toString()
            return profile.copy(
                streakCurrent = logCurrent,
                streakLongest = maxOf(profile.streakLongest, logLongest),
                lastActiveDate = if (logCurrent > 0) yesterdayStr else ""
            )
        }

        return profile.copy(
            streakLongest = maxOf(profile.streakLongest, logLongest)
        )
    }

    private fun parseLocalDateOrNull(value: String): LocalDate? {
        if (value.isBlank()) return null
        return runCatching { LocalDate.parse(value.trim()) }.getOrNull()
    }
}

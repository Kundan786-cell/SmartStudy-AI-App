package com.example.data.repository

import com.example.data.model.StudyLogEntity
import com.example.data.model.TaskEntity
import com.example.data.model.UserProfileEntity
import java.time.LocalDate
import java.time.temporal.ChronoUnit

object StudyStatsCalculator {

    /**
     * Computes total studied minutes without double-counting:
     * - Sums all recorded [studyLogs] (each task completion or Pomodoro session logs once).
     * - Falls back to [tasks] only for COMPLETED tasks that have no matching entry in [studyLogs]
     *   (preserves backward compatibility for legacy or pre-seeded completed tasks).
     */
    fun calculateTotalStudyMinutes(
        tasks: List<TaskEntity>,
        studyLogs: List<StudyLogEntity>
    ): Int {
        val loggedMinutes = studyLogs.sumOf { it.sessionMinutes.coerceAtLeast(0) }
        val loggedTaskIds = studyLogs.mapNotNull { it.taskId }.toHashSet()
        val unloggedCompletedMinutes = tasks
            .filter { it.status == "COMPLETED" && it.id !in loggedTaskIds }
            .sumOf { task ->
                val minutes = if (task.actualMinutesSpent > 0) task.actualMinutesSpent else task.estimatedMinutes
                minutes.coerceAtLeast(0)
            }
        return loggedMinutes + unloggedCompletedMinutes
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

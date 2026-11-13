package com.example.data.repository

import com.example.data.model.TaskEntity
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter

sealed class TaskValidationResult {
    data class Valid(
        val title: String,
        val description: String,
        val subjectId: String,
        val taskType: String,
        val priority: String,
        val scheduledDate: String,
        val scheduledStartTime: String,
        val estimatedMinutes: Int
    ) : TaskValidationResult()

    data class Invalid(val errors: List<String>) : TaskValidationResult()
}

object TaskPlannerManager {

    val ALLOWED_PRIORITIES = listOf("LOW", "MEDIUM", "HIGH", "CRITICAL")
    val ALLOWED_TASK_TYPES = listOf("THEORY", "PROBLEM_SOLVING", "REVISION", "MOCK_TEST")
    private val TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

    fun parseTimeComponents(timeStr: String?): Pair<Int, Int>? {
        if (timeStr.isNullOrBlank()) return null
        val parts = timeStr.trim().split(":")
        if (parts.size != 2) return null
        val hour = parts[0].toIntOrNull() ?: return null
        val minute = parts[1].toIntOrNull() ?: return null
        if (hour !in 0..23 || minute !in 0..59) return null
        return hour to minute
    }

    fun formatTime(hour: Int, minute: Int): String {
        val safeHour = hour.coerceIn(0, 23)
        val safeMinute = minute.coerceIn(0, 59)
        return String.format("%02d:%02d", safeHour, safeMinute)
    }

    fun normalizeTimeOrNull(timeStr: String?): String? {
        val (h, m) = parseTimeComponents(timeStr) ?: return null
        return formatTime(h, m)
    }

    fun normalizeTimeOrDefault(timeStr: String?, fallback: String): String {
        return normalizeTimeOrNull(timeStr)
            ?: normalizeTimeOrNull(fallback)
            ?: defaultDynamicTime()
    }

    fun defaultDynamicTime(now: LocalTime = LocalTime.now()): String {
        return now.withSecond(0).withNano(0).format(TIME_FORMATTER)
    }

    fun validateTaskInput(
        title: String,
        description: String,
        subjectId: String,
        taskType: String,
        priority: String,
        scheduledDate: String,
        scheduledStartTime: String,
        estimatedMinutes: Int,
        endTime: String? = null
    ): TaskValidationResult {
        val errors = mutableListOf<String>()

        val cleanTitle = title.trim()
        if (cleanTitle.isEmpty()) {
            errors.add("Task title is required.")
        }

        val cleanSubjectId = subjectId.trim()
        if (cleanSubjectId.isEmpty()) {
            errors.add("Subject is required.")
        }

        val cleanType = taskType.trim().uppercase()
        if (cleanType !in ALLOWED_TASK_TYPES) {
            errors.add("Invalid task type.")
        }

        val cleanPriority = priority.trim().uppercase()
        if (cleanPriority !in ALLOWED_PRIORITIES) {
            errors.add("Priority must be LOW, MEDIUM, HIGH, or CRITICAL.")
        }

        val parsedDate = runCatching { LocalDate.parse(scheduledDate.trim()) }.getOrNull()
        if (parsedDate == null) {
            errors.add("Valid date (YYYY-MM-DD) is required.")
        }

        val startComponents = parseTimeComponents(scheduledStartTime)
        if (startComponents == null) {
            errors.add("Valid start time (00:00 to 23:59) is required.")
        }

        var resolvedMinutes = estimatedMinutes
        if (endTime != null) {
            val endComponents = parseTimeComponents(endTime)
            if (endComponents == null) {
                errors.add("Valid end time (00:00 to 23:59) is required.")
            } else if (startComponents != null) {
                val startTotal = startComponents.first * 60 + startComponents.second
                val endTotal = endComponents.first * 60 + endComponents.second
                val rangeMinutes = endTotal - startTotal
                if (rangeMinutes <= 0) {
                    errors.add("End time must be after start time.")
                } else if (rangeMinutes > 720) {
                    errors.add("Task duration cannot exceed 12 hours (720 minutes).")
                } else {
                    resolvedMinutes = rangeMinutes
                }
            }
        } else {
            if (estimatedMinutes <= 0 || estimatedMinutes > 720) {
                errors.add("Allocated duration must be between 1 and 720 minutes.")
            }
        }

        return if (errors.isNotEmpty()) {
            TaskValidationResult.Invalid(errors)
        } else {
            val (h, m) = startComponents!!
            TaskValidationResult.Valid(
                title = cleanTitle,
                description = description.trim(),
                subjectId = cleanSubjectId,
                taskType = cleanType,
                priority = cleanPriority,
                scheduledDate = parsedDate!!.toString(),
                scheduledStartTime = formatTime(h, m),
                estimatedMinutes = resolvedMinutes
            )
        }
    }

    fun buildNewTask(valid: TaskValidationResult.Valid): TaskEntity {
        return TaskEntity(
            subjectId = valid.subjectId,
            title = valid.title,
            description = valid.description,
            taskType = valid.taskType,
            priority = valid.priority,
            status = "PENDING",
            scheduledDate = valid.scheduledDate,
            scheduledStartTime = valid.scheduledStartTime,
            estimatedMinutes = valid.estimatedMinutes
        )
    }

    /**
     * Updates editable fields on [existing] while strictly preserving primary key [TaskEntity.id],
     * completion history ([TaskEntity.status], [TaskEntity.completedAt]), tracked Pomodoro minutes
     * ([TaskEntity.actualMinutesSpent]), chapter/backlog references, and creation timestamp.
     */
    fun applyTaskEdit(existing: TaskEntity, valid: TaskValidationResult.Valid): TaskEntity {
        return existing.copy(
            subjectId = valid.subjectId,
            title = valid.title,
            description = valid.description,
            taskType = valid.taskType,
            priority = valid.priority,
            scheduledDate = valid.scheduledDate,
            scheduledStartTime = valid.scheduledStartTime,
            estimatedMinutes = valid.estimatedMinutes
        )
    }

    /**
     * Returns tasks matching exact [date] and [hour] (0..23), sorted chronologically by minute then id.
     */
    fun tasksForHourSlot(
        tasks: List<TaskEntity>,
        date: String,
        hour: Int
    ): List<TaskEntity> {
        return tasks
            .asSequence()
            .filter { it.scheduledDate == date }
            .mapNotNull { task ->
                val components = parseTimeComponents(task.scheduledStartTime) ?: return@mapNotNull null
                if (components.first == hour) task to components.second else null
            }
            .sortedWith(compareBy<Pair<TaskEntity, Int>> { it.second }.thenBy { it.first.id })
            .map { it.first }
            .toList()
    }

    /**
     * Returns any tasks scheduled on [date] that lack a valid HH:mm time so they are never hidden.
     */
    fun tasksWithFlexibleTime(
        tasks: List<TaskEntity>,
        date: String
    ): List<TaskEntity> {
        return tasks
            .filter { it.scheduledDate == date && parseTimeComponents(it.scheduledStartTime) == null }
            .sortedBy { it.id }
    }

    /**
     * Sorts tasks by [TaskEntity.scheduledDate] descending, then numerically by parsed
     * [TaskEntity.scheduledStartTime] ascending (supporting legacy unpadded "H:mm" values),
     * placing NULL or unparseable/flexible times after timed tasks on the same date, and
     * breaking ties by [TaskEntity.id] descending. Preserves all task records unchanged.
     */
    fun sortTasksChronologically(tasks: List<TaskEntity>): List<TaskEntity> {
        return tasks.sortedWith { a, b ->
            val dateA = runCatching { LocalDate.parse(a.scheduledDate.trim()) }.getOrNull()
            val dateB = runCatching { LocalDate.parse(b.scheduledDate.trim()) }.getOrNull()
            val dateCmp = when {
                dateA != null && dateB != null -> dateB.compareTo(dateA)
                dateA != null -> -1
                dateB != null -> 1
                else -> b.scheduledDate.compareTo(a.scheduledDate)
            }
            if (dateCmp != 0) return@sortedWith dateCmp

            val minsA = parseTimeComponents(a.scheduledStartTime)?.let { (h, m) -> h * 60 + m } ?: Int.MAX_VALUE
            val minsB = parseTimeComponents(b.scheduledStartTime)?.let { (h, m) -> h * 60 + m } ?: Int.MAX_VALUE
            val timeCmp = minsA.compareTo(minsB)
            if (timeCmp != 0) return@sortedWith timeCmp

            b.id.compareTo(a.id)
        }
    }
}

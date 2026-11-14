package com.example.data.repository

import com.example.data.model.BacklogEntity
import com.example.data.model.StudyLogEntity
import com.example.data.model.TaskEntity
import com.example.data.model.UserProfileEntity
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.roundToInt

data class BacklogPlanItem(
    val backlogId: String,
    val dayOffset: Int,
    val dateString: String,
    val subjectId: String,
    val topicTitle: String,
    val allocatedMinutes: Int,
    val startTime: String,
    val recommendedSlot: String,
    val priority: String,
    val rescheduleTaskId: Long? = null
)

data class UnscheduledBacklogItem(
    val backlogId: String,
    val subjectId: String,
    val topicTitle: String,
    val unscheduledMinutes: Int,
    val reason: String
)

data class DailyWorkloadSummary(
    val dateString: String,
    val dayOffset: Int,
    val plannedMinutes: Int,
    val sessionCount: Int
)

data class BacklogRecoveryPlanResult(
    val scheduledItems: List<BacklogPlanItem> = emptyList(),
    val unscheduledItems: List<UnscheduledBacklogItem> = emptyList(),
    val dailyWorkloads: List<DailyWorkloadSummary> = emptyList(),
    val totalPlannedMinutes: Int = 0,
    val totalUnscheduledMinutes: Int = 0,
    val conflictSkippedSlotsCount: Int = 0,
    val warningMessage: String? = null,
    val missedTaskIdsByBacklog: Map<String, List<Long>> = emptyMap(),
    val planningDate: String = LocalDate.now().toString()
)

sealed class BacklogValidationResult {
    data class Valid(
        val subjectId: String,
        val chapterName: String,
        val topicTitle: String,
        val urgency: String,
        val difficulty: String,
        val estimatedHoursToClear: Float,
        val createdReason: String
    ) : BacklogValidationResult()

    data class Invalid(val errors: List<String>) : BacklogValidationResult()
}

data class BacklogCommitResult(
    val createdTasksCount: Int = 0,
    val rescheduledTasksCount: Int = 0,
    val reconciledMissedTasksCount: Int = 0,
    val skippedDuplicatesCount: Int = 0,
    val failedItemsCount: Int = 0,
    val scheduledBacklogsCount: Int = 0,
    val partiallyConvertedBacklogsCount: Int = 0,
    val errorMessages: List<String> = emptyList()
) {
    val hasPartialFailure: Boolean get() = failedItemsCount > 0
}

interface BacklogCommitStore {
    suspend fun <T> withBacklogTransaction(block: suspend () -> T): T
    suspend fun getBacklogById(backlogId: String): BacklogEntity?
    suspend fun getTasksForBacklog(backlogId: String): List<TaskEntity>
    suspend fun getTaskById(taskId: Long): TaskEntity?
    suspend fun updateTask(task: TaskEntity)
    suspend fun getLogsForTask(taskId: Long): List<StudyLogEntity>
    suspend fun insertTask(task: TaskEntity): Long
    suspend fun updateBacklog(backlog: BacklogEntity)
}

interface StudyTaskSyncStore {
    suspend fun <T> withTransaction(block: suspend () -> T): T
    suspend fun getTaskById(taskId: Long): TaskEntity?
    suspend fun updateTask(task: TaskEntity)
    suspend fun deleteTask(task: TaskEntity)
    suspend fun getLogsForTask(taskId: Long): List<StudyLogEntity>
    suspend fun getAllLogs(): List<StudyLogEntity>
    suspend fun insertLog(log: StudyLogEntity)
    suspend fun detachLogsFromTask(taskId: Long)
    suspend fun deleteLogsForTask(taskId: Long)
    suspend fun getProfile(): UserProfileEntity?
    suspend fun saveProfile(profile: UserProfileEntity)
    suspend fun getBacklogById(backlogId: String): BacklogEntity?
    suspend fun getTasksForBacklog(backlogId: String): List<TaskEntity>
    suspend fun updateBacklog(backlog: BacklogEntity)
}

object BacklogRecoveryManager {

    val ALLOWED_URGENCIES = listOf("CRITICAL", "HIGH", "MODERATE")
    val ALLOWED_DIFFICULTIES = listOf("EASY", "MODERATE", "HARD")
    val ALLOWED_REASONS = listOf("MISSED_DEADLINE", "UNATTENDED_COACHING", "MANUAL_ENTRY")

    const val DEFAULT_PRODUCTIVE_SLOTS = "EARLY_MORNING,EVENING,LATE_NIGHT"
    const val DEFAULT_MAX_PLANNING_DAYS = 60
    private const val MIN_CHUNK_MINUTES = 15

    private data class SlotCandidate(
        val startTime: String,
        val startMinutesFromMidnight: Int,
        val displayName: String
    )

    private val SLOT_WINDOWS: Map<String, List<SlotCandidate>> = mapOf(
        "EARLY_MORNING" to listOf(
            SlotCandidate("06:00", 6 * 60, "Early Morning"),
            SlotCandidate("07:00", 7 * 60, "Early Morning"),
            SlotCandidate("05:00", 5 * 60, "Early Morning")
        ),
        "MORNING" to listOf(
            SlotCandidate("09:00", 9 * 60, "Morning"),
            SlotCandidate("10:00", 10 * 60, "Morning"),
            SlotCandidate("11:00", 11 * 60, "Morning")
        ),
        "AFTERNOON" to listOf(
            SlotCandidate("14:00", 14 * 60, "Afternoon"),
            SlotCandidate("15:00", 15 * 60, "Afternoon"),
            SlotCandidate("16:00", 16 * 60, "Afternoon")
        ),
        "EVENING" to listOf(
            SlotCandidate("18:00", 18 * 60, "Evening"),
            SlotCandidate("19:00", 19 * 60, "Evening"),
            SlotCandidate("20:00", 20 * 60, "Evening")
        ),
        "LATE_NIGHT" to listOf(
            SlotCandidate("21:00", 21 * 60, "Late Night"),
            SlotCandidate("22:00", 22 * 60, "Late Night"),
            SlotCandidate("23:00", 23 * 60, "Late Night")
        )
    )

    fun validateBacklogInput(
        subjectId: String,
        chapterName: String,
        topicTitle: String,
        urgency: String,
        difficulty: String,
        estimatedHours: Float,
        createdReason: String
    ): BacklogValidationResult {
        val errors = mutableListOf<String>()

        val cleanSubject = subjectId.trim()
        if (cleanSubject.isEmpty()) {
            errors.add("Subject is required.")
        }

        val cleanChapter = chapterName.trim()
        if (cleanChapter.isEmpty()) {
            errors.add("Chapter name is required.")
        }

        val cleanTopic = topicTitle.trim()
        if (cleanTopic.isEmpty()) {
            errors.add("Specific topic or weak area is required.")
        }

        val cleanUrgency = urgency.trim().uppercase()
        if (cleanUrgency !in ALLOWED_URGENCIES) {
            errors.add("Urgency must be CRITICAL, HIGH, or MODERATE.")
        }

        val cleanDifficulty = difficulty.trim().uppercase()
        if (cleanDifficulty !in ALLOWED_DIFFICULTIES) {
            errors.add("Difficulty must be EASY, MODERATE, or HARD.")
        }

        val cleanReason = createdReason.trim().uppercase()
        if (cleanReason !in ALLOWED_REASONS) {
            errors.add("Please select a valid backlog reason.")
        }

        if (estimatedHours.isNaN() || estimatedHours < 0.5f || estimatedHours > 50f) {
            errors.add("Estimated hours must be between 0.5 and 50.0 hours.")
        }

        return if (errors.isNotEmpty()) {
            BacklogValidationResult.Invalid(errors)
        } else {
            val roundedHours = (estimatedHours * 2f).roundToInt() / 2f
            BacklogValidationResult.Valid(
                subjectId = cleanSubject,
                chapterName = cleanChapter,
                topicTitle = cleanTopic,
                urgency = cleanUrgency,
                difficulty = cleanDifficulty,
                estimatedHoursToClear = roundedHours,
                createdReason = cleanReason
            )
        }
    }

    fun buildBacklogEntity(
        valid: BacklogValidationResult.Valid,
        id: String = "bl_${System.currentTimeMillis()}",
        createdAt: Long = System.currentTimeMillis()
    ): BacklogEntity {
        return BacklogEntity(
            id = id,
            subjectId = valid.subjectId,
            chapterName = valid.chapterName,
            topicTitle = valid.topicTitle,
            urgency = valid.urgency,
            difficulty = valid.difficulty,
            estimatedHoursToClear = valid.estimatedHoursToClear,
            recoveredHours = 0f,
            status = "UNRESOLVED",
            scheduledRecoveryDate = null,
            createdReason = valid.createdReason,
            createdAt = createdAt
        )
    }

    fun remainingMinutesForBacklog(backlog: BacklogEntity): Int {
        val remainingHours = (backlog.estimatedHoursToClear - backlog.recoveredHours).coerceAtLeast(0f)
        return (remainingHours * 60f).roundToInt()
    }

    fun mapUrgencyToTaskPriority(urgency: String): String = when (urgency.trim().uppercase()) {
        "CRITICAL" -> "CRITICAL"
        "HIGH" -> "HIGH"
        else -> "MEDIUM"
    }

    private fun urgencyRank(urgency: String): Int = when (urgency.trim().uppercase()) {
        "CRITICAL" -> 0
        "HIGH" -> 1
        "MODERATE" -> 2
        else -> 3
    }

    private fun difficultyRank(difficulty: String): Int = when (difficulty.trim().uppercase()) {
        "HARD" -> 0
        "MODERATE" -> 1
        "EASY" -> 2
        else -> 3
    }

    private fun preferredSessionChunkMinutes(difficulty: String): Int = when (difficulty.trim().uppercase()) {
        "HARD" -> 45
        else -> 60
    }

    private fun parseTaskDateOrNull(dateStr: String): LocalDate? =
        runCatching { LocalDate.parse(dateStr.trim()) }.getOrNull()

    fun isOverdueActiveBacklogTask(task: TaskEntity, startDate: LocalDate): Boolean {
        if (task.backlogReferenceId.isNullOrBlank()) return false
        if (task.status != "PENDING" && task.status != "IN_PROGRESS") return false
        val parsedDate = parseTaskDateOrNull(task.scheduledDate) ?: return false
        return parsedDate.isBefore(startDate)
    }

    fun shouldMarkOverduePendingAsMissed(
        task: TaskEntity,
        startDate: LocalDate,
        taskIdsWithStudyLogs: Set<Long> = emptySet(),
        loggedMinutesByTaskId: Map<Long, Int> = emptyMap()
    ): Boolean {
        if (!isOverdueActiveBacklogTask(task, startDate)) return false
        if (task.status != "PENDING") return false
        if (task.actualMinutesSpent > 0) return false
        if (task.id in taskIdsWithStudyLogs) return false
        if ((loggedMinutesByTaskId[task.id] ?: 0) > 0) return false
        return true
    }

    private fun remainingTaskMinutesForSlot(
        task: TaskEntity,
        loggedMinutesByTaskId: Map<Long, Int>
    ): Int {
        val recorded = maxOf(
            task.actualMinutesSpent.coerceAtLeast(0),
            loggedMinutesByTaskId[task.id]?.coerceAtLeast(0) ?: 0
        )
        val remaining = (task.estimatedMinutes.coerceAtLeast(0) - recorded).coerceAtLeast(0)
        return if (remaining > 0) remaining else MIN_CHUNK_MINUTES
    }

    fun remainingUnscheduledMinutesForBacklog(
        backlog: BacklogEntity,
        existingTasks: List<TaskEntity> = emptyList(),
        startDate: LocalDate = LocalDate.now(),
        taskIdsWithStudyLogs: Set<Long> = emptySet(),
        loggedMinutesByTaskId: Map<Long, Int> = emptyMap()
    ): Int {
        if (backlog.status == "CLEARED") return 0
        val baseRemaining = remainingMinutesForBacklog(backlog)
        if (baseRemaining <= 0) return 0
        val alreadyScheduledPending = existingTasks
            .filter { task ->
                task.backlogReferenceId == backlog.id &&
                    (task.status == "PENDING" || task.status == "IN_PROGRESS") &&
                    !shouldMarkOverduePendingAsMissed(
                        task = task,
                        startDate = startDate,
                        taskIdsWithStudyLogs = taskIdsWithStudyLogs,
                        loggedMinutesByTaskId = loggedMinutesByTaskId
                    )
            }
            .sumOf { task ->
                maxOf(
                    task.estimatedMinutes.coerceAtLeast(0),
                    task.actualMinutesSpent.coerceAtLeast(0),
                    loggedMinutesByTaskId[task.id]?.coerceAtLeast(0) ?: 0
                )
            }
        return (baseRemaining - alreadyScheduledPending).coerceAtLeast(0)
    }

    /**
     * Generates a realistic backlog recovery plan prioritizing urgency & difficulty,
     * respecting [dailyBufferHours], [productiveTimeSlotsCsv], and [existingTasks] slot conflicts,
     * without truncating at 10 days or inventing student availability.
     *
     * Overdue recovery tasks (`scheduledDate < startDate`):
     * - `PENDING` tasks with 0 actual minutes and no study logs are queued in [BacklogRecoveryPlanResult.missedTaskIdsByBacklog]
     *   to be marked `MISSED` only when the plan is committed (never mutated during preview).
     * - `IN_PROGRESS` tasks or tasks with recorded study time (`actualMinutesSpent > 0` or historical logs)
     *   are scheduled via `rescheduleTaskId` so their ID, `actualMinutesSpent`, and logs are preserved without duplication.
     */
    fun generateRecoveryPlan(
        backlogs: List<BacklogEntity>,
        dailyBufferHours: Float,
        productiveTimeSlotsCsv: String = DEFAULT_PRODUCTIVE_SLOTS,
        existingTasks: List<TaskEntity> = emptyList(),
        startDate: LocalDate = LocalDate.now(),
        maxPlanningDays: Int = DEFAULT_MAX_PLANNING_DAYS,
        taskIdsWithStudyLogs: Set<Long> = emptySet(),
        loggedMinutesByTaskId: Map<Long, Int> = emptyMap()
    ): BacklogRecoveryPlanResult {
        val missedTaskIdsByBacklog = mutableMapOf<String, List<Long>>()
        val rescheduleTasksByBacklog = mutableMapOf<String, List<TaskEntity>>()

        for (backlog in backlogs) {
            if (backlog.status == "CLEARED") continue
            val missedForBacklog = existingTasks
                .filter { task ->
                    task.backlogReferenceId == backlog.id &&
                        shouldMarkOverduePendingAsMissed(
                            task = task,
                            startDate = startDate,
                            taskIdsWithStudyLogs = taskIdsWithStudyLogs,
                            loggedMinutesByTaskId = loggedMinutesByTaskId
                        )
                }
                .map { it.id }
            if (missedForBacklog.isNotEmpty()) {
                missedTaskIdsByBacklog[backlog.id] = missedForBacklog
            }

            if (remainingMinutesForBacklog(backlog) > 0) {
                val toReschedule = existingTasks
                    .filter { task ->
                        task.backlogReferenceId == backlog.id &&
                            isOverdueActiveBacklogTask(task, startDate) &&
                            !shouldMarkOverduePendingAsMissed(
                                task = task,
                                startDate = startDate,
                                taskIdsWithStudyLogs = taskIdsWithStudyLogs,
                                loggedMinutesByTaskId = loggedMinutesByTaskId
                            )
                    }
                    .sortedWith(compareBy<TaskEntity> { it.scheduledDate }.thenBy { it.id })
                if (toReschedule.isNotEmpty()) {
                    rescheduleTasksByBacklog[backlog.id] = toReschedule
                }
            }
        }

        val remainingByBacklogId = backlogs.associate { backlog ->
            backlog.id to remainingUnscheduledMinutesForBacklog(
                backlog = backlog,
                existingTasks = existingTasks,
                startDate = startDate,
                taskIdsWithStudyLogs = taskIdsWithStudyLogs,
                loggedMinutesByTaskId = loggedMinutesByTaskId
            )
        }
        val activeBacklogs = backlogs
            .filter { backlog ->
                backlog.status != "CLEARED" &&
                    remainingMinutesForBacklog(backlog) > 0 &&
                    ((remainingByBacklogId[backlog.id] ?: 0) > 0 ||
                        rescheduleTasksByBacklog[backlog.id].orEmpty().isNotEmpty())
            }
            .sortedWith(
                compareBy<BacklogEntity>(
                    { urgencyRank(it.urgency) },
                    { difficultyRank(it.difficulty) },
                    { it.createdAt },
                    { it.id }
                )
            )

        if (activeBacklogs.isEmpty()) {
            return BacklogRecoveryPlanResult(
                missedTaskIdsByBacklog = missedTaskIdsByBacklog,
                planningDate = startDate.toString()
            )
        }

        val dailyBufferMinutes = if (dailyBufferHours.isNaN() || dailyBufferHours <= 0f) {
            0
        } else {
            (dailyBufferHours * 60f).roundToInt()
        }

        fun totalNeededMinutesForBacklog(backlogId: String): Int {
            val newMinutes = remainingByBacklogId[backlogId] ?: 0
            val rescheduleMinutes = rescheduleTasksByBacklog[backlogId]
                .orEmpty()
                .sumOf { remainingTaskMinutesForSlot(it, loggedMinutesByTaskId) }
            return newMinutes + rescheduleMinutes
        }

        if (dailyBufferMinutes < MIN_CHUNK_MINUTES) {
            val unscheduled = activeBacklogs.map { backlog ->
                UnscheduledBacklogItem(
                    backlogId = backlog.id,
                    subjectId = backlog.subjectId,
                    topicTitle = "${backlog.chapterName}: ${backlog.topicTitle}",
                    unscheduledMinutes = totalNeededMinutesForBacklog(backlog.id),
                    reason = "Daily recovery buffer is 0h (increase buffer to at least 0.5h/day)."
                )
            }
            return BacklogRecoveryPlanResult(
                scheduledItems = emptyList(),
                unscheduledItems = unscheduled,
                totalUnscheduledMinutes = unscheduled.sumOf { it.unscheduledMinutes },
                warningMessage = "No recovery sessions could be scheduled because daily buffer hours are set to 0.",
                missedTaskIdsByBacklog = missedTaskIdsByBacklog,
                planningDate = startDate.toString()
            )
        }

        val slotCandidates = productiveTimeSlotsCsv
            .split(",")
            .map { it.trim().uppercase() }
            .filter { it.isNotEmpty() }
            .distinct()
            .flatMap { key -> SLOT_WINDOWS[key].orEmpty() }
            .sortedBy { it.startMinutesFromMidnight }

        if (slotCandidates.isEmpty()) {
            val unscheduled = activeBacklogs.map { backlog ->
                UnscheduledBacklogItem(
                    backlogId = backlog.id,
                    subjectId = backlog.subjectId,
                    topicTitle = "${backlog.chapterName}: ${backlog.topicTitle}",
                    unscheduledMinutes = totalNeededMinutesForBacklog(backlog.id),
                    reason = "No valid productive time slots are configured."
                )
            }
            return BacklogRecoveryPlanResult(
                scheduledItems = emptyList(),
                unscheduledItems = unscheduled,
                totalUnscheduledMinutes = unscheduled.sumOf { it.unscheduledMinutes },
                warningMessage = "No productive study slots configured; unable to place sessions.",
                missedTaskIdsByBacklog = missedTaskIdsByBacklog,
                planningDate = startDate.toString()
            )
        }

        if (maxPlanningDays <= 0) {
            val unscheduled = activeBacklogs.map { backlog ->
                UnscheduledBacklogItem(
                    backlogId = backlog.id,
                    subjectId = backlog.subjectId,
                    topicTitle = "${backlog.chapterName}: ${backlog.topicTitle}",
                    unscheduledMinutes = totalNeededMinutesForBacklog(backlog.id),
                    reason = "No planning days available in scheduling horizon."
                )
            }
            return BacklogRecoveryPlanResult(
                scheduledItems = emptyList(),
                unscheduledItems = unscheduled,
                totalUnscheduledMinutes = unscheduled.sumOf { it.unscheduledMinutes },
                warningMessage = "Planning horizon has 0 available days.",
                missedTaskIdsByBacklog = missedTaskIdsByBacklog,
                planningDate = startDate.toString()
            )
        }

        // Track occupied minute intervals [start, end) per date from existing active tasks & newly scheduled chunks
        val occupiedByDate = mutableMapOf<String, MutableList<IntRange>>()
        for (task in existingTasks) {
            if (task.status == "MISSED") continue
            if (isOverdueActiveBacklogTask(task, startDate)) continue
            val (h, m) = TaskPlannerManager.parseTimeComponents(task.scheduledStartTime) ?: continue
            val duration = task.estimatedMinutes.coerceAtLeast(15)
            val startMin = h * 60 + m
            val endMin = (startMin + duration).coerceAtMost(24 * 60)
            occupiedByDate.getOrPut(task.scheduledDate) { mutableListOf() }.add(startMin until endMin)
        }

        val remainingBufferByDayOffset = mutableMapOf<Int, Int>()
        val scheduledItems = mutableListOf<BacklogPlanItem>()
        val unscheduledItems = mutableListOf<UnscheduledBacklogItem>()
        var conflictSkippedCount = 0

        for (backlog in activeBacklogs) {
            val topicDisplay = "${backlog.chapterName}: ${backlog.topicTitle}"
            val taskPriority = mapUrgencyToTaskPriority(backlog.urgency)
            var unscheduledForBacklog = 0

            // 1. First reschedule existing overdue partial-progress / IN_PROGRESS tasks in-place
            val tasksToReschedule = rescheduleTasksByBacklog[backlog.id].orEmpty()
            for (overdueTask in tasksToReschedule) {
                val targetMinutes = remainingTaskMinutesForSlot(overdueTask, loggedMinutesByTaskId)
                var placed = false
                var dayOffset = 1
                while (dayOffset <= maxPlanningDays && !placed) {
                    val dayBufferLeft = remainingBufferByDayOffset.getOrPut(dayOffset) { dailyBufferMinutes }
                    val canFitDay = if (targetMinutes <= dailyBufferMinutes) {
                        dayBufferLeft >= targetMinutes
                    } else {
                        dayBufferLeft == dailyBufferMinutes
                    }
                    if (!canFitDay) {
                        dayOffset++
                        continue
                    }

                    val targetDate = startDate.plusDays(dayOffset.toLong()).format(DateTimeFormatter.ISO_LOCAL_DATE)
                    val dayOccupied = occupiedByDate.getOrPut(targetDate) { mutableListOf() }

                    for (candidate in slotCandidates) {
                        val candStart = candidate.startMinutesFromMidnight
                        val candEnd = candStart + targetMinutes
                        if (candEnd > 24 * 60) continue

                        val overlapsExisting = dayOccupied.any { existing ->
                            candStart < existing.last + 1 && existing.first < candEnd
                        }
                        if (overlapsExisting) {
                            conflictSkippedCount++
                            continue
                        }

                        dayOccupied.add(candStart until candEnd)
                        remainingBufferByDayOffset[dayOffset] = (dayBufferLeft - targetMinutes).coerceAtLeast(0)
                        scheduledItems.add(
                            BacklogPlanItem(
                                backlogId = backlog.id,
                                dayOffset = dayOffset,
                                dateString = targetDate,
                                subjectId = backlog.subjectId,
                                topicTitle = topicDisplay,
                                allocatedMinutes = targetMinutes,
                                startTime = candidate.startTime,
                                recommendedSlot = "${candidate.startTime} - ${candidate.displayName}",
                                priority = taskPriority,
                                rescheduleTaskId = overdueTask.id
                            )
                        )
                        placed = true
                        break
                    }
                    dayOffset++
                }
                if (!placed) {
                    unscheduledForBacklog += targetMinutes
                }
            }

            // 2. Schedule any uncovered remaining minutes as new recovery chunks
            var remainingMinutes = remainingByBacklogId[backlog.id] ?: 0
            val maxChunk = preferredSessionChunkMinutes(backlog.difficulty)

            var dayOffset = 1
            while (remainingMinutes > 0 && dayOffset <= maxPlanningDays) {
                val dayBufferLeft = remainingBufferByDayOffset.getOrPut(dayOffset) { dailyBufferMinutes }
                if (dayBufferLeft < MIN_CHUNK_MINUTES) {
                    dayOffset++
                    continue
                }

                val targetDate = startDate.plusDays(dayOffset.toLong()).format(DateTimeFormatter.ISO_LOCAL_DATE)
                val dayOccupied = occupiedByDate.getOrPut(targetDate) { mutableListOf() }

                for (candidate in slotCandidates) {
                    val bufferLeftNow = remainingBufferByDayOffset[dayOffset] ?: 0
                    if (remainingMinutes <= 0 || bufferLeftNow < MIN_CHUNK_MINUTES) break

                    val chunkMinutes = minOf(remainingMinutes, bufferLeftNow, maxChunk)
                    val candStart = candidate.startMinutesFromMidnight
                    val candEnd = candStart + chunkMinutes
                    if (candEnd > 24 * 60) continue

                    val overlapsExisting = dayOccupied.any { existing ->
                        candStart < existing.last + 1 && existing.first < candEnd
                    }

                    if (overlapsExisting) {
                        conflictSkippedCount++
                        continue
                    }

                    dayOccupied.add(candStart until candEnd)
                    remainingBufferByDayOffset[dayOffset] = bufferLeftNow - chunkMinutes
                    remainingMinutes -= chunkMinutes

                    scheduledItems.add(
                        BacklogPlanItem(
                            backlogId = backlog.id,
                            dayOffset = dayOffset,
                            dateString = targetDate,
                            subjectId = backlog.subjectId,
                            topicTitle = topicDisplay,
                            allocatedMinutes = chunkMinutes,
                            startTime = candidate.startTime,
                            recommendedSlot = "${candidate.startTime} - ${candidate.displayName}",
                            priority = taskPriority,
                            rescheduleTaskId = null
                        )
                    )
                }

                dayOffset++
            }

            val totalRemainingUnscheduled = remainingMinutes + unscheduledForBacklog
            if (totalRemainingUnscheduled > 0) {
                val reason = if (conflictSkippedCount > 0) {
                    "Insufficient free capacity in $maxPlanningDays-day window (${totalRemainingUnscheduled}m left; existing slot conflicts & ${dailyBufferHours}h/day buffer cap)."
                } else {
                    "Exceeds $maxPlanningDays-day planning capacity at ${dailyBufferHours}h/day (${totalRemainingUnscheduled}m unscheduled)."
                }
                unscheduledItems.add(
                    UnscheduledBacklogItem(
                        backlogId = backlog.id,
                        subjectId = backlog.subjectId,
                        topicTitle = topicDisplay,
                        unscheduledMinutes = totalRemainingUnscheduled,
                        reason = reason
                    )
                )
            }
        }

        val dailyWorkloads = scheduledItems
            .groupBy { it.dateString to it.dayOffset }
            .map { (key, items) ->
                DailyWorkloadSummary(
                    dateString = key.first,
                    dayOffset = key.second,
                    plannedMinutes = items.sumOf { it.allocatedMinutes },
                    sessionCount = items.size
                )
            }
            .sortedBy { it.dayOffset }

        val totalPlanned = scheduledItems.sumOf { it.allocatedMinutes }
        val totalUnscheduled = unscheduledItems.sumOf { it.unscheduledMinutes }

        val warning = when {
            unscheduledItems.isNotEmpty() ->
                "${unscheduledItems.size} backlog topic(s) (${StudyStatsCalculator.formatCompactMinutes(totalUnscheduled)}) could not fit within the $maxPlanningDays-day planning horizon."
            conflictSkippedCount > 0 ->
                "Shifted around $conflictSkippedCount conflicting time slot(s) already booked in your schedule."
            else -> null
        }

        return BacklogRecoveryPlanResult(
            scheduledItems = scheduledItems,
            unscheduledItems = unscheduledItems,
            dailyWorkloads = dailyWorkloads,
            totalPlannedMinutes = totalPlanned,
            totalUnscheduledMinutes = totalUnscheduled,
            conflictSkippedSlotsCount = conflictSkippedCount,
            warningMessage = warning,
            missedTaskIdsByBacklog = missedTaskIdsByBacklog,
            planningDate = startDate.toString()
        )
    }

    fun buildTaskForPlanItem(item: BacklogPlanItem): TaskEntity {
        val normalizedTime = TaskPlannerManager.normalizeTimeOrNull(item.startTime)
            ?: TaskPlannerManager.normalizeTimeOrNull(item.recommendedSlot.substringBefore(" -"))
            ?: "06:00"

        return TaskEntity(
            subjectId = item.subjectId,
            title = "Backlog Recovery: ${item.topicTitle}",
            description = "Allocated catch-up slot (${item.recommendedSlot}). Target: clear concepts and 10 PYQs.",
            taskType = "REVISION",
            priority = if (item.priority in TaskPlannerManager.ALLOWED_PRIORITIES) item.priority else "HIGH",
            status = "PENDING",
            scheduledDate = item.dateString,
            scheduledStartTime = normalizedTime,
            estimatedMinutes = item.allocatedMinutes,
            isBacklog = true,
            backlogReferenceId = item.backlogId
        )
    }

    fun resolveEffectiveTaskMinutes(task: TaskEntity): Int {
        return (if (task.actualMinutesSpent > 0) task.actualMinutesSpent else task.estimatedMinutes)
            .coerceAtLeast(0)
    }

    private fun withUpdatedRecoveredHours(
        backlog: BacklogEntity,
        nextRecovered: Float,
        remainingActiveTasksCount: Int
    ): BacklogEntity {
        val safeRecovered = nextRecovered.coerceAtLeast(0f)
        val isCleared = backlog.estimatedHoursToClear <= 0f ||
            safeRecovered >= (backlog.estimatedHoursToClear - 0.001f)
        val normalizedRecovered = if (
            isCleared &&
            backlog.estimatedHoursToClear > 0f &&
            safeRecovered < backlog.estimatedHoursToClear
        ) {
            backlog.estimatedHoursToClear
        } else {
            safeRecovered
        }

        val nextStatus = when {
            isCleared -> "CLEARED"
            normalizedRecovered > 0.001f -> "PARTIALLY_RECOVERED"
            remainingActiveTasksCount > 0 -> "SCHEDULED"
            else -> "UNRESOLVED"
        }

        return backlog.copy(
            recoveredHours = normalizedRecovered,
            status = nextStatus
        )
    }

    /**
     * Updates [backlog.recoveredHours] and [backlog.status] when a linked recovery task
     * transitions to/from `"COMPLETED"`:
     * - Uses `actualMinutesSpent` when > 0, else `estimatedMinutes`.
     * - Marks status `"CLEARED"` once `recoveredHours >= estimatedHoursToClear`.
     * - Transitions `"SCHEDULED"` / `"UNRESOLVED"` -> `"PARTIALLY_RECOVERED"` when partially recovered.
     * - Reverts cleanly if a completed task is unchecked back to `"PENDING"`.
     */
    fun applyTaskCompletionToBacklog(
        backlog: BacklogEntity,
        task: TaskEntity,
        markingCompleted: Boolean,
        remainingActiveTasksCount: Int
    ): BacklogEntity {
        val effectiveMinutes = resolveEffectiveTaskMinutes(task)
        if (effectiveMinutes <= 0) return backlog

        val deltaHours = effectiveMinutes / 60f
        val nextRecovered = if (markingCompleted) {
            backlog.recoveredHours + deltaHours
        } else {
            (backlog.recoveredHours - deltaHours).coerceAtLeast(0f)
        }

        return withUpdatedRecoveredHours(backlog, nextRecovered, remainingActiveTasksCount)
    }

    /**
     * Applies only [additionalMinutes] from an additional Pomodoro session recorded
     * against an already-`COMPLETED` backlog task (never re-adding `actualMinutesSpent`).
     */
    fun applyAdditionalMinutesToBacklog(
        backlog: BacklogEntity,
        additionalMinutes: Int,
        remainingActiveTasksCount: Int
    ): BacklogEntity {
        if (additionalMinutes <= 0) return backlog
        val deltaHours = additionalMinutes / 60f
        return withUpdatedRecoveredHours(
            backlog = backlog,
            nextRecovered = backlog.recoveredHours + deltaHours,
            remainingActiveTasksCount = remainingActiveTasksCount
        )
    }

    suspend fun toggleTaskCompletion(
        store: StudyTaskSyncStore,
        task: TaskEntity,
        today: LocalDate = LocalDate.now()
    ) {
        store.withTransaction {
            val currentTask = store.getTaskById(task.id) ?: task
            val markingCompleted = currentTask.status != "COMPLETED"
            val newStatus = if (markingCompleted) "COMPLETED" else "PENDING"
            val completedTime = if (markingCompleted) System.currentTimeMillis() else null
            val updatedTask = currentTask.copy(status = newStatus, completedAt = completedTime)

            store.updateTask(updatedTask)

            if (markingCompleted) {
                val existingLogs = store.getLogsForTask(currentTask.id)
                if (existingLogs.isEmpty()) {
                    val minutes = if (currentTask.actualMinutesSpent > 0) {
                        currentTask.actualMinutesSpent
                    } else {
                        currentTask.estimatedMinutes
                    }
                    if (minutes > 0) {
                        store.insertLog(
                            StudyLogEntity(
                                taskId = currentTask.id,
                                subjectId = currentTask.subjectId,
                                sessionMinutes = minutes,
                                sessionDate = today.toString()
                            )
                        )
                        val profile = store.getProfile()
                        if (profile != null) {
                            val allLogs = store.getAllLogs()
                            store.saveProfile(
                                StudyStatsCalculator.applyStreakOnStudyRecorded(profile, allLogs, today)
                            )
                        }
                    }
                }
            } else if (currentTask.actualMinutesSpent == 0) {
                // Revert task-completion-only study log when task is unchecked (preserve real Pomodoro sessions)
                val existingLogs = store.getLogsForTask(currentTask.id)
                if (existingLogs.isNotEmpty()) {
                    store.deleteLogsForTask(currentTask.id)
                    val profile = store.getProfile()
                    if (profile != null) {
                        val remainingLogs = store.getAllLogs()
                        store.saveProfile(
                            StudyStatsCalculator.applyStreakAfterLogRemoval(profile, remainingLogs, today)
                        )
                    }
                }
            }

            val backlogId = currentTask.backlogReferenceId
            if (currentTask.isBacklog && !backlogId.isNullOrBlank()) {
                val linkedBacklog = store.getBacklogById(backlogId)
                if (linkedBacklog != null) {
                    val remainingActiveCount = store.getTasksForBacklog(backlogId)
                        .count { it.status == "PENDING" || it.status == "IN_PROGRESS" }
                    val updatedBacklog = applyTaskCompletionToBacklog(
                        backlog = linkedBacklog,
                        task = currentTask,
                        markingCompleted = markingCompleted,
                        remainingActiveTasksCount = remainingActiveCount
                    )
                    if (updatedBacklog != linkedBacklog) {
                        store.updateBacklog(updatedBacklog)
                    }
                }
            }
        }
    }

    suspend fun recordStudySession(
        store: StudyTaskSyncStore,
        taskId: Long?,
        subjectId: String,
        minutes: Int,
        today: LocalDate = LocalDate.now()
    ) {
        if (minutes <= 0) return
        store.withTransaction {
            val currentTask = taskId?.let { store.getTaskById(it) }
            val resolvedTaskId = currentTask?.id
            val resolvedSubject = currentTask?.subjectId?.takeIf { it.isNotBlank() }
                ?: subjectId.ifBlank { "general" }

            store.insertLog(
                StudyLogEntity(
                    taskId = resolvedTaskId,
                    subjectId = resolvedSubject,
                    sessionMinutes = minutes,
                    sessionDate = today.toString()
                )
            )

            val profile = store.getProfile()
            if (profile != null) {
                val allLogs = store.getAllLogs()
                store.saveProfile(
                    StudyStatsCalculator.applyStreakOnStudyRecorded(profile, allLogs, today)
                )
            }

            if (currentTask != null) {
                val updatedTask = currentTask.copy(
                    actualMinutesSpent = currentTask.actualMinutesSpent + minutes
                )
                store.updateTask(updatedTask)

                val backlogId = updatedTask.backlogReferenceId
                if (updatedTask.status == "COMPLETED" && updatedTask.isBacklog && !backlogId.isNullOrBlank()) {
                    val linkedBacklog = store.getBacklogById(backlogId)
                    if (linkedBacklog != null) {
                        val remainingActiveCount = store.getTasksForBacklog(backlogId)
                            .count { it.status == "PENDING" || it.status == "IN_PROGRESS" }
                        val updatedBacklog = applyAdditionalMinutesToBacklog(
                            backlog = linkedBacklog,
                            additionalMinutes = minutes,
                            remainingActiveTasksCount = remainingActiveCount
                        )
                        if (updatedBacklog != linkedBacklog) {
                            store.updateBacklog(updatedBacklog)
                        }
                    }
                }
            }
        }
    }

    /**
     * Atomically deletes [task] while preserving all historical [StudyLogEntity] records
     * (detaching their `taskId` to `null` so study minutes, charts, and streaks remain intact
     * without dangling task IDs) and reconciling any linked [BacklogEntity] status and
     * `scheduledRecoveryDate` from remaining active tasks.
     */
    suspend fun deleteTaskSafely(
        store: StudyTaskSyncStore,
        task: TaskEntity
    ) {
        store.withTransaction {
            val currentTask = store.getTaskById(task.id) ?: return@withTransaction

            store.detachLogsFromTask(currentTask.id)
            store.deleteTask(currentTask)

            val backlogId = currentTask.backlogReferenceId
            if (currentTask.isBacklog && !backlogId.isNullOrBlank()) {
                val linkedBacklog = store.getBacklogById(backlogId)
                if (linkedBacklog != null) {
                    val remainingTasks = store.getTasksForBacklog(backlogId)
                    val remainingActiveTasks = remainingTasks.filter {
                        it.status == "PENDING" || it.status == "IN_PROGRESS"
                    }
                    val earliestActiveDate = remainingActiveTasks
                        .mapNotNull { candidate ->
                            runCatching { LocalDate.parse(candidate.scheduledDate.trim()) }
                                .getOrNull()
                                ?.toString()
                        }
                        .minOrNull()

                    val isCleared = linkedBacklog.status == "CLEARED" ||
                        linkedBacklog.estimatedHoursToClear <= 0f ||
                        linkedBacklog.recoveredHours >= (linkedBacklog.estimatedHoursToClear - 0.001f)

                    val nextStatus = when {
                        isCleared -> "CLEARED"
                        linkedBacklog.recoveredHours > 0.001f -> "PARTIALLY_RECOVERED"
                        remainingActiveTasks.isNotEmpty() -> "SCHEDULED"
                        else -> "UNRESOLVED"
                    }
                    val nextScheduledDate = if (nextStatus == "CLEARED") {
                        linkedBacklog.scheduledRecoveryDate
                    } else {
                        earliestActiveDate
                    }

                    val updatedBacklog = linkedBacklog.copy(
                        status = nextStatus,
                        scheduledRecoveryDate = nextScheduledDate
                    )
                    if (updatedBacklog != linkedBacklog) {
                        store.updateBacklog(updatedBacklog)
                    }
                }
            }
        }
    }

    private data class SingleBacklogOutcome(
        val createdCount: Int,
        val rescheduledCount: Int,
        val missedReconciledCount: Int,
        val duplicateCount: Int,
        val statusApplied: String?
    )

    /**
     * Converts [planItems] and overdue reconciliation targets into Tasks using [store]:
     * - Isolates each backlog inside its own [BacklogCommitStore.withBacklogTransaction] boundary:
     *   if ANY overdue reconciliation, task reschedule, task insertion, or backlog update fails,
     *   that backlog's transaction throws & rolls back ALL task and backlog changes for that backlog.
     * - Marks eligible overdue `PENDING` tasks (0 actual minutes, 0 study logs) as `"MISSED"`.
     * - Reschedules existing partial-progress (`IN_PROGRESS` or recorded study time) tasks in-place,
     *   preserving their task ID, `actualMinutesSpent`, and `StudyLogEntity` history.
     * - Saves [TaskEntity.backlogReferenceId] on every created task and skips duplicate slots.
     */
    suspend fun commitPlan(
        planItems: List<BacklogPlanItem>,
        unscheduledBacklogIds: Set<String> = emptySet(),
        store: BacklogCommitStore,
        missedTaskIdsByBacklog: Map<String, List<Long>> = emptyMap(),
        referenceDate: LocalDate = LocalDate.now()
    ): BacklogCommitResult {
        if (planItems.isEmpty() && missedTaskIdsByBacklog.isEmpty()) return BacklogCommitResult()

        var createdCount = 0
        var rescheduledCount = 0
        var missedReconciledCount = 0
        var duplicateCount = 0
        var failedCount = 0
        var scheduledBacklogsCount = 0
        var partialBacklogsCount = 0
        val errors = mutableListOf<String>()

        val itemsByBacklog = planItems.groupBy { it.backlogId }
        val allBacklogIds = (itemsByBacklog.keys + missedTaskIdsByBacklog.keys).distinct()

        for (backlogId in allBacklogIds) {
            val items = itemsByBacklog[backlogId].orEmpty()
            val missedTaskIds = missedTaskIdsByBacklog[backlogId].orEmpty()
            if (items.isEmpty() && missedTaskIds.isEmpty()) continue

            try {
                val outcome = store.withBacklogTransaction {
                    val backlog = store.getBacklogById(backlogId)
                        ?: throw IllegalStateException("Backlog '$backlogId' no longer exists.")

                    val existingTasks = store.getTasksForBacklog(backlogId).toMutableList()
                    var backlogCreated = 0
                    var backlogRescheduled = 0
                    var backlogMissedReconciled = 0
                    var backlogDuplicates = 0

                    // 1. Reconcile overdue PENDING tasks with zero study history to MISSED atomically
                    for (missedId in missedTaskIds) {
                        val idx = existingTasks.indexOfFirst { it.id == missedId }
                        if (idx < 0) continue
                        val candidate = existingTasks[idx]
                        val candidateLogs = store.getLogsForTask(candidate.id)
                        val isEligibleMissed = candidate.backlogReferenceId == backlogId &&
                            candidate.status == "PENDING" &&
                            candidate.actualMinutesSpent == 0 &&
                            candidateLogs.isEmpty() &&
                            (parseTaskDateOrNull(candidate.scheduledDate)?.isBefore(referenceDate) == true)
                        if (isEligibleMissed) {
                            val markedMissed = candidate.copy(status = "MISSED")
                            store.updateTask(markedMissed)
                            existingTasks[idx] = markedMissed
                            backlogMissedReconciled++
                        }
                    }

                    // 2. Reschedule overdue partial-progress tasks in-place or insert new replacement tasks
                    for (item in items) {
                        val parsedDate = parseTaskDateOrNull(item.dateString)
                        val normalizedStart = TaskPlannerManager.normalizeTimeOrNull(item.startTime)
                        if (parsedDate == null || normalizedStart == null || item.allocatedMinutes <= 0) {
                            throw IllegalStateException("Invalid schedule data for '${item.topicTitle}'.")
                        }

                        val rescheduleId = item.rescheduleTaskId
                        if (rescheduleId != null) {
                            val existingIdx = existingTasks.indexOfFirst { it.id == rescheduleId }
                            val existingTask = if (existingIdx >= 0) {
                                existingTasks[existingIdx]
                            } else {
                                store.getTaskById(rescheduleId)
                            }
                            if (existingTask == null ||
                                existingTask.backlogReferenceId != backlogId ||
                                existingTask.status == "COMPLETED" ||
                                existingTask.status == "MISSED"
                            ) {
                                throw IllegalStateException("Recovery task #$rescheduleId for '${item.topicTitle}' is no longer eligible.")
                            }

                            val currentStart = TaskPlannerManager.normalizeTimeOrNull(existingTask.scheduledStartTime)
                            if (existingTask.scheduledDate == item.dateString && currentStart == normalizedStart) {
                                backlogDuplicates++
                            } else {
                                val rescheduledTask = existingTask.copy(
                                    scheduledDate = item.dateString,
                                    scheduledStartTime = normalizedStart
                                )
                                store.updateTask(rescheduledTask)
                                if (existingIdx >= 0) {
                                    existingTasks[existingIdx] = rescheduledTask
                                } else {
                                    existingTasks.add(rescheduledTask)
                                }
                                backlogRescheduled++
                            }
                            continue
                        }

                        val isDuplicate = existingTasks.any { existing ->
                            existing.backlogReferenceId == backlogId &&
                                existing.scheduledDate == item.dateString &&
                                TaskPlannerManager.normalizeTimeOrNull(existing.scheduledStartTime) == normalizedStart &&
                                existing.status != "MISSED"
                        }

                        if (isDuplicate) {
                            backlogDuplicates++
                            continue
                        }

                        val taskToInsert = buildTaskForPlanItem(item)
                        val insertedId = store.insertTask(taskToInsert)
                        if (insertedId <= 0L) {
                            throw IllegalStateException("Failed to insert task for '${item.topicTitle}'.")
                        }
                        backlogCreated++
                        existingTasks.add(taskToInsert.copy(id = insertedId))
                    }

                    // 3. Recompute earliest active recovery date & backlog status cleanly inside the same transaction
                    val activeTasks = existingTasks.filter {
                        it.status == "PENDING" || it.status == "IN_PROGRESS"
                    }
                    val earliestActiveDate = activeTasks
                        .mapNotNull { candidate -> parseTaskDateOrNull(candidate.scheduledDate)?.toString() }
                        .minOrNull()

                    val hasSuccessfulCoverage = backlogCreated > 0 ||
                        backlogRescheduled > 0 ||
                        backlogDuplicates > 0 ||
                        backlogMissedReconciled > 0

                    var statusApplied: String? = null
                    if (hasSuccessfulCoverage && backlog.status != "CLEARED") {
                        val nextStatus = when {
                            backlogId in unscheduledBacklogIds -> "PARTIALLY_RECOVERED"
                            activeTasks.isNotEmpty() -> "SCHEDULED"
                            backlog.recoveredHours > 0.001f -> "PARTIALLY_RECOVERED"
                            else -> "UNRESOLVED"
                        }
                        val updatedBacklog = backlog.copy(
                            status = nextStatus,
                            scheduledRecoveryDate = earliestActiveDate ?: backlog.scheduledRecoveryDate
                        )
                        if (updatedBacklog != backlog) {
                            store.updateBacklog(updatedBacklog)
                        }
                        statusApplied = nextStatus
                    }

                    SingleBacklogOutcome(
                        createdCount = backlogCreated,
                        rescheduledCount = backlogRescheduled,
                        missedReconciledCount = backlogMissedReconciled,
                        duplicateCount = backlogDuplicates,
                        statusApplied = statusApplied
                    )
                }

                createdCount += outcome.createdCount
                rescheduledCount += outcome.rescheduledCount
                missedReconciledCount += outcome.missedReconciledCount
                duplicateCount += outcome.duplicateCount
                when (outcome.statusApplied) {
                    "SCHEDULED" -> scheduledBacklogsCount++
                    "PARTIALLY_RECOVERED" -> partialBacklogsCount++
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                failedCount += maxOf(items.size, 1)
                errors.add(t.message ?: "Could not commit recovery tasks for backlog '$backlogId'.")
            }
        }

        return BacklogCommitResult(
            createdTasksCount = createdCount,
            rescheduledTasksCount = rescheduledCount,
            reconciledMissedTasksCount = missedReconciledCount,
            skippedDuplicatesCount = duplicateCount,
            failedItemsCount = failedCount,
            scheduledBacklogsCount = scheduledBacklogsCount,
            partiallyConvertedBacklogsCount = partialBacklogsCount,
            errorMessages = errors
        )
    }
}

package com.example.data.repository

import androidx.room.withTransaction
import com.example.data.ai.GeminiClient
import com.example.data.db.AppDatabase
import com.example.data.model.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.format.DateTimeFormatter

data class BacklogPlanItem(
    val dayOffset: Int,
    val dateString: String,
    val subjectId: String,
    val topicTitle: String,
    val allocatedMinutes: Int,
    val recommendedSlot: String
)

data class SyllabusSubjectStats(
    val subject: SubjectEntity,
    val totalChapters: Int,
    val masteredChapters: Int,
    val inProgressChapters: Int,
    val masteryPercentage: Int
)

class StudyRepository(private val database: AppDatabase) {

    private val userProfileDao = database.userProfileDao()
    private val subjectDao = database.subjectDao()
    private val chapterDao = database.chapterDao()
    private val taskDao = database.taskDao()
    private val backlogDao = database.backlogDao()
    private val studyLogDao = database.studyLogDao()
    private val chatDao = database.chatDao()

    suspend fun initializeDatabaseIfEmpty() = withContext(Dispatchers.IO) {
        val existingProfile = userProfileDao.getProfile()
        if (existingProfile == null) {
            val initialProfile = SyllabusData.getInitialProfile()
            userProfileDao.insertOrUpdate(initialProfile)
            subjectDao.insertAll(SyllabusData.getDefaultSubjects())
            chapterDao.insertAll(SyllabusData.getDefaultChapters())
            val initialTasks = SyllabusData.getInitialTasks()
            val insertedIds = taskDao.insertTasks(initialTasks)
            initialTasks.zip(insertedIds).forEach { (task, taskId) ->
                if (task.status == "COMPLETED" || task.actualMinutesSpent > 0) {
                    val minutes = if (task.actualMinutesSpent > 0) task.actualMinutesSpent else task.estimatedMinutes
                    if (minutes > 0) {
                        studyLogDao.insertLog(
                            StudyLogEntity(
                                taskId = taskId,
                                subjectId = task.subjectId,
                                sessionMinutes = minutes,
                                sessionDate = task.scheduledDate
                            )
                        )
                    }
                }
            }
            backlogDao.insertAll(SyllabusData.getInitialBacklogs())

            // Add welcome AI tutor message
            chatDao.insertMessage(
                ChatMessageEntity(
                    role = "model",
                    content = "Namaste Aspirant! I am your SmartStudy AI Mentor. Whether you need doubt-clearing in Rotational Dynamics, high-yield organic reaction mechanisms, calculus derivations, or an emergency backlog recovery schedule, ask me anytime!"
                )
            )
        }
    }

    suspend fun reconcileStreakForToday(today: LocalDate = LocalDate.now()) = withContext(Dispatchers.IO) {
        database.withTransaction {
            val profile = userProfileDao.getProfile() ?: return@withTransaction
            val logs = studyLogDao.getAllLogsSync()
            val updated = StudyStatsCalculator.reconcileProfileStreak(profile, logs, today)
            if (updated != profile) {
                userProfileDao.insertOrUpdate(updated)
            }
        }
    }

    fun getProfileFlow(): Flow<UserProfileEntity?> = userProfileDao.getProfileFlow()

    suspend fun updateProfile(profile: UserProfileEntity) = withContext(Dispatchers.IO) {
        userProfileDao.insertOrUpdate(profile)
    }

    fun getAllSubjects(): Flow<List<SubjectEntity>> = subjectDao.getAllSubjects()

    fun getChaptersForSubject(subjectId: String): Flow<List<ChapterEntity>> =
        chapterDao.getChaptersForSubject(subjectId)

    fun getAllChapters(): Flow<List<ChapterEntity>> = chapterDao.getAllChapters()

    suspend fun updateChapterStatus(chapter: ChapterEntity) = withContext(Dispatchers.IO) {
        chapterDao.updateChapter(chapter)
    }

    fun getTasksForDate(date: String): Flow<List<TaskEntity>> = taskDao.getTasksForDate(date)

    fun getAllTasks(): Flow<List<TaskEntity>> = taskDao.getAllTasks()

    suspend fun addTask(task: TaskEntity): Long = withContext(Dispatchers.IO) {
        taskDao.insertTask(task)
    }

    suspend fun updateTask(task: TaskEntity) = withContext(Dispatchers.IO) {
        taskDao.updateTask(task)
    }

    suspend fun toggleTaskCompletion(
        task: TaskEntity,
        today: LocalDate = LocalDate.now()
    ) = withContext(Dispatchers.IO) {
        val markingCompleted = task.status != "COMPLETED"
        val newStatus = if (markingCompleted) "COMPLETED" else "PENDING"
        val completedTime = if (markingCompleted) System.currentTimeMillis() else null
        val updatedTask = task.copy(status = newStatus, completedAt = completedTime)

        database.withTransaction {
            taskDao.updateTask(updatedTask)

            if (markingCompleted) {
                val existingLogs = studyLogDao.getLogsForTask(task.id)
                if (existingLogs.isEmpty()) {
                    val minutes = if (task.actualMinutesSpent > 0) task.actualMinutesSpent else task.estimatedMinutes
                    if (minutes > 0) {
                        studyLogDao.insertLog(
                            StudyLogEntity(
                                taskId = task.id,
                                subjectId = task.subjectId,
                                sessionMinutes = minutes,
                                sessionDate = today.toString()
                            )
                        )
                        val profile = userProfileDao.getProfile()
                        if (profile != null) {
                            val allLogs = studyLogDao.getAllLogsSync()
                            userProfileDao.insertOrUpdate(
                                StudyStatsCalculator.applyStreakOnStudyRecorded(profile, allLogs, today)
                            )
                        }
                    }
                }
            } else if (task.actualMinutesSpent == 0) {
                // Revert task-completion-only study log when task is unchecked (preserve real Pomodoro sessions)
                val existingLogs = studyLogDao.getLogsForTask(task.id)
                if (existingLogs.isNotEmpty()) {
                    studyLogDao.deleteLogsForTask(task.id)
                    val profile = userProfileDao.getProfile()
                    if (profile != null) {
                        val remainingLogs = studyLogDao.getAllLogsSync()
                        userProfileDao.insertOrUpdate(
                            StudyStatsCalculator.applyStreakAfterLogRemoval(profile, remainingLogs, today)
                        )
                    }
                }
            }
        }
    }

    suspend fun deleteTask(task: TaskEntity) = withContext(Dispatchers.IO) {
        taskDao.deleteTask(task)
    }

    fun getAllBacklogs(): Flow<List<BacklogEntity>> = backlogDao.getAllBacklogs()

    fun getActiveBacklogsFlow(): Flow<List<BacklogEntity>> = backlogDao.getActiveBacklogs()

    suspend fun addBacklog(backlog: BacklogEntity) = withContext(Dispatchers.IO) {
        backlogDao.insertBacklog(backlog)
    }

    suspend fun updateBacklog(backlog: BacklogEntity) = withContext(Dispatchers.IO) {
        backlogDao.updateBacklog(backlog)
    }

    suspend fun deleteBacklog(backlog: BacklogEntity) = withContext(Dispatchers.IO) {
        backlogDao.deleteBacklog(backlog)
    }

    suspend fun recordStudySession(
        taskId: Long?,
        subjectId: String,
        minutes: Int,
        today: LocalDate = LocalDate.now()
    ) = withContext(Dispatchers.IO) {
        if (minutes <= 0) return@withContext
        database.withTransaction {
            studyLogDao.insertLog(
                StudyLogEntity(
                    taskId = taskId,
                    subjectId = subjectId,
                    sessionMinutes = minutes,
                    sessionDate = today.toString()
                )
            )
            val profile = userProfileDao.getProfile()
            if (profile != null) {
                val allLogs = studyLogDao.getAllLogsSync()
                userProfileDao.insertOrUpdate(
                    StudyStatsCalculator.applyStreakOnStudyRecorded(profile, allLogs, today)
                )
            }
        }
    }

    fun getLogsForDate(date: String): Flow<List<StudyLogEntity>> = studyLogDao.getLogsForDate(date)

    fun getAllLogs(): Flow<List<StudyLogEntity>> = studyLogDao.getAllLogs()

    fun getChatMessages(): Flow<List<ChatMessageEntity>> = chatDao.getAllMessages()

    suspend fun clearChat() = withContext(Dispatchers.IO) {
        chatDao.clearHistory()
    }

    suspend fun sendChatMessage(userText: String): String = withContext(Dispatchers.IO) {
        // Save user message
        chatDao.insertMessage(
            ChatMessageEntity(
                role = "user",
                content = userText
            )
        )

        // Try Gemini live API
        val prompt = userText.trim()
        val aiResult = GeminiClient.generateAcademicResponse(prompt)

        val replyText = aiResult.getOrElse {
            // Intelligent fallback academic response generator
            generateLocalAcademicResponse(prompt)
        }

        chatDao.insertMessage(
            ChatMessageEntity(
                role = "model",
                content = replyText
            )
        )

        replyText
    }

    private fun generateLocalAcademicResponse(query: String): String {
        val lower = query.lowercase()
        return when {
            lower.contains("rotational") || lower.contains("moment of inertia") -> {
                "### ⚛️ Rotational Dynamics — Key Principles\n\n" +
                "1. **Moment of Inertia (I):**\n" +
                "   - Ring: I = M·R²\n" +
                "   - Disc / Solid Cylinder: I = 0.5·M·R²\n" +
                "   - Solid Sphere: I = (2/5)·M·R²\n" +
                "   - Hollow Sphere: I = (2/3)·M·R²\n\n" +
                "2. **Parallel Axis Theorem:** I = I_cm + M·d²\n" +
                "3. **Rolling without Slipping:**\n" +
                "   - Condition: v_cm = ω·R, a_cm = α·R\n" +
                "   - Total Kinetic Energy: K_total = 0.5·M·v²·(1 + k²/R²)\n\n" +
                "💡 **Exam Pro-Tip:** On an inclined plane with angle θ, acceleration a = (g·sinθ) / (1 + k²/R²). Sphere accelerates fastest, ring slowest!"
            }
            lower.contains("aldol") || lower.contains("cannizzaro") || lower.contains("organic") -> {
                "### 🧪 Aldol vs Cannizzaro Reaction Comparison\n\n" +
                "1. **Aldol Condensation:**\n" +
                "   - **Requirement:** Carbonyl compound with **at least one α-hydrogen**.\n" +
                "   - **Reagent:** Dilute NaOH or Ba(OH)₂.\n" +
                "   - **Product:** β-hydroxy aldehyde/ketone, dehydrates on heating to α,β-unsaturated carbonyl.\n\n" +
                "2. **Cannizzaro Reaction:**\n" +
                "   - **Requirement:** Aldehyde with **NO α-hydrogen** (e.g. Formaldehyde, Benzaldehyde).\n" +
                "   - **Reagent:** Concentrated NaOH (50%).\n" +
                "   - **Mechanism:** Disproportionation (Redox) -> 1 molecule oxidizes to Carboxylate, 1 reduces to Alcohol.\n\n" +
                "🎯 **JEE/NEET Trap:** Benzaldehyde (C₆H₅CHO) undergoing Cannizzaro produces Benzyl alcohol + Sodium benzoate."
            }
            lower.contains("integral") || lower.contains("calculus") || lower.contains("king") -> {
                "### 📐 Definite Integrals — King's Property & High-Yield Rules\n\n" +
                "1. **The King's Rule:**\n" +
                "   ∫[a to b] f(x) dx = ∫[a to b] f(a + b - x) dx\n\n" +
                "2. **Standard Technique:**\n" +
                "   - Step 1: Let I = ∫[a to b] f(x) dx\n" +
                "   - Step 2: Write I = ∫[a to b] f(a+b-x) dx\n" +
                "   - Step 3: Add them: 2I = ∫[a to b] [f(x) + f(a+b-x)] dx\n\n" +
                "3. **Symmetric Limits ([-a, a]):**\n" +
                "   - If f(-x) = -f(x) (Odd): Integral = 0.\n" +
                "   - If f(-x) = f(x) (Even): Integral = 2·∫[0 to a] f(x) dx."
            }
            lower.contains("thermo") || lower.contains("carnot") -> {
                "### ⚡ Thermodynamics & Carnot Engine Summary\n\n" +
                "1. **First Law:** ΔQ = ΔU + ΔW where ΔW = ∫ P dV.\n" +
                "2. **Carnot Engine Efficiency (η):**\n" +
                "   η = 1 - (T_C / T_H) = W / Q_in\n" +
                "   *(Always convert temperatures to Kelvin!)*\n" +
                "3. **Adiabatic Process:**\n" +
                "   - P·V^γ = constant\n" +
                "   - Work done: W = (P₁V₁ - P₂V₂) / (γ - 1) = nR(T₁ - T₂) / (γ - 1)"
            }
            else -> {
                "### 🎓 SmartStudy Academic Guidance\n\n" +
                "Here is the structured breakdown for **$query**:\n\n" +
                "1. **Core Concept:** Focus on first principles and high-weightage test cases.\n" +
                "2. **Exam Traps:** Avoid common algebraic or sign convention errors in problem sets.\n" +
                "3. **Speed Technique:** Always write down given parameters and identify governing laws before applying equations.\n\n" +
                "Would you like me to generate 3 practice MCQs or derive the formula step-by-step?"
            }
        }
    }

    suspend fun generateBacklogRecoveryPlan(
        backlogs: List<BacklogEntity>,
        dailyBufferHours: Float = 1.5f
    ): List<BacklogPlanItem> = withContext(Dispatchers.Default) {
        if (backlogs.isEmpty()) return@withContext emptyList()

        val planItems = mutableListOf<BacklogPlanItem>()
        val today = LocalDate.now()
        val slots = listOf("06:30 - Early Focus", "14:30 - Buffer Slot", "21:30 - Night Catch-up")

        var dayOffset = 1
        for (backlog in backlogs) {
            val totalMinutesNeeded = (backlog.estimatedHoursToClear * 60).toInt()
            var remainingMinutes = totalMinutesNeeded
            val sessionChunk = 60 // 1 hour per session to avoid cognitive overload

            while (remainingMinutes > 0 && dayOffset <= 10) {
                val currentChunk = minOf(remainingMinutes, sessionChunk)
                val targetDate = today.plusDays(dayOffset.toLong()).format(DateTimeFormatter.ISO_LOCAL_DATE)
                val slot = slots[(dayOffset - 1) % slots.size]

                planItems.add(
                    BacklogPlanItem(
                        dayOffset = dayOffset,
                        dateString = targetDate,
                        subjectId = backlog.subjectId,
                        topicTitle = "${backlog.chapterName}: ${backlog.topicTitle}",
                        allocatedMinutes = currentChunk,
                        recommendedSlot = slot
                    )
                )

                remainingMinutes -= currentChunk
                dayOffset++
            }
        }

        planItems
    }

    suspend fun commitBacklogPlanToTasks(planItems: List<BacklogPlanItem>) = withContext(Dispatchers.IO) {
        val tasks = planItems.map { item ->
            TaskEntity(
                subjectId = item.subjectId,
                title = "Backlog Recovery: ${item.topicTitle}",
                description = "Allocated catch-up slot (${item.recommendedSlot}). Target: clear concepts and 10 PYQs.",
                taskType = "REVISION",
                priority = "HIGH",
                status = "PENDING",
                scheduledDate = item.dateString,
                scheduledStartTime = item.recommendedSlot.substringBefore(" -"),
                estimatedMinutes = item.allocatedMinutes,
                isBacklog = true
            )
        }
        taskDao.insertTasks(tasks)
    }
}

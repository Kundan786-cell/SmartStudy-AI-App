package com.example.data.repository

import androidx.room.InvalidationTracker
import androidx.room.withTransaction
import com.example.data.ai.GeminiClient
import com.example.data.db.AppDatabase
import com.example.data.db.DatabaseCoordinatorRegistry
import com.example.data.db.DatabaseMutationCoordinator
import com.example.data.db.ImportPhase
import com.example.data.db.MutationResult
import com.example.data.db.SnapshotReadResult
import com.example.data.model.*
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicLong

data class SyllabusSubjectStats(
    val subject: SubjectEntity,
    val totalChapters: Int,
    val masteredChapters: Int,
    val inProgressChapters: Int,
    val masteryPercentage: Int
)

@OptIn(ExperimentalCoroutinesApi::class)
class StudyRepository internal constructor(
    private val database: AppDatabase,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val aiResponseProvider: suspend (String) -> Result<String> = { prompt ->
        GeminiClient.generateAcademicResponse(prompt)
    }
) {

    constructor(database: AppDatabase) : this(database, Dispatchers.IO)

    internal fun getDatabase(): AppDatabase = database

    private val coordinator: DatabaseMutationCoordinator
        get() = DatabaseCoordinatorRegistry.forDatabase(database)

    internal val importPhase: StateFlow<ImportPhase>
        get() = coordinator.importPhase

    internal suspend fun awaitImportIdle() {
        coordinator.importPhase.first { it == ImportPhase.IDLE }
    }

    private val userProfileDao = database.userProfileDao()
    private val subjectDao = database.subjectDao()
    private val chapterDao = database.chapterDao()
    private val taskDao = database.taskDao()
    private val backlogDao = database.backlogDao()
    private val studyLogDao = database.studyLogDao()
    private val chatDao = database.chatDao()

    private data class SnapshotTrigger(
        val invalidationTick: Long,
        val dbGeneration: Long,
        val importPhase: ImportPhase,
        val importStateRevision: Long
    )

    suspend fun readVersionedSnapshot(): SnapshotReadResult<VersionedStudySnapshot> =
        withContext(ioDispatcher) {
            coordinator.withNormalReadLock(database) { lockedGeneration ->
                database.withTransaction {
                    VersionedStudySnapshot(
                        generation = lockedGeneration,
                        userProfile = userProfileDao.getProfile(),
                        subjects = subjectDao.getAllSubjectsSync(),
                        chapters = chapterDao.getAllChaptersSync(),
                        tasks = taskDao.getAllTasksSync(),
                        studyLogs = studyLogDao.getAllLogsSync(),
                        backlogs = backlogDao.getAllBacklogsSync(),
                        chatMessages = chatDao.getAllMessagesSync()
                    )
                }
            }
        }

    fun observeVersionedSnapshot(): Flow<VersionedSnapshotState> = flow {
        var highestEmittedGeneration = Long.MIN_VALUE
        combine(
            observeAllTablesInvalidations(),
            coordinator.dbGeneration,
            coordinator.importPhase,
            coordinator.importStateRevision
        ) { tick, generation, phase, revision ->
            SnapshotTrigger(
                invalidationTick = tick,
                dbGeneration = generation,
                importPhase = phase,
                importStateRevision = revision
            )
        }
            .distinctUntilChanged()
            .transformLatest { trigger ->
                when (trigger.importPhase) {
                    ImportPhase.PENDING -> {
                        emit(VersionedSnapshotState.SuppressedImportInProgress(ImportPhase.PENDING))
                    }
                    ImportPhase.ACTIVE -> {
                        emit(VersionedSnapshotState.SuppressedImportInProgress(ImportPhase.ACTIVE))
                        when (val result = readVersionedSnapshot()) {
                            is SnapshotReadResult.Available -> {
                                emit(VersionedSnapshotState.Ready(result.value))
                            }
                            is SnapshotReadResult.SuppressedImportInProgress -> {
                                emit(VersionedSnapshotState.SuppressedImportInProgress(result.phase))
                            }
                        }
                    }
                    ImportPhase.IDLE -> {
                        when (val result = readVersionedSnapshot()) {
                            is SnapshotReadResult.Available -> {
                                emit(VersionedSnapshotState.Ready(result.value))
                            }
                            is SnapshotReadResult.SuppressedImportInProgress -> {
                                emit(VersionedSnapshotState.SuppressedImportInProgress(result.phase))
                            }
                        }
                    }
                }
            }
            .collect { state ->
                when (state) {
                    is VersionedSnapshotState.Ready -> {
                        if (state.snapshot.generation >= highestEmittedGeneration) {
                            highestEmittedGeneration = state.snapshot.generation
                            emit(state)
                        }
                    }
                    is VersionedSnapshotState.Loading,
                    is VersionedSnapshotState.SuppressedImportInProgress -> emit(state)
                }
            }
    }.distinctUntilChanged()

    private fun observeAllTablesInvalidations(): Flow<Long> = callbackFlow {
        val invalidationSeq = AtomicLong(0L)
        val observer = object : InvalidationTracker.Observer(SNAPSHOT_TABLE_NAMES) {
            override fun onInvalidated(tables: Set<String>) {
                trySend(invalidationSeq.incrementAndGet())
            }
        }
        database.invalidationTracker.addObserver(observer)
        trySend(0L)
        awaitClose {
            database.invalidationTracker.removeObserver(observer)
        }
    }
        .conflate()
        .flowOn(ioDispatcher)

    suspend fun initializeDatabaseIfEmpty(): MutationResult<Boolean> = withContext(ioDispatcher) {
        initializeDatabaseIfEmptyInternal(onBeforeCompleteSeed = null)
    }

    internal suspend fun initializeDatabaseIfEmptyInternal(
        onBeforeCompleteSeed: (suspend () -> Unit)? = null
    ): MutationResult<Boolean> = withContext(ioDispatcher) {
        coordinator.withStartupSeed(database) {
            database.withTransaction {
                val existingProfile = userProfileDao.getProfile()
                if (existingProfile != null) {
                    return@withTransaction false
                }

                val initialProfile = SyllabusData.getInitialProfile()
                userProfileDao.insertOrUpdate(initialProfile)
                val defaultChapters = SyllabusData.getDefaultChapters()
                subjectDao.insertAll(SyllabusData.getDefaultSubjects(defaultChapters))
                chapterDao.insertAll(defaultChapters)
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

                onBeforeCompleteSeed?.invoke()

                // Add welcome AI tutor message
                chatDao.insertMessage(
                    ChatMessageEntity(
                        role = "model",
                        content = "Namaste Aspirant! I am your SmartStudy AI Mentor. Whether you need doubt-clearing in Rotational Dynamics, high-yield organic reaction mechanisms, calculus derivations, or an emergency backlog recovery schedule, ask me anytime!"
                    )
                )
                true
            }
        }
    }

    suspend fun reconcileSubjectCounts(
        expectedGeneration: Long
    ): MutationResult<Unit> = withContext(ioDispatcher) {
        coordinator.withMutation(database, expectedGeneration) {
            database.withTransaction {
                val subjects = subjectDao.getAllSubjectsSync()
                if (subjects.isEmpty()) return@withTransaction
                val chapters = chapterDao.getAllChaptersSync()
                val reconciled = SyllabusData.reconcileSubjectsWithChapters(subjects, chapters)
                reconciled.zip(subjects).forEach { (next, previous) ->
                    if (next != previous) {
                        subjectDao.updateSubject(next)
                    }
                }
            }
        }
    }

    suspend fun reconcileStreakForToday(
        expectedGeneration: Long,
        today: LocalDate = LocalDate.now()
    ): MutationResult<Unit> = withContext(ioDispatcher) {
        coordinator.withMutation(database, expectedGeneration) {
            database.withTransaction {
                val profile = userProfileDao.getProfile() ?: return@withTransaction
                val logs = studyLogDao.getAllLogsSync()
                val updated = StudyStatsCalculator.reconcileProfileStreak(profile, logs, today)
                if (updated != profile) {
                    userProfileDao.insertOrUpdate(updated)
                }
            }
        }
    }

    fun getProfileFlow(): Flow<UserProfileEntity?> = userProfileDao.getProfileFlow()

    suspend fun updateProfile(
        profile: UserProfileEntity,
        expectedGeneration: Long
    ): MutationResult<Unit> = withContext(ioDispatcher) {
        coordinator.withMutation(database, expectedGeneration) {
            database.withTransaction {
                userProfileDao.insertOrUpdate(profile)
            }
        }
    }

    fun getAllSubjects(): Flow<List<SubjectEntity>> = subjectDao.getAllSubjects()

    fun getChaptersForSubject(subjectId: String): Flow<List<ChapterEntity>> =
        chapterDao.getChaptersForSubject(subjectId)

    fun getAllChapters(): Flow<List<ChapterEntity>> = chapterDao.getAllChapters()

    suspend fun updateChapterStatus(
        chapter: ChapterEntity,
        expectedGeneration: Long
    ): MutationResult<Unit> = withContext(ioDispatcher) {
        coordinator.withMutation(database, expectedGeneration) {
            database.withTransaction {
                chapterDao.updateChapter(chapter)
                val subject = subjectDao.getSubjectById(chapter.subjectId)
                if (subject != null) {
                    val subjectChapters = chapterDao.getChaptersForSubjectSync(chapter.subjectId)
                    val reconciled = SyllabusData.reconcileSubjectWithChapters(subject, subjectChapters)
                    if (reconciled != subject) {
                        subjectDao.updateSubject(reconciled)
                    }
                }
            }
        }
    }

    fun getTasksForDate(date: String): Flow<List<TaskEntity>> = taskDao.getTasksForDate(date)

    fun getAllTasks(): Flow<List<TaskEntity>> = taskDao.getAllTasks()

    suspend fun addTask(
        task: TaskEntity,
        expectedGeneration: Long
    ): MutationResult<Long> = withContext(ioDispatcher) {
        coordinator.withMutation(database, expectedGeneration) {
            database.withTransaction {
                taskDao.insertTask(task)
            }
        }
    }

    suspend fun updateTask(
        task: TaskEntity,
        expectedGeneration: Long
    ): MutationResult<Unit> = withContext(ioDispatcher) {
        coordinator.withMutation(database, expectedGeneration) {
            BacklogRecoveryManager.updateTaskSafely(taskSyncStore, task)
        }
    }

    private val taskSyncStore: StudyTaskSyncStore by lazy {
        object : StudyTaskSyncStore {
            override suspend fun <T> withTransaction(block: suspend () -> T): T =
                database.withTransaction { block() }

            override suspend fun getTaskById(taskId: Long): TaskEntity? =
                taskDao.getTaskById(taskId)

            override suspend fun updateTask(task: TaskEntity) =
                taskDao.updateTask(task)

            override suspend fun deleteTask(task: TaskEntity) =
                taskDao.deleteTask(task)

            override suspend fun getLogsForTask(taskId: Long): List<StudyLogEntity> =
                studyLogDao.getLogsForTask(taskId)

            override suspend fun getAllLogs(): List<StudyLogEntity> =
                studyLogDao.getAllLogsSync()

            override suspend fun insertLog(log: StudyLogEntity) =
                studyLogDao.insertLog(log)

            override suspend fun detachLogsFromTask(taskId: Long) =
                studyLogDao.detachLogsFromTask(taskId)

            override suspend fun deleteLogById(logId: Long) =
                studyLogDao.deleteLogById(logId)

            override suspend fun getProfile(): UserProfileEntity? =
                userProfileDao.getProfile()

            override suspend fun saveProfile(profile: UserProfileEntity) =
                userProfileDao.insertOrUpdate(profile)

            override suspend fun getBacklogById(backlogId: String): BacklogEntity? =
                backlogDao.getBacklogById(backlogId)

            override suspend fun getTasksForBacklog(backlogId: String): List<TaskEntity> =
                taskDao.getTasksForBacklogSync(backlogId)

            override suspend fun updateBacklog(backlog: BacklogEntity) =
                backlogDao.updateBacklog(backlog)

            override suspend fun deleteBacklog(backlog: BacklogEntity) =
                backlogDao.deleteBacklog(backlog)
        }
    }

    suspend fun toggleTaskCompletion(
        task: TaskEntity,
        expectedGeneration: Long,
        today: LocalDate = LocalDate.now()
    ): MutationResult<Unit> = withContext(ioDispatcher) {
        coordinator.withMutation(database, expectedGeneration) {
            BacklogRecoveryManager.toggleTaskCompletion(taskSyncStore, task, today)
        }
    }

    suspend fun deleteTask(
        task: TaskEntity,
        expectedGeneration: Long
    ): MutationResult<Unit> = withContext(ioDispatcher) {
        coordinator.withMutation(database, expectedGeneration) {
            BacklogRecoveryManager.deleteTaskSafely(taskSyncStore, task)
        }
    }

    fun getAllBacklogs(): Flow<List<BacklogEntity>> = backlogDao.getAllBacklogs()

    fun getActiveBacklogsFlow(): Flow<List<BacklogEntity>> = backlogDao.getActiveBacklogs()

    suspend fun addBacklog(
        backlog: BacklogEntity,
        expectedGeneration: Long
    ): MutationResult<Unit> = withContext(ioDispatcher) {
        coordinator.withMutation(database, expectedGeneration) {
            database.withTransaction {
                backlogDao.insertBacklog(backlog)
            }
        }
    }

    suspend fun updateBacklog(
        backlog: BacklogEntity,
        expectedGeneration: Long
    ): MutationResult<Unit> = withContext(ioDispatcher) {
        coordinator.withMutation(database, expectedGeneration) {
            database.withTransaction {
                backlogDao.updateBacklog(backlog)
            }
        }
    }

    suspend fun deleteBacklog(
        backlog: BacklogEntity,
        expectedGeneration: Long
    ): MutationResult<Unit> = withContext(ioDispatcher) {
        coordinator.withMutation(database, expectedGeneration) {
            BacklogRecoveryManager.deleteBacklogSafely(taskSyncStore, backlog)
        }
    }

    suspend fun recordStudySession(
        taskId: Long?,
        subjectId: String,
        minutes: Int,
        expectedGeneration: Long,
        today: LocalDate = LocalDate.now()
    ): MutationResult<Unit> = withContext(ioDispatcher) {
        coordinator.withMutation(database, expectedGeneration) {
            BacklogRecoveryManager.recordStudySession(taskSyncStore, taskId, subjectId, minutes, today)
        }
    }

    fun getLogsForDate(date: String): Flow<List<StudyLogEntity>> = studyLogDao.getLogsForDate(date)

    fun getAllLogs(): Flow<List<StudyLogEntity>> = studyLogDao.getAllLogs()

    suspend fun getLoggedMinutesForTask(taskId: Long): SnapshotReadResult<Int> = withContext(ioDispatcher) {
        coordinator.withNormalReadLock(database) {
            database.withTransaction {
                studyLogDao.getLogsForTask(taskId).sumOf { it.sessionMinutes.coerceAtLeast(0) }
            }
        }
    }

    fun getChatMessages(): Flow<List<ChatMessageEntity>> = chatDao.getAllMessages()

    suspend fun clearChat(expectedGeneration: Long): MutationResult<Unit> = withContext(ioDispatcher) {
        coordinator.withMutation(database, expectedGeneration) {
            database.withTransaction {
                chatDao.clearHistory()
            }
        }
    }

    suspend fun sendChatMessage(
        userText: String,
        expectedGeneration: Long
    ): MutationResult<String> = withContext(ioDispatcher) {
        val userPhaseResult = coordinator.withMutation(database, expectedGeneration) {
            database.withTransaction {
                chatDao.insertMessage(
                    ChatMessageEntity(
                        role = "user",
                        content = userText
                    )
                )
            }
        }
        if (userPhaseResult is MutationResult.Rejected) {
            return@withContext userPhaseResult
        }

        // Network I/O executes completely outside the coordinator mutex
        val prompt = userText.trim()
        val aiResult = aiResponseProvider(prompt)

        val replyText = aiResult.getOrElse {
            // Intelligent fallback academic response generator
            generateLocalAcademicResponse(prompt)
        }

        coordinator.withMutation(database, expectedGeneration) {
            database.withTransaction {
                chatDao.insertMessage(
                    ChatMessageEntity(
                        role = "model",
                        content = replyText
                    )
                )
            }
            replyText
        }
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
        dailyBufferHours: Float = 1.5f,
        today: LocalDate = LocalDate.now(),
        maxPlanningDays: Int = BacklogRecoveryManager.DEFAULT_MAX_PLANNING_DAYS
    ): SnapshotReadResult<BacklogRecoveryPlanResult> = withContext(ioDispatcher) {
        coordinator.withNormalReadLock(database) {
            database.withTransaction {
                val profile = userProfileDao.getProfile()
                val slotsCsv = profile?.productiveTimeSlots ?: BacklogRecoveryManager.DEFAULT_PRODUCTIVE_SLOTS
                val todayStr = today.toString()
                val futureAndTodayTasks = taskDao.getTasksFromDateSync(todayStr)
                val overdueBacklogTasks = taskDao.getOverdueActiveBacklogTasksSync(todayStr)
                val existingTasks = (futureAndTodayTasks + overdueBacklogTasks).distinctBy { it.id }

                val existingTaskIds = existingTasks.map { it.id }.filter { it > 0L }.distinct()
                val taskLogs = if (existingTaskIds.isNotEmpty()) {
                    existingTaskIds.chunked(900).flatMap { chunk ->
                        studyLogDao.getLogsForTaskIds(chunk)
                    }
                } else {
                    emptyList()
                }
                val taskIdsWithStudyLogs = taskLogs.mapNotNull { it.taskId }.toHashSet()
                val loggedMinutesByTaskId = taskLogs
                    .filter { it.taskId != null }
                    .groupBy { it.taskId!! }
                    .mapValues { (_, logs) -> logs.sumOf { it.sessionMinutes.coerceAtLeast(0) } }

                BacklogRecoveryManager.generateRecoveryPlan(
                    backlogs = backlogs,
                    dailyBufferHours = dailyBufferHours,
                    productiveTimeSlotsCsv = slotsCsv,
                    existingTasks = existingTasks,
                    startDate = today,
                    maxPlanningDays = maxPlanningDays,
                    taskIdsWithStudyLogs = taskIdsWithStudyLogs,
                    loggedMinutesByTaskId = loggedMinutesByTaskId
                )
            }
        }
    }

    suspend fun commitBacklogPlanToTasks(
        planResult: BacklogRecoveryPlanResult,
        expectedGeneration: Long
    ): MutationResult<BacklogCommitResult> = withContext(ioDispatcher) {
        coordinator.withMutation(database, expectedGeneration) {
            if (planResult.scheduledItems.isEmpty() && planResult.missedTaskIdsByBacklog.isEmpty()) {
                return@withMutation BacklogCommitResult()
            }

            val unscheduledIds = planResult.unscheduledItems.map { it.backlogId }.toSet()
            val referenceDate = runCatching { LocalDate.parse(planResult.planningDate.trim()) }
                .getOrElse { LocalDate.now() }

            val store = object : BacklogCommitStore {
                override suspend fun <T> withBacklogTransaction(block: suspend () -> T): T =
                    database.withTransaction { block() }

                override suspend fun getBacklogById(backlogId: String): BacklogEntity? =
                    backlogDao.getBacklogById(backlogId)

                override suspend fun getTasksForBacklog(backlogId: String): List<TaskEntity> =
                    taskDao.getTasksForBacklogSync(backlogId)

                override suspend fun getTaskById(taskId: Long): TaskEntity? =
                    taskDao.getTaskById(taskId)

                override suspend fun updateTask(task: TaskEntity) =
                    taskDao.updateTask(task)

                override suspend fun getLogsForTask(taskId: Long): List<StudyLogEntity> =
                    studyLogDao.getLogsForTask(taskId)

                override suspend fun insertTask(task: TaskEntity): Long =
                    taskDao.insertTask(task)

                override suspend fun updateBacklog(backlog: BacklogEntity) =
                    backlogDao.updateBacklog(backlog)
            }

            BacklogRecoveryManager.commitPlan(
                planItems = planResult.scheduledItems,
                unscheduledBacklogIds = unscheduledIds,
                store = store,
                missedTaskIdsByBacklog = planResult.missedTaskIdsByBacklog,
                referenceDate = referenceDate
            )
        }
    }

    private companion object {
        val SNAPSHOT_TABLE_NAMES = arrayOf(
            "user_profile",
            "subjects",
            "chapters",
            "tasks",
            "study_logs",
            "backlogs",
            "chat_messages"
        )
    }
}

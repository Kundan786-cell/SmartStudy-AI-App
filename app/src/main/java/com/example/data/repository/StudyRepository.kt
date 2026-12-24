package com.example.data.repository

import android.content.ContentResolver
import android.database.sqlite.SQLiteDatabaseLockedException
import android.database.sqlite.SQLiteFullException
import android.database.sqlite.SQLiteTableLockedException
import android.net.Uri
import androidx.annotation.VisibleForTesting
import androidx.room.InvalidationTracker
import androidx.room.withTransaction
import com.example.data.ai.AiMentorUnavailableException
import com.example.data.ai.GeminiClient
import com.example.data.db.AppDatabase
import com.example.data.db.DatabaseCoordinatorRegistry
import com.example.data.db.DatabaseMutationCoordinator
import com.example.data.db.ImportBeginResult
import com.example.data.db.ImportPhase
import com.example.data.db.MutationResult
import com.example.data.db.SnapshotReadResult
import com.example.data.export.StagedBackupPreview
import com.example.data.export.StudyDataImporter
import com.example.data.export.StudyImportExecuteResult
import com.example.data.export.StudyImportFailureReason
import com.example.data.export.StudyImportPrepareResult
import com.example.data.export.StudyImportSessionPreview
import com.example.data.export.StudyImportStageResult
import com.example.data.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
import java.io.File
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
    internal val ioDispatcher: CoroutineDispatcher,
    private val aiResponseProvider: suspend (String) -> Result<String>,
    private val importerFactory: (File?) -> StudyDataImporter
) {

    internal constructor(
        database: AppDatabase,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        aiResponseProvider: suspend (String) -> Result<String> = DisabledAiResponseProvider
    ) : this(
        database = database,
        ioDispatcher = ioDispatcher,
        aiResponseProvider = aiResponseProvider,
        importerFactory = { cacheDir ->
            StudyDataImporter(cacheDir = cacheDir, ioDispatcher = ioDispatcher)
        }
    )

    constructor(database: AppDatabase) : this(database, Dispatchers.IO)

    fun isAiMentorAvailable(): Boolean =
        aiResponseProvider !== DisabledAiResponseProvider || GeminiClient.isAvailable()

    private object DisabledAiResponseProvider : (suspend (String) -> Result<String>) {
        override suspend fun invoke(prompt: String): Result<String> =
            GeminiClient.generateAcademicResponse(prompt)
    }

    internal fun getDatabase(): AppDatabase = database

    private val coordinator: DatabaseMutationCoordinator
        get() = DatabaseCoordinatorRegistry.forDatabase(database)

    internal val importPhase: StateFlow<ImportPhase>
        get() = coordinator.importPhase

    internal suspend fun awaitImportIdle() {
        coordinator.importPhase.first { it == ImportPhase.IDLE }
    }

    @VisibleForTesting
    internal var beforeConstructingImportSuccessHook: (suspend () -> Unit)? = null

    @VisibleForTesting
    internal var beforeReadVersionedSnapshotHook: (suspend () -> Unit)? = null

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
            beforeReadVersionedSnapshotHook?.invoke()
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

    sealed class ProfileMutationResult {
        data class Updated(val profile: UserProfileEntity) : ProfileMutationResult()
        object ProfileNotFound : ProfileMutationResult()
    }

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

    suspend fun mutateProfileAtomically(
        expectedGeneration: Long,
        transform: (UserProfileEntity) -> UserProfileEntity
    ): MutationResult<ProfileMutationResult> = withContext(ioDispatcher) {
        coordinator.withMutation(database, expectedGeneration) {
            database.withTransaction {
                val latest = userProfileDao.getProfile()
                    ?: return@withTransaction ProfileMutationResult.ProfileNotFound
                val updated = transform(latest)
                if (updated != latest) {
                    userProfileDao.insertOrUpdate(updated)
                }
                ProfileMutationResult.Updated(updated)
            }
        }
    }

    fun getAllSubjects(): Flow<List<SubjectEntity>> = subjectDao.getAllSubjects()

    fun getChaptersForSubject(subjectId: String): Flow<List<ChapterEntity>> =
        chapterDao.getChaptersForSubject(subjectId)

    fun getAllChapters(): Flow<List<ChapterEntity>> = chapterDao.getAllChapters()

    suspend fun updateChapterConfidence(
        chapterId: String,
        confidenceLevel: Int,
        expectedGeneration: Long
    ): MutationResult<Boolean> = withContext(ioDispatcher) {
        val clampedConfidence = confidenceLevel.coerceIn(1, 5)
        coordinator.withMutation(database, expectedGeneration) {
            database.withTransaction {
                chapterDao.updateChapterConfidence(chapterId, clampedConfidence) > 0
            }
        }
    }

    suspend fun advanceChapterStatus(
        chapterId: String,
        expectedGeneration: Long
    ): MutationResult<Boolean> = withContext(ioDispatcher) {
        coordinator.withMutation(database, expectedGeneration) {
            database.withTransaction {
                val current = chapterDao.getChapterByIdSync(chapterId) ?: return@withTransaction false
                val nextStatus = nextChapterStatus(current.status)
                val updatedRows = chapterDao.updateChapterStatusOnly(chapterId, nextStatus)
                if (updatedRows > 0 && current.status != nextStatus) {
                    reconcileSubjectForChapter(current.subjectId)
                }
                updatedRows > 0
            }
        }
    }

    suspend fun setChapterStatus(
        chapterId: String,
        newStatus: String,
        expectedGeneration: Long
    ): MutationResult<Boolean> = withContext(ioDispatcher) {
        val normalizedStatus = newStatus.trim().uppercase()
        coordinator.withMutation(database, expectedGeneration) {
            if (normalizedStatus !in ALLOWED_CHAPTER_STATUSES) {
                return@withMutation false
            }
            database.withTransaction {
                val current = chapterDao.getChapterByIdSync(chapterId) ?: return@withTransaction false
                val updatedRows = chapterDao.updateChapterStatusOnly(chapterId, normalizedStatus)
                if (updatedRows > 0 && current.status != normalizedStatus) {
                    reconcileSubjectForChapter(current.subjectId)
                }
                updatedRows > 0
            }
        }
    }

    private suspend fun reconcileSubjectForChapter(subjectId: String) {
        val subject = subjectDao.getSubjectById(subjectId) ?: return
        val subjectChapters = chapterDao.getChaptersForSubjectSync(subjectId)
        val reconciled = SyllabusData.reconcileSubjectWithChapters(subject, subjectChapters)
        if (reconciled != subject) {
            subjectDao.updateSubject(reconciled)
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

    suspend fun applyTaskEdit(
        taskId: Long,
        valid: TaskValidationResult.Valid,
        expectedGeneration: Long,
        expectedCreatedAt: Long? = null
    ): MutationResult<BacklogRecoveryManager.TaskEditResult> = withContext(ioDispatcher) {
        coordinator.withMutation(database, expectedGeneration) {
            BacklogRecoveryManager.applyTaskEditSafely(
                store = taskSyncStore,
                taskId = taskId,
                valid = valid,
                expectedCreatedAt = expectedCreatedAt
            )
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
        taskId: Long,
        expectedGeneration: Long,
        today: LocalDate = LocalDate.now()
    ): MutationResult<Boolean> = withContext(ioDispatcher) {
        coordinator.withMutation(database, expectedGeneration) {
            BacklogRecoveryManager.toggleTaskCompletion(taskSyncStore, taskId, today)
        }
    }

    suspend fun deleteTask(
        taskId: Long,
        expectedGeneration: Long
    ): MutationResult<Boolean> = withContext(ioDispatcher) {
        coordinator.withMutation(database, expectedGeneration) {
            BacklogRecoveryManager.deleteTaskSafely(taskSyncStore, taskId)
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

    suspend fun markBacklogCleared(
        backlogId: String,
        expectedGeneration: Long
    ): MutationResult<BacklogRecoveryManager.BacklogClearResult> = withContext(ioDispatcher) {
        coordinator.withMutation(database, expectedGeneration) {
            BacklogRecoveryManager.markBacklogClearedSafely(
                store = taskSyncStore,
                backlogId = backlogId
            )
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
        if (aiResponseProvider === DisabledAiResponseProvider && !GeminiClient.isAvailable()) {
            val guardResult = coordinator.withMutation(database, expectedGeneration) { Unit }
            if (guardResult is MutationResult.Rejected) {
                return@withContext guardResult
            }
            throw AiMentorUnavailableException()
        }

        val prompt = userText.trim()
        require(prompt.isNotEmpty()) { "Chat prompt must not be blank." }

        val preflightResult = coordinator.withMutation(database, expectedGeneration) { Unit }
        if (preflightResult is MutationResult.Rejected) {
            return@withContext preflightResult
        }

        val userTimestamp = System.currentTimeMillis()

        // AI I/O executes completely outside the coordinator mutex
        val aiResult = try {
            aiResponseProvider(prompt)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            throw AiMentorUnavailableException()
        }
        val replyText = aiResult.getOrElse { error ->
            if (error is CancellationException) {
                throw error
            }
            currentCoroutineContext().ensureActive()
            throw AiMentorUnavailableException()
        }
        if (replyText.isBlank()) {
            throw AiMentorUnavailableException()
        }

        coordinator.withMutation(database, expectedGeneration) {
            val modelTimestamp = maxOf(System.currentTimeMillis(), userTimestamp + 1L)
            database.withTransaction {
                chatDao.insertMessagesOrAbort(
                    listOf(
                        ChatMessageEntity(
                            role = "user",
                            content = userText,
                            timestamp = userTimestamp
                        ),
                        ChatMessageEntity(
                            role = "model",
                            content = replyText,
                            timestamp = modelTimestamp
                        )
                    )
                )
            }
            replyText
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

    suspend fun stageImportFromUri(
        contentResolver: ContentResolver,
        sourceUri: Uri,
        cacheDir: File,
        isCancelled: (() -> Boolean)? = null,
        onStagedFileCreated: ((File) -> Unit)? = null
    ): StudyImportPrepareResult {
        val importer = importerFactory(cacheDir)
        var trackedStagedFile: File? = null
        return try {
            withContext(ioDispatcher) {
                val baselineGeneration = coordinator.dbGeneration.value
                when (
                    val stageResult = importer.stageAndValidate(
                        contentResolver = contentResolver,
                        sourceUri = sourceUri,
                        isCancelled = isCancelled,
                        onStagedFileCreated = { file ->
                            trackedStagedFile = file
                            onStagedFileCreated?.invoke(file)
                        }
                    )
                ) {
                    is StudyImportStageResult.PreviewReady -> {
                        StudyImportPrepareResult.PreviewReady(
                            StudyImportSessionPreview(
                                preview = stageResult.preview,
                                baselineGeneration = baselineGeneration
                            )
                        )
                    }
                    is StudyImportStageResult.Failure -> {
                        trackedStagedFile = null
                        StudyImportPrepareResult.Failure(
                            reason = stageResult.reason,
                            message = stageResult.message,
                            sourceFileName = stageResult.sourceFileName
                        )
                    }
                    is StudyImportStageResult.Cancelled -> {
                        trackedStagedFile = null
                        StudyImportPrepareResult.Cancelled
                    }
                }
            }
        } catch (ce: CancellationException) {
            val orphan = trackedStagedFile
            if (orphan != null) {
                withContext(NonCancellable + ioDispatcher) {
                    importer.cleanupStagedFile(orphan)
                }
            }
            throw ce
        }
    }

    suspend fun executeStagedImport(
        sessionPreview: StudyImportSessionPreview,
        cacheDir: File,
        isPomodoroSessionActive: Boolean = false,
        isCancelled: (() -> Boolean)? = null,
        isPomodoroSessionActiveProvider: (() -> Boolean)? = null,
        onCommitSucceeded: ((StudyImportExecuteResult.Success) -> Unit)? = null
    ): StudyImportExecuteResult = withContext(ioDispatcher) {
        val preview = sessionPreview.preview
        val importer = importerFactory(cacheDir)

        if (isCancelled?.invoke() == true) {
            withContext(NonCancellable) {
                importer.cleanupStagedFile(preview.stagedFile)
            }
            return@withContext StudyImportExecuteResult.Cancelled
        }
        try {
            currentCoroutineContext().ensureActive()
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                importer.cleanupStagedFile(preview.stagedFile)
            }
            throw ce
        }

        if (isPomodoroSessionActive || isPomodoroSessionActiveProvider?.invoke() == true) {
            return@withContext StudyImportExecuteResult.Failure(
                reason = StudyImportFailureReason.ACTIVE_POMODORO_SESSION,
                message = "Finish or dismiss the active Pomodoro session before importing a backup.",
                isRetryable = true,
                stagedFilePreserved = true
            )
        }

        val beginResult = try {
            coordinator.beginImport()
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                importer.cleanupStagedFile(preview.stagedFile)
            }
            throw ce
        }

        val session = when (beginResult) {
            is ImportBeginResult.Acquired -> beginResult.session
            is ImportBeginResult.RejectedAlreadyInProgress -> {
                return@withContext StudyImportExecuteResult.Failure(
                    reason = StudyImportFailureReason.IMPORT_IN_PROGRESS,
                    message = "Another backup import is already ${beginResult.currentPhase.name.lowercase()}.",
                    isRetryable = true,
                    stagedFilePreserved = true
                )
            }
        }

        var verifiedHandle: StudyDataImporter.VerifiedStagedFileChannel? = null
        var preserveStagedFile = false

        try {
            verifiedHandle = when (val verifyResult = importer.openAndVerifyStagedChannel(preview)) {
                is StudyDataImporter.StagedChannelVerifyResult.Verified -> verifyResult.handle
                is StudyDataImporter.StagedChannelVerifyResult.Failure -> {
                    preserveStagedFile = false
                    return@withContext StudyImportExecuteResult.Failure(
                        reason = verifyResult.reason,
                        message = verifyResult.message,
                        isRetryable = false,
                        stagedFilePreserved = false
                    )
                }
            }

            val preImportSnapshot = coordinator.withPreImportSafetyReadLock(database, session) { generation ->
                val pomodoroActiveUnderCoordinator =
                    isPomodoroSessionActive || (isPomodoroSessionActiveProvider?.invoke() == true)
                generation to pomodoroActiveUnderCoordinator
            }
            if (preImportSnapshot.second) {
                preserveStagedFile = true
                return@withContext StudyImportExecuteResult.Failure(
                    reason = StudyImportFailureReason.ACTIVE_POMODORO_SESSION,
                    message = "Finish or dismiss the active Pomodoro session before importing a backup.",
                    isRetryable = true,
                    stagedFilePreserved = true
                )
            }
            val currentGeneration = preImportSnapshot.first
            if (currentGeneration != sessionPreview.baselineGeneration) {
                preserveStagedFile = false
                return@withContext StudyImportExecuteResult.Failure(
                    reason = StudyImportFailureReason.STALE_GENERATION,
                    message = "Database generation changed since preview was created (expected ${sessionPreview.baselineGeneration}, actual $currentGeneration). Please re-select the backup file.",
                    isRetryable = false,
                    stagedFilePreserved = false
                )
            }

            if (isCancelled?.invoke() == true) {
                preserveStagedFile = false
                return@withContext StudyImportExecuteResult.Cancelled
            }
            currentCoroutineContext().ensureActive()

            val importedCounts = coordinator.activateImportAndRunTransaction(database, session) {
                importer.importVerifiedChannelInTransaction(
                    database = database,
                    preview = preview,
                    verifiedHandle = verifiedHandle,
                    isCancelled = isCancelled
                )
            }

            preserveStagedFile = false
            val committedResult = StudyImportExecuteResult.Success(
                resultingGeneration = sessionPreview.baselineGeneration + 1L,
                importedCounts = importedCounts,
                sourceFileName = preview.sourceFileName,
                exportedAt = preview.exportedAt
            )
            onCommitSucceeded?.invoke(committedResult)
            beforeConstructingImportSuccessHook?.invoke()
            committedResult
        } catch (_: StudyDataImporter.ImportExecutionCancelledException) {
            preserveStagedFile = false
            StudyImportExecuteResult.Cancelled
        } catch (ce: CancellationException) {
            preserveStagedFile = false
            throw ce
        } catch (e: StudyDataImporter.ImportExecutionException) {
            preserveStagedFile = e.isRetryable
            StudyImportExecuteResult.Failure(
                reason = e.reason,
                message = e.message,
                isRetryable = e.isRetryable,
                stagedFilePreserved = e.isRetryable
            )
        } catch (t: Throwable) {
            val retryable = isRetryableDatabaseThrowable(t)
            preserveStagedFile = retryable
            if (retryable) {
                StudyImportExecuteResult.Failure(
                    reason = StudyImportFailureReason.DATABASE_BUSY_OR_STORAGE_FULL,
                    message = "Database is busy or storage is full: ${t.message ?: t::class.java.simpleName}",
                    isRetryable = true,
                    stagedFilePreserved = true
                )
            } else {
                StudyImportExecuteResult.Failure(
                    reason = StudyImportFailureReason.DATABASE_CONSTRAINT_OR_WRITE_ERROR,
                    message = "Backup import failed and was rolled back: ${t.message ?: t::class.java.simpleName}",
                    isRetryable = false,
                    stagedFilePreserved = false
                )
            }
        } finally {
            withContext(NonCancellable) {
                runCatching { verifiedHandle?.close() }
                coordinator.endImportAfterFailureOrCancellation(session)
                if (!preserveStagedFile) {
                    importer.cleanupStagedFile(preview.stagedFile)
                }
            }
        }
    }

    fun cleanupStagedImportFile(stagedFile: File?, cacheDir: File? = null) {
        importerFactory(cacheDir).cleanupStagedFile(stagedFile)
    }

    fun cleanupStagedImportPreview(sessionPreview: StudyImportSessionPreview?, cacheDir: File? = null) {
        cleanupStagedImportFile(sessionPreview?.preview?.stagedFile, cacheDir)
    }

    private fun isRetryableDatabaseThrowable(throwable: Throwable): Boolean {
        return generateSequence(throwable) { it.cause }.any { cause ->
            cause is SQLiteDatabaseLockedException ||
                cause is SQLiteTableLockedException ||
                cause is SQLiteFullException
        }
    }

    companion object {
        private val SNAPSHOT_TABLE_NAMES = arrayOf(
            "user_profile",
            "subjects",
            "chapters",
            "tasks",
            "study_logs",
            "backlogs",
            "chat_messages"
        )

        internal val ALLOWED_CHAPTER_STATUSES: Set<String> = setOf(
            "NOT_STARTED",
            "THEORY_IN_PROGRESS",
            "PRACTICE_PENDING",
            "REVISION_PENDING",
            "MASTERED"
        )

        internal fun nextChapterStatus(currentStatus: String): String = when (currentStatus) {
            "NOT_STARTED" -> "THEORY_IN_PROGRESS"
            "THEORY_IN_PROGRESS" -> "PRACTICE_PENDING"
            "PRACTICE_PENDING" -> "REVISION_PENDING"
            "REVISION_PENDING" -> "MASTERED"
            else -> "NOT_STARTED"
        }
    }
}

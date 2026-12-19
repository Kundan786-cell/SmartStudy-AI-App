package com.example.viewmodel

import android.app.Application
import android.net.Uri
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import com.example.data.ai.AiMentorUnavailableException
import com.example.data.ai.GeminiClient
import com.example.data.db.AppDatabase
import com.example.data.db.ImportPhase
import com.example.data.db.MutationResult
import com.example.data.db.SnapshotReadResult
import com.example.data.export.BackupCacheTempRegistry
import com.example.data.export.ExportRecordCounts
import com.example.data.export.StudyDataExporter
import com.example.data.export.StudyDataImporter
import com.example.data.export.StudyExportFailureReason
import com.example.data.export.StudyExportResult
import com.example.data.export.StudyImportExecuteResult
import com.example.data.export.StudyImportFailureReason
import com.example.data.export.StudyImportPrepareResult
import com.example.data.export.StudyImportSessionPreview
import com.example.data.model.*
import com.example.data.preferences.ThemeMode
import com.example.data.preferences.ThemePreferencesRepository
import com.example.data.repository.BacklogCommitResult
import com.example.data.repository.BacklogRecoveryManager
import com.example.data.repository.BacklogRecoveryPlanResult
import com.example.data.repository.BacklogValidationResult
import com.example.data.repository.StudyRepository
import com.example.data.repository.TaskPlannerManager
import com.example.data.repository.TaskValidationResult
import com.example.ui.components.ImportErrorFormatter
import com.example.ui.components.ImportErrorUiState
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.isActive
import androidx.annotation.VisibleForTesting
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Monotonic elapsed-realtime clock abstraction for deadline-based Pomodoro timing.
 * Production uses [SystemPomodoroClock] backed by [SystemClock.elapsedRealtime].
 */
fun interface PomodoroClock {
    fun elapsedRealtimeMs(): Long
}

internal object SystemPomodoroClock : PomodoroClock {
    override fun elapsedRealtimeMs(): Long = SystemClock.elapsedRealtime()
}

internal data class PomodoroTaskFingerprint(
    val id: Long,
    val title: String,
    val subjectId: String,
    val createdAt: Long
) {
    fun matches(task: TaskEntity): Boolean =
        task.id == id &&
            task.title == title &&
            task.subjectId == subjectId &&
            task.createdAt == createdAt

    companion object {
        fun from(task: TaskEntity): PomodoroTaskFingerprint =
            PomodoroTaskFingerprint(
                id = task.id,
                title = task.title,
                subjectId = task.subjectId,
                createdAt = task.createdAt
            )
    }
}

data class TaskDialogState(
    val initialDate: String,
    val initialTime: String,
    val editingTask: TaskEntity? = null,
    val capturedGeneration: Long? = null
)

data class StudyUiSnapshotState(
    val snapshotState: VersionedSnapshotState = VersionedSnapshotState.Loading,
    val snapshot: VersionedStudySnapshot? = null,
    val displayedGeneration: Long? = snapshot?.generation,
    val isImportInProgress: Boolean = snapshotState is VersionedSnapshotState.SuppressedImportInProgress,
    val todayDate: String = LocalDate.now().toString(),
    val selectedDate: String = LocalDate.now().toString(),
    val tasksForToday: List<TaskEntity> = emptyList(),
    val studyLogsForToday: List<StudyLogEntity> = emptyList(),
    val tasksForSelectedDate: List<TaskEntity> = emptyList(),
    val allTasks: List<TaskEntity> = emptyList(),
    val allLoggedTaskIds: Set<Long> = emptySet(),
    val loggedMinutesByTaskId: Map<Long, Int> = emptyMap(),
    val activeBacklogsCount: Int = 0
)

sealed class StudyImportUiState {
    data object Idle : StudyImportUiState()

    data object SelectingFile : StudyImportUiState()

    data class StagingAndValidating(
        val baselineGeneration: Long? = null
    ) : StudyImportUiState()

    data class PreviewReady(
        val sessionPreview: StudyImportSessionPreview,
        val baselineGeneration: Long = sessionPreview.baselineGeneration
    ) : StudyImportUiState()

    data class Importing(
        val sessionPreview: StudyImportSessionPreview,
        val baselineGeneration: Long = sessionPreview.baselineGeneration
    ) : StudyImportUiState()

    data class Succeeded(
        val resultingGeneration: Long,
        val importedCounts: ExportRecordCounts,
        val sourceFileName: String?,
        val exportedAt: String
    ) : StudyImportUiState()

    data class Error(
        val errorState: ImportErrorUiState,
        val preservedPreview: StudyImportSessionPreview? = null
    ) : StudyImportUiState()
}

data class MutationRejectionNotice(
    val eventId: Long,
    val rejection: MutationResult.Rejected
)

@OptIn(ExperimentalCoroutinesApi::class)
class StudyViewModel internal constructor(
    application: Application,
    private val repository: StudyRepository,
    autoInitialize: Boolean = true,
    private val dataExporter: StudyDataExporter? = null,
    private val themePreferencesRepository: ThemePreferencesRepository = ThemePreferencesRepository(application),
    private val cleanupDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val savedStateHandle: SavedStateHandle = SavedStateHandle(),
    private val pomodoroClock: PomodoroClock = SystemPomodoroClock
) : AndroidViewModel(application) {

    constructor(
        application: Application,
        savedStateHandle: SavedStateHandle
    ) : this(
        application = application,
        repository = StudyRepository(AppDatabase.getDatabase(application)),
        autoInitialize = true,
        dataExporter = null,
        themePreferencesRepository = ThemePreferencesRepository(application),
        cleanupDispatcher = Dispatchers.IO,
        savedStateHandle = savedStateHandle,
        pomodoroClock = SystemPomodoroClock
    )

    constructor(application: Application) : this(
        application = application,
        savedStateHandle = SavedStateHandle()
    )

    val themeMode: StateFlow<ThemeMode> = themePreferencesRepository.themeModeFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, ThemeMode.SYSTEM)

    private val _lastValidSnapshot = MutableStateFlow<VersionedStudySnapshot?>(null)

    val versionedSnapshotState: StateFlow<VersionedSnapshotState> =
        repository.observeVersionedSnapshot()
            .onEach { state ->
                if (state is VersionedSnapshotState.Ready) {
                    val previous = _lastValidSnapshot.value
                    if (previous == null || state.snapshot.generation >= previous.generation) {
                        _lastValidSnapshot.value = state.snapshot
                        rebindRestoredPomodoroIfNeeded(state.snapshot)
                        if (previous != null && state.snapshot.generation > previous.generation) {
                            clearObsoletePreImportFailedChatState(state.snapshot.generation)
                        }
                    }
                }
            }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5000),
                initialValue = VersionedSnapshotState.Loading
            )

    private val activeOrPreservedSnapshot: Flow<VersionedStudySnapshot?> =
        versionedSnapshotState
            .map { state ->
                when (state) {
                    is VersionedSnapshotState.Ready -> state.snapshot
                    is VersionedSnapshotState.Loading,
                    is VersionedSnapshotState.SuppressedImportInProgress -> _lastValidSnapshot.value
                }
            }
            .distinctUntilChanged()

    private val _todayDate = MutableStateFlow(LocalDate.now().toString())
    val todayDate: StateFlow<String> = _todayDate.asStateFlow()

    private val _selectedDate = MutableStateFlow(LocalDate.now().toString())
    val selectedDate: StateFlow<String> = _selectedDate.asStateFlow()

    val uiSnapshotState: StateFlow<StudyUiSnapshotState> = combine(
        versionedSnapshotState,
        _todayDate,
        _selectedDate
    ) { state, today, selected ->
        val activeSnapshot = when (state) {
            is VersionedSnapshotState.Ready -> state.snapshot
            is VersionedSnapshotState.Loading,
            is VersionedSnapshotState.SuppressedImportInProgress -> _lastValidSnapshot.value
        }
        buildUiSnapshotState(
            snapshotState = state,
            snapshot = activeSnapshot,
            todayDate = today,
            selectedDate = selected
        )
    }
        .distinctUntilChanged()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(stopTimeoutMillis = 0L),
            initialValue = StudyUiSnapshotState(
                todayDate = _todayDate.value,
                selectedDate = _selectedDate.value
            )
        )

    val userProfile: StateFlow<UserProfileEntity?> = activeOrPreservedSnapshot
        .map { it?.userProfile }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val subjects: StateFlow<List<SubjectEntity>> = activeOrPreservedSnapshot
        .map { it?.subjects.orEmpty() }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val chapters: StateFlow<List<ChapterEntity>> = activeOrPreservedSnapshot
        .map { it?.chapters.orEmpty() }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val tasksForToday: StateFlow<List<TaskEntity>> = combine(
        activeOrPreservedSnapshot,
        _todayDate
    ) { snapshot, date ->
        filterAndSortTasksForDate(snapshot?.tasks.orEmpty(), date)
    }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val studyLogsForToday: StateFlow<List<StudyLogEntity>> = combine(
        activeOrPreservedSnapshot,
        _todayDate
    ) { snapshot, date ->
        snapshot?.studyLogs.orEmpty().filter { it.sessionDate == date }
    }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _selectedSlotTime = MutableStateFlow(TaskPlannerManager.defaultDynamicTime())
    val selectedSlotTime: StateFlow<String> = _selectedSlotTime.asStateFlow()

    private val _taskDialogState = MutableStateFlow<TaskDialogState?>(null)
    val taskDialogState: StateFlow<TaskDialogState?> = _taskDialogState.asStateFlow()

    val tasksForSelectedDate: StateFlow<List<TaskEntity>> = combine(
        activeOrPreservedSnapshot,
        _selectedDate
    ) { snapshot, date ->
        filterAndSortTasksForDate(snapshot?.tasks.orEmpty(), date)
    }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val allTasks: StateFlow<List<TaskEntity>> = activeOrPreservedSnapshot
        .map { TaskPlannerManager.sortTasksChronologically(it?.tasks.orEmpty()) }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val backlogs: StateFlow<List<BacklogEntity>> = activeOrPreservedSnapshot
        .map { it?.backlogs.orEmpty() }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val studyLogs: StateFlow<List<StudyLogEntity>> = activeOrPreservedSnapshot
        .map { it?.studyLogs.orEmpty() }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val chatMessages: StateFlow<List<ChatMessageEntity>> = activeOrPreservedSnapshot
        .map { it?.chatMessages.orEmpty() }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _isAiLoading = MutableStateFlow(false)
    val isAiLoading: StateFlow<Boolean> = _isAiLoading.asStateFlow()

    private val _aiMentorError = MutableStateFlow<String?>(null)
    val aiMentorError: StateFlow<String?> = _aiMentorError.asStateFlow()

    private val _pendingChatPrompt = MutableStateFlow<String?>(null)
    val pendingChatPrompt: StateFlow<String?> = _pendingChatPrompt.asStateFlow()

    private val _failedChatPrompt = MutableStateFlow<String?>(null)
    val failedChatPrompt: StateFlow<String?> = _failedChatPrompt.asStateFlow()

    private val _generatedRecoveryPlan = MutableStateFlow<BacklogRecoveryPlanResult?>(null)
    val generatedRecoveryPlan: StateFlow<BacklogRecoveryPlanResult?> = _generatedRecoveryPlan.asStateFlow()

    private val _backlogDailyBufferHours = MutableStateFlow(1.5f)
    val backlogDailyBufferHours: StateFlow<Float> = _backlogDailyBufferHours.asStateFlow()

    private val _isCommittingPlan = MutableStateFlow(false)
    val isCommittingPlan: StateFlow<Boolean> = _isCommittingPlan.asStateFlow()

    private val _backlogCommitResult = MutableStateFlow<BacklogCommitResult?>(null)
    val backlogCommitResult: StateFlow<BacklogCommitResult?> = _backlogCommitResult.asStateFlow()

    // Pomodoro Timer State
    private val _activePomodoroTask = MutableStateFlow<TaskEntity?>(null)
    val activePomodoroTask: StateFlow<TaskEntity?> = _activePomodoroTask.asStateFlow()

    private val _activePomodoroSubjectId = MutableStateFlow("general")
    val activePomodoroSubjectId: StateFlow<String> = _activePomodoroSubjectId.asStateFlow()

    private val _pomodoroTotalSeconds = MutableStateFlow(25 * 60)
    val pomodoroTotalSeconds: StateFlow<Int> = _pomodoroTotalSeconds.asStateFlow()

    private val _pomodoroRemainingSeconds = MutableStateFlow(25 * 60)
    val pomodoroRemainingSeconds: StateFlow<Int> = _pomodoroRemainingSeconds.asStateFlow()

    private val _isPomodoroRunning = MutableStateFlow(false)
    val isPomodoroRunning: StateFlow<Boolean> = _isPomodoroRunning.asStateFlow()

    private val _hasActivePomodoroSession = MutableStateFlow(false)
    val hasActivePomodoroSession: StateFlow<Boolean> = _hasActivePomodoroSession.asStateFlow()

    private val _isSavingPomodoro = MutableStateFlow(false)
    val isSavingPomodoro: StateFlow<Boolean> = _isSavingPomodoro.asStateFlow()

    private val _pomodoroSaveError = MutableStateFlow<String?>(null)
    val pomodoroSaveError: StateFlow<String?> = _pomodoroSaveError.asStateFlow()

    private val _pomodoroCloseDialogEvent = MutableStateFlow(0L)
    val pomodoroCloseDialogEvent: StateFlow<Long> = _pomodoroCloseDialogEvent.asStateFlow()

    private val _isExportingData = MutableStateFlow(false)
    val isExportingData: StateFlow<Boolean> = _isExportingData.asStateFlow()

    private val _isExportPickerPending = MutableStateFlow(false)
    val isExportPickerPending: StateFlow<Boolean> = _isExportPickerPending.asStateFlow()

    private val _exportResult = MutableStateFlow<StudyExportResult?>(null)
    val exportResult: StateFlow<StudyExportResult?> = _exportResult.asStateFlow()

    private val _importUiState = MutableStateFlow<StudyImportUiState>(StudyImportUiState.Idle)
    val importUiState: StateFlow<StudyImportUiState> = _importUiState.asStateFlow()

    private val _lastMutationRejection = MutableStateFlow<MutationResult.Rejected?>(null)
    val lastMutationRejection: StateFlow<MutationResult.Rejected?> = _lastMutationRejection.asStateFlow()

    private val rejectionNoticeSeq = AtomicLong(0L)
    private val _mutationRejectionNotice = MutableStateFlow<MutationRejectionNotice?>(null)
    val mutationRejectionNotice: StateFlow<MutationRejectionNotice?> = _mutationRejectionNotice.asStateFlow()

    private val pomodoroImportLock = Any()
    private val chatStateLock = Any()
    private val importAdmissionActive = AtomicBoolean(false)
    private val orphanCleanupScheduled = AtomicBoolean(false)
    private val cleanupExceptionHandler = CoroutineExceptionHandler { _, throwable ->
        if (throwable is CancellationException) return@CoroutineExceptionHandler
        if (isFatalJvmError(throwable)) throw throwable
        reportCleanupFailure(throwable)
    }
    private val cleanupScope = CoroutineScope(SupervisorJob() + cleanupExceptionHandler)
    private var _generatedRecoveryPlanGeneration: Long? = null
    private var activePomodoroGeneration: Long? = null
    private var currentPomodoroSessionId: String? = null
    private var lastCommittedPomodoroSessionId: String? = null
    private var savedPomodoroTaskFingerprint: PomodoroTaskFingerprint? = null
    private var awaitingPomodoroGenerationRebind: Boolean = false
    private var pomodoroTargetElapsedRealtimeMs: Long? = null
    private var finishPomodoroJob: Job? = null
    private var failedChatPromptGeneration: Long? = null
    private var activeChatJob: Job? = null
    private var activeChatRequestId: Long = 0L
    private var lastCleanedChatRequestId: Long = 0L
    private var aiStateEpoch: Long = 0L
    private var isChatLoading: Boolean = false
    private var isPlanLoading: Boolean = false
    private var pomodoroJob: Job? = null
    private var stagingJob: Job? = null
    private var importJob: Job? = null
    private var stagingCancelFlag: AtomicBoolean? = null
    private var importCancelFlag: AtomicBoolean? = null
    private val isCleared = AtomicBoolean(false)

    internal var startupJob: Job? = null
        private set

    @VisibleForTesting
    internal var startupOrphanCleanupJob: Job? = null
        private set

    @VisibleForTesting
    internal var lastStagedCleanupJob: Job? = null
        private set

    @VisibleForTesting
    internal var cleanupFailureListener: ((Throwable) -> Unit)? = null

    init {
        restorePomodoroFromSavedState()
        if (autoInitialize) {
            ensureStartupInitialized()
        }
    }

    internal fun ensureStartupInitialized() {
        scheduleStartupOrphanCleanup()
        if (startupJob != null) return
        startupJob = viewModelScope.launch {
            val initialOutcome = runStartupPass()
            recordMutationOutcome(initialOutcome)
            if (shouldAttemptStartupRecovery(initialOutcome)) {
                repository.awaitImportIdle()
                val recoveryOutcome = runStartupPass()
                recordMutationOutcome(recoveryOutcome)
            }
        }
    }

    private fun isFatalJvmError(throwable: Throwable): Boolean =
        throwable is VirtualMachineError ||
            throwable is ThreadDeath ||
            throwable is LinkageError

    private fun reportCleanupFailure(throwable: Throwable) {
        try {
            android.util.Log.w("StudyViewModel", "Cleanup operation failed", throwable)
        } catch (_: RuntimeException) {
            // Safe fallback when android.util.Log is unmocked in JVM tests
        }
        cleanupFailureListener?.invoke(throwable)
    }

    private fun reconcileDeletedTempRegistryEntry(stagedFile: File) {
        val isAbsentFromDisk = try {
            val path = stagedFile.toPath()
            !Files.exists(path, LinkOption.NOFOLLOW_LINKS) && !stagedFile.exists()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            if (isFatalJvmError(t)) throw t
            false
        }
        if (isAbsentFromDisk) {
            BackupCacheTempRegistry.unregister(stagedFile)
        }
    }

    private fun scheduleStartupOrphanCleanup() {
        if (isCleared.get() || !orphanCleanupScheduled.compareAndSet(false, true)) return
        val appCacheDir = getApplication<Application>().cacheDir
        val heldPreviewPath = try {
            extractSessionPreview(_importUiState.value)?.preview?.stagedFile?.canonicalPath
        } catch (e: Exception) {
            null
        }
        val extraProtected = if (heldPreviewPath != null) setOf(heldPreviewPath) else emptySet()
        startupOrphanCleanupJob = cleanupScope.launch(cleanupDispatcher) {
            try {
                StudyDataImporter(
                    cacheDir = appCacheDir,
                    ioDispatcher = cleanupDispatcher
                ).cleanupOrphanedStagedFiles(extraProtected)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (isFatalJvmError(t)) throw t
                reportCleanupFailure(t)
            }
            try {
                StudyDataExporter.cleanupOrphanedExportFiles(
                    cacheDir = appCacheDir,
                    extraProtectedCanonicalPaths = extraProtected
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (isFatalJvmError(t)) throw t
                reportCleanupFailure(t)
            }
        }
    }

    private suspend fun runStartupPass(): MutationResult<Unit> {
        val seedResult = repository.initializeDatabaseIfEmpty()
        if (seedResult is MutationResult.Rejected) {
            return seedResult
        }
        val startupGeneration = (seedResult as MutationResult.Success).resultingGeneration
        val countsResult = repository.reconcileSubjectCounts(startupGeneration)
        if (countsResult is MutationResult.Rejected) {
            return countsResult
        }
        return repository.reconcileStreakForToday(expectedGeneration = startupGeneration)
    }

    private fun currentReadySnapshot(): VersionedStudySnapshot? =
        (versionedSnapshotState.value as? VersionedSnapshotState.Ready)?.snapshot

    private fun requireReadySnapshotForExpectedGeneration(
        expectedGeneration: Long
    ): VersionedStudySnapshot? {
        val currentPhase = repository.importPhase.value
        if (currentPhase != ImportPhase.IDLE) {
            publishMutationRejection(MutationResult.Rejected.ImportInProgress(currentPhase))
            return null
        }
        return when (val state = versionedSnapshotState.value) {
            is VersionedSnapshotState.SuppressedImportInProgress -> {
                publishMutationRejection(MutationResult.Rejected.ImportInProgress(state.phase))
                null
            }
            is VersionedSnapshotState.Loading -> null
            is VersionedSnapshotState.Ready -> {
                if (state.snapshot.generation != expectedGeneration) {
                    publishMutationRejection(
                        MutationResult.Rejected.StaleGeneration(
                            expected = expectedGeneration,
                            actual = state.snapshot.generation
                        )
                    )
                    null
                } else {
                    state.snapshot
                }
            }
        }
    }

    private fun publishMutationRejection(rejected: MutationResult.Rejected) {
        _lastMutationRejection.value = rejected
        _mutationRejectionNotice.value = MutationRejectionNotice(
            eventId = rejectionNoticeSeq.incrementAndGet(),
            rejection = rejected
        )
    }

    fun acknowledgeMutationRejectionNotice(eventId: Long) {
        _mutationRejectionNotice.update { current ->
            if (current?.eventId == eventId) null else current
        }
    }

    private fun recordMutationOutcome(result: MutationResult<*>) {
        when (result) {
            is MutationResult.Success -> _lastMutationRejection.value = null
            is MutationResult.Rejected -> publishMutationRejection(result)
        }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch {
            themePreferencesRepository.setThemeMode(mode)
        }
    }

    fun refreshTodayDate(current: LocalDate = LocalDate.now()) {
        val currentStr = current.toString()
        if (shouldRefreshTodayDate(_todayDate.value, current)) {
            _todayDate.value = currentStr
            val readySnapshot = currentReadySnapshot() ?: return
            viewModelScope.launch {
                val result = repository.reconcileStreakForToday(
                    expectedGeneration = readySnapshot.generation,
                    today = current
                )
                recordMutationOutcome(result)
            }
        }
    }

    fun setSelectedDate(date: String) {
        if (runCatching { LocalDate.parse(date.trim()) }.isSuccess) {
            _selectedDate.value = date.trim()
        }
    }

    fun setSelectedSlotTime(time: String) {
        TaskPlannerManager.normalizeTimeOrNull(time)?.let { normalized ->
            _selectedSlotTime.value = normalized
        }
    }

    fun openCreateTaskDialog(
        expectedGeneration: Long,
        date: String = _selectedDate.value,
        time: String? = null
    ) {
        val readySnapshot = requireReadySnapshotForExpectedGeneration(expectedGeneration) ?: return
        openCreateTaskDialogWithGeneration(
            capturedGeneration = readySnapshot.generation,
            date = date,
            time = time
        )
    }

    private fun openCreateTaskDialogWithGeneration(
        capturedGeneration: Long,
        date: String,
        time: String?
    ) {
        val state = resolveCreateDialogState(
            currentSelectedDate = _selectedDate.value,
            currentSelectedTime = _selectedSlotTime.value,
            requestedDate = date,
            requestedTime = time
        ).copy(capturedGeneration = capturedGeneration)
        _selectedDate.value = state.initialDate
        _selectedSlotTime.value = state.initialTime
        _taskDialogState.value = state
    }

    fun openEditTaskDialog(task: TaskEntity, expectedGeneration: Long) {
        val readySnapshot = requireReadySnapshotForExpectedGeneration(expectedGeneration) ?: return
        _taskDialogState.value = resolveEditDialogState(
            task = task,
            fallbackDate = _selectedDate.value,
            fallbackTime = _selectedSlotTime.value
        ).copy(capturedGeneration = readySnapshot.generation)
    }

    fun dismissTaskDialog() {
        _taskDialogState.value = null
    }

    fun saveTaskFromDialog(valid: TaskValidationResult.Valid) {
        val dialogState = _taskDialogState.value ?: return
        val capturedGeneration = dialogState.capturedGeneration
        _taskDialogState.value = null
        if (capturedGeneration == null) {
            (versionedSnapshotState.value as? VersionedSnapshotState.SuppressedImportInProgress)?.let { suppressed ->
                publishMutationRejection(MutationResult.Rejected.ImportInProgress(suppressed.phase))
            }
            return
        }
        val currentEditing = dialogState.editingTask

        viewModelScope.launch {
            val result = if (currentEditing != null) {
                repository.updateTask(
                    TaskPlannerManager.applyTaskEdit(currentEditing, valid),
                    expectedGeneration = capturedGeneration
                )
            } else {
                repository.addTask(
                    TaskPlannerManager.buildNewTask(valid),
                    expectedGeneration = capturedGeneration
                )
            }
            if (result is MutationResult.Success) {
                _selectedDate.value = valid.scheduledDate
                _selectedSlotTime.value = valid.scheduledStartTime
            }
            recordMutationOutcome(result)
        }
    }

    fun saveOnboarding(
        displayName: String,
        grade: String,
        stream: String,
        targetExams: List<String>,
        targetYear: Int,
        dailyHours: Float,
        coaching: String,
        expectedGeneration: Long
    ) {
        val readySnapshot = requireReadySnapshotForExpectedGeneration(expectedGeneration) ?: return
        val sourceProfile = readySnapshot.userProfile
        val capturedGeneration = readySnapshot.generation
        viewModelScope.launch {
            val updated = applyOnboarding(
                current = sourceProfile,
                displayName = displayName,
                grade = grade,
                stream = stream,
                targetExams = targetExams,
                targetYear = targetYear,
                dailyHours = dailyHours,
                coaching = coaching
            )
            recordMutationOutcome(repository.updateProfile(updated, expectedGeneration = capturedGeneration))
        }
    }

    fun updateProfileSettings(
        displayName: String,
        schoolOrCoaching: String,
        dailyHours: Float,
        expectedGeneration: Long
    ) {
        val readySnapshot = requireReadySnapshotForExpectedGeneration(expectedGeneration) ?: return
        val sourceProfile = readySnapshot.userProfile ?: return
        val capturedGeneration = readySnapshot.generation
        viewModelScope.launch {
            val updated = applyProfileSettings(
                current = sourceProfile,
                displayName = displayName,
                schoolOrCoaching = schoolOrCoaching,
                dailyHours = dailyHours
            )
            recordMutationOutcome(repository.updateProfile(updated, expectedGeneration = capturedGeneration))
        }
    }

    fun resetOnboarding(expectedGeneration: Long) {
        val readySnapshot = requireReadySnapshotForExpectedGeneration(expectedGeneration) ?: return
        val sourceProfile = readySnapshot.userProfile
        val capturedGeneration = readySnapshot.generation
        viewModelScope.launch {
            recordMutationOutcome(
                repository.updateProfile(
                    applyResetOnboarding(sourceProfile),
                    expectedGeneration = capturedGeneration
                )
            )
        }
    }

    fun createTask(
        subjectId: String,
        title: String,
        description: String,
        taskType: String,
        priority: String,
        scheduledDate: String,
        scheduledStartTime: String,
        estimatedMinutes: Int,
        expectedGeneration: Long
    ) {
        val readySnapshot = requireReadySnapshotForExpectedGeneration(expectedGeneration) ?: return
        val capturedGeneration = readySnapshot.generation
        viewModelScope.launch {
            val result = repository.addTask(
                TaskEntity(
                    subjectId = subjectId,
                    title = title,
                    description = description,
                    taskType = taskType,
                    priority = priority,
                    scheduledDate = scheduledDate,
                    scheduledStartTime = scheduledStartTime,
                    estimatedMinutes = estimatedMinutes,
                    status = "PENDING"
                ),
                expectedGeneration = capturedGeneration
            )
            recordMutationOutcome(result)
        }
    }

    fun toggleTask(task: TaskEntity, expectedGeneration: Long) {
        val readySnapshot = requireReadySnapshotForExpectedGeneration(expectedGeneration) ?: return
        val capturedGeneration = readySnapshot.generation
        viewModelScope.launch {
            recordMutationOutcome(
                repository.toggleTaskCompletion(task, expectedGeneration = capturedGeneration)
            )
        }
    }

    fun deleteTask(task: TaskEntity, expectedGeneration: Long) {
        val readySnapshot = requireReadySnapshotForExpectedGeneration(expectedGeneration) ?: return
        deleteTaskWithReadySnapshot(task, readySnapshot)
    }

    private fun deleteTaskWithReadySnapshot(
        task: TaskEntity,
        readySnapshot: VersionedStudySnapshot
    ) {
        val capturedGeneration = readySnapshot.generation
        synchronized(pomodoroImportLock) {
            val activeTask = _activePomodoroTask.value
            val fingerprint = savedPomodoroTaskFingerprint
            if ((activeTask != null && activeTask.id == task.id) ||
                (fingerprint != null && fingerprint.id == task.id)
            ) {
                val preservedSubject = activeTask?.subjectId?.takeIf { it.isNotBlank() }
                    ?: fingerprint?.subjectId?.takeIf { it.isNotBlank() }
                    ?: _activePomodoroSubjectId.value.ifBlank { "general" }
                _activePomodoroSubjectId.value = preservedSubject
                _activePomodoroTask.value = null
                savedPomodoroTaskFingerprint = null
                persistPomodoroStateLocked()
            }
        }
        viewModelScope.launch {
            recordMutationOutcome(
                repository.deleteTask(task, expectedGeneration = capturedGeneration)
            )
        }
    }

    fun setBacklogDailyBufferHours(hours: Float) {
        val clamped = hours.coerceIn(0f, 4f)
        val snapped = (clamped * 2f).roundToInt() / 2f
        _backlogDailyBufferHours.value = snapped
    }

    fun addBacklog(
        subjectId: String,
        chapterName: String,
        topicTitle: String,
        urgency: String,
        difficulty: String,
        estimatedHours: Float,
        reason: String,
        expectedGeneration: Long
    ) {
        val validation = BacklogRecoveryManager.validateBacklogInput(
            subjectId = subjectId,
            chapterName = chapterName,
            topicTitle = topicTitle,
            urgency = urgency,
            difficulty = difficulty,
            estimatedHours = estimatedHours,
            createdReason = reason
        )
        if (validation !is BacklogValidationResult.Valid) return

        val readySnapshot = requireReadySnapshotForExpectedGeneration(expectedGeneration) ?: return
        val capturedGeneration = readySnapshot.generation
        viewModelScope.launch {
            val item = BacklogRecoveryManager.buildBacklogEntity(validation)
            val result = repository.addBacklog(item, expectedGeneration = capturedGeneration)
            if (result is MutationResult.Success) {
                _backlogCommitResult.value = null
            }
            recordMutationOutcome(result)
        }
    }

    fun markBacklogCleared(backlog: BacklogEntity, expectedGeneration: Long) {
        val readySnapshot = requireReadySnapshotForExpectedGeneration(expectedGeneration) ?: return
        val capturedGeneration = readySnapshot.generation
        viewModelScope.launch {
            val updated = backlog.copy(status = "CLEARED", recoveredHours = backlog.estimatedHoursToClear)
            val result = repository.updateBacklog(updated, expectedGeneration = capturedGeneration)
            if (result is MutationResult.Success) {
                val existingPlan = _generatedRecoveryPlan.value
                if (existingPlan != null && existingPlan.scheduledItems.any { it.backlogId == backlog.id }) {
                    _generatedRecoveryPlan.value = null
                    _generatedRecoveryPlanGeneration = null
                }
            }
            recordMutationOutcome(result)
        }
    }

    fun generateBacklogRecoveryPlan(expectedGeneration: Long) {
        val readySnapshot = requireReadySnapshotForExpectedGeneration(expectedGeneration) ?: return
        generateBacklogRecoveryPlanFromSnapshot(readySnapshot)
    }

    private fun generateBacklogRecoveryPlanFromSnapshot(readySnapshot: VersionedStudySnapshot) {
        val snapshotGeneration = readySnapshot.generation
        val activeBacklogs = readySnapshot.backlogs.filter { it.status != "CLEARED" }
        viewModelScope.launch {
            setPlanLoading(true)
            _backlogCommitResult.value = null
            try {
                when (
                    val planResult = repository.generateBacklogRecoveryPlan(
                        backlogs = activeBacklogs,
                        dailyBufferHours = _backlogDailyBufferHours.value
                    )
                ) {
                    is SnapshotReadResult.Available -> {
                        if (planResult.generation == snapshotGeneration) {
                            _generatedRecoveryPlan.value = planResult.value
                            _generatedRecoveryPlanGeneration = planResult.generation
                            _lastMutationRejection.value = null
                        } else {
                            _generatedRecoveryPlan.value = null
                            _generatedRecoveryPlanGeneration = null
                            publishMutationRejection(
                                MutationResult.Rejected.StaleGeneration(
                                    expected = snapshotGeneration,
                                    actual = planResult.generation
                                )
                            )
                        }
                    }
                    is SnapshotReadResult.SuppressedImportInProgress -> {
                        publishMutationRejection(MutationResult.Rejected.ImportInProgress(planResult.phase))
                    }
                }
            } finally {
                setPlanLoading(false)
            }
        }
    }

    fun dismissRecoveryPlan() {
        _generatedRecoveryPlan.value = null
        _generatedRecoveryPlanGeneration = null
    }

    fun dismissBacklogCommitFeedback() {
        _backlogCommitResult.value = null
    }

    fun applyRecoveryPlan(onCleanSuccess: () -> Unit = {}) {
        if (_isCommittingPlan.value) return
        val plan = _generatedRecoveryPlan.value ?: return
        val capturedGeneration = _generatedRecoveryPlanGeneration ?: return
        if (plan.scheduledItems.isEmpty() && plan.missedTaskIdsByBacklog.isEmpty()) return

        viewModelScope.launch {
            _isCommittingPlan.value = true
            try {
                when (val mutationResult = repository.commitBacklogPlanToTasks(plan, capturedGeneration)) {
                    is MutationResult.Success -> {
                        _lastMutationRejection.value = null
                        val result = mutationResult.value
                        _backlogCommitResult.value = result
                        val hasChanges = result.createdTasksCount > 0 ||
                            result.rescheduledTasksCount > 0 ||
                            result.reconciledMissedTasksCount > 0 ||
                            result.skippedDuplicatesCount > 0
                        if (!result.hasPartialFailure && hasChanges) {
                            _generatedRecoveryPlan.value = null
                            _generatedRecoveryPlanGeneration = null
                        }
                        if ((result.createdTasksCount > 0 || result.rescheduledTasksCount > 0) && !result.hasPartialFailure) {
                            onCleanSuccess()
                        }
                    }
                    is MutationResult.Rejected -> {
                        publishMutationRejection(mutationResult)
                    }
                }
            } finally {
                _isCommittingPlan.value = false
            }
        }
    }

    fun updateChapterProgress(
        chapter: ChapterEntity,
        newStatus: String,
        confidence: Int,
        expectedGeneration: Long
    ) {
        val readySnapshot = requireReadySnapshotForExpectedGeneration(expectedGeneration) ?: return
        val capturedGeneration = readySnapshot.generation
        viewModelScope.launch {
            val updated = chapter.copy(status = newStatus, confidenceLevel = confidence)
            recordMutationOutcome(
                repository.updateChapterStatus(updated, expectedGeneration = capturedGeneration)
            )
        }
    }

    private fun syncAiLoadingStateLocked() {
        _isAiLoading.value = isChatLoading || isPlanLoading
    }

    private fun setPlanLoading(loading: Boolean) {
        synchronized(chatStateLock) {
            isPlanLoading = loading
            syncAiLoadingStateLocked()
        }
    }

    private fun clearObsoletePreImportFailedChatState(newGeneration: Long) {
        synchronized(chatStateLock) {
            val failedGen = failedChatPromptGeneration ?: return
            if (!isChatLoading && activeChatJob?.isActive != true && failedGen < newGeneration) {
                _failedChatPrompt.value = null
                failedChatPromptGeneration = null
                _aiMentorError.value = null
            }
        }
    }

    private fun resetAiChatStateLocked() {
        aiStateEpoch += 1L
        val jobToCancel = activeChatJob
        activeChatJob = null
        activeChatRequestId += 1L
        isChatLoading = false
        syncAiLoadingStateLocked()
        _aiMentorError.value = null
        _pendingChatPrompt.value = null
        _failedChatPrompt.value = null
        failedChatPromptGeneration = null
        jobToCancel?.cancel()
    }

    private fun cleanupPendingIfOwnedLocked(requestId: Long) {
        if (lastCleanedChatRequestId >= requestId) return
        if (activeChatRequestId == requestId) {
            lastCleanedChatRequestId = requestId
            activeChatJob = null
            isChatLoading = false
            syncAiLoadingStateLocked()
            _pendingChatPrompt.value = null
        }
    }

    fun dismissAiMentorError() {
        synchronized(chatStateLock) {
            _aiMentorError.value = null
        }
    }

    fun dismissFailedChatPrompt() {
        synchronized(chatStateLock) {
            _failedChatPrompt.value = null
            failedChatPromptGeneration = null
            _aiMentorError.value = null
        }
    }

    fun sendChatMessage(text: String, expectedGeneration: Long) {
        if (isCleared.get()) return
        val normalizedPrompt = text.trim()
        if (normalizedPrompt.isEmpty()) return

        val readySnapshot = requireReadySnapshotForExpectedGeneration(expectedGeneration) ?: return
        val capturedGeneration = readySnapshot.generation

        val (requestId, startEpoch) = synchronized(chatStateLock) {
            if (isCleared.get() ||
                isChatLoading ||
                activeChatJob?.isActive == true ||
                _pendingChatPrompt.value != null ||
                _failedChatPrompt.value != null
            ) {
                return
            }
            val nextRequestId = activeChatRequestId + 1L
            activeChatRequestId = nextRequestId
            val currentEpoch = aiStateEpoch
            isChatLoading = true
            syncAiLoadingStateLocked()
            _aiMentorError.value = null
            _pendingChatPrompt.value = normalizedPrompt
            nextRequestId to currentEpoch
        }

        launchChatRequest(
            prompt = normalizedPrompt,
            capturedGeneration = capturedGeneration,
            requestId = requestId,
            startEpoch = startEpoch
        )
    }

    fun retryFailedChatMessage(expectedGeneration: Long? = null) {
        if (isCleared.get()) return

        val (failedPrompt, capturedFailedGen) = synchronized(chatStateLock) {
            if (isCleared.get() ||
                isChatLoading ||
                activeChatJob?.isActive == true ||
                _pendingChatPrompt.value != null
            ) {
                return
            }
            val prompt = _failedChatPrompt.value ?: return
            val failedGen = failedChatPromptGeneration ?: return
            prompt to failedGen
        }

        val targetExpectedGeneration = expectedGeneration ?: capturedFailedGen
        val readySnapshot = requireReadySnapshotForExpectedGeneration(targetExpectedGeneration) ?: return

        val (requestId, startEpoch) = synchronized(chatStateLock) {
            if (isCleared.get() ||
                isChatLoading ||
                activeChatJob?.isActive == true ||
                _pendingChatPrompt.value != null
            ) {
                return
            }
            val currentFailedPrompt = _failedChatPrompt.value ?: return
            val currentFailedGen = failedChatPromptGeneration ?: return
            if (currentFailedPrompt != failedPrompt || currentFailedGen != capturedFailedGen) {
                return
            }
            if (readySnapshot.generation != currentFailedGen) {
                _failedChatPrompt.value = null
                failedChatPromptGeneration = null
                _aiMentorError.value = null
                publishMutationRejection(
                    MutationResult.Rejected.StaleGeneration(
                        expected = currentFailedGen,
                        actual = readySnapshot.generation
                    )
                )
                return
            }

            val nextRequestId = activeChatRequestId + 1L
            activeChatRequestId = nextRequestId
            val currentEpoch = aiStateEpoch
            isChatLoading = true
            syncAiLoadingStateLocked()
            _aiMentorError.value = null
            _failedChatPrompt.value = null
            failedChatPromptGeneration = null
            _pendingChatPrompt.value = currentFailedPrompt
            nextRequestId to currentEpoch
        }

        launchChatRequest(
            prompt = failedPrompt,
            capturedGeneration = capturedFailedGen,
            requestId = requestId,
            startEpoch = startEpoch
        )
    }

    private fun launchChatRequest(
        prompt: String,
        capturedGeneration: Long,
        requestId: Long,
        startEpoch: Long
    ) {
        val launchedJob = viewModelScope.launch {
            try {
                val result = repository.sendChatMessage(
                    userText = prompt,
                    expectedGeneration = capturedGeneration
                )
                synchronized(chatStateLock) {
                    if (aiStateEpoch == startEpoch &&
                        activeChatRequestId == requestId &&
                        !isCleared.get()
                    ) {
                        when (result) {
                            is MutationResult.Success -> {
                                _aiMentorError.value = null
                                _failedChatPrompt.value = null
                                failedChatPromptGeneration = null
                                _pendingChatPrompt.value = null
                                recordMutationOutcome(result)
                            }
                            is MutationResult.Rejected -> {
                                _failedChatPrompt.value = null
                                failedChatPromptGeneration = null
                                _pendingChatPrompt.value = null
                                recordMutationOutcome(result)
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: AiMentorUnavailableException) {
                synchronized(chatStateLock) {
                    if (aiStateEpoch == startEpoch &&
                        activeChatRequestId == requestId &&
                        !isCleared.get()
                    ) {
                        _aiMentorError.value = GeminiClient.UNAVAILABLE_MESSAGE
                        _failedChatPrompt.value = prompt
                        failedChatPromptGeneration = capturedGeneration
                        _pendingChatPrompt.value = null
                    }
                }
            } catch (_: Exception) {
                synchronized(chatStateLock) {
                    if (aiStateEpoch == startEpoch &&
                        activeChatRequestId == requestId &&
                        !isCleared.get()
                    ) {
                        _aiMentorError.value = GeminiClient.UNAVAILABLE_MESSAGE
                        _failedChatPrompt.value = prompt
                        failedChatPromptGeneration = capturedGeneration
                        _pendingChatPrompt.value = null
                    }
                }
            } finally {
                synchronized(chatStateLock) {
                    cleanupPendingIfOwnedLocked(requestId)
                }
            }
        }
        synchronized(chatStateLock) {
            if (launchedJob.isActive && activeChatRequestId == requestId && aiStateEpoch == startEpoch) {
                activeChatJob = launchedJob
            }
        }
        launchedJob.invokeOnCompletion {
            synchronized(chatStateLock) {
                cleanupPendingIfOwnedLocked(requestId)
            }
        }
    }

    fun clearChat(expectedGeneration: Long) {
        val readySnapshot = requireReadySnapshotForExpectedGeneration(expectedGeneration) ?: return
        val capturedGeneration = readySnapshot.generation
        viewModelScope.launch {
            val outcome = repository.clearChat(expectedGeneration = capturedGeneration)
            if (outcome is MutationResult.Success) {
                synchronized(chatStateLock) {
                    resetAiChatStateLocked()
                }
            }
            recordMutationOutcome(outcome)
        }
    }

    // Pomodoro Timer Controls
    //
    // Persistence limitation: SavedStateHandle + Room recordStudySession() without a durable
    // database idempotency key cannot guarantee crash-proof exactly-once persistence if the OS
    // kills the process after Room commits the StudyLogEntity transaction and before
    // SavedStateHandle records lastCommittedPomodoroSessionId. SavedStateHandle also does not
    // survive user force-stop or device reboot (where clock rollback falls back to paused state).
    private fun persistPomodoroStateLocked() {
        savedStateHandle[KEY_POMO_LAST_COMMITTED_SESSION_ID] = lastCommittedPomodoroSessionId
        val hasSession = _hasActivePomodoroSession.value && !currentPomodoroSessionId.isNullOrBlank()
        savedStateHandle[KEY_POMO_HAS_ACTIVE] = hasSession
        if (!hasSession) {
            savedStateHandle.remove<String>(KEY_POMO_SESSION_ID)
            savedStateHandle.remove<Boolean>(KEY_POMO_IS_RUNNING)
            savedStateHandle.remove<Int>(KEY_POMO_TOTAL_SECONDS)
            savedStateHandle.remove<Int>(KEY_POMO_REMAINING_SECONDS)
            savedStateHandle.remove<Long>(KEY_POMO_TARGET_ELAPSED_MS)
            savedStateHandle.remove<Long>(KEY_POMO_SAVED_ELAPSED_MS)
            savedStateHandle.remove<String>(KEY_POMO_SUBJECT_ID)
            savedStateHandle.remove<Boolean>(KEY_POMO_HAS_TASK)
            savedStateHandle.remove<Long>(KEY_POMO_TASK_ID)
            savedStateHandle.remove<String>(KEY_POMO_TASK_TITLE)
            savedStateHandle.remove<String>(KEY_POMO_TASK_SUBJECT_ID)
            savedStateHandle.remove<Long>(KEY_POMO_TASK_CREATED_AT)
            return
        }

        val nowMs = pomodoroClock.elapsedRealtimeMs()
        val isRunning = _isPomodoroRunning.value && pomodoroTargetElapsedRealtimeMs != null
        savedStateHandle[KEY_POMO_SESSION_ID] = currentPomodoroSessionId
        savedStateHandle[KEY_POMO_IS_RUNNING] = isRunning
        savedStateHandle[KEY_POMO_TOTAL_SECONDS] = _pomodoroTotalSeconds.value
        savedStateHandle[KEY_POMO_REMAINING_SECONDS] = _pomodoroRemainingSeconds.value
        savedStateHandle[KEY_POMO_TARGET_ELAPSED_MS] = if (isRunning) pomodoroTargetElapsedRealtimeMs else null
        savedStateHandle[KEY_POMO_SAVED_ELAPSED_MS] = nowMs
        savedStateHandle[KEY_POMO_SUBJECT_ID] = _activePomodoroSubjectId.value.ifBlank { "general" }

        val fingerprint = _activePomodoroTask.value?.let(PomodoroTaskFingerprint::from)
            ?: savedPomodoroTaskFingerprint
        savedStateHandle[KEY_POMO_HAS_TASK] = fingerprint != null
        if (fingerprint != null) {
            savedStateHandle[KEY_POMO_TASK_ID] = fingerprint.id
            savedStateHandle[KEY_POMO_TASK_TITLE] = fingerprint.title
            savedStateHandle[KEY_POMO_TASK_SUBJECT_ID] = fingerprint.subjectId
            savedStateHandle[KEY_POMO_TASK_CREATED_AT] = fingerprint.createdAt
        } else {
            savedStateHandle.remove<Long>(KEY_POMO_TASK_ID)
            savedStateHandle.remove<String>(KEY_POMO_TASK_TITLE)
            savedStateHandle.remove<String>(KEY_POMO_TASK_SUBJECT_ID)
            savedStateHandle.remove<Long>(KEY_POMO_TASK_CREATED_AT)
        }
    }

    private fun restorePomodoroFromSavedState() {
        var shouldStartCountdown = false
        synchronized(pomodoroImportLock) {
            lastCommittedPomodoroSessionId = savedStateHandle.get<String>(KEY_POMO_LAST_COMMITTED_SESSION_ID)
                ?.takeIf { it.isNotBlank() }
            val hasActive = savedStateHandle.get<Boolean>(KEY_POMO_HAS_ACTIVE) == true
            val sessionId = savedStateHandle.get<String>(KEY_POMO_SESSION_ID)
                ?.takeIf { it.isNotBlank() }

            if (!hasActive || sessionId == null || sessionId == lastCommittedPomodoroSessionId) {
                if (hasActive || sessionId != null) {
                    clearPomodoroStateLocked(clearLastCommitted = false)
                }
                return
            }

            val totalSeconds = savedStateHandle.get<Int>(KEY_POMO_TOTAL_SECONDS)
            val savedRemainingSeconds = savedStateHandle.get<Int>(KEY_POMO_REMAINING_SECONDS)
            if (totalSeconds == null || totalSeconds <= 0 || savedRemainingSeconds == null) {
                clearPomodoroStateLocked(clearLastCommitted = false)
                return
            }

            val clampedSavedRemaining = savedRemainingSeconds.coerceIn(0, totalSeconds)
            val savedSubjectId = savedStateHandle.get<String>(KEY_POMO_SUBJECT_ID)
                ?.takeIf { it.isNotBlank() } ?: "general"

            val hasTask = savedStateHandle.get<Boolean>(KEY_POMO_HAS_TASK) == true
            val restoredFingerprint = if (hasTask) {
                val taskId = savedStateHandle.get<Long>(KEY_POMO_TASK_ID)
                val taskTitle = savedStateHandle.get<String>(KEY_POMO_TASK_TITLE)
                val taskSubjectId = savedStateHandle.get<String>(KEY_POMO_TASK_SUBJECT_ID)
                val taskCreatedAt = savedStateHandle.get<Long>(KEY_POMO_TASK_CREATED_AT)
                if (taskId != null && taskTitle != null && taskSubjectId != null && taskCreatedAt != null) {
                    PomodoroTaskFingerprint(
                        id = taskId,
                        title = taskTitle,
                        subjectId = taskSubjectId,
                        createdAt = taskCreatedAt
                    )
                } else {
                    null
                }
            } else {
                null
            }

            val savedIsRunning = savedStateHandle.get<Boolean>(KEY_POMO_IS_RUNNING) == true
            val savedTargetMs = savedStateHandle.get<Long>(KEY_POMO_TARGET_ELAPSED_MS)
            val savedAtMs = savedStateHandle.get<Long>(KEY_POMO_SAVED_ELAPSED_MS)
            val nowMs = pomodoroClock.elapsedRealtimeMs()

            val restoredRunning: Boolean
            val restoredRemaining: Int
            val restoredTargetMs: Long?
            if (savedIsRunning && savedTargetMs != null && savedAtMs != null && nowMs >= savedAtMs) {
                val maxDurationMs = totalSeconds.toLong() * 1000L
                val remainingMs = (savedTargetMs - nowMs).coerceIn(0L, maxDurationMs)
                restoredRemaining = ceilMillisToSeconds(remainingMs).coerceIn(0, totalSeconds)
                if (restoredRemaining <= 0) {
                    restoredRunning = false
                    restoredTargetMs = null
                } else {
                    restoredRunning = true
                    restoredTargetMs = nowMs + remainingMs
                }
            } else {
                // Paused session or monotonic clock rolled back (e.g., reboot): restore safely as paused.
                restoredRunning = false
                restoredRemaining = clampedSavedRemaining
                restoredTargetMs = null
            }

            currentPomodoroSessionId = sessionId
            // Never trust a previous process's dbGeneration; wait for the new process's first Ready snapshot.
            activePomodoroGeneration = null
            awaitingPomodoroGenerationRebind = true
            savedPomodoroTaskFingerprint = restoredFingerprint
            _activePomodoroTask.value = null
            _activePomodoroSubjectId.value = savedSubjectId.ifBlank {
                restoredFingerprint?.subjectId?.takeIf { it.isNotBlank() } ?: "general"
            }
            _pomodoroTotalSeconds.value = totalSeconds
            _pomodoroRemainingSeconds.value = restoredRemaining
            _isPomodoroRunning.value = restoredRunning
            pomodoroTargetElapsedRealtimeMs = restoredTargetMs
            _hasActivePomodoroSession.value = true
            _isSavingPomodoro.value = false
            _pomodoroSaveError.value = null
            persistPomodoroStateLocked()
            shouldStartCountdown = restoredRunning
        }
        if (shouldStartCountdown) {
            synchronized(pomodoroImportLock) {
                if (_isPomodoroRunning.value && !isCleared.get()) {
                    launchPomodoroCountdownLocked()
                }
            }
        }
    }

    private fun rebindRestoredPomodoroIfNeeded(snapshot: VersionedStudySnapshot) {
        synchronized(pomodoroImportLock) {
            if (!awaitingPomodoroGenerationRebind || !_hasActivePomodoroSession.value) return
            val fingerprint = savedPomodoroTaskFingerprint
            if (fingerprint != null) {
                val matchedTask = snapshot.tasks.firstOrNull { it.id == fingerprint.id }
                if (matchedTask != null && fingerprint.matches(matchedTask)) {
                    _activePomodoroTask.value = matchedTask
                    _activePomodoroSubjectId.value = matchedTask.subjectId.ifBlank {
                        _activePomodoroSubjectId.value.ifBlank { "general" }
                    }
                } else {
                    // Task deleted, imported over, or modified: detach task while preserving subject and elapsed time.
                    _activePomodoroTask.value = null
                    savedPomodoroTaskFingerprint = null
                    _activePomodoroSubjectId.value = _activePomodoroSubjectId.value.ifBlank {
                        fingerprint.subjectId.ifBlank { "general" }
                    }
                }
            } else {
                _activePomodoroTask.value = null
            }
            activePomodoroGeneration = snapshot.generation
            awaitingPomodoroGenerationRebind = false
            persistPomodoroStateLocked()
        }
    }

    private fun clearPomodoroStateLocked(clearLastCommitted: Boolean) {
        pomodoroJob?.cancel()
        pomodoroJob = null
        pomodoroTargetElapsedRealtimeMs = null
        _isPomodoroRunning.value = false
        _hasActivePomodoroSession.value = false
        _isSavingPomodoro.value = false
        _pomodoroSaveError.value = null
        activePomodoroGeneration = null
        currentPomodoroSessionId = null
        savedPomodoroTaskFingerprint = null
        awaitingPomodoroGenerationRebind = false
        if (clearLastCommitted) {
            lastCommittedPomodoroSessionId = null
        }
        _pomodoroRemainingSeconds.value = _pomodoroTotalSeconds.value
        _activePomodoroTask.value = null
        _activePomodoroSubjectId.value = "general"
        persistPomodoroStateLocked()
    }

    private fun syncPomodoroRemainingFromDeadlineLocked(nowMs: Long): Long {
        val targetMs = pomodoroTargetElapsedRealtimeMs
        if (targetMs == null) {
            return _pomodoroRemainingSeconds.value.toLong() * 1000L
        }
        val maxDurationMs = _pomodoroTotalSeconds.value.toLong() * 1000L
        val remainingMs = (targetMs - nowMs).coerceIn(0L, maxDurationMs)
        val nextSeconds = ceilMillisToSeconds(remainingMs).coerceIn(0, _pomodoroTotalSeconds.value)
        if (_pomodoroRemainingSeconds.value != nextSeconds) {
            _pomodoroRemainingSeconds.value = nextSeconds
        }
        return remainingMs
    }

    private fun isImportAdmissionOrPhaseActiveLocked(): Boolean {
        val currentImport = _importUiState.value
        return importAdmissionActive.get() ||
            stagingJob?.isActive == true ||
            importJob?.isActive == true ||
            currentImport is StudyImportUiState.SelectingFile ||
            currentImport is StudyImportUiState.StagingAndValidating ||
            currentImport is StudyImportUiState.PreviewReady ||
            currentImport is StudyImportUiState.Importing ||
            repository.importPhase.value != ImportPhase.IDLE
    }

    private fun resolveActiveImportPhaseForRejection(): ImportPhase =
        repository.importPhase.value

    fun startPomodoroForTask(
        task: TaskEntity?,
        expectedGeneration: Long,
        durationMinutes: Int? = null
    ) {
        synchronized(pomodoroImportLock) {
            if (isCleared.get()) return
            if (_isSavingPomodoro.value || finishPomodoroJob?.isActive == true) return
            if (isImportAdmissionOrPhaseActiveLocked()) {
                publishMutationRejection(
                    MutationResult.Rejected.ImportInProgress(
                        resolveActiveImportPhaseForRejection()
                    )
                )
                return
            }
            val readySnapshot = requireReadySnapshotForExpectedGeneration(expectedGeneration) ?: return
            startPomodoroSessionInternalLocked(
                task = task,
                durationMinutes = durationMinutes,
                startGeneration = readySnapshot.generation,
                snapshotStudyLogs = readySnapshot.studyLogs
            )
        }
    }

    private fun startPomodoroSessionInternalLocked(
        task: TaskEntity?,
        durationMinutes: Int?,
        startGeneration: Long,
        snapshotStudyLogs: List<StudyLogEntity>
    ) {
        activePomodoroGeneration = startGeneration
        awaitingPomodoroGenerationRebind = false
        currentPomodoroSessionId = UUID.randomUUID().toString()
        savedPomodoroTaskFingerprint = task?.let(PomodoroTaskFingerprint::from)
        _pomodoroSaveError.value = null
        _isSavingPomodoro.value = false

        val cachedLogged = if (task != null) {
            snapshotStudyLogs
                .filter { it.taskId == task.id }
                .sumOf { it.sessionMinutes.coerceAtLeast(0) }
        } else {
            0
        }
        val initialMinutes = (
            durationMinutes ?: BacklogRecoveryManager.resolvePomodoroDurationMinutes(task, cachedLogged)
            ).coerceAtLeast(1)

        val totalSeconds = initialMinutes * 60
        _activePomodoroTask.value = task
        _activePomodoroSubjectId.value = task?.subjectId?.takeIf { it.isNotBlank() } ?: "general"
        _pomodoroTotalSeconds.value = totalSeconds
        _pomodoroRemainingSeconds.value = totalSeconds
        pomodoroTargetElapsedRealtimeMs = pomodoroClock.elapsedRealtimeMs() + (totalSeconds.toLong() * 1000L)
        _isPomodoroRunning.value = true
        _hasActivePomodoroSession.value = true
        persistPomodoroStateLocked()

        launchPomodoroCountdownLocked()
    }

    fun refreshPomodoroCountdown() {
        var shouldAutoFinish = false
        synchronized(pomodoroImportLock) {
            if (isCleared.get() || !_hasActivePomodoroSession.value || !_isPomodoroRunning.value) {
                return
            }
            if (_isSavingPomodoro.value || finishPomodoroJob?.isActive == true) {
                return
            }
            val nowMs = pomodoroClock.elapsedRealtimeMs()
            val remainingMs = syncPomodoroRemainingFromDeadlineLocked(nowMs)
            if (remainingMs <= 0L) {
                _pomodoroRemainingSeconds.value = 0
                _isPomodoroRunning.value = false
                pomodoroTargetElapsedRealtimeMs = null
                pomodoroJob?.cancel()
                pomodoroJob = null
                shouldAutoFinish = !isImportAdmissionOrPhaseActiveLocked() &&
                    !awaitingPomodoroGenerationRebind &&
                    activePomodoroGeneration != null
                persistPomodoroStateLocked()
            } else {
                persistPomodoroStateLocked()
                launchPomodoroCountdownLocked()
            }
        }
        if (shouldAutoFinish) {
            finishPomodoroSession()
        }
    }

    private fun launchPomodoroCountdownLocked() {
        pomodoroJob?.cancel()
        val countdownJob = viewModelScope.launch(start = CoroutineStart.LAZY) {
            val selfJob = currentCoroutineContext()[Job]
            while (selfJob?.isActive == true) {
                val waitMs = synchronized(pomodoroImportLock) {
                    if (isCleared.get() ||
                        pomodoroJob !== selfJob ||
                        !_isPomodoroRunning.value ||
                        _isSavingPomodoro.value
                    ) {
                        return@synchronized null
                    }
                    val nowMs = pomodoroClock.elapsedRealtimeMs()
                    val remainingMs = syncPomodoroRemainingFromDeadlineLocked(nowMs)
                    if (remainingMs <= 0L) {
                        0L
                    } else {
                        computeNextCountdownDelayMs(remainingMs)
                    }
                } ?: break

                if (waitMs > 0L) {
                    delay(waitMs)
                }

                var reachedZero = false
                var shouldAutoFinish = false
                val stillRunning = synchronized(pomodoroImportLock) {
                    if (selfJob.isActive != true ||
                        isCleared.get() ||
                        pomodoroJob !== selfJob ||
                        !_isPomodoroRunning.value ||
                        _isSavingPomodoro.value
                    ) {
                        return@synchronized false
                    }
                    val nowMs = pomodoroClock.elapsedRealtimeMs()
                    val remainingMs = syncPomodoroRemainingFromDeadlineLocked(nowMs)
                    if (remainingMs <= 0L) {
                        _pomodoroRemainingSeconds.value = 0
                        _isPomodoroRunning.value = false
                        pomodoroTargetElapsedRealtimeMs = null
                        pomodoroJob = null
                        reachedZero = true
                        shouldAutoFinish = !isImportAdmissionOrPhaseActiveLocked() &&
                            !awaitingPomodoroGenerationRebind &&
                            activePomodoroGeneration != null
                        persistPomodoroStateLocked()
                        false
                    } else {
                        persistPomodoroStateLocked()
                        true
                    }
                }
                if (reachedZero) {
                    if (shouldAutoFinish) {
                        finishPomodoroSession()
                    }
                    break
                }
                if (!stillRunning) break
            }
        }
        pomodoroJob = countdownJob
        countdownJob.start()
    }

    fun togglePomodoroPause() {
        var shouldFinishCompletedSession = false
        synchronized(pomodoroImportLock) {
            if (_isSavingPomodoro.value || finishPomodoroJob?.isActive == true) return
            if (_isPomodoroRunning.value) {
                val nowMs = pomodoroClock.elapsedRealtimeMs()
                syncPomodoroRemainingFromDeadlineLocked(nowMs)
                _isPomodoroRunning.value = false
                pomodoroTargetElapsedRealtimeMs = null
                pomodoroJob?.cancel()
                pomodoroJob = null
                persistPomodoroStateLocked()
            } else {
                if (isCleared.get()) return
                if (isImportAdmissionOrPhaseActiveLocked()) {
                    publishMutationRejection(
                        MutationResult.Rejected.ImportInProgress(
                            resolveActiveImportPhaseForRejection()
                        )
                    )
                    return
                }
                if (_pomodoroRemainingSeconds.value <= 0 &&
                    (_hasActivePomodoroSession.value || activePomodoroGeneration != null)
                ) {
                    shouldFinishCompletedSession = true
                } else {
                    _pomodoroSaveError.value = null
                    _isPomodoroRunning.value = true
                    _hasActivePomodoroSession.value = true
                    pomodoroTargetElapsedRealtimeMs = pomodoroClock.elapsedRealtimeMs() +
                        (_pomodoroRemainingSeconds.value.toLong() * 1000L)
                    persistPomodoroStateLocked()
                    launchPomodoroCountdownLocked()
                }
            }
        }
        if (shouldFinishCompletedSession) {
            finishPomodoroSession()
        }
    }

    fun resetPomodoro() {
        synchronized(pomodoroImportLock) {
            if (_isSavingPomodoro.value || finishPomodoroJob?.isActive == true) return
            _isPomodoroRunning.value = false
            pomodoroTargetElapsedRealtimeMs = null
            pomodoroJob?.cancel()
            pomodoroJob = null
            _pomodoroSaveError.value = null
            _pomodoroRemainingSeconds.value = _pomodoroTotalSeconds.value
            persistPomodoroStateLocked()
        }
    }

    fun finishPomodoroSession() {
        // Attempt lazy rebind if a restored session is waiting and a Ready snapshot already arrived.
        _lastValidSnapshot.value?.let { latest ->
            rebindRestoredPomodoroIfNeeded(latest)
        }

        val sessionId: String
        val task: TaskEntity?
        val subject: String
        val minutesStudied: Int
        val capturedGeneration: Long
        synchronized(pomodoroImportLock) {
            if (isCleared.get()) return
            // Single-flight guard: ignore duplicate finish taps while a save is already running.
            if (_isSavingPomodoro.value || finishPomodoroJob?.isActive == true) return

            val hasSessionOrElapsed = _hasActivePomodoroSession.value ||
                activePomodoroGeneration != null ||
                _activePomodoroTask.value != null ||
                _pomodoroRemainingSeconds.value < _pomodoroTotalSeconds.value
            if (!hasSessionOrElapsed) return

            // Check import guards BEFORE stopping, pausing, or mutating any session state.
            if (isImportAdmissionOrPhaseActiveLocked()) {
                publishMutationRejection(
                    MutationResult.Rejected.ImportInProgress(
                        resolveActiveImportPhaseForRejection()
                    )
                )
                return
            }

            val existingSessionId = currentPomodoroSessionId
            if (existingSessionId != null && existingSessionId == lastCommittedPomodoroSessionId) {
                clearPomodoroStateLocked(clearLastCommitted = false)
                _pomodoroCloseDialogEvent.update { it + 1L }
                return
            }

            val resolvedGeneration = activePomodoroGeneration
            if (awaitingPomodoroGenerationRebind || resolvedGeneration == null) {
                val activeImportPhase = repository.importPhase.value
                if (activeImportPhase != ImportPhase.IDLE) {
                    publishMutationRejection(MutationResult.Rejected.ImportInProgress(activeImportPhase))
                } else {
                    (versionedSnapshotState.value as? VersionedSnapshotState.SuppressedImportInProgress)?.let { suppressed ->
                        publishMutationRejection(MutationResult.Rejected.ImportInProgress(suppressed.phase))
                    } ?: run {
                        _pomodoroSaveError.value = "Still loading study data. Please try again."
                    }
                }
                return
            }

            // Compute exact remaining time from the monotonic deadline before deciding whether a save is needed.
            val remainingSeconds = if (_isPomodoroRunning.value && pomodoroTargetElapsedRealtimeMs != null) {
                val nowMs = pomodoroClock.elapsedRealtimeMs()
                val remainingMs = syncPomodoroRemainingFromDeadlineLocked(nowMs)
                ceilMillisToSeconds(remainingMs).coerceIn(0, _pomodoroTotalSeconds.value)
            } else {
                _pomodoroRemainingSeconds.value.coerceIn(0, _pomodoroTotalSeconds.value)
            }

            val computedMinutes = (_pomodoroTotalSeconds.value - remainingSeconds) / 60
            if (computedMinutes <= 0) {
                clearPomodoroStateLocked(clearLastCommitted = false)
                _pomodoroCloseDialogEvent.update { it + 1L }
                return
            }

            // Transition to saving state while preserving all retryable session fields until Room confirms Success.
            sessionId = existingSessionId ?: UUID.randomUUID().toString().also {
                currentPomodoroSessionId = it
            }
            task = _activePomodoroTask.value
            subject = task?.subjectId?.takeIf { it.isNotBlank() }
                ?: savedPomodoroTaskFingerprint?.subjectId?.takeIf { it.isNotBlank() }
                ?: _activePomodoroSubjectId.value.ifBlank { "general" }
            minutesStudied = computedMinutes
            capturedGeneration = resolvedGeneration

            _pomodoroRemainingSeconds.value = remainingSeconds
            _isPomodoroRunning.value = false
            pomodoroTargetElapsedRealtimeMs = null
            pomodoroJob?.cancel()
            pomodoroJob = null
            _isSavingPomodoro.value = true
            _pomodoroSaveError.value = null
            persistPomodoroStateLocked()
        }

        val launchedJob = viewModelScope.launch {
            var completedSuccessfully = false
            try {
                val outcome = repository.recordStudySession(
                    taskId = task?.id,
                    subjectId = subject,
                    minutes = minutesStudied,
                    expectedGeneration = capturedGeneration
                )
                when (outcome) {
                    is MutationResult.Success -> {
                        completedSuccessfully = true
                        withContext(NonCancellable) {
                            synchronized(pomodoroImportLock) {
                                if (currentPomodoroSessionId == sessionId) {
                                    lastCommittedPomodoroSessionId = sessionId
                                    clearPomodoroStateLocked(clearLastCommitted = false)
                                    _pomodoroCloseDialogEvent.update { it + 1L }
                                } else {
                                    _isSavingPomodoro.value = false
                                }
                            }
                        }
                        recordMutationOutcome(outcome)
                    }

                    is MutationResult.Rejected -> {
                        synchronized(pomodoroImportLock) {
                            if (currentPomodoroSessionId == sessionId) {
                                _isSavingPomodoro.value = false
                                _pomodoroSaveError.value = when (outcome) {
                                    is MutationResult.Rejected.ImportInProgress ->
                                        "Cannot save while backup import is active."
                                    is MutationResult.Rejected.StaleGeneration ->
                                        "Study data changed before saving. Please retry or dismiss."
                                }
                                persistPomodoroStateLocked()
                            }
                        }
                        recordMutationOutcome(outcome)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (isFatalJvmError(t)) throw t
                synchronized(pomodoroImportLock) {
                    if (currentPomodoroSessionId == sessionId) {
                        _isSavingPomodoro.value = false
                        _pomodoroSaveError.value = "Could not save focus session. Please try again."
                        persistPomodoroStateLocked()
                    }
                }
            } finally {
                val selfJob = currentCoroutineContext()[Job]
                withContext(NonCancellable) {
                    synchronized(pomodoroImportLock) {
                        if (!completedSuccessfully && currentPomodoroSessionId == sessionId) {
                            _isSavingPomodoro.value = false
                        }
                        if (finishPomodoroJob === selfJob) {
                            finishPomodoroJob = null
                        }
                    }
                }
            }
        }
        synchronized(pomodoroImportLock) {
            if (launchedJob.isActive) {
                finishPomodoroJob = launchedJob
            } else {
                finishPomodoroJob = null
            }
        }
    }

    fun dismissPomodoro() {
        synchronized(pomodoroImportLock) {
            if (_isSavingPomodoro.value || finishPomodoroJob?.isActive == true) return
            clearPomodoroStateLocked(clearLastCommitted = false)
        }
    }

    fun suggestedExportFileName(): String = StudyDataExporter.buildDefaultExportFileName()

    private fun isExportBusy(): Boolean = _isExportPickerPending.value || _isExportingData.value

    private fun isImportExecutionOrStagingActive(): Boolean {
        val current = _importUiState.value
        return current is StudyImportUiState.SelectingFile ||
            current is StudyImportUiState.StagingAndValidating ||
            current is StudyImportUiState.Importing ||
            stagingJob?.isActive == true ||
            importJob?.isActive == true ||
            importAdmissionActive.get() ||
            repository.importPhase.value != ImportPhase.IDLE
    }

    private fun isImportOperationActive(): Boolean =
        isImportExecutionOrStagingActive() || _importUiState.value is StudyImportUiState.PreviewReady

    private fun isPomodoroCurrentlyVisible(): Boolean = isPomodoroSessionVisible(
        hasActiveSession = _hasActivePomodoroSession.value,
        isRunning = _isPomodoroRunning.value,
        activeTask = _activePomodoroTask.value,
        remainingSeconds = _pomodoroRemainingSeconds.value,
        totalSeconds = _pomodoroTotalSeconds.value
    )

    private fun extractSessionPreview(state: StudyImportUiState): StudyImportSessionPreview? = when (state) {
        is StudyImportUiState.PreviewReady -> state.sessionPreview
        is StudyImportUiState.Importing -> state.sessionPreview
        is StudyImportUiState.Error -> state.preservedPreview
        is StudyImportUiState.Idle,
        is StudyImportUiState.SelectingFile,
        is StudyImportUiState.StagingAndValidating,
        is StudyImportUiState.Succeeded -> null
    }

    private fun launchStagedFileCleanup(preview: StudyImportSessionPreview?) {
        val stagedFile = preview?.preview?.stagedFile ?: return
        val appCacheDir = getApplication<Application>().cacheDir
        lastStagedCleanupJob = cleanupScope.launch(repository.ioDispatcher) {
            try {
                repository.cleanupStagedImportFile(
                    stagedFile = stagedFile,
                    cacheDir = appCacheDir
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (isFatalJvmError(t)) throw t
                reportCleanupFailure(t)
            } finally {
                withContext(NonCancellable) {
                    reconcileDeletedTempRegistryEntry(stagedFile)
                }
            }
        }
    }

    private fun clearTransientUiStateAfterImport() {
        synchronized(chatStateLock) {
            resetAiChatStateLocked()
        }
        _taskDialogState.value = null
        _generatedRecoveryPlan.value = null
        _generatedRecoveryPlanGeneration = null
        _backlogCommitResult.value = null
        _exportResult.value = null
        _lastMutationRejection.value = null
        _mutationRejectionNotice.value = null
        val today = LocalDate.now().toString()
        _todayDate.value = today
        _selectedDate.value = today
        _selectedSlotTime.value = TaskPlannerManager.defaultDynamicTime()
    }

    fun requestImportLaunch(): Boolean {
        if (isCleared.get() || isExportBusy() || isImportExecutionOrStagingActive()) return false
        launchStagedFileCleanup(extractSessionPreview(_importUiState.value))
        _taskDialogState.value = null
        _importUiState.value = StudyImportUiState.SelectingFile
        return true
    }

    fun onImportPickerCancelled() {
        if (_importUiState.value is StudyImportUiState.SelectingFile) {
            _importUiState.value = StudyImportUiState.Idle
        }
    }

    fun onImportPickerLaunchFailed(message: String) {
        if (isImportExecutionOrStagingActive() && _importUiState.value !is StudyImportUiState.SelectingFile) return
        launchStagedFileCleanup(extractSessionPreview(_importUiState.value))
        _importUiState.value = StudyImportUiState.Error(
            errorState = ImportErrorFormatter.fromReason(
                reason = StudyImportFailureReason.SAF_READ_OR_PERMISSION_ERROR,
                technicalMessage = message,
                isRetryable = false,
                stagedFilePreserved = false
            ),
            preservedPreview = null
        )
    }

    fun stageImportFromUri(sourceUri: Uri) {
        if (isCleared.get() || isExportBusy()) return
        if (stagingJob?.isActive == true || importJob?.isActive == true || importAdmissionActive.get()) return
        val currentState = _importUiState.value
        if (currentState is StudyImportUiState.StagingAndValidating ||
            currentState is StudyImportUiState.Importing
        ) {
            return
        }

        launchStagedFileCleanup(extractSessionPreview(currentState))

        val currentRepoPhase = repository.importPhase.value
        if (currentRepoPhase != ImportPhase.IDLE) {
            _importUiState.value = StudyImportUiState.Error(
                errorState = ImportErrorFormatter.fromReason(
                    reason = StudyImportFailureReason.IMPORT_IN_PROGRESS,
                    technicalMessage = "Another backup import is already ${currentRepoPhase.name.lowercase()}.",
                    isRetryable = false,
                    stagedFilePreserved = false
                ),
                preservedPreview = null
            )
            return
        }

        val capturedBaseline = currentReadySnapshot()?.generation
        _taskDialogState.value = null
        _importUiState.value = StudyImportUiState.StagingAndValidating(baselineGeneration = capturedBaseline)

        val cancelFlag = AtomicBoolean(false)
        stagingCancelFlag = cancelFlag
        val trackedStagedFile = AtomicReference<File?>(null)

        val launchedJob = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val thisJob = currentCoroutineContext()[Job]
            val app = getApplication<Application>()
            try {
                val prepareResult = repository.stageImportFromUri(
                    contentResolver = app.contentResolver,
                    sourceUri = sourceUri,
                    cacheDir = app.cacheDir,
                    isCancelled = { cancelFlag.get() || isCleared.get() },
                    onStagedFileCreated = { file -> trackedStagedFile.set(file) }
                )

                when (prepareResult) {
                    is StudyImportPrepareResult.PreviewReady -> {
                        val sessionPreview = prepareResult.sessionPreview
                        if (cancelFlag.get() || isCleared.get()) {
                            val orphan = trackedStagedFile.getAndSet(null) ?: sessionPreview.preview.stagedFile
                            withContext(NonCancellable + repository.ioDispatcher) {
                                repository.cleanupStagedImportFile(orphan, app.cacheDir)
                            }
                            if (!isCleared.get()) {
                                _importUiState.value = StudyImportUiState.Error(
                                    errorState = ImportErrorFormatter.fromReason(
                                        reason = StudyImportFailureReason.CANCELLED,
                                        sourceFileName = sessionPreview.preview.sourceFileName,
                                        isRetryable = false,
                                        stagedFilePreserved = false
                                    ),
                                    preservedPreview = null
                                )
                            }
                        } else if (capturedBaseline != null &&
                            capturedBaseline != sessionPreview.baselineGeneration
                        ) {
                            val orphan = trackedStagedFile.getAndSet(null) ?: sessionPreview.preview.stagedFile
                            withContext(NonCancellable + repository.ioDispatcher) {
                                repository.cleanupStagedImportFile(orphan, app.cacheDir)
                            }
                            _importUiState.value = StudyImportUiState.Error(
                                errorState = ImportErrorFormatter.fromReason(
                                    reason = StudyImportFailureReason.STALE_GENERATION,
                                    technicalMessage = "Study data generation changed while staging preview (expected $capturedBaseline, actual ${sessionPreview.baselineGeneration}).",
                                    sourceFileName = sessionPreview.preview.sourceFileName,
                                    isRetryable = false,
                                    stagedFilePreserved = false
                                ),
                                preservedPreview = null
                            )
                        } else {
                            // Ownership transfers from active staging job to StudyImportUiState.PreviewReady
                            trackedStagedFile.set(null)
                            _importUiState.value = StudyImportUiState.PreviewReady(
                                sessionPreview = sessionPreview,
                                baselineGeneration = sessionPreview.baselineGeneration
                            )
                        }
                    }

                    is StudyImportPrepareResult.Failure -> {
                        trackedStagedFile.set(null)
                        _importUiState.value = StudyImportUiState.Error(
                            errorState = ImportErrorFormatter.fromPrepareFailure(prepareResult),
                            preservedPreview = null
                        )
                    }

                    StudyImportPrepareResult.Cancelled -> {
                        trackedStagedFile.set(null)
                        _importUiState.value = StudyImportUiState.Error(
                            errorState = ImportErrorFormatter.fromReason(
                                reason = StudyImportFailureReason.CANCELLED,
                                isRetryable = false,
                                stagedFilePreserved = false
                            ),
                            preservedPreview = null
                        )
                    }
                }
            } catch (ce: CancellationException) {
                withContext(NonCancellable) {
                    val orphan = trackedStagedFile.getAndSet(null)
                    if (orphan != null) {
                        withContext(repository.ioDispatcher) {
                            repository.cleanupStagedImportFile(orphan, app.cacheDir)
                        }
                    }
                    if (!isCleared.get()) {
                        _importUiState.value = StudyImportUiState.Error(
                            errorState = ImportErrorFormatter.fromReason(
                                reason = StudyImportFailureReason.CANCELLED,
                                isRetryable = false,
                                stagedFilePreserved = false
                            ),
                            preservedPreview = null
                        )
                    }
                }
                throw ce
            } catch (e: Exception) {
                val orphan = trackedStagedFile.getAndSet(null)
                if (orphan != null) {
                    withContext(NonCancellable + repository.ioDispatcher) {
                        repository.cleanupStagedImportFile(orphan, app.cacheDir)
                    }
                }
                if (!isCleared.get()) {
                    _importUiState.value = StudyImportUiState.Error(
                        errorState = ImportErrorFormatter.fromReason(
                            reason = StudyImportFailureReason.SAF_READ_OR_PERMISSION_ERROR,
                            technicalMessage = e.message ?: e::class.java.simpleName,
                            isRetryable = false,
                            stagedFilePreserved = false
                        ),
                        preservedPreview = null
                    )
                }
            } finally {
                if (stagingCancelFlag === cancelFlag) {
                    stagingCancelFlag = null
                }
                if (stagingJob === thisJob) {
                    stagingJob = null
                }
            }
        }
        if (launchedJob.isActive) {
            stagingJob = launchedJob
        }
    }

    fun confirmStagedImport(expectedGeneration: Long? = null) {
        var previewToExecute: StudyImportSessionPreview? = null
        var admission: AdmittedImportExecution? = null
        synchronized(pomodoroImportLock) {
            if (isCleared.get() || isExportBusy()) return
            if (stagingJob?.isActive == true || importJob?.isActive == true || importAdmissionActive.get()) return
            val previewState = _importUiState.value as? StudyImportUiState.PreviewReady ?: return
            previewToExecute = previewState.sessionPreview
            admission = prepareImportExecutionLocked(
                sessionPreview = previewState.sessionPreview,
                expectedGeneration = expectedGeneration
            )
        }
        val admitted = admission ?: return
        launchAdmittedImportExecution(previewToExecute!!, admitted)
    }

    fun retryStagedImport(expectedGeneration: Long? = null) {
        var previewToExecute: StudyImportSessionPreview? = null
        var admission: AdmittedImportExecution? = null
        synchronized(pomodoroImportLock) {
            if (isCleared.get() || isExportBusy()) return
            if (stagingJob?.isActive == true || importJob?.isActive == true || importAdmissionActive.get()) return
            val errorState = _importUiState.value as? StudyImportUiState.Error ?: return
            val preservedPreview = errorState.preservedPreview ?: return
            if (!errorState.errorState.isRetryable || !errorState.errorState.stagedFilePreserved) {
                launchStagedFileCleanup(preservedPreview)
                _importUiState.value = errorState.copy(preservedPreview = null)
                return
            }
            previewToExecute = preservedPreview
            admission = prepareImportExecutionLocked(
                sessionPreview = preservedPreview,
                expectedGeneration = expectedGeneration
            )
        }
        val admitted = admission ?: return
        launchAdmittedImportExecution(previewToExecute!!, admitted)
    }

    private data class AdmittedImportExecution(
        val cancelFlag: AtomicBoolean,
        val pomodoroVisibleAtAdmission: Boolean
    )

    private fun prepareImportExecutionLocked(
        sessionPreview: StudyImportSessionPreview,
        expectedGeneration: Long?
    ): AdmittedImportExecution? {
        val displayedGen = uiSnapshotState.value.displayedGeneration
        val staleExpected = expectedGeneration != null &&
            expectedGeneration != sessionPreview.baselineGeneration
        val staleDisplayed = displayedGen != null &&
            displayedGen != sessionPreview.baselineGeneration

        if (staleExpected || staleDisplayed) {
            launchStagedFileCleanup(sessionPreview)
            val expectedGen = expectedGeneration ?: sessionPreview.baselineGeneration
            val actualGen = displayedGen ?: sessionPreview.baselineGeneration
            _importUiState.value = StudyImportUiState.Error(
                errorState = ImportErrorFormatter.fromReason(
                    reason = StudyImportFailureReason.STALE_GENERATION,
                    technicalMessage = "Database generation changed since preview was created (expected $expectedGen, actual $actualGen).",
                    sourceFileName = sessionPreview.preview.sourceFileName,
                    isRetryable = false,
                    stagedFilePreserved = false
                ),
                preservedPreview = null
            )
            return null
        }

        val cancelFlag = AtomicBoolean(false)
        importCancelFlag = cancelFlag
        importAdmissionActive.set(true)
        val pomodoroVisible = isPomodoroCurrentlyVisible()
        _importUiState.value = StudyImportUiState.Importing(
            sessionPreview = sessionPreview,
            baselineGeneration = sessionPreview.baselineGeneration
        )
        return AdmittedImportExecution(
            cancelFlag = cancelFlag,
            pomodoroVisibleAtAdmission = pomodoroVisible
        )
    }

    private suspend fun applyCommittedImportSuccess(
        executeResult: StudyImportExecuteResult.Success
    ) {
        val refreshed = try {
            withContext(NonCancellable) {
                repository.readVersionedSnapshot()
            }
        } catch (ce: CancellationException) {
            if (!isCleared.get()) {
                clearTransientUiStateAfterImport()
                _importUiState.value = StudyImportUiState.Succeeded(
                    resultingGeneration = executeResult.resultingGeneration,
                    importedCounts = executeResult.importedCounts,
                    sourceFileName = executeResult.sourceFileName,
                    exportedAt = executeResult.exportedAt
                )
            }
            throw ce
        } catch (_: Exception) {
            null
        }
        if (refreshed is SnapshotReadResult.Available &&
            refreshed.value.generation >= executeResult.resultingGeneration
        ) {
            val previous = _lastValidSnapshot.value
            if (previous == null || refreshed.value.generation >= previous.generation) {
                _lastValidSnapshot.value = refreshed.value
            }
        }
        if (!isCleared.get()) {
            clearTransientUiStateAfterImport()
            _importUiState.value = StudyImportUiState.Succeeded(
                resultingGeneration = executeResult.resultingGeneration,
                importedCounts = executeResult.importedCounts,
                sourceFileName = executeResult.sourceFileName,
                exportedAt = executeResult.exportedAt
            )
        }
    }

    private fun launchAdmittedImportExecution(
        sessionPreview: StudyImportSessionPreview,
        admission: AdmittedImportExecution
    ) {
        val cancelFlag = admission.cancelFlag
        val committedSuccessRef = AtomicReference<StudyImportExecuteResult.Success?>(null)

        val launchedJob = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val thisJob = currentCoroutineContext()[Job]
            val app = getApplication<Application>()
            try {
                val executeResult = repository.executeStagedImport(
                    sessionPreview = sessionPreview,
                    cacheDir = app.cacheDir,
                    isPomodoroSessionActive = admission.pomodoroVisibleAtAdmission,
                    isCancelled = { cancelFlag.get() || isCleared.get() },
                    isPomodoroSessionActiveProvider = { isPomodoroCurrentlyVisible() },
                    onCommitSucceeded = { committed -> committedSuccessRef.set(committed) }
                )

                when (executeResult) {
                    is StudyImportExecuteResult.Success -> {
                        applyCommittedImportSuccess(executeResult)
                    }

                    is StudyImportExecuteResult.Failure -> {
                        val shouldPreserve = executeResult.isRetryable &&
                            executeResult.stagedFilePreserved &&
                            !cancelFlag.get() &&
                            !isCleared.get()
                        if (!shouldPreserve) {
                            withContext(NonCancellable + repository.ioDispatcher) {
                                repository.cleanupStagedImportPreview(sessionPreview, app.cacheDir)
                            }
                        }
                        if (!isCleared.get()) {
                            _importUiState.value = StudyImportUiState.Error(
                                errorState = ImportErrorFormatter.fromExecuteFailure(
                                    failure = executeResult,
                                    sourceFileName = sessionPreview.preview.sourceFileName
                                ),
                                preservedPreview = if (shouldPreserve) sessionPreview else null
                            )
                        }
                    }

                    StudyImportExecuteResult.Cancelled -> {
                        withContext(NonCancellable + repository.ioDispatcher) {
                            repository.cleanupStagedImportPreview(sessionPreview, app.cacheDir)
                        }
                        val committedSuccess = committedSuccessRef.get()
                        if (committedSuccess != null) {
                            applyCommittedImportSuccess(committedSuccess)
                        } else if (!isCleared.get()) {
                            _importUiState.value = StudyImportUiState.Error(
                                errorState = ImportErrorFormatter.fromReason(
                                    reason = StudyImportFailureReason.CANCELLED,
                                    sourceFileName = sessionPreview.preview.sourceFileName,
                                    isRetryable = false,
                                    stagedFilePreserved = false
                                ),
                                preservedPreview = null
                            )
                        }
                    }
                }
            } catch (ce: CancellationException) {
                withContext(NonCancellable) {
                    withContext(repository.ioDispatcher) {
                        repository.cleanupStagedImportPreview(sessionPreview, app.cacheDir)
                    }
                    val committedSuccess = committedSuccessRef.get()
                    if (committedSuccess != null) {
                        val refreshed = try {
                            repository.readVersionedSnapshot()
                        } catch (snapCe: CancellationException) {
                            if (!isCleared.get()) {
                                clearTransientUiStateAfterImport()
                                _importUiState.value = StudyImportUiState.Succeeded(
                                    resultingGeneration = committedSuccess.resultingGeneration,
                                    importedCounts = committedSuccess.importedCounts,
                                    sourceFileName = committedSuccess.sourceFileName,
                                    exportedAt = committedSuccess.exportedAt
                                )
                            }
                            throw snapCe
                        } catch (_: Exception) {
                            null
                        }
                        if (refreshed is SnapshotReadResult.Available &&
                            refreshed.value.generation >= committedSuccess.resultingGeneration
                        ) {
                            val previous = _lastValidSnapshot.value
                            if (previous == null || refreshed.value.generation >= previous.generation) {
                                _lastValidSnapshot.value = refreshed.value
                            }
                        }
                        if (!isCleared.get()) {
                            clearTransientUiStateAfterImport()
                            _importUiState.value = StudyImportUiState.Succeeded(
                                resultingGeneration = committedSuccess.resultingGeneration,
                                importedCounts = committedSuccess.importedCounts,
                                sourceFileName = committedSuccess.sourceFileName,
                                exportedAt = committedSuccess.exportedAt
                            )
                        }
                    } else if (!isCleared.get()) {
                        _importUiState.value = StudyImportUiState.Error(
                            errorState = ImportErrorFormatter.fromReason(
                                reason = StudyImportFailureReason.CANCELLED,
                                sourceFileName = sessionPreview.preview.sourceFileName,
                                isRetryable = false,
                                stagedFilePreserved = false
                            ),
                            preservedPreview = null
                        )
                    }
                }
                throw ce
            } catch (e: Exception) {
                withContext(NonCancellable + repository.ioDispatcher) {
                    repository.cleanupStagedImportPreview(sessionPreview, app.cacheDir)
                }
                val committedSuccess = committedSuccessRef.get()
                if (committedSuccess != null) {
                    applyCommittedImportSuccess(committedSuccess)
                } else if (!isCleared.get()) {
                    _importUiState.value = StudyImportUiState.Error(
                        errorState = ImportErrorFormatter.fromReason(
                            reason = StudyImportFailureReason.DATABASE_CONSTRAINT_OR_WRITE_ERROR,
                            technicalMessage = e.message ?: e::class.java.simpleName,
                            sourceFileName = sessionPreview.preview.sourceFileName,
                            isRetryable = false,
                            stagedFilePreserved = false
                        ),
                        preservedPreview = null
                    )
                }
            } finally {
                synchronized(pomodoroImportLock) {
                    if (importCancelFlag === cancelFlag) {
                        importCancelFlag = null
                        importAdmissionActive.set(false)
                    }
                    if (importJob === thisJob) {
                        importJob = null
                    }
                }
            }
        }
        synchronized(pomodoroImportLock) {
            if (launchedJob.isActive && importCancelFlag === cancelFlag) {
                importJob = launchedJob
            }
        }
    }

    fun cancelPreview() {
        val current = _importUiState.value
        if (current is StudyImportUiState.PreviewReady) {
            launchStagedFileCleanup(current.sessionPreview)
            _importUiState.value = StudyImportUiState.Idle
        }
    }

    fun cancelActiveImport() {
        when (_importUiState.value) {
            is StudyImportUiState.SelectingFile -> onImportPickerCancelled()
            is StudyImportUiState.PreviewReady -> cancelPreview()
            is StudyImportUiState.StagingAndValidating -> {
                stagingCancelFlag?.set(true)
                stagingJob?.cancel()
            }
            is StudyImportUiState.Importing -> {
                importCancelFlag?.set(true)
                importJob?.cancel()
            }
            is StudyImportUiState.Succeeded,
            is StudyImportUiState.Error,
            StudyImportUiState.Idle -> {
                stagingCancelFlag?.set(true)
                importCancelFlag?.set(true)
                stagingJob?.cancel()
                importJob?.cancel()
            }
        }
    }

    fun dismissImportFeedback() {
        when (val current = _importUiState.value) {
            is StudyImportUiState.Error -> {
                launchStagedFileCleanup(current.preservedPreview)
                _importUiState.value = StudyImportUiState.Idle
            }
            is StudyImportUiState.Succeeded -> {
                _importUiState.value = StudyImportUiState.Idle
            }
            is StudyImportUiState.PreviewReady -> cancelPreview()
            StudyImportUiState.Idle,
            StudyImportUiState.SelectingFile,
            is StudyImportUiState.StagingAndValidating,
            is StudyImportUiState.Importing -> Unit
        }
    }

    fun requestExportLaunch(): String? {
        if (isExportBusy() || isImportOperationActive()) return null
        _isExportPickerPending.value = true
        _exportResult.value = null
        return suggestedExportFileName()
    }

    fun onExportPickerLaunchFailed(message: String) {
        _isExportPickerPending.value = false
        _exportResult.value = StudyExportResult.Failure(
            reason = StudyExportFailureReason.STORAGE_WRITE_ERROR,
            message = message
        )
    }

    fun onExportDestinationCancelled() {
        _isExportPickerPending.value = false
        _exportResult.value = StudyExportResult.Cancelled
    }

    fun dismissExportFeedback() {
        _exportResult.value = null
    }

    fun exportStudyDataToUri(destinationUri: Uri) {
        if (_isExportingData.value || isImportOperationActive()) return
        _isExportPickerPending.value = false
        _isExportingData.value = true
        _exportResult.value = null
        val app = getApplication<Application>()
        val exporter = dataExporter ?: StudyDataExporter(
            database = repository.getDatabase(),
            context = app
        )
        viewModelScope.launch {
            try {
                _exportResult.value = exporter.exportToUri(app.contentResolver, destinationUri)
            } finally {
                _isExportingData.value = false
                _isExportPickerPending.value = false
            }
        }
    }

    override fun onCleared() {
        isCleared.set(true)
        synchronized(pomodoroImportLock) {
            pomodoroJob?.cancel()
            pomodoroJob = null
        }
        stagingCancelFlag?.set(true)
        importCancelFlag?.set(true)
        val activeStaging = stagingJob
        val activeImport = importJob
        activeStaging?.cancel()
        activeImport?.cancel()
        val currentState = _importUiState.value
        val detachedPreview = when (currentState) {
            is StudyImportUiState.PreviewReady -> currentState.sessionPreview
            is StudyImportUiState.Error -> currentState.preservedPreview
            is StudyImportUiState.Importing -> if (activeImport == null) currentState.sessionPreview else null
            StudyImportUiState.Idle,
            StudyImportUiState.SelectingFile,
            is StudyImportUiState.StagingAndValidating,
            is StudyImportUiState.Succeeded -> null
        }
        launchStagedFileCleanup(detachedPreview)
        super.onCleared()
    }

    companion object {
        val SUPPORTED_IMPORT_MIME_TYPES: Array<String> = arrayOf(
            "application/json",
            "text/json",
            "application/octet-stream",
            "text/plain"
        )
        fun applyOnboarding(
            current: UserProfileEntity?,
            displayName: String,
            grade: String,
            stream: String,
            targetExams: List<String>,
            targetYear: Int,
            dailyHours: Float,
            coaching: String,
            today: String = LocalDate.now().toString()
        ): UserProfileEntity {
            val base = current ?: UserProfileEntity(id = 1L)
            val normalizedExams = targetExams.map { it.trim() }.filter { it.isNotEmpty() }
            return base.copy(
                displayName = displayName.trim().ifBlank { "Aspirant" },
                grade = grade,
                stream = stream,
                targetExams = normalizedExams.ifEmpty { listOf("CBSE") }.joinToString(","),
                targetYear = targetYear,
                schoolOrCoaching = coaching.trim().ifBlank { "Self-Study" },
                dailyTargetHours = dailyHours,
                onboardingCompleted = true,
                lastActiveDate = base.lastActiveDate.ifBlank { today }
            )
        }

        fun applyProfileSettings(
            current: UserProfileEntity,
            displayName: String,
            schoolOrCoaching: String,
            dailyHours: Float
        ): UserProfileEntity {
            return current.copy(
                displayName = displayName.trim().ifBlank { "Aspirant" },
                schoolOrCoaching = schoolOrCoaching.trim().ifBlank { "Self-Study" },
                dailyTargetHours = dailyHours
            )
        }

        fun applyResetOnboarding(current: UserProfileEntity?): UserProfileEntity {
            val base = current ?: UserProfileEntity(id = 1L)
            return base.copy(onboardingCompleted = false)
        }

        fun resolveCreateDialogState(
            currentSelectedDate: String,
            currentSelectedTime: String,
            requestedDate: String,
            requestedTime: String?
        ): TaskDialogState {
            val resolvedDate = if (runCatching { LocalDate.parse(requestedDate.trim()) }.isSuccess) {
                requestedDate.trim()
            } else {
                currentSelectedDate
            }
            val resolvedTime = TaskPlannerManager.normalizeTimeOrNull(requestedTime) ?: currentSelectedTime
            return TaskDialogState(
                initialDate = resolvedDate,
                initialTime = resolvedTime,
                editingTask = null
            )
        }

        fun resolveEditDialogState(
            task: TaskEntity,
            fallbackDate: String,
            fallbackTime: String
        ): TaskDialogState {
            val resolvedDate = if (runCatching { LocalDate.parse(task.scheduledDate.trim()) }.isSuccess) {
                task.scheduledDate.trim()
            } else {
                fallbackDate
            }
            val resolvedTime = TaskPlannerManager.normalizeTimeOrDefault(
                task.scheduledStartTime,
                fallbackTime
            )
            return TaskDialogState(
                initialDate = resolvedDate,
                initialTime = resolvedTime,
                editingTask = task
            )
        }

        fun shouldRefreshTodayDate(storedDate: String, deviceToday: LocalDate): Boolean {
            return storedDate != deviceToday.toString()
        }

        fun shouldRefreshOnLifecycleEvent(event: Lifecycle.Event): Boolean {
            return event == Lifecycle.Event.ON_RESUME
        }

        fun millisUntilNextMidnight(
            now: LocalDateTime = LocalDateTime.now(),
            zoneId: ZoneId = ZoneId.systemDefault()
        ): Long {
            val nextMidnight = now.toLocalDate().plusDays(1).atStartOfDay()
            val nowInstant = now.atZone(zoneId).toInstant()
            val nextInstant = nextMidnight.atZone(zoneId).toInstant()
            return ChronoUnit.MILLIS.between(nowInstant, nextInstant).coerceAtLeast(1L)
        }

        private const val KEY_POMO_SESSION_ID = "pomodoro_session_id"
        private const val KEY_POMO_LAST_COMMITTED_SESSION_ID = "pomodoro_last_committed_session_id"
        private const val KEY_POMO_HAS_ACTIVE = "pomodoro_has_active_session"
        private const val KEY_POMO_IS_RUNNING = "pomodoro_is_running"
        private const val KEY_POMO_TOTAL_SECONDS = "pomodoro_total_seconds"
        private const val KEY_POMO_REMAINING_SECONDS = "pomodoro_remaining_seconds"
        private const val KEY_POMO_TARGET_ELAPSED_MS = "pomodoro_target_elapsed_ms"
        private const val KEY_POMO_SAVED_ELAPSED_MS = "pomodoro_saved_elapsed_ms"
        private const val KEY_POMO_SUBJECT_ID = "pomodoro_subject_id"
        private const val KEY_POMO_HAS_TASK = "pomodoro_has_task"
        private const val KEY_POMO_TASK_ID = "pomodoro_task_id"
        private const val KEY_POMO_TASK_TITLE = "pomodoro_task_title"
        private const val KEY_POMO_TASK_SUBJECT_ID = "pomodoro_task_subject_id"
        private const val KEY_POMO_TASK_CREATED_AT = "pomodoro_task_created_at"

        internal fun ceilMillisToSeconds(remainingMs: Long): Int {
            if (remainingMs <= 0L) return 0
            return ((remainingMs + 999L) / 1000L).toInt()
        }

        internal fun computeNextCountdownDelayMs(remainingMs: Long): Long {
            if (remainingMs <= 0L) return 0L
            val remainder = remainingMs % 1000L
            return if (remainder == 0L) 1000L else remainder
        }

        fun isPomodoroSessionVisible(
            hasActiveSession: Boolean,
            isRunning: Boolean,
            activeTask: TaskEntity?,
            remainingSeconds: Int,
            totalSeconds: Int
        ): Boolean {
            return hasActiveSession ||
                isRunning ||
                activeTask != null ||
                (remainingSeconds in 1 until totalSeconds)
        }

        internal fun shouldAttemptStartupRecovery(outcome: MutationResult<*>): Boolean =
            when (outcome) {
                is MutationResult.Rejected.ImportInProgress,
                is MutationResult.Rejected.StaleGeneration -> true
                is MutationResult.Success -> false
            }

        private fun filterAndSortTasksForDate(
            tasks: List<TaskEntity>,
            date: String
        ): List<TaskEntity> = tasks
            .filter { it.scheduledDate == date }
            .sortedWith(
                compareBy<TaskEntity>(
                    { it.scheduledStartTime },
                    { it.id }
                )
            )

        internal fun buildUiSnapshotState(
            snapshotState: VersionedSnapshotState,
            snapshot: VersionedStudySnapshot?,
            todayDate: String,
            selectedDate: String
        ): StudyUiSnapshotState {
            val tasks = snapshot?.tasks.orEmpty()
            val logs = snapshot?.studyLogs.orEmpty()
            val backlogs = snapshot?.backlogs.orEmpty()
            val loggedTaskIds = logs.mapNotNull { it.taskId }.toHashSet()
            val loggedMinutes = logs
                .filter { it.taskId != null }
                .groupBy { it.taskId!! }
                .mapValues { (_, taskLogs) -> taskLogs.sumOf { it.sessionMinutes.coerceAtLeast(0) } }

            return StudyUiSnapshotState(
                snapshotState = snapshotState,
                snapshot = snapshot,
                displayedGeneration = snapshot?.generation,
                isImportInProgress = snapshotState is VersionedSnapshotState.SuppressedImportInProgress,
                todayDate = todayDate,
                selectedDate = selectedDate,
                tasksForToday = filterAndSortTasksForDate(tasks, todayDate),
                studyLogsForToday = logs.filter { it.sessionDate == todayDate },
                tasksForSelectedDate = filterAndSortTasksForDate(tasks, selectedDate),
                allTasks = TaskPlannerManager.sortTasksChronologically(tasks),
                allLoggedTaskIds = loggedTaskIds,
                loggedMinutesByTaskId = loggedMinutes,
                activeBacklogsCount = backlogs.count { it.status != "CLEARED" }
            )
        }
    }
}

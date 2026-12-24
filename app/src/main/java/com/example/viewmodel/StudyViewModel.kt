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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

data class TaskDraft(
    val title: String = "",
    val description: String = "",
    val subjectId: String = "physics",
    val taskType: String = "PROBLEM_SOLVING",
    val priority: String = "MEDIUM",
    val scheduledDate: String = "",
    val scheduledTime: String = "08:00",
    val durationText: String = "60",
    val useEndTimeRange: Boolean = false,
    val endTimeText: String = "09:00"
)

internal data class TaskDialogFingerprint(
    val id: Long,
    val createdAt: Long,
    val initialTitle: String,
    val initialSubjectId: String
) {
    /**
     * Matches a restored editing task by stable database identity (`id` + `createdAt`),
     * allowing concurrent title/subject changes without detaching the active draft.
     */
    fun matches(task: TaskEntity): Boolean =
        task.id == id && task.createdAt == createdAt

    companion object {
        fun from(task: TaskEntity): TaskDialogFingerprint =
            TaskDialogFingerprint(
                id = task.id,
                createdAt = task.createdAt,
                initialTitle = task.title,
                initialSubjectId = task.subjectId
            )
    }
}

data class TaskDialogState(
    val initialDate: String,
    val initialTime: String,
    val editingTask: TaskEntity? = null,
    val capturedGeneration: Long? = null,
    val sessionId: String = UUID.randomUUID().toString(),
    val isEditMode: Boolean = editingTask != null,
    val editingTaskId: Long? = editingTask?.id,
    val editingTaskCreatedAt: Long? = editingTask?.createdAt,
    val draft: TaskDraft = TaskDraft(
        scheduledDate = initialDate,
        scheduledTime = initialTime,
        endTimeText = TaskEditorDraftDefaults.defaultEndTimeFor(initialTime, 60)
    ),
    val baselineDraft: TaskDraft = draft,
    val showDatePicker: Boolean = false,
    val showStartTimePicker: Boolean = false,
    val showEndTimePicker: Boolean = false,
    val showDiscardConfirmation: Boolean = false,
    val awaitingGenerationRebind: Boolean = false,
    val isEditingTaskMissing: Boolean = false,
    val isSaving: Boolean = false,
    val validationErrors: List<String> = emptyList(),
    val persistenceError: String? = null
) {
    val isDirty: Boolean get() = draft != baselineDraft
}

data class BacklogDraft(
    val subjectId: String = "physics",
    val chapter: String = "",
    val topic: String = "",
    val urgency: String = "MODERATE",
    val difficulty: String = "MODERATE",
    val estimatedHours: Float = 3.0f,
    val reason: String = "MISSED_DEADLINE"
)

data class BacklogDialogState(
    val sessionId: String = UUID.randomUUID().toString(),
    val mode: String = MODE_CREATE,
    val capturedGeneration: Long? = null,
    val awaitingGenerationRebind: Boolean = false,
    val draft: BacklogDraft = BacklogDraft(),
    val baselineDraft: BacklogDraft = draft,
    val showDiscardConfirmation: Boolean = false,
    val isSaving: Boolean = false,
    val validationErrors: List<String> = emptyList(),
    val persistenceError: String? = null
) {
    val isDirty: Boolean get() = draft != baselineDraft

    companion object {
        const val MODE_CREATE = "CREATE"
    }
}

data class OnboardingDraft(
    val displayName: String = "",
    val grade: String = "12",
    val stream: String = "PCM",
    val targetExams: List<String> = listOf("JEE_MAIN", "CBSE"),
    val targetYear: Int = 2026,
    val dailyHours: Float = 6.5f,
    val coaching: String = "Self-Study"
)

data class OnboardingUiState(
    val sessionId: String = UUID.randomUUID().toString(),
    val capturedGeneration: Long? = null,
    val awaitingGenerationRebind: Boolean = false,
    val draft: OnboardingDraft = OnboardingDraft(),
    val isSaving: Boolean = false,
    val isSessionInvalidated: Boolean = false,
    val validationErrors: List<String> = emptyList(),
    val persistenceError: String? = null
)

data class SettingsDraft(
    val displayName: String = "",
    val schoolOrCoaching: String = "",
    val dailyHours: Float = 6.5f
)

data class SettingsUiState(
    val sessionId: String = UUID.randomUUID().toString(),
    val active: Boolean = true,
    val capturedGeneration: Long? = null,
    val awaitingGenerationRebind: Boolean = false,
    val baselineDraft: SettingsDraft = SettingsDraft(),
    val draft: SettingsDraft = SettingsDraft(),
    val isSaving: Boolean = false,
    val isResettingOnboarding: Boolean = false,
    val isSessionInvalidated: Boolean = false,
    val showDiscardConfirmation: Boolean = false,
    val validationErrors: List<String> = emptyList(),
    val persistenceError: String? = null
) {
    val isDirty: Boolean get() = draft != baselineDraft
}

private object TaskEditorDraftDefaults {
    fun defaultEndTimeFor(startTime: String, durationMinutes: Int): String {
        val baseComponents = TaskPlannerManager.parseTimeComponents(startTime) ?: (8 to 0)
        val totalEndMins = (baseComponents.first * 60 + baseComponents.second + durationMinutes)
            .coerceAtMost(23 * 60 + 59)
        return TaskPlannerManager.formatTime(totalEndMins / 60, totalEndMins % 60)
    }
}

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

data class TasksFilterState(
    val selectedCategory: String = "ALL",
    val selectedSubjectId: String? = null
) {
    val hasActiveFilters: Boolean
        get() = selectedCategory != "ALL" || selectedSubjectId != null
}

data class SubjectsFilterState(
    val selectedSubjectId: String? = null,
    val selectedClassLevel: String = "ALL"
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

data class ChapterUpdateErrorNotice(
    val eventId: Long,
    val message: String
)

data class TaskUpdateErrorNotice(
    val eventId: Long,
    val message: String
)

data class BacklogUpdateErrorNotice(
    val eventId: Long,
    val message: String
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
                        rebindRestoredTaskDialogIfNeeded(state.snapshot)
                        rebindRestoredBacklogDialogIfNeeded(state.snapshot)
                        syncOnboardingStateWithReadySnapshot(state.snapshot)
                        syncSettingsStateWithReadySnapshot(state.snapshot)
                        pruneStaleTasksSubjectFilter(state.snapshot.subjects)
                        syncSubjectsFilterWithSnapshot(state.snapshot)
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

    private val _tasksFilterState = MutableStateFlow(TasksFilterState())
    val tasksFilterState: StateFlow<TasksFilterState> = _tasksFilterState.asStateFlow()

    private val subjectsFilterLock = Any()
    private var pendingPostImportSubjectsResetGeneration: Long? = null
    private val _subjectsFilterState = MutableStateFlow(SubjectsFilterState())
    val subjectsFilterState: StateFlow<SubjectsFilterState> = _subjectsFilterState.asStateFlow()

    private val _taskDialogState = MutableStateFlow<TaskDialogState?>(null)
    val taskDialogState: StateFlow<TaskDialogState?> = _taskDialogState.asStateFlow()

    private val _backlogDialogState = MutableStateFlow<BacklogDialogState?>(null)
    val backlogDialogState: StateFlow<BacklogDialogState?> = _backlogDialogState.asStateFlow()

    private val _onboardingState = MutableStateFlow<OnboardingUiState?>(null)
    val onboardingState: StateFlow<OnboardingUiState?> = _onboardingState.asStateFlow()

    private val _onboardingCompletedEvent = MutableStateFlow(0L)
    val onboardingCompletedEvent: StateFlow<Long> = _onboardingCompletedEvent.asStateFlow()

    private val _settingsState = MutableStateFlow<SettingsUiState?>(null)
    val settingsState: StateFlow<SettingsUiState?> = _settingsState.asStateFlow()

    private val _settingsSavedEvent = MutableStateFlow(0L)
    val settingsSavedEvent: StateFlow<Long> = _settingsSavedEvent.asStateFlow()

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

    private val chapterUpdateErrorSeq = AtomicLong(0L)
    private val _chapterUpdateErrorNotice = MutableStateFlow<ChapterUpdateErrorNotice?>(null)
    val chapterUpdateErrorNotice: StateFlow<ChapterUpdateErrorNotice?> = _chapterUpdateErrorNotice.asStateFlow()
    private val chapterMutationMutex = Mutex()

    private val taskUpdateErrorSeq = AtomicLong(0L)
    private val _taskUpdateErrorNotice = MutableStateFlow<TaskUpdateErrorNotice?>(null)
    val taskUpdateErrorNotice: StateFlow<TaskUpdateErrorNotice?> = _taskUpdateErrorNotice.asStateFlow()
    private val taskMutationMutex = Mutex()

    private val backlogUpdateErrorSeq = AtomicLong(0L)
    private val _backlogUpdateErrorNotice = MutableStateFlow<BacklogUpdateErrorNotice?>(null)
    val backlogUpdateErrorNotice: StateFlow<BacklogUpdateErrorNotice?> = _backlogUpdateErrorNotice.asStateFlow()
    private val backlogMutationMutex = Mutex()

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
    private var savedTaskDialogFingerprint: TaskDialogFingerprint? = null
    internal var saveTaskJob: Job? = null
        private set
    internal var saveBacklogJob: Job? = null
        private set
    internal var saveOnboardingJob: Job? = null
        private set
    internal var saveSettingsJob: Job? = null
        private set
    internal var resetOnboardingJob: Job? = null
        private set
    private val clearBacklogLock = Any()
    private val inFlightClearBacklogIds = mutableSetOf<String>()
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
        restoreTaskDialogFromSavedState()
        restoreBacklogDialogFromSavedState()
        restoreOnboardingFromSavedState()
        restoreSettingsFromSavedState()
        restoreSelectedDateFromSavedState()
        restoreTasksFilterFromSavedState()
        restoreSubjectsFilterFromSavedState()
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

    private fun publishChapterUpdateError(message: String) {
        _chapterUpdateErrorNotice.value = ChapterUpdateErrorNotice(
            eventId = chapterUpdateErrorSeq.incrementAndGet(),
            message = message
        )
    }

    fun acknowledgeChapterUpdateError(eventId: Long) {
        _chapterUpdateErrorNotice.update { current ->
            if (current?.eventId == eventId) null else current
        }
    }

    private fun publishTaskUpdateError(message: String) {
        _taskUpdateErrorNotice.value = TaskUpdateErrorNotice(
            eventId = taskUpdateErrorSeq.incrementAndGet(),
            message = message
        )
    }

    fun acknowledgeTaskUpdateError(eventId: Long) {
        _taskUpdateErrorNotice.update { current ->
            if (current?.eventId == eventId) null else current
        }
    }

    private fun publishBacklogUpdateError(message: String) {
        _backlogUpdateErrorNotice.value = BacklogUpdateErrorNotice(
            eventId = backlogUpdateErrorSeq.incrementAndGet(),
            message = message
        )
    }

    fun acknowledgeBacklogUpdateError(eventId: Long) {
        _backlogUpdateErrorNotice.update { current ->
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

    private fun updateSelectedDateState(validIsoDate: String) {
        _selectedDate.value = validIsoDate
        savedStateHandle[KEY_SELECTED_DATE] = validIsoDate
    }

    fun setSelectedDate(date: String) {
        val trimmed = date.trim()
        val parsed = runCatching { LocalDate.parse(trimmed) }.getOrNull() ?: return
        updateSelectedDateState(parsed.toString())
    }

    fun setSelectedSlotTime(time: String) {
        TaskPlannerManager.normalizeTimeOrNull(time)?.let { normalized ->
            _selectedSlotTime.value = normalized
        }
    }

    fun setTasksCategoryFilter(category: String) {
        val normalized = category.trim().uppercase()
        val safeCategory = if (normalized in ALLOWED_TASKS_FILTER_CATEGORIES) normalized else "ALL"
        val next = _tasksFilterState.value.copy(selectedCategory = safeCategory)
        _tasksFilterState.value = next
        persistTasksFilterState(next)
    }

    fun setTasksSubjectFilter(subjectId: String?) {
        val trimmed = subjectId?.trim()?.takeIf { it.isNotEmpty() }
        val knownSubjects = _lastValidSnapshot.value?.subjects
        val safeSubjectId = if (trimmed != null && knownSubjects != null && knownSubjects.none { it.id == trimmed }) {
            null
        } else {
            trimmed
        }
        val next = _tasksFilterState.value.copy(selectedSubjectId = safeSubjectId)
        _tasksFilterState.value = next
        persistTasksFilterState(next)
    }

    fun clearTasksFilters() {
        val cleared = TasksFilterState()
        _tasksFilterState.value = cleared
        persistTasksFilterState(cleared)
    }

    private fun pruneStaleTasksSubjectFilter(subjects: List<SubjectEntity>) {
        val current = _tasksFilterState.value
        val resolved = resolveTasksFilterWithSubjects(current, subjects)
        if (resolved != current) {
            _tasksFilterState.value = resolved
            persistTasksFilterState(resolved)
        }
    }

    private fun persistTasksFilterState(state: TasksFilterState) {
        if (state.selectedCategory == "ALL") {
            savedStateHandle.remove<String>(KEY_TASKS_FILTER_CATEGORY)
        } else {
            savedStateHandle[KEY_TASKS_FILTER_CATEGORY] = state.selectedCategory
        }
        val subjectId = state.selectedSubjectId
        if (subjectId == null) {
            savedStateHandle.remove<String>(KEY_TASKS_FILTER_SUBJECT_ID)
        } else {
            savedStateHandle[KEY_TASKS_FILTER_SUBJECT_ID] = subjectId
        }
    }

    private fun restoreSelectedDateFromSavedState() {
        val raw = savedStateHandle.get<String>(KEY_SELECTED_DATE)?.trim() ?: return
        val parsed = runCatching { LocalDate.parse(raw) }.getOrNull()
        if (parsed != null) {
            val canonical = parsed.toString()
            _selectedDate.value = canonical
            if (raw != canonical) {
                savedStateHandle[KEY_SELECTED_DATE] = canonical
            }
        } else {
            savedStateHandle.remove<String>(KEY_SELECTED_DATE)
        }
    }

    private fun restoreTasksFilterFromSavedState() {
        val rawCategory = savedStateHandle.get<String>(KEY_TASKS_FILTER_CATEGORY)?.trim()?.uppercase()
        val safeCategory = if (rawCategory != null && rawCategory in ALLOWED_TASKS_FILTER_CATEGORIES) {
            rawCategory
        } else {
            if (rawCategory != null) {
                savedStateHandle.remove<String>(KEY_TASKS_FILTER_CATEGORY)
            }
            "ALL"
        }
        val rawSubject = savedStateHandle.get<String>(KEY_TASKS_FILTER_SUBJECT_ID)?.trim()
        val safeSubject = if (!rawSubject.isNullOrEmpty()) {
            rawSubject
        } else {
            if (rawSubject != null) {
                savedStateHandle.remove<String>(KEY_TASKS_FILTER_SUBJECT_ID)
            }
            null
        }
        _tasksFilterState.value = TasksFilterState(
            selectedCategory = safeCategory,
            selectedSubjectId = safeSubject
        )
    }

    fun setSubjectsFilterSubject(subjectId: String?) {
        synchronized(subjectsFilterLock) {
            if (pendingPostImportSubjectsResetGeneration != null ||
                versionedSnapshotState.value is VersionedSnapshotState.SuppressedImportInProgress
            ) {
                return
            }
            val trimmed = subjectId?.trim()?.takeIf { it.isNotEmpty() }
            val knownSubjects = _lastValidSnapshot.value?.subjects
            val safeSubjectId = when {
                knownSubjects == null -> trimmed
                knownSubjects.isEmpty() -> null
                trimmed == null -> knownSubjects.first().id
                knownSubjects.any { it.id == trimmed } -> trimmed
                else -> return
            }
            val next = _subjectsFilterState.value.copy(selectedSubjectId = safeSubjectId)
            _subjectsFilterState.value = next
            persistSubjectsFilterStateLocked(next)
        }
    }

    fun setSubjectsClassLevelFilter(classLevel: String) {
        synchronized(subjectsFilterLock) {
            if (pendingPostImportSubjectsResetGeneration != null ||
                versionedSnapshotState.value is VersionedSnapshotState.SuppressedImportInProgress
            ) {
                return
            }
            val normalized = classLevel.trim().uppercase()
            val safeClass = if (normalized in ALLOWED_SUBJECT_CLASS_LEVELS) normalized else "ALL"
            val next = _subjectsFilterState.value.copy(selectedClassLevel = safeClass)
            _subjectsFilterState.value = next
            persistSubjectsFilterStateLocked(next)
        }
    }

    fun clearSubjectsClassLevelFilter() {
        setSubjectsClassLevelFilter("ALL")
    }

    private fun syncSubjectsFilterWithSnapshot(snapshot: VersionedStudySnapshot) {
        synchronized(subjectsFilterLock) {
            val pendingGen = pendingPostImportSubjectsResetGeneration
            if (pendingGen != null) {
                if (snapshot.generation < pendingGen) {
                    return
                }
                pendingPostImportSubjectsResetGeneration = null
                val imported = SubjectsFilterState(
                    selectedSubjectId = snapshot.subjects.firstOrNull()?.id,
                    selectedClassLevel = "ALL"
                )
                _subjectsFilterState.value = imported
                persistSubjectsFilterStateLocked(imported)
                return
            }
            val current = _subjectsFilterState.value
            val resolved = resolveSubjectsFilter(current, snapshot.subjects)
            if (resolved != current) {
                _subjectsFilterState.value = resolved
                persistSubjectsFilterStateLocked(resolved)
            }
        }
    }

    private fun resetSubjectsFilterState(committedGeneration: Long? = null) {
        synchronized(subjectsFilterLock) {
            val lastSnapshot = _lastValidSnapshot.value
            if (committedGeneration != null &&
                lastSnapshot != null &&
                lastSnapshot.generation >= committedGeneration
            ) {
                pendingPostImportSubjectsResetGeneration = null
                val next = SubjectsFilterState(
                    selectedSubjectId = lastSnapshot.subjects.firstOrNull()?.id,
                    selectedClassLevel = "ALL"
                )
                _subjectsFilterState.value = next
                persistSubjectsFilterStateLocked(next)
            } else {
                pendingPostImportSubjectsResetGeneration = committedGeneration
                val cleared = SubjectsFilterState()
                _subjectsFilterState.value = cleared
                persistSubjectsFilterStateLocked(cleared)
            }
        }
    }

    private fun persistSubjectsFilterStateLocked(state: SubjectsFilterState) {
        val subjectId = state.selectedSubjectId
        if (subjectId == null) {
            savedStateHandle.remove<String>(KEY_SUBJECTS_FILTER_SUBJECT_ID)
        } else {
            savedStateHandle[KEY_SUBJECTS_FILTER_SUBJECT_ID] = subjectId
        }
        if (state.selectedClassLevel == "ALL") {
            savedStateHandle.remove<String>(KEY_SUBJECTS_FILTER_CLASS_LEVEL)
        } else {
            savedStateHandle[KEY_SUBJECTS_FILTER_CLASS_LEVEL] = state.selectedClassLevel
        }
    }

    private fun restoreSubjectsFilterFromSavedState() {
        synchronized(subjectsFilterLock) {
            val storedSubject = savedStateHandle.get<String>(KEY_SUBJECTS_FILTER_SUBJECT_ID)
            val trimmedSubject = storedSubject?.trim()
            val safeSubject = if (!trimmedSubject.isNullOrEmpty()) {
                if (trimmedSubject != storedSubject) {
                    savedStateHandle[KEY_SUBJECTS_FILTER_SUBJECT_ID] = trimmedSubject
                }
                trimmedSubject
            } else {
                if (storedSubject != null) {
                    savedStateHandle.remove<String>(KEY_SUBJECTS_FILTER_SUBJECT_ID)
                }
                null
            }

            val storedClass = savedStateHandle.get<String>(KEY_SUBJECTS_FILTER_CLASS_LEVEL)
            val normalizedClass = storedClass?.trim()?.uppercase()
            val safeClass = if (normalizedClass != null &&
                normalizedClass in ALLOWED_SUBJECT_CLASS_LEVELS &&
                normalizedClass != "ALL"
            ) {
                if (normalizedClass != storedClass) {
                    savedStateHandle[KEY_SUBJECTS_FILTER_CLASS_LEVEL] = normalizedClass
                }
                normalizedClass
            } else {
                if (storedClass != null) {
                    savedStateHandle.remove<String>(KEY_SUBJECTS_FILTER_CLASS_LEVEL)
                }
                "ALL"
            }

            _subjectsFilterState.value = SubjectsFilterState(
                selectedSubjectId = safeSubject,
                selectedClassLevel = safeClass
            )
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
        val defaultSubjectId = _lastValidSnapshot.value?.subjects?.firstOrNull()?.id ?: "physics"
        val state = resolveCreateDialogState(
            currentSelectedDate = _selectedDate.value,
            currentSelectedTime = _selectedSlotTime.value,
            requestedDate = date,
            requestedTime = time,
            defaultSubjectId = defaultSubjectId
        ).copy(capturedGeneration = capturedGeneration)
        savedTaskDialogFingerprint = null
        saveTaskJob?.cancel()
        saveTaskJob = null
        updateSelectedDateState(state.initialDate)
        _selectedSlotTime.value = state.initialTime
        _taskDialogState.value = state
        persistTaskDialogState(state)
    }

    fun openEditTaskDialog(task: TaskEntity, expectedGeneration: Long) {
        val readySnapshot = requireReadySnapshotForExpectedGeneration(expectedGeneration) ?: return
        val state = resolveEditDialogState(
            task = task,
            fallbackDate = _selectedDate.value,
            fallbackTime = _selectedSlotTime.value
        ).copy(capturedGeneration = readySnapshot.generation)
        savedTaskDialogFingerprint = TaskDialogFingerprint.from(task)
        saveTaskJob?.cancel()
        saveTaskJob = null
        _taskDialogState.value = state
        persistTaskDialogState(state)
    }

    fun dismissTaskDialog() {
        requestDismissTaskDialog()
    }

    fun requestDismissTaskDialog() {
        val dialogState = _taskDialogState.value ?: return
        if (dialogState.isSaving) return
        if (dialogState.isDirty) {
            _taskDialogState.value = dialogState.copy(showDiscardConfirmation = true)
        } else {
            clearTaskDialogState()
        }
    }

    fun cancelDiscardTaskDialog() {
        val dialogState = _taskDialogState.value ?: return
        if (!dialogState.showDiscardConfirmation) return
        _taskDialogState.value = dialogState.copy(showDiscardConfirmation = false)
    }

    fun confirmDiscardTaskDialog() {
        val dialogState = _taskDialogState.value ?: return
        if (dialogState.isSaving) return
        clearTaskDialogState()
    }

    fun updateTaskDraftTitle(value: String) {
        updateTaskDraft(clearValidation = true) { it.copy(title = value) }
    }

    fun updateTaskDraftDescription(value: String) {
        updateTaskDraft { it.copy(description = value) }
    }

    fun updateTaskDraftSubject(subjectId: String) {
        updateTaskDraft(clearValidation = true) { it.copy(subjectId = subjectId) }
    }

    fun updateTaskDraftType(taskType: String) {
        updateTaskDraft(clearValidation = true) { it.copy(taskType = taskType) }
    }

    fun updateTaskDraftPriority(priority: String) {
        updateTaskDraft(clearValidation = true) { it.copy(priority = priority) }
    }

    fun updateTaskDraftDate(date: String) {
        updateTaskDraft(clearValidation = true) { it.copy(scheduledDate = date) }
    }

    fun updateTaskDraftStartTime(time: String) {
        updateTaskDraft(clearValidation = true) { it.copy(scheduledTime = time) }
    }

    fun updateTaskDraftDuration(input: String) {
        val sanitized = input.filter { it.isDigit() }.take(4)
        updateTaskDraft(clearValidation = true) { it.copy(durationText = sanitized) }
    }

    fun toggleTaskDraftEndTimeRange() {
        updateTaskDraft(clearValidation = true) { it.copy(useEndTimeRange = !it.useEndTimeRange) }
    }

    fun updateTaskDraftEndTime(time: String) {
        updateTaskDraft(clearValidation = true) { it.copy(endTimeText = time) }
    }

    fun setTaskDatePickerVisible(visible: Boolean) {
        updateTaskPickerState { it.copy(showDatePicker = visible) }
    }

    fun setTaskStartTimePickerVisible(visible: Boolean) {
        updateTaskPickerState { it.copy(showStartTimePicker = visible) }
    }

    fun setTaskEndTimePickerVisible(visible: Boolean) {
        updateTaskPickerState { it.copy(showEndTimePicker = visible) }
    }

    private fun updateTaskDraft(
        clearValidation: Boolean = false,
        transform: (TaskDraft) -> TaskDraft
    ) {
        val dialogState = _taskDialogState.value ?: return
        if (dialogState.isSaving) return
        val nextDraft = transform(dialogState.draft)
        val nextState = dialogState.copy(
            draft = nextDraft,
            validationErrors = if (clearValidation) emptyList() else dialogState.validationErrors,
            persistenceError = null
        )
        _taskDialogState.value = nextState
        persistTaskDialogState(nextState)
    }

    private fun updateTaskPickerState(transform: (TaskDialogState) -> TaskDialogState) {
        val dialogState = _taskDialogState.value ?: return
        if (dialogState.isSaving) return
        val nextState = transform(dialogState)
        _taskDialogState.value = nextState
        persistTaskDialogState(nextState)
    }

    fun submitTaskDialog() {
        val dialogState = _taskDialogState.value ?: return
        if (dialogState.isSaving) return
        val draft = dialogState.draft
        val mins = draft.durationText.toIntOrNull() ?: 0
        val result = TaskPlannerManager.validateTaskInput(
            title = draft.title,
            description = draft.description,
            subjectId = draft.subjectId,
            taskType = draft.taskType,
            priority = draft.priority,
            scheduledDate = draft.scheduledDate,
            scheduledStartTime = draft.scheduledTime,
            estimatedMinutes = mins,
            endTime = if (draft.useEndTimeRange) draft.endTimeText else null
        )
        when (result) {
            is TaskValidationResult.Valid -> saveTaskFromDialog(result)
            is TaskValidationResult.Invalid -> {
                _taskDialogState.value = dialogState.copy(
                    validationErrors = result.errors,
                    persistenceError = null
                )
            }
        }
    }

    fun saveTaskFromDialog(valid: TaskValidationResult.Valid) {
        val dialogState = _taskDialogState.value ?: return
        if (dialogState.isSaving || saveTaskJob?.isActive == true) return
        if (dialogState.isEditingTaskMissing) {
            _taskDialogState.value = dialogState.copy(
                persistenceError = "This task is no longer available. Close this dialog to continue."
            )
            return
        }
        if (dialogState.awaitingGenerationRebind) {
            _taskDialogState.value = dialogState.copy(
                persistenceError = "Waiting for the latest study data before saving. Please try again."
            )
            return
        }
        val capturedGeneration = dialogState.capturedGeneration
        if (capturedGeneration == null) {
            val suppressed = versionedSnapshotState.value as? VersionedSnapshotState.SuppressedImportInProgress
            val activePhase = suppressed?.phase ?: repository.importPhase.value.takeIf { it != ImportPhase.IDLE }
            if (activePhase != null) {
                publishMutationRejection(MutationResult.Rejected.ImportInProgress(activePhase))
            }
            _taskDialogState.value = dialogState.copy(
                persistenceError = if (activePhase != null) {
                    formatTaskSaveRejectionMessage(MutationResult.Rejected.ImportInProgress(activePhase))
                } else {
                    "Study data is not ready yet. Your draft has been kept."
                }
            )
            return
        }
        val isEditMode = dialogState.isEditMode
        val editingTaskId = dialogState.editingTaskId ?: dialogState.editingTask?.id
        val editingTaskCreatedAt = dialogState.editingTaskCreatedAt ?: dialogState.editingTask?.createdAt
        if (isEditMode && editingTaskId == null) {
            _taskDialogState.value = dialogState.copy(
                isEditingTaskMissing = true,
                persistenceError = "This task is no longer available. Close this dialog to continue."
            )
            return
        }

        val activeSessionId = dialogState.sessionId
        _taskDialogState.value = dialogState.copy(
            isSaving = true,
            validationErrors = emptyList(),
            persistenceError = null,
            showDiscardConfirmation = false
        )

        saveTaskJob = viewModelScope.launch {
            val thisJob = currentCoroutineContext()[Job]
            try {
                if (isEditMode && editingTaskId != null) {
                    val result = repository.applyTaskEdit(
                        taskId = editingTaskId,
                        valid = valid,
                        expectedGeneration = capturedGeneration,
                        expectedCreatedAt = editingTaskCreatedAt
                    )
                    when (result) {
                        is MutationResult.Success -> {
                            when (result.value) {
                                is BacklogRecoveryManager.TaskEditResult.Updated -> {
                                    if (_taskDialogState.value?.sessionId == activeSessionId) {
                                        updateSelectedDateState(valid.scheduledDate)
                                        _selectedSlotTime.value = valid.scheduledStartTime
                                        recordMutationOutcome(result)
                                        clearTaskDialogState(cancelActiveJob = false)
                                    }
                                }
                                is BacklogRecoveryManager.TaskEditResult.TaskNotFound -> {
                                    val current = _taskDialogState.value
                                    if (current?.sessionId == activeSessionId) {
                                        savedTaskDialogFingerprint = null
                                        _taskDialogState.value = current.copy(
                                            isSaving = false,
                                            isEditingTaskMissing = true,
                                            editingTask = null,
                                            persistenceError = "This task was deleted or replaced. Your changes were not saved."
                                        )
                                    }
                                }
                            }
                        }
                        is MutationResult.Rejected -> {
                            val current = _taskDialogState.value
                            if (current?.sessionId == activeSessionId) {
                                recordMutationOutcome(result)
                                _taskDialogState.value = current.copy(
                                    isSaving = false,
                                    persistenceError = formatTaskSaveRejectionMessage(result)
                                )
                            }
                        }
                    }
                } else {
                    val result = repository.addTask(
                        TaskPlannerManager.buildNewTask(valid),
                        expectedGeneration = capturedGeneration
                    )
                    when (result) {
                        is MutationResult.Success -> {
                            if (_taskDialogState.value?.sessionId == activeSessionId) {
                                updateSelectedDateState(valid.scheduledDate)
                                _selectedSlotTime.value = valid.scheduledStartTime
                                recordMutationOutcome(result)
                                clearTaskDialogState(cancelActiveJob = false)
                            }
                        }
                        is MutationResult.Rejected -> {
                            val current = _taskDialogState.value
                            if (current?.sessionId == activeSessionId) {
                                recordMutationOutcome(result)
                                _taskDialogState.value = current.copy(
                                    isSaving = false,
                                    persistenceError = formatTaskSaveRejectionMessage(result)
                                )
                            }
                        }
                    }
                }
            } catch (ce: CancellationException) {
                val current = _taskDialogState.value
                if (current?.sessionId == activeSessionId) {
                    _taskDialogState.value = current.copy(isSaving = false)
                }
                throw ce
            } catch (t: Throwable) {
                if (isFatalJvmError(t)) throw t
                val current = _taskDialogState.value
                if (current?.sessionId == activeSessionId) {
                    val detail = t.message?.trim()?.takeIf { it.isNotEmpty() }
                    _taskDialogState.value = current.copy(
                        isSaving = false,
                        persistenceError = if (detail != null) {
                            "Could not save task: $detail"
                        } else {
                            "Could not save task. Your draft has been kept."
                        }
                    )
                }
            } finally {
                if (saveTaskJob === thisJob) {
                    saveTaskJob = null
                }
                val current = _taskDialogState.value
                if (current?.sessionId == activeSessionId && current.isSaving) {
                    _taskDialogState.value = current.copy(isSaving = false)
                }
            }
        }
    }

    private fun clearTaskDialogState(cancelActiveJob: Boolean = true) {
        if (cancelActiveJob) {
            saveTaskJob?.cancel()
            saveTaskJob = null
        }
        savedTaskDialogFingerprint = null
        _taskDialogState.value = null
        removeTaskDialogSavedState()
    }

    private fun persistTaskDialogState(state: TaskDialogState) {
        savedStateHandle[KEY_TASK_DIALOG_OPEN] = true
        savedStateHandle[KEY_TASK_DIALOG_SESSION_ID] = state.sessionId
        savedStateHandle[KEY_TASK_DIALOG_INITIAL_DATE] = state.initialDate
        savedStateHandle[KEY_TASK_DIALOG_INITIAL_TIME] = state.initialTime
        savedStateHandle[KEY_TASK_DIALOG_IS_EDIT_MODE] = state.isEditMode
        val fingerprint = savedTaskDialogFingerprint
        if (state.isEditMode && fingerprint != null) {
            savedStateHandle[KEY_TASK_DIALOG_EDIT_ID] = fingerprint.id
            savedStateHandle[KEY_TASK_DIALOG_EDIT_CREATED_AT] = fingerprint.createdAt
            savedStateHandle[KEY_TASK_DIALOG_EDIT_INITIAL_TITLE] = fingerprint.initialTitle
            savedStateHandle[KEY_TASK_DIALOG_EDIT_INITIAL_SUBJECT_ID] = fingerprint.initialSubjectId
        } else {
            savedStateHandle.remove<Long>(KEY_TASK_DIALOG_EDIT_ID)
            savedStateHandle.remove<Long>(KEY_TASK_DIALOG_EDIT_CREATED_AT)
            savedStateHandle.remove<String>(KEY_TASK_DIALOG_EDIT_INITIAL_TITLE)
            savedStateHandle.remove<String>(KEY_TASK_DIALOG_EDIT_INITIAL_SUBJECT_ID)
        }
        savedStateHandle[KEY_TASK_DRAFT_TITLE] = state.draft.title
        savedStateHandle[KEY_TASK_DRAFT_DESC] = state.draft.description
        savedStateHandle[KEY_TASK_DRAFT_SUBJECT_ID] = state.draft.subjectId
        savedStateHandle[KEY_TASK_DRAFT_TYPE] = state.draft.taskType
        savedStateHandle[KEY_TASK_DRAFT_PRIORITY] = state.draft.priority
        savedStateHandle[KEY_TASK_DRAFT_DATE] = state.draft.scheduledDate
        savedStateHandle[KEY_TASK_DRAFT_TIME] = state.draft.scheduledTime
        savedStateHandle[KEY_TASK_DRAFT_DURATION] = state.draft.durationText
        savedStateHandle[KEY_TASK_DRAFT_USE_END_TIME] = state.draft.useEndTimeRange
        savedStateHandle[KEY_TASK_DRAFT_END_TIME] = state.draft.endTimeText

        savedStateHandle[KEY_TASK_BASE_TITLE] = state.baselineDraft.title
        savedStateHandle[KEY_TASK_BASE_DESC] = state.baselineDraft.description
        savedStateHandle[KEY_TASK_BASE_SUBJECT_ID] = state.baselineDraft.subjectId
        savedStateHandle[KEY_TASK_BASE_TYPE] = state.baselineDraft.taskType
        savedStateHandle[KEY_TASK_BASE_PRIORITY] = state.baselineDraft.priority
        savedStateHandle[KEY_TASK_BASE_DATE] = state.baselineDraft.scheduledDate
        savedStateHandle[KEY_TASK_BASE_TIME] = state.baselineDraft.scheduledTime
        savedStateHandle[KEY_TASK_BASE_DURATION] = state.baselineDraft.durationText
        savedStateHandle[KEY_TASK_BASE_USE_END_TIME] = state.baselineDraft.useEndTimeRange
        savedStateHandle[KEY_TASK_BASE_END_TIME] = state.baselineDraft.endTimeText

        savedStateHandle[KEY_TASK_SHOW_DATE_PICKER] = state.showDatePicker
        savedStateHandle[KEY_TASK_SHOW_START_TIME_PICKER] = state.showStartTimePicker
        savedStateHandle[KEY_TASK_SHOW_END_TIME_PICKER] = state.showEndTimePicker
    }

    private fun removeTaskDialogSavedState() {
        TASK_DIALOG_SAVED_STATE_KEYS.forEach { key ->
            savedStateHandle.remove<Any>(key)
        }
    }

    private fun restoreTaskDialogFromSavedState() {
        if (savedStateHandle.get<Boolean>(KEY_TASK_DIALOG_OPEN) != true) return
        val sessionId = savedStateHandle.get<String>(KEY_TASK_DIALOG_SESSION_ID)
            ?.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString()
        val initialDate = savedStateHandle.get<String>(KEY_TASK_DIALOG_INITIAL_DATE)
            ?.takeIf { it.isNotBlank() }
            ?: _selectedDate.value
        val initialTime = savedStateHandle.get<String>(KEY_TASK_DIALOG_INITIAL_TIME)
            ?.takeIf { it.isNotBlank() }
            ?: _selectedSlotTime.value
        val isEditMode = savedStateHandle.get<Boolean>(KEY_TASK_DIALOG_IS_EDIT_MODE) ?: false
        val editId = savedStateHandle.get<Long>(KEY_TASK_DIALOG_EDIT_ID)
        val editCreatedAt = savedStateHandle.get<Long>(KEY_TASK_DIALOG_EDIT_CREATED_AT)
        val editInitialTitle = savedStateHandle.get<String>(KEY_TASK_DIALOG_EDIT_INITIAL_TITLE).orEmpty()
        val editInitialSubject = savedStateHandle.get<String>(KEY_TASK_DIALOG_EDIT_INITIAL_SUBJECT_ID).orEmpty()
        val restoredFingerprint = if (isEditMode && editId != null && editCreatedAt != null) {
            TaskDialogFingerprint(
                id = editId,
                createdAt = editCreatedAt,
                initialTitle = editInitialTitle,
                initialSubjectId = editInitialSubject
            )
        } else {
            null
        }
        val missingIdentity = isEditMode && restoredFingerprint == null

        val defaultEndTime = TaskEditorDraftDefaults.defaultEndTimeFor(initialTime, 60)
        val restoredDraft = TaskDraft(
            title = savedStateHandle.get<String>(KEY_TASK_DRAFT_TITLE).orEmpty(),
            description = savedStateHandle.get<String>(KEY_TASK_DRAFT_DESC).orEmpty(),
            subjectId = savedStateHandle.get<String>(KEY_TASK_DRAFT_SUBJECT_ID)
                ?.takeIf { it.isNotBlank() }
                ?: "physics",
            taskType = savedStateHandle.get<String>(KEY_TASK_DRAFT_TYPE)
                ?.takeIf { it.isNotBlank() }
                ?: "PROBLEM_SOLVING",
            priority = savedStateHandle.get<String>(KEY_TASK_DRAFT_PRIORITY)
                ?.takeIf { it.isNotBlank() }
                ?: "MEDIUM",
            scheduledDate = savedStateHandle.get<String>(KEY_TASK_DRAFT_DATE)
                ?.takeIf { it.isNotBlank() }
                ?: initialDate,
            scheduledTime = savedStateHandle.get<String>(KEY_TASK_DRAFT_TIME)
                ?.takeIf { it.isNotBlank() }
                ?: initialTime,
            durationText = savedStateHandle.get<String>(KEY_TASK_DRAFT_DURATION) ?: "60",
            useEndTimeRange = savedStateHandle.get<Boolean>(KEY_TASK_DRAFT_USE_END_TIME) ?: false,
            endTimeText = savedStateHandle.get<String>(KEY_TASK_DRAFT_END_TIME)
                ?.takeIf { it.isNotBlank() }
                ?: defaultEndTime
        )
        val restoredBaseline = TaskDraft(
            title = savedStateHandle.get<String>(KEY_TASK_BASE_TITLE) ?: restoredDraft.title,
            description = savedStateHandle.get<String>(KEY_TASK_BASE_DESC) ?: restoredDraft.description,
            subjectId = savedStateHandle.get<String>(KEY_TASK_BASE_SUBJECT_ID)
                ?.takeIf { it.isNotBlank() }
                ?: restoredDraft.subjectId,
            taskType = savedStateHandle.get<String>(KEY_TASK_BASE_TYPE)
                ?.takeIf { it.isNotBlank() }
                ?: restoredDraft.taskType,
            priority = savedStateHandle.get<String>(KEY_TASK_BASE_PRIORITY)
                ?.takeIf { it.isNotBlank() }
                ?: restoredDraft.priority,
            scheduledDate = savedStateHandle.get<String>(KEY_TASK_BASE_DATE)
                ?.takeIf { it.isNotBlank() }
                ?: restoredDraft.scheduledDate,
            scheduledTime = savedStateHandle.get<String>(KEY_TASK_BASE_TIME)
                ?.takeIf { it.isNotBlank() }
                ?: restoredDraft.scheduledTime,
            durationText = savedStateHandle.get<String>(KEY_TASK_BASE_DURATION) ?: restoredDraft.durationText,
            useEndTimeRange = savedStateHandle.get<Boolean>(KEY_TASK_BASE_USE_END_TIME)
                ?: restoredDraft.useEndTimeRange,
            endTimeText = savedStateHandle.get<String>(KEY_TASK_BASE_END_TIME)
                ?.takeIf { it.isNotBlank() }
                ?: restoredDraft.endTimeText
        )

        savedTaskDialogFingerprint = restoredFingerprint
        _taskDialogState.value = TaskDialogState(
            initialDate = initialDate,
            initialTime = initialTime,
            editingTask = null,
            capturedGeneration = null,
            sessionId = sessionId,
            isEditMode = isEditMode,
            editingTaskId = restoredFingerprint?.id,
            editingTaskCreatedAt = restoredFingerprint?.createdAt,
            draft = restoredDraft,
            baselineDraft = restoredBaseline,
            showDatePicker = savedStateHandle.get<Boolean>(KEY_TASK_SHOW_DATE_PICKER) ?: false,
            showStartTimePicker = savedStateHandle.get<Boolean>(KEY_TASK_SHOW_START_TIME_PICKER) ?: false,
            showEndTimePicker = savedStateHandle.get<Boolean>(KEY_TASK_SHOW_END_TIME_PICKER) ?: false,
            showDiscardConfirmation = false,
            awaitingGenerationRebind = !missingIdentity,
            isEditingTaskMissing = missingIdentity,
            isSaving = false,
            validationErrors = emptyList(),
            persistenceError = if (missingIdentity) {
                "This task is no longer available. Close this dialog to continue."
            } else {
                null
            }
        )
    }

    private fun rebindRestoredTaskDialogIfNeeded(snapshot: VersionedStudySnapshot) {
        val current = _taskDialogState.value ?: return
        if (!current.awaitingGenerationRebind) return
        if (current.isEditMode) {
            val fingerprint = savedTaskDialogFingerprint
            val matchedTask = fingerprint?.let { fp ->
                snapshot.tasks.firstOrNull { candidate -> fp.matches(candidate) }
            }
            if (matchedTask != null) {
                _taskDialogState.value = current.copy(
                    editingTask = matchedTask,
                    editingTaskId = matchedTask.id,
                    editingTaskCreatedAt = matchedTask.createdAt,
                    capturedGeneration = snapshot.generation,
                    awaitingGenerationRebind = false,
                    isEditingTaskMissing = false,
                    persistenceError = null
                )
            } else {
                savedTaskDialogFingerprint = null
                _taskDialogState.value = current.copy(
                    editingTask = null,
                    capturedGeneration = null,
                    awaitingGenerationRebind = false,
                    isEditingTaskMissing = true,
                    persistenceError = "This task is no longer available. Close this dialog to continue."
                )
            }
        } else {
            _taskDialogState.value = current.copy(
                capturedGeneration = snapshot.generation,
                awaitingGenerationRebind = false,
                persistenceError = null
            )
        }
    }

    private fun formatTaskSaveRejectionMessage(rejection: MutationResult.Rejected): String =
        when (rejection) {
            is MutationResult.Rejected.ImportInProgress ->
                "Cannot save while a backup import is in progress. Your draft has been kept."
            is MutationResult.Rejected.StaleGeneration ->
                "Study data changed after this dialog opened. Your draft has been kept; please close and reopen to retry."
        }

    fun ensureOnboardingDraftInitialized() {
        val readySnapshot = currentReadySnapshot() ?: return
        syncOnboardingStateWithReadySnapshot(readySnapshot)
    }

    private fun syncOnboardingStateWithReadySnapshot(snapshot: VersionedStudySnapshot) {
        val profile = snapshot.userProfile ?: return
        val current = _onboardingState.value
        if (current != null) {
            if (current.awaitingGenerationRebind && !current.isSessionInvalidated) {
                val rebound = current.copy(
                    capturedGeneration = snapshot.generation,
                    awaitingGenerationRebind = false
                )
                _onboardingState.value = rebound
            }
            return
        }
        if (!profile.onboardingCompleted) {
            val initial = OnboardingUiState(
                capturedGeneration = snapshot.generation,
                awaitingGenerationRebind = false,
                draft = onboardingDraftFromProfile(profile)
            )
            _onboardingState.value = initial
            persistOnboardingState(initial)
        }
    }

    fun updateOnboardingName(displayName: String) {
        updateOnboardingDraft { it.copy(displayName = displayName) }
    }

    fun updateOnboardingGrade(grade: String) {
        updateOnboardingDraft { it.copy(grade = grade) }
    }

    fun updateOnboardingStream(stream: String) {
        updateOnboardingDraft { it.copy(stream = stream) }
    }

    fun toggleOnboardingExam(examKey: String) {
        val trimmed = examKey.trim()
        if (trimmed.isEmpty()) return
        updateOnboardingDraft { draft ->
            val nextExams = if (draft.targetExams.contains(trimmed)) {
                if (draft.targetExams.size > 1) draft.targetExams.filterNot { it == trimmed }
                else draft.targetExams
            } else {
                draft.targetExams + trimmed
            }
            draft.copy(targetExams = nextExams)
        }
    }

    fun updateOnboardingTargetYear(year: Int) {
        updateOnboardingDraft { it.copy(targetYear = year) }
    }

    fun updateOnboardingDailyHours(hours: Float) {
        updateOnboardingDraft { it.copy(dailyHours = hours) }
    }

    fun updateOnboardingCoaching(coaching: String) {
        updateOnboardingDraft { it.copy(coaching = coaching) }
    }

    private fun updateOnboardingDraft(transform: (OnboardingDraft) -> OnboardingDraft) {
        val current = _onboardingState.value ?: return
        if (current.isSaving || current.isSessionInvalidated) return
        val next = current.copy(
            draft = transform(current.draft),
            validationErrors = emptyList(),
            persistenceError = null
        )
        _onboardingState.value = next
        persistOnboardingState(next)
    }

    fun retryOnboardingSave() {
        val current = _onboardingState.value ?: return
        if (current.isSessionInvalidated) {
            restartOnboardingFromLatestProfile()
            return
        }
        submitOnboarding()
    }

    fun restartOnboardingFromLatestProfile(): Boolean {
        val current = _onboardingState.value ?: return false
        if (current.isSaving && !current.isSessionInvalidated) return false

        val suppressed = versionedSnapshotState.value as? VersionedSnapshotState.SuppressedImportInProgress
        val activePhase = suppressed?.phase ?: repository.importPhase.value.takeIf { it != ImportPhase.IDLE }
        if (activePhase != null) {
            publishMutationRejection(MutationResult.Rejected.ImportInProgress(activePhase))
            val updated = current.copy(
                persistenceError = "Cannot start a fresh onboarding session while a backup import is in progress. Your previous draft has been kept for review."
            )
            _onboardingState.value = updated
            persistOnboardingState(updated)
            return false
        }

        val readySnapshot = currentReadySnapshot()
        val latestProfile = readySnapshot?.userProfile
        if (readySnapshot == null || latestProfile == null) {
            val updated = current.copy(
                persistenceError = "Latest study data is not ready yet. Your previous draft has been kept for review."
            )
            _onboardingState.value = updated
            persistOnboardingState(updated)
            return false
        }

        clearOnboardingDraftState(cancelActiveJob = true)
        if (latestProfile.onboardingCompleted) {
            return false
        }

        var newSessionId = UUID.randomUUID().toString()
        while (newSessionId == current.sessionId) {
            newSessionId = UUID.randomUUID().toString()
        }
        val fresh = OnboardingUiState(
            sessionId = newSessionId,
            capturedGeneration = readySnapshot.generation,
            awaitingGenerationRebind = false,
            draft = onboardingDraftFromProfile(latestProfile),
            isSaving = false,
            isSessionInvalidated = false,
            validationErrors = emptyList(),
            persistenceError = null
        )
        _onboardingState.value = fresh
        persistOnboardingState(fresh)
        return true
    }

    fun submitOnboarding() {
        val state = _onboardingState.value ?: return
        if (state.isSaving || saveOnboardingJob?.isActive == true) return
        if (state.isSessionInvalidated) {
            val next = state.copy(
                persistenceError = state.persistenceError?.takeIf { it.isNotBlank() }
                    ?: STALE_ONBOARDING_SESSION_MESSAGE
            )
            _onboardingState.value = next
            persistOnboardingState(next)
            return
        }
        if (state.awaitingGenerationRebind) {
            val next = state.copy(
                persistenceError = "Waiting for the latest study data before saving. Your draft has been kept — please try again."
            )
            _onboardingState.value = next
            persistOnboardingState(next)
            return
        }
        val capturedGeneration = state.capturedGeneration
        if (capturedGeneration == null) {
            val suppressed = versionedSnapshotState.value as? VersionedSnapshotState.SuppressedImportInProgress
            val activePhase = suppressed?.phase ?: repository.importPhase.value.takeIf { it != ImportPhase.IDLE }
            if (activePhase != null) {
                publishMutationRejection(MutationResult.Rejected.ImportInProgress(activePhase))
            }
            val next = state.copy(
                persistenceError = if (activePhase != null) {
                    formatOnboardingSaveRejectionMessage(MutationResult.Rejected.ImportInProgress(activePhase))
                } else {
                    "Study data is not ready yet. Your draft has been kept."
                }
            )
            _onboardingState.value = next
            persistOnboardingState(next)
            return
        }

        val validationErrors = validateOnboardingDraft(state.draft)
        if (validationErrors.isNotEmpty()) {
            val next = state.copy(
                validationErrors = validationErrors,
                persistenceError = null
            )
            _onboardingState.value = next
            persistOnboardingState(next)
            return
        }

        val draft = state.draft
        val normalizedExams = draft.targetExams.map { it.trim() }.filter { it.isNotEmpty() }
        val activeSessionId = state.sessionId
        _onboardingState.value = state.copy(
            isSaving = true,
            validationErrors = emptyList(),
            persistenceError = null
        )

        saveOnboardingJob = viewModelScope.launch {
            val thisJob = currentCoroutineContext()[Job]
            try {
                val result = repository.mutateProfileAtomically(
                    expectedGeneration = capturedGeneration
                ) { latest ->
                    applyOnboarding(
                        current = latest,
                        displayName = draft.displayName,
                        grade = draft.grade,
                        stream = draft.stream,
                        targetExams = normalizedExams,
                        targetYear = draft.targetYear,
                        dailyHours = draft.dailyHours,
                        coaching = draft.coaching
                    )
                }
                when (result) {
                    is MutationResult.Success -> {
                        val current = _onboardingState.value
                        if (current?.sessionId == activeSessionId) {
                            when (result.value) {
                                is StudyRepository.ProfileMutationResult.Updated -> {
                                    recordMutationOutcome(result)
                                    clearOnboardingDraftState(cancelActiveJob = false)
                                    _onboardingCompletedEvent.update { it + 1L }
                                }
                                StudyRepository.ProfileMutationResult.ProfileNotFound -> {
                                    val updated = current.copy(
                                        isSaving = false,
                                        persistenceError = "Your profile could not be found. Your draft has been kept — please try again."
                                    )
                                    _onboardingState.value = updated
                                    persistOnboardingState(updated)
                                }
                            }
                        }
                    }
                    is MutationResult.Rejected -> {
                        val current = _onboardingState.value
                        if (current?.sessionId == activeSessionId) {
                            recordMutationOutcome(result)
                            val isStale = result is MutationResult.Rejected.StaleGeneration
                            val updated = current.copy(
                                isSaving = false,
                                isSessionInvalidated = current.isSessionInvalidated || isStale,
                                awaitingGenerationRebind = if (isStale) false else current.awaitingGenerationRebind,
                                validationErrors = if (isStale) emptyList() else current.validationErrors,
                                persistenceError = formatOnboardingSaveRejectionMessage(result)
                            )
                            _onboardingState.value = updated
                            persistOnboardingState(updated)
                        }
                    }
                }
            } catch (ce: CancellationException) {
                val current = _onboardingState.value
                if (current?.sessionId == activeSessionId) {
                    _onboardingState.value = current.copy(isSaving = false)
                }
                throw ce
            } catch (t: Throwable) {
                if (isFatalJvmError(t)) throw t
                val current = _onboardingState.value
                if (current?.sessionId == activeSessionId) {
                    val detail = t.message?.trim()?.takeIf { it.isNotEmpty() }
                    val updated = current.copy(
                        isSaving = false,
                        persistenceError = if (detail != null) {
                            "Could not save profile: $detail"
                        } else {
                            "Could not save profile. Your draft has been kept."
                        }
                    )
                    _onboardingState.value = updated
                    persistOnboardingState(updated)
                }
            } finally {
                if (saveOnboardingJob === thisJob) {
                    saveOnboardingJob = null
                }
                val current = _onboardingState.value
                if (current?.sessionId == activeSessionId && current.isSaving) {
                    _onboardingState.value = current.copy(isSaving = false)
                }
            }
        }
    }

    private fun clearOnboardingDraftState(cancelActiveJob: Boolean = true) {
        if (cancelActiveJob) {
            saveOnboardingJob?.cancel()
            saveOnboardingJob = null
        }
        _onboardingState.value = null
        removeOnboardingSavedState()
    }

    private fun persistOnboardingState(state: OnboardingUiState) {
        savedStateHandle[KEY_ONBOARDING_DRAFT_ACTIVE] = true
        savedStateHandle[KEY_ONBOARDING_SESSION_ID] = state.sessionId
        savedStateHandle[KEY_ONBOARDING_DRAFT_NAME] = state.draft.displayName
        savedStateHandle[KEY_ONBOARDING_DRAFT_GRADE] = state.draft.grade
        savedStateHandle[KEY_ONBOARDING_DRAFT_STREAM] = state.draft.stream
        savedStateHandle[KEY_ONBOARDING_DRAFT_EXAMS] = ArrayList(state.draft.targetExams)
        savedStateHandle[KEY_ONBOARDING_DRAFT_YEAR] = state.draft.targetYear
        savedStateHandle[KEY_ONBOARDING_DRAFT_HOURS] = state.draft.dailyHours
        savedStateHandle[KEY_ONBOARDING_DRAFT_COACHING] = state.draft.coaching
        if (state.validationErrors.isEmpty()) {
            savedStateHandle.remove<ArrayList<String>>(KEY_ONBOARDING_VALIDATION_ERRORS)
        } else {
            savedStateHandle[KEY_ONBOARDING_VALIDATION_ERRORS] = ArrayList(state.validationErrors)
        }
        val persistenceErr = state.persistenceError
        if (persistenceErr == null) {
            savedStateHandle.remove<String>(KEY_ONBOARDING_PERSISTENCE_ERROR)
        } else {
            savedStateHandle[KEY_ONBOARDING_PERSISTENCE_ERROR] = persistenceErr
        }
        if (state.isSessionInvalidated) {
            savedStateHandle[KEY_ONBOARDING_SESSION_INVALIDATED] = true
        } else {
            savedStateHandle.remove<Boolean>(KEY_ONBOARDING_SESSION_INVALIDATED)
        }
    }

    private fun removeOnboardingSavedState() {
        ONBOARDING_SAVED_STATE_KEYS.forEach { key ->
            savedStateHandle.remove<Any>(key)
        }
    }

    private fun restoreOnboardingFromSavedState() {
        if (savedStateHandle.get<Boolean>(KEY_ONBOARDING_DRAFT_ACTIVE) != true) return
        val sessionId = savedStateHandle.get<String>(KEY_ONBOARDING_SESSION_ID)
            ?.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString()
        val restoredExams = savedStateHandle.get<ArrayList<String>>(KEY_ONBOARDING_DRAFT_EXAMS)
            ?.toList()
            ?: listOf("JEE_MAIN", "CBSE")
        val restoredDraft = OnboardingDraft(
            displayName = savedStateHandle.get<String>(KEY_ONBOARDING_DRAFT_NAME).orEmpty(),
            grade = savedStateHandle.get<String>(KEY_ONBOARDING_DRAFT_GRADE)
                ?.takeIf { it.isNotBlank() }
                ?: "12",
            stream = savedStateHandle.get<String>(KEY_ONBOARDING_DRAFT_STREAM)
                ?.takeIf { it.isNotBlank() }
                ?: "PCM",
            targetExams = restoredExams,
            targetYear = savedStateHandle.get<Int>(KEY_ONBOARDING_DRAFT_YEAR) ?: 2026,
            dailyHours = savedStateHandle.get<Float>(KEY_ONBOARDING_DRAFT_HOURS) ?: 6.5f,
            coaching = savedStateHandle.get<String>(KEY_ONBOARDING_DRAFT_COACHING).orEmpty()
        )
        val restoredValidationErrors = savedStateHandle.get<ArrayList<String>>(KEY_ONBOARDING_VALIDATION_ERRORS)
            ?.toList()
            ?: emptyList()
        val restoredInvalidated = savedStateHandle.get<Boolean>(KEY_ONBOARDING_SESSION_INVALIDATED) == true
        val restoredPersistenceError = savedStateHandle.get<String>(KEY_ONBOARDING_PERSISTENCE_ERROR)
            ?: if (restoredInvalidated) STALE_ONBOARDING_SESSION_MESSAGE else null

        _onboardingState.value = OnboardingUiState(
            sessionId = sessionId,
            capturedGeneration = null,
            awaitingGenerationRebind = !restoredInvalidated,
            draft = restoredDraft,
            isSaving = false,
            isSessionInvalidated = restoredInvalidated,
            validationErrors = restoredValidationErrors,
            persistenceError = restoredPersistenceError
        )
    }

    private fun formatOnboardingSaveRejectionMessage(rejection: MutationResult.Rejected): String =
        when (rejection) {
            is MutationResult.Rejected.ImportInProgress ->
                "Cannot save onboarding while a backup import is in progress. Your draft has been kept."
            is MutationResult.Rejected.StaleGeneration ->
                STALE_ONBOARDING_SESSION_MESSAGE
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
        val capturedGeneration = readySnapshot.generation
        viewModelScope.launch {
            try {
                val result = repository.mutateProfileAtomically(
                    expectedGeneration = capturedGeneration
                ) { latest ->
                    applyOnboarding(
                        current = latest,
                        displayName = displayName,
                        grade = grade,
                        stream = stream,
                        targetExams = targetExams,
                        targetYear = targetYear,
                        dailyHours = dailyHours,
                        coaching = coaching
                    )
                }
                when (result) {
                    is MutationResult.Success -> {
                        if (result.value is StudyRepository.ProfileMutationResult.Updated) {
                            recordMutationOutcome(result)
                            _onboardingCompletedEvent.update { it + 1L }
                        }
                    }
                    is MutationResult.Rejected -> {
                        recordMutationOutcome(result)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (isFatalJvmError(t)) throw t
            }
        }
    }

    fun ensureSettingsDraftInitialized() {
        val readySnapshot = currentReadySnapshot() ?: return
        val profile = readySnapshot.userProfile ?: return
        val current = _settingsState.value
        if (current != null) {
            syncSettingsStateWithReadySnapshot(readySnapshot)
            return
        }
        val initialDraft = settingsDraftFromProfile(profile)
        val initial = SettingsUiState(
            capturedGeneration = readySnapshot.generation,
            awaitingGenerationRebind = false,
            baselineDraft = initialDraft,
            draft = initialDraft
        )
        _settingsState.value = initial
        persistSettingsState(initial)
    }

    private fun syncSettingsStateWithReadySnapshot(snapshot: VersionedStudySnapshot) {
        val profile = snapshot.userProfile ?: return
        val current = _settingsState.value ?: return
        if (current.isSessionInvalidated) return
        if (current.awaitingGenerationRebind) {
            val rebound = current.copy(
                capturedGeneration = snapshot.generation,
                awaitingGenerationRebind = false
            )
            _settingsState.value = rebound
            return
        }
        if (
            !current.isDirty &&
            !current.isSaving &&
            !current.isResettingOnboarding &&
            !current.showDiscardConfirmation &&
            current.validationErrors.isEmpty() &&
            current.persistenceError == null &&
            current.capturedGeneration == snapshot.generation
        ) {
            val latestDraft = settingsDraftFromProfile(profile)
            if (latestDraft != current.baselineDraft || latestDraft != current.draft) {
                val synced = current.copy(
                    baselineDraft = latestDraft,
                    draft = latestDraft
                )
                _settingsState.value = synced
                persistSettingsState(synced)
            }
        }
    }

    fun updateSettingsName(displayName: String) {
        updateSettingsDraft { it.copy(displayName = displayName) }
    }

    fun updateSettingsCoaching(schoolOrCoaching: String) {
        updateSettingsDraft { it.copy(schoolOrCoaching = schoolOrCoaching) }
    }

    fun updateSettingsDailyHours(hours: Float) {
        updateSettingsDraft { it.copy(dailyHours = hours) }
    }

    private fun updateSettingsDraft(transform: (SettingsDraft) -> SettingsDraft) {
        val current = _settingsState.value ?: return
        if (current.isSaving || current.isResettingOnboarding || current.isSessionInvalidated) return
        val next = current.copy(
            draft = transform(current.draft),
            validationErrors = emptyList(),
            persistenceError = null
        )
        _settingsState.value = next
        persistSettingsState(next)
    }

    fun setSettingsDiscardConfirmationVisible(visible: Boolean) {
        val current = _settingsState.value ?: return
        if (current.showDiscardConfirmation == visible) return
        val next = current.copy(showDiscardConfirmation = visible)
        _settingsState.value = next
        persistSettingsState(next)
    }

    fun discardSettingsDraft(): Boolean {
        val current = _settingsState.value ?: return false
        if (current.isSaving || current.isResettingOnboarding) return false
        clearSettingsDraftState(cancelActiveJob = true)
        return true
    }

    fun clearSettingsSessionIfClean() {
        val current = _settingsState.value ?: return
        if (current.isDirty || current.isSaving || current.isResettingOnboarding || current.isSessionInvalidated) return
        clearSettingsDraftState(cancelActiveJob = false)
    }

    fun retrySettingsSave() {
        val current = _settingsState.value ?: return
        if (current.isSessionInvalidated) {
            restartSettingsFromLatestProfile()
            return
        }
        submitSettingsProfile()
    }

    fun restartSettingsFromLatestProfile(): Boolean {
        val current = _settingsState.value ?: return false
        if ((current.isSaving && !current.isSessionInvalidated) || current.isResettingOnboarding) return false

        val suppressed = versionedSnapshotState.value as? VersionedSnapshotState.SuppressedImportInProgress
        val activePhase = suppressed?.phase ?: repository.importPhase.value.takeIf { it != ImportPhase.IDLE }
        if (activePhase != null) {
            publishMutationRejection(MutationResult.Rejected.ImportInProgress(activePhase))
            val updated = current.copy(
                persistenceError = "Cannot reload latest profile while a backup import is in progress. Your previous draft has been kept for review."
            )
            _settingsState.value = updated
            persistSettingsState(updated)
            return false
        }

        val readySnapshot = currentReadySnapshot()
        val latestProfile = readySnapshot?.userProfile
        if (readySnapshot == null || latestProfile == null) {
            val updated = current.copy(
                persistenceError = "Latest study data is not ready yet. Your previous draft has been kept for review."
            )
            _settingsState.value = updated
            persistSettingsState(updated)
            return false
        }

        clearSettingsDraftState(cancelActiveJob = true)
        var newSessionId = UUID.randomUUID().toString()
        while (newSessionId == current.sessionId) {
            newSessionId = UUID.randomUUID().toString()
        }
        val latestDraft = settingsDraftFromProfile(latestProfile)
        val fresh = SettingsUiState(
            sessionId = newSessionId,
            active = true,
            capturedGeneration = readySnapshot.generation,
            awaitingGenerationRebind = false,
            baselineDraft = latestDraft,
            draft = latestDraft,
            isSaving = false,
            isResettingOnboarding = false,
            isSessionInvalidated = false,
            showDiscardConfirmation = false,
            validationErrors = emptyList(),
            persistenceError = null
        )
        _settingsState.value = fresh
        persistSettingsState(fresh)
        return true
    }

    fun submitSettingsProfile() {
        val state = _settingsState.value ?: return
        if (
            state.isSaving ||
            state.isResettingOnboarding ||
            saveSettingsJob?.isActive == true ||
            resetOnboardingJob?.isActive == true
        ) return
        if (state.isSessionInvalidated) {
            val next = state.copy(
                persistenceError = state.persistenceError?.takeIf { it.isNotBlank() }
                    ?: STALE_SETTINGS_SESSION_MESSAGE
            )
            _settingsState.value = next
            persistSettingsState(next)
            return
        }
        if (state.awaitingGenerationRebind) {
            val next = state.copy(
                persistenceError = "Waiting for the latest study data before saving. Your draft has been kept — please try again."
            )
            _settingsState.value = next
            persistSettingsState(next)
            return
        }
        val capturedGeneration = state.capturedGeneration
        if (capturedGeneration == null) {
            val suppressed = versionedSnapshotState.value as? VersionedSnapshotState.SuppressedImportInProgress
            val activePhase = suppressed?.phase ?: repository.importPhase.value.takeIf { it != ImportPhase.IDLE }
            if (activePhase != null) {
                publishMutationRejection(MutationResult.Rejected.ImportInProgress(activePhase))
            }
            val next = state.copy(
                persistenceError = if (activePhase != null) {
                    formatSettingsSaveRejectionMessage(MutationResult.Rejected.ImportInProgress(activePhase))
                } else {
                    "Study data is not ready yet. Your draft has been kept."
                }
            )
            _settingsState.value = next
            persistSettingsState(next)
            return
        }

        val validationErrors = validateSettingsDraft(state.draft)
        if (validationErrors.isNotEmpty()) {
            val next = state.copy(
                validationErrors = validationErrors,
                persistenceError = null
            )
            _settingsState.value = next
            persistSettingsState(next)
            return
        }

        val draft = state.draft
        val activeSessionId = state.sessionId
        _settingsState.value = state.copy(
            isSaving = true,
            validationErrors = emptyList(),
            persistenceError = null
        )

        saveSettingsJob = viewModelScope.launch {
            val thisJob = currentCoroutineContext()[Job]
            try {
                val result = repository.mutateProfileAtomically(
                    expectedGeneration = capturedGeneration
                ) { latest ->
                    applyProfileSettings(
                        current = latest,
                        displayName = draft.displayName,
                        schoolOrCoaching = draft.schoolOrCoaching,
                        dailyHours = draft.dailyHours
                    )
                }
                when (result) {
                    is MutationResult.Success -> {
                        val current = _settingsState.value
                        if (current?.sessionId == activeSessionId) {
                            when (val outcome = result.value) {
                                is StudyRepository.ProfileMutationResult.Updated -> {
                                    recordMutationOutcome(result)
                                    val persistedDraft = settingsDraftFromProfile(outcome.profile)
                                    val updated = current.copy(
                                        baselineDraft = persistedDraft,
                                        draft = persistedDraft,
                                        isSaving = false,
                                        showDiscardConfirmation = false,
                                        validationErrors = emptyList(),
                                        persistenceError = null
                                    )
                                    _settingsState.value = updated
                                    persistSettingsState(updated)
                                    _settingsSavedEvent.update { it + 1L }
                                }
                                StudyRepository.ProfileMutationResult.ProfileNotFound -> {
                                    val updated = current.copy(
                                        isSaving = false,
                                        persistenceError = "Your profile could not be found. Your draft has been kept — please try again."
                                    )
                                    _settingsState.value = updated
                                    persistSettingsState(updated)
                                }
                            }
                        }
                    }
                    is MutationResult.Rejected -> {
                        val current = _settingsState.value
                        if (current?.sessionId == activeSessionId) {
                            recordMutationOutcome(result)
                            val isStale = result is MutationResult.Rejected.StaleGeneration
                            val updated = current.copy(
                                isSaving = false,
                                isSessionInvalidated = current.isSessionInvalidated || isStale,
                                awaitingGenerationRebind = if (isStale) false else current.awaitingGenerationRebind,
                                validationErrors = if (isStale) emptyList() else current.validationErrors,
                                showDiscardConfirmation = if (isStale) false else current.showDiscardConfirmation,
                                persistenceError = formatSettingsSaveRejectionMessage(result)
                            )
                            _settingsState.value = updated
                            persistSettingsState(updated)
                        }
                    }
                }
            } catch (ce: CancellationException) {
                val current = _settingsState.value
                if (current?.sessionId == activeSessionId) {
                    _settingsState.value = current.copy(isSaving = false)
                }
                throw ce
            } catch (t: Throwable) {
                if (isFatalJvmError(t)) throw t
                val current = _settingsState.value
                if (current?.sessionId == activeSessionId) {
                    val detail = t.message?.trim()?.takeIf { it.isNotEmpty() }
                    val updated = current.copy(
                        isSaving = false,
                        persistenceError = if (detail != null) {
                            "Could not save profile: $detail"
                        } else {
                            "Could not save profile. Your draft has been kept."
                        }
                    )
                    _settingsState.value = updated
                    persistSettingsState(updated)
                }
            } finally {
                if (saveSettingsJob === thisJob) {
                    saveSettingsJob = null
                }
                val current = _settingsState.value
                if (current?.sessionId == activeSessionId && current.isSaving) {
                    _settingsState.value = current.copy(isSaving = false)
                }
            }
        }
    }

    fun requestResetOnboardingFromSettings(): Boolean {
        val state = _settingsState.value
        if (
            state?.isSaving == true ||
            state?.isResettingOnboarding == true ||
            saveSettingsJob?.isActive == true ||
            resetOnboardingJob?.isActive == true
        ) return false

        if (state != null) {
            if (state.isSessionInvalidated) {
                val next = state.copy(
                    showDiscardConfirmation = false,
                    persistenceError = state.persistenceError?.takeIf { it.isNotBlank() }
                        ?: STALE_SETTINGS_SESSION_MESSAGE
                )
                _settingsState.value = next
                persistSettingsState(next)
                return false
            }
            if (state.awaitingGenerationRebind) {
                val next = state.copy(
                    showDiscardConfirmation = false,
                    persistenceError = "Waiting for the latest study data before resetting onboarding. Your draft has been kept."
                )
                _settingsState.value = next
                persistSettingsState(next)
                return false
            }
        }

        val suppressed = versionedSnapshotState.value as? VersionedSnapshotState.SuppressedImportInProgress
        val activePhase = suppressed?.phase ?: repository.importPhase.value.takeIf { it != ImportPhase.IDLE }
        if (activePhase != null) {
            publishMutationRejection(MutationResult.Rejected.ImportInProgress(activePhase))
            if (state != null) {
                val next = state.copy(
                    showDiscardConfirmation = false,
                    persistenceError = "Cannot reset onboarding while a backup import is in progress. Your draft has been kept."
                )
                _settingsState.value = next
                persistSettingsState(next)
            }
            return false
        }

        val readySnapshot = currentReadySnapshot()
        val expectedGeneration = state?.capturedGeneration ?: readySnapshot?.generation
        if (expectedGeneration == null) {
            if (state != null) {
                val next = state.copy(
                    showDiscardConfirmation = false,
                    persistenceError = "Study data is not ready yet. Your draft has been kept."
                )
                _settingsState.value = next
                persistSettingsState(next)
            }
            return false
        }

        val activeSessionId = state?.sessionId
        if (state != null) {
            _settingsState.value = state.copy(
                isResettingOnboarding = true,
                showDiscardConfirmation = false,
                persistenceError = null
            )
        }

        resetOnboardingJob = viewModelScope.launch {
            val thisJob = currentCoroutineContext()[Job]
            try {
                val result = repository.mutateProfileAtomically(
                    expectedGeneration = expectedGeneration
                ) { latest ->
                    applyResetOnboarding(latest)
                }
                when (result) {
                    is MutationResult.Success -> {
                        val current = _settingsState.value
                        when (result.value) {
                            is StudyRepository.ProfileMutationResult.Updated -> {
                                recordMutationOutcome(result)
                                if (activeSessionId != null && current?.sessionId == activeSessionId) {
                                    clearSettingsDraftState(cancelActiveJob = false)
                                }
                            }
                            StudyRepository.ProfileMutationResult.ProfileNotFound -> {
                                if (activeSessionId != null && current != null && current.sessionId == activeSessionId) {
                                    val updated = current.copy(
                                        isResettingOnboarding = false,
                                        persistenceError = "Your profile could not be found. Could not reset onboarding."
                                    )
                                    _settingsState.value = updated
                                    persistSettingsState(updated)
                                }
                            }
                        }
                    }
                    is MutationResult.Rejected -> {
                        recordMutationOutcome(result)
                        val current = _settingsState.value
                        if (activeSessionId != null && current != null && current.sessionId == activeSessionId) {
                            val isStale = result is MutationResult.Rejected.StaleGeneration
                            val updated = current.copy(
                                isResettingOnboarding = false,
                                isSessionInvalidated = current.isSessionInvalidated || isStale,
                                awaitingGenerationRebind = if (isStale) false else current.awaitingGenerationRebind,
                                validationErrors = if (isStale) emptyList() else current.validationErrors,
                                persistenceError = if (isStale) {
                                    STALE_SETTINGS_SESSION_MESSAGE
                                } else {
                                    "Cannot reset onboarding while a backup import is in progress. Your draft has been kept."
                                }
                            )
                            _settingsState.value = updated
                            persistSettingsState(updated)
                        }
                    }
                }
            } catch (ce: CancellationException) {
                val current = _settingsState.value
                if (activeSessionId != null && current != null && current.sessionId == activeSessionId) {
                    _settingsState.value = current.copy(isResettingOnboarding = false)
                }
                throw ce
            } catch (t: Throwable) {
                if (isFatalJvmError(t)) throw t
                val current = _settingsState.value
                if (activeSessionId != null && current != null && current.sessionId == activeSessionId) {
                    val detail = t.message?.trim()?.takeIf { it.isNotEmpty() }
                    val updated = current.copy(
                        isResettingOnboarding = false,
                        persistenceError = if (detail != null) {
                            "Could not reset onboarding: $detail"
                        } else {
                            "Could not reset onboarding. Your draft has been kept."
                        }
                    )
                    _settingsState.value = updated
                    persistSettingsState(updated)
                }
            } finally {
                if (resetOnboardingJob === thisJob) {
                    resetOnboardingJob = null
                }
                val current = _settingsState.value
                if (activeSessionId != null && current != null && current.sessionId == activeSessionId && current.isResettingOnboarding) {
                    _settingsState.value = current.copy(isResettingOnboarding = false)
                }
            }
        }
        return true
    }

    private fun clearSettingsDraftState(cancelActiveJob: Boolean = true) {
        if (cancelActiveJob) {
            saveSettingsJob?.cancel()
            saveSettingsJob = null
            resetOnboardingJob?.cancel()
            resetOnboardingJob = null
        }
        _settingsState.value = null
        removeSettingsSavedState()
    }

    private fun persistSettingsState(state: SettingsUiState) {
        savedStateHandle[KEY_SETTINGS_DRAFT_ACTIVE] = true
        savedStateHandle[KEY_SETTINGS_SESSION_ID] = state.sessionId
        savedStateHandle[KEY_SETTINGS_DRAFT_NAME] = state.draft.displayName
        savedStateHandle[KEY_SETTINGS_DRAFT_COACHING] = state.draft.schoolOrCoaching
        savedStateHandle[KEY_SETTINGS_DRAFT_HOURS] = state.draft.dailyHours
        savedStateHandle[KEY_SETTINGS_BASE_NAME] = state.baselineDraft.displayName
        savedStateHandle[KEY_SETTINGS_BASE_COACHING] = state.baselineDraft.schoolOrCoaching
        savedStateHandle[KEY_SETTINGS_BASE_HOURS] = state.baselineDraft.dailyHours
        savedStateHandle[KEY_SETTINGS_SHOW_DISCARD_CONFIRMATION] = state.showDiscardConfirmation
        if (state.isSessionInvalidated) {
            savedStateHandle[KEY_SETTINGS_SESSION_INVALIDATED] = true
        } else {
            savedStateHandle.remove<Boolean>(KEY_SETTINGS_SESSION_INVALIDATED)
        }
        if (state.validationErrors.isEmpty()) {
            savedStateHandle.remove<ArrayList<String>>(KEY_SETTINGS_VALIDATION_ERRORS)
        } else {
            savedStateHandle[KEY_SETTINGS_VALIDATION_ERRORS] = ArrayList(state.validationErrors)
        }
        val persistenceErr = state.persistenceError
        if (persistenceErr == null) {
            savedStateHandle.remove<String>(KEY_SETTINGS_PERSISTENCE_ERROR)
        } else {
            savedStateHandle[KEY_SETTINGS_PERSISTENCE_ERROR] = persistenceErr
        }
    }

    private fun removeSettingsSavedState() {
        SETTINGS_SAVED_STATE_KEYS.forEach { key ->
            savedStateHandle.remove<Any>(key)
        }
    }

    private fun restoreSettingsFromSavedState() {
        if (savedStateHandle.get<Boolean>(KEY_SETTINGS_DRAFT_ACTIVE) != true) return
        val sessionId = savedStateHandle.get<String>(KEY_SETTINGS_SESSION_ID)
            ?.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString()
        val restoredDraft = SettingsDraft(
            displayName = savedStateHandle.get<String>(KEY_SETTINGS_DRAFT_NAME).orEmpty(),
            schoolOrCoaching = savedStateHandle.get<String>(KEY_SETTINGS_DRAFT_COACHING).orEmpty(),
            dailyHours = savedStateHandle.get<Float>(KEY_SETTINGS_DRAFT_HOURS) ?: 6.5f
        )
        val restoredBaseline = SettingsDraft(
            displayName = savedStateHandle.get<String>(KEY_SETTINGS_BASE_NAME).orEmpty(),
            schoolOrCoaching = savedStateHandle.get<String>(KEY_SETTINGS_BASE_COACHING).orEmpty(),
            dailyHours = savedStateHandle.get<Float>(KEY_SETTINGS_BASE_HOURS) ?: 6.5f
        )
        val restoredInvalidated = savedStateHandle.get<Boolean>(KEY_SETTINGS_SESSION_INVALIDATED) == true
        val restoredShowDiscard = savedStateHandle.get<Boolean>(KEY_SETTINGS_SHOW_DISCARD_CONFIRMATION) == true
        val restoredValidationErrors = savedStateHandle.get<ArrayList<String>>(KEY_SETTINGS_VALIDATION_ERRORS)
            ?.toList()
            ?: emptyList()
        val restoredPersistenceError = savedStateHandle.get<String>(KEY_SETTINGS_PERSISTENCE_ERROR)
            ?: if (restoredInvalidated) STALE_SETTINGS_SESSION_MESSAGE else null

        _settingsState.value = SettingsUiState(
            sessionId = sessionId,
            active = true,
            capturedGeneration = null,
            awaitingGenerationRebind = !restoredInvalidated,
            baselineDraft = restoredBaseline,
            draft = restoredDraft,
            isSaving = false,
            isResettingOnboarding = false,
            isSessionInvalidated = restoredInvalidated,
            showDiscardConfirmation = restoredShowDiscard,
            validationErrors = restoredValidationErrors,
            persistenceError = restoredPersistenceError
        )
    }

    private fun formatSettingsSaveRejectionMessage(rejection: MutationResult.Rejected): String =
        when (rejection) {
            is MutationResult.Rejected.ImportInProgress ->
                "Cannot save profile settings while a backup import is in progress. Your draft has been kept."
            is MutationResult.Rejected.StaleGeneration ->
                STALE_SETTINGS_SESSION_MESSAGE
        }

    fun updateProfileSettings(
        displayName: String,
        schoolOrCoaching: String,
        dailyHours: Float,
        expectedGeneration: Long
    ) {
        val readySnapshot = requireReadySnapshotForExpectedGeneration(expectedGeneration) ?: return
        val initialSession = _settingsState.value
        if (
            initialSession?.isSaving == true ||
            initialSession?.isResettingOnboarding == true ||
            saveSettingsJob?.isActive == true ||
            resetOnboardingJob?.isActive == true
        ) return
        if (initialSession?.isSessionInvalidated == true) {
            val next = initialSession.copy(
                persistenceError = initialSession.persistenceError?.takeIf { it.isNotBlank() }
                    ?: STALE_SETTINGS_SESSION_MESSAGE
            )
            _settingsState.value = next
            persistSettingsState(next)
            return
        }
        val capturedGeneration = readySnapshot.generation
        val activeSessionId = initialSession?.sessionId
        if (initialSession != null) {
            _settingsState.value = initialSession.copy(
                isSaving = true,
                validationErrors = emptyList(),
                persistenceError = null
            )
        }
        saveSettingsJob = viewModelScope.launch {
            val thisJob = currentCoroutineContext()[Job]
            try {
                val result = repository.mutateProfileAtomically(
                    expectedGeneration = capturedGeneration
                ) { latest ->
                    applyProfileSettings(
                        current = latest,
                        displayName = displayName,
                        schoolOrCoaching = schoolOrCoaching,
                        dailyHours = dailyHours
                    )
                }
                when (result) {
                    is MutationResult.Success -> {
                        val current = _settingsState.value
                        when (val outcome = result.value) {
                            is StudyRepository.ProfileMutationResult.Updated -> {
                                recordMutationOutcome(result)
                                if (activeSessionId == null) {
                                    if (current == null) {
                                        _settingsSavedEvent.update { it + 1L }
                                    }
                                } else if (current?.sessionId == activeSessionId) {
                                    val persisted = settingsDraftFromProfile(outcome.profile)
                                    val updated = current.copy(
                                        baselineDraft = persisted,
                                        draft = persisted,
                                        isSaving = false,
                                        showDiscardConfirmation = false,
                                        validationErrors = emptyList(),
                                        persistenceError = null
                                    )
                                    _settingsState.value = updated
                                    persistSettingsState(updated)
                                    _settingsSavedEvent.update { it + 1L }
                                }
                            }
                            StudyRepository.ProfileMutationResult.ProfileNotFound -> {
                                if (activeSessionId != null && current?.sessionId == activeSessionId) {
                                    val updated = current.copy(
                                        isSaving = false,
                                        persistenceError = "Your profile could not be found. Your draft has been kept — please try again."
                                    )
                                    _settingsState.value = updated
                                    persistSettingsState(updated)
                                }
                            }
                        }
                    }
                    is MutationResult.Rejected -> {
                        recordMutationOutcome(result)
                        val current = _settingsState.value
                        if (activeSessionId != null && current?.sessionId == activeSessionId) {
                            val isStale = result is MutationResult.Rejected.StaleGeneration
                            val updated = current.copy(
                                isSaving = false,
                                isSessionInvalidated = current.isSessionInvalidated || isStale,
                                awaitingGenerationRebind = if (isStale) false else current.awaitingGenerationRebind,
                                validationErrors = if (isStale) emptyList() else current.validationErrors,
                                showDiscardConfirmation = if (isStale) false else current.showDiscardConfirmation,
                                persistenceError = formatSettingsSaveRejectionMessage(result)
                            )
                            _settingsState.value = updated
                            persistSettingsState(updated)
                        }
                    }
                }
            } catch (ce: CancellationException) {
                val current = _settingsState.value
                if (activeSessionId != null && current?.sessionId == activeSessionId) {
                    _settingsState.value = current.copy(isSaving = false)
                }
                throw ce
            } catch (t: Throwable) {
                if (isFatalJvmError(t)) throw t
                val current = _settingsState.value
                if (activeSessionId != null && current?.sessionId == activeSessionId) {
                    val detail = t.message?.trim()?.takeIf { it.isNotEmpty() }
                    val updated = current.copy(
                        isSaving = false,
                        persistenceError = if (detail != null) {
                            "Could not save profile: $detail"
                        } else {
                            "Could not save profile. Your draft has been kept."
                        }
                    )
                    _settingsState.value = updated
                    persistSettingsState(updated)
                }
            } finally {
                if (saveSettingsJob === thisJob) {
                    saveSettingsJob = null
                }
                val current = _settingsState.value
                if (activeSessionId != null && current?.sessionId == activeSessionId && current.isSaving) {
                    _settingsState.value = current.copy(isSaving = false)
                }
            }
        }
    }

    fun resetOnboarding(expectedGeneration: Long) {
        val readySnapshot = requireReadySnapshotForExpectedGeneration(expectedGeneration) ?: return
        val initialSession = _settingsState.value
        if (
            initialSession?.isSaving == true ||
            initialSession?.isResettingOnboarding == true ||
            saveSettingsJob?.isActive == true ||
            resetOnboardingJob?.isActive == true
        ) return
        if (initialSession?.isSessionInvalidated == true) {
            val next = initialSession.copy(
                showDiscardConfirmation = false,
                persistenceError = initialSession.persistenceError?.takeIf { it.isNotBlank() }
                    ?: STALE_SETTINGS_SESSION_MESSAGE
            )
            _settingsState.value = next
            persistSettingsState(next)
            return
        }
        val capturedGeneration = readySnapshot.generation
        val activeSessionId = initialSession?.sessionId
        if (initialSession != null) {
            _settingsState.value = initialSession.copy(
                isResettingOnboarding = true,
                showDiscardConfirmation = false,
                persistenceError = null
            )
        }
        resetOnboardingJob = viewModelScope.launch {
            val thisJob = currentCoroutineContext()[Job]
            try {
                val result = repository.mutateProfileAtomically(
                    expectedGeneration = capturedGeneration
                ) { latest ->
                    applyResetOnboarding(latest)
                }
                when (result) {
                    is MutationResult.Success -> {
                        val current = _settingsState.value
                        when (result.value) {
                            is StudyRepository.ProfileMutationResult.Updated -> {
                                recordMutationOutcome(result)
                                if (activeSessionId != null && current?.sessionId == activeSessionId) {
                                    clearSettingsDraftState(cancelActiveJob = false)
                                }
                            }
                            StudyRepository.ProfileMutationResult.ProfileNotFound -> {
                                if (activeSessionId != null && current != null && current.sessionId == activeSessionId) {
                                    val updated = current.copy(
                                        isResettingOnboarding = false,
                                        persistenceError = "Your profile could not be found. Could not reset onboarding."
                                    )
                                    _settingsState.value = updated
                                    persistSettingsState(updated)
                                }
                            }
                        }
                    }
                    is MutationResult.Rejected -> {
                        recordMutationOutcome(result)
                        val current = _settingsState.value
                        if (activeSessionId != null && current != null && current.sessionId == activeSessionId) {
                            val isStale = result is MutationResult.Rejected.StaleGeneration
                            val updated = current.copy(
                                isResettingOnboarding = false,
                                isSessionInvalidated = current.isSessionInvalidated || isStale,
                                awaitingGenerationRebind = if (isStale) false else current.awaitingGenerationRebind,
                                validationErrors = if (isStale) emptyList() else current.validationErrors,
                                persistenceError = if (isStale) {
                                    STALE_SETTINGS_SESSION_MESSAGE
                                } else {
                                    "Cannot reset onboarding while a backup import is in progress. Your draft has been kept."
                                }
                            )
                            _settingsState.value = updated
                            persistSettingsState(updated)
                        }
                    }
                }
            } catch (ce: CancellationException) {
                val current = _settingsState.value
                if (activeSessionId != null && current != null && current.sessionId == activeSessionId) {
                    _settingsState.value = current.copy(isResettingOnboarding = false)
                }
                throw ce
            } catch (t: Throwable) {
                if (isFatalJvmError(t)) throw t
                val current = _settingsState.value
                if (activeSessionId != null && current != null && current.sessionId == activeSessionId) {
                    val detail = t.message?.trim()?.takeIf { it.isNotEmpty() }
                    val updated = current.copy(
                        isResettingOnboarding = false,
                        persistenceError = if (detail != null) {
                            "Could not reset onboarding: $detail"
                        } else {
                            "Could not reset onboarding. Your draft has been kept."
                        }
                    )
                    _settingsState.value = updated
                    persistSettingsState(updated)
                }
            } finally {
                if (resetOnboardingJob === thisJob) {
                    resetOnboardingJob = null
                }
                val current = _settingsState.value
                if (activeSessionId != null && current != null && current.sessionId == activeSessionId && current.isResettingOnboarding) {
                    _settingsState.value = current.copy(isResettingOnboarding = false)
                }
            }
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

    private fun enqueueTaskMutation(
        expectedGeneration: Long,
        errorMessage: String,
        action: suspend (capturedGeneration: Long) -> MutationResult<Boolean>,
        onSucceeded: ((Boolean) -> Unit)? = null
    ) {
        val readySnapshot = requireReadySnapshotForExpectedGeneration(expectedGeneration) ?: return
        val capturedGeneration = readySnapshot.generation
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            taskMutationMutex.withLock {
                try {
                    val result = action(capturedGeneration)
                    recordMutationOutcome(result)
                    if (result is MutationResult.Success) {
                        onSucceeded?.invoke(result.value)
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    if (isFatalJvmError(t)) throw t
                    try {
                        android.util.Log.w("StudyViewModel", "Task mutation failed", t)
                    } catch (_: RuntimeException) {
                        // Safe fallback when android.util.Log is unmocked in JVM tests
                    }
                    publishTaskUpdateError(errorMessage)
                }
            }
        }
    }

    fun toggleTask(taskId: Long, expectedGeneration: Long) {
        enqueueTaskMutation(
            expectedGeneration = expectedGeneration,
            errorMessage = "Couldn't update task status. Please try again.",
            action = { capturedGeneration ->
                repository.toggleTaskCompletion(taskId, expectedGeneration = capturedGeneration)
            }
        )
    }

    fun deleteTask(taskId: Long, expectedGeneration: Long) {
        enqueueTaskMutation(
            expectedGeneration = expectedGeneration,
            errorMessage = "Couldn't delete task. Please try again.",
            action = { capturedGeneration ->
                repository.deleteTask(taskId, expectedGeneration = capturedGeneration)
            },
            onSucceeded = { _ ->
                // Detach only after DB transaction succeeds (or confirms task is already absent)
                // and only if Pomodoro still references this exact task ID.
                synchronized(pomodoroImportLock) {
                    val activeTask = _activePomodoroTask.value
                    val fingerprint = savedPomodoroTaskFingerprint
                    if ((activeTask != null && activeTask.id == taskId) ||
                        (fingerprint != null && fingerprint.id == taskId)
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
            }
        )
    }

    fun setBacklogDailyBufferHours(hours: Float) {
        val clamped = hours.coerceIn(0f, 4f)
        val snapped = (clamped * 2f).roundToInt() / 2f
        _backlogDailyBufferHours.value = snapped
    }

    fun openAddBacklogDialog(expectedGeneration: Long) {
        val readySnapshot = requireReadySnapshotForExpectedGeneration(expectedGeneration) ?: return
        val defaultSubjectId = readySnapshot.subjects.firstOrNull()?.id ?: "physics"
        val initialDraft = BacklogDraft(subjectId = defaultSubjectId)
        val state = BacklogDialogState(
            capturedGeneration = readySnapshot.generation,
            draft = initialDraft,
            baselineDraft = initialDraft
        )
        saveBacklogJob?.cancel()
        saveBacklogJob = null
        _backlogDialogState.value = state
        persistBacklogDialogState(state)
    }

    fun updateBacklogDraftSubject(subjectId: String) {
        updateBacklogDraft(clearValidation = true) { it.copy(subjectId = subjectId) }
    }

    fun updateBacklogDraftChapter(chapter: String) {
        updateBacklogDraft(clearValidation = true) { it.copy(chapter = chapter) }
    }

    fun updateBacklogDraftTopic(topic: String) {
        updateBacklogDraft(clearValidation = true) { it.copy(topic = topic) }
    }

    fun updateBacklogDraftUrgency(urgency: String) {
        updateBacklogDraft(clearValidation = true) { it.copy(urgency = urgency) }
    }

    fun updateBacklogDraftDifficulty(difficulty: String) {
        updateBacklogDraft(clearValidation = true) { it.copy(difficulty = difficulty) }
    }

    fun updateBacklogDraftEstimatedHours(hours: Float) {
        val snapped = ((hours.coerceIn(0.5f, 12.0f) * 2f).roundToInt() / 2f)
        updateBacklogDraft(clearValidation = true) { it.copy(estimatedHours = snapped) }
    }

    fun updateBacklogDraftReason(reason: String) {
        updateBacklogDraft(clearValidation = true) { it.copy(reason = reason) }
    }

    private fun updateBacklogDraft(
        clearValidation: Boolean = false,
        transform: (BacklogDraft) -> BacklogDraft
    ) {
        val current = _backlogDialogState.value ?: return
        if (current.isSaving) return
        val next = current.copy(
            draft = transform(current.draft),
            validationErrors = if (clearValidation) emptyList() else current.validationErrors,
            persistenceError = null
        )
        _backlogDialogState.value = next
        persistBacklogDialogState(next)
    }

    fun requestDismissBacklogDialog() {
        val current = _backlogDialogState.value ?: return
        if (current.isSaving) return
        if (current.isDirty) {
            val next = current.copy(showDiscardConfirmation = true)
            _backlogDialogState.value = next
            persistBacklogDialogState(next)
        } else {
            clearBacklogDialogState()
        }
    }

    fun cancelDiscardBacklogDialog() {
        val current = _backlogDialogState.value ?: return
        if (!current.showDiscardConfirmation) return
        val next = current.copy(showDiscardConfirmation = false)
        _backlogDialogState.value = next
        persistBacklogDialogState(next)
    }

    fun confirmDiscardBacklogDialog() {
        val current = _backlogDialogState.value ?: return
        if (current.isSaving) return
        clearBacklogDialogState()
    }

    fun submitBacklogDialog() {
        val dialogState = _backlogDialogState.value ?: return
        if (dialogState.isSaving || saveBacklogJob?.isActive == true) return
        val draft = dialogState.draft
        val availableSubjects = _lastValidSnapshot.value?.subjects.orEmpty()
        val missingSelectedSubject = availableSubjects.isNotEmpty() &&
            availableSubjects.none { it.id == draft.subjectId }
        val validation = BacklogRecoveryManager.validateBacklogInput(
            subjectId = draft.subjectId,
            chapterName = draft.chapter,
            topicTitle = draft.topic,
            urgency = draft.urgency,
            difficulty = draft.difficulty,
            estimatedHours = draft.estimatedHours,
            createdReason = draft.reason
        )
        when (validation) {
            is BacklogValidationResult.Valid -> {
                if (missingSelectedSubject) {
                    val next = dialogState.copy(
                        validationErrors = listOf("Selected subject is no longer available. Please select a subject."),
                        persistenceError = null
                    )
                    _backlogDialogState.value = next
                    persistBacklogDialogState(next)
                    return
                }
                saveBacklogFromDialog(validation)
            }
            is BacklogValidationResult.Invalid -> {
                val errors = if (missingSelectedSubject) {
                    validation.errors + "Selected subject is no longer available. Please select a subject."
                } else {
                    validation.errors
                }
                val next = dialogState.copy(
                    validationErrors = errors,
                    persistenceError = null
                )
                _backlogDialogState.value = next
                persistBacklogDialogState(next)
            }
        }
    }

    fun saveBacklogFromDialog(valid: BacklogValidationResult.Valid) {
        val dialogState = _backlogDialogState.value ?: return
        if (dialogState.isSaving || saveBacklogJob?.isActive == true) return
        if (dialogState.awaitingGenerationRebind) {
            val next = dialogState.copy(
                persistenceError = "Waiting for the latest study data before saving. Please try again."
            )
            _backlogDialogState.value = next
            persistBacklogDialogState(next)
            return
        }
        val capturedGeneration = dialogState.capturedGeneration
        if (capturedGeneration == null) {
            val suppressed = versionedSnapshotState.value as? VersionedSnapshotState.SuppressedImportInProgress
            val activePhase = suppressed?.phase ?: repository.importPhase.value.takeIf { it != ImportPhase.IDLE }
            if (activePhase != null) {
                publishMutationRejection(MutationResult.Rejected.ImportInProgress(activePhase))
            }
            val next = dialogState.copy(
                persistenceError = if (activePhase != null) {
                    formatBacklogSaveRejectionMessage(MutationResult.Rejected.ImportInProgress(activePhase))
                } else {
                    "Study data is not ready yet. Your draft has been kept."
                }
            )
            _backlogDialogState.value = next
            persistBacklogDialogState(next)
            return
        }

        val activeSessionId = dialogState.sessionId
        _backlogDialogState.value = dialogState.copy(
            isSaving = true,
            validationErrors = emptyList(),
            persistenceError = null,
            showDiscardConfirmation = false
        )

        val launchedJob = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            val thisJob = currentCoroutineContext()[Job]
            try {
                val item = BacklogRecoveryManager.buildBacklogEntity(valid)
                val result = backlogMutationMutex.withLock {
                    repository.addBacklog(item, expectedGeneration = capturedGeneration)
                }
                when (result) {
                    is MutationResult.Success -> {
                        if (_backlogDialogState.value?.sessionId == activeSessionId) {
                            _backlogCommitResult.value = null
                            recordMutationOutcome(result)
                            clearBacklogDialogState(cancelActiveJob = false)
                        }
                    }
                    is MutationResult.Rejected -> {
                        val current = _backlogDialogState.value
                        if (current?.sessionId == activeSessionId) {
                            recordMutationOutcome(result)
                            val updated = current.copy(
                                isSaving = false,
                                persistenceError = formatBacklogSaveRejectionMessage(result)
                            )
                            _backlogDialogState.value = updated
                            persistBacklogDialogState(updated)
                        }
                    }
                }
            } catch (ce: CancellationException) {
                val current = _backlogDialogState.value
                if (current?.sessionId == activeSessionId) {
                    _backlogDialogState.value = current.copy(isSaving = false)
                }
                throw ce
            } catch (t: Throwable) {
                if (isFatalJvmError(t)) throw t
                val current = _backlogDialogState.value
                if (current?.sessionId == activeSessionId) {
                    val detail = t.message?.trim()?.takeIf { it.isNotEmpty() }
                    val updated = current.copy(
                        isSaving = false,
                        persistenceError = if (detail != null) {
                            "Could not save backlog: $detail"
                        } else {
                            "Could not save backlog. Your draft has been kept."
                        }
                    )
                    _backlogDialogState.value = updated
                    persistBacklogDialogState(updated)
                }
            } finally {
                if (saveBacklogJob === thisJob) {
                    saveBacklogJob = null
                }
                val current = _backlogDialogState.value
                if (current?.sessionId == activeSessionId && current.isSaving) {
                    _backlogDialogState.value = current.copy(isSaving = false)
                }
            }
        }
        saveBacklogJob = launchedJob.takeIf { it.isActive }
    }

    private fun clearBacklogDialogState(cancelActiveJob: Boolean = true) {
        if (cancelActiveJob) {
            saveBacklogJob?.cancel()
            saveBacklogJob = null
        }
        _backlogDialogState.value = null
        removeBacklogDialogSavedState()
    }

    private fun persistBacklogDialogState(state: BacklogDialogState) {
        savedStateHandle[KEY_BACKLOG_DIALOG_OPEN] = true
        savedStateHandle[KEY_BACKLOG_DIALOG_SESSION_ID] = state.sessionId
        savedStateHandle[KEY_BACKLOG_DIALOG_MODE] = state.mode
        savedStateHandle[KEY_BACKLOG_DRAFT_SUBJECT_ID] = state.draft.subjectId
        savedStateHandle[KEY_BACKLOG_DRAFT_CHAPTER] = state.draft.chapter
        savedStateHandle[KEY_BACKLOG_DRAFT_TOPIC] = state.draft.topic
        savedStateHandle[KEY_BACKLOG_DRAFT_URGENCY] = state.draft.urgency
        savedStateHandle[KEY_BACKLOG_DRAFT_DIFFICULTY] = state.draft.difficulty
        savedStateHandle[KEY_BACKLOG_DRAFT_HOURS] = state.draft.estimatedHours
        savedStateHandle[KEY_BACKLOG_DRAFT_REASON] = state.draft.reason
        savedStateHandle[KEY_BACKLOG_BASE_SUBJECT_ID] = state.baselineDraft.subjectId
        savedStateHandle[KEY_BACKLOG_BASE_CHAPTER] = state.baselineDraft.chapter
        savedStateHandle[KEY_BACKLOG_BASE_TOPIC] = state.baselineDraft.topic
        savedStateHandle[KEY_BACKLOG_BASE_URGENCY] = state.baselineDraft.urgency
        savedStateHandle[KEY_BACKLOG_BASE_DIFFICULTY] = state.baselineDraft.difficulty
        savedStateHandle[KEY_BACKLOG_BASE_HOURS] = state.baselineDraft.estimatedHours
        savedStateHandle[KEY_BACKLOG_BASE_REASON] = state.baselineDraft.reason
        savedStateHandle[KEY_BACKLOG_SHOW_DISCARD_CONFIRMATION] =
            if (state.isSaving) false else state.showDiscardConfirmation
        if (state.validationErrors.isEmpty()) {
            savedStateHandle.remove<ArrayList<String>>(KEY_BACKLOG_VALIDATION_ERRORS)
        } else {
            savedStateHandle[KEY_BACKLOG_VALIDATION_ERRORS] = ArrayList(state.validationErrors)
        }
        val persistenceErr = state.persistenceError
        if (persistenceErr == null) {
            savedStateHandle.remove<String>(KEY_BACKLOG_PERSISTENCE_ERROR)
        } else {
            savedStateHandle[KEY_BACKLOG_PERSISTENCE_ERROR] = persistenceErr
        }
    }

    private fun removeBacklogDialogSavedState() {
        BACKLOG_DIALOG_SAVED_STATE_KEYS.forEach { key ->
            savedStateHandle.remove<Any>(key)
        }
    }

    private fun restoreBacklogDialogFromSavedState() {
        if (savedStateHandle.get<Boolean>(KEY_BACKLOG_DIALOG_OPEN) != true) return
        val sessionId = savedStateHandle.get<String>(KEY_BACKLOG_DIALOG_SESSION_ID)
            ?.takeIf { it.isNotBlank() }
            ?: UUID.randomUUID().toString()
        val mode = savedStateHandle.get<String>(KEY_BACKLOG_DIALOG_MODE)
            ?.takeIf { it.isNotBlank() }
            ?: BacklogDialogState.MODE_CREATE
        val restoredDraft = BacklogDraft(
            subjectId = savedStateHandle.get<String>(KEY_BACKLOG_DRAFT_SUBJECT_ID)
                ?.takeIf { it.isNotBlank() }
                ?: "physics",
            chapter = savedStateHandle.get<String>(KEY_BACKLOG_DRAFT_CHAPTER).orEmpty(),
            topic = savedStateHandle.get<String>(KEY_BACKLOG_DRAFT_TOPIC).orEmpty(),
            urgency = savedStateHandle.get<String>(KEY_BACKLOG_DRAFT_URGENCY)
                ?.takeIf { it.isNotBlank() }
                ?: "MODERATE",
            difficulty = savedStateHandle.get<String>(KEY_BACKLOG_DRAFT_DIFFICULTY)
                ?.takeIf { it.isNotBlank() }
                ?: "MODERATE",
            estimatedHours = savedStateHandle.get<Float>(KEY_BACKLOG_DRAFT_HOURS) ?: 3.0f,
            reason = savedStateHandle.get<String>(KEY_BACKLOG_DRAFT_REASON)
                ?.takeIf { it.isNotBlank() }
                ?: "MISSED_DEADLINE"
        )
        val restoredBaseline = BacklogDraft(
            subjectId = savedStateHandle.get<String>(KEY_BACKLOG_BASE_SUBJECT_ID)
                ?.takeIf { it.isNotBlank() }
                ?: restoredDraft.subjectId,
            chapter = savedStateHandle.get<String>(KEY_BACKLOG_BASE_CHAPTER) ?: restoredDraft.chapter,
            topic = savedStateHandle.get<String>(KEY_BACKLOG_BASE_TOPIC) ?: restoredDraft.topic,
            urgency = savedStateHandle.get<String>(KEY_BACKLOG_BASE_URGENCY)
                ?.takeIf { it.isNotBlank() }
                ?: restoredDraft.urgency,
            difficulty = savedStateHandle.get<String>(KEY_BACKLOG_BASE_DIFFICULTY)
                ?.takeIf { it.isNotBlank() }
                ?: restoredDraft.difficulty,
            estimatedHours = savedStateHandle.get<Float>(KEY_BACKLOG_BASE_HOURS) ?: restoredDraft.estimatedHours,
            reason = savedStateHandle.get<String>(KEY_BACKLOG_BASE_REASON)
                ?.takeIf { it.isNotBlank() }
                ?: restoredDraft.reason
        )
        val restoredValidationErrors = savedStateHandle.get<ArrayList<String>>(KEY_BACKLOG_VALIDATION_ERRORS)
            ?.toList()
            ?: emptyList()
        val restoredPersistenceError = savedStateHandle.get<String>(KEY_BACKLOG_PERSISTENCE_ERROR)
        val restoredShowDiscard = savedStateHandle.get<Boolean>(KEY_BACKLOG_SHOW_DISCARD_CONFIRMATION) == true &&
            restoredDraft != restoredBaseline

        _backlogDialogState.value = BacklogDialogState(
            sessionId = sessionId,
            mode = mode,
            capturedGeneration = null,
            awaitingGenerationRebind = true,
            draft = restoredDraft,
            baselineDraft = restoredBaseline,
            showDiscardConfirmation = restoredShowDiscard,
            isSaving = false,
            validationErrors = restoredValidationErrors,
            persistenceError = restoredPersistenceError
        )
    }

    private fun rebindRestoredBacklogDialogIfNeeded(snapshot: VersionedStudySnapshot) {
        val current = _backlogDialogState.value ?: return
        if (!current.awaitingGenerationRebind) return
        val updated = current.copy(
            capturedGeneration = snapshot.generation,
            awaitingGenerationRebind = false
        )
        _backlogDialogState.value = updated
        persistBacklogDialogState(updated)
    }

    private fun formatBacklogSaveRejectionMessage(rejection: MutationResult.Rejected): String =
        when (rejection) {
            is MutationResult.Rejected.ImportInProgress ->
                "A backup import is in progress. Your draft has been kept — try again once it finishes."
            is MutationResult.Rejected.StaleGeneration ->
                "Study data changed while this dialog was open. Your draft has been kept — reopen the dialog to save against the latest data."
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
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val item = BacklogRecoveryManager.buildBacklogEntity(validation)
                val result = backlogMutationMutex.withLock {
                    repository.addBacklog(item, expectedGeneration = capturedGeneration)
                }
                if (result is MutationResult.Success) {
                    _backlogCommitResult.value = null
                }
                recordMutationOutcome(result)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (isFatalJvmError(t)) throw t
                try {
                    android.util.Log.w("StudyViewModel", "Failed to add backlog", t)
                } catch (_: RuntimeException) {
                    // Safe fallback when android.util.Log is unmocked in JVM tests
                }
                publishBacklogUpdateError("Couldn't save backlog. Please try again.")
            }
        }
    }

    fun markBacklogCleared(backlogId: String, expectedGeneration: Long) {
        val readySnapshot = requireReadySnapshotForExpectedGeneration(expectedGeneration) ?: return
        val capturedGeneration = readySnapshot.generation
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            if (!isActive) return@launch
            var registered = false
            try {
                synchronized(clearBacklogLock) {
                    if (!inFlightClearBacklogIds.add(backlogId)) return@launch
                    registered = true
                }
                backlogMutationMutex.withLock {
                    val result = repository.markBacklogCleared(
                        backlogId = backlogId,
                        expectedGeneration = capturedGeneration
                    )
                    when (result) {
                        is MutationResult.Success -> {
                            if (result.value is BacklogRecoveryManager.BacklogClearResult.Cleared) {
                                val existingPlan = _generatedRecoveryPlan.value
                                val referencesBacklog = existingPlan != null && (
                                    existingPlan.scheduledItems.any { it.backlogId == backlogId } ||
                                        existingPlan.missedTaskIdsByBacklog.containsKey(backlogId)
                                    )
                                if (referencesBacklog) {
                                    _generatedRecoveryPlan.value = null
                                    _generatedRecoveryPlanGeneration = null
                                }
                                recordMutationOutcome(result)
                            }
                        }
                        is MutationResult.Rejected -> {
                            recordMutationOutcome(result)
                        }
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (isFatalJvmError(t)) throw t
                try {
                    android.util.Log.w("StudyViewModel", "Failed to clear backlog", t)
                } catch (_: RuntimeException) {
                    // Safe fallback when android.util.Log is unmocked in JVM tests
                }
                publishBacklogUpdateError("Couldn't clear backlog. Please try again.")
            } finally {
                if (registered) {
                    synchronized(clearBacklogLock) {
                        inFlightClearBacklogIds.remove(backlogId)
                    }
                }
            }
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
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (isFatalJvmError(t)) throw t
                try {
                    android.util.Log.w("StudyViewModel", "Failed to generate recovery plan", t)
                } catch (_: RuntimeException) {
                    // Safe fallback when android.util.Log is unmocked in JVM tests
                }
                publishBacklogUpdateError("Couldn't generate recovery plan. Please try again.")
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

        _isCommittingPlan.value = true
        var entered = false
        val launchedJob = viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            entered = true
            try {
                backlogMutationMutex.withLock {
                    if (_generatedRecoveryPlan.value !== plan ||
                        _generatedRecoveryPlanGeneration != capturedGeneration
                    ) {
                        return@withLock
                    }
                    when (val mutationResult = repository.commitBacklogPlanToTasks(plan, capturedGeneration)) {
                        is MutationResult.Success -> {
                            _lastMutationRejection.value = null
                            val result = mutationResult.value
                            _backlogCommitResult.value = result
                            if (!result.hasPartialFailure &&
                                _generatedRecoveryPlan.value === plan &&
                                _generatedRecoveryPlanGeneration == capturedGeneration
                            ) {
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
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                if (isFatalJvmError(t)) throw t
                try {
                    android.util.Log.w("StudyViewModel", "Failed to apply recovery plan", t)
                } catch (_: RuntimeException) {
                    // Safe fallback when android.util.Log is unmocked in JVM tests
                }
                publishBacklogUpdateError("Couldn't apply recovery plan. Please try again.")
            } finally {
                _isCommittingPlan.value = false
            }
        }
        launchedJob.invokeOnCompletion {
            if (!entered) {
                _isCommittingPlan.value = false
            }
        }
    }

    private fun enqueueChapterMutation(
        expectedGeneration: Long,
        action: suspend (capturedGeneration: Long) -> MutationResult<*>
    ) {
        val readySnapshot = requireReadySnapshotForExpectedGeneration(expectedGeneration) ?: return
        val capturedGeneration = readySnapshot.generation
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            chapterMutationMutex.withLock {
                try {
                    recordMutationOutcome(action(capturedGeneration))
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    if (isFatalJvmError(t)) throw t
                    try {
                        android.util.Log.w("StudyViewModel", "Chapter progress update failed", t)
                    } catch (_: RuntimeException) {
                        // Safe fallback when android.util.Log is unmocked in JVM tests
                    }
                    publishChapterUpdateError("Couldn't save chapter progress. Please try again.")
                }
            }
        }
    }

    fun setChapterConfidence(
        chapterId: String,
        confidence: Int,
        expectedGeneration: Long
    ) {
        val clampedConfidence = confidence.coerceIn(1, 5)
        enqueueChapterMutation(expectedGeneration) { capturedGeneration ->
            repository.updateChapterConfidence(
                chapterId = chapterId,
                confidenceLevel = clampedConfidence,
                expectedGeneration = capturedGeneration
            )
        }
    }

    fun advanceChapterStatus(
        chapterId: String,
        expectedGeneration: Long
    ) {
        enqueueChapterMutation(expectedGeneration) { capturedGeneration ->
            repository.advanceChapterStatus(
                chapterId = chapterId,
                expectedGeneration = capturedGeneration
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

    private fun clearTransientUiStateAfterImport(committedGeneration: Long? = null) {
        synchronized(chatStateLock) {
            resetAiChatStateLocked()
        }
        clearTaskDialogState()
        clearBacklogDialogState()
        clearOnboardingDraftState()
        clearSettingsDraftState()
        _generatedRecoveryPlan.value = null
        _generatedRecoveryPlanGeneration = null
        _backlogCommitResult.value = null
        _exportResult.value = null
        _lastMutationRejection.value = null
        _mutationRejectionNotice.value = null
        _chapterUpdateErrorNotice.value = null
        _taskUpdateErrorNotice.value = null
        _backlogUpdateErrorNotice.value = null
        val today = LocalDate.now().toString()
        _todayDate.value = today
        updateSelectedDateState(today)
        clearTasksFilters()
        resetSubjectsFilterState(committedGeneration = committedGeneration)
        _selectedSlotTime.value = TaskPlannerManager.defaultDynamicTime()
    }

    fun requestImportLaunch(): Boolean {
        if (isCleared.get() || isExportBusy() || isImportExecutionOrStagingActive()) return false
        launchStagedFileCleanup(extractSessionPreview(_importUiState.value))
        clearTaskDialogState()
        clearBacklogDialogState()
        clearOnboardingDraftState()
        clearSettingsDraftState()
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
        clearTaskDialogState()
        clearBacklogDialogState()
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
                clearTransientUiStateAfterImport(committedGeneration = executeResult.resultingGeneration)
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
            clearTransientUiStateAfterImport(committedGeneration = executeResult.resultingGeneration)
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
                                clearTransientUiStateAfterImport(committedGeneration = committedSuccess.resultingGeneration)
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
                            clearTransientUiStateAfterImport(committedGeneration = committedSuccess.resultingGeneration)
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
        const val ONBOARDING_MIN_TARGET_YEAR = 2020
        const val ONBOARDING_MAX_TARGET_YEAR = 2100
        const val ONBOARDING_MIN_DAILY_HOURS = 4.0f
        const val ONBOARDING_MAX_DAILY_HOURS = 14.0f
        val DEFAULT_ONBOARDING_YEARS: List<Int> = listOf(2026, 2027, 2028)

        fun onboardingDraftFromProfile(profile: UserProfileEntity): OnboardingDraft {
            val existingExams = profile.targetExams
                .split(",")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
            return OnboardingDraft(
                displayName = profile.displayName.takeIf { it != "Aspirant" && it != "Student" } ?: "",
                grade = profile.grade.ifBlank { "12" },
                stream = profile.stream.ifBlank { "PCM" },
                targetExams = existingExams.ifEmpty { listOf("JEE_MAIN", "CBSE") },
                targetYear = profile.targetYear,
                dailyHours = profile.dailyTargetHours,
                coaching = profile.schoolOrCoaching.ifBlank { "Self-Study" }
            )
        }

        fun validateOnboardingDraft(draft: OnboardingDraft): List<String> {
            val errors = mutableListOf<String>()
            if (draft.displayName.trim().isEmpty()) {
                errors.add("Please enter your name or aspirant alias.")
            }
            if (draft.coaching.trim().isEmpty()) {
                errors.add("Please enter your school or coaching institute (e.g., Self-Study).")
            }
            if (draft.targetExams.map { it.trim() }.none { it.isNotEmpty() }) {
                errors.add("Please select at least one target exam.")
            }
            if (draft.targetYear !in ONBOARDING_MIN_TARGET_YEAR..ONBOARDING_MAX_TARGET_YEAR) {
                errors.add("Target exam year must be between $ONBOARDING_MIN_TARGET_YEAR and $ONBOARDING_MAX_TARGET_YEAR.")
            }
            if (!draft.dailyHours.isFinite() ||
                draft.dailyHours < ONBOARDING_MIN_DAILY_HOURS ||
                draft.dailyHours > ONBOARDING_MAX_DAILY_HOURS
            ) {
                errors.add("Daily self-study target must be a valid number between 4.0 and 14.0 hours.")
            }
            return errors
        }

        fun settingsDraftFromProfile(profile: UserProfileEntity): SettingsDraft =
            SettingsDraft(
                displayName = profile.displayName,
                schoolOrCoaching = profile.schoolOrCoaching,
                dailyHours = profile.dailyTargetHours
            )

        fun validateSettingsDraft(draft: SettingsDraft): List<String> {
            val errors = mutableListOf<String>()
            if (draft.displayName.trim().isEmpty()) {
                errors.add("Please enter your name.")
            }
            if (draft.schoolOrCoaching.trim().isEmpty()) {
                errors.add("Please enter your school or coaching center.")
            }
            if (!draft.dailyHours.isFinite() ||
                draft.dailyHours < ONBOARDING_MIN_DAILY_HOURS ||
                draft.dailyHours > ONBOARDING_MAX_DAILY_HOURS
            ) {
                errors.add("Daily self-study target must be a valid number between 4.0 and 14.0 hours.")
            }
            return errors
        }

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
            requestedTime: String?,
            defaultSubjectId: String = "physics"
        ): TaskDialogState {
            val resolvedDate = if (runCatching { LocalDate.parse(requestedDate.trim()) }.isSuccess) {
                requestedDate.trim()
            } else {
                currentSelectedDate
            }
            val resolvedTime = TaskPlannerManager.normalizeTimeOrNull(requestedTime) ?: currentSelectedTime
            val initialDraft = TaskDraft(
                title = "",
                description = "",
                subjectId = defaultSubjectId.ifBlank { "physics" },
                taskType = "PROBLEM_SOLVING",
                priority = "MEDIUM",
                scheduledDate = resolvedDate,
                scheduledTime = resolvedTime,
                durationText = "60",
                useEndTimeRange = false,
                endTimeText = TaskEditorDraftDefaults.defaultEndTimeFor(resolvedTime, 60)
            )
            return TaskDialogState(
                initialDate = resolvedDate,
                initialTime = resolvedTime,
                editingTask = null,
                isEditMode = false,
                draft = initialDraft,
                baselineDraft = initialDraft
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
            val initialDraft = TaskDraft(
                title = task.title,
                description = task.description,
                subjectId = task.subjectId.ifBlank { "physics" },
                taskType = task.taskType,
                priority = task.priority,
                scheduledDate = resolvedDate,
                scheduledTime = resolvedTime,
                durationText = task.estimatedMinutes.toString(),
                useEndTimeRange = false,
                endTimeText = TaskEditorDraftDefaults.defaultEndTimeFor(resolvedTime, task.estimatedMinutes)
            )
            return TaskDialogState(
                initialDate = resolvedDate,
                initialTime = resolvedTime,
                editingTask = task,
                isEditMode = true,
                editingTaskId = task.id,
                editingTaskCreatedAt = task.createdAt,
                draft = initialDraft,
                baselineDraft = initialDraft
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

        internal fun millisUntilNextHour(
            now: LocalDateTime = LocalDateTime.now(),
            zoneId: ZoneId = ZoneId.systemDefault()
        ): Long {
            val nowZoned = now.atZone(zoneId)
            val nextHourInstant = nowZoned
                .truncatedTo(ChronoUnit.HOURS)
                .plusHours(1)
                .toInstant()
            return ChronoUnit.MILLIS.between(nowZoned.toInstant(), nextHourInstant).coerceAtLeast(1L)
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

        private const val KEY_TASK_DIALOG_OPEN = "task_dialog_open"
        private const val KEY_TASK_DIALOG_SESSION_ID = "task_dialog_session_id"
        private const val KEY_TASK_DIALOG_INITIAL_DATE = "task_dialog_initial_date"
        private const val KEY_TASK_DIALOG_INITIAL_TIME = "task_dialog_initial_time"
        private const val KEY_TASK_DIALOG_IS_EDIT_MODE = "task_dialog_is_edit_mode"
        private const val KEY_TASK_DIALOG_EDIT_ID = "task_dialog_edit_id"
        private const val KEY_TASK_DIALOG_EDIT_CREATED_AT = "task_dialog_edit_created_at"
        private const val KEY_TASK_DIALOG_EDIT_INITIAL_TITLE = "task_dialog_edit_initial_title"
        private const val KEY_TASK_DIALOG_EDIT_INITIAL_SUBJECT_ID = "task_dialog_edit_initial_subject_id"
        private const val KEY_TASK_DRAFT_TITLE = "task_draft_title"
        private const val KEY_TASK_DRAFT_DESC = "task_draft_desc"
        private const val KEY_TASK_DRAFT_SUBJECT_ID = "task_draft_subject_id"
        private const val KEY_TASK_DRAFT_TYPE = "task_draft_type"
        private const val KEY_TASK_DRAFT_PRIORITY = "task_draft_priority"
        private const val KEY_TASK_DRAFT_DATE = "task_draft_date"
        private const val KEY_TASK_DRAFT_TIME = "task_draft_time"
        private const val KEY_TASK_DRAFT_DURATION = "task_draft_duration"
        private const val KEY_TASK_DRAFT_USE_END_TIME = "task_draft_use_end_time"
        private const val KEY_TASK_DRAFT_END_TIME = "task_draft_end_time"
        private const val KEY_TASK_BASE_TITLE = "task_base_title"
        private const val KEY_TASK_BASE_DESC = "task_base_desc"
        private const val KEY_TASK_BASE_SUBJECT_ID = "task_base_subject_id"
        private const val KEY_TASK_BASE_TYPE = "task_base_type"
        private const val KEY_TASK_BASE_PRIORITY = "task_base_priority"
        private const val KEY_TASK_BASE_DATE = "task_base_date"
        private const val KEY_TASK_BASE_TIME = "task_base_time"
        private const val KEY_TASK_BASE_DURATION = "task_base_duration"
        private const val KEY_TASK_BASE_USE_END_TIME = "task_base_use_end_time"
        private const val KEY_TASK_BASE_END_TIME = "task_base_end_time"
        private const val KEY_TASK_SHOW_DATE_PICKER = "task_show_date_picker"
        private const val KEY_TASK_SHOW_START_TIME_PICKER = "task_show_start_time_picker"
        private const val KEY_TASK_SHOW_END_TIME_PICKER = "task_show_end_time_picker"

        private val TASK_DIALOG_SAVED_STATE_KEYS = listOf(
            KEY_TASK_DIALOG_OPEN,
            KEY_TASK_DIALOG_SESSION_ID,
            KEY_TASK_DIALOG_INITIAL_DATE,
            KEY_TASK_DIALOG_INITIAL_TIME,
            KEY_TASK_DIALOG_IS_EDIT_MODE,
            KEY_TASK_DIALOG_EDIT_ID,
            KEY_TASK_DIALOG_EDIT_CREATED_AT,
            KEY_TASK_DIALOG_EDIT_INITIAL_TITLE,
            KEY_TASK_DIALOG_EDIT_INITIAL_SUBJECT_ID,
            KEY_TASK_DRAFT_TITLE,
            KEY_TASK_DRAFT_DESC,
            KEY_TASK_DRAFT_SUBJECT_ID,
            KEY_TASK_DRAFT_TYPE,
            KEY_TASK_DRAFT_PRIORITY,
            KEY_TASK_DRAFT_DATE,
            KEY_TASK_DRAFT_TIME,
            KEY_TASK_DRAFT_DURATION,
            KEY_TASK_DRAFT_USE_END_TIME,
            KEY_TASK_DRAFT_END_TIME,
            KEY_TASK_BASE_TITLE,
            KEY_TASK_BASE_DESC,
            KEY_TASK_BASE_SUBJECT_ID,
            KEY_TASK_BASE_TYPE,
            KEY_TASK_BASE_PRIORITY,
            KEY_TASK_BASE_DATE,
            KEY_TASK_BASE_TIME,
            KEY_TASK_BASE_DURATION,
            KEY_TASK_BASE_USE_END_TIME,
            KEY_TASK_BASE_END_TIME,
            KEY_TASK_SHOW_DATE_PICKER,
            KEY_TASK_SHOW_START_TIME_PICKER,
            KEY_TASK_SHOW_END_TIME_PICKER
        )

        private const val KEY_BACKLOG_DIALOG_OPEN = "backlog_dialog_open"
        private const val KEY_BACKLOG_DIALOG_SESSION_ID = "backlog_dialog_session_id"
        private const val KEY_BACKLOG_DIALOG_MODE = "backlog_dialog_mode"
        private const val KEY_BACKLOG_DRAFT_SUBJECT_ID = "backlog_draft_subject_id"
        private const val KEY_BACKLOG_DRAFT_CHAPTER = "backlog_draft_chapter"
        private const val KEY_BACKLOG_DRAFT_TOPIC = "backlog_draft_topic"
        private const val KEY_BACKLOG_DRAFT_URGENCY = "backlog_draft_urgency"
        private const val KEY_BACKLOG_DRAFT_DIFFICULTY = "backlog_draft_difficulty"
        private const val KEY_BACKLOG_DRAFT_HOURS = "backlog_draft_hours"
        private const val KEY_BACKLOG_DRAFT_REASON = "backlog_draft_reason"
        private const val KEY_BACKLOG_BASE_SUBJECT_ID = "backlog_base_subject_id"
        private const val KEY_BACKLOG_BASE_CHAPTER = "backlog_base_chapter"
        private const val KEY_BACKLOG_BASE_TOPIC = "backlog_base_topic"
        private const val KEY_BACKLOG_BASE_URGENCY = "backlog_base_urgency"
        private const val KEY_BACKLOG_BASE_DIFFICULTY = "backlog_base_difficulty"
        private const val KEY_BACKLOG_BASE_HOURS = "backlog_base_hours"
        private const val KEY_BACKLOG_BASE_REASON = "backlog_base_reason"
        private const val KEY_BACKLOG_SHOW_DISCARD_CONFIRMATION = "backlog_show_discard_confirmation"
        private const val KEY_BACKLOG_VALIDATION_ERRORS = "backlog_validation_errors"
        private const val KEY_BACKLOG_PERSISTENCE_ERROR = "backlog_persistence_error"

        private val BACKLOG_DIALOG_SAVED_STATE_KEYS = listOf(
            KEY_BACKLOG_DIALOG_OPEN,
            KEY_BACKLOG_DIALOG_SESSION_ID,
            KEY_BACKLOG_DIALOG_MODE,
            KEY_BACKLOG_DRAFT_SUBJECT_ID,
            KEY_BACKLOG_DRAFT_CHAPTER,
            KEY_BACKLOG_DRAFT_TOPIC,
            KEY_BACKLOG_DRAFT_URGENCY,
            KEY_BACKLOG_DRAFT_DIFFICULTY,
            KEY_BACKLOG_DRAFT_HOURS,
            KEY_BACKLOG_DRAFT_REASON,
            KEY_BACKLOG_BASE_SUBJECT_ID,
            KEY_BACKLOG_BASE_CHAPTER,
            KEY_BACKLOG_BASE_TOPIC,
            KEY_BACKLOG_BASE_URGENCY,
            KEY_BACKLOG_BASE_DIFFICULTY,
            KEY_BACKLOG_BASE_HOURS,
            KEY_BACKLOG_BASE_REASON,
            KEY_BACKLOG_SHOW_DISCARD_CONFIRMATION,
            KEY_BACKLOG_VALIDATION_ERRORS,
            KEY_BACKLOG_PERSISTENCE_ERROR
        )

        private const val KEY_ONBOARDING_DRAFT_ACTIVE = "onboarding_draft_active"
        private const val KEY_ONBOARDING_SESSION_ID = "onboarding_session_id"
        private const val KEY_ONBOARDING_DRAFT_NAME = "onboarding_draft_name"
        private const val KEY_ONBOARDING_DRAFT_GRADE = "onboarding_draft_grade"
        private const val KEY_ONBOARDING_DRAFT_STREAM = "onboarding_draft_stream"
        private const val KEY_ONBOARDING_DRAFT_EXAMS = "onboarding_draft_exams"
        private const val KEY_ONBOARDING_DRAFT_YEAR = "onboarding_draft_year"
        private const val KEY_ONBOARDING_DRAFT_HOURS = "onboarding_draft_hours"
        private const val KEY_ONBOARDING_DRAFT_COACHING = "onboarding_draft_coaching"
        private const val KEY_ONBOARDING_VALIDATION_ERRORS = "onboarding_validation_errors"
        private const val KEY_ONBOARDING_PERSISTENCE_ERROR = "onboarding_persistence_error"
        private const val KEY_ONBOARDING_SESSION_INVALIDATED = "onboarding_session_invalidated"
        private const val STALE_ONBOARDING_SESSION_MESSAGE =
            "Study data changed while onboarding was open. Your old draft has been kept for review and cannot safely be retried. Discard it and start fresh from the latest study profile."

        private val ONBOARDING_SAVED_STATE_KEYS = listOf(
            KEY_ONBOARDING_DRAFT_ACTIVE,
            KEY_ONBOARDING_SESSION_ID,
            KEY_ONBOARDING_DRAFT_NAME,
            KEY_ONBOARDING_DRAFT_GRADE,
            KEY_ONBOARDING_DRAFT_STREAM,
            KEY_ONBOARDING_DRAFT_EXAMS,
            KEY_ONBOARDING_DRAFT_YEAR,
            KEY_ONBOARDING_DRAFT_HOURS,
            KEY_ONBOARDING_DRAFT_COACHING,
            KEY_ONBOARDING_VALIDATION_ERRORS,
            KEY_ONBOARDING_PERSISTENCE_ERROR,
            KEY_ONBOARDING_SESSION_INVALIDATED
        )

        private const val KEY_SETTINGS_DRAFT_ACTIVE = "settings_draft_active"
        private const val KEY_SETTINGS_SESSION_ID = "settings_session_id"
        private const val KEY_SETTINGS_DRAFT_NAME = "settings_draft_name"
        private const val KEY_SETTINGS_DRAFT_COACHING = "settings_draft_coaching"
        private const val KEY_SETTINGS_DRAFT_HOURS = "settings_draft_hours"
        private const val KEY_SETTINGS_BASE_NAME = "settings_base_name"
        private const val KEY_SETTINGS_BASE_COACHING = "settings_base_coaching"
        private const val KEY_SETTINGS_BASE_HOURS = "settings_base_hours"
        private const val KEY_SETTINGS_SESSION_INVALIDATED = "settings_session_invalidated"
        private const val KEY_SETTINGS_SHOW_DISCARD_CONFIRMATION = "settings_show_discard_confirmation"
        private const val KEY_SETTINGS_VALIDATION_ERRORS = "settings_validation_errors"
        private const val KEY_SETTINGS_PERSISTENCE_ERROR = "settings_persistence_error"
        private const val STALE_SETTINGS_SESSION_MESSAGE =
            "Study data changed while settings were open. Your old draft has been kept for review and cannot safely be retried. Discard it and reload the latest study profile."

        private val SETTINGS_SAVED_STATE_KEYS = listOf(
            KEY_SETTINGS_DRAFT_ACTIVE,
            KEY_SETTINGS_SESSION_ID,
            KEY_SETTINGS_DRAFT_NAME,
            KEY_SETTINGS_DRAFT_COACHING,
            KEY_SETTINGS_DRAFT_HOURS,
            KEY_SETTINGS_BASE_NAME,
            KEY_SETTINGS_BASE_COACHING,
            KEY_SETTINGS_BASE_HOURS,
            KEY_SETTINGS_SESSION_INVALIDATED,
            KEY_SETTINGS_SHOW_DISCARD_CONFIRMATION,
            KEY_SETTINGS_VALIDATION_ERRORS,
            KEY_SETTINGS_PERSISTENCE_ERROR
        )

        private const val KEY_SELECTED_DATE = "planner_selected_date"
        private const val KEY_TASKS_FILTER_CATEGORY = "tasks_filter_category"
        private const val KEY_TASKS_FILTER_SUBJECT_ID = "tasks_filter_subject_id"
        private val ALLOWED_TASKS_FILTER_CATEGORIES =
            setOf("ALL") + TaskPlannerManager.ALLOWED_TASK_TYPES

        private const val KEY_SUBJECTS_FILTER_SUBJECT_ID = "subjects_filter_subject_id"
        private const val KEY_SUBJECTS_FILTER_CLASS_LEVEL = "subjects_filter_class_level"
        private val ALLOWED_SUBJECT_CLASS_LEVELS = setOf("ALL", "11", "12")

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

        internal fun resolveTasksFilterWithSubjects(
            state: TasksFilterState,
            subjects: List<SubjectEntity>
        ): TasksFilterState {
            val subjectId = state.selectedSubjectId
            return if (subjectId != null && subjects.none { it.id == subjectId }) {
                state.copy(selectedSubjectId = null)
            } else {
                state
            }
        }

        internal fun resolveSubjectsFilter(
            state: SubjectsFilterState,
            subjects: List<SubjectEntity>
        ): SubjectsFilterState {
            val trimmedClass = state.selectedClassLevel.trim().uppercase()
            val safeClass = if (trimmedClass in ALLOWED_SUBJECT_CLASS_LEVELS) trimmedClass else "ALL"
            val trimmedSubject = state.selectedSubjectId?.trim()?.takeIf { it.isNotEmpty() }
            val safeSubject = when {
                subjects.isEmpty() -> null
                trimmedSubject != null && subjects.any { it.id == trimmedSubject } -> trimmedSubject
                else -> subjects.first().id
            }
            return SubjectsFilterState(
                selectedSubjectId = safeSubject,
                selectedClassLevel = safeClass
            )
        }

        internal fun filterAndSortTasksForDate(
            tasks: List<TaskEntity>,
            date: String
        ): List<TaskEntity> {
            val normalizedDate = date.trim()
            val targetParsed = runCatching { LocalDate.parse(normalizedDate) }.getOrNull()
            return tasks
                .filter { task ->
                    val taskDate = task.scheduledDate.trim()
                    if (targetParsed != null) {
                        runCatching { LocalDate.parse(taskDate) }.getOrNull() == targetParsed
                    } else {
                        taskDate == normalizedDate
                    }
                }
                .sortedWith(
                    compareBy<TaskEntity>(
                        {
                            TaskPlannerManager.parseTimeComponents(it.scheduledStartTime)
                                ?.let { (h, m) -> h * 60 + m }
                                ?: Int.MAX_VALUE
                        },
                        { it.id }
                    )
                )
        }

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

package com.example.viewmodel

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.viewModelScope
import com.example.data.db.AppDatabase
import com.example.data.db.ImportPhase
import com.example.data.db.MutationResult
import com.example.data.db.SnapshotReadResult
import com.example.data.export.StudyDataExporter
import com.example.data.export.StudyExportFailureReason
import com.example.data.export.StudyExportResult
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
import kotlin.math.roundToInt
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit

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

@OptIn(ExperimentalCoroutinesApi::class)
class StudyViewModel internal constructor(
    application: Application,
    private val repository: StudyRepository,
    autoInitialize: Boolean = true,
    private val dataExporter: StudyDataExporter? = null,
    private val themePreferencesRepository: ThemePreferencesRepository = ThemePreferencesRepository(application)
) : AndroidViewModel(application) {

    constructor(application: Application) : this(
        application = application,
        repository = StudyRepository(AppDatabase.getDatabase(application)),
        autoInitialize = true,
        dataExporter = null,
        themePreferencesRepository = ThemePreferencesRepository(application)
    )

    val themeMode: StateFlow<ThemeMode> = themePreferencesRepository.themeModeFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, ThemeMode.SYSTEM)

    private val _lastValidSnapshot = MutableStateFlow<VersionedStudySnapshot?>(null)
    private val _hasLoadedStudyLogs = MutableStateFlow(false)

    val versionedSnapshotState: StateFlow<VersionedSnapshotState> =
        repository.observeVersionedSnapshot()
            .onEach { state ->
                if (state is VersionedSnapshotState.Ready) {
                    val previous = _lastValidSnapshot.value
                    if (previous == null || state.snapshot.generation >= previous.generation) {
                        _lastValidSnapshot.value = state.snapshot
                        _hasLoadedStudyLogs.value = true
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

    private val _isExportingData = MutableStateFlow(false)
    val isExportingData: StateFlow<Boolean> = _isExportingData.asStateFlow()

    private val _isExportPickerPending = MutableStateFlow(false)
    val isExportPickerPending: StateFlow<Boolean> = _isExportPickerPending.asStateFlow()

    private val _exportResult = MutableStateFlow<StudyExportResult?>(null)
    val exportResult: StateFlow<StudyExportResult?> = _exportResult.asStateFlow()

    private val _lastMutationRejection = MutableStateFlow<MutationResult.Rejected?>(null)
    val lastMutationRejection: StateFlow<MutationResult.Rejected?> = _lastMutationRejection.asStateFlow()

    private var _generatedRecoveryPlanGeneration: Long? = null
    private var activePomodoroGeneration: Long? = null
    private var pomodoroJob: Job? = null

    internal var startupJob: Job? = null
        private set

    init {
        if (autoInitialize) {
            ensureStartupInitialized()
        }
    }

    internal fun ensureStartupInitialized() {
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

    private fun requireReadySnapshotForAction(): VersionedStudySnapshot? {
        val currentPhase = repository.importPhase.value
        if (currentPhase != ImportPhase.IDLE) {
            _lastMutationRejection.value = MutationResult.Rejected.ImportInProgress(currentPhase)
            return null
        }
        return when (val state = versionedSnapshotState.value) {
            is VersionedSnapshotState.Ready -> state.snapshot
            is VersionedSnapshotState.SuppressedImportInProgress -> {
                _lastMutationRejection.value = MutationResult.Rejected.ImportInProgress(state.phase)
                null
            }
            is VersionedSnapshotState.Loading -> null
        }
    }

    private fun requireReadySnapshotForExpectedGeneration(
        expectedGeneration: Long
    ): VersionedStudySnapshot? {
        val currentPhase = repository.importPhase.value
        if (currentPhase != ImportPhase.IDLE) {
            _lastMutationRejection.value = MutationResult.Rejected.ImportInProgress(currentPhase)
            return null
        }
        return when (val state = versionedSnapshotState.value) {
            is VersionedSnapshotState.SuppressedImportInProgress -> {
                _lastMutationRejection.value = MutationResult.Rejected.ImportInProgress(state.phase)
                null
            }
            is VersionedSnapshotState.Loading -> null
            is VersionedSnapshotState.Ready -> {
                if (state.snapshot.generation != expectedGeneration) {
                    _lastMutationRejection.value = MutationResult.Rejected.StaleGeneration(
                        expected = expectedGeneration,
                        actual = state.snapshot.generation
                    )
                    null
                } else {
                    state.snapshot
                }
            }
        }
    }

    private fun recordMutationOutcome(result: MutationResult<*>) {
        when (result) {
            is MutationResult.Success -> _lastMutationRejection.value = null
            is MutationResult.Rejected -> _lastMutationRejection.value = result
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

    @Deprecated("Use openCreateTaskDialog(expectedGeneration, date, time) with displayed snapshot generation")
    fun openCreateTaskDialog(
        date: String = _selectedDate.value,
        time: String? = null
    ) {
        val readySnapshot = requireReadySnapshotForAction() ?: return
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

    @Deprecated("Use openEditTaskDialog(task, expectedGeneration) with displayed snapshot generation")
    fun openEditTaskDialog(task: TaskEntity) {
        val readySnapshot = requireReadySnapshotForAction() ?: return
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
                _lastMutationRejection.value = MutationResult.Rejected.ImportInProgress(suppressed.phase)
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

    @Deprecated("Use deleteTask(task, expectedGeneration) with displayed snapshot generation")
    fun deleteTask(task: TaskEntity) {
        val readySnapshot = requireReadySnapshotForAction() ?: return
        deleteTaskWithReadySnapshot(task, readySnapshot)
    }

    private fun deleteTaskWithReadySnapshot(
        task: TaskEntity,
        readySnapshot: VersionedStudySnapshot
    ) {
        val capturedGeneration = readySnapshot.generation
        val activeTask = _activePomodoroTask.value
        if (activeTask != null && activeTask.id == task.id) {
            _activePomodoroSubjectId.value = activeTask.subjectId.ifBlank { "general" }
            _activePomodoroTask.value = null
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

    @Deprecated("Use generateBacklogRecoveryPlan(expectedGeneration) with displayed snapshot generation")
    fun generateBacklogRecoveryPlan() {
        val readySnapshot = requireReadySnapshotForAction() ?: return
        generateBacklogRecoveryPlanFromSnapshot(readySnapshot)
    }

    private fun generateBacklogRecoveryPlanFromSnapshot(readySnapshot: VersionedStudySnapshot) {
        val snapshotGeneration = readySnapshot.generation
        val activeBacklogs = readySnapshot.backlogs.filter { it.status != "CLEARED" }
        viewModelScope.launch {
            _isAiLoading.value = true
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
                            _lastMutationRejection.value = MutationResult.Rejected.StaleGeneration(
                                expected = snapshotGeneration,
                                actual = planResult.generation
                            )
                        }
                    }
                    is SnapshotReadResult.SuppressedImportInProgress -> {
                        _lastMutationRejection.value = MutationResult.Rejected.ImportInProgress(planResult.phase)
                    }
                }
            } finally {
                _isAiLoading.value = false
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
                        _lastMutationRejection.value = mutationResult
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

    fun sendChatMessage(text: String, expectedGeneration: Long) {
        val readySnapshot = requireReadySnapshotForExpectedGeneration(expectedGeneration) ?: return
        val capturedGeneration = readySnapshot.generation
        viewModelScope.launch {
            _isAiLoading.value = true
            try {
                recordMutationOutcome(
                    repository.sendChatMessage(text, expectedGeneration = capturedGeneration)
                )
            } finally {
                _isAiLoading.value = false
            }
        }
    }

    fun clearChat(expectedGeneration: Long) {
        val readySnapshot = requireReadySnapshotForExpectedGeneration(expectedGeneration) ?: return
        val capturedGeneration = readySnapshot.generation
        viewModelScope.launch {
            recordMutationOutcome(
                repository.clearChat(expectedGeneration = capturedGeneration)
            )
        }
    }

    // Pomodoro Timer Controls
    fun startPomodoroForTask(
        task: TaskEntity?,
        expectedGeneration: Long,
        durationMinutes: Int? = null
    ) {
        val readySnapshot = requireReadySnapshotForExpectedGeneration(expectedGeneration) ?: return
        startPomodoroSessionInternal(
            task = task,
            durationMinutes = durationMinutes,
            startGeneration = readySnapshot.generation,
            snapshotStudyLogs = readySnapshot.studyLogs,
            allowColdDbLogLookup = false
        )
    }

    @Deprecated("Use startPomodoroForTask(task, expectedGeneration, durationMinutes) with displayed snapshot generation")
    fun startPomodoroForTask(
        task: TaskEntity?,
        durationMinutes: Int? = null
    ) {
        val currentImportPhase = repository.importPhase.value
        if (currentImportPhase != ImportPhase.IDLE) {
            _lastMutationRejection.value = MutationResult.Rejected.ImportInProgress(currentImportPhase)
            return
        }
        val snapshotState = versionedSnapshotState.value
        if (snapshotState is VersionedSnapshotState.SuppressedImportInProgress) {
            _lastMutationRejection.value = MutationResult.Rejected.ImportInProgress(snapshotState.phase)
            return
        }

        val readySnapshot = (snapshotState as? VersionedSnapshotState.Ready)?.snapshot
        val availableLogs = readySnapshot?.studyLogs
            ?: _lastValidSnapshot.value?.studyLogs
            ?: studyLogs.value

        startPomodoroSessionInternal(
            task = task,
            durationMinutes = durationMinutes,
            startGeneration = readySnapshot?.generation,
            snapshotStudyLogs = availableLogs,
            allowColdDbLogLookup = !_hasLoadedStudyLogs.value
        )
    }

    private fun startPomodoroSessionInternal(
        task: TaskEntity?,
        durationMinutes: Int?,
        startGeneration: Long?,
        snapshotStudyLogs: List<StudyLogEntity>,
        allowColdDbLogLookup: Boolean
    ) {
        activePomodoroGeneration = startGeneration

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

        _activePomodoroTask.value = task
        _activePomodoroSubjectId.value = task?.subjectId?.takeIf { it.isNotBlank() } ?: "general"
        _pomodoroTotalSeconds.value = initialMinutes * 60
        _pomodoroRemainingSeconds.value = initialMinutes * 60
        _isPomodoroRunning.value = true
        _hasActivePomodoroSession.value = true

        pomodoroJob?.cancel()
        pomodoroJob = viewModelScope.launch {
            if (durationMinutes == null && task != null && task.id > 0L && allowColdDbLogLookup) {
                when (val loggedResult = repository.getLoggedMinutesForTask(task.id)) {
                    is SnapshotReadResult.Available -> {
                        if (activePomodoroGeneration == null &&
                            _hasActivePomodoroSession.value &&
                            _activePomodoroTask.value?.id == task.id
                        ) {
                            activePomodoroGeneration = loggedResult.generation
                        }
                        val resolvedMinutes = BacklogRecoveryManager
                            .resolvePomodoroDurationMinutes(task, loggedResult.value)
                            .coerceAtLeast(1)
                        if (resolvedMinutes != initialMinutes &&
                            _hasActivePomodoroSession.value &&
                            _activePomodoroTask.value?.id == task.id
                        ) {
                            _pomodoroTotalSeconds.value = resolvedMinutes * 60
                            _pomodoroRemainingSeconds.value = resolvedMinutes * 60
                        }
                    }
                    is SnapshotReadResult.SuppressedImportInProgress -> {
                        _lastMutationRejection.value =
                            MutationResult.Rejected.ImportInProgress(loggedResult.phase)
                    }
                }
            }
            while (_pomodoroRemainingSeconds.value > 0 && _isPomodoroRunning.value) {
                delay(1000)
                _pomodoroRemainingSeconds.value -= 1
            }
            if (_pomodoroRemainingSeconds.value <= 0) {
                _isPomodoroRunning.value = false
                finishPomodoroSession()
            }
        }
    }

    fun togglePomodoroPause() {
        if (_isPomodoroRunning.value) {
            _isPomodoroRunning.value = false
            pomodoroJob?.cancel()
        } else {
            _isPomodoroRunning.value = true
            _hasActivePomodoroSession.value = true
            pomodoroJob?.cancel()
            pomodoroJob = viewModelScope.launch {
                while (_pomodoroRemainingSeconds.value > 0 && _isPomodoroRunning.value) {
                    delay(1000)
                    _pomodoroRemainingSeconds.value -= 1
                }
                if (_pomodoroRemainingSeconds.value <= 0) {
                    _isPomodoroRunning.value = false
                    finishPomodoroSession()
                }
            }
        }
    }

    fun resetPomodoro() {
        _isPomodoroRunning.value = false
        pomodoroJob?.cancel()
        _pomodoroRemainingSeconds.value = _pomodoroTotalSeconds.value
    }

    fun finishPomodoroSession() {
        _isPomodoroRunning.value = false
        _hasActivePomodoroSession.value = false
        pomodoroJob?.cancel()
        val task = _activePomodoroTask.value
        val subject = task?.subjectId?.takeIf { it.isNotBlank() }
            ?: _activePomodoroSubjectId.value.ifBlank { "general" }
        val minutesStudied = (_pomodoroTotalSeconds.value - _pomodoroRemainingSeconds.value) / 60
        val capturedGeneration = activePomodoroGeneration
        activePomodoroGeneration = null
        _pomodoroRemainingSeconds.value = _pomodoroTotalSeconds.value
        _activePomodoroTask.value = null
        _activePomodoroSubjectId.value = "general"
        if (minutesStudied > 0) {
            if (capturedGeneration == null) {
                val activeImportPhase = repository.importPhase.value
                if (activeImportPhase != ImportPhase.IDLE) {
                    _lastMutationRejection.value = MutationResult.Rejected.ImportInProgress(activeImportPhase)
                } else {
                    (versionedSnapshotState.value as? VersionedSnapshotState.SuppressedImportInProgress)?.let { suppressed ->
                        _lastMutationRejection.value = MutationResult.Rejected.ImportInProgress(suppressed.phase)
                    }
                }
                return
            }
            viewModelScope.launch {
                recordMutationOutcome(
                    repository.recordStudySession(
                        taskId = task?.id,
                        subjectId = subject,
                        minutes = minutesStudied,
                        expectedGeneration = capturedGeneration
                    )
                )
            }
        }
    }

    fun dismissPomodoro() {
        _isPomodoroRunning.value = false
        _hasActivePomodoroSession.value = false
        pomodoroJob?.cancel()
        activePomodoroGeneration = null
        _pomodoroRemainingSeconds.value = _pomodoroTotalSeconds.value
        _activePomodoroTask.value = null
        _activePomodoroSubjectId.value = "general"
    }

    fun suggestedExportFileName(): String = StudyDataExporter.buildDefaultExportFileName()

    fun requestExportLaunch(): String? {
        if (_isExportPickerPending.value || _isExportingData.value) return null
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
        if (_isExportingData.value) return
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

    companion object {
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

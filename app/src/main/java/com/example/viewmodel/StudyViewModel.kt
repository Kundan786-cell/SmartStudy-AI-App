package com.example.viewmodel

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.viewModelScope
import com.example.data.db.AppDatabase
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
    val editingTask: TaskEntity? = null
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

    val userProfile: StateFlow<UserProfileEntity?> = repository.getProfileFlow()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val subjects: StateFlow<List<SubjectEntity>> = repository.getAllSubjects()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val chapters: StateFlow<List<ChapterEntity>> = repository.getAllChapters()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _todayDate = MutableStateFlow(LocalDate.now().toString())
    val todayDate: StateFlow<String> = _todayDate.asStateFlow()

    val tasksForToday: StateFlow<List<TaskEntity>> = _todayDate.flatMapLatest { date ->
        repository.getTasksForDate(date)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val studyLogsForToday: StateFlow<List<StudyLogEntity>> = _todayDate.flatMapLatest { date ->
        repository.getLogsForDate(date)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _selectedDate = MutableStateFlow(LocalDate.now().toString())
    val selectedDate: StateFlow<String> = _selectedDate.asStateFlow()

    private val _selectedSlotTime = MutableStateFlow(TaskPlannerManager.defaultDynamicTime())
    val selectedSlotTime: StateFlow<String> = _selectedSlotTime.asStateFlow()

    private val _taskDialogState = MutableStateFlow<TaskDialogState?>(null)
    val taskDialogState: StateFlow<TaskDialogState?> = _taskDialogState.asStateFlow()

    val tasksForSelectedDate: StateFlow<List<TaskEntity>> = _selectedDate.flatMapLatest { date ->
        repository.getTasksForDate(date)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val allTasks: StateFlow<List<TaskEntity>> = repository.getAllTasks()
        .map { TaskPlannerManager.sortTasksChronologically(it) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val backlogs: StateFlow<List<BacklogEntity>> = repository.getAllBacklogs()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _hasLoadedStudyLogs = MutableStateFlow(false)

    val studyLogs: StateFlow<List<StudyLogEntity>> = repository.getAllLogs()
        .onEach { _hasLoadedStudyLogs.value = true }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val chatMessages: StateFlow<List<ChatMessageEntity>> = repository.getChatMessages()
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

    private var pomodoroJob: Job? = null

    init {
        if (autoInitialize) {
            viewModelScope.launch {
                repository.initializeDatabaseIfEmpty()
                repository.reconcileSubjectCounts()
                repository.reconcileStreakForToday()
            }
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
            viewModelScope.launch {
                repository.reconcileStreakForToday(current)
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
        date: String = _selectedDate.value,
        time: String? = null
    ) {
        val state = resolveCreateDialogState(
            currentSelectedDate = _selectedDate.value,
            currentSelectedTime = _selectedSlotTime.value,
            requestedDate = date,
            requestedTime = time
        )
        _selectedDate.value = state.initialDate
        _selectedSlotTime.value = state.initialTime
        _taskDialogState.value = state
    }

    fun openEditTaskDialog(task: TaskEntity) {
        _taskDialogState.value = resolveEditDialogState(
            task = task,
            fallbackDate = _selectedDate.value,
            fallbackTime = _selectedSlotTime.value
        )
    }

    fun dismissTaskDialog() {
        _taskDialogState.value = null
    }

    fun saveTaskFromDialog(valid: TaskValidationResult.Valid) {
        val currentEditing = _taskDialogState.value?.editingTask
        _selectedDate.value = valid.scheduledDate
        _selectedSlotTime.value = valid.scheduledStartTime
        _taskDialogState.value = null

        viewModelScope.launch {
            if (currentEditing != null) {
                repository.updateTask(TaskPlannerManager.applyTaskEdit(currentEditing, valid))
            } else {
                repository.addTask(TaskPlannerManager.buildNewTask(valid))
            }
        }
    }

    fun saveOnboarding(
        displayName: String,
        grade: String,
        stream: String,
        targetExams: List<String>,
        targetYear: Int,
        dailyHours: Float,
        coaching: String
    ) {
        viewModelScope.launch {
            val updated = applyOnboarding(
                current = userProfile.value,
                displayName = displayName,
                grade = grade,
                stream = stream,
                targetExams = targetExams,
                targetYear = targetYear,
                dailyHours = dailyHours,
                coaching = coaching
            )
            repository.updateProfile(updated)
        }
    }

    fun updateProfileSettings(
        displayName: String,
        schoolOrCoaching: String,
        dailyHours: Float
    ) {
        viewModelScope.launch {
            val current = userProfile.value ?: return@launch
            val updated = applyProfileSettings(
                current = current,
                displayName = displayName,
                schoolOrCoaching = schoolOrCoaching,
                dailyHours = dailyHours
            )
            repository.updateProfile(updated)
        }
    }

    fun resetOnboarding() {
        viewModelScope.launch {
            repository.updateProfile(applyResetOnboarding(userProfile.value))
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
        estimatedMinutes: Int
    ) {
        viewModelScope.launch {
            repository.addTask(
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
                )
            )
        }
    }

    fun toggleTask(task: TaskEntity) {
        viewModelScope.launch {
            repository.toggleTaskCompletion(task)
        }
    }

    fun deleteTask(task: TaskEntity) {
        val activeTask = _activePomodoroTask.value
        if (activeTask != null && activeTask.id == task.id) {
            _activePomodoroSubjectId.value = activeTask.subjectId.ifBlank { "general" }
            _activePomodoroTask.value = null
        }
        viewModelScope.launch {
            repository.deleteTask(task)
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
        reason: String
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

        viewModelScope.launch {
            val item = BacklogRecoveryManager.buildBacklogEntity(validation)
            repository.addBacklog(item)
            _backlogCommitResult.value = null
        }
    }

    fun markBacklogCleared(backlog: BacklogEntity) {
        viewModelScope.launch {
            val updated = backlog.copy(status = "CLEARED", recoveredHours = backlog.estimatedHoursToClear)
            repository.updateBacklog(updated)
            val existingPlan = _generatedRecoveryPlan.value
            if (existingPlan != null && existingPlan.scheduledItems.any { it.backlogId == backlog.id }) {
                _generatedRecoveryPlan.value = null
            }
        }
    }

    fun generateBacklogRecoveryPlan() {
        viewModelScope.launch {
            _isAiLoading.value = true
            _backlogCommitResult.value = null
            try {
                val activeBacklogs = backlogs.value.filter { it.status != "CLEARED" }
                val plan = repository.generateBacklogRecoveryPlan(
                    backlogs = activeBacklogs,
                    dailyBufferHours = _backlogDailyBufferHours.value
                )
                _generatedRecoveryPlan.value = plan
            } finally {
                _isAiLoading.value = false
            }
        }
    }

    fun dismissRecoveryPlan() {
        _generatedRecoveryPlan.value = null
    }

    fun dismissBacklogCommitFeedback() {
        _backlogCommitResult.value = null
    }

    fun applyRecoveryPlan(onCleanSuccess: () -> Unit = {}) {
        if (_isCommittingPlan.value) return
        val plan = _generatedRecoveryPlan.value ?: return
        if (plan.scheduledItems.isEmpty() && plan.missedTaskIdsByBacklog.isEmpty()) return

        viewModelScope.launch {
            _isCommittingPlan.value = true
            try {
                val result = repository.commitBacklogPlanToTasks(plan)
                _backlogCommitResult.value = result
                val hasChanges = result.createdTasksCount > 0 ||
                    result.rescheduledTasksCount > 0 ||
                    result.reconciledMissedTasksCount > 0 ||
                    result.skippedDuplicatesCount > 0
                if (!result.hasPartialFailure && hasChanges) {
                    _generatedRecoveryPlan.value = null
                }
                if ((result.createdTasksCount > 0 || result.rescheduledTasksCount > 0) && !result.hasPartialFailure) {
                    onCleanSuccess()
                }
            } finally {
                _isCommittingPlan.value = false
            }
        }
    }

    fun updateChapterProgress(chapter: ChapterEntity, newStatus: String, confidence: Int) {
        viewModelScope.launch {
            val updated = chapter.copy(status = newStatus, confidenceLevel = confidence)
            repository.updateChapterStatus(updated)
        }
    }

    fun sendChatMessage(text: String) {
        viewModelScope.launch {
            _isAiLoading.value = true
            repository.sendChatMessage(text)
            _isAiLoading.value = false
        }
    }

    fun clearChat() {
        viewModelScope.launch {
            repository.clearChat()
        }
    }

    // Pomodoro Timer Controls
    fun startPomodoroForTask(
        task: TaskEntity?,
        durationMinutes: Int? = null
    ) {
        val cachedLogged = if (task != null) {
            studyLogs.value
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
            if (durationMinutes == null && task != null && task.id > 0L && !_hasLoadedStudyLogs.value) {
                val repoLogged = repository.getLoggedMinutesForTask(task.id)
                val resolvedMinutes = BacklogRecoveryManager
                    .resolvePomodoroDurationMinutes(task, repoLogged)
                    .coerceAtLeast(1)
                if (resolvedMinutes != initialMinutes &&
                    _hasActivePomodoroSession.value &&
                    _activePomodoroTask.value?.id == task.id
                ) {
                    _pomodoroTotalSeconds.value = resolvedMinutes * 60
                    _pomodoroRemainingSeconds.value = resolvedMinutes * 60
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
        _pomodoroRemainingSeconds.value = _pomodoroTotalSeconds.value
        _activePomodoroTask.value = null
        _activePomodoroSubjectId.value = "general"
        if (minutesStudied > 0) {
            viewModelScope.launch {
                repository.recordStudySession(task?.id, subject, minutesStudied)
            }
        }
    }

    fun dismissPomodoro() {
        _isPomodoroRunning.value = false
        _hasActivePomodoroSession.value = false
        pomodoroJob?.cancel()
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
    }
}

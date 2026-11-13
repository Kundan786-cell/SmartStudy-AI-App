package com.example.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.db.AppDatabase
import com.example.data.model.*
import com.example.data.repository.BacklogPlanItem
import com.example.data.repository.StudyRepository
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import java.time.LocalDate

@OptIn(ExperimentalCoroutinesApi::class)
class StudyViewModel(application: Application) : AndroidViewModel(application) {

    private val repository: StudyRepository =
        StudyRepository(AppDatabase.getDatabase(application))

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

    val tasksForSelectedDate: StateFlow<List<TaskEntity>> = _selectedDate.flatMapLatest { date ->
        repository.getTasksForDate(date)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val allTasks: StateFlow<List<TaskEntity>> = repository.getAllTasks()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val backlogs: StateFlow<List<BacklogEntity>> = repository.getAllBacklogs()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val studyLogs: StateFlow<List<StudyLogEntity>> = repository.getAllLogs()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val chatMessages: StateFlow<List<ChatMessageEntity>> = repository.getChatMessages()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _isAiLoading = MutableStateFlow(false)
    val isAiLoading: StateFlow<Boolean> = _isAiLoading.asStateFlow()

    private val _generatedRecoveryPlan = MutableStateFlow<List<BacklogPlanItem>>(emptyList())
    val generatedRecoveryPlan: StateFlow<List<BacklogPlanItem>> = _generatedRecoveryPlan.asStateFlow()

    // Pomodoro Timer State
    private val _activePomodoroTask = MutableStateFlow<TaskEntity?>(null)
    val activePomodoroTask: StateFlow<TaskEntity?> = _activePomodoroTask.asStateFlow()

    private val _pomodoroTotalSeconds = MutableStateFlow(25 * 60)
    val pomodoroTotalSeconds: StateFlow<Int> = _pomodoroTotalSeconds.asStateFlow()

    private val _pomodoroRemainingSeconds = MutableStateFlow(25 * 60)
    val pomodoroRemainingSeconds: StateFlow<Int> = _pomodoroRemainingSeconds.asStateFlow()

    private val _isPomodoroRunning = MutableStateFlow(false)
    val isPomodoroRunning: StateFlow<Boolean> = _isPomodoroRunning.asStateFlow()

    private var pomodoroJob: Job? = null

    init {
        viewModelScope.launch {
            repository.initializeDatabaseIfEmpty()
            repository.reconcileStreakForToday()
        }
    }

    fun refreshTodayDate() {
        val current = LocalDate.now()
        val currentStr = current.toString()
        if (_todayDate.value != currentStr) {
            _todayDate.value = currentStr
            viewModelScope.launch {
                repository.reconcileStreakForToday(current)
            }
        }
    }

    fun setSelectedDate(date: String) {
        _selectedDate.value = date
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
        viewModelScope.launch {
            repository.deleteTask(task)
        }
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
        viewModelScope.launch {
            val item = BacklogEntity(
                id = "bl_${System.currentTimeMillis()}",
                subjectId = subjectId,
                chapterName = chapterName,
                topicTitle = topicTitle,
                urgency = urgency,
                difficulty = difficulty,
                estimatedHoursToClear = estimatedHours,
                recoveredHours = 0f,
                status = "UNRESOLVED",
                createdReason = reason
            )
            repository.addBacklog(item)
        }
    }

    fun markBacklogCleared(backlog: BacklogEntity) {
        viewModelScope.launch {
            val updated = backlog.copy(status = "CLEARED", recoveredHours = backlog.estimatedHoursToClear)
            repository.updateBacklog(updated)
        }
    }

    fun generateBacklogRecoveryPlan() {
        viewModelScope.launch {
            _isAiLoading.value = true
            val activeBacklogs = backlogs.value.filter { it.status != "CLEARED" }
            val plan = repository.generateBacklogRecoveryPlan(activeBacklogs)
            _generatedRecoveryPlan.value = plan
            _isAiLoading.value = false
        }
    }

    fun applyRecoveryPlan() {
        viewModelScope.launch {
            val plan = _generatedRecoveryPlan.value
            if (plan.isNotEmpty()) {
                repository.commitBacklogPlanToTasks(plan)
                _generatedRecoveryPlan.value = emptyList()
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
    fun startPomodoroForTask(task: TaskEntity?, durationMinutes: Int = 25) {
        _activePomodoroTask.value = task
        _pomodoroTotalSeconds.value = durationMinutes * 60
        _pomodoroRemainingSeconds.value = durationMinutes * 60
        _isPomodoroRunning.value = true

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

    fun togglePomodoroPause() {
        if (_isPomodoroRunning.value) {
            _isPomodoroRunning.value = false
            pomodoroJob?.cancel()
        } else {
            _isPomodoroRunning.value = true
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
        pomodoroJob?.cancel()
        val task = _activePomodoroTask.value
        val minutesStudied = (_pomodoroTotalSeconds.value - _pomodoroRemainingSeconds.value) / 60
        if (minutesStudied > 0) {
            viewModelScope.launch {
                val subject = task?.subjectId ?: "general"
                repository.recordStudySession(task?.id, subject, minutesStudied)
                if (task != null) {
                    val updated = task.copy(actualMinutesSpent = task.actualMinutesSpent + minutesStudied)
                    repository.updateTask(updated)
                }
            }
        }
    }

    fun dismissPomodoro() {
        _activePomodoroTask.value = null
        _isPomodoroRunning.value = false
        pomodoroJob?.cancel()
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
    }
}

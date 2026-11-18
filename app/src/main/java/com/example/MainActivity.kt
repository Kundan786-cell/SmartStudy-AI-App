package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.data.model.TaskEntity
import com.example.data.repository.BacklogRecoveryManager
import com.example.ui.components.TaskEditorDialog
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import com.example.ui.screens.*
import com.example.ui.theme.CyanSecondary
import com.example.ui.theme.IndigoPrimary
import com.example.ui.theme.MyApplicationTheme
import com.example.ui.theme.StatusCritical
import com.example.ui.theme.StatusSuccess
import com.example.viewmodel.StudyViewModel

enum class ScreenTab {
    DASHBOARD,
    PLANNER,
    TASKS,
    BACKLOGS,
    AI_MENTOR,
    SUBJECTS,
    ANALYTICS,
    SETTINGS
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val studyViewModel: StudyViewModel = viewModel()
            val themeMode by studyViewModel.themeMode.collectAsStateWithLifecycle()
            val isDarkTheme = themeMode.resolveDarkTheme(isSystemInDarkTheme())

            DisposableEffect(isDarkTheme) {
                enableEdgeToEdge(
                    statusBarStyle = if (isDarkTheme) {
                        SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(
                            android.graphics.Color.TRANSPARENT,
                            android.graphics.Color.TRANSPARENT
                        )
                    },
                    navigationBarStyle = if (isDarkTheme) {
                        SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(
                            android.graphics.Color.TRANSPARENT,
                            android.graphics.Color.TRANSPARENT
                        )
                    }
                )
                onDispose {}
            }

            MyApplicationTheme(darkTheme = isDarkTheme) {
                SmartStudyApp(viewModel = studyViewModel)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SmartStudyApp(viewModel: StudyViewModel = viewModel()) {
    val themeMode by viewModel.themeMode.collectAsStateWithLifecycle()
    val profile by viewModel.userProfile.collectAsStateWithLifecycle()
    val subjects by viewModel.subjects.collectAsStateWithLifecycle()
    val chapters by viewModel.chapters.collectAsStateWithLifecycle()
    val selectedDate by viewModel.selectedDate.collectAsStateWithLifecycle()
    val todayDate by viewModel.todayDate.collectAsStateWithLifecycle()
    val tasksForToday by viewModel.tasksForToday.collectAsStateWithLifecycle()
    val todayStudyLogs by viewModel.studyLogsForToday.collectAsStateWithLifecycle()
    val tasksForDate by viewModel.tasksForSelectedDate.collectAsStateWithLifecycle()
    val allTasks by viewModel.allTasks.collectAsStateWithLifecycle()
    val backlogs by viewModel.backlogs.collectAsStateWithLifecycle()
    val studyLogs by viewModel.studyLogs.collectAsStateWithLifecycle()
    val chatMessages by viewModel.chatMessages.collectAsStateWithLifecycle()
    val isAiLoading by viewModel.isAiLoading.collectAsStateWithLifecycle()
    val generatedRecoveryPlan by viewModel.generatedRecoveryPlan.collectAsStateWithLifecycle()
    val backlogDailyBufferHours by viewModel.backlogDailyBufferHours.collectAsStateWithLifecycle()
    val isCommittingPlan by viewModel.isCommittingPlan.collectAsStateWithLifecycle()
    val backlogCommitResult by viewModel.backlogCommitResult.collectAsStateWithLifecycle()

    val activePomodoroTask by viewModel.activePomodoroTask.collectAsStateWithLifecycle()
    val activePomodoroSubjectId by viewModel.activePomodoroSubjectId.collectAsStateWithLifecycle()
    val pomodoroRemainingSeconds by viewModel.pomodoroRemainingSeconds.collectAsStateWithLifecycle()
    val pomodoroTotalSeconds by viewModel.pomodoroTotalSeconds.collectAsStateWithLifecycle()
    val isPomodoroRunning by viewModel.isPomodoroRunning.collectAsStateWithLifecycle()
    val hasActivePomodoroSession by viewModel.hasActivePomodoroSession.collectAsStateWithLifecycle()
    val taskDialogState by viewModel.taskDialogState.collectAsStateWithLifecycle()
    val isExportingData by viewModel.isExportingData.collectAsStateWithLifecycle()
    val isExportPickerPending by viewModel.isExportPickerPending.collectAsStateWithLifecycle()
    val exportResult by viewModel.exportResult.collectAsStateWithLifecycle()

    val createDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            viewModel.exportStudyDataToUri(uri)
        } else {
            viewModel.onExportDestinationCancelled()
        }
    }

    var currentScreen by rememberSaveable { mutableStateOf(ScreenTab.DASHBOARD) }
    var showPomodoroDialog by remember { mutableStateOf(false) }

    val lifecycleOwner = LocalLifecycleOwner.current

    // Refresh todayDate & streaks whenever the app resumes (lifecycle-safe cleanup)
    DisposableEffect(lifecycleOwner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            if (StudyViewModel.shouldRefreshOnLifecycleEvent(event)) {
                viewModel.refreshTodayDate()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    // Automatically refresh todayDate across midnight while app stays in foreground (cancellable on ON_STOP)
    LaunchedEffect(lifecycleOwner, todayDate) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            viewModel.refreshTodayDate()
            while (isActive) {
                val waitMillis = StudyViewModel.millisUntilNextMidnight() + 100L
                delay(waitMillis)
                viewModel.refreshTodayDate()
            }
        }
    }

    LaunchedEffect(currentScreen) {
        viewModel.refreshTodayDate()
    }

    // If active pomodoro was launched, automatically show dialog
    LaunchedEffect(activePomodoroTask) {
        if (activePomodoroTask != null) {
            showPomodoroDialog = true
        }
    }

    // Android Hardware / Gesture Back Handling
    BackHandler(enabled = currentScreen != ScreenTab.DASHBOARD) {
        currentScreen = ScreenTab.DASHBOARD
    }

    // Loading Gate while initial Room profile seeds/loads
    if (profile == null) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .testTag("loading_profile_indicator"),
            contentAlignment = Alignment.Center
        ) {
            CircularProgressIndicator(color = IndigoPrimary)
        }
        return
    }

    // Onboarding Gate: Show Onboarding until completed
    if (!profile!!.onboardingCompleted) {
        OnboardingScreen(
            initialProfile = profile,
            onComplete = { name, grade, stream, exams, year, hours, coaching ->
                viewModel.saveOnboarding(name, grade, stream, exams, year, hours, coaching)
                currentScreen = ScreenTab.DASHBOARD
            }
        )
        return
    }

    val activeBacklogsCount = backlogs.count { it.status != "CLEARED" }

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .testTag("main_app_scaffold"),
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(IndigoPrimary),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.School,
                                contentDescription = null,
                                tint = Color.White,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(10.dp))
                        Column {
                            Text(
                                text = "SmartStudy AI",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "CBSE • JEE • NEET",
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                },
                actions = {
                    // Active Pomodoro Quick Indicator Pill
                    val hasInProgressSession = StudyViewModel.isPomodoroSessionVisible(
                        hasActiveSession = hasActivePomodoroSession,
                        isRunning = isPomodoroRunning,
                        activeTask = activePomodoroTask,
                        remainingSeconds = pomodoroRemainingSeconds,
                        totalSeconds = pomodoroTotalSeconds
                    )
                    if (hasInProgressSession) {
                        val minutes = pomodoroRemainingSeconds / 60
                        val seconds = pomodoroRemainingSeconds % 60
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = (if (isPomodoroRunning) StatusSuccess else IndigoPrimary).copy(alpha = 0.2f),
                            border = androidx.compose.foundation.BorderStroke(
                                1.dp,
                                if (isPomodoroRunning) StatusSuccess else IndigoPrimary
                            ),
                            modifier = Modifier
                                .clickable { showPomodoroDialog = true }
                                .padding(end = 4.dp)
                                .testTag("pomodoro_active_pill")
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Timer,
                                    contentDescription = null,
                                    tint = if (isPomodoroRunning) StatusSuccess else IndigoPrimary,
                                    modifier = Modifier.size(14.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = String.format("%02d:%02d", minutes, seconds),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = if (isPomodoroRunning) StatusSuccess else IndigoPrimary
                                )
                            }
                        }
                    }

                    // Subjects Shortcut
                    IconButton(
                        onClick = { currentScreen = ScreenTab.SUBJECTS },
                        modifier = Modifier.testTag("topbar_subjects_button")
                    ) {
                        Icon(
                            imageVector = if (currentScreen == ScreenTab.SUBJECTS) Icons.Filled.MenuBook else Icons.Outlined.MenuBook,
                            contentDescription = "Subjects",
                            tint = if (currentScreen == ScreenTab.SUBJECTS) IndigoPrimary else MaterialTheme.colorScheme.onSurface
                        )
                    }

                    // Analytics Shortcut
                    IconButton(
                        onClick = { currentScreen = ScreenTab.ANALYTICS },
                        modifier = Modifier.testTag("topbar_analytics_button")
                    ) {
                        Icon(
                            imageVector = if (currentScreen == ScreenTab.ANALYTICS) Icons.Filled.BarChart else Icons.Outlined.BarChart,
                            contentDescription = "Analytics",
                            tint = if (currentScreen == ScreenTab.ANALYTICS) IndigoPrimary else MaterialTheme.colorScheme.onSurface
                        )
                    }

                    // Settings Shortcut
                    IconButton(
                        onClick = { currentScreen = ScreenTab.SETTINGS },
                        modifier = Modifier.testTag("topbar_settings_button")
                    ) {
                        Icon(
                            imageVector = if (currentScreen == ScreenTab.SETTINGS) Icons.Filled.Settings else Icons.Outlined.Settings,
                            contentDescription = "Settings",
                            tint = if (currentScreen == ScreenTab.SETTINGS) IndigoPrimary else MaterialTheme.colorScheme.onSurface
                        )
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        },
        bottomBar = {
            NavigationBar(
                windowInsets = WindowInsets.navigationBars,
                containerColor = MaterialTheme.colorScheme.surface,
                modifier = Modifier.testTag("bottom_nav_bar")
            ) {
                // 1. Dashboard
                NavigationBarItem(
                    selected = currentScreen == ScreenTab.DASHBOARD,
                    onClick = { currentScreen = ScreenTab.DASHBOARD },
                    icon = {
                        Icon(
                            imageVector = if (currentScreen == ScreenTab.DASHBOARD) Icons.Filled.Dashboard else Icons.Outlined.Dashboard,
                            contentDescription = "Dashboard"
                        )
                    },
                    label = { Text("Dashboard", fontSize = 10.sp) },
                    modifier = Modifier.testTag("nav_dashboard")
                )

                // 2. Planner
                NavigationBarItem(
                    selected = currentScreen == ScreenTab.PLANNER,
                    onClick = { currentScreen = ScreenTab.PLANNER },
                    icon = {
                        Icon(
                            imageVector = if (currentScreen == ScreenTab.PLANNER) Icons.Filled.CalendarMonth else Icons.Outlined.CalendarMonth,
                            contentDescription = "Planner"
                        )
                    },
                    label = { Text("Planner", fontSize = 10.sp) },
                    modifier = Modifier.testTag("nav_planner")
                )

                // 3. Tasks
                NavigationBarItem(
                    selected = currentScreen == ScreenTab.TASKS,
                    onClick = { currentScreen = ScreenTab.TASKS },
                    icon = {
                        Icon(
                            imageVector = if (currentScreen == ScreenTab.TASKS) Icons.Filled.Checklist else Icons.Outlined.Checklist,
                            contentDescription = "Tasks"
                        )
                    },
                    label = { Text("Tasks", fontSize = 10.sp) },
                    modifier = Modifier.testTag("nav_tasks")
                )

                // 4. Backlogs (with active badge)
                NavigationBarItem(
                    selected = currentScreen == ScreenTab.BACKLOGS,
                    onClick = { currentScreen = ScreenTab.BACKLOGS },
                    icon = {
                        BadgedBox(
                            badge = {
                                if (activeBacklogsCount > 0) {
                                    Badge(containerColor = StatusCritical) {
                                        Text("$activeBacklogsCount")
                                    }
                                }
                            }
                        ) {
                            Icon(
                                imageVector = if (currentScreen == ScreenTab.BACKLOGS) Icons.Filled.WarningAmber else Icons.Outlined.WarningAmber,
                                contentDescription = "Backlogs"
                            )
                        }
                    },
                    label = { Text("Backlogs", fontSize = 10.sp) },
                    modifier = Modifier.testTag("nav_backlogs")
                )

                // 5. AI Mentor
                NavigationBarItem(
                    selected = currentScreen == ScreenTab.AI_MENTOR,
                    onClick = { currentScreen = ScreenTab.AI_MENTOR },
                    icon = {
                        Icon(
                            imageVector = if (currentScreen == ScreenTab.AI_MENTOR) Icons.Filled.AutoAwesome else Icons.Outlined.AutoAwesome,
                            contentDescription = "AI Mentor",
                            tint = if (currentScreen == ScreenTab.AI_MENTOR) CyanSecondary else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    },
                    label = { Text("AI Mentor", fontSize = 10.sp) },
                    modifier = Modifier.testTag("nav_ai_mentor")
                )
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            val allLoggedTaskIds = remember(studyLogs) {
                studyLogs.mapNotNull { it.taskId }.toHashSet()
            }
            val loggedMinutesByTaskId = remember(studyLogs) {
                studyLogs
                    .filter { it.taskId != null }
                    .groupBy { it.taskId!! }
                    .mapValues { (_, logs) -> logs.sumOf { it.sessionMinutes.coerceAtLeast(0) } }
            }
            when (currentScreen) {
                ScreenTab.DASHBOARD -> DashboardScreen(
                    profile = profile,
                    tasks = tasksForToday,
                    todayStudyLogs = todayStudyLogs,
                    allLoggedTaskIds = allLoggedTaskIds,
                    loggedMinutesByTaskId = loggedMinutesByTaskId,
                    backlogs = backlogs,
                    chapters = chapters,
                    onToggleTask = { viewModel.toggleTask(it) },
                    onStartPomodoro = {
                        viewModel.startPomodoroForTask(it)
                        showPomodoroDialog = true
                    },
                    onNavigateToBacklogs = { currentScreen = ScreenTab.BACKLOGS },
                    onNavigateToAiMentor = { currentScreen = ScreenTab.AI_MENTOR },
                    onNavigateToPlanner = { currentScreen = ScreenTab.PLANNER },
                    onAddTaskClick = { viewModel.openCreateTaskDialog(date = todayDate) }
                )

                ScreenTab.PLANNER -> PlannerScreen(
                    selectedDate = selectedDate,
                    onSelectDate = { viewModel.setSelectedDate(it) },
                    tasks = tasksForDate,
                    loggedMinutesByTaskId = loggedMinutesByTaskId,
                    onToggleTask = { viewModel.toggleTask(it) },
                    onStartPomodoro = {
                        viewModel.startPomodoroForTask(it)
                        showPomodoroDialog = true
                    },
                    onAddTaskClick = { viewModel.openCreateTaskDialog(date = selectedDate) },
                    onAddTaskAtSlot = { date, time ->
                        viewModel.openCreateTaskDialog(date = date, time = time)
                    },
                    onEditTask = { task ->
                        viewModel.openEditTaskDialog(task)
                    }
                )

                ScreenTab.TASKS -> TasksScreen(
                    tasks = allTasks,
                    subjects = subjects,
                    loggedMinutesByTaskId = loggedMinutesByTaskId,
                    onToggleTask = { viewModel.toggleTask(it) },
                    onDeleteTask = { viewModel.deleteTask(it) },
                    onStartPomodoro = {
                        viewModel.startPomodoroForTask(it)
                        showPomodoroDialog = true
                    },
                    onOpenCreateTask = {
                        viewModel.openCreateTaskDialog(date = selectedDate)
                    },
                    onEditTask = { task ->
                        viewModel.openEditTaskDialog(task)
                    }
                )

                ScreenTab.SUBJECTS -> SubjectsScreen(
                    subjects = subjects,
                    chapters = chapters,
                    onUpdateChapterProgress = { chapter, status, conf ->
                        viewModel.updateChapterProgress(chapter, status, conf)
                    }
                )

                ScreenTab.BACKLOGS -> BacklogScreen(
                    backlogs = backlogs,
                    subjects = subjects,
                    productiveTimeSlotsCsv = profile?.productiveTimeSlots.orEmpty(),
                    dailyBufferHours = backlogDailyBufferHours,
                    onDailyBufferHoursChange = { viewModel.setBacklogDailyBufferHours(it) },
                    generatedPlan = generatedRecoveryPlan,
                    isAiLoading = isAiLoading,
                    isCommittingPlan = isCommittingPlan,
                    commitResult = backlogCommitResult,
                    onGeneratePlan = { viewModel.generateBacklogRecoveryPlan() },
                    onDismissPlan = { viewModel.dismissRecoveryPlan() },
                    onDismissCommitFeedback = { viewModel.dismissBacklogCommitFeedback() },
                    onApplyPlan = {
                        viewModel.applyRecoveryPlan {
                            currentScreen = ScreenTab.PLANNER
                        }
                    },
                    onClearBacklog = { viewModel.markBacklogCleared(it) },
                    onAddBacklog = { sub, ch, topic, urg, diff, hrs, reason ->
                        viewModel.addBacklog(sub, ch, topic, urg, diff, hrs, reason)
                    }
                )

                ScreenTab.AI_MENTOR -> AiMentorScreen(
                    messages = chatMessages,
                    isAiLoading = isAiLoading,
                    onSendMessage = { viewModel.sendChatMessage(it) },
                    onClearChat = { viewModel.clearChat() }
                )

                ScreenTab.ANALYTICS -> AnalyticsScreen(
                    profile = profile,
                    subjects = subjects,
                    chapters = chapters,
                    tasks = allTasks,
                    studyLogs = studyLogs,
                    todayDate = todayDate
                )

                ScreenTab.SETTINGS -> SettingsScreen(
                    profile = profile,
                    onUpdateProfile = {
                        viewModel.updateProfileSettings(
                            displayName = it.displayName,
                            schoolOrCoaching = it.schoolOrCoaching,
                            dailyHours = it.dailyTargetHours
                        )
                    },
                    onResetOnboarding = {
                        viewModel.resetOnboarding()
                    },
                    themeMode = themeMode,
                    onSelectThemeMode = { mode ->
                        viewModel.setThemeMode(mode)
                    },
                    isExportingData = isExportingData,
                    isExportPickerPending = isExportPickerPending,
                    exportResult = exportResult,
                    onRequestExport = {
                        viewModel.requestExportLaunch()?.let { suggestedName ->
                            runCatching {
                                createDocumentLauncher.launch(suggestedName)
                            }.onFailure { throwable ->
                                viewModel.onExportPickerLaunchFailed(
                                    "Unable to open file picker: ${throwable.message ?: "no document picker available"}."
                                )
                            }
                        }
                    },
                    onDismissExportFeedback = { viewModel.dismissExportFeedback() }
                )
            }
        }
    }

    // Task Create / Edit Dialog
    taskDialogState?.let { dialogState ->
        TaskEditorDialog(
            subjects = subjects,
            initialDate = dialogState.initialDate,
            initialTime = dialogState.initialTime,
            editingTask = dialogState.editingTask,
            onDismiss = { viewModel.dismissTaskDialog() },
            onConfirm = { valid -> viewModel.saveTaskFromDialog(valid) }
        )
    }

    // Pomodoro Session Dialog
    if (showPomodoroDialog) {
        PomodoroDialog(
            task = activePomodoroTask,
            activeSubjectId = activePomodoroSubjectId,
            remainingSeconds = pomodoroRemainingSeconds,
            totalSeconds = pomodoroTotalSeconds,
            isRunning = isPomodoroRunning,
            onTogglePause = { viewModel.togglePomodoroPause() },
            onReset = { viewModel.resetPomodoro() },
            onFinish = {
                viewModel.finishPomodoroSession()
                showPomodoroDialog = false
            },
            onDismiss = {
                showPomodoroDialog = false
            },
            onDismissSession = {
                viewModel.dismissPomodoro()
                showPomodoroDialog = false
            }
        )
    }
}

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
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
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
import com.example.data.db.MutationResult
import com.example.data.model.TaskEntity
import com.example.data.repository.BacklogRecoveryManager
import com.example.ui.components.ImportPreviewDialog
import com.example.ui.components.TaskEditorDialog
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import com.example.ui.screens.*
import com.example.ui.theme.CyanSecondary
import com.example.ui.theme.IndigoPrimary
import com.example.ui.theme.MyApplicationTheme
import com.example.ui.theme.StatusCritical
import com.example.ui.theme.StatusSuccess
import com.example.viewmodel.StudyImportUiState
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
    val uiState by viewModel.uiSnapshotState.collectAsStateWithLifecycle()
    val snapshot = uiState.snapshot
    val profile = snapshot?.userProfile
    val displayedGeneration = uiState.displayedGeneration
    val todayDate = uiState.todayDate
    val selectedDate = uiState.selectedDate
    val isAiLoading by viewModel.isAiLoading.collectAsStateWithLifecycle()
    val aiMentorError by viewModel.aiMentorError.collectAsStateWithLifecycle()
    val pendingChatPrompt by viewModel.pendingChatPrompt.collectAsStateWithLifecycle()
    val failedChatPrompt by viewModel.failedChatPrompt.collectAsStateWithLifecycle()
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
    val isSavingPomodoro by viewModel.isSavingPomodoro.collectAsStateWithLifecycle()
    val pomodoroSaveError by viewModel.pomodoroSaveError.collectAsStateWithLifecycle()
    val pomodoroCloseDialogEvent by viewModel.pomodoroCloseDialogEvent.collectAsStateWithLifecycle()
    val taskDialogState by viewModel.taskDialogState.collectAsStateWithLifecycle()
    val backlogDialogState by viewModel.backlogDialogState.collectAsStateWithLifecycle()
    val onboardingState by viewModel.onboardingState.collectAsStateWithLifecycle()
    val onboardingCompletedEvent by viewModel.onboardingCompletedEvent.collectAsStateWithLifecycle()
    val settingsState by viewModel.settingsState.collectAsStateWithLifecycle()
    val settingsSavedEvent by viewModel.settingsSavedEvent.collectAsStateWithLifecycle()
    val tasksFilterState by viewModel.tasksFilterState.collectAsStateWithLifecycle()
    val subjectsFilterState by viewModel.subjectsFilterState.collectAsStateWithLifecycle()
    val isExportingData by viewModel.isExportingData.collectAsStateWithLifecycle()
    val isExportPickerPending by viewModel.isExportPickerPending.collectAsStateWithLifecycle()
    val exportResult by viewModel.exportResult.collectAsStateWithLifecycle()
    val importUiState by viewModel.importUiState.collectAsStateWithLifecycle()
    val mutationRejectionNotice by viewModel.mutationRejectionNotice.collectAsStateWithLifecycle()
    val chapterUpdateErrorNotice by viewModel.chapterUpdateErrorNotice.collectAsStateWithLifecycle()
    val taskUpdateErrorNotice by viewModel.taskUpdateErrorNotice.collectAsStateWithLifecycle()
    val backlogUpdateErrorNotice by viewModel.backlogUpdateErrorNotice.collectAsStateWithLifecycle()
    val isImportModalOrTransitionActive = isImportOwningModalUi(
        importUiState = importUiState,
        isImportInProgress = uiState.isImportInProgress
    )

    val snackbarHostState = remember { SnackbarHostState() }
    val appContext = LocalContext.current

    val createDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri != null) {
            viewModel.exportStudyDataToUri(uri)
        } else {
            viewModel.onExportDestinationCancelled()
        }
    }

    val openDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            viewModel.stageImportFromUri(uri)
        } else {
            viewModel.onImportPickerCancelled()
        }
    }

    var currentScreen by rememberSaveable { mutableStateOf(ScreenTab.DASHBOARD) }
    var pendingSettingsNavAction by rememberSaveable { mutableStateOf<String?>(null) }
    var showPomodoroDialog by rememberSaveable { mutableStateOf(false) }
    var lastAutoOpenedPomodoroTaskId by rememberSaveable { mutableStateOf<Long?>(null) }

    val lifecycleOwner = LocalLifecycleOwner.current

    // Refresh todayDate, streaks, and deadline-based Pomodoro countdown whenever the app resumes
    DisposableEffect(lifecycleOwner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            if (StudyViewModel.shouldRefreshOnLifecycleEvent(event)) {
                viewModel.refreshTodayDate()
                viewModel.refreshPomodoroCountdown()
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

    // Surface coordinator mutation rejections once per event ID without dropping unacknowledged notices on recreation.
    LaunchedEffect(mutationRejectionNotice?.eventId) {
        val notice = mutationRejectionNotice ?: return@LaunchedEffect
        val message = formatMutationRejectionMessage(appContext, notice.rejection)
        snackbarHostState.currentSnackbarData?.dismiss()
        snackbarHostState.showSnackbar(
            message = message,
            actionLabel = appContext.getString(R.string.snackbar_action_dismiss),
            duration = SnackbarDuration.Short
        )
        viewModel.acknowledgeMutationRejectionNotice(notice.eventId)
    }

    LaunchedEffect(chapterUpdateErrorNotice?.eventId) {
        val notice = chapterUpdateErrorNotice ?: return@LaunchedEffect
        snackbarHostState.currentSnackbarData?.dismiss()
        snackbarHostState.showSnackbar(
            message = notice.message,
            actionLabel = appContext.getString(R.string.snackbar_action_dismiss),
            duration = SnackbarDuration.Short
        )
        viewModel.acknowledgeChapterUpdateError(notice.eventId)
    }

    LaunchedEffect(taskUpdateErrorNotice?.eventId) {
        val notice = taskUpdateErrorNotice ?: return@LaunchedEffect
        snackbarHostState.currentSnackbarData?.dismiss()
        snackbarHostState.showSnackbar(
            message = notice.message,
            actionLabel = appContext.getString(R.string.snackbar_action_dismiss),
            duration = SnackbarDuration.Short
        )
        viewModel.acknowledgeTaskUpdateError(notice.eventId)
    }

    LaunchedEffect(backlogUpdateErrorNotice?.eventId) {
        val notice = backlogUpdateErrorNotice ?: return@LaunchedEffect
        snackbarHostState.currentSnackbarData?.dismiss()
        snackbarHostState.showSnackbar(
            message = notice.message,
            actionLabel = appContext.getString(R.string.snackbar_action_dismiss),
            duration = SnackbarDuration.Short
        )
        viewModel.acknowledgeBacklogUpdateError(notice.eventId)
    }

    // Suppress Pomodoro dialog cleanly whenever Import owns modal or transition UI (without cancelling paused timer state).
    LaunchedEffect(isImportModalOrTransitionActive) {
        if (isImportModalOrTransitionActive) {
            showPomodoroDialog = false
        }
    }

    val hasInProgressPomodoroSession = StudyViewModel.isPomodoroSessionVisible(
        hasActiveSession = hasActivePomodoroSession,
        isRunning = isPomodoroRunning,
        activeTask = activePomodoroTask,
        remainingSeconds = pomodoroRemainingSeconds,
        totalSeconds = pomodoroTotalSeconds
    )

    // Prevent orphan Pomodoro dialog after process death when no active session exists.
    LaunchedEffect(hasInProgressPomodoroSession) {
        if (!hasInProgressPomodoroSession && showPomodoroDialog) {
            showPomodoroDialog = false
        }
    }

    // Close Pomodoro dialog only after ViewModel confirms Finish completed or required no DB write.
    var lastHandledPomodoroCloseEvent by remember(viewModel) { mutableStateOf(pomodoroCloseDialogEvent) }
    LaunchedEffect(pomodoroCloseDialogEvent) {
        if (pomodoroCloseDialogEvent > lastHandledPomodoroCloseEvent) {
            lastHandledPomodoroCloseEvent = pomodoroCloseDialogEvent
            showPomodoroDialog = false
        }
    }

    // Auto-open dialog once per active Pomodoro task without reopening minimized sessions across recreation.
    LaunchedEffect(activePomodoroTask?.id, hasActivePomodoroSession, isImportModalOrTransitionActive) {
        val task = activePomodoroTask
        if (!hasActivePomodoroSession) {
            lastAutoOpenedPomodoroTaskId = null
        } else if (task != null && !isImportModalOrTransitionActive && lastAutoOpenedPomodoroTaskId != task.id) {
            lastAutoOpenedPomodoroTaskId = task.id
            showPomodoroDialog = true
        }
    }

    // Navigate to Dashboard only after ViewModel confirms onboarding persistence succeeded.
    var lastHandledOnboardingCompletedEvent by remember(viewModel) { mutableStateOf(onboardingCompletedEvent) }
    LaunchedEffect(onboardingCompletedEvent) {
        if (onboardingCompletedEvent > lastHandledOnboardingCompletedEvent) {
            lastHandledOnboardingCompletedEvent = onboardingCompletedEvent
            currentScreen = ScreenTab.DASHBOARD
        }
    }

    // Surface Settings save confirmation strictly after ViewModel confirms Room persistence succeeded.
    var lastHandledSettingsSavedEvent by remember(viewModel) { mutableStateOf(settingsSavedEvent) }
    LaunchedEffect(settingsSavedEvent) {
        if (settingsSavedEvent > lastHandledSettingsSavedEvent) {
            lastHandledSettingsSavedEvent = settingsSavedEvent
            snackbarHostState.currentSnackbarData?.dismiss()
            snackbarHostState.showSnackbar(
                message = "Profile changes saved.",
                actionLabel = appContext.getString(R.string.snackbar_action_dismiss),
                duration = SnackbarDuration.Short
            )
        }
    }

    // Loading Gate while initial Room profile seeds/loads
    if (snapshot == null || profile == null || displayedGeneration == null) {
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
    if (!profile.onboardingCompleted) {
        // Block back press only while a save is actively committing; never mutate hidden tab state.
        BackHandler(enabled = onboardingState?.isSaving == true) {}

        val activeOnboardingState = onboardingState
        if (activeOnboardingState == null) {
            LaunchedEffect(profile.id, profile.onboardingCompleted) {
                viewModel.ensureOnboardingDraftInitialized()
            }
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

        Box(modifier = Modifier.fillMaxSize()) {
            OnboardingScreen(
                state = activeOnboardingState,
                onNameChange = viewModel::updateOnboardingName,
                onGradeChange = viewModel::updateOnboardingGrade,
                onStreamChange = viewModel::updateOnboardingStream,
                onToggleExam = viewModel::toggleOnboardingExam,
                onYearChange = viewModel::updateOnboardingTargetYear,
                onDailyHoursChange = viewModel::updateOnboardingDailyHours,
                onCoachingChange = viewModel::updateOnboardingCoaching,
                onSubmit = viewModel::submitOnboarding,
                onRetry = viewModel::retryOnboardingSave
            )
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .navigationBarsPadding()
                    .imePadding()
                    .testTag("mutation_rejection_snackbar_host")
            )
        }
        return
    }

    val isSettingsBusy = currentScreen == ScreenTab.SETTINGS &&
        (settingsState?.isSaving == true || settingsState?.isResettingOnboarding == true)
    val isSettingsDirty = currentScreen == ScreenTab.SETTINGS &&
        settingsState?.isDirty == true &&
        settingsState?.isSessionInvalidated == false

    fun requestNavigation(target: ScreenTab) {
        if (target == currentScreen) return
        if (currentScreen == ScreenTab.SETTINGS) {
            if (isSettingsBusy) return
            if (isSettingsDirty) {
                pendingSettingsNavAction = "TAB:${target.name}"
                viewModel.setSettingsDiscardConfirmationVisible(true)
                return
            }
            viewModel.clearSettingsSessionIfClean()
        }
        currentScreen = target
    }

    fun requestResetOnboardingFromUi() {
        if (isSettingsBusy) return
        if (settingsState?.isDirty == true && settingsState?.isSessionInvalidated == false) {
            pendingSettingsNavAction = "RESET_ONBOARDING"
            viewModel.setSettingsDiscardConfirmationVisible(true)
            return
        }
        viewModel.requestResetOnboardingFromSettings()
    }

    // Android Hardware / Gesture Back Handling (only active outside the Onboarding gate)
    BackHandler(enabled = currentScreen != ScreenTab.DASHBOARD || isSettingsBusy) {
        requestNavigation(ScreenTab.DASHBOARD)
    }

    val activeBacklogsCount = uiState.activeBacklogsCount

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .testTag("main_app_scaffold"),
        snackbarHost = {
            SnackbarHost(
                hostState = snackbarHostState,
                modifier = Modifier.testTag("mutation_rejection_snackbar_host")
            )
        },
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
                    if (hasInProgressPomodoroSession) {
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
                                .clickable(enabled = !isImportModalOrTransitionActive) {
                                    if (!isImportModalOrTransitionActive) {
                                        showPomodoroDialog = true
                                    }
                                }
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
                        onClick = { requestNavigation(ScreenTab.SUBJECTS) },
                        modifier = Modifier.testTag("topbar_subjects_button")
                    ) {
                        Icon(
                            imageVector = if (currentScreen == ScreenTab.SUBJECTS) Icons.AutoMirrored.Filled.MenuBook else Icons.AutoMirrored.Outlined.MenuBook,
                            contentDescription = "Subjects",
                            tint = if (currentScreen == ScreenTab.SUBJECTS) IndigoPrimary else MaterialTheme.colorScheme.onSurface
                        )
                    }

                    // Analytics Shortcut
                    IconButton(
                        onClick = { requestNavigation(ScreenTab.ANALYTICS) },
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
                        onClick = { requestNavigation(ScreenTab.SETTINGS) },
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
                    onClick = { requestNavigation(ScreenTab.DASHBOARD) },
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
                    onClick = { requestNavigation(ScreenTab.PLANNER) },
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
                    onClick = { requestNavigation(ScreenTab.TASKS) },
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
                    onClick = { requestNavigation(ScreenTab.BACKLOGS) },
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
                    onClick = { requestNavigation(ScreenTab.AI_MENTOR) },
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
            when (currentScreen) {
                ScreenTab.DASHBOARD -> DashboardScreen(
                    profile = profile,
                    tasks = uiState.tasksForToday,
                    todayStudyLogs = uiState.studyLogsForToday,
                    allLoggedTaskIds = uiState.allLoggedTaskIds,
                    loggedMinutesByTaskId = uiState.loggedMinutesByTaskId,
                    backlogs = snapshot.backlogs,
                    chapters = snapshot.chapters,
                    onToggleTask = { taskId ->
                        dispatchWithDisplayedGeneration(displayedGeneration) { gen ->
                            viewModel.toggleTask(taskId, expectedGeneration = gen)
                        }
                    },
                    onStartPomodoro = { task ->
                        dispatchWithDisplayedGeneration(displayedGeneration) { gen ->
                            viewModel.startPomodoroForTask(task, expectedGeneration = gen)
                            if (viewModel.hasActivePomodoroSession.value && !isImportModalOrTransitionActive) {
                                lastAutoOpenedPomodoroTaskId = viewModel.activePomodoroTask.value?.id
                                showPomodoroDialog = true
                            }
                        }
                    },
                    onNavigateToBacklogs = { currentScreen = ScreenTab.BACKLOGS },
                    onNavigateToAiMentor = { currentScreen = ScreenTab.AI_MENTOR },
                    onNavigateToPlanner = { currentScreen = ScreenTab.PLANNER },
                    onAddTaskClick = {
                        dispatchWithDisplayedGeneration(displayedGeneration) { gen ->
                            viewModel.openCreateTaskDialog(expectedGeneration = gen, date = todayDate)
                        }
                    }
                )

                ScreenTab.PLANNER -> PlannerScreen(
                    selectedDate = selectedDate,
                    todayDate = todayDate,
                    onSelectDate = { viewModel.setSelectedDate(it) },
                    tasks = uiState.tasksForSelectedDate,
                    loggedMinutesByTaskId = uiState.loggedMinutesByTaskId,
                    onToggleTask = { taskId ->
                        dispatchWithDisplayedGeneration(displayedGeneration) { gen ->
                            viewModel.toggleTask(taskId, expectedGeneration = gen)
                        }
                    },
                    onStartPomodoro = { task ->
                        dispatchWithDisplayedGeneration(displayedGeneration) { gen ->
                            viewModel.startPomodoroForTask(task, expectedGeneration = gen)
                            if (viewModel.hasActivePomodoroSession.value && !isImportModalOrTransitionActive) {
                                lastAutoOpenedPomodoroTaskId = viewModel.activePomodoroTask.value?.id
                                showPomodoroDialog = true
                            }
                        }
                    },
                    onAddTaskClick = {
                        dispatchWithDisplayedGeneration(displayedGeneration) { gen ->
                            viewModel.openCreateTaskDialog(expectedGeneration = gen, date = selectedDate)
                        }
                    },
                    onAddTaskAtSlot = { date, time ->
                        dispatchWithDisplayedGeneration(displayedGeneration) { gen ->
                            viewModel.openCreateTaskDialog(
                                expectedGeneration = gen,
                                date = date,
                                time = time
                            )
                        }
                    },
                    onEditTask = { task ->
                        dispatchWithDisplayedGeneration(displayedGeneration) { gen ->
                            viewModel.openEditTaskDialog(task, expectedGeneration = gen)
                        }
                    }
                )

                ScreenTab.TASKS -> TasksScreen(
                    tasks = uiState.allTasks,
                    subjects = snapshot.subjects,
                    loggedMinutesByTaskId = uiState.loggedMinutesByTaskId,
                    selectedCategory = tasksFilterState.selectedCategory,
                    selectedSubjectId = tasksFilterState.selectedSubjectId,
                    onSelectCategory = { viewModel.setTasksCategoryFilter(it) },
                    onSelectSubject = { viewModel.setTasksSubjectFilter(it) },
                    onClearFilters = { viewModel.clearTasksFilters() },
                    onToggleTask = { taskId ->
                        dispatchWithDisplayedGeneration(displayedGeneration) { gen ->
                            viewModel.toggleTask(taskId, expectedGeneration = gen)
                        }
                    },
                    onDeleteTask = { taskId ->
                        dispatchWithDisplayedGeneration(displayedGeneration) { gen ->
                            viewModel.deleteTask(taskId, expectedGeneration = gen)
                        }
                    },
                    onStartPomodoro = { task ->
                        dispatchWithDisplayedGeneration(displayedGeneration) { gen ->
                            viewModel.startPomodoroForTask(task, expectedGeneration = gen)
                            if (viewModel.hasActivePomodoroSession.value && !isImportModalOrTransitionActive) {
                                lastAutoOpenedPomodoroTaskId = viewModel.activePomodoroTask.value?.id
                                showPomodoroDialog = true
                            }
                        }
                    },
                    onOpenCreateTask = {
                        dispatchWithDisplayedGeneration(displayedGeneration) { gen ->
                            viewModel.openCreateTaskDialog(expectedGeneration = gen, date = selectedDate)
                        }
                    },
                    onEditTask = { task ->
                        dispatchWithDisplayedGeneration(displayedGeneration) { gen ->
                            viewModel.openEditTaskDialog(task, expectedGeneration = gen)
                        }
                    }
                )

                ScreenTab.SUBJECTS -> SubjectsScreen(
                    subjects = snapshot.subjects,
                    chapters = snapshot.chapters,
                    selectedSubjectId = subjectsFilterState.selectedSubjectId,
                    selectedClassLevel = subjectsFilterState.selectedClassLevel,
                    onSelectSubject = { viewModel.setSubjectsFilterSubject(it) },
                    onSelectClassLevel = { viewModel.setSubjectsClassLevelFilter(it) },
                    onSetChapterConfidence = { chapterId, confidence ->
                        dispatchWithDisplayedGeneration(displayedGeneration) { gen ->
                            viewModel.setChapterConfidence(
                                chapterId = chapterId,
                                confidence = confidence,
                                expectedGeneration = gen
                            )
                        }
                    },
                    onAdvanceChapterStatus = { chapterId ->
                        dispatchWithDisplayedGeneration(displayedGeneration) { gen ->
                            viewModel.advanceChapterStatus(
                                chapterId = chapterId,
                                expectedGeneration = gen
                            )
                        }
                    }
                )

                ScreenTab.BACKLOGS -> BacklogScreen(
                    backlogs = snapshot.backlogs,
                    subjects = snapshot.subjects,
                    productiveTimeSlotsCsv = profile.productiveTimeSlots,
                    dailyBufferHours = backlogDailyBufferHours,
                    onDailyBufferHoursChange = { viewModel.setBacklogDailyBufferHours(it) },
                    generatedPlan = generatedRecoveryPlan,
                    isAiLoading = isAiLoading,
                    isCommittingPlan = isCommittingPlan,
                    commitResult = backlogCommitResult,
                    onGeneratePlan = {
                        dispatchWithDisplayedGeneration(displayedGeneration) { gen ->
                            viewModel.generateBacklogRecoveryPlan(expectedGeneration = gen)
                        }
                    },
                    onDismissPlan = { viewModel.dismissRecoveryPlan() },
                    onDismissCommitFeedback = { viewModel.dismissBacklogCommitFeedback() },
                    onApplyPlan = {
                        viewModel.applyRecoveryPlan {
                            currentScreen = ScreenTab.PLANNER
                        }
                    },
                    onClearBacklog = { backlogId ->
                        dispatchWithDisplayedGeneration(displayedGeneration) { gen ->
                            viewModel.markBacklogCleared(backlogId, expectedGeneration = gen)
                        }
                    },
                    onOpenAddBacklogDialog = {
                        dispatchWithDisplayedGeneration(displayedGeneration) { gen ->
                            viewModel.openAddBacklogDialog(expectedGeneration = gen)
                        }
                    }
                )

                ScreenTab.AI_MENTOR -> AiMentorScreen(
                    messages = snapshot.chatMessages,
                    isAiLoading = isAiLoading,
                    aiMentorError = aiMentorError,
                    pendingChatPrompt = pendingChatPrompt,
                    failedChatPrompt = failedChatPrompt,
                    onSendMessage = { text ->
                        dispatchWithDisplayedGeneration(displayedGeneration) { gen ->
                            viewModel.sendChatMessage(text, expectedGeneration = gen)
                        }
                    },
                    onRetryFailedMessage = {
                        dispatchWithDisplayedGeneration(displayedGeneration) { gen ->
                            viewModel.retryFailedChatMessage(expectedGeneration = gen)
                        }
                    },
                    onDismissError = { viewModel.dismissAiMentorError() },
                    onDismissFailedPrompt = { viewModel.dismissFailedChatPrompt() },
                    onClearChat = {
                        dispatchWithDisplayedGeneration(displayedGeneration) { gen ->
                            viewModel.clearChat(expectedGeneration = gen)
                        }
                    },
                    isImportInProgress = uiState.isImportInProgress
                )

                ScreenTab.ANALYTICS -> AnalyticsScreen(
                    profile = profile,
                    subjects = snapshot.subjects,
                    chapters = snapshot.chapters,
                    tasks = uiState.allTasks,
                    studyLogs = snapshot.studyLogs,
                    todayDate = todayDate
                )

                ScreenTab.SETTINGS -> {
                    LaunchedEffect(currentScreen, profile.id) {
                        viewModel.ensureSettingsDraftInitialized()
                    }
                    SettingsScreen(
                        profile = profile,
                        onUpdateProfile = { updatedProfile ->
                            dispatchWithDisplayedGeneration(displayedGeneration) { gen ->
                                viewModel.updateProfileSettings(
                                    displayName = updatedProfile.displayName,
                                    schoolOrCoaching = updatedProfile.schoolOrCoaching,
                                    dailyHours = updatedProfile.dailyTargetHours,
                                    expectedGeneration = gen
                                )
                            }
                        },
                        onResetOnboarding = { requestResetOnboardingFromUi() },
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
                        onDismissExportFeedback = { viewModel.dismissExportFeedback() },
                        importUiState = importUiState,
                        isImportInProgress = uiState.isImportInProgress,
                        isPomodoroSessionActive = hasInProgressPomodoroSession,
                        onRequestImport = {
                            if (viewModel.requestImportLaunch()) {
                                runCatching {
                                    openDocumentLauncher.launch(StudyViewModel.SUPPORTED_IMPORT_MIME_TYPES)
                                }.onFailure { throwable ->
                                    viewModel.onImportPickerLaunchFailed(
                                        "Unable to open file picker: ${throwable.message ?: "no document picker available"}."
                                    )
                                }
                            }
                        },
                        onCancelActiveImport = { viewModel.cancelActiveImport() },
                        onRetryImport = {
                            dispatchWithDisplayedGeneration(displayedGeneration) { gen ->
                                viewModel.retryStagedImport(expectedGeneration = gen)
                            }
                        },
                        onDismissImportFeedback = { viewModel.dismissImportFeedback() },
                        settingsState = settingsState,
                        onSettingsNameChange = viewModel::updateSettingsName,
                        onSettingsCoachingChange = viewModel::updateSettingsCoaching,
                        onSettingsDailyHoursChange = viewModel::updateSettingsDailyHours,
                        onSaveSettings = viewModel::submitSettingsProfile,
                        onRetrySettingsSave = viewModel::retrySettingsSave,
                        onReloadLatestSettings = viewModel::restartSettingsFromLatestProfile
                    )
                }
            }
        }
    }

    if (currentScreen == ScreenTab.SETTINGS && settingsState?.showDiscardConfirmation == true) {
        val pendingAction = pendingSettingsNavAction
        val isResetConfirm = pendingAction == "RESET_ONBOARDING"
        AlertDialog(
            onDismissRequest = {
                pendingSettingsNavAction = null
                viewModel.setSettingsDiscardConfirmationVisible(false)
            },
            title = {
                Text(
                    text = if (isResetConfirm) "Discard changes and reset onboarding?" else "Discard unsaved changes?"
                )
            },
            text = {
                Text(
                    text = if (isResetConfirm) {
                        "You have unsaved profile edits. Resetting onboarding will discard them once reset completes."
                    } else {
                        "You have unsaved profile edits in Settings. Discard them and leave this screen?"
                    }
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val action = pendingSettingsNavAction
                        pendingSettingsNavAction = null
                        if (action == "RESET_ONBOARDING") {
                            viewModel.requestResetOnboardingFromSettings()
                        } else {
                            if (viewModel.discardSettingsDraft()) {
                                val target = action
                                    ?.takeIf { it.startsWith("TAB:") }
                                    ?.removePrefix("TAB:")
                                    ?.let { name -> runCatching { ScreenTab.valueOf(name) }.getOrNull() }
                                    ?: ScreenTab.DASHBOARD
                                currentScreen = target
                            }
                        }
                    },
                    modifier = Modifier.testTag("settings_discard_confirm_button")
                ) {
                    Text(if (isResetConfirm) "Reset Onboarding" else "Discard")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        pendingSettingsNavAction = null
                        viewModel.setSettingsDiscardConfirmationVisible(false)
                    },
                    modifier = Modifier.testTag("settings_discard_cancel_button")
                ) {
                    Text("Keep Editing")
                }
            },
            modifier = Modifier.testTag("settings_discard_dialog")
        )
    }

    // Task Create / Edit Dialog
    taskDialogState?.let { dialogState ->
        TaskEditorDialog(
            subjects = snapshot.subjects,
            state = dialogState,
            onTitleChange = viewModel::updateTaskDraftTitle,
            onDescriptionChange = viewModel::updateTaskDraftDescription,
            onSubjectChange = viewModel::updateTaskDraftSubject,
            onTaskTypeChange = viewModel::updateTaskDraftType,
            onPriorityChange = viewModel::updateTaskDraftPriority,
            onDateChange = viewModel::updateTaskDraftDate,
            onStartTimeChange = viewModel::updateTaskDraftStartTime,
            onDurationChange = viewModel::updateTaskDraftDuration,
            onToggleEndTimeRange = viewModel::toggleTaskDraftEndTimeRange,
            onEndTimeChange = viewModel::updateTaskDraftEndTime,
            onDatePickerVisibleChange = viewModel::setTaskDatePickerVisible,
            onStartTimePickerVisibleChange = viewModel::setTaskStartTimePickerVisible,
            onEndTimePickerVisibleChange = viewModel::setTaskEndTimePickerVisible,
            onDismissRequest = viewModel::requestDismissTaskDialog,
            onCancelDiscard = viewModel::cancelDiscardTaskDialog,
            onConfirmDiscard = viewModel::confirmDiscardTaskDialog,
            onSubmit = viewModel::submitTaskDialog
        )
    }

    // Backlog Create Dialog
    backlogDialogState?.let { dialogState ->
        AddBacklogDialog(
            subjects = snapshot.subjects,
            state = dialogState,
            onSubjectChange = viewModel::updateBacklogDraftSubject,
            onChapterChange = viewModel::updateBacklogDraftChapter,
            onTopicChange = viewModel::updateBacklogDraftTopic,
            onUrgencyChange = viewModel::updateBacklogDraftUrgency,
            onDifficultyChange = viewModel::updateBacklogDraftDifficulty,
            onHoursChange = viewModel::updateBacklogDraftEstimatedHours,
            onReasonChange = viewModel::updateBacklogDraftReason,
            onDismissRequest = viewModel::requestDismissBacklogDialog,
            onCancelDiscard = viewModel::cancelDiscardBacklogDialog,
            onConfirmDiscard = viewModel::confirmDiscardBacklogDialog,
            onSubmit = viewModel::submitBacklogDialog
        )
    }

    // Pomodoro Session Dialog (suppressed while Import owns modal or transition UI, or when no active session exists)
    if (showPomodoroDialog && !isImportModalOrTransitionActive && hasInProgressPomodoroSession) {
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
            },
            onDismiss = {
                if (!isSavingPomodoro) {
                    showPomodoroDialog = false
                }
            },
            onDismissSession = {
                if (!isSavingPomodoro) {
                    viewModel.dismissPomodoro()
                    showPomodoroDialog = false
                }
            },
            isSaving = isSavingPomodoro,
            errorMessage = pomodoroSaveError
        )
    }

    // Backup Import Preview Confirmation Dialog (isolated from TaskEditorDialog & PomodoroDialog)
    val previewReadyState = importUiState as? StudyImportUiState.PreviewReady
    if (previewReadyState != null && taskDialogState == null && backlogDialogState == null && !uiState.isImportInProgress) {
        ImportPreviewDialog(
            sessionPreview = previewReadyState.sessionPreview,
            isPomodoroActive = hasInProgressPomodoroSession,
            onConfirm = {
                dispatchWithDisplayedGeneration(displayedGeneration) { gen ->
                    viewModel.confirmStagedImport(expectedGeneration = gen)
                }
            },
            onCancel = { viewModel.cancelPreview() }
        )
    }
}

internal fun isImportOwningModalUi(
    importUiState: StudyImportUiState,
    isImportInProgress: Boolean
): Boolean = importUiState is StudyImportUiState.SelectingFile ||
    importUiState is StudyImportUiState.StagingAndValidating ||
    importUiState is StudyImportUiState.PreviewReady ||
    importUiState is StudyImportUiState.Importing ||
    isImportInProgress

internal fun formatMutationRejectionMessage(
    context: android.content.Context,
    rejection: MutationResult.Rejected
): String = when (rejection) {
    is MutationResult.Rejected.ImportInProgress ->
        context.getString(R.string.mutation_rejected_import_in_progress)
    is MutationResult.Rejected.StaleGeneration ->
        context.getString(R.string.mutation_rejected_stale_generation, rejection.expected)
}

internal inline fun dispatchWithDisplayedGeneration(
    displayedGeneration: Long?,
    action: (Long) -> Unit
): Boolean {
    if (displayedGeneration == null) return false
    action(displayedGeneration)
    return true
}

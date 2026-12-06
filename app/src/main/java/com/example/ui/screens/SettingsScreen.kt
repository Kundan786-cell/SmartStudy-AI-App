package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.data.ai.GeminiClient
import com.example.data.export.CleanupStatus
import com.example.data.export.StudyExportResult
import com.example.data.model.UserProfileEntity
import com.example.data.preferences.ThemeMode
import com.example.ui.components.ImportErrorCard
import com.example.ui.components.formatBackupTimestamp
import com.example.ui.theme.CyanSecondary
import com.example.ui.theme.IndigoPrimary
import com.example.ui.theme.StatusCritical
import com.example.ui.theme.StatusSuccess
import com.example.ui.theme.StatusWarning
import com.example.viewmodel.StudyImportUiState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    profile: UserProfileEntity?,
    onUpdateProfile: (UserProfileEntity) -> Unit,
    onResetOnboarding: () -> Unit,
    themeMode: ThemeMode = ThemeMode.SYSTEM,
    onSelectThemeMode: (ThemeMode) -> Unit = {},
    isExportingData: Boolean = false,
    isExportPickerPending: Boolean = false,
    exportResult: StudyExportResult? = null,
    onRequestExport: () -> Unit = {},
    onDismissExportFeedback: () -> Unit = {},
    importUiState: StudyImportUiState = StudyImportUiState.Idle,
    isImportInProgress: Boolean = false,
    isPomodoroSessionActive: Boolean = false,
    onRequestImport: () -> Unit = {},
    onCancelActiveImport: () -> Unit = {},
    onRetryImport: () -> Unit = {},
    onDismissImportFeedback: () -> Unit = {}
) {
    val isExportBusy = isExportingData || isExportPickerPending
    val isImportBusy = importUiState is StudyImportUiState.SelectingFile ||
        importUiState is StudyImportUiState.StagingAndValidating ||
        importUiState is StudyImportUiState.Importing ||
        importUiState is StudyImportUiState.PreviewReady ||
        isImportInProgress
    var displayName by remember(profile) { mutableStateOf(profile?.displayName ?: "Student") }
    var dailyHours by remember(profile) { mutableFloatStateOf(profile?.dailyTargetHours ?: 6.5f) }
    var schoolOrCoaching by remember(profile) { mutableStateOf(profile?.schoolOrCoaching ?: "Self-Study") }
    var isSavedSnackbarVisible by remember { mutableStateOf(false) }

    val isAiAvailable = remember { GeminiClient.isAvailable() }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .testTag("settings_screen"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        item {
            Column {
                Text(
                    text = "Settings & Academic Profile",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "Configure study goals, coaching, appearance, and backups",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // Appearance & Theme Selector Card
        item {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("settings_appearance_card"),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    val activeIcon = when (themeMode) {
                        ThemeMode.LIGHT -> Icons.Default.LightMode
                        ThemeMode.DARK -> Icons.Default.DarkMode
                        ThemeMode.SYSTEM -> Icons.Default.Contrast
                    }
                    val activeDescription = when (themeMode) {
                        ThemeMode.LIGHT -> stringResource(R.string.settings_theme_desc_light)
                        ThemeMode.DARK -> stringResource(R.string.settings_theme_desc_dark)
                        ThemeMode.SYSTEM -> stringResource(R.string.settings_theme_desc_system)
                    }
                    val activeBadgeText = when (themeMode) {
                        ThemeMode.LIGHT -> stringResource(R.string.settings_theme_light).uppercase()
                        ThemeMode.DARK -> stringResource(R.string.settings_theme_dark).uppercase()
                        ThemeMode.SYSTEM -> stringResource(R.string.settings_theme_system).uppercase()
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(CircleShape)
                                    .background(IndigoPrimary.copy(alpha = 0.18f)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = activeIcon,
                                    contentDescription = stringResource(R.string.settings_appearance_title),
                                    tint = IndigoPrimary,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            Spacer(modifier = Modifier.width(10.dp))
                            Column {
                                Text(
                                    text = stringResource(R.string.settings_appearance_title),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = activeDescription,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.testTag("settings_theme_status")
                                )
                            }
                        }

                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(IndigoPrimary.copy(alpha = 0.15f))
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = activeBadgeText,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = IndigoPrimary
                            )
                        }
                    }

                    val themeOptions = listOf(
                        Triple(
                            ThemeMode.LIGHT,
                            stringResource(R.string.settings_theme_light),
                            Icons.Default.LightMode to "theme_option_light"
                        ),
                        Triple(
                            ThemeMode.DARK,
                            stringResource(R.string.settings_theme_dark),
                            Icons.Default.DarkMode to "theme_option_dark"
                        ),
                        Triple(
                            ThemeMode.SYSTEM,
                            stringResource(R.string.settings_theme_system),
                            Icons.Default.Contrast to "theme_option_system"
                        )
                    )

                    SingleChoiceSegmentedButtonRow(
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        themeOptions.forEachIndexed { index, (mode, label, iconAndTag) ->
                            val (optionIcon, optionTag) = iconAndTag
                            SegmentedButton(
                                selected = themeMode == mode,
                                onClick = { onSelectThemeMode(mode) },
                                shape = SegmentedButtonDefaults.itemShape(
                                    index = index,
                                    count = themeOptions.size
                                ),
                                icon = {
                                    SegmentedButtonDefaults.Icon(active = themeMode == mode) {
                                        Icon(
                                            imageVector = optionIcon,
                                            contentDescription = label,
                                            modifier = Modifier.size(16.dp)
                                        )
                                    }
                                },
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag(optionTag)
                            ) {
                                Text(
                                    text = label,
                                    fontWeight = if (themeMode == mode) FontWeight.Bold else FontWeight.Medium,
                                    maxLines = 1
                                )
                            }
                        }
                    }
                }
            }
        }

        // Profile Card
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = "Aspirant Details",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )

                    OutlinedTextField(
                        value = displayName,
                        onValueChange = { displayName = it },
                        label = { Text("Student Name") },
                        modifier = Modifier.fillMaxWidth().testTag("settings_name_input"),
                        shape = RoundedCornerShape(12.dp)
                    )

                    OutlinedTextField(
                        value = schoolOrCoaching,
                        onValueChange = { schoolOrCoaching = it },
                        label = { Text("School / Coaching Center") },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Daily Self-Study Target: ${String.format("%.1f", dailyHours)}h",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                    }

                    Slider(
                        value = dailyHours,
                        onValueChange = { dailyHours = it },
                        valueRange = 4f..14f,
                        steps = 19
                    )

                    Button(
                        onClick = {
                            if (profile != null) {
                                onUpdateProfile(
                                    profile.copy(
                                        displayName = displayName,
                                        schoolOrCoaching = schoolOrCoaching,
                                        dailyTargetHours = dailyHours
                                    )
                                )
                                isSavedSnackbarVisible = true
                            }
                        },
                        enabled = !isImportBusy,
                        colors = ButtonDefaults.buttonColors(containerColor = IndigoPrimary),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("save_profile_button")
                    ) {
                        Icon(Icons.Default.Save, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Save Profile Changes", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        // AI Mentor Availability Status
        item {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("settings_ai_status_card"),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .clip(CircleShape)
                                    .background(
                                        (if (isAiAvailable) IndigoPrimary else StatusWarning).copy(alpha = 0.2f)
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = if (isAiAvailable) Icons.Default.AutoAwesome else Icons.Default.CloudOff,
                                    contentDescription = stringResource(R.string.settings_ai_section_title),
                                    tint = if (isAiAvailable) IndigoPrimary else StatusWarning,
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                            Spacer(modifier = Modifier.width(10.dp))
                            Column {
                                Text(
                                    text = stringResource(R.string.settings_ai_section_title),
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = stringResource(
                                        if (isAiAvailable) R.string.settings_ai_status_connected_subtitle
                                        else R.string.settings_ai_status_unavailable_subtitle
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (isAiAvailable) StatusSuccess else StatusWarning,
                                    modifier = Modifier.testTag("settings_ai_status_subtitle")
                                )
                            }
                        }

                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .background(
                                    (if (isAiAvailable) StatusSuccess else StatusWarning).copy(alpha = 0.15f)
                                )
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        ) {
                            Text(
                                text = stringResource(
                                    if (isAiAvailable) R.string.settings_ai_badge_connected
                                    else R.string.settings_ai_badge_unavailable
                                ),
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (isAiAvailable) StatusSuccess else StatusWarning,
                                modifier = Modifier.testTag("settings_ai_status_badge")
                            )
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = stringResource(R.string.settings_ai_status_description),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("settings_ai_status_description")
                    )
                }
            }
        }

        // Manual Versioned JSON Export
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(36.dp)
                                .clip(CircleShape)
                                .background(CyanSecondary.copy(alpha = 0.2f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Default.Download,
                                contentDescription = null,
                                tint = CyanSecondary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(10.dp))
                        Column {
                            Text(
                                text = stringResource(R.string.settings_export_section_title),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "Format v1 • Read-only snapshot",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    Text(
                        text = stringResource(R.string.settings_export_section_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Button(
                        onClick = onRequestExport,
                        enabled = !isExportBusy && !isImportBusy,
                        colors = ButtonDefaults.buttonColors(containerColor = IndigoPrimary),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("export_json_button")
                    ) {
                        if (isExportBusy) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = Color.White
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(
                                    if (isExportingData) R.string.settings_export_in_progress
                                    else R.string.settings_export_choosing_destination
                                ),
                                fontWeight = FontWeight.Bold
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Default.FileUpload,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.settings_export_button_label),
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }

                    exportResult?.let { result ->
                        val (accentColor, titleText, detailText) = when (result) {
                            is StudyExportResult.Success -> {
                                val counts = result.recordCounts
                                Triple(
                                    StatusSuccess,
                                    "Backup Exported (${counts.totalRecords} records)",
                                    buildString {
                                        if (!result.fileName.isNullOrBlank()) {
                                            append("File: ${result.fileName}\n")
                                        }
                                        append(
                                            "Format v${result.formatVersion} • Room schema v${result.roomSchemaVersion} • ${result.byteCount} bytes\n"
                                        )
                                        append(
                                            "Profiles: ${counts.userProfiles}, Subjects: ${counts.subjects}, Chapters: ${counts.chapters}, Tasks: ${counts.tasks}, Backlogs: ${counts.backlogs}, Logs: ${counts.studyLogs}, Chats: ${counts.chatMessages}"
                                        )
                                    }
                                )
                            }
                            StudyExportResult.Cancelled -> Triple(
                                CyanSecondary,
                                "Export Cancelled",
                                stringResource(R.string.settings_export_cancelled)
                            )
                            is StudyExportResult.Failure -> {
                                val failureDetail = if (
                                    result.cleanupStatus == CleanupStatus.DELETED_INCOMPLETE_DESTINATION &&
                                    !result.cleanupNote.isNullOrBlank()
                                ) {
                                    "${result.message}\n${result.cleanupNote}"
                                } else {
                                    result.message
                                }
                                Triple(
                                    StatusCritical,
                                    "Export Failed",
                                    failureDetail
                                )
                            }
                        }

                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = accentColor.copy(alpha = 0.12f),
                            border = BorderStroke(1.dp, accentColor.copy(alpha = 0.5f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("export_feedback_banner")
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = titleText,
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = FontWeight.Bold,
                                        color = accentColor
                                    )
                                    TextButton(
                                        onClick = onDismissExportFeedback,
                                        modifier = Modifier
                                            .heightIn(min = 48.dp)
                                            .testTag("dismiss_export_feedback_button")
                                    ) {
                                        Text(stringResource(R.string.settings_export_dismiss))
                                    }
                                }
                                Text(
                                    text = detailText,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = if (result is StudyExportResult.Failure) {
                                        Modifier.testTag("export_error_message")
                                    } else {
                                        Modifier
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }

        // Manual Versioned JSON Import (Backup Restore)
        item {
            BackupImportCard(
                importUiState = importUiState,
                isImportBusy = isImportBusy,
                isExportBusy = isExportBusy,
                isPomodoroSessionActive = isPomodoroSessionActive,
                onRequestImport = onRequestImport,
                onCancelActiveImport = onCancelActiveImport,
                onRetryImport = onRetryImport,
                onDismissImportFeedback = onDismissImportFeedback
            )
        }

        // Onboarding re-run
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp)
                ) {
                    Text(
                        text = "Reset Onboarding Flow",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Reconfigure Grade, Stream (PCM/PCB/PCMB), or Target Year from scratch.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp, bottom = 10.dp)
                    )
                    OutlinedButton(
                        onClick = onResetOnboarding,
                        enabled = !isImportBusy,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("reset_onboarding_button")
                    ) {
                        Icon(Icons.Default.RestartAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Re-run Onboarding")
                    }
                }
            }
        }

        item {
            Spacer(modifier = Modifier.height(60.dp))
        }
    }
}

@Composable
private fun BackupImportCard(
    importUiState: StudyImportUiState,
    isImportBusy: Boolean,
    isExportBusy: Boolean,
    isPomodoroSessionActive: Boolean,
    onRequestImport: () -> Unit,
    onCancelActiveImport: () -> Unit,
    onRetryImport: () -> Unit,
    onDismissImportFeedback: () -> Unit
) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("settings_import_card"),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(IndigoPrimary.copy(alpha = 0.2f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Default.Restore,
                        contentDescription = stringResource(R.string.settings_import_section_title),
                        tint = IndigoPrimary,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Spacer(modifier = Modifier.width(10.dp))
                Column {
                    Text(
                        text = stringResource(R.string.settings_import_section_title),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = stringResource(R.string.settings_import_section_badge),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Text(
                text = stringResource(R.string.settings_import_section_subtitle),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (isPomodoroSessionActive && importUiState is StudyImportUiState.Idle) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = StatusWarning.copy(alpha = 0.14f),
                    border = BorderStroke(1.dp, StatusWarning.copy(alpha = 0.45f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("import_pomodoro_guard_notice")
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Timer,
                            contentDescription = null,
                            tint = StatusWarning,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = stringResource(R.string.settings_import_pomodoro_warning_note),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }

            val isCancellableProgress = importUiState is StudyImportUiState.StagingAndValidating ||
                importUiState is StudyImportUiState.Importing

            Button(
                onClick = onRequestImport,
                enabled = !isImportBusy && !isExportBusy,
                colors = ButtonDefaults.buttonColors(containerColor = IndigoPrimary),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .testTag("import_json_button")
            ) {
                when (importUiState) {
                    is StudyImportUiState.SelectingFile -> {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = Color.White
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.settings_import_selecting_file),
                            fontWeight = FontWeight.Bold
                        )
                    }

                    is StudyImportUiState.StagingAndValidating -> {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = Color.White
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.settings_import_staging_progress),
                            fontWeight = FontWeight.Bold
                        )
                    }

                    is StudyImportUiState.Importing -> {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp,
                            color = Color.White
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.settings_import_executing_progress),
                            fontWeight = FontWeight.Bold
                        )
                    }

                    else -> {
                        Icon(
                            imageVector = Icons.Default.FolderOpen,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.settings_import_button_label),
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }

            if (isCancellableProgress) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("import_progress_section"),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(4.dp))
                    )
                    OutlinedButton(
                        onClick = onCancelActiveImport,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("import_cancel_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = stringResource(R.string.settings_import_cancel_button),
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }

            if (importUiState is StudyImportUiState.PreviewReady) {
                Text(
                    text = stringResource(R.string.settings_import_preview_open_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("import_preview_open_note")
                )
            }

            if (importUiState is StudyImportUiState.Succeeded) {
                val counts = importUiState.importedCounts
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = StatusSuccess.copy(alpha = 0.12f),
                    border = BorderStroke(1.dp, StatusSuccess.copy(alpha = 0.5f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("import_success_banner")
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = stringResource(
                                    R.string.settings_import_success_title,
                                    counts.totalRecords
                                ),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                                color = StatusSuccess,
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(
                                onClick = onDismissImportFeedback,
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("dismiss_import_success_button")
                            ) {
                                Text(stringResource(R.string.settings_import_dismiss))
                            }
                        }

                        if (!importUiState.sourceFileName.isNullOrBlank()) {
                            Text(
                                text = stringResource(
                                    R.string.settings_import_success_file,
                                    importUiState.sourceFileName
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }

                        Text(
                            text = stringResource(
                                R.string.settings_import_success_meta,
                                importUiState.resultingGeneration,
                                formatBackupTimestamp(importUiState.exportedAt)
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        Text(
                            text = stringResource(
                                R.string.settings_import_success_counts,
                                counts.userProfiles,
                                counts.subjects,
                                counts.chapters,
                                counts.tasks,
                                counts.backlogs,
                                counts.studyLogs,
                                counts.chatMessages
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }

            if (importUiState is StudyImportUiState.Error) {
                ImportErrorCard(
                    state = importUiState.errorState,
                    onRetry = if (
                        importUiState.errorState.isRetryable &&
                        importUiState.preservedPreview != null &&
                        !isImportBusy &&
                        !isExportBusy
                    ) {
                        onRetryImport
                    } else {
                        null
                    },
                    onSelectAnotherFile = if (!isImportBusy && !isExportBusy) {
                        onRequestImport
                    } else {
                        null
                    },
                    onDismiss = onDismissImportFeedback
                )
            }
        }
    }
}

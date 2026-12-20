package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ui.theme.CyanSecondary
import com.example.ui.theme.IndigoPrimary
import com.example.ui.theme.StatusCritical
import com.example.viewmodel.OnboardingUiState
import com.example.viewmodel.StudyViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OnboardingScreen(
    state: OnboardingUiState,
    onNameChange: (String) -> Unit,
    onGradeChange: (String) -> Unit,
    onStreamChange: (String) -> Unit,
    onToggleExam: (String) -> Unit,
    onYearChange: (Int) -> Unit,
    onDailyHoursChange: (Float) -> Unit,
    onCoachingChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onRetry: () -> Unit = onSubmit,
    onRestartFresh: () -> Unit = onRetry
) {
    val draft = state.draft
    val controlsEnabled = !state.isSaving && !state.isSessionInvalidated

    val grades = listOf("11" to "Class 11", "12" to "Class 12", "Dropper" to "Dropper / Repeater")
    val streams = listOf("PCM" to "Physics, Chem, Maths", "PCB" to "Physics, Chem, Biology", "PCMB" to "All 4 Subjects")
    val baseExamOptions = listOf(
        "JEE_MAIN" to "JEE Main",
        "JEE_ADVANCED" to "JEE Advanced",
        "NEET" to "NEET UG",
        "CBSE" to "CBSE Boards"
    )
    val baseExamKeys = baseExamOptions.map { it.first }.toSet()
    val extraExams = draft.targetExams
        .map { it.trim() }
        .filter { it.isNotEmpty() && it !in baseExamKeys }
        .distinct()
        .map { it to it }
    val examOptions = baseExamOptions + extraExams

    val years = (StudyViewModel.DEFAULT_ONBOARDING_YEARS +
        listOfNotNull(
            draft.targetYear.takeIf {
                it in StudyViewModel.ONBOARDING_MIN_TARGET_YEAR..StudyViewModel.ONBOARDING_MAX_TARGET_YEAR
            }
        ))
        .distinct()
        .sorted()

    val displaySliderHours = if (draft.dailyHours.isFinite()) {
        draft.dailyHours.coerceIn(
            StudyViewModel.ONBOARDING_MIN_DAILY_HOURS,
            StudyViewModel.ONBOARDING_MAX_DAILY_HOURS
        )
    } else {
        StudyViewModel.ONBOARDING_MIN_DAILY_HOURS
    }
    val hoursLabel = if (draft.dailyHours.isFinite()) {
        "${String.format("%.1f", draft.dailyHours)} Hours / day"
    } else {
        "Invalid value"
    }

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .testTag("onboarding_screen")
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(modifier = Modifier.height(16.dp))

            // Hero Brand Badge
            Box(
                modifier = Modifier
                    .size(72.dp)
                    .clip(CircleShape)
                    .background(
                        Brush.linearGradient(listOf(IndigoPrimary, CyanSecondary))
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.School,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(38.dp)
                )
            }

            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = "Welcome to SmartStudy AI",
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center
            )
            Text(
                text = "Personalized study engine for CBSE 11-12, JEE & NEET Aspirants",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(top = 4.dp, bottom = 24.dp)
            )

            // Step 1: Student Name & Coaching
            OutlinedTextField(
                value = draft.displayName,
                onValueChange = onNameChange,
                enabled = controlsEnabled,
                label = { Text("Your Name or Aspirant Alias") },
                placeholder = { Text("e.g. Aryan Sharma") },
                leadingIcon = { Icon(Icons.Default.Person, contentDescription = null) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("name_input"),
                shape = RoundedCornerShape(14.dp)
            )

            Spacer(modifier = Modifier.height(12.dp))

            OutlinedTextField(
                value = draft.coaching,
                onValueChange = onCoachingChange,
                enabled = controlsEnabled,
                label = { Text("School / Coaching Institute") },
                placeholder = { Text("e.g. Allen, FIITJEE, or Self-Study") },
                leadingIcon = { Icon(Icons.Default.Apartment, contentDescription = null) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("coaching_input"),
                shape = RoundedCornerShape(14.dp)
            )

            Spacer(modifier = Modifier.height(20.dp))

            // Step 2: Grade Selection
            Text(
                text = "Current Academic Grade",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                grades.forEach { (gradeKey, label) ->
                    val isSelected = draft.grade == gradeKey
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(
                                if (isSelected) IndigoPrimary.copy(alpha = 0.2f)
                                else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                            )
                            .border(
                                1.5.dp,
                                if (isSelected) IndigoPrimary else Color.Transparent,
                                RoundedCornerShape(12.dp)
                            )
                            .clickable(enabled = controlsEnabled) { onGradeChange(gradeKey) }
                            .padding(vertical = 12.dp, horizontal = 4.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = label,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                            color = if (isSelected) IndigoPrimary else MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // Step 3: Stream Selection
            Text(
                text = "Study Stream",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(8.dp))
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                streams.forEach { (streamKey, desc) ->
                    val isSelected = draft.stream == streamKey
                    Card(
                        onClick = { if (controlsEnabled) onStreamChange(streamKey) },
                        enabled = controlsEnabled,
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = if (isSelected) IndigoPrimary.copy(alpha = 0.15f)
                            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
                        ),
                        border = if (isSelected) CardDefaults.outlinedCardBorder().copy(brush = Brush.linearGradient(listOf(IndigoPrimary, CyanSecondary))) else null
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = isSelected,
                                onClick = { if (controlsEnabled) onStreamChange(streamKey) },
                                enabled = controlsEnabled
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Column {
                                Text(
                                    text = streamKey,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = desc,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // Step 4: Target Exams Multi-select
            Text(
                text = "Target Exams",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(8.dp))
            examOptions.chunked(2).forEach { rowItems ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    rowItems.forEach { (examKey, label) ->
                        val isSelected = draft.targetExams.contains(examKey)
                        FilterChip(
                            selected = isSelected,
                            onClick = { onToggleExam(examKey) },
                            enabled = controlsEnabled,
                            label = { Text(label, fontSize = 12.sp) },
                            modifier = Modifier
                                .weight(1f)
                                .heightIn(min = 48.dp)
                                .testTag("onboarding_exam_$examKey")
                        )
                    }
                    if (rowItems.size == 1) {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Step 5: Target Year
            Text(
                text = "Target Exam Year",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.fillMaxWidth()
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                years.forEach { year ->
                    val isSelected = draft.targetYear == year
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(
                                if (isSelected) CyanSecondary.copy(alpha = 0.2f)
                                else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
                            )
                            .border(
                                1.5.dp,
                                if (isSelected) CyanSecondary else Color.Transparent,
                                RoundedCornerShape(12.dp)
                            )
                            .clickable(enabled = controlsEnabled) { onYearChange(year) }
                            .padding(vertical = 12.dp)
                            .testTag("onboarding_year_$year"),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = year.toString(),
                            fontWeight = FontWeight.Bold,
                            color = if (isSelected) CyanSecondary else MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // Step 6: Daily Target Study Hours
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Daily Self-Study Target",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = hoursLabel,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = if (draft.dailyHours.isFinite()) IndigoPrimary else StatusCritical
                )
            }
            Slider(
                value = displaySliderHours,
                onValueChange = onDailyHoursChange,
                enabled = controlsEnabled,
                valueRange = StudyViewModel.ONBOARDING_MIN_DAILY_HOURS..StudyViewModel.ONBOARDING_MAX_DAILY_HOURS,
                steps = 19,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("study_hours_slider")
            )

            // Validation errors
            if (state.validationErrors.isNotEmpty()) {
                Spacer(modifier = Modifier.height(12.dp))
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = StatusCritical.copy(alpha = 0.12f),
                    border = BorderStroke(1.dp, StatusCritical.copy(alpha = 0.5f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("onboarding_validation_errors")
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        state.validationErrors.forEach { message ->
                            Text(
                                text = "• $message",
                                style = MaterialTheme.typography.bodySmall,
                                color = StatusCritical
                            )
                        }
                    }
                }
            }

            // Persistence error + Retry / Stale session restart
            state.persistenceError?.let { errorMessage ->
                Spacer(modifier = Modifier.height(12.dp))
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = StatusCritical.copy(alpha = 0.12f),
                    border = BorderStroke(1.dp, StatusCritical.copy(alpha = 0.5f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("onboarding_persistence_error")
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        if (state.isSessionInvalidated) {
                            Text(
                                text = "Session Outdated — Draft Cannot Be Retried",
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                                color = StatusCritical
                            )
                        }
                        Text(
                            text = errorMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = StatusCritical
                        )
                        if (state.isSessionInvalidated) {
                            TextButton(
                                onClick = onRestartFresh,
                                enabled = !state.isSaving,
                                modifier = Modifier
                                    .align(Alignment.End)
                                    .heightIn(min = 48.dp)
                                    .testTag("onboarding_restart_fresh_button")
                            ) {
                                Text("Discard Draft & Start Fresh", fontWeight = FontWeight.Bold)
                            }
                        } else {
                            TextButton(
                                onClick = onRetry,
                                enabled = controlsEnabled,
                                modifier = Modifier
                                    .align(Alignment.End)
                                    .heightIn(min = 48.dp)
                                    .testTag("onboarding_retry_button")
                            ) {
                                Text("Retry", fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(24.dp))

            // Launch CTA Button
            Button(
                onClick = onSubmit,
                enabled = controlsEnabled,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp)
                    .testTag("launch_command_center_button"),
                shape = RoundedCornerShape(16.dp),
                colors = ButtonDefaults.buttonColors(containerColor = IndigoPrimary)
            ) {
                if (state.isSaving) {
                    CircularProgressIndicator(
                        modifier = Modifier
                            .size(18.dp)
                            .testTag("onboarding_saving_indicator"),
                        strokeWidth = 2.dp,
                        color = Color.White
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Saving Profile...",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )
                } else if (state.isSessionInvalidated) {
                    Text(
                        text = "Session Outdated",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )
                } else {
                    Icon(Icons.Default.RocketLaunch, contentDescription = null)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Launch Study Command Center",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
            }

            Spacer(modifier = Modifier.height(24.dp))
        }
    }
}

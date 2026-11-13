package com.example.ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CalendarToday
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.example.data.model.SubjectEntity
import com.example.data.model.TaskEntity
import com.example.data.repository.TaskPlannerManager
import com.example.data.repository.TaskValidationResult
import com.example.ui.theme.IndigoPrimary
import com.example.ui.theme.StatusCritical
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.TextStyle
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TaskEditorDialog(
    subjects: List<SubjectEntity>,
    initialDate: String,
    initialTime: String,
    editingTask: TaskEntity? = null,
    onDismiss: () -> Unit,
    onConfirm: (TaskValidationResult.Valid) -> Unit
) {
    val isEditMode = editingTask != null

    var title by remember(editingTask) { mutableStateOf(editingTask?.title ?: "") }
    var description by remember(editingTask) { mutableStateOf(editingTask?.description ?: "") }
    var selectedSubjectId by remember(editingTask, subjects) {
        mutableStateOf(
            editingTask?.subjectId
                ?: subjects.firstOrNull()?.id
                ?: "physics"
        )
    }
    var selectedType by remember(editingTask) {
        mutableStateOf(editingTask?.taskType ?: "PROBLEM_SOLVING")
    }
    var selectedPriority by remember(editingTask) {
        mutableStateOf(editingTask?.priority ?: "MEDIUM")
    }
    var scheduledDate by remember(editingTask, initialDate) {
        mutableStateOf(editingTask?.scheduledDate ?: initialDate)
    }
    var scheduledTime by remember(editingTask, initialTime) {
        mutableStateOf(
            TaskPlannerManager.normalizeTimeOrDefault(
                editingTask?.scheduledStartTime,
                initialTime
            )
        )
    }
    var durationText by remember(editingTask) {
        mutableStateOf((editingTask?.estimatedMinutes ?: 60).toString())
    }
    var useEndTimeRange by remember(editingTask) { mutableStateOf(false) }
    var endTimeText by remember(editingTask, initialTime) {
        val baseComponents = TaskPlannerManager.parseTimeComponents(
            TaskPlannerManager.normalizeTimeOrDefault(editingTask?.scheduledStartTime, initialTime)
        ) ?: (8 to 0)
        val totalEndMins = (baseComponents.first * 60 + baseComponents.second + (editingTask?.estimatedMinutes ?: 60))
            .coerceAtMost(23 * 60 + 59)
        mutableStateOf(TaskPlannerManager.formatTime(totalEndMins / 60, totalEndMins % 60))
    }

    var validationErrors by remember { mutableStateOf<List<String>>(emptyList()) }
    var showDatePicker by remember { mutableStateOf(false) }
    var showStartTimePicker by remember { mutableStateOf(false) }
    var showEndTimePicker by remember { mutableStateOf(false) }

    val taskTypes = TaskPlannerManager.ALLOWED_TASK_TYPES
    val priorities = TaskPlannerManager.ALLOWED_PRIORITIES
    val minutePresets = listOf(30, 45, 60, 90)

    Dialog(onDismissRequest = onDismiss) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(8.dp)
                .testTag("create_task_dialog"),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = if (isEditMode) "Edit Study Task" else "Schedule Study Task",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )

                OutlinedTextField(
                    value = title,
                    onValueChange = {
                        title = it
                        validationErrors = emptyList()
                    },
                    label = { Text("Task Goal *") },
                    placeholder = { Text("e.g. 20 Friction PYQs or Optics Notes") },
                    singleLine = true,
                    isError = validationErrors.any { it.contains("title", ignoreCase = true) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("new_task_title_input")
                )

                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("Details & Resource (Optional)") },
                    placeholder = { Text("e.g. HC Verma Ex 10 to 30") },
                    singleLine = false,
                    maxLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )

                // Date & Start Time Pickers
                Text("Schedule Date & Start Time", style = MaterialTheme.typography.labelMedium)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(
                        onClick = { showDatePicker = true },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .weight(1.25f)
                            .heightIn(min = 48.dp)
                            .testTag("task_date_picker_button")
                    ) {
                        Icon(
                            Icons.Default.CalendarToday,
                            contentDescription = "Select Date",
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        val dateLabel = runCatching {
                            val d = LocalDate.parse(scheduledDate)
                            "${d.dayOfMonth} ${d.month.getDisplayName(TextStyle.SHORT, Locale.getDefault())} ${d.year}"
                        }.getOrElse { scheduledDate }
                        Text(dateLabel, fontSize = 12.sp)
                    }

                    OutlinedButton(
                        onClick = { showStartTimePicker = true },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .testTag("task_time_picker_button")
                    ) {
                        Icon(
                            Icons.Default.Schedule,
                            contentDescription = "Select Start Time",
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(scheduledTime, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }

                // Duration vs Explicit End Time Range Mode
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (useEndTimeRange) "End Time Range" else "Allocated Minutes",
                        style = MaterialTheme.typography.labelMedium
                    )
                    TextButton(
                        onClick = {
                            useEndTimeRange = !useEndTimeRange
                            validationErrors = emptyList()
                        },
                        modifier = Modifier.testTag("task_end_time_toggle")
                    ) {
                        Text(
                            text = if (useEndTimeRange) "Use Duration" else "Set End Time",
                            fontSize = 11.sp,
                            color = IndigoPrimary
                        )
                    }
                }

                if (useEndTimeRange) {
                    OutlinedButton(
                        onClick = { showEndTimePicker = true },
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .testTag("task_end_time_picker_button")
                    ) {
                        Icon(
                            Icons.Default.Schedule,
                            contentDescription = "Select End Time",
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Ends at $endTimeText", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        minutePresets.forEach { m ->
                            FilterChip(
                                selected = durationText.toIntOrNull() == m,
                                onClick = {
                                    durationText = m.toString()
                                    validationErrors = emptyList()
                                },
                                label = { Text("${m}m", fontSize = 11.sp) }
                            )
                        }
                    }

                    OutlinedTextField(
                        value = durationText,
                        onValueChange = { input ->
                            durationText = input.filter { it.isDigit() }.take(4)
                            validationErrors = emptyList()
                        },
                        label = { Text("Custom Minutes (1 - 720)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("task_duration_input")
                    )
                }

                // Subject Picker
                Text("Subject", style = MaterialTheme.typography.labelMedium)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(subjects) { subject ->
                        val isSelected = selectedSubjectId == subject.id
                        FilterChip(
                            selected = isSelected,
                            onClick = { selectedSubjectId = subject.id },
                            label = { Text(subject.name, fontSize = 11.sp) }
                        )
                    }
                }

                // Type Picker
                Text("Task Type", style = MaterialTheme.typography.labelMedium)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(taskTypes) { type ->
                        FilterChip(
                            selected = selectedType == type,
                            onClick = { selectedType = type },
                            label = { Text(type.replace("_", " "), fontSize = 10.sp) }
                        )
                    }
                }

                // Priority Picker (LOW, MEDIUM, HIGH, CRITICAL)
                Text("Priority", style = MaterialTheme.typography.labelMedium)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(priorities) { p ->
                        FilterChip(
                            selected = selectedPriority == p,
                            onClick = { selectedPriority = p },
                            label = { Text(p, fontSize = 10.sp) },
                            modifier = Modifier.testTag("priority_chip_$p")
                        )
                    }
                }

                if (validationErrors.isNotEmpty()) {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = StatusCritical.copy(alpha = 0.12f)),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("task_validation_error")
                    ) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            validationErrors.forEach { msg ->
                                Text(
                                    text = msg,
                                    color = StatusCritical,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium
                                )
                            }
                        }
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onDismiss) {
                        Text("Cancel")
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Button(
                        onClick = {
                            val mins = durationText.toIntOrNull() ?: 0
                            val result = TaskPlannerManager.validateTaskInput(
                                title = title,
                                description = description,
                                subjectId = selectedSubjectId,
                                taskType = selectedType,
                                priority = selectedPriority,
                                scheduledDate = scheduledDate,
                                scheduledStartTime = scheduledTime,
                                estimatedMinutes = mins,
                                endTime = if (useEndTimeRange) endTimeText else null
                            )
                            when (result) {
                                is TaskValidationResult.Valid -> onConfirm(result)
                                is TaskValidationResult.Invalid -> validationErrors = result.errors
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = IndigoPrimary),
                        modifier = Modifier.testTag("save_new_task_button")
                    ) {
                        Text(if (isEditMode) "Save Changes" else "Add to Schedule")
                    }
                }
            }
        }
    }

    if (showDatePicker) {
        val initialMillis = remember(scheduledDate) {
            runCatching {
                LocalDate.parse(scheduledDate).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
            }.getOrNull()
        }
        val datePickerState = rememberDatePickerState(initialSelectedDateMillis = initialMillis)
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        datePickerState.selectedDateMillis?.let { millis ->
                            scheduledDate = Instant.ofEpochMilli(millis)
                                .atZone(ZoneOffset.UTC)
                                .toLocalDate()
                                .toString()
                            validationErrors = emptyList()
                        }
                        showDatePicker = false
                    }
                ) {
                    Text("OK")
                }
            },
            dismissButton = {
                TextButton(onClick = { showDatePicker = false }) {
                    Text("Cancel")
                }
            }
        ) {
            DatePicker(state = datePickerState)
        }
    }

    if (showStartTimePicker) {
        val (initHour, initMinute) = TaskPlannerManager.parseTimeComponents(scheduledTime) ?: (8 to 0)
        val timePickerState = rememberTimePickerState(
            initialHour = initHour,
            initialMinute = initMinute,
            is24Hour = true
        )
        AlertDialog(
            onDismissRequest = { showStartTimePicker = false },
            title = { Text("Select Start Time") },
            text = { TimePicker(state = timePickerState) },
            confirmButton = {
                TextButton(
                    onClick = {
                        scheduledTime = TaskPlannerManager.formatTime(
                            timePickerState.hour,
                            timePickerState.minute
                        )
                        validationErrors = emptyList()
                        showStartTimePicker = false
                    }
                ) {
                    Text("OK")
                }
            },
            dismissButton = {
                TextButton(onClick = { showStartTimePicker = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (showEndTimePicker) {
        val (initHour, initMinute) = TaskPlannerManager.parseTimeComponents(endTimeText) ?: (9 to 0)
        val endTimePickerState = rememberTimePickerState(
            initialHour = initHour,
            initialMinute = initMinute,
            is24Hour = true
        )
        AlertDialog(
            onDismissRequest = { showEndTimePicker = false },
            title = { Text("Select End Time") },
            text = { TimePicker(state = endTimePickerState) },
            confirmButton = {
                TextButton(
                    onClick = {
                        endTimeText = TaskPlannerManager.formatTime(
                            endTimePickerState.hour,
                            endTimePickerState.minute
                        )
                        validationErrors = emptyList()
                        showEndTimePicker = false
                    }
                ) {
                    Text("OK")
                }
            },
            dismissButton = {
                TextButton(onClick = { showEndTimePicker = false }) {
                    Text("Cancel")
                }
            }
        )
    }
}

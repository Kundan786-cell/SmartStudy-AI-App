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
import androidx.compose.ui.window.DialogProperties
import com.example.data.model.SubjectEntity
import com.example.data.repository.TaskPlannerManager
import com.example.ui.theme.IndigoPrimary
import com.example.ui.theme.StatusCritical
import com.example.viewmodel.TaskDialogState
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.TextStyle
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TaskEditorDialog(
    subjects: List<SubjectEntity>,
    state: TaskDialogState,
    onTitleChange: (String) -> Unit,
    onDescriptionChange: (String) -> Unit,
    onSubjectChange: (String) -> Unit,
    onTaskTypeChange: (String) -> Unit,
    onPriorityChange: (String) -> Unit,
    onDateChange: (String) -> Unit,
    onStartTimeChange: (String) -> Unit,
    onDurationChange: (String) -> Unit,
    onToggleEndTimeRange: () -> Unit,
    onEndTimeChange: (String) -> Unit,
    onDatePickerVisibleChange: (Boolean) -> Unit,
    onStartTimePickerVisibleChange: (Boolean) -> Unit,
    onEndTimePickerVisibleChange: (Boolean) -> Unit,
    onDismissRequest: () -> Unit,
    onCancelDiscard: () -> Unit,
    onConfirmDiscard: () -> Unit,
    onSubmit: () -> Unit
) {
    val draft = state.draft
    val isEditMode = state.isEditMode
    val controlsEnabled = !state.isSaving && !state.isEditingTaskMissing
    val canSubmit = !state.isSaving && !state.awaitingGenerationRebind && !state.isEditingTaskMissing

    val taskTypes = TaskPlannerManager.ALLOWED_TASK_TYPES
    val priorities = TaskPlannerManager.ALLOWED_PRIORITIES
    val minutePresets = listOf(30, 45, 60, 90)

    Dialog(
        onDismissRequest = {
            if (!state.isSaving) {
                onDismissRequest()
            }
        },
        properties = DialogProperties(
            dismissOnBackPress = !state.isSaving,
            dismissOnClickOutside = !state.isSaving
        )
    ) {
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

                if (state.awaitingGenerationRebind) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("task_rebinding_indicator")
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 2.dp
                        )
                        Text(
                            text = "Loading latest study data...",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                OutlinedTextField(
                    value = draft.title,
                    onValueChange = onTitleChange,
                    enabled = controlsEnabled,
                    label = { Text("Task Goal *") },
                    placeholder = { Text("e.g. 20 Friction PYQs or Optics Notes") },
                    singleLine = true,
                    isError = state.validationErrors.any { it.contains("title", ignoreCase = true) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("new_task_title_input")
                )

                OutlinedTextField(
                    value = draft.description,
                    onValueChange = onDescriptionChange,
                    enabled = controlsEnabled,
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
                        onClick = { onDatePickerVisibleChange(true) },
                        enabled = controlsEnabled,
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
                            val d = LocalDate.parse(draft.scheduledDate)
                            "${d.dayOfMonth} ${d.month.getDisplayName(TextStyle.SHORT, Locale.getDefault())} ${d.year}"
                        }.getOrElse { draft.scheduledDate }
                        Text(dateLabel, fontSize = 12.sp)
                    }

                    OutlinedButton(
                        onClick = { onStartTimePickerVisibleChange(true) },
                        enabled = controlsEnabled,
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
                        Text(draft.scheduledTime, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }

                // Duration vs Explicit End Time Range Mode
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = if (draft.useEndTimeRange) "End Time Range" else "Allocated Minutes",
                        style = MaterialTheme.typography.labelMedium
                    )
                    TextButton(
                        onClick = onToggleEndTimeRange,
                        enabled = controlsEnabled,
                        modifier = Modifier.testTag("task_end_time_toggle")
                    ) {
                        Text(
                            text = if (draft.useEndTimeRange) "Use Duration" else "Set End Time",
                            fontSize = 11.sp,
                            color = IndigoPrimary
                        )
                    }
                }

                if (draft.useEndTimeRange) {
                    OutlinedButton(
                        onClick = { onEndTimePickerVisibleChange(true) },
                        enabled = controlsEnabled,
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
                        Text("Ends at ${draft.endTimeText}", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        minutePresets.forEach { m ->
                            FilterChip(
                                selected = draft.durationText.toIntOrNull() == m,
                                enabled = controlsEnabled,
                                onClick = { onDurationChange(m.toString()) },
                                label = { Text("${m}m", fontSize = 11.sp) }
                            )
                        }
                    }

                    OutlinedTextField(
                        value = draft.durationText,
                        onValueChange = onDurationChange,
                        enabled = controlsEnabled,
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
                    items(subjects, key = { it.id }) { subject ->
                        val isSelected = draft.subjectId == subject.id
                        FilterChip(
                            selected = isSelected,
                            enabled = controlsEnabled,
                            onClick = { onSubjectChange(subject.id) },
                            label = { Text(subject.name, fontSize = 11.sp) },
                            modifier = Modifier.testTag("subject_chip_${subject.id}")
                        )
                    }
                }

                // Type Picker
                Text("Task Type", style = MaterialTheme.typography.labelMedium)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(taskTypes) { type ->
                        FilterChip(
                            selected = draft.taskType == type,
                            enabled = controlsEnabled,
                            onClick = { onTaskTypeChange(type) },
                            label = { Text(type.replace("_", " "), fontSize = 10.sp) }
                        )
                    }
                }

                // Priority Picker (LOW, MEDIUM, HIGH, CRITICAL)
                Text("Priority", style = MaterialTheme.typography.labelMedium)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(priorities) { p ->
                        FilterChip(
                            selected = draft.priority == p,
                            enabled = controlsEnabled,
                            onClick = { onPriorityChange(p) },
                            label = { Text(p, fontSize = 10.sp) },
                            modifier = Modifier.testTag("priority_chip_$p")
                        )
                    }
                }

                if (state.validationErrors.isNotEmpty()) {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = StatusCritical.copy(alpha = 0.12f)),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("task_validation_error")
                    ) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            state.validationErrors.forEach { msg ->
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

                state.persistenceError?.let { errorMsg ->
                    Card(
                        colors = CardDefaults.cardColors(containerColor = StatusCritical.copy(alpha = 0.12f)),
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("task_persistence_error")
                    ) {
                        Text(
                            text = errorMsg,
                            color = StatusCritical,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (state.isEditingTaskMissing) {
                        Button(
                            onClick = onConfirmDiscard,
                            colors = ButtonDefaults.buttonColors(containerColor = IndigoPrimary),
                            modifier = Modifier.testTag("close_missing_task_button")
                        ) {
                            Text("Close")
                        }
                    } else {
                        TextButton(
                            onClick = onDismissRequest,
                            enabled = !state.isSaving,
                            modifier = Modifier.testTag("cancel_task_dialog_button")
                        ) {
                            Text("Cancel")
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Button(
                            onClick = onSubmit,
                            enabled = canSubmit,
                            colors = ButtonDefaults.buttonColors(containerColor = IndigoPrimary),
                            modifier = Modifier.testTag("save_new_task_button")
                        ) {
                            if (state.isSaving) {
                                CircularProgressIndicator(
                                    modifier = Modifier
                                        .size(16.dp)
                                        .testTag("task_saving_indicator"),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onPrimary
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Saving...")
                            } else {
                                Text(if (isEditMode) "Save Changes" else "Add to Schedule")
                            }
                        }
                    }
                }
            }
        }
    }

    if (state.showDiscardConfirmation && !state.isSaving) {
        AlertDialog(
            onDismissRequest = onCancelDiscard,
            title = { Text("Discard unsaved changes?") },
            text = { Text("Your changes to this task have not been saved yet.") },
            confirmButton = {
                TextButton(
                    onClick = onConfirmDiscard,
                    modifier = Modifier.testTag("confirm_discard_task_button")
                ) {
                    Text("Discard", color = StatusCritical)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = onCancelDiscard,
                    modifier = Modifier.testTag("keep_editing_task_button")
                ) {
                    Text("Keep Editing")
                }
            },
            modifier = Modifier.testTag("task_discard_confirmation_dialog")
        )
    }

    if (state.showDatePicker && controlsEnabled) {
        val initialMillis = remember(draft.scheduledDate) {
            runCatching {
                LocalDate.parse(draft.scheduledDate).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
            }.getOrNull()
        }
        val datePickerState = rememberDatePickerState(initialSelectedDateMillis = initialMillis)
        DatePickerDialog(
            onDismissRequest = { onDatePickerVisibleChange(false) },
            confirmButton = {
                TextButton(
                    onClick = {
                        datePickerState.selectedDateMillis?.let { millis ->
                            onDateChange(
                                Instant.ofEpochMilli(millis)
                                    .atZone(ZoneOffset.UTC)
                                    .toLocalDate()
                                    .toString()
                            )
                        }
                        onDatePickerVisibleChange(false)
                    }
                ) {
                    Text("OK")
                }
            },
            dismissButton = {
                TextButton(onClick = { onDatePickerVisibleChange(false) }) {
                    Text("Cancel")
                }
            }
        ) {
            DatePicker(state = datePickerState)
        }
    }

    if (state.showStartTimePicker && controlsEnabled) {
        val (initHour, initMinute) = TaskPlannerManager.parseTimeComponents(draft.scheduledTime) ?: (8 to 0)
        val timePickerState = rememberTimePickerState(
            initialHour = initHour,
            initialMinute = initMinute,
            is24Hour = true
        )
        AlertDialog(
            onDismissRequest = { onStartTimePickerVisibleChange(false) },
            title = { Text("Select Start Time") },
            text = { TimePicker(state = timePickerState) },
            confirmButton = {
                TextButton(
                    onClick = {
                        onStartTimeChange(
                            TaskPlannerManager.formatTime(
                                timePickerState.hour,
                                timePickerState.minute
                            )
                        )
                        onStartTimePickerVisibleChange(false)
                    }
                ) {
                    Text("OK")
                }
            },
            dismissButton = {
                TextButton(onClick = { onStartTimePickerVisibleChange(false) }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (state.showEndTimePicker && controlsEnabled) {
        val (initHour, initMinute) = TaskPlannerManager.parseTimeComponents(draft.endTimeText) ?: (9 to 0)
        val endTimePickerState = rememberTimePickerState(
            initialHour = initHour,
            initialMinute = initMinute,
            is24Hour = true
        )
        AlertDialog(
            onDismissRequest = { onEndTimePickerVisibleChange(false) },
            title = { Text("Select End Time") },
            text = { TimePicker(state = endTimePickerState) },
            confirmButton = {
                TextButton(
                    onClick = {
                        onEndTimeChange(
                            TaskPlannerManager.formatTime(
                                endTimePickerState.hour,
                                endTimePickerState.minute
                            )
                        )
                        onEndTimePickerVisibleChange(false)
                    }
                ) {
                    Text("OK")
                }
            },
            dismissButton = {
                TextButton(onClick = { onEndTimePickerVisibleChange(false) }) {
                    Text("Cancel")
                }
            }
        )
    }
}

package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.model.TaskEntity
import com.example.data.repository.BacklogRecoveryManager
import com.example.data.repository.TaskPlannerManager
import com.example.ui.components.PriorityBadge
import com.example.ui.components.SubjectBadge
import com.example.ui.theme.CyanSecondary
import com.example.ui.theme.IndigoPrimary
import com.example.ui.theme.StatusSuccess
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset
import java.time.format.TextStyle
import java.util.Locale

fun formatPlannerTaskDurationLabel(
    task: TaskEntity,
    loggedMinutes: Int = 0
): String = BacklogRecoveryManager.formatTaskDurationLabel(
    task = task,
    loggedMinutes = loggedMinutes,
    compact = false
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlannerScreen(
    selectedDate: String,
    onSelectDate: (String) -> Unit,
    tasks: List<TaskEntity>,
    loggedMinutesByTaskId: Map<Long, Int> = emptyMap(),
    onToggleTask: (TaskEntity) -> Unit,
    onStartPomodoro: (TaskEntity?) -> Unit,
    onAddTaskClick: () -> Unit,
    onAddTaskAtSlot: (date: String, time: String) -> Unit = { _, _ -> onAddTaskClick() },
    onEditTask: (TaskEntity) -> Unit = {}
) {
    val today = remember { LocalDate.now() }
    val currentHour = remember { LocalTime.now().hour }
    val isViewingToday = selectedDate == today.toString()
    var showDatePicker by remember { mutableStateOf(false) }

    // 14-day strip around today, plus selectedDate if outside range
    val dateStrip = remember(today, selectedDate) {
        val base = (-3..10).map { offset -> today.plusDays(offset.toLong()) }
        val parsedSelected = runCatching { LocalDate.parse(selectedDate) }.getOrNull()
        if (parsedSelected != null && parsedSelected !in base) {
            (base + parsedSelected).sorted()
        } else {
            base
        }
    }

    val flexibleTasks = remember(tasks, selectedDate) {
        TaskPlannerManager.tasksWithFlexibleTime(tasks, selectedDate)
    }

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .testTag("planner_screen"),
        floatingActionButton = {
            FloatingActionButton(
                onClick = onAddTaskClick,
                containerColor = IndigoPrimary,
                contentColor = Color.White,
                shape = CircleShape,
                modifier = Modifier.testTag("add_task_fab")
            ) {
                Icon(Icons.Default.Add, contentDescription = "Add Task")
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            // Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Daily Study Timeline",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = try {
                            val parsed = LocalDate.parse(selectedDate)
                            "${parsed.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.getDefault())}, ${parsed.month.getDisplayName(TextStyle.SHORT, Locale.getDefault())} ${parsed.dayOfMonth}"
                        } catch (e: Exception) {
                            selectedDate
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    IconButton(
                        onClick = { showDatePicker = true },
                        modifier = Modifier.testTag("planner_date_picker_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.DateRange,
                            contentDescription = "Pick Calendar Date",
                            tint = IndigoPrimary
                        )
                    }
                    FilledTonalButton(
                        onClick = { onSelectDate(today.toString()) },
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("Today", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }

            // Horizontal Date Strip
            LazyRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                contentPadding = PaddingValues(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(dateStrip, key = { it.toString() }) { date ->
                    val dateStr = date.toString()
                    val isSelected = dateStr == selectedDate
                    val isCurrentDay = date == today

                    Card(
                        modifier = Modifier
                            .width(62.dp)
                            .clickable { onSelectDate(dateStr) }
                            .testTag("date_chip_$dateStr"),
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = if (isSelected) IndigoPrimary
                            else if (isCurrentDay) CyanSecondary.copy(alpha = 0.15f)
                            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                        ),
                        border = if (isCurrentDay && !isSelected) {
                            CardDefaults.outlinedCardBorder().copy(
                                brush = androidx.compose.ui.graphics.SolidColor(CyanSecondary)
                            )
                        } else null
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 10.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(
                                text = date.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.getDefault()).uppercase(),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (isSelected) Color.White.copy(alpha = 0.8f) else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = date.dayOfMonth.toString(),
                                fontSize = 18.sp,
                                fontWeight = FontWeight.Bold,
                                color = if (isSelected) Color.White else MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Full 24-Hour Time Slots List (00:00 to 23:00, including Early Morning 00:00-05:59)
            val timelineHours = (0..23).toList()

            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp)
                    .testTag("planner_timeline_list"),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(bottom = 80.dp)
            ) {
                if (flexibleTasks.isNotEmpty()) {
                    item(key = "flexible_tasks_section") {
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = "Flexible Time",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            flexibleTasks.forEach { task ->
                                PlannerTaskCard(
                                    task = task,
                                    loggedMinutes = loggedMinutesByTaskId[task.id] ?: 0,
                                    onToggleTask = onToggleTask,
                                    onEditTask = onEditTask,
                                    onStartPomodoro = onStartPomodoro
                                )
                            }
                        }
                    }
                }

                items(timelineHours, key = { it }) { hour ->
                    val hourString = String.format("%02d:00", hour)
                    val matchingTasks = TaskPlannerManager.tasksForHourSlot(
                        tasks = tasks,
                        date = selectedDate,
                        hour = hour
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.Top
                    ) {
                        // Hour Label
                        Column(
                            modifier = Modifier.width(54.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Text(
                                text = hourString,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = if (isViewingToday && hour == currentHour) FontWeight.Bold else FontWeight.Medium,
                                color = if (isViewingToday && hour == currentHour) IndigoPrimary else MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (isViewingToday && hour == currentHour) {
                                Box(
                                    modifier = Modifier
                                        .size(6.dp)
                                        .clip(CircleShape)
                                        .background(IndigoPrimary)
                                )
                            }
                        }

                        // Slot Content
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(start = 8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            if (matchingTasks.isEmpty()) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(min = 48.dp)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.2f))
                                        .border(0.5.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.15f), RoundedCornerShape(8.dp))
                                        .clickable { onAddTaskAtSlot(selectedDate, hourString) }
                                        .padding(horizontal = 10.dp)
                                        .testTag("empty_slot_${String.format("%02d", hour)}"),
                                    contentAlignment = Alignment.CenterStart
                                ) {
                                    Text(
                                        text = "+ Available study slot ($hourString)",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f)
                                    )
                                }
                            } else {
                                matchingTasks.forEach { task ->
                                    PlannerTaskCard(
                                        task = task,
                                        loggedMinutes = loggedMinutesByTaskId[task.id] ?: 0,
                                        onToggleTask = onToggleTask,
                                        onEditTask = onEditTask,
                                        onStartPomodoro = onStartPomodoro
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showDatePicker) {
        val initialMillis = remember(selectedDate) {
            runCatching {
                LocalDate.parse(selectedDate).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
            }.getOrNull()
        }
        val datePickerState = rememberDatePickerState(initialSelectedDateMillis = initialMillis)
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(
                    onClick = {
                        datePickerState.selectedDateMillis?.let { millis ->
                            val picked = Instant.ofEpochMilli(millis)
                                .atZone(ZoneOffset.UTC)
                                .toLocalDate()
                                .toString()
                            onSelectDate(picked)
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
}

@Composable
private fun PlannerTaskCard(
    task: TaskEntity,
    loggedMinutes: Int = 0,
    onToggleTask: (TaskEntity) -> Unit,
    onEditTask: (TaskEntity) -> Unit,
    onStartPomodoro: (TaskEntity?) -> Unit
) {
    val isCompleted = task.status == "COMPLETED"
    val durationLabel = formatPlannerTaskDurationLabel(task, loggedMinutes)
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onEditTask(task) }
            .testTag("timeline_task_${task.id}"),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isCompleted) MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.8f)
        ),
        border = CardDefaults.outlinedCardBorder().copy(
            brush = androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.outline.copy(alpha = 0.3f))
        )
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Checkbox(
                checked = isCompleted,
                onCheckedChange = { onToggleTask(task) },
                colors = CheckboxDefaults.colors(checkedColor = StatusSuccess)
            )
            Spacer(modifier = Modifier.width(6.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    SubjectBadge(subjectId = task.subjectId)
                    PriorityBadge(priority = task.priority)
                }
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = task.title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = if (isCompleted) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "🕒 ${task.scheduledStartTime ?: "Flexible"} • ⏱️ $durationLabel • ${task.taskType}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            IconButton(
                onClick = { onEditTask(task) },
                modifier = Modifier.testTag("planner_edit_task_button_${task.id}")
            ) {
                Icon(
                    imageVector = Icons.Default.Edit,
                    contentDescription = "Edit Task",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (!isCompleted) {
                IconButton(onClick = { onStartPomodoro(task) }) {
                    Icon(
                        imageVector = Icons.Default.PlayCircle,
                        contentDescription = "Start Pomodoro",
                        tint = IndigoPrimary
                    )
                }
            }
        }
    }
}

package com.example.ui.screens

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.model.SubjectEntity
import com.example.data.model.TaskEntity
import com.example.data.repository.BacklogRecoveryManager
import com.example.data.repository.TaskPlannerManager
import com.example.ui.components.PriorityBadge
import com.example.ui.components.SubjectBadge
import com.example.ui.theme.IndigoPrimary
import com.example.ui.theme.StatusSuccess
import com.example.viewmodel.StudyViewModel
import com.example.viewmodel.TasksFilterState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TasksScreen(
    tasks: List<TaskEntity>,
    subjects: List<SubjectEntity>,
    loggedMinutesByTaskId: Map<Long, Int> = emptyMap(),
    onToggleTask: (TaskEntity) -> Unit,
    onDeleteTask: (TaskEntity) -> Unit,
    onStartPomodoro: (TaskEntity?) -> Unit,
    onOpenCreateTask: () -> Unit,
    onEditTask: (TaskEntity) -> Unit,
    selectedCategory: String = "ALL",
    selectedSubjectId: String? = null,
    onSelectCategory: ((String) -> Unit)? = null,
    onSelectSubject: ((String?) -> Unit)? = null,
    onClearFilters: (() -> Unit)? = null
) {
    var localSelectedCategory by rememberSaveable { mutableStateOf("ALL") }
    var localSelectedSubjectId by rememberSaveable { mutableStateOf<String?>(null) }

    val rawCategory = if (onSelectCategory != null) selectedCategory else localSelectedCategory
    val rawSubjectId = if (onSelectSubject != null) selectedSubjectId else localSelectedSubjectId
    val resolvedFilter = remember(rawCategory, rawSubjectId, subjects) {
        StudyViewModel.resolveTasksFilterWithSubjects(
            TasksFilterState(selectedCategory = rawCategory, selectedSubjectId = rawSubjectId),
            subjects
        )
    }
    val activeCategory = resolvedFilter.selectedCategory
    val activeSubjectId = resolvedFilter.selectedSubjectId
    val hasActiveFilters = resolvedFilter.hasActiveFilters

    val handleSelectCategory: (String) -> Unit = { category ->
        if (onSelectCategory != null) onSelectCategory(category) else localSelectedCategory = category
    }
    val handleSelectSubject: (String?) -> Unit = { subjectId ->
        if (onSelectSubject != null) onSelectSubject(subjectId) else localSelectedSubjectId = subjectId
    }
    val handleClearFilters: () -> Unit = {
        if (onClearFilters != null) {
            onClearFilters()
        } else {
            if (onSelectCategory != null) onSelectCategory("ALL") else localSelectedCategory = "ALL"
            if (onSelectSubject != null) onSelectSubject(null) else localSelectedSubjectId = null
        }
    }

    val categories = remember { listOf("ALL") + TaskPlannerManager.ALLOWED_TASK_TYPES }

    val filteredTasks = remember(tasks, activeCategory, activeSubjectId) {
        val filtered = tasks.filter { task ->
            val matchesCategory = if (activeCategory == "ALL") true else task.taskType == activeCategory
            val matchesSubject = if (activeSubjectId == null) true else task.subjectId == activeSubjectId
            matchesCategory && matchesSubject
        }
        TaskPlannerManager.sortTasksChronologically(filtered)
    }
    val countLabel = remember(filteredTasks.size, tasks.size, hasActiveFilters) {
        if (hasActiveFilters) {
            val noun = if (tasks.size == 1) "task" else "tasks"
            "Showing ${filteredTasks.size} of ${tasks.size} $noun"
        } else {
            val noun = if (filteredTasks.size == 1) "task" else "tasks"
            "${filteredTasks.size} $noun"
        }
    }

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .testTag("tasks_screen"),
        floatingActionButton = {
            FloatingActionButton(
                onClick = onOpenCreateTask,
                containerColor = IndigoPrimary,
                contentColor = Color.White,
                shape = CircleShape,
                modifier = Modifier.testTag("open_create_task_fab")
            ) {
                Icon(Icons.Default.Add, contentDescription = "New Task")
            }
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
        ) {
            // Screen Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Task Management Matrix",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = countLabel,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("tasks_count_label")
                    )
                }
                if (hasActiveFilters) {
                    TextButton(
                        onClick = handleClearFilters,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("tasks_clear_filters_button")
                    ) {
                        Text("Clear Filters", fontWeight = FontWeight.SemiBold)
                    }
                }
            }

            // Category Tabs Filter
            LazyRow(
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(categories, key = { it }) { category ->
                    val isSelected = activeCategory == category
                    FilterChip(
                        selected = isSelected,
                        onClick = { handleSelectCategory(category) },
                        label = {
                            Text(
                                text = category.replace("_", " "),
                                fontSize = 12.sp,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal
                            )
                        },
                        modifier = Modifier.testTag("tasks_category_chip_$category")
                    )
                }
            }

            Spacer(modifier = Modifier.height(8.dp))

            // Subject Filter Row
            LazyRow(
                modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                item(key = "subject_all") {
                    val isAll = activeSubjectId == null
                    FilterChip(
                        selected = isAll,
                        onClick = { handleSelectSubject(null) },
                        label = { Text("All Subjects", fontSize = 11.sp) },
                        modifier = Modifier.testTag("tasks_subject_chip_all")
                    )
                }
                items(subjects, key = { it.id }) { subject ->
                    val isSelected = activeSubjectId == subject.id
                    FilterChip(
                        selected = isSelected,
                        onClick = { handleSelectSubject(if (isSelected) null else subject.id) },
                        label = { Text(subject.name, fontSize = 11.sp) },
                        modifier = Modifier.testTag("tasks_subject_chip_${subject.id}")
                    )
                }
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Tasks List
            if (filteredTasks.isEmpty()) {
                val isFilteredEmpty = tasks.isNotEmpty() && hasActiveFilters
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(24.dp)
                        .testTag(if (isFilteredEmpty) "tasks_empty_filtered" else "tasks_empty_all"),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(
                            imageVector = if (isFilteredEmpty) Icons.Default.FilterAltOff else Icons.Default.TaskAlt,
                            contentDescription = null,
                            tint = IndigoPrimary,
                            modifier = Modifier.size(48.dp)
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Text(
                            text = if (isFilteredEmpty) "No tasks match your filters" else "No tasks yet",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = if (isFilteredEmpty) {
                                "Adjust or clear filters to see your scheduled tasks."
                            } else {
                                "Tap + to create a study or problem-solving target."
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        if (isFilteredEmpty) {
                            Spacer(modifier = Modifier.height(12.dp))
                            TextButton(
                                onClick = handleClearFilters,
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("tasks_empty_clear_filters_button")
                            ) {
                                Text("Clear Filters", fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(filteredTasks, key = { it.id }) { task ->
                        val isCompleted = task.status == "COMPLETED"
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onEditTask(task) }
                                .testTag("task_card_${task.id}"),
                            shape = RoundedCornerShape(14.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = if (isCompleted) MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f)
                                else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)
                            )
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(14.dp),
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
                                        Surface(
                                            shape = RoundedCornerShape(6.dp),
                                            color = MaterialTheme.colorScheme.surfaceVariant,
                                            modifier = Modifier.testTag("task_type_badge_${task.id}")
                                        ) {
                                            Text(
                                                text = task.taskType.replace("_", " "),
                                                fontSize = 9.sp,
                                                fontWeight = FontWeight.Medium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                            )
                                        }
                                    }
                                    Spacer(modifier = Modifier.height(4.dp))
                                    Text(
                                        text = task.title,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = if (isCompleted) FontWeight.Normal else FontWeight.SemiBold,
                                        textDecoration = if (isCompleted) TextDecoration.LineThrough else TextDecoration.None,
                                        color = if (isCompleted) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface
                                    )
                                    if (task.description.isNotBlank()) {
                                        Text(
                                            text = task.description,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2
                                        )
                                    }
                                    Row(
                                        modifier = Modifier.padding(top = 4.dp),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                                    ) {
                                        Text(
                                            text = "📅 ${task.scheduledDate}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        Text(
                                            text = "🕒 ${task.scheduledStartTime ?: "Flexible"}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        val loggedForTask = loggedMinutesByTaskId[task.id] ?: 0
                                        val compactDuration = "⏳ ${
                                            BacklogRecoveryManager.formatTaskDurationLabel(
                                                task = task,
                                                loggedMinutes = loggedForTask,
                                                compact = true
                                            )
                                        }"
                                        Text(
                                            text = compactDuration,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }

                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    IconButton(
                                        onClick = { onEditTask(task) },
                                        modifier = Modifier.testTag("edit_task_button_${task.id}")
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
                                                contentDescription = "Pomodoro",
                                                tint = IndigoPrimary
                                            )
                                        }
                                    }
                                    IconButton(onClick = { onDeleteTask(task) }) {
                                        Icon(
                                            imageVector = Icons.Default.DeleteOutline,
                                            contentDescription = "Delete",
                                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

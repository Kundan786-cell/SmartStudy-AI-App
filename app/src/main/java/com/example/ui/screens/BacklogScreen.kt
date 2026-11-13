package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.example.data.model.BacklogEntity
import com.example.data.model.SubjectEntity
import com.example.data.repository.BacklogPlanItem
import com.example.ui.components.PriorityBadge
import com.example.ui.components.SubjectBadge
import com.example.ui.theme.*

@Composable
fun BacklogScreen(
    backlogs: List<BacklogEntity>,
    subjects: List<SubjectEntity>,
    generatedPlan: List<BacklogPlanItem>,
    isAiLoading: Boolean,
    onGeneratePlan: () -> Unit,
    onApplyPlan: () -> Unit,
    onClearBacklog: (BacklogEntity) -> Unit,
    onAddBacklog: (
        subjectId: String,
        chapter: String,
        topic: String,
        urgency: String,
        difficulty: String,
        hours: Float,
        reason: String
    ) -> Unit
) {
    var showAddDialog by remember { mutableStateOf(false) }

    val activeBacklogs = backlogs.filter { it.status != "CLEARED" }
    val totalHoursNeeded = activeBacklogs.sumOf { it.estimatedHoursToClear.toDouble() }.toFloat()
    val clearedCount = backlogs.count { it.status == "CLEARED" }

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .testTag("backlog_screen"),
        floatingActionButton = {
            FloatingActionButton(
                onClick = { showAddDialog = true },
                containerColor = StatusCritical,
                contentColor = Color.White,
                shape = CircleShape,
                modifier = Modifier.testTag("add_backlog_fab")
            ) {
                Icon(Icons.Default.Add, contentDescription = "Log Backlog")
            }
        }
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // Header
            item {
                Column {
                    Text(
                        text = "Backlog Recovery Center",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Syllabus catch-up & AI load redistribution without burnout",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // Overview Metric Card
            item {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = StatusCritical.copy(alpha = 0.08f)
                    ),
                    border = CardDefaults.outlinedCardBorder().copy(
                        brush = Brush.horizontalGradient(listOf(StatusCritical.copy(0.5f), StatusWarning.copy(0.5f)))
                    )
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
                            Column {
                                Text(
                                    text = "Backlog Status",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = "${activeBacklogs.size} Pending • ${String.format("%.1f", totalHoursNeeded)}h to Recover",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = StatusCritical
                                )
                            }

                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(StatusSuccess.copy(alpha = 0.15f))
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Text(
                                    text = "$clearedCount Cleared 🎉",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = StatusSuccess
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(14.dp))

                        // AI Rescheduling Generator Button
                        Button(
                            onClick = onGeneratePlan,
                            enabled = activeBacklogs.isNotEmpty() && !isAiLoading,
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = IndigoPrimary),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("generate_ai_backlog_plan_button")
                        ) {
                            if (isAiLoading) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(20.dp),
                                    color = Color.White,
                                    strokeWidth = 2.dp
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("AI Calculating Optimal Schedule...")
                            } else {
                                Icon(Icons.Default.AutoAwesome, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Generate AI Catch-up Plan", fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }

            // AI Generated Recovery Plan Preview Banner (if generated)
            if (generatedPlan.isNotEmpty()) {
                item {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("ai_generated_plan_card"),
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = IndigoPrimary.copy(alpha = 0.15f)),
                        border = CardDefaults.outlinedCardBorder().copy(
                            brush = Brush.horizontalGradient(listOf(IndigoPrimary, CyanSecondary))
                        )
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
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        Icons.Default.CheckCircle,
                                        contentDescription = null,
                                        tint = CyanSecondary,
                                        modifier = Modifier.size(20.dp)
                                    )
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Text(
                                        text = "AI Recovery Timeline Ready",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                            }
                            Text(
                                text = "Distributed across ${generatedPlan.size} micro-sessions (45-60m each) to ensure zero interference with current syllabus.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 4.dp, bottom = 12.dp)
                            )

                            // Plan items list preview
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                generatedPlan.take(4).forEach { item ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.5f))
                                            .padding(horizontal = 10.dp, vertical = 6.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = item.topicTitle,
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = FontWeight.SemiBold
                                            )
                                            Text(
                                                text = "Day ${item.dayOffset} (${item.dateString}) • ${item.recommendedSlot}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant
                                            )
                                        }
                                        Text(
                                            text = "${item.allocatedMinutes}m",
                                            fontWeight = FontWeight.Bold,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = IndigoPrimary
                                        )
                                    }
                                }
                            }

                            Spacer(modifier = Modifier.height(14.dp))

                            Button(
                                onClick = onApplyPlan,
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = CyanSecondary),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("adopt_plan_button")
                            ) {
                                Icon(Icons.Default.CalendarToday, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Adopt Plan & Add to Schedule", fontWeight = FontWeight.Bold, color = Color.Black)
                            }
                        }
                    }
                }
            }

            // Backlogs List Section
            item {
                Text(
                    text = "Tracked Backlogs",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            if (activeBacklogs.isEmpty()) {
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.3f))
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            Icon(
                                Icons.Default.SentimentSatisfiedAlt,
                                contentDescription = null,
                                tint = StatusSuccess,
                                modifier = Modifier.size(40.dp)
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "Zero backlogs pending! Outstanding work.",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "Keep maintaining consistency with today's revision slots.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            } else {
                items(activeBacklogs, key = { it.id }) { backlog ->
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("backlog_item_${backlog.id}"),
                        shape = RoundedCornerShape(14.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)
                        ),
                        border = CardDefaults.outlinedCardBorder().copy(
                            brush = androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.outline.copy(alpha = 0.25f))
                        )
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    SubjectBadge(subjectId = backlog.subjectId)
                                    PriorityBadge(priority = backlog.urgency)
                                    AssistChip(
                                        onClick = {},
                                        label = { Text(backlog.difficulty, fontSize = 9.sp) },
                                        modifier = Modifier.height(24.dp)
                                    )
                                }

                                Text(
                                    text = "${String.format("%.1f", backlog.estimatedHoursToClear)}h needed",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = StatusCritical
                                )
                            }

                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "${backlog.chapterName}: ${backlog.topicTitle}",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "Origin: ${backlog.createdReason.replace("_", " ")}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 2.dp)
                            )

                            Spacer(modifier = Modifier.height(10.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End
                            ) {
                                OutlinedButton(
                                    onClick = { onClearBacklog(backlog) },
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.testTag("clear_backlog_button_${backlog.id}")
                                ) {
                                    Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(16.dp), tint = StatusSuccess)
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("Mark Cleared", fontSize = 11.sp, color = StatusSuccess, fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                }
            }

            item {
                Spacer(modifier = Modifier.height(60.dp))
            }
        }
    }

    if (showAddDialog) {
        AddBacklogDialog(
            subjects = subjects,
            onDismiss = { showAddDialog = false },
            onConfirm = { subjectId, chapter, topic, urgency, difficulty, hours, reason ->
                onAddBacklog(subjectId, chapter, topic, urgency, difficulty, hours, reason)
                showAddDialog = false
            }
        )
    }
}

@Composable
fun AddBacklogDialog(
    subjects: List<SubjectEntity>,
    onDismiss: () -> Unit,
    onConfirm: (
        subjectId: String,
        chapter: String,
        topic: String,
        urgency: String,
        difficulty: String,
        hours: Float,
        reason: String
    ) -> Unit
) {
    var subjectId by remember { mutableStateOf(subjects.firstOrNull()?.id ?: "physics") }
    var chapter by remember { mutableStateOf("") }
    var topic by remember { mutableStateOf("") }
    var urgency by remember { mutableStateOf("HIGH") }
    var difficulty by remember { mutableStateOf("MODERATE") }
    var estimatedHours by remember { mutableFloatStateOf(3.0f) }
    var reason by remember { mutableStateOf("MISSED_DEADLINE") }

    Dialog(onDismissRequest = onDismiss) {
        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp)
                .testTag("add_backlog_dialog"),
            shape = RoundedCornerShape(20.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "Log Missed Syllabus Backlog",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )

                OutlinedTextField(
                    value = chapter,
                    onValueChange = { chapter = it },
                    label = { Text("Chapter Name") },
                    placeholder = { Text("e.g. Rotational Dynamics") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("backlog_chapter_input")
                )

                OutlinedTextField(
                    value = topic,
                    onValueChange = { topic = it },
                    label = { Text("Specific Weak / Missed Topic") },
                    placeholder = { Text("e.g. Rolling Motion & Parallel Axis Theorem") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("backlog_topic_input")
                )

                // Subject row
                Text("Subject", style = MaterialTheme.typography.labelSmall)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    subjects.forEach { s ->
                        FilterChip(
                            selected = subjectId == s.id,
                            onClick = { subjectId = s.id },
                            label = { Text(s.name, fontSize = 10.sp) }
                        )
                    }
                }

                // Hours
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Hours to catch up: ${String.format("%.1f", estimatedHours)}h", style = MaterialTheme.typography.labelSmall)
                }
                Slider(
                    value = estimatedHours,
                    onValueChange = { estimatedHours = it },
                    valueRange = 1f..10f,
                    steps = 8
                )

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
                            if (topic.isNotBlank()) {
                                onConfirm(
                                    subjectId,
                                    chapter.ifBlank { "General Syllabus" },
                                    topic,
                                    urgency,
                                    difficulty,
                                    estimatedHours,
                                    reason
                                )
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = StatusCritical)
                    ) {
                        Text("Save Backlog")
                    }
                }
            }
        }
    }
}

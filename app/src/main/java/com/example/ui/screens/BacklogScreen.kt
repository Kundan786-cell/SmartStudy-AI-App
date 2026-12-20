package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.data.model.BacklogEntity
import com.example.data.model.SubjectEntity
import com.example.data.repository.BacklogCommitResult
import com.example.data.repository.BacklogPlanItem
import com.example.data.repository.BacklogRecoveryManager
import com.example.data.repository.BacklogRecoveryPlanResult
import com.example.data.repository.StudyStatsCalculator
import com.example.data.repository.UnscheduledBacklogItem
import com.example.viewmodel.BacklogDialogState
import com.example.ui.components.PriorityBadge
import com.example.ui.components.SubjectBadge
import com.example.ui.theme.*
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun BacklogScreen(
    backlogs: List<BacklogEntity>,
    subjects: List<SubjectEntity>,
    productiveTimeSlotsCsv: String,
    dailyBufferHours: Float,
    onDailyBufferHoursChange: (Float) -> Unit,
    generatedPlan: BacklogRecoveryPlanResult?,
    isAiLoading: Boolean,
    isCommittingPlan: Boolean,
    commitResult: BacklogCommitResult?,
    onGeneratePlan: () -> Unit,
    onDismissPlan: () -> Unit,
    onDismissCommitFeedback: () -> Unit,
    onApplyPlan: () -> Unit,
    onClearBacklog: (BacklogEntity) -> Unit,
    onOpenAddBacklogDialog: () -> Unit
) {
    val activeBacklogs = backlogs.filter { it.status != "CLEARED" }
    val totalRemainingHoursNeeded = activeBacklogs.sumOf {
        (it.estimatedHoursToClear - it.recoveredHours).coerceAtLeast(0f).toDouble()
    }.toFloat()
    val clearedCount = backlogs.count { it.status == "CLEARED" }
    val productiveSlotSummary = formatProductiveSlotsSummary(productiveTimeSlotsCsv)

    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .testTag("backlog_screen"),
        floatingActionButton = {
            FloatingActionButton(
                onClick = onOpenAddBacklogDialog,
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
                        text = "Realistic catch-up scheduling within your daily buffer & study slots",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // Overview + Buffer Control Card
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
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Backlog Status",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = "${activeBacklogs.size} Pending • ${String.format(Locale.US, "%.1f", totalRemainingHoursNeeded)}h Left",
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
                                    text = "$clearedCount Cleared",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = StatusSuccess
                                )
                            }
                        }

                        Spacer(modifier = Modifier.height(12.dp))

                        // Daily Recovery Buffer Selector
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = "Daily Recovery Buffer",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold
                            )
                            Text(
                                text = "${String.format(Locale.US, "%.1f", dailyBufferHours)}h / day",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = IndigoPrimary
                            )
                        }
                        Slider(
                            value = dailyBufferHours,
                            onValueChange = { raw ->
                                val snapped = ((raw.coerceIn(0f, 4f) * 2f).roundToInt() / 2f)
                                onDailyBufferHoursChange(snapped)
                            },
                            valueRange = 0f..4f,
                            steps = 7,
                            modifier = Modifier.testTag("backlog_buffer_slider")
                        )
                        Text(
                            text = "Productive Slots: $productiveSlotSummary",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        Spacer(modifier = Modifier.height(12.dp))

                        Button(
                            onClick = onGeneratePlan,
                            enabled = activeBacklogs.isNotEmpty() && !isAiLoading && !isCommittingPlan,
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
                                Text("Calculating Recovery Schedule...")
                            } else {
                                Icon(Icons.Default.AutoAwesome, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(8.dp))
                                Text("Generate Catch-up Plan", fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }

            // Commit Status Banner (success / duplicate skip / partial failure)
            if (commitResult != null) {
                item {
                    CommitFeedbackCard(
                        commitResult = commitResult,
                        onDismiss = onDismissCommitFeedback
                    )
                }
            }

            // Full Recovery Plan Preview (NO .take(4) truncation; every item rendered directly in LazyColumn)
            if (generatedPlan != null) {
                item {
                    RecoveryPlanSummaryHeaderCard(
                        plan = generatedPlan,
                        isCommittingPlan = isCommittingPlan,
                        onApplyPlan = onApplyPlan,
                        onDismissPlan = onDismissPlan
                    )
                }

                if (generatedPlan.dailyWorkloads.isNotEmpty()) {
                    item {
                        Text(
                            text = "Daily Recovery Workload (${generatedPlan.dailyWorkloads.size} days)",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        LazyRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.testTag("plan_daily_workload_row")
                        ) {
                            items(generatedPlan.dailyWorkloads, key = { it.dateString }) { day ->
                                Surface(
                                    shape = RoundedCornerShape(12.dp),
                                    color = IndigoPrimary.copy(alpha = 0.12f),
                                    border = BorderStroke(1.dp, IndigoPrimary.copy(alpha = 0.3f))
                                ) {
                                    Column(
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                        horizontalAlignment = Alignment.CenterHorizontally
                                    ) {
                                        Text(
                                            text = "Day ${day.dayOffset} • ${day.dateString.takeLast(5)}",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.Bold
                                        )
                                        Text(
                                            text = "${StudyStatsCalculator.formatCompactMinutes(day.plannedMinutes)} • ${day.sessionCount} slot${if (day.sessionCount == 1) "" else "s"}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = IndigoPrimary
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (generatedPlan.scheduledItems.isNotEmpty()) {
                    item {
                        Text(
                            text = "Planned Sessions (${generatedPlan.scheduledItems.size})",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    itemsIndexed(
                        items = generatedPlan.scheduledItems,
                        key = { index, item -> "${item.backlogId}_${item.dateString}_${item.startTime}_$index" }
                    ) { index, item ->
                        ScheduledPlanItemRow(
                            index = index,
                            item = item
                        )
                    }
                }

                if (generatedPlan.unscheduledItems.isNotEmpty()) {
                    item {
                        Text(
                            text = "Unscheduled Backlogs (${generatedPlan.unscheduledItems.size})",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.Bold,
                            color = StatusCritical
                        )
                    }
                    itemsIndexed(
                        items = generatedPlan.unscheduledItems,
                        key = { index, item -> "unscheduled_${item.backlogId}_$index" }
                    ) { index, item ->
                        UnscheduledBacklogRow(index = index, item = item)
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
                    val remainingHours = (backlog.estimatedHoursToClear - backlog.recoveredHours).coerceAtLeast(0f)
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
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    SubjectBadge(subjectId = backlog.subjectId)
                                    PriorityBadge(priority = backlog.urgency)
                                    BacklogStatusBadge(status = backlog.status)
                                }

                                Column(horizontalAlignment = Alignment.End) {
                                    Text(
                                        text = "${String.format(Locale.US, "%.1f", remainingHours)}h left",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = StatusCritical
                                    )
                                    if (backlog.recoveredHours > 0f) {
                                        Text(
                                            text = "${String.format(Locale.US, "%.1f", backlog.recoveredHours)}/${String.format(Locale.US, "%.1f", backlog.estimatedHoursToClear)}h done",
                                            style = MaterialTheme.typography.labelSmall,
                                            fontSize = 10.sp,
                                            color = StatusSuccess
                                        )
                                    }
                                }
                            }

                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = "${backlog.chapterName}: ${backlog.topicTitle}",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "Difficulty: ${backlog.difficulty} • Origin: ${backlog.createdReason.replace("_", " ")}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 2.dp)
                            )
                            if (!backlog.scheduledRecoveryDate.isNullOrBlank()) {
                                Text(
                                    text = "Recovery starts: ${backlog.scheduledRecoveryDate}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = IndigoPrimary,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.padding(top = 4.dp)
                                )
                            }

                            Spacer(modifier = Modifier.height(10.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End
                            ) {
                                OutlinedButton(
                                    onClick = { onClearBacklog(backlog) },
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("clear_backlog_button_${backlog.id}")
                                ) {
                                    Icon(Icons.Default.Check, contentDescription = null, modifier = Modifier.size(16.dp), tint = StatusSuccess)
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("Mark Cleared", fontSize = 12.sp, color = StatusSuccess, fontWeight = FontWeight.Bold)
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
}

@Composable
private fun RecoveryPlanSummaryHeaderCard(
    plan: BacklogRecoveryPlanResult,
    isCommittingPlan: Boolean,
    onApplyPlan: () -> Unit,
    onDismissPlan: () -> Unit
) {
    val totalPlannedFormatted = StudyStatsCalculator.formatCompactMinutes(plan.totalPlannedMinutes)
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("ai_generated_plan_card"),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = IndigoPrimary.copy(alpha = 0.12f)),
        border = CardDefaults.outlinedCardBorder().copy(
            brush = Brush.horizontalGradient(listOf(IndigoPrimary, CyanSecondary))
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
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
                    Icon(
                        imageVector = if (plan.scheduledItems.isNotEmpty()) Icons.Default.CheckCircle else Icons.Default.WarningAmber,
                        contentDescription = null,
                        tint = if (plan.scheduledItems.isNotEmpty()) CyanSecondary else StatusWarning,
                        modifier = Modifier.size(20.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (plan.scheduledItems.isNotEmpty()) "Recovery Timeline Ready" else "Unable to Schedule Plan",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                }
                Text(
                    text = "${plan.scheduledItems.size} sessions • $totalPlannedFormatted",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = IndigoPrimary
                )
            }

            if (plan.scheduledItems.isEmpty() && plan.unscheduledItems.isEmpty() && plan.warningMessage == null) {
                Text(
                    text = "All active backlogs already have full recovery tasks scheduled or 0 hours remaining.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            if (!plan.warningMessage.isNullOrBlank()) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = StatusWarning.copy(alpha = 0.16f),
                    border = BorderStroke(1.dp, StatusWarning.copy(alpha = 0.45f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("plan_warning_banner")
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Info,
                            contentDescription = "Schedule Warning",
                            tint = StatusWarning,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = plan.warningMessage,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onDismissPlan,
                    enabled = !isCommittingPlan,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("dismiss_plan_button")
                ) {
                    Text("Dismiss")
                }

                Button(
                    onClick = onApplyPlan,
                    enabled = (plan.scheduledItems.isNotEmpty() || plan.missedTaskIdsByBacklog.isNotEmpty()) && !isCommittingPlan,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = CyanSecondary),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .testTag("adopt_plan_button")
                ) {
                    if (isCommittingPlan) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            color = Color.Black,
                            strokeWidth = 2.dp
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text("Scheduling...", fontWeight = FontWeight.Bold, color = Color.Black)
                    } else {
                        Icon(Icons.Default.CalendarToday, contentDescription = null, modifier = Modifier.size(16.dp), tint = Color.Black)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Adopt Plan", fontWeight = FontWeight.Bold, color = Color.Black)
                    }
                }
            }
        }
    }
}

@Composable
private fun ScheduledPlanItemRow(
    index: Int,
    item: BacklogPlanItem
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("plan_scheduled_item_$index"),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.2f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    SubjectBadge(subjectId = item.subjectId)
                    PriorityBadge(priority = item.priority)
                }
                Text(
                    text = item.topicTitle,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = if (item.rescheduleTaskId != null) {
                        "Reschedule -> Day ${item.dayOffset} (${item.dateString}) • ${item.recommendedSlot}"
                    } else {
                        "Day ${item.dayOffset} (${item.dateString}) • ${item.recommendedSlot}"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(modifier = Modifier.width(10.dp))
            Text(
                text = "${item.allocatedMinutes}m",
                fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.titleSmall,
                color = IndigoPrimary
            )
        }
    }
}

@Composable
private fun UnscheduledBacklogRow(
    index: Int,
    item: UnscheduledBacklogItem
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("plan_unscheduled_item_$index"),
        shape = RoundedCornerShape(12.dp),
        color = StatusCritical.copy(alpha = 0.1f),
        border = BorderStroke(1.dp, StatusCritical.copy(alpha = 0.35f))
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
                SubjectBadge(subjectId = item.subjectId)
                Text(
                    text = "${StudyStatsCalculator.formatCompactMinutes(item.unscheduledMinutes)} unscheduled",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = StatusCritical
                )
            }
            Text(
                text = item.topicTitle,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold
            )
            Text(
                text = item.reason,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun CommitFeedbackCard(
    commitResult: BacklogCommitResult,
    onDismiss: () -> Unit
) {
    val isError = commitResult.hasPartialFailure
    val accent = if (isError) StatusWarning else StatusSuccess
    val summary = buildString {
        if (commitResult.createdTasksCount > 0) {
            append("Added ${commitResult.createdTasksCount} recovery task(s) to Planner & Tasks. ")
        }
        if (commitResult.rescheduledTasksCount > 0) {
            append("Rescheduled ${commitResult.rescheduledTasksCount} in-progress task(s). ")
        }
        if (commitResult.reconciledMissedTasksCount > 0) {
            append("Marked ${commitResult.reconciledMissedTasksCount} overdue untouched task(s) as missed. ")
        }
        if (commitResult.skippedDuplicatesCount > 0) {
            append("Skipped ${commitResult.skippedDuplicatesCount} duplicate slot(s). ")
        }
        if (commitResult.failedItemsCount > 0) {
            append("${commitResult.failedItemsCount} item(s) could not be converted. ")
        }
    }.trim().ifEmpty { "No new tasks were added." }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("backlog_commit_feedback_card"),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = accent.copy(alpha = 0.12f)),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.45f))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(
                imageVector = if (isError) Icons.Default.WarningAmber else Icons.Default.CheckCircle,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(20.dp)
            )
            Spacer(modifier = Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium
                )
                commitResult.errorMessages.firstOrNull()?.let { firstError ->
                    Text(
                        text = firstError,
                        style = MaterialTheme.typography.labelSmall,
                        color = StatusCritical
                    )
                }
            }
            IconButton(onClick = onDismiss) {
                Icon(Icons.Default.Close, contentDescription = "Dismiss feedback")
            }
        }
    }
}

@Composable
private fun BacklogStatusBadge(status: String) {
    val (color, label) = when (status.uppercase()) {
        "SCHEDULED" -> IndigoPrimary to "SCHEDULED"
        "PARTIALLY_RECOVERED" -> StatusWarning to "PARTIAL"
        "CLEARED" -> StatusSuccess to "CLEARED"
        else -> StatusCritical to "UNRESOLVED"
    }
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(color.copy(alpha = 0.14f))
            .border(1.dp, color.copy(alpha = 0.4f), RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp)
    ) {
        Text(
            text = label,
            color = color,
            fontSize = 10.sp,
            fontWeight = FontWeight.SemiBold
        )
    }
}

private fun formatProductiveSlotsSummary(slotsCsv: String): String {
    val labels = slotsCsv
        .split(",")
        .map { it.trim().uppercase() }
        .filter { it.isNotEmpty() }
        .distinct()
        .map { key ->
            when (key) {
                "EARLY_MORNING" -> "Early Morning (05:00-08:00)"
                "MORNING" -> "Morning (09:00-12:00)"
                "AFTERNOON" -> "Afternoon (14:00-17:00)"
                "EVENING" -> "Evening (18:00-21:00)"
                "LATE_NIGHT" -> "Late Night (21:00-24:00)"
                else -> key
            }
        }
    return if (labels.isEmpty()) "None configured" else labels.joinToString(", ")
}

@Composable
fun AddBacklogDialog(
    subjects: List<SubjectEntity>,
    state: BacklogDialogState,
    onSubjectChange: (String) -> Unit,
    onChapterChange: (String) -> Unit,
    onTopicChange: (String) -> Unit,
    onUrgencyChange: (String) -> Unit,
    onDifficultyChange: (String) -> Unit,
    onHoursChange: (Float) -> Unit,
    onReasonChange: (String) -> Unit,
    onDismissRequest: () -> Unit,
    onCancelDiscard: () -> Unit,
    onConfirmDiscard: () -> Unit,
    onSubmit: () -> Unit
) {
    val draft = state.draft
    val controlsEnabled = !state.isSaving
    val canSubmit = !state.isSaving && !state.awaitingGenerationRebind
    val selectedSubjectMissing = subjects.isNotEmpty() && subjects.none { it.id == draft.subjectId }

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
                .testTag("add_backlog_dialog"),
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
                    text = "Log Missed Syllabus Backlog",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )

                if (state.awaitingGenerationRebind) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("backlog_rebinding_indicator")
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
                    value = draft.chapter,
                    onValueChange = onChapterChange,
                    enabled = controlsEnabled,
                    label = { Text("Chapter Name *") },
                    placeholder = { Text("e.g. Rotational Dynamics") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("backlog_chapter_input")
                )

                OutlinedTextField(
                    value = draft.topic,
                    onValueChange = onTopicChange,
                    enabled = controlsEnabled,
                    label = { Text("Specific Weak / Missed Topic *") },
                    placeholder = { Text("e.g. Rolling Motion & Parallel Axis Theorem") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("backlog_topic_input")
                )

                Text("Subject", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
                if (subjects.isEmpty()) {
                    Text(
                        text = "No subjects loaded yet. Your draft will be kept.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("backlog_no_subjects_notice")
                    )
                } else {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        items(subjects, key = { it.id }) { s ->
                            FilterChip(
                                selected = draft.subjectId == s.id,
                                enabled = controlsEnabled,
                                onClick = { onSubjectChange(s.id) },
                                label = { Text(s.name, fontSize = 11.sp) },
                                modifier = Modifier.testTag("backlog_subject_chip_${s.id}")
                            )
                        }
                    }
                    if (selectedSubjectMissing) {
                        Text(
                            text = "Selected subject is no longer available. Please choose another subject.",
                            style = MaterialTheme.typography.labelSmall,
                            color = StatusCritical,
                            modifier = Modifier.testTag("backlog_missing_subject_warning")
                        )
                    }
                }

                Text("Urgency", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    BacklogRecoveryManager.ALLOWED_URGENCIES.forEach { level ->
                        FilterChip(
                            selected = draft.urgency == level,
                            enabled = controlsEnabled,
                            onClick = { onUrgencyChange(level) },
                            label = { Text(level, fontSize = 10.sp) },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("backlog_urgency_chip_$level")
                        )
                    }
                }

                Text("Difficulty", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    BacklogRecoveryManager.ALLOWED_DIFFICULTIES.forEach { diff ->
                        FilterChip(
                            selected = draft.difficulty == diff,
                            enabled = controlsEnabled,
                            onClick = { onDifficultyChange(diff) },
                            label = { Text(diff, fontSize = 10.sp) },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("backlog_difficulty_chip_$diff")
                        )
                    }
                }

                Text("Creation Reason", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(BacklogRecoveryManager.ALLOWED_REASONS) { reasonOption ->
                        val label = when (reasonOption) {
                            "MISSED_DEADLINE" -> "Missed Deadline"
                            "UNATTENDED_COACHING" -> "Missed Coaching"
                            else -> "Manual Entry"
                        }
                        FilterChip(
                            selected = draft.reason == reasonOption,
                            enabled = controlsEnabled,
                            onClick = { onReasonChange(reasonOption) },
                            label = { Text(label, fontSize = 10.sp) },
                            modifier = Modifier.testTag("backlog_reason_chip_$reasonOption")
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Hours to catch up: ${String.format(Locale.US, "%.1f", draft.estimatedHours)}h",
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Slider(
                    value = draft.estimatedHours,
                    onValueChange = onHoursChange,
                    enabled = controlsEnabled,
                    valueRange = 0.5f..12.0f,
                    steps = 22,
                    modifier = Modifier.testTag("backlog_hours_slider")
                )

                if (state.validationErrors.isNotEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = StatusCritical.copy(alpha = 0.12f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("backlog_validation_error")
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            state.validationErrors.forEach { err ->
                                Text(
                                    text = "• $err",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = StatusCritical
                                )
                            }
                        }
                    }
                }

                state.persistenceError?.let { errorMsg ->
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = StatusCritical.copy(alpha = 0.12f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("backlog_persistence_error")
                    ) {
                        Text(
                            text = errorMsg,
                            style = MaterialTheme.typography.labelSmall,
                            color = StatusCritical,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(10.dp)
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(
                        onClick = onDismissRequest,
                        enabled = !state.isSaving,
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("backlog_cancel_button")
                    ) {
                        Text("Cancel")
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                    Button(
                        onClick = onSubmit,
                        enabled = canSubmit,
                        colors = ButtonDefaults.buttonColors(containerColor = StatusCritical),
                        modifier = Modifier
                            .heightIn(min = 48.dp)
                            .testTag("save_backlog_button")
                    ) {
                        if (state.isSaving) {
                            CircularProgressIndicator(
                                modifier = Modifier
                                    .size(16.dp)
                                    .testTag("backlog_saving_indicator"),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text("Saving...")
                        } else {
                            Text("Save Backlog")
                        }
                    }
                }
            }
        }
    }

    if (state.showDiscardConfirmation && !state.isSaving) {
        AlertDialog(
            onDismissRequest = onCancelDiscard,
            title = { Text("Discard unsaved backlog?") },
            text = { Text("Your backlog draft has not been saved yet.") },
            confirmButton = {
                TextButton(
                    onClick = onConfirmDiscard,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("confirm_discard_backlog_button")
                ) {
                    Text("Discard", color = StatusCritical)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = onCancelDiscard,
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .testTag("keep_editing_backlog_button")
                ) {
                    Text("Keep Editing")
                }
            },
            modifier = Modifier.testTag("backlog_discard_confirmation_dialog")
        )
    }
}

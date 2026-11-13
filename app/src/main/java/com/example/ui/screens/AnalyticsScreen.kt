package com.example.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.automirrored.filled.TrendingUp
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.model.*
import com.example.data.repository.MilestoneBadgeState
import com.example.data.repository.MilestoneId
import com.example.data.repository.StudyStatsCalculator
import com.example.ui.components.MetricStatCard
import com.example.ui.components.SubjectBadge
import com.example.ui.theme.*
import java.time.LocalDate
import java.util.Locale

@Composable
fun AnalyticsScreen(
    profile: UserProfileEntity?,
    subjects: List<SubjectEntity>,
    chapters: List<ChapterEntity>,
    tasks: List<TaskEntity>,
    studyLogs: List<StudyLogEntity>,
    todayDate: String = LocalDate.now().toString()
) {
    val parsedToday = remember(todayDate) {
        runCatching { LocalDate.parse(todayDate) }.getOrElse { LocalDate.now() }
    }
    val totalMinutesStudied = remember(tasks, studyLogs) {
        StudyStatsCalculator.calculateTotalStudyMinutes(tasks, studyLogs)
    }
    val totalHoursStudied = totalMinutesStudied / 60f
    val totalChapters = chapters.size
    val masteredChapters = remember(chapters) { chapters.count { it.status == "MASTERED" } }
    val syllabusPercentage = if (totalChapters > 0) (masteredChapters * 100) / totalChapters else 0

    val weeklyPoints = remember(studyLogs, parsedToday) {
        StudyStatsCalculator.calculateLast7DaysStudy(studyLogs, parsedToday)
    }
    val weeklyTotalMinutes = remember(weeklyPoints) { weeklyPoints.sumOf { it.totalMinutes } }
    val maxDayMinutes = remember(weeklyPoints) {
        maxOf(60, weeklyPoints.maxOfOrNull { it.totalMinutes } ?: 0)
    }

    val milestones = remember(profile, chapters, tasks, studyLogs, parsedToday) {
        StudyStatsCalculator.evaluateMilestones(
            profile = profile,
            chapters = chapters,
            tasks = tasks,
            studyLogs = studyLogs,
            today = parsedToday
        )
    }
    val unlockedMilestonesCount = remember(milestones) { milestones.count { it.isUnlocked } }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .testTag("analytics_screen"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Header
        item {
            Column {
                Text(
                    text = "Performance & Consistency",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "Weekly study hour distribution & syllabus readiness",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // Summary Cards Grid
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                MetricStatCard(
                    title = "Total Study Hours",
                    value = "${String.format(Locale.US, "%.1f", totalHoursStudied)}h",
                    subtitle = "Self-study + Problem Solving",
                    icon = Icons.Default.QueryBuilder,
                    iconTint = IndigoPrimary,
                    modifier = Modifier.weight(1f)
                )
                MetricStatCard(
                    title = "Syllabus Mastery",
                    value = "$syllabusPercentage%",
                    subtitle = "$masteredChapters of $totalChapters Chapters",
                    icon = Icons.AutoMirrored.Filled.TrendingUp,
                    iconTint = StatusSuccess,
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // Streak & Weekly Consistency Card (Last 7 Calendar Days from study_logs)
        item {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("weekly_consistency_card"),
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
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Weekly Consistency Score",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "Last 7 days: ${StudyStatsCalculator.formatCompactMinutes(weeklyTotalMinutes)} • Streak: ${profile?.streakCurrent ?: 0}d (Best: ${profile?.streakLongest ?: 0}d)",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        Icon(
                            Icons.Default.LocalFireDepartment,
                            contentDescription = "Study Streak",
                            tint = AmberTertiary,
                            modifier = Modifier.size(30.dp)
                        )
                    }

                    Spacer(modifier = Modifier.height(16.dp))

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(124.dp)
                            .testTag("weekly_chart_row"),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.Bottom
                    ) {
                        weeklyPoints.forEach { point ->
                            val hasStudy = point.totalMinutes > 0
                            val isToday = point.date == parsedToday
                            val valueLabel = StudyStatsCalculator.formatCompactMinutes(point.totalMinutes)

                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.Bottom,
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxHeight()
                            ) {
                                Text(
                                    text = valueLabel,
                                    fontSize = 10.sp,
                                    fontWeight = if (hasStudy) FontWeight.Bold else FontWeight.Normal,
                                    color = if (hasStudy) MaterialTheme.colorScheme.onSurface
                                    else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                                    modifier = Modifier.testTag("weekly_chart_value_${point.date}")
                                )
                                Spacer(modifier = Modifier.height(4.dp))

                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .fillMaxWidth(),
                                    contentAlignment = Alignment.BottomCenter
                                ) {
                                    if (hasStudy) {
                                        val heightFraction = (point.totalMinutes.toFloat() / maxDayMinutes.toFloat())
                                            .coerceIn(0.1f, 1f)
                                        Box(
                                            modifier = Modifier
                                                .width(22.dp)
                                                .fillMaxHeight(heightFraction)
                                                .clip(RoundedCornerShape(6.dp))
                                                .background(
                                                    Brush.verticalGradient(
                                                        listOf(IndigoPrimary, CyanSecondary)
                                                    )
                                                )
                                                .testTag("weekly_chart_bar_${point.date}")
                                        )
                                    } else {
                                        Box(
                                            modifier = Modifier
                                                .width(22.dp)
                                                .height(4.dp)
                                                .clip(RoundedCornerShape(2.dp))
                                                .background(MaterialTheme.colorScheme.outlineVariant)
                                                .testTag("weekly_chart_bar_${point.date}")
                                        )
                                    }
                                }

                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = point.dayLabel,
                                    fontSize = 10.sp,
                                    fontWeight = if (isToday) FontWeight.Bold else FontWeight.Normal,
                                    color = if (isToday) IndigoPrimary else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }

                    if (weeklyTotalMinutes == 0) {
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = "No study sessions recorded in the last 7 days yet.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("weekly_chart_empty_hint")
                        )
                    }
                }
            }
        }

        // Subject Readiness Breakdown
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp)
                ) {
                    Text(
                        text = "Subject Completion Matrix",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(12.dp))

                    if (subjects.isEmpty()) {
                        Text(
                            text = "No subject records available yet.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    } else {
                        subjects.forEach { subject ->
                            val subChapters = chapters.filter { it.subjectId == subject.id }
                            val subMastered = subChapters.count { it.status == "MASTERED" }
                            val subRatio = if (subChapters.isNotEmpty()) subMastered.toFloat() / subChapters.size else 0f

                            Column(modifier = Modifier.padding(vertical = 6.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    SubjectBadge(subjectId = subject.id)
                                    Text(
                                        text = "$subMastered / ${subChapters.size} Chapters (${(subRatio * 100).toInt()}%)",
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                                Spacer(modifier = Modifier.height(4.dp))
                                LinearProgressIndicator(
                                    progress = { subRatio },
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(6.dp)
                                        .clip(RoundedCornerShape(3.dp)),
                                    color = when (subject.id) {
                                        "physics" -> PhysicsBlue
                                        "chemistry" -> ChemistryCyan
                                        "mathematics" -> MathsPurple
                                        else -> BiologyGreen
                                    }
                                )
                            }
                        }
                    }
                }
            }
        }

        // Aspirant Milestone Badges (Evaluated from Real Room Data)
        item {
            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("milestone_badges_card"),
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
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
                        Text(
                            text = "Aspirant Milestone Badges",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = "$unlockedMilestonesCount / ${milestones.size} Unlocked",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = if (unlockedMilestonesCount > 0) StatusSuccess
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("milestones_unlocked_summary")
                        )
                    }

                    milestones.chunked(2).forEach { rowItems ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            rowItems.forEach { badge ->
                                val (icon, tint) = milestoneVisuals(badge.id)
                                MilestoneBadgeItem(
                                    badge = badge,
                                    icon = icon,
                                    accentTint = tint,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            if (rowItems.size == 1) {
                                Spacer(modifier = Modifier.weight(1f))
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

private fun milestoneVisuals(id: MilestoneId): Pair<ImageVector, Color> = when (id) {
    MilestoneId.FIRST_STUDY_SESSION -> Icons.Default.PlayCircle to CyanSecondary
    MilestoneId.FIVE_STUDY_SESSIONS -> Icons.Default.Bolt to IndigoPrimary
    MilestoneId.TEN_COMPLETED_TASKS -> Icons.Default.TaskAlt to StatusSuccess
    MilestoneId.SEVEN_DAY_STREAK -> Icons.Default.LocalFireDepartment to AmberTertiary
    MilestoneId.FIRST_MASTERED_CHAPTER -> Icons.AutoMirrored.Filled.MenuBook to MathsPurple
    MilestoneId.TEN_HOURS_STUDY -> Icons.Default.EmojiEvents to PhysicsBlue
}

@Composable
private fun MilestoneBadgeItem(
    badge: MilestoneBadgeState,
    icon: ImageVector,
    accentTint: Color,
    modifier: Modifier = Modifier
) {
    val containerColor = if (badge.isUnlocked) {
        accentTint.copy(alpha = 0.14f)
    } else {
        MaterialTheme.colorScheme.surface.copy(alpha = 0.5f)
    }
    val borderColor = if (badge.isUnlocked) {
        accentTint.copy(alpha = 0.55f)
    } else {
        MaterialTheme.colorScheme.outlineVariant
    }
    val iconTint = if (badge.isUnlocked) {
        accentTint
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
    }

    Box(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(containerColor)
            .border(1.dp, borderColor, RoundedCornerShape(12.dp))
            .padding(10.dp)
            .testTag("milestone_badge_${badge.id.name}")
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = badge.title,
                    tint = iconTint,
                    modifier = Modifier.size(22.dp)
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    Icon(
                        imageVector = if (badge.isUnlocked) Icons.Default.CheckCircle else Icons.Default.Lock,
                        contentDescription = if (badge.isUnlocked) "Achieved" else "Locked",
                        tint = if (badge.isUnlocked) StatusSuccess else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                        modifier = Modifier.size(13.dp)
                    )
                    Text(
                        text = if (badge.isUnlocked) "Achieved" else "Locked",
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (badge.isUnlocked) StatusSuccess else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                        modifier = Modifier.testTag("milestone_status_${badge.id.name}")
                    )
                }
            }

            Text(
                text = badge.title,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.Bold,
                color = if (badge.isUnlocked) MaterialTheme.colorScheme.onSurface
                else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = badge.description,
                fontSize = 10.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = badge.progressLabel,
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (badge.isUnlocked) accentTint else MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

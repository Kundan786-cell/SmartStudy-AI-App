package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.model.ChapterEntity
import com.example.data.model.SubjectEntity
import com.example.ui.components.SubjectBadge
import com.example.ui.theme.*

@Composable
fun SubjectsScreen(
    subjects: List<SubjectEntity>,
    chapters: List<ChapterEntity>,
    onUpdateChapterProgress: (ChapterEntity, String, Int) -> Unit
) {
    var selectedSubjectId by remember { mutableStateOf("physics") }
    var selectedClassLevel by remember { mutableStateOf("ALL") }

    val currentSubject = subjects.firstOrNull { it.id == selectedSubjectId }
    val currentChapters = chapters.filter { it.subjectId == selectedSubjectId }
    val filteredChapters = currentChapters.filter {
        if (selectedClassLevel == "ALL") true else it.classLevel == selectedClassLevel
    }

    val masteredCount = currentChapters.count { it.status == "MASTERED" }
    val progress = if (currentChapters.isNotEmpty()) masteredCount.toFloat() / currentChapters.size else 0f

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .testTag("subjects_screen"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Screen Header
        item {
            Column {
                Text(
                    text = "Syllabus Mastery Directory",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "High-yield topics, weightage & revision formula sheets",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // Subject Tabs Row
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                subjects.forEach { subject ->
                    val isSelected = selectedSubjectId == subject.id
                    val color = when (subject.id) {
                        "physics" -> PhysicsBlue
                        "chemistry" -> ChemistryCyan
                        "mathematics" -> MathsPurple
                        else -> BiologyGreen
                    }
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (isSelected) color.copy(alpha = 0.2f) else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f))
                            .border(1.5.dp, if (isSelected) color else Color.Transparent, RoundedCornerShape(12.dp))
                            .clickable { selectedSubjectId = subject.id }
                            .padding(vertical = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = subject.name,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                            color = if (isSelected) color else MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }
        }

        // Subject Progress Summary Card
        item {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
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
                        Column {
                            Text(
                                text = "${currentSubject?.name ?: "Subject"} Syllabus Progress",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = "$masteredCount of ${currentChapters.size} Chapters Mastered",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(
                            text = "${(progress * 100).toInt()}%",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            color = IndigoPrimary
                        )
                    }
                    Spacer(modifier = Modifier.height(10.dp))
                    LinearProgressIndicator(
                        progress = { progress },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(8.dp)
                            .clip(RoundedCornerShape(4.dp)),
                        color = IndigoPrimary
                    )
                }
            }
        }

        // Class 11 vs 12 Filter Chips
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("ALL" to "All Classes", "11" to "Class 11", "12" to "Class 12").forEach { (key, label) ->
                    FilterChip(
                        selected = selectedClassLevel == key,
                        onClick = { selectedClassLevel = key },
                        label = { Text(label, fontSize = 11.sp) }
                    )
                }
            }
        }

        // Chapter List
        items(filteredChapters, key = { it.id }) { chapter ->
            var isExpanded by remember { mutableStateOf(false) }

            Card(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("chapter_card_${chapter.id}"),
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
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                SuggestionChip(
                                    onClick = {},
                                    label = { Text("Class ${chapter.classLevel}", fontSize = 9.sp) },
                                    modifier = Modifier.height(24.dp)
                                )
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(4.dp))
                                        .background(
                                            if (chapter.weightageInTargetExam == "HIGH") StatusWarning.copy(alpha = 0.15f)
                                            else IndigoPrimary.copy(alpha = 0.15f)
                                        )
                                        .padding(horizontal = 6.dp, vertical = 2.dp)
                                ) {
                                    Text(
                                        text = "${chapter.weightageInTargetExam} WEIGHTAGE",
                                        fontSize = 9.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = if (chapter.weightageInTargetExam == "HIGH") StatusWarning else IndigoPrimary
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = chapter.name,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold
                            )
                        }

                        IconButton(onClick = { isExpanded = !isExpanded }) {
                            Icon(
                                imageVector = if (isExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                contentDescription = "Expand"
                            )
                        }
                    }

                    // Confidence and status row
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Confidence: ", style = MaterialTheme.typography.labelSmall)
                            (1..5).forEach { star ->
                                val isFilled = star <= chapter.confidenceLevel
                                Icon(
                                    imageVector = if (isFilled) Icons.Default.Star else Icons.Default.StarBorder,
                                    contentDescription = null,
                                    tint = if (isFilled) AmberTertiary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.3f),
                                    modifier = Modifier
                                        .size(18.dp)
                                        .clickable { onUpdateChapterProgress(chapter, chapter.status, star) }
                                )
                            }
                        }

                        // Status Badge / Dropdown toggle
                        val statusLabel = when (chapter.status) {
                            "MASTERED" -> "Mastered"
                            "THEORY_IN_PROGRESS" -> "In Theory"
                            "PRACTICE_PENDING" -> "Practice Needed"
                            "REVISION_PENDING" -> "Revision Needed"
                            else -> "Not Started"
                        }
                        val statusColor = when (chapter.status) {
                            "MASTERED" -> StatusSuccess
                            "THEORY_IN_PROGRESS" -> CyanSecondary
                            "PRACTICE_PENDING" -> StatusWarning
                            "REVISION_PENDING" -> IndigoPrimary
                            else -> MaterialTheme.colorScheme.onSurfaceVariant
                        }

                        FilledTonalButton(
                            onClick = {
                                val nextStatus = when (chapter.status) {
                                    "NOT_STARTED" -> "THEORY_IN_PROGRESS"
                                    "THEORY_IN_PROGRESS" -> "PRACTICE_PENDING"
                                    "PRACTICE_PENDING" -> "REVISION_PENDING"
                                    "REVISION_PENDING" -> "MASTERED"
                                    else -> "NOT_STARTED"
                                }
                                onUpdateChapterProgress(chapter, nextStatus, chapter.confidenceLevel)
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            modifier = Modifier.height(28.dp)
                        ) {
                            Text(statusLabel, fontSize = 10.sp, color = statusColor, fontWeight = FontWeight.Bold)
                        }
                    }

                    // Expanded Formula Sheet
                    AnimatedVisibility(visible = isExpanded) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 10.dp)
                                .clip(RoundedCornerShape(8.dp))
                                .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.7f))
                                .padding(12.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    Icons.Default.MenuBook,
                                    contentDescription = null,
                                    tint = IndigoPrimary,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "High-Yield Formulae & Key Points",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = IndigoPrimary
                                )
                            }
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = chapter.keyFormulaSummary.ifBlank { "Core definitions, derivations, and practice problem sets available." },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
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

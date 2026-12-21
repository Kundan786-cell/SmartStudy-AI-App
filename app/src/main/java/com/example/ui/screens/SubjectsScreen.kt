package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.MenuBook
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FilterAltOff
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.StarBorder
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.model.ChapterEntity
import com.example.data.model.SubjectEntity
import com.example.ui.theme.*
import com.example.viewmodel.StudyViewModel
import com.example.viewmodel.SubjectsFilterState

private fun subjectAccentColor(subjectId: String): Color = when (subjectId.lowercase()) {
    "physics" -> PhysicsBlue
    "chemistry" -> ChemistryCyan
    "mathematics", "maths" -> MathsPurple
    "biology" -> BiologyGreen
    else -> IndigoPrimary
}

private fun nextChapterStatus(currentStatus: String): String = when (currentStatus) {
    "NOT_STARTED" -> "THEORY_IN_PROGRESS"
    "THEORY_IN_PROGRESS" -> "PRACTICE_PENDING"
    "PRACTICE_PENDING" -> "REVISION_PENDING"
    "REVISION_PENDING" -> "MASTERED"
    else -> "NOT_STARTED"
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SubjectsScreen(
    subjects: List<SubjectEntity>,
    chapters: List<ChapterEntity>,
    onUpdateChapterProgress: (ChapterEntity, String, Int) -> Unit,
    selectedSubjectId: String? = null,
    selectedClassLevel: String = "ALL",
    onSelectSubject: ((String?) -> Unit)? = null,
    onSelectClassLevel: ((String) -> Unit)? = null
) {
    var localSelectedSubjectId by rememberSaveable { mutableStateOf<String?>(null) }
    var localSelectedClassLevel by rememberSaveable { mutableStateOf("ALL") }
    var expandedChapterIds by rememberSaveable { mutableStateOf(ArrayList<String>()) }

    val rawSubjectId = if (onSelectSubject != null) selectedSubjectId else localSelectedSubjectId
    val rawClassLevel = if (onSelectClassLevel != null) selectedClassLevel else localSelectedClassLevel

    val resolvedFilter = remember(rawSubjectId, rawClassLevel, subjects) {
        StudyViewModel.resolveSubjectsFilter(
            SubjectsFilterState(
                selectedSubjectId = rawSubjectId,
                selectedClassLevel = rawClassLevel
            ),
            subjects
        )
    }
    val activeSubjectId = resolvedFilter.selectedSubjectId
    val activeClassLevel = resolvedFilter.selectedClassLevel

    val handleSelectSubject: (String) -> Unit = { subjectId ->
        if (onSelectSubject != null) onSelectSubject(subjectId) else localSelectedSubjectId = subjectId
    }
    val handleSelectClassLevel: (String) -> Unit = { classLevel ->
        if (onSelectClassLevel != null) onSelectClassLevel(classLevel) else localSelectedClassLevel = classLevel
    }

    val currentSubject = remember(subjects, activeSubjectId) {
        subjects.firstOrNull { it.id == activeSubjectId }
    }
    val currentChapters = remember(chapters, activeSubjectId) {
        if (activeSubjectId == null) emptyList()
        else chapters.filter { it.subjectId == activeSubjectId }
    }
    val validChapterIds = remember(currentChapters) {
        currentChapters.mapTo(HashSet()) { it.id }
    }
    // Read-only derived set: never mutates rememberSaveable state during ordinary composition.
    val effectiveExpandedIds = remember(expandedChapterIds, validChapterIds) {
        expandedChapterIds.filterTo(HashSet()) { it in validChapterIds }
    }
    val filteredChapters = remember(currentChapters, activeClassLevel) {
        if (activeClassLevel == "ALL") {
            currentChapters
        } else {
            currentChapters.filter { it.classLevel.trim() == activeClassLevel }
        }
    }
    val masteredCount = remember(currentChapters) {
        currentChapters.count { it.status == "MASTERED" }
    }
    val progress = remember(masteredCount, currentChapters.size) {
        if (currentChapters.isNotEmpty()) masteredCount.toFloat() / currentChapters.size else 0f
    }

    val subjectTabRowState = rememberLazyListState()
    LaunchedEffect(activeSubjectId, subjects) {
        val targetId = activeSubjectId ?: return@LaunchedEffect
        val index = subjects.indexOfFirst { it.id == targetId }
        if (index >= 0) {
            subjectTabRowState.animateScrollToItem(index)
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .testTag("subjects_screen"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Screen Header
        item(key = "subjects_header") {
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

        // Empty State 1: No subjects available
        if (subjects.isEmpty() || currentSubject == null) {
            item(key = "empty_no_subjects") {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("subjects_empty_no_subjects"),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
                    )
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.MenuBook,
                            contentDescription = null,
                            tint = IndigoPrimary,
                            modifier = Modifier.size(40.dp)
                        )
                        Text(
                            text = "No subjects available yet",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            textAlign = TextAlign.Center
                        )
                        Text(
                            text = "Subjects appear here once your syllabus is initialized or imported.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
        } else {
            // Responsive Subject Tabs Row
            item(key = "subjects_tab_row") {
                LazyRow(
                    state = subjectTabRowState,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("subjects_tab_row")
                ) {
                    items(subjects, key = { it.id }) { subject ->
                        val isSelected = activeSubjectId == subject.id
                        val color = subjectAccentColor(subject.id)
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = if (isSelected) color.copy(alpha = 0.2f)
                            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f),
                            border = BorderStroke(
                                width = 1.5.dp,
                                color = if (isSelected) color else Color.Transparent
                            ),
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .clickable(role = Role.Tab) { handleSelectSubject(subject.id) }
                                .semantics { selected = isSelected }
                                .testTag("subject_tab_${subject.id}")
                        ) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
                            ) {
                                Text(
                                    text = subject.name,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                    color = if (isSelected) color else MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
            }

            // Subject Progress Summary Card
            item(key = "subjects_progress_card") {
                val accent = subjectAccentColor(currentSubject.id)
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("subjects_progress_card"),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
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
                                    text = "${currentSubject.name} Syllabus Progress",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                Text(
                                    text = "$masteredCount of ${currentChapters.size} Chapters Mastered",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.testTag("subjects_progress_text")
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "${(progress * 100).toInt()}%",
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                                color = accent,
                                modifier = Modifier.testTag("subjects_progress_percent")
                            )
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(8.dp)
                                .clip(RoundedCornerShape(4.dp)),
                            color = accent
                        )
                    }
                }
            }

            // Empty State 2: Valid subject with no chapters
            if (currentChapters.isEmpty()) {
                item(key = "empty_no_chapters") {
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("subjects_empty_no_chapters"),
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
                        )
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.MenuBook,
                                contentDescription = null,
                                tint = subjectAccentColor(currentSubject.id),
                                modifier = Modifier.size(36.dp)
                            )
                            Text(
                                text = "No chapters added for ${currentSubject.name}",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                textAlign = TextAlign.Center
                            )
                            Text(
                                text = "Chapters for this subject will appear here once added.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }
            } else {
                // Class 11 vs 12 Filter Chips
                item(key = "class_filter_row") {
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        listOf("ALL" to "All Classes", "11" to "Class 11", "12" to "Class 12").forEach { (key, label) ->
                            val isSelected = activeClassLevel == key
                            FilterChip(
                                selected = isSelected,
                                onClick = { handleSelectClassLevel(key) },
                                label = { Text(label, fontSize = 12.sp) },
                                modifier = Modifier.testTag("subjects_class_chip_$key")
                            )
                        }
                    }
                }

                // Empty State 3: No chapters matching selected class
                if (filteredChapters.isEmpty()) {
                    item(key = "empty_class_filter") {
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("subjects_empty_class_filter"),
                            shape = RoundedCornerShape(16.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.4f)
                            )
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.FilterAltOff,
                                    contentDescription = null,
                                    tint = IndigoPrimary,
                                    modifier = Modifier.size(36.dp)
                                )
                                Text(
                                    text = "No Class $activeClassLevel chapters in ${currentSubject.name}",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    textAlign = TextAlign.Center
                                )
                                Text(
                                    text = "Switch back to All Classes to view available chapters.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center
                                )
                                TextButton(
                                    onClick = { handleSelectClassLevel("ALL") },
                                    modifier = Modifier
                                        .heightIn(min = 48.dp)
                                        .testTag("subjects_reset_class_filter_button")
                                ) {
                                    Text("Show All Classes", fontWeight = FontWeight.Bold)
                                }
                            }
                        }
                    }
                } else {
                    // Content State 4: Chapter Cards
                    items(filteredChapters, key = { it.id }) { chapter ->
                        val isExpanded = chapter.id in effectiveExpandedIds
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

                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("chapter_card_${chapter.id}"),
                            shape = RoundedCornerShape(14.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.7f)
                            ),
                            border = CardDefaults.outlinedCardBorder().copy(
                                brush = androidx.compose.ui.graphics.SolidColor(
                                    MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)
                                )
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
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            Surface(
                                                shape = RoundedCornerShape(6.dp),
                                                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.7f),
                                                border = BorderStroke(
                                                    1.dp,
                                                    MaterialTheme.colorScheme.outline.copy(alpha = 0.3f)
                                                ),
                                                modifier = Modifier.testTag("chapter_class_badge_${chapter.id}")
                                            ) {
                                                Text(
                                                    text = "Class ${chapter.classLevel.trim()}",
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.Medium,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                                )
                                            }
                                            Box(
                                                modifier = Modifier
                                                    .clip(RoundedCornerShape(4.dp))
                                                    .background(
                                                        if (chapter.weightageInTargetExam == "HIGH") {
                                                            StatusWarning.copy(alpha = 0.15f)
                                                        } else {
                                                            IndigoPrimary.copy(alpha = 0.15f)
                                                        }
                                                    )
                                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                                            ) {
                                                Text(
                                                    text = "${chapter.weightageInTargetExam} WEIGHTAGE",
                                                    fontSize = 10.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    color = if (chapter.weightageInTargetExam == "HIGH") {
                                                        StatusWarning
                                                    } else {
                                                        IndigoPrimary
                                                    }
                                                )
                                            }
                                        }
                                        Spacer(modifier = Modifier.height(6.dp))
                                        Text(
                                            text = chapter.name,
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }

                                    IconButton(
                                        onClick = {
                                            val updated = LinkedHashSet<String>()
                                            for (id in expandedChapterIds) {
                                                if (id in validChapterIds) updated.add(id)
                                            }
                                            if (!updated.add(chapter.id)) {
                                                updated.remove(chapter.id)
                                            }
                                            expandedChapterIds = ArrayList(updated)
                                        },
                                        modifier = Modifier
                                            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                            .testTag("chapter_expand_button_${chapter.id}")
                                    ) {
                                        Icon(
                                            imageVector = if (isExpanded) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                                            contentDescription = if (isExpanded) {
                                                "Collapse formula sheet for ${chapter.name}"
                                            } else {
                                                "Expand formula sheet for ${chapter.name}"
                                            }
                                        )
                                    }
                                }

                                Spacer(modifier = Modifier.height(8.dp))

                                // Confidence and status controls wrap cleanly on compact widths (e.g., 320dp)
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Column(modifier = Modifier.align(Alignment.CenterVertically)) {
                                        Text(
                                            text = "Confidence (${chapter.confidenceLevel}/5)",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(0.dp),
                                            verticalArrangement = Arrangement.spacedBy(0.dp)
                                        ) {
                                            (1..5).forEach { star ->
                                                val isFilled = star <= chapter.confidenceLevel
                                                IconButton(
                                                    onClick = {
                                                        onUpdateChapterProgress(chapter, chapter.status, star)
                                                    },
                                                    modifier = Modifier
                                                        .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                                                        .semantics {
                                                            selected = star == chapter.confidenceLevel
                                                        }
                                                        .testTag("chapter_confidence_star_${chapter.id}_$star")
                                                ) {
                                                    Icon(
                                                        imageVector = if (isFilled) Icons.Default.Star else Icons.Default.StarBorder,
                                                        contentDescription = "Set confidence for ${chapter.name} to $star of 5 stars",
                                                        tint = if (isFilled) AmberTertiary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f),
                                                        modifier = Modifier.size(22.dp)
                                                    )
                                                }
                                            }
                                        }
                                    }

                                    FilledTonalButton(
                                        onClick = {
                                            onUpdateChapterProgress(
                                                chapter,
                                                nextChapterStatus(chapter.status),
                                                chapter.confidenceLevel
                                            )
                                        },
                                        modifier = Modifier
                                            .align(Alignment.CenterVertically)
                                            .heightIn(min = 48.dp)
                                            .semantics {
                                                contentDescription = "Chapter status for ${chapter.name}: $statusLabel. Double tap to advance status."
                                            }
                                            .testTag("chapter_status_button_${chapter.id}")
                                    ) {
                                        Text(
                                            text = statusLabel,
                                            fontSize = 12.sp,
                                            color = statusColor,
                                            fontWeight = FontWeight.Bold
                                        )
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
                                            .testTag("chapter_formula_sheet_${chapter.id}")
                                    ) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Icon(
                                                imageVector = Icons.AutoMirrored.Filled.MenuBook,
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
                                            text = chapter.keyFormulaSummary.ifBlank {
                                                "Core definitions, derivations, and practice problem sets available."
                                            },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        item(key = "subjects_bottom_spacer") {
            Spacer(modifier = Modifier.height(60.dp))
        }
    }
}

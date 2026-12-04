package com.example.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.FolderOff
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.HourglassTop
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.data.export.StagedFileIntegrityResult
import com.example.data.export.StudyImportExecuteResult
import com.example.data.export.StudyImportFailureReason
import com.example.data.export.StudyImportPrepareResult
import com.example.data.export.StudyImportStageResult
import com.example.ui.theme.MyApplicationTheme

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ImportErrorCard(
    state: ImportErrorUiState,
    modifier: Modifier = Modifier,
    onRetry: (() -> Unit)? = null,
    onSelectAnotherFile: (() -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
    initiallyExpandedDetails: Boolean = false
) {
    val descriptor = state.descriptor
    val accentColor = resolveSeverityAccentColor(descriptor.severity)
    val categoryIcon = resolveCategoryIcon(descriptor.category)
    val hasTechnicalDetails = !state.technicalMessage.isNullOrBlank()
    var detailsExpanded by rememberSaveable(state.reason, state.technicalMessage) {
        mutableStateOf(initiallyExpandedDetails)
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .widthIn(max = 600.dp)
            .testTag("import_error_card"),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 2.dp,
        border = BorderStroke(1.dp, accentColor.copy(alpha = 0.45f))
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(accentColor.copy(alpha = 0.08f))
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Header: Icon badge + Category label + Title + optional close IconButton
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.Top
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(accentColor.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = categoryIcon,
                        contentDescription = null,
                        tint = accentColor,
                        modifier = Modifier.size(22.dp)
                    )
                }

                Column(
                    modifier = Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = accentColor.copy(alpha = 0.16f),
                        modifier = Modifier
                            .semantics(mergeDescendants = true) {}
                            .testTag("import_error_category_badge")
                    ) {
                        Text(
                            text = stringResource(descriptor.categoryLabelRes).uppercase(),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = accentColor,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                        )
                    }

                    Text(
                        text = stringResource(descriptor.titleRes),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier
                            .semantics { heading() }
                            .testTag("import_error_title")
                    )
                }

                if (onDismiss != null) {
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("import_error_close_button")
                    ) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = stringResource(R.string.import_error_dismiss_cd),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // Primary descriptive message
            Text(
                text = stringResource(descriptor.descriptionRes),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.testTag("import_error_description")
            )

            // Status Code & Optional Source Filename Chips
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.75f),
                    border = BorderStroke(
                        1.dp,
                        MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)
                    ),
                    modifier = Modifier
                        .semantics(mergeDescendants = true) {}
                        .testTag("import_error_status_code")
                ) {
                    Text(
                        text = stringResource(R.string.import_error_code_label, state.reason.name),
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp)
                    )
                }

                state.sourceFileName?.let { fileName ->
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.75f),
                        border = BorderStroke(
                            1.dp,
                            MaterialTheme.colorScheme.outline.copy(alpha = 0.45f)
                        ),
                        modifier = Modifier
                            .semantics(mergeDescendants = true) {}
                            .testTag("import_error_source_file")
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Filled.InsertDriveFile,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(14.dp)
                            )
                            Text(
                                text = stringResource(R.string.import_error_file_label, fileName),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }

            // Actionable Recovery Guidance + Safety Note
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("import_error_guidance_box")
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Lightbulb,
                            contentDescription = null,
                            tint = accentColor,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = stringResource(R.string.import_error_suggested_action_label),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }

                    Text(
                        text = stringResource(descriptor.guidanceRes),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("import_error_guidance_text")
                    )

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.padding(top = 2.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Shield,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.secondary,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = stringResource(
                                if (state.stagedFilePreserved) {
                                    R.string.import_error_preview_preserved_note
                                } else {
                                    R.string.import_error_data_untouched_note
                                }
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.testTag("import_error_safety_note")
                        )
                    }
                }
            }

            // Expandable Technical Diagnostic Message
            if (hasTechnicalDetails) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { detailsExpanded = !detailsExpanded }
                            .padding(horizontal = 8.dp, vertical = 8.dp)
                            .testTag("import_error_details_toggle"),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = stringResource(
                                if (detailsExpanded) {
                                    R.string.import_error_technical_details_hide
                                } else {
                                    R.string.import_error_technical_details_show
                                }
                            ),
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Icon(
                            imageVector = if (detailsExpanded) {
                                Icons.Default.ExpandLess
                            } else {
                                Icons.Default.ExpandMore
                            },
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                    }

                    AnimatedVisibility(visible = detailsExpanded) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            border = BorderStroke(
                                1.dp,
                                MaterialTheme.colorScheme.outline.copy(alpha = 0.4f)
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = state.technicalMessage.orEmpty(),
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .padding(12.dp)
                                    .testTag("import_error_technical_message")
                            )
                        }
                    }
                }
            }

            // Recovery & Dismissal Actions
            val showRetry = state.isRetryable && onRetry != null
            val showChooseFile = onSelectAnotherFile != null
            val showDismiss = onDismiss != null
            if (showRetry || showChooseFile || showDismiss) {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (showDismiss) {
                        TextButton(
                            onClick = onDismiss!!,
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("import_error_dismiss_button")
                        ) {
                            Text(
                                text = stringResource(R.string.import_error_action_dismiss),
                                fontWeight = FontWeight.Medium
                            )
                        }
                    }

                    if (showChooseFile) {
                        if (showRetry) {
                            OutlinedButton(
                                onClick = onSelectAnotherFile!!,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("import_error_reselect_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Default.FolderOpen,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = stringResource(R.string.import_error_action_choose_file),
                                    fontWeight = FontWeight.SemiBold
                                )
                            }
                        } else {
                            Button(
                                onClick = onSelectAnotherFile!!,
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = MaterialTheme.colorScheme.primary
                                ),
                                modifier = Modifier
                                    .heightIn(min = 48.dp)
                                    .testTag("import_error_reselect_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Default.FolderOpen,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = stringResource(R.string.import_error_action_choose_file),
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }

                    if (showRetry) {
                        Button(
                            onClick = onRetry!!,
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.primary
                            ),
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("import_error_retry_button")
                        ) {
                            Icon(
                                imageVector = Icons.Default.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = stringResource(R.string.import_error_action_retry),
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun ImportErrorCard(
    failure: StudyImportStageResult.Failure,
    modifier: Modifier = Modifier,
    onRetry: (() -> Unit)? = null,
    onSelectAnotherFile: (() -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
    initiallyExpandedDetails: Boolean = false
) {
    ImportErrorCard(
        state = ImportErrorFormatter.fromStageFailure(failure),
        modifier = modifier,
        onRetry = onRetry,
        onSelectAnotherFile = onSelectAnotherFile,
        onDismiss = onDismiss,
        initiallyExpandedDetails = initiallyExpandedDetails
    )
}

@Composable
fun ImportErrorCard(
    failure: StudyImportPrepareResult.Failure,
    modifier: Modifier = Modifier,
    onRetry: (() -> Unit)? = null,
    onSelectAnotherFile: (() -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
    initiallyExpandedDetails: Boolean = false
) {
    ImportErrorCard(
        state = ImportErrorFormatter.fromPrepareFailure(failure),
        modifier = modifier,
        onRetry = onRetry,
        onSelectAnotherFile = onSelectAnotherFile,
        onDismiss = onDismiss,
        initiallyExpandedDetails = initiallyExpandedDetails
    )
}

@Composable
fun ImportErrorCard(
    failure: StudyImportExecuteResult.Failure,
    modifier: Modifier = Modifier,
    sourceFileName: String? = null,
    onRetry: (() -> Unit)? = null,
    onSelectAnotherFile: (() -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
    initiallyExpandedDetails: Boolean = false
) {
    ImportErrorCard(
        state = ImportErrorFormatter.fromExecuteFailure(failure, sourceFileName),
        modifier = modifier,
        onRetry = onRetry,
        onSelectAnotherFile = onSelectAnotherFile,
        onDismiss = onDismiss,
        initiallyExpandedDetails = initiallyExpandedDetails
    )
}

@Composable
fun ImportErrorCard(
    failure: StagedFileIntegrityResult.Failure,
    modifier: Modifier = Modifier,
    sourceFileName: String? = null,
    onRetry: (() -> Unit)? = null,
    onSelectAnotherFile: (() -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
    initiallyExpandedDetails: Boolean = false
) {
    ImportErrorCard(
        state = ImportErrorFormatter.fromIntegrityFailure(failure, sourceFileName),
        modifier = modifier,
        onRetry = onRetry,
        onSelectAnotherFile = onSelectAnotherFile,
        onDismiss = onDismiss,
        initiallyExpandedDetails = initiallyExpandedDetails
    )
}

@Composable
fun ImportErrorCard(
    reason: StudyImportFailureReason,
    modifier: Modifier = Modifier,
    technicalMessage: String? = null,
    sourceFileName: String? = null,
    isRetryable: Boolean? = null,
    stagedFilePreserved: Boolean = false,
    onRetry: (() -> Unit)? = null,
    onSelectAnotherFile: (() -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
    initiallyExpandedDetails: Boolean = false
) {
    ImportErrorCard(
        state = ImportErrorFormatter.fromReason(
            reason = reason,
            technicalMessage = technicalMessage,
            sourceFileName = sourceFileName,
            isRetryable = isRetryable,
            stagedFilePreserved = stagedFilePreserved
        ),
        modifier = modifier,
        onRetry = onRetry,
        onSelectAnotherFile = onSelectAnotherFile,
        onDismiss = onDismiss,
        initiallyExpandedDetails = initiallyExpandedDetails
    )
}

@Composable
private fun resolveSeverityAccentColor(severity: ImportErrorSeverity): Color {
    return when (severity) {
        ImportErrorSeverity.CRITICAL -> MaterialTheme.colorScheme.error
        ImportErrorSeverity.WARNING -> MaterialTheme.colorScheme.tertiary
        ImportErrorSeverity.INFO -> MaterialTheme.colorScheme.secondary
    }
}

private fun resolveCategoryIcon(category: ImportErrorCategory): ImageVector {
    return when (category) {
        ImportErrorCategory.FILE_ACCESS -> Icons.Default.FolderOff
        ImportErrorCategory.VALIDATION -> Icons.Default.ErrorOutline
        ImportErrorCategory.COMPATIBILITY -> Icons.Default.SystemUpdate
        ImportErrorCategory.INTEGRITY -> Icons.Default.Security
        ImportErrorCategory.SESSION_STATE -> Icons.Default.HourglassTop
        ImportErrorCategory.STORAGE_AND_DB -> Icons.Default.Storage
        ImportErrorCategory.CANCELLED -> Icons.Default.Cancel
    }
}

@Preview(showBackground = true)
@Composable
private fun ImportErrorCardValidationDarkPreview() {
    MyApplicationTheme(darkTheme = true) {
        ImportErrorCard(
            failure = StudyImportPrepareResult.Failure(
                reason = StudyImportFailureReason.INVALID_FOREIGN_KEY,
                message = "Task #42 references missing chapterId=99.",
                sourceFileName = "smartstudy_backup_2026_11_29.json"
            ),
            modifier = Modifier.padding(16.dp),
            onSelectAnotherFile = {},
            onDismiss = {},
            initiallyExpandedDetails = true
        )
    }
}

@Preview(showBackground = true)
@Composable
private fun ImportErrorCardStorageFullLightPreview() {
    MyApplicationTheme(darkTheme = false) {
        ImportErrorCard(
            failure = StudyImportExecuteResult.Failure(
                reason = StudyImportFailureReason.DATABASE_BUSY_OR_STORAGE_FULL,
                message = "Database is busy or storage is full: database or disk is full (code 13 SQLITE_FULL)",
                isRetryable = true,
                stagedFilePreserved = true
            ),
            sourceFileName = "smartstudy_backup_2026_11_29.json",
            modifier = Modifier.padding(16.dp),
            onRetry = {},
            onSelectAnotherFile = {},
            onDismiss = {}
        )
    }
}

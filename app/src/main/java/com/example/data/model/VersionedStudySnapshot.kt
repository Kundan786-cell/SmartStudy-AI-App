package com.example.data.model

import com.example.data.db.ImportPhase

/**
 * Consistent point-in-time snapshot of all seven Room tables paired with the exact
 * [com.example.data.db.DatabaseMutationCoordinator] generation from the same read lock and
 * Room transaction.
 */
data class VersionedStudySnapshot(
    val generation: Long,
    val userProfile: UserProfileEntity?,
    val subjects: List<SubjectEntity>,
    val chapters: List<ChapterEntity>,
    val tasks: List<TaskEntity>,
    val studyLogs: List<StudyLogEntity>,
    val backlogs: List<BacklogEntity>,
    val chatMessages: List<ChatMessageEntity>
)

sealed interface VersionedSnapshotState {
    data object Loading : VersionedSnapshotState
    data class Ready(val snapshot: VersionedStudySnapshot) : VersionedSnapshotState
    data class SuppressedImportInProgress(val phase: ImportPhase) : VersionedSnapshotState
}

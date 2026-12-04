package com.example.data.export

import java.io.File

/**
 * Failure classifications produced during Stage 1 SAF staging, integrity checking,
 * and strict streaming validation of SmartStudy AI JSON backups.
 */
enum class StudyImportFailureReason {
    SAF_READ_OR_PERMISSION_ERROR,
    VIRTUAL_OR_UNREADABLE_SOURCE,
    EMPTY_FILE,
    FILE_TOO_LARGE,
    MALFORMED_JSON,
    TRAILING_JSON_CONTENT,
    DUPLICATE_JSON_KEY,
    UNKNOWN_FIELD,
    MISSING_REQUIRED_FIELD_OR_ARRAY,
    INVALID_FORMAT,
    UNSUPPORTED_FORMAT_VERSION,
    UNSUPPORTED_ROOM_SCHEMA_VERSION,
    TOO_MANY_RECORDS,
    RECORD_COUNT_MISMATCH,
    INVALID_OR_DUPLICATE_ID,
    INVALID_FOREIGN_KEY,
    INVALID_ENUM_OR_FIELD_VALUE,
    SHA256_MISMATCH,
    CANCELLED,
    IMPORT_IN_PROGRESS,
    STALE_GENERATION,
    ACTIVE_POMODORO_SESSION,
    DATABASE_BUSY_OR_STORAGE_FULL,
    DATABASE_CONSTRAINT_OR_WRITE_ERROR
}

/**
 * Compact profile metadata surfaced to the caller after staging & validation
 * without retaining full database entities in memory.
 */
data class ImportProfileSummary(
    val displayName: String,
    val grade: String,
    val stream: String,
    val targetYear: Int,
    val onboardingCompleted: Boolean
)

/**
 * Metadata and integrity anchor for a backup JSON file staged inside private cache
 * and verified by strict streaming validation.
 */
data class StagedBackupPreview(
    val stagedFile: File,
    val sourceFileName: String?,
    val byteCount: Long,
    val sha256Hex: String,
    val formatVersion: Int,
    val formatId: String,
    val exportedAt: String,
    val exportedAtEpochMillis: Long,
    val roomSchemaVersion: Int,
    val recordCounts: ExportRecordCounts,
    val profileSummary: ImportProfileSummary
)

/**
 * Outcome of copying a SAF backup URI into private cache and running strict streaming validation.
 */
sealed class StudyImportStageResult {
    data class PreviewReady(val preview: StagedBackupPreview) : StudyImportStageResult()

    data class Failure(
        val reason: StudyImportFailureReason,
        val message: String,
        val sourceFileName: String? = null
    ) : StudyImportStageResult()

    data object Cancelled : StudyImportStageResult()
}

/**
 * Outcome of re-reading a staged cache file and verifying its SHA-256 digest & size.
 */
sealed class StagedFileIntegrityResult {
    data class Verified(
        val sha256Hex: String,
        val byteCount: Long
    ) : StagedFileIntegrityResult()

    data class Failure(
        val reason: StudyImportFailureReason,
        val message: String
    ) : StagedFileIntegrityResult()
}

/**
 * Pairs a Stage 1 [StagedBackupPreview] with the coordinator generation captured when staging
 * began, enabling stale-generation rejection if a competing import committed before confirmation.
 */
data class StudyImportSessionPreview(
    val preview: StagedBackupPreview,
    val baselineGeneration: Long
)

/**
 * Repository-level outcome of capturing baseline generation and running Stage 1 staging/validation.
 */
sealed class StudyImportPrepareResult {
    data class PreviewReady(val sessionPreview: StudyImportSessionPreview) : StudyImportPrepareResult()

    data class Failure(
        val reason: StudyImportFailureReason,
        val message: String,
        val sourceFileName: String? = null
    ) : StudyImportPrepareResult()

    data object Cancelled : StudyImportPrepareResult()
}

/**
 * Outcome of executing a confirmed transactional replacement import via [com.example.data.repository.StudyRepository].
 */
sealed class StudyImportExecuteResult {
    data class Success(
        val resultingGeneration: Long,
        val importedCounts: ExportRecordCounts,
        val sourceFileName: String?,
        val exportedAt: String
    ) : StudyImportExecuteResult()

    data class Failure(
        val reason: StudyImportFailureReason,
        val message: String,
        val isRetryable: Boolean = false,
        val stagedFilePreserved: Boolean = false
    ) : StudyImportExecuteResult()

    data object Cancelled : StudyImportExecuteResult()
}


package com.example.ui.components

import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import com.example.R
import com.example.data.export.StagedFileIntegrityResult
import com.example.data.export.StudyImportExecuteResult
import com.example.data.export.StudyImportFailureReason
import com.example.data.export.StudyImportPrepareResult
import com.example.data.export.StudyImportStageResult

enum class ImportErrorSeverity {
    CRITICAL,
    WARNING,
    INFO
}

enum class ImportErrorCategory {
    FILE_ACCESS,
    VALIDATION,
    COMPATIBILITY,
    INTEGRITY,
    SESSION_STATE,
    STORAGE_AND_DB,
    CANCELLED
}

@Immutable
data class ImportErrorDescriptor(
    val reason: StudyImportFailureReason,
    val category: ImportErrorCategory,
    val severity: ImportErrorSeverity,
    @param:StringRes val categoryLabelRes: Int,
    @param:StringRes val titleRes: Int,
    @param:StringRes val descriptionRes: Int,
    @param:StringRes val guidanceRes: Int,
    val defaultRetryable: Boolean,
    val suggestsReselectFile: Boolean
)

@Immutable
data class ImportErrorUiState(
    val reason: StudyImportFailureReason,
    val technicalMessage: String? = null,
    val sourceFileName: String? = null,
    val isRetryable: Boolean = ImportErrorFormatter.describe(reason).defaultRetryable,
    val stagedFilePreserved: Boolean = false
) {
    val descriptor: ImportErrorDescriptor
        get() = ImportErrorFormatter.describe(reason)
}

object ImportErrorFormatter {

    fun fromStageFailure(failure: StudyImportStageResult.Failure): ImportErrorUiState {
        return fromReason(
            reason = failure.reason,
            technicalMessage = failure.message,
            sourceFileName = failure.sourceFileName,
            isRetryable = describe(failure.reason).defaultRetryable,
            stagedFilePreserved = false
        )
    }

    fun fromPrepareFailure(failure: StudyImportPrepareResult.Failure): ImportErrorUiState {
        return fromReason(
            reason = failure.reason,
            technicalMessage = failure.message,
            sourceFileName = failure.sourceFileName,
            isRetryable = describe(failure.reason).defaultRetryable,
            stagedFilePreserved = false
        )
    }

    fun fromExecuteFailure(
        failure: StudyImportExecuteResult.Failure,
        sourceFileName: String? = null
    ): ImportErrorUiState {
        return fromReason(
            reason = failure.reason,
            technicalMessage = failure.message,
            sourceFileName = sourceFileName,
            isRetryable = failure.isRetryable,
            stagedFilePreserved = failure.stagedFilePreserved
        )
    }

    fun fromIntegrityFailure(
        failure: StagedFileIntegrityResult.Failure,
        sourceFileName: String? = null
    ): ImportErrorUiState {
        return fromReason(
            reason = failure.reason,
            technicalMessage = failure.message,
            sourceFileName = sourceFileName,
            isRetryable = describe(failure.reason).defaultRetryable,
            stagedFilePreserved = false
        )
    }

    fun fromReason(
        reason: StudyImportFailureReason,
        technicalMessage: String? = null,
        sourceFileName: String? = null,
        isRetryable: Boolean? = null,
        stagedFilePreserved: Boolean = false
    ): ImportErrorUiState {
        val descriptor = describe(reason)
        return ImportErrorUiState(
            reason = reason,
            technicalMessage = technicalMessage?.trim()?.takeIf { it.isNotEmpty() },
            sourceFileName = sourceFileName?.trim()?.takeIf { it.isNotEmpty() },
            isRetryable = isRetryable ?: descriptor.defaultRetryable,
            stagedFilePreserved = stagedFilePreserved
        )
    }

    fun describe(reason: StudyImportFailureReason): ImportErrorDescriptor {
        return when (reason) {
            StudyImportFailureReason.SAF_READ_OR_PERMISSION_ERROR -> ImportErrorDescriptor(
                reason = reason,
                category = ImportErrorCategory.FILE_ACCESS,
                severity = ImportErrorSeverity.CRITICAL,
                categoryLabelRes = R.string.import_error_category_file_access,
                titleRes = R.string.import_error_saf_read_or_permission_title,
                descriptionRes = R.string.import_error_saf_read_or_permission_desc,
                guidanceRes = R.string.import_error_saf_read_or_permission_guidance,
                defaultRetryable = false,
                suggestsReselectFile = true
            )

            StudyImportFailureReason.VIRTUAL_OR_UNREADABLE_SOURCE -> ImportErrorDescriptor(
                reason = reason,
                category = ImportErrorCategory.FILE_ACCESS,
                severity = ImportErrorSeverity.CRITICAL,
                categoryLabelRes = R.string.import_error_category_file_access,
                titleRes = R.string.import_error_virtual_or_unreadable_title,
                descriptionRes = R.string.import_error_virtual_or_unreadable_desc,
                guidanceRes = R.string.import_error_virtual_or_unreadable_guidance,
                defaultRetryable = false,
                suggestsReselectFile = true
            )

            StudyImportFailureReason.EMPTY_FILE -> ImportErrorDescriptor(
                reason = reason,
                category = ImportErrorCategory.FILE_ACCESS,
                severity = ImportErrorSeverity.CRITICAL,
                categoryLabelRes = R.string.import_error_category_file_access,
                titleRes = R.string.import_error_empty_file_title,
                descriptionRes = R.string.import_error_empty_file_desc,
                guidanceRes = R.string.import_error_empty_file_guidance,
                defaultRetryable = false,
                suggestsReselectFile = true
            )

            StudyImportFailureReason.FILE_TOO_LARGE -> ImportErrorDescriptor(
                reason = reason,
                category = ImportErrorCategory.FILE_ACCESS,
                severity = ImportErrorSeverity.CRITICAL,
                categoryLabelRes = R.string.import_error_category_file_access,
                titleRes = R.string.import_error_file_too_large_title,
                descriptionRes = R.string.import_error_file_too_large_desc,
                guidanceRes = R.string.import_error_file_too_large_guidance,
                defaultRetryable = false,
                suggestsReselectFile = true
            )

            StudyImportFailureReason.MALFORMED_JSON -> ImportErrorDescriptor(
                reason = reason,
                category = ImportErrorCategory.VALIDATION,
                severity = ImportErrorSeverity.CRITICAL,
                categoryLabelRes = R.string.import_error_category_validation,
                titleRes = R.string.import_error_malformed_json_title,
                descriptionRes = R.string.import_error_malformed_json_desc,
                guidanceRes = R.string.import_error_malformed_json_guidance,
                defaultRetryable = false,
                suggestsReselectFile = true
            )

            StudyImportFailureReason.TRAILING_JSON_CONTENT -> ImportErrorDescriptor(
                reason = reason,
                category = ImportErrorCategory.VALIDATION,
                severity = ImportErrorSeverity.CRITICAL,
                categoryLabelRes = R.string.import_error_category_validation,
                titleRes = R.string.import_error_trailing_json_content_title,
                descriptionRes = R.string.import_error_trailing_json_content_desc,
                guidanceRes = R.string.import_error_trailing_json_content_guidance,
                defaultRetryable = false,
                suggestsReselectFile = true
            )

            StudyImportFailureReason.DUPLICATE_JSON_KEY -> ImportErrorDescriptor(
                reason = reason,
                category = ImportErrorCategory.VALIDATION,
                severity = ImportErrorSeverity.CRITICAL,
                categoryLabelRes = R.string.import_error_category_validation,
                titleRes = R.string.import_error_duplicate_json_key_title,
                descriptionRes = R.string.import_error_duplicate_json_key_desc,
                guidanceRes = R.string.import_error_duplicate_json_key_guidance,
                defaultRetryable = false,
                suggestsReselectFile = true
            )

            StudyImportFailureReason.UNKNOWN_FIELD -> ImportErrorDescriptor(
                reason = reason,
                category = ImportErrorCategory.VALIDATION,
                severity = ImportErrorSeverity.CRITICAL,
                categoryLabelRes = R.string.import_error_category_validation,
                titleRes = R.string.import_error_unknown_field_title,
                descriptionRes = R.string.import_error_unknown_field_desc,
                guidanceRes = R.string.import_error_unknown_field_guidance,
                defaultRetryable = false,
                suggestsReselectFile = true
            )

            StudyImportFailureReason.MISSING_REQUIRED_FIELD_OR_ARRAY -> ImportErrorDescriptor(
                reason = reason,
                category = ImportErrorCategory.VALIDATION,
                severity = ImportErrorSeverity.CRITICAL,
                categoryLabelRes = R.string.import_error_category_validation,
                titleRes = R.string.import_error_missing_required_field_title,
                descriptionRes = R.string.import_error_missing_required_field_desc,
                guidanceRes = R.string.import_error_missing_required_field_guidance,
                defaultRetryable = false,
                suggestsReselectFile = true
            )

            StudyImportFailureReason.INVALID_FORMAT -> ImportErrorDescriptor(
                reason = reason,
                category = ImportErrorCategory.COMPATIBILITY,
                severity = ImportErrorSeverity.CRITICAL,
                categoryLabelRes = R.string.import_error_category_compatibility,
                titleRes = R.string.import_error_invalid_format_title,
                descriptionRes = R.string.import_error_invalid_format_desc,
                guidanceRes = R.string.import_error_invalid_format_guidance,
                defaultRetryable = false,
                suggestsReselectFile = true
            )

            StudyImportFailureReason.UNSUPPORTED_FORMAT_VERSION -> ImportErrorDescriptor(
                reason = reason,
                category = ImportErrorCategory.COMPATIBILITY,
                severity = ImportErrorSeverity.WARNING,
                categoryLabelRes = R.string.import_error_category_compatibility,
                titleRes = R.string.import_error_unsupported_format_version_title,
                descriptionRes = R.string.import_error_unsupported_format_version_desc,
                guidanceRes = R.string.import_error_unsupported_format_version_guidance,
                defaultRetryable = false,
                suggestsReselectFile = true
            )

            StudyImportFailureReason.UNSUPPORTED_ROOM_SCHEMA_VERSION -> ImportErrorDescriptor(
                reason = reason,
                category = ImportErrorCategory.COMPATIBILITY,
                severity = ImportErrorSeverity.WARNING,
                categoryLabelRes = R.string.import_error_category_compatibility,
                titleRes = R.string.import_error_unsupported_room_schema_title,
                descriptionRes = R.string.import_error_unsupported_room_schema_desc,
                guidanceRes = R.string.import_error_unsupported_room_schema_guidance,
                defaultRetryable = false,
                suggestsReselectFile = true
            )

            StudyImportFailureReason.TOO_MANY_RECORDS -> ImportErrorDescriptor(
                reason = reason,
                category = ImportErrorCategory.VALIDATION,
                severity = ImportErrorSeverity.CRITICAL,
                categoryLabelRes = R.string.import_error_category_validation,
                titleRes = R.string.import_error_too_many_records_title,
                descriptionRes = R.string.import_error_too_many_records_desc,
                guidanceRes = R.string.import_error_too_many_records_guidance,
                defaultRetryable = false,
                suggestsReselectFile = true
            )

            StudyImportFailureReason.RECORD_COUNT_MISMATCH -> ImportErrorDescriptor(
                reason = reason,
                category = ImportErrorCategory.VALIDATION,
                severity = ImportErrorSeverity.CRITICAL,
                categoryLabelRes = R.string.import_error_category_validation,
                titleRes = R.string.import_error_record_count_mismatch_title,
                descriptionRes = R.string.import_error_record_count_mismatch_desc,
                guidanceRes = R.string.import_error_record_count_mismatch_guidance,
                defaultRetryable = false,
                suggestsReselectFile = true
            )

            StudyImportFailureReason.INVALID_OR_DUPLICATE_ID -> ImportErrorDescriptor(
                reason = reason,
                category = ImportErrorCategory.VALIDATION,
                severity = ImportErrorSeverity.CRITICAL,
                categoryLabelRes = R.string.import_error_category_validation,
                titleRes = R.string.import_error_invalid_or_duplicate_id_title,
                descriptionRes = R.string.import_error_invalid_or_duplicate_id_desc,
                guidanceRes = R.string.import_error_invalid_or_duplicate_id_guidance,
                defaultRetryable = false,
                suggestsReselectFile = true
            )

            StudyImportFailureReason.INVALID_FOREIGN_KEY -> ImportErrorDescriptor(
                reason = reason,
                category = ImportErrorCategory.VALIDATION,
                severity = ImportErrorSeverity.CRITICAL,
                categoryLabelRes = R.string.import_error_category_validation,
                titleRes = R.string.import_error_invalid_foreign_key_title,
                descriptionRes = R.string.import_error_invalid_foreign_key_desc,
                guidanceRes = R.string.import_error_invalid_foreign_key_guidance,
                defaultRetryable = false,
                suggestsReselectFile = true
            )

            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE -> ImportErrorDescriptor(
                reason = reason,
                category = ImportErrorCategory.VALIDATION,
                severity = ImportErrorSeverity.CRITICAL,
                categoryLabelRes = R.string.import_error_category_validation,
                titleRes = R.string.import_error_invalid_enum_or_field_title,
                descriptionRes = R.string.import_error_invalid_enum_or_field_desc,
                guidanceRes = R.string.import_error_invalid_enum_or_field_guidance,
                defaultRetryable = false,
                suggestsReselectFile = true
            )

            StudyImportFailureReason.SHA256_MISMATCH -> ImportErrorDescriptor(
                reason = reason,
                category = ImportErrorCategory.INTEGRITY,
                severity = ImportErrorSeverity.CRITICAL,
                categoryLabelRes = R.string.import_error_category_integrity,
                titleRes = R.string.import_error_sha256_mismatch_title,
                descriptionRes = R.string.import_error_sha256_mismatch_desc,
                guidanceRes = R.string.import_error_sha256_mismatch_guidance,
                defaultRetryable = false,
                suggestsReselectFile = true
            )

            StudyImportFailureReason.CANCELLED -> ImportErrorDescriptor(
                reason = reason,
                category = ImportErrorCategory.CANCELLED,
                severity = ImportErrorSeverity.INFO,
                categoryLabelRes = R.string.import_error_category_cancelled,
                titleRes = R.string.import_error_cancelled_title,
                descriptionRes = R.string.import_error_cancelled_desc,
                guidanceRes = R.string.import_error_cancelled_guidance,
                defaultRetryable = false,
                suggestsReselectFile = true
            )

            StudyImportFailureReason.IMPORT_IN_PROGRESS -> ImportErrorDescriptor(
                reason = reason,
                category = ImportErrorCategory.SESSION_STATE,
                severity = ImportErrorSeverity.WARNING,
                categoryLabelRes = R.string.import_error_category_session_state,
                titleRes = R.string.import_error_import_in_progress_title,
                descriptionRes = R.string.import_error_import_in_progress_desc,
                guidanceRes = R.string.import_error_import_in_progress_guidance,
                defaultRetryable = true,
                suggestsReselectFile = false
            )

            StudyImportFailureReason.STALE_GENERATION -> ImportErrorDescriptor(
                reason = reason,
                category = ImportErrorCategory.INTEGRITY,
                severity = ImportErrorSeverity.WARNING,
                categoryLabelRes = R.string.import_error_category_integrity,
                titleRes = R.string.import_error_stale_generation_title,
                descriptionRes = R.string.import_error_stale_generation_desc,
                guidanceRes = R.string.import_error_stale_generation_guidance,
                defaultRetryable = false,
                suggestsReselectFile = true
            )

            StudyImportFailureReason.ACTIVE_POMODORO_SESSION -> ImportErrorDescriptor(
                reason = reason,
                category = ImportErrorCategory.SESSION_STATE,
                severity = ImportErrorSeverity.WARNING,
                categoryLabelRes = R.string.import_error_category_session_state,
                titleRes = R.string.import_error_active_pomodoro_title,
                descriptionRes = R.string.import_error_active_pomodoro_desc,
                guidanceRes = R.string.import_error_active_pomodoro_guidance,
                defaultRetryable = true,
                suggestsReselectFile = false
            )

            StudyImportFailureReason.DATABASE_BUSY_OR_STORAGE_FULL -> ImportErrorDescriptor(
                reason = reason,
                category = ImportErrorCategory.STORAGE_AND_DB,
                severity = ImportErrorSeverity.WARNING,
                categoryLabelRes = R.string.import_error_category_storage_db,
                titleRes = R.string.import_error_database_busy_or_storage_full_title,
                descriptionRes = R.string.import_error_database_busy_or_storage_full_desc,
                guidanceRes = R.string.import_error_database_busy_or_storage_full_guidance,
                defaultRetryable = true,
                suggestsReselectFile = false
            )

            StudyImportFailureReason.DATABASE_CONSTRAINT_OR_WRITE_ERROR -> ImportErrorDescriptor(
                reason = reason,
                category = ImportErrorCategory.STORAGE_AND_DB,
                severity = ImportErrorSeverity.CRITICAL,
                categoryLabelRes = R.string.import_error_category_storage_db,
                titleRes = R.string.import_error_database_constraint_or_write_title,
                descriptionRes = R.string.import_error_database_constraint_or_write_desc,
                guidanceRes = R.string.import_error_database_constraint_or_write_guidance,
                defaultRetryable = false,
                suggestsReselectFile = true
            )
        }
    }
}

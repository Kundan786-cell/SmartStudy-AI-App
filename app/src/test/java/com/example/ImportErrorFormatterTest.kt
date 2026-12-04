package com.example

import com.example.data.export.StagedFileIntegrityResult
import com.example.data.export.StudyImportExecuteResult
import com.example.data.export.StudyImportFailureReason
import com.example.data.export.StudyImportPrepareResult
import com.example.data.export.StudyImportStageResult
import com.example.ui.components.ImportErrorCategory
import com.example.ui.components.ImportErrorFormatter
import com.example.ui.components.ImportErrorSeverity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ImportErrorFormatterTest {

    @Test
    fun allFailureReasonsHaveUniqueDescriptiveResourceMappings() {
        val descriptors = StudyImportFailureReason.entries.map { reason ->
            ImportErrorFormatter.describe(reason)
        }

        assertEquals(StudyImportFailureReason.entries.size, descriptors.size)
        assertEquals(descriptors.size, descriptors.map { it.titleRes }.toSet().size)
        assertEquals(descriptors.size, descriptors.map { it.descriptionRes }.toSet().size)
        assertEquals(descriptors.size, descriptors.map { it.guidanceRes }.toSet().size)
        assertTrue(descriptors.all { it.titleRes != 0 && it.descriptionRes != 0 && it.guidanceRes != 0 && it.categoryLabelRes != 0 })
    }

    @Test
    fun transientAndStorageErrorsAreMarkedRetryableWhileValidationErrorsAreNot() {
        assertTrue(ImportErrorFormatter.describe(StudyImportFailureReason.DATABASE_BUSY_OR_STORAGE_FULL).defaultRetryable)
        assertTrue(ImportErrorFormatter.describe(StudyImportFailureReason.ACTIVE_POMODORO_SESSION).defaultRetryable)
        assertTrue(ImportErrorFormatter.describe(StudyImportFailureReason.IMPORT_IN_PROGRESS).defaultRetryable)

        val validationReasons = listOf(
            StudyImportFailureReason.MALFORMED_JSON,
            StudyImportFailureReason.TRAILING_JSON_CONTENT,
            StudyImportFailureReason.DUPLICATE_JSON_KEY,
            StudyImportFailureReason.UNKNOWN_FIELD,
            StudyImportFailureReason.MISSING_REQUIRED_FIELD_OR_ARRAY,
            StudyImportFailureReason.TOO_MANY_RECORDS,
            StudyImportFailureReason.RECORD_COUNT_MISMATCH,
            StudyImportFailureReason.INVALID_OR_DUPLICATE_ID,
            StudyImportFailureReason.INVALID_FOREIGN_KEY,
            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE
        )
        validationReasons.forEach { reason ->
            val descriptor = ImportErrorFormatter.describe(reason)
            assertEquals(ImportErrorCategory.VALIDATION, descriptor.category)
            assertEquals(ImportErrorSeverity.CRITICAL, descriptor.severity)
            assertFalse(descriptor.defaultRetryable)
            assertTrue(descriptor.suggestsReselectFile)
        }
    }

    @Test
    fun resultAdaptersPreserveMetadataAndSanitizeBlankStrings() {
        val stageFailure = ImportErrorFormatter.fromStageFailure(
            StudyImportStageResult.Failure(
                reason = StudyImportFailureReason.FILE_TOO_LARGE,
                message = "   exceeded 25 MiB  ",
                sourceFileName = "   "
            )
        )
        assertEquals(StudyImportFailureReason.FILE_TOO_LARGE, stageFailure.reason)
        assertEquals("exceeded 25 MiB", stageFailure.technicalMessage)
        assertNull(stageFailure.sourceFileName)
        assertFalse(stageFailure.isRetryable)
        assertFalse(stageFailure.stagedFilePreserved)

        val prepareFailure = ImportErrorFormatter.fromPrepareFailure(
            StudyImportPrepareResult.Failure(
                reason = StudyImportFailureReason.MALFORMED_JSON,
                message = "Unexpected EOF",
                sourceFileName = "backup.json"
            )
        )
        assertEquals("backup.json", prepareFailure.sourceFileName)
        assertEquals("Unexpected EOF", prepareFailure.technicalMessage)

        val executeFailure = ImportErrorFormatter.fromExecuteFailure(
            failure = StudyImportExecuteResult.Failure(
                reason = StudyImportFailureReason.DATABASE_BUSY_OR_STORAGE_FULL,
                message = "SQLITE_FULL",
                isRetryable = true,
                stagedFilePreserved = true
            ),
            sourceFileName = "study_backup.json"
        )
        assertEquals(StudyImportFailureReason.DATABASE_BUSY_OR_STORAGE_FULL, executeFailure.reason)
        assertTrue(executeFailure.isRetryable)
        assertTrue(executeFailure.stagedFilePreserved)
        assertEquals("study_backup.json", executeFailure.sourceFileName)

        val integrityFailure = ImportErrorFormatter.fromIntegrityFailure(
            failure = StagedFileIntegrityResult.Failure(
                reason = StudyImportFailureReason.SHA256_MISMATCH,
                message = "   "
            )
        )
        assertEquals(StudyImportFailureReason.SHA256_MISMATCH, integrityFailure.reason)
        assertNull(integrityFailure.technicalMessage)
    }
}

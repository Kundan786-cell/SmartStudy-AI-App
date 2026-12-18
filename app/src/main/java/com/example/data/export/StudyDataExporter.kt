package com.example.data.export

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import com.example.data.db.AppDatabase
import com.example.data.db.DatabaseCoordinatorRegistry
import com.example.data.db.ImportPhase
import com.example.data.db.SnapshotReadResult
import com.squareup.moshi.JsonAdapter
import com.squareup.moshi.JsonReader
import com.squareup.moshi.Moshi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okio.BufferedSink
import okio.buffer
import okio.sink
import okio.source
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

sealed class StudyExportResult {
    data class Success(
        val fileName: String?,
        val formatVersion: Int,
        val roomSchemaVersion: Int,
        val exportedAt: String,
        val byteCount: Long,
        val recordCounts: ExportRecordCounts,
        val exportedGeneration: Long? = null
    ) : StudyExportResult()

    data object Cancelled : StudyExportResult()

    data class Failure(
        val reason: StudyExportFailureReason,
        val message: String,
        val cleanupStatus: CleanupStatus = CleanupStatus.NOT_NEEDED,
        val cleanupNote: String? = null
    ) : StudyExportResult()
}

enum class StudyExportFailureReason {
    DESTINATION_NOT_EMPTY,
    DESTINATION_ALREADY_EXISTS,
    DESTINATION_UNVERIFIED,
    SERIALIZATION_OR_VALIDATION_ERROR,
    STORAGE_WRITE_ERROR,
    DATABASE_READ_ERROR,
    IMPORT_IN_PROGRESS
}

enum class CleanupStatus {
    NOT_NEEDED,
    DELETED_INCOMPLETE_DESTINATION,
    UNSUPPORTED_BY_PROVIDER,
    CLEANUP_FAILED
}

internal data class ExportDatabaseSnapshot(
    val roomSchemaVersion: Int,
    val generation: Long,
    val tables: ExportTablesData
)

private sealed class ReadSnapshotOutcome {
    data class Ready(val snapshot: ExportDatabaseSnapshot) : ReadSnapshotOutcome()
    data class ImportInProgress(val phase: ImportPhase) : ReadSnapshotOutcome()
}

private sealed class BuildExportOutcome {
    data class Ready(
        val document: StudyDataExportDocument,
        val exportedGeneration: Long
    ) : BuildExportOutcome()

    data class ImportInProgress(val phase: ImportPhase) : BuildExportOutcome()
}

private class ExportSuppressedByImportException(val phase: ImportPhase) :
    IllegalStateException("Export suppressed while backup import is ${phase.name}.")

private sealed class DestinationTarget {
    data class NewLocalFile(val file: File) : DestinationTarget()
    data class SafPlaceholder(
        val displayName: String?,
        val documentFlags: Int?
    ) : DestinationTarget()
}

private data class SafProbeOutcome(
    val displayName: String?,
    val reportedSize: Long?,
    val documentFlags: Int?,
    val hasReadableContent: Boolean,
    val streamVerifiedEmpty: Boolean,
    val streamError: String?
)

/**
 * Exports all seven Room tables into a versioned JSON file.
 *
 * SAF / ContentResolver guarantees and limitations:
 * - For `file://` destinations, atomic `File.createNewFile()` (`O_CREAT | O_EXCL` semantics) rejects
 *   any pre-existing file (including 0-byte files) without modifying or deleting it, and deletes
 *   only newly created files if export fails before completion.
 * - For `content://` destinations created via `ACTION_CREATE_DOCUMENT`, the provider creates a
 *   0-byte placeholder document before returning the `Uri`. Android's `ContentResolver` API does
 *   not offer cross-process file locking or atomic write-and-rename on arbitrary providers:
 *   non-overwrite checks are therefore best-effort against providers that expose size or read
 *   access, and unreadable/unknown provider states are rejected rather than assumed empty.
 * - On export failure against a verified SAF placeholder, `DocumentsContract.deleteDocument` is
 *   attempted when the provider supports deletion (`FLAG_SUPPORTS_DELETE`), and any cleanup failure
 *   or lack of provider support is reported explicitly alongside the original export error.
 */
class StudyDataExporter internal constructor(
    private val database: AppDatabase,
    private val cacheDir: File?,
    private val appContext: Context? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val moshi: Moshi = Moshi.Builder().build(),
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
    private val postSerializeHook: ((BufferedSink) -> Unit)? = null,
    private val outputStreamWrapper: ((OutputStream) -> OutputStream)? = null
) {

    constructor(database: AppDatabase, cacheDir: File?) : this(
        database = database,
        cacheDir = cacheDir,
        appContext = null,
        ioDispatcher = Dispatchers.IO
    )

    constructor(database: AppDatabase, context: Context) : this(
        database = database,
        cacheDir = context.applicationContext.cacheDir,
        appContext = context.applicationContext,
        ioDispatcher = Dispatchers.IO
    )

    private val documentAdapter: JsonAdapter<StudyDataExportDocument> by lazy {
        moshi.adapter(StudyDataExportDocument::class.java)
            .serializeNulls()
            .indent("  ")
    }
    private val recordCountsAdapter: JsonAdapter<ExportRecordCounts> by lazy {
        moshi.adapter(ExportRecordCounts::class.java).serializeNulls()
    }
    private val userProfileAdapter: JsonAdapter<ExportUserProfile> by lazy {
        moshi.adapter(ExportUserProfile::class.java).serializeNulls()
    }
    private val subjectAdapter: JsonAdapter<ExportSubject> by lazy {
        moshi.adapter(ExportSubject::class.java).serializeNulls()
    }
    private val chapterAdapter: JsonAdapter<ExportChapter> by lazy {
        moshi.adapter(ExportChapter::class.java).serializeNulls()
    }
    private val taskAdapter: JsonAdapter<ExportTask> by lazy {
        moshi.adapter(ExportTask::class.java).serializeNulls()
    }
    private val backlogAdapter: JsonAdapter<ExportBacklog> by lazy {
        moshi.adapter(ExportBacklog::class.java).serializeNulls()
    }
    private val studyLogAdapter: JsonAdapter<ExportStudyLog> by lazy {
        moshi.adapter(ExportStudyLog::class.java).serializeNulls()
    }
    private val chatMessageAdapter: JsonAdapter<ExportChatMessage> by lazy {
        moshi.adapter(ExportChatMessage::class.java).serializeNulls()
    }

    suspend fun buildExportDocument(): StudyDataExportDocument {
        return when (val outcome = buildExportDocumentInternal()) {
            is BuildExportOutcome.Ready -> outcome.document
            is BuildExportOutcome.ImportInProgress -> throw ExportSuppressedByImportException(outcome.phase)
        }
    }

    private suspend fun buildExportDocumentInternal(): BuildExportOutcome = withContext(ioDispatcher) {
        val snapshot = when (val readOutcome = readAtomicDatabaseSnapshot()) {
            is ReadSnapshotOutcome.Ready -> readOutcome.snapshot
            is ReadSnapshotOutcome.ImportInProgress -> {
                return@withContext BuildExportOutcome.ImportInProgress(readOutcome.phase)
            }
        }
        val nowMillis = clockMillis()
        val exportedAtIso = Instant.ofEpochMilli(nowMillis).toString()
        val tables = snapshot.tables
        val counts = ExportRecordCounts(
            userProfiles = tables.userProfiles.size,
            subjects = tables.subjects.size,
            chapters = tables.chapters.size,
            tasks = tables.tasks.size,
            backlogs = tables.backlogs.size,
            studyLogs = tables.studyLogs.size,
            chatMessages = tables.chatMessages.size
        )
        BuildExportOutcome.Ready(
            document = StudyDataExportDocument(
                formatVersion = StudyDataExportDocument.CURRENT_FORMAT_VERSION,
                formatId = StudyDataExportDocument.FORMAT_ID,
                exportedAt = exportedAtIso,
                exportedAtEpochMillis = nowMillis,
                roomSchemaVersion = snapshot.roomSchemaVersion,
                recordCounts = counts,
                data = tables
            ),
            exportedGeneration = snapshot.generation
        )
    }

    suspend fun exportToUri(
        contentResolver: ContentResolver,
        destinationUri: Uri
    ): StudyExportResult = withContext(ioDispatcher) {
        currentCoroutineContext().ensureActive()

        val target = when (destinationUri.scheme) {
            ContentResolver.SCHEME_FILE -> {
                val targetFile = destinationUri.path?.takeIf { it.isNotBlank() }?.let(::File)
                    ?: return@withContext StudyExportResult.Failure(
                        reason = StudyExportFailureReason.STORAGE_WRITE_ERROR,
                        message = "Destination file URI has no valid local path."
                    )
                if (targetFile.exists()) {
                    val existingLength = targetFile.length()
                    return@withContext if (existingLength > 0L) {
                        StudyExportResult.Failure(
                            reason = StudyExportFailureReason.DESTINATION_NOT_EMPTY,
                            message = "Selected file already contains data ($existingLength bytes). Choose a new file name so existing backups are not overwritten."
                        )
                    } else {
                        StudyExportResult.Failure(
                            reason = StudyExportFailureReason.DESTINATION_ALREADY_EXISTS,
                            message = "Selected destination file already exists (0 bytes). Choose a new file name instead of overwriting an existing file."
                        )
                    }
                }
                DestinationTarget.NewLocalFile(targetFile)
            }

            ContentResolver.SCHEME_CONTENT -> {
                val probe = probeSafContentDestination(contentResolver, destinationUri)
                if (probe.reportedSize != null && probe.reportedSize > 0L) {
                    return@withContext StudyExportResult.Failure(
                        reason = StudyExportFailureReason.DESTINATION_NOT_EMPTY,
                        message = "Selected file already contains data (${probe.reportedSize} bytes). Choose a new file name so existing backups are not overwritten."
                    )
                }
                if (probe.hasReadableContent) {
                    return@withContext StudyExportResult.Failure(
                        reason = StudyExportFailureReason.DESTINATION_NOT_EMPTY,
                        message = "Selected file already contains data. Choose a new file name so existing backups are not overwritten."
                    )
                }
                if (!probe.streamVerifiedEmpty) {
                    return@withContext StudyExportResult.Failure(
                        reason = StudyExportFailureReason.DESTINATION_UNVERIFIED,
                        message = "Cannot verify whether the selected provider destination is empty (${probe.streamError ?: "read stream verification unavailable"}). Export aborted to protect existing data."
                    )
                }
                if (probe.documentFlags != null &&
                    (probe.documentFlags and DocumentsContract.Document.FLAG_VIRTUAL_DOCUMENT) != 0
                ) {
                    val (cleanupStatus, cleanupNote) = cleanupSafPlaceholder(
                        contentResolver,
                        destinationUri,
                        probe.documentFlags
                    )
                    return@withContext buildFailureWithCleanup(
                        reason = StudyExportFailureReason.STORAGE_WRITE_ERROR,
                        baseMessage = "Selected destination is a virtual document and cannot store a JSON backup.",
                        cleanupStatus = cleanupStatus,
                        cleanupNote = cleanupNote
                    )
                }
                DestinationTarget.SafPlaceholder(
                    displayName = probe.displayName ?: destinationUri.lastPathSegment,
                    documentFlags = probe.documentFlags
                )
            }

            else -> {
                return@withContext StudyExportResult.Failure(
                    reason = StudyExportFailureReason.STORAGE_WRITE_ERROR,
                    message = "Unsupported destination URI scheme: ${destinationUri.scheme ?: "none"}."
                )
            }
        }

        val buildOutcome = try {
            currentCoroutineContext().ensureActive()
            buildExportDocumentInternal()
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                cleanupSafIfPlaceholder(contentResolver, destinationUri, target)
            }
            throw ce
        } catch (t: Throwable) {
            val (cleanupStatus, cleanupNote) = cleanupSafIfPlaceholder(contentResolver, destinationUri, target)
            return@withContext buildFailureWithCleanup(
                reason = StudyExportFailureReason.DATABASE_READ_ERROR,
                baseMessage = "Unable to read local study database for export: ${t.message ?: "unknown error"}.",
                cleanupStatus = cleanupStatus,
                cleanupNote = cleanupNote
            )
        }

        val (document, exportedGeneration) = when (buildOutcome) {
            is BuildExportOutcome.Ready -> buildOutcome.document to buildOutcome.exportedGeneration
            is BuildExportOutcome.ImportInProgress -> {
                val (cleanupStatus, cleanupNote) = cleanupSafIfPlaceholder(contentResolver, destinationUri, target)
                return@withContext buildFailureWithCleanup(
                    reason = StudyExportFailureReason.IMPORT_IN_PROGRESS,
                    baseMessage = "Export cannot start while a backup import is in progress (${buildOutcome.phase.name}).",
                    cleanupStatus = cleanupStatus,
                    cleanupNote = cleanupNote
                )
            }
        }

        val stagingFile = try {
            currentCoroutineContext().ensureActive()
            createAndValidateStagedJsonFile(document)
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                cleanupSafIfPlaceholder(contentResolver, destinationUri, target)
            }
            throw ce
        } catch (t: Throwable) {
            val (cleanupStatus, cleanupNote) = cleanupSafIfPlaceholder(contentResolver, destinationUri, target)
            return@withContext buildFailureWithCleanup(
                reason = StudyExportFailureReason.SERIALIZATION_OR_VALIDATION_ERROR,
                baseMessage = "Export validation failed before writing: ${t.message ?: "invalid JSON structure"}.",
                cleanupStatus = cleanupStatus,
                cleanupNote = cleanupNote
            )
        }

        var createdLocalFile = false
        try {
            currentCoroutineContext().ensureActive()
            when (target) {
                is DestinationTarget.NewLocalFile -> {
                    val parent = target.file.parentFile
                    if (parent != null && !parent.exists()) {
                        parent.mkdirs()
                    }
                    val created = try {
                        target.file.createNewFile()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        return@withContext StudyExportResult.Failure(
                            reason = StudyExportFailureReason.STORAGE_WRITE_ERROR,
                            message = "Unable to create destination file: ${t.message ?: "I/O error"}."
                        )
                    }
                    if (!created) {
                        return@withContext StudyExportResult.Failure(
                            reason = StudyExportFailureReason.DESTINATION_ALREADY_EXISTS,
                            message = "Destination file was created externally before export could write. Existing file was left untouched."
                        )
                    }
                    createdLocalFile = true
                }

                is DestinationTarget.SafPlaceholder -> {
                    // Best-effort re-check immediately prior to opening the write stream
                    val latestProbe = probeSafContentDestination(contentResolver, destinationUri)
                    if ((latestProbe.reportedSize != null && latestProbe.reportedSize > 0L) ||
                        latestProbe.hasReadableContent
                    ) {
                        return@withContext StudyExportResult.Failure(
                            reason = StudyExportFailureReason.DESTINATION_NOT_EMPTY,
                            message = "Selected destination was modified and is no longer empty. Existing data was left untouched."
                        )
                    }
                    if (!latestProbe.streamVerifiedEmpty) {
                        return@withContext StudyExportResult.Failure(
                            reason = StudyExportFailureReason.DESTINATION_UNVERIFIED,
                            message = "Cannot verify whether the selected provider destination is still empty (${latestProbe.streamError ?: "read stream verification unavailable"}). Export aborted to protect existing data."
                        )
                    }
                }
            }

            val bytesWritten = try {
                currentCoroutineContext().ensureActive()
                writeValidatedFileToUri(contentResolver, destinationUri, stagingFile)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val (cleanupStatus, cleanupNote) = cleanupIncompleteDestination(
                    contentResolver,
                    destinationUri,
                    target,
                    createdLocalFile
                )
                return@withContext buildFailureWithCleanup(
                    reason = StudyExportFailureReason.STORAGE_WRITE_ERROR,
                    baseMessage = "Failed to write export file to storage: ${t.message ?: "I/O error"}.",
                    cleanupStatus = cleanupStatus,
                    cleanupNote = cleanupNote
                )
            }

            val resolvedName = when (target) {
                is DestinationTarget.NewLocalFile -> target.file.name
                is DestinationTarget.SafPlaceholder -> target.displayName
            }
            StudyExportResult.Success(
                fileName = resolvedName,
                formatVersion = document.formatVersion,
                roomSchemaVersion = document.roomSchemaVersion,
                exportedAt = document.exportedAt,
                byteCount = bytesWritten,
                recordCounts = document.recordCounts,
                exportedGeneration = exportedGeneration
            )
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                cleanupIncompleteDestination(contentResolver, destinationUri, target, createdLocalFile)
            }
            throw ce
        } finally {
            withContext(NonCancellable) {
                deleteStagedExportFile(stagingFile)
            }
        }
    }

    internal suspend fun exportToStream(
        outputStreamProvider: () -> OutputStream?
    ): StudyExportResult = withContext(ioDispatcher) {
        val buildOutcome = try {
            currentCoroutineContext().ensureActive()
            buildExportDocumentInternal()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            return@withContext StudyExportResult.Failure(
                reason = StudyExportFailureReason.DATABASE_READ_ERROR,
                message = "Unable to read local study database for export: ${t.message ?: "unknown error"}."
            )
        }

        val (document, exportedGeneration) = when (buildOutcome) {
            is BuildExportOutcome.Ready -> buildOutcome.document to buildOutcome.exportedGeneration
            is BuildExportOutcome.ImportInProgress -> {
                return@withContext StudyExportResult.Failure(
                    reason = StudyExportFailureReason.IMPORT_IN_PROGRESS,
                    message = "Export cannot start while a backup import is in progress (${buildOutcome.phase.name})."
                )
            }
        }

        val stagingFile = try {
            currentCoroutineContext().ensureActive()
            createAndValidateStagedJsonFile(document)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            return@withContext StudyExportResult.Failure(
                reason = StudyExportFailureReason.SERIALIZATION_OR_VALIDATION_ERROR,
                message = "Export validation failed before writing: ${t.message ?: "invalid JSON structure"}."
            )
        }

        try {
            currentCoroutineContext().ensureActive()
            val out = outputStreamProvider()
                ?: return@withContext StudyExportResult.Failure(
                    reason = StudyExportFailureReason.STORAGE_WRITE_ERROR,
                    message = "Unable to open destination stream for export."
                )
            val bytesWritten = out.use { stream ->
                copyFileToOutputStream(stagingFile, stream)
            }
            StudyExportResult.Success(
                fileName = null,
                formatVersion = document.formatVersion,
                roomSchemaVersion = document.roomSchemaVersion,
                exportedAt = document.exportedAt,
                byteCount = bytesWritten,
                recordCounts = document.recordCounts,
                exportedGeneration = exportedGeneration
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            StudyExportResult.Failure(
                reason = StudyExportFailureReason.STORAGE_WRITE_ERROR,
                message = "Failed to write export stream: ${t.message ?: "I/O error"}."
            )
        } finally {
            withContext(NonCancellable) {
                deleteStagedExportFile(stagingFile)
            }
        }
    }

    private fun createAndValidateStagedJsonFile(document: StudyDataExportDocument): File {
        val dir = StudyDataImporter.resolveTrustedDirectoryNoFollow(
            cacheDir?.takeIf { it.exists() || it.mkdirs() }
        )
        var registeredPath: String? = null
        val stagingFile = if (dir != null) {
            val candidate = File(dir, "$EXPORT_TEMP_PREFIX${UUID.randomUUID()}$EXPORT_TEMP_SUFFIX")
            registeredPath = BackupCacheTempRegistry.registerBeforeCreate(candidate)
            try {
                if (!candidate.createNewFile()) {
                    throw IOException("Unable to allocate unique staged export file.")
                }
                candidate
            } catch (t: Throwable) {
                BackupCacheTempRegistry.unregister(candidate, registeredPath)
                throw t
            }
        } else {
            File.createTempFile(EXPORT_TEMP_PREFIX, EXPORT_TEMP_SUFFIX).also { created ->
                registeredPath = BackupCacheTempRegistry.registerBeforeCreate(created)
            }
        }

        try {
            stagingFile.sink().buffer().use { sink ->
                documentAdapter.toJson(sink, document)
                postSerializeHook?.invoke(sink)
                sink.flush()
            }

            validateStagedJsonFileStreaming(stagingFile, document)
            return stagingFile
        } catch (t: Throwable) {
            deleteStagedExportFile(stagingFile, registeredPath)
            throw t
        }
    }

    private fun deleteStagedExportFile(file: File?, registeredPath: String? = null) {
        if (file == null) return
        val deletedOrGone = runCatching { file.delete() || !file.exists() }.getOrDefault(false)
        if (deletedOrGone) {
            BackupCacheTempRegistry.unregister(file, registeredPath)
        }
    }

    /**
     * Validates the staged JSON file using streaming [JsonReader] element-by-element so no duplicate
     * full-size parsed copy of all tables needs to be retained in heap alongside [expectedDocument].
     */
    private fun validateStagedJsonFileStreaming(
        stagingFile: File,
        expectedDocument: StudyDataExportDocument
    ) {
        require(stagingFile.length() > 0L) { "Generated JSON file is empty." }

        val seenTopLevelKeys = mutableSetOf<String>()
        stagingFile.source().buffer().use { source ->
            JsonReader.of(source).use { reader ->
                reader.beginObject()
                while (reader.hasNext()) {
                    val key = reader.nextName()
                    require(seenTopLevelKeys.add(key)) { "Duplicate top-level JSON key: $key" }
                    when (key) {
                        "formatVersion" -> {
                            val v = reader.nextInt()
                            require(v == StudyDataExportDocument.CURRENT_FORMAT_VERSION) {
                                "Format version mismatch: $v"
                            }
                        }

                        "formatId" -> {
                            val id = reader.nextString()
                            require(id == StudyDataExportDocument.FORMAT_ID) {
                                "Format ID mismatch: $id"
                            }
                        }

                        "exportedAt" -> {
                            val ts = reader.nextString()
                            require(ts == expectedDocument.exportedAt && ts.isNotBlank()) {
                                "Export timestamp mismatch."
                            }
                        }

                        "exportedAtEpochMillis" -> {
                            val epoch = reader.nextLong()
                            require(epoch == expectedDocument.exportedAtEpochMillis) {
                                "Export epoch timestamp mismatch."
                            }
                        }

                        "roomSchemaVersion" -> {
                            val schemaVer = reader.nextInt()
                            require(schemaVer == expectedDocument.roomSchemaVersion && schemaVer >= 1) {
                                "Room schema version mismatch: $schemaVer"
                            }
                        }

                        "recordCounts" -> {
                            val counts = recordCountsAdapter.fromJson(reader)
                                ?: throw IllegalStateException("Parsed recordCounts was null.")
                            require(counts == expectedDocument.recordCounts) {
                                "Record counts mismatch."
                            }
                        }

                        "data" -> {
                            validateDataObjectStreaming(reader, expectedDocument.data)
                        }

                        else -> {
                            throw IllegalArgumentException("Unexpected top-level JSON key: $key")
                        }
                    }
                }
                reader.endObject()
                check(reader.peek() == JsonReader.Token.END_DOCUMENT) {
                    "Trailing data after JSON root object."
                }
            }
        }
        require(seenTopLevelKeys == StudyDataExportDocument.ALLOWED_TOP_LEVEL_KEYS) {
            "Missing required top-level JSON keys: ${StudyDataExportDocument.ALLOWED_TOP_LEVEL_KEYS - seenTopLevelKeys}"
        }
    }

    private fun validateDataObjectStreaming(
        reader: JsonReader,
        expectedData: ExportTablesData
    ) {
        val seenDataKeys = mutableSetOf<String>()
        reader.beginObject()
        while (reader.hasNext()) {
            val tableKey = reader.nextName()
            require(seenDataKeys.add(tableKey)) { "Duplicate data table key: $tableKey" }
            when (tableKey) {
                "userProfiles" -> validateTableArray(
                    reader,
                    expectedData.userProfiles,
                    userProfileAdapter,
                    "userProfiles"
                )

                "subjects" -> validateTableArray(
                    reader,
                    expectedData.subjects,
                    subjectAdapter,
                    "subjects"
                )

                "chapters" -> validateTableArray(
                    reader,
                    expectedData.chapters,
                    chapterAdapter,
                    "chapters"
                )

                "tasks" -> validateTableArray(
                    reader,
                    expectedData.tasks,
                    taskAdapter,
                    "tasks"
                )

                "backlogs" -> validateTableArray(
                    reader,
                    expectedData.backlogs,
                    backlogAdapter,
                    "backlogs"
                )

                "studyLogs" -> validateTableArray(
                    reader,
                    expectedData.studyLogs,
                    studyLogAdapter,
                    "studyLogs"
                )

                "chatMessages" -> validateTableArray(
                    reader,
                    expectedData.chatMessages,
                    chatMessageAdapter,
                    "chatMessages"
                )

                else -> throw IllegalArgumentException("Unexpected data table key: $tableKey")
            }
        }
        reader.endObject()
        require(seenDataKeys == StudyDataExportDocument.ALLOWED_DATA_KEYS) {
            "Missing data table keys: ${StudyDataExportDocument.ALLOWED_DATA_KEYS - seenDataKeys}"
        }
    }

    private fun <T> validateTableArray(
        reader: JsonReader,
        expected: List<T>,
        adapter: JsonAdapter<T>,
        tableName: String
    ) {
        reader.beginArray()
        var index = 0
        while (reader.hasNext()) {
            val parsedItem = adapter.fromJson(reader)
                ?: throw IllegalStateException("Null entry in $tableName at index $index.")
            require(index < expected.size) {
                "Serialized $tableName count exceeds expected ${expected.size}."
            }
            require(parsedItem == expected[index]) {
                "Serialized $tableName entry mismatch at index $index."
            }
            index++
        }
        reader.endArray()
        require(index == expected.size) {
            "Serialized $tableName count ($index) differs from expected (${expected.size})."
        }
    }

    private fun probeSafContentDestination(
        contentResolver: ContentResolver,
        uri: Uri
    ): SafProbeOutcome {
        var displayName: String? = null
        var reportedSize: Long? = null
        var documentFlags: Int? = null
        var queryError: String? = null

        try {
            val projection = arrayOf(
                OpenableColumns.DISPLAY_NAME,
                OpenableColumns.SIZE,
                DocumentsContract.Document.COLUMN_FLAGS
            )
            val cursor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                contentResolver.query(uri, projection, Bundle.EMPTY, null)
            } else {
                contentResolver.query(uri, projection, null, null, null)
            }
            cursor?.use { c ->
                if (c.moveToFirst()) {
                    val nameIdx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0 && !c.isNull(nameIdx)) {
                        displayName = c.getString(nameIdx)
                    }
                    val sizeIdx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !c.isNull(sizeIdx)) {
                        reportedSize = c.getLong(sizeIdx)
                    }
                    val flagsIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_FLAGS)
                    if (flagsIdx >= 0 && !c.isNull(flagsIdx)) {
                        documentFlags = c.getInt(flagsIdx)
                    }
                }
            }
        } catch (t: Throwable) {
            queryError = t.message ?: t::class.java.simpleName
        }

        var hasReadableContent = false
        var streamVerifiedEmpty = false
        var streamError: String? = null

        try {
            val stream = contentResolver.openInputStream(uri)
            if (stream == null) {
                streamError = queryError ?: "Provider returned null InputStream"
            } else {
                stream.use { input ->
                    val firstByte = input.read()
                    if (firstByte != -1) {
                        hasReadableContent = true
                    } else {
                        streamVerifiedEmpty = true
                    }
                }
            }
        } catch (t: Throwable) {
            streamError = t.message ?: t::class.java.simpleName
        }

        return SafProbeOutcome(
            displayName = displayName,
            reportedSize = reportedSize,
            documentFlags = documentFlags,
            hasReadableContent = hasReadableContent,
            streamVerifiedEmpty = streamVerifiedEmpty,
            streamError = streamError ?: queryError
        )
    }

    private fun cleanupSafIfPlaceholder(
        contentResolver: ContentResolver,
        uri: Uri,
        target: DestinationTarget
    ): Pair<CleanupStatus, String?> {
        return when (target) {
            is DestinationTarget.SafPlaceholder -> cleanupSafPlaceholder(contentResolver, uri, target.documentFlags)
            is DestinationTarget.NewLocalFile -> CleanupStatus.NOT_NEEDED to null
        }
    }

    private fun cleanupSafPlaceholder(
        contentResolver: ContentResolver,
        uri: Uri,
        documentFlags: Int?
    ): Pair<CleanupStatus, String?> {
        val isDocUri = appContext?.let { DocumentsContract.isDocumentUri(it, uri) } ?: false
        if (!isDocUri) {
            return CleanupStatus.UNSUPPORTED_BY_PROVIDER to
                "Provider URI does not support DocumentsContract cleanup; an empty or partial document may remain."
        }
        if (documentFlags == null || (documentFlags and DocumentsContract.Document.FLAG_SUPPORTS_DELETE) == 0) {
            return CleanupStatus.UNSUPPORTED_BY_PROVIDER to
                "Provider does not advertise FLAG_SUPPORTS_DELETE; an incomplete or empty document may remain."
        }
        return try {
            val deleted = DocumentsContract.deleteDocument(contentResolver, uri)
            if (deleted) {
                CleanupStatus.DELETED_INCOMPLETE_DESTINATION to
                    "Incomplete destination document was removed."
            } else {
                CleanupStatus.CLEANUP_FAILED to
                    "Provider declined cleanup of incomplete destination document (deleteDocument returned false)."
            }
        } catch (t: Throwable) {
            CleanupStatus.CLEANUP_FAILED to
                "Cleanup of incomplete destination document failed: ${t.message ?: t::class.java.simpleName}."
        }
    }

    private fun buildFailureWithCleanup(
        reason: StudyExportFailureReason,
        baseMessage: String,
        cleanupStatus: CleanupStatus,
        cleanupNote: String?
    ): StudyExportResult.Failure {
        val fullMessage = if (cleanupStatus == CleanupStatus.UNSUPPORTED_BY_PROVIDER ||
            cleanupStatus == CleanupStatus.CLEANUP_FAILED
        ) {
            "$baseMessage ${cleanupNote ?: ""}".trim()
        } else {
            baseMessage
        }
        return StudyExportResult.Failure(
            reason = reason,
            message = fullMessage,
            cleanupStatus = cleanupStatus,
            cleanupNote = cleanupNote
        )
    }

    private fun cleanupIncompleteDestination(
        contentResolver: ContentResolver,
        destinationUri: Uri,
        target: DestinationTarget,
        createdLocalFile: Boolean
    ): Pair<CleanupStatus, String?> {
        return when {
            createdLocalFile && target is DestinationTarget.NewLocalFile -> {
                if (target.file.delete()) {
                    CleanupStatus.DELETED_INCOMPLETE_DESTINATION to
                        "Incomplete local destination file was deleted."
                } else {
                    CleanupStatus.CLEANUP_FAILED to
                        "Failed to delete incomplete local destination file."
                }
            }

            target is DestinationTarget.SafPlaceholder -> {
                cleanupSafPlaceholder(contentResolver, destinationUri, target.documentFlags)
            }

            else -> CleanupStatus.NOT_NEEDED to null
        }
    }

    private suspend fun writeValidatedFileToUri(
        contentResolver: ContentResolver,
        destinationUri: Uri,
        stagingFile: File
    ): Long {
        currentCoroutineContext().ensureActive()
        val rawStream = contentResolver.openOutputStream(destinationUri)
            ?: throw IOException("ContentResolver returned null OutputStream for destination URI.")
        val outputStream = outputStreamWrapper?.invoke(rawStream) ?: rawStream
        return outputStream.use { stream ->
            copyFileToOutputStream(stagingFile, stream)
        }
    }

    private suspend fun copyFileToOutputStream(sourceFile: File, outputStream: OutputStream): Long {
        var totalBytes = 0L
        val buffer = ByteArray(DEFAULT_COPY_BUFFER_SIZE)
        sourceFile.inputStream().use { input ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buffer)
                if (read <= 0) break
                outputStream.write(buffer, 0, read)
                totalBytes += read
            }
        }
        currentCoroutineContext().ensureActive()
        outputStream.flush()
        return totalBytes
    }

    private suspend fun readAtomicDatabaseSnapshot(): ReadSnapshotOutcome {
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(database)
        val currentPhase = coordinator.importPhase.value
        if (currentPhase != ImportPhase.IDLE) {
            return ReadSnapshotOutcome.ImportInProgress(currentPhase)
        }
        return when (
            val lockResult = coordinator.withNormalReadLock(database) { lockedGeneration ->
                database.withTransaction {
                    val db = database.openHelper.writableDatabase
                    val schemaVersion = db.version
                    val profiles = readUserProfiles(db)
                    val subjects = readSubjects(db)
                    val chapters = readChapters(db)
                    val tasks = readTasks(db)
                    val backlogs = readBacklogs(db)
                    val studyLogs = readStudyLogs(db)
                    val chatMessages = readChatMessages(db)

                    ExportDatabaseSnapshot(
                        roomSchemaVersion = schemaVersion,
                        generation = lockedGeneration,
                        tables = ExportTablesData(
                            userProfiles = profiles,
                            subjects = subjects,
                            chapters = chapters,
                            tasks = tasks,
                            backlogs = backlogs,
                            studyLogs = studyLogs,
                            chatMessages = chatMessages
                        )
                    )
                }
            }
        ) {
            is SnapshotReadResult.Available -> ReadSnapshotOutcome.Ready(lockResult.value)
            is SnapshotReadResult.SuppressedImportInProgress -> ReadSnapshotOutcome.ImportInProgress(lockResult.phase)
        }
    }

    private fun readUserProfiles(db: SupportSQLiteDatabase): List<ExportUserProfile> {
        val list = mutableListOf<ExportUserProfile>()
        db.query(
            """
            SELECT id, displayName, grade, stream, targetExams, targetYear,
                   schoolOrCoaching, dailyTargetHours, productiveTimeSlots,
                   breakPreferenceMinutes, streakCurrent, streakLongest,
                   lastActiveDate, onboardingCompleted
            FROM user_profile
            ORDER BY id ASC
            """.trimIndent()
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    ExportUserProfile(
                        id = c.getLong(0),
                        displayName = c.getString(1),
                        grade = c.getString(2),
                        stream = c.getString(3),
                        targetExams = c.getString(4),
                        targetYear = c.getInt(5),
                        schoolOrCoaching = c.getString(6),
                        dailyTargetHours = c.getFloat(7),
                        productiveTimeSlots = c.getString(8),
                        breakPreferenceMinutes = c.getInt(9),
                        streakCurrent = c.getInt(10),
                        streakLongest = c.getInt(11),
                        lastActiveDate = c.getString(12),
                        onboardingCompleted = c.getInt(13) != 0
                    )
                )
            }
        }
        return list
    }

    private fun readSubjects(db: SupportSQLiteDatabase): List<ExportSubject> {
        val list = mutableListOf<ExportSubject>()
        db.query(
            """
            SELECT id, name, colorHex, iconName, totalChapters, completedChapters, priorityScore
            FROM subjects
            ORDER BY id ASC
            """.trimIndent()
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    ExportSubject(
                        id = c.getString(0),
                        name = c.getString(1),
                        colorHex = c.getString(2),
                        iconName = c.getString(3),
                        totalChapters = c.getInt(4),
                        completedChapters = c.getInt(5),
                        priorityScore = c.getInt(6)
                    )
                )
            }
        }
        return list
    }

    private fun readChapters(db: SupportSQLiteDatabase): List<ExportChapter> {
        val list = mutableListOf<ExportChapter>()
        db.query(
            """
            SELECT id, subjectId, name, classLevel, weightageInTargetExam, status,
                   confidenceLevel, keyFormulaSummary
            FROM chapters
            ORDER BY id ASC
            """.trimIndent()
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    ExportChapter(
                        id = c.getString(0),
                        subjectId = c.getString(1),
                        name = c.getString(2),
                        classLevel = c.getString(3),
                        weightageInTargetExam = c.getString(4),
                        status = c.getString(5),
                        confidenceLevel = c.getInt(6),
                        keyFormulaSummary = c.getString(7)
                    )
                )
            }
        }
        return list
    }

    private fun readTasks(db: SupportSQLiteDatabase): List<ExportTask> {
        val list = mutableListOf<ExportTask>()
        db.query(
            """
            SELECT id, subjectId, chapterId, title, description, taskType, priority,
                   status, scheduledDate, scheduledStartTime, estimatedMinutes,
                   actualMinutesSpent, isBacklog, backlogReferenceId, createdAt, completedAt
            FROM tasks
            ORDER BY id ASC
            """.trimIndent()
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    ExportTask(
                        id = c.getLong(0),
                        subjectId = c.getString(1),
                        chapterId = if (c.isNull(2)) null else c.getString(2),
                        title = c.getString(3),
                        description = c.getString(4),
                        taskType = c.getString(5),
                        priority = c.getString(6),
                        status = c.getString(7),
                        scheduledDate = c.getString(8),
                        scheduledStartTime = if (c.isNull(9)) null else c.getString(9),
                        estimatedMinutes = c.getInt(10),
                        actualMinutesSpent = c.getInt(11),
                        isBacklog = c.getInt(12) != 0,
                        backlogReferenceId = if (c.isNull(13)) null else c.getString(13),
                        createdAt = c.getLong(14),
                        completedAt = if (c.isNull(15)) null else c.getLong(15)
                    )
                )
            }
        }
        return list
    }

    private fun readBacklogs(db: SupportSQLiteDatabase): List<ExportBacklog> {
        val list = mutableListOf<ExportBacklog>()
        db.query(
            """
            SELECT id, subjectId, chapterName, topicTitle, urgency, difficulty,
                   estimatedHoursToClear, recoveredHours, status, scheduledRecoveryDate,
                   createdReason, createdAt
            FROM backlogs
            ORDER BY id ASC
            """.trimIndent()
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    ExportBacklog(
                        id = c.getString(0),
                        subjectId = c.getString(1),
                        chapterName = c.getString(2),
                        topicTitle = c.getString(3),
                        urgency = c.getString(4),
                        difficulty = c.getString(5),
                        estimatedHoursToClear = c.getFloat(6),
                        recoveredHours = c.getFloat(7),
                        status = c.getString(8),
                        scheduledRecoveryDate = if (c.isNull(9)) null else c.getString(9),
                        createdReason = c.getString(10),
                        createdAt = c.getLong(11)
                    )
                )
            }
        }
        return list
    }

    private fun readStudyLogs(db: SupportSQLiteDatabase): List<ExportStudyLog> {
        val list = mutableListOf<ExportStudyLog>()
        db.query(
            """
            SELECT id, taskId, subjectId, sessionMinutes, sessionDate, timestamp
            FROM study_logs
            ORDER BY id ASC
            """.trimIndent()
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    ExportStudyLog(
                        id = c.getLong(0),
                        taskId = if (c.isNull(1)) null else c.getLong(1),
                        subjectId = c.getString(2),
                        sessionMinutes = c.getInt(3),
                        sessionDate = c.getString(4),
                        timestamp = c.getLong(5)
                    )
                )
            }
        }
        return list
    }

    private fun readChatMessages(db: SupportSQLiteDatabase): List<ExportChatMessage> {
        val list = mutableListOf<ExportChatMessage>()
        db.query(
            """
            SELECT id, role, content, timestamp
            FROM chat_messages
            ORDER BY id ASC
            """.trimIndent()
        ).use { c ->
            while (c.moveToNext()) {
                list.add(
                    ExportChatMessage(
                        id = c.getLong(0),
                        role = c.getString(1),
                        content = c.getString(2),
                        timestamp = c.getLong(3)
                    )
                )
            }
        }
        return list
    }

    companion object {
        private const val EXPORT_TEMP_PREFIX = "smartstudy_export_"
        private const val EXPORT_TEMP_SUFFIX = ".json"
        private const val DEFAULT_COPY_BUFFER_SIZE = 8 * 1024
        private val FILE_TIMESTAMP_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

        fun buildDefaultExportFileName(
            nowEpochMillis: Long = System.currentTimeMillis(),
            zoneId: ZoneId = ZoneId.systemDefault()
        ): String {
            val formatted = Instant.ofEpochMilli(nowEpochMillis)
                .atZone(zoneId)
                .format(FILE_TIMESTAMP_FORMATTER)
            return "smartstudy-backup-$formatted.json"
        }

        /**
         * Removes orphaned `smartstudy_export_*.json` temp files directly inside [cacheDir] that are
         * not protected by any active in-process export session.
         */
        fun cleanupOrphanedExportFiles(
            cacheDir: File?,
            extraProtectedCanonicalPaths: Set<String> = emptySet()
        ): Int {
            val trustedRoot = StudyDataImporter.resolveTrustedDirectoryNoFollow(cacheDir) ?: return 0
            val children = trustedRoot.listFiles() ?: return 0
            var deletedCount = 0
            for (child in children) {
                val name = child.name
                if (!name.startsWith(EXPORT_TEMP_PREFIX) || !name.endsWith(EXPORT_TEMP_SUFFIX)) {
                    continue
                }
                if (!StudyDataImporter.isSafeContainedRegularFileNoFollow(child, trustedRoot)) {
                    continue
                }
                if (BackupCacheTempRegistry.isProtected(child, extraProtectedCanonicalPaths)) {
                    continue
                }
                val deleted = runCatching { child.delete() }.getOrDefault(false)
                if (deleted) {
                    deletedCount++
                    BackupCacheTempRegistry.unregister(child)
                }
            }
            return deletedCount
        }
    }
}

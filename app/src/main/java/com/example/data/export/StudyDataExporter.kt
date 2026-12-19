package com.example.data.export

import android.content.ContentResolver
import android.content.Context
import android.database.Cursor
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
import com.squareup.moshi.JsonDataException
import com.squareup.moshi.JsonEncodingException
import com.squareup.moshi.JsonReader
import com.squareup.moshi.JsonWriter
import com.squareup.moshi.Moshi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okio.Buffer
import okio.BufferedSink
import okio.Sink
import okio.Source
import okio.Timeout
import okio.blackholeSink
import okio.buffer
import okio.sink
import okio.source
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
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
    BACKUP_TOO_LARGE,
    TOO_MANY_RECORDS,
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

private data class StreamedStageMetadata(
    val stagingFile: File,
    val formatVersion: Int,
    val roomSchemaVersion: Int,
    val exportedAt: String,
    val exportedAtEpochMillis: Long,
    val recordCounts: ExportRecordCounts,
    val exportedGeneration: Long
)

private sealed class StageExportOutcome {
    data class Ready(val metadata: StreamedStageMetadata) : StageExportOutcome()
    data class ImportInProgress(val phase: ImportPhase) : StageExportOutcome()
}

private class ExportSuppressedByImportException(val phase: ImportPhase) :
    IllegalStateException("Export suppressed while backup import is ${phase.name}.")

private class ExportDatabaseReadException(message: String, cause: Throwable? = null) :
    RuntimeException(message, cause)

private class ExportSerializationException(message: String, cause: Throwable? = null) :
    RuntimeException(message, cause)

private class ExportStorageWriteException(message: String, cause: Throwable? = null) :
    IOException(message, cause)

private class ExportLimitExceededException(
    val reason: StudyExportFailureReason,
    override val message: String
) : RuntimeException(message)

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
 * Overflow-safe [Sink] wrapper that tracks exact UTF-8 bytes forwarded to [delegate] and aborts
 * before any write can exceed [maxBytes].
 */
private class BoundedCountingSink(
    private val delegate: Sink,
    private val maxBytes: Long
) : Sink {
    var bytesWritten: Long = 0L
        private set

    override fun write(source: Buffer, byteCount: Long) {
        if (byteCount < 0L) {
            throw IllegalArgumentException("byteCount must be non-negative: $byteCount")
        }
        if (byteCount == 0L) return
        val remaining = maxBytes - bytesWritten
        if (byteCount > remaining) {
            throw ExportLimitExceededException(
                reason = StudyExportFailureReason.BACKUP_TOO_LARGE,
                message = "Backup JSON exceeds maximum allowed size of $maxBytes bytes (25 MiB)."
            )
        }
        delegate.write(source, byteCount)
        bytesWritten += byteCount
    }

    override fun flush() = delegate.flush()

    override fun timeout(): Timeout = delegate.timeout()

    override fun close() = delegate.close()
}

/**
 * O(1)-memory incremental SHA-256 digest over individual exported/validated records.
 * Frames every record with `[0x01][tableKeyByteLen][tableKeyUtf8][recordJsonByteLen][recordJsonUtf8]`
 * using identical canonical Moshi adapters (without retaining any record list or document in memory).
 */
private class RecordStreamDigest {
    private val digest: MessageDigest = MessageDigest.getInstance("SHA-256")
    private val scratchBuffer = Buffer()
    private val copyChunk = ByteArray(8 * 1024)
    private val headerBytes = ByteArray(1 + 4 + 8)

    fun <T> update(tableKey: String, adapter: JsonAdapter<T>, record: T) {
        scratchBuffer.clear()
        adapter.toJson(scratchBuffer, record)
        val tableBytes = tableKey.toByteArray(Charsets.UTF_8)
        val payloadLen = scratchBuffer.size

        // Unambiguous length-prefixed record framing
        headerBytes[0] = 0x01
        putIntBigEndian(headerBytes, 1, tableBytes.size)
        putLongBigEndian(headerBytes, 5, payloadLen)

        digest.update(headerBytes, 0, 5)
        digest.update(tableBytes)
        digest.update(headerBytes, 5, 8)

        while (!scratchBuffer.exhausted()) {
            val read = scratchBuffer.read(copyChunk, 0, copyChunk.size)
            if (read > 0) {
                digest.update(copyChunk, 0, read)
            }
        }
        scratchBuffer.clear()
    }

    fun finishHex(): String {
        val raw = digest.digest()
        val hexChars = CharArray(raw.size * 2)
        val alphabet = "0123456789abcdef"
        for (i in raw.indices) {
            val v = raw[i].toInt() and 0xFF
            hexChars[i * 2] = alphabet[v ushr 4]
            hexChars[i * 2 + 1] = alphabet[v and 0x0F]
        }
        return String(hexChars)
    }

    private fun putIntBigEndian(target: ByteArray, offset: Int, value: Int) {
        target[offset] = ((value ushr 24) and 0xFF).toByte()
        target[offset + 1] = ((value ushr 16) and 0xFF).toByte()
        target[offset + 2] = ((value ushr 8) and 0xFF).toByte()
        target[offset + 3] = (value and 0xFF).toByte()
    }

    private fun putLongBigEndian(target: ByteArray, offset: Int, value: Long) {
        target[offset] = ((value ushr 56) and 0xFFL).toByte()
        target[offset + 1] = ((value ushr 48) and 0xFFL).toByte()
        target[offset + 2] = ((value ushr 40) and 0xFFL).toByte()
        target[offset + 3] = ((value ushr 32) and 0xFFL).toByte()
        target[offset + 4] = ((value ushr 24) and 0xFFL).toByte()
        target[offset + 5] = ((value ushr 16) and 0xFFL).toByte()
        target[offset + 6] = ((value ushr 8) and 0xFFL).toByte()
        target[offset + 7] = (value and 0xFFL).toByte()
    }
}

/**
 * Exports all seven Room tables into a versioned JSON file using bounded-memory cursor streaming.
 *
 * Architecture & guarantees:
 * - Both [exportToUri] and [exportToStream] stream rows directly from SQLite cursors into a staged
 *   JSON temp file inside a single [DatabaseMutationCoordinator.withNormalReadLock] + Room
 *   `withTransaction` (`writableDatabase.beginTransaction()` / `BEGIN IMMEDIATE`), without
 *   materializing all seven table lists in heap.
 * - Enforces [StudyDataImporter.MAX_TOTAL_RECORDS] (20,000) before streaming rows and
 *   [StudyDataImporter.MAX_BACKUP_BYTES] (25 MiB = 26,214,400 UTF-8 bytes) via [BoundedCountingSink].
 * - Primary cursor reads, JSON serialization, [RecordStreamDigest] updates, and staging sink flush
 *   all execute while the SQLite transaction and coordinator mutex are held; both are released
 *   immediately afterward, prior to [postSerializeHook], O(1)-memory streaming self-validation,
 *   and destination copy.
 * - For `file://` destinations, atomic `File.createNewFile()` (`O_CREAT | O_EXCL` semantics) rejects
 *   any pre-existing file (including 0-byte files) without modifying or deleting it, and deletes
 *   only newly created files if export fails before completion.
 * - For `content://` destinations created via `ACTION_CREATE_DOCUMENT`, non-overwrite checks are
 *   best-effort against providers exposing size or read access; unreadable/unknown states are
 *   rejected rather than assumed empty, and verified placeholders are deleted via
 *   `DocumentsContract.deleteDocument` on failure or cancellation when `FLAG_SUPPORTS_DELETE` holds.
 */
class StudyDataExporter internal constructor(
    private val database: AppDatabase,
    private val cacheDir: File?,
    private val appContext: Context? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val moshi: Moshi = Moshi.Builder().build(),
    private val clockMillis: () -> Long = { System.currentTimeMillis() },
    private val postSerializeHook: ((BufferedSink) -> Unit)? = null,
    private val outputStreamWrapper: ((OutputStream) -> OutputStream)? = null,
    private val cursorRowHook: ((tableName: String, rowIndex: Int) -> Unit)? = null,
    private val postStageWriteHook: ((stagingFile: File) -> Unit)? = null,
    private val validationRecordHook: ((tableName: String, rowIndex: Int) -> Unit)? = null,
    private val validationSourceWrapper: ((Source) -> Source)? = null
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
    }
    private val recordCountsAdapter: JsonAdapter<ExportRecordCounts> by lazy {
        moshi.adapter(ExportRecordCounts::class.java)
            .serializeNulls()
            .failOnUnknown()
    }
    private val userProfileAdapter: JsonAdapter<ExportUserProfile> by lazy {
        moshi.adapter(ExportUserProfile::class.java)
            .serializeNulls()
            .failOnUnknown()
    }
    private val subjectAdapter: JsonAdapter<ExportSubject> by lazy {
        moshi.adapter(ExportSubject::class.java)
            .serializeNulls()
            .failOnUnknown()
    }
    private val chapterAdapter: JsonAdapter<ExportChapter> by lazy {
        moshi.adapter(ExportChapter::class.java)
            .serializeNulls()
            .failOnUnknown()
    }
    private val taskAdapter: JsonAdapter<ExportTask> by lazy {
        moshi.adapter(ExportTask::class.java)
            .serializeNulls()
            .failOnUnknown()
    }
    private val backlogAdapter: JsonAdapter<ExportBacklog> by lazy {
        moshi.adapter(ExportBacklog::class.java)
            .serializeNulls()
            .failOnUnknown()
    }
    private val studyLogAdapter: JsonAdapter<ExportStudyLog> by lazy {
        moshi.adapter(ExportStudyLog::class.java)
            .serializeNulls()
            .failOnUnknown()
    }
    private val chatMessageAdapter: JsonAdapter<ExportChatMessage> by lazy {
        moshi.adapter(ExportChatMessage::class.java)
            .serializeNulls()
            .failOnUnknown()
    }

    /**
     * Materializing compatibility API retained for callers needing an in-memory
     * [StudyDataExportDocument]. Not used by production streaming export ([exportToUri] or
     * [exportToStream]). Enforces [StudyDataImporter.MAX_TOTAL_RECORDS] and
     * [StudyDataImporter.MAX_BACKUP_BYTES] to prevent unbounded heap/JSON growth.
     */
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
        if (counts.totalRecords > StudyDataImporter.MAX_TOTAL_RECORDS) {
            throw ExportLimitExceededException(
                reason = StudyExportFailureReason.TOO_MANY_RECORDS,
                message = "Database contains ${counts.totalRecords} records, exceeding the maximum backup limit of ${StudyDataImporter.MAX_TOTAL_RECORDS}."
            )
        }
        val document = StudyDataExportDocument(
            formatVersion = StudyDataExportDocument.CURRENT_FORMAT_VERSION,
            formatId = StudyDataExportDocument.FORMAT_ID,
            exportedAt = exportedAtIso,
            exportedAtEpochMillis = nowMillis,
            roomSchemaVersion = snapshot.roomSchemaVersion,
            recordCounts = counts,
            data = tables
        )
        val countingBlackhole = BoundedCountingSink(blackholeSink(), StudyDataImporter.MAX_BACKUP_BYTES)
        countingBlackhole.buffer().use { sink ->
            documentAdapter.toJson(sink, document)
            sink.flush()
        }
        BuildExportOutcome.Ready(
            document = document,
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

        val stageOutcome = try {
            currentCoroutineContext().ensureActive()
            streamAndValidateStagedExport()
        } catch (ce: CancellationException) {
            withContext(NonCancellable) {
                cleanupSafIfPlaceholder(contentResolver, destinationUri, target)
            }
            throw ce
        } catch (t: Throwable) {
            rethrowIfFatalJvmError(t)
            val (cleanupStatus, cleanupNote) = cleanupSafIfPlaceholder(contentResolver, destinationUri, target)
            val (reason, baseMessage) = mapStagingFailure(t)
            return@withContext buildFailureWithCleanup(
                reason = reason,
                baseMessage = baseMessage,
                cleanupStatus = cleanupStatus,
                cleanupNote = cleanupNote
            )
        }

        val metadata = when (stageOutcome) {
            is StageExportOutcome.Ready -> stageOutcome.metadata
            is StageExportOutcome.ImportInProgress -> {
                val (cleanupStatus, cleanupNote) = cleanupSafIfPlaceholder(contentResolver, destinationUri, target)
                return@withContext buildFailureWithCleanup(
                    reason = StudyExportFailureReason.IMPORT_IN_PROGRESS,
                    baseMessage = "Export cannot start while a backup import is in progress (${stageOutcome.phase.name}).",
                    cleanupStatus = cleanupStatus,
                    cleanupNote = cleanupNote
                )
            }
        }

        val stagingFile = metadata.stagingFile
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
                        rethrowIfFatalJvmError(t)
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
                rethrowIfFatalJvmError(t)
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
                formatVersion = metadata.formatVersion,
                roomSchemaVersion = metadata.roomSchemaVersion,
                exportedAt = metadata.exportedAt,
                byteCount = bytesWritten,
                recordCounts = metadata.recordCounts,
                exportedGeneration = metadata.exportedGeneration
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
        val stageOutcome = try {
            currentCoroutineContext().ensureActive()
            streamAndValidateStagedExport()
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            rethrowIfFatalJvmError(t)
            val (reason, message) = mapStagingFailure(t)
            return@withContext StudyExportResult.Failure(
                reason = reason,
                message = message
            )
        }

        val metadata = when (stageOutcome) {
            is StageExportOutcome.Ready -> stageOutcome.metadata
            is StageExportOutcome.ImportInProgress -> {
                return@withContext StudyExportResult.Failure(
                    reason = StudyExportFailureReason.IMPORT_IN_PROGRESS,
                    message = "Export cannot start while a backup import is in progress (${stageOutcome.phase.name})."
                )
            }
        }

        val stagingFile = metadata.stagingFile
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
                formatVersion = metadata.formatVersion,
                roomSchemaVersion = metadata.roomSchemaVersion,
                exportedAt = metadata.exportedAt,
                byteCount = bytesWritten,
                recordCounts = metadata.recordCounts,
                exportedGeneration = metadata.exportedGeneration
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            rethrowIfFatalJvmError(t)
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

    private fun mapStagingFailure(t: Throwable): Pair<StudyExportFailureReason, String> {
        return when (t) {
            is ExportLimitExceededException -> t.reason to t.message
            is ExportDatabaseReadException ->
                StudyExportFailureReason.DATABASE_READ_ERROR to
                    "Unable to read local study database for export: ${t.message ?: "unknown error"}."
            is ExportStorageWriteException ->
                StudyExportFailureReason.STORAGE_WRITE_ERROR to
                    "Failed to write staged export file: ${t.message ?: "I/O error"}."
            is ExportSerializationException ->
                StudyExportFailureReason.SERIALIZATION_OR_VALIDATION_ERROR to
                    "Export validation failed before writing: ${t.message ?: "invalid JSON structure"}."
            is IOException ->
                StudyExportFailureReason.STORAGE_WRITE_ERROR to
                    "Failed to write staged export file: ${t.message ?: "I/O error"}."
            else ->
                StudyExportFailureReason.SERIALIZATION_OR_VALIDATION_ERROR to
                    "Export validation failed before writing: ${t.message ?: "invalid JSON structure"}."
        }
    }

    /**
     * Streams a consistent 7-table Room snapshot directly through SQLite cursors into a private
     * staged cache file while holding [DatabaseMutationCoordinator.withNormalReadLock] and a
     * single Room `withTransaction` (`writableDatabase.beginTransaction()` / `BEGIN IMMEDIATE`).
     * Primary cursor reads, JSON serialization, [RecordStreamDigest] updates, and staging sink
     * flush all execute inside the lock and transaction, which are released immediately afterward
     * prior to [postSerializeHook], O(1)-memory streaming validation, or destination I/O.
     */
    private suspend fun streamAndValidateStagedExport(): StageExportOutcome {
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(database)
        val initialPhase = coordinator.importPhase.value
        if (initialPhase != ImportPhase.IDLE) {
            return StageExportOutcome.ImportInProgress(initialPhase)
        }

        val (stagingFile, registeredPath) = allocateStagingFile()
        var bufferedSink: BufferedSink? = null
        var closedSinkNormally = false

        try {
            var schemaVersion = 0
            var nowMillis = 0L
            var exportedAtIso = ""
            var expectedCounts: ExportRecordCounts? = null
            var expectedDigestHex = ""
            var exportedGeneration = 0L

            val rawSink = try {
                stagingFile.sink()
            } catch (t: Throwable) {
                rethrowIfFatalJvmError(t)
                throw ExportStorageWriteException("Unable to open staged export file for writing: ${t.message}", t)
            }
            val countingSink = BoundedCountingSink(rawSink, StudyDataImporter.MAX_BACKUP_BYTES)
            val sink = countingSink.buffer()
            bufferedSink = sink

            val lockResult = coordinator.withNormalReadLock(database) { lockedGeneration ->
                exportedGeneration = lockedGeneration
                database.withTransaction {
                    val db = try {
                        database.openHelper.writableDatabase
                    } catch (t: Throwable) {
                        rethrowIfFatalJvmError(t)
                        throw ExportDatabaseReadException("Failed to open Room database for export.", t)
                    }

                    schemaVersion = db.version
                    val counts = try {
                        querySnapshotRecordCounts(db)
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (t: Throwable) {
                        rethrowIfFatalJvmError(t)
                        throw ExportDatabaseReadException("Failed to count database records: ${t.message}", t)
                    }

                    if (counts.totalRecords > StudyDataImporter.MAX_TOTAL_RECORDS) {
                        throw ExportLimitExceededException(
                            reason = StudyExportFailureReason.TOO_MANY_RECORDS,
                            message = "Database contains ${counts.totalRecords} records, exceeding the maximum backup limit of ${StudyDataImporter.MAX_TOTAL_RECORDS}."
                        )
                    }
                    expectedCounts = counts

                    nowMillis = clockMillis()
                    exportedAtIso = Instant.ofEpochMilli(nowMillis).toString()

                    val recordDigest = RecordStreamDigest()
                    val writer = JsonWriter.of(sink).apply {
                        serializeNulls = true
                        isLenient = false
                    }

                    writeStreamedBackupDocument(
                        db = db,
                        writer = writer,
                        schemaVersion = schemaVersion,
                        exportedAtIso = exportedAtIso,
                        exportedAtEpochMillis = nowMillis,
                        expectedCounts = counts,
                        recordDigest = recordDigest
                    )
                    expectedDigestHex = recordDigest.finishHex()

                    try {
                        writer.flush()
                        sink.flush()
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (limit: ExportLimitExceededException) {
                        throw limit
                    } catch (ioe: IOException) {
                        throw ExportStorageWriteException("Failed flushing staged JSON: ${ioe.message}", ioe)
                    }
                }
            }

            if (lockResult is SnapshotReadResult.SuppressedImportInProgress) {
                runCatching { sink.buffer.clear() }
                runCatching { sink.close() }
                closedSinkNormally = true
                deleteStagedExportFile(stagingFile, registeredPath)
                return StageExportOutcome.ImportInProgress(lockResult.phase)
            }

            // Coordinator lock and SQLite transaction are now released.
            currentCoroutineContext().ensureActive()

            try {
                postSerializeHook?.invoke(sink)
                sink.flush()
                sink.close()
                closedSinkNormally = true
            } catch (ce: CancellationException) {
                throw ce
            } catch (limit: ExportLimitExceededException) {
                throw limit
            } catch (ioe: IOException) {
                throw ExportStorageWriteException("Failed finalizing staged JSON file: ${ioe.message}", ioe)
            } catch (t: Throwable) {
                rethrowIfFatalJvmError(t)
                throw ExportSerializationException("Post-serialization processing failed: ${t.message}", t)
            }

            currentCoroutineContext().ensureActive()
            postStageWriteHook?.invoke(stagingFile)

            val counts = expectedCounts
                ?: throw ExportSerializationException("Missing record counts after export stream.")

            validateStagedJsonFileStreaming(
                stagingFile = stagingFile,
                expectedExportedAt = exportedAtIso,
                expectedEpochMillis = nowMillis,
                expectedRoomSchemaVersion = schemaVersion,
                expectedCounts = counts,
                expectedDigestHex = expectedDigestHex
            )

            return StageExportOutcome.Ready(
                StreamedStageMetadata(
                    stagingFile = stagingFile,
                    formatVersion = StudyDataExportDocument.CURRENT_FORMAT_VERSION,
                    roomSchemaVersion = schemaVersion,
                    exportedAt = exportedAtIso,
                    exportedAtEpochMillis = nowMillis,
                    recordCounts = counts,
                    exportedGeneration = exportedGeneration
                )
            )
        } catch (t: Throwable) {
            if (!closedSinkNormally) {
                runCatching { bufferedSink?.buffer?.clear() }
                runCatching { bufferedSink?.close() }
            }
            withContext(NonCancellable) {
                deleteStagedExportFile(stagingFile, registeredPath)
            }
            throw t
        }
    }

    private fun allocateStagingFile(): Pair<File, String?> {
        val dir = StudyDataImporter.resolveTrustedDirectoryNoFollow(
            cacheDir?.takeIf { it.exists() || it.mkdirs() }
        )
        return if (dir != null) {
            val candidate = File(dir, "$EXPORT_TEMP_PREFIX${UUID.randomUUID()}$EXPORT_TEMP_SUFFIX")
            val registeredPath = BackupCacheTempRegistry.registerBeforeCreate(candidate)
            try {
                if (!candidate.createNewFile()) {
                    throw ExportStorageWriteException("Unable to allocate unique staged export file.")
                }
                candidate to registeredPath
            } catch (t: Throwable) {
                BackupCacheTempRegistry.unregister(candidate, registeredPath)
                if (t is ExportStorageWriteException) throw t
                rethrowIfFatalJvmError(t)
                throw ExportStorageWriteException("Unable to create staged export file: ${t.message}", t)
            }
        } else {
            try {
                val created = File.createTempFile(EXPORT_TEMP_PREFIX, EXPORT_TEMP_SUFFIX)
                val registeredPath = BackupCacheTempRegistry.registerBeforeCreate(created)
                created to registeredPath
            } catch (t: Throwable) {
                rethrowIfFatalJvmError(t)
                throw ExportStorageWriteException("Unable to create temp export file: ${t.message}", t)
            }
        }
    }

    private fun querySnapshotRecordCounts(db: SupportSQLiteDatabase): ExportRecordCounts {
        fun countTable(tableName: String): Int {
            db.query("SELECT COUNT(*) FROM $tableName").use { c ->
                val count = if (c.moveToFirst()) c.getLong(0) else 0L
                if (count > Int.MAX_VALUE.toLong()) {
                    throw ExportLimitExceededException(
                        reason = StudyExportFailureReason.TOO_MANY_RECORDS,
                        message = "Table '$tableName' row count exceeds supported range."
                    )
                }
                return count.toInt()
            }
        }

        return ExportRecordCounts(
            userProfiles = countTable("user_profile"),
            subjects = countTable("subjects"),
            chapters = countTable("chapters"),
            tasks = countTable("tasks"),
            backlogs = countTable("backlogs"),
            studyLogs = countTable("study_logs"),
            chatMessages = countTable("chat_messages")
        )
    }

    private suspend fun writeStreamedBackupDocument(
        db: SupportSQLiteDatabase,
        writer: JsonWriter,
        schemaVersion: Int,
        exportedAtIso: String,
        exportedAtEpochMillis: Long,
        expectedCounts: ExportRecordCounts,
        recordDigest: RecordStreamDigest
    ) {
        val coroutineCtx = currentCoroutineContext()
        coroutineCtx.ensureActive()

        try {
            writer.beginObject()
            writer.name("formatVersion").value(StudyDataExportDocument.CURRENT_FORMAT_VERSION.toLong())
            writer.name("formatId").value(StudyDataExportDocument.FORMAT_ID)
            writer.name("exportedAt").value(exportedAtIso)
            writer.name("exportedAtEpochMillis").value(exportedAtEpochMillis)
            writer.name("roomSchemaVersion").value(schemaVersion.toLong())
            writer.name("recordCounts")
            recordCountsAdapter.toJson(writer, expectedCounts)
            writer.name("data")
            writer.beginObject()
        } catch (ce: CancellationException) {
            throw ce
        } catch (limit: ExportLimitExceededException) {
            throw limit
        } catch (ioe: IOException) {
            throw ExportStorageWriteException("Failed writing JSON backup header: ${ioe.message}", ioe)
        } catch (t: Throwable) {
            rethrowIfFatalJvmError(t)
            throw ExportSerializationException("Failed writing JSON backup header: ${t.message}", t)
        }

        var streamedTotal = 0

        fun onRowEmitted(tableKey: String, expectedTotalForTable: Int, currentTableCount: Int) {
            if (currentTableCount > expectedTotalForTable) {
                throw ExportSerializationException(
                    "Table '$tableKey' emitted more rows ($currentTableCount) than snapshot count ($expectedTotalForTable)."
                )
            }
            streamedTotal++
            if (streamedTotal > StudyDataImporter.MAX_TOTAL_RECORDS) {
                throw ExportLimitExceededException(
                    reason = StudyExportFailureReason.TOO_MANY_RECORDS,
                    message = "Streamed records ($streamedTotal) exceeded maximum limit of ${StudyDataImporter.MAX_TOTAL_RECORDS}."
                )
            }
        }

        streamTableCursor(
            db = db,
            tableKey = "userProfiles",
            sql = USER_PROFILES_SQL,
            expectedCount = expectedCounts.userProfiles,
            writer = writer,
            adapter = userProfileAdapter,
            recordDigest = recordDigest,
            readRow = ::readCurrentUserProfileRow,
            onRowCountCheck = { count -> onRowEmitted("userProfiles", expectedCounts.userProfiles, count) }
        )

        streamTableCursor(
            db = db,
            tableKey = "subjects",
            sql = SUBJECTS_SQL,
            expectedCount = expectedCounts.subjects,
            writer = writer,
            adapter = subjectAdapter,
            recordDigest = recordDigest,
            readRow = ::readCurrentSubjectRow,
            onRowCountCheck = { count -> onRowEmitted("subjects", expectedCounts.subjects, count) }
        )

        streamTableCursor(
            db = db,
            tableKey = "chapters",
            sql = CHAPTERS_SQL,
            expectedCount = expectedCounts.chapters,
            writer = writer,
            adapter = chapterAdapter,
            recordDigest = recordDigest,
            readRow = ::readCurrentChapterRow,
            onRowCountCheck = { count -> onRowEmitted("chapters", expectedCounts.chapters, count) }
        )

        streamTableCursor(
            db = db,
            tableKey = "tasks",
            sql = TASKS_SQL,
            expectedCount = expectedCounts.tasks,
            writer = writer,
            adapter = taskAdapter,
            recordDigest = recordDigest,
            readRow = ::readCurrentTaskRow,
            onRowCountCheck = { count -> onRowEmitted("tasks", expectedCounts.tasks, count) }
        )

        streamTableCursor(
            db = db,
            tableKey = "backlogs",
            sql = BACKLOGS_SQL,
            expectedCount = expectedCounts.backlogs,
            writer = writer,
            adapter = backlogAdapter,
            recordDigest = recordDigest,
            readRow = ::readCurrentBacklogRow,
            onRowCountCheck = { count -> onRowEmitted("backlogs", expectedCounts.backlogs, count) }
        )

        streamTableCursor(
            db = db,
            tableKey = "studyLogs",
            sql = STUDY_LOGS_SQL,
            expectedCount = expectedCounts.studyLogs,
            writer = writer,
            adapter = studyLogAdapter,
            recordDigest = recordDigest,
            readRow = ::readCurrentStudyLogRow,
            onRowCountCheck = { count -> onRowEmitted("studyLogs", expectedCounts.studyLogs, count) }
        )

        streamTableCursor(
            db = db,
            tableKey = "chatMessages",
            sql = CHAT_MESSAGES_SQL,
            expectedCount = expectedCounts.chatMessages,
            writer = writer,
            adapter = chatMessageAdapter,
            recordDigest = recordDigest,
            readRow = ::readCurrentChatMessageRow,
            onRowCountCheck = { count -> onRowEmitted("chatMessages", expectedCounts.chatMessages, count) }
        )

        if (streamedTotal != expectedCounts.totalRecords) {
            throw ExportSerializationException(
                "Total streamed records ($streamedTotal) differs from snapshot count (${expectedCounts.totalRecords})."
            )
        }

        try {
            writer.endObject() // data
            writer.endObject() // root
        } catch (ce: CancellationException) {
            throw ce
        } catch (limit: ExportLimitExceededException) {
            throw limit
        } catch (ioe: IOException) {
            throw ExportStorageWriteException("Failed closing JSON backup object: ${ioe.message}", ioe)
        } catch (t: Throwable) {
            rethrowIfFatalJvmError(t)
            throw ExportSerializationException("Failed closing JSON backup object: ${t.message}", t)
        }
    }

    private suspend inline fun <T> streamTableCursor(
        db: SupportSQLiteDatabase,
        tableKey: String,
        sql: String,
        expectedCount: Int,
        writer: JsonWriter,
        adapter: JsonAdapter<T>,
        recordDigest: RecordStreamDigest,
        crossinline readRow: (Cursor) -> T,
        crossinline onRowCountCheck: (currentTableCount: Int) -> Unit
    ) {
        val coroutineCtx = currentCoroutineContext()
        coroutineCtx.ensureActive()

        try {
            writer.name(tableKey)
            writer.beginArray()
        } catch (ce: CancellationException) {
            throw ce
        } catch (limit: ExportLimitExceededException) {
            throw limit
        } catch (ioe: IOException) {
            throw ExportStorageWriteException("Failed starting JSON array '$tableKey': ${ioe.message}", ioe)
        } catch (t: Throwable) {
            rethrowIfFatalJvmError(t)
            throw ExportSerializationException("Failed starting JSON array '$tableKey': ${t.message}", t)
        }

        var rowCount = 0
        val cursor = try {
            db.query(sql)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            rethrowIfFatalJvmError(t)
            throw ExportDatabaseReadException("Failed querying table '$tableKey': ${t.message}", t)
        }

        cursor.use { c ->
            while (true) {
                coroutineCtx.ensureActive()
                val hasNext = try {
                    c.moveToNext()
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    rethrowIfFatalJvmError(t)
                    throw ExportDatabaseReadException("Failed advancing cursor for '$tableKey': ${t.message}", t)
                }
                if (!hasNext) break

                cursorRowHook?.invoke(tableKey, rowCount)
                coroutineCtx.ensureActive()

                val item = try {
                    readRow(c)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    rethrowIfFatalJvmError(t)
                    throw ExportDatabaseReadException("Failed reading row #$rowCount in '$tableKey': ${t.message}", t)
                }

                rowCount++
                onRowCountCheck(rowCount)

                try {
                    validateFiniteFloats(tableKey, item)
                    adapter.toJson(writer, item)
                    recordDigest.update(tableKey, adapter, item)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (limit: ExportLimitExceededException) {
                    throw limit
                } catch (ioe: IOException) {
                    throw ExportStorageWriteException("Failed writing record #$rowCount of '$tableKey': ${ioe.message}", ioe)
                } catch (t: Throwable) {
                    rethrowIfFatalJvmError(t)
                    throw ExportSerializationException("Failed serializing record #$rowCount of '$tableKey': ${t.message}", t)
                }
            }
        }

        if (rowCount != expectedCount) {
            throw ExportSerializationException(
                "Streamed count ($rowCount) for '$tableKey' differs from snapshot count ($expectedCount)."
            )
        }

        try {
            writer.endArray()
        } catch (ce: CancellationException) {
            throw ce
        } catch (limit: ExportLimitExceededException) {
            throw limit
        } catch (ioe: IOException) {
            throw ExportStorageWriteException("Failed ending JSON array '$tableKey': ${ioe.message}", ioe)
        } catch (t: Throwable) {
            rethrowIfFatalJvmError(t)
            throw ExportSerializationException("Failed ending JSON array '$tableKey': ${t.message}", t)
        }
    }

    private fun validateFiniteFloats(tableKey: String, item: Any?) {
        when (item) {
            is ExportUserProfile -> {
                if (!item.dailyTargetHours.isFinite()) {
                    throw ExportSerializationException(
                        "Non-finite dailyTargetHours (${item.dailyTargetHours}) in '$tableKey'."
                    )
                }
            }
            is ExportBacklog -> {
                if (!item.estimatedHoursToClear.isFinite() || !item.recoveredHours.isFinite()) {
                    throw ExportSerializationException(
                        "Non-finite backlog hours in '$tableKey' (id=${item.id})."
                    )
                }
            }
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
     * Validates the staged JSON file using streaming [JsonReader] element-by-element in O(1) memory,
     * independently checking top-level metadata, key structure, strict per-record deserialization,
     * non-finite floats, trailing tokens, byte limit, record counts, and [RecordStreamDigest] parity.
     */
    private suspend fun validateStagedJsonFileStreaming(
        stagingFile: File,
        expectedExportedAt: String,
        expectedEpochMillis: Long,
        expectedRoomSchemaVersion: Int,
        expectedCounts: ExportRecordCounts,
        expectedDigestHex: String
    ) {
        val fileLength = stagingFile.length()
        if (fileLength <= 0L) {
            throw ExportSerializationException("Generated JSON file is empty.")
        }
        if (fileLength > StudyDataImporter.MAX_BACKUP_BYTES) {
            throw ExportLimitExceededException(
                reason = StudyExportFailureReason.BACKUP_TOO_LARGE,
                message = "Generated JSON file size ($fileLength bytes) exceeds 25 MiB limit."
            )
        }

        val actualDigest = RecordStreamDigest()
        val seenTopLevelKeys = mutableSetOf<String>()

        try {
            val rawSource = stagingFile.source()
            val wrappedSource = validationSourceWrapper?.invoke(rawSource) ?: rawSource
            wrappedSource.buffer().use { source ->
                JsonReader.of(source).use { reader ->
                    reader.isLenient = false
                    if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
                        throw ExportSerializationException("Staged export root must be a JSON object.")
                    }
                    reader.beginObject()
                    while (reader.hasNext()) {
                        currentCoroutineContext().ensureActive()
                        val key = reader.nextName()
                        if (!seenTopLevelKeys.add(key)) {
                            throw ExportSerializationException("Duplicate top-level JSON key: $key")
                        }
                        when (key) {
                            "formatVersion" -> {
                                val v = reader.nextInt()
                                if (v != StudyDataExportDocument.CURRENT_FORMAT_VERSION) {
                                    throw ExportSerializationException("Format version mismatch: $v")
                                }
                            }

                            "formatId" -> {
                                val id = reader.nextString()
                                if (id != StudyDataExportDocument.FORMAT_ID) {
                                    throw ExportSerializationException("Format ID mismatch: $id")
                                }
                            }

                            "exportedAt" -> {
                                val ts = reader.nextString()
                                if (ts != expectedExportedAt || ts.isBlank()) {
                                    throw ExportSerializationException("Export timestamp mismatch.")
                                }
                            }

                            "exportedAtEpochMillis" -> {
                                val epoch = reader.nextLong()
                                if (epoch != expectedEpochMillis) {
                                    throw ExportSerializationException("Export epoch timestamp mismatch.")
                                }
                            }

                            "roomSchemaVersion" -> {
                                val schemaVer = reader.nextInt()
                                if (schemaVer != expectedRoomSchemaVersion || schemaVer < 1) {
                                    throw ExportSerializationException("Room schema version mismatch: $schemaVer")
                                }
                            }

                            "recordCounts" -> {
                                val counts = recordCountsAdapter.fromJson(reader)
                                    ?: throw ExportSerializationException("Parsed recordCounts was null.")
                                if (counts != expectedCounts) {
                                    throw ExportSerializationException("Record counts mismatch.")
                                }
                            }

                            "data" -> {
                                validateDataObjectStreaming(
                                    reader = reader,
                                    expectedCounts = expectedCounts,
                                    actualDigest = actualDigest
                                )
                            }

                            else -> {
                                throw ExportSerializationException("Unexpected top-level JSON key: $key")
                            }
                        }
                    }
                    reader.endObject()
                    if (reader.peek() != JsonReader.Token.END_DOCUMENT) {
                        throw ExportSerializationException("Trailing data after JSON root object.")
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (limit: ExportLimitExceededException) {
            throw limit
        } catch (ser: ExportSerializationException) {
            throw ser
        } catch (e: JsonEncodingException) {
            throw ExportSerializationException("Malformed JSON in staged export: ${e.message ?: "encoding error"}", e)
        } catch (e: JsonDataException) {
            throw ExportSerializationException("Invalid JSON data in staged export: ${e.message ?: "data error"}", e)
        } catch (ioe: IOException) {
            throw ExportStorageWriteException("I/O error validating staged export: ${ioe.message ?: "I/O error"}", ioe)
        } catch (t: Throwable) {
            rethrowIfFatalJvmError(t)
            throw ExportSerializationException("Staged export validation failed: ${t.message ?: "unknown error"}", t)
        }

        if (seenTopLevelKeys != StudyDataExportDocument.ALLOWED_TOP_LEVEL_KEYS) {
            throw ExportSerializationException(
                "Missing required top-level JSON keys: ${StudyDataExportDocument.ALLOWED_TOP_LEVEL_KEYS - seenTopLevelKeys}"
            )
        }

        val actualDigestHex = actualDigest.finishHex()
        if (actualDigestHex != expectedDigestHex) {
            throw ExportSerializationException(
                "Staged export record digest mismatch: written records do not match validated records."
            )
        }
    }

    private suspend fun validateDataObjectStreaming(
        reader: JsonReader,
        expectedCounts: ExportRecordCounts,
        actualDigest: RecordStreamDigest
    ) {
        val seenDataKeys = mutableSetOf<String>()
        if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
            throw ExportSerializationException("Expected JSON object for 'data'.")
        }
        reader.beginObject()
        while (reader.hasNext()) {
            currentCoroutineContext().ensureActive()
            val tableKey = reader.nextName()
            if (!seenDataKeys.add(tableKey)) {
                throw ExportSerializationException("Duplicate data table key: $tableKey")
            }
            when (tableKey) {
                "userProfiles" -> validateTableArrayStreaming(
                    reader = reader,
                    expectedCount = expectedCounts.userProfiles,
                    adapter = userProfileAdapter,
                    tableKey = "userProfiles",
                    actualDigest = actualDigest
                )

                "subjects" -> validateTableArrayStreaming(
                    reader = reader,
                    expectedCount = expectedCounts.subjects,
                    adapter = subjectAdapter,
                    tableKey = "subjects",
                    actualDigest = actualDigest
                )

                "chapters" -> validateTableArrayStreaming(
                    reader = reader,
                    expectedCount = expectedCounts.chapters,
                    adapter = chapterAdapter,
                    tableKey = "chapters",
                    actualDigest = actualDigest
                )

                "tasks" -> validateTableArrayStreaming(
                    reader = reader,
                    expectedCount = expectedCounts.tasks,
                    adapter = taskAdapter,
                    tableKey = "tasks",
                    actualDigest = actualDigest
                )

                "backlogs" -> validateTableArrayStreaming(
                    reader = reader,
                    expectedCount = expectedCounts.backlogs,
                    adapter = backlogAdapter,
                    tableKey = "backlogs",
                    actualDigest = actualDigest
                )

                "studyLogs" -> validateTableArrayStreaming(
                    reader = reader,
                    expectedCount = expectedCounts.studyLogs,
                    adapter = studyLogAdapter,
                    tableKey = "studyLogs",
                    actualDigest = actualDigest
                )

                "chatMessages" -> validateTableArrayStreaming(
                    reader = reader,
                    expectedCount = expectedCounts.chatMessages,
                    adapter = chatMessageAdapter,
                    tableKey = "chatMessages",
                    actualDigest = actualDigest
                )

                else -> throw ExportSerializationException("Unexpected data table key: $tableKey")
            }
        }
        reader.endObject()
        if (seenDataKeys != StudyDataExportDocument.ALLOWED_DATA_KEYS) {
            throw ExportSerializationException(
                "Missing data table keys: ${StudyDataExportDocument.ALLOWED_DATA_KEYS - seenDataKeys}"
            )
        }
    }

    private suspend fun <T> validateTableArrayStreaming(
        reader: JsonReader,
        expectedCount: Int,
        adapter: JsonAdapter<T>,
        tableKey: String,
        actualDigest: RecordStreamDigest
    ) {
        if (reader.peek() != JsonReader.Token.BEGIN_ARRAY) {
            throw ExportSerializationException("Expected JSON array for '$tableKey'.")
        }
        reader.beginArray()
        var index = 0
        while (reader.hasNext()) {
            currentCoroutineContext().ensureActive()
            val parsedItem = adapter.fromJson(reader)
                ?: throw ExportSerializationException("Null entry in $tableKey at index $index.")
            validationRecordHook?.invoke(tableKey, index)
            currentCoroutineContext().ensureActive()
            validateFiniteFloats(tableKey, parsedItem)
            if (index >= expectedCount) {
                throw ExportSerializationException(
                    "Serialized $tableKey count exceeds expected $expectedCount."
                )
            }
            actualDigest.update(tableKey, adapter, parsedItem)
            index++
        }
        reader.endArray()
        if (index != expectedCount) {
            throw ExportSerializationException(
                "Serialized $tableKey count ($index) differs from expected ($expectedCount)."
            )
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
            rethrowIfFatalJvmError(t)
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
            rethrowIfFatalJvmError(t)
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
            rethrowIfFatalJvmError(t)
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
                    val counts = querySnapshotRecordCounts(db)
                    if (counts.totalRecords > StudyDataImporter.MAX_TOTAL_RECORDS) {
                        throw ExportLimitExceededException(
                            reason = StudyExportFailureReason.TOO_MANY_RECORDS,
                            message = "Database contains ${counts.totalRecords} records, exceeding the maximum backup limit of ${StudyDataImporter.MAX_TOTAL_RECORDS}."
                        )
                    }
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
        db.query(USER_PROFILES_SQL).use { c ->
            while (c.moveToNext()) {
                list.add(readCurrentUserProfileRow(c))
            }
        }
        return list
    }

    private fun readSubjects(db: SupportSQLiteDatabase): List<ExportSubject> {
        val list = mutableListOf<ExportSubject>()
        db.query(SUBJECTS_SQL).use { c ->
            while (c.moveToNext()) {
                list.add(readCurrentSubjectRow(c))
            }
        }
        return list
    }

    private fun readChapters(db: SupportSQLiteDatabase): List<ExportChapter> {
        val list = mutableListOf<ExportChapter>()
        db.query(CHAPTERS_SQL).use { c ->
            while (c.moveToNext()) {
                list.add(readCurrentChapterRow(c))
            }
        }
        return list
    }

    private fun readTasks(db: SupportSQLiteDatabase): List<ExportTask> {
        val list = mutableListOf<ExportTask>()
        db.query(TASKS_SQL).use { c ->
            while (c.moveToNext()) {
                list.add(readCurrentTaskRow(c))
            }
        }
        return list
    }

    private fun readBacklogs(db: SupportSQLiteDatabase): List<ExportBacklog> {
        val list = mutableListOf<ExportBacklog>()
        db.query(BACKLOGS_SQL).use { c ->
            while (c.moveToNext()) {
                list.add(readCurrentBacklogRow(c))
            }
        }
        return list
    }

    private fun readStudyLogs(db: SupportSQLiteDatabase): List<ExportStudyLog> {
        val list = mutableListOf<ExportStudyLog>()
        db.query(STUDY_LOGS_SQL).use { c ->
            while (c.moveToNext()) {
                list.add(readCurrentStudyLogRow(c))
            }
        }
        return list
    }

    private fun readChatMessages(db: SupportSQLiteDatabase): List<ExportChatMessage> {
        val list = mutableListOf<ExportChatMessage>()
        db.query(CHAT_MESSAGES_SQL).use { c ->
            while (c.moveToNext()) {
                list.add(readCurrentChatMessageRow(c))
            }
        }
        return list
    }

    private fun readCurrentUserProfileRow(c: Cursor): ExportUserProfile = ExportUserProfile(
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

    private fun readCurrentSubjectRow(c: Cursor): ExportSubject = ExportSubject(
        id = c.getString(0),
        name = c.getString(1),
        colorHex = c.getString(2),
        iconName = c.getString(3),
        totalChapters = c.getInt(4),
        completedChapters = c.getInt(5),
        priorityScore = c.getInt(6)
    )

    private fun readCurrentChapterRow(c: Cursor): ExportChapter = ExportChapter(
        id = c.getString(0),
        subjectId = c.getString(1),
        name = c.getString(2),
        classLevel = c.getString(3),
        weightageInTargetExam = c.getString(4),
        status = c.getString(5),
        confidenceLevel = c.getInt(6),
        keyFormulaSummary = c.getString(7)
    )

    private fun readCurrentTaskRow(c: Cursor): ExportTask = ExportTask(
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

    private fun readCurrentBacklogRow(c: Cursor): ExportBacklog = ExportBacklog(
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

    private fun readCurrentStudyLogRow(c: Cursor): ExportStudyLog = ExportStudyLog(
        id = c.getLong(0),
        taskId = if (c.isNull(1)) null else c.getLong(1),
        subjectId = c.getString(2),
        sessionMinutes = c.getInt(3),
        sessionDate = c.getString(4),
        timestamp = c.getLong(5)
    )

    private fun readCurrentChatMessageRow(c: Cursor): ExportChatMessage = ExportChatMessage(
        id = c.getLong(0),
        role = c.getString(1),
        content = c.getString(2),
        timestamp = c.getLong(3)
    )

    private fun rethrowIfFatalJvmError(t: Throwable) {
        if (t is VirtualMachineError || t is ThreadDeath || t is LinkageError) {
            throw t
        }
    }

    companion object {
        private const val EXPORT_TEMP_PREFIX = "smartstudy_export_"
        private const val EXPORT_TEMP_SUFFIX = ".json"
        private const val DEFAULT_COPY_BUFFER_SIZE = 8 * 1024
        private val FILE_TIMESTAMP_FORMATTER = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

        private val USER_PROFILES_SQL = """
            SELECT id, displayName, grade, stream, targetExams, targetYear,
                   schoolOrCoaching, dailyTargetHours, productiveTimeSlots,
                   breakPreferenceMinutes, streakCurrent, streakLongest,
                   lastActiveDate, onboardingCompleted
            FROM user_profile
            ORDER BY id ASC
        """.trimIndent()

        private val SUBJECTS_SQL = """
            SELECT id, name, colorHex, iconName, totalChapters, completedChapters, priorityScore
            FROM subjects
            ORDER BY id ASC
        """.trimIndent()

        private val CHAPTERS_SQL = """
            SELECT id, subjectId, name, classLevel, weightageInTargetExam, status,
                   confidenceLevel, keyFormulaSummary
            FROM chapters
            ORDER BY id ASC
        """.trimIndent()

        private val TASKS_SQL = """
            SELECT id, subjectId, chapterId, title, description, taskType, priority,
                   status, scheduledDate, scheduledStartTime, estimatedMinutes,
                   actualMinutesSpent, isBacklog, backlogReferenceId, createdAt, completedAt
            FROM tasks
            ORDER BY id ASC
        """.trimIndent()

        private val BACKLOGS_SQL = """
            SELECT id, subjectId, chapterName, topicTitle, urgency, difficulty,
                   estimatedHoursToClear, recoveredHours, status, scheduledRecoveryDate,
                   createdReason, createdAt
            FROM backlogs
            ORDER BY id ASC
        """.trimIndent()

        private val STUDY_LOGS_SQL = """
            SELECT id, taskId, subjectId, sessionMinutes, sessionDate, timestamp
            FROM study_logs
            ORDER BY id ASC
        """.trimIndent()

        private val CHAT_MESSAGES_SQL = """
            SELECT id, role, content, timestamp
            FROM chat_messages
            ORDER BY id ASC
        """.trimIndent()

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

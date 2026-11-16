package com.example.data.export

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.squareup.moshi.JsonDataException
import com.squareup.moshi.JsonEncodingException
import com.squareup.moshi.JsonReader
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okio.BufferedSource
import okio.buffer
import okio.source
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.time.LocalDate
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Stage 1 SAF staging, SHA-256 integrity verification, and strict streaming JSON validator
 * for SmartStudy AI format-v1 backups.
 *
 * Guarantees:
 * - Never writes to or deletes the source SAF document.
 * - Never accesses or modifies Room database tables.
 * - Never loads the entire JSON document or all entity records into memory.
 * - Cleans up incomplete staged cache files on any error or cancellation.
 */
class StudyDataImporter internal constructor(
    private val cacheDir: File?,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val inputStreamWrapper: ((InputStream) -> InputStream)? = null
) {

    constructor(context: Context) : this(
        cacheDir = context.applicationContext.cacheDir,
        ioDispatcher = Dispatchers.IO
    )

    constructor(cacheDir: File?) : this(
        cacheDir = cacheDir,
        ioDispatcher = Dispatchers.IO
    )

    /**
     * Copies [sourceUri] (`content://`) into a unique file under `<cacheDir>/imports/` while enforcing
     * the 25 MiB limit and computing SHA-256, then validates the staged file in streaming mode.
     */
    suspend fun stageAndValidate(
        contentResolver: ContentResolver,
        sourceUri: Uri,
        isCancelled: (() -> Boolean)? = null
    ): StudyImportStageResult = withContext(ioDispatcher) {
        if (sourceUri.scheme != ContentResolver.SCHEME_CONTENT) {
            return@withContext StudyImportStageResult.Failure(
                reason = StudyImportFailureReason.SAF_READ_OR_PERMISSION_ERROR,
                message = "Unsupported backup source URI scheme: ${sourceUri.scheme ?: "none"}. Please select a document using the system file picker."
            )
        }

        val importsDir = resolveImportsCacheDir()
            ?: return@withContext StudyImportStageResult.Failure(
                reason = StudyImportFailureReason.SAF_READ_OR_PERMISSION_ERROR,
                message = "Private import cache directory is unavailable."
            )

        val probe = when (val probeResult = probeSafSource(contentResolver, sourceUri)) {
            is SafSourceProbeResult.Ok -> probeResult.probe
            is SafSourceProbeResult.Error -> {
                return@withContext StudyImportStageResult.Failure(
                    reason = probeResult.reason,
                    message = probeResult.message,
                    sourceFileName = probeResult.displayName
                )
            }
        }

        val stagedFile = try {
            File(importsDir, "staged_${UUID.randomUUID()}.json").also {
                if (!it.createNewFile()) {
                    throw IOException("Unable to allocate unique staging file.")
                }
            }
        } catch (e: IOException) {
            return@withContext StudyImportStageResult.Failure(
                reason = StudyImportFailureReason.SAF_READ_OR_PERMISSION_ERROR,
                message = "Could not create private staging file: ${e.message ?: "I/O error"}",
                sourceFileName = probe.displayName
            )
        }

        var keepStagedFile = false
        try {
            if (isCancelled?.invoke() == true) {
                return@withContext StudyImportStageResult.Cancelled
            }
            currentCoroutineContext().ensureActive()

            val copyResult = copySafStreamBounded(
                contentResolver = contentResolver,
                sourceUri = sourceUri,
                stagedFile = stagedFile,
                sourceFileName = probe.displayName,
                isCancelled = isCancelled
            )

            val (byteCount, sha256Hex) = when (copyResult) {
                is StreamCopyOutcome.Success -> copyResult.byteCount to copyResult.sha256Hex
                is StreamCopyOutcome.Cancelled -> return@withContext StudyImportStageResult.Cancelled
                is StreamCopyOutcome.Failure -> {
                    return@withContext StudyImportStageResult.Failure(
                        reason = copyResult.reason,
                        message = copyResult.message,
                        sourceFileName = probe.displayName
                    )
                }
            }

            if (isCancelled?.invoke() == true) {
                return@withContext StudyImportStageResult.Cancelled
            }
            currentCoroutineContext().ensureActive()

            val validated = validateStagedJsonFile(
                stagedFile = stagedFile,
                isCancelled = isCancelled
            )

            val preview = StagedBackupPreview(
                stagedFile = stagedFile,
                sourceFileName = probe.displayName,
                byteCount = byteCount,
                sha256Hex = sha256Hex,
                formatVersion = validated.formatVersion,
                formatId = validated.formatId,
                exportedAt = validated.exportedAt,
                exportedAtEpochMillis = validated.exportedAtEpochMillis,
                roomSchemaVersion = validated.roomSchemaVersion,
                recordCounts = validated.recordCounts,
                profileSummary = validated.profileSummary
            )
            keepStagedFile = true
            StudyImportStageResult.PreviewReady(preview)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: ImportCancelledException) {
            StudyImportStageResult.Cancelled
        } catch (e: ImportValidationException) {
            StudyImportStageResult.Failure(
                reason = e.reason,
                message = e.message,
                sourceFileName = probe.displayName
            )
        } catch (e: JsonEncodingException) {
            StudyImportStageResult.Failure(
                reason = StudyImportFailureReason.MALFORMED_JSON,
                message = "Backup file contains malformed JSON syntax: ${e.message ?: "encoding error"}",
                sourceFileName = probe.displayName
            )
        } catch (e: JsonDataException) {
            StudyImportStageResult.Failure(
                reason = StudyImportFailureReason.MALFORMED_JSON,
                message = "Backup file JSON structure is invalid: ${e.message ?: "data error"}",
                sourceFileName = probe.displayName
            )
        } catch (_: EOFException) {
            StudyImportStageResult.Failure(
                reason = StudyImportFailureReason.MALFORMED_JSON,
                message = "Backup file ended unexpectedly while reading JSON.",
                sourceFileName = probe.displayName
            )
        } catch (e: IOException) {
            StudyImportStageResult.Failure(
                reason = StudyImportFailureReason.MALFORMED_JSON,
                message = "Failed while reading staged backup JSON: ${e.message ?: "I/O error"}",
                sourceFileName = probe.displayName
            )
        } finally {
            if (!keepStagedFile) {
                deleteQuietly(stagedFile)
            }
        }
    }

    /**
     * Re-reads [preview.stagedFile] from disk, re-computes its SHA-256 digest and byte count,
     * and rejects any modification or missing file without trusting original SAF metadata.
     */
    suspend fun verifyStagedBackupIntegrity(
        preview: StagedBackupPreview
    ): StagedFileIntegrityResult = withContext(ioDispatcher) {
        val importsDir = resolveImportsCacheDir()
            ?: return@withContext StagedFileIntegrityResult.Failure(
                reason = StudyImportFailureReason.SHA256_MISMATCH,
                message = "Import cache directory is unavailable."
            )

        val file = preview.stagedFile
        val isUnderImportsDir = try {
            val canonicalParent = importsDir.canonicalFile.toPath()
            val canonicalTarget = file.canonicalFile.toPath()
            canonicalTarget.startsWith(canonicalParent) && canonicalTarget != canonicalParent
        } catch (_: IOException) {
            false
        }
        if (!isUnderImportsDir || !file.exists() || !file.isFile) {
            return@withContext StagedFileIntegrityResult.Failure(
                reason = StudyImportFailureReason.SHA256_MISMATCH,
                message = "Staged backup file is missing or outside the private import cache."
            )
        }

        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(IO_BUFFER_SIZE)
            var totalBytes = 0L
            file.inputStream().use { input ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    totalBytes += read
                    if (totalBytes > MAX_BACKUP_BYTES) {
                        return@withContext StagedFileIntegrityResult.Failure(
                            reason = StudyImportFailureReason.FILE_TOO_LARGE,
                            message = "Staged backup exceeds maximum allowed size of 25 MiB."
                        )
                    }
                    digest.update(buffer, 0, read)
                }
            }

            val actualShaHex = digest.digest().toLowerHex()
            val expectedBytes = preview.sha256Hex.lowercase().toByteArray(Charsets.US_ASCII)
            val actualBytes = actualShaHex.toByteArray(Charsets.US_ASCII)
            val digestMatches = MessageDigest.isEqual(expectedBytes, actualBytes)

            if (!digestMatches || totalBytes != preview.byteCount) {
                StagedFileIntegrityResult.Failure(
                    reason = StudyImportFailureReason.SHA256_MISMATCH,
                    message = "Staged backup integrity verification failed (SHA-256 or byte size mismatch)."
                )
            } else {
                StagedFileIntegrityResult.Verified(
                    sha256Hex = actualShaHex,
                    byteCount = totalBytes
                )
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: IOException) {
            StagedFileIntegrityResult.Failure(
                reason = StudyImportFailureReason.SHA256_MISMATCH,
                message = "Unable to re-read staged backup file for integrity check: ${e.message ?: "I/O error"}"
            )
        }
    }

    fun cleanupStagedFile(file: File?) {
        deleteQuietly(file)
    }

    private fun resolveImportsCacheDir(): File? {
        val root = cacheDir ?: return null
        val importsDir = File(root, IMPORTS_CACHE_DIR_NAME)
        if (!importsDir.exists() && !importsDir.mkdirs()) {
            return null
        }
        return if (importsDir.isDirectory) importsDir else null
    }

    private fun probeSafSource(
        contentResolver: ContentResolver,
        sourceUri: Uri
    ): SafSourceProbeResult {
        var displayName: String? = null
        var reportedSize: Long? = null
        var flags: Int? = null

        val projection = arrayOf(
            OpenableColumns.DISPLAY_NAME,
            OpenableColumns.SIZE,
            DocumentsContract.Document.COLUMN_FLAGS
        )

        try {
            val cursor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                contentResolver.query(sourceUri, projection, Bundle.EMPTY, null)
            } else {
                contentResolver.query(sourceUri, projection, null, null, null)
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
                        flags = c.getInt(flagsIdx)
                    }
                }
            }
        } catch (se: SecurityException) {
            return SafSourceProbeResult.Error(
                reason = StudyImportFailureReason.SAF_READ_OR_PERMISSION_ERROR,
                message = "Permission denied while inspecting backup document: ${se.message ?: "missing read permission"}",
                displayName = displayName
            )
        } catch (_: UnsupportedOperationException) {
            // Provider does not support projection query; openInputStream verifies readability.
        } catch (_: IllegalArgumentException) {
            // Provider rejected projection columns; openInputStream verifies readability.
        }

        if (flags != null && (flags and DocumentsContract.Document.FLAG_VIRTUAL_DOCUMENT) != 0) {
            return SafSourceProbeResult.Error(
                reason = StudyImportFailureReason.VIRTUAL_OR_UNREADABLE_SOURCE,
                message = "Virtual documents cannot be imported directly. Export or download a standard JSON file first.",
                displayName = displayName
            )
        }

        if (reportedSize != null && reportedSize > MAX_BACKUP_BYTES) {
            return SafSourceProbeResult.Error(
                reason = StudyImportFailureReason.FILE_TOO_LARGE,
                message = "Backup file is too large ($reportedSize bytes). Maximum supported size is 25 MiB.",
                displayName = displayName
            )
        }

        return SafSourceProbeResult.Ok(
            SafSourceProbe(displayName = displayName, reportedSize = reportedSize)
        )
    }

    private suspend fun copySafStreamBounded(
        contentResolver: ContentResolver,
        sourceUri: Uri,
        stagedFile: File,
        sourceFileName: String?,
        isCancelled: (() -> Boolean)?
    ): StreamCopyOutcome {
        val rawInput = try {
            contentResolver.openInputStream(sourceUri)
        } catch (se: SecurityException) {
            return StreamCopyOutcome.Failure(
                reason = StudyImportFailureReason.SAF_READ_OR_PERMISSION_ERROR,
                message = "Permission denied reading backup document: ${se.message ?: "security exception"}"
            )
        } catch (e: IOException) {
            return StreamCopyOutcome.Failure(
                reason = StudyImportFailureReason.SAF_READ_OR_PERMISSION_ERROR,
                message = "Unable to open backup document stream: ${e.message ?: "I/O error"}"
            )
        } catch (e: RuntimeException) {
            return StreamCopyOutcome.Failure(
                reason = StudyImportFailureReason.SAF_READ_OR_PERMISSION_ERROR,
                message = "Provider error opening backup document: ${e.message ?: "provider failure"}"
            )
        } ?: return StreamCopyOutcome.Failure(
            reason = StudyImportFailureReason.SAF_READ_OR_PERMISSION_ERROR,
            message = "Content provider returned an empty stream handle for ${sourceFileName ?: "selected file"}."
        )

        val input = inputStreamWrapper?.invoke(rawInput) ?: rawInput
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(IO_BUFFER_SIZE)
        var totalBytes = 0L

        try {
            input.use { stream ->
                stagedFile.outputStream().use { out ->
                    while (true) {
                        if (isCancelled?.invoke() == true) {
                            return StreamCopyOutcome.Cancelled
                        }
                        currentCoroutineContext().ensureActive()
                        val read = stream.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue

                        totalBytes += read
                        if (totalBytes > MAX_BACKUP_BYTES) {
                            return StreamCopyOutcome.Failure(
                                reason = StudyImportFailureReason.FILE_TOO_LARGE,
                                message = "Backup file exceeds the 25 MiB limit ($MAX_BACKUP_BYTES bytes)."
                            )
                        }

                        digest.update(buffer, 0, read)
                        out.write(buffer, 0, read)
                    }
                    out.flush()
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (se: SecurityException) {
            return StreamCopyOutcome.Failure(
                reason = StudyImportFailureReason.SAF_READ_OR_PERMISSION_ERROR,
                message = "Permission lost while reading backup document: ${se.message ?: "security exception"}"
            )
        } catch (e: IOException) {
            return StreamCopyOutcome.Failure(
                reason = StudyImportFailureReason.SAF_READ_OR_PERMISSION_ERROR,
                message = "Error reading backup document stream: ${e.message ?: "I/O error"}"
            )
        } catch (e: RuntimeException) {
            return StreamCopyOutcome.Failure(
                reason = StudyImportFailureReason.SAF_READ_OR_PERMISSION_ERROR,
                message = "Provider error reading backup document stream: ${e.message ?: "provider failure"}"
            )
        }

        if (totalBytes == 0L) {
            return StreamCopyOutcome.Failure(
                reason = StudyImportFailureReason.EMPTY_FILE,
                message = "Selected backup file is empty (0 bytes)."
            )
        }

        return StreamCopyOutcome.Success(
            byteCount = totalBytes,
            sha256Hex = digest.digest().toLowerHex()
        )
    }

    private suspend fun validateStagedJsonFile(
        stagedFile: File,
        isCancelled: (() -> Boolean)?
    ): ValidatedBackupMetadata {
        stagedFile.inputStream().source().buffer().use { bufferedSource ->
            val reader = JsonReader.of(bufferedSource).apply {
                isLenient = false
                setFailOnUnknown(false)
            }
            reader.use {
                return parseAndValidateDocument(reader, isCancelled)
            }
        }
    }

    private suspend fun parseAndValidateDocument(
        reader: JsonReader,
        isCancelled: (() -> Boolean)?
    ): ValidatedBackupMetadata {
        checkCancelled(isCancelled)
        if (reader.peek() != JsonReader.Token.BEGIN_OBJECT) {
            throw ImportValidationException(
                StudyImportFailureReason.MALFORMED_JSON,
                "Backup root must be a JSON object."
            )
        }

        val seenTopKeys = HashSet<String>(StudyDataExportDocument.ALLOWED_TOP_LEVEL_KEYS.size)
        var formatVersion: Int? = null
        var formatId: String? = null
        var exportedAt: String? = null
        var exportedAtEpochMillis: Long? = null
        var roomSchemaVersion: Int? = null
        var declaredCounts: ExportRecordCounts? = null
        var dataSummary: ParsedDataValidationSummary? = null

        reader.beginObject()
        while (reader.hasNext()) {
            checkCancelled(isCancelled)
            val key = reader.nextName()
            if (!seenTopKeys.add(key)) {
                throw ImportValidationException(
                    StudyImportFailureReason.DUPLICATE_JSON_KEY,
                    "Duplicate top-level JSON key '$key'."
                )
            }
            when (key) {
                "formatVersion" -> {
                    val v = readStrictInt(reader, "formatVersion")
                    if (v != StudyDataExportDocument.CURRENT_FORMAT_VERSION) {
                        throw ImportValidationException(
                            StudyImportFailureReason.UNSUPPORTED_FORMAT_VERSION,
                            "Unsupported backup formatVersion $v (expected ${StudyDataExportDocument.CURRENT_FORMAT_VERSION})."
                        )
                    }
                    formatVersion = v
                }

                "formatId" -> {
                    val id = readBoundedString(reader, MAX_TINY_STRING_CHARS, "formatId", allowBlank = false)
                    if (id != StudyDataExportDocument.FORMAT_ID) {
                        throw ImportValidationException(
                            StudyImportFailureReason.INVALID_FORMAT,
                            "Unrecognized backup formatId '$id'."
                        )
                    }
                    formatId = id
                }

                "exportedAt" -> {
                    val ts = readBoundedString(reader, MAX_TINY_STRING_CHARS, "exportedAt", allowBlank = false)
                    if (!isValidIsoTimestamp(ts)) {
                        throw ImportValidationException(
                            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                            "Invalid ISO-8601 exportedAt timestamp '$ts'."
                        )
                    }
                    exportedAt = ts
                }

                "exportedAtEpochMillis" -> {
                    val millis = readStrictLong(reader, "exportedAtEpochMillis")
                    if (millis < 0L) {
                        throw ImportValidationException(
                            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                            "exportedAtEpochMillis must be non-negative."
                        )
                    }
                    exportedAtEpochMillis = millis
                }

                "roomSchemaVersion" -> {
                    val schemaVersion = readStrictInt(reader, "roomSchemaVersion")
                    if (schemaVersion !in MIN_SUPPORTED_ROOM_SCHEMA_VERSION..MAX_SUPPORTED_ROOM_SCHEMA_VERSION) {
                        throw ImportValidationException(
                            StudyImportFailureReason.UNSUPPORTED_ROOM_SCHEMA_VERSION,
                            "Unsupported roomSchemaVersion $schemaVersion (supported: $MIN_SUPPORTED_ROOM_SCHEMA_VERSION..$MAX_SUPPORTED_ROOM_SCHEMA_VERSION)."
                        )
                    }
                    roomSchemaVersion = schemaVersion
                }

                "recordCounts" -> {
                    declaredCounts = parseRecordCounts(reader, isCancelled)
                }

                "data" -> {
                    dataSummary = parseAndValidateDataObject(reader, isCancelled)
                }

                else -> {
                    throw ImportValidationException(
                        StudyImportFailureReason.UNKNOWN_FIELD,
                        "Unknown top-level field '$key'."
                    )
                }
            }
        }
        reader.endObject()

        val missingTopKeys = StudyDataExportDocument.ALLOWED_TOP_LEVEL_KEYS - seenTopKeys
        if (missingTopKeys.isNotEmpty()) {
            throw ImportValidationException(
                StudyImportFailureReason.MISSING_REQUIRED_FIELD_OR_ARRAY,
                "Missing required top-level field(s): ${missingTopKeys.sorted().joinToString(", ")}."
            )
        }

        val trailingToken = try {
            reader.peek()
        } catch (e: JsonEncodingException) {
            throw ImportValidationException(
                StudyImportFailureReason.TRAILING_JSON_CONTENT,
                "Unexpected trailing content after root JSON object: ${e.message ?: "trailing syntax"}"
            )
        } catch (e: IOException) {
            throw ImportValidationException(
                StudyImportFailureReason.TRAILING_JSON_CONTENT,
                "Unexpected trailing content after root JSON object: ${e.message ?: "trailing bytes"}"
            )
        }
        if (trailingToken != JsonReader.Token.END_DOCUMENT) {
            throw ImportValidationException(
                StudyImportFailureReason.TRAILING_JSON_CONTENT,
                "Unexpected trailing JSON token '$trailingToken' after root object."
            )
        }

        val counts = declaredCounts!!
        val summary = dataSummary!!
        if (counts != summary.actualCounts) {
            throw ImportValidationException(
                StudyImportFailureReason.RECORD_COUNT_MISMATCH,
                "recordCounts mismatch: declared ${counts.totalRecords} records, found ${summary.actualCounts.totalRecords}."
            )
        }

        return ValidatedBackupMetadata(
            formatVersion = formatVersion!!,
            formatId = formatId!!,
            exportedAt = exportedAt!!,
            exportedAtEpochMillis = exportedAtEpochMillis!!,
            roomSchemaVersion = roomSchemaVersion!!,
            recordCounts = counts,
            profileSummary = summary.profileSummary
        )
    }

    private suspend fun parseRecordCounts(
        reader: JsonReader,
        isCancelled: (() -> Boolean)?
    ): ExportRecordCounts {
        expectToken(reader, JsonReader.Token.BEGIN_OBJECT, "recordCounts")
        val seen = HashSet<String>(RECORD_COUNT_KEYS.size)
        var userProfiles: Int? = null
        var subjects: Int? = null
        var chapters: Int? = null
        var tasks: Int? = null
        var backlogs: Int? = null
        var studyLogs: Int? = null
        var chatMessages: Int? = null

        reader.beginObject()
        while (reader.hasNext()) {
            checkCancelled(isCancelled)
            val key = reader.nextName()
            if (!seen.add(key)) {
                throw ImportValidationException(
                    StudyImportFailureReason.DUPLICATE_JSON_KEY,
                    "Duplicate JSON key 'recordCounts.$key'."
                )
            }
            when (key) {
                "userProfiles" -> userProfiles = readNonNegativeInt(reader, "recordCounts.userProfiles")
                "subjects" -> subjects = readNonNegativeInt(reader, "recordCounts.subjects")
                "chapters" -> chapters = readNonNegativeInt(reader, "recordCounts.chapters")
                "tasks" -> tasks = readNonNegativeInt(reader, "recordCounts.tasks")
                "backlogs" -> backlogs = readNonNegativeInt(reader, "recordCounts.backlogs")
                "studyLogs" -> studyLogs = readNonNegativeInt(reader, "recordCounts.studyLogs")
                "chatMessages" -> chatMessages = readNonNegativeInt(reader, "recordCounts.chatMessages")
                else -> throw ImportValidationException(
                    StudyImportFailureReason.UNKNOWN_FIELD,
                    "Unknown field 'recordCounts.$key'."
                )
            }
        }
        reader.endObject()

        val missing = RECORD_COUNT_KEYS - seen
        if (missing.isNotEmpty()) {
            throw ImportValidationException(
                StudyImportFailureReason.MISSING_REQUIRED_FIELD_OR_ARRAY,
                "Missing required field(s) in recordCounts: ${missing.sorted().joinToString(", ")}."
            )
        }

        val totalDeclared = userProfiles!!.toLong() +
            subjects!!.toLong() +
            chapters!!.toLong() +
            tasks!!.toLong() +
            backlogs!!.toLong() +
            studyLogs!!.toLong() +
            chatMessages!!.toLong()

        if (totalDeclared > MAX_TOTAL_RECORDS) {
            throw ImportValidationException(
                StudyImportFailureReason.TOO_MANY_RECORDS,
                "Backup declares $totalDeclared records, exceeding the maximum of $MAX_TOTAL_RECORDS."
            )
        }

        return ExportRecordCounts(
            userProfiles = userProfiles,
            subjects = subjects,
            chapters = chapters,
            tasks = tasks,
            backlogs = backlogs,
            studyLogs = studyLogs,
            chatMessages = chatMessages
        )
    }

    private suspend fun parseAndValidateDataObject(
        reader: JsonReader,
        isCancelled: (() -> Boolean)?
    ): ParsedDataValidationSummary {
        expectToken(reader, JsonReader.Token.BEGIN_OBJECT, "data")

        val seenDataKeys = HashSet<String>(StudyDataExportDocument.ALLOWED_DATA_KEYS.size)
        var totalParsedRecords = 0

        var profileCount = 0
        var profileSummary: ImportProfileSummary? = null

        val subjectsById = HashMap<String, SubjectCheckCounters>()
        val chapterSubjectById = HashMap<String, String>()
        val taskIds = HashSet<Long>()
        val backlogIds = HashSet<String>()
        val studyLogIds = HashSet<Long>()
        val chatMessageIds = HashSet<Long>()

        val pendingChapterRefs = ArrayList<PendingChapterRef>()
        val pendingTaskRefs = ArrayList<PendingTaskRef>()
        val pendingBacklogSubjects = ArrayList<Pair<String, String>>()
        val pendingStudyLogRefs = ArrayList<PendingStudyLogRef>()

        var subjectsCount = 0
        var chaptersCount = 0
        var tasksCount = 0
        var backlogsCount = 0
        var studyLogsCount = 0
        var chatMessagesCount = 0

        fun incrementTotalOrThrow() {
            totalParsedRecords++
            if (totalParsedRecords > MAX_TOTAL_RECORDS) {
                throw ImportValidationException(
                    StudyImportFailureReason.TOO_MANY_RECORDS,
                    "Backup exceeds the maximum combined limit of $MAX_TOTAL_RECORDS records."
                )
            }
        }

        reader.beginObject()
        while (reader.hasNext()) {
            checkCancelled(isCancelled)
            val arrayKey = reader.nextName()
            if (!seenDataKeys.add(arrayKey)) {
                throw ImportValidationException(
                    StudyImportFailureReason.DUPLICATE_JSON_KEY,
                    "Duplicate data array key 'data.$arrayKey'."
                )
            }

            when (arrayKey) {
                "userProfiles" -> {
                    expectToken(reader, JsonReader.Token.BEGIN_ARRAY, "data.userProfiles")
                    reader.beginArray()
                    while (reader.hasNext()) {
                        checkCancelled(isCancelled)
                        incrementTotalOrThrow()
                        profileCount++
                        if (profileCount > 1) {
                            throw ImportValidationException(
                                StudyImportFailureReason.INVALID_OR_DUPLICATE_ID,
                                "Backup must contain exactly one userProfile record with id = 1."
                            )
                        }
                        profileSummary = parseAndValidateUserProfile(reader, isCancelled)
                    }
                    reader.endArray()
                }

                "subjects" -> {
                    expectToken(reader, JsonReader.Token.BEGIN_ARRAY, "data.subjects")
                    reader.beginArray()
                    while (reader.hasNext()) {
                        checkCancelled(isCancelled)
                        incrementTotalOrThrow()
                        val parsed = parseAndValidateSubject(reader, isCancelled)
                        if (subjectsById.put(
                                parsed.id,
                                SubjectCheckCounters(
                                    declaredTotalChapters = parsed.declaredTotalChapters,
                                    declaredCompletedChapters = parsed.declaredCompletedChapters
                                )
                            ) != null
                        ) {
                            throw ImportValidationException(
                                StudyImportFailureReason.INVALID_OR_DUPLICATE_ID,
                                "Duplicate subject id '${parsed.id}'."
                            )
                        }
                        subjectsCount++
                    }
                    reader.endArray()
                }

                "chapters" -> {
                    expectToken(reader, JsonReader.Token.BEGIN_ARRAY, "data.chapters")
                    reader.beginArray()
                    while (reader.hasNext()) {
                        checkCancelled(isCancelled)
                        incrementTotalOrThrow()
                        val parsed = parseAndValidateChapter(reader, isCancelled)
                        if (chapterSubjectById.put(parsed.id, parsed.subjectId) != null) {
                            throw ImportValidationException(
                                StudyImportFailureReason.INVALID_OR_DUPLICATE_ID,
                                "Duplicate chapter id '${parsed.id}'."
                            )
                        }
                        pendingChapterRefs.add(parsed)
                        chaptersCount++
                    }
                    reader.endArray()
                }

                "tasks" -> {
                    expectToken(reader, JsonReader.Token.BEGIN_ARRAY, "data.tasks")
                    reader.beginArray()
                    while (reader.hasNext()) {
                        checkCancelled(isCancelled)
                        incrementTotalOrThrow()
                        val refs = parseAndValidateTask(reader, isCancelled)
                        if (!taskIds.add(refs.id)) {
                            throw ImportValidationException(
                                StudyImportFailureReason.INVALID_OR_DUPLICATE_ID,
                                "Duplicate task id '${refs.id}'."
                            )
                        }
                        pendingTaskRefs.add(refs)
                        tasksCount++
                    }
                    reader.endArray()
                }

                "backlogs" -> {
                    expectToken(reader, JsonReader.Token.BEGIN_ARRAY, "data.backlogs")
                    reader.beginArray()
                    while (reader.hasNext()) {
                        checkCancelled(isCancelled)
                        incrementTotalOrThrow()
                        val parsed = parseAndValidateBacklog(reader, isCancelled)
                        if (!backlogIds.add(parsed.first)) {
                            throw ImportValidationException(
                                StudyImportFailureReason.INVALID_OR_DUPLICATE_ID,
                                "Duplicate backlog id '${parsed.first}'."
                            )
                        }
                        pendingBacklogSubjects.add(parsed)
                        backlogsCount++
                    }
                    reader.endArray()
                }

                "studyLogs" -> {
                    expectToken(reader, JsonReader.Token.BEGIN_ARRAY, "data.studyLogs")
                    reader.beginArray()
                    while (reader.hasNext()) {
                        checkCancelled(isCancelled)
                        incrementTotalOrThrow()
                        val refs = parseAndValidateStudyLog(reader, isCancelled)
                        if (!studyLogIds.add(refs.id)) {
                            throw ImportValidationException(
                                StudyImportFailureReason.INVALID_OR_DUPLICATE_ID,
                                "Duplicate study log id '${refs.id}'."
                            )
                        }
                        pendingStudyLogRefs.add(refs)
                        studyLogsCount++
                    }
                    reader.endArray()
                }

                "chatMessages" -> {
                    expectToken(reader, JsonReader.Token.BEGIN_ARRAY, "data.chatMessages")
                    reader.beginArray()
                    while (reader.hasNext()) {
                        checkCancelled(isCancelled)
                        incrementTotalOrThrow()
                        val id = parseAndValidateChatMessage(reader, isCancelled)
                        if (!chatMessageIds.add(id)) {
                            throw ImportValidationException(
                                StudyImportFailureReason.INVALID_OR_DUPLICATE_ID,
                                "Duplicate chat message id '$id'."
                            )
                        }
                        chatMessagesCount++
                    }
                    reader.endArray()
                }

                else -> {
                    throw ImportValidationException(
                        StudyImportFailureReason.UNKNOWN_FIELD,
                        "Unknown field 'data.$arrayKey'."
                    )
                }
            }
        }
        reader.endObject()

        val missingDataArrays = StudyDataExportDocument.ALLOWED_DATA_KEYS - seenDataKeys
        if (missingDataArrays.isNotEmpty()) {
            throw ImportValidationException(
                StudyImportFailureReason.MISSING_REQUIRED_FIELD_OR_ARRAY,
                "Missing required data array(s): ${missingDataArrays.sorted().joinToString(", ")}."
            )
        }

        if (profileCount != 1 || profileSummary == null) {
            throw ImportValidationException(
                StudyImportFailureReason.MISSING_REQUIRED_FIELD_OR_ARRAY,
                "Backup must contain exactly one userProfile record (found $profileCount)."
            )
        }

        // Cross-table FK & subject chapter count verification (key-order independent).
        for (chapter in pendingChapterRefs) {
            val counters = subjectsById[chapter.subjectId]
                ?: throw ImportValidationException(
                    StudyImportFailureReason.INVALID_FOREIGN_KEY,
                    "Chapter '${chapter.id}' references unknown subjectId '${chapter.subjectId}'."
                )
            counters.actualChapters++
            if (chapter.isMastered) {
                counters.actualCompletedChapters++
            }
        }

        for ((subjectId, counters) in subjectsById) {
            if (counters.declaredTotalChapters != counters.actualChapters ||
                counters.declaredCompletedChapters != counters.actualCompletedChapters
            ) {
                throw ImportValidationException(
                    StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                    "Subject '$subjectId' chapter counts (${counters.declaredCompletedChapters}/${counters.declaredTotalChapters}) do not match imported chapters (${counters.actualCompletedChapters}/${counters.actualChapters})."
                )
            }
        }

        for (task in pendingTaskRefs) {
            if (!subjectsById.containsKey(task.subjectId)) {
                throw ImportValidationException(
                    StudyImportFailureReason.INVALID_FOREIGN_KEY,
                    "Task ${task.id} references unknown subjectId '${task.subjectId}'."
                )
            }
            if (task.chapterId != null) {
                val chapterSubject = chapterSubjectById[task.chapterId]
                    ?: throw ImportValidationException(
                        StudyImportFailureReason.INVALID_FOREIGN_KEY,
                        "Task ${task.id} references unknown chapterId '${task.chapterId}'."
                    )
                if (chapterSubject != task.subjectId) {
                    throw ImportValidationException(
                        StudyImportFailureReason.INVALID_FOREIGN_KEY,
                        "Task ${task.id} belongs to subject '${task.subjectId}' but chapter '${task.chapterId}' belongs to '$chapterSubject'."
                    )
                }
            }
            if (task.backlogReferenceId != null && !backlogIds.contains(task.backlogReferenceId)) {
                throw ImportValidationException(
                    StudyImportFailureReason.INVALID_FOREIGN_KEY,
                    "Task ${task.id} references unknown backlogReferenceId '${task.backlogReferenceId}'."
                )
            }
        }

        for ((backlogId, subjectId) in pendingBacklogSubjects) {
            if (!subjectsById.containsKey(subjectId)) {
                throw ImportValidationException(
                    StudyImportFailureReason.INVALID_FOREIGN_KEY,
                    "Backlog '$backlogId' references unknown subjectId '$subjectId'."
                )
            }
        }

        for (log in pendingStudyLogRefs) {
            if (log.subjectId != GENERAL_SUBJECT_ID && !subjectsById.containsKey(log.subjectId)) {
                throw ImportValidationException(
                    StudyImportFailureReason.INVALID_FOREIGN_KEY,
                    "StudyLog ${log.id} references unknown subjectId '${log.subjectId}'."
                )
            }
            if (log.taskId != null && !taskIds.contains(log.taskId)) {
                throw ImportValidationException(
                    StudyImportFailureReason.INVALID_FOREIGN_KEY,
                    "StudyLog ${log.id} references unknown taskId '${log.taskId}'."
                )
            }
        }

        return ParsedDataValidationSummary(
            actualCounts = ExportRecordCounts(
                userProfiles = profileCount,
                subjects = subjectsCount,
                chapters = chaptersCount,
                tasks = tasksCount,
                backlogs = backlogsCount,
                studyLogs = studyLogsCount,
                chatMessages = chatMessagesCount
            ),
            profileSummary = profileSummary
        )
    }

    private suspend fun parseAndValidateUserProfile(
        reader: JsonReader,
        isCancelled: (() -> Boolean)?
    ): ImportProfileSummary {
        expectToken(reader, JsonReader.Token.BEGIN_OBJECT, "userProfiles[]")
        val seen = HashSet<String>(USER_PROFILE_KEYS.size)

        var id: Long? = null
        var displayName: String? = null
        var grade: String? = null
        var stream: String? = null
        var targetExams: String? = null
        var targetYear: Int? = null
        var schoolOrCoaching: String? = null
        var dailyTargetHours: Float? = null
        var productiveTimeSlots: String? = null
        var breakPreferenceMinutes: Int? = null
        var streakCurrent: Int? = null
        var streakLongest: Int? = null
        var lastActiveDate: String? = null
        var onboardingCompleted: Boolean? = null

        reader.beginObject()
        while (reader.hasNext()) {
            checkCancelled(isCancelled)
            val key = reader.nextName()
            if (!seen.add(key)) {
                throw ImportValidationException(
                    StudyImportFailureReason.DUPLICATE_JSON_KEY,
                    "Duplicate JSON key 'userProfiles[].$key'."
                )
            }
            when (key) {
                "id" -> {
                    val v = readStrictLong(reader, "userProfiles[].id")
                    if (v != EXPECTED_USER_PROFILE_ID) {
                        throw ImportValidationException(
                            StudyImportFailureReason.INVALID_OR_DUPLICATE_ID,
                            "UserProfile id must equal $EXPECTED_USER_PROFILE_ID (found $v)."
                        )
                    }
                    id = v
                }

                "displayName" -> {
                    displayName = readBoundedString(reader, MAX_DISPLAY_NAME_CHARS, "userProfiles[].displayName", allowBlank = false)
                }

                "grade" -> {
                    val v = readBoundedString(reader, MAX_TINY_STRING_CHARS, "userProfiles[].grade", allowBlank = false)
                    if (v !in ALLOWED_GRADES) {
                        throw ImportValidationException(
                            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                            "Invalid UserProfile grade '$v'."
                        )
                    }
                    grade = v
                }

                "stream" -> {
                    val v = readBoundedString(reader, MAX_TINY_STRING_CHARS, "userProfiles[].stream", allowBlank = false)
                    if (v !in ALLOWED_STREAMS) {
                        throw ImportValidationException(
                            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                            "Invalid UserProfile stream '$v'."
                        )
                    }
                    stream = v
                }

                "targetExams" -> {
                    val csv = readBoundedString(reader, MAX_CSV_CHARS, "userProfiles[].targetExams", allowBlank = false)
                    validateCsvTokens(
                        csv = csv,
                        allowedTokens = ALLOWED_TARGET_EXAMS,
                        allowEmpty = false,
                        fieldName = "userProfiles[].targetExams"
                    )
                    targetExams = csv
                }

                "targetYear" -> {
                    val year = readStrictInt(reader, "userProfiles[].targetYear")
                    if (year !in MIN_TARGET_YEAR..MAX_TARGET_YEAR) {
                        throw ImportValidationException(
                            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                            "UserProfile targetYear $year is outside supported range $MIN_TARGET_YEAR..$MAX_TARGET_YEAR."
                        )
                    }
                    targetYear = year
                }

                "schoolOrCoaching" -> {
                    schoolOrCoaching = readBoundedString(reader, MAX_CHAPTER_NAME_CHARS, "userProfiles[].schoolOrCoaching", allowBlank = true)
                }

                "dailyTargetHours" -> {
                    val hours = readStrictFiniteFloat(reader, "userProfiles[].dailyTargetHours")
                    if (hours < MIN_DAILY_TARGET_HOURS || hours > MAX_DAILY_TARGET_HOURS) {
                        throw ImportValidationException(
                            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                            "UserProfile dailyTargetHours $hours is outside allowed range $MIN_DAILY_TARGET_HOURS..$MAX_DAILY_TARGET_HOURS."
                        )
                    }
                    dailyTargetHours = hours
                }

                "productiveTimeSlots" -> {
                    val csv = readBoundedString(reader, MAX_CSV_CHARS, "userProfiles[].productiveTimeSlots", allowBlank = true)
                    validateCsvTokens(
                        csv = csv,
                        allowedTokens = ALLOWED_PRODUCTIVE_TIME_SLOTS,
                        allowEmpty = true,
                        fieldName = "userProfiles[].productiveTimeSlots"
                    )
                    productiveTimeSlots = csv
                }

                "breakPreferenceMinutes" -> {
                    val mins = readStrictInt(reader, "userProfiles[].breakPreferenceMinutes")
                    if (mins !in 0..MAX_BREAK_MINUTES) {
                        throw ImportValidationException(
                            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                            "UserProfile breakPreferenceMinutes $mins is outside 0..$MAX_BREAK_MINUTES."
                        )
                    }
                    breakPreferenceMinutes = mins
                }

                "streakCurrent" -> {
                    streakCurrent = readNonNegativeInt(reader, "userProfiles[].streakCurrent")
                }

                "streakLongest" -> {
                    streakLongest = readNonNegativeInt(reader, "userProfiles[].streakLongest")
                }

                "lastActiveDate" -> {
                    val dateStr = readBoundedString(reader, MAX_TINY_STRING_CHARS, "userProfiles[].lastActiveDate", allowBlank = true)
                    if (dateStr.isNotEmpty() && !isStrictLocalDate(dateStr)) {
                        throw ImportValidationException(
                            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                            "UserProfile lastActiveDate '$dateStr' must be empty or strict YYYY-MM-DD."
                        )
                    }
                    lastActiveDate = dateStr
                }

                "onboardingCompleted" -> {
                    onboardingCompleted = readStrictBoolean(reader, "userProfiles[].onboardingCompleted")
                }

                else -> {
                    throw ImportValidationException(
                        StudyImportFailureReason.UNKNOWN_FIELD,
                        "Unknown field 'userProfiles[].$key'."
                    )
                }
            }
        }
        reader.endObject()

        val missing = USER_PROFILE_KEYS - seen
        if (missing.isNotEmpty()) {
            throw ImportValidationException(
                StudyImportFailureReason.MISSING_REQUIRED_FIELD_OR_ARRAY,
                "Missing required field(s) in userProfiles[]: ${missing.sorted().joinToString(", ")}."
            )
        }

        if (streakLongest!! < streakCurrent!!) {
            throw ImportValidationException(
                StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                "UserProfile streakLongest ($streakLongest) cannot be less than streakCurrent ($streakCurrent)."
            )
        }

        // Validate referenced non-nulls were populated cleanly.
        id!!
        targetExams!!
        schoolOrCoaching!!
        dailyTargetHours!!
        productiveTimeSlots!!
        breakPreferenceMinutes!!
        lastActiveDate!!

        return ImportProfileSummary(
            displayName = displayName!!,
            grade = grade!!,
            stream = stream!!,
            targetYear = targetYear!!,
            onboardingCompleted = onboardingCompleted!!
        )
    }

    private suspend fun parseAndValidateSubject(
        reader: JsonReader,
        isCancelled: (() -> Boolean)?
    ): ParsedSubjectRef {
        expectToken(reader, JsonReader.Token.BEGIN_OBJECT, "subjects[]")
        val seen = HashSet<String>(SUBJECT_KEYS.size)

        var id: String? = null
        var name: String? = null
        var colorHex: String? = null
        var iconName: String? = null
        var totalChapters: Int? = null
        var completedChapters: Int? = null
        var priorityScore: Int? = null

        reader.beginObject()
        while (reader.hasNext()) {
            checkCancelled(isCancelled)
            val key = reader.nextName()
            if (!seen.add(key)) {
                throw ImportValidationException(
                    StudyImportFailureReason.DUPLICATE_JSON_KEY,
                    "Duplicate JSON key 'subjects[].$key'."
                )
            }
            when (key) {
                "id" -> {
                    val v = readBoundedString(reader, MAX_ID_STRING_CHARS, "subjects[].id", allowBlank = false)
                    if (v == GENERAL_SUBJECT_ID) {
                        throw ImportValidationException(
                            StudyImportFailureReason.INVALID_OR_DUPLICATE_ID,
                            "Subject id '$GENERAL_SUBJECT_ID' is reserved and cannot be used as a subject primary key."
                        )
                    }
                    id = v
                }

                "name" -> name = readBoundedString(reader, MAX_DISPLAY_NAME_CHARS, "subjects[].name", allowBlank = false)
                "colorHex" -> {
                    val hex = readBoundedString(reader, MAX_TINY_STRING_CHARS, "subjects[].colorHex", allowBlank = false)
                    if (!COLOR_HEX_REGEX.matches(hex)) {
                        throw ImportValidationException(
                            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                            "Invalid Subject colorHex '$hex'."
                        )
                    }
                    colorHex = hex
                }

                "iconName" -> iconName = readBoundedString(reader, MAX_TINY_STRING_CHARS, "subjects[].iconName", allowBlank = false)
                "totalChapters" -> totalChapters = readNonNegativeInt(reader, "subjects[].totalChapters")
                "completedChapters" -> completedChapters = readNonNegativeInt(reader, "subjects[].completedChapters")
                "priorityScore" -> {
                    val score = readStrictInt(reader, "subjects[].priorityScore")
                    if (score !in 1..5) {
                        throw ImportValidationException(
                            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                            "Subject priorityScore $score is outside 1..5."
                        )
                    }
                    priorityScore = score
                }

                else -> {
                    throw ImportValidationException(
                        StudyImportFailureReason.UNKNOWN_FIELD,
                        "Unknown field 'subjects[].$key'."
                    )
                }
            }
        }
        reader.endObject()

        val missing = SUBJECT_KEYS - seen
        if (missing.isNotEmpty()) {
            throw ImportValidationException(
                StudyImportFailureReason.MISSING_REQUIRED_FIELD_OR_ARRAY,
                "Missing required field(s) in subjects[]: ${missing.sorted().joinToString(", ")}."
            )
        }

        if (completedChapters!! > totalChapters!!) {
            throw ImportValidationException(
                StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                "Subject '$id' completedChapters ($completedChapters) exceeds totalChapters ($totalChapters)."
            )
        }

        name!!
        colorHex!!
        iconName!!
        priorityScore!!

        return ParsedSubjectRef(
            id = id!!,
            declaredTotalChapters = totalChapters,
            declaredCompletedChapters = completedChapters
        )
    }

    private suspend fun parseAndValidateChapter(
        reader: JsonReader,
        isCancelled: (() -> Boolean)?
    ): PendingChapterRef {
        expectToken(reader, JsonReader.Token.BEGIN_OBJECT, "chapters[]")
        val seen = HashSet<String>(CHAPTER_KEYS.size)

        var id: String? = null
        var subjectId: String? = null
        var name: String? = null
        var classLevel: String? = null
        var weightage: String? = null
        var status: String? = null
        var confidence: Int? = null
        var keyFormulaSummary: String? = null

        reader.beginObject()
        while (reader.hasNext()) {
            checkCancelled(isCancelled)
            val key = reader.nextName()
            if (!seen.add(key)) {
                throw ImportValidationException(
                    StudyImportFailureReason.DUPLICATE_JSON_KEY,
                    "Duplicate JSON key 'chapters[].$key'."
                )
            }
            when (key) {
                "id" -> id = readBoundedString(reader, MAX_STRING_PK_CHARS, "chapters[].id", allowBlank = false)
                "subjectId" -> subjectId = readBoundedString(reader, MAX_ID_STRING_CHARS, "chapters[].subjectId", allowBlank = false)
                "name" -> name = readBoundedString(reader, MAX_CHAPTER_NAME_CHARS, "chapters[].name", allowBlank = false)
                "classLevel" -> {
                    val v = readBoundedString(reader, MAX_TINY_STRING_CHARS, "chapters[].classLevel", allowBlank = false)
                    if (v !in ALLOWED_CLASS_LEVELS) {
                        throw ImportValidationException(
                            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                            "Invalid Chapter classLevel '$v'."
                        )
                    }
                    classLevel = v
                }

                "weightageInTargetExam" -> {
                    val v = readBoundedString(reader, MAX_TINY_STRING_CHARS, "chapters[].weightageInTargetExam", allowBlank = false)
                    if (v !in ALLOWED_CHAPTER_WEIGHTAGES) {
                        throw ImportValidationException(
                            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                            "Invalid Chapter weightageInTargetExam '$v'."
                        )
                    }
                    weightage = v
                }

                "status" -> {
                    val v = readBoundedString(reader, MAX_TINY_STRING_CHARS, "chapters[].status", allowBlank = false)
                    if (v !in ALLOWED_CHAPTER_STATUSES) {
                        throw ImportValidationException(
                            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                            "Invalid Chapter status '$v'."
                        )
                    }
                    status = v
                }

                "confidenceLevel" -> {
                    val v = readStrictInt(reader, "chapters[].confidenceLevel")
                    if (v !in 1..5) {
                        throw ImportValidationException(
                            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                            "Chapter confidenceLevel $v is outside 1..5."
                        )
                    }
                    confidence = v
                }

                "keyFormulaSummary" -> {
                    keyFormulaSummary = readBoundedString(reader, MAX_PROSE_CHARS, "chapters[].keyFormulaSummary", allowBlank = true)
                }

                else -> {
                    throw ImportValidationException(
                        StudyImportFailureReason.UNKNOWN_FIELD,
                        "Unknown field 'chapters[].$key'."
                    )
                }
            }
        }
        reader.endObject()

        val missing = CHAPTER_KEYS - seen
        if (missing.isNotEmpty()) {
            throw ImportValidationException(
                StudyImportFailureReason.MISSING_REQUIRED_FIELD_OR_ARRAY,
                "Missing required field(s) in chapters[]: ${missing.sorted().joinToString(", ")}."
            )
        }

        name!!
        classLevel!!
        weightage!!
        confidence!!
        keyFormulaSummary!!

        return PendingChapterRef(
            id = id!!,
            subjectId = subjectId!!,
            isMastered = status == CHAPTER_STATUS_MASTERED
        )
    }

    private suspend fun parseAndValidateTask(
        reader: JsonReader,
        isCancelled: (() -> Boolean)?
    ): PendingTaskRef {
        expectToken(reader, JsonReader.Token.BEGIN_OBJECT, "tasks[]")
        val seen = HashSet<String>(TASK_KEYS.size)

        var id: Long? = null
        var subjectId: String? = null
        var chapterId: String? = null
        var title: String? = null
        var description: String? = null
        var taskType: String? = null
        var priority: String? = null
        var status: String? = null
        var scheduledDate: String? = null
        var scheduledStartTime: String? = null
        var estimatedMinutes: Int? = null
        var actualMinutesSpent: Int? = null
        var isBacklog: Boolean? = null
        var backlogReferenceId: String? = null
        var createdAt: Long? = null
        var completedAt: Long? = null

        reader.beginObject()
        while (reader.hasNext()) {
            checkCancelled(isCancelled)
            val key = reader.nextName()
            if (!seen.add(key)) {
                throw ImportValidationException(
                    StudyImportFailureReason.DUPLICATE_JSON_KEY,
                    "Duplicate JSON key 'tasks[].$key'."
                )
            }
            when (key) {
                "id" -> id = readPositiveLongId(reader, "tasks[].id")
                "subjectId" -> subjectId = readBoundedString(reader, MAX_ID_STRING_CHARS, "tasks[].subjectId", allowBlank = false)
                "chapterId" -> chapterId = readNullableBoundedString(reader, MAX_STRING_PK_CHARS, "tasks[].chapterId")
                "title" -> title = readBoundedString(reader, MAX_TITLE_CHARS, "tasks[].title", allowBlank = false)
                "description" -> description = readBoundedString(reader, MAX_PROSE_CHARS, "tasks[].description", allowBlank = true)
                "taskType" -> {
                    val v = readBoundedString(reader, MAX_TINY_STRING_CHARS, "tasks[].taskType", allowBlank = false)
                    if (v !in ALLOWED_TASK_TYPES) {
                        throw ImportValidationException(
                            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                            "Invalid Task taskType '$v'."
                        )
                    }
                    taskType = v
                }

                "priority" -> {
                    val v = readBoundedString(reader, MAX_TINY_STRING_CHARS, "tasks[].priority", allowBlank = false)
                    if (v !in ALLOWED_TASK_PRIORITIES) {
                        throw ImportValidationException(
                            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                            "Invalid Task priority '$v'."
                        )
                    }
                    priority = v
                }

                "status" -> {
                    val v = readBoundedString(reader, MAX_TINY_STRING_CHARS, "tasks[].status", allowBlank = false)
                    if (v !in ALLOWED_TASK_STATUSES) {
                        throw ImportValidationException(
                            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                            "Invalid Task status '$v'."
                        )
                    }
                    status = v
                }

                "scheduledDate" -> {
                    val dateStr = readBoundedString(reader, MAX_TINY_STRING_CHARS, "tasks[].scheduledDate", allowBlank = false)
                    if (!isStrictLocalDate(dateStr)) {
                        throw ImportValidationException(
                            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                            "Invalid Task scheduledDate '$dateStr' (expected YYYY-MM-DD)."
                        )
                    }
                    scheduledDate = dateStr
                }

                "scheduledStartTime" -> {
                    val timeStr = readNullableBoundedString(reader, MAX_TINY_STRING_CHARS, "tasks[].scheduledStartTime")
                    if (timeStr != null && !isStrictTimeHhMm(timeStr)) {
                        throw ImportValidationException(
                            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                            "Invalid Task scheduledStartTime '$timeStr' (expected strict HH:mm)."
                        )
                    }
                    scheduledStartTime = timeStr
                }

                "estimatedMinutes" -> {
                    val mins = readStrictInt(reader, "tasks[].estimatedMinutes")
                    if (mins !in 1..MAX_TASK_ESTIMATED_MINUTES) {
                        throw ImportValidationException(
                            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                            "Task estimatedMinutes $mins is outside 1..$MAX_TASK_ESTIMATED_MINUTES."
                        )
                    }
                    estimatedMinutes = mins
                }

                "actualMinutesSpent" -> {
                    val spent = readNonNegativeInt(reader, "tasks[].actualMinutesSpent")
                    if (spent > MAX_TASK_ACTUAL_MINUTES) {
                        throw ImportValidationException(
                            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                            "Task actualMinutesSpent $spent exceeds maximum $MAX_TASK_ACTUAL_MINUTES."
                        )
                    }
                    actualMinutesSpent = spent
                }

                "isBacklog" -> isBacklog = readStrictBoolean(reader, "tasks[].isBacklog")
                "backlogReferenceId" -> backlogReferenceId = readNullableBoundedString(reader, MAX_STRING_PK_CHARS, "tasks[].backlogReferenceId")
                "createdAt" -> createdAt = readNonNegativeLong(reader, "tasks[].createdAt")
                "completedAt" -> completedAt = readNullableNonNegativeLong(reader, "tasks[].completedAt")
                else -> {
                    throw ImportValidationException(
                        StudyImportFailureReason.UNKNOWN_FIELD,
                        "Unknown field 'tasks[].$key'."
                    )
                }
            }
        }
        reader.endObject()

        val missing = TASK_KEYS - seen
        if (missing.isNotEmpty()) {
            throw ImportValidationException(
                StudyImportFailureReason.MISSING_REQUIRED_FIELD_OR_ARRAY,
                "Missing required field(s) in tasks[]: ${missing.sorted().joinToString(", ")}."
            )
        }

        title!!
        description!!
        taskType!!
        priority!!
        status!!
        scheduledDate!!
        estimatedMinutes!!
        actualMinutesSpent!!
        isBacklog!!
        createdAt!!

        return PendingTaskRef(
            id = id!!,
            subjectId = subjectId!!,
            chapterId = chapterId,
            backlogReferenceId = backlogReferenceId
        )
    }

    private suspend fun parseAndValidateBacklog(
        reader: JsonReader,
        isCancelled: (() -> Boolean)?
    ): Pair<String, String> {
        expectToken(reader, JsonReader.Token.BEGIN_OBJECT, "backlogs[]")
        val seen = HashSet<String>(BACKLOG_KEYS.size)

        var id: String? = null
        var subjectId: String? = null
        var chapterName: String? = null
        var topicTitle: String? = null
        var urgency: String? = null
        var difficulty: String? = null
        var estimatedHoursToClear: Float? = null
        var recoveredHours: Float? = null
        var status: String? = null
        var scheduledRecoveryDate: String? = null
        var createdReason: String? = null
        var createdAt: Long? = null

        reader.beginObject()
        while (reader.hasNext()) {
            checkCancelled(isCancelled)
            val key = reader.nextName()
            if (!seen.add(key)) {
                throw ImportValidationException(
                    StudyImportFailureReason.DUPLICATE_JSON_KEY,
                    "Duplicate JSON key 'backlogs[].$key'."
                )
            }
            when (key) {
                "id" -> id = readBoundedString(reader, MAX_STRING_PK_CHARS, "backlogs[].id", allowBlank = false)
                "subjectId" -> subjectId = readBoundedString(reader, MAX_ID_STRING_CHARS, "backlogs[].subjectId", allowBlank = false)
                "chapterName" -> chapterName = readBoundedString(reader, MAX_CHAPTER_NAME_CHARS, "backlogs[].chapterName", allowBlank = false)
                "topicTitle" -> topicTitle = readBoundedString(reader, MAX_TITLE_CHARS, "backlogs[].topicTitle", allowBlank = false)
                "urgency" -> {
                    val v = readBoundedString(reader, MAX_TINY_STRING_CHARS, "backlogs[].urgency", allowBlank = false)
                    if (v !in ALLOWED_BACKLOG_URGENCIES) {
                        throw ImportValidationException(
                            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                            "Invalid Backlog urgency '$v'."
                        )
                    }
                    urgency = v
                }

                "difficulty" -> {
                    val v = readBoundedString(reader, MAX_TINY_STRING_CHARS, "backlogs[].difficulty", allowBlank = false)
                    if (v !in ALLOWED_BACKLOG_DIFFICULTIES) {
                        throw ImportValidationException(
                            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                            "Invalid Backlog difficulty '$v'."
                        )
                    }
                    difficulty = v
                }

                "estimatedHoursToClear" -> {
                    val hrs = readStrictFiniteFloat(reader, "backlogs[].estimatedHoursToClear")
                    if (hrs < MIN_BACKLOG_ESTIMATED_HOURS || hrs > MAX_BACKLOG_ESTIMATED_HOURS) {
                        throw ImportValidationException(
                            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                            "Backlog estimatedHoursToClear $hrs is outside $MIN_BACKLOG_ESTIMATED_HOURS..$MAX_BACKLOG_ESTIMATED_HOURS."
                        )
                    }
                    estimatedHoursToClear = hrs
                }

                "recoveredHours" -> {
                    val rec = readStrictFiniteFloat(reader, "backlogs[].recoveredHours")
                    if (rec < 0.0f || rec > MAX_BACKLOG_RECOVERED_HOURS) {
                        throw ImportValidationException(
                            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                            "Backlog recoveredHours $rec is outside 0.0..$MAX_BACKLOG_RECOVERED_HOURS."
                        )
                    }
                    recoveredHours = rec
                }

                "status" -> {
                    val v = readBoundedString(reader, MAX_TINY_STRING_CHARS, "backlogs[].status", allowBlank = false)
                    if (v !in ALLOWED_BACKLOG_STATUSES) {
                        throw ImportValidationException(
                            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                            "Invalid Backlog status '$v'."
                        )
                    }
                    status = v
                }

                "scheduledRecoveryDate" -> {
                    val dateStr = readNullableBoundedString(reader, MAX_TINY_STRING_CHARS, "backlogs[].scheduledRecoveryDate")
                    if (dateStr != null && !isStrictLocalDate(dateStr)) {
                        throw ImportValidationException(
                            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                            "Invalid Backlog scheduledRecoveryDate '$dateStr' (expected YYYY-MM-DD or null)."
                        )
                    }
                    scheduledRecoveryDate = dateStr
                }

                "createdReason" -> {
                    val v = readBoundedString(reader, MAX_TINY_STRING_CHARS, "backlogs[].createdReason", allowBlank = false)
                    if (v !in ALLOWED_BACKLOG_REASONS) {
                        throw ImportValidationException(
                            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                            "Invalid Backlog createdReason '$v'."
                        )
                    }
                    createdReason = v
                }

                "createdAt" -> createdAt = readNonNegativeLong(reader, "backlogs[].createdAt")
                else -> {
                    throw ImportValidationException(
                        StudyImportFailureReason.UNKNOWN_FIELD,
                        "Unknown field 'backlogs[].$key'."
                    )
                }
            }
        }
        reader.endObject()

        val missing = BACKLOG_KEYS - seen
        if (missing.isNotEmpty()) {
            throw ImportValidationException(
                StudyImportFailureReason.MISSING_REQUIRED_FIELD_OR_ARRAY,
                "Missing required field(s) in backlogs[]: ${missing.sorted().joinToString(", ")}."
            )
        }

        chapterName!!
        topicTitle!!
        urgency!!
        difficulty!!
        estimatedHoursToClear!!
        recoveredHours!!
        status!!
        createdReason!!
        createdAt!!

        return id!! to subjectId!!
    }

    private suspend fun parseAndValidateStudyLog(
        reader: JsonReader,
        isCancelled: (() -> Boolean)?
    ): PendingStudyLogRef {
        expectToken(reader, JsonReader.Token.BEGIN_OBJECT, "studyLogs[]")
        val seen = HashSet<String>(STUDY_LOG_KEYS.size)

        var id: Long? = null
        var taskId: Long? = null
        var subjectId: String? = null
        var sessionMinutes: Int? = null
        var sessionDate: String? = null
        var timestamp: Long? = null

        reader.beginObject()
        while (reader.hasNext()) {
            checkCancelled(isCancelled)
            val key = reader.nextName()
            if (!seen.add(key)) {
                throw ImportValidationException(
                    StudyImportFailureReason.DUPLICATE_JSON_KEY,
                    "Duplicate JSON key 'studyLogs[].$key'."
                )
            }
            when (key) {
                "id" -> id = readPositiveLongId(reader, "studyLogs[].id")
                "taskId" -> {
                    if (reader.peek() == JsonReader.Token.NULL) {
                        reader.nextNull<Unit>()
                        taskId = null
                    } else {
                        val tid = readStrictLong(reader, "studyLogs[].taskId")
                        if (tid <= 0L) {
                            throw ImportValidationException(
                                StudyImportFailureReason.INVALID_FOREIGN_KEY,
                                "StudyLog taskId must be null or positive (found $tid)."
                            )
                        }
                        taskId = tid
                    }
                }

                "subjectId" -> subjectId = readBoundedString(reader, MAX_ID_STRING_CHARS, "studyLogs[].subjectId", allowBlank = false)
                "sessionMinutes" -> {
                    val mins = readStrictInt(reader, "studyLogs[].sessionMinutes")
                    if (mins !in 1..MAX_STUDY_LOG_MINUTES) {
                        throw ImportValidationException(
                            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                            "StudyLog sessionMinutes $mins is outside 1..$MAX_STUDY_LOG_MINUTES."
                        )
                    }
                    sessionMinutes = mins
                }

                "sessionDate" -> {
                    val dateStr = readBoundedString(reader, MAX_TINY_STRING_CHARS, "studyLogs[].sessionDate", allowBlank = false)
                    if (!isStrictLocalDate(dateStr)) {
                        throw ImportValidationException(
                            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                            "Invalid StudyLog sessionDate '$dateStr' (expected YYYY-MM-DD)."
                        )
                    }
                    sessionDate = dateStr
                }

                "timestamp" -> timestamp = readNonNegativeLong(reader, "studyLogs[].timestamp")
                else -> {
                    throw ImportValidationException(
                        StudyImportFailureReason.UNKNOWN_FIELD,
                        "Unknown field 'studyLogs[].$key'."
                    )
                }
            }
        }
        reader.endObject()

        val missing = STUDY_LOG_KEYS - seen
        if (missing.isNotEmpty()) {
            throw ImportValidationException(
                StudyImportFailureReason.MISSING_REQUIRED_FIELD_OR_ARRAY,
                "Missing required field(s) in studyLogs[]: ${missing.sorted().joinToString(", ")}."
            )
        }

        sessionMinutes!!
        sessionDate!!
        timestamp!!

        return PendingStudyLogRef(
            id = id!!,
            taskId = taskId,
            subjectId = subjectId!!
        )
    }

    private suspend fun parseAndValidateChatMessage(
        reader: JsonReader,
        isCancelled: (() -> Boolean)?
    ): Long {
        expectToken(reader, JsonReader.Token.BEGIN_OBJECT, "chatMessages[]")
        val seen = HashSet<String>(CHAT_MESSAGE_KEYS.size)

        var id: Long? = null
        var role: String? = null
        var content: String? = null
        var timestamp: Long? = null

        reader.beginObject()
        while (reader.hasNext()) {
            checkCancelled(isCancelled)
            val key = reader.nextName()
            if (!seen.add(key)) {
                throw ImportValidationException(
                    StudyImportFailureReason.DUPLICATE_JSON_KEY,
                    "Duplicate JSON key 'chatMessages[].$key'."
                )
            }
            when (key) {
                "id" -> id = readPositiveLongId(reader, "chatMessages[].id")
                "role" -> {
                    val v = readBoundedString(reader, MAX_TINY_STRING_CHARS, "chatMessages[].role", allowBlank = false)
                    if (v !in ALLOWED_CHAT_ROLES) {
                        throw ImportValidationException(
                            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                            "Invalid ChatMessage role '$v'."
                        )
                    }
                    role = v
                }

                "content" -> content = readBoundedString(reader, MAX_CHAT_CONTENT_CHARS, "chatMessages[].content", allowBlank = false)
                "timestamp" -> timestamp = readNonNegativeLong(reader, "chatMessages[].timestamp")
                else -> {
                    throw ImportValidationException(
                        StudyImportFailureReason.UNKNOWN_FIELD,
                        "Unknown field 'chatMessages[].$key'."
                    )
                }
            }
        }
        reader.endObject()

        val missing = CHAT_MESSAGE_KEYS - seen
        if (missing.isNotEmpty()) {
            throw ImportValidationException(
                StudyImportFailureReason.MISSING_REQUIRED_FIELD_OR_ARRAY,
                "Missing required field(s) in chatMessages[]: ${missing.sorted().joinToString(", ")}."
            )
        }

        role!!
        content!!
        timestamp!!

        return id!!
    }

    private fun expectToken(reader: JsonReader, expected: JsonReader.Token, fieldName: String) {
        val actual = reader.peek()
        if (actual != expected) {
            throw ImportValidationException(
                StudyImportFailureReason.MALFORMED_JSON,
                "Expected $expected for '$fieldName' but found $actual."
            )
        }
    }

    private fun readBoundedString(
        reader: JsonReader,
        maxChars: Int,
        fieldName: String,
        allowBlank: Boolean
    ): String {
        if (reader.peek() != JsonReader.Token.STRING) {
            throw ImportValidationException(
                StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                "Field '$fieldName' must be a JSON string (found ${reader.peek()})."
            )
        }

        val sb = StringBuilder(minOf(64, maxChars))
        reader.nextSource().use { source ->
            if (source.exhausted() || (source.readByte().toInt() and 0xFF) != '"'.code) {
                throw JsonEncodingException("Expected opening quote for JSON string in '$fieldName'.")
            }

            fun ensureCapacity(additionalChars: Int) {
                if (sb.length + additionalChars > maxChars) {
                    throw ImportValidationException(
                        StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                        "Field '$fieldName' exceeds maximum allowed length of $maxChars characters."
                    )
                }
            }

            var closed = false
            while (!source.exhausted()) {
                val cp = readStrictUtf8CodePoint(source, fieldName)
                when (cp) {
                    '"'.code -> {
                        closed = true
                        break
                    }
                    '\\'.code -> {
                        if (source.exhausted()) {
                            throw JsonEncodingException("Unterminated escape sequence in '$fieldName'.")
                        }
                        val esc = source.readByte().toInt() and 0xFF
                        when (esc) {
                            '"'.code, '\\'.code, '/'.code -> {
                                ensureCapacity(1)
                                sb.append(esc.toChar())
                            }
                            'b'.code -> {
                                ensureCapacity(1)
                                sb.append('\b')
                            }
                            'f'.code -> {
                                ensureCapacity(1)
                                sb.append('\u000C')
                            }
                            'n'.code -> {
                                ensureCapacity(1)
                                sb.append('\n')
                            }
                            'r'.code -> {
                                ensureCapacity(1)
                                sb.append('\r')
                            }
                            't'.code -> {
                                ensureCapacity(1)
                                sb.append('\t')
                            }
                            'u'.code -> {
                                val firstUnit = readHexCodeUnit(source, fieldName)
                                val firstChar = firstUnit.toChar()
                                if (firstChar.isLowSurrogate()) {
                                    throw JsonEncodingException(
                                        "Unpaired low surrogate \\u${firstUnit.toString(16).padStart(4, '0')} in '$fieldName'."
                                    )
                                }
                                if (firstChar.isHighSurrogate()) {
                                    if (source.exhausted() || (source.readByte().toInt() and 0xFF) != '\\'.code) {
                                        throw JsonEncodingException(
                                            "Unpaired high surrogate \\u${firstUnit.toString(16).padStart(4, '0')} in '$fieldName'."
                                        )
                                    }
                                    if (source.exhausted() || (source.readByte().toInt() and 0xFF) != 'u'.code) {
                                        throw JsonEncodingException(
                                            "High surrogate \\u${firstUnit.toString(16).padStart(4, '0')} must be followed by a \\u low surrogate in '$fieldName'."
                                        )
                                    }
                                    val secondUnit = readHexCodeUnit(source, fieldName)
                                    val secondChar = secondUnit.toChar()
                                    if (!secondChar.isLowSurrogate()) {
                                        throw JsonEncodingException(
                                            "Invalid low surrogate \\u${secondUnit.toString(16).padStart(4, '0')} following high surrogate in '$fieldName'."
                                        )
                                    }
                                    ensureCapacity(2)
                                    sb.append(firstChar)
                                    sb.append(secondChar)
                                } else {
                                    ensureCapacity(1)
                                    sb.append(firstChar)
                                }
                            }
                            else -> throw JsonEncodingException("Invalid escape sequence '\\${esc.toChar()}' in '$fieldName'.")
                        }
                    }
                    else -> {
                        if (cp in 0..0x1F) {
                            throw JsonEncodingException("Unescaped control character in '$fieldName'.")
                        }
                        ensureCapacity(Character.charCount(cp))
                        sb.appendCodePoint(cp)
                    }
                }
            }

            if (!closed || !source.exhausted()) {
                throw JsonEncodingException("Unterminated or trailing bytes in JSON string '$fieldName'.")
            }
        }

        val value = sb.toString()
        if (!allowBlank && value.isBlank()) {
            throw ImportValidationException(
                StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                "Field '$fieldName' must not be blank."
            )
        }
        return value
    }

    private fun readStrictUtf8CodePoint(source: BufferedSource, fieldName: String): Int {
        val b0 = source.readByte().toInt() and 0xFF
        if (b0 <= 0x7F) {
            return b0
        }
        return when (b0) {
            in 0xC2..0xDF -> {
                val b1 = readUtf8ContinuationByte(source, fieldName)
                ((b0 and 0x1F) shl 6) or (b1 and 0x3F)
            }
            in 0xE0..0xEF -> {
                val b1 = readUtf8ContinuationByte(source, fieldName)
                if (b0 == 0xE0 && b1 < 0xA0) {
                    throw JsonEncodingException("Overlong UTF-8 sequence in '$fieldName'.")
                }
                if (b0 == 0xED && b1 >= 0xA0) {
                    throw JsonEncodingException("UTF-8 encoded surrogate code point is invalid in '$fieldName'.")
                }
                val b2 = readUtf8ContinuationByte(source, fieldName)
                ((b0 and 0x0F) shl 12) or ((b1 and 0x3F) shl 6) or (b2 and 0x3F)
            }
            in 0xF0..0xF4 -> {
                val b1 = readUtf8ContinuationByte(source, fieldName)
                if (b0 == 0xF0 && b1 < 0x90) {
                    throw JsonEncodingException("Overlong UTF-8 sequence in '$fieldName'.")
                }
                if (b0 == 0xF4 && b1 > 0x8F) {
                    throw JsonEncodingException("UTF-8 code point exceeds U+10FFFF in '$fieldName'.")
                }
                val b2 = readUtf8ContinuationByte(source, fieldName)
                val b3 = readUtf8ContinuationByte(source, fieldName)
                ((b0 and 0x07) shl 18) or ((b1 and 0x3F) shl 12) or ((b2 and 0x3F) shl 6) or (b3 and 0x3F)
            }
            else -> {
                throw JsonEncodingException(
                    "Malformed UTF-8 leading byte 0x${b0.toString(16).padStart(2, '0')} in '$fieldName'."
                )
            }
        }
    }

    private fun readUtf8ContinuationByte(source: BufferedSource, fieldName: String): Int {
        if (source.exhausted()) {
            throw JsonEncodingException("Truncated multi-byte UTF-8 sequence in '$fieldName'.")
        }
        val b = source.readByte().toInt() and 0xFF
        if ((b and 0xC0) != 0x80) {
            throw JsonEncodingException(
                "Invalid UTF-8 continuation byte 0x${b.toString(16).padStart(2, '0')} in '$fieldName'."
            )
        }
        return b
    }

    private fun readHexCodeUnit(source: BufferedSource, fieldName: String): Int {
        var hexValue = 0
        for (i in 0 until 4) {
            if (source.exhausted()) {
                throw JsonEncodingException("Incomplete \\u escape in '$fieldName'.")
            }
            val c = source.readByte().toInt() and 0xFF
            val digit = when (c) {
                in '0'.code..'9'.code -> c - '0'.code
                in 'a'.code..'f'.code -> 10 + (c - 'a'.code)
                in 'A'.code..'F'.code -> 10 + (c - 'A'.code)
                else -> throw JsonEncodingException("Invalid hex digit in \\u escape in '$fieldName'.")
            }
            hexValue = (hexValue shl 4) or digit
        }
        return hexValue
    }

    private fun readNullableBoundedString(
        reader: JsonReader,
        maxChars: Int,
        fieldName: String
    ): String? {
        if (reader.peek() == JsonReader.Token.NULL) {
            reader.nextNull<Unit>()
            return null
        }
        return readBoundedString(reader, maxChars, fieldName, allowBlank = false)
    }

    private fun readStrictInt(reader: JsonReader, fieldName: String): Int {
        if (reader.peek() != JsonReader.Token.NUMBER) {
            throw ImportValidationException(
                StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                "Field '$fieldName' must be a JSON integer (found ${reader.peek()})."
            )
        }
        return try {
            reader.nextInt()
        } catch (e: JsonDataException) {
            throw ImportValidationException(
                StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                "Field '$fieldName' is not a valid 32-bit integer: ${e.message ?: "invalid number"}"
            )
        } catch (e: JsonEncodingException) {
            throw ImportValidationException(
                StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                "Field '$fieldName' is not a valid JSON number: ${e.message ?: "encoding error"}"
            )
        }
    }

    private fun readNonNegativeInt(reader: JsonReader, fieldName: String): Int {
        val value = readStrictInt(reader, fieldName)
        if (value < 0) {
            throw ImportValidationException(
                StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                "Field '$fieldName' must be non-negative (found $value)."
            )
        }
        return value
    }

    private fun readStrictLong(reader: JsonReader, fieldName: String): Long {
        if (reader.peek() != JsonReader.Token.NUMBER) {
            throw ImportValidationException(
                StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                "Field '$fieldName' must be a JSON integer (found ${reader.peek()})."
            )
        }
        return try {
            reader.nextLong()
        } catch (e: JsonDataException) {
            throw ImportValidationException(
                StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                "Field '$fieldName' is not a valid 64-bit integer: ${e.message ?: "invalid number"}"
            )
        } catch (e: JsonEncodingException) {
            throw ImportValidationException(
                StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                "Field '$fieldName' is not a valid JSON number: ${e.message ?: "encoding error"}"
            )
        }
    }

    private fun readPositiveLongId(reader: JsonReader, fieldName: String): Long {
        val id = readStrictLong(reader, fieldName)
        if (id <= 0L) {
            throw ImportValidationException(
                StudyImportFailureReason.INVALID_OR_DUPLICATE_ID,
                "Field '$fieldName' must be > 0 (found $id)."
            )
        }
        return id
    }

    private fun readNonNegativeLong(reader: JsonReader, fieldName: String): Long {
        val value = readStrictLong(reader, fieldName)
        if (value < 0L) {
            throw ImportValidationException(
                StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                "Field '$fieldName' must be non-negative (found $value)."
            )
        }
        return value
    }

    private fun readNullableNonNegativeLong(reader: JsonReader, fieldName: String): Long? {
        if (reader.peek() == JsonReader.Token.NULL) {
            reader.nextNull<Unit>()
            return null
        }
        return readNonNegativeLong(reader, fieldName)
    }

    private fun readStrictFiniteFloat(reader: JsonReader, fieldName: String): Float {
        if (reader.peek() != JsonReader.Token.NUMBER) {
            throw ImportValidationException(
                StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                "Field '$fieldName' must be a finite JSON number (found ${reader.peek()})."
            )
        }
        val d = try {
            reader.nextDouble()
        } catch (e: JsonEncodingException) {
            throw ImportValidationException(
                StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                "Field '$fieldName' contains non-finite or malformed number: ${e.message ?: "encoding error"}"
            )
        } catch (e: JsonDataException) {
            throw ImportValidationException(
                StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                "Field '$fieldName' is not a valid finite float: ${e.message ?: "invalid number"}"
            )
        }
        if (!d.isFinite()) {
            throw ImportValidationException(
                StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                "Field '$fieldName' must be finite (NaN/Infinity is forbidden)."
            )
        }
        val f = d.toFloat()
        if (!f.isFinite()) {
            throw ImportValidationException(
                StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                "Field '$fieldName' overflows finite 32-bit float range."
            )
        }
        return f
    }

    private fun readStrictBoolean(reader: JsonReader, fieldName: String): Boolean {
        if (reader.peek() != JsonReader.Token.BOOLEAN) {
            throw ImportValidationException(
                StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                "Field '$fieldName' must be a JSON boolean (found ${reader.peek()})."
            )
        }
        return reader.nextBoolean()
    }

    private fun validateCsvTokens(
        csv: String,
        allowedTokens: Set<String>,
        allowEmpty: Boolean,
        fieldName: String
    ) {
        if (csv.isEmpty()) {
            if (!allowEmpty) {
                throw ImportValidationException(
                    StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                    "Field '$fieldName' must not be empty."
                )
            }
            return
        }
        val tokens = csv.split(",")
        val seen = HashSet<String>(tokens.size)
        for (raw in tokens) {
            val token = raw.trim()
            if (token.isEmpty() || token != raw) {
                throw ImportValidationException(
                    StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                    "Field '$fieldName' contains empty or padded token '$raw'."
                )
            }
            if (token !in allowedTokens) {
                throw ImportValidationException(
                    StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                    "Field '$fieldName' contains unsupported enum token '$token'."
                )
            }
            if (!seen.add(token)) {
                throw ImportValidationException(
                    StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                    "Field '$fieldName' contains duplicate token '$token'."
                )
            }
        }
    }

    private suspend fun checkCancelled(isCancelled: (() -> Boolean)?) {
        if (isCancelled?.invoke() == true) {
            throw ImportCancelledException()
        }
        currentCoroutineContext().ensureActive()
    }

    private fun deleteQuietly(file: File?) {
        if (file != null && file.exists()) {
            runCatching { file.delete() }
        }
    }

    private data class SafSourceProbe(
        val displayName: String?,
        val reportedSize: Long?
    )

    private sealed class SafSourceProbeResult {
        data class Ok(val probe: SafSourceProbe) : SafSourceProbeResult()
        data class Error(
            val reason: StudyImportFailureReason,
            val message: String,
            val displayName: String?
        ) : SafSourceProbeResult()
    }

    private sealed class StreamCopyOutcome {
        data class Success(val byteCount: Long, val sha256Hex: String) : StreamCopyOutcome()
        data class Failure(val reason: StudyImportFailureReason, val message: String) : StreamCopyOutcome()
        data object Cancelled : StreamCopyOutcome()
    }

    private data class ValidatedBackupMetadata(
        val formatVersion: Int,
        val formatId: String,
        val exportedAt: String,
        val exportedAtEpochMillis: Long,
        val roomSchemaVersion: Int,
        val recordCounts: ExportRecordCounts,
        val profileSummary: ImportProfileSummary
    )

    private data class ParsedDataValidationSummary(
        val actualCounts: ExportRecordCounts,
        val profileSummary: ImportProfileSummary
    )

    private data class SubjectCheckCounters(
        val declaredTotalChapters: Int,
        val declaredCompletedChapters: Int,
        var actualChapters: Int = 0,
        var actualCompletedChapters: Int = 0
    )

    private data class ParsedSubjectRef(
        val id: String,
        val declaredTotalChapters: Int,
        val declaredCompletedChapters: Int
    )

    private data class PendingChapterRef(
        val id: String,
        val subjectId: String,
        val isMastered: Boolean
    )

    private data class PendingTaskRef(
        val id: Long,
        val subjectId: String,
        val chapterId: String?,
        val backlogReferenceId: String?
    )

    private data class PendingStudyLogRef(
        val id: Long,
        val taskId: Long?,
        val subjectId: String
    )

    private class ImportCancelledException : RuntimeException()

    private class ImportValidationException(
        val reason: StudyImportFailureReason,
        override val message: String
    ) : RuntimeException(message)

    companion object {
        const val IMPORTS_CACHE_DIR_NAME = "imports"
        const val MAX_BACKUP_BYTES: Long = 25L * 1024L * 1024L // 25 MiB
        const val MAX_TOTAL_RECORDS: Int = 20_000
        const val MIN_SUPPORTED_ROOM_SCHEMA_VERSION: Int = 1
        const val MAX_SUPPORTED_ROOM_SCHEMA_VERSION: Int = 2
        const val EXPECTED_USER_PROFILE_ID: Long = 1L
        const val GENERAL_SUBJECT_ID: String = "general"

        private const val IO_BUFFER_SIZE = 8 * 1024
        private const val MAX_TINY_STRING_CHARS = 64
        private const val MAX_ID_STRING_CHARS = 100
        private const val MAX_STRING_PK_CHARS = 120
        private const val MAX_DISPLAY_NAME_CHARS = 120
        private const val MAX_CHAPTER_NAME_CHARS = 200
        private const val MAX_CSV_CHARS = 200
        private const val MAX_TITLE_CHARS = 300
        private const val MAX_PROSE_CHARS = 4_000
        private const val MAX_CHAT_CONTENT_CHARS = 32_768

        private const val MIN_TARGET_YEAR = 2020
        private const val MAX_TARGET_YEAR = 2100
        private const val MIN_DAILY_TARGET_HOURS = 4.0f
        private const val MAX_DAILY_TARGET_HOURS = 14.0f
        private const val MAX_BREAK_MINUTES = 120
        private const val MAX_TASK_ESTIMATED_MINUTES = 720
        private const val MAX_TASK_ACTUAL_MINUTES = 100_000
        private const val MIN_BACKLOG_ESTIMATED_HOURS = 0.5f
        private const val MAX_BACKLOG_ESTIMATED_HOURS = 50.0f
        private const val MAX_BACKLOG_RECOVERED_HOURS = 1_000.0f
        private const val MAX_STUDY_LOG_MINUTES = 1_440
        private const val CHAPTER_STATUS_MASTERED = "MASTERED"

        private val LOCAL_DATE_REGEX = Regex("""^\d{4}-\d{2}-\d{2}$""")
        private val TIME_HH_MM_REGEX = Regex("""^\d{2}:\d{2}$""")
        private val COLOR_HEX_REGEX = Regex("""^#[0-9A-Fa-f]{6}([0-9A-Fa-f]{2})?$""")

        private val ALLOWED_GRADES = setOf("11", "12", "Dropper")
        private val ALLOWED_STREAMS = setOf("PCM", "PCB", "PCMB")
        private val ALLOWED_TARGET_EXAMS = setOf("JEE_MAIN", "JEE_ADVANCED", "NEET", "CBSE")
        private val ALLOWED_PRODUCTIVE_TIME_SLOTS = setOf(
            "EARLY_MORNING", "MORNING", "AFTERNOON", "EVENING", "LATE_NIGHT"
        )
        private val ALLOWED_CLASS_LEVELS = setOf("11", "12")
        private val ALLOWED_CHAPTER_WEIGHTAGES = setOf("HIGH", "MEDIUM", "LOW")
        private val ALLOWED_CHAPTER_STATUSES = setOf(
            "NOT_STARTED", "THEORY_IN_PROGRESS", "PRACTICE_PENDING", "REVISION_PENDING", "MASTERED"
        )
        private val ALLOWED_TASK_TYPES = setOf("THEORY", "PROBLEM_SOLVING", "REVISION", "MOCK_TEST")
        private val ALLOWED_TASK_PRIORITIES = setOf("LOW", "MEDIUM", "HIGH", "CRITICAL")
        private val ALLOWED_TASK_STATUSES = setOf("PENDING", "IN_PROGRESS", "COMPLETED", "MISSED")
        private val ALLOWED_BACKLOG_URGENCIES = setOf("CRITICAL", "HIGH", "MODERATE")
        private val ALLOWED_BACKLOG_DIFFICULTIES = setOf("EASY", "MODERATE", "HARD")
        private val ALLOWED_BACKLOG_STATUSES = setOf(
            "UNRESOLVED", "SCHEDULED", "PARTIALLY_RECOVERED", "CLEARED"
        )
        private val ALLOWED_BACKLOG_REASONS = setOf(
            "MISSED_DEADLINE", "UNATTENDED_COACHING", "MANUAL_ENTRY"
        )
        private val ALLOWED_CHAT_ROLES = setOf("user", "model")

        private val RECORD_COUNT_KEYS = setOf(
            "userProfiles", "subjects", "chapters", "tasks", "backlogs", "studyLogs", "chatMessages"
        )
        private val USER_PROFILE_KEYS = setOf(
            "id", "displayName", "grade", "stream", "targetExams", "targetYear",
            "schoolOrCoaching", "dailyTargetHours", "productiveTimeSlots",
            "breakPreferenceMinutes", "streakCurrent", "streakLongest",
            "lastActiveDate", "onboardingCompleted"
        )
        private val SUBJECT_KEYS = setOf(
            "id", "name", "colorHex", "iconName", "totalChapters", "completedChapters", "priorityScore"
        )
        private val CHAPTER_KEYS = setOf(
            "id", "subjectId", "name", "classLevel", "weightageInTargetExam",
            "status", "confidenceLevel", "keyFormulaSummary"
        )
        private val TASK_KEYS = setOf(
            "id", "subjectId", "chapterId", "title", "description", "taskType",
            "priority", "status", "scheduledDate", "scheduledStartTime",
            "estimatedMinutes", "actualMinutesSpent", "isBacklog",
            "backlogReferenceId", "createdAt", "completedAt"
        )
        private val BACKLOG_KEYS = setOf(
            "id", "subjectId", "chapterName", "topicTitle", "urgency", "difficulty",
            "estimatedHoursToClear", "recoveredHours", "status",
            "scheduledRecoveryDate", "createdReason", "createdAt"
        )
        private val STUDY_LOG_KEYS = setOf(
            "id", "taskId", "subjectId", "sessionMinutes", "sessionDate", "timestamp"
        )
        private val CHAT_MESSAGE_KEYS = setOf(
            "id", "role", "content", "timestamp"
        )

        internal fun isValidIsoTimestamp(value: String): Boolean {
            return runCatching { OffsetDateTime.parse(value) }.isSuccess
        }

        internal fun isStrictLocalDate(value: String): Boolean {
            if (!LOCAL_DATE_REGEX.matches(value)) return false
            return runCatching { LocalDate.parse(value) }.isSuccess
        }

        internal fun isStrictTimeHhMm(value: String): Boolean {
            if (!TIME_HH_MM_REGEX.matches(value)) return false
            val hour = value.substring(0, 2).toIntOrNull() ?: return false
            val minute = value.substring(3, 5).toIntOrNull() ?: return false
            return hour in 0..23 && minute in 0..59
        }

        private fun ByteArray.toLowerHex(): String {
            val hexChars = CharArray(size * 2)
            val alphabet = "0123456789abcdef"
            for (i in indices) {
                val v = this[i].toInt() and 0xFF
                hexChars[i * 2] = alphabet[v ushr 4]
                hexChars[i * 2 + 1] = alphabet[v and 0x0F]
            }
            return String(hexChars)
        }
    }
}

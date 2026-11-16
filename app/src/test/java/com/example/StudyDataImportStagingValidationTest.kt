package com.example

import android.app.Application
import android.content.Context
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import android.provider.OpenableColumns
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.data.db.AppDatabase
import com.example.data.export.StagedFileIntegrityResult
import com.example.data.export.StudyDataExporter
import com.example.data.export.StudyDataImporter
import com.example.data.export.StudyExportResult
import com.example.data.export.StudyImportFailureReason
import com.example.data.export.StudyImportStageResult
import com.example.data.model.BacklogEntity
import com.example.data.model.ChapterEntity
import com.example.data.model.ChatMessageEntity
import com.example.data.model.StudyLogEntity
import com.example.data.model.SubjectEntity
import com.example.data.model.TaskEntity
import com.example.data.model.UserProfileEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileNotFoundException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = Application::class)
class StudyDataImportStagingValidationTest {

    private lateinit var context: Context
    private lateinit var database: AppDatabase
    private lateinit var cacheRoot: File
    private lateinit var importer: StudyDataImporter

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        cacheRoot = File(context.cacheDir, "import_stage1_tests_${System.nanoTime()}").apply { mkdirs() }
        importer = StudyDataImporter(cacheDir = cacheRoot, ioDispatcher = Dispatchers.IO)
        TestImportDocumentsProvider.reset()
        registerTestDocumentsProvider()
    }

    @After
    fun tearDown() {
        database.close()
        cacheRoot.deleteRecursively()
        TestImportDocumentsProvider.reset()
    }

    private fun registerTestDocumentsProvider() {
        val providerInfo = ProviderInfo().apply {
            authority = TEST_IMPORT_SAF_AUTHORITY
            packageName = context.packageName
            name = TestImportDocumentsProvider::class.java.name
            exported = true
            grantUriPermissions = true
            readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
            writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
        }
        Robolectric.buildContentProvider(TestImportDocumentsProvider::class.java).create(providerInfo)
    }

    private fun importsDir(): File = File(cacheRoot, StudyDataImporter.IMPORTS_CACHE_DIR_NAME)

    private fun assertNoStagedFilesRemain() {
        val dir = importsDir()
        if (dir.exists()) {
            val remaining = dir.listFiles()?.toList().orEmpty()
            assertTrue("Expected no staged files to remain, found: $remaining", remaining.isEmpty())
        }
    }

    private suspend fun seedExistingRoomDatabase(): SeededSnapshot {
        val profile = UserProfileEntity(
            id = 1L,
            displayName = "Original Student",
            grade = "11",
            stream = "PCB",
            targetExams = "NEET,CBSE",
            targetYear = 2027,
            schoolOrCoaching = "Allen Kota",
            dailyTargetHours = 7.0f,
            productiveTimeSlots = "MORNING,EVENING",
            breakPreferenceMinutes = 10,
            streakCurrent = 4,
            streakLongest = 6,
            lastActiveDate = "2026-03-10",
            onboardingCompleted = true
        )
        val subjects = listOf(
            SubjectEntity("physics", "Physics", "#3B82F6", "atom", 1, 1, 5),
            SubjectEntity("biology", "Biology", "#10B981", "dna", 1, 0, 4)
        )
        val chapters = listOf(
            ChapterEntity("phy_11_units", "physics", "Units & Dimensions", "11", "MEDIUM", "MASTERED", 5, "MLT"),
            ChapterEntity("bio_11_cell", "biology", "Cell Biology", "11", "HIGH", "THEORY_IN_PROGRESS", 3, "ATP")
        )
        val backlogs = listOf(
            BacklogEntity("bl_1", "biology", "Cell Biology", "Mitosis phases", "HIGH", "MODERATE", 2.0f, 0.5f, "UNRESOLVED", null, "MANUAL_ENTRY", 1000L)
        )
        val tasks = listOf(
            TaskEntity(1L, "physics", "phy_11_units", "Solve PYQs", "HC Verma", "PROBLEM_SOLVING", "HIGH", "COMPLETED", "2026-03-10", "08:00", 60, 60, false, null, 1000L, 2000L),
            TaskEntity(2L, "biology", "bio_11_cell", "Revise Mitosis", "NCERT", "REVISION", "MEDIUM", "PENDING", "2026-03-11", null, 45, 0, true, "bl_1", 1500L, null)
        )
        val logs = listOf(
            StudyLogEntity(1L, 1L, "physics", 60, "2026-03-10", 2000L),
            StudyLogEntity(2L, null, "general", 25, "2026-03-10", 2500L)
        )
        val chats = listOf(
            ChatMessageEntity(1L, "user", "Explain osmosis", 3000L),
            ChatMessageEntity(2L, "model", "Net movement of solvent across semipermeable membrane.", 3100L)
        )

        database.userProfileDao().insertOrUpdate(profile)
        database.subjectDao().insertAll(subjects)
        database.chapterDao().insertAll(chapters)
        database.backlogDao().insertAll(backlogs)
        database.taskDao().insertTasks(tasks)
        logs.forEach { database.studyLogDao().insertLog(it) }
        chats.forEach { database.chatDao().insertMessage(it) }

        return SeededSnapshot(profile, subjects, chapters, tasks, backlogs, logs, chats)
    }

    private fun buildValidBackupJsonObject(
        taskTitle: String = "Rotational Motion Sprint",
        includeGeneralAndDetachedLogs: Boolean = true
    ): JSONObject {
        val userProfiles = JSONArray().put(
            JSONObject().apply {
                put("id", 1L)
                put("displayName", "Restored Aspirant")
                put("grade", "12")
                put("stream", "PCM")
                put("targetExams", "JEE_MAIN,JEE_ADVANCED,CBSE")
                put("targetYear", 2026)
                put("schoolOrCoaching", "Resonance")
                put("dailyTargetHours", 8.5)
                put("productiveTimeSlots", "EARLY_MORNING,EVENING,LATE_NIGHT")
                put("breakPreferenceMinutes", 15)
                put("streakCurrent", 12)
                put("streakLongest", 20)
                put("lastActiveDate", "2026-03-14")
                put("onboardingCompleted", true)
            }
        )
        val subjects = JSONArray()
            .put(
                JSONObject().apply {
                    put("id", "physics")
                    put("name", "Physics")
                    put("colorHex", "#3B82F6")
                    put("iconName", "atom")
                    put("totalChapters", 2)
                    put("completedChapters", 1)
                    put("priorityScore", 5)
                }
            )
            .put(
                JSONObject().apply {
                    put("id", "chemistry")
                    put("name", "Chemistry")
                    put("colorHex", "#06B6D4")
                    put("iconName", "flask")
                    put("totalChapters", 1)
                    put("completedChapters", 0)
                    put("priorityScore", 4)
                }
            )
        val chapters = JSONArray()
            .put(
                JSONObject().apply {
                    put("id", "phy_11_rotational")
                    put("subjectId", "physics")
                    put("name", "Rotational Dynamics")
                    put("classLevel", "11")
                    put("weightageInTargetExam", "HIGH")
                    put("status", "MASTERED")
                    put("confidenceLevel", 5)
                    put("keyFormulaSummary", "τ = I·α ⚛️")
                }
            )
            .put(
                JSONObject().apply {
                    put("id", "phy_12_optics")
                    put("subjectId", "physics")
                    put("name", "Ray Optics")
                    put("classLevel", "12")
                    put("weightageInTargetExam", "MEDIUM")
                    put("status", "REVISION_PENDING")
                    put("confidenceLevel", 4)
                    put("keyFormulaSummary", "1/f = 1/v - 1/u")
                }
            )
            .put(
                JSONObject().apply {
                    put("id", "chem_12_electro")
                    put("subjectId", "chemistry")
                    put("name", "Electrochemistry")
                    put("classLevel", "12")
                    put("weightageInTargetExam", "HIGH")
                    put("status", "PRACTICE_PENDING")
                    put("confidenceLevel", 3)
                    put("keyFormulaSummary", "")
                }
            )
        val backlogs = JSONArray().put(
            JSONObject().apply {
                put("id", "bl_rotational_1")
                put("subjectId", "physics")
                put("chapterName", "Rotational Dynamics")
                put("topicTitle", "Rolling on Inclined Plane")
                put("urgency", "CRITICAL")
                put("difficulty", "HARD")
                put("estimatedHoursToClear", 4.0)
                put("recoveredHours", 1.5)
                put("status", "PARTIALLY_RECOVERED")
                put("scheduledRecoveryDate", "2026-03-16")
                put("createdReason", "MISSED_DEADLINE")
                put("createdAt", 1_700_000_000_000L)
            }
        )
        val tasks = JSONArray()
            .put(
                JSONObject().apply {
                    put("id", 101L)
                    put("subjectId", "physics")
                    put("chapterId", "phy_11_rotational")
                    put("title", taskTitle)
                    put("description", "Solve 30 PYQs")
                    put("taskType", "PROBLEM_SOLVING")
                    put("priority", "CRITICAL")
                    put("status", "COMPLETED")
                    put("scheduledDate", "2026-03-14")
                    put("scheduledStartTime", "06:30")
                    put("estimatedMinutes", 90)
                    put("actualMinutesSpent", 85)
                    put("isBacklog", true)
                    put("backlogReferenceId", "bl_rotational_1")
                    put("createdAt", 1_700_000_100_000L)
                    put("completedAt", JSONObject.NULL)
                }
            )
            .put(
                JSONObject().apply {
                    put("id", 102L)
                    put("subjectId", "chemistry")
                    put("chapterId", JSONObject.NULL)
                    put("title", "Nernst Equation Drill")
                    put("description", "")
                    put("taskType", "THEORY")
                    put("priority", "LOW")
                    put("status", "PENDING")
                    put("scheduledDate", "2026-03-15")
                    put("scheduledStartTime", JSONObject.NULL)
                    put("estimatedMinutes", 45)
                    put("actualMinutesSpent", 0)
                    put("isBacklog", false)
                    put("backlogReferenceId", JSONObject.NULL)
                    put("createdAt", 1_700_000_200_000L)
                    put("completedAt", JSONObject.NULL)
                }
            )
        val studyLogs = JSONArray().apply {
            put(
                JSONObject().apply {
                    put("id", 201L)
                    put("taskId", 101L)
                    put("subjectId", "physics")
                    put("sessionMinutes", 85)
                    put("sessionDate", "2026-03-14")
                    put("timestamp", 1_700_000_300_000L)
                }
            )
            if (includeGeneralAndDetachedLogs) {
                put(
                    JSONObject().apply {
                        put("id", 202L)
                        put("taskId", JSONObject.NULL)
                        put("subjectId", "general")
                        put("sessionMinutes", 25)
                        put("sessionDate", "2026-03-14")
                        put("timestamp", 1_700_000_400_000L)
                    }
                )
            }
        }
        val chatMessages = JSONArray()
            .put(
                JSONObject().apply {
                    put("id", 301L)
                    put("role", "user")
                    put("content", "How do I find moment of inertia of a hollow cone?")
                    put("timestamp", 1_700_000_500_000L)
                }
            )
            .put(
                JSONObject().apply {
                    put("id", 302L)
                    put("role", "model")
                    put("content", "Integrate thin circular rings along the slant axis: I = (1/2)MR².")
                    put("timestamp", 1_700_000_600_000L)
                }
            )

        val recordCounts = JSONObject().apply {
            put("userProfiles", userProfiles.length())
            put("subjects", subjects.length())
            put("chapters", chapters.length())
            put("tasks", tasks.length())
            put("backlogs", backlogs.length())
            put("studyLogs", studyLogs.length())
            put("chatMessages", chatMessages.length())
        }

        val data = JSONObject().apply {
            put("userProfiles", userProfiles)
            put("subjects", subjects)
            put("chapters", chapters)
            put("tasks", tasks)
            put("backlogs", backlogs)
            put("studyLogs", studyLogs)
            put("chatMessages", chatMessages)
        }

        return JSONObject().apply {
            put("formatVersion", 1)
            put("formatId", "smartstudy.backup")
            put("exportedAt", "2026-03-14T10:15:30Z")
            put("exportedAtEpochMillis", 1_773_483_330_000L)
            put("roomSchemaVersion", 2)
            put("recordCounts", recordCounts)
            put("data", data)
        }
    }

    private suspend fun stageJsonString(
        docId: String,
        json: String,
        displayName: String = "$docId.json"
    ): StudyImportStageResult {
        val uri = TestImportDocumentsProvider.putDocument(
            docId = docId,
            displayName = displayName,
            content = json.toByteArray(Charsets.UTF_8)
        )
        return importer.stageAndValidate(context.contentResolver, uri)
    }

    @Test
    fun validExportedBackupFromRealExporterStagesAndValidatesWithoutMutatingRoomOrSource() = runBlocking {
        val seededBefore = seedExistingRoomDatabase()
        val exportTarget = File(cacheRoot, "exported_v1.json")
        val exporter = StudyDataExporter(database, cacheRoot)
        val exportResult = exporter.exportToUri(context.contentResolver, Uri.fromFile(exportTarget))
        assertTrue(exportResult is StudyExportResult.Success)
        val exportedBytes = exportTarget.readBytes()

        val sourceUri = TestImportDocumentsProvider.putDocument(
            docId = "valid_real_export",
            displayName = "smartstudy-backup-real.json",
            content = exportedBytes
        )

        val stageResult = importer.stageAndValidate(context.contentResolver, sourceUri)
        assertTrue("Expected PreviewReady, got $stageResult", stageResult is StudyImportStageResult.PreviewReady)
        val preview = (stageResult as StudyImportStageResult.PreviewReady).preview

        assertEquals(1, preview.formatVersion)
        assertEquals("smartstudy.backup", preview.formatId)
        assertEquals(2, preview.roomSchemaVersion)
        assertEquals("smartstudy-backup-real.json", preview.sourceFileName)
        assertEquals(exportedBytes.size.toLong(), preview.byteCount)
        assertEquals(seededBefore.profile.displayName, preview.profileSummary.displayName)
        assertEquals(seededBefore.tasks.size, preview.recordCounts.tasks)
        assertEquals(seededBefore.logs.size, preview.recordCounts.studyLogs)
        assertTrue(preview.stagedFile.exists())
        assertEquals(importsDir().canonicalPath, preview.stagedFile.parentFile?.canonicalPath)
        assertEquals(exportedBytes.sha256Hex(), preview.sha256Hex)

        // Verify SAF original document was untouched
        assertTrue(exportedBytes.contentEquals(TestImportDocumentsProvider.getBackingFile("valid_real_export")!!.readBytes()))

        // Verify SHA-256 re-verification passes
        val integrity = importer.verifyStagedBackupIntegrity(preview)
        assertTrue(integrity is StagedFileIntegrityResult.Verified)
        assertEquals(preview.sha256Hex, (integrity as StagedFileIntegrityResult.Verified).sha256Hex)

        // Verify zero Room mutation across all 7 tables
        assertEquals(seededBefore.profile, database.userProfileDao().getProfile())
        assertEquals(seededBefore.subjects.sortedBy { it.id }, database.subjectDao().getAllSubjectsSync().sortedBy { it.id })
        assertEquals(seededBefore.chapters.sortedBy { it.id }, database.chapterDao().getAllChaptersSync().sortedBy { it.id })
        assertEquals(seededBefore.tasks.sortedBy { it.id }, database.taskDao().getAllTasks().first().sortedBy { it.id })
        assertEquals(seededBefore.backlogs.sortedBy { it.id }, database.backlogDao().getAllLogsOrNullCompat().sortedBy { it.id })
        assertEquals(seededBefore.logs.sortedBy { it.id }, database.studyLogDao().getAllLogsSync().sortedBy { it.id })
        assertEquals(seededBefore.chats.sortedBy { it.id }, database.chatDao().getAllMessages().first().sortedBy { it.id })
    }

    @Test
    fun arbitraryJsonKeyOrderingSucceedsAcrossTopLevelDataArraysAndEntities() = runBlocking {
        val original = buildValidBackupJsonObject()
        val data = original.getJSONObject("data")

        // Place data arrays in reverse-dependency order (chatMessages, studyLogs, tasks, backlogs, chapters, subjects, userProfiles)
        // and place `data` BEFORE `recordCounts`, `roomSchemaVersion`, `formatId`, `formatVersion`.
        val reorderedJson = """
            {
              "data": {
                "chatMessages": ${data.getJSONArray("chatMessages")},
                "studyLogs": ${data.getJSONArray("studyLogs")},
                "tasks": ${data.getJSONArray("tasks")},
                "backlogs": ${data.getJSONArray("backlogs")},
                "chapters": ${data.getJSONArray("chapters")},
                "subjects": ${data.getJSONArray("subjects")},
                "userProfiles": ${data.getJSONArray("userProfiles")}
              },
              "exportedAtEpochMillis": ${original.getLong("exportedAtEpochMillis")},
              "exportedAt": "${original.getString("exportedAt")}",
              "recordCounts": {
                "chatMessages": 2,
                "studyLogs": 2,
                "backlogs": 1,
                "tasks": 2,
                "chapters": 3,
                "subjects": 2,
                "userProfiles": 1
              },
              "roomSchemaVersion": 2,
              "formatId": "smartstudy.backup",
              "formatVersion": 1
            }
        """.trimIndent()

        val result = stageJsonString("reordered_keys", reorderedJson)
        assertTrue("Expected PreviewReady for reordered keys, got $result", result is StudyImportStageResult.PreviewReady)
        val preview = (result as StudyImportStageResult.PreviewReady).preview
        assertEquals(13, preview.recordCounts.totalRecords)
        assertEquals("Restored Aspirant", preview.profileSummary.displayName)
    }

    @Test
    fun missingAndDuplicateDataArraysAreRejected() = runBlocking {
        // Missing studyLogs array
        val missingArray = buildValidBackupJsonObject().apply {
            getJSONObject("data").remove("studyLogs")
        }.toString()
        val missingRes = stageJsonString("missing_array", missingArray)
        assertEquals(
            StudyImportFailureReason.MISSING_REQUIRED_FIELD_OR_ARRAY,
            (missingRes as StudyImportStageResult.Failure).reason
        )
        assertNoStagedFilesRemain()

        // Duplicate `tasks` key in data object
        val base = buildValidBackupJsonObject()
        val data = base.getJSONObject("data")
        val dupArrayJson = """
            {
              "formatVersion": 1,
              "formatId": "smartstudy.backup",
              "exportedAt": "2026-03-14T10:15:30Z",
              "exportedAtEpochMillis": 1773483330000,
              "roomSchemaVersion": 2,
              "recordCounts": ${base.getJSONObject("recordCounts")},
              "data": {
                "userProfiles": ${data.getJSONArray("userProfiles")},
                "subjects": ${data.getJSONArray("subjects")},
                "chapters": ${data.getJSONArray("chapters")},
                "tasks": ${data.getJSONArray("tasks")},
                "tasks": ${data.getJSONArray("tasks")},
                "backlogs": ${data.getJSONArray("backlogs")},
                "studyLogs": ${data.getJSONArray("studyLogs")},
                "chatMessages": ${data.getJSONArray("chatMessages")}
              }
            }
        """.trimIndent()
        val dupRes = stageJsonString("dup_array", dupArrayJson)
        assertEquals(
            StudyImportFailureReason.DUPLICATE_JSON_KEY,
            (dupRes as StudyImportStageResult.Failure).reason
        )
        assertNoStagedFilesRemain()
    }

    @Test
    fun duplicateJsonKeysAtTopLevelRecordCountsAndEntityAreRejected() = runBlocking {
        val base = buildValidBackupJsonObject()
        val dupTopKey = """
            {
              "formatVersion": 1,
              "formatVersion": 1,
              "formatId": "smartstudy.backup",
              "exportedAt": "2026-03-14T10:15:30Z",
              "exportedAtEpochMillis": 1773483330000,
              "roomSchemaVersion": 2,
              "recordCounts": ${base.getJSONObject("recordCounts")},
              "data": ${base.getJSONObject("data")}
            }
        """.trimIndent()
        assertEquals(
            StudyImportFailureReason.DUPLICATE_JSON_KEY,
            (stageJsonString("dup_top", dupTopKey) as StudyImportStageResult.Failure).reason
        )

        val dupEntityKey = base.toString().replace(
            """"title":"Rotational Motion Sprint"""",
            """"title":"Rotational Motion Sprint","title":"Duplicate Title""""
        )
        assertEquals(
            StudyImportFailureReason.DUPLICATE_JSON_KEY,
            (stageJsonString("dup_entity", dupEntityKey) as StudyImportStageResult.Failure).reason
        )
        assertNoStagedFilesRemain()
    }

    @Test
    fun unknownFieldsAtTopLevelRecordCountsDataAndEntityAreRejected() = runBlocking {
        val unknownTop = buildValidBackupJsonObject().apply {
            put("unexpectedExtra", true)
        }.toString()
        assertEquals(
            StudyImportFailureReason.UNKNOWN_FIELD,
            (stageJsonString("unknown_top", unknownTop) as StudyImportStageResult.Failure).reason
        )

        val unknownCounts = buildValidBackupJsonObject().apply {
            getJSONObject("recordCounts").put("extraTable", 0)
        }.toString()
        assertEquals(
            StudyImportFailureReason.UNKNOWN_FIELD,
            (stageJsonString("unknown_counts", unknownCounts) as StudyImportStageResult.Failure).reason
        )

        val unknownTaskField = buildValidBackupJsonObject().apply {
            getJSONObject("data").getJSONArray("tasks").getJSONObject(0).put("ghostField", "x")
        }.toString()
        assertEquals(
            StudyImportFailureReason.UNKNOWN_FIELD,
            (stageJsonString("unknown_entity", unknownTaskField) as StudyImportStageResult.Failure).reason
        )
        assertNoStagedFilesRemain()
    }

    @Test
    fun invalidFormatAndUnsupportedVersionsAreRejected() = runBlocking {
        val wrongFormatId = buildValidBackupJsonObject().apply {
            put("formatId", "other.app.backup")
        }.toString()
        assertEquals(
            StudyImportFailureReason.INVALID_FORMAT,
            (stageJsonString("wrong_format", wrongFormatId) as StudyImportStageResult.Failure).reason
        )

        val unsupportedFormatVersion = buildValidBackupJsonObject().apply {
            put("formatVersion", 2)
        }.toString()
        assertEquals(
            StudyImportFailureReason.UNSUPPORTED_FORMAT_VERSION,
            (stageJsonString("wrong_version", unsupportedFormatVersion) as StudyImportStageResult.Failure).reason
        )

        val unsupportedSchemaVersion = buildValidBackupJsonObject().apply {
            put("roomSchemaVersion", 99)
        }.toString()
        assertEquals(
            StudyImportFailureReason.UNSUPPORTED_ROOM_SCHEMA_VERSION,
            (stageJsonString("wrong_schema", unsupportedSchemaVersion) as StudyImportStageResult.Failure).reason
        )
        assertNoStagedFilesRemain()
    }

    @Test
    fun invalidEnumValuesAcrossAllEntitiesAreRejectedStrictly() = runBlocking {
        val mutations: List<Pair<String, (JSONObject) -> Unit>> = listOf(
            "bad_grade_case" to {
                it.getJSONObject("data").getJSONArray("userProfiles").getJSONObject(0).put("grade", "dropper")
            },
            "bad_target_exam" to {
                it.getJSONObject("data").getJSONArray("userProfiles").getJSONObject(0).put("targetExams", "JEE_ADV")
            },
            "bad_chapter_status" to {
                it.getJSONObject("data").getJSONArray("chapters").getJSONObject(0).put("status", "IN_PROGRESS")
            },
            "bad_task_type" to {
                it.getJSONObject("data").getJSONArray("tasks").getJSONObject(0).put("taskType", "QUIZ")
            },
            "bad_task_priority" to {
                it.getJSONObject("data").getJSONArray("tasks").getJSONObject(0).put("priority", "URGENT")
            },
            "bad_task_status" to {
                it.getJSONObject("data").getJSONArray("tasks").getJSONObject(0).put("status", "DONE")
            },
            "bad_backlog_difficulty" to {
                it.getJSONObject("data").getJSONArray("backlogs").getJSONObject(0).put("difficulty", "MEDIUM")
            },
            "bad_backlog_status" to {
                it.getJSONObject("data").getJSONArray("backlogs").getJSONObject(0).put("status", "ACTIVE")
            },
            "bad_backlog_reason" to {
                it.getJSONObject("data").getJSONArray("backlogs").getJSONObject(0).put("createdReason", "MISSED")
            },
            "bad_chat_role" to {
                it.getJSONObject("data").getJSONArray("chatMessages").getJSONObject(0).put("role", "assistant")
            }
        )

        mutations.forEach { (name, mutator) ->
            val obj = buildValidBackupJsonObject().apply(mutator)
            val result = stageJsonString(name, obj.toString())
            assertTrue("Expected Failure for $name, got $result", result is StudyImportStageResult.Failure)
            assertEquals(
                "Wrong failure reason for $name",
                StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                (result as StudyImportStageResult.Failure).reason
            )
        }
        assertNoStagedFilesRemain()
    }

    @Test
    fun invalidDatesTimesAndTimestampsAreRejected() = runBlocking {
        val mutations: List<Pair<String, (JSONObject) -> Unit>> = listOf(
            "bad_exportedAt" to { it.put("exportedAt", "14-03-2026") },
            "negative_exportedAtMillis" to { it.put("exportedAtEpochMillis", -1L) },
            "impossible_lastActiveDate" to {
                it.getJSONObject("data").getJSONArray("userProfiles").getJSONObject(0).put("lastActiveDate", "2026-02-30")
            },
            "unpadded_task_time" to {
                it.getJSONObject("data").getJSONArray("tasks").getJSONObject(0).put("scheduledStartTime", "6:30")
            },
            "invalid_task_time_25" to {
                it.getJSONObject("data").getJSONArray("tasks").getJSONObject(0).put("scheduledStartTime", "25:00")
            },
            "invalid_task_date" to {
                it.getJSONObject("data").getJSONArray("tasks").getJSONObject(0).put("scheduledDate", "2026/03/14")
            },
            "invalid_backlog_date" to {
                it.getJSONObject("data").getJSONArray("backlogs").getJSONObject(0).put("scheduledRecoveryDate", "bad-date")
            },
            "invalid_log_date" to {
                it.getJSONObject("data").getJSONArray("studyLogs").getJSONObject(0).put("sessionDate", "2026-13-01")
            },
            "negative_chat_timestamp" to {
                it.getJSONObject("data").getJSONArray("chatMessages").getJSONObject(0).put("timestamp", -5L)
            }
        )

        mutations.forEach { (name, mutator) ->
            val obj = buildValidBackupJsonObject().apply(mutator)
            val result = stageJsonString(name, obj.toString())
            assertEquals(
                "Expected INVALID_ENUM_OR_FIELD_VALUE for $name",
                StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
                (result as StudyImportStageResult.Failure).reason
            )
        }
        assertNoStagedFilesRemain()
    }

    @Test
    fun nanAndInfinityValuesAreRejected() = runBlocking {
        val base = buildValidBackupJsonObject().toString()

        val nanJson = base.replace(""""dailyTargetHours":8.5""", """"dailyTargetHours":NaN""")
        val nanResult = stageJsonString("nan_hours", nanJson)
        assertEquals(
            StudyImportFailureReason.MALFORMED_JSON,
            (nanResult as StudyImportStageResult.Failure).reason
        )

        val infJson = base.replace(""""estimatedHoursToClear":4""", """"estimatedHoursToClear":Infinity""")
        val infResult = stageJsonString("inf_hours", infJson)
        assertEquals(
            StudyImportFailureReason.MALFORMED_JSON,
            (infResult as StudyImportStageResult.Failure).reason
        )

        // Float overflow (valid finite JSON double `1e40` overflows IEEE-754 Float32 to Infinity)
        val overflowJson = base.replace(""""recoveredHours":1.5""", """"recoveredHours":1e40""")
        val overflowResult = stageJsonString("float_overflow", overflowJson)
        assertEquals(
            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
            (overflowResult as StudyImportStageResult.Failure).reason
        )
        assertNoStagedFilesRemain()
    }

    @Test
    fun duplicateAndInvalidPrimaryKeysAreRejected() = runBlocking {
        // Profile id != 1
        val wrongProfileId = buildValidBackupJsonObject().apply {
            getJSONObject("data").getJSONArray("userProfiles").getJSONObject(0).put("id", 2L)
        }.toString()
        assertEquals(
            StudyImportFailureReason.INVALID_OR_DUPLICATE_ID,
            (stageJsonString("profile_id_2", wrongProfileId) as StudyImportStageResult.Failure).reason
        )

        // 0 userProfiles
        val zeroProfiles = buildValidBackupJsonObject().apply {
            getJSONObject("data").put("userProfiles", JSONArray())
            getJSONObject("recordCounts").put("userProfiles", 0)
        }.toString()
        assertEquals(
            StudyImportFailureReason.MISSING_REQUIRED_FIELD_OR_ARRAY,
            (stageJsonString("zero_profiles", zeroProfiles) as StudyImportStageResult.Failure).reason
        )

        // Subject id = "general" reserved
        val reservedSubject = buildValidBackupJsonObject().apply {
            getJSONObject("data").getJSONArray("subjects").getJSONObject(1).put("id", "general")
        }.toString()
        assertEquals(
            StudyImportFailureReason.INVALID_OR_DUPLICATE_ID,
            (stageJsonString("general_subject", reservedSubject) as StudyImportStageResult.Failure).reason
        )

        // Duplicate task ID
        val dupTaskId = buildValidBackupJsonObject().apply {
            getJSONObject("data").getJSONArray("tasks").getJSONObject(1).put("id", 101L)
        }.toString()
        assertEquals(
            StudyImportFailureReason.INVALID_OR_DUPLICATE_ID,
            (stageJsonString("dup_task_id", dupTaskId) as StudyImportStageResult.Failure).reason
        )
        assertNoStagedFilesRemain()
    }

    @Test
    fun brokenCrossTableForeignKeysAndChapterCountsAreRejected() = runBlocking {
        // Chapter references missing subject
        val chapterBadSubject = buildValidBackupJsonObject().apply {
            getJSONObject("data").getJSONArray("chapters").getJSONObject(0).put("subjectId", "maths_missing")
        }.toString()
        assertEquals(
            StudyImportFailureReason.INVALID_FOREIGN_KEY,
            (stageJsonString("fk_chapter_sub", chapterBadSubject) as StudyImportStageResult.Failure).reason
        )

        // Task references chapter belonging to a different subject (task subject=chemistry, chapter belongs to physics)
        val taskCrossSubjectChapter = buildValidBackupJsonObject().apply {
            getJSONObject("data").getJSONArray("tasks").getJSONObject(1).put("chapterId", "phy_11_rotational")
        }.toString()
        assertEquals(
            StudyImportFailureReason.INVALID_FOREIGN_KEY,
            (stageJsonString("fk_task_cross_chap", taskCrossSubjectChapter) as StudyImportStageResult.Failure).reason
        )

        // Task references unknown backlog
        val taskBadBacklog = buildValidBackupJsonObject().apply {
            getJSONObject("data").getJSONArray("tasks").getJSONObject(0).put("backlogReferenceId", "missing_backlog")
        }.toString()
        assertEquals(
            StudyImportFailureReason.INVALID_FOREIGN_KEY,
            (stageJsonString("fk_task_backlog", taskBadBacklog) as StudyImportStageResult.Failure).reason
        )

        // StudyLog references unknown task
        val logBadTask = buildValidBackupJsonObject().apply {
            getJSONObject("data").getJSONArray("studyLogs").getJSONObject(0).put("taskId", 9999L)
        }.toString()
        assertEquals(
            StudyImportFailureReason.INVALID_FOREIGN_KEY,
            (stageJsonString("fk_log_task", logBadTask) as StudyImportStageResult.Failure).reason
        )

        // StudyLog references unknown subject (not "general")
        val logBadSubject = buildValidBackupJsonObject().apply {
            getJSONObject("data").getJSONArray("studyLogs").getJSONObject(1).put("subjectId", "biology_missing")
        }.toString()
        assertEquals(
            StudyImportFailureReason.INVALID_FOREIGN_KEY,
            (stageJsonString("fk_log_sub", logBadSubject) as StudyImportStageResult.Failure).reason
        )

        // Subject chapter count mismatch
        val subjectWrongCounts = buildValidBackupJsonObject().apply {
            getJSONObject("data").getJSONArray("subjects").getJSONObject(0).put("totalChapters", 99)
        }.toString()
        assertEquals(
            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
            (stageJsonString("sub_count_mismatch", subjectWrongCounts) as StudyImportStageResult.Failure).reason
        )
        assertNoStagedFilesRemain()
    }

    @Test
    fun recordCountMismatchAndTrailingJsonContentAreRejected() = runBlocking {
        val mismatchedCounts = buildValidBackupJsonObject().apply {
            getJSONObject("recordCounts").put("tasks", 99)
        }.toString()
        assertEquals(
            StudyImportFailureReason.RECORD_COUNT_MISMATCH,
            (stageJsonString("count_mismatch", mismatchedCounts) as StudyImportStageResult.Failure).reason
        )

        val validJson = buildValidBackupJsonObject().toString()
        assertEquals(
            StudyImportFailureReason.TRAILING_JSON_CONTENT,
            (stageJsonString("trailing_obj", "$validJson {\"extra\":1}") as StudyImportStageResult.Failure).reason
        )
        assertEquals(
            StudyImportFailureReason.TRAILING_JSON_CONTENT,
            (stageJsonString("trailing_garbage", "$validJson trailing") as StudyImportStageResult.Failure).reason
        )
        assertNoStagedFilesRemain()
    }

    @Test
    fun exact25MiBFileSucceedsWhile25MiBPlusOneByteFailsEvenWhenMetadataLies() = runBlocking {
        val maxBytes = StudyDataImporter.MAX_BACKUP_BYTES.toInt()
        val baseJson = buildValidBackupJsonObject().toString()
        val baseBytes = baseJson.toByteArray(Charsets.UTF_8)
        // Pad valid JSON whitespace before EOF so exact UTF-8 byte size equals 25 MiB (26,214,400 bytes).
        val exactBytes = ByteArray(maxBytes) { idx ->
            if (idx < baseBytes.size) baseBytes[idx] else ' '.code.toByte()
        }

        val exactUri = TestImportDocumentsProvider.putDocument(
            docId = "exact_25mib",
            displayName = "exact_25mib.json",
            content = exactBytes
        )
        val exactResult = importer.stageAndValidate(context.contentResolver, exactUri)
        assertTrue("Expected PreviewReady at exact 25 MiB, got $exactResult", exactResult is StudyImportStageResult.PreviewReady)
        val preview = (exactResult as StudyImportStageResult.PreviewReady).preview
        assertEquals(StudyDataImporter.MAX_BACKUP_BYTES, preview.byteCount)
        importer.cleanupStagedFile(preview.stagedFile)

        // 25 MiB + 1 byte WITH lying metadata (reported size = 100 bytes) must still fail while streaming!
        val oversizedBytes = ByteArray(maxBytes + 1) { idx ->
            if (idx < baseBytes.size) baseBytes[idx] else ' '.code.toByte()
        }
        val oversizedUri = TestImportDocumentsProvider.putDocument(
            docId = "oversized_lying_size",
            displayName = "oversized.json",
            content = oversizedBytes,
            reportedSizeOverride = 100L
        )
        val oversizedResult = importer.stageAndValidate(context.contentResolver, oversizedUri)
        assertEquals(
            StudyImportFailureReason.FILE_TOO_LARGE,
            (oversizedResult as StudyImportStageResult.Failure).reason
        )
        assertNoStagedFilesRemain()
    }

    @Test
    fun combinedRecordLimit20000AcceptedAnd20001Rejected() = runBlocking {
        fun buildLargeChatBackupBytes(chatCount: Int): ByteArray {
            val base = buildValidBackupJsonObject()
            val fixedCount = 1 + 2 + 3 + 2 + 1 + 2 // 11 non-chat records
            val counts = base.getJSONObject("recordCounts").apply {
                put("chatMessages", chatCount)
            }
            val data = base.getJSONObject("data")
            val sb = StringBuilder(chatCount * 70 + 4096)
            sb.append("""{"formatVersion":1,"formatId":"smartstudy.backup","exportedAt":"2026-03-14T10:15:30Z","exportedAtEpochMillis":1773483330000,"roomSchemaVersion":2,"recordCounts":""")
            sb.append(counts.toString())
            sb.append(""","data":{"userProfiles":""")
            sb.append(data.getJSONArray("userProfiles").toString())
            sb.append(""","subjects":""")
            sb.append(data.getJSONArray("subjects").toString())
            sb.append(""","chapters":""")
            sb.append(data.getJSONArray("chapters").toString())
            sb.append(""","tasks":""")
            sb.append(data.getJSONArray("tasks").toString())
            sb.append(""","backlogs":""")
            sb.append(data.getJSONArray("backlogs").toString())
            sb.append(""","studyLogs":""")
            sb.append(data.getJSONArray("studyLogs").toString())
            sb.append(""","chatMessages":[""")
            for (i in 1..chatCount) {
                if (i > 1) sb.append(',')
                sb.append("""{"id":$i,"role":"user","content":"Q$i","timestamp":1700000000000}""")
            }
            sb.append("]}}")
            assertEquals(fixedCount + chatCount, 11 + chatCount)
            return sb.toString().toByteArray(Charsets.UTF_8)
        }

        val maxAllowedUri = TestImportDocumentsProvider.putDocument(
            docId = "limit_20000",
            displayName = "limit_20000.json",
            content = buildLargeChatBackupBytes(20_000 - 11)
        )
        val okResult = importer.stageAndValidate(context.contentResolver, maxAllowedUri)
        assertTrue("Expected 20,000 records to succeed, got $okResult", okResult is StudyImportStageResult.PreviewReady)
        val preview = (okResult as StudyImportStageResult.PreviewReady).preview
        assertEquals(20_000, preview.recordCounts.totalRecords)
        importer.cleanupStagedFile(preview.stagedFile)

        val overLimitUri = TestImportDocumentsProvider.putDocument(
            docId = "limit_20001",
            displayName = "limit_20001.json",
            content = buildLargeChatBackupBytes(20_001 - 11)
        )
        val tooManyResult = importer.stageAndValidate(context.contentResolver, overLimitUri)
        assertEquals(
            StudyImportFailureReason.TOO_MANY_RECORDS,
            (tooManyResult as StudyImportStageResult.Failure).reason
        )
        assertNoStagedFilesRemain()
    }

    @Test
    fun sha256TamperingAfterStagingIsDetectedEvenIfByteLengthMatches() = runBlocking {
        val validJson = buildValidBackupJsonObject(taskTitle = "Alpha Sprint").toString()
        val uri = TestImportDocumentsProvider.putDocument(
            docId = "tamper_check",
            displayName = "tamper.json",
            content = validJson.toByteArray(Charsets.UTF_8)
        )

        val result = importer.stageAndValidate(context.contentResolver, uri) as StudyImportStageResult.PreviewReady
        val preview = result.preview

        // Mutate staged file with exact same length ("Alpha" -> "Omega")
        val bytes = preview.stagedFile.readBytes()
        val tampered = String(bytes, Charsets.UTF_8).replace("Alpha", "Omega").toByteArray(Charsets.UTF_8)
        assertEquals(bytes.size, tampered.size)
        preview.stagedFile.writeBytes(tampered)

        val integrity = importer.verifyStagedBackupIntegrity(preview)
        assertTrue(integrity is StagedFileIntegrityResult.Failure)
        assertEquals(
            StudyImportFailureReason.SHA256_MISMATCH,
            (integrity as StagedFileIntegrityResult.Failure).reason
        )

        // Deleting the staged file also fails integrity verification
        preview.stagedFile.delete()
        val missingIntegrity = importer.verifyStagedBackupIntegrity(preview)
        assertEquals(
            StudyImportFailureReason.SHA256_MISMATCH,
            (missingIntegrity as StagedFileIntegrityResult.Failure).reason
        )
    }

    @Test
    fun safPermissionVirtualEmptyStreamFailureAndUnsupportedSchemeFailSafely() = runBlocking {
        // Non-content scheme
        val fileResult = importer.stageAndValidate(context.contentResolver, Uri.fromFile(File(cacheRoot, "x.json")))
        assertEquals(
            StudyImportFailureReason.SAF_READ_OR_PERMISSION_ERROR,
            (fileResult as StudyImportStageResult.Failure).reason
        )

        // Virtual document
        val virtualUri = TestImportDocumentsProvider.putDocument(
            docId = "virtual_doc",
            displayName = "virtual.json",
            content = buildValidBackupJsonObject().toString().toByteArray(Charsets.UTF_8),
            flagsOverride = DocumentsContract.Document.FLAG_VIRTUAL_DOCUMENT
        )
        assertEquals(
            StudyImportFailureReason.VIRTUAL_OR_UNREADABLE_SOURCE,
            (importer.stageAndValidate(context.contentResolver, virtualUri) as StudyImportStageResult.Failure).reason
        )

        // Unreadable / permission denied
        val deniedUri = TestImportDocumentsProvider.putDocument(
            docId = "denied_doc",
            displayName = "denied.json",
            content = "{}".toByteArray(Charsets.UTF_8),
            allowRead = false
        )
        assertEquals(
            StudyImportFailureReason.SAF_READ_OR_PERMISSION_ERROR,
            (importer.stageAndValidate(context.contentResolver, deniedUri) as StudyImportStageResult.Failure).reason
        )

        // Empty 0-byte document
        val emptyUri = TestImportDocumentsProvider.putDocument(
            docId = "empty_doc",
            displayName = "empty.json",
            content = ByteArray(0)
        )
        assertEquals(
            StudyImportFailureReason.EMPTY_FILE,
            (importer.stageAndValidate(context.contentResolver, emptyUri) as StudyImportStageResult.Failure).reason
        )

        // Mid-stream IOException
        val midReadFailImporter = StudyDataImporter(
            cacheDir = cacheRoot,
            ioDispatcher = Dispatchers.IO,
            inputStreamWrapper = { input ->
                object : FilterInputStream(input) {
                    var count = 0
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (count > 0) throw IOException("Simulated SAF stream disconnect")
                        count++
                        return super.read(b, off, minOf(len, 16))
                    }
                }
            }
        )
        val okUri = TestImportDocumentsProvider.putDocument(
            docId = "mid_fail_source",
            displayName = "ok.json",
            content = buildValidBackupJsonObject().toString().toByteArray(Charsets.UTF_8)
        )
        val streamFail = midReadFailImporter.stageAndValidate(context.contentResolver, okUri)
        assertEquals(
            StudyImportFailureReason.SAF_READ_OR_PERMISSION_ERROR,
            (streamFail as StudyImportStageResult.Failure).reason
        )

        // Metadata reports > 25 MiB: rejected before staging copy
        val hugeMetadataUri = TestImportDocumentsProvider.putDocument(
            docId = "huge_meta_doc",
            displayName = "huge.json",
            content = buildValidBackupJsonObject().toString().toByteArray(Charsets.UTF_8),
            reportedSizeOverride = StudyDataImporter.MAX_BACKUP_BYTES + 1L
        )
        assertEquals(
            StudyImportFailureReason.FILE_TOO_LARGE,
            (importer.stageAndValidate(context.contentResolver, hugeMetadataUri) as StudyImportStageResult.Failure).reason
        )
        assertNoStagedFilesRemain()
    }

    @Test
    fun malformedJsonAndOversizedStringFieldFailSafelyWithoutRetainingTempFiles() = runBlocking {
        // Malformed syntax (truncated JSON)
        val truncatedRes = stageJsonString("truncated_json", """{"formatVersion":1,"formatId":"smartstudy.backup"""")
        assertEquals(
            StudyImportFailureReason.MALFORMED_JSON,
            (truncatedRes as StudyImportStageResult.Failure).reason
        )

        // Non-object root (array)
        val arrayRootRes = stageJsonString("array_root", "[1, 2, 3]")
        assertEquals(
            StudyImportFailureReason.MALFORMED_JSON,
            (arrayRootRes as StudyImportStageResult.Failure).reason
        )

        // Oversized string field (40,000 chars > 32,768 max chat content bound) rejected via bounded streaming reader
        val hugeContent = "a".repeat(40_000)
        val oversizedFieldObj = buildValidBackupJsonObject().apply {
            getJSONObject("data").getJSONArray("chatMessages").getJSONObject(0).put("content", hugeContent)
        }.toString()
        val oversizedFieldRes = stageJsonString("oversized_string_field", oversizedFieldObj)
        assertEquals(
            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
            (oversizedFieldRes as StudyImportStageResult.Failure).reason
        )
        assertNoStagedFilesRemain()
    }

    @Test
    fun coroutineCancellationAndCooperativeCancellationCleanUpIncompleteStagedFiles() = runBlocking {
        val validBytes = buildValidBackupJsonObject().toString().toByteArray(Charsets.UTF_8)
        val uri = TestImportDocumentsProvider.putDocument(
            docId = "cancel_source",
            displayName = "cancel.json",
            content = validBytes
        )

        // 1. Cooperative cancellation mid-copy
        val cancelFlag = AtomicBoolean(false)
        val coopImporter = StudyDataImporter(
            cacheDir = cacheRoot,
            ioDispatcher = Dispatchers.IO,
            inputStreamWrapper = { input ->
                object : FilterInputStream(input) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        cancelFlag.set(true)
                        return super.read(b, off, minOf(len, 16))
                    }
                }
            }
        )
        val coopResult = coopImporter.stageAndValidate(
            contentResolver = context.contentResolver,
            sourceUri = uri,
            isCancelled = { cancelFlag.get() }
        )
        assertTrue(coopResult is StudyImportStageResult.Cancelled)
        assertNoStagedFilesRemain()

        // 2. Structured coroutine cancellation during stream copy
        val startedGate = CompletableDeferred<Unit>()
        val blockerGate = CompletableDeferred<Unit>()
        val jobImporter = StudyDataImporter(
            cacheDir = cacheRoot,
            ioDispatcher = Dispatchers.IO,
            inputStreamWrapper = { input ->
                object : FilterInputStream(input) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        startedGate.complete(Unit)
                        while (!blockerGate.isCompleted) {
                            Thread.sleep(5)
                        }
                        return super.read(b, off, len)
                    }
                }
            }
        )
        val job = launch {
            jobImporter.stageAndValidate(context.contentResolver, uri)
        }
        startedGate.await()
        job.cancel()
        blockerGate.complete(Unit)
        job.join()

        assertTrue(job.isCancelled)
        assertNoStagedFilesRemain()
    }

    @Test
    fun safDocumentsProviderRuntimeExceptionOnOpenAndMidReadFailsSafelyAndCleansUp() = runBlocking {
        // 1. DocumentsProvider throws RuntimeException during openDocument()
        val openCrashUri = TestImportDocumentsProvider.putDocument(
            docId = "provider_open_crash",
            displayName = "crash_open.json",
            content = buildValidBackupJsonObject().toString().toByteArray(Charsets.UTF_8),
            throwRuntimeOnOpen = true
        )
        val openCrashRes = importer.stageAndValidate(context.contentResolver, openCrashUri)
        assertTrue("Expected Failure on openDocument RuntimeException, got $openCrashRes", openCrashRes is StudyImportStageResult.Failure)
        assertEquals(
            StudyImportFailureReason.SAF_READ_OR_PERMISSION_ERROR,
            (openCrashRes as StudyImportStageResult.Failure).reason
        )
        assertNoStagedFilesRemain()

        // 2. DocumentsProvider URI backed by a stream that throws RuntimeException mid-read
        val validBytes = buildValidBackupJsonObject().toString().toByteArray(Charsets.UTF_8)
        val midReadUri = TestImportDocumentsProvider.putDocument(
            docId = "provider_mid_read_crash",
            displayName = "crash_mid_read.json",
            content = validBytes
        )
        Shadows.shadowOf(context.contentResolver).registerInputStream(
            midReadUri,
            object : InputStream() {
                private var offset = 0
                override fun read(): Int {
                    val buf = ByteArray(1)
                    val n = read(buf, 0, 1)
                    return if (n <= 0) -1 else (buf[0].toInt() and 0xFF)
                }

                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (offset >= 32) {
                        throw IllegalStateException("Simulated DocumentsProvider runtime error mid-read")
                    }
                    val toCopy = minOf(len, 32 - offset)
                    System.arraycopy(validBytes, offset, b, off, toCopy)
                    offset += toCopy
                    return toCopy
                }
            }
        )
        val midReadRes = importer.stageAndValidate(context.contentResolver, midReadUri)
        assertTrue("Expected Failure on mid-read RuntimeException, got $midReadRes", midReadRes is StudyImportStageResult.Failure)
        assertEquals(
            StudyImportFailureReason.SAF_READ_OR_PERMISSION_ERROR,
            (midReadRes as StudyImportStageResult.Failure).reason
        )
        assertNoStagedFilesRemain()

        // 3. CancellationException thrown during read() must still propagate cleanly and clean up staged file
        val cancelStreamImporter = StudyDataImporter(
            cacheDir = cacheRoot,
            ioDispatcher = Dispatchers.IO,
            inputStreamWrapper = { input ->
                object : FilterInputStream(input) {
                    var reads = 0
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (reads++ > 0) throw CancellationException("Mid-stream coroutine cancel")
                        return super.read(b, off, minOf(len, 16))
                    }
                }
            }
        )
        val okUri = TestImportDocumentsProvider.putDocument(
            docId = "cancel_propagation_source",
            displayName = "ok.json",
            content = validBytes
        )
        var propagatedCancel: CancellationException? = null
        try {
            cancelStreamImporter.stageAndValidate(context.contentResolver, okUri)
        } catch (ce: CancellationException) {
            propagatedCancel = ce
        }
        assertNotNull("CancellationException must not be converted into Failure", propagatedCancel)
        assertNoStagedFilesRemain()
    }

    @Test
    fun validMultibyteUtf8EscapesAndSurrogatePairsDecodeAccurately() = runBlocking {
        // Test all supported JSON escapes + BMP Unicode escape + escaped surrogate pairs
        val marker = "__DISPLAY_NAME_MARKER__"
        val baseJson = buildValidBackupJsonObject().toString()
        val rawEscapedLiteral = """\"\\\/\b\f\n\r\t\u0041 \u0905\u20B9 \uD83D\uDE80 \uD83C\uDDEE\uD83C\uDDF3"""
        val escapedJson = baseJson.replace(
            """"displayName":"Restored Aspirant"""",
            """"displayName":"$rawEscapedLiteral""""
        )
        val escapedRes = stageJsonString("valid_escapes_surrogates", escapedJson)
        assertTrue("Expected PreviewReady for escapes & surrogates, got $escapedRes", escapedRes is StudyImportStageResult.PreviewReady)
        val escapedPreview = (escapedRes as StudyImportStageResult.PreviewReady).preview
        assertEquals(
            "\"\\/\b\u000C\n\r\tA \u0905\u20B9 🚀 🇮🇳",
            escapedPreview.profileSummary.displayName
        )
        importer.cleanupStagedFile(escapedPreview.stagedFile)

        // Test raw valid 2-byte, 3-byte, 4-byte UTF-8 plus legitimate UTF-8 U+FFFD (EF BF BD)
        val utf8TemplateBytes = baseJson.replace(
            """"displayName":"Restored Aspirant"""",
            """"displayName":"$marker""""
        ).toByteArray(Charsets.UTF_8)
        val markerBytes = marker.toByteArray(Charsets.UTF_8)
        val validRawUtf8Payload = byteArrayOf(
            // "é" (U+00E9, 2-byte UTF-8)
            0xC3.toByte(), 0xA9.toByte(),
            // "अ" (U+0905, 3-byte UTF-8)
            0xE0.toByte(), 0xA4.toByte(), 0x85.toByte(),
            // "₹" (U+20B9, 3-byte UTF-8)
            0xE2.toByte(), 0x82.toByte(), 0xB9.toByte(),
            // "🚀" (U+1F680, 4-byte UTF-8)
            0xF0.toByte(), 0x9F.toByte(), 0x9A.toByte(), 0x80.toByte(),
            // Valid UTF-8 encoding of U+FFFD (EF BF BD)
            0xEF.toByte(), 0xBF.toByte(), 0xBD.toByte()
        )
        val rawUtf8Bytes = spliceMarkerBytes(utf8TemplateBytes, markerBytes, validRawUtf8Payload)
        val rawUri = TestImportDocumentsProvider.putDocument(
            docId = "valid_raw_utf8",
            displayName = "valid_raw_utf8.json",
            content = rawUtf8Bytes
        )
        val rawRes = importer.stageAndValidate(context.contentResolver, rawUri)
        assertTrue("Expected PreviewReady for raw multibyte UTF-8, got $rawRes", rawRes is StudyImportStageResult.PreviewReady)
        val rawPreview = (rawRes as StudyImportStageResult.PreviewReady).preview
        assertEquals("éअ₹🚀\uFFFD", rawPreview.profileSummary.displayName)
        importer.cleanupStagedFile(rawPreview.stagedFile)
        assertNoStagedFilesRemain()
    }

    @Test
    fun malformedUtf8ByteSequencesAndInvalidSurrogatesAndEscapesAreRejectedStrictly() = runBlocking {
        val marker = "__RAW_BYTES_MARKER__"
        val baseJson = buildValidBackupJsonObject().toString()
        val templateBytes = baseJson.replace(
            """"displayName":"Restored Aspirant"""",
            """"displayName":"$marker""""
        ).toByteArray(Charsets.UTF_8)
        val markerBytes = marker.toByteArray(Charsets.UTF_8)

        val invalidByteSequences: List<Pair<String, ByteArray>> = listOf(
            "lone_continuation" to byteArrayOf(0x80.toByte()),
            "invalid_leading_0xff" to byteArrayOf(0xFF.toByte()),
            "overlong_2byte_slash" to byteArrayOf(0xC0.toByte(), 0xAF.toByte()),
            "overlong_3byte_slash" to byteArrayOf(0xE0.toByte(), 0x80.toByte(), 0xAF.toByte()),
            "overlong_4byte" to byteArrayOf(0xF0.toByte(), 0x80.toByte(), 0x80.toByte(), 0xAF.toByte()),
            "truncated_3byte_before_quote" to byteArrayOf(0xE2.toByte(), 0x82.toByte()),
            "utf8_encoded_surrogate_d800" to byteArrayOf(0xED.toByte(), 0xA0.toByte(), 0x80.toByte()),
            "above_max_unicode_110000" to byteArrayOf(0xF4.toByte(), 0x90.toByte(), 0x80.toByte(), 0x80.toByte()),
            "unescaped_nul" to byteArrayOf('A'.code.toByte(), 0x00.toByte(), 'B'.code.toByte()),
            "unescaped_newline" to byteArrayOf('A'.code.toByte(), 0x0A.toByte(), 'B'.code.toByte()),
            "unescaped_tab" to byteArrayOf('A'.code.toByte(), 0x09.toByte(), 'B'.code.toByte())
        )

        invalidByteSequences.forEach { (caseName, payloadBytes) ->
            val spliced = spliceMarkerBytes(templateBytes, markerBytes, payloadBytes)
            val uri = TestImportDocumentsProvider.putDocument(
                docId = "bad_bytes_$caseName",
                displayName = "$caseName.json",
                content = spliced
            )
            val res = importer.stageAndValidate(context.contentResolver, uri)
            assertTrue("Expected Failure for $caseName, got $res", res is StudyImportStageResult.Failure)
            assertEquals(
                "Expected MALFORMED_JSON for $caseName",
                StudyImportFailureReason.MALFORMED_JSON,
                (res as StudyImportStageResult.Failure).reason
            )
        }

        val invalidStringLiterals = listOf(
            "lone_high_surrogate" to """\uD83D""",
            "high_surrogate_then_ascii" to """\uD83Da""",
            "high_surrogate_then_newline_escape" to """\uD83D\n""",
            "high_surrogate_then_bmp_escape" to """\uD83D\u0041""",
            "two_high_surrogates" to """\uD83D\uD83D""",
            "lone_low_surrogate" to """\uDE80""",
            "reversed_surrogate_pair" to """\uDE80\uD83D""",
            "invalid_escape_x" to """hello\x41""",
            "incomplete_unicode_escape" to """hello\u12""",
            "invalid_unicode_hex" to """hello\u123G"""
        )

        invalidStringLiterals.forEach { (caseName, rawLiteral) ->
            val mutatedJson = baseJson.replace(
                """"displayName":"Restored Aspirant"""",
                """"displayName":"$rawLiteral""""
            )
            val res = stageJsonString("bad_lit_$caseName", mutatedJson)
            assertTrue("Expected Failure for $caseName, got $res", res is StudyImportStageResult.Failure)
            assertEquals(
                "Expected MALFORMED_JSON for $caseName",
                StudyImportFailureReason.MALFORMED_JSON,
                (res as StudyImportStageResult.Failure).reason
            )
        }
        assertNoStagedFilesRemain()
    }

    @Test
    fun chatContentCharacterLimit32768AndSurrogatePairAccountingAreEnforced() = runBlocking {
        val baseJson = buildValidBackupJsonObject().toString()
        val targetSnippet = """"content":"How do I find moment of inertia of a hollow cone?""""

        fun withRawChatContentLiteral(rawLiteralInsideQuotes: String): String {
            return baseJson.replace(targetSnippet, """"content":"$rawLiteralInsideQuotes"""")
        }

        // Exact 32,768 ASCII chars succeeds
        val exactAscii = stageJsonString("chat_32768_ok", withRawChatContentLiteral("a".repeat(32_768)))
        assertTrue("Expected 32,768 chars to succeed, got $exactAscii", exactAscii is StudyImportStageResult.PreviewReady)
        importer.cleanupStagedFile((exactAscii as StudyImportStageResult.PreviewReady).preview.stagedFile)

        // 32,769 ASCII chars rejected
        val overAscii = stageJsonString("chat_32769_fail", withRawChatContentLiteral("a".repeat(32_769)))
        assertEquals(
            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
            (overAscii as StudyImportStageResult.Failure).reason
        )

        // 32,766 ASCII + raw UTF-8 emoji "🚀" (2 UTF-16 chars) = 32,768 -> succeeds
        val exactRawSurrogate = stageJsonString("chat_raw_surr_ok", withRawChatContentLiteral("a".repeat(32_766) + "🚀"))
        assertTrue("Expected 32,766 + 🚀 (32,768 UTF-16 chars) to succeed, got $exactRawSurrogate", exactRawSurrogate is StudyImportStageResult.PreviewReady)
        importer.cleanupStagedFile((exactRawSurrogate as StudyImportStageResult.PreviewReady).preview.stagedFile)

        // 32,767 ASCII + raw UTF-8 emoji "🚀" (2 UTF-16 chars) = 32,769 -> rejected
        val overRawSurrogate = stageJsonString("chat_raw_surr_fail", withRawChatContentLiteral("a".repeat(32_767) + "🚀"))
        assertEquals(
            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
            (overRawSurrogate as StudyImportStageResult.Failure).reason
        )

        // 32,766 ASCII + escaped surrogate pair "\uD83D\uDE80" (2 UTF-16 chars) = 32,768 -> succeeds
        val exactEscapedSurrogate = stageJsonString("chat_esc_surr_ok", withRawChatContentLiteral("a".repeat(32_766) + """\uD83D\uDE80"""))
        assertTrue("Expected 32,766 + \\uD83D\\uDE80 to succeed, got $exactEscapedSurrogate", exactEscapedSurrogate is StudyImportStageResult.PreviewReady)
        importer.cleanupStagedFile((exactEscapedSurrogate as StudyImportStageResult.PreviewReady).preview.stagedFile)

        // 32,767 ASCII + escaped surrogate pair "\uD83D\uDE80" (2 UTF-16 chars) = 32,769 -> rejected
        val overEscapedSurrogate = stageJsonString("chat_esc_surr_fail", withRawChatContentLiteral("a".repeat(32_767) + """\uD83D\uDE80"""))
        assertEquals(
            StudyImportFailureReason.INVALID_ENUM_OR_FIELD_VALUE,
            (overEscapedSurrogate as StudyImportStageResult.Failure).reason
        )

        assertNoStagedFilesRemain()
    }

    @Test
    fun verifyStagedBackupIntegrityRejectsFilesOutsideImportsCacheDir() = runBlocking {
        val validJson = buildValidBackupJsonObject().toString()
        val res = stageJsonString("outside_cache_check", validJson) as StudyImportStageResult.PreviewReady
        val preview = res.preview

        // Copy exact bytes + matching SHA-256 to a file outside <cacheDir>/imports/
        val siblingFile = File(cacheRoot, "sibling_outside.json").apply {
            writeBytes(preview.stagedFile.readBytes())
        }
        val outsideResult = importer.verifyStagedBackupIntegrity(preview.copy(stagedFile = siblingFile))
        assertTrue(outsideResult is StagedFileIntegrityResult.Failure)
        assertEquals(
            StudyImportFailureReason.SHA256_MISMATCH,
            (outsideResult as StagedFileIntegrityResult.Failure).reason
        )

        // Parent traversal path outside imports/
        val traversalFile = File(importsDir(), "../sibling_outside.json")
        val traversalResult = importer.verifyStagedBackupIntegrity(preview.copy(stagedFile = traversalFile))
        assertTrue(traversalResult is StagedFileIntegrityResult.Failure)
        assertEquals(
            StudyImportFailureReason.SHA256_MISMATCH,
            (traversalResult as StagedFileIntegrityResult.Failure).reason
        )

        // Directory itself
        val dirResult = importer.verifyStagedBackupIntegrity(preview.copy(stagedFile = importsDir()))
        assertTrue(dirResult is StagedFileIntegrityResult.Failure)
        assertEquals(
            StudyImportFailureReason.SHA256_MISMATCH,
            (dirResult as StagedFileIntegrityResult.Failure).reason
        )

        importer.cleanupStagedFile(preview.stagedFile)
        assertNoStagedFilesRemain()
    }

    @Test
    fun concurrentStagingOperationsProduceIndependentFilesAndIsolatedCleanup() = runBlocking {
        val bytesOne = buildValidBackupJsonObject(taskTitle = "Concurrent Task One").toString().toByteArray(Charsets.UTF_8)
        val bytesTwo = buildValidBackupJsonObject(taskTitle = "Concurrent Task Two").toString().toByteArray(Charsets.UTF_8)
        val invalidBytes = """{"formatVersion":1,"formatId":"wrong.id"}""".toByteArray(Charsets.UTF_8)

        val uriOne = TestImportDocumentsProvider.putDocument("concurrent_1", "c1.json", bytesOne)
        val uriTwo = TestImportDocumentsProvider.putDocument("concurrent_2", "c2.json", bytesTwo)
        val uriInvalid = TestImportDocumentsProvider.putDocument("concurrent_invalid", "bad.json", invalidBytes)

        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val gatedCount = AtomicInteger(0)

        val overlappingImporter = StudyDataImporter(
            cacheDir = cacheRoot,
            ioDispatcher = Dispatchers.IO,
            inputStreamWrapper = { input ->
                val callIndex = gatedCount.incrementAndGet()
                if (callIndex == 1) {
                    object : FilterInputStream(input) {
                        var paused = false
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            if (!paused) {
                                paused = true
                                firstStarted.complete(Unit)
                                runBlocking { releaseFirst.await() }
                            }
                            return super.read(b, off, len)
                        }
                    }
                } else {
                    input
                }
            }
        )

        val deferred1 = async { overlappingImporter.stageAndValidate(context.contentResolver, uriOne) }
        firstStarted.await()
        val deferred2 = async { overlappingImporter.stageAndValidate(context.contentResolver, uriTwo) }
        val deferredBad = async { overlappingImporter.stageAndValidate(context.contentResolver, uriInvalid) }
        releaseFirst.complete(Unit)

        val res1 = deferred1.await()
        val res2 = deferred2.await()
        val resBad = deferredBad.await()

        assertTrue("First concurrent import failed: $res1", res1 is StudyImportStageResult.PreviewReady)
        assertTrue("Second concurrent import failed: $res2", res2 is StudyImportStageResult.PreviewReady)
        assertTrue("Invalid concurrent import should fail: $resBad", resBad is StudyImportStageResult.Failure)

        val preview1 = (res1 as StudyImportStageResult.PreviewReady).preview
        val preview2 = (res2 as StudyImportStageResult.PreviewReady).preview

        assertNotEquals(preview1.stagedFile.canonicalPath, preview2.stagedFile.canonicalPath)
        assertEquals(importsDir().canonicalPath, preview1.stagedFile.parentFile?.canonicalPath)
        assertEquals(importsDir().canonicalPath, preview2.stagedFile.parentFile?.canonicalPath)

        // Failing 3rd operation cleaned up only its own file; both valid staged files remain verifiable
        assertEquals(2, importsDir().listFiles()?.size ?: 0)
        assertTrue(importer.verifyStagedBackupIntegrity(preview1) is StagedFileIntegrityResult.Verified)
        assertTrue(importer.verifyStagedBackupIntegrity(preview2) is StagedFileIntegrityResult.Verified)

        importer.cleanupStagedFile(preview1.stagedFile)
        assertEquals(1, importsDir().listFiles()?.size ?: 0)
        assertTrue(importer.verifyStagedBackupIntegrity(preview2) is StagedFileIntegrityResult.Verified)

        importer.cleanupStagedFile(preview2.stagedFile)
        assertNoStagedFilesRemain()
    }

    @Test
    fun cooperativeCancellationDuringJsonValidationCleansUpCompleteStagedFile() = runBlocking {
        val validBytes = buildValidBackupJsonObject().toString().toByteArray(Charsets.UTF_8)
        val uri = TestImportDocumentsProvider.putDocument(
            docId = "cancel_during_json",
            displayName = "cancel_json.json",
            content = validBytes
        )

        val streamCopyEofReached = AtomicBoolean(false)
        val jsonCancelCheckCounter = AtomicInteger(0)

        val jsonPhaseCancelImporter = StudyDataImporter(
            cacheDir = cacheRoot,
            ioDispatcher = Dispatchers.IO,
            inputStreamWrapper = { input ->
                object : FilterInputStream(input) {
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        val n = super.read(b, off, len)
                        if (n < 0) {
                            streamCopyEofReached.set(true)
                        }
                        return n
                    }
                }
            }
        )

        val result = jsonPhaseCancelImporter.stageAndValidate(
            contentResolver = context.contentResolver,
            sourceUri = uri,
            isCancelled = {
                streamCopyEofReached.get() && jsonCancelCheckCounter.incrementAndGet() >= 5
            }
        )

        assertTrue("Expected Cancelled during JSON validation phase, got $result", result is StudyImportStageResult.Cancelled)
        assertTrue("Stream copy must have finished before JSON-phase cancellation fired", streamCopyEofReached.get())
        assertTrue("Cancellation check must have fired inside JSON validation", jsonCancelCheckCounter.get() >= 5)
        assertNoStagedFilesRemain()
    }

    private fun spliceMarkerBytes(template: ByteArray, marker: ByteArray, replacement: ByteArray): ByteArray {
        var matchIndex = -1
        for (i in 0..(template.size - marker.size)) {
            var matched = true
            for (j in marker.indices) {
                if (template[i + j] != marker[j]) {
                    matched = false
                    break
                }
            }
            if (matched) {
                matchIndex = i
                break
            }
        }
        assertTrue("Marker not found in template", matchIndex >= 0)
        val out = ByteArray(template.size - marker.size + replacement.size)
        System.arraycopy(template, 0, out, 0, matchIndex)
        System.arraycopy(replacement, 0, out, matchIndex, replacement.size)
        System.arraycopy(
            template,
            matchIndex + marker.size,
            out,
            matchIndex + replacement.size,
            template.size - (matchIndex + marker.size)
        )
        return out
    }

    private suspend fun com.example.data.db.BacklogDao.getAllLogsOrNullCompat(): List<BacklogEntity> {
        // Helper via writable DB snapshot not altering any data; use raw query count/entity comparison
        val result = mutableListOf<BacklogEntity>()
        database.openHelper.readableDatabase.query("SELECT * FROM backlogs ORDER BY id ASC").use { c ->
            while (c.moveToNext()) {
                result.add(
                    BacklogEntity(
                        id = c.getString(c.getColumnIndexOrThrow("id")),
                        subjectId = c.getString(c.getColumnIndexOrThrow("subjectId")),
                        chapterName = c.getString(c.getColumnIndexOrThrow("chapterName")),
                        topicTitle = c.getString(c.getColumnIndexOrThrow("topicTitle")),
                        urgency = c.getString(c.getColumnIndexOrThrow("urgency")),
                        difficulty = c.getString(c.getColumnIndexOrThrow("difficulty")),
                        estimatedHoursToClear = c.getFloat(c.getColumnIndexOrThrow("estimatedHoursToClear")),
                        recoveredHours = c.getFloat(c.getColumnIndexOrThrow("recoveredHours")),
                        status = c.getString(c.getColumnIndexOrThrow("status")),
                        scheduledRecoveryDate = c.getColumnIndexOrThrow("scheduledRecoveryDate").let {
                            if (c.isNull(it)) null else c.getString(it)
                        },
                        createdReason = c.getString(c.getColumnIndexOrThrow("createdReason")),
                        createdAt = c.getLong(c.getColumnIndexOrThrow("createdAt"))
                    )
                )
            }
        }
        return result
    }

    private fun ByteArray.sha256Hex(): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(this)
        return digest.joinToString("") { "%02x".format(it) }
    }

    private data class SeededSnapshot(
        val profile: UserProfileEntity,
        val subjects: List<SubjectEntity>,
        val chapters: List<ChapterEntity>,
        val tasks: List<TaskEntity>,
        val backlogs: List<BacklogEntity>,
        val logs: List<StudyLogEntity>,
        val chats: List<ChatMessageEntity>
    )

    companion object {
        const val TEST_IMPORT_SAF_AUTHORITY = "com.example.test.import.documents"
    }

    class TestImportDocumentsProvider : DocumentsProvider() {

        data class DocEntry(
            val docId: String,
            val displayName: String,
            val file: File,
            val allowRead: Boolean,
            val reportedSizeOverride: Long?,
            val flagsOverride: Int?,
            val throwRuntimeOnOpen: Boolean = false
        )

        override fun onCreate(): Boolean = true

        override fun queryRoots(projection: Array<out String>?): Cursor {
            return MatrixCursor(projection ?: arrayOf(DocumentsContract.Root.COLUMN_ROOT_ID))
        }

        override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
            val entry = entries[documentId] ?: throw FileNotFoundException("Missing doc $documentId")
            val cols = projection ?: arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                OpenableColumns.DISPLAY_NAME,
                OpenableColumns.SIZE,
                DocumentsContract.Document.COLUMN_FLAGS,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            )
            val cursor = MatrixCursor(cols)
            val row = Array<Any?>(cols.size) { index ->
                when (cols[index]) {
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID -> entry.docId
                    OpenableColumns.DISPLAY_NAME -> entry.displayName
                    OpenableColumns.SIZE -> entry.reportedSizeOverride ?: entry.file.length()
                    DocumentsContract.Document.COLUMN_FLAGS -> entry.flagsOverride ?: 0
                    DocumentsContract.Document.COLUMN_MIME_TYPE -> "application/json"
                    else -> null
                }
            }
            cursor.addRow(row)
            return cursor
        }

        override fun queryChildDocuments(
            parentDocumentId: String?,
            projection: Array<out String>?,
            sortOrder: String?
        ): Cursor {
            return MatrixCursor(projection ?: arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID))
        }

        override fun openDocument(
            documentId: String,
            mode: String,
            signal: CancellationSignal?
        ): ParcelFileDescriptor {
            val entry = entries[documentId] ?: throw FileNotFoundException("Missing doc $documentId")
            if (mode.contains("w")) {
                throw SecurityException("Import provider never expects write mode")
            }
            if (!entry.allowRead) {
                throw SecurityException("Read permission denied for document $documentId")
            }
            if (entry.throwRuntimeOnOpen) {
                throw IllegalStateException("Simulated DocumentsProvider runtime failure for $documentId")
            }
            return ParcelFileDescriptor.open(entry.file, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        companion object {
            private val entries = ConcurrentHashMap<String, DocEntry>()
            private val rootDir: File by lazy {
                File(
                    ApplicationProvider.getApplicationContext<Context>().cacheDir,
                    "test_import_saf_provider_files"
                ).apply { mkdirs() }
            }

            fun reset() {
                entries.values.forEach { it.file.delete() }
                entries.clear()
            }

            fun putDocument(
                docId: String,
                displayName: String,
                content: ByteArray,
                allowRead: Boolean = true,
                reportedSizeOverride: Long? = null,
                flagsOverride: Int? = null,
                throwRuntimeOnOpen: Boolean = false
            ): Uri {
                val file = File(rootDir, "$docId.json").apply {
                    parentFile?.mkdirs()
                    writeBytes(content)
                }
                entries[docId] = DocEntry(
                    docId = docId,
                    displayName = displayName,
                    file = file,
                    allowRead = allowRead,
                    reportedSizeOverride = reportedSizeOverride,
                    flagsOverride = flagsOverride,
                    throwRuntimeOnOpen = throwRuntimeOnOpen
                )
                return DocumentsContract.buildDocumentUri(TEST_IMPORT_SAF_AUTHORITY, docId)
            }

            fun getBackingFile(docId: String): File? = entries[docId]?.file
        }
    }
}

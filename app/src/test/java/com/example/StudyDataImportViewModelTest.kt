package com.example

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.ProviderInfo
import android.content.pm.ResolveInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.database.sqlite.SQLiteConstraintException
import android.database.sqlite.SQLiteFullException
import android.database.sqlite.SQLiteTransactionListener
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.room.Room
import androidx.room.withTransaction
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.data.db.AppDatabase
import com.example.data.db.DatabaseCoordinatorRegistry
import com.example.data.db.ImportBeginResult
import com.example.data.db.MutationResult
import com.example.data.export.ExportBacklog
import com.example.data.export.ExportChapter
import com.example.data.export.ExportChatMessage
import com.example.data.export.ExportRecordCounts
import com.example.data.export.ExportStudyLog
import com.example.data.export.ExportSubject
import com.example.data.export.ExportTablesData
import com.example.data.export.ExportTask
import com.example.data.export.ExportUserProfile
import com.example.data.export.StudyDataExportDocument
import com.example.data.export.StudyDataExporter
import com.example.data.export.StudyDataImporter
import com.example.data.export.StudyExportResult
import com.example.data.export.StudyImportFailureReason
import com.example.data.model.BacklogEntity
import com.example.data.model.ChapterEntity
import com.example.data.model.ChatMessageEntity
import com.example.data.model.StudyLogEntity
import com.example.data.model.SubjectEntity
import com.example.data.model.TaskEntity
import com.example.data.model.UserProfileEntity
import com.example.data.repository.StudyRepository
import com.example.viewmodel.StudyImportUiState
import com.example.viewmodel.StudyViewModel
import com.squareup.moshi.Moshi
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileNotFoundException
import java.time.LocalDate
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import com.example.data.db.ImportPhase

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = Application::class)
class StudyDataImportViewModelTest {

    private lateinit var app: Application
    private lateinit var importsCacheDir: File
    private val openDatabases = mutableListOf<AppDatabase>()
    private val moshi = Moshi.Builder().build()

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        importsCacheDir = File(app.cacheDir, StudyDataImporter.IMPORTS_CACHE_DIR_NAME)
        importsCacheDir.deleteRecursively()
        VmTestSafDocumentsProvider.reset()
        registerSafProvider()
    }

    @After
    fun tearDown() {
        openDatabases.forEach { db -> runCatching { db.close() } }
        openDatabases.clear()
        importsCacheDir.deleteRecursively()
        VmTestSafDocumentsProvider.reset()
    }

    private class TransactionLifecycleHooks(
        val armed: AtomicBoolean = AtomicBoolean(false),
        val onBeforeSetTransactionSuccessful: (() -> Unit)? = null
    )

    private class HookedOpenHelperFactory(
        private val hooks: TransactionLifecycleHooks
    ) : SupportSQLiteOpenHelper.Factory {
        private val delegateFactory = FrameworkSQLiteOpenHelperFactory()

        override fun create(configuration: SupportSQLiteOpenHelper.Configuration): SupportSQLiteOpenHelper {
            val delegateHelper = delegateFactory.create(configuration)
            return HookedOpenHelper(delegateHelper, hooks)
        }
    }

    private class HookedOpenHelper(
        private val delegate: SupportSQLiteOpenHelper,
        private val hooks: TransactionLifecycleHooks
    ) : SupportSQLiteOpenHelper by delegate {
        private val wrappedDatabases =
            Collections.synchronizedMap(IdentityHashMap<SupportSQLiteDatabase, SupportSQLiteDatabase>())

        override val writableDatabase: SupportSQLiteDatabase
            get() = wrap(delegate.writableDatabase)

        override val readableDatabase: SupportSQLiteDatabase
            get() = wrap(delegate.readableDatabase)

        private fun wrap(raw: SupportSQLiteDatabase): SupportSQLiteDatabase =
            wrappedDatabases.getOrPut(raw) { HookedSQLiteDatabase(raw, hooks) }
    }

    private class HookedSQLiteDatabase(
        private val delegate: SupportSQLiteDatabase,
        private val hooks: TransactionLifecycleHooks
    ) : SupportSQLiteDatabase by delegate {

        private val txDepth = ThreadLocal.withInitial { 0 }

        private fun pushTx() {
            txDepth.set((txDepth.get() ?: 0) + 1)
        }

        private fun popTx() {
            val current = txDepth.get() ?: 0
            txDepth.set((current - 1).coerceAtLeast(0))
        }

        override fun beginTransaction() {
            delegate.beginTransaction()
            pushTx()
        }

        override fun beginTransactionNonExclusive() {
            delegate.beginTransactionNonExclusive()
            pushTx()
        }

        override fun beginTransactionReadOnly() {
            delegate.beginTransactionReadOnly()
            pushTx()
        }

        override fun beginTransactionWithListener(transactionListener: SQLiteTransactionListener) {
            delegate.beginTransactionWithListener(transactionListener)
            pushTx()
        }

        override fun beginTransactionWithListenerNonExclusive(transactionListener: SQLiteTransactionListener) {
            delegate.beginTransactionWithListenerNonExclusive(transactionListener)
            pushTx()
        }

        override fun beginTransactionWithListenerReadOnly(transactionListener: SQLiteTransactionListener) {
            delegate.beginTransactionWithListenerReadOnly(transactionListener)
            pushTx()
        }

        override fun setTransactionSuccessful() {
            if ((txDepth.get() ?: 0) == 1 && hooks.armed.get()) {
                hooks.onBeforeSetTransactionSuccessful?.invoke()
            }
            delegate.setTransactionSuccessful()
        }

        override fun endTransaction() {
            popTx()
            delegate.endTransaction()
        }
    }

    private fun createDatabase(hooks: TransactionLifecycleHooks? = null): AppDatabase {
        val builder = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(Executors.newFixedThreadPool(4))
            .setTransactionExecutor(Executors.newFixedThreadPool(4))
        if (hooks != null) {
            builder.openHelperFactory(HookedOpenHelperFactory(hooks))
        }
        return builder.build().also { openDatabases.add(it) }
    }

    private class TrackingIoDispatcher : CoroutineDispatcher() {
        private val dispatchSeq = AtomicInteger(0)
        private val dispatchFinished = Channel<Unit>(Channel.UNLIMITED)

        @Volatile
        var onBeforeDispatch: (suspend (dispatchNumber: Int) -> Unit)? = null

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            val number = dispatchSeq.incrementAndGet()
            Dispatchers.IO.dispatch(context) {
                try {
                    val hook = onBeforeDispatch
                    if (hook != null) {
                        runBlocking { hook(number) }
                    }
                    block.run()
                } finally {
                    dispatchFinished.trySend(Unit)
                }
            }
        }

        suspend fun awaitNextDispatchCompleted() {
            withTimeout(5_000L) {
                dispatchFinished.receive()
            }
        }
    }

    private suspend fun pumpUntil(
        mainDispatcher: TestDispatcher,
        @Suppress("UNUSED_PARAMETER") ioDispatcher: TrackingIoDispatcher,
        stopPredicate: suspend () -> Boolean
    ) {
        withTimeout(5_000L) {
            mainDispatcher.scheduler.runCurrent()
            while (!stopPredicate()) {
                mainDispatcher.scheduler.runCurrent()
                yield()
            }
        }
    }

    private fun newRepository(
        database: AppDatabase,
        ioDispatcher: CoroutineDispatcher,
        inputStreamWrapper: ((java.io.InputStream) -> java.io.InputStream)? = null,
        beforeBatchInsertHook: (suspend (tableName: String, batchIndex: Int) -> Unit)? = null
    ): StudyRepository {
        return StudyRepository(
            database = database,
            ioDispatcher = ioDispatcher,
            aiResponseProvider = { Result.success("Test AI reply") },
            importerFactory = { cacheDir ->
                StudyDataImporter(
                    cacheDir = cacheDir,
                    ioDispatcher = ioDispatcher,
                    inputStreamWrapper = inputStreamWrapper,
                    beforeStreamReadInTransactionHook = null,
                    beforeBatchInsertHook = beforeBatchInsertHook
                )
            }
        )
    }

    private fun createViewModel(
        repository: StudyRepository,
        store: ViewModelStore = ViewModelStore(),
        dataExporter: StudyDataExporter? = null
    ): Pair<StudyViewModel, ViewModelStore> {
        val owner = object : ViewModelStoreOwner {
            override val viewModelStore: ViewModelStore = store
        }
        val vm = ViewModelProvider(
            owner,
            object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : ViewModel> create(modelClass: Class<T>): T {
                    return StudyViewModel(
                        application = app,
                        repository = repository,
                        autoInitialize = false,
                        dataExporter = dataExporter
                    ) as T
                }
            }
        )[StudyViewModel::class.java]
        return vm to store
    }

    private fun registerSafProvider() {
        val providerInfo = ProviderInfo().apply {
            authority = TEST_SAF_AUTHORITY
            packageName = app.packageName
            name = VmTestSafDocumentsProvider::class.java.name
            exported = true
            grantUriPermissions = true
            readPermission = android.Manifest.permission.MANAGE_DOCUMENTS
            writePermission = android.Manifest.permission.MANAGE_DOCUMENTS
        }
        Robolectric.buildContentProvider(VmTestSafDocumentsProvider::class.java).create(providerInfo)
        val resolveInfo = ResolveInfo().apply {
            this.providerInfo = providerInfo
        }
        Shadows.shadowOf(app.packageManager).addResolveInfoForIntent(
            Intent(DocumentsContract.PROVIDER_INTERFACE),
            resolveInfo
        )
    }

    private suspend fun seedLocalDataset(
        database: AppDatabase,
        displayName: String = "Local Aspirant",
        onboardingCompleted: Boolean = true
    ) {
        val today = LocalDate.now().toString()
        database.withTransaction {
            database.userProfileDao().insertOrUpdate(
                UserProfileEntity(
                    id = 1L,
                    displayName = displayName,
                    grade = "12",
                    stream = "PCM",
                    targetExams = "JEE_MAIN",
                    targetYear = 2027,
                    schoolOrCoaching = "Local Academy",
                    dailyTargetHours = 6.0f,
                    productiveTimeSlots = "MORNING",
                    breakPreferenceMinutes = 10,
                    streakCurrent = 4,
                    streakLongest = 7,
                    lastActiveDate = today,
                    onboardingCompleted = onboardingCompleted
                )
            )
            database.subjectDao().insertAll(
                listOf(
                    SubjectEntity("physics", "Physics", "#3B82F6", "bolt", 1, 0, 5)
                )
            )
            database.chapterDao().insertAll(
                listOf(
                    ChapterEntity("phy_local", "physics", "Electrostatics", "12", "HIGH", "NOT_STARTED", 2, "")
                )
            )
            database.backlogDao().insertAll(
                listOf(
                    BacklogEntity(
                        id = "bl_local_1",
                        subjectId = "physics",
                        chapterName = "Electrostatics",
                        topicTitle = "Gauss Law",
                        urgency = "HIGH",
                        difficulty = "MODERATE",
                        estimatedHoursToClear = 2.0f,
                        recoveredHours = 0f,
                        status = "UNRESOLVED",
                        scheduledRecoveryDate = null,
                        createdReason = "MANUAL_ENTRY",
                        createdAt = 10_000L
                    )
                )
            )
            database.taskDao().insertTask(
                TaskEntity(
                    id = 1L,
                    subjectId = "physics",
                    chapterId = "phy_local",
                    title = "Local Physics Sheet",
                    description = "Set 1",
                    taskType = "PROBLEM_SOLVING",
                    priority = "HIGH",
                    status = "PENDING",
                    scheduledDate = today,
                    scheduledStartTime = "09:00",
                    estimatedMinutes = 60,
                    actualMinutesSpent = 0,
                    isBacklog = false,
                    backlogReferenceId = null,
                    createdAt = 11_000L,
                    completedAt = null
                )
            )
        }
    }

    private fun buildValidBackupJson(
        profileName: String = "Imported Priya",
        grade: String = "Dropper",
        stream: String = "PCB",
        targetYear: Int = 2028,
        onboardingCompleted: Boolean = true,
        exportedAt: String = "2026-11-28T09:30:00Z",
        taskTitle: String = "Imported Biology Revision"
    ): String {
        val doc = StudyDataExportDocument(
            formatVersion = 1,
            formatId = StudyDataExportDocument.FORMAT_ID,
            exportedAt = exportedAt,
            exportedAtEpochMillis = 1_795_858_200_000L,
            roomSchemaVersion = 2,
            recordCounts = ExportRecordCounts(
                userProfiles = 1,
                subjects = 1,
                chapters = 1,
                tasks = 1,
                backlogs = 1,
                studyLogs = 1,
                chatMessages = 1
            ),
            data = ExportTablesData(
                userProfiles = listOf(
                    ExportUserProfile(
                        id = 1L,
                        displayName = profileName,
                        grade = grade,
                        stream = stream,
                        targetExams = "NEET",
                        targetYear = targetYear,
                        schoolOrCoaching = "Allen Kota",
                        dailyTargetHours = 9.0f,
                        productiveTimeSlots = "EARLY_MORNING",
                        breakPreferenceMinutes = 15,
                        streakCurrent = 14,
                        streakLongest = 21,
                        lastActiveDate = "2026-11-28",
                        onboardingCompleted = onboardingCompleted
                    )
                ),
                subjects = listOf(
                    ExportSubject(
                        id = "biology",
                        name = "Biology",
                        colorHex = "#10B981",
                        iconName = "dna",
                        totalChapters = 1,
                        completedChapters = 1,
                        priorityScore = 5
                    )
                ),
                chapters = listOf(
                    ExportChapter(
                        id = "bio_genetics",
                        subjectId = "biology",
                        name = "Molecular Basis of Inheritance",
                        classLevel = "12",
                        weightageInTargetExam = "HIGH",
                        status = "MASTERED",
                        confidenceLevel = 5,
                        keyFormulaSummary = "Central Dogma"
                    )
                ),
                tasks = listOf(
                    ExportTask(
                        id = 101L,
                        subjectId = "biology",
                        chapterId = "bio_genetics",
                        title = taskTitle,
                        description = "NCERT line-by-line",
                        taskType = "REVISION",
                        priority = "HIGH",
                        status = "PENDING",
                        scheduledDate = LocalDate.now().toString(),
                        scheduledStartTime = "10:00",
                        estimatedMinutes = 50,
                        actualMinutesSpent = 0,
                        isBacklog = false,
                        backlogReferenceId = null,
                        createdAt = 50_000L,
                        completedAt = null
                    )
                ),
                backlogs = listOf(
                    ExportBacklog(
                        id = "bl_imp_1",
                        subjectId = "biology",
                        chapterName = "Genetics",
                        topicTitle = "Lac Operon",
                        urgency = "MODERATE",
                        difficulty = "MODERATE",
                        estimatedHoursToClear = 1.5f,
                        recoveredHours = 0f,
                        status = "UNRESOLVED",
                        scheduledRecoveryDate = null,
                        createdReason = "MANUAL_ENTRY",
                        createdAt = 51_000L
                    )
                ),
                studyLogs = listOf(
                    ExportStudyLog(
                        id = 201L,
                        taskId = 101L,
                        subjectId = "biology",
                        sessionMinutes = 45,
                        sessionDate = LocalDate.now().toString(),
                        timestamp = 52_000L
                    )
                ),
                chatMessages = listOf(
                    ExportChatMessage(
                        id = 301L,
                        role = "user",
                        content = "Explain Lac Operon inducers",
                        timestamp = 53_000L
                    )
                )
            )
        )
        return moshi.adapter(StudyDataExportDocument::class.java).serializeNulls().toJson(doc)
    }

    private fun assertNoStagedFilesRemain() {
        if (importsCacheDir.exists()) {
            val remaining = importsCacheDir.listFiles()?.toList().orEmpty()
            assertTrue("Expected no staged files in $importsCacheDir, found $remaining", remaining.isEmpty())
        }
    }

    // 1. Successful backup staging.
    @Test
    fun successfulBackupStaging_entersPreviewReadyWithMetadataAndBaselineGeneration() = runBlocking {
        val db = createDatabase()
        seedLocalDataset(db)
        val ioDispatcher = TrackingIoDispatcher()
        val repo = newRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val (vm, store) = createViewModel(repo)
        val collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }

        try {
            pumpUntil(mainDispatcher, ioDispatcher) {
                vm.uiSnapshotState.value.displayedGeneration == 0L
            }

            val uri = VmTestSafDocumentsProvider.putDocument(
                docId = "valid_stage",
                displayName = "priya_backup.json",
                content = buildValidBackupJson().toByteArray()
            )

            assertTrue(vm.requestImportLaunch())
            assertEquals(StudyImportUiState.SelectingFile, vm.importUiState.value)

            vm.stageImportFromUri(uri)
            assertTrue(vm.importUiState.value is StudyImportUiState.StagingAndValidating)

            pumpUntil(mainDispatcher, ioDispatcher) {
                vm.importUiState.value is StudyImportUiState.PreviewReady
            }

            val ready = vm.importUiState.value as StudyImportUiState.PreviewReady
            assertEquals(0L, ready.baselineGeneration)
            assertEquals("priya_backup.json", ready.sessionPreview.preview.sourceFileName)
            assertEquals("Imported Priya", ready.sessionPreview.preview.profileSummary.displayName)
            assertEquals(7, ready.sessionPreview.preview.recordCounts.totalRecords)
            assertTrue(ready.sessionPreview.preview.stagedFile.exists())
        } finally {
            collectJob.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 2. Invalid backup error handling.
    @Test
    fun invalidBackupStaging_surfacesNonRetryableErrorAndCleansCacheLeavingDbIntact() = runBlocking {
        val db = createDatabase()
        seedLocalDataset(db, displayName = "Preserved User")
        val ioDispatcher = TrackingIoDispatcher()
        val repo = newRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val (vm, store) = createViewModel(repo)

        try {
            val badUri = VmTestSafDocumentsProvider.putDocument(
                docId = "malformed_json",
                displayName = "corrupt_backup.json",
                content = "{not_valid_json".toByteArray()
            )

            vm.stageImportFromUri(badUri)
            pumpUntil(mainDispatcher, ioDispatcher) {
                vm.importUiState.value is StudyImportUiState.Error
            }

            val error = vm.importUiState.value as StudyImportUiState.Error
            assertEquals(StudyImportFailureReason.MALFORMED_JSON, error.errorState.reason)
            assertEquals("corrupt_backup.json", error.errorState.sourceFileName)
            assertFalse(error.errorState.isRetryable)
            assertFalse(error.errorState.stagedFilePreserved)
            assertNull(error.preservedPreview)
            assertEquals("Preserved User", db.userProfileDao().getProfile()?.displayName)
            assertNoStagedFilesRemain()
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 3. Preview confirmation & 10. Successful import refreshes snapshot & clears transient state & preserves imported profile.
    @Test
    fun previewConfirmation_importsAtomicallyRefreshesSnapshotPreservesProfileAndClearsTransientState() = runBlocking {
        val db = createDatabase()
        seedLocalDataset(db, displayName = "Before Import")
        val ioDispatcher = TrackingIoDispatcher()
        val repo = newRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val (vm, store) = createViewModel(repo)
        val collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }

        try {
            pumpUntil(mainDispatcher, ioDispatcher) {
                vm.uiSnapshotState.value.displayedGeneration == 0L
            }

            // Create transient UI state prior to import: Task dialog, Backlog plan, Export Cancelled feedback
            val localTask = vm.uiSnapshotState.value.allTasks.single()
            vm.openEditTaskDialog(localTask, expectedGeneration = 0L)
            vm.generateBacklogRecoveryPlan(expectedGeneration = 0L)
            pumpUntil(mainDispatcher, ioDispatcher) {
                vm.generatedRecoveryPlan.value != null && !vm.isAiLoading.value
            }
            assertNotNull(vm.taskDialogState.value)
            vm.onExportDestinationCancelled()
            assertEquals(StudyExportResult.Cancelled, vm.exportResult.value)

            val uri = VmTestSafDocumentsProvider.putDocument(
                docId = "valid_confirm",
                displayName = "priya_restore.json",
                content = buildValidBackupJson(
                    profileName = "Imported Priya",
                    grade = "Dropper",
                    stream = "PCB",
                    targetYear = 2028,
                    onboardingCompleted = true,
                    taskTitle = "Imported Genetics Task"
                ).toByteArray()
            )
            vm.stageImportFromUri(uri)
            pumpUntil(mainDispatcher, ioDispatcher) {
                vm.importUiState.value is StudyImportUiState.PreviewReady
            }

            val stagedFile = (vm.importUiState.value as StudyImportUiState.PreviewReady)
                .sessionPreview.preview.stagedFile
            assertTrue(stagedFile.exists())

            vm.confirmStagedImport(expectedGeneration = 0L)
            pumpUntil(mainDispatcher, ioDispatcher) {
                vm.importUiState.value is StudyImportUiState.Succeeded &&
                    vm.uiSnapshotState.value.displayedGeneration == 1L
            }

            val success = vm.importUiState.value as StudyImportUiState.Succeeded
            assertEquals(1L, success.resultingGeneration)
            assertEquals("priya_restore.json", success.sourceFileName)
            assertEquals(7, success.importedCounts.totalRecords)

            // Snapshot refreshed, imported profile intact, transient states cleared, staged file deleted
            val refreshedUi = vm.uiSnapshotState.value
            assertEquals(1L, refreshedUi.displayedGeneration)
            assertEquals("Imported Priya", refreshedUi.snapshot?.userProfile?.displayName)
            assertEquals("Dropper", refreshedUi.snapshot?.userProfile?.grade)
            assertEquals("PCB", refreshedUi.snapshot?.userProfile?.stream)
            assertTrue(refreshedUi.snapshot?.userProfile?.onboardingCompleted == true)
            assertEquals(listOf("Imported Genetics Task"), refreshedUi.allTasks.map { it.title })
            assertNull(vm.taskDialogState.value)
            assertNull(vm.generatedRecoveryPlan.value)
            assertNull(vm.backlogCommitResult.value)
            assertNull(vm.exportResult.value)
            assertNull(vm.lastMutationRejection.value)
            assertFalse(stagedFile.exists())
            assertNoStagedFilesRemain()

            // Stale gen=0 callback after import rejects cleanly and does not mutate new gen=1 data
            val importedTask = refreshedUi.allTasks.single()
            vm.toggleTask(importedTask, expectedGeneration = 0L)
            mainDispatcher.scheduler.runCurrent()
            assertEquals(
                MutationResult.Rejected.StaleGeneration(expected = 0L, actual = 1L),
                vm.lastMutationRejection.value
            )
            assertEquals("PENDING", db.taskDao().getTaskById(importedTask.id)?.status)
        } finally {
            collectJob.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 4. Preview cancellation and cleanup.
    @Test
    fun previewCancellation_cleansUpStagedFileAndReturnsToIdle() = runBlocking {
        val db = createDatabase()
        seedLocalDataset(db)
        val ioDispatcher = TrackingIoDispatcher()
        val repo = newRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val (vm, store) = createViewModel(repo)

        try {
            val uri = VmTestSafDocumentsProvider.putDocument(
                docId = "cancel_preview",
                displayName = "cancel_me.json",
                content = buildValidBackupJson().toByteArray()
            )
            vm.stageImportFromUri(uri)
            pumpUntil(mainDispatcher, ioDispatcher) {
                vm.importUiState.value is StudyImportUiState.PreviewReady
            }

            val stagedFile = (vm.importUiState.value as StudyImportUiState.PreviewReady)
                .sessionPreview.preview.stagedFile
            assertTrue(stagedFile.exists())

            vm.cancelPreview()
            assertEquals(StudyImportUiState.Idle, vm.importUiState.value)
            pumpUntil(mainDispatcher, ioDispatcher) { !stagedFile.exists() }
            assertFalse(stagedFile.exists())
            assertNoStagedFilesRemain()
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 5. Selecting another file cleans the old preview.
    @Test
    fun selectingAnotherFile_cleansPreviousStagedPreviewBeforeStagingNewOne() = runBlocking {
        val db = createDatabase()
        seedLocalDataset(db)
        val ioDispatcher = TrackingIoDispatcher()
        val repo = newRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val (vm, store) = createViewModel(repo)

        try {
            val uri1 = VmTestSafDocumentsProvider.putDocument(
                docId = "first_doc",
                displayName = "first.json",
                content = buildValidBackupJson(profileName = "First User").toByteArray()
            )
            val uri2 = VmTestSafDocumentsProvider.putDocument(
                docId = "second_doc",
                displayName = "second.json",
                content = buildValidBackupJson(profileName = "Second User").toByteArray()
            )

            vm.stageImportFromUri(uri1)
            pumpUntil(mainDispatcher, ioDispatcher) {
                vm.importUiState.value is StudyImportUiState.PreviewReady
            }
            val firstStaged = (vm.importUiState.value as StudyImportUiState.PreviewReady)
                .sessionPreview.preview.stagedFile
            assertTrue(firstStaged.exists())

            // Requesting another import picker cleans up preview #1 off the main thread
            assertTrue(vm.requestImportLaunch())
            pumpUntil(mainDispatcher, ioDispatcher) { !firstStaged.exists() }
            assertFalse("Old preview file must be deleted when picking another file", firstStaged.exists())

            vm.stageImportFromUri(uri2)
            pumpUntil(mainDispatcher, ioDispatcher) {
                vm.importUiState.value is StudyImportUiState.PreviewReady
            }
            val secondPreview = (vm.importUiState.value as StudyImportUiState.PreviewReady).sessionPreview
            assertEquals("second.json", secondPreview.preview.sourceFileName)
            assertNotEquals(firstStaged.absolutePath, secondPreview.preview.stagedFile.absolutePath)
            assertEquals(1, importsCacheDir.listFiles()?.size ?: 0)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 6. Duplicate staging prevention.
    @Test
    fun duplicateStagingPrevention_ignoresSecondLaunchAndSecondUriWhileStagingActive() = runBlocking {
        val db = createDatabase()
        seedLocalDataset(db)
        val stagingOpenGate = CompletableDeferred<Unit>()
        val ioDispatcher = TrackingIoDispatcher()
        val repo = newRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val (vm, store) = createViewModel(repo)

        try {
            val uri1 = VmTestSafDocumentsProvider.putDocument(
                docId = "slow_doc_1",
                displayName = "slow1.json",
                content = buildValidBackupJson(profileName = "Slow One").toByteArray(),
                openGate = stagingOpenGate
            )
            val uri2 = VmTestSafDocumentsProvider.putDocument(
                docId = "fast_doc_2",
                displayName = "fast2.json",
                content = buildValidBackupJson(profileName = "Fast Two").toByteArray()
            )

            vm.stageImportFromUri(uri1)
            mainDispatcher.scheduler.runCurrent()
            assertTrue(vm.importUiState.value is StudyImportUiState.StagingAndValidating)

            // Duplicate picker launch & second stage request while active MUST be rejected/ignored
            assertFalse(vm.requestImportLaunch())
            vm.stageImportFromUri(uri2)
            assertEquals(0, VmTestSafDocumentsProvider.readOpenCallsFor("fast_doc_2"))

            stagingOpenGate.complete(Unit)
            pumpUntil(mainDispatcher, ioDispatcher) {
                vm.importUiState.value is StudyImportUiState.PreviewReady
            }

            val ready = vm.importUiState.value as StudyImportUiState.PreviewReady
            assertEquals("slow1.json", ready.sessionPreview.preview.sourceFileName)
            assertEquals(0, VmTestSafDocumentsProvider.readOpenCallsFor("fast_doc_2"))
        } finally {
            stagingOpenGate.complete(Unit)
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 7. Duplicate execution prevention.
    @Test
    fun duplicateExecutionPrevention_ignoresSecondConfirmWhileImportTransactionActive() = runBlocking {
        val db = createDatabase()
        seedLocalDataset(db)
        val enteredInsertGate = CompletableDeferred<Unit>()
        val releaseInsertGate = CompletableDeferred<Unit>()
        val insertHookCalls = AtomicInteger(0)
        val ioDispatcher = TrackingIoDispatcher()
        val repo = newRepository(
            database = db,
            ioDispatcher = ioDispatcher,
            beforeBatchInsertHook = { table, _ ->
                if (table == "subjects" && insertHookCalls.incrementAndGet() == 1) {
                    enteredInsertGate.complete(Unit)
                    releaseInsertGate.await()
                }
            }
        )
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val (vm, store) = createViewModel(repo)

        try {
            val uri = VmTestSafDocumentsProvider.putDocument(
                docId = "dup_exec",
                displayName = "dup_exec.json",
                content = buildValidBackupJson(profileName = "Executed Once").toByteArray()
            )
            vm.stageImportFromUri(uri)
            pumpUntil(mainDispatcher, ioDispatcher) {
                vm.importUiState.value is StudyImportUiState.PreviewReady
            }

            vm.confirmStagedImport()
            mainDispatcher.scheduler.runCurrent()
            assertTrue(vm.importUiState.value is StudyImportUiState.Importing)

            withTimeout(5_000L) { enteredInsertGate.await() }

            // Second confirm, picker launch, and URI stage must all be ignored while active
            vm.confirmStagedImport()
            assertFalse(vm.requestImportLaunch())
            vm.stageImportFromUri(uri)

            releaseInsertGate.complete(Unit)
            pumpUntil(mainDispatcher, ioDispatcher) {
                vm.importUiState.value is StudyImportUiState.Succeeded
            }

            assertEquals(1, insertHookCalls.get())
            assertEquals(1L, coordinator.dbGeneration.value)
            assertEquals("Executed Once", db.userProfileDao().getProfile()?.displayName)
        } finally {
            releaseInsertGate.complete(Unit)
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 8. Active Pomodoro blocks execution & 9. Pomodoro guard preserves staged preview & 17. Retry succeeds.
    @Test
    fun activePomodoroBlocksImportExecutionPreservesPreviewAndRetriesAfterDismissal() = runBlocking {
        val db = createDatabase()
        seedLocalDataset(db, displayName = "Before Pomodoro")
        val ioDispatcher = TrackingIoDispatcher()
        val repo = newRepository(db, ioDispatcher)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val (vm, store) = createViewModel(repo)
        val collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }

        try {
            pumpUntil(mainDispatcher, ioDispatcher) {
                vm.uiSnapshotState.value.displayedGeneration == 0L
            }
            val task = vm.uiSnapshotState.value.allTasks.single()

            // Start and then pause Pomodoro so session is still visible (remaining < total, running = false)
            vm.startPomodoroForTask(task, expectedGeneration = 0L, durationMinutes = 25)
            mainDispatcher.scheduler.advanceTimeBy(60_000L)
            mainDispatcher.scheduler.runCurrent()
            vm.togglePomodoroPause()
            mainDispatcher.scheduler.runCurrent()
            assertFalse(vm.isPomodoroRunning.value)
            assertTrue(vm.hasActivePomodoroSession.value)

            val uri = VmTestSafDocumentsProvider.putDocument(
                docId = "pomo_guard",
                displayName = "pomo_guard.json",
                content = buildValidBackupJson(profileName = "After Pomodoro").toByteArray()
            )
            vm.stageImportFromUri(uri)
            pumpUntil(mainDispatcher, ioDispatcher) {
                vm.importUiState.value is StudyImportUiState.PreviewReady
            }
            val stagedFile = (vm.importUiState.value as StudyImportUiState.PreviewReady)
                .sessionPreview.preview.stagedFile

            // Confirming while Pomodoro is paused/visible MUST block execution and preserve staged preview
            vm.confirmStagedImport(expectedGeneration = 0L)
            pumpUntil(mainDispatcher, ioDispatcher) {
                vm.importUiState.value is StudyImportUiState.Error
            }

            val blockedError = vm.importUiState.value as StudyImportUiState.Error
            assertEquals(StudyImportFailureReason.ACTIVE_POMODORO_SESSION, blockedError.errorState.reason)
            assertTrue(blockedError.errorState.isRetryable)
            assertTrue(blockedError.errorState.stagedFilePreserved)
            assertNotNull(blockedError.preservedPreview)
            assertTrue(stagedFile.exists())
            assertEquals(0L, coordinator.dbGeneration.value)
            assertEquals("Before Pomodoro", db.userProfileDao().getProfile()?.displayName)

            // End Pomodoro session -> Retry Import immediately succeeds using preserved preview
            vm.dismissPomodoro()
            vm.retryStagedImport(expectedGeneration = 0L)
            pumpUntil(mainDispatcher, ioDispatcher) {
                vm.importUiState.value is StudyImportUiState.Succeeded
            }

            assertEquals(1L, coordinator.dbGeneration.value)
            assertEquals("After Pomodoro", db.userProfileDao().getProfile()?.displayName)
            assertNoStagedFilesRemain()
        } finally {
            collectJob.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 11. Stale-generation rejection.
    @Test
    fun staleGenerationRejection_rejectsConfirmAndCleansUpStagedPreview() = runBlocking {
        val db = createDatabase()
        seedLocalDataset(db, displayName = "Gen0 User")
        val ioDispatcher = TrackingIoDispatcher()
        val repo = newRepository(db, ioDispatcher)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val (vm, store) = createViewModel(repo)
        val collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }

        try {
            pumpUntil(mainDispatcher, ioDispatcher) {
                vm.uiSnapshotState.value.displayedGeneration == 0L
            }

            val uri = VmTestSafDocumentsProvider.putDocument(
                docId = "stale_doc",
                displayName = "stale_doc.json",
                content = buildValidBackupJson(profileName = "Stale Target").toByteArray()
            )
            vm.stageImportFromUri(uri)
            pumpUntil(mainDispatcher, ioDispatcher) {
                vm.importUiState.value is StudyImportUiState.PreviewReady
            }
            val stagedFile = (vm.importUiState.value as StudyImportUiState.PreviewReady)
                .sessionPreview.preview.stagedFile
            assertTrue(stagedFile.exists())

            // External import advances generation 0 -> 1 before user confirms preview
            val session = (coordinator.beginImport() as ImportBeginResult.Acquired).session
            coordinator.activateImportAndRunTransaction(db, session) {
                db.userProfileDao().insertOrUpdate(
                    db.userProfileDao().getProfile()!!.copy(displayName = "Gen1 User")
                )
            }
            pumpUntil(mainDispatcher, ioDispatcher) {
                vm.uiSnapshotState.value.displayedGeneration == 1L
            }

            vm.confirmStagedImport(expectedGeneration = 0L)
            mainDispatcher.scheduler.advanceUntilIdle()
            pumpUntil(mainDispatcher, ioDispatcher) { !stagedFile.exists() }

            val error = vm.importUiState.value as StudyImportUiState.Error
            assertEquals(StudyImportFailureReason.STALE_GENERATION, error.errorState.reason)
            assertFalse(error.errorState.isRetryable)
            assertFalse(error.errorState.stagedFilePreserved)
            assertNull(error.preservedPreview)
            assertFalse(stagedFile.exists())
            assertEquals("Gen1 User", db.userProfileDao().getProfile()?.displayName)
            assertEquals(1L, coordinator.dbGeneration.value)
        } finally {
            collectJob.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 12. Retryable import failure preserves preview & 17. Import error retry and dismiss behavior.
    @Test
    fun retryableFailure_preservesPreviewForRetryAndDismissCleansUpPreservedPreview() = runBlocking {
        val db = createDatabase()
        seedLocalDataset(db, displayName = "Local Stable")
        var throwFullOnce = true
        val ioDispatcher = TrackingIoDispatcher()
        val repo = newRepository(
            database = db,
            ioDispatcher = ioDispatcher,
            beforeBatchInsertHook = { table, _ ->
                if (table == "tasks" && throwFullOnce) {
                    throwFullOnce = false
                    throw SQLiteFullException("Simulated disk full")
                }
            }
        )
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val (vm, store) = createViewModel(repo)

        try {
            val uri = VmTestSafDocumentsProvider.putDocument(
                docId = "retryable_full",
                displayName = "retryable.json",
                content = buildValidBackupJson(profileName = "Recovered After Retry").toByteArray()
            )
            vm.stageImportFromUri(uri)
            pumpUntil(mainDispatcher, ioDispatcher) {
                vm.importUiState.value is StudyImportUiState.PreviewReady
            }
            val stagedFile = (vm.importUiState.value as StudyImportUiState.PreviewReady)
                .sessionPreview.preview.stagedFile

            // First confirm hits retryable SQLiteFullException -> rolls back, keeps preview on disk
            vm.confirmStagedImport()
            pumpUntil(mainDispatcher, ioDispatcher) {
                vm.importUiState.value is StudyImportUiState.Error
            }

            val retryableError = vm.importUiState.value as StudyImportUiState.Error
            assertEquals(
                StudyImportFailureReason.DATABASE_BUSY_OR_STORAGE_FULL,
                retryableError.errorState.reason
            )
            assertTrue(retryableError.errorState.isRetryable)
            assertTrue(retryableError.errorState.stagedFilePreserved)
            assertNotNull(retryableError.preservedPreview)
            assertTrue("Staged file must stay preserved for retry", stagedFile.exists())
            assertEquals("Local Stable", db.userProfileDao().getProfile()?.displayName)

            // Retry now succeeds cleanly
            vm.retryStagedImport()
            pumpUntil(mainDispatcher, ioDispatcher) {
                vm.importUiState.value is StudyImportUiState.Succeeded
            }
            assertEquals("Recovered After Retry", db.userProfileDao().getProfile()?.displayName)
            assertNoStagedFilesRemain()

            // Dismissing Succeeded returns to Idle
            vm.dismissImportFeedback()
            assertEquals(StudyImportUiState.Idle, vm.importUiState.value)

            // Also verify Dismiss directly from a retryable Error cleans up preservedPreview
            throwFullOnce = true
            vm.stageImportFromUri(uri)
            pumpUntil(mainDispatcher, ioDispatcher) {
                vm.importUiState.value is StudyImportUiState.PreviewReady
            }
            val secondStaged = (vm.importUiState.value as StudyImportUiState.PreviewReady)
                .sessionPreview.preview.stagedFile
            vm.confirmStagedImport()
            pumpUntil(mainDispatcher, ioDispatcher) {
                vm.importUiState.value is StudyImportUiState.Error
            }
            assertTrue(secondStaged.exists())
            vm.dismissImportFeedback()
            assertEquals(StudyImportUiState.Idle, vm.importUiState.value)
            pumpUntil(mainDispatcher, ioDispatcher) { !secondStaged.exists() }
            assertFalse("Dismissing retryable error must clean preserved preview", secondStaged.exists())
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 13. Non-retryable failure cleans preview.
    @Test
    fun nonRetryableExecuteFailure_cleansStagedPreviewAndBlocksRetry() = runBlocking {
        val db = createDatabase()
        seedLocalDataset(db, displayName = "Local Constraint Safe")
        val ioDispatcher = TrackingIoDispatcher()
        val repo = newRepository(
            database = db,
            ioDispatcher = ioDispatcher,
            beforeBatchInsertHook = { table, _ ->
                if (table == "tasks") {
                    throw SQLiteConstraintException("Simulated constraint failure")
                }
            }
        )
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val (vm, store) = createViewModel(repo)

        try {
            val uri = VmTestSafDocumentsProvider.putDocument(
                docId = "nonretry_constraint",
                displayName = "constraint_fail.json",
                content = buildValidBackupJson(profileName = "Should Not Commit").toByteArray()
            )
            vm.stageImportFromUri(uri)
            pumpUntil(mainDispatcher, ioDispatcher) {
                vm.importUiState.value is StudyImportUiState.PreviewReady
            }
            val stagedFile = (vm.importUiState.value as StudyImportUiState.PreviewReady)
                .sessionPreview.preview.stagedFile

            vm.confirmStagedImport()
            pumpUntil(mainDispatcher, ioDispatcher) {
                vm.importUiState.value is StudyImportUiState.Error
            }

            val nonRetryError = vm.importUiState.value as StudyImportUiState.Error
            assertEquals(
                StudyImportFailureReason.DATABASE_CONSTRAINT_OR_WRITE_ERROR,
                nonRetryError.errorState.reason
            )
            assertFalse(nonRetryError.errorState.isRetryable)
            assertFalse(nonRetryError.errorState.stagedFilePreserved)
            assertNull(nonRetryError.preservedPreview)
            assertFalse("Staged file must be removed on non-retryable failure", stagedFile.exists())
            assertNoStagedFilesRemain()
            assertEquals("Local Constraint Safe", db.userProfileDao().getProfile()?.displayName)

            // Calling retryStagedImport must be a no-op when non-retryable
            vm.retryStagedImport()
            mainDispatcher.scheduler.runCurrent()
            assertEquals(nonRetryError, vm.importUiState.value)
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 14. ViewModel clearing cleans staged resources.
    @Test
    fun viewModelClearing_cleansUpStagedPreviewAndPreservedErrorFiles() = runBlocking {
        val db = createDatabase()
        seedLocalDataset(db)
        val ioDispatcher = TrackingIoDispatcher()
        val repo = newRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val (vm1, store1) = createViewModel(repo)

        try {
            val uri = VmTestSafDocumentsProvider.putDocument(
                docId = "clear_vm_doc",
                displayName = "clear_vm.json",
                content = buildValidBackupJson().toByteArray()
            )
            vm1.stageImportFromUri(uri)
            pumpUntil(mainDispatcher, ioDispatcher) {
                vm1.importUiState.value is StudyImportUiState.PreviewReady
            }
            val stagedFile = (vm1.importUiState.value as StudyImportUiState.PreviewReady)
                .sessionPreview.preview.stagedFile
            assertTrue(stagedFile.exists())

            store1.clear()
            pumpUntil(mainDispatcher, ioDispatcher) { !stagedFile.exists() }
            assertFalse("ViewModel.onCleared must delete staged preview file", stagedFile.exists())
            assertNoStagedFilesRemain()
        } finally {
            store1.clear()
            Dispatchers.resetMain()
        }
    }

    // 15. Import and export mutual exclusion.
    @Test
    fun importAndExportMutualExclusion_preventsSimultaneousExecutionInBothDirections() = runBlocking {
        val db = createDatabase()
        seedLocalDataset(db)
        val ioDispatcher = TrackingIoDispatcher()
        val repo = newRepository(db, ioDispatcher)
        val exportGate = CompletableDeferred<Unit>()
        val gatedExportDispatcher = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                ioDispatcher.dispatch(context, Runnable {
                    runBlocking { exportGate.await() }
                    block.run()
                })
            }
        }
        val exporter = StudyDataExporter(
            database = db,
            cacheDir = app.cacheDir,
            appContext = app,
            ioDispatcher = gatedExportDispatcher
        )
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val (vm, store) = createViewModel(repo, dataExporter = exporter)

        try {
            val importUri = VmTestSafDocumentsProvider.putDocument(
                docId = "mutex_import",
                displayName = "mutex_import.json",
                content = buildValidBackupJson(profileName = "Mutex User").toByteArray()
            )
            val exportFile = File(app.cacheDir, "mutex_export_${System.nanoTime()}.json")

            // Direction A: Export picker pending & exporting blocks import launch and staging
            assertNotNull(vm.requestExportLaunch())
            assertFalse(vm.requestImportLaunch())
            vm.stageImportFromUri(importUri)
            assertEquals(StudyImportUiState.Idle, vm.importUiState.value)

            vm.exportStudyDataToUri(Uri.fromFile(exportFile))
            mainDispatcher.scheduler.runCurrent()
            assertTrue(vm.isExportingData.value)
            assertFalse(vm.requestImportLaunch())
            vm.stageImportFromUri(importUri)
            assertEquals(StudyImportUiState.Idle, vm.importUiState.value)

            exportGate.complete(Unit)
            pumpUntil(mainDispatcher, ioDispatcher) {
                !vm.isExportingData.value && vm.exportResult.value != null
            }
            exportFile.delete()

            // Direction B: Import selecting/staging/executing blocks export launch and export execution
            assertTrue(vm.requestImportLaunch())
            assertEquals(StudyImportUiState.SelectingFile, vm.importUiState.value)
            assertNull(vm.requestExportLaunch())

            val slowImportGate = CompletableDeferred<Unit>()
            val slowImportUri = VmTestSafDocumentsProvider.putDocument(
                docId = "slow_mutex_import",
                displayName = "slow_mutex.json",
                content = buildValidBackupJson().toByteArray(),
                openGate = slowImportGate
            )
            vm.stageImportFromUri(slowImportUri)
            mainDispatcher.scheduler.runCurrent()
            assertTrue(vm.importUiState.value is StudyImportUiState.StagingAndValidating)
            assertNull(vm.requestExportLaunch())
            val blockedExportFile = File(app.cacheDir, "blocked_export_${System.nanoTime()}.json")
            vm.exportStudyDataToUri(Uri.fromFile(blockedExportFile))
            assertFalse(vm.isExportingData.value)
            assertFalse(blockedExportFile.exists())

            slowImportGate.complete(Unit)
            pumpUntil(mainDispatcher, ioDispatcher) {
                vm.importUiState.value is StudyImportUiState.PreviewReady
            }
        } finally {
            exportGate.complete(Unit)
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 18. Cancellation at withContext resumption boundary after stageAndValidate produces PreviewReady cleans up staged file without leak.
    @Test
    fun stagingCancellationAtWithContextResumption_deletesStagedFileWithoutOrphanLeak() = runBlocking {
        val db = createDatabase()
        seedLocalDataset(db)
        val baseIo = TrackingIoDispatcher()
        val stagedFileCreatedSignal = CompletableDeferred<File>()
        val ioDispatchResumptionGate = CompletableDeferred<Unit>()
        // Intercept only the repository's stageImportFromUri IO exit boundary by wrapping ioDispatcher
        val interceptionCount = AtomicInteger(0)
        val interceptingIo = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                baseIo.dispatch(context, Runnable {
                    block.run()
                    // After the 1st IO dispatch (stageAndValidate finishes and allocates PreviewReady),
                    // check if file exists in imports dir, signal test, and wait until test cancels stagingJob!
                    if (interceptionCount.incrementAndGet() == 1) {
                        val files = importsCacheDir.listFiles()?.toList().orEmpty()
                        if (files.size == 1) {
                            stagedFileCreatedSignal.complete(files.single())
                            runBlocking { ioDispatchResumptionGate.await() }
                        }
                    }
                })
            }
        }
        val repo = newRepository(db, interceptingIo)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val (vm, store) = createViewModel(repo)

        try {
            val uri = VmTestSafDocumentsProvider.putDocument(
                docId = "cancel_resumption_doc",
                displayName = "cancel_resumption.json",
                content = buildValidBackupJson(profileName = "Cancelled At Resumption").toByteArray()
            )
            vm.stageImportFromUri(uri)
            val stagedFile = withTimeout(5_000L) { stagedFileCreatedSignal.await() }
            assertTrue("Staged file should exist at boundary", stagedFile.exists())

            // Cancel stagingJob while withContext(ioDispatcher) is about to resume back onto Main!
            vm.cancelActiveImport()
            ioDispatchResumptionGate.complete(Unit)

            pumpUntil(mainDispatcher, baseIo) {
                vm.importUiState.value is StudyImportUiState.Error && !stagedFile.exists()
            }

            val error = vm.importUiState.value as StudyImportUiState.Error
            assertEquals(StudyImportFailureReason.CANCELLED, error.errorState.reason)
            assertFalse(error.errorState.stagedFilePreserved)
            assertNull(error.preservedPreview)
            assertFalse("Staged file must not orphan after withContext resumption cancellation", stagedFile.exists())
            assertNoStagedFilesRemain()
        } finally {
            ioDispatchResumptionGate.complete(Unit)
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 19. onCleared during active StagingAndValidating, active Importing, and retryable Error cleans up off-Main without racing.
    @Test
    fun onClearedDuringActiveStagingActiveImportAndPreservedError_cleansAllStagedFilesOffMain() = runBlocking {
        // Case A: onCleared during active StagingAndValidating
        val dbA = createDatabase()
        seedLocalDataset(dbA)
        val ioA = TrackingIoDispatcher()
        val repoA = newRepository(dbA, ioA)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val (vmA, storeA) = createViewModel(repoA)
        val stagingOpenGate = CompletableDeferred<Unit>()
        try {
            val uriA = VmTestSafDocumentsProvider.putDocument(
                docId = "clear_during_staging",
                displayName = "clear_staging.json",
                content = buildValidBackupJson().toByteArray(),
                openGate = stagingOpenGate
            )
            vmA.stageImportFromUri(uriA)
            assertTrue(vmA.importUiState.value is StudyImportUiState.StagingAndValidating)
            storeA.clear()
            stagingOpenGate.complete(Unit)
            pumpUntil(mainDispatcher, ioA) {
                importsCacheDir.listFiles().isNullOrEmpty()
            }
            assertNoStagedFilesRemain()
        } finally {
            stagingOpenGate.complete(Unit)
            storeA.clear()
        }

        // Case B: onCleared during active Importing waits for NonCancellable transaction rollback before deleting staged file
        val dbB = createDatabase()
        seedLocalDataset(dbB, displayName = "Intact During Clear")
        val enteredTxGate = CompletableDeferred<Unit>()
        val releaseTxGate = CompletableDeferred<Unit>()
        val ioB = TrackingIoDispatcher()
        val coordinatorB = DatabaseCoordinatorRegistry.forDatabase(dbB)
        val repoB = newRepository(
            database = dbB,
            ioDispatcher = ioB,
            beforeBatchInsertHook = { table, _ ->
                if (table == "subjects") {
                    enteredTxGate.complete(Unit)
                    releaseTxGate.await()
                }
            }
        )
        val (vmB, storeB) = createViewModel(repoB)
        try {
            val uriB = VmTestSafDocumentsProvider.putDocument(
                docId = "clear_during_import",
                displayName = "clear_import.json",
                content = buildValidBackupJson(profileName = "Should Roll Back").toByteArray()
            )
            vmB.stageImportFromUri(uriB)
            pumpUntil(mainDispatcher, ioB) { vmB.importUiState.value is StudyImportUiState.PreviewReady }
            val stagedFileB = (vmB.importUiState.value as StudyImportUiState.PreviewReady).sessionPreview.preview.stagedFile

            vmB.confirmStagedImport()
            withTimeout(5_000L) { enteredTxGate.await() }

            // Clearing ViewModel must NOT delete stagedFile synchronously while transaction is active;
            // releasing tx gate must roll back cleanly, reset importPhase to IDLE, and then delete stagedFile.
            storeB.clear()
            assertTrue("Staged file should remain until active import unwinds", stagedFileB.exists())
            releaseTxGate.complete(Unit)

            pumpUntil(mainDispatcher, ioB) {
                coordinatorB.importPhase.value == ImportPhase.IDLE && !stagedFileB.exists()
            }
            assertEquals("Intact During Clear", dbB.userProfileDao().getProfile()?.displayName)
            assertEquals(0L, coordinatorB.dbGeneration.value)
            assertNoStagedFilesRemain()
        } finally {
            releaseTxGate.complete(Unit)
            storeB.clear()
        }

        // Case C: onCleared while holding Error(preservedPreview) cleans preserved preview off-Main
        val dbC = createDatabase()
        seedLocalDataset(dbC)
        val ioC = TrackingIoDispatcher()
        val repoC = newRepository(
            database = dbC,
            ioDispatcher = ioC,
            beforeBatchInsertHook = { table, _ ->
                if (table == "tasks") throw SQLiteFullException("Disk full")
            }
        )
        val (vmC, storeC) = createViewModel(repoC)
        try {
            val uriC = VmTestSafDocumentsProvider.putDocument(
                docId = "clear_during_error",
                displayName = "clear_error.json",
                content = buildValidBackupJson().toByteArray()
            )
            vmC.stageImportFromUri(uriC)
            pumpUntil(mainDispatcher, ioC) { vmC.importUiState.value is StudyImportUiState.PreviewReady }
            val stagedFileC = (vmC.importUiState.value as StudyImportUiState.PreviewReady).sessionPreview.preview.stagedFile
            vmC.confirmStagedImport()
            pumpUntil(mainDispatcher, ioC) { vmC.importUiState.value is StudyImportUiState.Error }
            assertTrue((vmC.importUiState.value as StudyImportUiState.Error).preservedPreview != null)
            assertTrue(stagedFileC.exists())

            storeC.clear()
            pumpUntil(mainDispatcher, ioC) { !stagedFileC.exists() }
            assertNoStagedFilesRemain()
        } finally {
            storeC.clear()
            Dispatchers.resetMain()
        }
    }

    // 20. Pomodoro / Import admission race prevention in both directions (including while coordinator mutex is held).
    @Test
    fun pomodoroAndImportMutualAdmissionGuard_preventsConcurrentStartAndRecoversCleanly() = runBlocking {
        val db = createDatabase()
        seedLocalDataset(db, displayName = "Race Safe User")
        val ioDispatcher = TrackingIoDispatcher()
        val repo = newRepository(db, ioDispatcher)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val (vm, store) = createViewModel(repo)
        val collectJob = launch(start = CoroutineStart.UNDISPATCHED) { vm.uiSnapshotState.collect {} }

        try {
            pumpUntil(mainDispatcher, ioDispatcher) { vm.uiSnapshotState.value.displayedGeneration == 0L }
            val task = vm.uiSnapshotState.value.allTasks.single()

            // First, hold coordinator lock with an external normal mutation so confirmStagedImport queues on beginImport()
            val holdLockEntered = CompletableDeferred<Unit>()
            val releaseCoordinatorLock = CompletableDeferred<Unit>()
            val lockingJob = launch(ioDispatcher) {
                coordinator.withMutation(db, expectedGeneration = 0L) {
                    holdLockEntered.complete(Unit)
                    releaseCoordinatorLock.await()
                }
            }
            withTimeout(5_000L) { holdLockEntered.await() }

            val uri = VmTestSafDocumentsProvider.putDocument(
                docId = "pomo_race_doc",
                displayName = "pomo_race.json",
                content = buildValidBackupJson(profileName = "Imported After Race Guard").toByteArray()
            )
            vm.stageImportFromUri(uri)
            pumpUntil(mainDispatcher, ioDispatcher) { vm.importUiState.value is StudyImportUiState.PreviewReady }

            // Admit import confirmation: importUiState transitions to Importing and locks out Pomodoro immediately
            // even while beginImport() is still waiting on the coordinator lock!
            vm.confirmStagedImport(expectedGeneration = 0L)
            assertTrue(vm.importUiState.value is StudyImportUiState.Importing)

            // Attempting to start Pomodoro or resume Pomodoro while import admission is active MUST be rejected
            vm.startPomodoroForTask(task, expectedGeneration = 0L, durationMinutes = 25)
            assertFalse(vm.hasActivePomodoroSession.value)
            assertFalse(vm.isPomodoroRunning.value)
            assertTrue(vm.lastMutationRejection.value is MutationResult.Rejected.ImportInProgress)

            vm.togglePomodoroPause()
            assertFalse(vm.hasActivePomodoroSession.value)
            assertFalse(vm.isPomodoroRunning.value)

            releaseCoordinatorLock.complete(Unit)
            lockingJob.join()
            pumpUntil(mainDispatcher, ioDispatcher) { vm.importUiState.value is StudyImportUiState.Succeeded }
            assertEquals("Imported After Race Guard", db.userProfileDao().getProfile()?.displayName)
            assertNoStagedFilesRemain()

            // Reverse direction at repository level: live isPomodoroSessionActiveProvider flips true while beginImport waits!
            val holdLock2 = CompletableDeferred<Unit>()
            val releaseLock2 = CompletableDeferred<Unit>()
            val gen = coordinator.dbGeneration.value
            val blocker2 = launch(ioDispatcher) {
                coordinator.withMutation(db, expectedGeneration = gen) {
                    holdLock2.complete(Unit)
                    releaseLock2.await()
                }
            }
            withTimeout(5_000L) { holdLock2.await() }

            val livePomodoroFlag = AtomicBoolean(false)
            val uri2 = VmTestSafDocumentsProvider.putDocument(
                docId = "repo_live_pomo",
                displayName = "repo_live_pomo.json",
                content = buildValidBackupJson(profileName = "Should Be Blocked By Live Pomo").toByteArray()
            )
            val prepare2 = repo.stageImportFromUri(app.contentResolver, uri2, app.cacheDir)
            assertTrue(prepare2 is com.example.data.export.StudyImportPrepareResult.PreviewReady)
            val preview2 = (prepare2 as com.example.data.export.StudyImportPrepareResult.PreviewReady).sessionPreview

            val repoExecJob = launch {
                val res = repo.executeStagedImport(
                    sessionPreview = preview2,
                    cacheDir = app.cacheDir,
                    isPomodoroSessionActive = false,
                    isPomodoroSessionActiveProvider = { livePomodoroFlag.get() }
                )
                assertTrue(res is com.example.data.export.StudyImportExecuteResult.Failure)
                val fail = res as com.example.data.export.StudyImportExecuteResult.Failure
                assertEquals(StudyImportFailureReason.ACTIVE_POMODORO_SESSION, fail.reason)
                assertTrue(fail.isRetryable)
                assertTrue(fail.stagedFilePreserved)
            }
            // Flip live Pomodoro active BEFORE releasing coordinator lock
            livePomodoroFlag.set(true)
            releaseLock2.complete(Unit)
            blocker2.join()
            repoExecJob.join()

            assertTrue("Staged file must be preserved when live Pomodoro blocks import under lock", preview2.preview.stagedFile.exists())
            assertEquals("Imported After Race Guard", db.userProfileDao().getProfile()?.displayName)
            repo.cleanupStagedImportPreview(preview2, app.cacheDir)
            assertNoStagedFilesRemain()
        } finally {
            collectJob.cancelAndJoin()
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 21. PreviewReady blocks export launch and export execution while still allowing re-picking another import file.
    @Test
    fun previewReadyState_blocksExportLaunchAndExecutionButAllowsNewImportSelection() = runBlocking {
        val db = createDatabase()
        seedLocalDataset(db)
        val ioDispatcher = TrackingIoDispatcher()
        val repo = newRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val (vm, store) = createViewModel(repo)

        try {
            val uri = VmTestSafDocumentsProvider.putDocument(
                docId = "preview_blocks_export",
                displayName = "preview_export_block.json",
                content = buildValidBackupJson().toByteArray()
            )
            vm.stageImportFromUri(uri)
            pumpUntil(mainDispatcher, ioDispatcher) { vm.importUiState.value is StudyImportUiState.PreviewReady }
            val stagedFile = (vm.importUiState.value as StudyImportUiState.PreviewReady).sessionPreview.preview.stagedFile

            // Export MUST be blocked while PreviewReady is active
            assertNull(vm.requestExportLaunch())
            val blockedExportFile = File(app.cacheDir, "preview_blocked_export.json")
            vm.exportStudyDataToUri(Uri.fromFile(blockedExportFile))
            assertFalse(vm.isExportingData.value)
            assertFalse(blockedExportFile.exists())

            // Re-picking another import file from PreviewReady remains permitted
            assertTrue(vm.requestImportLaunch())
            assertEquals(StudyImportUiState.SelectingFile, vm.importUiState.value)
            pumpUntil(mainDispatcher, ioDispatcher) { !stagedFile.exists() }
            assertNoStagedFilesRemain()
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 22. Unexpected RuntimeException from SAF DocumentsProvider.query() maps to Error cleanly without getting stuck.
    @Test
    fun unexpectedRuntimeExceptionFromSafProviderQuery_transitionsToSafErrorWithoutCrashing() = runBlocking {
        val db = createDatabase()
        seedLocalDataset(db)
        val ioDispatcher = TrackingIoDispatcher()
        val repo = newRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val (vm, store) = createViewModel(repo)

        try {
            val crashingUri = VmTestSafDocumentsProvider.putDocument(
                docId = "crashing_query_doc",
                displayName = "crashing.json",
                content = buildValidBackupJson().toByteArray(),
                queryException = IllegalStateException("Simulated SAF query crash")
            )
            vm.stageImportFromUri(crashingUri)
            pumpUntil(mainDispatcher, ioDispatcher) { vm.importUiState.value is StudyImportUiState.Error }

            val err = vm.importUiState.value as StudyImportUiState.Error
            assertEquals(StudyImportFailureReason.SAF_READ_OR_PERMISSION_ERROR, err.errorState.reason)
            assertFalse(err.errorState.isRetryable)
            assertNoStagedFilesRemain()
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 23. Post-commit snapshot read exception still finishes import in Succeeded state without sticking in Importing.
    @Test
    fun postCommitSnapshotReadException_stillTransitionsUiToSucceeded() = runBlocking {
        val db = createDatabase()
        seedLocalDataset(db, displayName = "Before Snapshot Fail")
        val ioDispatcher = TrackingIoDispatcher()
        val repo = newRepository(db, ioDispatcher)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val (vm, store) = createViewModel(repo)
        val snapshotReadIntercepted = AtomicBoolean(false)

        try {
            val uri = VmTestSafDocumentsProvider.putDocument(
                docId = "post_commit_snap_err",
                displayName = "snap_err.json",
                content = buildValidBackupJson(profileName = "Committed Despite Snapshot Glitch").toByteArray()
            )
            vm.stageImportFromUri(uri)
            pumpUntil(mainDispatcher, ioDispatcher) { vm.importUiState.value is StudyImportUiState.PreviewReady }

            repo.beforeReadVersionedSnapshotHook = {
                if (snapshotReadIntercepted.compareAndSet(false, true)) {
                    throw IllegalStateException("Simulated post-commit snapshot read failure")
                }
            }

            vm.confirmStagedImport()
            pumpUntil(mainDispatcher, ioDispatcher) { vm.importUiState.value is StudyImportUiState.Succeeded }

            val success = vm.importUiState.value as StudyImportUiState.Succeeded
            assertTrue("Expected post-commit snapshot read to be intercepted", snapshotReadIntercepted.get())
            assertEquals(1L, success.resultingGeneration)
            assertEquals("Committed Despite Snapshot Glitch", db.userProfileDao().getProfile()?.displayName)
            assertNoStagedFilesRemain()
        } finally {
            repo.beforeReadVersionedSnapshotHook = null
            repo.beforeConstructingImportSuccessHook = null
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 24. Post-commit cancellation reports Succeeded instead of falsely claiming no changes were applied.
    @Test
    fun postCommitCancellation_reportsSucceededInsteadOfCancelledError() = runBlocking {
        val db = createDatabase()
        seedLocalDataset(db, displayName = "Before PostCommit Cancel")
        val ioDispatcher = TrackingIoDispatcher()
        val repo = newRepository(db, ioDispatcher)
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val (vm, store) = createViewModel(repo)

        try {
            val uri = VmTestSafDocumentsProvider.putDocument(
                docId = "post_commit_cancel",
                displayName = "post_commit_cancel.json",
                content = buildValidBackupJson(profileName = "Committed Before Cancel").toByteArray()
            )
            vm.stageImportFromUri(uri)
            pumpUntil(mainDispatcher, ioDispatcher) { vm.importUiState.value is StudyImportUiState.PreviewReady }

            // Cancel the active import job STRICTLY AFTER Room transaction committed and generation incremented (0 -> 1)
            repo.beforeConstructingImportSuccessHook = {
                vm.cancelActiveImport()
            }

            vm.confirmStagedImport()
            pumpUntil(mainDispatcher, ioDispatcher) {
                vm.importUiState.value is StudyImportUiState.Succeeded
            }

            val success = vm.importUiState.value as StudyImportUiState.Succeeded
            assertEquals(1L, success.resultingGeneration)
            assertEquals(1L, coordinator.dbGeneration.value)
            assertEquals("Committed Before Cancel", db.userProfileDao().getProfile()?.displayName)
            assertNoStagedFilesRemain()
        } finally {
            repo.beforeConstructingImportSuccessHook = null
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 25. Pre-commit cancellation still rolls back cleanly and reports CANCELLED.
    @Test
    fun preCommitCancellation_rollsBackAndReportsCancelledError() = runBlocking {
        val db = createDatabase()
        seedLocalDataset(db, displayName = "PreCommit Safe")
        val ioDispatcher = TrackingIoDispatcher()
        val enteredInsertGate = CompletableDeferred<Unit>()
        val releaseInsertGate = CompletableDeferred<Unit>()
        val repo = newRepository(
            database = db,
            ioDispatcher = ioDispatcher,
            beforeBatchInsertHook = { table, _ ->
                if (table == "subjects") {
                    enteredInsertGate.complete(Unit)
                    releaseInsertGate.await()
                }
            }
        )
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val (vm, store) = createViewModel(repo)

        try {
            val uri = VmTestSafDocumentsProvider.putDocument(
                docId = "pre_commit_cancel",
                displayName = "pre_commit_cancel.json",
                content = buildValidBackupJson(profileName = "Rolled Back Name").toByteArray()
            )
            vm.stageImportFromUri(uri)
            pumpUntil(mainDispatcher, ioDispatcher) { vm.importUiState.value is StudyImportUiState.PreviewReady }
            val stagedFile = (vm.importUiState.value as StudyImportUiState.PreviewReady).sessionPreview.preview.stagedFile

            vm.confirmStagedImport()
            withTimeout(5_000L) { enteredInsertGate.await() }

            vm.cancelActiveImport()
            releaseInsertGate.complete(Unit)
            pumpUntil(mainDispatcher, ioDispatcher) {
                vm.importUiState.value is StudyImportUiState.Error && !stagedFile.exists()
            }

            val err = vm.importUiState.value as StudyImportUiState.Error
            assertEquals(StudyImportFailureReason.CANCELLED, err.errorState.reason)
            assertFalse(err.errorState.stagedFilePreserved)
            assertEquals(0L, coordinator.dbGeneration.value)
            assertEquals("PreCommit Safe", db.userProfileDao().getProfile()?.displayName)
            assertNoStagedFilesRemain()
        } finally {
            releaseInsertGate.complete(Unit)
            store.clear()
            Dispatchers.resetMain()
        }
    }

    // 26. Cancellation at SQLite setTransactionSuccessful boundary (after coordinator handoff) commits once and reports Succeeded.
    @Test
    fun transactionSuccessBoundaryCancellation_commitsGenerationAndReportsSucceeded() = runBlocking {
        val enteredTxSuccessBoundary = CompletableDeferred<Unit>()
        val releaseTxSuccessBoundary = CompletableDeferred<Unit>()
        val txSuccessBoundaryHits = AtomicInteger(0)
        lateinit var hooks: TransactionLifecycleHooks
        hooks = TransactionLifecycleHooks(
            armed = AtomicBoolean(false),
            onBeforeSetTransactionSuccessful = {
                if (hooks.armed.compareAndSet(true, false)) {
                    txSuccessBoundaryHits.incrementAndGet()
                    enteredTxSuccessBoundary.complete(Unit)
                    runBlocking { releaseTxSuccessBoundary.await() }
                }
            }
        )
        val db = createDatabase(hooks)
        seedLocalDataset(db, displayName = "Before TxSuccess Cancel")
        val ioDispatcher = TrackingIoDispatcher()
        val repo = newRepository(
            database = db,
            ioDispatcher = ioDispatcher,
            beforeBatchInsertHook = { table, _ ->
                if (table == "subjects") {
                    hooks.armed.set(true)
                }
            }
        )
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val mainDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val (vm, store) = createViewModel(repo)

        try {
            val uri = VmTestSafDocumentsProvider.putDocument(
                docId = "tx_success_boundary_cancel",
                displayName = "tx_success_boundary_cancel.json",
                content = buildValidBackupJson(profileName = "Committed At TxSuccess Boundary").toByteArray()
            )
            vm.stageImportFromUri(uri)
            pumpUntil(mainDispatcher, ioDispatcher) { vm.importUiState.value is StudyImportUiState.PreviewReady }
            val stagedFile = (vm.importUiState.value as StudyImportUiState.PreviewReady).sessionPreview.preview.stagedFile

            vm.confirmStagedImport()
            withTimeout(5_000L) { enteredTxSuccessBoundary.await() }

            assertTrue(vm.importUiState.value is StudyImportUiState.Importing)
            assertEquals(ImportPhase.ACTIVE, coordinator.importPhase.value)
            assertEquals(0L, coordinator.dbGeneration.value)

            vm.cancelActiveImport()
            releaseTxSuccessBoundary.complete(Unit)

            pumpUntil(mainDispatcher, ioDispatcher) {
                vm.importUiState.value !is StudyImportUiState.Importing && !stagedFile.exists()
            }

            assertEquals(1, txSuccessBoundaryHits.get())
            assertTrue(
                "Expected StudyImportUiState.Succeeded when cancellation loses at SQLite transaction-success handoff, got ${vm.importUiState.value}",
                vm.importUiState.value is StudyImportUiState.Succeeded
            )
            val success = vm.importUiState.value as StudyImportUiState.Succeeded
            assertEquals(1L, success.resultingGeneration)
            assertEquals(1L, coordinator.dbGeneration.value)
            assertEquals(ImportPhase.IDLE, coordinator.importPhase.value)
            assertEquals("Committed At TxSuccess Boundary", db.userProfileDao().getProfile()?.displayName)
            assertNoStagedFilesRemain()

            vm.dismissImportFeedback()
            assertEquals(StudyImportUiState.Idle, vm.importUiState.value)
            assertTrue(vm.requestImportLaunch())
            assertEquals(StudyImportUiState.SelectingFile, vm.importUiState.value)
        } finally {
            hooks.armed.set(false)
            releaseTxSuccessBoundary.complete(Unit)
            store.clear()
            Dispatchers.resetMain()
        }
    }

    companion object {
        const val TEST_SAF_AUTHORITY = "com.example.test.phase2c.vm.saf.documents"
    }

    class VmTestSafDocumentsProvider : DocumentsProvider() {
        data class DocEntry(
            val docId: String,
            val displayName: String,
            val file: File,
            val openGate: CompletableDeferred<Unit>? = null,
            val queryException: RuntimeException? = null
        )

        override fun onCreate(): Boolean = true

        override fun queryRoots(projection: Array<out String>?): Cursor =
            MatrixCursor(projection ?: arrayOf(DocumentsContract.Root.COLUMN_ROOT_ID))

        override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
            val entry = entries[documentId] ?: throw FileNotFoundException("Missing doc $documentId")
            entry.queryException?.let { throw it }
            val cols = projection ?: arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                OpenableColumns.DISPLAY_NAME,
                OpenableColumns.SIZE,
                DocumentsContract.Document.COLUMN_MIME_TYPE
            )
            val cursor = MatrixCursor(cols)
            val row = cols.map<String, Any?> { col ->
                when (col) {
                    DocumentsContract.Document.COLUMN_DOCUMENT_ID -> entry.docId
                    OpenableColumns.DISPLAY_NAME -> entry.displayName
                    OpenableColumns.SIZE -> entry.file.length()
                    DocumentsContract.Document.COLUMN_MIME_TYPE -> "application/json"
                    else -> null
                }
            }.toTypedArray()
            cursor.addRow(row)
            return cursor
        }

        override fun queryChildDocuments(
            parentDocumentId: String?,
            projection: Array<out String>?,
            sortOrder: String?
        ): Cursor = MatrixCursor(projection ?: arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID))

        override fun openDocument(
            documentId: String,
            mode: String,
            signal: CancellationSignal?
        ): ParcelFileDescriptor {
            val entry = entries[documentId] ?: throw FileNotFoundException("Missing doc $documentId")
            readCounts.computeIfAbsent(documentId) { AtomicInteger(0) }.incrementAndGet()
            entry.openGate?.let { gate -> runBlocking { gate.await() } }
            return ParcelFileDescriptor.open(entry.file, ParcelFileDescriptor.MODE_READ_ONLY)
        }

        companion object {
            private val entries = ConcurrentHashMap<String, DocEntry>()
            private val readCounts = ConcurrentHashMap<String, AtomicInteger>()
            private val rootDir: File by lazy {
                File(
                    ApplicationProvider.getApplicationContext<Context>().cacheDir,
                    "phase2c_vm_saf_provider"
                ).apply { mkdirs() }
            }

            fun reset() {
                entries.values.forEach { it.file.delete() }
                entries.clear()
                readCounts.clear()
            }

            fun putDocument(
                docId: String,
                displayName: String,
                content: ByteArray,
                openGate: CompletableDeferred<Unit>? = null,
                queryException: RuntimeException? = null
            ): Uri {
                val file = File(rootDir, "$docId.json").apply {
                    parentFile?.mkdirs()
                    writeBytes(content)
                }
                entries[docId] = DocEntry(docId, displayName, file, openGate, queryException)
                return DocumentsContract.buildDocumentUri(TEST_SAF_AUTHORITY, docId)
            }

            fun readOpenCallsFor(docId: String): Int = readCounts[docId]?.get() ?: 0
        }
    }
}

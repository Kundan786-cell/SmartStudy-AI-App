package com.example

import android.app.Application
import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.example.data.ai.AiMentorAvailability
import com.example.data.ai.AiMentorUnavailableException
import com.example.data.ai.GeminiClient
import com.example.data.db.AppDatabase
import com.example.data.db.DatabaseCoordinatorRegistry
import com.example.data.db.DatabaseMutationCoordinator
import com.example.data.db.ImportBeginResult
import com.example.data.db.ImportPhase
import com.example.data.db.MutationResult
import com.example.data.db.SnapshotReadResult
import com.example.data.model.BacklogEntity
import com.example.data.model.ChapterEntity
import com.example.data.model.ChatMessageEntity
import com.example.data.model.StudyLogEntity
import com.example.data.model.SubjectEntity
import com.example.data.model.TaskEntity
import com.example.data.model.UserProfileEntity
import com.example.data.model.VersionedSnapshotState
import com.example.data.repository.BacklogCommitStore
import com.example.data.repository.BacklogPlanItem
import com.example.data.repository.BacklogRecoveryManager
import com.example.data.repository.BacklogRecoveryPlanResult
import com.example.data.repository.StudyRepository
import com.example.data.repository.TaskValidationResult
import com.example.viewmodel.PomodoroClock
import com.example.viewmodel.StudyViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.time.LocalDate
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
@Config(sdk = [36], application = Application::class)
class RepositoryMutationGenerationTest {

    private lateinit var context: Context
    private val openDatabases = mutableListOf<AppDatabase>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        openDatabases.forEach { db ->
            runCatching { db.close() }
        }
        openDatabases.clear()
    }

    private fun createDatabase(queryExecutorThreads: Int = 2): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .setQueryExecutor(Executors.newFixedThreadPool(queryExecutorThreads))
            .setTransactionExecutor(Executors.newFixedThreadPool(queryExecutorThreads))
            .build()
            .also { openDatabases.add(it) }

    private suspend fun seedBaselineData(
        db: AppDatabase,
        tag: String = "Base",
        includeBacklogsAndLogs: Boolean = true
    ) {
        db.withTransaction {
            db.userProfileDao().insertOrUpdate(
                UserProfileEntity(
                    id = 1L,
                    displayName = "$tag Student",
                    onboardingCompleted = true,
                    streakCurrent = 1,
                    streakLongest = 1,
                    lastActiveDate = "2026-03-09",
                    productiveTimeSlots = "EARLY_MORNING,EVENING"
                )
            )
            db.subjectDao().insertAll(
                listOf(
                    SubjectEntity(
                        id = "physics",
                        name = "$tag Physics",
                        colorHex = "#3B82F6",
                        iconName = "atom",
                        totalChapters = 99,
                        completedChapters = 77,
                        priorityScore = 5
                    )
                )
            )
            db.chapterDao().insertAll(
                listOf(
                    ChapterEntity(
                        id = "ch_${tag}_1",
                        subjectId = "physics",
                        name = "$tag Kinematics",
                        classLevel = "11",
                        weightageInTargetExam = "HIGH",
                        status = "NOT_STARTED",
                        confidenceLevel = 2
                    ),
                    ChapterEntity(
                        id = "ch_${tag}_2",
                        subjectId = "physics",
                        name = "$tag Optics",
                        classLevel = "12",
                        weightageInTargetExam = "HIGH",
                        status = "MASTERED",
                        confidenceLevel = 5
                    )
                )
            )
            val taskId = db.taskDao().insertTask(
                TaskEntity(
                    subjectId = "physics",
                    chapterId = "ch_${tag}_1",
                    title = "$tag Existing Task",
                    status = "PENDING",
                    scheduledDate = "2026-03-10",
                    scheduledStartTime = "08:00",
                    estimatedMinutes = 60,
                    actualMinutesSpent = 0
                )
            )
            if (includeBacklogsAndLogs) {
                db.studyLogDao().insertLog(
                    StudyLogEntity(
                        taskId = taskId,
                        subjectId = "physics",
                        sessionMinutes = 25,
                        sessionDate = "2026-03-10",
                        timestamp = 1_000L
                    )
                )
                db.backlogDao().insertBacklog(
                    BacklogEntity(
                        id = "bl_${tag}_1",
                        subjectId = "physics",
                        chapterName = "$tag Chapter",
                        topicTitle = "$tag Topic",
                        urgency = "HIGH",
                        difficulty = "MODERATE",
                        estimatedHoursToClear = 2.0f,
                        recoveredHours = 0f,
                        status = "UNRESOLVED",
                        createdAt = 2_000L
                    )
                )
                db.chatDao().insertMessage(
                    ChatMessageEntity(
                        role = "user",
                        content = "$tag question",
                        timestamp = 3_000L
                    )
                )
            }
        }
    }

    private suspend fun commitImportReplacingAllTables(
        db: AppDatabase,
        coordinator: DatabaseMutationCoordinator,
        tag: String
    ) {
        val session = (coordinator.beginImport() as ImportBeginResult.Acquired).session
        coordinator.activateImportAndRunTransaction(db, session) {
            db.clearAllTables()
            seedBaselineData(db, tag = tag)
        }
    }

    private suspend fun captureSnapshotTuple(db: AppDatabase): String = db.withTransaction {
        val profile = db.userProfileDao().getProfile()
        val subjects = db.subjectDao().getAllSubjectsSync()
        val chapters = db.chapterDao().getAllChaptersSync()
        val tasks = db.taskDao().getAllTasksSync()
        val logs = db.studyLogDao().getAllLogsSync()
        val backlogs = db.backlogDao().getAllBacklogsSync()
        val chats = db.chatDao().getAllMessagesSync()
        listOf(profile, subjects, chapters, tasks, logs, backlogs, chats).joinToString("|")
    }

    // 1. All 16 mutating repository APIs + 2 non-Flow reads succeed at matching generation when IDLE.
    @Test
    fun allRepositoryMutationsAndReadsSucceedAtMatchingGenerationWhenIdle() = runBlocking {
        // Part A: Startup seed succeeds at gen 0 and returns false when already seeded
        val seedDb = createDatabase()
        val seedRepo = StudyRepository(seedDb, Dispatchers.IO) { Result.success("Seeded AI reply") }
        val firstSeed = seedRepo.initializeDatabaseIfEmpty()
        assertEquals(MutationResult.Success(true, 0L), firstSeed)
        val secondSeed = seedRepo.initializeDatabaseIfEmpty()
        assertEquals(MutationResult.Success(false, 0L), secondSeed)

        // Part B: All 15 remaining mutations + 2 non-Flow reads succeed cleanly on controlled dataset
        val db = createDatabase()
        seedBaselineData(db, tag = "Idle")
        val repository = StudyRepository(db, Dispatchers.IO) { prompt ->
            Result.success("Mentor reply for $prompt")
        }
        val today = LocalDate.of(2026, 3, 10)
        val gen = (repository.readVersionedSnapshot() as SnapshotReadResult.Available).generation
        assertEquals(0L, gen)

        // 1. reconcileSubjectCounts
        assertEquals(MutationResult.Success(Unit, 0L), repository.reconcileSubjectCounts(gen))
        val reconciledPhysics = db.subjectDao().getSubjectById("physics")!!
        assertEquals(2, reconciledPhysics.totalChapters)
        assertEquals(1, reconciledPhysics.completedChapters)

        // 2. reconcileStreakForToday (2 consecutive days of study logs -> streakCurrent updates from 1 to 2)
        db.studyLogDao().insertLog(
            StudyLogEntity(
                taskId = null,
                subjectId = "physics",
                sessionMinutes = 20,
                sessionDate = today.minusDays(1).toString(),
                timestamp = 500L
            )
        )
        assertEquals(MutationResult.Success(Unit, 0L), repository.reconcileStreakForToday(gen, today))
        assertEquals(2, db.userProfileDao().getProfile()!!.streakCurrent)

        // 3. updateProfile
        val currentProfile = db.userProfileDao().getProfile()!!
        assertEquals(
            MutationResult.Success(Unit, 0L),
            repository.updateProfile(currentProfile.copy(displayName = "Updated Aspirant"), gen)
        )
        assertEquals("Updated Aspirant", db.userProfileDao().getProfile()!!.displayName)

        // 4. Targeted chapter mutations: confidence + status advance + explicit setChapterStatus
        val chapter1 = db.chapterDao().getAllChaptersSync().first { it.id == "ch_Idle_1" }
        assertEquals(
            MutationResult.Success(true, 0L),
            repository.updateChapterConfidence(chapter1.id, 5, gen)
        )
        assertEquals(
            MutationResult.Success(true, 0L),
            repository.setChapterStatus(chapter1.id, "MASTERED", gen)
        )
        assertEquals(2, db.subjectDao().getSubjectById("physics")!!.completedChapters)
        assertEquals(
            MutationResult.Success(true, 0L),
            repository.advanceChapterStatus(chapter1.id, gen)
        )
        assertEquals("NOT_STARTED", db.chapterDao().getChapterByIdSync(chapter1.id)!!.status)
        assertEquals(5, db.chapterDao().getChapterByIdSync(chapter1.id)!!.confidenceLevel)
        assertEquals(1, db.subjectDao().getSubjectById("physics")!!.completedChapters)

        // 5. addTask
        val addResult = repository.addTask(
            TaskEntity(
                subjectId = "physics",
                title = "Added Task",
                scheduledDate = today.plusDays(2).toString(),
                scheduledStartTime = "14:00",
                estimatedMinutes = 45
            ),
            expectedGeneration = gen
        )
        assertTrue(addResult is MutationResult.Success)
        val addedTaskId = (addResult as MutationResult.Success).value
        assertTrue(addedTaskId > 0L)

        // 6. updateTask
        val addedTask = db.taskDao().getTaskById(addedTaskId)!!
        assertEquals(
            MutationResult.Success(Unit, 0L),
            repository.updateTask(addedTask.copy(title = "Edited Task"), gen)
        )
        assertEquals("Edited Task", db.taskDao().getTaskById(addedTaskId)!!.title)

        // 7. toggleTaskCompletion
        val editedTask = db.taskDao().getTaskById(addedTaskId)!!
        assertEquals(
            MutationResult.Success(true, 0L),
            repository.toggleTaskCompletion(addedTaskId, expectedGeneration = gen, today = today)
        )
        assertEquals("COMPLETED", db.taskDao().getTaskById(addedTaskId)!!.status)

        // 8. recordStudySession
        val initialTaskId = db.taskDao().getAllTasksSync().first { it.title == "Idle Existing Task" }.id
        assertEquals(
            MutationResult.Success(Unit, 0L),
            repository.recordStudySession(initialTaskId, "physics", 15, expectedGeneration = gen, today = today)
        )

        // 9. getLoggedMinutesForTask (SnapshotReadResult)
        val loggedRead = repository.getLoggedMinutesForTask(initialTaskId)
        assertEquals(SnapshotReadResult.Available(40, 0L), loggedRead)

        // 10. deleteTask
        assertEquals(
            MutationResult.Success(true, 0L),
            repository.deleteTask(addedTaskId, expectedGeneration = gen)
        )
        assertNull(db.taskDao().getTaskById(addedTaskId))

        // 11. addBacklog
        val newBacklog = BacklogEntity(
            id = "bl_Added",
            subjectId = "physics",
            chapterName = "Waves",
            topicTitle = "Doppler Effect",
            estimatedHoursToClear = 1.0f,
            status = "UNRESOLVED"
        )
        assertEquals(MutationResult.Success(Unit, 0L), repository.addBacklog(newBacklog, gen))
        assertNotNull(db.backlogDao().getBacklogById("bl_Added"))

        // 12. updateBacklog
        assertEquals(
            MutationResult.Success(Unit, 0L),
            repository.updateBacklog(newBacklog.copy(topicTitle = "Doppler Revised"), gen)
        )
        assertEquals("Doppler Revised", db.backlogDao().getBacklogById("bl_Added")!!.topicTitle)

        // 13. generateBacklogRecoveryPlan (SnapshotReadResult)
        val planRead = repository.generateBacklogRecoveryPlan(
            backlogs = listOf(db.backlogDao().getBacklogById("bl_Added")!!),
            dailyBufferHours = 2.0f,
            today = today
        )
        assertTrue(planRead is SnapshotReadResult.Available)
        val planAvailable = planRead as SnapshotReadResult.Available
        assertEquals(0L, planAvailable.generation)
        assertEquals(1, planAvailable.value.scheduledItems.size)

        // 14. commitBacklogPlanToTasks
        val commitResult = repository.commitBacklogPlanToTasks(planAvailable.value, expectedGeneration = gen)
        assertTrue(commitResult is MutationResult.Success)
        assertEquals(1, (commitResult as MutationResult.Success).value.createdTasksCount)

        // 15. deleteBacklog (on unlinked zero-progress backlog)
        val deletableBacklog = db.backlogDao().getBacklogById("bl_Idle_1")!!
        assertEquals(MutationResult.Success(Unit, 0L), repository.deleteBacklog(deletableBacklog, gen))
        assertNull(db.backlogDao().getBacklogById("bl_Idle_1"))

        // 16. sendChatMessage & 17. clearChat
        val chatReply = repository.sendChatMessage("Explain Gauss Law", gen)
        assertEquals(MutationResult.Success("Mentor reply for Explain Gauss Law", 0L), chatReply)
        assertEquals(3, db.chatDao().getAllMessagesSync().size)

        assertEquals(MutationResult.Success(Unit, 0L), repository.clearChat(gen))
        assertTrue(db.chatDao().getAllMessagesSync().isEmpty())
    }

    // 2. PENDING import rejects ALL generation-scoped mutations and startup seed, leaving DB untouched.
    @Test
    fun pendingImportRejectsAllMutationsAndReadsLeavingDatabaseUntouched() = runBlocking {
        // Fresh DB for startup seed check during PENDING
        val freshDb = createDatabase()
        val freshCoordinator = DatabaseCoordinatorRegistry.forDatabase(freshDb)
        val freshRepo = StudyRepository(freshDb, Dispatchers.IO)
        val freshSession = (freshCoordinator.beginImport() as ImportBeginResult.Acquired).session
        assertEquals(
            MutationResult.Rejected.ImportInProgress(ImportPhase.PENDING),
            freshRepo.initializeDatabaseIfEmpty()
        )
        assertEquals(
            MutationResult.Rejected.ImportInProgress(ImportPhase.PENDING),
            freshRepo.initializeDatabaseIfEmptyInternal()
        )
        assertNull(freshDb.userProfileDao().getProfile())
        freshCoordinator.endImportAfterFailureOrCancellation(freshSession)

        // Seeded DB for all 15 generation-scoped mutations + 2 reads
        val db = createDatabase()
        seedBaselineData(db, tag = "PendingGuard")
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val repository = StudyRepository(db, Dispatchers.IO)
        val today = LocalDate.of(2026, 3, 10)
        val plan = (
            repository.generateBacklogRecoveryPlan(
                backlogs = listOf(db.backlogDao().getBacklogById("bl_PendingGuard_1")!!),
                dailyBufferHours = 2.0f,
                today = today
            ) as SnapshotReadResult.Available
            ).value
        val existingProfile = db.userProfileDao().getProfile()!!
        val existingChapter = db.chapterDao().getAllChaptersSync().first()
        val existingTask = db.taskDao().getAllTasksSync().first()
        val existingBacklog = db.backlogDao().getBacklogById("bl_PendingGuard_1")!!
        val beforeSnapshot = captureSnapshotTuple(db)

        val session = (coordinator.beginImport() as ImportBeginResult.Acquired).session
        val rejected = MutationResult.Rejected.ImportInProgress(ImportPhase.PENDING)

        assertEquals(rejected, repository.reconcileSubjectCounts(0L))
        assertEquals(rejected, repository.reconcileStreakForToday(0L, today))
        assertEquals(rejected, repository.updateProfile(existingProfile.copy(displayName = "Nope"), 0L))
        assertEquals(rejected, repository.updateChapterConfidence(existingChapter.id, 5, 0L))
        assertEquals(rejected, repository.advanceChapterStatus(existingChapter.id, 0L))
        assertEquals(rejected, repository.setChapterStatus(existingChapter.id, "MASTERED", 0L))
        assertEquals(
            rejected,
            repository.addTask(
                TaskEntity(subjectId = "physics", title = "Nope", scheduledDate = today.toString()),
                0L
            )
        )
        assertEquals(rejected, repository.updateTask(existingTask.copy(title = "Nope"), 0L))
        assertEquals(rejected, repository.toggleTaskCompletion(existingTask.id, 0L, today))
        assertEquals(rejected, repository.deleteTask(existingTask.id, 0L))
        assertEquals(
            rejected,
            repository.addBacklog(
                BacklogEntity(id = "bl_nope", subjectId = "physics", chapterName = "N", topicTitle = "N"),
                0L
            )
        )
        assertEquals(rejected, repository.updateBacklog(existingBacklog.copy(topicTitle = "Nope"), 0L))
        assertEquals(rejected, repository.deleteBacklog(existingBacklog, 0L))
        assertEquals(rejected, repository.recordStudySession(existingTask.id, "physics", 20, 0L, today))
        assertEquals(rejected, repository.clearChat(0L))
        assertEquals(rejected, repository.sendChatMessage("Blocked message", 0L))
        assertEquals(rejected, repository.commitBacklogPlanToTasks(plan, 0L))
        assertEquals(rejected, repository.commitBacklogPlanToTasks(BacklogRecoveryPlanResult(), 0L))

        // Both non-Flow reads must suppress during PENDING
        assertEquals(
            SnapshotReadResult.SuppressedImportInProgress(ImportPhase.PENDING),
            repository.getLoggedMinutesForTask(existingTask.id)
        )
        assertEquals(
            SnapshotReadResult.SuppressedImportInProgress(ImportPhase.PENDING),
            repository.generateBacklogRecoveryPlan(listOf(existingBacklog), 2.0f, today)
        )

        assertEquals(beforeSnapshot, captureSnapshotTuple(db))
        coordinator.endImportAfterFailureOrCancellation(session)
    }

    // 3. Stale generation (expected=0, actual=1) after committed import rejects EVERY mutation without touching imported DB.
    @Test
    fun staleGenerationRejectsAllMutationsWithoutMutatingImportedData() = runBlocking {
        val db = createDatabase()
        seedBaselineData(db, tag = "PreImport")
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val repository = StudyRepository(db, Dispatchers.IO)
        val today = LocalDate.of(2026, 3, 10)

        // Capture plan & entities BEFORE import at generation = 0
        val gen0Snapshot = (repository.readVersionedSnapshot() as SnapshotReadResult.Available).value
        assertEquals(0L, gen0Snapshot.generation)
        val oldProfile = gen0Snapshot.userProfile!!
        val oldChapter = gen0Snapshot.chapters.first()
        val oldTask = gen0Snapshot.tasks.first()
        val oldBacklog = gen0Snapshot.backlogs.first()
        val oldPlan = (
            repository.generateBacklogRecoveryPlan(
                backlogs = listOf(oldBacklog),
                dailyBufferHours = 2.0f,
                today = today
            ) as SnapshotReadResult.Available
            ).value
        assertTrue(oldPlan.scheduledItems.isNotEmpty())

        // Also seed a non-deletable backlog with progress in gen1 to verify guard checks stale generation before domain deletion
        commitImportReplacingAllTables(db, coordinator, tag = "ImportedGen1")
        assertEquals(1L, (repository.readVersionedSnapshot() as SnapshotReadResult.Available).generation)
        val gen1SnapshotString = captureSnapshotTuple(db)

        val expectedStale = MutationResult.Rejected.StaleGeneration(expected = 0L, actual = 1L)

        assertEquals(expectedStale, repository.reconcileSubjectCounts(0L))
        assertEquals(expectedStale, repository.reconcileStreakForToday(0L, today))
        assertEquals(expectedStale, repository.updateProfile(oldProfile.copy(displayName = "Stale Profile"), 0L))
        assertEquals(expectedStale, repository.updateChapterConfidence(oldChapter.id, 5, 0L))
        assertEquals(expectedStale, repository.advanceChapterStatus(oldChapter.id, 0L))
        assertEquals(expectedStale, repository.setChapterStatus(oldChapter.id, "MASTERED", 0L))
        assertEquals(expectedStale, repository.setChapterStatus(oldChapter.id, "INVALID_STATUS", 0L))
        assertEquals(
            expectedStale,
            repository.addTask(
                TaskEntity(subjectId = "physics", title = "Stale Task", scheduledDate = today.toString()),
                0L
            )
        )
        assertEquals(expectedStale, repository.updateTask(oldTask.copy(title = "Stale Edit"), 0L))
        assertEquals(expectedStale, repository.toggleTaskCompletion(oldTask.id, 0L, today))
        assertEquals(expectedStale, repository.deleteTask(oldTask.id, 0L))
        assertEquals(
            expectedStale,
            repository.addBacklog(
                BacklogEntity(id = "bl_stale", subjectId = "physics", chapterName = "S", topicTitle = "S"),
                0L
            )
        )
        assertEquals(expectedStale, repository.updateBacklog(oldBacklog.copy(topicTitle = "Stale Backlog"), 0L))
        assertEquals(expectedStale, repository.deleteBacklog(oldBacklog, 0L))
        assertEquals(expectedStale, repository.recordStudySession(oldTask.id, "physics", 30, 0L, today))
        assertEquals(expectedStale, repository.clearChat(0L))
        assertEquals(expectedStale, repository.sendChatMessage("Stale AI question", 0L))
        assertEquals(expectedStale, repository.commitBacklogPlanToTasks(oldPlan, 0L))
        // Empty plan MUST ALSO reject stale generation!
        assertEquals(expectedStale, repository.commitBacklogPlanToTasks(BacklogRecoveryPlanResult(), 0L))

        // Imported gen=1 DB remains 100% untouched
        assertEquals(gen1SnapshotString, captureSnapshotTuple(db))
        assertEquals(1L, coordinator.dbGeneration.value)
    }

    // 4. ACTIVE import behavior: startup seed & mutations serialize/reject cleanly without touching active import,
    //    while normal reads suppress when ACTIVE or reflect new generation after commit.
    @Test
    fun activeImportSuppressesReadsAndRejectsQueuedMutations() = runBlocking {
        val db = createDatabase(queryExecutorThreads = 4)
        seedBaselineData(db, tag = "BeforeActive")
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val repository = StudyRepository(db, Dispatchers.IO)

        val session = (coordinator.beginImport() as ImportBeginResult.Acquired).session
        val insideActiveImport = CompletableDeferred<Unit>()
        val releaseActiveImport = CompletableDeferred<Unit>()

        val importJob = launch(Dispatchers.IO) {
            coordinator.activateImportAndRunTransaction(db, session) {
                db.clearAllTables()
                seedBaselineData(db, tag = "ActiveCommitted")
                insideActiveImport.complete(Unit)
                releaseActiveImport.await()
            }
        }
        insideActiveImport.await()
        assertEquals(ImportPhase.ACTIVE, coordinator.importPhase.value)

        // Attempt a stale gen=0 mutation while ACTIVE -> waits on mutex, then sees IDLE gen=1 -> StaleGeneration(0, 1)
        val queuedMutation = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            repository.clearChat(expectedGeneration = 0L)
        }
        val queuedRead = async(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            repository.getLoggedMinutesForTask(1L)
        }

        // Release import commit -> phase returns to IDLE and generation increments to 1L
        releaseActiveImport.complete(Unit)
        importJob.join()

        assertEquals(MutationResult.Rejected.StaleGeneration(expected = 0L, actual = 1L), queuedMutation.await())
        val readAfterActive = queuedRead.await()
        assertTrue(readAfterActive is SnapshotReadResult.Available)
        assertEquals(1L, (readAfterActive as SnapshotReadResult.Available).generation)
        assertEquals("ActiveCommitted question", db.chatDao().getAllMessagesSync().single().content)
    }

    // 5. sendChatMessage releases mutex during AI I/O, defers DB writes until post-provider commit,
    //    and rejects both user & model insertion if import commits mid-request.
    @Test
    fun sendChatMessageReleasesMutexDuringAiProviderAndRejectsReplyIfImportCommitsMidRequest() = runBlocking {
        val db = createDatabase(queryExecutorThreads = 4)
        seedBaselineData(db, tag = "ChatBefore")
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)

        val aiEntered = CompletableDeferred<Unit>()
        val releaseAi = CompletableDeferred<Unit>()
        val repository = StudyRepository(db, Dispatchers.IO) {
            aiEntered.complete(Unit)
            releaseAi.await()
            Result.success("Stale pre-import AI mentor answer")
        }

        val chatJob = async(Dispatchers.IO) {
            repository.sendChatMessage("How to solve rotational inertia?", expectedGeneration = 0L)
        }
        withTimeout(5_000L) { aiEntered.await() }

        // While AI network call is suspended, mutex MUST be unlocked AND neither user nor model is persisted yet!
        val readDuringAi = withTimeout(2_000L) {
            coordinator.withNormalReadLock(db) { generation ->
                generation to db.chatDao().getAllMessagesSync().map { it.role to it.content }
            }
        }
        assertTrue(readDuringAi is SnapshotReadResult.Available)
        val pair = (readDuringAi as SnapshotReadResult.Available).value
        assertEquals(0L, pair.first)
        assertEquals(listOf("user" to "ChatBefore question"), pair.second)

        // Now perform a FULL import while AI call is still suspended (proving import is NOT blocked and gen becomes 1L)
        withTimeout(5_000L) {
            commitImportReplacingAllTables(db, coordinator, tag = "ChatImported")
        }
        assertEquals(1L, coordinator.dbGeneration.value)

        // Release suspended AI call -> post-provider commit must fail with StaleGeneration(0, 1)
        // and write NEITHER the stale user prompt NOR the stale model reply into gen=1!
        releaseAi.complete(Unit)
        val chatResult = chatJob.await()
        assertEquals(MutationResult.Rejected.StaleGeneration(expected = 0L, actual = 1L), chatResult)

        val messagesInGen1 = db.chatDao().getAllMessagesSync()
        assertEquals(1, messagesInGen1.size)
        assertEquals("ChatImported question", messagesInGen1.single().content)
        assertFalse(messagesInGen1.any { it.content == "How to solve rotational inertia?" })
        assertFalse(messagesInGen1.any { it.content.contains("Stale pre-import AI mentor answer") })
    }

    // 6. commitBacklogPlanToTasks preserves per-backlog partial failure isolation under outer coordinator mutex.
    @Test
    fun commitBacklogPlanToTasksPreservesPerBacklogPartialFailureUnderCoordinatorLock() = runBlocking {
        val db = createDatabase(queryExecutorThreads = 4)
        val today = LocalDate.of(2026, 3, 10)
        val yesterday = today.minusDays(1)
        val tomorrow = today.plusDays(1)

        val blFail = BacklogEntity(
            id = "bl_fail",
            subjectId = "physics",
            chapterName = "Optics",
            topicTitle = "Failing Backlog",
            status = "SCHEDULED",
            scheduledRecoveryDate = yesterday.toString()
        )
        val blOk = BacklogEntity(
            id = "bl_ok",
            subjectId = "chemistry",
            chapterName = "Equilibrium",
            topicTitle = "Healthy Backlog",
            status = "UNRESOLVED"
        )
        db.withTransaction {
            db.userProfileDao().insertOrUpdate(UserProfileEntity(id = 1L, onboardingCompleted = true))
            db.backlogDao().insertAll(listOf(blFail, blOk))
        }
        val overdueFailTaskId = db.taskDao().insertTask(
            TaskEntity(
                subjectId = "physics",
                title = "Overdue Fail Task",
                status = "PENDING",
                scheduledDate = yesterday.toString(),
                estimatedMinutes = 60,
                actualMinutesSpent = 0,
                isBacklog = true,
                backlogReferenceId = blFail.id
            )
        )

        val planWithPartialFailure = BacklogRecoveryPlanResult(
            scheduledItems = listOf(
                // Valid item #1 for bl_fail (inside same tx as overdue reconciliation)
                BacklogPlanItem(
                    backlogId = blFail.id,
                    dayOffset = 1,
                    dateString = tomorrow.toString(),
                    subjectId = "physics",
                    topicTitle = "Failing Backlog",
                    allocatedMinutes = 45,
                    startTime = "06:00",
                    recommendedSlot = "Early Morning",
                    priority = "HIGH"
                ),
                // Invalid item #2 for bl_fail (allocatedMinutes <= 0 triggers throw inside bl_fail tx AFTER #1 and MISSED!)
                BacklogPlanItem(
                    backlogId = blFail.id,
                    dayOffset = 1,
                    dateString = tomorrow.toString(),
                    subjectId = "physics",
                    topicTitle = "Failing Backlog",
                    allocatedMinutes = 0,
                    startTime = "07:00",
                    recommendedSlot = "Early Morning",
                    priority = "HIGH"
                ),
                // Valid item for bl_ok (separate per-backlog transaction)
                BacklogPlanItem(
                    backlogId = blOk.id,
                    dayOffset = 1,
                    dateString = tomorrow.toString(),
                    subjectId = "chemistry",
                    topicTitle = "Healthy Backlog",
                    allocatedMinutes = 60,
                    startTime = "18:00",
                    recommendedSlot = "Evening",
                    priority = "MEDIUM"
                )
            ),
            missedTaskIdsByBacklog = mapOf(blFail.id to listOf(overdueFailTaskId)),
            planningDate = today.toString()
        )

        val repository = StudyRepository(db, Dispatchers.IO)
        val result = repository.commitBacklogPlanToTasks(planWithPartialFailure, expectedGeneration = 0L)
        assertTrue(result is MutationResult.Success)
        val commitResult = (result as MutationResult.Success).value
        assertEquals(0L, result.resultingGeneration)
        assertTrue(commitResult.hasPartialFailure)
        assertEquals(1, commitResult.createdTasksCount)

        // bl_fail rolled back completely (overdue task still PENDING, invalid/partial item NOT created, status unchanged)
        val failTasks = db.taskDao().getTasksForBacklogSync(blFail.id)
        assertEquals(1, failTasks.size)
        assertEquals("PENDING", failTasks.single().status)
        assertEquals("SCHEDULED", db.backlogDao().getBacklogById(blFail.id)!!.status)

        // bl_ok committed cleanly in its own transaction
        val okTasks = db.taskDao().getTasksForBacklogSync(blOk.id)
        assertEquals(1, okTasks.size)
        assertEquals(tomorrow.toString(), okTasks.single().scheduledDate)
        assertEquals("SCHEDULED", db.backlogDao().getBacklogById(blOk.id)!!.status)
    }

    // 7. Domain failures (e.g., deleteBacklog on linked task) and mid-mutation cancellation release coordinator locks cleanly.
    @Test
    fun domainFailuresAndCancellationReleaseLocksCleanlyWithoutPartialWrites() = runBlocking {
        // Part A: deleteBacklog IllegalStateException releases mutex cleanly
        val db = createDatabase()
        seedBaselineData(db, tag = "CancelTest")
        val backlogWithTask = db.backlogDao().getBacklogById("bl_CancelTest_1")!!
        db.taskDao().insertTask(
            TaskEntity(
                subjectId = "physics",
                title = "Linked Task",
                scheduledDate = "2026-03-11",
                isBacklog = true,
                backlogReferenceId = backlogWithTask.id
            )
        )
        val repository = StudyRepository(db, Dispatchers.IO)
        val failDelete = runCatching { repository.deleteBacklog(backlogWithTask, expectedGeneration = 0L) }
        assertTrue(failDelete.exceptionOrNull() is IllegalStateException)

        // Mutex must be free for subsequent mutations and snapshot reads
        val nextTask = repository.addTask(
            TaskEntity(subjectId = "physics", title = "After Domain Error", scheduledDate = "2026-03-11"),
            expectedGeneration = 0L
        )
        assertTrue(nextTask is MutationResult.Success)

        // Part B: Cancellation mid-startup-seed rolls back Room tx and releases coordinator mutex cleanly
        val cancelDb = createDatabase(queryExecutorThreads = 4)
        val cancelRepo = StudyRepository(cancelDb, Dispatchers.IO)
        val cancelCoordinator = DatabaseCoordinatorRegistry.forDatabase(cancelDb)
        val enteredSeed = CompletableDeferred<Unit>()
        val seedJob = launch(Dispatchers.IO) {
            cancelRepo.initializeDatabaseIfEmptyInternal {
                enteredSeed.complete(Unit)
                awaitCancellation()
            }
        }
        withTimeout(5_000L) { enteredSeed.await() }
        seedJob.cancelAndJoin()

        // All 7 tables must remain empty after mid-tx cancellation, and coordinator lock must be released
        assertNull(cancelDb.userProfileDao().getProfile())
        assertTrue(cancelDb.subjectDao().getAllSubjectsSync().isEmpty())
        assertTrue(cancelDb.taskDao().getAllTasksSync().isEmpty())
        assertEquals(ImportPhase.IDLE, cancelCoordinator.importPhase.value)

        // Subsequent seed recovers and succeeds at generation 0
        assertEquals(MutationResult.Success(true, 0L), cancelRepo.initializeDatabaseIfEmpty())
        assertNotNull(cancelDb.userProfileDao().getProfile())

        // Part C: Startup seed after a failed/cancelled import sees recovered data cleanly without overwriting
        val recoveryDb = createDatabase()
        val recoveryCoordinator = DatabaseCoordinatorRegistry.forDatabase(recoveryDb)
        val recoveryRepo = StudyRepository(recoveryDb, Dispatchers.IO)
        val session = (recoveryCoordinator.beginImport() as ImportBeginResult.Acquired).session
        recoveryCoordinator.endImportAfterFailureOrCancellation(session)
        assertEquals(MutationResult.Success(true, 0L), recoveryRepo.initializeDatabaseIfEmpty())
        assertNotNull(recoveryDb.userProfileDao().getProfile())
    }

    // 8. Non-Flow reads reflect generation transitions accurately and suppress during PENDING.
    @Test
    fun nonFlowReadsReflectPostImportGenerationAndSuppressWhenPending() = runBlocking {
        val db = createDatabase()
        seedBaselineData(db, tag = "ReadGen")
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val repository = StudyRepository(db, Dispatchers.IO)
        val today = LocalDate.of(2026, 3, 10)

        val gen0TaskId = db.taskDao().getAllTasksSync().single().id
        val gen0Logs = repository.getLoggedMinutesForTask(gen0TaskId)
        assertEquals(SnapshotReadResult.Available(25, 0L), gen0Logs)

        // Commit import with 60m log in gen=1
        val session = (coordinator.beginImport() as ImportBeginResult.Acquired).session
        coordinator.activateImportAndRunTransaction(db, session) {
            db.clearAllTables()
            seedBaselineData(db, tag = "ReadGen1", includeBacklogsAndLogs = false)
            val taskId = db.taskDao().getAllTasksSync().single().id
            db.studyLogDao().insertLog(
                StudyLogEntity(
                    taskId = taskId,
                    subjectId = "physics",
                    sessionMinutes = 60,
                    sessionDate = today.toString(),
                    timestamp = 5_000L
                )
            )
            db.backlogDao().insertBacklog(
                BacklogEntity(
                    id = "bl_ReadGen1",
                    subjectId = "physics",
                    chapterName = "Optics",
                    topicTitle = "Interference",
                    estimatedHoursToClear = 1.0f,
                    status = "UNRESOLVED"
                )
            )
        }

        val gen1TaskId = db.taskDao().getAllTasksSync().single().id
        assertEquals(SnapshotReadResult.Available(60, 1L), repository.getLoggedMinutesForTask(gen1TaskId))

        val gen1Plan = repository.generateBacklogRecoveryPlan(
            backlogs = listOf(db.backlogDao().getBacklogById("bl_ReadGen1")!!),
            dailyBufferHours = 2.0f,
            today = today
        )
        assertTrue(gen1Plan is SnapshotReadResult.Available)
        assertEquals(1L, (gen1Plan as SnapshotReadResult.Available).generation)
    }

    // 9. StudyViewModel preserves generation across multi-step workflows (dialog, Pomodoro, recovery plan, startup init).
    @Test
    fun studyViewModelPreservesCapturedGenerationAcrossMultiStepWorkflowsAndStartupReconciliation() = runBlocking {
        val db = createDatabase(queryExecutorThreads = 4)
        seedBaselineData(db, tag = "VmBase")
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val repository = StudyRepository(db, Dispatchers.IO)
        val app = ApplicationProvider.getApplicationContext<Application>()

        val mainDispatcher = UnconfinedTestDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val store = ViewModelStore()
        try {
            val vm = ViewModelProvider(
                object : ViewModelStoreOwner {
                    override val viewModelStore: ViewModelStore = store
                },
                object : ViewModelProvider.Factory {
                    @Suppress("UNCHECKED_CAST")
                    override fun <T : ViewModel> create(modelClass: Class<T>): T {
                        return StudyViewModel(app, repository, autoInitialize = false) as T
                    }
                }
            )[StudyViewModel::class.java]

            val collectJob = launch { vm.versionedSnapshotState.collect {} }
            try {
                val initialReady = withTimeout(5_000L) {
                    vm.versionedSnapshotState.first {
                        it is VersionedSnapshotState.Ready && it.snapshot.generation == 0L
                    } as VersionedSnapshotState.Ready
                }
                val gen0Task = initialReady.snapshot.tasks.single()
                val gen0 = initialReady.snapshot.generation

                // 1) Open Create Task Dialog & Generate Recovery Plan & Start Pomodoro all at gen = 0
                vm.openCreateTaskDialog(expectedGeneration = gen0, date = "2026-03-15", time = "09:00")
                assertEquals(0L, vm.taskDialogState.value?.capturedGeneration)

                vm.generateBacklogRecoveryPlan(expectedGeneration = gen0)
                withTimeout(5_000L) {
                    while (vm.generatedRecoveryPlan.value == null) {
                        kotlinx.coroutines.delay(5L)
                    }
                }

                vm.startPomodoroForTask(gen0Task, expectedGeneration = gen0, durationMinutes = 25)
                vm.togglePomodoroPause()

                // Now commit an import bumping DB from generation 0 -> 1
                commitImportReplacingAllTables(db, coordinator, tag = "VmImportedGen1")
                withTimeout(5_000L) {
                    vm.versionedSnapshotState.first {
                        it is VersionedSnapshotState.Ready && it.snapshot.generation == 1L
                    }
                }

                // A. Save dialog opened at gen=0 -> MUST fail with StaleGeneration(0, 1) and keep selectedDate unchanged!
                val previousSelectedDate = vm.selectedDate.value
                vm.saveTaskFromDialog(
                    TaskValidationResult.Valid(
                        subjectId = "physics",
                        title = "Stale Dialog Task",
                        description = "",
                        taskType = "THEORY",
                        priority = "HIGH",
                        scheduledDate = "2026-03-20",
                        scheduledStartTime = "16:00",
                        estimatedMinutes = 45
                    )
                )
                withTimeout(5_000L) {
                    while (vm.lastMutationRejection.value == null) {
                        kotlinx.coroutines.delay(5L)
                    }
                }
                assertEquals(
                    MutationResult.Rejected.StaleGeneration(expected = 0L, actual = 1L),
                    vm.lastMutationRejection.value
                )
                assertEquals(previousSelectedDate, vm.selectedDate.value)
                assertFalse(db.taskDao().getAllTasksSync().any { it.title == "Stale Dialog Task" })

                // B. Apply recovery plan generated at gen=0 -> MUST fail with StaleGeneration(0, 1) and NOT clear plan
                vm.applyRecoveryPlan()
                withTimeout(5_000L) {
                    while (vm.isCommittingPlan.value) {
                        kotlinx.coroutines.delay(5L)
                    }
                }
                assertEquals(
                    MutationResult.Rejected.StaleGeneration(expected = 0L, actual = 1L),
                    vm.lastMutationRejection.value
                )
                assertNotNull(vm.generatedRecoveryPlan.value)
                assertNull(vm.backlogCommitResult.value)
                assertEquals("UNRESOLVED", db.backlogDao().getBacklogById("bl_VmImportedGen1_1")!!.status)

                // C. Finish Pomodoro started at gen=0 -> elapsed >= 1m simulation skipped since 0m does not log;
                // verify non-zero elapsed with captured gen=0 fails cleanly (use StandardTestDispatcher in a fresh VM below)
                vm.dismissPomodoro()
            } finally {
                collectJob.cancelAndJoin()
            }
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun studyViewModelStartupForwardsResultingGenerationAndPomodoroRejectsStaleSession() = runBlocking {
        // Test A: Startup init forwards resultingGeneration = 1L after prior import commit
        val initDb = createDatabase(queryExecutorThreads = 4)
        val initCoordinator = DatabaseCoordinatorRegistry.forDatabase(initDb)
        commitImportReplacingAllTables(initDb, initCoordinator, tag = "PreInit")
        assertEquals(1L, initCoordinator.dbGeneration.value)

        val initRepo = StudyRepository(initDb, Dispatchers.IO)
        val app = ApplicationProvider.getApplicationContext<Application>()
        val mainUnconfined = UnconfinedTestDispatcher()
        Dispatchers.setMain(mainUnconfined)
        val initStore = ViewModelStore()
        try {
            val initVm = ViewModelProvider(
                object : ViewModelStoreOwner {
                    override val viewModelStore: ViewModelStore = initStore
                },
                object : ViewModelProvider.Factory {
                    @Suppress("UNCHECKED_CAST")
                    override fun <T : ViewModel> create(modelClass: Class<T>): T {
                        return StudyViewModel(app, initRepo, autoInitialize = true) as T
                    }
                }
            )[StudyViewModel::class.java]

            withTimeout(5_000L) {
                while (initDb.subjectDao().getSubjectById("physics")!!.totalChapters != 2) {
                    kotlinx.coroutines.delay(5L)
                }
            }
            assertNull(initVm.lastMutationRejection.value)
            assertEquals(1, initDb.subjectDao().getSubjectById("physics")!!.completedChapters)
        } finally {
            initStore.clear()
            Dispatchers.resetMain()
        }

        // Test B: Pomodoro started at gen=0 preserves gen=0 across 2m elapsed and rejects finish after import to gen=1
        val pomDb = createDatabase(queryExecutorThreads = 4)
        seedBaselineData(pomDb, tag = "PomGen0")
        val pomCoordinator = DatabaseCoordinatorRegistry.forDatabase(pomDb)
        val pomRepo = StudyRepository(pomDb, Dispatchers.IO)
        val standardDispatcher = StandardTestDispatcher()
        Dispatchers.setMain(standardDispatcher)
        val pomStore = ViewModelStore()
        var pomCollectJob: kotlinx.coroutines.Job? = null
        try {
            val pomVm = ViewModelProvider(
                object : ViewModelStoreOwner {
                    override val viewModelStore: ViewModelStore = pomStore
                },
                object : ViewModelProvider.Factory {
                    @Suppress("UNCHECKED_CAST")
                    override fun <T : ViewModel> create(modelClass: Class<T>): T {
                        return StudyViewModel(
                            application = app,
                            repository = pomRepo,
                            autoInitialize = false,
                            pomodoroClock = PomodoroClock { standardDispatcher.scheduler.currentTime }
                        ) as T
                    }
                }
            )[StudyViewModel::class.java]

            pomCollectJob = launch { pomVm.versionedSnapshotState.collect {} }
            withTimeout(5_000L) {
                while (pomVm.versionedSnapshotState.value !is VersionedSnapshotState.Ready) {
                    standardDispatcher.scheduler.runCurrent()
                    kotlinx.coroutines.delay(5L)
                }
            }
            val readySnapshot = (pomVm.versionedSnapshotState.value as VersionedSnapshotState.Ready).snapshot
            val gen0Task = readySnapshot.tasks.single()
            pomVm.startPomodoroForTask(
                gen0Task,
                expectedGeneration = readySnapshot.generation,
                durationMinutes = 25
            )
            standardDispatcher.scheduler.advanceTimeBy(120_000L)
            standardDispatcher.scheduler.runCurrent()

            // Import bumps gen 0 -> 1
            kotlinx.coroutines.withContext(Dispatchers.IO) {
                commitImportReplacingAllTables(pomDb, pomCoordinator, tag = "PomImportedGen1")
            }
            val postImportLogCount = pomDb.studyLogDao().getAllLogsSync().size

            pomVm.finishPomodoroSession()
            withTimeout(5_000L) {
                while (pomVm.lastMutationRejection.value == null) {
                    standardDispatcher.scheduler.runCurrent()
                    kotlinx.coroutines.delay(5L)
                }
            }
            assertEquals(
                MutationResult.Rejected.StaleGeneration(expected = 0L, actual = 1L),
                pomVm.lastMutationRejection.value
            )
            // No extra StudyLogEntity inserted into gen=1 DB
            assertEquals(postImportLogCount, pomDb.studyLogDao().getAllLogsSync().size)
        } finally {
            pomCollectJob?.cancel()
            pomStore.clear()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun geminiClientAndDefaultRepositoryFailClosedWithoutNetworkOrFakeFallback() = runBlocking {
        assertFalse(GeminiClient.isAvailable())
        assertEquals(AiMentorAvailability.TemporarilyUnavailable, GeminiClient.getAvailability())
        val clientResult = GeminiClient.generateAcademicResponse("Explain rotational dynamics")
        assertTrue(clientResult.isFailure)
        assertTrue(clientResult.exceptionOrNull() is AiMentorUnavailableException)
        assertEquals(GeminiClient.UNAVAILABLE_MESSAGE, clientResult.exceptionOrNull()?.message)

        val db = createDatabase()
        seedBaselineData(db, tag = "AiContainment")
        val repository = StudyRepository(db, Dispatchers.IO)
        assertFalse(repository.isAiMentorAvailable())

        val beforeMessages = db.chatDao().getAllMessagesSync()
        val thrown = try {
            repository.sendChatMessage("Explain rotational dynamics", expectedGeneration = 0L)
            null
        } catch (e: AiMentorUnavailableException) {
            e
        }
        assertNotNull("Default disabled repository must fail closed with AiMentorUnavailableException", thrown)
        assertEquals(GeminiClient.UNAVAILABLE_MESSAGE, thrown!!.message)
        assertEquals(beforeMessages, db.chatDao().getAllMessagesSync())
    }

    @Test
    fun sendChatMessageWithFailingProviderDoesNotPersistUserOrModelAndRethrowsCancellation() = runBlocking {
        val db = createDatabase()
        seedBaselineData(db, tag = "AiFailClosed")
        val beforeMessages = db.chatDao().getAllMessagesSync()

        // Case 1: Provider returns Result.failure -> fail closed with no user or model rows persisted
        val failingRepo = StudyRepository(db, Dispatchers.IO) {
            Result.failure(IllegalStateException("internal diagnostic should not leak"))
        }
        val thrown = try {
            failingRepo.sendChatMessage("Aldol vs Cannizzaro", expectedGeneration = 0L)
            null
        } catch (e: AiMentorUnavailableException) {
            e
        }
        assertNotNull(thrown)
        assertEquals(GeminiClient.UNAVAILABLE_MESSAGE, thrown!!.message)
        assertEquals(beforeMessages, db.chatDao().getAllMessagesSync())

        // Case 2: Provider throws non-cancellation exception directly -> sanitized & zero rows persisted
        val throwingRepo = StudyRepository(db, Dispatchers.IO) {
            throw IllegalStateException("raw exception message with sensitive detail")
        }
        val thrownDirect = try {
            throwingRepo.sendChatMessage("Maxwell equations", expectedGeneration = 0L)
            null
        } catch (e: AiMentorUnavailableException) {
            e
        }
        assertNotNull(thrownDirect)
        assertEquals(GeminiClient.UNAVAILABLE_MESSAGE, thrownDirect!!.message)
        assertEquals(beforeMessages, db.chatDao().getAllMessagesSync())

        // Case 3: Provider returns Result.failure(CancellationException) -> rethrown unchanged, zero rows persisted
        val cancellingRepo = StudyRepository(db, Dispatchers.IO) {
            Result.failure(CancellationException("cancelled mid-request"))
        }
        val caughtCancellation = try {
            cancellingRepo.sendChatMessage("Carnot cycle", expectedGeneration = 0L)
            null
        } catch (ce: CancellationException) {
            ce
        }
        assertNotNull("CancellationException must be rethrown cleanly without converting to AI error", caughtCancellation)
        assertEquals("cancelled mid-request", caughtCancellation!!.message)
        assertEquals(beforeMessages, db.chatDao().getAllMessagesSync())
    }

    @Test
    fun sendChatMessagePreflightRejectsImportInProgressAndStaleGenerationWithoutCallingProvider() = runBlocking {
        val db = createDatabase()
        seedBaselineData(db, tag = "Preflight")
        val coordinator = DatabaseCoordinatorRegistry.forDatabase(db)
        val providerCalls = AtomicInteger(0)
        val repository = StudyRepository(db, Dispatchers.IO) { prompt ->
            providerCalls.incrementAndGet()
            Result.success("Reply for $prompt")
        }
        val beforeMessages = db.chatDao().getAllMessagesSync()

        // 1. Pre-flight rejects PENDING import with zero provider invocations
        val session = (coordinator.beginImport() as ImportBeginResult.Acquired).session
        val importRejected = repository.sendChatMessage("Blocked during import", expectedGeneration = 0L)
        assertEquals(MutationResult.Rejected.ImportInProgress(ImportPhase.PENDING), importRejected)
        assertEquals(0, providerCalls.get())
        assertEquals(beforeMessages, db.chatDao().getAllMessagesSync())
        coordinator.endImportAfterFailureOrCancellation(session)

        // 2. Commit import (gen 0 -> gen 1), then verify pre-flight rejects StaleGeneration with zero provider invocations
        commitImportReplacingAllTables(db, coordinator, tag = "PreflightImported")
        val gen1MessagesBefore = db.chatDao().getAllMessagesSync()
        val staleRejected = repository.sendChatMessage("Stale question", expectedGeneration = 0L)
        assertEquals(MutationResult.Rejected.StaleGeneration(expected = 0L, actual = 1L), staleRejected)
        assertEquals(0, providerCalls.get())
        assertEquals(gen1MessagesBefore, db.chatDao().getAllMessagesSync())
    }

    @Test
    fun sendChatMessageAtomicCommitOrdersUserAndModelTimestampsAndRejectsBlankInputs() = runBlocking {
        val db = createDatabase()
        seedBaselineData(db, tag = "AtomicOrder")
        val providerCalls = AtomicInteger(0)
        val repository = StudyRepository(db, Dispatchers.IO) { prompt ->
            providerCalls.incrementAndGet()
            Result.success("Structured reply for $prompt")
        }
        val beforeMessages = db.chatDao().getAllMessagesSync()

        // Blank prompt is rejected without invoking provider or modifying DB
        val blankPromptThrown = try {
            repository.sendChatMessage("   \n\t ", expectedGeneration = 0L)
            null
        } catch (e: IllegalArgumentException) {
            e
        }
        assertNotNull("Blank prompt must fail validation", blankPromptThrown)
        assertEquals(0, providerCalls.get())
        assertEquals(beforeMessages, db.chatDao().getAllMessagesSync())

        // Valid request persists user and model atomically with modelTimestamp >= userTimestamp + 1L
        val result = repository.sendChatMessage("Explain Kirchhoff's Laws", expectedGeneration = 0L)
        assertEquals(MutationResult.Success("Structured reply for Explain Kirchhoff's Laws", 0L), result)
        assertEquals(1, providerCalls.get())

        val afterMessages = db.chatDao().getAllMessagesSync()
        assertEquals(beforeMessages.size + 2, afterMessages.size)
        val userMsg = afterMessages[afterMessages.size - 2]
        val modelMsg = afterMessages[afterMessages.size - 1]
        assertEquals("user", userMsg.role)
        assertEquals("Explain Kirchhoff's Laws", userMsg.content)
        assertEquals("model", modelMsg.role)
        assertEquals("Structured reply for Explain Kirchhoff's Laws", modelMsg.content)
        assertTrue(
            "Expected modelTimestamp (${modelMsg.timestamp}) >= userTimestamp (${userMsg.timestamp}) + 1",
            modelMsg.timestamp >= userMsg.timestamp + 1L
        )

        // Blank model reply fails closed without persisting either message
        val blankReplyRepo = StudyRepository(db, Dispatchers.IO) {
            Result.success("   ")
        }
        val countBeforeBlankReply = db.chatDao().getAllMessagesSync()
        val blankReplyThrown = try {
            blankReplyRepo.sendChatMessage("Explain Faraday's Law", expectedGeneration = 0L)
            null
        } catch (e: AiMentorUnavailableException) {
            e
        }
        assertNotNull(blankReplyThrown)
        assertEquals(countBeforeBlankReply, db.chatDao().getAllMessagesSync())
    }

    @Test
    fun sendChatMessageActiveCancellationLeavesNoPersistedMessages() = runBlocking {
        val db = createDatabase(queryExecutorThreads = 4)
        seedBaselineData(db, tag = "CancelAtomic")
        val beforeMessages = db.chatDao().getAllMessagesSync()

        val providerEntered = CompletableDeferred<Unit>()
        val repository = StudyRepository(db, Dispatchers.IO) {
            providerEntered.complete(Unit)
            awaitCancellation()
        }

        val job = launch(Dispatchers.IO) {
            repository.sendChatMessage("Cancelled rotational dynamics doubt", expectedGeneration = 0L)
        }
        withTimeout(5_000L) { providerEntered.await() }
        job.cancelAndJoin()

        assertTrue(job.isCancelled)
        assertEquals(beforeMessages, db.chatDao().getAllMessagesSync())
    }

    @Test
    fun chapterTargetedMutations_concurrentUpdatesMetadataPreservationClampingAndDeletedNoOp() = runBlocking {
        val db = createDatabase(queryExecutorThreads = 4)
        seedBaselineData(db, tag = "TargetedChapter")
        val repository = StudyRepository(db, Dispatchers.IO)
        val gen = 0L

        val target = db.chapterDao().getAllChaptersSync().first { it.id == "ch_TargetedChapter_1" }
        val originalFormula = target.keyFormulaSummary
        val initialConfidence = target.confidenceLevel

        // Set status right before MASTERED, then run confidence + advance concurrently.
        assertEquals(
            MutationResult.Success(true, gen),
            repository.setChapterStatus(target.id, " revision_pending ", gen)
        )
        val confDeferred = async(Dispatchers.IO) {
            repository.updateChapterConfidence(target.id, 5, gen)
        }
        val statusDeferred = async(Dispatchers.IO) {
            repository.advanceChapterStatus(target.id, gen)
        }
        assertEquals(MutationResult.Success(true, gen), confDeferred.await())
        assertEquals(MutationResult.Success(true, gen), statusDeferred.await())

        val afterConcurrent = db.chapterDao().getChapterByIdSync(target.id)!!
        assertEquals("MASTERED", afterConcurrent.status)
        assertEquals(5, afterConcurrent.confidenceLevel)
        assertEquals(originalFormula, afterConcurrent.keyFormulaSummary)
        assertEquals(2, db.subjectDao().getSubjectById("physics")!!.completedChapters)

        // Clamping [1, 5] and invalid status safety.
        assertEquals(MutationResult.Success(true, gen), repository.updateChapterConfidence(target.id, 0, gen))
        assertEquals(1, db.chapterDao().getChapterByIdSync(target.id)!!.confidenceLevel)
        assertEquals(MutationResult.Success(true, gen), repository.updateChapterConfidence(target.id, 9, gen))
        assertEquals(5, db.chapterDao().getChapterByIdSync(target.id)!!.confidenceLevel)
        assertEquals(MutationResult.Success(false, gen), repository.setChapterStatus(target.id, "BOGUS", gen))
        assertEquals("MASTERED", db.chapterDao().getChapterByIdSync(target.id)!!.status)

        // Deleted chapter ID is a silent no-op across all targeted repository methods.
        val beforeSubjects = db.subjectDao().getAllSubjectsSync()
        assertEquals(MutationResult.Success(false, gen), repository.updateChapterConfidence("missing_ch", 3, gen))
        assertEquals(MutationResult.Success(false, gen), repository.advanceChapterStatus("missing_ch", gen))
        assertEquals(MutationResult.Success(false, gen), repository.setChapterStatus("missing_ch", "MASTERED", gen))
        assertEquals(beforeSubjects, db.subjectDao().getAllSubjectsSync())
        assertTrue(initialConfidence in 1..5)
    }

    @Test
    fun deletedTaskToggleAndDeleteReturnFalseWithoutSideEffects() = runBlocking {
        val db = createDatabase(queryExecutorThreads = 4)
        seedBaselineData(db, tag = "DeletedTaskNoOp")
        val repository = StudyRepository(db, Dispatchers.IO)
        val today = LocalDate.of(2026, 3, 21)
        val gen = 0L

        val beforeLogs = db.studyLogDao().getAllLogsSync()
        val beforeProfile = db.userProfileDao().getProfile()
        val beforeBacklogs = db.backlogDao().getAllBacklogsSync()

        assertEquals(MutationResult.Success(false, gen), repository.toggleTaskCompletion(999_999L, gen, today))
        assertEquals(MutationResult.Success(false, gen), repository.deleteTask(999_999L, gen))

        assertEquals(beforeLogs, db.studyLogDao().getAllLogsSync())
        assertEquals(beforeProfile, db.userProfileDao().getProfile())
        assertEquals(beforeBacklogs, db.backlogDao().getAllBacklogsSync())
    }

    @Test
    fun commitPlan_propagatesCancellationAndFatalErrorsWhileIsolatingNonFatalFailures() = runBlocking {
        val today = LocalDate.of(2026, 3, 21)
        val tomorrow = today.plusDays(1)
        val itemCancel = BacklogPlanItem(
            backlogId = "bl_cancel",
            dayOffset = 1,
            dateString = tomorrow.toString(),
            subjectId = "physics",
            topicTitle = "Cancel Target",
            allocatedMinutes = 45,
            startTime = "09:00",
            recommendedSlot = "Morning",
            priority = "HIGH"
        )
        val itemSibling = BacklogPlanItem(
            backlogId = "bl_sibling",
            dayOffset = 1,
            dateString = tomorrow.toString(),
            subjectId = "chemistry",
            topicTitle = "Sibling Target",
            allocatedMinutes = 45,
            startTime = "10:00",
            recommendedSlot = "Morning",
            priority = "MEDIUM"
        )

        fun throwingStore(failureProvider: () -> Throwable): BacklogCommitStore = object : BacklogCommitStore {
            override suspend fun <T> withBacklogTransaction(block: suspend () -> T): T = block()
            override suspend fun getBacklogById(backlogId: String): BacklogEntity? {
                throw failureProvider()
            }
            override suspend fun getTasksForBacklog(backlogId: String): List<TaskEntity> = emptyList()
            override suspend fun getTaskById(taskId: Long): TaskEntity? = null
            override suspend fun updateTask(task: TaskEntity) {}
            override suspend fun getLogsForTask(taskId: Long): List<StudyLogEntity> = emptyList()
            override suspend fun insertTask(task: TaskEntity): Long = 1L
            override suspend fun updateBacklog(backlog: BacklogEntity) {}
        }

        // (a) CancellationException inside per-backlog tx must escape commitPlan and never become a partial failure.
        val enteredTx = CompletableDeferred<Unit>()
        var cancelResultReturned = false
        var caughtCancel: Throwable? = null
        try {
            BacklogRecoveryManager.commitPlan(
                planItems = listOf(itemCancel, itemSibling),
                store = throwingStore {
                    enteredTx.complete(Unit)
                    CancellationException("deterministic_commit_cancel")
                },
                referenceDate = today
            )
            cancelResultReturned = true
        } catch (t: Throwable) {
            caughtCancel = t
        }
        assertTrue(enteredTx.isCompleted)
        assertFalse("CancellationException must not return BacklogCommitResult", cancelResultReturned)
        assertTrue("Expected CancellationException, got $caughtCancel", caughtCancel is CancellationException)

        // (b) Fatal JVM errors must escape commitPlan directly.
        val fatalErrors: List<Throwable> = listOf(
            OutOfMemoryError("fatal_oom"),
            ThreadDeath(),
            LinkageError("fatal_linkage")
        )
        for (fatal in fatalErrors) {
            var caughtFatal: Throwable? = null
            try {
                BacklogRecoveryManager.commitPlan(
                    planItems = listOf(itemCancel),
                    store = throwingStore { fatal },
                    referenceDate = today
                )
            } catch (t: Throwable) {
                caughtFatal = t
            }
            assertTrue("Expected ${fatal::class.java.simpleName} to escape, got $caughtFatal", caughtFatal === fatal)
        }

        // (c) Non-fatal SQLite ABORT error rolls back only failing backlog while sibling commits cleanly.
        val db = createDatabase(queryExecutorThreads = 4)
        seedBaselineData(db, tag = "CommitPlanAbort")
        val blFail = BacklogEntity(
            id = "bl_fail_abort",
            subjectId = "physics",
            chapterName = "Optics",
            topicTitle = "Abort Target",
            status = "UNRESOLVED"
        )
        val blOk = BacklogEntity(
            id = "bl_ok_abort",
            subjectId = "chemistry",
            chapterName = "Equilibrium",
            topicTitle = "Healthy Sibling",
            status = "UNRESOLVED"
        )
        db.backlogDao().insertAll(listOf(blFail, blOk))
        db.openHelper.writableDatabase.execSQL(
            """
            CREATE TRIGGER fail_commit_task_insert
            BEFORE INSERT ON tasks
            WHEN NEW.backlogReferenceId = 'bl_fail_abort'
            BEGIN
                SELECT RAISE(ABORT, 'disk_full_commit');
            END
            """.trimIndent()
        )
        val repository = StudyRepository(db, Dispatchers.IO)
        val mixedPlan = BacklogRecoveryPlanResult(
            scheduledItems = listOf(
                itemCancel.copy(backlogId = blFail.id),
                itemSibling.copy(backlogId = blOk.id)
            ),
            planningDate = today.toString()
        )
        val commitOutcome = repository.commitBacklogPlanToTasks(mixedPlan, expectedGeneration = 0L)
        assertTrue(commitOutcome is MutationResult.Success)
        val result = (commitOutcome as MutationResult.Success).value
        assertTrue(result.hasPartialFailure)
        assertEquals(1, result.failedItemsCount)
        assertEquals(1, result.errorMessages.size)
        assertEquals(1, result.createdTasksCount)
        assertTrue(db.taskDao().getTasksForBacklogSync(blFail.id).isEmpty())
        assertEquals("UNRESOLVED", db.backlogDao().getBacklogById(blFail.id)!!.status)
        assertEquals(1, db.taskDao().getTasksForBacklogSync(blOk.id).size)
        assertEquals("SCHEDULED", db.backlogDao().getBacklogById(blOk.id)!!.status)
    }

    @Test
    fun commitPlan_skipsClearedBacklogWithZeroWritesAndZeroFailures() = runBlocking {
        val db = createDatabase(queryExecutorThreads = 4)
        seedBaselineData(db, tag = "ClearedSkip")
        val today = LocalDate.of(2026, 3, 21)
        val yesterday = today.minusDays(1)
        val tomorrow = today.plusDays(1)

        val clearedBacklog = BacklogEntity(
            id = "bl_already_cleared",
            subjectId = "physics",
            chapterName = "Waves",
            topicTitle = "Already Cleared Topic",
            estimatedHoursToClear = 3.0f,
            recoveredHours = 3.0f,
            status = "CLEARED"
        )
        db.backlogDao().insertAll(listOf(clearedBacklog))
        val overdueTaskId = db.taskDao().insertTask(
            TaskEntity(
                subjectId = "physics",
                title = "Overdue Untouched",
                status = "PENDING",
                scheduledDate = yesterday.toString(),
                scheduledStartTime = "08:00",
                estimatedMinutes = 30,
                actualMinutesSpent = 0,
                isBacklog = true,
                backlogReferenceId = clearedBacklog.id
            )
        )
        val partialTaskId = db.taskDao().insertTask(
            TaskEntity(
                subjectId = "physics",
                title = "Partial In Progress",
                status = "IN_PROGRESS",
                scheduledDate = yesterday.toString(),
                scheduledStartTime = "09:00",
                estimatedMinutes = 60,
                actualMinutesSpent = 20,
                isBacklog = true,
                backlogReferenceId = clearedBacklog.id
            )
        )

        val stalePlan = BacklogRecoveryPlanResult(
            scheduledItems = listOf(
                BacklogPlanItem(
                    backlogId = clearedBacklog.id,
                    dayOffset = 1,
                    dateString = tomorrow.toString(),
                    subjectId = "physics",
                    topicTitle = "Partial In Progress",
                    allocatedMinutes = 40,
                    startTime = "17:00",
                    recommendedSlot = "Evening",
                    priority = "HIGH",
                    rescheduleTaskId = partialTaskId
                ),
                BacklogPlanItem(
                    backlogId = clearedBacklog.id,
                    dayOffset = 1,
                    dateString = tomorrow.toString(),
                    subjectId = "physics",
                    topicTitle = "New Task Should Skip",
                    allocatedMinutes = 45,
                    startTime = "18:00",
                    recommendedSlot = "Evening",
                    priority = "HIGH"
                )
            ),
            missedTaskIdsByBacklog = mapOf(clearedBacklog.id to listOf(overdueTaskId)),
            planningDate = today.toString()
        )

        val repository = StudyRepository(db, Dispatchers.IO)
        val mutationResult = repository.commitBacklogPlanToTasks(stalePlan, expectedGeneration = 0L)
        assertTrue(mutationResult is MutationResult.Success)
        val commit = (mutationResult as MutationResult.Success).value
        assertEquals(0, commit.createdTasksCount)
        assertEquals(0, commit.rescheduledTasksCount)
        assertEquals(0, commit.reconciledMissedTasksCount)
        assertEquals(0, commit.skippedDuplicatesCount)
        assertEquals(0, commit.failedItemsCount)
        assertFalse(commit.hasPartialFailure)
        assertTrue(commit.errorMessages.isEmpty())

        assertEquals(2, db.taskDao().getTasksForBacklogSync(clearedBacklog.id).size)
        assertEquals("PENDING", db.taskDao().getTaskById(overdueTaskId)!!.status)
        assertEquals(yesterday.toString(), db.taskDao().getTaskById(partialTaskId)!!.scheduledDate)
        assertEquals("09:00", db.taskDao().getTaskById(partialTaskId)!!.scheduledStartTime)
        assertEquals("CLEARED", db.backlogDao().getBacklogById(clearedBacklog.id)!!.status)
    }
}


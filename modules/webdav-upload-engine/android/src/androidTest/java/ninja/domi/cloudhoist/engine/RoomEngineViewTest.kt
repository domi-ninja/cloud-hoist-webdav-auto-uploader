package ninja.domi.cloudhoist.engine

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.WorkInfo
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class RoomEngineViewTest {
  private lateinit var database: EngineRoomDatabase
  private lateinit var dao: EngineDao

  @Before
  fun setUp() {
    database = Room.inMemoryDatabaseBuilder(
      ApplicationProvider.getApplicationContext<Context>(),
      EngineRoomDatabase::class.java,
    ).allowMainThreadQueries().build()
    dao = database.engineDao()
    dao.upsertAccount(account())
    dao.upsertSource(source())
  }

  @After
  fun tearDown() {
    database.close()
  }

  @Test
  fun legacySizeErrorsExplainTheFailureWithoutSendingNegativeSizesToTheUi() {
    enqueue("invalid", JobState.BLOCKED, 2, -1, error = "local_invalid")
    enqueue("short", JobState.BLOCKED, 2, CHUNK_THRESHOLD_BYTES, error = "local_invalid")
    val engine = RoomEngineView(dao, {})
    val invalid = engine.uploadDetail("invalid")!!
    assertNull(invalid["byteCount"])
    assertEquals(LocalFileProblem.SIZE.message, invalid["errorMessage"])
    assertEquals(uploadFailureMessage("local_short", CHUNK_THRESHOLD_BYTES), engine.uploadDetail("short")!!["errorMessage"])
  }

  @Test
  fun failedFileUsesTheLatestFolderScanInBothListAndDetail() {
    enqueue("photo", JobState.BLOCKED, 1, 10, error = "local_missing")
    val engine = RoomEngineView(dao, {})
    fun checkFile(expected: String, presence: String) {
      val item = reconcileInventory(dao.source("source")!!, dao.localInventory(), emptyList()).single()
      val detail = engine.uploadDetail("photo")!!
      assertEquals(expected, (item["transfer"] as Map<*, *>)["message"])
      assertEquals(expected, detail["errorMessage"])
      assertEquals(presence, item["presence"])
      assertEquals(item["localUri"], detail["localUri"])
      assertEquals(presence == "local_only", item["localUri"] != null)
    }

    checkFile("The last scan of Camera didn't find this file.", "unconfirmed")
    assertEquals("1970-01-01T00:00:00.002Z", engine.uploadDetail("photo")!!["missingFromScanAt"])
    dao.markSourceBlocked("source", "permission_revoked", 3)
    checkFile("Android denied Cloud Hoist access to Camera.", "unconfirmed")
    assertNull(engine.uploadDetail("photo")!!["missingFromScanAt"])

    dao.markSourceScanned("source", 4)
    dao.touchRevisions(listOf("revision-photo"), 4)
    checkFile("The last scan found this file, but Cloud Hoist couldn't open it for upload.", "local_only")
    assertNull(engine.uploadDetail("photo")!!["missingFromScanAt"])
  }

  @Test
  fun snapshotReflectsRealQueueSourcesBlockersAndChunkProgress() {
    enqueue("queued", JobState.QUEUED, 10, 10)
    enqueue("running", JobState.RUNNING, 20, 25)
    enqueue("blocked", JobState.BLOCKED, 30, 30, error = "quota")
    enqueue("completed", JobState.COMPLETED, 40, 40, completedAt = 50)
    dao.upsertChunkCheckpoint(
      ChunkCheckpointEntity(
        uploadId = "upload",
        jobId = "running",
        chunkSize = 10,
        confirmedChunks = listOf("00001", "00002"),
        updatedAt = 30,
      ),
    )
    val view = RoomEngineView(dao, onInvalidated = {})

    val snapshot = view.snapshot(
      CONNECTED_ACCOUNT, SchedulerStatus(),
      queueDrain = QueueDrainStatus(state = WorkInfo.State.RUNNING),
    )

    val queue = snapshot["queue"] as Map<*, *>
    assertEquals(1, queue["queued"])
    assertEquals(1, queue["uploading"])
    assertEquals(1, queue["failed"])
    assertEquals(1, queue["uploaded"])
    assertEquals(mapOf("uploaded" to 0, "total" to 2), queue["batch"])
    val sources = snapshot["sources"] as List<*>
    assertEquals("/Auto Upload/Camera", (sources.single() as Map<*, *>)["remotePath"])
    val worker = snapshot["worker"] as Map<*, *>
    assertEquals("uploading", worker["state"])
    assertEquals(20L, worker["bytesSent"])
    val blockers = snapshot["blockers"] as List<*>
    assertTrue(blockers.isEmpty())
    assertEquals("running", (snapshot["engine"] as Map<*, *>)["state"])
  }

  @Test
  fun activeUploadRemainsVisibleBehindThousandsOfNewerJobs() {
    enqueue("old-running", JobState.RUNNING, 1, 50)
    repeat(2000) { enqueue("queued-$it", JobState.QUEUED, it.toLong() + 2, 10) }
    val snapshot = RoomEngineView(dao, onInvalidated = {}).snapshot(
      CONNECTED_ACCOUNT, SchedulerStatus(),
      queueDrain = QueueDrainStatus(state = WorkInfo.State.RUNNING),
    )
    assertEquals("old-running", (snapshot["worker"] as Map<*, *>)["jobId"])
    val source = (snapshot["sources"] as List<*>).single() as Map<*, *>
    assertEquals(2001, (source["queue"] as Map<*, *>)["pending"])
    assertEquals(100, (snapshot["recentJobs"] as List<*>).size)
  }

  @Test
  fun failuresListMatchesTheCountEvenOutsideRecentHistory() {
    enqueue("old", JobState.BLOCKED, 1, 30, error = "quota")
    enqueue("auto", JobState.RETRY_WAIT, 2, 30, error = "timeout")
    repeat(101) { enqueue("done$it", JobState.COMPLETED, 10L + it, 30, completedAt = 200) }
    val view = RoomEngineView(dao, {})
    val failure = view.unresolvedFailures().single()
    assertEquals("old.jpg", failure["fileName"])
    assertEquals("Camera", failure["sourceName"])
    assertEquals(dao.queueCounts().failed, view.unresolvedFailures().size)
    dao.setSourceEnabled("source", false)
    assertTrue(view.unresolvedFailures().isEmpty())
  }

  @Test
  fun retryResetAndRemoveMutateTheWorkerDatabase() {
    enqueue("blocked", JobState.BLOCKED, 10, 30, error = "quota")
    dao.upsertChunkCheckpoint(
      ChunkCheckpointEntity("upload", "blocked", 10, listOf("00001"), 20),
    )
    val invalidations = mutableListOf<Int>()
    val view = RoomEngineView(dao, invalidations::add)

    assertEquals(1, view.retryFailed())
    assertEquals(JobState.QUEUED, dao.job("blocked")?.state)
    view.resetSourceHistory("source")
    assertEquals(0, dao.revisionCount())
    assertNull(dao.chunkCheckpoint("blocked"))
    view.removeSource("source")
    assertEquals(0, dao.sourceCount("source"))
    assertEquals(listOf(2, 3, 4), invalidations)
  }

  @Test
  fun clearHistoryDeletesOnlyCompletedJobs() {
    enqueue("completed", JobState.COMPLETED, 10, 20, completedAt = 30)
    enqueue("queued", JobState.QUEUED, 20, 20)
    enqueue("blocked", JobState.BLOCKED, 30, 20, error = "quota")
    val invalidations = mutableListOf<Int>()
    val view = RoomEngineView(dao, invalidations::add)

    assertEquals(1, view.clearCompletedHistory())

    assertNull(dao.job("completed"))
    assertEquals(JobState.QUEUED, dao.job("queued")?.state)
    assertEquals(JobState.BLOCKED, dao.job("blocked")?.state)
    assertEquals(listOf(2), invalidations)
  }

  @Test
  fun scanningWorkerReportsItsScopeInsteadOfAFakeSourceId() {
    val view = RoomEngineView(dao, onInvalidated = {})

    val snapshot = view.snapshot(
      CONNECTED_ACCOUNT,
      SchedulerStatus(
        lastScanRequestedAt = "2026-09-04T12:00:00Z",
        workerState = "scanning",
        workerScope = "media",
      ),
    )

    val worker = snapshot["worker"] as Map<*, *>
    assertEquals("scanning", worker["state"])
    assertEquals("media", worker["scope"])
    assertFalse(worker.containsKey("sourceId"))
  }

  @Test
  fun queuedWorkReportsWhyItCannotStart() {
    enqueue("queued", JobState.QUEUED, 10, 10)
    val view = RoomEngineView(dao, onInvalidated = {})

    val snapshot = view.snapshot(
      CONNECTED_ACCOUNT,
      SchedulerStatus(),
      waitingReason = "Waiting for charging",
      queueDrain = QueueDrainStatus(state = WorkInfo.State.ENQUEUED),
    )

    val worker = snapshot["worker"] as Map<*, *>
    assertEquals("waiting", worker["state"])
    assertEquals("Waiting for charging", worker["reason"])
  }

  @Test
  fun activityPagesExcludeEntriesOlderThanThirtyDays() {
    val day = TimeUnit.DAYS.toMillis(1)
    enqueue("activity", JobState.COMPLETED, 35 * day, 20, completedAt = 39 * day)
    dao.insertAttempt(UploadAttemptEntity("newest", "activity", 39 * day, 39 * day, "completed"))
    dao.insertAttempt(UploadAttemptEntity("older", "activity", 38 * day, 38 * day, "timeout"))
    dao.insertAttempt(UploadAttemptEntity("expired", "activity", day, day, "completed"))
    val view = RoomEngineView(dao, onInvalidated = {}, now = { 40 * day })

    val first = view.activityPage(offset = 0, pageSize = 1)
    val second = view.activityPage(offset = 1, pageSize = 1)

    assertEquals("newest", ((first["items"] as List<*>).single() as Map<*, *>)["id"])
    assertEquals(1, first["nextOffset"])
    assertEquals("older", ((second["items"] as List<*>).single() as Map<*, *>)["id"])
    assertNull(second["nextOffset"])
  }

  @Test
  fun retryBackoffOnAllowedWifiIsNotANetworkBlocker() {
    enqueue("retry", JobState.RETRY_WAIT, 10, 10, error = "server", retryAt = 500)
    var clock = 100L
    val view = RoomEngineView(dao, onInvalidated = {}, now = { clock })
    val snapshot = view.snapshot(
      CONNECTED_ACCOUNT, SchedulerStatus(),
      queueDrain = QueueDrainStatus(state = WorkInfo.State.ENQUEUED),
    )
    assertTrue((snapshot["blockers"] as List<*>).isEmpty())
    assertEquals("running", (snapshot["engine"] as Map<*, *>)["state"])
    assertEquals("1 file pending", (snapshot["worker"] as Map<*, *>)["reason"])
    clock = 600L
    val ready = view.snapshot(CONNECTED_ACCOUNT, SchedulerStatus(), waitingReason = null)
    assertEquals("stopped", (ready["worker"] as Map<*, *>)["state"])
    assertEquals(1, dao.eligibleJobCount(clock))
  }

  @Test
  fun networkAndChargingWaitsClearWhenDeviceConstraintsAreSatisfied() {
    enqueue("queued", JobState.QUEUED, 10, 10)
    val view = RoomEngineView(dao, onInvalidated = {})
    listOf("Waiting for an unmetered network", "Waiting for charging").forEach { reason ->
      val waiting = view.snapshot(
        CONNECTED_ACCOUNT, SchedulerStatus(), waitingReason = reason,
        queueDrain = QueueDrainStatus(state = WorkInfo.State.ENQUEUED),
      )
      assertEquals(reason, (waiting["worker"] as Map<*, *>)["reason"])
      assertTrue((waiting["blockers"] as List<*>).isEmpty())
      assertEquals("running", (waiting["engine"] as Map<*, *>)["state"])
    }
    val ready = view.snapshot(CONNECTED_ACCOUNT, SchedulerStatus(), waitingReason = null)
    assertEquals("stopped", (ready["worker"] as Map<*, *>)["state"])
    assertTrue((ready["blockers"] as List<*>).isEmpty())
  }

  @Test
  fun disabledFolderQueueIsNotTreatedAsScheduledOrRetryingWork() {
    enqueue("queued", JobState.QUEUED, 10, 10)
    dao.upsertSource(source().copy(enabled = false))
    val snapshot = RoomEngineView(dao, onInvalidated = {}).snapshot(
      CONNECTED_ACCOUNT,
      SchedulerStatus(),
      waitingReason = "Waiting for charging",
      queueDrain = QueueDrainStatus(state = WorkInfo.State.ENQUEUED),
    )
    assertEquals(0, dao.pendingWorkCount())
    assertEquals(0, (snapshot["queue"] as Map<*, *>)["queued"])
    assertEquals("idle", (snapshot["worker"] as Map<*, *>)["state"])
    assertEquals("running", (snapshot["engine"] as Map<*, *>)["state"])
  }

  @Test
  fun eligibleWorkReportsTheRealAndroidSchedule() {
    enqueue("queued", JobState.QUEUED, 10, 10)
    val view = RoomEngineView(dao, onInvalidated = {})
    val stopped = view.snapshot(CONNECTED_ACCOUNT, SchedulerStatus())
    assertEquals("stopped", (stopped["worker"] as Map<*, *>)["state"])
    val scheduled = view.snapshot(
      CONNECTED_ACCOUNT, SchedulerStatus(),
      queueDrain = QueueDrainStatus(state = WorkInfo.State.ENQUEUED),
    )
    assertEquals("Uploads queued", (scheduled["worker"] as Map<*, *>)["reason"])
  }

  @Test
  fun staleRunningClaimDoesNotPretendAStoppedWorkerIsUploading() {
    enqueue("stale", JobState.RUNNING, 10, 10)
    val snapshot = RoomEngineView(dao, onInvalidated = {}).snapshot(CONNECTED_ACCOUNT, SchedulerStatus())
    assertEquals("stopped", (snapshot["worker"] as Map<*, *>)["state"])
  }

  @Test
  fun userPauseRemainsSeparateFromDeviceAndFolderWaits() {
    enqueue("queued", JobState.QUEUED, 10, 10)
    dao.upsertSource(source().copy(enabled = false))
    val paused = RoomEngineView(dao, onInvalidated = {}).snapshot(
      CONNECTED_ACCOUNT,
      SchedulerStatus(pausedAt = "2026-09-04T12:00:00Z"),
      waitingReason = "Waiting for charging",
    )
    assertEquals("paused", (paused["engine"] as Map<*, *>)["state"])
    assertEquals("idle", (paused["worker"] as Map<*, *>)["state"])
  }

  private fun enqueue(
    id: String,
    state: String,
    createdAt: Long,
    byteCount: Long,
    error: String? = null,
    completedAt: Long? = null,
    retryAt: Long? = null,
  ) {
    val revisionId = "revision-$id"
    dao.enqueueRevision(
      LocalRevisionEntity(
        id = revisionId,
        sourceId = "source",
        providerId = revisionId,
        localUri = "content://fixture/$id",
        relativePath = "$id.jpg",
        byteCount = byteCount,
        modifiedAt = 1,
        discoveredAt = createdAt,
        mimeType = "image/jpeg",
      ),
      UploadJobEntity(
        id = id,
        accountId = "account",
        sourceId = "source",
        revisionId = revisionId,
        remotePathSegments = listOf("Auto Upload", "Camera"),
        remoteFileName = "$id.jpg",
        state = state,
        createdAt = createdAt,
        startedAt = if (state == JobState.RUNNING) createdAt else null,
        completedAt = completedAt,
        retryAt = retryAt,
        attemptCount = 1,
        claimToken = if (state == JobState.RUNNING) "worker" else null,
        blockerCode = error,
        lastErrorCode = error,
      ),
    )
  }

  private fun account() = AccountEntity(
    id = "account",
    serverUrl = "https://cloud.example.test",
    loginName = "domi",
    davUserId = "domi",
    displayName = "Domi",
    checkedAt = 1,
    serverVersion = "34",
    chunkingSupported = true,
    maxChunkSize = null,
    credentialReference = "key",
  )

  private fun source() = SourceEntity(
    id = "source",
    accountId = "account",
    name = "Camera",
    kind = "media_store",
    localUri = "mediastore://camera",
    remotePathSegments = listOf("Auto Upload", "Camera"),
    enabled = true,
    createdAt = 1,
    lastScanAt = 2,
    blockerCode = null,
  )

  private companion object {
    val CONNECTED_ACCOUNT = mapOf<String, Any?>("status" to "connected")
  }
}

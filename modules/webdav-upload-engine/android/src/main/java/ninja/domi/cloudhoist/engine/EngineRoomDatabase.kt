package ninja.domi.cloudhoist.engine

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.Transaction
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import androidx.room.Upsert
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import org.json.JSONArray

object JobState {
  const val QUEUED = "queued"
  const val RUNNING = "running"
  const val RETRY_WAIT = "retry_wait"
  const val BLOCKED = "blocked"
  const val COMPLETED = "completed"
  const val CANCELLED = "cancelled"
}

data class PendingDiscoveryWrite(
  val revision: LocalRevisionEntity,
  val job: UploadJobEntity?,
)

data class DiscoveryWriteCounts(
  val revisionsAdded: Int,
  val jobsAdded: Int,
  val superseded: List<UploadJobEntity> = emptyList(),
)

data class FailedUpload(
  val id: String, val fileName: String, val sourceName: String,
  val createdAt: Long, val lastErrorCode: String?, val byteCount: Long,
)

data class UploadJobView(
  val id: String,
  val sourceId: String,
  val remoteFileName: String,
  val state: String,
  val createdAt: Long,
  val startedAt: Long?,
  val completedAt: Long?,
  val retryAt: Long?,
  val lastErrorCode: String?,
  val byteCount: Long,
  val chunkSize: Long?,
  val confirmedChunks: List<String>?,
)

data class LocalInventoryView(
  val sourceId: String,
  val sourceName: String,
  val sourceRemotePathSegments: List<String>,
  val localUri: String,
  val localRelativePath: String,
  val mimeType: String?,
  val byteCount: Long,
  val modifiedAt: Long,
  val jobId: String?,
  val jobRemotePathSegments: List<String>?,
  val jobRemoteFileName: String?,
  val jobState: String?,
  val jobCompletedAt: Long?,
  val jobRetryAt: Long?,
  val jobLastErrorCode: String?,
  val lastSeenAt: Long,
)

class EngineTypeConverters {
  @TypeConverter
  fun encodeStringList(values: List<String>): String = JSONArray(values).toString()

  @TypeConverter
  fun decodeStringList(value: String): List<String> {
    val array = JSONArray(value)
    return List(array.length(), array::getString)
  }
}

@Dao
interface EngineDao {
  @Query("SELECT value FROM engine_settings WHERE `key` = :key")
  fun setting(key: String): String?

  @Query("SELECT * FROM engine_settings WHERE `key` LIKE :prefix || '%'")
  fun settingsWithPrefix(prefix: String): List<EngineSettingEntity>

  @Query("DELETE FROM engine_settings WHERE `key` LIKE :prefix || '%'")
  fun deleteSettingsWithPrefix(prefix: String): Int

  @Upsert
  fun putSetting(setting: EngineSettingEntity)

  @Query("DELETE FROM engine_settings WHERE `key` = :key")
  fun deleteSetting(key: String): Int

  @Query("SELECT * FROM upload_jobs WHERE sourceId = :sourceId")
  fun sourceJobs(sourceId: String): List<UploadJobEntity>

  @Upsert
  fun updateJob(job: UploadJobEntity)

  @Query("SELECT * FROM local_revisions WHERE sourceId = :sourceId AND lastSeenAt = :scanAt")
  fun currentRevisions(sourceId: String, scanAt: Long): List<LocalRevisionEntity>

  @Query("UPDATE local_revisions SET lastSeenAt = :scanAt WHERE id IN (:ids)")
  fun touchRevisions(ids: List<String>, scanAt: Long)

  @Upsert
  fun upsertAccount(account: AccountEntity)

  @Upsert
  fun upsertSource(source: SourceEntity)

  @Insert(onConflict = OnConflictStrategy.IGNORE)
  fun insertRevision(revision: LocalRevisionEntity): Long

  @Query(
    """
    UPDATE local_revisions SET lastSeenAt = :lastSeenAt
    WHERE sourceId = :sourceId AND providerId = :providerId
      AND relativePath = :relativePath AND byteCount = :byteCount AND modifiedAt = :modifiedAt
    """,
  )
  fun touchRevision(
    sourceId: String,
    providerId: String,
    relativePath: String,
    byteCount: Long,
    modifiedAt: Long,
    lastSeenAt: Long,
  ): Int

  @Insert
  fun insertJob(job: UploadJobEntity)

  @Insert
  fun insertAttempt(attempt: UploadAttemptEntity)

  @Insert(onConflict = OnConflictStrategy.REPLACE)
  fun upsertChunkCheckpoint(checkpoint: ChunkCheckpointEntity)

  @Query("SELECT * FROM upload_jobs WHERE id = :id")
  fun job(id: String): UploadJobEntity?

  @Query("UPDATE upload_jobs SET remoteFileName = :fileName WHERE id = :jobId")
  fun updateJobRemoteFileName(jobId: String, fileName: String): Int

  @Query("SELECT * FROM local_revisions WHERE id = :id")
  fun revision(id: String): LocalRevisionEntity?

  @Query("SELECT * FROM upload_jobs WHERE claimToken = :claimToken LIMIT 1")
  fun jobByClaimToken(claimToken: String): UploadJobEntity?

  @Query("SELECT COUNT(*) FROM upload_jobs WHERE revisionId = :revisionId")
  fun jobCountForRevision(revisionId: String): Int

  @Query("SELECT COUNT(*) FROM sources WHERE id = :sourceId")
  fun sourceCount(sourceId: String): Int

  @Query("SELECT * FROM sources WHERE id = :sourceId")
  fun source(sourceId: String): SourceEntity?

  @Query("UPDATE sources SET enabled = :enabled WHERE id = :sourceId")
  fun updateSourceEnabled(sourceId: String, enabled: Boolean)

  @Transaction
  fun setSourceEnabled(sourceId: String, enabled: Boolean) {
    updateSourceEnabled(sourceId, enabled)
    if (enabled) includePendingUploads()
  }

  @Query("SELECT * FROM sources ORDER BY createdAt ASC, id ASC")
  fun allSources(): List<SourceEntity>

  @Query("""
    SELECT MAX(upload_jobs.completedAt) FROM upload_jobs
    INNER JOIN sources ON sources.id = upload_jobs.sourceId
    WHERE upload_jobs.state = 'completed' AND sources.enabled = 1
      AND (:root = '[]' OR sources.remotePathSegments = :root OR sources.remotePathSegments LIKE :descendants)
  """)
  fun latestCompletedUploadInRoot(root: String, descendants: String): Long?

  @Query("SELECT * FROM accounts WHERE blockerCode IS NOT NULL ORDER BY id ASC")
  fun blockedAccounts(): List<AccountEntity>

  @Query("SELECT * FROM sources WHERE blockerCode IS NOT NULL ORDER BY createdAt ASC, id ASC")
  fun blockedSources(): List<SourceEntity>

  @Query("SELECT COUNT(*) FROM upload_jobs WHERE state IN (:states)")
  fun jobCountInStates(states: List<String>): Int

  @Query("""
    SELECT
      COUNT(CASE WHEN state IN ('queued', 'retry_wait') THEN 1 END) AS queued,
      COUNT(CASE WHEN state = 'running' THEN 1 END) AS uploading,
      COUNT(CASE WHEN state = 'blocked' THEN 1 END) AS failed,
      COUNT(CASE WHEN state = 'completed' THEN 1 END) AS uploaded,
      COUNT(CASE WHEN inBatch AND state = 'completed' THEN 1 END) AS batchUploaded,
      COUNT(CASE WHEN inBatch AND state = 'blocked' THEN 1 END) AS batchFailed
    FROM upload_jobs WHERE sourceId IN (SELECT id FROM sources WHERE enabled = 1)
  """)
  fun queueCounts(): QueueCounts

  // A scan can add work while a batch is paused or waiting to retry. Only start
  // fresh when none of the previous batch is still pending in an enabled folder.
  @Query("""
    UPDATE upload_jobs SET inBatch = 0 WHERE inBatch = 1 AND NOT EXISTS (
      SELECT 1 FROM upload_jobs j JOIN sources s ON s.id = j.sourceId
      WHERE j.inBatch = 1 AND s.enabled = 1 AND j.state IN ('queued', 'running', 'retry_wait')
    )
  """)
  fun clearFinishedBatch()

  @Query("""
    UPDATE upload_jobs SET inBatch = 1
    WHERE inBatch = 0 AND state IN ('queued', 'running', 'retry_wait')
      AND sourceId IN (SELECT id FROM sources WHERE enabled = 1)
  """)
  fun markPendingBatch()

  @Transaction
  fun includePendingUploads() {
    clearFinishedBatch()
    markPendingBatch()
  }

  @Query("""
    SELECT sourceId,
      SUM(CASE WHEN state IN ('queued', 'running', 'retry_wait') THEN 1 ELSE 0 END) AS pending,
      SUM(CASE WHEN state = 'blocked' THEN 1 ELSE 0 END) AS failed,
      COUNT(DISTINCT CASE WHEN state = 'completed' THEN remotePathSegments || '/' || remoteFileName END) AS uploaded
    FROM upload_jobs GROUP BY sourceId
  """)
  fun sourceQueueCounts(): List<SourceQueueCounts>

  @Query(
    """
    SELECT upload_jobs.id, upload_jobs.sourceId, upload_jobs.remoteFileName,
      upload_jobs.state, upload_jobs.createdAt, upload_jobs.startedAt,
      upload_jobs.completedAt, upload_jobs.retryAt, upload_jobs.lastErrorCode,
      local_revisions.byteCount, chunk_checkpoints.chunkSize,
      chunk_checkpoints.confirmedChunks
    FROM upload_jobs
    INNER JOIN local_revisions ON local_revisions.id = upload_jobs.revisionId
    LEFT JOIN chunk_checkpoints ON chunk_checkpoints.jobId = upload_jobs.id
    WHERE upload_jobs.state != 'cancelled'
    ORDER BY CASE WHEN upload_jobs.state = 'running' THEN 0 ELSE 1 END,
      upload_jobs.createdAt DESC, upload_jobs.id DESC
    LIMIT :limit
    """,
  )
  fun recentJobViews(limit: Int = 100): List<UploadJobView>

  @Query("""
    SELECT COALESCE(SUM(local_revisions.byteCount), 0) FROM upload_jobs
    INNER JOIN local_revisions ON local_revisions.id = upload_jobs.revisionId
    WHERE upload_jobs.state IN ('queued', 'running', 'retry_wait')
      AND upload_jobs.sourceId IN (SELECT id FROM sources WHERE enabled = 1)
  """)
  fun remainingUploadBytes(): Long

  @Query("""
    SELECT local_revisions.byteCount AS bytes,
      SUM(upload_attempts.finishedAt - upload_attempts.startedAt) AS durationMillis
    FROM upload_jobs
    INNER JOIN local_revisions ON local_revisions.id = upload_jobs.revisionId
    INNER JOIN upload_attempts ON upload_attempts.jobId = upload_jobs.id
    WHERE upload_jobs.state = 'completed' AND upload_jobs.completedAt >= :cutoff
      AND upload_jobs.sourceId IN (SELECT id FROM sources WHERE enabled = 1)
      AND upload_attempts.finishedAt > upload_attempts.startedAt
    GROUP BY upload_jobs.id ORDER BY upload_jobs.completedAt DESC LIMIT 20
  """)
  fun recentUploadTimings(cutoff: Long): List<UploadTiming>

  @Query("""
    SELECT j.id, j.remoteFileName AS fileName, j.createdAt, j.lastErrorCode,
      s.name AS sourceName, r.byteCount
    FROM upload_jobs j JOIN sources s ON s.id = j.sourceId
    JOIN local_revisions r ON r.id = j.revisionId
    WHERE s.enabled = 1 AND j.state = 'blocked'
    ORDER BY s.name, j.remoteFileName, j.id
  """)
  fun failedUploads(): List<FailedUpload>

  @Query("SELECT * FROM upload_jobs WHERE state IN ('blocked', 'retry_wait') AND sourceId IN (SELECT id FROM sources WHERE enabled = 1) ORDER BY createdAt ASC, id ASC")
  fun unresolvedJobs(): List<UploadJobEntity>

  @Query(
    """
    SELECT local_revisions.sourceId, sources.name AS sourceName,
      sources.remotePathSegments AS sourceRemotePathSegments,
      local_revisions.localUri, local_revisions.relativePath AS localRelativePath,
      local_revisions.mimeType, local_revisions.byteCount, local_revisions.modifiedAt, local_revisions.lastSeenAt,
      upload_jobs.id AS jobId, upload_jobs.remotePathSegments AS jobRemotePathSegments,
      upload_jobs.remoteFileName AS jobRemoteFileName, upload_jobs.state AS jobState,
      upload_jobs.completedAt AS jobCompletedAt, upload_jobs.retryAt AS jobRetryAt,
      upload_jobs.lastErrorCode AS jobLastErrorCode
    FROM local_revisions
    INNER JOIN sources ON sources.id = local_revisions.sourceId
    LEFT JOIN upload_jobs ON upload_jobs.revisionId = local_revisions.id
    WHERE local_revisions.lastSeenAt = sources.lastScanAt
      OR upload_jobs.state IN ('blocked', 'retry_wait')
    ORDER BY local_revisions.modifiedAt DESC, local_revisions.id DESC
    """,
  )
  fun localInventory(): List<LocalInventoryView>

  @Query(
    "SELECT * FROM upload_attempts WHERE startedAt >= :cutoff " +
      "ORDER BY startedAt DESC, id DESC LIMIT :limit OFFSET :offset",
  )
  fun activityAttempts(
    cutoff: Long,
    limit: Int,
    offset: Int,
  ): List<UploadAttemptEntity>

  @Query(
    "SELECT * FROM sources WHERE enabled = 1 AND (:kind IS NULL OR kind = :kind) " +
      "ORDER BY createdAt ASC, id ASC",
  )
  fun enabledSources(kind: String? = null): List<SourceEntity>

  @Query(
    "UPDATE sources SET blockerCode = :blockerCode, lastScanAt = :scannedAt WHERE id = :sourceId",
  )
  fun markSourceBlocked(sourceId: String, blockerCode: String, scannedAt: Long): Int

  @Query("SELECT COUNT(*) FROM accounts")
  fun accountCount(): Int

  @Query("SELECT * FROM accounts WHERE id = :accountId")
  fun account(accountId: String): AccountEntity?

  @Query("SELECT COUNT(*) FROM local_revisions")
  fun revisionCount(): Int

  @Query("SELECT COUNT(*) FROM upload_jobs")
  fun jobCount(): Int

  @Query("SELECT COUNT(*) FROM upload_attempts WHERE jobId = :jobId")
  fun attemptCount(jobId: String): Int

  @Query(
    "SELECT COUNT(*) FROM upload_jobs " +
      "INNER JOIN sources ON sources.id = upload_jobs.sourceId " +
      "INNER JOIN accounts ON accounts.id = upload_jobs.accountId " +
      "WHERE sources.enabled = 1 AND sources.blockerCode IS NULL " +
      "AND accounts.blockerCode IS NULL AND " +
      "(upload_jobs.state = 'queued' OR " +
      "(upload_jobs.state = 'retry_wait' AND upload_jobs.retryAt <= :now))",
  )
  fun eligibleJobCount(now: Long): Int

  @Query("""
    SELECT COUNT(*) FROM upload_jobs
    INNER JOIN sources ON sources.id = upload_jobs.sourceId
    INNER JOIN accounts ON accounts.id = upload_jobs.accountId
    WHERE sources.enabled = 1 AND sources.blockerCode IS NULL AND accounts.blockerCode IS NULL
      AND upload_jobs.state IN ('queued', 'retry_wait', 'running')
  """)
  fun pendingWorkCount(): Int

  @Query("""
    SELECT upload_jobs.* FROM upload_jobs
    INNER JOIN sources ON sources.id = upload_jobs.sourceId
    INNER JOIN accounts ON accounts.id = upload_jobs.accountId
    WHERE sources.enabled = 1 AND sources.blockerCode IS NULL AND accounts.blockerCode IS NULL
      AND upload_jobs.state = 'retry_wait'
    ORDER BY upload_jobs.retryAt ASC LIMIT 1
  """)
  fun nextRetryJob(): UploadJobEntity?

  @Query("""
    UPDATE upload_jobs SET state = 'queued', claimToken = NULL, startedAt = NULL, retryAt = NULL,
      attemptCount = MAX(0, attemptCount - 1)
    WHERE state = 'running' AND (claimToken IS NULL OR claimToken NOT LIKE :processPattern)
  """)
  fun recoverForeignProcessClaims(processPattern: String): Int

  @Query("SELECT * FROM chunk_checkpoints WHERE jobId = :jobId")
  fun chunkCheckpoint(jobId: String): ChunkCheckpointEntity?

  @Query(
    """
    SELECT chunk_checkpoints.uploadId, local_revisions.localUri,
      upload_jobs.remotePathSegments, upload_jobs.remoteFileName,
      local_revisions.byteCount, local_revisions.mimeType,
      local_revisions.modifiedAt, local_revisions.createdAt
    FROM chunk_checkpoints
    INNER JOIN upload_jobs ON upload_jobs.id = chunk_checkpoints.jobId
    INNER JOIN local_revisions ON local_revisions.id = upload_jobs.revisionId
    ORDER BY chunk_checkpoints.updatedAt ASC, chunk_checkpoints.uploadId ASC
    """,
  )
  fun chunkSessions(): List<ChunkSessionRecord>

  @Query("DELETE FROM chunk_checkpoints WHERE jobId = :jobId")
  fun deleteChunkCheckpoint(jobId: String): Int

  @Query(
    """
    UPDATE upload_jobs
    SET state = 'running', startedAt = :now, claimToken = :claimToken,
        attemptCount = attemptCount + 1, retryAt = NULL
    WHERE id = (
      SELECT upload_jobs.id FROM upload_jobs
      INNER JOIN sources ON sources.id = upload_jobs.sourceId
      INNER JOIN accounts ON accounts.id = upload_jobs.accountId
      WHERE sources.enabled = 1
        AND sources.blockerCode IS NULL
        AND accounts.blockerCode IS NULL
        AND (
          upload_jobs.state = 'queued'
          OR (upload_jobs.state = 'retry_wait' AND upload_jobs.retryAt <= :now)
        )
      ORDER BY CASE WHEN upload_jobs.state = 'queued' THEN 0 ELSE 1 END,
        upload_jobs.retryAt ASC, upload_jobs.createdAt ASC, upload_jobs.id ASC
      LIMIT 1
    )
    AND (state = 'queued' OR (state = 'retry_wait' AND retryAt <= :now))
    """,
  )
  fun markNextEligibleRunning(now: Long, claimToken: String): Int

  @Query(
    """
    UPDATE upload_jobs
    SET state = 'queued', startedAt = NULL, claimToken = NULL,
        lastErrorCode = 'process_died', attemptCount = MAX(0, attemptCount - 1)
    WHERE state = 'running' AND startedAt < :startedBefore
    """,
  )
  fun recoverAbandoned(startedBefore: Long): Int

  @Query(
    """
    UPDATE upload_jobs
    SET state = 'completed', completedAt = :completedAt, startedAt = NULL,
        claimToken = NULL, blockerCode = NULL, lastErrorCode = NULL
    WHERE id = :jobId AND state = 'running' AND claimToken = :claimToken
    """,
  )
  fun completeClaim(jobId: String, claimToken: String, completedAt: Long): Int

  @Query(
    """
    UPDATE upload_jobs
    SET state = 'retry_wait', retryAt = :retryAt, startedAt = NULL,
        claimToken = NULL, lastErrorCode = :errorCode
    WHERE id = :jobId AND state = 'running' AND claimToken = :claimToken
    """,
  )
  fun retryClaim(jobId: String, claimToken: String, retryAt: Long, errorCode: String): Int

  @Query(
    """
    UPDATE upload_jobs
    SET state = 'blocked', blockerCode = :blockerCode, startedAt = NULL,
        claimToken = NULL, lastErrorCode = :errorCode
    WHERE id = :jobId AND state = 'running' AND claimToken = :claimToken
    """,
  )
  fun blockClaim(jobId: String, claimToken: String, blockerCode: String, errorCode: String): Int

  @Query("""
    UPDATE upload_jobs SET state = 'retry_wait', retryAt = :now, startedAt = NULL,
      claimToken = NULL, attemptCount = MAX(0, attemptCount - 1), lastErrorCode = 'cancelled'
    WHERE id = :jobId AND state = 'running' AND claimToken = :claimToken
  """)
  fun releaseCancelledClaim(jobId: String, claimToken: String, now: Long): Int

  @Query("""
    UPDATE upload_jobs SET state = 'queued', retryAt = NULL, blockerCode = NULL,
      lastErrorCode = NULL, attemptCount = 0, inBatch = CASE WHEN state = 'blocked' THEN 0 ELSE inBatch END
    WHERE id = :jobId AND state IN ('blocked', 'retry_wait')
      AND accountId IN (SELECT id FROM accounts WHERE blockerCode IS NULL)
      AND sourceId IN (SELECT id FROM sources WHERE enabled = 1 AND blockerCode IS NULL)
  """)
  fun requeueJob(jobId: String): Int

  @Transaction
  fun retryJob(jobId: String): Int = requeueJob(jobId).also { if (it > 0) includePendingUploads() }

  @Query("UPDATE accounts SET blockerCode = :blockerCode WHERE id = :accountId")
  fun markAccountBlocked(accountId: String, blockerCode: String): Int

  @Query("DELETE FROM upload_jobs WHERE state = 'completed' AND completedAt < :cutoff")
  fun deleteCompletedBefore(cutoff: Long): Int

  @Query("DELETE FROM sources WHERE id = :sourceId")
  fun deleteSourceById(sourceId: String): Int

  @Query("DELETE FROM local_revisions WHERE sourceId = :sourceId")
  fun deleteRevisionsForSource(sourceId: String): Int

  @Query("UPDATE sources SET lastScanAt = NULL, blockerCode = NULL WHERE id = :sourceId")
  fun resetSourceScan(sourceId: String): Int

  @Query(
    """
    UPDATE upload_jobs
    SET state = 'queued', retryAt = NULL, blockerCode = NULL, lastErrorCode = NULL, attemptCount = 0,
      inBatch = CASE WHEN state = 'blocked' THEN 0 ELSE inBatch END
    WHERE state = 'blocked'
      AND accountId IN (SELECT id FROM accounts WHERE blockerCode IS NULL)
      AND sourceId IN (SELECT id FROM sources WHERE enabled = 1 AND blockerCode IS NULL)
    """,
  )
  fun requeueEligibleFailures(): Int

  @Transaction
  fun retryEligibleFailures(): Int = requeueEligibleFailures().also { if (it > 0) includePendingUploads() }

  @Query("DELETE FROM accounts")
  fun deleteAllAccounts(): Int

  @Transaction
  fun enqueueRevision(revision: LocalRevisionEntity, job: UploadJobEntity): Boolean {
    if (insertRevision(revision) == -1L) return false
    insertJob(job)
    if (job.state == JobState.QUEUED || job.state == JobState.RUNNING || job.state == JobState.RETRY_WAIT) {
      includePendingUploads()
    }
    return true
  }

  @Transaction
  fun claimNext(now: Long, claimToken: String): UploadJobEntity? {
    if (markNextEligibleRunning(now, claimToken) != 1) return null
    return jobByClaimToken(claimToken)
  }

  @Transaction
  fun blockAccountClaim(
    jobId: String,
    claimToken: String,
    accountId: String,
    blockerCode: String,
    errorCode: String,
  ): Boolean {
    if (blockClaim(jobId, claimToken, blockerCode, errorCode) != 1) return false
    return markAccountBlocked(accountId, blockerCode) == 1
  }

  @Transaction
  fun removeSource(sourceId: String): Boolean = deleteSourceById(sourceId) == 1

  @Transaction
  fun resetSourceHistory(sourceId: String): Boolean {
    if (source(sourceId) == null) return false
    deleteRevisionsForSource(sourceId)
    return resetSourceScan(sourceId) == 1
  }

  @Transaction
  fun wipe() {
    deleteAllAccounts()
    deleteSetting(DESTINATION_CHANGE)
    deleteSettingsWithPrefix("destination-file:")
    deleteSetting(BACKUP_ROOT)
  }

  @Transaction
  fun recordDiscovery(
    source: SourceEntity,
    writes: List<PendingDiscoveryWrite>,
    reconcileJobs: Boolean,
  ): DiscoveryWriteCounts {
    upsertSource(source)
    return recordDiscoveryWrites(writes, source.id, source.lastScanAt, reconcileJobs)
  }

  // Only a successful listing can retire unseen revisions. Keep receipts
  // and the original job identity so an identical file can return without duplicates.
  @Query("""
    SELECT job.* FROM upload_jobs job
    JOIN local_revisions old ON old.id = job.revisionId
    WHERE job.sourceId = :sourceId AND job.state IN ('queued', 'retry_wait', 'blocked')
      AND old.lastSeenAt != :scanAt
  """)
  fun supersededJobs(sourceId: String, scanAt: Long): List<UploadJobEntity>

  @Query("""
    UPDATE upload_jobs SET state = 'queued', attemptCount = 0, inBatch = 0,
      lastErrorCode = NULL, blockerCode = NULL, retryAt = NULL
    WHERE sourceId = :sourceId AND (state = 'cancelled' OR
      (state = 'blocked' AND lastErrorCode IN ('timeout','network','dns','connection_refused','server','remote_locked','rate_limited')))
      AND revisionId IN (
      SELECT id FROM local_revisions WHERE sourceId = :sourceId AND lastSeenAt = :scanAt
    )
  """)
  fun restoreCurrentJobs(sourceId: String, scanAt: Long): Int

  private fun recordDiscoveryWrites(
    writes: List<PendingDiscoveryWrite>,
    sourceId: String,
    scanAt: Long?,
    reconcileJobs: Boolean,
  ): DiscoveryWriteCounts {
    var revisionsAdded = 0
    var jobsAdded = 0
    for (write in writes) {
      if (insertRevision(write.revision) == -1L) {
        val revision = write.revision
        touchRevision(
          revision.sourceId,
          revision.providerId,
          revision.relativePath,
          revision.byteCount,
          revision.modifiedAt,
          revision.lastSeenAt,
        )
        continue
      }
      revisionsAdded += 1
      write.job?.let {
        insertJob(it)
        jobsAdded += 1
      }
    }
    if (!reconcileJobs || scanAt == null) {
      if (jobsAdded > 0) includePendingUploads()
      return DiscoveryWriteCounts(revisionsAdded, jobsAdded)
    }
    // Run even on an unchanged scan to repair failures saved by older releases.
    jobsAdded += restoreCurrentJobs(sourceId, scanAt)
    val superseded = supersededJobs(sourceId, scanAt)
    for (job in superseded) {
      updateJob(job.copy(state = JobState.CANCELLED, retryAt = null, blockerCode = null, lastErrorCode = null))
    }
    if (jobsAdded > 0) includePendingUploads()
    return DiscoveryWriteCounts(revisionsAdded, jobsAdded, superseded)
  }

  @Query("UPDATE sources SET lastScanAt = :scanAt, blockerCode = NULL WHERE id = :sourceId")
  fun markSourceScanned(sourceId: String, scanAt: Long): Int

  @Transaction
  fun recordExistingDiscovery(
    sourceId: String,
    scanAt: Long,
    reconcileJobs: Boolean,
    buildWrites: (SourceEntity) -> List<PendingDiscoveryWrite>,
  ): DiscoveryWriteCounts? {
    val current = source(sourceId) ?: return null
    markSourceScanned(sourceId, scanAt)
    return recordDiscoveryWrites(buildWrites(current), sourceId, scanAt, reconcileJobs)
  }
}

@Database(
  entities = [
    AccountEntity::class,
    SourceEntity::class,
    LocalRevisionEntity::class,
    UploadJobEntity::class,
    UploadAttemptEntity::class,
    ChunkCheckpointEntity::class,
    EngineSettingEntity::class,
  ],
  version = 8,
  exportSchema = true,
)
@TypeConverters(EngineTypeConverters::class)
abstract class EngineRoomDatabase : RoomDatabase() {
  abstract fun engineDao(): EngineDao

  companion object {
    @Volatile
    private var instance: EngineRoomDatabase? = null

    fun open(context: Context): EngineRoomDatabase = instance ?: synchronized(this) {
      instance ?: Room.databaseBuilder(
        context.applicationContext,
        EngineRoomDatabase::class.java,
        "webdav-upload-engine.db",
      ).addMigrations(
        MIGRATION_1_2,
        MIGRATION_2_3,
        MIGRATION_3_4,
        MIGRATION_4_5,
        MIGRATION_5_6,
        MIGRATION_6_7,
        MIGRATION_7_8,
      ).build()
        .also { instance = it }
    }

    val MIGRATION_1_2 = object : Migration(1, 2) {
      override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL(
          """
          CREATE TABLE upload_jobs_new (
            id TEXT NOT NULL PRIMARY KEY,
            accountId TEXT NOT NULL,
            sourceId TEXT NOT NULL,
            revisionId TEXT NOT NULL,
            remotePathSegments TEXT NOT NULL,
            remoteFileName TEXT NOT NULL,
            state TEXT NOT NULL,
            createdAt INTEGER NOT NULL,
            startedAt INTEGER,
            completedAt INTEGER,
            retryAt INTEGER,
            attemptCount INTEGER NOT NULL,
            claimToken TEXT,
            blockerCode TEXT,
            lastErrorCode TEXT,
            FOREIGN KEY(accountId) REFERENCES accounts(id) ON UPDATE NO ACTION ON DELETE CASCADE,
            FOREIGN KEY(sourceId) REFERENCES sources(id) ON UPDATE NO ACTION ON DELETE CASCADE,
            FOREIGN KEY(revisionId) REFERENCES local_revisions(id) ON UPDATE NO ACTION ON DELETE CASCADE
          )
          """.trimIndent(),
        )
        database.execSQL(
          """
          INSERT INTO upload_jobs_new
          SELECT upload_jobs.id, sources.accountId, upload_jobs.sourceId, upload_jobs.revisionId,
            upload_jobs.remotePathSegments, upload_jobs.remoteFileName, upload_jobs.state,
            upload_jobs.createdAt, upload_jobs.startedAt, upload_jobs.completedAt,
            upload_jobs.retryAt, upload_jobs.attemptCount, upload_jobs.claimToken,
            upload_jobs.blockerCode, upload_jobs.lastErrorCode
          FROM upload_jobs
          INNER JOIN sources ON sources.id = upload_jobs.sourceId
          """.trimIndent(),
        )
        database.execSQL("CREATE TEMP TABLE upload_attempts_backup AS SELECT * FROM upload_attempts")
        database.execSQL("CREATE TEMP TABLE chunk_checkpoints_backup AS SELECT * FROM chunk_checkpoints")
        database.execSQL("DROP TABLE upload_attempts")
        database.execSQL("DROP TABLE chunk_checkpoints")
        database.execSQL("DROP TABLE upload_jobs")
        database.execSQL("ALTER TABLE upload_jobs_new RENAME TO upload_jobs")
        database.execSQL(
          """
          CREATE TABLE upload_attempts (
            id TEXT NOT NULL PRIMARY KEY,
            jobId TEXT NOT NULL,
            startedAt INTEGER NOT NULL,
            finishedAt INTEGER,
            resultCode TEXT,
            FOREIGN KEY(jobId) REFERENCES upload_jobs(id) ON UPDATE NO ACTION ON DELETE CASCADE
          )
          """.trimIndent(),
        )
        database.execSQL(
          "INSERT INTO upload_attempts SELECT id, jobId, startedAt, finishedAt, resultCode FROM upload_attempts_backup",
        )
        database.execSQL(
          """
          CREATE TABLE chunk_checkpoints (
            uploadId TEXT NOT NULL PRIMARY KEY,
            jobId TEXT NOT NULL,
            chunkSize INTEGER NOT NULL,
            confirmedChunks TEXT NOT NULL,
            updatedAt INTEGER NOT NULL,
            FOREIGN KEY(jobId) REFERENCES upload_jobs(id) ON UPDATE NO ACTION ON DELETE CASCADE
          )
          """.trimIndent(),
        )
        database.execSQL(
          "INSERT INTO chunk_checkpoints SELECT uploadId, jobId, chunkSize, confirmedChunks, updatedAt FROM chunk_checkpoints_backup",
        )
        database.execSQL("DROP TABLE upload_attempts_backup")
        database.execSQL("DROP TABLE chunk_checkpoints_backup")
        database.execSQL("CREATE INDEX index_upload_jobs_accountId ON upload_jobs(accountId)")
        database.execSQL("CREATE INDEX index_upload_jobs_sourceId ON upload_jobs(sourceId)")
        database.execSQL("CREATE UNIQUE INDEX index_upload_jobs_revisionId ON upload_jobs(revisionId)")
        database.execSQL("CREATE INDEX index_upload_jobs_claimToken ON upload_jobs(claimToken)")
        database.execSQL("CREATE INDEX index_upload_attempts_jobId ON upload_attempts(jobId)")
        database.execSQL("CREATE UNIQUE INDEX index_chunk_checkpoints_jobId ON chunk_checkpoints(jobId)")
      }
    }

    val MIGRATION_2_3 = object : Migration(2, 3) {
      override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL("ALTER TABLE accounts ADD COLUMN blockerCode TEXT")
      }
    }

    val MIGRATION_3_4 = object : Migration(3, 4) {
      override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL("ALTER TABLE local_revisions ADD COLUMN mimeType TEXT")
        database.execSQL("ALTER TABLE local_revisions ADD COLUMN createdAt INTEGER")
      }
    }

    val MIGRATION_4_5 = object : Migration(4, 5) {
      override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL(
          "ALTER TABLE sources ADD COLUMN collisionPolicy TEXT NOT NULL DEFAULT 'replace'",
        )
      }
    }

    val MIGRATION_5_6 = object : Migration(5, 6) {
      override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL(
          "ALTER TABLE local_revisions ADD COLUMN lastSeenAt INTEGER NOT NULL DEFAULT 0",
        )
        database.execSQL("UPDATE local_revisions SET lastSeenAt = discoveredAt")
      }
    }

    val MIGRATION_6_7 = object : Migration(6, 7) {
      override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL("CREATE TABLE IF NOT EXISTS engine_settings (`key` TEXT NOT NULL PRIMARY KEY, value TEXT NOT NULL)")
      }
    }

    val MIGRATION_7_8 = object : Migration(7, 8) {
      override fun migrate(database: SupportSQLiteDatabase) {
        database.execSQL("ALTER TABLE upload_jobs ADD COLUMN inBatch INTEGER NOT NULL DEFAULT 0")
        database.execSQL("""
          UPDATE upload_jobs SET inBatch = 1 WHERE state IN ('queued', 'running', 'retry_wait')
            AND sourceId IN (SELECT id FROM sources WHERE enabled = 1)
        """)
      }
    }
  }
}

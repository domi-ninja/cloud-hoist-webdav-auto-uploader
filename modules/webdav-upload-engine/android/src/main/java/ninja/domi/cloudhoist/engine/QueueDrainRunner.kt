package ninja.domi.cloudhoist.engine

import android.content.Context
import android.net.Uri
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.concurrent.withLock

data class QueueDrainResult(
  val completedJobs: Int,
  val retryWorker: Boolean,
  val continueImmediately: Boolean = false,
)

data class TransferProgress(
  val jobId: String,
  val fileName: String,
  val uploadedBytes: Long,
  val totalBytes: Long,
)

/** Drains a bounded batch; Room owns every state transition before this returns. */
class QueueDrainRunner(
  private val dao: EngineDao,
  private val accountRepository: AccountRepository,
  private val davClient: DavClient,
  private val chunkedDavClient: ChunkedDavClient? = null,
  private val mimeType: (String) -> String?,
  private val isPaused: () -> Boolean,
  private val isStopped: () -> Boolean = { false },
  private val canStartNextFile: () -> Boolean = { true },
  private val newId: () -> String = { UUID.randomUUID().toString() },
  private val now: () -> Long = System::currentTimeMillis,
  private val elapsed: () -> Long = android.os.SystemClock::elapsedRealtime,
  private val retryJitter: () -> Double = Math::random,
  private val maxJobs: Int = DEFAULT_MAX_JOBS,
  private val maxRunMillis: Long = DEFAULT_MAX_RUN_MILLIS,
  private val onProgress: ((TransferProgress) -> Unit)? = null,
  private val onCompleted: () -> Unit = {},
  private val onFailure: (UploadJobEntity, TransferFailure) -> Unit = { _, _ -> },
  private val onCancelled: (String) -> Unit = {},
  private val requestRescan: () -> Unit = {},
  private val onAttemptFinished: (String) -> Unit = {},
) {
  fun run(): QueueDrainResult = EngineOperations.lock.withLock {
    if (EngineOperations.held(dao)) return QueueDrainResult(0, retryWorker = false)
    runLocked()
  }

  private fun runLocked(): QueueDrainResult {
    val startedAt = elapsed()
    dao.recoverAbandoned(now() - ABANDONED_AFTER_MILLIS)
    val credential = accountRepository.credential()
      ?: return QueueDrainResult(completedJobs = 0, retryWorker = false)
    var completed = 0

    while (completed < maxJobs && elapsed() - startedAt < maxRunMillis) {
      if (isPaused() || EngineOperations.held(dao)) return QueueDrainResult(completed, retryWorker = false)
      if (isStopped()) return QueueDrainResult(completed, retryWorker = true)
      if (!canStartNextFile()) {
        return QueueDrainResult(completed, retryWorker = dao.pendingWorkCount() > 0)
      }

      val claimToken = newId()
      val claimedAt = now()
      val job = dao.claimNext(claimedAt, claimToken) ?: break
      val revision = dao.revision(job.revisionId)
      if (revision == null) {
        dao.blockClaim(job.id, claimToken, "local_missing", "local_missing")
        continue
      }

      val attemptCancelled = TransferCancellation.forAttempt(job.sourceId)
      val attemptId = newId()
      try {
        // The drain owns the destination lock. Toggles and pauses latch cancellation
        // without it, so no Room reads are needed in the stream or socket watchdog.
        val source = dao.source(job.sourceId)
        val userCancelled = {
          source?.enabled != true || attemptCancelled() || isPaused() || EngineOperations.destinationRequested
        }
        val request = DavUploadRequest(
          localUri = revision.localUri,
          remotePathSegments = job.remotePathSegments,
          fileName = job.remoteFileName,
          byteCount = revision.byteCount,
          mimeType = revision.mimeType ?: mimeType(revision.localUri),
          modifiedAtEpochSeconds = revision.modifiedAt,
          createdAtEpochSeconds = revision.createdAt,
          transferId = job.id,
          collisionPolicy = CollisionPolicy.fromValue(
            source?.collisionPolicy ?: CollisionPolicy.REPLACE.value,
          ),
          isCancelled = {
            userCancelled() || isStopped() || elapsed() - startedAt >= maxRunMillis
          },
          keepChunksOnStop = { !userCancelled() },
          onProgress = { uploadedBytes ->
            onProgress?.invoke(
              TransferProgress(
                jobId = job.id,
                fileName = job.remoteFileName,
                uploadedBytes = uploadedBytes,
                totalBytes = revision.byteCount,
              ),
            )
          },
        )
        val uploadResult = chunkedDavClient?.upload(credential, job.id, request)
          ?: davClient.upload(credential, request)
        val finishedAt = now()
        uploadResult.remoteFileName?.let { remoteFileName ->
          check(dao.updateJobRemoteFileName(job.id, remoteFileName) == 1)
        }
        dao.insertAttempt(UploadAttemptEntity(attemptId, job.id, claimedAt, finishedAt, "completed"))
        check(dao.completeClaim(job.id, claimToken, finishedAt) == 1)
        onAttemptFinished("completed")
        completed += 1
        // Notification failure must never turn a committed upload into a retry.
        runCatching { onCompleted() }
      } catch (error: Exception) {
        val failure = classifyTransferFailure(error)
        onAttemptFinished(failure.code)
        val finishedAt = now()
        dao.insertAttempt(
          UploadAttemptEntity(attemptId, job.id, claimedAt, finishedAt, failure.code),
        )
        if (error is TransferCancelledException) {
          // Pauses, worker stops, and normal time slices do not consume the retry budget.
          dao.releaseCancelledClaim(job.id, claimToken, finishedAt)
          if (!error.resumeChunks) onCancelled(job.id)
          return QueueDrainResult(completed, retryWorker = !isPaused(),
            continueImmediately = !isPaused() && !isStopped())
        }
        if (error is LocalFileException && error.problem.rescan) requestRescan()
        if (job.attemptCount < MAX_UPLOAD_ATTEMPTS) {
          dao.retryClaim(
            job.id,
            claimToken,
            finishedAt + retryDelayMillis(
              job.attemptCount,
              retryJitter(),
              failure.retryAfterMillis,
            ),
            failure.code,
          )
          if (error is LocalFileException) continue
          return QueueDrainResult(completed, retryWorker = true)
        }
        when (failure.scope) {
          BlockerScope.ACCOUNT -> dao.blockAccountClaim(
            job.id,
            claimToken,
            job.accountId,
            failure.code,
            failure.code,
          )
          BlockerScope.SOURCE -> dao.blockSourceClaim(
            job.id,
            claimToken,
            job.sourceId,
            failure.code,
            failure.code,
          )
          BlockerScope.JOB, null -> dao.blockClaim(
            job.id,
            claimToken,
            failure.code,
            failure.code,
          )
        }
        if (shouldNotifyAboutFailure(job, failure)) onFailure(job, failure)
      }
    }

    return QueueDrainResult(
      completedJobs = completed,
      retryWorker = dao.pendingWorkCount() > 0,
      continueImmediately = dao.eligibleJobCount(now()) > 0,
    )
  }

  companion object {
    private val ABANDONED_AFTER_MILLIS = TimeUnit.MINUTES.toMillis(20)
    private const val DEFAULT_MAX_JOBS = 500
    private val DEFAULT_MAX_RUN_MILLIS = TimeUnit.MINUTES.toMillis(8)
    private val PROCESS_CLAIM_PREFIX = "${UUID.randomUUID()}:"

    fun create(
      context: Context,
      isStopped: () -> Boolean = { false },
      onCompleted: () -> Unit = {},
    ): QueueDrainRunner {
      val appContext = context.applicationContext
      val dao = EngineRoomDatabase.open(appContext).engineDao()
      // A claim owned by another process cannot still have a live uploader in this app.
      dao.recoverForeignProcessClaims("$PROCESS_CLAIM_PREFIX%")
      val contentSource = AndroidLocalContentSource(appContext.contentResolver)
      val preferences = EnginePreferences(appContext)
      val blockerNotification = BlockerNotification(appContext)
      val diagnosticLog = DiagnosticEventLog(appContext)
      return QueueDrainRunner(
        dao = dao,
        accountRepository = AndroidAccountRepository(appContext, dao),
        newId = { "$PROCESS_CLAIM_PREFIX${UUID.randomUUID()}" },
        davClient = NextcloudUploadClient(contentSource),
        chunkedDavClient = NextcloudChunkUploadClient(
          checkpoints = RoomChunkCheckpointStore(dao),
          transport = NextcloudChunkTransport(contentSource),
        ),
        mimeType = { uri ->
          runCatching { appContext.contentResolver.getType(Uri.parse(uri)) }.getOrNull()
        },
        isPaused = preferences::isPaused,
        isStopped = isStopped,
        canStartNextFile = TransferConstraintChecker(appContext, preferences)::canStartNextFile,
        onCompleted = onCompleted,
        onFailure = blockerNotification::show,
        requestRescan = { EngineWorkScheduler(appContext).requestFullScan() },
        onAttemptFinished = diagnosticLog::recordUploadResult,
        onCancelled = { TransferCleanupWorker.enqueue(appContext, it) },
      )
    }
  }
}

// The initial attempt plus three automatic retries.
internal const val MAX_UPLOAD_ATTEMPTS = 4

internal fun shouldNotifyAboutFailure(job: UploadJobEntity, failure: TransferFailure) =
  failure.code != "cancelled" && job.attemptCount >= MAX_UPLOAD_ATTEMPTS

data class TransferFailure(
  val code: String,
  val retryable: Boolean,
  val scope: BlockerScope? = null,
  val retryAfterMillis: Long? = null,
)

enum class BlockerScope { ACCOUNT, SOURCE, JOB }

fun classifyTransferFailure(error: Exception): TransferFailure = when (error) {
  is AccountInvalidCredentialsException ->
    TransferFailure("invalid_credentials", false, BlockerScope.ACCOUNT)
  is AccountCertificateException -> TransferFailure("certificate", false, BlockerScope.ACCOUNT)
  is DavPermissionException -> TransferFailure("remote_permission", false, BlockerScope.SOURCE)
  is DavNotFoundException -> TransferFailure("remote_missing", false, BlockerScope.SOURCE)
  is DavInvalidPathException -> TransferFailure("invalid_path", false, BlockerScope.JOB)
  is DavQuotaException -> TransferFailure("quota", false, BlockerScope.JOB)
  is LocalFileException -> TransferFailure(error.problem.code, false, BlockerScope.JOB)
  is TransferCancelledException -> TransferFailure("cancelled", true)
  is DavRateLimitedException -> TransferFailure(
    "rate_limited",
    true,
    retryAfterMillis = error.retryAfterMillis,
  )
  is DavLockedException -> TransferFailure("remote_locked", true)
  is AccountDnsException -> TransferFailure("dns", true)
  is AccountTimeoutException -> TransferFailure("timeout", true)
  is AccountConnectionRefusedException -> TransferFailure("connection_refused", true)
  is AccountServerException -> TransferFailure("server", true)
  is AccountNetworkException -> TransferFailure("network", true)
  else -> TransferFailure("unexpected", true)
}

fun retryDelayMillis(
  attemptCount: Int,
  jitter: Double,
  serverDelayMillis: Long? = null,
): Long {
  val cap = TimeUnit.HOURS.toMillis(6)
  val exponent = (attemptCount - 1).coerceIn(0, 10)
  val base = (30_000L shl exponent).coerceAtMost(cap)
  val factor = 0.9 + jitter.coerceIn(0.0, 1.0) * 0.2
  val jittered = (base * factor).toLong().coerceIn(30_000L, cap)
  return maxOf(jittered, serverDelayMillis?.coerceAtMost(cap) ?: 0L)
}

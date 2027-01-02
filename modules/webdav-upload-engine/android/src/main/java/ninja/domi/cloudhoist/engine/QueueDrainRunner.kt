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
  val retryAt: Long? = null,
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
  fun run(): QueueDrainResult {
    val startedAt = elapsed()
    dao.recoverAbandoned(now() - ABANDONED_AFTER_MILLIS)
    val credential = accountRepository.credential()
      ?: return QueueDrainResult(completedJobs = 0, retryWorker = false)
    var completed = 0
    var attempted = 0
    var connectionFailures = 0

    // Release the fair lock between files so discovery and cleanup can run.
    while (attempted < maxJobs && elapsed() - startedAt < maxRunMillis) EngineOperations.lock.withLock {
      if (isPaused() || EngineOperations.held(dao)) return QueueDrainResult(completed, retryWorker = false)
      if (isStopped()) return QueueDrainResult(completed, retryWorker = true)
      if (!canStartNextFile()) {
        return QueueDrainResult(completed, retryWorker = dao.pendingWorkCount() > 0)
      }

      val claimToken = newId()
      val claimedAt = now()
      val job = dao.claimNext(claimedAt, claimToken) ?: return QueueDrainResult(
        completed, retryWorker = dao.pendingWorkCount() > 0,
      )
      attempted++
      val revision = dao.revision(job.revisionId)
      if (revision == null) {
        dao.blockClaim(job.id, claimToken, "local_missing", "local_missing")
        return@withLock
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
        connectionFailures = 0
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
        if (error is LocalFileException && error.problem.rescan && job.attemptCount == 1) requestRescan()
        // Temporary failures keep a per-file timer even after the fast retries.
        if (failure.retryable || (failure.scope != BlockerScope.ACCOUNT && job.attemptCount < MAX_UPLOAD_ATTEMPTS)) {
          val retryAt = finishedAt + retryDelayMillis(job.attemptCount, retryJitter(), failure.retryAfterMillis)
          dao.retryClaim(job.id, claimToken, retryAt, failure.code)
          // Try the next file before treating a timeout as an outage. Respect a
          // server rate limit immediately and avoid hammering an offline server.
          if (error is AccountTimeoutException || error is AccountDnsException ||
            error is AccountConnectionRefusedException || error is AccountNetworkException ||
            error is AccountServerException) connectionFailures++
          else connectionFailures = 0
          if (error is DavRateLimitedException || connectionFailures >= 2) {
            val wakeAt = if (error !is DavRateLimitedException && dao.eligibleJobCount(finishedAt) > 0)
              minOf(retryAt, finishedAt + 30_000) else retryAt
            return QueueDrainResult(completed, retryWorker = true, retryAt = wakeAt)
          }
          return@withLock
        }
        when (failure.scope) {
          BlockerScope.ACCOUNT -> dao.blockAccountClaim(
            job.id,
            claimToken,
            job.accountId,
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
        if (shouldNotifyAboutFailure(job, failure)) runCatching { onFailure(job, failure) }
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

// Permanent errors get three more attempts to allow for files still being saved.
internal const val MAX_UPLOAD_ATTEMPTS = 4

internal fun shouldNotifyAboutFailure(job: UploadJobEntity, failure: TransferFailure) =
  failure.scope == BlockerScope.ACCOUNT ||
    (job.attemptCount >= MAX_UPLOAD_ATTEMPTS && failure.code == "quota")

data class TransferFailure(
  val code: String,
  val retryable: Boolean,
  val scope: BlockerScope? = null,
  val retryAfterMillis: Long? = null,
)

enum class BlockerScope { ACCOUNT, JOB }

fun classifyTransferFailure(error: Exception): TransferFailure = when (error) {
  is AccountInvalidCredentialsException ->
    TransferFailure("invalid_credentials", false, BlockerScope.ACCOUNT)
  is AccountCertificateException -> TransferFailure("certificate", false, BlockerScope.ACCOUNT)
  is DavPermissionException -> TransferFailure("remote_permission", false, BlockerScope.JOB)
  is DavNotFoundException -> TransferFailure("remote_missing", false, BlockerScope.JOB)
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

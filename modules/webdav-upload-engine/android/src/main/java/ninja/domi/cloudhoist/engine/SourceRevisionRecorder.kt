package ninja.domi.cloudhoist.engine

import android.content.Context
import java.util.UUID

data class DiscoveryRecordResult(
  val preview: SourcePreview,
  val revisionsAdded: Int,
  val jobsAdded: Int,
)

// Matches the unique revision index within a source.
private data class RevisionKey(val providerId: String, val path: String, val bytes: Long, val modified: Long)

class SourceRevisionRecorder(
  private val dao: EngineDao,
  private val newId: () -> String = { UUID.randomUUID().toString() },
  private val now: () -> Long = System::currentTimeMillis,
  private val onSuperseded: (UploadJobEntity) -> Unit = {},
) {
  companion object {
    fun create(context: Context, dao: EngineDao) = SourceRevisionRecorder(dao, onSuperseded = { job ->
      if (job.state == JobState.BLOCKED) BlockerNotification(context).dismiss(job.id)
      if (job.attemptCount > 0) TransferCleanupWorker.enqueue(context, job.id)
    })
  }

  fun requireAvailable() = EngineOperations.requireAvailable(dao)

  fun source(sourceId: String): SourceEntity? = dao.source(sourceId)

  fun markBlocked(sourceId: String, blocker: SourceAccessBlocker) {
    dao.markSourceBlocked(sourceId, blocker.name.lowercase(), now())
  }

  fun record(
    source: SourceEntity,
    files: List<DiscoveredFile>,
    queueNewRevisions: Boolean,
    permissionAccess: MediaPermissionAccess? = null,
    requireExisting: Boolean = false,
  ): DiscoveryRecordResult {
    val discoveredAt = now()
    // A successful limited listing defines what Android currently allows us
    // to back up. Keep unseen revisions so selecting them again restores work.
    val reconcile = queueNewRevisions && permissionAccess != MediaPermissionAccess.DENIED
    fun writes(current: SourceEntity, added: List<DiscoveredFile>) = added
      .sortedWith(compareBy(DiscoveredFile::modifiedAtEpochSeconds, DiscoveredFile::providerId))
      .map { pendingWrite(current, it, queueNewRevisions, discoveredAt) }

    val counts = if (requireExisting) {
      dao.recordExistingDiscovery(source.id, discoveredAt, reconcile) { current ->
        // The read, presence updates and new jobs share the scan transaction.
        val previous = current.lastScanAt?.let { dao.currentRevisions(current.id, it) }.orEmpty()
          .associateBy { RevisionKey(it.providerId, it.relativePath, it.byteCount, it.modifiedAt) }
        val seen = mutableListOf<String>()
        val added = files.filter { file ->
          val key = RevisionKey(file.providerId, file.path(), file.byteCount, file.modifiedAtEpochSeconds)
          val known = previous[key]
          if (known != null) seen.add(known.id)
          known == null
        }
        // Leave room for the timestamp under Android's 999 bind parameter limit.
        seen.chunked(900).forEach { dao.touchRevisions(it, discoveredAt) }
        writes(current, added)
      } ?: throw EngineSourceNotFoundException(source.id)
    } else {
      dao.recordDiscovery(source.copy(lastScanAt = discoveredAt, blockerCode = null), writes(source, files), reconcile)
    }
    counts.superseded.forEach(onSuperseded)
    return DiscoveryRecordResult(
      preview = files.toSourcePreview(permissionAccess),
      revisionsAdded = counts.revisionsAdded,
      jobsAdded = counts.jobsAdded,
    )
  }

  private fun DiscoveredFile.path() =
    if (relativePathSegments.isEmpty()) fileName else (relativePathSegments + fileName).joinToString("/")

  private fun pendingWrite(
    source: SourceEntity,
    file: DiscoveredFile,
    queue: Boolean,
    discoveredAt: Long,
  ): PendingDiscoveryWrite {
    val relativeFilePath = file.path()
    val revisionId = newId()
    val revision = LocalRevisionEntity(
      id = revisionId,
      sourceId = source.id,
      providerId = file.providerId,
      localUri = file.localUri,
      relativePath = relativeFilePath,
      byteCount = file.byteCount,
      modifiedAt = file.modifiedAtEpochSeconds,
      discoveredAt = discoveredAt,
      mimeType = file.mimeType,
      createdAt = file.createdAtEpochSeconds,
      lastSeenAt = discoveredAt,
    )
    val job = if (queue) {
      UploadJobEntity(
        id = newId(),
        accountId = source.accountId,
        sourceId = source.id,
        revisionId = revisionId,
        remotePathSegments = source.remotePathSegments + file.relativePathSegments,
        remoteFileName = file.fileName,
        state = JobState.QUEUED,
        createdAt = file.modifiedAtEpochSeconds * 1_000,
        startedAt = null,
        completedAt = null,
        retryAt = null,
        attemptCount = 0,
        claimToken = null,
        blockerCode = null,
        lastErrorCode = null,
      )
    } else {
      null
    }
    return PendingDiscoveryWrite(revision, job)
  }
}

package ninja.domi.cloudhoist.engine

import androidx.work.WorkInfo

/** Only report restrictions Android actually supplied; a scheduled time is not a start-time promise. */
data class QueueDrainStatus(
  val state: WorkInfo.State? = null,
  val nextScheduleTimeMillis: Long = Long.MAX_VALUE,
  val stopReason: Int = WorkInfo.STOP_REASON_NOT_STOPPED,
) {
  fun workerMap(now: Long): Map<String, Any?> {
    val reason = when (state) {
      WorkInfo.State.RUNNING -> "Starting uploads"
      WorkInfo.State.BLOCKED -> "Uploads queued"
      WorkInfo.State.ENQUEUED -> when {
        stopReason == WorkInfo.STOP_REASON_BACKGROUND_RESTRICTION -> "Background uploads are restricted"
        nextScheduleTimeMillis != Long.MAX_VALUE && nextScheduleTimeMillis > now -> "Uploads will resume automatically"
        else -> "Uploads queued"
      }
      else -> return mapOf("state" to "stopped", "reason" to "Uploads stopped")
    }
    return mapOf("state" to "waiting", "reason" to reason)
  }
}

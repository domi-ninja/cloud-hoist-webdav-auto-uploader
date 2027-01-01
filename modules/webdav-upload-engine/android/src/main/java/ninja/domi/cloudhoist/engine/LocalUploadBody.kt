package ninja.domi.cloudhoist.engine

import expo.modules.kotlin.exception.CodedException
import java.io.Closeable
import java.io.FileNotFoundException
import java.io.IOException
import java.text.NumberFormat
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody
import okio.BufferedSink

internal enum class LocalFileProblem(val code: String, val message: String, val rescan: Boolean = false) {
  MISSING("local_not_found", "Android couldn't find the file. If you moved it, put it back in the backup folder and retry."),
  ACCESS("local_access", "Android denied access to this file. Give Cloud Hoist access to the file or folder, then retry."),
  OPEN("local_open", "Android couldn't open the file. Check that it opens in Files, then retry."),
  READ("local_read", "Android stopped reading the file. Check that it opens in Files, then retry."),
  SIZE("local_size", "Android reported an invalid file size. Scan again from Backups to refresh it.", true),
  SHORT("local_short", "The file ended sooner than expected. Check that it finished saving, then scan again from Backups.", true),
  GREW("local_grew", "The file grew after the last scan. Wait for it to finish saving, then scan again from Backups.", true),
}

internal class LocalFileException(val problem: LocalFileProblem) : CodedException(problem.message)

internal fun localFailureMessage(code: String, expectedBytes: Long? = null): String? {
  // Older versions used local_invalid for both invalid sizes and short chunk reads.
  val problem = when (code) {
    "local_invalid" -> when {
      expectedBytes == null -> return "The file didn't match its recorded size. Check that it finished saving, then scan again from Backups."
      expectedBytes < 0 -> LocalFileProblem.SIZE
      else -> LocalFileProblem.SHORT
    }
    "local_changed" -> return "The file size changed. Wait for it to finish saving, then scan again from Backups."
    "local_missing" -> return "Cloud Hoist couldn't open the file. Check that it's still in the backup folder and that Cloud Hoist has access."
    else -> LocalFileProblem.entries.find { it.code == code } ?: return null
  }
  if (problem == LocalFileProblem.SHORT && expectedBytes != null && expectedBytes > 0) {
    val count = NumberFormat.getIntegerInstance().format(expectedBytes)
    return "The file ended before Cloud Hoist could read all $count bytes. Check that it finished saving, then scan again from Backups."
  }
  return problem.message
}

/** Catch storage errors only around local operations. Socket writes have their own error handling. */
private inline fun <T> readLocal(problem: LocalFileProblem = LocalFileProblem.READ, read: () -> T): T = try {
  read()
} catch (_: SecurityException) {
  throw LocalFileException(LocalFileProblem.ACCESS)
} catch (_: FileNotFoundException) {
  throw LocalFileException(LocalFileProblem.MISSING)
} catch (_: IOException) {
  throw LocalFileException(problem)
}

/** Direct uploads and individual chunks read the same URI and check its recorded length. */
internal class LocalUploadBody(
  private val source: LocalContentSource,
  private val upload: DavUploadRequest,
  chunk: UploadChunk? = null,
) : RequestBody() {
  private val offset = chunk?.offset ?: 0L
  private val length = chunk?.byteCount ?: upload.byteCount

  override fun contentType() = upload.mimeType?.toMediaTypeOrNull()
  override fun contentLength() = length

  override fun writeTo(sink: BufferedSink) {
    val input = readLocal(LocalFileProblem.OPEN) { source.open(upload.localUri) }
      ?: throw LocalFileException(LocalFileProblem.OPEN)
    Closeable { readLocal { input.close() } }.use {
      var skipped = 0L
      while (skipped < offset) {
        if (upload.isCancelled()) throw TransferCancelledException()
        val step = readLocal { input.skip(offset - skipped) }
        if (step > 0) skipped += step
        else if (readLocal { input.read() } == -1) throw LocalFileException(LocalFileProblem.SHORT)
        else skipped++
      }

      val buffer = ByteArray(64 * 1024)
      var remaining = length
      while (remaining > 0) {
        if (upload.isCancelled()) throw TransferCancelledException()
        val read = readLocal { input.read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt()) }
        if (read == -1) throw LocalFileException(LocalFileProblem.SHORT)
        if (read == 0) throw LocalFileException(LocalFileProblem.READ)
        sink.write(buffer, 0, read)
        remaining -= read
        upload.onProgress(offset + length - remaining)
      }
      if (upload.isCancelled()) throw TransferCancelledException()
      if (offset + length == upload.byteCount && readLocal { input.read() } != -1) {
        throw LocalFileException(LocalFileProblem.GREW)
      }
    }
  }
}

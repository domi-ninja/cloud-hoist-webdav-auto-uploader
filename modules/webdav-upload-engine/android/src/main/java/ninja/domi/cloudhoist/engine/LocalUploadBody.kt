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
  MISSING("local_not_found", "Android couldn't find this file when the upload started.", true),
  ACCESS("local_access", "Android denied Cloud Hoist access to this file."),
  OPEN("local_open", "Android couldn't open this file for upload.", true),
  READ("local_read", "Cloud Hoist opened this file but couldn't finish reading it."),
  SIZE("local_size", "Android reported an invalid file size.", true),
  SHORT("local_short", "Cloud Hoist reached the end of this file before reading its full size.", true),
  GREW("local_grew", "This file contained more data than the scan reported.", true),
}

internal class LocalFileException(val problem: LocalFileProblem) : CodedException(problem.message)

internal fun localFailureMessage(code: String, expectedBytes: Long? = null): String? {
  // Older versions used local_invalid for both invalid sizes and short chunk reads.
  val problem = when (code) {
    "local_invalid" -> when {
      expectedBytes == null -> return "The file size didn't match the last scan."
      expectedBytes < 0 -> LocalFileProblem.SIZE
      else -> LocalFileProblem.SHORT
    }
    "local_changed" -> return "The file size changed after the scan."
    "local_missing" -> return "Cloud Hoist couldn't open this file on the phone."
    else -> LocalFileProblem.entries.find { it.code == code } ?: return null
  }
  if (problem == LocalFileProblem.SHORT && expectedBytes != null && expectedBytes > 0) {
    val count = NumberFormat.getIntegerInstance().format(expectedBytes)
    return "The file ended before Cloud Hoist could read the expected $count bytes."
  }
  return problem.message
}

// Old uploads recorded every open error as local_missing. A later scan can
// establish what the folder contains, but cannot tell us why an open failed.
internal fun SourceEntity.missingFromScanAt(lastSeenAt: Long?): Long? =
  lastScanAt?.takeIf { blockerCode == null && lastSeenAt != null && it > lastSeenAt }

internal fun SourceEntity.fileFailureMessage(code: String, bytes: Long?, lastSeenAt: Long?): String {
  val openFailed = code == "local_missing" || code == "local_open" || code == "local_not_found"
  if (missingFromScanAt(lastSeenAt) != null) {
    val missing = "The last scan of $name didn't find this file."
    return if (openFailed) missing else "${uploadFailureMessage(code, bytes)} $missing"
  }
  if (openFailed) {
    when (blockerCode) {
      "permission_revoked" -> return "Android denied Cloud Hoist access to $name."
      "folder_unavailable" -> return "Android couldn't open the folder $name."
      "unreadable_document" -> return "Cloud Hoist couldn't finish scanning $name."
    }
    if (code == "local_missing" && lastSeenAt != null && lastSeenAt == lastScanAt) {
      return "The last scan found this file, but Cloud Hoist couldn't open it for upload."
    }
  }
  return uploadFailureMessage(code, bytes)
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

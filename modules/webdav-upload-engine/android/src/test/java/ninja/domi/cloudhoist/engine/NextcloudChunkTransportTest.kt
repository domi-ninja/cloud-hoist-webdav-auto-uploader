package ninja.domi.cloudhoist.engine

import java.io.ByteArrayInputStream
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.blackholeSink
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NextcloudChunkTransportTest {
  @Test
  fun sendsV2HeadersAndStagesAssemblyBeforeOverwrite() {
    val captured = mutableListOf<Captured>()
    val transport = transport { request ->
      request.body?.writeTo(blackholeSink().buffer())
      captured += capture(request)
      response(
        request,
        when (request.method) {
          "MKCOL" -> if (request.url.encodedPath.contains("/uploads/")) 201 else 405
          "PUT" -> 201
          "MOVE" -> 204
          else -> error("Unexpected ${request.method}")
        },
        if (request.url.encodedPath.endsWith("/.file")) {
          mapOf("X-OC-MTime" to "accepted")
        } else {
          emptyMap()
        },
      )
    }
    val plan = checkNotNull(chunkPlan(UPLOAD.byteCount, true, null))

    transport.createSession(CREDENTIAL, "upload-id", UPLOAD)
    plan.chunks.forEach { transport.uploadChunk(CREDENTIAL, "upload-id", UPLOAD, it) }
    val result = transport.finalize(CREDENTIAL, "upload-id", UPLOAD)

    assertEquals(listOf("00001", "00002"), captured.filter { it.method == "PUT" }.map {
      it.path.substringAfterLast('/')
    })
    assertTrue(captured.filter { it.method == "PUT" }.all {
      it.totalLength == UPLOAD.byteCount.toString() &&
        it.destination?.endsWith(".cloud-hoist-upload-id") == true
    })
    val moves = captured.filter { it.method == "MOVE" }
    assertTrue(moves.first().path.endsWith("/upload-id/.file"))
    assertTrue(moves.first().destination.orEmpty().endsWith(".cloud-hoist-upload-id"))
    assertTrue(moves.last().destination.orEmpty().endsWith("/large%20file.bin"))
    assertEquals("T", moves.last().overwrite)
    assertTrue(result.modificationTimeAccepted)
    assertEquals("large file.bin", result.remoteFileName)
  }

  @Test
  fun refusesToFinishAChunkedUploadWhenTheFileGrowsOrShrinks() {
    val transport = transport { request ->
      request.body!!.writeTo(blackholeSink().buffer())
      response(request, 201)
    }
    for (difference in listOf(-1L, 1L)) {
      val changed = UPLOAD.copy(byteCount = UPLOAD.byteCount + difference)
      val last = UploadChunk(2, "00002", DEFAULT_CHUNK_BYTES, changed.byteCount - DEFAULT_CHUNK_BYTES)
      val error = org.junit.Assert.assertThrows(LocalFileException::class.java) {
        transport.uploadChunk(CREDENTIAL, "changed", changed, last)
      }
      assertEquals(if (difference > 0) "local_short" else "local_grew", classifyTransferFailure(error).code)
    }
  }

  @Test
  fun keepBothFinalizationRetriesWithANumericSuffix() {
    val finalMoves = mutableListOf<Captured>()
    val transport = transport { request ->
      val captured = capture(request)
      if (request.method == "MOVE" && !request.url.encodedPath.endsWith("/.file")) {
        finalMoves += captured
        response(request, if (finalMoves.size == 1) 412 else 201)
      } else {
        response(request, 201)
      }
    }

    val result = transport.finalize(
      CREDENTIAL,
      "upload-id",
      UPLOAD.copy(collisionPolicy = CollisionPolicy.KEEP_BOTH),
    )

    assertEquals(listOf("F", "F"), finalMoves.map(Captured::overwrite))
    assertTrue(finalMoves.last().destination.orEmpty().endsWith("/large%20file.001.bin"))
    assertEquals("large file.001.bin", result.remoteFileName)
  }

  @Test
  fun listsOnlyNumericV2ChunkNamesAndTreatsNotFoundAsExpiry() {
    val xml = """
      <d:multistatus xmlns:d="DAV:">
        <d:response><d:href>/remote.php/dav/uploads/user/id/</d:href></d:response>
        <d:response><d:href>/remote.php/dav/uploads/user/id/00002</d:href></d:response>
        <d:response><d:href>/remote.php/dav/uploads/user/id/notes</d:href></d:response>
      </d:multistatus>
    """.trimIndent()
    var missing = false
    val transport = transport { request ->
      if (missing) response(request, 404) else response(request, 207, body = xml)
    }

    assertEquals(setOf("00002"), transport.listChunks(CREDENTIAL, "id", UPLOAD))
    missing = true
    assertNull(transport.listChunks(CREDENTIAL, "id", UPLOAD))
  }

  @Test
  fun omitsUnknownOrInvalidTimestampsDuringAssembly() {
    val captured = mutableListOf<Captured>()
    val transport = transport { request ->
      captured += capture(request)
      response(request, 204)
    }

    transport.finalize(
      CREDENTIAL,
      "upload-id",
      UPLOAD.copy(modifiedAtEpochSeconds = 0, createdAtEpochSeconds = -1),
    )

    val assembly = captured.first()
    assertNull(assembly.modifiedAt)
    assertNull(assembly.createdAt)
  }

  @Test
  fun abortRemovesBothTheSessionAndAnAssembledStagingFile() {
    val deleted = mutableListOf<String>()
    val transport = transport { request ->
      deleted += request.url.encodedPath
      response(request, 204)
    }

    transport.abort(CREDENTIAL, "id", UPLOAD)

    assertTrue(deleted.first().endsWith("/uploads/user/id/"))
    assertTrue(deleted.last().endsWith("/.large%20file.bin.cloud-hoist-id"))
  }

  @Test
  fun abortStillRemovesTheStagingFileWhenSessionDeletionFails() {
    val deleted = mutableListOf<String>()
    val transport = transport { request ->
      deleted += request.url.encodedPath
      response(request, if (deleted.size == 1) 500 else 204)
    }

    val failure = runCatching { transport.abort(CREDENTIAL, "id", UPLOAD) }.exceptionOrNull()

    assertTrue(failure is AccountServerException)
    assertEquals(2, deleted.size)
    assertTrue(deleted.last().endsWith(".cloud-hoist-id"))
  }

  private fun transport(respond: (Request) -> Response) = NextcloudChunkTransport(
    contentSource = LocalContentSource { ByteArrayInputStream(ByteArray(UPLOAD.byteCount.toInt())) },
    httpClient = OkHttpClient.Builder().addInterceptor { chain -> respond(chain.request()) }.build(),
  )

  private fun capture(request: Request) = Captured(
    method = request.method,
    path = request.url.encodedPath,
    destination = request.header("Destination"),
    totalLength = request.header("OC-Total-Length"),
    overwrite = request.header("Overwrite"),
    modifiedAt = request.header("X-OC-Mtime"),
    createdAt = request.header("X-OC-CTime"),
  )

  private fun response(
    request: Request,
    code: Int,
    headers: Map<String, String> = emptyMap(),
    body: String = "",
  ) = Response.Builder()
    .request(request)
    .protocol(Protocol.HTTP_1_1)
    .code(code)
    .message("fixture")
    .apply { headers.forEach(::header) }
    .body(body.toResponseBody("application/xml".toMediaType()))
    .build()

  private data class Captured(
    val method: String,
    val path: String,
    val destination: String?,
    val totalLength: String?,
    val overwrite: String?,
    val modifiedAt: String?,
    val createdAt: String?,
  )

  private companion object {
    val CREDENTIAL = StoredAccountCredential(
      StoredAccount(
        id = "account",
        serverUrl = "https://cloud.example.test/nextcloud",
        loginName = "user",
        davUserId = "user",
        displayName = "User",
        checkedAt = "2026-09-04T12:00:00Z",
        capabilities = AccountCapabilities("34", true, null),
      ),
      "secret",
    )
    val UPLOAD = DavUploadRequest(
      localUri = "content://fixture/large",
      remotePathSegments = listOf("Auto Upload"),
      fileName = "large file.bin",
      byteCount = CHUNK_THRESHOLD_BYTES,
      mimeType = "application/octet-stream",
      modifiedAtEpochSeconds = 100,
      createdAtEpochSeconds = 50,
    )
  }
}

package com.bestiapop.android.service

import com.bestiapop.android.data.model.TrackIdentity
import com.bestiapop.android.data.model.WifiTransferItem
import com.bestiapop.android.data.model.WifiTransferState
import com.bestiapop.android.testutil.MediumTest
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSink
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.experimental.categories.Category
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.ServerSocket
import java.net.Socket
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@Category(MediumTest::class)
class WebServerServiceIntegrationTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val client =
        OkHttpClient
            .Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .writeTimeout(5, TimeUnit.SECONDS)
            .build()

    @Test
    fun getLocalIpAddress_filtersVirtualAndCellularInterfaces() {
        val ip = WebServerService.getLocalIpAddress(null)
        if (ip != null) {
            assertFalse(ip.startsWith("127."))
            assertTrue(ip.matches(Regex("""\d{1,3}\.\d{1,3}\.\d{1,3}\.\d{1,3}""")))
        }
    }

    @Test
    fun existingFiles_returnsSanitizedUnionWithoutCaseDuplicates() {
        withServer(
            libraryNames = listOf("Música Ácida.mp3", "same.mp3"),
            managedNames = listOf("M_sica__cida.mp3", "SAME.MP3", "Otro Tema.flac"),
        ) { harness ->
            val request =
                harness
                    .authenticatedRequest("/existing-files")
                    .build()

            client.newCall(request).execute().use { response ->
                assertEquals(200, response.code)
                val json = JSONArray(response.body!!.string())
                assertEquals(
                    listOf("m_sica__cida.mp3", "música ácida.mp3", "música_ácida.mp3", "otro tema.flac", "otro_tema.flac", "same.mp3"),
                    (0 until json.length()).map(json::getString),
                )
            }
        }
    }

    @Test
    fun unauthenticatedOrCrossOriginRequests_areRejected() {
        withServer(advertisedHost = "127.0.0.1") { harness ->
            val unauthExisting =
                Request
                    .Builder()
                    .url(harness.url("/existing-files"))
                    .build()
            client.newCall(unauthExisting).execute().use { assertEquals(401, it.code) }

            val unauthUpload =
                Request
                    .Builder()
                    .url(harness.url("/upload-file?name=x.mp3"))
                    .post("x".toRequestBody(AUDIO_TYPE))
                    .build()
            client.newCall(unauthUpload).execute().use { assertEquals(401, it.code) }

            val wrongOrigin =
                harness
                    .authenticatedRequest("/upload-file?name=x.mp3")
                    .header("Origin", "https://evil.example")
                    .post("x".toRequestBody(AUDIO_TYPE))
                    .build()
            client.newCall(wrongOrigin).execute().use { assertEquals(403, it.code) }

            val wrongContentType =
                harness
                    .authenticatedRequest("/upload-file?name=x.mp3")
                    .post("x".toRequestBody("text/plain".toMediaType()))
                    .build()
            client.newCall(wrongContentType).execute().use { assertEquals(415, it.code) }

            val wrongHostGet =
                Request
                    .Builder()
                    .url(harness.url("/"))
                    .header("Host", "evil.example:${harness.port}")
                    .build()
            client.newCall(wrongHostGet).execute().use { assertEquals(403, it.code) }
        }
    }

    @Test
    fun pinAuth_rejectsWrongPinLocksOutAfterFailuresAndIssuesSessionOnCorrectPin() {
        withServer(accessPin = "654321") { harness ->
            val jsonType = "application/json".toMediaType()
            repeat(4) {
                val bad =
                    Request
                        .Builder()
                        .url(harness.url("/auth"))
                        .post("""{"pin":"000000"}""".toRequestBody(jsonType))
                        .build()
                client.newCall(bad).execute().use { assertEquals(401, it.code) }
            }
            val fifthBad =
                Request
                    .Builder()
                    .url(harness.url("/auth"))
                    .post("""{"pin":"000000"}""".toRequestBody(jsonType))
                    .build()
            client.newCall(fifthBad).execute().use { assertEquals(429, it.code) }
        }

        withServer(accessPin = "654321") { harness ->
            val jsonType = "application/json".toMediaType()
            val good =
                Request
                    .Builder()
                    .url(harness.url("/auth"))
                    .post("""{"pin":"654321"}""".toRequestBody(jsonType))
                    .build()
            client.newCall(good).execute().use { response ->
                assertEquals(200, response.code)
                val setCookie = response.header("Set-Cookie").orEmpty()
                assertTrue(setCookie.contains("bp_wifi_session="))
                assertTrue(setCookie.contains("HttpOnly"))
                assertTrue(setCookie.contains("SameSite=Strict"))
                val json = org.json.JSONObject(response.body!!.string())
                assertEquals("ok", json.getString("status"))
                assertTrue(json.getString("csrfToken").isNotBlank())
            }
        }
    }

    @Test
    fun accentedPathUpload_usesSafeBasenamePersistsAndCompletesTransfer() {
        val persistedPath = AtomicReference<String>()
        val persistedName = AtomicReference<String>()
        withServer(
            persistUpload = { path, safeName ->
                persistedPath.set(path)
                persistedName.set(safeName)
                WifiPersistedUpload(
                    identity =
                        TrackIdentity(
                            title = "Música Ácida",
                            artist = "Artista",
                            artworkUri = "file:///cover.jpg",
                        ),
                    songId = 42L,
                )
            },
        ) { harness ->
            val bodyBytes = "fake-audio-content".toByteArray()
            val request =
                harness
                    .authenticatedRequest("/upload-file") {
                        addQueryParameter("name", "../../Música Ácida.mp3")
                    }.post(bodyBytes.toRequestBody(AUDIO_TYPE))
                    .build()

            client.newCall(request).execute().use { response ->
                assertEquals(200, response.code)
                assertTrue(response.body!!.string().contains("Música Ácida.mp3"))
            }

            assertEquals("Música Ácida.mp3", persistedName.get())
            val published = File(persistedPath.get())
            assertEquals("Música Ácida.mp3", published.name)
            assertEquals(bodyBytes.toList(), published.readBytes().toList())
            assertEquals(
                listOf(
                    WifiTransferState.UPLOADING,
                    WifiTransferState.PROCESSING,
                    WifiTransferState.DONE,
                ),
                harness.distinctTransferStates(),
            )
            val completed = harness.transfers.last()
            assertEquals(42L, completed.songId)
            assertEquals("Música Ácida", completed.title)
            assertEquals("Artista", completed.artist)
            assertEquals(100, completed.progressPercent)
        }
    }

    @Test
    fun uploadRejectsExternalHostAndWrongPortBeforeWriting() {
        withServer(advertisedHost = "192.168.1.20") { harness ->
            assertEquals(
                403,
                postOneByte(harness, host = "evil.example:${harness.port}"),
            )
            assertEquals(
                403,
                postOneByte(harness, host = "localhost:${harness.port + 1}"),
            )
            assertEquals(
                200,
                postOneByte(harness, host = "192.168.1.20:${harness.port}"),
            )

            assertEquals(1, harness.storage.prepareCalls.get())
            assertEquals(WifiTransferState.DONE, harness.transfers.last().state)
        }
    }

    @Test
    fun declaredLengthOverLimit_returns413BeforePreparingStorage() {
        val testLimit = 64L * 1024
        withServer(maxUploadBytes = testLimit) { harness ->
            val statusLine =
                rawRequestStatus(
                    port = harness.port,
                    request =
                        buildString {
                            append("POST /upload-file?name=too-large.mp3 HTTP/1.1\r\n")
                            append("Host: localhost:${harness.port}\r\n")
                            append("Cookie: bp_wifi_session=${harness.sessionToken}\r\n")
                            append("X-BestiaPop-Token: ${harness.csrfToken}\r\n")
                            append("Content-Type: application/octet-stream\r\n")
                            append("Content-Length: ${testLimit + 1}\r\n")
                            append("Connection: close\r\n\r\n")
                        },
                )

            assertTrue(statusLine.contains("413"))
            assertEquals(0, harness.storage.prepareCalls.get())
            assertTrue(harness.transfers.isEmpty())
        }
    }

    @Test
    fun unknownLengthStreamOverLimit_returns413AndDeletesPartial() {
        val testLimit = 64L * 1024
        val persistCalls = AtomicInteger()
        withServer(
            maxUploadBytes = testLimit,
            persistUpload = { _, _ ->
                persistCalls.incrementAndGet()
                error("must not persist an oversized upload")
            },
        ) { harness ->
            val request =
                harness
                    .authenticatedRequest("/upload-file?name=stream.mp3")
                    .post(SyntheticUnknownLengthBody(testLimit + 1))
                    .build()

            client.newCall(request).execute().use { response ->
                assertEquals(413, response.code)
                assertTrue(response.body!!.string().contains("Archivo demasiado grande"))
            }

            assertEquals(0, persistCalls.get())
            assertTrue(
                harness.storage.root
                    .listFiles()
                    .orEmpty()
                    .isEmpty(),
            )
            assertEquals(
                listOf(WifiTransferState.UPLOADING, WifiTransferState.ERROR),
                harness.distinctTransferStates(),
            )
            assertEquals("Archivo demasiado grande", harness.transfers.last().errorMessage)
        }
    }

    @Test
    fun persistenceFailure_returns500MarksErrorAndDeletesPublishedFile() {
        withServer(
            persistUpload = { _, _ -> throw IllegalStateException("Room insert failed") },
        ) { harness ->
            val request =
                harness
                    .authenticatedRequest("/upload-file?name=broken.mp3")
                    .post("audio".toRequestBody(AUDIO_TYPE))
                    .build()

            client.newCall(request).execute().use { response ->
                assertEquals(500, response.code)
                assertTrue(response.body!!.string().contains("No se pudo guardar el archivo"))
            }

            assertTrue(
                harness.storage.root
                    .listFiles()
                    .orEmpty()
                    .isEmpty(),
            )
            assertEquals(
                listOf(
                    WifiTransferState.UPLOADING,
                    WifiTransferState.PROCESSING,
                    WifiTransferState.ERROR,
                ),
                harness.distinctTransferStates(),
            )
            assertEquals("Room insert failed", harness.transfers.last().errorMessage)
            assertEquals("save_upload", harness.failures.single().phase)
        }
    }

    @Test
    fun invalidAudioStaging_returns400BeforePublishAndPreservesExistingFile() {
        var existingPublished: File? = null
        withServer(
            validateStaging = { staging, _ ->
                if (!staging.readText().startsWith("VALID")) {
                    throw WifiInvalidAudioException()
                }
            },
        ) { harness ->
            existingPublished = File(harness.storage.root, "existing.mp3").apply { writeText("original-audio") }
            val request =
                harness
                    .authenticatedRequest("/upload-file?name=existing.mp3")
                    .post("corrupt-payload".toRequestBody(AUDIO_TYPE))
                    .build()

            client.newCall(request).execute().use { response ->
                assertEquals(400, response.code)
            }

            assertEquals("original-audio", existingPublished?.readText())
            assertFalse(File(harness.storage.root, "staging-existing.mp3").exists())
            assertEquals(WifiTransferState.ERROR, harness.transfers.last().state)
        }
    }

    @Test
    fun concurrentSameBasenameUploads_serializeWithoutCorruptingPublishedFile() {
        withServer { harness ->
            val payloadA = ByteArray(16 * 1024) { 'A'.code.toByte() }
            val payloadB = ByteArray(16 * 1024) { 'B'.code.toByte() }
            val codes = Collections.synchronizedList(mutableListOf<Int>())

            val t1 =
                Thread {
                    val req =
                        harness
                            .authenticatedRequest("/upload-file?name=dup.mp3")
                            .post(payloadA.toRequestBody(AUDIO_TYPE))
                            .build()
                    client.newCall(req).execute().use { codes.add(it.code) }
                }
            val t2 =
                Thread {
                    val req =
                        harness
                            .authenticatedRequest("/upload-file?name=dup.mp3")
                            .post(payloadB.toRequestBody(AUDIO_TYPE))
                            .build()
                    client.newCall(req).execute().use { codes.add(it.code) }
                }
            t1.start()
            t2.start()
            t1.join(5_000)
            t2.join(5_000)

            assertEquals(listOf(200, 200), codes.sorted())
            val finalBytes = File(harness.storage.root, "dup.mp3").readBytes()
            assertTrue(finalBytes.contentEquals(payloadA) || finalBytes.contentEquals(payloadB))
        }
    }

    private fun postOneByte(
        harness: ServerHarness,
        host: String,
    ): Int {
        val request =
            harness
                .authenticatedRequest("/upload-file?name=host-check.mp3")
                .header("Host", host)
                .post(byteArrayOf(1).toRequestBody(AUDIO_TYPE))
                .build()
        return client.newCall(request).execute().use { it.code }
    }

    private fun withServer(
        libraryNames: Collection<String> = emptyList(),
        managedNames: Collection<String> = emptyList(),
        advertisedHost: String = "127.0.0.1",
        maxUploadBytes: Long = 256L * 1024,
        accessPin: String = "123456",
        validateStaging: suspend (File, String) -> Unit = { _, _ -> },
        persistUpload: suspend (String, String) -> WifiPersistedUpload = { _, safeName ->
            WifiPersistedUpload(
                identity =
                    TrackIdentity(
                        title = safeName.substringBeforeLast("."),
                        artist = "Unknown Artist",
                    ),
                songId = 1L,
            )
        },
        block: (ServerHarness) -> Unit,
    ) {
        val port = ServerSocket(0).use { it.localPort }
        val storage = TestUploadStorage(temporaryFolder.newFolder())
        val transfers = Collections.synchronizedList(mutableListOf<WifiTransferItem>())
        val failures = CopyOnWriteArrayList<ReportedFailure>()
        val sessionToken = "test-session-token"
        val csrfToken = "test-csrf-token"
        val boundary =
            WifiSyncHttpBoundary(
                port = port,
                advertisedHost = { advertisedHost },
                dashboardHtml = { _, _ -> "<html>WiFi test</html>" },
                listLibraryNames = { libraryNames },
                listManagedNames = { managedNames },
                prepareWrite = storage::prepare,
                persistUpload = persistUpload,
                validateStaging = validateStaging,
                onTransfer = transfers::add,
                onFailure = { error, phase, transferId ->
                    failures += ReportedFailure(error, phase, transferId)
                },
                maxUploadBytes = maxUploadBytes,
                accessPin = accessPin,
                sessionToken = sessionToken,
                csrfToken = csrfToken,
                newTransferId = { "transfer-test" },
                nowMillis = { 123L },
            )
        val server =
            embeddedServer(CIO, host = "127.0.0.1", port = port) {
                boundary.install(this)
            }.start(wait = false)
        val harness = ServerHarness(port, storage, transfers, failures, sessionToken, csrfToken)
        try {
            block(harness)
        } finally {
            server.stop(100, 1_000)
        }
    }

    private fun rawRequestStatus(
        port: Int,
        request: String,
    ): String =
        Socket("127.0.0.1", port).use { socket ->
            socket.soTimeout = 5_000
            socket.getOutputStream().write(request.toByteArray(Charsets.US_ASCII))
            socket.getOutputStream().flush()
            socket.getInputStream().bufferedReader(Charsets.US_ASCII).readLine()
        }

    private class SyntheticUnknownLengthBody(
        private val byteCount: Long,
    ) : RequestBody() {
        override fun contentType() = AUDIO_TYPE

        override fun contentLength(): Long = -1L

        override fun writeTo(sink: BufferedSink) {
            val chunk = ByteArray(8 * 1024) { 7 }
            var remaining = byteCount
            while (remaining > 0L) {
                val count = minOf(chunk.size.toLong(), remaining).toInt()
                sink.write(chunk, 0, count)
                remaining -= count
            }
        }
    }

    private class TestUploadStorage(
        val root: File,
    ) {
        val prepareCalls = AtomicInteger()

        fun prepare(safeName: String): WifiPendingUpload {
            prepareCalls.incrementAndGet()
            val staging = File(root, "staging-$safeName")
            val published = File(root, safeName)
            return WifiPendingUpload(
                stagingFile = staging,
                publish = {
                    staging.copyTo(published, overwrite = true)
                    assertTrue(staging.delete())
                    published.absolutePath
                },
                deletePartial = { publishedPath ->
                    staging.delete()
                    publishedPath?.let { File(it).delete() }
                },
            )
        }
    }

    private data class ReportedFailure(
        val error: Throwable,
        val phase: String,
        val transferId: String,
    )

    private data class ServerHarness(
        val port: Int,
        val storage: TestUploadStorage,
        val transfers: List<WifiTransferItem>,
        val failures: List<ReportedFailure>,
        val sessionToken: String,
        val csrfToken: String,
    ) {
        fun url(path: String): HttpUrl = "http://127.0.0.1:$port$path".toHttpUrl()

        fun authenticatedRequest(
            path: String,
            configureUrl: HttpUrl.Builder.() -> Unit = {},
        ): Request.Builder {
            val builtUrl = url(path).newBuilder().apply(configureUrl).build()
            return Request
                .Builder()
                .url(builtUrl)
                .header("Cookie", "bp_wifi_session=$sessionToken")
                .header("X-BestiaPop-Token", csrfToken)
        }

        fun distinctTransferStates(): List<WifiTransferState> = transfers.map(WifiTransferItem::state).distinct()
    }

    private companion object {
        val AUDIO_TYPE = "application/octet-stream".toMediaType()
    }
}

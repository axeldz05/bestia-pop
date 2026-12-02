package com.bestiapop.android.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaMetadataRetriever
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.bestiapop.android.BestiaPopApplication
import com.bestiapop.android.data.model.TrackIdentity
import com.bestiapop.android.data.model.WifiTransferItem
import com.bestiapop.android.data.model.WifiTransferState
import com.bestiapop.android.data.util.AudioFileMetadata
import com.bestiapop.android.data.util.AudioTagReader
import com.bestiapop.android.data.util.CrashReporter
import com.bestiapop.android.data.util.MusicFileStore
import com.bestiapop.android.data.util.PlaybackDiagnostics
import com.bestiapop.android.data.util.SongPathNormalizer
import com.bestiapop.android.data.util.UploadNameSanitizer
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.call
import io.ktor.server.cio.CIO
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Collections
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal const val WIFI_SYNC_MAX_UPLOAD_BYTES = 512L * 1024 * 1024
private const val WIFI_SYNC_WAKELOCK_TIMEOUT_MS = 15 * 60 * 1000L
private const val MAX_AUTH_BODY_BYTES = 1024
private const val MAX_AUTH_FAILURES = 5
private const val AUTH_LOCKOUT_MS = 60_000L
private const val MAX_NAME_LOCKS = 256
private const val MAX_TRANSFER_HISTORY = 200
private const val SESSION_COOKIE_NAME = "bp_wifi_session"
private const val CSRF_HEADER_NAME = "X-BestiaPop-Token"
private const val UPLOAD_TOO_LARGE_MESSAGE = "Archivo demasiado grande"
private const val INVALID_AUDIO_MESSAGE = "Archivo de audio inválido o corrupto"

private fun generateSixDigitPin(): String {
    val value = SecureRandom().nextInt(1_000_000)
    return String.format(Locale.US, "%06d", value)
}

private fun generateRandomToken(): String {
    val bytes = ByteArray(16)
    SecureRandom().nextBytes(bytes)
    return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
}

private fun constantTimeEquals(
    a: String?,
    b: String,
): Boolean {
    if (a == null) return false
    return MessageDigest.isEqual(
        a.toByteArray(StandardCharsets.UTF_8),
        b.toByteArray(StandardCharsets.UTF_8),
    )
}

internal data class WifiPendingUpload(
    val stagingFile: File,
    val publish: () -> String,
    val deletePartial: (publishedPath: String?) -> Unit,
)

internal data class WifiPersistedUpload(
    val identity: TrackIdentity,
    val songId: Long,
)

/**
 * Small testable boundary around the WiFi HTTP contract. Android storage and Room stay behind
 * callbacks so production and localhost tests execute the exact same routes and stream limiter.
 */
internal class WifiSyncHttpBoundary(
    private val port: Int,
    private val advertisedHost: () -> String?,
    private val dashboardHtml: (authenticated: Boolean, csrfToken: String) -> String,
    private val listLibraryNames: suspend () -> Collection<String>,
    private val listManagedNames: () -> Collection<String>,
    private val prepareWrite: (safeName: String) -> WifiPendingUpload,
    private val persistUpload: suspend (publishedPath: String, safeName: String) -> WifiPersistedUpload,
    private val onTransfer: (WifiTransferItem) -> Unit,
    private val onFailure: (error: Throwable, phase: String, transferId: String) -> Unit,
    private val validateStaging: suspend (stagingFile: File, safeName: String) -> Unit = { _, _ -> },
    private val maxUploadBytes: Long = WIFI_SYNC_MAX_UPLOAD_BYTES,
    private val accessPin: String = generateSixDigitPin(),
    private val sessionToken: String = generateRandomToken(),
    private val csrfToken: String = generateRandomToken(),
    private val newTransferId: () -> String = { UUID.randomUUID().toString() },
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private val nameLocks = ConcurrentHashMap<String, Mutex>()
    private val authLock = Any()
    private var failedAuthAttempts = 0
    private var authLockedUntilMs = 0L

    private fun lockFor(safeName: String): Mutex {
        if (nameLocks.size > MAX_NAME_LOCKS) {
            val iterator = nameLocks.entries.iterator()
            while (iterator.hasNext() && nameLocks.size > MAX_NAME_LOCKS) {
                val entry = iterator.next()
                if (!entry.value.isLocked) {
                    iterator.remove()
                }
            }
        }
        return nameLocks.computeIfAbsent(safeName.lowercase(Locale.ROOT)) { Mutex() }
    }

    init {
        require(port in 1..65535) { "Invalid WiFi Sync port: $port" }
        require(maxUploadBytes > 0L) { "Upload limit must be positive" }
    }

    fun install(application: Application) {
        application.routing {
            get("/") {
                call.response.header("Cache-Control", "no-cache, no-store, must-revalidate")
                call.response.header("Pragma", "no-cache")
                call.response.header("Expires", "0")
                if (!isAllowedHost(call.request.headers["Host"])) {
                    call.respondJsonError(HttpStatusCode.Forbidden, "Origen no permitido")
                    return@get
                }
                val authenticated = hasValidSession(call)
                call.respondText(
                    dashboardHtml(authenticated, if (authenticated) csrfToken else ""),
                    ContentType.Text.Html,
                )
            }

            post("/auth") {
                call.response.header("Cache-Control", "no-cache, no-store, must-revalidate")
                if (!isAllowedHost(call.request.headers["Host"]) ||
                    !isSameOriginIfPresent(call.request.headers["Origin"], call.request.headers["Referer"])
                ) {
                    call.respondJsonError(HttpStatusCode.Forbidden, "Origen no permitido")
                    return@post
                }
                val now = nowMillis()
                val rateLimited = synchronized(authLock) { now < authLockedUntilMs }
                if (rateLimited) {
                    call.respondJsonError(
                        HttpStatusCode.TooManyRequests,
                        "Demasiados intentos. Esperá un minuto.",
                    )
                    return@post
                }
                val bodyBytes = readLimitedBody(call.receiveChannel(), MAX_AUTH_BODY_BYTES)
                if (bodyBytes == null) {
                    call.respondJsonError(HttpStatusCode.PayloadTooLarge, "Solicitud inválida")
                    return@post
                }
                val submittedPin =
                    runCatching {
                        JSONObject(String(bodyBytes, StandardCharsets.UTF_8)).optString("pin").trim()
                    }.getOrNull()
                if (!constantTimeEquals(submittedPin, accessPin)) {
                    val locked =
                        synchronized(authLock) {
                            failedAuthAttempts++
                            if (failedAuthAttempts >= MAX_AUTH_FAILURES) {
                                authLockedUntilMs = nowMillis() + AUTH_LOCKOUT_MS
                                true
                            } else {
                                false
                            }
                        }
                    if (locked) {
                        call.respondJsonError(
                            HttpStatusCode.TooManyRequests,
                            "Demasiados intentos. Esperá un minuto.",
                        )
                    } else {
                        call.respondJsonError(HttpStatusCode.Unauthorized, "PIN incorrecto")
                    }
                    return@post
                }
                synchronized(authLock) {
                    failedAuthAttempts = 0
                    authLockedUntilMs = 0L
                }
                call.response.header(
                    HttpHeaders.SetCookie,
                    "$SESSION_COOKIE_NAME=$sessionToken; Path=/; HttpOnly; SameSite=Strict",
                )
                call.respondText(
                    """{"status":"ok","csrfToken":${jsonString(csrfToken)}}""",
                    ContentType.Application.Json,
                )
            }

            get("/existing-files") {
                call.response.header("Cache-Control", "no-cache, no-store, must-revalidate")
                if (!isAllowedHost(call.request.headers["Host"])) {
                    call.respondJsonError(HttpStatusCode.Forbidden, "Origen no permitido")
                    return@get
                }
                if (!hasValidSession(call) || !hasValidCsrf(call)) {
                    call.respondJsonError(HttpStatusCode.Unauthorized, "Sesión requerida")
                    return@get
                }
                val existing =
                    (listManagedNames() + listLibraryNames())
                        .asSequence()
                        .flatMap { UploadNameSanitizer.matchingBasenames(it) }
                        .filter(String::isNotBlank)
                        .map { it.lowercase(Locale.ROOT) }
                        .distinct()
                        .sorted()
                        .toList()
                call.respondText(
                    existing.joinToString(prefix = "[", postfix = "]") { jsonString(it) },
                    ContentType.Application.Json,
                )
            }

            post("/upload-file") {
                call.response.header("Connection", "close")
                call.response.header("Cache-Control", "no-cache, no-store, must-revalidate")

                if (!isAllowedHost(call.request.headers["Host"]) ||
                    !isSameOriginIfPresent(call.request.headers["Origin"], call.request.headers["Referer"])
                ) {
                    call.respondJsonError(HttpStatusCode.Forbidden, "Origen no permitido")
                    return@post
                }
                if (!hasValidSession(call) || !hasValidCsrf(call)) {
                    call.respondJsonError(HttpStatusCode.Unauthorized, "Sesión requerida")
                    return@post
                }
                if (!isAllowedUploadContentType(call.request.headers["Content-Type"])) {
                    call.respondJsonError(HttpStatusCode.UnsupportedMediaType, "Tipo de contenido no permitido")
                    return@post
                }

                val declaredLength = call.request.headers["Content-Length"]?.toLongOrNull()
                if (declaredLength != null && declaredLength > maxUploadBytes) {
                    call.respondJsonError(HttpStatusCode.PayloadTooLarge, UPLOAD_TOO_LARGE_MESSAGE)
                    return@post
                }

                val rawName =
                    call.request.queryParameters["name"]
                        ?: "audio_${nowMillis()}.mp3"
                val safeName =
                    UploadNameSanitizer
                        .sanitize(rawName)
                        .ifBlank { "audio_${nowMillis()}.mp3" }
                val transferId = newTransferId()
                var transfer =
                    WifiTransferItem(
                        id = transferId,
                        fileName = safeName,
                        title = safeName.substringBeforeLast("."),
                        artist = "Recibiendo…",
                        state = WifiTransferState.UPLOADING,
                        progressPercent = 0,
                    )

                fun emit(next: WifiTransferItem) {
                    transfer = next
                    onTransfer(next)
                }

                emit(transfer)
                lockFor(safeName).withLock {
                    var pendingUpload: WifiPendingUpload? = null
                    var publishedPath: String? = null
                    var committed = false
                    var phase = "transfer"
                    try {
                        pendingUpload = prepareWrite(safeName)
                        var bytesWritten = 0L
                        val channel = call.receiveChannel()
                        pendingUpload.stagingFile.outputStream().buffered(64 * 1024).use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val read = channel.readAvailable(buffer, 0, buffer.size)
                                if (read < 0) break
                                if (read == 0) continue
                                if (bytesWritten > maxUploadBytes - read) {
                                    throw WifiUploadTooLargeException()
                                }
                                output.write(buffer, 0, read)
                                bytesWritten += read
                                if (declaredLength != null && declaredLength > 0L) {
                                    val percent =
                                        ((bytesWritten * 100) / declaredLength)
                                            .toInt()
                                            .coerceIn(0, 99)
                                    if (percent != transfer.progressPercent) {
                                        emit(
                                            transfer.copy(
                                                state = WifiTransferState.UPLOADING,
                                                progressPercent = percent,
                                            ),
                                        )
                                    }
                                }
                            }
                            output.flush()
                        }

                        emit(
                            transfer.copy(
                                state = WifiTransferState.PROCESSING,
                                progressPercent = 100,
                                artist = "Procesando…",
                            ),
                        )

                        phase = "validate_audio"
                        validateStaging(pendingUpload.stagingFile, safeName)

                        phase = "save_upload"
                        publishedPath = pendingUpload.publish()
                        val persisted = persistUpload(publishedPath, safeName)
                        emit(
                            transfer.copy(
                                title = persisted.identity.title,
                                artist = persisted.identity.artist,
                                state = WifiTransferState.DONE,
                                progressPercent = 100,
                                songId = persisted.songId,
                                artworkUri = persisted.identity.artworkUri,
                                errorMessage = null,
                            ),
                        )
                        committed = true
                        call.respondText(
                            """{"status":"ok","filename":${jsonString(safeName)}}""",
                            ContentType.Application.Json,
                        )
                    } catch (_: WifiUploadTooLargeException) {
                        pendingUpload?.deletePartialSafely(publishedPath)
                        emit(
                            transfer.copy(
                                state = WifiTransferState.ERROR,
                                errorMessage = UPLOAD_TOO_LARGE_MESSAGE,
                            ),
                        )
                        call.respondJsonError(HttpStatusCode.PayloadTooLarge, UPLOAD_TOO_LARGE_MESSAGE)
                    } catch (error: WifiInvalidAudioException) {
                        pendingUpload?.deletePartialSafely(publishedPath)
                        runCatching { onFailure(error, phase, transferId) }
                        val message = error.message ?: INVALID_AUDIO_MESSAGE
                        emit(
                            transfer.copy(
                                state = WifiTransferState.ERROR,
                                errorMessage = message,
                            ),
                        )
                        call.respondJsonError(HttpStatusCode.BadRequest, message)
                    } catch (error: CancellationException) {
                        if (!committed) pendingUpload?.deletePartialSafely(publishedPath)
                        throw error
                    } catch (error: Exception) {
                        // A client can disconnect after the file and Room row are already durable.
                        // Transporting the final JSON response must not roll that commit back.
                        if (committed) throw error
                        pendingUpload?.deletePartialSafely(publishedPath)
                        runCatching { onFailure(error, phase, transferId) }
                        val message =
                            if (phase == "save_upload") {
                                "No se pudo guardar el archivo"
                            } else {
                                "Error de transferencia"
                            }
                        emit(
                            transfer.copy(
                                state = WifiTransferState.ERROR,
                                errorMessage = error.localizedMessage ?: message,
                            ),
                        )
                        call.respondJsonError(HttpStatusCode.InternalServerError, message)
                    }
                }
            }
        }
    }

    private fun hasValidSession(call: io.ktor.server.application.ApplicationCall): Boolean {
        val cookieToken = call.request.cookies[SESSION_COOKIE_NAME]
        return constantTimeEquals(cookieToken, sessionToken)
    }

    private fun hasValidCsrf(call: io.ktor.server.application.ApplicationCall): Boolean {
        val headerToken = call.request.headers[CSRF_HEADER_NAME]
        return constantTimeEquals(headerToken, csrfToken)
    }

    internal fun isSameOriginIfPresent(
        originHeader: String?,
        refererHeader: String?,
    ): Boolean {
        val candidate = originHeader?.trim()?.takeIf { it.isNotEmpty() } ?: refererHeader?.trim()?.takeIf { it.isNotEmpty() }
        if (candidate == null) return true
        val uri = runCatching { URI(candidate) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
        if (scheme != "http" && scheme != "https") return false
        val host = uri.host ?: return false
        val effectivePort =
            if (uri.port > 0) {
                uri.port
            } else if (scheme == "https") {
                443
            } else {
                80
            }
        return isAllowedHost("$host:$effectivePort")
    }

    internal fun isAllowedUploadContentType(contentTypeHeader: String?): Boolean {
        val mime = contentTypeHeader?.substringBefore(';')?.trim()?.lowercase(Locale.ROOT) ?: return false
        return mime == "application/octet-stream" || mime.startsWith("audio/")
    }

    private suspend fun readLimitedBody(
        channel: io.ktor.utils.io.ByteReadChannel,
        maxBytes: Int,
    ): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        var total = 0
        while (true) {
            val read = channel.readAvailable(buf, 0, buf.size)
            if (read < 0) break
            if (read == 0) continue
            total += read
            if (total > maxBytes) return null
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    internal fun isAllowedHost(hostHeader: String?): Boolean {
        val authority = hostHeader?.trim()?.lowercase(Locale.ROOT) ?: return false
        val parsed = parseAuthority(authority) ?: return false
        if (parsed.second != port) return false
        val host = parsed.first
        val advertised =
            advertisedHost()
                ?.trim()
                ?.removePrefix("[")
                ?.removeSuffix("]")
                ?.lowercase(Locale.ROOT)
        return host == advertised ||
            host == "localhost" ||
            host == "127.0.0.1" ||
            host == "::1"
    }

    private fun parseAuthority(authority: String): Pair<String, Int>? {
        if (authority.startsWith("[")) {
            val closeBracket = authority.indexOf(']')
            if (closeBracket <= 1) return null
            val host = authority.substring(1, closeBracket)
            val portValue =
                authority
                    .substring(closeBracket + 1)
                    .removePrefix(":")
                    .takeIf(String::isNotBlank)
                    ?.toIntOrNull()
                    ?: return null
            return host to portValue
        }
        if (authority.count { it == ':' } != 1) return null
        val host = authority.substringBefore(':').takeIf(String::isNotBlank) ?: return null
        val portValue = authority.substringAfter(':').toIntOrNull() ?: return null
        return host to portValue
    }
}

private class WifiUploadTooLargeException : Exception()

internal class WifiInvalidAudioException(
    message: String = INVALID_AUDIO_MESSAGE,
) : Exception(message)

private fun WifiPendingUpload.deletePartialSafely(publishedPath: String?) {
    runCatching { deletePartial(publishedPath) }
}

private fun jsonString(value: String): String =
    buildString {
        append('"')
        value.forEach { char ->
            when (char) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(char)
            }
        }
        append('"')
    }

private suspend fun io.ktor.server.application.ApplicationCall.respondJsonError(
    status: HttpStatusCode,
    message: String,
) {
    respondText(
        """{"status":"error","message":${jsonString(message)}}""",
        ContentType.Application.Json,
        status,
    )
}

internal const val WIFI_TIMEOUT_MESSAGE =
    "Android detuvo el servidor por el límite de actividad en segundo plano"

internal fun markWifiTransfersTimedOut(transfers: List<WifiTransferItem>): List<WifiTransferItem> =
    transfers.map { transfer ->
        if (transfer.state == WifiTransferState.PENDING ||
            transfer.state == WifiTransferState.UPLOADING ||
            transfer.state == WifiTransferState.PROCESSING
        ) {
            transfer.copy(
                state = WifiTransferState.ERROR,
                errorMessage = WIFI_TIMEOUT_MESSAGE,
            )
        } else {
            transfer
        }
    }

class WebServerService : Service() {
    private val serviceScope = CoroutineScope(Dispatchers.IO + Job())
    private val serverLifecycleLock = Any()

    @Volatile
    private var isDestroyed = false
    private var server: EmbeddedServer<*, *>? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    companion object {
        private const val TAG = "WebServerService"
        const val PORT = 8080

        @Volatile
        private var pendingStopJob: Job? = null
        private val _serverState = MutableStateFlow<String?>(null)
        val serverState: StateFlow<String?> = _serverState

        private val _serverPin = MutableStateFlow<String?>(null)
        val serverPin: StateFlow<String?> = _serverPin.asStateFlow()

        private val _transfers = MutableStateFlow<List<WifiTransferItem>>(emptyList())
        val transfers: StateFlow<List<WifiTransferItem>> = _transfers.asStateFlow()

        fun dismissTransfer(id: String) {
            _transfers.update { transfers -> transfers.filterNot { it.id == id } }
        }

        fun clearTransfers() {
            _transfers.update { emptyList() }
        }

        private fun upsertTransfer(item: WifiTransferItem) {
            _transfers.update { current ->
                val list = current.toMutableList()
                val index = list.indexOfFirst { it.id == item.id }
                if (index >= 0) list[index] = item else list.add(0, item)
                if (list.size > MAX_TRANSFER_HISTORY) {
                    list.subList(0, MAX_TRANSFER_HISTORY).toList()
                } else {
                    list
                }
            }
        }

        fun getLocalIpAddress(context: Context? = null): String? {
            if (context != null) {
                try {
                    val cm = context.getSystemService(ConnectivityManager::class.java)
                    val activeNetwork = cm?.activeNetwork
                    val caps = cm?.getNetworkCapabilities(activeNetwork)
                    if (caps != null &&
                        (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
                    ) {
                        val linkAddresses = cm.getLinkProperties(activeNetwork)?.linkAddresses
                        val wifiIp =
                            linkAddresses
                                ?.firstOrNull {
                                    val addr = it.address
                                    addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress
                                }?.address
                                ?.hostAddress
                        if (!wifiIp.isNullOrBlank()) {
                            return wifiIp
                        }
                    }
                } catch (e: Exception) {
                    e.printStackTrace()
                }
            }

            try {
                val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
                val candidates = mutableListOf<Pair<Int, String>>()
                for (intf in interfaces) {
                    if (!intf.isUp || intf.isLoopback) continue
                    val name = intf.name.lowercase(Locale.ROOT)
                    if (name.startsWith("tun") ||
                        name.startsWith("tap") ||
                        name.startsWith("rmnet") ||
                        name.startsWith("ccmni") ||
                        name.startsWith("qmimux") ||
                        name.startsWith("clat") ||
                        name.startsWith("pdp") ||
                        name.startsWith("ppp") ||
                        name.startsWith("wwan") ||
                        name.startsWith("dummy") ||
                        name.startsWith("p2p") ||
                        name.startsWith("radio") ||
                        name.startsWith("data") ||
                        name.startsWith("rndis") ||
                        name.startsWith("usb")
                    ) {
                        continue
                    }
                    val priority =
                        when {
                            name.startsWith("wlan") || name.startsWith("ap") || name.startsWith("swlan") || name.startsWith("softap") -> 0
                            name.startsWith("eth") || name.startsWith("en") -> 1
                            else -> null
                        } ?: continue
                    val addrs = Collections.list(intf.inetAddresses)
                    for (addr in addrs) {
                        if (addr is Inet4Address && !addr.isLoopbackAddress && !addr.isLinkLocalAddress) {
                            val host = addr.hostAddress
                            if (!host.isNullOrBlank() && !host.contains(":")) {
                                candidates.add(priority to host)
                            }
                        }
                    }
                }
                candidates.sortBy { it.first }
                return candidates.firstOrNull()?.second
            } catch (e: Exception) {
                e.printStackTrace()
            }
            return null
        }
    }

    override fun onCreate() {
        super.onCreate()
        startForegroundServiceNotification()
        acquireLocks()
        startServer()
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int = START_NOT_STICKY

    private fun acquireLocks() {
        try {
            val wifiManager = applicationContext.getSystemService(WifiManager::class.java)
            if (wifiLock == null) {
                val mode =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                    } else {
                        @Suppress("DEPRECATION")
                        WifiManager.WIFI_MODE_FULL_HIGH_PERF
                    }
                wifiLock =
                    wifiManager?.createWifiLock(mode, "BestiaPop:WifiSyncLock")?.apply {
                        setReferenceCounted(false)
                        acquire()
                    }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to acquire WifiLock: ${e.message}")
        }

        refreshWakeLock()
    }

    private fun refreshWakeLock() {
        try {
            val powerManager = getSystemService(PowerManager::class.java)
            val lock =
                wakeLock ?: powerManager
                    ?.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK,
                        "BestiaPop:WifiSyncWakeLock",
                    )?.apply {
                        setReferenceCounted(false)
                    }?.also { wakeLock = it }
            lock?.acquire(WIFI_SYNC_WAKELOCK_TIMEOUT_MS)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to acquire WakeLock: ${e.message}")
        }
    }

    private fun releaseLocks() {
        try {
            if (wifiLock?.isHeld == true) {
                wifiLock?.release()
            }
        } catch (_: Exception) {
        }
        wifiLock = null

        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        }
        wakeLock = null
    }

    private fun startForegroundServiceNotification() {
        val channelId = "web_server_channel"
        val channel =
            NotificationChannel(
                channelId,
                "WiFi Web Server",
                NotificationManager.IMPORTANCE_LOW,
            )
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(channel)

        val notification: Notification =
            NotificationCompat
                .Builder(this, channelId)
                .setContentTitle("Bestia Pop - Servidor WiFi Activo")
                .setContentText("Transferencia de música en red local habilitada")
                .setSmallIcon(android.R.drawable.ic_menu_upload)
                .build()

        // Explicit type so it cannot silently inherit whatever the manifest declares.
        val fgsType =
            if (Build.VERSION.SDK_INT >= 29) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            } else {
                0
            }
        ServiceCompat.startForeground(this, 2001, notification, fgsType)
    }

    private fun startServer() {
        serviceScope.launch {
            try {
                pendingStopJob?.join()
                if (isDestroyed || !isActive) return@launch
                val repository = (application as BestiaPopApplication).musicRepository
                val audioStore = MusicFileStore(applicationContext)
                val initialIp = getLocalIpAddress(applicationContext) ?: "localhost"
                val pin = generateSixDigitPin()
                val boundary =
                    WifiSyncHttpBoundary(
                        port = PORT,
                        advertisedHost = { getLocalIpAddress(applicationContext) ?: initialIp },
                        dashboardHtml = ::getWebDashboardHtml,
                        accessPin = pin,
                        listLibraryNames = {
                            repository.getAllSongPathRefs().mapNotNull { ref ->
                                SongPathNormalizer
                                    .fileName(ref.uriString, ref.folderPath)
                                    .takeIf(String::isNotBlank)
                            }
                        },
                        listManagedNames = audioStore::listManagedNames,
                        prepareWrite = { safeName ->
                            val pending = audioStore.prepareWrite(safeName)
                            WifiPendingUpload(
                                stagingFile = pending.stagingFile,
                                publish = pending::publish,
                                deletePartial = { publishedPath ->
                                    pending.stagingFile.delete()
                                    publishedPath?.let { path ->
                                        audioStore.delete(audioStore.canonicalize(path))
                                    }
                                },
                            )
                        },
                        validateStaging = { stagingFile, _ ->
                            validateStagedAudioFile(stagingFile)
                        },
                        persistUpload = { path, safeName ->
                            val ref = audioStore.canonicalize(path)
                            val metadata =
                                AudioFileMetadata.fromPath(
                                    context = applicationContext,
                                    path = ref.uriString,
                                    fallbackTitle = safeName.substringBeforeLast("."),
                                    artworkIdentifier = File(ref.uriString).name,
                                    persistEmbeddedArtwork = repository::persistEmbeddedArtwork,
                                )
                            val songId =
                                repository.saveUploadedSong(
                                    metadata.toSong(
                                        uriString = ref.uriString,
                                        folderPath = ref.folderPath,
                                    ),
                                )
                            WifiPersistedUpload(
                                identity = metadata.identity,
                                songId = songId,
                            )
                        },
                        onTransfer = { item ->
                            refreshWakeLock()
                            upsertTransfer(item)
                        },
                        onFailure = { error, phase, transferId ->
                            Log.e(TAG, "WiFi upload failed phase=$phase", error)
                            CrashReporter.recordNonFatal(
                                error,
                                mapOf(
                                    "wifi_phase" to phase,
                                    "transfer_id" to transferId,
                                ),
                            )
                        },
                    )

                val started =
                    embeddedServer(CIO, port = PORT) {
                        boundary.install(this)
                    }.start(wait = false)

                val cancelledDuringStart =
                    synchronized(serverLifecycleLock) {
                        if (isDestroyed || !isActive) {
                            true
                        } else {
                            server = started
                            false
                        }
                    }
                if (cancelledDuringStart) {
                    runCatching { started.stop(250, 750) }
                    return@launch
                }

                _serverPin.value = pin
                _serverState.value = "$initialIp:$PORT"
            } catch (e: Exception) {
                e.printStackTrace()
                CrashReporter.recordNonFatal(
                    e,
                    mapOf("wifi_phase" to "server_start"),
                )
                releaseLocks()
                _serverState.value = null
                _serverPin.value = null
                runCatching {
                    ServiceCompat.stopForeground(
                        this@WebServerService,
                        ServiceCompat.STOP_FOREGROUND_REMOVE,
                    )
                }
                stopSelf()
            }
        }
    }

    private fun validateStagedAudioFile(stagingFile: File) {
        if (!stagingFile.isFile || stagingFile.length() <= 0L) {
            throw WifiInvalidAudioException()
        }
        val tagDuration = AudioTagReader.read(stagingFile)?.durationMs ?: 0L
        if (tagDuration > 0L) return

        val retriever = MediaMetadataRetriever()
        val hasAudioStream =
            try {
                retriever.setDataSource(stagingFile.absolutePath)
                val hasAudio =
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)
                val duration =
                    retriever
                        .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                        ?.toLongOrNull()
                        ?: 0L
                hasAudio.equals("yes", ignoreCase = true) || duration > 0L
            } catch (_: Exception) {
                false
            } finally {
                runCatching { retriever.release() }
            }
        if (!hasAudioStream) {
            throw WifiInvalidAudioException()
        }
    }

    override fun onTimeout(
        startId: Int,
        fgsType: Int,
    ) {
        CrashReporter.recordNonFatal(
            IllegalStateException("WiFi dataSync foreground timeout"),
            mapOf(
                "wifi_phase" to "foreground_timeout",
                "fgs_type" to fgsType.toString(),
            ),
        )
        releaseLocks()
        _serverState.value = null
        _serverPin.value = null
        _transfers.update(::markWifiTransfersTimedOut)
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    private fun getWebDashboardHtml(
        authenticated: Boolean,
        csrfToken: String,
    ): String {
        val dollar = '$'
        val pinDisplay = if (authenticated) "none" else "block"
        val uploadDisplay = if (authenticated) "block" else "none"
        return """
            <!DOCTYPE html>
            <html lang="es">
            <head>
                <meta charset="UTF-8">
                <meta name="viewport" content="width=device-width, initial-scale=1.0">
                <title>Bestia Pop - WiFi Music Sync</title>
                <style>
                    * { box-sizing: border-box; margin: 0; padding: 0; }
                    body {
                        font-family: 'Inter', -apple-system, BlinkMacSystemFont, 'Segoe UI', Roboto, sans-serif;
                        background: linear-gradient(135deg, #0d0a1a, #161226, #24143e);
                        color: #f1f0f5;
                        display: flex;
                        justify-content: center;
                        align-items: center;
                        min-height: 100vh;
                        padding: 24px;
                    }
                    .card {
                        background: rgba(255, 255, 255, 0.06);
                        backdrop-filter: blur(20px);
                        border: 1px solid rgba(255, 255, 255, 0.12);
                        border-radius: 28px;
                        padding: 36px;
                        max-width: 720px;
                        width: 100%;
                        box-shadow: 0 24px 48px rgba(0, 0, 0, 0.6);
                    }
                    .header { text-align: center; margin-bottom: 24px; }
                    h1 { font-size: 28px; font-weight: 800; color: #e2d9f3; margin-bottom: 6px; }
                    p { color: #a59bb5; font-size: 14px; line-height: 1.5; }
                    .pin-box {
                        border: 1px solid rgba(157, 78, 221, 0.4);
                        border-radius: 20px;
                        padding: 28px 20px;
                        background: rgba(157, 78, 221, 0.08);
                        text-align: center;
                        margin-bottom: 16px;
                    }
                    .pin-input {
                        width: 200px;
                        text-align: center;
                        font-size: 24px;
                        letter-spacing: 6px;
                        font-weight: 800;
                        padding: 12px 16px;
                        border-radius: 12px;
                        border: 1px solid rgba(255, 255, 255, 0.2);
                        background: rgba(0, 0, 0, 0.35);
                        color: #f1f0f5;
                        margin: 16px auto 12px;
                        display: block;
                    }
                    .pin-error { color: #ff4d6d; font-size: 13px; min-height: 18px; margin-bottom: 10px; }
                    .drop-zone {
                        border: 2px dashed #9d4edd;
                        border-radius: 20px;
                        padding: 32px 20px;
                        background: rgba(157, 78, 221, 0.04);
                        text-align: center;
                        transition: all 0.3s ease;
                        margin-bottom: 24px;
                    }
                    .drop-zone.dragover {
                        background: rgba(157, 78, 221, 0.16);
                        border-color: #c77dff;
                        transform: scale(1.01);
                    }
                    .drop-icon { font-size: 44px; margin-bottom: 10px; display: block; }
                    .btn-group { display: flex; gap: 12px; justify-content: center; margin-top: 16px; flex-wrap: wrap; }
                    .btn {
                        background: linear-gradient(90deg, #7b2cbf, #9d4edd);
                        color: white;
                        border: none;
                        padding: 10px 22px;
                        font-size: 14px;
                        font-weight: 600;
                        border-radius: 12px;
                        cursor: pointer;
                        transition: transform 0.2s, box-shadow 0.2s;
                    }
                    .btn:hover { transform: translateY(-2px); box-shadow: 0 6px 18px rgba(157, 78, 221, 0.4); }
                    .btn-secondary {
                        background: rgba(255, 255, 255, 0.1);
                        border: 1px solid rgba(255, 255, 255, 0.2);
                    }
                    .btn-secondary:hover { background: rgba(255, 255, 255, 0.2); }
                    input[type="file"] { display: none; }
                    
                    .summary-bar {
                        display: flex;
                        justify-content: space-between;
                        align-items: center;
                        background: rgba(0, 0, 0, 0.3);
                        padding: 12px 18px;
                        border-radius: 14px;
                        font-size: 13px;
                        font-weight: 600;
                        margin-bottom: 16px;
                    }
                    .file-list {
                        max-height: 320px;
                        overflow-y: auto;
                        display: flex;
                        flex-direction: column;
                        gap: 10px;
                        padding-right: 4px;
                    }
                    .file-list::-webkit-scrollbar { width: 6px; }
                    .file-list::-webkit-scrollbar-thumb { background: rgba(255,255,255,0.2); border-radius: 3px; }

                    .file-card {
                        background: rgba(255, 255, 255, 0.05);
                        border: 1px solid rgba(255, 255, 255, 0.08);
                        border-radius: 14px;
                        padding: 12px 16px;
                        display: flex;
                        flex-direction: column;
                        gap: 8px;
                    }
                    .file-info {
                        display: flex;
                        justify-content: space-between;
                        align-items: center;
                        font-size: 14px;
                    }
                    .file-name {
                        font-weight: 600;
                        color: #f1f0f5;
                        white-space: nowrap;
                        overflow: hidden;
                        text-overflow: ellipsis;
                        max-width: 400px;
                    }
                    .file-meta { font-size: 12px; color: #a59bb5; }
                    .file-progress-bg {
                        height: 6px;
                        background: rgba(255, 255, 255, 0.1);
                        border-radius: 3px;
                        overflow: hidden;
                    }
                    .file-progress-fill {
                        height: 100%;
                        width: 0%;
                        background: linear-gradient(90deg, #9d4edd, #c77dff);
                        transition: width 0.2s ease;
                    }
                    .badge {
                        padding: 3px 8px;
                        border-radius: 8px;
                        font-size: 11px;
                        font-weight: 700;
                    }
                    .badge-pending { background: rgba(255, 255, 255, 0.15); color: #ccc; }
                    .badge-uploading { background: rgba(157, 78, 221, 0.3); color: #c77dff; }
                    .badge-success { background: rgba(112, 224, 0, 0.2); color: #70e000; }
                    .badge-skipped { background: rgba(255, 183, 3, 0.2); color: #ffb703; }
                    .badge-error { background: rgba(255, 0, 84, 0.2); color: #ff0054; }
                </style>
            </head>
            <body>
                <div class="card">
                    <div class="header">
                        <h1>🎵 Bestia Pop</h1>
                        <p>Transferencia Directa Ultra-Rápida por WiFi (Streaming binario de alta velocidad)</p>
                    </div>

                    <div class="pin-box" id="pinSection" style="display: $pinDisplay;">
                        <div style="font-weight: 700; font-size: 16px;">🔒 Ingresá el PIN mostrado en la app</div>
                        <input type="password" inputmode="numeric" maxlength="6" pattern="[0-9]*" id="pinInput" class="pin-input" placeholder="••••••" autocomplete="one-time-code">
                        <div class="pin-error" id="pinError"></div>
                        <button class="btn" id="pinSubmitBtn">Desbloquear</button>
                    </div>

                    <div id="uploadWorkspace" style="display: $uploadDisplay;">
                        <div class="drop-zone" id="dropZone">
                            <span class="drop-icon">📁</span>
                            <div style="font-weight: 700; font-size: 16px; margin-bottom: 4px;">Arrastrá canciones o carpetas aquí</div>
                            <div style="font-size: 13px; color: #a59bb5;">Los archivos existentes se detectarán y omitirán automáticamente</div>
                            
                            <div class="btn-group">
                                <button class="btn" onclick="document.getElementById('fileInput').click()">📄 Elegir Archivos</button>
                                <button class="btn btn-secondary" onclick="document.getElementById('folderInput').click()">📁 Elegir Carpeta</button>
                            </div>
                            <input type="file" id="fileInput" multiple accept="audio/*">
                            <input type="file" id="folderInput" webkitdirectory directory multiple>
                        </div>

                        <div id="queueSection" style="display: none;">
                            <div class="summary-bar">
                                <span id="summaryText">Cargando cola...</span>
                                <span id="summaryStats" style="color: #c77dff;">0 / 0</span>
                            </div>

                            <div class="file-list" id="fileList"></div>
                        </div>
                    </div>
                </div>

                <script>
                    let csrfToken = ${jsonString(csrfToken)};
                    const pinSection = document.getElementById('pinSection');
                    const uploadWorkspace = document.getElementById('uploadWorkspace');
                    const pinInput = document.getElementById('pinInput');
                    const pinError = document.getElementById('pinError');
                    const pinSubmitBtn = document.getElementById('pinSubmitBtn');
                    const dropZone = document.getElementById('dropZone');
                    const fileInput = document.getElementById('fileInput');
                    const folderInput = document.getElementById('folderInput');
                    const queueSection = document.getElementById('queueSection');
                    const fileList = document.getElementById('fileList');
                    const summaryText = document.getElementById('summaryText');
                    const summaryStats = document.getElementById('summaryStats');

                    const AUDIO_EXTS = ['.mp3', '.flac', '.m4a', '.wav', '.ogg', '.opus', '.aac', '.webm'];
                    const MAX_CONCURRENT_UPLOADS = 4;
                    
                    let uploadQueue = [];
                    let activeUploads = 0;
                    let existingFilesSet = new Set();

                    let totalCount = 0;
                    let successCount = 0;
                    let skippedCount = 0;
                    let errorCount = 0;

                    function escapeHtml(value) {
                        return String(value == null ? '' : value)
                            .replace(/&/g, '&amp;')
                            .replace(/</g, '&lt;')
                            .replace(/>/g, '&gt;')
                            .replace(/"/g, '&quot;')
                            .replace(/'/g, '&#39;');
                    }

                    function requireReauth(message) {
                        csrfToken = '';
                        uploadWorkspace.style.display = 'none';
                        pinSection.style.display = 'block';
                        pinError.innerText = message || 'Sesión expirada. Ingresá el PIN nuevamente.';
                    }

                    async function unlockWithPin() {
                        const pin = pinInput.value.trim();
                        if (!pin) {
                            pinError.innerText = 'Ingresá el PIN de 6 dígitos.';
                            return;
                        }
                        pinError.innerText = '';
                        try {
                            const res = await fetch('/auth', {
                                method: 'POST',
                                credentials: 'same-origin',
                                headers: { 'Content-Type': 'application/json' },
                                body: JSON.stringify({ pin: pin })
                            });
                            const data = await res.json().catch(() => ({}));
                            if (res.ok && data.csrfToken) {
                                csrfToken = data.csrfToken;
                                pinInput.value = '';
                                pinSection.style.display = 'none';
                                uploadWorkspace.style.display = 'block';
                                triggerParallelUploads();
                            } else {
                                pinError.innerText = data.message || 'PIN incorrecto';
                            }
                        } catch (e) {
                            pinError.innerText = 'Error de conexión al validar PIN';
                        }
                    }

                    pinSubmitBtn.addEventListener('click', unlockWithPin);
                    pinInput.addEventListener('keydown', (e) => {
                        if (e.key === 'Enter') unlockWithPin();
                    });

                    function sanitizeFileName(rawName) {
                        const fileName = rawName.split('/').pop().split('\\').pop();
                        return fileName.replace(/[\/\\:*?"<>|]/g, '_');
                    }

                    function isAudioFile(filename) {
                        const lower = filename.toLowerCase();
                        return AUDIO_EXTS.some(ext => lower.endsWith(ext));
                    }

                    function formatBytes(bytes) {
                        if (bytes === 0) return '0 B';
                        const k = 1024;
                        const sizes = ['B', 'KB', 'MB', 'GB'];
                        const i = Math.floor(Math.log(bytes) / Math.log(k));
                        return parseFloat((bytes / Math.pow(k, i)).toFixed(1)) + ' ' + sizes[i];
                    }

                    async function fetchExistingFiles() {
                        if (!csrfToken) {
                            requireReauth();
                            return false;
                        }
                        try {
                            const res = await fetch('/existing-files', {
                                credentials: 'same-origin',
                                headers: { 'X-BestiaPop-Token': csrfToken }
                            });
                            if (res.status === 401 || res.status === 403) {
                                requireReauth();
                                return false;
                            }
                            if (res.ok) {
                                const list = await res.json();
                                existingFilesSet = new Set(list.map(f => f.toLowerCase()));
                            }
                            return true;
                        } catch (e) {
                            console.error("Error fetching existing files:", e);
                            return true;
                        }
                    }

                    // Drag & Drop handlers
                    ['dragenter', 'dragover'].forEach(name => {
                        dropZone.addEventListener(name, (e) => { e.preventDefault(); dropZone.classList.add('dragover'); });
                    });
                    ['dragleave', 'drop'].forEach(name => {
                        dropZone.addEventListener(name, (e) => { e.preventDefault(); dropZone.classList.remove('dragover'); });
                    });

                    dropZone.addEventListener('drop', async (e) => {
                        const items = e.dataTransfer.items;
                        const collectedFiles = [];

                        if (items && items.length) {
                            for (let i = 0; i < items.length; i++) {
                                const entry = items[i].webkitGetAsEntry ? items[i].webkitGetAsEntry() : null;
                                if (entry) {
                                    const files = await traverseEntry(entry);
                                    collectedFiles.push(...files);
                                } else {
                                    const file = items[i].getAsFile();
                                    if (file && isAudioFile(file.name)) collectedFiles.push(file);
                                }
                            }
                        }
                        if (collectedFiles.length) addFilesToQueue(collectedFiles);
                    });

                    fileInput.addEventListener('change', () => {
                        const files = Array.from(fileInput.files).filter(f => isAudioFile(f.name));
                        if (files.length) addFilesToQueue(files);
                    });

                    folderInput.addEventListener('change', () => {
                        const files = Array.from(folderInput.files).filter(f => isAudioFile(f.name));
                        if (files.length) addFilesToQueue(files);
                    });

                    async function traverseEntry(entry, path = '') {
                        const files = [];
                        if (entry.isFile) {
                            return new Promise((resolve) => {
                                entry.file(file => {
                                    if (isAudioFile(file.name)) {
                                        file.relativePath = path + file.name;
                                        resolve([file]);
                                    } else resolve([]);
                                }, () => resolve([]));
                            });
                        } else if (entry.isDirectory) {
                            const dirReader = entry.createReader();
                            const entries = [];
                            try {
                                while (true) {
                                    const batch = await new Promise((resolve, reject) => dirReader.readEntries(resolve, reject));
                                    if (!batch || batch.length === 0) break;
                                    entries.push(...batch);
                                }
                            } catch (e) {
                                console.warn("Skipping unreadable directory entry:", path + entry.name, e);
                            }
                            for (const child of entries) {
                                const sub = await traverseEntry(child, path + entry.name + '/');
                                files.push(...sub);
                            }
                        }
                        return files;
                    }

                    async function addFilesToQueue(files) {
                        const authenticated = await fetchExistingFiles();
                        if (!authenticated) return;
                        queueSection.style.display = 'block';

                        files.forEach(file => {
                            const id = 'file_' + Math.random().toString(36).substr(2, 9);
                            const relativePath = file.relativePath || file.webkitRelativePath || file.name;
                            const safeName = sanitizeFileName(file.name);
                            const isAlreadyExists = existingFilesSet.has(safeName.toLowerCase());

                            const item = {
                                id: id,
                                file: file,
                                path: relativePath,
                                safeName: safeName,
                                status: isAlreadyExists ? 'skipped' : 'pending',
                                progress: isAlreadyExists ? 100 : 0,
                                message: isAlreadyExists ? 'Ya existe una canción con el mismo nombre' : ''
                            };

                            if (isAlreadyExists) skippedCount++;

                            uploadQueue.push(item);
                            createFileCardUI(item);
                        });

                        totalCount = uploadQueue.length;
                        updateSummaryUI();
                        triggerParallelUploads();
                    }

                    function createFileCardUI(item) {
                        const card = document.createElement('div');
                        card.className = 'file-card';
                        card.id = item.id;

                        const badgeClass = item.status === 'skipped' ? 'badge-skipped' : 'badge-pending';
                        const badgeText = item.status === 'skipped' ? '⚠️ Omitido' : '⏳ Pendiente';
                        const safePath = escapeHtml(item.path);
                        const safeMessage = escapeHtml(item.message);

                        card.innerHTML = `
                            <div class="file-info">
                                <div>
                                    <div class="file-name" title="$dollar{safePath}">$dollar{safePath}</div>
                                    <div class="file-meta">$dollar{formatBytes(item.file.size)} $dollar{safeMessage ? '• ' + safeMessage : ''}</div>
                                </div>
                                <span class="badge $dollar{badgeClass}" id="badge_$dollar{item.id}">$dollar{badgeText}</span>
                            </div>
                            <div class="file-progress-bg">
                                <div class="file-progress-fill" id="fill_$dollar{item.id}" style="width: $dollar{item.progress}%"></div>
                            </div>
                        `;
                        fileList.appendChild(card);
                    }

                    function updateSummaryUI() {
                        const processed = successCount + skippedCount + errorCount;
                        summaryText.innerText = `Archivos: $dollar{processed} de $dollar{totalCount}`;
                        summaryStats.innerText = `✅ $dollar{successCount} exitosos • ⚠️ $dollar{skippedCount} omitidos • ❌ $dollar{errorCount} errores`;
                    }

                    function triggerParallelUploads() {
                        while (activeUploads < MAX_CONCURRENT_UPLOADS) {
                            const nextItem = uploadQueue.find(i => i.status === 'pending');
                            if (!nextItem) break;
                            uploadSingleFile(nextItem);
                        }
                    }

                    function uploadSingleFile(item) {
                        activeUploads++;
                        item.status = 'uploading';
                        updateItemUI(item, 'uploading', 0, '🔵 Subiendo...');

                        const xhr = new XMLHttpRequest();
                        const encodedName = encodeURIComponent(item.path);
                        xhr.open('POST', `/upload-file?name=$dollar{encodedName}`, true);
                        xhr.withCredentials = true;
                        xhr.setRequestHeader('Content-Type', 'application/octet-stream');
                        xhr.setRequestHeader('X-BestiaPop-Token', csrfToken);

                        xhr.upload.onprogress = (e) => {
                            if (e.lengthComputable) {
                                const percent = Math.round((e.loaded / e.total) * 100);
                                item.progress = percent;
                                const text = percent === 100 ? '⚡ Guardando...' : `🔵 $dollar{percent}%`;
                                updateItemUI(item, 'uploading', percent, text);
                            }
                        };

                        xhr.onload = () => {
                            activeUploads--;
                            if (xhr.status === 200) {
                                try {
                                    const resp = JSON.parse(xhr.responseText);
                                    if (resp.status === 'ok') {
                                        item.status = 'success';
                                        existingFilesSet.add(item.safeName.toLowerCase());
                                        successCount++;
                                        updateItemUI(item, 'success', 100, '✅ Completado');
                                    } else if (resp.status === 'skipped') {
                                        item.status = 'skipped';
                                        item.message = resp.message || 'Ya existe una canción con el mismo nombre';
                                        skippedCount++;
                                        updateItemUI(item, 'skipped', 100, '⚠️ Omitido');
                                    } else {
                                        item.status = 'error';
                                        item.message = resp.message || 'Error del servidor';
                                        errorCount++;
                                        updateItemUI(item, 'error', 100, `❌ $dollar{item.message}`);
                                    }
                                } catch (e) {
                                    item.status = 'success';
                                    successCount++;
                                    updateItemUI(item, 'success', 100, '✅ Completado');
                                }
                            } else if (xhr.status === 401 || xhr.status === 403) {
                                item.status = 'pending';
                                item.progress = 0;
                                updateItemUI(item, 'pending', 0, '🔒 Requiere PIN');
                                requireReauth('Sesión expirada. Ingresá el PIN para continuar la subida.');
                                updateSummaryUI();
                                return;
                            } else {
                                item.status = 'error';
                                item.message = 'HTTP ' + xhr.status;
                                errorCount++;
                                updateItemUI(item, 'error', 100, `❌ $dollar{item.message}`);
                            }
                            updateSummaryUI();
                            triggerParallelUploads();
                        };

                        xhr.onerror = () => {
                            activeUploads--;
                            item.status = 'error';
                            item.message = 'Error de red / Conexión reiniciada';
                            errorCount++;
                            updateItemUI(item, 'error', 100, '❌ Error de red');
                            updateSummaryUI();
                            triggerParallelUploads();
                        };

                        xhr.send(item.file);
                    }

                    function updateItemUI(item, statusClass, percent, badgeText) {
                        const fill = document.getElementById('fill_' + item.id);
                        const badge = document.getElementById('badge_' + item.id);
                        if (fill) fill.style.width = percent + '%';
                        if (badge) {
                            badge.className = 'badge badge-' + statusClass;
                            badge.innerText = badgeText;
                        }
                    }
                </script>
            </body>
            </html>
            """.trimIndent()
    }

    override fun onDestroy() {
        val toStop =
            synchronized(serverLifecycleLock) {
                isDestroyed = true
                val current = server
                server = null
                current
            }
        releaseLocks()
        serviceScope.cancel()
        _serverState.value = null
        _serverPin.value = null
        val pruneIncompleteTransfers = {
            // Keep received items visible after stop; only clear in-progress ones.
            _transfers.update { transfers ->
                transfers.filter {
                    it.state == WifiTransferState.DONE || it.state == WifiTransferState.ERROR
                }
            }
        }
        if (toStop != null) {
            pendingStopJob =
                CoroutineScope(Dispatchers.IO).launch {
                    try {
                        toStop.stop(250, 750)
                    } catch (e: Exception) {
                        Log.w(TAG, "Error stopping web server", e)
                    } finally {
                        pruneIncompleteTransfers()
                    }
                }
        } else {
            pruneIncompleteTransfers()
        }
        super.onDestroy()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        PlaybackDiagnostics.log(
            PlaybackDiagnostics.TAG_SERVICE,
            "WebServerService.onTaskRemoved: stopping server and self",
        )
        try {
            androidx.core.app.ServiceCompat
                .stopForeground(this, androidx.core.app.ServiceCompat.STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

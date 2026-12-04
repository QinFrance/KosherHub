import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.io.File
import java.io.InputStream
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.Instant

@Serializable data class DownloadEntry(
    val sha256: String,
    val driveFileId: String,
    val fileName: String,
    val bytes: Long = 0,
    val contentType: String = "application/octet-stream"
)

@Serializable data class DownloadManifest(
    val updated: String = "",
    val entries: Map<String, DownloadEntry> = emptyMap()
)

@Serializable data class GoogleDriveFile(
    val id: String,
    val name: String,
    val size: Long = 0,
    val sha256Checksum: String = "",
    val mimeType: String = "application/octet-stream"
)

data class GoogleDriveConfig(
    val clientId: String,
    val clientSecret: String,
    val refreshToken: String,
    val folderId: String,
    val downloadBaseUrl: String = DEFAULT_DOWNLOAD_BASE_URL
) {
    companion object {
        const val DEFAULT_DOWNLOAD_BASE_URL = "https://hub.jtechforums.org/dl"

        fun fromEnvOrNull(env: (String) -> String? = System::getenv): GoogleDriveConfig? {
            val refreshToken = env("GDRIVE_REFRESH_TOKEN")?.trim().orEmpty()
            if (refreshToken.isBlank()) return null
            val clientId = env("GDRIVE_CLIENT_ID")?.trim().orEmpty()
            val clientSecret = env("GDRIVE_CLIENT_SECRET")?.trim().orEmpty()
            val folderId = env("GDRIVE_FOLDER_ID")?.trim().orEmpty()
            require(clientId.isNotBlank() && clientSecret.isNotBlank()) {
                "GDRIVE_CLIENT_ID and GDRIVE_CLIENT_SECRET are required when GDRIVE_REFRESH_TOKEN is set"
            }
            val baseUrl = env("DOWNLOAD_BASE_URL")?.trim()?.trimEnd('/').takeUnless { it.isNullOrBlank() }
                ?: DEFAULT_DOWNLOAD_BASE_URL
            return GoogleDriveConfig(clientId, clientSecret, refreshToken, folderId, baseUrl)
        }
    }
}

private val driveIdPattern = Regex("[A-Za-z0-9_-]{10,128}")
private val sha256KeyPattern = Regex("[a-fA-F0-9]{64}")

internal fun sanitizeDownloadFileName(name: String): String {
    val base = name.substringAfterLast('/').substringAfterLast('\\')
        .replace(Regex("[^A-Za-z0-9._ -]"), "_")
        .trim('.', ' ')
        .take(180)
    return base.ifBlank { "download.bin" }
}

internal fun isDriveMirrorUrl(url: String): Boolean {
    if (url.startsWith("/dl/")) return sha256KeyPattern.matches(url.removePrefix("/dl/").substringBefore('/'))
    val uri = runCatching { URI(url) }.getOrNull() ?: return false
    if (uri.scheme != "https" || uri.userInfo != null || uri.rawQuery != null || uri.fragment != null) return false
    val parts = uri.rawPath.split('/').filter { it.isNotEmpty() }
    return parts.size >= 2 && parts[parts.size - 2] == "dl" && sha256KeyPattern.matches(parts.last())
}

internal fun buildDownloadManifest(dataDir: File = File("data")): DownloadManifest {
    val entries = linkedMapOf<String, DownloadEntry>()

    fun register(sha256: String, driveFileId: String, fileName: String, bytes: Long, contentType: String) {
        val hash = sha256.lowercase()
        if (!sha256KeyPattern.matches(hash) || !driveIdPattern.matches(driveFileId)) return
        entries.putIfAbsent(
            hash,
            DownloadEntry(hash, driveFileId, sanitizeDownloadFileName(fileName), bytes, contentType.ifBlank { "application/octet-stream" })
        )
    }

    val firmwareFile = File(dataDir, "firmware-mirrors.json")
    if (firmwareFile.exists()) {
        runCatching { catalogJson.decodeFromString<FirmwareMirrorIndex>(firmwareFile.readText()) }.getOrNull()?.assets?.forEach {
            register(it.sha256, it.driveFileId, it.sourceAssetName, it.bytes, "application/octet-stream")
        }
    }

    val communityFile = File(dataDir, "community-mirrors.json")
    if (communityFile.exists()) {
        runCatching { catalogJson.decodeFromString<CommunityMirrorIndex>(communityFile.readText()) }.getOrNull()?.mirrors?.forEach {
            val mime = if (it.downloadKind == "zip") "application/zip" else "application/vnd.android.package-archive"
            register(it.sha256, it.driveFileId, it.sourceFileName, it.bytes, mime)
        }
    }

    val contributionsFile = File(dataDir, "contribution-mirrors.json")
    if (contributionsFile.exists()) {
        runCatching { catalogJson.decodeFromString<ContributionMirrorIndex>(contributionsFile.readText()) }.getOrNull()?.mirrors?.forEach {
            val mime = if (it.record.assetName.endsWith(".apk", true)) "application/vnd.android.package-archive" else "application/octet-stream"
            register(it.sha256, it.driveFileId, it.record.assetName, it.bytes, mime)
            if (it.sourceDriveFileId.isNotBlank() && it.sourceSha256.isNotBlank()) {
                register(it.sourceSha256, it.sourceDriveFileId, "${it.record.entryId}-${it.record.version}.source.tar.gz", it.sourceBytes, "application/gzip")
            }
        }
    }

    val dietDroidFile = File(dataDir, "dietdroid-drive-mirrors.json")
    if (dietDroidFile.exists()) {
        runCatching { catalogJson.decodeFromString<DriveArchiveIndex>(dietDroidFile.readText()) }.getOrNull()?.mirrors?.forEach {
            register(it.sha256, it.driveFileId, it.file.name, it.bytes, it.file.mimeType)
        }
    }

    val extraFile = File(dataDir, "gdrive-files.json")
    if (extraFile.exists()) {
        runCatching { catalogJson.decodeFromString<DownloadManifest>(extraFile.readText()) }.getOrNull()?.entries?.values?.forEach {
            register(it.sha256, it.driveFileId, it.fileName, it.bytes, it.contentType)
        }
    }

    return DownloadManifest(updated = Instant.now().toString(), entries = entries)
}

class GoogleDriveClient(val config: GoogleDriveConfig) {
    private val client = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(30))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    @Volatile private var cachedToken: String = ""
    @Volatile private var tokenExpiresAt: Instant = Instant.EPOCH
    private val tokenLock = Any()

    fun accessToken(): String {
        val now = Instant.now()
        if (cachedToken.isNotBlank() && now.isBefore(tokenExpiresAt.minusSeconds(60))) return cachedToken
        synchronized(tokenLock) {
            val refreshedNow = Instant.now()
            if (cachedToken.isNotBlank() && refreshedNow.isBefore(tokenExpiresAt.minusSeconds(60))) return cachedToken
            fun enc(v: String) = URLEncoder.encode(v, StandardCharsets.UTF_8)
            val form = "client_id=${enc(config.clientId)}&client_secret=${enc(config.clientSecret)}&refresh_token=${enc(config.refreshToken)}&grant_type=refresh_token"
            val request = HttpRequest.newBuilder(URI("https://oauth2.googleapis.com/token"))
                .timeout(Duration.ofSeconds(30))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form))
                .build()
            val response = client.send(request, HttpResponse.BodyHandlers.ofString())
            require(response.statusCode() in 200..299) {
                "Google OAuth token refresh failed with HTTP ${response.statusCode()}"
            }
            val payload = catalogJson.parseToJsonElement(response.body()).jsonObject
            val token = payload["access_token"]?.jsonPrimitive?.contentOrNull.orEmpty()
            val expiresIn = payload["expires_in"]?.jsonPrimitive?.longOrNull ?: 3500L
            require(token.isNotBlank()) { "Google OAuth response did not include an access_token" }
            cachedToken = token
            tokenExpiresAt = Instant.now().plusSeconds(expiresIn)
            return token
        }
    }

    fun findExisting(name: String): GoogleDriveFile? {
        require(config.folderId.isNotBlank() && driveIdPattern.matches(config.folderId)) {
            "GDRIVE_FOLDER_ID is required for Drive uploads"
        }
        val escapedName = name.replace("\\", "\\\\").replace("'", "\\'")
        val query = "name = '$escapedName' and '${config.folderId}' in parents and trashed = false"
        val encodedQuery = URLEncoder.encode(query, StandardCharsets.UTF_8)
        val fields = URLEncoder.encode("files(id,name,size,sha256Checksum,mimeType)", StandardCharsets.UTF_8)
        val uri = URI("https://www.googleapis.com/drive/v3/files?q=$encodedQuery&fields=$fields&pageSize=1")
        val request = HttpRequest.newBuilder(uri)
            .timeout(Duration.ofSeconds(30))
            .header("Authorization", "Bearer ${accessToken()}")
            .GET()
            .build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofString())
        require(response.statusCode() in 200..299) { "Google Drive search returned HTTP ${response.statusCode()}" }
        val files = catalogJson.parseToJsonElement(response.body()).jsonObject["files"]?.jsonArray ?: return null
        val first = files.firstOrNull()?.jsonObject ?: return null
        return parseDriveFile(first)
    }

    /** Streams a file from disk to Google Drive via resumable upload without loading it into JVM heap. */
    fun uploadResumable(name: String, file: File, contentType: String = "application/octet-stream"): GoogleDriveFile {
        require(config.folderId.isNotBlank() && driveIdPattern.matches(config.folderId)) {
            "GDRIVE_FOLDER_ID is required for Drive uploads"
        }
        require(file.isFile && file.length() > 0) { "Upload file does not exist or is empty" }
        val safeType = contentType.takeIf { Regex("[A-Za-z0-9.+-]+/[A-Za-z0-9.+-]+").matches(it) } ?: "application/octet-stream"
        val metadata = buildJsonObject {
            put("name", name)
            put("parents", buildJsonArray { add(config.folderId) })
        }.toString()

        val initUri = URI("https://www.googleapis.com/upload/drive/v3/files?uploadType=resumable&fields=id,name,size,sha256Checksum,mimeType")
        val initRequest = HttpRequest.newBuilder(initUri)
            .timeout(Duration.ofSeconds(30))
            .header("Authorization", "Bearer ${accessToken()}")
            .header("Content-Type", "application/json; charset=UTF-8")
            .header("X-Upload-Content-Type", safeType)
            .header("X-Upload-Content-Length", file.length().toString())
            .POST(HttpRequest.BodyPublishers.ofString(metadata))
            .build()
        val initResponse = client.send(initRequest, HttpResponse.BodyHandlers.ofString())
        require(initResponse.statusCode() in 200..299) {
            "Google Drive upload init returned HTTP ${initResponse.statusCode()}"
        }
        val uploadUrl = initResponse.headers().firstValue("Location").orElseThrow {
            IllegalStateException("Google Drive resumable upload did not return a Location header")
        }
        val uploadUri = URI(uploadUrl)
        require(uploadUri.scheme == "https" && uploadUri.host == "www.googleapis.com") {
            "Unexpected Google Drive upload host: ${uploadUri.host}"
        }

        val uploadRequest = HttpRequest.newBuilder(uploadUri)
            .timeout(Duration.ofMinutes(45))
            .header("Content-Type", safeType)
            .PUT(HttpRequest.BodyPublishers.ofFile(file.toPath()))
            .build()
        val uploadResponse = client.send(uploadRequest, HttpResponse.BodyHandlers.ofString())
        require(uploadResponse.statusCode() in 200..299) {
            "Google Drive upload returned HTTP ${uploadResponse.statusCode()}"
        }
        return parseDriveFile(catalogJson.parseToJsonElement(uploadResponse.body()).jsonObject)
    }

    fun openDownload(fileId: String, rangeHeader: String? = null): HttpResponse<InputStream> {
        require(driveIdPattern.matches(fileId)) { "Invalid Google Drive file ID" }
        val uri = URI("https://www.googleapis.com/drive/v3/files/$fileId?alt=media")
        val builder = HttpRequest.newBuilder(uri)
            .timeout(Duration.ofMinutes(30))
            .header("Authorization", "Bearer ${accessToken()}")
            .GET()
        if (!rangeHeader.isNullOrBlank() && Regex("^bytes=\\d*-\\d*$").matches(rangeHeader.trim())) {
            builder.header("Range", rangeHeader.trim())
        }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream())
    }

    fun downloadUrlFor(sha256: String): String {
        val hash = sha256.lowercase()
        require(sha256KeyPattern.matches(hash)) { "Invalid SHA-256 download key" }
        return "${config.downloadBaseUrl}/$hash"
    }

    private fun parseDriveFile(obj: JsonObject): GoogleDriveFile = GoogleDriveFile(
        id = obj["id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        name = obj["name"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        size = obj["size"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L,
        sha256Checksum = obj["sha256Checksum"]?.jsonPrimitive?.contentOrNull.orEmpty().lowercase(),
        mimeType = obj["mimeType"]?.jsonPrimitive?.contentOrNull.orEmpty().ifBlank { "application/octet-stream" }
    )
}

fun Route.installDownloadProxy(manifest: DownloadManifest, driveClient: GoogleDriveClient?) {
    get("/dl-manifest.json") {
        call.respond(manifest)
    }
    get("/dl/{key}") {
        val key = call.parameters["key"]?.lowercase().orEmpty()
        if (!sha256KeyPattern.matches(key)) {
            call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Invalid download key"))
            return@get
        }
        val entry = manifest.entries[key]
        if (entry == null) {
            call.respond(HttpStatusCode.NotFound, mapOf("error" to "File not found in verified manifest"))
            return@get
        }
        if (driveClient == null) {
            call.respond(HttpStatusCode.ServiceUnavailable, mapOf("error" to "Google Drive storage is not configured on this server"))
            return@get
        }
        val range = call.request.header(HttpHeaders.Range)
        val upstream = driveClient.openDownload(entry.driveFileId, range)
        val status = upstream.statusCode()
        if (status !in setOf(200, 206)) {
            upstream.body().close()
            call.respond(HttpStatusCode.BadGateway, mapOf("error" to "Upstream storage returned HTTP $status"))
            return@get
        }
        call.response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"${entry.fileName}\"")
        call.response.header(HttpHeaders.AcceptRanges, "bytes")
        call.response.header(HttpHeaders.CacheControl, "public, max-age=31536000, immutable")
        call.response.header("X-Content-Type-Options", "nosniff")
        upstream.headers().firstValue("Content-Length").ifPresent { call.response.header(HttpHeaders.ContentLength, it) }
        upstream.headers().firstValue("Content-Range").ifPresent { call.response.header(HttpHeaders.ContentRange, it) }
        val contentType = runCatching { ContentType.parse(entry.contentType) }.getOrDefault(ContentType.Application.OctetStream)
        val responseStatus = if (status == 206) HttpStatusCode.PartialContent else HttpStatusCode.OK
        call.respondOutputStream(contentType = contentType, status = responseStatus) {
            upstream.body().use { input ->
                input.copyTo(this, bufferSize = 64 * 1024)
            }
        }
    }
}

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import org.jsoup.Jsoup
import java.io.File
import java.io.InputStream
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private const val DRIVE_ROOT = "1LuJlDJ37bZuQDFDIwAXzOE7FHwJoLPul"
private const val DRIVE_TARGET = "QinFrance/KosherHub"
internal const val DRIVE_PART_BYTES = 1_900_000_000L
private const val DRIVE_MAX_BYTES = 8L * 1024 * 1024 * 1024
private val driveId = Regex("[A-Za-z0-9_-]{10,100}")
private val driveSha = Regex("[a-f0-9]{64}")
private val driveDevices = mapOf("cat_s22_flip" to "cat-s22-flip", "f21_pro" to "f21-pro", "nokia_800_tough" to "nokia-800-tough", "nokia_3210_4g" to "nokia-3210-4g", "qin_1s" to "qin-1s", "qin_f21_pro_plus_(unisoc_t310)" to "f21-pro-plus-unisoc-t310", "tcl_flip_2" to "tcl-flip-2", "tiq_mini_m5" to "tiq-mini-m5", "vortex_v3" to "vortex-v3")
private val driveGoogleHosts = setOf("drive.google.com", "drive.usercontent.google.com")
private val driveGitHubDownloadHosts = setOf("github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com", "github-releases.githubusercontent.com")
private const val DRIVE_NOTICE = "Files from DietDroid's original archive, listed with its creator's permission. Original files, credits and distribution terms are retained. Compatibility and filtering claims remain those of their original authors."

@Serializable data class DriveArchiveFolder(val id: String, val path: String, val parentId: String = "")
@Serializable data class DriveArchiveFile(val id: String, val name: String, val path: String, val parentId: String, val bytes: Long, val modifiedAt: Long, val deviceId: String = "", val kind: String, val mimeType: String, val sourceUrl: String)
@Serializable data class DriveArchiveSource(val schemaVersion: Int = 1, val sourceFolderId: String = DRIVE_ROOT, val sourceUrl: String = "https://drive.google.com/drive/folders/$DRIVE_ROOT", val folders: List<DriveArchiveFolder>, val files: List<DriveArchiveFile>)
@Serializable data class DriveArchiveMirror(val file: DriveArchiveFile, val sha256: String, val bytes: Long, val mirrorUrl: String = "", val parts: List<DownloadPart> = emptyList(), val mirroredAt: String)
@Serializable data class DriveArchivePending(val id: String, val reason: String)
@Serializable data class DriveArchiveIndex(val schemaVersion: Int = 1, val repository: String = DRIVE_TARGET, val sourceFolderId: String = DRIVE_ROOT, val updated: String = "", val status: String = "not-requested", val mirrors: List<DriveArchiveMirror> = emptyList(), val pending: List<DriveArchivePending> = emptyList())
internal data class DrivePublicMetadata(val id: String, val name: String, val bytes: Long, val modifiedAt: Long)

internal fun driveArchiveKind(path: String): String {
    val lower = path.lowercase()
    val name = lower.substringAfterLast('/')
    return when {
        listOf(".txt", ".md", ".png", ".jpg", ".jpeg", ".pdf").any(name::endsWith) -> "guide"
        name.endsWith(".apk") -> "app"
        "/firmware/" in lower -> "firmware"
        else -> "tool"
    }
}
private fun driveText(value: JsonElement?): String = (value as? JsonPrimitive)?.contentOrNull.orEmpty()
private fun driveHash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
private fun driveSafeName(name: String): String = name.replace(Regex("[^A-Za-z0-9._-]"), "-").replace(Regex("\\.{2,}"), ".").trim('.', '-').take(120).ifBlank { "archive.bin" }
private fun driveOriginalUrl(id: String) = "https://drive.google.com/file/d/$id/view"

internal fun validateDriveSource(source: DriveArchiveSource) {
    require(source.schemaVersion == 1 && source.sourceFolderId == DRIVE_ROOT && source.sourceUrl == "https://drive.google.com/drive/folders/$DRIVE_ROOT") { "Only the reviewed DietDroid archive root is allowed" }
    require(source.folders.size in 1..500 && source.files.size <= 1000)
    require(source.folders.map { it.id }.distinct().size == source.folders.size && source.folders.map { it.path }.distinct().size == source.folders.size)
    val folders = source.folders.associateBy { it.id }
    require(folders[DRIVE_ROOT] == DriveArchiveFolder(DRIVE_ROOT, ""))
    source.folders.forEach { folder ->
        require(driveId.matches(folder.id) && folder.path.length <= 1500 && folder.path.split('/').none { it == ".." || it == "." || '\u0000' in it })
        if (folder.id != DRIVE_ROOT) {
            val parent = folders[folder.parentId] ?: error("Folder parent is outside the reviewed archive")
            require(folder.path.isNotBlank() && folder.path.substringBeforeLast('/', "") == parent.path)
            var current = folder
            val seen = mutableSetOf<String>()
            while (current.id != DRIVE_ROOT) {
                require(seen.add(current.id)) { "Folder ancestry contains a cycle" }
                current = folders[current.parentId] ?: error("Folder ancestry is not rooted in DietDroid")
            }
        }
    }
    require(source.files.map { it.id }.distinct().size == source.files.size)
    source.files.forEach { file ->
        // Drive names can include a slash. They are labels bound to file IDs; local and
        // release filenames are independently generated and sanitized before use.
        require(driveId.matches(file.id) && file.name.isNotBlank() && file.name.length <= 500 &&
            file.name.none { it.isISOControl() || it == '\\' } &&
            file.name.split('/').none { it.isBlank() || it in setOf(".", "..") }) { "Invalid Drive file label" }
        val parent = folders[file.parentId] ?: error("File parent is outside the reviewed archive")
        require(file.path == listOf(parent.path, file.name).filter(String::isNotBlank).joinToString("/"))
        require(file.bytes in 1..DRIVE_MAX_BYTES && file.modifiedAt > 0 && file.sourceUrl == driveOriginalUrl(file.id))
        require(file.deviceId == driveDevices[file.path.substringBefore('/')].orEmpty() && file.kind == driveArchiveKind(file.path))
        require(file.kind in setOf("firmware", "tool", "guide", "app") && file.mimeType.isNotBlank() && !file.mimeType.contains("html", true))
    }
}
internal fun loadDriveSource(path: File = File("data/dietdroid-drive.json")): DriveArchiveSource = catalogJson.decodeFromString<DriveArchiveSource>(path.readText()).also(::validateDriveSource)

/** Decode a JavaScript string literal as data, then parse its JSON. Never evaluate page scripts. */
internal fun driveFolderRows(html: String): List<JsonArray> {
    require(html.length <= 8_000_000)
    val match = Regex("window\\['_DRIVE_ivd'\\]\\s*=\\s*'((?:\\\\.|[^'])*)'").find(html)
        ?: error("The public Drive folder listing is unavailable")
    val raw = match.groupValues[1]
    val decoded = StringBuilder()
    var i = 0
    while (i < raw.length) {
        val char = raw[i++]
        if (char != '\\') { decoded.append(char); continue }
        require(i < raw.length)
        when (val escape = raw[i++]) {
            '\\', '\'', '"', '/' -> decoded.append(escape)
            'n' -> decoded.append('\n'); 'r' -> decoded.append('\r'); 't' -> decoded.append('\t')
            'b' -> decoded.append('\b'); 'f' -> decoded.append('\u000c')
            'x', 'u' -> {
                val length = if (escape == 'x') 2 else 4
                require(i + length <= raw.length)
                decoded.append(raw.substring(i, i + length).toInt(16).toChar()); i += length
            }
            else -> error("Unsupported Drive listing escape")
        }
    }
    val payload = catalogJson.parseToJsonElement(decoded.toString()).jsonArray
    require(payload.size >= 4 && payload.subList(1, 4).all { it is JsonNull }) { "Drive folder pagination requires a fresh reviewed inventory" }
    val rows = payload[0].takeUnless { it is JsonNull }?.jsonArray.orEmpty()
    require(rows.size < 50) { "Drive folder pagination requires a fresh reviewed inventory" }
    return rows.map { it.jsonArray }
}
internal fun driveMetadataFromFolder(html: String, file: DriveArchiveFile): DrivePublicMetadata {
    val row = driveFolderRows(html).singleOrNull { driveText(it.getOrNull(0)) == file.id } ?: error("Reviewed file is no longer in its public parent folder")
    return DrivePublicMetadata(driveText(row[0]), driveText(row[2]), row[13].jsonPrimitive.long, row[10].jsonPrimitive.long)
}
internal fun driveDownloadConfirmation(html: String, expectedId: String): URI {
    require(html.length <= 64_000 && driveId.matches(expectedId))
    val form = Jsoup.parse(html).select("form").singleOrNull { it.attr("action") == "https://drive.usercontent.google.com/download" }
        ?: error("Public Drive download is unavailable or quota restricted")
    val inputs = form.select("input[name]")
    val allowed = setOf("id", "export", "confirm", "uuid")
    require(inputs.all { it.attr("name") in allowed } && inputs.map { it.attr("name") }.distinct().size == inputs.size)
    val fields = inputs.associate { it.attr("name") to it.attr("value") }
    require(fields["id"] == expectedId && fields["export"] == "download" && fields["confirm"] == "t")
    require(fields["uuid"]?.matches(Regex("[A-Za-z0-9_-]{1,160}")) == true)
    return URI("https://drive.usercontent.google.com/download?" + fields.entries.joinToString("&") { (key, value) -> "$key=${URLEncoder.encode(value, StandardCharsets.UTF_8)}" })
}

internal fun driveHttpBuilder(uri: URI, token: String = "", authenticated: Boolean = false): HttpRequest.Builder {
    require(uri.scheme == "https" && uri.userInfo == null && uri.port == -1 && uri.fragment == null)
    require(uri.host in driveGoogleHosts + driveGitHubDownloadHosts + setOf("api.github.com", "uploads.github.com"))
    val builder = HttpRequest.newBuilder(uri).timeout(Duration.ofMinutes(40)).header("User-Agent", "JHub-DietDroid-archive/1.0")
    if (authenticated) {
        require(uri.host in setOf("api.github.com", "uploads.github.com") && uri.rawPath.startsWith("/repos/$DRIVE_TARGET/")) { "Credentials may only target the JHub repository API" }
        require('%' !in uri.rawPath && uri.rawPath.split('/').none { it == "." || it == ".." || '\\' in it })
        require(token.isNotBlank())
        builder.header("Authorization", "Bearer $token").header("X-GitHub-Api-Version", "2022-11-28")
    }
    return builder
}
internal fun copyDriveBytes(input: InputStream, destination: File, expectedBytes: Long): CheckedTransfer {
    require(expectedBytes in 1..DRIVE_MAX_BYTES)
    val digest = MessageDigest.getInstance("SHA-256")
    var count = 0L
    destination.outputStream().buffered().use { output ->
        val buffer = ByteArray(256 * 1024)
        var first = true
        while (true) {
            val read = input.read(buffer); if (read < 0) break; if (read == 0) continue
            if (first) {
                val prefix = buffer.copyOfRange(0, minOf(read, 512)).toString(StandardCharsets.UTF_8).trimStart().lowercase()
                require(!prefix.startsWith("<!doctype html") && !prefix.startsWith("<html")) { "Drive returned an HTML error rather than the reviewed file" }
                first = false
            }
            count += read
            require(count <= expectedBytes) { "Download exceeds the reviewed byte count" }
            digest.update(buffer, 0, read); output.write(buffer, 0, read)
        }
    }
    require(count == expectedBytes) { "Download size differs from the reviewed file" }
    return CheckedTransfer(count, digest.digest().joinToString("") { "%02x".format(it) })
}
private fun validDriveMirror(mirror: DriveArchiveMirror): Boolean = runCatching {
    require(mirror.bytes == mirror.file.bytes && driveSha.matches(mirror.sha256))
    fun own(url: String) {
        val uri = URI(url)
        require(uri.scheme == "https" && uri.host == "github.com" && uri.userInfo == null && uri.port == -1 && uri.rawQuery == null && uri.fragment == null && uri.rawPath.startsWith("/$DRIVE_TARGET/releases/download/"))
    }
    if (mirror.parts.isEmpty()) { require(mirror.bytes <= MAX_RELEASE_ASSET_BYTES); own(mirror.mirrorUrl) }
    else {
        require(mirror.mirrorUrl.isBlank() && mirror.parts.size >= 2 && mirror.parts.sumOf { it.bytes } == mirror.bytes)
        require(mirror.parts.map { it.name }.distinct().size == mirror.parts.size)
        mirror.parts.forEach { require(it.bytes in 1..DRIVE_PART_BYTES && driveSha.matches(it.sha256) && it.name.isNotBlank()); own(it.url) }
    }
    Instant.parse(mirror.mirroredAt)
    true
}.getOrDefault(false)

internal interface DriveArchiveTransport {
    fun metadata(file: DriveArchiveFile): DrivePublicMetadata
    fun download(file: DriveArchiveFile, destination: File): CheckedTransfer
    fun upload(file: DriveArchiveFile, assetName: String, data: File, checked: CheckedTransfer): String
}
internal fun mirrorDriveFile(file: DriveArchiveFile, transport: DriveArchiveTransport, existing: List<DriveArchiveMirror> = emptyList(), partBytes: Long = DRIVE_PART_BYTES): DriveArchiveMirror {
    require(partBytes in 1..DRIVE_PART_BYTES)
    fun checkSource() { require(transport.metadata(file) == DrivePublicMetadata(file.id, file.name, file.bytes, file.modifiedAt)) { "Drive file changed; review a fresh inventory before transferring it" } }
    checkSource()
    val temporary = Files.createTempFile("jhub-drive-original-", ".download").toFile()
    try {
        val checked = transport.download(file, temporary)
        require(checked.bytes == file.bytes && temporary.length() == file.bytes && driveSha.matches(checked.sha256))
        checkSource()
        val duplicate = existing.firstOrNull { it.bytes == checked.bytes && it.sha256 == checked.sha256 && validDriveMirror(it) }
        if (duplicate != null) return duplicate.copy(file = file, mirroredAt = Instant.now().toString())
        val split = file.bytes > MAX_RELEASE_ASSET_BYTES || (partBytes != DRIVE_PART_BYTES && file.bytes > partBytes)
        val mirror = if (!split) {
            val name = "${checked.sha256}--${driveSafeName(file.name)}"
            val url = transport.upload(file, name, temporary, checked)
            DriveArchiveMirror(file, checked.sha256, checked.bytes, url, mirroredAt = Instant.now().toString())
        } else {
            val parts = mutableListOf<DownloadPart>()
            temporary.inputStream().buffered().use { input ->
                var remaining = file.bytes
                var partNumber = 1
                while (remaining > 0) {
                    val length = minOf(remaining, partBytes)
                    val part = Files.createTempFile("jhub-drive-part-", ".download").toFile()
                    try {
                        val digest = MessageDigest.getInstance("SHA-256")
                        part.outputStream().buffered().use { output ->
                            val buffer = ByteArray(256 * 1024); var left = length
                            while (left > 0) {
                                val read = input.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt()); require(read > 0)
                                digest.update(buffer, 0, read); output.write(buffer, 0, read); left -= read
                            }
                        }
                        val hash = digest.digest().joinToString("") { "%02x".format(it) }
                        val name = "$hash--${driveSafeName(file.name)}.part${partNumber.toString().padStart(3, '0')}"
                        val url = transport.upload(file, name, part, CheckedTransfer(length, hash))
                        parts += DownloadPart(name, url, length, hash)
                    } finally { part.delete() }
                    remaining -= length; partNumber++
                }
                require(input.read() == -1)
            }
            DriveArchiveMirror(file, checked.sha256, checked.bytes, parts = parts, mirroredAt = Instant.now().toString())
        }
        checkSource()
        require(validDriveMirror(mirror))
        return mirror
    } finally { temporary.delete() }
}

internal fun applyDriveArchive(catalog: Catalog, source: DriveArchiveSource, mirrors: List<DriveArchiveMirror>): Catalog {
    validateDriveSource(source)
    // The reviewed manifest supplies the public listing. A previous backup is preferred only
    // when it describes this exact manifest revision, never a different cached version.
    val currentFiles = source.files.associateBy { it.id }
    val latest = mirrors.filter { currentFiles[it.file.id] == it.file && validDriveMirror(it) }.sortedBy { it.mirroredAt }.associateBy { it.file.id }
    var result = catalog
    val newDevices = listOf("qin_1s" to Triple("qin-1s", "Qin 1s", "Qin"), "vortex_v3" to Triple("vortex-v3", "Vortex V3", "Vortex"))
    newDevices.forEach { (path, details) ->
        if (result.devices.none { it.id == details.first } && source.files.any { it.deviceId == details.first }) {
            val folder = source.folders.single { it.path == path }
            result = result.copy(devices = result.devices + Device(details.first, details.second, details.third, "unknown", "Phone resources preserved from the DietDroid archive. Match the exact device and hardware revision before using firmware.", "https://drive.google.com/drive/folders/${folder.id}", subtitle = "DietDroid archive", icon = "phone"))
        }
    }
    source.files.forEach { file ->
        val mirror = latest[file.id]
        val notes = "$DRIVE_NOTICE\n\nArchive path: ${file.path}\nOriginal file: ${file.name}\nSource size: ${file.bytes} bytes" +
            if (mirror == null) "\n\nAvailable from the original public Drive source. This file has not been copied to JHub." else
                "\nVerified backup SHA-256: ${mirror.sha256}" + if (mirror.parts.isNotEmpty()) "\n\nDownload every part and join them in the displayed order to reconstruct ${file.name} byte for byte. Verify the reconstructed file's SHA-256 before using it." else ""
        if (file.deviceId.isBlank()) {
            val originalDownload = "https://drive.google.com/uc?export=download&id=${file.id}"
            val entry = ContentEntry(id = "dietdroid-drive-${file.id.lowercase()}", title = file.name, section = "tools", summary = "DietDroid archive", body = notes, url = file.sourceUrl, source = "DietDroid", downloadUrl = mirror?.mirrorUrl ?: originalDownload, sha256 = mirror?.sha256.orEmpty(), bytes = file.bytes, downloadParts = mirror?.parts.orEmpty(), license = "Original terms retained", notes = notes)
            result = result.copy(entries = result.entries.filterNot { it.id == entry.id } + entry)
        } else result = result.copy(devices = result.devices.map { device ->
            if (device.id != file.deviceId) device else {
                val resource = Resource(title = file.name, url = file.sourceUrl, kind = file.kind, source = "DietDroid", license = "Original terms retained", mirrorUrl = mirror?.mirrorUrl.orEmpty(), sha256 = mirror?.sha256.orEmpty(), notes = notes, sourceUrl = file.sourceUrl, bytes = file.bytes, downloadParts = mirror?.parts.orEmpty())
                val index = device.resources.indexOfFirst { it.url == file.sourceUrl }
                device.copy(resources = if (index < 0) device.resources + resource else device.resources.mapIndexed { i, old -> if (i == index) resource else old })
            }
        })
    }
    return result
}
fun mergeDriveArchive(catalog: Catalog): Catalog {
    val sourceFile = File("data/dietdroid-drive.json")
    if (!sourceFile.exists()) return catalog
    val source = loadDriveSource(sourceFile)
    val indexFile = File("data/dietdroid-drive-mirrors.json")
    val index = if (indexFile.exists()) catalogJson.decodeFromString<DriveArchiveIndex>(indexFile.readText()) else DriveArchiveIndex()
    require(index.schemaVersion == 1 && index.repository == DRIVE_TARGET && index.sourceFolderId == DRIVE_ROOT)
    return applyDriveArchive(catalog, source, index.mirrors)
}

private class PublicDriveTransport(private val token: String) : DriveArchiveTransport {
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).followRedirects(HttpClient.Redirect.NEVER).build()
    private val releases = mutableMapOf<String, JsonObject>()
    private fun getFollowing(start: URI, hosts: Set<String>): HttpResponse<InputStream> {
        var uri = start
        repeat(9) {
            require(uri.host in hosts && uri.scheme == "https" && uri.userInfo == null && uri.port == -1 && uri.fragment == null)
            val response = client.send(driveHttpBuilder(uri).GET().build(), HttpResponse.BodyHandlers.ofInputStream())
            if (response.statusCode() in setOf(301, 302, 303, 307, 308)) {
                response.body().close(); uri = uri.resolve(response.headers().firstValue("Location").orElseThrow())
            } else return response
        }
        error("Too many archive download redirects")
    }
    private fun bounded(input: InputStream, maximum: Int): String = input.use { val bytes = it.readNBytes(maximum + 1); require(bytes.size <= maximum) { "Metadata response exceeds its limit" }; bytes.toString(StandardCharsets.UTF_8) }
    override fun metadata(file: DriveArchiveFile): DrivePublicMetadata {
        val response = getFollowing(URI("https://drive.google.com/drive/folders/${file.parentId}"), driveGoogleHosts)
        require(response.statusCode() == 200) { response.body().close(); "Public Drive listing unavailable (HTTP ${response.statusCode()})" }
        return driveMetadataFromFolder(bounded(response.body(), 8_000_000), file)
    }
    override fun download(file: DriveArchiveFile, destination: File): CheckedTransfer {
        var response = getFollowing(URI("https://drive.google.com/uc?export=download&id=${file.id}"), driveGoogleHosts)
        if (response.statusCode() == 200 && response.headers().firstValue("Content-Type").orElse("").contains("text/html", true)) {
            val confirmation = driveDownloadConfirmation(bounded(response.body(), 64_000), file.id)
            response = getFollowing(confirmation, driveGoogleHosts)
        }
        require(response.statusCode() == 200) { response.body().close(); "Public Drive download unavailable (HTTP ${response.statusCode()})" }
        require(!response.headers().firstValue("Content-Type").orElse("").contains("html", true)) { response.body().close(); "Drive returned an access or quota page instead of a file" }
        response.headers().firstValue("Content-Length").orElse("").toLongOrNull()?.let { expected -> require(expected == file.bytes) { response.body().close(); "Drive content length changed" } }
        val input = response.body()
        val timer = Executors.newSingleThreadScheduledExecutor { runnable -> Thread(runnable, "drive-transfer-timeout").apply { isDaemon = true } }
        val deadline = timer.schedule({ input.close() }, 40, TimeUnit.MINUTES)
        try { return input.use { copyDriveBytes(it, destination, file.bytes) } }
        finally { deadline.cancel(false); timer.shutdownNow() }
    }
    private fun api(path: String, body: JsonObject? = null, missing: Boolean = false): JsonObject? {
        require(path.startsWith("/repos/$DRIVE_TARGET/") && !path.contains("..") && '%' !in path.substringBefore('?') && '#' !in path)
        val request = driveHttpBuilder(URI("https://api.github.com$path"), token, true).header("Accept", "application/vnd.github+json")
        if (body == null) request.GET() else request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString()))
        val response = client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream())
        if (missing && response.statusCode() == 404) { response.body().close(); return null }
        require(response.statusCode() in 200..299) { response.body().close(); "Target GitHub API unavailable (HTTP ${response.statusCode()})" }
        return catalogJson.parseToJsonElement(bounded(response.body(), 2_000_000)).jsonObject
    }
    override fun upload(file: DriveArchiveFile, assetName: String, data: File, checked: CheckedTransfer): String {
        require(data.length() == checked.bytes && checked.bytes in 1..MAX_RELEASE_ASSET_BYTES && driveSha.matches(checked.sha256))
        val tag = "dietdroid-drive-${file.id}"
        var release = releases.getOrPut(tag) {
            api("/repos/$DRIVE_TARGET/releases/tags/$tag", missing = true) ?: api("/repos/$DRIVE_TARGET/releases", buildJsonObject {
                put("tag_name", tag); put("target_commitish", "main"); put("name", "DietDroid · ${file.name.take(150)}")
                put("body", "$DRIVE_NOTICE\n\nSource: ${file.sourceUrl}\nArchive path: ${file.path}\nOriginal bytes: ${file.bytes}\n\nLarge files are stored in ordered byte-preserving parts. Full-file and part SHA-256 values are recorded at https://github.com/$DRIVE_TARGET/blob/main/data/dietdroid-drive-mirrors.json . Join every part in order and verify the full hash before use.")
                put("draft", false); put("prerelease", false); put("make_latest", "false")
            })!!
        }
        val releaseId = release["id"]!!.jsonPrimitive.long.also { require(it > 0) }
        val assets = release["assets"]?.jsonArray.orEmpty().toMutableList()
        val found = assets.map { it.jsonObject }.singleOrNull { driveText(it["name"]) == assetName }
        val uploaded = found ?: run {
            val url = URI("https://uploads.github.com/repos/$DRIVE_TARGET/releases/$releaseId/assets?name=${URLEncoder.encode(assetName, StandardCharsets.UTF_8)}")
            val request = driveHttpBuilder(url, token, true).header("Content-Type", "application/octet-stream").header("Accept", "application/vnd.github+json").POST(HttpRequest.BodyPublishers.ofFile(data.toPath())).build()
            val response = client.send(request, HttpResponse.BodyHandlers.ofInputStream())
            require(response.statusCode() == 201) { response.body().close(); "Target upload unavailable (HTTP ${response.statusCode()}); existing assets were not overwritten" }
            catalogJson.parseToJsonElement(bounded(response.body(), 1_000_000)).jsonObject.also { assets += it; release = JsonObject(release + ("assets" to JsonArray(assets))); releases[tag] = release }
        }
        require(driveText(uploaded["name"]) == assetName && uploaded["size"]?.jsonPrimitive?.longOrNull == checked.bytes && driveText(uploaded["state"]) == "uploaded")
        val target = driveText(uploaded["browser_download_url"])
        val uri = URI(target)
        require(uri.scheme == "https" && uri.host == "github.com" && uri.rawPath == "/$DRIVE_TARGET/releases/download/$tag/$assetName" && uri.userInfo == null && uri.port == -1 && uri.rawQuery == null && uri.fragment == null)
        val digest = driveText(uploaded["digest"])
        if (digest.isNotBlank()) require(releaseDigest(digest) == checked.sha256) { "Target upload SHA-256 mismatch" }
        else {
            // A content-addressed name alone is insufficient evidence for an old asset without an API digest.
            val response = getFollowing(uri, driveGitHubDownloadHosts)
            require(response.statusCode() == 200) { response.body().close(); "Target verification download failed" }
            val actual = response.body().use { input ->
                val hash = MessageDigest.getInstance("SHA-256"); var count = 0L
                val buffer = ByteArray(256 * 1024)
                while (true) {
                    val read = input.read(buffer); if (read < 0) break; if (read == 0) continue
                    count += read; require(count <= checked.bytes); hash.update(buffer, 0, read)
                }
                require(count == checked.bytes)
                hash.digest().joinToString("") { "%02x".format(it) }
            }
            require(actual == checked.sha256) { "Target verification SHA-256 mismatch" }
        }
        return target
    }
}

fun mirrorDriveArchive() {
    val source = loadDriveSource()
    val indexFile = File("data/dietdroid-drive-mirrors.json")
    val previous = if (indexFile.exists()) catalogJson.decodeFromString<DriveArchiveIndex>(indexFile.readText()) else DriveArchiveIndex()
    require(previous.schemaVersion == 1 && previous.repository == DRIVE_TARGET && previous.sourceFolderId == DRIVE_ROOT)
    val token = System.getenv("GITHUB_TOKEN").orEmpty()
    require(System.getenv("GITHUB_REPOSITORY") == DRIVE_TARGET && token.isNotBlank()) { "Archive transfer must use the target repository's scoped workflow token" }
    val transport = PublicDriveTransport(token)
    // Previously verified own-release assets are only reused after reading the entire Drive file
    // and matching its actual SHA-256 and byte count. Source names alone never establish equality.
    val firmwareFile = File("data/firmware-mirrors.json")
    val firmware = if (firmwareFile.exists()) catalogJson.decodeFromString<FirmwareMirrorIndex>(firmwareFile.readText()).also {
        require(it.repository == DRIVE_TARGET)
    }.assets else emptyList()
    val mirrors = previous.mirrors.filter(::validDriveMirror).toMutableList()
    val pending = source.files.filter { file -> mirrors.none { it.file == file } }.associate { it.id to DriveArchivePending(it.id, "Awaiting verified transfer") }.toMutableMap()
    fun checkpoint() {
        val complete = source.files.all { file -> mirrors.any { it.file == file && validDriveMirror(it) } }
        val result = DriveArchiveIndex(updated = Instant.now().toString(), status = if (complete) "complete" else "partial", mirrors = mirrors, pending = pending.values.toList())
        indexFile.parentFile.mkdirs()
        val temporary = File(indexFile.parentFile, "dietdroid-drive-mirrors.json.tmp")
        temporary.writeText(catalogJson.encodeToString(DriveArchiveIndex.serializer(), result))
        Files.move(temporary.toPath(), indexFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }
    checkpoint()
    // Small files first provide useful verified results and documentation before large firmware transfers.
    source.files.sortedBy { it.bytes }.forEach { file ->
        if (mirrors.any { it.file == file && validDriveMirror(it) }) return@forEach
        try {
            val space = Files.getFileStore(File(System.getProperty("java.io.tmpdir")).toPath()).usableSpace
            require(space > file.bytes + minOf(file.bytes, DRIVE_PART_BYTES) + 256L * 1024 * 1024) { "Insufficient temporary disk space for this original and one upload part" }
            val existingFirmware = firmware.filter { it.bytes == file.bytes && driveSha.matches(it.sha256) }.map { asset ->
                DriveArchiveMirror(file, asset.sha256, asset.bytes, asset.mirrorUrl, mirroredAt = asset.mirroredAt)
            }.filter(::validDriveMirror)
            val mirror = mirrorDriveFile(file, transport, mirrors + existingFirmware)
            mirrors += mirror; pending.remove(file.id)
            println("Verified archive file ${file.id}: ${file.bytes} bytes, ${mirror.parts.size} parts, SHA-256 ${mirror.sha256}")
        } catch (error: Exception) {
            val message = error.message.orEmpty().replace(Regex("https?://\\S+"), "[source URL]").take(240).ifBlank { "Transfer needs another attempt" }
            pending[file.id] = DriveArchivePending(file.id, message)
            System.err.println("Archive file ${file.id} remains pending: $message")
        }
        checkpoint()
    }
    checkpoint()
    println("DietDroid archive: ${source.files.count { file -> mirrors.any { it.file == file && validDriveMirror(it) } }}/${source.files.size} current files verified and hosted; ${pending.size} pending.")
}

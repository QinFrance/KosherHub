import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private const val CONTRIBUTION_REPOSITORY = "QinFrance/KosherHub"
private val contributionRepositoryPattern = Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")
private val contributionHashPattern = Regex("[a-f0-9]{64}")
private val contributionDownloadHosts = setOf("github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com", "github-releases.githubusercontent.com", "codeload.github.com")

/** Only records reviewed and merged into main are read by the publication workflow. */
@Serializable data class ContributionRecord(
    val schemaVersion: Int = 1,
    val issue: Int,
    val issueUrl: String,
    val bodySha256: String,
    val kind: String,
    val request: String,
    val entryId: String,
    val deviceId: String = "",
    val replacesUrl: String = "",
    val name: String,
    val description: String,
    val version: String,
    val repository: String,
    val sourceUrl: String,
    val downloadUrl: String,
    val assetId: Long,
    val assetName: String,
    val assetUpdatedAt: String,
    val bytes: Long,
    val sha256: String = "",
    val license: String,
    val redistribution: String,
    val compatibility: String,
    val installation: String,
    val releasesAfter: String = ""
)

@Serializable data class ContributionMirror(
    val record: ContributionRecord,
    val mirrorUrl: String,
    val sha256: String,
    val bytes: Long,
    val mirroredAt: String,
    val sourceArchive: String = "",
    val sourceSha256: String = "",
    val sourceBytes: Long = 0
)
@Serializable data class ContributionPending(val issue: Int, val bodySha256: String, val reason: String)
@Serializable data class ContributionMirrorIndex(
    val schemaVersion: Int = 1,
    val repository: String = CONTRIBUTION_REPOSITORY,
    val updated: String = "",
    val mirrors: List<ContributionMirror> = emptyList(),
    val pending: List<ContributionPending> = emptyList()
)
internal data class ContributionReleaseLocation(val repository: String, val tag: String, val asset: String)

internal fun contributionBodyHash(body: String): String = MessageDigest.getInstance("SHA-256")
    .digest(body.toByteArray(StandardCharsets.UTF_8)).joinToString("") { "%02x".format(it) }

internal fun contributionReleaseLocation(url: String): ContributionReleaseLocation {
    val uri = URI(url)
    require(uri.scheme == "https" && uri.host == "github.com" && uri.port == -1 && uri.userInfo == null && uri.rawQuery == null && uri.fragment == null) { "Use an exact public GitHub release asset URL" }
    val parts = uri.rawPath.split('/')
    require(parts.size == 7 && parts[0].isEmpty() && parts[3] == "releases" && parts[4] == "download") { "Use a tagged GitHub release download, not latest or a repository page" }
    fun decode(value: String): String = URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8)
    val repo = "${parts[1]}/${parts[2]}"
    require(contributionRepositoryPattern.matches(repo) && parts[1] !in setOf(".", "..") && parts[2] !in setOf(".", ".."))
    val tag = decode(parts[5]); val asset = decode(parts[6])
    require(listOf(tag, asset).all { it.isNotBlank() && it.length <= 250 && it.none { char -> char.isISOControl() || char in setOf('/', '\\') } && it !in setOf(".", "..") }) { "Invalid release tag or asset filename" }
    return ContributionReleaseLocation(repo, tag, asset)
}

internal fun validateContributionRecord(record: ContributionRecord) {
    require(record.schemaVersion == 1 && record.issue > 0)
    require(record.issueUrl == "https://github.com/$CONTRIBUTION_REPOSITORY/issues/${record.issue}")
    require(contributionHashPattern.matches(record.bodySha256))
    require(record.kind in setOf("app", "rom") && record.request in setOf("add", "update"))
    if (record.releasesAfter.isNotBlank()) {
        require(record.kind == "rom")
        Instant.parse(record.releasesAfter)
    }
    require(Regex("[a-z0-9][a-z0-9._-]{0,99}").matches(record.entryId))
    val location = contributionReleaseLocation(record.downloadUrl)
    require(location.repository.equals(record.repository, true) && location.asset == record.assetName)
    require(record.assetId > 0 && record.bytes in 1..MAX_RELEASE_ASSET_BYTES && record.assetUpdatedAt.isNotBlank())
    Instant.parse(record.assetUpdatedAt)
    require(record.sha256.isEmpty() || contributionHashPattern.matches(record.sha256))
    require(listOf(record.name, record.description, record.version, record.license, record.redistribution, record.compatibility, record.installation).all { it.isNotBlank() && it.length <= 12_000 && '\u0000' !in it })
    val source = URI(record.sourceUrl)
    require(source.scheme == "https" && source.host != null && source.userInfo == null && source.port == -1 && source.fragment == null && source.rawQuery == null) { "Source evidence must be a public HTTPS URL without credentials or query parameters" }
    if (record.kind == "app") {
        require(record.assetName.endsWith(".apk", true)) { "An app contribution must identify an APK" }
        require(record.bytes <= COMMUNITY_MAX_BYTES) { "APK inspection supports files up to 512 MiB" }
    }
    else {
        require(Regex("[a-z0-9][a-z0-9._-]{0,99}").matches(record.deviceId))
        require(record.assetName.substringAfterLast('.', "").lowercase() in setOf("zip", "img", "bin", "gz", "xz", "7z", "tar", "tgz"))
        if (record.request == "update") require(record.replacesUrl.isNotBlank())
    }
}

private fun copyleftSource(record: ContributionRecord): String? {
    if (record.kind != "app" || !Regex("(^|[^A-Z])(A?GPL|LGPL)|general\\s+public\\s+licen[cs]e|lesser\\s+general\\s+public\\s+licen[cs]e|affero", RegexOption.IGNORE_CASE).containsMatchIn(record.license)) return null
    val uri = URI(record.sourceUrl)
    require(uri.host == "github.com" && Regex("^/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+/archive/[a-fA-F0-9]{40}\\.tar\\.gz$").matches(uri.rawPath)) {
        "Copyleft app needs an exact commit-pinned corresponding-source archive and maintainer source review"
    }
    return record.sourceUrl
}

internal fun loadContributionRecords(directory: File = File("data/contributions")): List<ContributionRecord> {
    if (!directory.exists()) return emptyList()
    val records = directory.listFiles().orEmpty().filter { it.isFile && it.extension == "json" }.map { file ->
        require(file.length() <= 100_000) { "Contribution metadata is too large" }
        val record = catalogJson.decodeFromString<ContributionRecord>(file.readText())
        validateContributionRecord(record)
        require(file.name == "issue-${record.issue}.json") { "Contribution filename must match its issue" }
        record
    }
    require(records.map { it.issue }.distinct().size == records.size)
    return records.sortedBy { it.issue }
}

private fun validMirror(mirror: ContributionMirror): Boolean = runCatching {
    validateContributionRecord(mirror.record)
    require(mirror.bytes == mirror.record.bytes && contributionHashPattern.matches(mirror.sha256))
    require(mirror.record.sha256.isEmpty() || mirror.sha256 == mirror.record.sha256)
    require(contributionReleaseLocation(mirror.mirrorUrl).repository == CONTRIBUTION_REPOSITORY)
    if (copyleftSource(mirror.record) != null) {
        require(contributionReleaseLocation(mirror.sourceArchive).repository == CONTRIBUTION_REPOSITORY)
        require(contributionHashPattern.matches(mirror.sourceSha256) && mirror.sourceBytes > 0)
    }
    true
}.getOrDefault(false)

/** Prior successful revisions remain visible when a newer revision has not transferred yet. */
internal fun applyContributionMirrors(catalog: Catalog, records: List<ContributionRecord>, mirrors: List<ContributionMirror>): Catalog {
    val activeIssues = records.map { it.issue }.toSet()
    var result = catalog
    mirrors.filter { it.record.issue in activeIssues && validMirror(it) }.sortedWith(compareBy({ it.mirroredAt }, { it.record.issue })).forEach { mirror ->
        val record = mirror.record
        val notes = listOf(record.description, "Compatibility: ${record.compatibility}", "Installation: ${record.installation}", "Redistribution: ${record.redistribution}", "Source: ${record.sourceUrl}", "Reviewed proposal: ${record.issueUrl}").joinToString("\n\n")
        if (record.kind == "app") {
            val existing = result.apps.find { it.id == record.entryId }
            if (record.request == "update" && existing == null) return@forEach
            if (record.request == "add" && existing != null && existing.source != "GitHub contributions") return@forEach
            val app = AppRecord(record.entryId, record.name, record.description, existing?.category ?: "Community", "https://github.com/${record.repository}", record.license,
                record.version, mirror.mirrorUrl, mirror.sourceArchive, mirror.sha256, mirror.bytes, "mirrored", notes,
                "GitHub contributions", record.sourceUrl, record.downloadUrl, existing?.iconUrl.orEmpty(), "apk", "https://github.com/$CONTRIBUTION_REPOSITORY/blob/main/data/contribution-mirrors.json")
            result = result.copy(apps = if (existing == null) result.apps + app else result.apps.map { if (it.id == record.entryId) app else it })
        } else {
            result = result.copy(devices = result.devices.map { device ->
                if (device.id != record.deviceId) return@map device
                val ownOriginal = device.resources.indexOfFirst { it.url == record.downloadUrl }
                val replacement = device.resources.indexOfFirst { it.url == record.replacesUrl }
                if (record.request == "update" && replacement < 0 && ownOriginal < 0) return@map device
                val resource = Resource(record.name, record.downloadUrl, "firmware", "GitHub contributions", record.license, mirror.mirrorUrl, mirror.sha256, notes, record.sourceUrl)
                val index = if (ownOriginal >= 0) ownOriginal else replacement
                device.copy(resources = if (index >= 0) device.resources.mapIndexed { i, item -> if (i == index) resource else item } else device.resources + resource)
            })
        }
    }
    return result
}

internal fun mergeContributions(catalog: Catalog, directory: File = File("data/contributions"), indexFile: File = File("data/contribution-mirrors.json")): Catalog {
    val records = loadContributionRecords(directory)
    val index = if (indexFile.exists()) catalogJson.decodeFromString<ContributionMirrorIndex>(indexFile.readText()) else ContributionMirrorIndex()
    require(index.schemaVersion == 1 && index.repository == CONTRIBUTION_REPOSITORY)
    return applyContributionMirrors(catalog, records, index.mirrors)
}

internal interface ContributionMirrorTransport {
    fun metadata(path: String): JsonObject
    fun download(url: String, destination: File, expectedBytes: Long, expectedSha256: String): CheckedTransfer
    fun inspect(record: ContributionRecord, file: File)
    fun upload(record: ContributionRecord, file: File, checked: CheckedTransfer, source: Boolean = false): String
}

internal fun mirrorContribution(record: ContributionRecord, transport: ContributionMirrorTransport): ContributionMirror {
    validateContributionRecord(record)
    val correspondingSource = copyleftSource(record)
    fun recheckReviewedMetadata() {
        val issue = transport.metadata("/repos/$CONTRIBUTION_REPOSITORY/issues/${record.issue}")
        require(contributionBodyHash(issue["body"]?.jsonPrimitive?.contentOrNull.orEmpty()) == record.bodySha256) { "Issue changed after review; merge a fresh proposal before publishing" }
        val repo = transport.metadata("/repos/${record.repository}")
        require(repo["private"]?.jsonPrimitive?.booleanOrNull == false && repo["full_name"]?.jsonPrimitive?.content.equals(record.repository, true)) { "Upstream repository identity changed" }
        val asset = transport.metadata("/repos/${record.repository}/releases/assets/${record.assetId}")
        fun value(name: String) = asset[name]?.jsonPrimitive?.contentOrNull.orEmpty()
        require(value("id").toLongOrNull() == record.assetId && value("name") == record.assetName && value("browser_download_url") == record.downloadUrl &&
            value("size").toLongOrNull() == record.bytes && value("updated_at") == record.assetUpdatedAt && value("state") == "uploaded") { "Upstream asset changed after review" }
        require(value("digest").let { if (it.isBlank()) "" else releaseDigest(it) } == record.sha256) { "Upstream asset digest changed after review" }
    }
    recheckReviewedMetadata()
    val temporary = Files.createTempFile("kosherhub-contribution-", ".download").toFile()
    var sourceFile: File? = null
    try {
        require(temporary.usableSpace > record.bytes + 512L * 1024 * 1024) { "Not enough temporary disk space for contribution" }
        val checked = transport.download(record.downloadUrl, temporary, record.bytes, record.sha256)
        require(checked.bytes == record.bytes && contributionHashPattern.matches(checked.sha256) && (record.sha256.isBlank() || checked.sha256 == record.sha256))
        transport.inspect(record, temporary)
        val sourceChecked = if (correspondingSource != null) {
            sourceFile = Files.createTempFile("kosherhub-contribution-source-", ".tar.gz").toFile()
            transport.download(correspondingSource, sourceFile!!, 0, "").also {
                require(it.bytes in 1..512L * 1024 * 1024 && contributionHashPattern.matches(it.sha256))
            }
        } else null
        // Both transfers can be slow. Recheck the issue and every frozen asset field again
        // after all downloads and immediately before any upload becomes public.
        recheckReviewedMetadata()
        val sourceUrl = if (sourceChecked != null) transport.upload(record, sourceFile!!, sourceChecked, true) else ""
        val url = transport.upload(record, temporary, checked)
        require(contributionReleaseLocation(url).repository == CONTRIBUTION_REPOSITORY)
        // Uploads can also be slow. Do not emit a catalog checkpoint if approval metadata changed.
        recheckReviewedMetadata()
        return ContributionMirror(record, url, checked.sha256, checked.bytes, Instant.now().toString(), sourceUrl, sourceChecked?.sha256.orEmpty(), sourceChecked?.bytes ?: 0)
    } finally { temporary.delete(); sourceFile?.delete() }
}

/** All source reads and redirect hops are anonymous; credentials only accompany target writes. */
internal fun contributionHttpBuilder(uri: URI, token: String, write: Boolean = false): HttpRequest.Builder {
    require(uri.scheme == "https" && uri.host in contributionDownloadHosts + setOf("api.github.com", "uploads.github.com") && uri.userInfo == null && uri.port == -1 && uri.fragment == null)
    val request = HttpRequest.newBuilder(uri).timeout(Duration.ofMinutes(30)).header("User-Agent", "KosherHub-contributions/1.0")
    if (write) {
        require(uri.host in setOf("api.github.com", "uploads.github.com") && uri.rawPath.startsWith("/repos/$CONTRIBUTION_REPOSITORY/")) { "Credentials may only accompany writes to the target repository" }
        require(!Regex("%2[fFeE]|%5[cC]", RegexOption.IGNORE_CASE).containsMatchIn(uri.rawPath) && uri.rawPath.split('/').none { it in setOf(".", "..") || '\\' in it }) { "Encoded separators or traversal are not allowed in target writes" }
        require(token.isNotBlank())
        request.header("Authorization", "Bearer $token").header("X-GitHub-Api-Version", "2022-11-28")
    }
    return request
}

private class GitHubContributionTransport(private val token: String) : ContributionMirrorTransport {
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).followRedirects(HttpClient.Redirect.NEVER).build()
    private fun builder(uri: URI, write: Boolean = false): HttpRequest.Builder = contributionHttpBuilder(uri, token, write)
    private fun api(path: String, body: JsonObject? = null, missing: Boolean = false): JsonObject? {
        require(path.startsWith("/repos/") && !path.contains("..") && !path.contains('#') && !path.contains('%'))
        if (body != null) require(path.startsWith("/repos/$CONTRIBUTION_REPOSITORY/"))
        val request = builder(URI("https://api.github.com$path"), body != null).header("Accept", "application/vnd.github+json")
        if (body == null) request.GET() else request.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString()))
        val response = client.send(request.build(), HttpResponse.BodyHandlers.ofInputStream())
        response.body().use { input ->
            if (missing && response.statusCode() == 404) return null
            require(response.statusCode() in 200..299) { "GitHub metadata unavailable (HTTP ${response.statusCode()})" }
            val bytes = input.readNBytes(2_000_001)
            require(bytes.size <= 2_000_000)
            return catalogJson.parseToJsonElement(bytes.decodeToString()).jsonObject
        }
    }
    override fun metadata(path: String): JsonObject = api(path)!!
    override fun inspect(record: ContributionRecord, file: File) {
        if (record.kind == "app") inspectCommunityApk(file)
    }
    override fun download(url: String, destination: File, expectedBytes: Long, expectedSha256: String): CheckedTransfer {
        var uri = URI(url)
        require(uri.host == "github.com" && (runCatching { contributionReleaseLocation(url) }.isSuccess || Regex("^/[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+/archive/[a-fA-F0-9]{40}\\.tar\\.gz$").matches(uri.rawPath)))
        repeat(8) {
            require(uri.scheme == "https" && uri.host in contributionDownloadHosts && uri.userInfo == null && uri.port == -1 && uri.fragment == null)
            val response = client.send(builder(uri).GET().build(), HttpResponse.BodyHandlers.ofInputStream())
            if (response.statusCode() in setOf(301, 302, 303, 307, 308)) {
                response.body().close()
                uri = uri.resolve(response.headers().firstValue("Location").orElseThrow())
            } else {
                if (response.statusCode() != 200) { response.body().close(); error("Download unavailable (HTTP ${response.statusCode()})") }
                val input = response.body()
                val timer = Executors.newSingleThreadScheduledExecutor { runnable -> Thread(runnable, "contribution-download-timeout").apply { isDaemon = true } }
                val timeout = timer.schedule({ input.close() }, 30, TimeUnit.MINUTES)
                try {
                    return input.use {
                        if (expectedBytes > 0) copyCheckedRelease(it, destination, expectedBytes, expectedSha256.takeIf(String::isNotBlank)?.let { hash -> "sha256:$hash" }.orEmpty())
                        else {
                            val digest = MessageDigest.getInstance("SHA-256"); var count = 0L
                            destination.outputStream().buffered().use { output ->
                                val buffer = ByteArray(256 * 1024)
                                while (true) {
                                    val read = it.read(buffer); if (read < 0) break
                                    count += read; require(count <= 512L * 1024 * 1024) { "Corresponding-source archive exceeds transfer limit" }
                                    digest.update(buffer, 0, read); output.write(buffer, 0, read)
                                }
                            }
                            require(count > 0)
                            CheckedTransfer(count, digest.digest().joinToString("") { byte -> "%02x".format(byte) })
                        }
                    }
                } finally { timeout.cancel(false); timer.shutdownNow() }
            }
        }
        error("Too many download redirects")
    }
    override fun upload(record: ContributionRecord, file: File, checked: CheckedTransfer, source: Boolean): String {
        val tag = "contribution-${record.issue}-${record.bodySha256.take(16)}"
        val release = api("/repos/$CONTRIBUTION_REPOSITORY/releases/tags/$tag", missing = true) ?: api("/repos/$CONTRIBUTION_REPOSITORY/releases", buildJsonObject {
            put("tag_name", tag); put("target_commitish", "main"); put("name", "${record.name} · ${record.version}")
            put("body", "Reviewed contribution: ${record.issueUrl}\n\nOriginal file: ${record.downloadUrl}\nSource: ${record.sourceUrl}\nLicense: ${record.license}\nRedistribution: ${record.redistribution}\n\nCompatibility: ${record.compatibility}\n\nInstallation: ${record.installation}\n\nUnmodified files. Provenance and SHA-256: https://github.com/$CONTRIBUTION_REPOSITORY/blob/main/data/contribution-mirrors.json")
            put("draft", false); put("prerelease", false); put("make_latest", "false")
        })!!
        val releaseId = release["id"]!!.jsonPrimitive.long.also { require(it > 0) }
        val suffix = if (source) ".source.tar.gz" else ".${record.assetName.substringAfterLast('.').lowercase()}"
        val name = "${checked.sha256}$suffix"
        val assets = release["assets"]?.jsonArray?.map { it.jsonObject }.orEmpty()
        val found = assets.firstOrNull { it["name"]?.jsonPrimitive?.content == name }
        val uploaded = if (found != null) found else {
            val uri = URI("https://uploads.github.com/repos/$CONTRIBUTION_REPOSITORY/releases/$releaseId/assets?name=$name")
            val response = client.send(builder(uri, true).header("Content-Type", "application/octet-stream").header("Accept", "application/vnd.github+json")
                .POST(HttpRequest.BodyPublishers.ofFile(file.toPath())).build(), HttpResponse.BodyHandlers.ofInputStream())
            response.body().use { input ->
                require(response.statusCode() == 201) { "Mirror upload unavailable (HTTP ${response.statusCode()}); existing files were not overwritten" }
                val bytes = input.readNBytes(1_000_001); require(bytes.size <= 1_000_000)
                catalogJson.parseToJsonElement(bytes.decodeToString()).jsonObject
            }
        }
        require(uploaded["name"]?.jsonPrimitive?.content == name && uploaded["size"]?.jsonPrimitive?.longOrNull == checked.bytes && uploaded["state"]?.jsonPrimitive?.content == "uploaded")
        val targetUrl = uploaded["browser_download_url"]!!.jsonPrimitive.content
        require(contributionReleaseLocation(targetUrl).repository == CONTRIBUTION_REPOSITORY)
        val digest = uploaded["digest"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (digest.isNotBlank()) require(releaseDigest(digest) == checked.sha256) { "Uploaded digest mismatch" }
        else {
            // Older assets may lack GitHub digests: verify bytes rather than trusting a filename.
            val verify = Files.createTempFile("kosherhub-contribution-verify-", ".download").toFile()
            try { require(download(targetUrl, verify, checked.bytes, checked.sha256).sha256 == checked.sha256) } finally { verify.delete() }
        }
        return targetUrl
    }
}

fun mirrorContributions() {
    val records = loadContributionRecords()
    val indexFile = File("data/contribution-mirrors.json")
    val previous = if (indexFile.exists()) catalogJson.decodeFromString<ContributionMirrorIndex>(indexFile.readText()) else ContributionMirrorIndex()
    require(previous.schemaVersion == 1 && previous.repository == CONTRIBUTION_REPOSITORY)
    val mirrors = previous.mirrors.toMutableList()
    val pending = mutableListOf<ContributionPending>()
    val token = System.getenv("GITHUB_TOKEN").orEmpty()
    require(records.isEmpty() || (System.getenv("GITHUB_REPOSITORY") == CONTRIBUTION_REPOSITORY && token.isNotBlank())) { "Contribution mirroring must run in the target repository with its scoped workflow token" }
    val transport = GitHubContributionTransport(token)
    fun checkpoint() {
        val next = ContributionMirrorIndex(updated = Instant.now().toString(), mirrors = mirrors, pending = pending)
        indexFile.parentFile.mkdirs()
        val temporary = File(indexFile.parentFile, "contribution-mirrors.json.tmp")
        temporary.writeText(catalogJson.encodeToString(ContributionMirrorIndex.serializer(), next))
        Files.move(temporary.toPath(), indexFile.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    }
    records.forEach { record ->
        if (mirrors.any { it.record == record && validMirror(it) }) return@forEach
        try {
            require(record.releasesAfter.isBlank() || !Instant.now().isBefore(Instant.parse(record.releasesAfter))) { "ROM review waiting period ends at ${record.releasesAfter}" }
            require(mirrors.filter { it.record.issue == record.issue }.all { it.record.kind == record.kind && it.record.entryId == record.entryId && it.record.deviceId == record.deviceId }) { "An existing contribution cannot change its catalog identity; use a new issue" }
            mirrors += mirrorContribution(record, transport)
            println("Verified contribution #${record.issue} mirrored with SHA-256 provenance")
        } catch (error: Exception) {
            val reason = error.message?.take(300) ?: "Transfer needs maintainer review"
            pending += ContributionPending(record.issue, record.bodySha256, reason)
            System.err.println("Contribution #${record.issue} remains pending: $reason")
        }
        checkpoint()
    }
    checkpoint()
    println("Contributions: ${mirrors.size} verified revisions; ${pending.size} pending. Previous files remain available.")
}

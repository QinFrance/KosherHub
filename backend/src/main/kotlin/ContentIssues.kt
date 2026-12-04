import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.*
import java.io.File
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.Base64

private const val CONTENT_REPOSITORY = "QinFrance/KosherHub"
private val contentJson = Json { ignoreUnknownKeys = false; encodeDefaults = true; prettyPrint = true }
private val contentId = Regex("[a-z0-9][a-z0-9._-]{0,99}")
private val contentHash = Regex("[a-f0-9]{64}")
@Serializable data class PhoneProposal(val id: String, val name: String, val brand: String, val subtitle: String, val icon: String, val sourceUrl: String, val action: String = "add")
@Serializable data class AppProposal(val id: String, val name: String, val summary: String, val category: String, val version: String, val downloadUrl: String, val sourceUrl: String, val license: String, val compatibility: String, val installation: String, val action: String = "add")
@Serializable data class ResourceProposal(val deviceId: String, val title: String, val section: String, val url: String, val sourceUrl: String, val license: String, val notes: String, val action: String = "add", val replacesUrl: String = "")
@Serializable data class EntryProposal(val id: String, val title: String, val section: String, val summary: String, val body: String, val deviceIds: List<String> = emptyList(), val sourceUrl: String, val license: String, val action: String = "add")
@Serializable data class ContentBatch(val schemaVersion: Int = 1, val phones: List<PhoneProposal> = emptyList(), val apps: List<AppProposal> = emptyList(), val resources: List<ResourceProposal> = emptyList(), val entries: List<EntryProposal> = emptyList())
@Serializable data class ContentSubmission(val schemaVersion: Int = 1, val issue: Int, val issueUrl: String, val bodySha256: String, val submittedAt: String, val releasesAfter: String, val batch: ContentBatch)

private fun contentText(value: String, label: String, maximum: Int = 4000) {
    require(value.isNotBlank() && value.length <= maximum) { "$label is required and must contain at most $maximum characters" }
    require(value.none { it == '\u0000' || (it.isISOControl() && it !in "\n\r\t") }) { "$label contains unsupported control characters" }
}
internal fun validateContentUrl(value: String): String {
    require(value.length in 1..2048)
    val uri = runCatching { URI(value) }.getOrElse { error("Provide a valid public HTTPS URL") }
    val host = uri.host?.lowercase()?.trimEnd('.').orEmpty()
    require(uri.scheme == "https" && uri.userInfo == null && (uri.port == -1 || uri.port == 443)) { "URLs must be public HTTPS links without credentials" }
    require(host.isNotBlank() && '.' in host && ':' !in host && !Regex("[0-9.]+").matches(host) && Regex("[a-z]{2,63}").matches(host.substringAfterLast('.'))) { "Use a public hostname, not an IP address or local host" }
    require(host !in setOf("localhost", "example.com", "example.org", "example.net") && listOf(".localhost", ".local", ".test", ".invalid", ".internal", ".example", ".lan", ".home").none(host::endsWith)) { "Local, internal, test or placeholder sources are not accepted" }
    require(uri.rawPath.orEmpty().none { it.isISOControl() } && '\\' !in value)
    val names = uri.rawQuery.orEmpty().split('&').map { URLDecoder.decode(it.substringBefore('='), StandardCharsets.UTF_8).lowercase() }
    require(names.none { it in setOf("token", "access_token", "api_key", "apikey", "password", "secret", "authorization") }) { "Do not put credentials in public contribution links" }
    return value
}
private fun contentOwnUrl(value: String): Boolean = runCatching {
    if (value.startsWith("downloads/")) return@runCatching Regex("downloads/[A-Za-z0-9._-]+").matches(value) && value.substringAfter('/').let { it != "." && it != ".." }
    if (isDriveMirrorUrl(value)) return@runCatching true
    val uri = URI(value)
    uri.scheme == "https" && uri.host == "github.com" && uri.userInfo == null && uri.port == -1 && uri.rawQuery == null && uri.fragment == null && uri.rawPath.startsWith("/$CONTENT_REPOSITORY/releases/download/") && uri.rawPath.split('/').none { it in setOf(".", "..") }
}.getOrDefault(false)
private fun contentVerifiedCopy(url: String, sha: String, bytes: Long, parts: List<DownloadPart> = emptyList()): Boolean {
    if (!contentHash.matches(sha) || bytes <= 0) return false
    return if (parts.isEmpty()) contentOwnUrl(url) else url.isBlank() && parts.sumOf { it.bytes } == bytes && parts.all { it.bytes > 0 && contentHash.matches(it.sha256) && contentOwnUrl(it.url) }
}
private fun contentAction(action: String, exists: Boolean, label: String) {
    require(action in setOf("add", "update")) { "$label action must be add or update" }
    require(if (action == "add") !exists else exists) { "$label must ${if (action == "add") "use a new ID or choose update" else "identify an existing entry"}" }
}
private fun contentSlug(value: String, label: String) { require(contentId.matches(value)) { "$label must be a lowercase ID using letters, digits, dots, underscores or hyphens" } }
private fun contentHasRoms(batch: ContentBatch) = batch.resources.any { it.section == "roms" }
private fun contentBodyHash(body: String) = MessageDigest.getInstance("SHA-256").digest(body.toByteArray(StandardCharsets.UTF_8)).joinToString("") { "%02x".format(it) }
internal fun decodeContentBatch(text: String): ContentBatch {
    require(text.toByteArray(StandardCharsets.UTF_8).size <= 262_144) { "Batch JSON must be no larger than 256 KiB" }
    val value = text.trim()
    val clean = Regex("^```(?:json)?[\\t ]*\\r?\\n([\\s\\S]*)\\r?\\n```$").matchEntire(value)?.groupValues?.get(1) ?: value
    val tree = contentJson.parseToJsonElement(clean).jsonObject
    tree["schemaVersion"]?.let { require(it is JsonPrimitive && !it.isString && it.intOrNull == 1) { "schemaVersion must be the number 1" } }
    listOf("phones", "apps", "resources", "entries").forEach { key ->
        tree[key]?.let { rows ->
            require(rows is JsonArray) { "$key must be an array" }
            rows.forEach { row ->
                require(row is JsonObject) { "Each batch entry must be an object" }
                row.forEach { (field, child) ->
                    if (field == "deviceIds" && key == "entries") require(child is JsonArray && child.all { it is JsonPrimitive && it.isString }) { "deviceIds must be an array of strings" }
                    else require(child is JsonPrimitive && child.isString) { "Entry fields must use their documented string types" }
                }
            }
        }
    }
    return contentJson.decodeFromJsonElement<ContentBatch>(tree)
}

/** Validation builds a new immutable catalog; no partial batch is returned on any invalid row. */
internal fun validateAndApplyContentBatch(catalog: Catalog, batch: ContentBatch, publishRoms: Boolean = true): Catalog {
    require(batch.schemaVersion == 1)
    val count = batch.phones.size + batch.apps.size + batch.resources.size + batch.entries.size
    require(count in 1..100) { "A batch must contain between 1 and 100 entries" }
    fun unique(values: List<String>, label: String) { require(values.size == values.distinct().size) { "Duplicate $label in batch" } }
    unique(batch.phones.map { it.id } + batch.apps.map { it.id } + batch.entries.map { it.id }, "entry IDs")
    unique(batch.resources.map { "${it.deviceId}\n${it.replacesUrl.ifBlank { it.url }}" }, "resource identities")
    unique(batch.phones.map { it.sourceUrl } + batch.apps.map { it.downloadUrl } + batch.resources.map { it.url } + batch.entries.map { it.sourceUrl }, "primary URLs")
    var result = catalog
    batch.phones.forEach { proposal ->
        contentSlug(proposal.id, "Phone ID"); contentText(proposal.name, "Phone name", 160); contentText(proposal.brand, "Phone brand", 100); contentText(proposal.subtitle, "Phone subtitle", 240)
        require(proposal.icon in setOf("phone", "bar", "flip", "touch", "rugged")) { "Every phone needs a built-in phone, bar, flip, touch or rugged icon" }
        validateContentUrl(proposal.sourceUrl)
        val old = result.devices.singleOrNull { it.id == proposal.id }
        contentAction(proposal.action, old != null, "Phone ${proposal.id}")
        require(result.devices.none { it.id != proposal.id && it.sourceUrl == proposal.sourceUrl }) { "Phone source URL is already listed" }
        val device = Device(proposal.id, proposal.name, proposal.brand, if (proposal.icon in setOf("bar", "flip", "touch")) proposal.icon else "unknown", old?.description?.ifBlank { proposal.subtitle } ?: proposal.subtitle, proposal.sourceUrl, old?.resources.orEmpty(), proposal.subtitle, proposal.icon)
        result = result.copy(devices = if (old == null) result.devices + device else result.devices.map { if (it.id == proposal.id) device else it })
    }
    batch.apps.forEach { proposal ->
        contentSlug(proposal.id, "App ID"); contentText(proposal.name, "App name", 160); contentText(proposal.summary, "App summary", 1200); contentText(proposal.category, "App category", 100); contentText(proposal.version, "App version", 100)
        contentText(proposal.license, "App license", 300); contentText(proposal.compatibility, "App compatibility"); contentText(proposal.installation, "App installation notes")
        validateContentUrl(proposal.downloadUrl); validateContentUrl(proposal.sourceUrl)
        val old = result.apps.singleOrNull { it.id == proposal.id }
        contentAction(proposal.action, old != null, "App ${proposal.id}")
        require(result.apps.none { it.id != proposal.id && (it.downloadUrl == proposal.downloadUrl || it.originalDownloadUrl == proposal.downloadUrl) }) { "App download is already listed" }
        val sameArtifact = old != null && old.version == proposal.version && (old.originalDownloadUrl.ifBlank { old.downloadUrl } == proposal.downloadUrl)
        val hosted = sameArtifact && old!!.status == "mirrored" && contentVerifiedCopy(old.downloadUrl, old.sha256, old.bytes)
        val app = AppRecord(id = proposal.id, name = proposal.name, description = proposal.summary, category = proposal.category, repository = proposal.sourceUrl, license = proposal.license, version = proposal.version,
            downloadUrl = if (hosted) old!!.downloadUrl else proposal.downloadUrl, sourceArchive = if (sameArtifact) old!!.sourceArchive else "", sha256 = if (hosted) old!!.sha256 else "", bytes = if (hosted) old!!.bytes else 0,
            status = if (hosted) "mirrored" else "community-release", notes = "Compatibility: ${proposal.compatibility}\n\nInstallation: ${proposal.installation}", source = "GitHub contributions", sourceUrl = proposal.sourceUrl, originalDownloadUrl = proposal.downloadUrl,
            iconUrl = old?.iconUrl.orEmpty(), downloadKind = if (proposal.downloadUrl.substringBefore('?').endsWith(".zip", true)) "zip" else "apk", noticeUrl = if (hosted) old!!.noticeUrl else "")
        result = result.copy(apps = if (old == null) result.apps + app else result.apps.map { if (it.id == proposal.id) app else it })
    }
    batch.resources.forEach { proposal ->
        contentSlug(proposal.deviceId, "Resource device ID"); contentText(proposal.title, "Resource title", 200); contentText(proposal.license, "Resource license", 300); contentText(proposal.notes, "Resource notes", 8000)
        require(proposal.section in setOf("roms", "guides", "tools")) { "Resources must use roms, guides or tools" }
        validateContentUrl(proposal.url); validateContentUrl(proposal.sourceUrl)
        val device = result.devices.singleOrNull { it.id == proposal.deviceId } ?: error("Resource targets an unknown device")
        require(proposal.action in setOf("add", "update"))
        val oldIndex = if (proposal.action == "update") {
            require(proposal.replacesUrl.isNotBlank()) { "Resource update needs the exact original URL" }
            validateContentUrl(proposal.replacesUrl)
            device.resources.indexOfFirst { it.url == proposal.replacesUrl }.also { require(it >= 0) { "Resource update must identify an exact URL on this device" } }
        } else { require(proposal.replacesUrl.isBlank()); -1 }
        if (oldIndex >= 0) require(resourceSection(device.resources[oldIndex])?.key == proposal.section) { "Resource updates must retain their section; ROM updates keep the 24-hour cooldown" }
        require(result.devices.flatMap { it.resources.mapIndexed { index, resource -> Triple(it.id, index, resource) } }.none { (id, index, resource) -> resource.url == proposal.url && !(id == proposal.deviceId && index == oldIndex) }) { "Resource URL is already listed" }
        val old = device.resources.getOrNull(oldIndex)
        val sameArtifact = old?.url == proposal.url
        val hosted = sameArtifact && contentVerifiedCopy(old!!.mirrorUrl, old.sha256, old.bytes, old.downloadParts)
        val resource = Resource(title = proposal.title, url = proposal.url, kind = when (proposal.section) { "roms" -> "firmware"; "guides" -> "guide"; else -> "tool" }, source = "GitHub contributions", license = proposal.license,
            mirrorUrl = if (hosted) old!!.mirrorUrl else "", sha256 = if (hosted) old!!.sha256 else "", notes = proposal.notes, sourceUrl = proposal.sourceUrl, bytes = if (hosted) old!!.bytes else 0, downloadParts = if (hosted) old!!.downloadParts else emptyList())
        // Validate the complete batch even while ROM rows are held back from public display.
        if (publishRoms || proposal.section != "roms") result = result.copy(devices = result.devices.map { candidate ->
            if (candidate.id != proposal.deviceId) candidate else candidate.copy(resources = if (oldIndex < 0) candidate.resources + resource else candidate.resources.mapIndexed { i, item -> if (i == oldIndex) resource else item })
        })
    }
    batch.entries.forEach { proposal ->
        contentSlug(proposal.id, "Article ID"); contentText(proposal.title, "Article title", 200); contentText(proposal.summary, "Article summary", 1200); contentText(proposal.body, "Article body", 12000); contentText(proposal.license, "Article license", 300)
        require(proposal.section in setOf("guides", "tools")) { "Articles must use guides or tools" }; validateContentUrl(proposal.sourceUrl)
        unique(proposal.deviceIds, "article device IDs"); require(proposal.deviceIds.size <= 30 && proposal.deviceIds.all { id -> result.devices.any { it.id == id } }) { "Article references an unknown device" }
        val old = result.entries.singleOrNull { it.id == proposal.id }
        contentAction(proposal.action, old != null, "Article ${proposal.id}")
        require(result.entries.none { it.id != proposal.id && it.url == proposal.sourceUrl }) { "Article source is already listed" }
        val sameSource = old?.url == proposal.sourceUrl
        val hosted = sameSource && contentVerifiedCopy(old!!.downloadUrl, old.sha256, old.bytes, old.downloadParts)
        val entry = ContentEntry(id = proposal.id, title = proposal.title, section = proposal.section, summary = proposal.summary, body = proposal.body, deviceId = proposal.deviceIds.firstOrNull().orEmpty(), url = proposal.sourceUrl, source = "GitHub contributions",
            downloadUrl = if (sameSource) old!!.downloadUrl else "", sha256 = if (hosted) old!!.sha256 else "", bytes = if (hosted) old!!.bytes else 0, downloadParts = if (hosted) old!!.downloadParts else emptyList(), license = proposal.license, notes = old?.notes.orEmpty(), deviceIds = proposal.deviceIds)
        result = result.copy(entries = if (old == null) result.entries + entry else result.entries.map { if (it.id == proposal.id) entry else it })
    }
    return result
}

internal fun createContentSubmission(issue: Int, body: String, batch: ContentBatch, now: Instant): ContentSubmission = ContentSubmission(issue = issue, issueUrl = "https://github.com/$CONTENT_REPOSITORY/issues/$issue", bodySha256 = contentBodyHash(body), submittedAt = now.toString(), releasesAfter = if (contentHasRoms(batch)) now.plus(Duration.ofHours(24)).toString() else now.toString(), batch = batch)
internal fun validateContentSubmission(record: ContentSubmission) {
    require(record.schemaVersion == 1 && record.issue > 0 && record.issueUrl == "https://github.com/$CONTENT_REPOSITORY/issues/${record.issue}" && contentHash.matches(record.bodySha256))
    val submitted = Instant.parse(record.submittedAt); val release = Instant.parse(record.releasesAfter)
    require(release == if (contentHasRoms(record.batch)) submitted.plus(Duration.ofHours(24)) else submitted) { "ROM release time must be exactly 24 hours after proposal creation" }
}
fun mergeContentSubmissions(catalog: Catalog, directory: File = File("data/content-submissions"), now: Instant = Instant.now()): Catalog {
    if (!directory.exists()) return catalog
    val records = directory.listFiles().orEmpty().filter { it.isFile && it.extension == "json" }.map { file ->
        require(file.length() <= 300_000)
        contentJson.decodeFromString<ContentSubmission>(file.readText()).also { validateContentSubmission(it); require(file.name == "issue-${it.issue}.json") }
    }.sortedBy { it.issue }
    require(records.map { it.issue }.distinct().size == records.size)
    var validation = catalog
    var publicCatalog = catalog
    records.forEach { record ->
        validation = validateAndApplyContentBatch(validation, record.batch)
        val visible = if (now.isBefore(Instant.parse(record.releasesAfter))) record.batch.copy(resources = record.batch.resources.filter { it.section != "roms" }) else record.batch
        if (visible.phones.isNotEmpty() || visible.apps.isNotEmpty() || visible.resources.isNotEmpty() || visible.entries.isNotEmpty()) publicCatalog = validateAndApplyContentBatch(publicCatalog, visible)
    }
    return publicCatalog
}

private fun contentFields(body: String): Map<String, String> {
    require(body.toByteArray(StandardCharsets.UTF_8).size <= 280_000)
    val headers = Regex("(?m)^### ([^\\r\\n]+)[\\t ]*\\r?$").findAll(body).toList()
    val result = linkedMapOf<String, String>()
    headers.forEachIndexed { i, header ->
        val title = header.groupValues[1].trim(); require(title !in result) { "Duplicate issue form heading" }
        result[title] = body.substring(header.range.last + 1, headers.getOrNull(i + 1)?.range?.first ?: body.length).trim().let { if (it == "_No response_") "" else it }
    }
    return result
}
private fun contentJsonText(value: JsonObject, key: String) = (value[key] as? JsonPrimitive)?.contentOrNull.orEmpty()
internal fun reviewContentIssue(event: JsonObject, api: AppIssueApi, now: Instant = Instant.now()) {
    val number = event["issue"]!!.jsonObject["number"]!!.jsonPrimitive.int.also { require(it > 0) }
    fun comment(text: String) { api.request("repos/$CONTENT_REPOSITORY/issues/$number/comments", "POST", buildJsonObject { put("body", text) }) }
    try {
        val issue = api.request("repos/$CONTENT_REPOSITORY/issues/$number")
        if (contentJsonText(issue, "state") != "open") return
        val title = contentJsonText(issue, "title"); val body = contentJsonText(issue, "body")
        if (!title.startsWith("[Batch]") && !title.startsWith("[Phone]")) return
        val fields = contentFields(body)
        val batch = if (title.startsWith("[Phone]")) {
            fun required(key: String): String = fields[key].orEmpty().also { require(it.isNotBlank()) { "Complete '$key'" } }
            ContentBatch(phones = listOf(PhoneProposal(required("ID"), required("Name"), required("Brand"), required("Subtitle"), required("Icon"), required("Source URL"), required("Action").lowercase())))
        } else decodeContentBatch(fields["Batch JSON"].orEmpty())
        val catalogFile = api.request("repos/$CONTENT_REPOSITORY/contents/frontend/src/jsMain/resources/catalog.json?ref=main")
        val catalog = catalogJson.decodeFromString<Catalog>(Base64.getMimeDecoder().decode(contentJsonText(catalogFile, "content")).toString(StandardCharsets.UTF_8))
        validateAndApplyContentBatch(catalog, batch)
        val record = createContentSubmission(number, body, batch, now)
        validateContentSubmission(record)
        // Do not prepare a branch from an edit that changed while validation was running.
        val current = api.request("repos/$CONTENT_REPOSITORY/issues/$number")
        require(contentJsonText(current, "state") == "open" && contentBodyHash(contentJsonText(current, "body")) == record.bodySha256) { "Issue changed during validation; edit or reopen it to prepare the latest revision" }
        val mainSha = api.request("repos/$CONTENT_REPOSITORY/git/ref/heads/main")["object"]!!.jsonObject["sha"]!!.jsonPrimitive.content
        val base = api.request("repos/$CONTENT_REPOSITORY/git/commits/$mainSha")
        val branch = "content-issue-$number-${record.bodySha256.take(12)}"
        val tree = api.request("repos/$CONTENT_REPOSITORY/git/trees", "POST", buildJsonObject {
            put("base_tree", base["tree"]!!.jsonObject["sha"]!!.jsonPrimitive.content)
            put("tree", buildJsonArray { add(buildJsonObject {
                put("path", "data/content-submissions/issue-$number.json"); put("mode", "100644"); put("type", "blob"); put("content", contentJson.encodeToString(ContentSubmission.serializer(), record) + "\n")
            }) })
        })
        val commit = api.request("repos/$CONTENT_REPOSITORY/git/commits", "POST", buildJsonObject {
            put("message", "Review community content from issue #$number"); put("tree", tree["sha"]!!.jsonPrimitive.content); put("parents", buildJsonArray { add(mainSha) })
            put("author", buildJsonObject { put("name", "jhub-bot"); put("email", "41898282+github-actions[bot]@users.noreply.github.com") })
        })
        try { api.request("repos/$CONTENT_REPOSITORY/git/refs", "POST", buildJsonObject { put("ref", "refs/heads/$branch"); put("sha", commit["sha"]!!.jsonPrimitive.content) }) }
        catch (error: GitHubApiFailure) {
            if (error.status !in setOf(409, 422)) throw error
            api.request("repos/$CONTENT_REPOSITORY/git/ref/heads/$branch")
            comment("This exact issue revision already has a review branch: https://github.com/$CONTENT_REPOSITORY/compare/main...$branch . No existing branch was overwritten. Edit the form to propose a new revision.")
            return
        }
        val pull = try { api.request("repos/$CONTENT_REPOSITORY/pulls", "POST", buildJsonObject {
            put("title", "Review JHub content #$number"); put("head", branch); put("base", "main")
            put("body", "Review the single frozen batch at `data/content-submissions/issue-$number.json`.\n\nIssue: ${record.issueUrl}\nBody SHA-256: `${record.bodySha256}`\n\nThe whole batch was checked against the current public catalog. A maintainer must verify sources, metadata, compatibility and distribution terms before merging. No code or binary was executed, no file was mirrored, and nothing was automatically approved. Original source links are used by default. ROM rows are withheld until `${record.releasesAfter}`; all other approved rows may publish after merge. Existing verified copies are retained only for the same exact original artifact. Merge only the latest issue revision.\n\nCloses #$number")
        }) } catch (error: GitHubApiFailure) {
            if (error.status !in setOf(403, 422)) throw error
            comment("The full batch is valid. GitHub policy prevented automatic PR creation; a maintainer can open its review here: https://github.com/$CONTENT_REPOSITORY/compare/main...$branch . Nothing was published or mirrored.")
            return
        }
        comment("The full batch is ready for maintainer review: ${contentJsonText(pull, "html_url")} . Nothing was automatically published or mirrored. ROM proposals have a 24-hour cooldown after this proposal was prepared.")
    } catch (error: GitHubApiFailure) { comment("GitHub review preparation is unavailable (HTTP ${error.status}). Edit or reopen the issue to retry. Nothing was published.") }
    catch (error: Exception) {
        val message = if (error is SerializationException) "Use the documented batch field names and value types; unknown fields are not accepted" else if (error is IllegalArgumentException || error is IllegalStateException) error.message?.take(240) else "Check the JSON fields and required phone metadata"
        comment("The batch needs changes: ${message.orEmpty()} . The entire batch was rejected; nothing was published or executed.")
    }
}
fun runContentIssue() {
    require(System.getenv("GITHUB_REPOSITORY") == CONTENT_REPOSITORY)
    val event = catalogJson.parseToJsonElement(File(requireNotNull(System.getenv("GITHUB_EVENT_PATH"))).readText()).jsonObject
    reviewContentIssue(event, GitHubAppIssueApi(requireNotNull(System.getenv("GITHUB_TOKEN")), CONTENT_REPOSITORY))
}
fun main() = runContentIssue()

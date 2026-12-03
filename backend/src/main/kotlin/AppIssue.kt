import kotlinx.serialization.json.*
import java.io.File
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.charset.StandardCharsets
import java.time.Duration
import java.time.Instant
import java.util.Base64

// Issue text is data: this command only reads metadata and prepares a review branch.
private val repositoryName = Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")
private val upstreamSection = Regex("(?m)^### Upstream repository[\\t ]*\\r?\\n\\s*https://github\\.com/([A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+)/?[\\t ]*(?:\\r?\\n|$)")
internal fun appIssueUpstream(body: String): String? = upstreamSection.find(body)?.groupValues?.get(1)
private fun JsonObject.text(key: String): String = get(key)?.jsonPrimitive?.contentOrNull.orEmpty()
private fun jsonObject(vararg values: Pair<String, JsonElement>): JsonObject = JsonObject(mapOf(*values))
private fun String.json() = JsonPrimitive(this)
private fun apiSegment(value: String) = URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")
internal fun issueBodySha256(body: String): String = contributionBodyHash(body)

internal interface AppIssueApi {
    fun request(path: String, method: String = "GET", body: JsonObject? = null): JsonObject
}
internal class GitHubApiFailure(val status: Int) : IllegalStateException("GitHub request returned $status")

internal fun githubIssueHttpRequest(token: String, repository: String, path: String, method: String, body: JsonObject?): HttpRequest {
    require(repositoryName.matches(repository))
    require(path.startsWith("repos/") && !path.contains("..") && !path.contains('#'))
    require(method in setOf("GET", "POST", "PATCH"))
    val uri = URI("https://api.github.com/$path")
    require(uri.scheme == "https" && uri.host == "api.github.com" && uri.userInfo == null && uri.port == -1)
    val builder = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(30))
        .header("Accept", "application/vnd.github+json")
        .header("X-GitHub-Api-Version", "2022-11-28")
        .header("Content-Type", "application/json")
    if (method != "GET") {
        require(uri.rawPath.startsWith("/repos/$repository/", ignoreCase = true)) { "Writes may only target the workflow repository" }
        require('%' !in uri.rawPath && '\\' !in uri.rawPath) { "Write paths must not contain encoded or alternate separators" }
        require(token.isNotBlank())
        builder.header("Authorization", "Bearer $token")
    }
    return builder.method(method, body?.let { HttpRequest.BodyPublishers.ofString(it.toString()) }
        ?: HttpRequest.BodyPublishers.noBody()).build()
}
internal class GitHubAppIssueApi(private val token: String, private val repository: String) : AppIssueApi {
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15))
        .followRedirects(HttpClient.Redirect.NEVER).build()
    override fun request(path: String, method: String, body: JsonObject?): JsonObject {
        val response = client.send(githubIssueHttpRequest(token, repository, path, method, body), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8))
        if (response.statusCode() !in 200..299) throw GitHubApiFailure(response.statusCode())
        require(response.body().length <= 8_000_000) { "GitHub response is too large" }
        return if (response.statusCode() == 204) JsonObject(emptyMap()) else catalogJson.parseToJsonElement(response.body()).jsonObject
    }
}

internal fun contributionIssueFields(body: String): Map<String, String> {
    require(body.length <= 48_000) { "The form is too long; keep the proposal below 48,000 characters." }
    val headings = Regex("(?m)^### ([^\\r\\n]+)[\\t ]*\\r?$").findAll(body).toList()
    require(headings.isNotEmpty()) { "Use the app or ROM issue form." }
    val result = linkedMapOf<String, String>()
    headings.forEachIndexed { index, match ->
        val heading = match.groupValues[1].trim()
        require(heading !in result) { "Each form heading must appear only once." }
        val text = body.substring(match.range.last + 1, headings.getOrNull(index + 1)?.range?.first ?: body.length).trim()
        result[heading] = if (text == "_No response_") "" else text
    }
    return result
}
private fun Map<String, String>.required(key: String, max: Int = 4000): String = get(key).orEmpty().also {
    require(it.isNotBlank() && it.length <= max) { "Complete '$key' (maximum $max characters)." }
    require(!it.any { c -> c == '\u0000' || (c.code < 32 && c !in "\n\r\t") }) { "Remove control characters from the form." }
}
private fun cleanPublicUrl(value: String, label: String): URI {
    val uri = try { URI(value) } catch (_: Exception) { throw IllegalArgumentException("Provide a valid $label URL.") }
    require(uri.scheme == "https" && uri.host != null && uri.userInfo == null && uri.port == -1 && uri.rawQuery == null && uri.rawFragment == null) {
        "$label must be an HTTPS URL without credentials, a query, or a fragment."
    }
    return uri
}

internal fun validateAppIssue(event: JsonObject, repository: String, api: AppIssueApi) {
    require(repositoryName.matches(repository)) { "Invalid workflow repository" }
    val eventIssue = event["issue"]!!.jsonObject
    val number = eventIssue["number"]!!.jsonPrimitive.int.also { require(it > 0) }
    fun comment(body: String) { api.request("repos/$repository/issues/$number/comments", "POST", jsonObject("body" to body.json())) }
    try {
        // Read the current body, rather than preparing a proposal from a stale queued edit event.
        val issue = api.request("repos/$repository/issues/$number")
        if (issue.text("state") != "open") return
        val title = issue.text("title")
        if (!title.startsWith("[App]") && !title.startsWith("[ROM]")) return
        val body = issue.text("body")
        val fields = contributionIssueFields(body)
        val request = fields.required("Request type", 80)
        val kind = when (request) {
            "Add an app", "Update an existing app" -> "app"
            "Add a ROM", "Update an existing ROM" -> "rom"
            else -> throw IllegalArgumentException("Choose a request type from the app or ROM form.")
        }
        require((kind == "app" && title.startsWith("[App]")) || (kind == "rom" && title.startsWith("[ROM]"))) { "Use the matching [App] or [ROM] form and title." }
        val updating = request.startsWith("Update")
        val name = fields.required("Name", 160).also { require(!it.contains('\n')) { "Name must be one line." } }
        val description = fields.required("Description")
        val version = fields.required("Version", 120).also { require(!it.contains('\n')) { "Version must be one line." } }
        val download = fields.required("Download URL", 2000)
        val source = fields.required("Source URL", 2000)
        cleanPublicUrl(source, "Source URL")
        val license = fields.required("License", 240)
        val redistribution = fields.required("Redistribution permission")
        val compatibility = fields.required("Compatibility")
        val installation = fields.required("Installation instructions")
        cleanPublicUrl(download, "Download URL")
        val upstream = contributionReleaseLocation(download)
        val lowerName = upstream.asset.lowercase()
        require(if (kind == "app") lowerName.endsWith(".apk") else listOf(".zip", ".7z", ".img", ".bin", ".tar", ".gz", ".xz", ".tgz").any { lowerName.endsWith(it) }) { "Apps need an APK; ROMs need a named archive or image release asset." }
        val canonical = "https://github.com/${upstream.repository}"
        val meta = api.request("repos/${upstream.repository}")
        require(meta.text("full_name").equals(upstream.repository, true) && meta.text("html_url").equals(canonical, true) && meta["private"]?.jsonPrimitive?.booleanOrNull == false) { "The original upstream repository must be public." }
        val release = api.request("repos/${upstream.repository}/releases/tags/${apiSegment(upstream.tag)}")
        require(release.text("tag_name") == upstream.tag && release["draft"]?.jsonPrimitive?.booleanOrNull != true) { "Use a published, exact release tag." }
        val asset = release["assets"]?.jsonArray?.map { it.jsonObject }?.singleOrNull {
            it.text("browser_download_url") == download && it.text("name") == upstream.asset
        } ?: throw IllegalArgumentException("The exact file was not found in that release. Check the download URL.")
        val bytes = asset["size"]?.jsonPrimitive?.longOrNull ?: 0
        val assetId = asset["id"]?.jsonPrimitive?.longOrNull ?: 0
        val assetUpdated = asset.text("updated_at")
        require(bytes in 1 until 2_147_483_648L && assetId > 0 && assetUpdated.isNotBlank()) { "The file must be non-empty, below 2 GiB, and have complete release metadata." }
        val digest = asset.text("digest")
        require(digest.isEmpty() || Regex("sha256:[a-fA-F0-9]{64}").matches(digest)) { "The release contains an unsupported file digest." }
        fun readCatalog(): Catalog {
            val file = api.request("repos/$repository/contents/frontend/src/jsMain/resources/catalog.json?ref=main")
            return catalogJson.decodeFromString<Catalog>(Base64.getMimeDecoder().decode(file.text("content")).toString(StandardCharsets.UTF_8))
        }
        val catalog = readCatalog()
        val entryId: String
        var deviceId = ""
        var replacesUrl = ""
        if (kind == "app") {
            val suppliedId = fields["Existing entry ID"].orEmpty()
            if (updating) {
                require(suppliedId.isNotBlank() && catalog.apps.any { it.id == suppliedId }) { "For an update, provide the existing app's exact entry ID." }
                entryId = suppliedId
            } else {
                require(suppliedId.isBlank()) { "Choose Update an existing app when supplying an entry ID." }
                entryId = "community-issue-$number"
                require(catalog.apps.none { it.repository.equals(canonical, true) || it.originalDownloadUrl == download || it.downloadUrl == download }) { "This app is already listed. Submit an update with its existing entry ID." }
            }
        } else {
            deviceId = fields.required("Device ID", 100)
            val device = catalog.devices.singleOrNull { it.id == deviceId } ?: throw IllegalArgumentException("Choose an exact Device ID from the ROM form.")
            replacesUrl = fields["Existing ROM URL"].orEmpty()
            if (updating) require(replacesUrl.isNotBlank() && device.resources.any { it.url == replacesUrl && resourceSection(it)?.key == "roms" }) { "For an update, provide the exact original ROM URL listed for this device." }
            else require(replacesUrl.isBlank() && device.resources.none { it.url == download }) { "This ROM is already listed, or an Existing ROM URL was supplied. Choose an update instead." }
            entryId = "community-issue-$number"
        }
        val bodySha = issueBodySha256(body)
        val record = jsonObject(
            "schemaVersion" to JsonPrimitive(1), "issue" to JsonPrimitive(number), "issueUrl" to "https://github.com/$repository/issues/$number".json(),
            "bodySha256" to bodySha.json(), "kind" to kind.json(), "request" to (if (updating) "update" else "add").json(),
            "entryId" to entryId.json(), "deviceId" to deviceId.json(), "replacesUrl" to replacesUrl.json(),
            "name" to name.json(), "description" to description.json(), "version" to version.json(),
            "repository" to upstream.repository.json(), "sourceUrl" to source.json(), "downloadUrl" to download.json(),
            "assetId" to JsonPrimitive(assetId), "assetName" to upstream.asset.json(), "assetUpdatedAt" to assetUpdated.json(),
            "bytes" to JsonPrimitive(bytes), "sha256" to digest.removePrefix("sha256:").lowercase().json(),
            "license" to license.json(), "redistribution" to redistribution.json(), "compatibility" to compatibility.json(), "installation" to installation.json(),
            "releasesAfter" to (if (kind == "rom") Instant.now().plus(Duration.ofHours(24)).toString() else "").json()
        )
        validateContributionRecord(catalogJson.decodeFromJsonElement<ContributionRecord>(record))
        val mainSha = api.request("repos/$repository/git/ref/heads/main")["object"]!!.jsonObject.text("sha")
        val base = api.request("repos/$repository/git/commits/$mainSha")
        val branch = "contribution-issue-$number-${bodySha.take(12)}"
        val tree = api.request("repos/$repository/git/trees", "POST", jsonObject(
            "base_tree" to base["tree"]!!.jsonObject.text("sha").json(),
            "tree" to JsonArray(listOf(jsonObject("path" to "data/contributions/issue-$number.json".json(), "mode" to "100644".json(), "type" to "blob".json(), "content" to (catalogJson.encodeToString(JsonObject.serializer(), record) + "\n").json())))
        ))
        val commit = api.request("repos/$repository/git/commits", "POST", jsonObject(
            "message" to "Review $kind contribution from issue #$number".json(), "tree" to tree.text("sha").json(), "parents" to JsonArray(listOf(mainSha.json())),
            "author" to jsonObject("name" to "kosherhub-bot".json(), "email" to "41898282+github-actions[bot]@users.noreply.github.com".json())
        ))
        // Create the immutable branch at the finished commit. No half-populated branch or force update.
        try { api.request("repos/$repository/git/refs", "POST", jsonObject("ref" to "refs/heads/$branch".json(), "sha" to commit.text("sha").json())) }
        catch (error: GitHubApiFailure) {
            if (error.status !in setOf(409, 422)) throw error
            // A 422 may also be policy/validation failure: only call it reusable after confirming the ref.
            api.request("repos/$repository/git/ref/heads/$branch")
            comment("This issue revision already has a review branch: https://github.com/$repository/compare/main...$branch. Review that exact revision; editing the form creates a new proposal. Nothing was downloaded or published.")
            return
        }
        val pr = try { api.request("repos/$repository/pulls", "POST", jsonObject(
            "title" to "Review $kind contribution #$number".json(), "head" to branch.json(), "base" to "main".json(),
            "body" to "Review the frozen contribution in `data/contributions/issue-$number.json`.\n\nIssue: https://github.com/$repository/issues/$number\nIssue body SHA-256: `$bodySha`\n\nOnly public GitHub metadata was checked; no binary was downloaded or executed. Verify upstream identity, exact artifact, redistribution terms and corresponding source obligations, device/revision compatibility, and installation notes. Merging approves this exact record for the separate mirror workflow. The contribution is listed only after the exact approved bytes are verified and hosted in JHub Releases. A changed issue body or upstream asset prevents a new transfer. Older edited proposals must not be merged.\n\nCloses #$number".json()
        )) } catch (error: GitHubApiFailure) {
            if (error.status !in setOf(403, 422)) throw error
            comment("Metadata checked. Review branch: https://github.com/$repository/compare/main...$branch. GitHub policy prevented automatic pull-request creation; a maintainer can open the review from this comparison. No binary was downloaded or published.")
            return
        }
        comment("Metadata checked; maintainer review: ${pr.text("html_url")}. No file was downloaded, published, or certified. Editing this issue creates a new review revision.")
    } catch (error: IllegalArgumentException) {
        comment("Contribution needs changes: ${error.message ?: "check the form fields"} No file was downloaded or published.")
    } catch (error: GitHubApiFailure) {
        comment("GitHub metadata or review preparation is unavailable (HTTP ${error.status}). Check that the release and exact asset are public, then edit or reopen this issue to retry. No file was downloaded or published.")
    }
}
fun main() {
    val event = catalogJson.parseToJsonElement(File(requireNotNull(System.getenv("GITHUB_EVENT_PATH"))).readText()).jsonObject
    val repository = requireNotNull(System.getenv("GITHUB_REPOSITORY"))
    validateAppIssue(event, repository, GitHubAppIssueApi(requireNotNull(System.getenv("GITHUB_TOKEN")), repository))
}

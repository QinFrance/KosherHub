import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.net.InetAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

private const val LINK_HEALTH_REPOSITORY = "QinFrance/KosherHub"
internal const val LINK_HEALTH_BODY_LIMIT = 65_536
private const val LINK_HEALTH_MAX_LINKS = 1500
private const val LINK_HEALTH_ISSUE_TITLE = "[Link check] Unavailable sources"
private const val LINK_HEALTH_ISSUE_MARKER = "<!-- jhub-link-health -->"

@Serializable data class LinkHealthResult(
    val url: String,
    val status: String,
    val httpStatus: Int? = null,
    val checkedAt: String,
    val reason: String = "",
    val finalUrl: String = ""
)

@Serializable data class LinkHealthIndex(
    val schemaVersion: Int = 1,
    val updated: String = "",
    val results: List<LinkHealthResult> = emptyList(),
    val counts: Map<String, Int> = emptyMap(),
    val totalLinks: Int = 0,
    val probedLinks: Int = 0,
    val truncated: Boolean = false
)

// Exact reviewed source/CDN hosts. An unfamiliar redirect is reported, never followed blindly.
internal val linkHealthApprovedHosts = setOf(
    "github.com", "www.github.com", "api.github.com", "raw.githubusercontent.com", "codeload.github.com",
    "objects.githubusercontent.com", "release-assets.githubusercontent.com", "github-releases.githubusercontent.com",
    "dietdroid.com", "www.dietdroid.com", "files.dietdroid.com", "dl.dietdroid.com",
    "jtechforums.org", "www.jtechforums.org", "forums.jtechforums.org", "hub.jtechforums.org",
    "drive.google.com", "drive.usercontent.google.com", "docs.google.com",
    "1drv.ms", "onedrive.live.com", "www.dropbox.com", "dropbox.com", "dl.dropboxusercontent.com",
    "xdaforums.com", "www.xdaforums.com", "www.reddit.com", "reddit.com", "mega.nz",
    "navigation.sh7411usa.net", "files.flipphoneguy.duckdns.org", "stene.xyz",
    "qinfrance.github.io", "kobiamos001.github.io", "limewire.com", "www.limewire.com",
    "f-droid.org", "www.f-droid.org", "updates.signal.org", "www.apkmirror.com", "apkmirror.com"
)

private fun linkHealthText(value: String, max: Int = 160): String = value.replace(Regex("[\\r\\n\\t]+"), " ").take(max)

/** Never retain credentials or expiring redirect query strings in the public report. */
internal fun linkHealthDisplayUrl(url: String, stripQuery: Boolean = false): String = runCatching {
    val uri = URI(url)
    if (uri.userInfo != null || stripQuery) URI(uri.scheme, null, uri.host, uri.port, uri.path, null, null).toASCIIString()
    else url
}.getOrElse { linkHealthText(url.substringBefore('?').substringBefore('#').replace(Regex("(?i)(https?://)[^/@\\s]+@"), "$1[redacted]@"), 4096) }

internal fun linkHealthPublicAddress(address: InetAddress): Boolean {
    if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress || address.isSiteLocalAddress || address.isMulticastAddress) return false
    val b = address.address.map { it.toInt() and 255 }
    if (b.size == 4) {
        val a = b[0]; val second = b[1]
        return !(a == 0 || a == 10 || a == 127 || a >= 224 ||
            (a == 100 && second in 64..127) || (a == 169 && second == 254) ||
            (a == 172 && second in 16..31) || (a == 192 && second == 168) ||
            (a == 192 && second == 0 && b[2] in setOf(0, 2)) ||
            (a == 198 && second in 18..19) || (a == 198 && second == 51 && b[2] == 100) ||
            (a == 203 && second == 0 && b[2] == 113))
    }
    if (b.size == 16) {
        if ((b[0] and 254) == 252 || (b[0] == 32 && b[1] == 1 && b[2] == 13 && b[3] == 184)) return false
        // IPv4-compatible/mapped spellings must pass the IPv4 policy as well.
        if (b.take(10).all { it == 0 } && ((b[10] == 255 && b[11] == 255) || (b[10] == 0 && b[11] == 0))) {
            return linkHealthPublicAddress(InetAddress.getByAddress(address.address.copyOfRange(12, 16)))
        }
    }
    return true
}

internal fun validateLinkHealthUrl(
    url: String,
    resolver: (String) -> List<InetAddress>,
    hosts: Set<String> = linkHealthApprovedHosts
): URI {
    require(url.length <= 4096)
    val uri = try { URI(url) } catch (_: Exception) { throw IllegalArgumentException("Malformed source URL") }
    val host = uri.host?.lowercase().orEmpty()
    require(uri.scheme == "https" && host.isNotEmpty() && uri.userInfo == null && uri.port == -1) { "Only public HTTPS source URLs without credentials are checked" }
    require(host in hosts && ':' !in host && !host.all { it.isDigit() || it == '.' }) { "Source host has not been reviewed" }
    val addresses = resolver(host)
    require(addresses.isNotEmpty() && addresses.all(::linkHealthPublicAddress)) { "Source host does not resolve exclusively to public addresses" }
    return URI(uri.toString().substringBefore('#'))
}

internal fun collectSourceLinks(catalog: Catalog, driveIndex: File? = File("data/dietdroid-drive.json")): List<String> {
    val urls = linkedSetOf<String>()
    fun add(url: String) { if (url.startsWith("https://", true) || url.startsWith("http://", true)) urls += url.trim() }
    catalog.devices.forEach { device ->
        add(device.sourceUrl)
        device.resources.forEach { resource ->
            add(resource.url); add(resource.mirrorUrl); add(resource.sourceUrl)
            resource.downloadParts.forEach { add(it.url) }
        }
    }
    catalog.apps.forEach { app ->
        listOf(app.repository, app.sourceUrl, app.downloadUrl, app.sourceArchive, app.originalDownloadUrl, app.iconUrl, app.noticeUrl).forEach(::add)
    }
    catalog.entries.forEach { entry ->
        add(entry.url); add(entry.downloadUrl); entry.downloadParts.forEach { add(it.url) }
    }
    if (driveIndex?.isFile == true) {
        require(driveIndex.length() <= 2_000_000)
        val drive = catalogJson.parseToJsonElement(driveIndex.readText()).jsonObject
        add(drive["sourceUrl"]?.jsonPrimitive?.contentOrNull.orEmpty())
        drive["folders"]?.jsonArray?.forEach { folder ->
            val id = folder.jsonObject["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (Regex("[A-Za-z0-9_-]{10,100}").matches(id)) add("https://drive.google.com/drive/folders/$id")
        }
        drive["files"]?.jsonArray?.forEach { file ->
            val item = file.jsonObject
            add(item["sourceUrl"]?.jsonPrimitive?.contentOrNull.orEmpty())
            val id = item["id"]?.jsonPrimitive?.contentOrNull.orEmpty()
            if (Regex("[A-Za-z0-9_-]{10,100}").matches(id)) add("https://drive.usercontent.google.com/download?id=$id&export=download")
        }
    }
    return urls.sorted()
}

internal data class LinkHealthProbeResponse(val httpStatus: Int, val headers: Map<String, String> = emptyMap(), val body: ByteArray = byteArrayOf())
internal data class LinkHealthClassification(val status: String, val reason: String)
internal interface LinkHealthTransport { fun request(uri: URI, method: String): LinkHealthProbeResponse }

private fun LinkHealthProbeResponse.header(name: String) = headers.entries.firstOrNull { it.key.equals(name, true) }?.value.orEmpty()
private fun linkHealthLogin(uri: URI): Boolean = uri.host?.lowercase() in setOf("accounts.google.com", "login.microsoftonline.com", "login.live.com") ||
    (uri.host.equals("github.com", true) && uri.path in setOf("/login", "/session", "/sessions/two-factor"))
private fun linkHealthKnownPrivateSource(url: String): Boolean = runCatching {
    val uri = URI(url)
    uri.host in setOf("github.com", "api.github.com", "raw.githubusercontent.com", "codeload.github.com") &&
        Regex("(?i)/alltechdev/DietDroid(?:/|$)").containsMatchIn(uri.path)
}.getOrDefault(false)

internal fun classifyLinkHealthResponse(uri: URI, response: LinkHealthProbeResponse): LinkHealthClassification {
    val body = response.body.copyOf(minOf(response.body.size, LINK_HEALTH_BODY_LIMIT)).toString(Charsets.UTF_8).lowercase()
    val cloudChallenge = response.header("cf-mitigated").equals("challenge", true) ||
        listOf("cdn-cgi/challenge-platform", "cf-chl-", "checking your browser", "verify you are human", "<title>just a moment", "<title>attention required").any { it in body }
    if (cloudChallenge) return LinkHealthClassification("blocked", "The source presented a bot challenge; removal is not confirmed")
    if (linkHealthLogin(uri) || listOf("<title>sign in - google accounts", "<title>sign in – google accounts", "<title>sign in to github", "you need access", "you need permission to access", "request access to this file").any { it in body }) {
        return LinkHealthClassification("needs-access", "The source requires sign-in or additional access")
    }
    if (listOf("expiredtoken", "request has expired", "authenticationfailed").any { it in body } && response.httpStatus in setOf(400, 401, 403, 404)) {
        return LinkHealthClassification("temporary-error", "The generated download address expired; removal is not confirmed")
    }
    if (response.httpStatus in setOf(404, 410) && linkHealthKnownPrivateSource(uri.toString())) {
        return LinkHealthClassification("needs-access", "The known private DietDroid repository is inaccessible to this public check")
    }
    return when (response.httpStatus) {
        in 200..299, 304 -> LinkHealthClassification("available", if (uri.host in setOf("drive.google.com", "docs.google.com")) "Source page responded; file integrity and download permission were not verified" else "URL responded; file integrity was not checked")
        401 -> LinkHealthClassification("needs-access", "The source requires authentication")
        403 -> LinkHealthClassification("blocked", "Access was refused; removal is not confirmed")
        429 -> LinkHealthClassification("rate-limited", "The source rate-limited this check")
        404 -> if (uri.host in setOf("github.com", "www.github.com", "api.github.com", "raw.githubusercontent.com", "codeload.github.com"))
            LinkHealthClassification("needs-access", "GitHub returned not-found, which can also mean private or inaccessible; removal is not confirmed")
        else LinkHealthClassification("missing", "The public source returned HTTP 404 without an access or bot challenge")
        410 -> LinkHealthClassification("missing", "The public source explicitly returned HTTP 410 Gone")
        in 500..599 -> LinkHealthClassification("temporary-error", "The source returned a temporary server error")
        else -> LinkHealthClassification("temporary-error", "The source returned HTTP ${response.httpStatus}; removal is not confirmed")
    }
}

internal fun linkHealthProbeRequest(uri: URI, method: String): HttpRequest {
    require(method in setOf("GET", "HEAD"))
    val builder = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(20))
        .header("User-Agent", "JHub-source-check/1.0 (https://github.com/QinFrance/KosherHub)")
        .header("Accept", "*/*")
    if (method == "GET") builder.header("Range", "bytes=0-1023")
    return builder.method(method, HttpRequest.BodyPublishers.noBody()).build()
}

internal fun readLinkHealthProbeBody(input: InputStream, method: String): ByteArray =
    if (method == "HEAD") byteArrayOf() else input.readNBytes(LINK_HEALTH_BODY_LIMIT)

private class PublicLinkHealthTransport : LinkHealthTransport, Closeable {
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build()
    private val timer = Executors.newSingleThreadScheduledExecutor { runnable -> Thread(runnable, "jhub-link-check-timeout").apply { isDaemon = true } }
    override fun request(uri: URI, method: String): LinkHealthProbeResponse {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        val response = client.send(linkHealthProbeRequest(uri, method), HttpResponse.BodyHandlers.ofInputStream())
        val input = response.body()
        val timeout = timer.schedule({ runCatching { input.close() } }, maxOf(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)
        try {
            return input.use {
                val bytes = readLinkHealthProbeBody(it, method)
                LinkHealthProbeResponse(response.statusCode(), response.headers().map().mapValues { (_, values) -> values.joinToString(", ") }, bytes)
            }
        } finally { timeout.cancel(false) }
    }
    override fun close() { timer.shutdownNow() }
}

private data class LinkHealthOriginState(var nextAt: Long = 0, var transientFailures: Int = 0, var breaker: LinkHealthClassification? = null)

internal class LinkHealthChecker(
    private val transport: LinkHealthTransport,
    private val resolver: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
    private val hosts: Set<String> = linkHealthApprovedHosts,
    private val minimumHostIntervalMillis: Long = 250,
    private val deadlineNanos: Long = System.nanoTime() + TimeUnit.MINUTES.toNanos(30)
) {
    private val origins = ConcurrentHashMap<String, LinkHealthOriginState>()
    private val probedSources = ConcurrentHashMap.newKeySet<String>()
    val probedLinks: Int get() = probedSources.size

    fun check(url: String): LinkHealthResult {
        val checkedAt = Instant.now().toString()
        val display = linkHealthDisplayUrl(url)
        var current = runCatching { URI(url) }.getOrElse { return LinkHealthResult(display, "invalid", checkedAt = checkedAt, reason = "Malformed source URL") }
        fun result(status: String, reason: String, code: Int? = null) = LinkHealthResult(display, status, code, checkedAt, reason,
            linkHealthDisplayUrl(current.toString(), stripQuery = true).takeIf { it != display }.orEmpty())
        repeat(7) {
            if (System.nanoTime() >= deadlineNanos) return result("temporary-error", "Daily check budget reached; this URL was not individually checked")
            if (current.scheme != "https" || current.userInfo != null || current.port != -1 || current.host == null) {
                return result("invalid", "Only public HTTPS source URLs without credentials are checked")
            }
            if (linkHealthLogin(current)) return result("needs-access", "The source redirected to a sign-in page")
            val host = current.host?.lowercase().orEmpty()
            if (host !in hosts && it > 0) return result("blocked", "Redirect host has not been reviewed; removal is not confirmed")
            val state = origins.computeIfAbsent(host) { LinkHealthOriginState() }
            val response: LinkHealthProbeResponse
            try {
                synchronized(state) {
                    state.breaker?.let { blocked -> return result(blocked.status, "Not checked individually: earlier checks of this host were ${blocked.status}") }
                    val uri = validateLinkHealthUrl(current.toString(), resolver, hosts)
                    val delay = state.nextAt - System.nanoTime()
                    if (delay > 0) TimeUnit.NANOSECONDS.sleep(delay)
                    state.nextAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(minimumHostIntervalMillis)
                    probedSources += display
                    var received = transport.request(uri, "GET")
                    if (received.httpStatus in setOf(405, 501)) {
                        validateLinkHealthUrl(uri.toString(), resolver, hosts)
                        val fallbackDelay = state.nextAt - System.nanoTime()
                        if (fallbackDelay > 0) TimeUnit.NANOSECONDS.sleep(fallbackDelay)
                        state.nextAt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(minimumHostIntervalMillis)
                        received = transport.request(uri, "HEAD")
                    }
                    val classified = classifyLinkHealthResponse(uri, received)
                    if (classified.status in setOf("blocked", "rate-limited")) state.breaker = classified
                    if (received.httpStatus >= 500) {
                        state.transientFailures++
                        if (state.transientFailures >= 2) state.breaker = LinkHealthClassification("temporary-error", "Repeated server errors")
                    }
                    response = received
                }
            } catch (error: IllegalArgumentException) {
                return result("invalid", error.message?.let(::linkHealthText) ?: "Unsafe source address")
            } catch (_: Exception) {
                synchronized(state) {
                    state.transientFailures++
                    if (state.transientFailures >= 2) state.breaker = LinkHealthClassification("temporary-error", "Repeated network errors")
                }
                return result("temporary-error", "Network, DNS or TLS check failed; removal is not confirmed")
            }
            if (response.httpStatus in setOf(301, 302, 303, 307, 308)) {
                val location = response.header("Location")
                if (location.isBlank()) return result("temporary-error", "Source returned a redirect without a destination", response.httpStatus)
                current = try { current.resolve(location) } catch (_: Exception) { return result("invalid", "Source returned a malformed redirect", response.httpStatus) }
            } else {
                val classification = classifyLinkHealthResponse(current, response)
                return result(classification.status, classification.reason, response.httpStatus)
            }
        }
        return result("temporary-error", "Redirect limit reached; removal is not confirmed")
    }
}

private fun roundRobinLinkHosts(urls: List<String>): List<String> {
    val groups = urls.groupBy { runCatching { URI(it).host }.getOrNull().orEmpty() }.values.map { ArrayDeque(it) }
    return buildList { while (groups.any { it.isNotEmpty() }) groups.forEach { if (it.isNotEmpty()) add(it.removeFirst()) } }
}

internal interface LinkHealthIssueApi { fun request(path: String, method: String = "GET", body: JsonObject? = null): JsonElement }

internal fun linkHealthNotificationRequest(token: String, path: String, method: String, body: JsonObject?): HttpRequest {
    require(method in setOf("GET", "POST", "PATCH") && token.isNotBlank())
    val uri = URI("https://api.github.com$path")
    require(uri.scheme == "https" && uri.host == "api.github.com" && uri.userInfo == null && uri.port == -1 && uri.rawFragment == null)
    require(uri.rawPath.startsWith("/repos/$LINK_HEALTH_REPOSITORY/") && !uri.rawPath.contains('%') && uri.rawPath.split('/').none { it in setOf(".", "..") || '\\' in it })
    return HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(20))
        .header("Authorization", "Bearer $token").header("Accept", "application/vnd.github+json")
        .header("X-GitHub-Api-Version", "2022-11-28").header("Content-Type", "application/json")
        .method(method, body?.let { HttpRequest.BodyPublishers.ofString(it.toString()) } ?: HttpRequest.BodyPublishers.noBody()).build()
}

private class GitHubLinkHealthIssueApi(private val token: String) : LinkHealthIssueApi, Closeable {
    private val client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build()
    private val timer = Executors.newSingleThreadScheduledExecutor { runnable -> Thread(runnable, "jhub-link-notification-timeout").apply { isDaemon = true } }
    override fun request(path: String, method: String, body: JsonObject?): JsonElement {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        val response = client.send(linkHealthNotificationRequest(token, path, method, body), HttpResponse.BodyHandlers.ofInputStream())
        val input = response.body()
        val timeout = timer.schedule({ runCatching { input.close() } }, maxOf(1, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)
        try {
            return input.use {
                require(response.statusCode() in 200..299) { "Issue notification returned HTTP ${response.statusCode()}" }
                val bytes = it.readNBytes(4_000_001)
                require(bytes.size <= 4_000_000) { "Issue notification metadata exceeded its limit" }
                catalogJson.parseToJsonElement(bytes.toString(Charsets.UTF_8))
            }
        } finally { timeout.cancel(false) }
    }
    override fun close() { timer.shutdownNow() }
}

internal fun notifyConfirmedMissingLinks(index: LinkHealthIndex, api: LinkHealthIssueApi): String {
    val missing = index.results.filter { it.status == "missing" || (it.status == "needs-access" && !linkHealthKnownPrivateSource(it.url)) }.sortedBy { it.url }
    if (missing.isEmpty()) return "No new unavailable or access-limited source links; no issue notification was sent."
    val fingerprint = MessageDigest.getInstance("SHA-256").digest(missing.joinToString("\n") { "${it.status} ${it.httpStatus} ${it.url}" }.toByteArray())
        .joinToString("") { "%02x".format(it) }
    val fingerprintMarker = "<!-- missing-sha256:$fingerprint -->"
    val body = buildString {
        appendLine(LINK_HEALTH_ISSUE_MARKER); appendLine(fingerprintMarker)
        val confirmed = missing.count { it.status == "missing" }
        appendLine("The daily JHub check found $confirmed confirmed unavailable URLs (HTTP 404/410) and ${missing.size - confirmed} sources needing access review.")
        appendLine(); appendLine("Access-review results can mean sign-in, a newly private source, or removal; they do not confirm deletion. The already-known private DietDroid repository is excluded. Bot challenges, rate limits and temporary errors stay in the report without triggering this issue.")
        appendLine(); appendLine("Latest check: ${index.updated}")
        appendLine("Full report: https://github.com/$LINK_HEALTH_REPOSITORY/blob/main/data/link-health.json")
        appendLine()
        missing.take(50).forEach { appendLine("- ${if (it.status == "missing") "Unavailable" else "Access review (private, login or removed)"} · HTTP ${it.httpStatus ?: "redirect"}: `${it.url.take(900)}`") }
        if (missing.size > 50) appendLine("Additional URLs are listed in the full report.")
        appendLine(); appendLine("Please review the listed sources and access requirements. Existing verified JHub mirrors remain available independently.")
    }
    var existing: JsonObject? = null
    for (page in 1..10) {
        val issues = api.request("/repos/$LINK_HEALTH_REPOSITORY/issues?state=all&creator=github-actions%5Bbot%5D&per_page=30&page=$page").jsonArray
        existing = issues.map { it.jsonObject }.firstOrNull {
            it["title"]?.jsonPrimitive?.contentOrNull == LINK_HEALTH_ISSUE_TITLE &&
                it["user"]?.jsonObject?.get("login")?.jsonPrimitive?.contentOrNull == "github-actions[bot]" &&
                it["pull_request"] == null && it["body"]?.jsonPrimitive?.contentOrNull.orEmpty().contains(LINK_HEALTH_ISSUE_MARKER)
        }
        if (existing != null || issues.size < 30) break
        require(page < 10) { "Cannot establish a unique bot-owned notification issue within the listing limit" }
    }
    if (existing == null) {
        api.request("/repos/$LINK_HEALTH_REPOSITORY/issues", "POST", buildJsonObject {
            put("title", LINK_HEALTH_ISSUE_TITLE); put("body", body); put("assignees", JsonArray(listOf(JsonPrimitive("QinFrance"))))
        })
        return "Created one maintainer issue for ${missing.size} unavailable or access-review URLs."
    }
    val oldBody = existing["body"]?.jsonPrimitive?.contentOrNull.orEmpty()
    if (fingerprintMarker in oldBody) return "Source-review set is unchanged; the existing issue was not repeated."
    val number = existing["number"]!!.jsonPrimitive.int.also { require(it > 0) }
    api.request("/repos/$LINK_HEALTH_REPOSITORY/issues/$number", "PATCH", buildJsonObject { put("body", body); put("state", "open") })
    api.request("/repos/$LINK_HEALTH_REPOSITORY/issues/$number/comments", "POST", buildJsonObject {
        put("body", "The unavailable/access-review source set changed. The issue now lists ${missing.size} URLs with distinct status labels; see the updated report and review details above.")
    })
    return "Updated the existing bot-owned maintainer issue for ${missing.size} unavailable or access-review URLs."
}

fun checkSourceLinks() {
    val urls = collectSourceLinks(loadCatalog())
    val selected = roundRobinLinkHosts(urls.take(LINK_HEALTH_MAX_LINKS))
    val executor = Executors.newFixedThreadPool(4)
    val results: List<LinkHealthResult>
    var probed = 0
    try {
        PublicLinkHealthTransport().use { transport ->
            val checker = LinkHealthChecker(transport)
            val futures = selected.map { url -> executor.submit<LinkHealthResult> { checker.check(url) } }
            results = futures.mapIndexed { i, future ->
                val result = future.get()
                if ((i + 1) % 50 == 0) println("Processed ${i + 1}/${selected.size} source URLs; no source files are executed.")
                result
            }.sortedBy { it.url }
            probed = checker.probedLinks
        }
    } finally { executor.shutdownNow() }
    val index = LinkHealthIndex(updated = Instant.now().toString(), results = results, counts = results.groupingBy { it.status }.eachCount().toSortedMap(),
        totalLinks = urls.size, probedLinks = probed, truncated = urls.size > LINK_HEALTH_MAX_LINKS)
    val file = File("data/link-health.json")
    file.parentFile.mkdirs()
    val temporary = File(file.parentFile, "link-health.json.tmp")
    temporary.writeText(catalogJson.encodeToString(LinkHealthIndex.serializer(), index))
    Files.move(temporary.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
    var notification = "Issue notifications are available only in the target repository's workflow."
    val token = System.getenv("GITHUB_TOKEN").orEmpty()
    if (System.getenv("GITHUB_REPOSITORY") == LINK_HEALTH_REPOSITORY && token.isNotBlank()) {
        notification = try { GitHubLinkHealthIssueApi(token).use { notifyConfirmedMissingLinks(index, it) } }
        catch (error: Exception) { "Report saved; maintainer notification needs attention: ${linkHealthText(error.message.orEmpty())}" }
    }
    val summary = buildString {
        appendLine("## Source link availability"); appendLine()
        appendLine("${index.results.size}/${index.totalLinks} URLs processed; ${index.probedLinks} URLs probed. Source pages and HTTP reachability do not certify file integrity or compatibility.")
        appendLine(); appendLine("| Result | URLs |\n| --- | ---: |")
        index.counts.forEach { (status, count) -> appendLine("| $status | $count |") }
        appendLine(); appendLine(notification)
        if (index.truncated) appendLine("The ${LINK_HEALTH_MAX_LINKS}-URL limit was reached; remaining URLs were not checked.")
    }
    System.getenv("GITHUB_STEP_SUMMARY")?.let { File(it).appendText(summary) }
    println(summary)
}

import java.net.InetAddress
import java.io.ByteArrayInputStream
import java.net.URI
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.*
import kotlin.test.*

class LinkHealthTest {
    private val publicAddress = InetAddress.getByAddress(byteArrayOf(8, 8, 8, 8))
    private val publicDns: (String) -> List<InetAddress> = { listOf(publicAddress) }
    private val uri = URI("https://dietdroid.com/example")
    private fun response(code: Int, body: String = "", headers: Map<String, String> = emptyMap()) = LinkHealthProbeResponse(code, headers, body.toByteArray())

    @Test fun notFoundIsOnlyMissingWithoutAnAccessOrChallengeSignal() {
        assertEquals("missing", classifyLinkHealthResponse(uri, response(404)).status)
        assertEquals("missing", classifyLinkHealthResponse(uri, response(410)).status)
        assertEquals("blocked", classifyLinkHealthResponse(uri, response(404, "<title>Just a moment...</title>")).status)
        assertEquals("blocked", classifyLinkHealthResponse(uri, response(404, headers = mapOf("CF-Mitigated" to "challenge"))).status)
        assertEquals("needs-access", classifyLinkHealthResponse(uri, response(404, "You need access")).status)
        assertEquals("blocked", classifyLinkHealthResponse(uri, response(403)).status)
        assertEquals("rate-limited", classifyLinkHealthResponse(uri, response(429)).status)
        assertEquals("temporary-error", classifyLinkHealthResponse(uri, response(503)).status)
        assertEquals("temporary-error", classifyLinkHealthResponse(uri, response(403, "ExpiredToken")).status)
        assertEquals("needs-access", classifyLinkHealthResponse(URI("https://github.com/owner/project"), response(404)).status)
        assertEquals("needs-access", classifyLinkHealthResponse(URI("https://github.com/alltechdev/DietDroid/releases"), response(410)).status)
        assertEquals("available", classifyLinkHealthResponse(uri, response(206)).status)
    }

    @Test fun credentialsLocalAddressesAndPrivateDnsAreRejected() {
        for (url in listOf("http://dietdroid.com/test", "https://token@dietdroid.com/test", "https://dietdroid.com:443/test", "https://localhost/test", "https://127.0.0.1/test", "https://[::1]/test", "https://dietdroid.com.evil.test/test")) {
            assertFailsWith<IllegalArgumentException>(url) { validateLinkHealthUrl(url, publicDns) }
        }
        val localDns: (String) -> List<InetAddress> = { listOf(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))) }
        assertFailsWith<IllegalArgumentException> { validateLinkHealthUrl(uri.toString(), localDns) }
        assertFailsWith<IllegalArgumentException> { validateLinkHealthUrl(uri.toString(), { listOf(publicAddress, InetAddress.getByName("192.168.1.1")) }) }
        for (address in listOf("0.0.0.0", "127.0.0.1", "10.0.0.1", "172.16.0.1", "192.168.1.1", "169.254.169.254", "100.64.0.1", "198.18.0.1", "192.0.2.1", "203.0.113.1", "224.0.0.1", "240.0.0.1", "::1", "fc00::1", "fd12::1", "fe80::1", "2001:db8::1", "::ffff:127.0.0.1")) {
            assertFalse(linkHealthPublicAddress(InetAddress.getByName(address)), address)
        }
        assertTrue(linkHealthPublicAddress(publicAddress))
        val escaped = "https://github.com/example/project/releases/download/v1%2Fstable/app.apk?download=1#notes"
        assertEquals(escaped.substringBefore('#'), validateLinkHealthUrl(escaped, publicDns).toString())
    }

    private class FakeTransport(private val respond: (URI, String) -> LinkHealthProbeResponse) : LinkHealthTransport {
        val requests = mutableListOf<Pair<URI, String>>()
        override fun request(uri: URI, method: String): LinkHealthProbeResponse { requests += uri to method; return respond(uri, method) }
    }
    private fun checker(transport: LinkHealthTransport, dns: (String) -> List<InetAddress> = publicDns) = LinkHealthChecker(transport, dns, minimumHostIntervalMillis = 0)

    @Test fun everyRedirectRechecksScopeAndDnsWhileLoginRedirectsNeedAccess() {
        val unknown = FakeTransport { _, _ -> response(302, headers = mapOf("location" to "https://example.evil/private")) }
        assertEquals("blocked", checker(unknown).check(uri.toString()).status)
        assertEquals(1, unknown.requests.size)
        val privateRedirect = FakeTransport { _, _ -> response(302, headers = mapOf("Location" to "https://github.com/internal")) }
        val resolved = mutableListOf<String>()
        val guarded = checker(privateRedirect) { host -> resolved += host; if (host == "github.com") listOf(InetAddress.getByName("10.0.0.1")) else listOf(publicAddress) }
        assertEquals("invalid", guarded.check(uri.toString()).status)
        assertEquals(listOf("dietdroid.com", "github.com"), resolved)
        assertEquals(1, privateRedirect.requests.size)
        val login = FakeTransport { _, _ -> response(302, headers = mapOf("Location" to "https://accounts.google.com/ServiceLogin?continue=private")) }
        val result = checker(login).check("https://drive.google.com/file/d/1234567890/view")
        assertEquals("needs-access", result.status)
        assertEquals("https://accounts.google.com/ServiceLogin", result.finalUrl)
        assertEquals(1, login.requests.size)
        val credentialRedirect = FakeTransport { _, _ -> response(302, headers = mapOf("Location" to "https://secret@github.com/private")) }
        assertEquals("invalid", checker(credentialRedirect).check(uri.toString()).status)
    }

    @Test fun methodFallbackUsesOnlyBoundedAnonymousProbesAndKeepsRedirectQueriesPrivate() {
        val methods = FakeTransport { _, method -> response(if (method == "GET") 405 else 200) }
        assertEquals("available", checker(methods).check(uri.toString()).status)
        assertEquals(listOf("GET", "HEAD"), methods.requests.map { it.second })
        val get = linkHealthProbeRequest(uri, "GET")
        assertEquals("bytes=0-1023", get.headers().firstValue("Range").orElseThrow())
        assertTrue(get.headers().firstValue("Authorization").isEmpty)
        assertTrue(get.headers().firstValue("Cookie").isEmpty)
        assertEquals(20, get.timeout().orElseThrow().seconds)
        assertEquals(65536, LINK_HEALTH_BODY_LIMIT)
        val large = ByteArrayInputStream(ByteArray(1_000_000))
        assertEquals(65536, readLinkHealthProbeBody(large, "GET").size)
        assertEquals(1_000_000 - 65536, large.available())
        assertTrue(readLinkHealthProbeBody(large, "HEAD").isEmpty())
        assertEquals(1_000_000 - 65536, large.available())
        assertTrue(linkHealthProbeRequest(uri, "HEAD").headers().firstValue("Range").isEmpty)
        val redirects = FakeTransport { requested, _ ->
            if (requested.host == "github.com") response(302, headers = mapOf("Location" to "https://release-assets.githubusercontent.com/asset?token=temporary")) else response(206)
        }
        val result = checker(redirects).check("https://github.com/example/project/releases/download/v1/app.apk")
        assertEquals("available", result.status)
        assertEquals("https://release-assets.githubusercontent.com/asset", result.finalUrl)
        assertTrue("token" !in result.finalUrl)
    }

    @Test fun blockedOriginsAndBudgetLimitsNeverInventMissingResults() {
        val transport = FakeTransport { _, _ -> response(403) }
        val checker = checker(transport)
        assertEquals("blocked", checker.check("https://jtechforums.org/first").status)
        val skipped = checker.check("https://jtechforums.org/second")
        assertEquals("blocked", skipped.status)
        assertNull(skipped.httpStatus)
        assertContains(skipped.reason, "Not checked individually")
        assertEquals(1, transport.requests.size)
        val budget = LinkHealthChecker(transport, publicDns, minimumHostIntervalMillis = 0, deadlineNanos = System.nanoTime() - TimeUnit.SECONDS.toNanos(1))
        assertEquals("temporary-error", budget.check("https://dietdroid.com/new").status)
        assertEquals(1, transport.requests.size)
    }

    @Test fun collectorIncludesAllCatalogAndDriveSourceDownloadAndPartUrlsWithoutLocalPaths() {
        val part = DownloadPart("part", "https://github.com/example/parts/part", 5, "a".repeat(64))
        val resource = Resource("ROM", "https://drive.google.com/source", "firmware", mirrorUrl = "https://github.com/example/mirror", sourceUrl = "https://dietdroid.com/docs", downloadParts = listOf(part))
        val app = AppRecord("app", "App", "", "Tools", "https://github.com/example/app", "", downloadUrl = "downloads/local.apk", sourceArchive = "https://github.com/example/source", sourceUrl = "https://jtechforums.org/post", originalDownloadUrl = "https://jtechforums.org/uploads/file.apk", iconUrl = "https://github.com/example/icon", noticeUrl = "https://github.com/example/notice")
        val entry = ContentEntry("entry", "Entry", "tools", url = "https://github.com/example/entry", downloadUrl = "https://github.com/example/tool.zip", downloadParts = listOf(part))
        val catalog = Catalog(devices = listOf(Device("phone", "Phone", "Brand", "bar", "", "https://dietdroid.com/phone", listOf(resource))), apps = listOf(app), entries = listOf(entry))
        val directory = Files.createTempDirectory("jhub-link-collector-").toFile()
        try {
            val file = directory.resolve("drive.json")
            file.writeText("""{"sourceUrl":"https://drive.google.com/drive/folders/ROOT1234567","folders":[{"id":"FOLDER1234567"}],"files":[{"id":"FILE1234567","sourceUrl":"https://drive.google.com/file/d/FILE1234567/view"}]}""")
            val urls = collectSourceLinks(catalog, file)
            assertEquals(urls.distinct(), urls)
            assertTrue(urls.none { it.startsWith("downloads/") })
            for (url in listOf(resource.url, resource.mirrorUrl, resource.sourceUrl, part.url, app.repository, app.sourceArchive, app.sourceUrl, app.originalDownloadUrl, app.iconUrl, app.noticeUrl, entry.url, entry.downloadUrl,
                "https://dietdroid.com/phone", "https://drive.google.com/drive/folders/FOLDER1234567", "https://drive.google.com/file/d/FILE1234567/view", "https://drive.usercontent.google.com/download?id=FILE1234567&export=download")) assertContains(urls, url)
            assertEquals(1, urls.count { it == part.url })
        } finally { directory.deleteRecursively() }
    }

    private class FakeIssueApi(private val issues: JsonArray = JsonArray(emptyList())) : LinkHealthIssueApi {
        val calls = mutableListOf<Triple<String, String, JsonObject?>>()
        override fun request(path: String, method: String, body: JsonObject?): JsonElement {
            calls += Triple(path, method, body)
            return if (method == "GET") issues else buildJsonObject { put("number", 10) }
        }
    }
    private fun index(status: String = "missing") = LinkHealthIndex(updated = "2026-12-03T16:00:00Z", results = listOf(LinkHealthResult(uri.toString(), status, if (status == "missing") 404 else 403, "2026-12-03T16:00:00Z")))

    @Test fun notificationsOnlyUseOneBotOwnedIssueForConfirmedMissingSources() {
        val blocked = FakeIssueApi()
        notifyConfirmedMissingLinks(index("blocked"), blocked)
        assertTrue(blocked.calls.isEmpty())
        val knownPrivate = FakeIssueApi()
        notifyConfirmedMissingLinks(index("needs-access").copy(results = listOf(LinkHealthResult("https://github.com/alltechdev/DietDroid/releases", "needs-access", 404, "now"))), knownPrivate)
        assertTrue(knownPrivate.calls.isEmpty())
        val accessReview = FakeIssueApi()
        notifyConfirmedMissingLinks(index("needs-access").copy(results = listOf(LinkHealthResult("https://github.com/example/project", "needs-access", 404, "now"))), accessReview)
        val accessBody = accessReview.calls.single { it.second == "POST" }.third!!["body"]!!.jsonPrimitive.content
        assertContains(accessBody, "do not confirm deletion")
        assertContains(accessBody, "Access review (private, login or removed)")
        val created = FakeIssueApi()
        notifyConfirmedMissingLinks(index(), created)
        val post = created.calls.single { it.second == "POST" }
        assertEquals("/repos/QinFrance/KosherHub/issues", post.first)
        assertEquals(listOf("QinFrance"), post.third!!["assignees"]!!.jsonArray.map { it.jsonPrimitive.content })
        val body = post.third!!["body"]!!.jsonPrimitive.content
        val existing = buildJsonObject { put("number", 10); put("title", "[Link check] Unavailable sources"); put("body", body); put("user", buildJsonObject { put("login", "github-actions[bot]") }) }
        val unchanged = FakeIssueApi(JsonArray(listOf(existing)))
        notifyConfirmedMissingLinks(index(), unchanged)
        assertEquals(listOf("GET"), unchanged.calls.map { it.second })
        val changed = FakeIssueApi(JsonArray(listOf(existing)))
        notifyConfirmedMissingLinks(index().copy(results = index().results + LinkHealthResult("https://dietdroid.com/other", "missing", 410, "now")), changed)
        assertEquals(listOf("GET", "PATCH", "POST"), changed.calls.map { it.second })
        assertTrue(changed.calls.none { it.first == "/repos/QinFrance/KosherHub/issues" && it.second == "POST" })
        val human = JsonObject(existing + ("user" to buildJsonObject { put("login", "QinFrance") }))
        val safe = FakeIssueApi(JsonArray(listOf(human)))
        notifyConfirmedMissingLinks(index(), safe)
        assertTrue(safe.calls.none { it.second == "PATCH" })
    }

    @Test fun notificationCredentialsCannotReachUpstreamOrSpoofedRepositoryPaths() {
        val request = linkHealthNotificationRequest("workflow-token", "/repos/QinFrance/KosherHub/issues", "POST", buildJsonObject { put("title", "Test") })
        assertEquals("Bearer workflow-token", request.headers().firstValue("Authorization").orElseThrow())
        for (path in listOf("/repos/other/repo/issues", "/repos/QinFrance/KosherHub-extra/issues", "/repos/QinFrance/KosherHub/../other/issues", "/repos/QinFrance/KosherHub/%2e%2e/issues", "/repos/QinFrance/KosherHub%2fother/issues", "//api.github.com.evil.test/repos/QinFrance/KosherHub/issues")) {
            assertFailsWith<IllegalArgumentException>(path) { linkHealthNotificationRequest("workflow-token", path, "POST", null) }
        }
        val invalid = checker(FakeTransport { _, _ -> error("Must not send credentials") }).check("https://private-token@dietdroid.com/file?secret=value")
        assertEquals("invalid", invalid.status)
        assertTrue("private-token" !in invalid.url && "secret=value" !in invalid.url)
    }
}

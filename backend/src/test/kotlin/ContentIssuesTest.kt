import kotlinx.serialization.json.*
import java.io.File
import java.time.Instant
import java.util.Base64
import kotlin.test.*

class ContentIssuesTest {
    private val now = Instant.parse("2026-12-03T18:00:00Z")
    private fun phone(id: String = "new-phone") = PhoneProposal(id, "New Phone", "Maker", "A keypad Android phone", "bar", "https://github.com/phone-maker/$id")
    private fun app(id: String = "new-app") = AppProposal(id, "Useful app", "A simple tool", "Tools", "1.0", "https://github.com/app-maker/$id/releases/download/v1/app.apk", "https://github.com/app-maker/$id", "Apache-2.0", "Android 11", "Standard APK installation")
    private fun rom(device: String = "new-phone", url: String = "https://github.com/rom-maker/build/releases/download/v1/firmware.zip") = ResourceProposal(device, "Firmware v1", "roms", url, "https://github.com/rom-maker/build", "Original terms", "Exact model only; back up first")
    private fun base() = Catalog(devices = listOf(Device("existing-phone", "Existing", "Maker", "bar", "Existing documentation", "https://github.com/phone-maker/existing")))
    private fun body(batch: ContentBatch) = "### Batch JSON\n\n```json\n${catalogJson.encodeToString(ContentBatch.serializer(), batch)}\n```\n"
    private fun event() = buildJsonObject { put("issue", buildJsonObject { put("number", 7); put("body", "stale event body") }) }

    @Test fun `missing phone name subtitle or icon rejects the entire batch atomically`() {
        val baseline = base()
        listOf(phone().copy(name = ""), phone().copy(subtitle = ""), phone().copy(icon = ""), phone().copy(icon = "https://evil.test/icon.svg")).forEach { invalid ->
            assertFails { validateAndApplyContentBatch(baseline, ContentBatch(phones = listOf(invalid), apps = listOf(app()))) }
            assertEquals(1, baseline.devices.size); assertTrue(baseline.apps.isEmpty())
        }
        assertFails { validateAndApplyContentBatch(baseline, ContentBatch(phones = List(101) { phone("phone-$it") })) }
        assertFails { decodeContentBatch(" ".repeat(262145)) }
    }

    @Test fun `one batch creates phone app resources and multi-device article in dependency order`() {
        val guide = EntryProposal("shared-guide", "Setup", "guides", "Setup guide", "Plain text instructions", listOf("new-phone", "existing-phone"), "https://github.com/guide-author/setup", "CC-BY-4.0")
        val batch = ContentBatch(phones = listOf(phone()), apps = listOf(app()), resources = listOf(rom()), entries = listOf(guide))
        val result = validateAndApplyContentBatch(base(), batch)
        val added = result.devices.single { it.id == "new-phone" }
        assertEquals("bar", added.icon); assertEquals("A keypad Android phone", added.subtitle)
        assertEquals("firmware", added.resources.single().kind); assertTrue(added.resources.single().mirrorUrl.isBlank())
        assertEquals("community-release", result.apps.single().status); assertEquals(app().downloadUrl, result.apps.single().downloadUrl)
        assertEquals(listOf("new-phone", "existing-phone"), result.entries.single().deviceIds)
        assertEquals("new-phone", result.entries.single().deviceId)
    }

    @Test fun `JSON types unknown fields duplicate IDs and duplicate artifact URLs are rejected`() {
        val encoded = catalogJson.encodeToString(ContentBatch.serializer(), ContentBatch(phones = listOf(phone())))
        assertFails { decodeContentBatch(encoded.replace("\"schemaVersion\": 1", "\"schemaVersion\": \"1\"")) }
        assertFails { decodeContentBatch(encoded.replace("\"name\": \"New Phone\"", "\"name\": 17")) }
        assertFails { decodeContentBatch(encoded.dropLast(1) + ",\"execute\":\"shell command\"}") }
        assertFails { validateAndApplyContentBatch(base(), ContentBatch(phones = listOf(phone(), phone()))) }
        assertFails { validateAndApplyContentBatch(base(), ContentBatch(apps = listOf(app(), app("other-app").copy(downloadUrl = app().downloadUrl)))) }
        val decoded = decodeContentBatch("```json\r\n$encoded\r\n```")
        assertEquals(phone(), decoded.phones.single())
    }

    @Test fun `public sources reject credentials local addresses placeholders and secret query fields`() {
        listOf("http://github.com/owner/repo", "https://name:secret@github.com/owner/repo", "https://127.0.0.1/file", "https://[::1]/file", "https://localhost/file", "https://service.internal/file", "https://site.test/file", "https://example.com/file", "https://github.com/owner/repo?access_token=secret").forEach { url ->
            assertFails(url) { validateContentUrl(url) }
        }
        assertEquals("https://drive.google.com/uc?export=download&id=public-id", validateContentUrl("https://drive.google.com/uc?export=download&id=public-id"))
        assertEquals("https://github.com/owner/repo#readme", validateContentUrl("https://github.com/owner/repo#readme"))
    }

    @Test fun `updates need exact existing identities and same artifact preserves only verified own copies`() {
        val original = app("keyboard")
        val hosted = AppRecord("keyboard", "Keyboard", "Original", "Tools", original.sourceUrl, "Apache-2.0", original.version, "downloads/keyboard.apk", sha256 = "a".repeat(64), bytes = 500, status = "mirrored", originalDownloadUrl = original.downloadUrl)
        val catalog = base().copy(apps = listOf(hosted))
        val updated = validateAndApplyContentBatch(catalog, ContentBatch(apps = listOf(original.copy(action = "update", summary = "New description"))))
        assertEquals(hosted.downloadUrl, updated.apps.single().downloadUrl); assertEquals(hosted.sha256, updated.apps.single().sha256)
        val newVersion = original.copy(action = "update", version = "2", downloadUrl = original.downloadUrl.replace("/v1/", "/v2/"))
        val newer = validateAndApplyContentBatch(catalog, ContentBatch(apps = listOf(newVersion))).apps.single()
        assertEquals("community-release", newer.status); assertTrue(newer.sha256.isEmpty()); assertEquals(0L, newer.bytes)
        assertFails { validateAndApplyContentBatch(base(), ContentBatch(apps = listOf(original.copy(action = "update")))) }
        val existing = Resource("Original", rom().url, "firmware", mirrorUrl = "https://github.com/QinFrance/KosherHub/releases/download/old/rom.zip", sha256 = "b".repeat(64), bytes = 100)
        val deviceCatalog = catalog.copy(devices = catalog.devices.map { it.copy(resources = listOf(existing)) })
        val proposal = rom("existing-phone", "https://github.com/rom-maker/build/releases/download/v2/firmware.zip").copy(action = "update", replacesUrl = existing.url)
        val wrongUrl = proposal.copy(replacesUrl = "https://github.com/other/file")
        assertFails { validateAndApplyContentBatch(deviceCatalog, ContentBatch(resources = listOf(wrongUrl))) }
        val wrongSection = proposal.copy(section = "tools")
        assertFails { validateAndApplyContentBatch(deviceCatalog, ContentBatch(resources = listOf(wrongSection))) }
        val result = validateAndApplyContentBatch(deviceCatalog, ContentBatch(resources = listOf(proposal))).devices.single().resources.single()
        assertTrue(result.mirrorUrl.isEmpty()); assertTrue(result.sha256.isEmpty())
    }

    @Test fun `only ROM rows wait a full twenty four hours after proposal preparation`() {
        val dir = kotlin.io.path.createTempDirectory("jhub-content-test-").toFile()
        try {
            val batch = ContentBatch(phones = listOf(phone()), apps = listOf(app()), resources = listOf(rom()))
            val submission = createContentSubmission(7, body(batch), batch, now)
            File(dir, "issue-7.json").writeText(catalogJson.encodeToString(ContentSubmission.serializer(), submission))
            val early = mergeContentSubmissions(base(), dir, now.plusSeconds(86399))
            assertEquals(2, early.devices.size); assertEquals(1, early.apps.size)
            assertTrue(early.devices.single { it.id == "new-phone" }.resources.isEmpty())
            val mature = mergeContentSubmissions(base(), dir, now.plusSeconds(86400))
            assertEquals(1, mature.devices.single { it.id == "new-phone" }.resources.size)
            assertFails { validateContentSubmission(submission.copy(releasesAfter = now.toString())) }
            File(dir, "issue-7.json").delete()
            assertEquals(base(), mergeContentSubmissions(base(), dir, now.plusSeconds(90000)))
        } finally { dir.deleteRecursively() }
    }

    @Test fun `a pending ROM update does not prevent other approved content from publishing`() {
        val dir = kotlin.io.path.createTempDirectory("jhub-content-update-test-").toFile()
        try {
            val first = ContentBatch(phones = listOf(phone()), resources = listOf(rom()))
            val second = ContentBatch(apps = listOf(app()), resources = listOf(rom(url = "https://github.com/rom-maker/build/releases/download/v2/firmware.zip").copy(action = "update", replacesUrl = rom().url)))
            listOf(createContentSubmission(7, body(first), first, now), createContentSubmission(8, body(second), second, now.plusSeconds(3600))).forEach { record ->
                File(dir, "issue-${record.issue}.json").writeText(catalogJson.encodeToString(ContentSubmission.serializer(), record))
            }
            val early = mergeContentSubmissions(base(), dir, now.plusSeconds(7200))
            assertEquals(1, early.apps.size); assertTrue(early.devices.single { it.id == "new-phone" }.resources.isEmpty())
            val between = mergeContentSubmissions(base(), dir, now.plusSeconds(86500))
            assertEquals(rom().url, between.devices.single { it.id == "new-phone" }.resources.single().url)
        } finally { dir.deleteRecursively() }
    }

    private class FakeApi(var body: String, var title: String = "[Batch] Proposal", val catalog: Catalog = Catalog()) : AppIssueApi {
        data class Call(val path: String, val method: String, val body: JsonObject?)
        val calls = mutableListOf<Call>()
        var blockPr = false; var existingBranch = false; var state = "open"
        override fun request(path: String, method: String, body: JsonObject?): JsonObject {
            calls += Call(path, method, body)
            return when {
                path.endsWith("/issues/7") -> buildJsonObject { put("state", state); put("title", title); put("body", this@FakeApi.body) }
                path.contains("/contents/") -> buildJsonObject { put("content", Base64.getEncoder().encodeToString(catalogJson.encodeToString(Catalog.serializer(), catalog).toByteArray())) }
                path.endsWith("/git/ref/heads/main") -> buildJsonObject { put("object", buildJsonObject { put("sha", "main-sha") }) }
                path.endsWith("/git/commits/main-sha") -> buildJsonObject { put("tree", buildJsonObject { put("sha", "base-tree") }) }
                path.endsWith("/git/trees") -> buildJsonObject { put("sha", "new-tree") }
                path.endsWith("/git/commits") -> buildJsonObject { put("sha", "new-commit") }
                path.endsWith("/git/refs") -> { if (existingBranch) throw GitHubApiFailure(422); buildJsonObject { put("ref", "created") } }
                path.contains("/git/ref/heads/content-issue-") -> buildJsonObject { put("object", buildJsonObject { put("sha", "existing-commit") }) }
                path.endsWith("/pulls") -> { if (blockPr) throw GitHubApiFailure(403); buildJsonObject { put("html_url", "https://github.com/QinFrance/KosherHub/pull/1") } }
                path.endsWith("/comments") -> buildJsonObject { put("id", 1) }
                else -> error("Unexpected request: $path")
            }
        }
    }

    @Test fun `one issue writes one canonical data file and never executes downloads approves or touches main`() {
        val api = FakeApi(body(ContentBatch(phones = listOf(phone()), resources = listOf(rom()))))
        reviewContentIssue(event(), api, now)
        val tree = api.calls.single { it.path.endsWith("/git/trees") }.body!!["tree"]!!.jsonArray
        assertEquals(1, tree.size); assertEquals("data/content-submissions/issue-7.json", tree.single().jsonObject["path"]!!.jsonPrimitive.content)
        val record = catalogJson.decodeFromString<ContentSubmission>(tree.single().jsonObject["content"]!!.jsonPrimitive.content)
        assertEquals(now.plusSeconds(86400).toString(), record.releasesAfter); assertEquals(1, record.batch.phones.size)
        assertTrue(api.calls.all { it.path.startsWith("repos/QinFrance/KosherHub/") })
        assertFalse(api.calls.any { it.method == "PATCH" || "merge" in it.path || "actions" in it.path || "releases" in it.path })
        assertEquals(1, api.calls.count { it.path.endsWith("/pulls") })
    }

    @Test fun `invalid phone form or site improvement never creates a catalog branch`() {
        val invalid = FakeApi("### Action\nadd\n### ID\nnew-phone\n### Name\nNew Phone\n### Brand\nMaker\n### Subtitle\nGood phone\n### Source URL\nhttps://github.com/phone-maker/phone\n", "[Phone] New")
        reviewContentIssue(event(), invalid, now)
        assertFalse(invalid.calls.any { "/git/" in it.path })
        val valid = FakeApi(invalid.body + "### Icon\nbar\n", "[Phone] New")
        reviewContentIssue(event(), valid, now); assertTrue(valid.calls.any { it.path.endsWith("/pulls") })
        val site = FakeApi("Please improve the website", "[Site] Better design")
        reviewContentIssue(event(), site, now); assertTrue(site.calls.none { it.method != "GET" })
    }

    @Test fun `edited issues create immutable revisions and policy failures retain the reviewed branch`() {
        val first = FakeApi(body(ContentBatch(phones = listOf(phone()))))
        val edit = FakeApi(body(ContentBatch(phones = listOf(phone().copy(subtitle = "A revised subtitle")))))
        listOf(first, edit).forEach { reviewContentIssue(event(), it, now) }
        fun branch(api: FakeApi) = api.calls.single { it.path.endsWith("/git/refs") }.body!!["ref"]!!.jsonPrimitive.content
        assertNotEquals(branch(first), branch(edit))
        val retry = FakeApi(first.body).apply { existingBranch = true }
        reviewContentIssue(event(), retry, now); assertTrue(retry.calls.none { it.path.endsWith("/pulls") || it.method == "PATCH" })
        val blocked = FakeApi(first.body).apply { blockPr = true }
        reviewContentIssue(event(), blocked, now)
        assertContains(blocked.calls.last().body!!["body"]!!.jsonPrimitive.content, "/compare/main...content-issue-7-")
    }

    @Test fun `content transport retains the shared target-only credential boundary`() {
        val request = githubIssueHttpRequest("secret", "QinFrance/KosherHub", "repos/other/source", "GET", null)
        assertTrue(request.headers().firstValue("Authorization").isEmpty)
        assertFailsWith<IllegalArgumentException> { githubIssueHttpRequest("secret", "QinFrance/KosherHub", "repos/other/source/git/refs", "POST", buildJsonObject {}) }
        assertEquals("Bearer secret", githubIssueHttpRequest("secret", "QinFrance/KosherHub", "repos/QinFrance/KosherHub/git/refs", "POST", buildJsonObject {}).headers().firstValue("Authorization").orElse(""))
    }
}

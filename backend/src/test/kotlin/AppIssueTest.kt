import kotlinx.serialization.json.*
import java.util.Base64
import kotlin.test.*

class AppIssueTest {
    @Test fun workflowTokenOnlyAuthenticatesTargetRepositoryWrites() {
        val repository = "QinFrance/KosherHub"
        for (path in listOf("repos/FossifyOrg/Calculator/releases/tags/v1", "repos/cfopuser/app-store", "repos/$repository/issues/7")) {
            val request = githubIssueHttpRequest("test-token", repository, path, "GET", null)
            assertEquals("api.github.com", request.uri().host)
            assertTrue(request.headers().firstValue("Authorization").isEmpty)
        }
        for (method in listOf("POST", "PATCH")) {
            val request = githubIssueHttpRequest("test-token", repository, "repos/$repository/git/refs", method, JsonObject(emptyMap()))
            assertEquals("Bearer test-token", request.headers().firstValue("Authorization").orElse(null))
        }
        for (path in listOf("repos/other/repo/git/refs", "repos/QinFrance/KosherHub-extra/git/refs", "repos/QinFrance/KosherHub%2Fother/git/refs", "repos/QinFrance/KosherHub/%2e%2e/%2e%2e/other/repo/git/refs")) {
            assertFailsWith<IllegalArgumentException> { githubIssueHttpRequest("test-token", repository, path, "POST", JsonObject(emptyMap())) }
        }
    }

    @Test fun proposalContainsOneCanonicalRecordAndNoCatalogOrMirrorApprovalChanges() {
        val api = FakeIssueApi()
        validateAppIssue(event(), "QinFrance/KosherHub", api)
        val tree = api.calls.single { it.path.endsWith("/git/trees") }.body!!["tree"]!!.jsonArray
        assertEquals(1, tree.size)
        assertEquals("data/contributions/issue-7.json", tree.single().jsonObject.text("path"))
        val record = api.record()
        assertEquals("app", record.text("kind"))
        assertEquals("add", record.text("request"))
        assertEquals("community-issue-7", record.text("entryId"))
        assertEquals("app.apk", record.text("assetName"))
        assertEquals(123L, record["assetId"]!!.jsonPrimitive.long)
        assertEquals(42L, record["bytes"]!!.jsonPrimitive.long)
        assertEquals("ab".repeat(32), record.text("sha256"))
        assertEquals(issueBodySha256(api.body), record.text("bodySha256"))
        assertFalse("mirrorApproved" in record)
        assertTrue(api.calls.none { it.path.contains("/releases/download/") || it.method == "PATCH" })
        assertTrue(api.calls.any { it.path.endsWith("/pulls") })
        val ref = api.calls.single { it.path.endsWith("/git/refs") }
        assertEquals("new-commit", ref.body!!.text("sha"))
        assertTrue(ref.body.text("ref").startsWith("refs/heads/contribution-issue-7-"))
    }

    @Test fun romProposalBindsExactDeviceAndExistingOriginalUrl() {
        val api = FakeIssueApi(body = form("rom", true), title = "[ROM] Update")
        validateAppIssue(event(), "QinFrance/KosherHub", api)
        val record = api.record()
        assertEquals("rom", record.text("kind"))
        assertEquals("update", record.text("request"))
        assertEquals("f21-pro", record.text("deviceId"))
        assertEquals("https://example.org/old.zip", record.text("replacesUrl"))
        assertEquals("rom.zip", record.text("assetName"))
    }

    @Test fun newRomHasNoReplacementAndKeepsSourceNotes() {
        val api = FakeIssueApi(body = form("rom"), title = "[ROM] New")
        validateAppIssue(event(), "QinFrance/KosherHub", api)
        val record = api.record()
        assertEquals("add", record.text("request"))
        assertEquals("", record.text("replacesUrl"))
        assertEquals("f21-pro", record.text("deviceId"))
        assertEquals("Original author permits redistribution under MIT.", record.text("redistribution"))
        assertEquals("Exact model and revision only.", record.text("compatibility"))
    }

    @Test fun updateRequiresAnExactExistingAppId() {
        val valid = FakeIssueApi(body = form(updating = true))
        validateAppIssue(event(), "QinFrance/KosherHub", valid)
        assertEquals("existing-app", valid.record().text("entryId"))
        val invalid = FakeIssueApi(body = form(updating = true).replace("\nexisting-app\n", "\nmissing-app\n"))
        validateAppIssue(event(), "QinFrance/KosherHub", invalid)
        assertNoProposal(invalid, "exact entry ID")
    }

    @Test fun aRomCannotTargetAnotherDeviceOrAFilteredIndex() {
        for (body in listOf(form("rom", true).replace("\nf21-pro\n", "\nmissing-device\n"), form("rom", true).replace("https://example.org/old.zip", "0"))) {
            val api = FakeIssueApi(body = body, title = "[ROM] Update")
            validateAppIssue(event(), "QinFrance/KosherHub", api)
            assertNoProposal(api)
        }
    }

    @Test fun rejectsAmbiguousOrCredentialBearingUrlsAndDuplicateHeadings() {
        val download = "https://github.com/owner/app/releases/download/v1/app.apk"
        val cases = listOf(
            form().replace(download, "https://github.com.evil.test/owner/app/releases/download/v1/app.apk"),
            form().replace(download, "$download?token=secret"),
            form().replace(download, "https://user:secret@github.com/owner/app/releases/download/v1/app.apk"),
            form().replace(download, "https://github.com/owner/app/releases/download/v1%2Fsecret/app.apk"),
            form().replace(download, "https://github.com/owner/app/releases/latest/download/app.apk"),
            form() + "\n### Download URL\n\n$download\n",
            form().replace("### Compatibility\n\nExact model and revision only.", "### Compatibility\n\n_No response_")
        )
        cases.forEach { body ->
            val api = FakeIssueApi(body = body)
            validateAppIssue(event(), "QinFrance/KosherHub", api)
            assertNoProposal(api)
            assertTrue(api.calls.none { it.path.startsWith("repos/owner/") }, "Invalid form must fail before upstream requests")
        }
    }

    @Test fun exactAssetMustExistAndBeBelowTheReleaseLimit() {
        for (api in listOf(FakeIssueApi(hasAsset = false), FakeIssueApi(size = 2_147_483_648L), FakeIssueApi(size = 0), FakeIssueApi(privateUpstream = true))) {
            validateAppIssue(event(), "QinFrance/KosherHub", api)
            assertNoProposal(api)
        }
    }

    @Test fun policyBlockedPullRequestKeepsAReviewBranchWithoutPublishing() {
        val api = FakeIssueApi(blockPullRequests = true)
        validateAppIssue(event(), "QinFrance/KosherHub", api)
        assertTrue(api.comments().any { "compare/main...contribution-issue-7-" in it && "policy prevented" in it })
        assertTrue(api.calls.any { it.path.endsWith("/git/refs") })
        assertTrue(api.calls.none { it.method == "PATCH" })
    }

    @Test fun editsCreateDifferentImmutableBranchesWhileRetriesNeverOverwrite() {
        val original = FakeIssueApi()
        val edited = FakeIssueApi(body = form().replace("Useful utility.", "Useful updated utility."))
        listOf(original, edited).forEach { validateAppIssue(event(), "QinFrance/KosherHub", it) }
        fun branch(api: FakeIssueApi) = api.calls.single { it.path.endsWith("/git/refs") }.body!!.text("ref")
        assertNotEquals(branch(original), branch(edited))
        val retry = FakeIssueApi(branchExists = true)
        validateAppIssue(event(), "QinFrance/KosherHub", retry)
        assertTrue(retry.comments().any { "already has a review branch" in it })
        assertTrue(retry.calls.none { it.path.endsWith("/pulls") || it.method == "PATCH" })
    }

    @Test fun currentIssueBodyWinsOverStaleEventAndClosedIssuesDoNothing() {
        val api = FakeIssueApi(body = form().replace("Useful utility.", "Current edited description."))
        validateAppIssue(event(), "QinFrance/KosherHub", api)
        assertEquals("Current edited description.", api.record().text("description"))
        val closed = FakeIssueApi(state = "closed")
        validateAppIssue(event(), "QinFrance/KosherHub", closed)
        assertEquals(1, closed.calls.size)
    }

    private fun assertNoProposal(api: FakeIssueApi, reason: String = "Contribution needs changes") {
        assertTrue(api.calls.none { it.path.contains("/git/") })
        assertTrue(api.comments().any { reason in it }, api.comments().joinToString())
    }
    private fun event() = buildJsonObject { putJsonObject("issue") { put("number", 7); put("body", "stale event body") } }
    private fun JsonObject.text(key: String) = get(key)?.jsonPrimitive?.content.orEmpty()
    private data class Call(val path: String, val method: String, val body: JsonObject?)
    private class FakeIssueApi(
        val body: String = form(), private val title: String = "[App] Request", private val state: String = "open",
        private val blockPullRequests: Boolean = false, private val branchExists: Boolean = false,
        private val hasAsset: Boolean = true, private val size: Long = 42, private val privateUpstream: Boolean = false
    ) : AppIssueApi {
        val calls = mutableListOf<Call>()
        fun comments() = calls.filter { it.path.endsWith("/comments") }.map { it.body!!["body"]!!.jsonPrimitive.content }
        fun record(): JsonObject = catalogJson.parseToJsonElement(calls.single { it.path.endsWith("/git/trees") }.body!!["tree"]!!.jsonArray.single().jsonObject["content"]!!.jsonPrimitive.content).jsonObject
        override fun request(path: String, method: String, body: JsonObject?): JsonObject {
            calls += Call(path, method, body)
            val name = if (title.startsWith("[ROM]")) "rom.zip" else "app.apk"
            return when {
                path == "repos/QinFrance/KosherHub/issues/7" -> buildJsonObject { put("number", 7); put("title", title); put("body", this@FakeIssueApi.body); put("state", state) }
                path == "repos/owner/app" -> buildJsonObject { put("full_name", "owner/app"); put("html_url", "https://github.com/owner/app"); put("private", privateUpstream) }
                path.endsWith("/releases/tags/v1") -> buildJsonObject {
                    put("tag_name", "v1"); put("draft", false)
                    putJsonArray("assets") { if (hasAsset) add(buildJsonObject {
                        put("id", 123); put("name", name); put("size", size); put("updated_at", "2026-12-02T00:00:00Z")
                        put("browser_download_url", "https://github.com/owner/app/releases/download/v1/$name"); put("digest", "sha256:" + "ab".repeat(32))
                    }) }
                }
                path.endsWith("/git/ref/heads/main") -> catalogJson.parseToJsonElement("""{"object":{"sha":"base"}}""").jsonObject
                path.endsWith("/git/commits/base") -> catalogJson.parseToJsonElement("""{"tree":{"sha":"base-tree"}}""").jsonObject
                path.contains("/contents/") -> buildJsonObject { put("content", Base64.getEncoder().encodeToString("""{"apps":[{"id":"existing-app","name":"Existing","description":"","category":"Tools","repository":"https://github.com/owner/existing","license":"MIT"}],"devices":[{"id":"f21-pro","name":"Qin","brand":"Qin","form":"bar","description":"","sourceUrl":"","resources":[{"title":"Old ROM","url":"https://example.org/old.zip","kind":"rom"}]}]}""".toByteArray())) }
                path.endsWith("/git/trees") -> buildJsonObject { put("sha", "new-tree") }
                path.endsWith("/git/commits") -> buildJsonObject { put("sha", "new-commit") }
                path.endsWith("/git/refs") && branchExists -> throw GitHubApiFailure(422)
                path.contains("/git/ref/heads/contribution-") -> buildJsonObject { putJsonObject("object") { put("sha", "existing-review") } }
                path.endsWith("/pulls") -> { if (blockPullRequests) throw GitHubApiFailure(403); buildJsonObject { put("html_url", "https://github.com/QinFrance/KosherHub/pull/1") } }
                else -> JsonObject(emptyMap())
            }
        }
    }
    companion object {
        private fun form(kind: String = "app", updating: Boolean = false): String {
            val request = if (kind == "app") { if (updating) "Update an existing app" else "Add an app" } else { if (updating) "Update an existing ROM" else "Add a ROM" }
            val file = if (kind == "app") "app.apk" else "rom.zip"
            val fields = linkedMapOf(
                "Request type" to request,
                "Existing entry ID" to if (kind == "app" && updating) "existing-app" else "_No response_",
                "Device ID" to if (kind == "rom") "f21-pro" else "_No response_",
                "Existing ROM URL" to if (kind == "rom" && updating) "https://example.org/old.zip" else "_No response_",
                "Name" to "Useful app", "Description" to "Useful utility.", "Version" to "v1",
                "Download URL" to "https://github.com/owner/app/releases/download/v1/$file",
                "Source URL" to "https://github.com/owner/app", "License" to "MIT",
                "Redistribution permission" to "Original author permits redistribution under MIT.",
                "Compatibility" to "Exact model and revision only.", "Installation instructions" to "Read the supplied installation guide."
            )
            return fields.entries.joinToString("\n\n") { (key, value) -> "### $key\n\n$value" } + "\n"
        }
    }
}

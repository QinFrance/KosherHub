import kotlinx.serialization.json.*
import java.io.File
import java.net.URI
import kotlin.test.*

class ContributionsTest {
    private val body = "Reviewed issue body"
    private val hash = "a".repeat(64)
    private fun record(issue: Int = 20, kind: String = "app", request: String = "add", entry: String = "community-issue-$issue") = ContributionRecord(
        issue = issue, issueUrl = "https://github.com/QinFrance/KosherHub/issues/$issue", bodySha256 = contributionBodyHash(body),
        kind = kind, request = request, entryId = entry, deviceId = if (kind == "rom") "f21-pro" else "", name = "Useful file", description = "Reviewed metadata", version = "v1",
        repository = "example/project", sourceUrl = "https://github.com/example/project", downloadUrl = "https://github.com/example/project/releases/download/v1/${if (kind == "app") "app.apk" else "firmware.zip"}",
        assetId = 42, assetName = if (kind == "app") "app.apk" else "firmware.zip", assetUpdatedAt = "2026-12-03T10:00:00Z", bytes = 10, sha256 = hash,
        license = "Apache-2.0", redistribution = "Original author grants redistribution under Apache-2.0", compatibility = "Exact model documented", installation = "Standard installation"
    )
    private fun mirror(record: ContributionRecord, revision: String = "2026-12-03T11:00:00Z") = ContributionMirror(record,
        "https://github.com/QinFrance/KosherHub/releases/download/contribution-${record.issue}/${hash}.${if (record.kind == "app") "apk" else "zip"}", hash, 10, revision)
    private fun device(resources: List<Resource> = emptyList()) = Device("f21-pro", "Qin F21 Pro", "Qin", "bar", "Phone", "https://example.com", resources)

    @Test fun `unmirrored additions and failed app updates do not change public catalog`() {
        val original = AppRecord("keyboard", "Keyboard", "Original", "Tools", "https://github.com/example/old", "Apache-2.0", "1", "https://github.com/QinFrance/KosherHub/releases/download/old/keyboard.apk", sha256 = "b".repeat(64), status = "mirrored")
        val catalog = Catalog(apps = listOf(original))
        val update = record(request = "update", entry = "keyboard")
        assertEquals(catalog, applyContributionMirrors(catalog, listOf(update), emptyList()))
        assertEquals(catalog, applyContributionMirrors(catalog, listOf(record()), emptyList()))
        val published = applyContributionMirrors(catalog, listOf(update), listOf(mirror(update)))
        assertEquals(hash, published.apps.single().sha256)
        assertEquals("v1", published.apps.single().version)
        assertEquals(update.downloadUrl, published.apps.single().originalDownloadUrl)
        assertContains(published.apps.single().notes, update.installation)
        assertContains(published.apps.single().notes, update.redistribution)
    }

    @Test fun `last verified contribution survives edited canonical metadata and missing new transfer`() {
        val added = record()
        val proposedUpdate = added.copy(version = "v2", bodySha256 = "c".repeat(64), downloadUrl = added.downloadUrl.replace("v1/", "v2/"), assetId = 43, sha256 = "d".repeat(64))
        val result = applyContributionMirrors(Catalog(), listOf(proposedUpdate), listOf(mirror(added)))
        assertEquals(1, result.apps.size)
        assertEquals("v1", result.apps.single().version)
        assertEquals(hash, result.apps.single().sha256)
        assertEquals(mirror(added).mirrorUrl, result.apps.single().downloadUrl)
        assertTrue(applyContributionMirrors(Catalog(), emptyList(), listOf(mirror(added))).apps.isEmpty())
    }


    @Test fun `later verified revision of older issue is not overridden by earlier higher issue`() {
        val added = record()
        val update = record(issue = 21, request = "update", entry = added.entryId).copy(version = "v2")
        val latest = added.copy(version = "v3", bodySha256 = "f".repeat(64))
        val mirrors = listOf(mirror(added, "2026-12-03T10:00:00Z"), mirror(update, "2026-12-03T11:00:00Z"), mirror(latest, "2026-12-03T12:00:00Z"))
        val result = applyContributionMirrors(Catalog(), listOf(latest, update), mirrors)
        assertEquals("v3", result.apps.single().version)
    }

    @Test fun `ROM update replaces exact original URL in place and retains instructions`() {
        val old = Resource("Old firmware", "https://github.com/example/old/releases/download/v1/old.zip", "firmware")
        val other = Resource("Guide", "https://example.com/guide", "guide")
        val update = record(kind = "rom", request = "update").copy(replacesUrl = old.url)
        val catalog = Catalog(devices = listOf(device(listOf(other, old))))
        val result = applyContributionMirrors(catalog, listOf(update), listOf(mirror(update)))
        assertEquals(2, result.devices.single().resources.size)
        assertEquals(other, result.devices.single().resources[0])
        val resource = result.devices.single().resources[1]
        assertEquals(update.downloadUrl, resource.url)
        assertEquals(hash, resource.sha256)
        assertContains(resource.notes, update.compatibility)
        assertContains(resource.notes, update.installation)
        assertEquals(update.sourceUrl, resource.sourceUrl)
        assertEquals(catalog, applyContributionMirrors(catalog, listOf(update.copy(deviceId = "other")), listOf(mirror(update.copy(deviceId = "other")))))
        assertEquals(catalog, applyContributionMirrors(catalog, listOf(update.copy(replacesUrl = "missing")), listOf(mirror(update.copy(replacesUrl = "missing")))))
    }

    @Test fun `canonical directory is reloaded after every source rebuild`() {
        val directory = kotlin.io.path.createTempDirectory("contributions-test-").toFile()
        try {
            val item = record()
            File(directory, "issue-${item.issue}.json").writeText(catalogJson.encodeToString(ContributionRecord.serializer(), item))
            File(directory, ".gitkeep").writeText("")
            val index = File(directory, "index.txt")
            index.writeText(catalogJson.encodeToString(ContributionMirrorIndex.serializer(), ContributionMirrorIndex(mirrors = listOf(mirror(item)))))
            assertEquals(item, loadContributionRecords(directory).single())
            assertEquals(item.entryId, mergeContributions(Catalog(), directory, index).apps.single().id)
            assertEquals(item.entryId, mergeContributions(Catalog(), directory, index).apps.single().id)
            File(directory, "issue-${item.issue}.json").renameTo(File(directory, "issue-999.json"))
            assertFailsWith<IllegalArgumentException> { loadContributionRecords(directory) }
        } finally { directory.deleteRecursively() }
    }

    @Test fun `download addresses reject credential hosts latest links and encoded traversal`() {
        val invalid = listOf("http://github.com/example/project/releases/download/v1/app.apk", "https://github.com.evil.test/example/project/releases/download/v1/app.apk", "https://token@github.com/example/project/releases/download/v1/app.apk", "https://github.com/example/project/releases/latest/download/app.apk", "https://github.com/example/project/releases/download/v1/%2e%2e", "https://github.com/example/project/releases/download/v1/a%2fb.apk", "https://github.com/example/project/releases/download/v1/app.apk?token=secret")
        invalid.forEach { url -> assertFailsWith<IllegalArgumentException>(url) { contributionReleaseLocation(url) } }
        assertEquals("v1+build", contributionReleaseLocation("https://github.com/example/project/releases/download/v1+build/app.apk").tag)
        assertFailsWith<IllegalArgumentException> { validateContributionRecord(record().copy(issueUrl = "https://evil.test/issues/20")) }
    }


    @Test fun `workflow credential is confined to exact own repository writes`() {
        val token = "example-scoped-token"
        listOf("https://api.github.com/repos/example/project/releases/assets/42", "https://api.github.com/repos/QinFrance/KosherHub/issues/20", "https://github.com/example/project/releases/download/v1/app.apk", "https://release-assets.githubusercontent.com/example/file?sig=temporary", "https://codeload.github.com/example/project/tar.gz/${"1".repeat(40)}").forEach { url ->
            assertFalse(contributionHttpBuilder(URI(url), token).GET().build().headers().firstValue("Authorization").isPresent)
        }
        listOf("https://api.github.com/repos/QinFrance/KosherHub/releases", "https://uploads.github.com/repos/QinFrance/KosherHub/releases/1/assets?name=hash.apk").forEach { url ->
            assertEquals("Bearer $token", contributionHttpBuilder(URI(url), token, true).POST(java.net.http.HttpRequest.BodyPublishers.noBody()).build().headers().firstValue("Authorization").orElse(""))
        }
        listOf("https://api.github.com/repos/example/project/releases", "https://api.github.com/repos/QinFrance/KosherHub-other/releases", "https://api.github.com/repos/QinFrance/KosherHub/../Other/releases", "https://api.github.com/repos/QinFrance/KosherHub/%2e%2e/Other/releases", "https://api.github.com/repos/QinFrance/KosherHub/%2fOther/releases", "https://api.github.com/repos/QinFrance/KosherHub%2fOther/releases", "https://uploads.github.com.evil.test/repos/QinFrance/KosherHub/releases", "https://github.com/QinFrance/KosherHub/releases", "https://token@api.github.com/repos/QinFrance/KosherHub/releases").forEach { url ->
            assertFailsWith<IllegalArgumentException>(url) { contributionHttpBuilder(URI(url), token, true) }
        }
        assertFailsWith<IllegalArgumentException> { validateContributionRecord(record().copy(bytes = COMMUNITY_MAX_BYTES + 1)) }
        validateContributionRecord(record(kind = "rom").copy(bytes = COMMUNITY_MAX_BYTES + 1))
    }

    private inner class FakeTransport(val item: ContributionRecord) : ContributionMirrorTransport {
        var issueBody = body
        var upstreamChanged = false
        var downloads = 0
        var uploads = 0
        var afterDownload: (() -> Unit)? = null
        var afterUpload: (() -> Unit)? = null
        val paths = mutableListOf<String>()
        override fun metadata(path: String): JsonObject {
            paths += path
            return when {
                path.endsWith("/issues/${item.issue}") -> buildJsonObject { put("body", issueBody) }
                path == "/repos/${item.repository}" -> buildJsonObject { put("full_name", item.repository); put("private", false) }
                path.endsWith("/releases/assets/${item.assetId}") -> buildJsonObject {
                    put("id", item.assetId); put("name", item.assetName); put("browser_download_url", item.downloadUrl)
                    put("size", item.bytes); put("updated_at", if (upstreamChanged) "2026-12-03T11:00:00Z" else item.assetUpdatedAt); put("state", "uploaded"); put("digest", "sha256:${item.sha256}")
                }
                else -> error("Unexpected metadata path")
            }
        }
        override fun download(url: String, destination: File, expectedBytes: Long, expectedSha256: String): CheckedTransfer {
            downloads++; destination.writeBytes(ByteArray(10)); afterDownload?.invoke()
            return CheckedTransfer(item.bytes, hash)
        }
        override fun inspect(record: ContributionRecord, file: File) { assertTrue(file.isFile) }
        override fun upload(record: ContributionRecord, file: File, checked: CheckedTransfer, source: Boolean): String {
            uploads++; afterUpload?.invoke()
            return "https://github.com/QinFrance/KosherHub/releases/download/reviewed/${checked.sha256}.${if (source) "tar.gz" else "apk"}"
        }
    }

    @Test fun `stale issue and replaced release are rejected before any download`() {
        val item = record()
        val stale = FakeTransport(item).apply { issueBody = "Edited after review" }
        assertFailsWith<IllegalArgumentException> { mirrorContribution(item, stale) }
        assertEquals(0, stale.downloads); assertEquals(0, stale.uploads)
        val changed = FakeTransport(item).apply { upstreamChanged = true }
        assertFailsWith<IllegalArgumentException> { mirrorContribution(item, changed) }
        assertEquals(0, changed.downloads); assertEquals(0, changed.uploads)
        val racedAsset = FakeTransport(item).apply { afterDownload = { upstreamChanged = true } }
        assertFailsWith<IllegalArgumentException> { mirrorContribution(item, racedAsset) }
        assertEquals(1, racedAsset.downloads); assertEquals(0, racedAsset.uploads)
        val during = FakeTransport(item).apply { afterDownload = { issueBody = "Edited during transfer" } }
        assertFailsWith<IllegalArgumentException> { mirrorContribution(item, during) }
        assertEquals(1, during.downloads); assertEquals(0, during.uploads)
        val duringUpload = FakeTransport(item).apply { afterUpload = { issueBody = "Edited during upload" } }
        assertFailsWith<IllegalArgumentException> { mirrorContribution(item, duringUpload) }
        assertEquals(1, duringUpload.uploads)
    }

    @Test fun `verified app transfer binds exact reviewed record and public provenance`() {
        val item = record()
        val transport = FakeTransport(item)
        val result = mirrorContribution(item, transport)
        assertEquals(item, result.record)
        assertEquals(hash, result.sha256)
        assertEquals(item.bytes, result.bytes)
        assertEquals(1, transport.downloads); assertEquals(1, transport.uploads)
        assertEquals(3, transport.paths.count { it.endsWith("/issues/${item.issue}") })
        assertEquals(item.name, applyContributionMirrors(Catalog(), listOf(item), listOf(result)).apps.single().name)
    }

    @Test fun `copyleft binary cannot publish without pinned corresponding source`() {
        listOf("GNU General Public License version 3", "GNU Lesser General Public License", "GNU Affero General Public License").forEach { license ->
            val fullName = record().copy(license = license)
            assertFailsWith<IllegalArgumentException> { mirrorContribution(fullName, FakeTransport(fullName)) }
        }
        val item = record().copy(license = "GPL-3.0-only")
        val transport = FakeTransport(item)
        assertFailsWith<IllegalArgumentException> { mirrorContribution(item, transport) }
        assertEquals(0, transport.downloads); assertEquals(0, transport.uploads)
        val pinned = item.copy(sourceUrl = "https://github.com/example/project/archive/${"1".repeat(40)}.tar.gz")
        val allowed = FakeTransport(pinned)
        val result = mirrorContribution(pinned, allowed)
        assertEquals(2, allowed.downloads); assertEquals(2, allowed.uploads)
        assertTrue(result.sourceArchive.isNotEmpty())
        assertEquals(hash, result.sourceSha256)
        assertEquals(1, applyContributionMirrors(Catalog(), listOf(pinned), listOf(result)).apps.size)
        assertTrue(applyContributionMirrors(Catalog(), listOf(pinned), listOf(result.copy(sourceArchive = ""))).apps.isEmpty())
    }
}

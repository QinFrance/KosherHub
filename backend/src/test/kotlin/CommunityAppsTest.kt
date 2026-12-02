import kotlinx.serialization.json.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.*

class CommunityAppsTest {
    private val upload = "https://jtechforums.org/uploads/short-url/TestUpload.apk"

    @Test fun aRunWithOnlyFailedFilesIsUnavailableRatherThanUnchecked() {
        assertEquals("unavailable", communitySourceAccessStatus("not-checked", 0, 61))
        assertEquals("not-checked", communitySourceAccessStatus("not-checked", 0, 0))
        assertEquals("not-checked", communitySourceAccessStatus("not-checked", 1, 1))
        assertEquals("available", communitySourceAccessStatus("available", 1, 1))
        assertEquals("blocked", communitySourceAccessStatus("blocked", 0, 1))
    }

    @Test fun uploadsUseOnlyTheObservedPublicOriginAndNeverCredentials() {
        assertEquals("jtechforums.org", checkedCommunityUploadUrl(upload).host)
        assertTrue(communityPublicUploadRequest(upload).headers().firstValue("Authorization").isEmpty)
        for (url in listOf("http://jtechforums.org/uploads/x.apk", "https://evil.example/uploads/x.apk",
            "https://jtechforums.org.evil.example/uploads/x.apk", "https://token@jtechforums.org/uploads/x.apk",
            "https://jtechforums.org/uploads/%2e%2e/private.apk", "https://jtechforums.org/uploads/x.exe", "$upload?token=secret", "$upload#fragment")) {
            assertFailsWith<IllegalArgumentException>(url) { checkedCommunityUploadUrl(url) }
        }
        val hash = "a".repeat(64)
        assertEquals("community-$hash", communityReleaseTag(hash))
        assertFailsWith<IllegalArgumentException> { communityReleaseTag("../../main") }
    }

    @Test fun streamedCopiesEnforceSizeAndChecksumBeforePublication() {
        val file = Files.createTempFile("community-copy-test-", ".bin").toFile()
        val bytes = "abc".toByteArray()
        try {
            assertEquals(CommunityTransfer(3, sha256(bytes)), copyCommunityUpload(ByteArrayInputStream(bytes), file, 3, sha256(bytes)))
            assertFailsWith<IllegalArgumentException> { copyCommunityUpload(ByteArrayInputStream(bytes), file, 2) }
            assertFailsWith<IllegalArgumentException> { copyCommunityUpload(ByteArrayInputStream(bytes), file, 4) }
            assertFailsWith<IllegalArgumentException> { copyCommunityUpload(ByteArrayInputStream(bytes), file, 3, "0".repeat(64)) }
            assertFailsWith<IllegalArgumentException> { copyCommunityUpload(ByteArrayInputStream(bytes), file, COMMUNITY_MAX_BYTES + 1) }
        } finally { file.delete() }
    }

    @Test fun compiledManifestIdentityIsReadWithoutExecutingTheApk() {
        val parsed = parseCommunityManifest(manifest())
        assertEquals("com.example.app", parsed.packageName)
        assertEquals("1.2", parsed.versionName)
        assertEquals("42", parsed.versionCode)
        assertFailsWith<IllegalArgumentException> { parseCommunityManifest(manifest("../bad")) }
        assertFailsWith<IllegalArgumentException> { parseCommunityManifest(manifest().copyOf(20)) }
        assertFailsWith<IllegalArgumentException> { parseCommunityManifest("<manifest package=\"com.example.app\"/>".toByteArray()) }
    }

    @Test fun apkBundlesAreInspectedWithNoPathExtractionAndMissingApksAreRejected() {
        val file = Files.createTempFile("community-container-test-", ".zip").toFile()
        val apk = zip("AndroidManifest.xml" to manifest())
        try {
            file.writeBytes(apk)
            assertEquals("com.example.app", inspectCommunityUpload(file, "apk").single().packageName)
            file.writeBytes(zip("folder/app.apk" to apk))
            assertEquals("folder/app.apk", inspectCommunityUpload(file, "zip").single().entryName)
            file.writeBytes(zip("../app.apk" to apk))
            assertFailsWith<IllegalArgumentException> { inspectCommunityUpload(file, "zip") }
            file.writeBytes(zip("readme.txt" to "No APK".toByteArray()))
            assertFailsWith<IllegalArgumentException> { inspectCommunityUpload(file, "zip") }
            assertFailsWith<IllegalArgumentException> { inspectCommunityUpload(file, "apk") }
        } finally { file.delete() }
    }

    @Test fun forumFailureRetainsAllCheckedInEvidenceAndDoesNotInventCoverage() {
        val previous = catalogJson.parseToJsonElement("""{"applications":[{"id":"saved","customProvenance":"kept"}],"posts":[{"postNumber":2,"bodyText":"Original instructions"}],"coverage":{"complete":false,"loadedPostNumbers":[2],"streamIds":[],"accessBlockers":[]}}""").jsonObject
        val retained = communityManifestWithFailure(previous, listOf("Public topic returned HTTP 403"))
        assertEquals(previous["applications"], retained["applications"])
        assertEquals(previous["posts"], retained["posts"])
        assertEquals(previous["coverage"]!!.jsonObject["loadedPostNumbers"], retained["coverage"]!!.jsonObject["loadedPostNumbers"])
        assertFalse(retained["coverage"]!!.jsonObject["complete"]!!.jsonPrimitive.boolean)
        assertTrue(retained["coverage"]!!.jsonObject["streamIds"]!!.jsonArray.isEmpty())
        val full = JsonObject(previous + ("coverage" to buildJsonObject { put("complete", true); put("verifiedAt", "2026-12-02T12:00:00Z"); put("loadedPostCount", 108) }))
        val blockedRefresh = communityManifestWithFailure(full, listOf("HTTP 403"))["coverage"]!!.jsonObject
        assertTrue(blockedRefresh["complete"]!!.jsonPrimitive.boolean)
        assertEquals("2026-12-02T12:00:00Z", blockedRefresh["verifiedAt"]!!.jsonPrimitive.content)
        assertEquals("unavailable", blockedRefresh["refreshStatus"]!!.jsonPrimitive.content)
        assertEquals(108, blockedRefresh["loadedPostCount"]!!.jsonPrimitive.int)
    }

    @Test fun optOutsAreExcludedAndPendingDownloadsNeverRedirectToAnExternalCatalog() {
        assertTrue(communityOptOut("Please don't mirror this APK."))
        assertTrue(communityOptOut("Please don’t mirror this APK."))
        assertTrue(communityOptOut("Please don't add this app to your website."))
        assertTrue(communityOptOut("I don't want it added."))
        assertFalse(communityOptOut("This app does not require root."))
        assertFalse(communityOptOut("Please specifically specify if you do not want it added."))
        assertEquals("Keep these steps", communityPlainText("<aside class='quote'>do not mirror quoted text</aside><script>bad()</script><p>Keep these steps</p>"))
        val candidate = CommunityAppCandidate("jtech-990-test", "Test", "Test.apk", upload, 2, "https://jtechforums.org/t/uploaded-apps-thread/990/2",
            compatibility = listOf("Test device, poster report"), installationInstructions = "Use the original instructions", credits = listOf("Uploader"), autoMirrorAllowed = true)
        fun data(app: CommunityAppCandidate) = buildJsonObject { put("applications", catalogJson.encodeToJsonElement(listOf(app))); put("posts", JsonArray(emptyList())) }
        val pending = communityCatalogRecords(data(candidate), CommunityMirrorIndex()).single()
        assertEquals("pending-mirror", pending.status)
        assertEquals("", pending.downloadUrl)
        assertEquals(upload, pending.originalDownloadUrl)
        assertTrue(pending.notes.contains("Use the original instructions"))
        assertTrue(communityCatalogRecords(data(candidate.copy(optOut = true)), CommunityMirrorIndex()).isEmpty())
        val mirror = CommunityMirror(candidate.id, candidate.name, upload, candidate.postUrl, 2, candidate.fileName, "a".repeat(64), 42,
            "apk", "https://github.com/QinFrance/KosherHub/releases/download/community-${"a".repeat(64)}/${"a".repeat(64)}.apk", "https://github.com/QinFrance/KosherHub/releases/download/notice.json", communityReleaseTag("a".repeat(64)), 1,
            listOf(CommunityApkIdentity("com.example.app", "1.2")), "2026-12-02T00:00:00Z")
        val hosted = communityCatalogRecords(data(candidate), CommunityMirrorIndex(mirrors = listOf(mirror))).single()
        assertEquals("mirrored", hosted.status)
        assertEquals(mirror.mirrorUrl, hosted.downloadUrl)
        assertEquals("1.2", hosted.version)
    }

    @Test fun externalAndRightsRestrictedVariantsRemainVisibleWithoutAutomaticDownload() {
        val external = CommunityAppCandidate("jtech-990-external", "External variant", "variant.apk", "https://drive.google.com/file/d/example/view", 3,
            "https://jtechforums.org/t/uploaded-apps-thread/990/3", pendingExternal = true, pendingReason = "Source requires review")
        val input = buildJsonObject { put("applications", catalogJson.encodeToJsonElement(listOf(external))); put("posts", JsonArray(emptyList())) }
        val entry = communityCatalogRecords(input, CommunityMirrorIndex()).single()
        assertEquals("External variant", entry.name)
        assertEquals("pending-review", entry.status)
        assertEquals("", entry.downloadUrl)
        assertEquals(external.sourceUrl, entry.originalDownloadUrl)
        assertFalse(communityMirrorAllowed(external))
        assertFalse(communityMirrorAllowed(external.copy(sourceUrl = upload, pendingExternal = false, autoMirrorAllowed = true, reviewFlags = listOf("Premium features unlocked"))))
        assertFalse(communityMirrorAllowed(external.copy(sourceUrl = upload, pendingExternal = false, autoMirrorAllowed = true, mirrorBlockReasons = listOf("requires-rights-review"))))
        assertFalse(publicCommunityReferenceUrl("https://127.0.0.1/app.apk"))
        assertFalse(publicCommunityReferenceUrl("https://token@example.com/app.apk"))
        assertFalse(publicCommunityReferenceUrl("https://server.local/app.apk"))
        assertTrue(publicCommunityReferenceUrl("https://github.com/example/project"))
    }

    @Test fun aliasedStringsShareDecodedStorageInsteadOfExpandingByReferenceCount() {
        val pool = stringPool(List(20_000) { "same" })
        // Repoint every string slot to the first, simulating a small heavily aliased pool.
        val buffer = ByteBuffer.wrap(pool).order(ByteOrder.LITTLE_ENDIAN)
        for (index in 0 until 20_000) buffer.putInt(28 + index * 4, 0)
        val bytes = ByteBuffer.allocate(8 + pool.size).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(3).putShort(8).putInt(8 + pool.size).put(pool).array()
        assertFailsWith<IllegalStateException> { parseCommunityManifest(bytes) } // cleanly reaches missing-manifest error
    }

    @Test fun overlappingStringOffsetsCannotExceedTheAggregateDecodeBudget() {
        val count = 30
        val dataStart = 28 + count * 4
        val total = dataStart + 200_000 + count * 8 + 8
        val pool = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        pool.putShort(1).putShort(28).putInt(total).putInt(count).putInt(0).putInt(0).putInt(dataStart).putInt(0)
        for (index in 0 until count) {
            pool.putInt(28 + index * 4, index * 8)
            pool.putShort(dataStart + index * 8, 0x8001.toShort())
            pool.putShort(dataStart + index * 8 + 2, 0x86a0.toShort())
        }
        val bytes = ByteBuffer.allocate(total + 8).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(3).putShort(8).putInt(total + 8).put(pool.array()).array()
        val error = assertFailsWith<IllegalArgumentException> { parseCommunityManifest(bytes) }
        assertTrue(error.message.orEmpty().contains("budget"))
    }

    @Test fun incompleteOrMismatchedExistingAssetsAreNeverAcceptedAsVerifiedNotices() {
        fun asset(state: String, size: Int, digest: String) = buildJsonObject { put("state", state); put("size", size); put("digest", digest) }
        val hash = "a".repeat(64)
        verifyCommunityExistingAsset(asset("uploaded", 42, "sha256:$hash"), 42, hash)
        assertFailsWith<IllegalArgumentException> { verifyCommunityExistingAsset(asset("starter", 0, ""), 42, hash) }
        assertFailsWith<IllegalArgumentException> { verifyCommunityExistingAsset(asset("uploaded", 0, "sha256:$hash"), 42, hash) }
        assertFailsWith<IllegalArgumentException> { verifyCommunityExistingAsset(asset("uploaded", 42, "sha256:${"b".repeat(64)}"), 42, hash) }
    }

    private fun zip(vararg entries: Pair<String, ByteArray>): ByteArray = ByteArrayOutputStream().also { output ->
        ZipOutputStream(output).use { zip -> entries.forEach { (name, data) -> zip.putNextEntry(ZipEntry(name)); zip.write(data); zip.closeEntry() } }
    }.toByteArray()

    private fun stringPool(strings: List<String>): ByteArray {
        val data = ByteArrayOutputStream()
        val offsets = strings.map { text ->
            val start = data.size(); val bytes = text.toByteArray()
            require(bytes.size < 128)
            data.write(text.length); data.write(bytes.size); data.write(bytes); data.write(0)
            start
        }
        val start = 28 + strings.size * 4
        val total = (start + data.size() + 3) / 4 * 4
        val buffer = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putShort(1).putShort(28).putInt(total).putInt(strings.size).putInt(0).putInt(0x100).putInt(start).putInt(0)
        offsets.forEach { buffer.putInt(it) }; buffer.put(data.toByteArray())
        return buffer.array()
    }

    private fun manifest(packageName: String = "com.example.app"): ByteArray {
        val pool = stringPool(listOf("manifest", "package", packageName, "versionName", "1.2", "versionCode"))
        val node = ByteBuffer.allocate(96).order(ByteOrder.LITTLE_ENDIAN)
        node.putShort(0x0102).putShort(16).putInt(96).putInt(1).putInt(-1)
        node.putInt(-1).putInt(0).putShort(20).putShort(20).putShort(3).putShort(0).putShort(0).putShort(0)
        fun attribute(name: Int, raw: Int, type: Int, value: Int) {
            node.putInt(-1).putInt(name).putInt(raw).putShort(8).put(0.toByte()).put(type.toByte()).putInt(value)
        }
        attribute(1, 2, 3, 2); attribute(3, 4, 3, 4); attribute(5, -1, 0x10, 42)
        val total = 8 + pool.size + node.capacity()
        return ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN).putShort(3).putShort(8).putInt(total).put(pool).put(node.array()).array()
    }
}

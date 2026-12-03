import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.*
import kotlin.test.*

class GoogleDriveStorageTest {
    private val sampleHash = "a".repeat(64)

    @Test
    fun `validates drive mirror urls and rejects traversal`() {
        assertTrue(isDriveMirrorUrl("https://hub.jtechforums.org/dl/$sampleHash"))
        assertTrue(isDriveMirrorUrl("/dl/$sampleHash"))
        assertFalse(isDriveMirrorUrl("http://hub.jtechforums.org/dl/$sampleHash"))
        assertFalse(isDriveMirrorUrl("https://hub.jtechforums.org/dl/not-a-sha"))
        assertFalse(isDriveMirrorUrl("https://hub.jtechforums.org/dl/$sampleHash?evil=1"))
    }

    @Test
    fun `sanitizes download filenames`() {
        assertEquals("v1.2.zip", sanitizeDownloadFileName("../../firmware/v1.2.zip"))
        assertEquals("download.bin", sanitizeDownloadFileName("..."))
        assertEquals("app_1.0.apk", sanitizeDownloadFileName("app:1.0.apk"))
    }

    @Test
    fun `download proxy enforces sha256 format and manifest allowlist`() = testApplication {
        val manifest = DownloadManifest(
            updated = "2026-12-03T00:00:00Z",
            entries = mapOf(sampleHash to DownloadEntry(sampleHash, "1abcDEFghiJKLmno", "test.apk", 1234L, "application/vnd.android.package-archive"))
        )
        application { module(Catalog(), manifest, null) }

        val bad = client.get("/dl/not-a-valid-hash")
        assertEquals(HttpStatusCode.BadRequest, bad.status)

        val missing = client.get("/dl/${"b".repeat(64)}")
        assertEquals(HttpStatusCode.NotFound, missing.status)

        val unconfigured = client.get("/dl/$sampleHash")
        assertEquals(HttpStatusCode.ServiceUnavailable, unconfigured.status)

        val manifestResponse = client.get("/dl-manifest.json")
        assertEquals(HttpStatusCode.OK, manifestResponse.status)
        assertTrue(manifestResponse.bodyAsText().contains("1abcDEFghiJKLmno"))
    }
}

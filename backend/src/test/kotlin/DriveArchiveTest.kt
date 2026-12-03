import kotlinx.serialization.json.*
import java.io.File
import java.net.URI
import java.security.MessageDigest
import kotlin.test.*

class DriveArchiveTest {
    private val root = "1LuJlDJ37bZuQDFDIwAXzOE7FHwJoLPul"
    private val data = ByteArray(37) { (it * 7).toByte() }
    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun folderId(path: String) = if (path.isEmpty()) root else "folder_${hash(path.toByteArray()).take(16)}"
    private fun file(id: String = "file_ABCDEFGHIJ", name: String = "firmware.zip", path: String = "f21_pro/firmware/$name", device: String = "f21-pro", bytes: Long = data.size.toLong()) = DriveArchiveFile(id, name, path, folderId(path.substringBeforeLast('/', "")), bytes, 1000, device, driveArchiveKind(path), "application/octet-stream", "https://drive.google.com/file/d/$id/view")
    private fun source(vararg files: DriveArchiveFile): DriveArchiveSource {
        val paths = linkedSetOf("")
        files.forEach { file ->
            var parent = file.path.substringBeforeLast('/', "")
            while (parent.isNotBlank()) { paths += parent; parent = parent.substringBeforeLast('/', "") }
        }
        return DriveArchiveSource(folders = paths.map { path -> DriveArchiveFolder(folderId(path), path, if (path.isBlank()) "" else folderId(path.substringBeforeLast('/', ""))) }, files = files.toList())
    }
    private fun mirror(file: DriveArchiveFile, time: String = "2026-12-03T16:00:00Z") = DriveArchiveMirror(file, hash(data), file.bytes, "https://github.com/QinFrance/KosherHub/releases/download/archive/${hash(data)}--firmware.zip", mirroredAt = time)
    private fun catalog(resources: List<Resource> = emptyList()) = Catalog(devices = listOf(Device("f21-pro", "Qin F21 Pro", "Qin", "bar", "", "", resources)))

    @Test fun `canonical inventory binds every file to the approved root path and exact device`() {
        val item = file(bytes = 4_294_967_296)
        validateDriveSource(source(item))
        val driveLabel = item.copy(name = "SP-FLASH-FORMAT/DOWNLOAD.zip", path = "f21_pro/firmware/SP-FLASH-FORMAT/DOWNLOAD.zip")
        validateDriveSource(source(item).copy(files = listOf(driveLabel)))
        assertFailsWith<IllegalArgumentException> { validateDriveSource(source(item).copy(sourceFolderId = "unreviewed_source")) }
        assertFailsWith<IllegalArgumentException> { validateDriveSource(source(item.copy(deviceId = "cat-s22-flip"))) }
        assertFailsWith<IllegalArgumentException> { validateDriveSource(source(item.copy(name = "../escape.zip"))) }
        assertFailsWith<IllegalArgumentException> { validateDriveSource(source(item.copy(sourceUrl = "https://evil.test/file"))) }
        assertFailsWith<IllegalArgumentException> { validateDriveSource(source(item.copy(kind = "tool"))) }
        assertEquals("guide", driveArchiveKind("f21_pro/firmware/instructions.txt"))
        assertEquals("tool", driveArchiveKind("f21_pro/drivers/Drivers.zip"))
        assertEquals("app", driveArchiveKind("f21_pro/firmware/DocumentsUI.apk"))
    }

    @Test fun `public folder parser decodes data without running scripts or losing unicode escapes`() {
        val item = file(name = "rom&patch.zip")
        val row = MutableList<JsonElement>(14) { JsonNull }
        row[0] = JsonPrimitive(item.id); row[2] = JsonPrimitive(item.name); row[10] = JsonPrimitive(item.modifiedAt); row[13] = JsonPrimitive(item.bytes)
        val payload = JsonArray(listOf(JsonArray(listOf(JsonArray(row))), JsonNull, JsonNull, JsonNull)).toString().replace("&", "\\u0026")
        val literal = payload.replace("\\", "\\\\").replace("'", "\\'").replace("\n", "\\n")
        val html = "<script>window['_DRIVE_ivd'] = '$literal';throw new Error('never executed');</script>"
        assertEquals(DrivePublicMetadata(item.id, item.name, item.bytes, item.modifiedAt), driveMetadataFromFolder(html, item))
        assertFailsWith<IllegalStateException> { driveMetadataFromFolder(html, item.copy(id = "missing_ABCDEFGHIJ")) }
        assertFailsWith<IllegalArgumentException> { driveFolderRows("<script>window['_DRIVE_ivd'] = '[[],\"next-page\",null,null]';</script>") }
    }

    @Test fun `download confirmation only accepts the actual public form for the approved file`() {
        val item = file()
        fun form(action: String = "https://drive.usercontent.google.com/download", id: String = item.id, extra: String = "") = "<form action='$action'><input name='id' value='$id'><input name='export' value='download'><input name='confirm' value='t'><input name='uuid' value='abcdef-1234'>$extra</form>"
        val uri = driveDownloadConfirmation(form(), item.id)
        assertEquals("drive.usercontent.google.com", uri.host)
        assertContains(uri.rawQuery, "confirm=t")
        assertFails { driveDownloadConfirmation(form(action = "https://evil.test/download"), item.id) }
        assertFails { driveDownloadConfirmation(form(id = "other_ABCDEFGHIJ"), item.id) }
        assertFails { driveDownloadConfirmation(form(extra = "<input name='token' value='secret'>"), item.id) }
        assertFails { driveDownloadConfirmation(form(extra = "<input name='id' value='duplicate'>"), item.id) }
        assertFails { driveDownloadConfirmation("<html>Quota exceeded</html>", item.id) }
    }

    @Test fun `workflow credentials never accompany Google metadata downloads or redirects`() {
        listOf("https://drive.google.com/drive/folders/$root", "https://drive.google.com/uc?export=download&id=file_ABCDEFGHIJ", "https://drive.usercontent.google.com/download?id=file_ABCDEFGHIJ&confirm=t", "https://github.com/QinFrance/KosherHub/releases/download/test/file.bin", "https://release-assets.githubusercontent.com/asset?signature=public").forEach { url ->
            assertTrue(driveHttpBuilder(URI(url), "secret").GET().build().headers().firstValue("Authorization").isEmpty)
            assertFailsWith<IllegalArgumentException> { driveHttpBuilder(URI(url), "secret", true) }
        }
        listOf("https://api.github.com/repos/QinFrance/KosherHub/releases", "https://uploads.github.com/repos/QinFrance/KosherHub/releases/1/assets?name=part").forEach { url ->
            assertEquals("Bearer secret", driveHttpBuilder(URI(url), "secret", true).build().headers().firstValue("Authorization").orElse(""))
        }
        listOf("https://api.github.com/repos/other/repo/releases", "https://api.github.com/repos/QinFrance/KosherHub-extra/releases", "https://api.github.com/repos/QinFrance/KosherHub/%2e%2e/Other", "https://api.github.com/repos/QinFrance/KosherHub/../Other", "https://api.github.com.evil.test/repos/QinFrance/KosherHub/releases", "https://user@api.github.com/repos/QinFrance/KosherHub/releases").forEach { url ->
            assertFailsWith<IllegalArgumentException> { driveHttpBuilder(URI(url), "secret", true) }
        }
    }

    @Test fun `byte streaming rejects HTML truncation and excess without executing payloads`() {
        val target = kotlin.io.path.createTempFile("drive-copy-test-").toFile()
        try {
            val checked = data.inputStream().use { copyDriveBytes(it, target, data.size.toLong()) }
            assertEquals(hash(data), checked.sha256); assertContentEquals(data, target.readBytes())
            assertFails { "<!DOCTYPE html><html>sign in</html>".byteInputStream().use { copyDriveBytes(it, target, 200) } }
            assertFails { data.inputStream().use { copyDriveBytes(it, target, data.size + 1L) } }
            assertFails { data.inputStream().use { copyDriveBytes(it, target, data.size - 1L) } }
        } finally { target.delete() }
    }

    private inner class FakeTransport(private val item: DriveArchiveFile) : DriveArchiveTransport {
        var changed = false
        var afterDownload: (() -> Unit)? = null
        var afterUpload: (() -> Unit)? = null
        val uploaded = mutableListOf<Pair<String, ByteArray>>()
        override fun metadata(file: DriveArchiveFile) = DrivePublicMetadata(file.id, file.name, file.bytes, if (changed) file.modifiedAt + 1 else file.modifiedAt)
        override fun download(file: DriveArchiveFile, destination: File): CheckedTransfer {
            destination.writeBytes(data); afterDownload?.invoke(); return CheckedTransfer(data.size.toLong(), hash(data))
        }
        override fun upload(file: DriveArchiveFile, assetName: String, data: File, checked: CheckedTransfer): String {
            val bytes = data.readBytes(); assertEquals(checked.bytes, bytes.size.toLong()); assertEquals(checked.sha256, hash(bytes))
            uploaded += assetName to bytes; afterUpload?.invoke()
            return "https://github.com/QinFrance/KosherHub/releases/download/verified/$assetName"
        }
    }

    @Test fun `multipart upload reconstructs the exact original in order with full and part hashes`() {
        val item = file(); val transport = FakeTransport(item)
        val result = mirrorDriveFile(item, transport, partBytes = 8)
        assertEquals(5, result.parts.size); assertEquals(hash(data), result.sha256); assertTrue(result.mirrorUrl.isBlank())
        assertEquals(item.bytes, result.parts.sumOf { it.bytes })
        val reconstructed = transport.uploaded.flatMap { it.second.toList() }.toByteArray()
        assertContentEquals(data, reconstructed)
        result.parts.zip(transport.uploaded).forEach { (part, uploaded) -> assertEquals(part.name, uploaded.first); assertEquals(hash(uploaded.second), part.sha256); assertTrue(part.bytes <= 8) }
        val public = applyDriveArchive(catalog(), source(item), listOf(result)).devices.single().resources.single()
        assertEquals(result.parts, public.downloadParts); assertEquals(item.bytes, public.bytes); assertContains(public.notes, item.name)
    }

    @Test fun `source edits before and during transfer prevent a new published record`() {
        val item = file()
        val before = FakeTransport(item).apply { changed = true }
        assertFails { mirrorDriveFile(item, before) }; assertTrue(before.uploaded.isEmpty())
        val download = FakeTransport(item).apply { afterDownload = { changed = true } }
        assertFails { mirrorDriveFile(item, download) }; assertTrue(download.uploaded.isEmpty())
        val during = FakeTransport(item).apply { afterUpload = { changed = true } }
        assertFails { mirrorDriveFile(item, during) }
    }

    @Test fun `source listings are immediate and only an exact current verified backup is labeled hosted`() {
        val item = file(); val old = mirror(item)
        val baseline = catalog(listOf(Resource("Existing guide", "https://example.com/guide", "guide")))
        val original = applyDriveArchive(baseline, source(item), emptyList())
        assertEquals(2, original.devices.single().resources.size)
        val linked = original.devices.single().resources.last()
        assertEquals(item.sourceUrl, linked.url); assertTrue(linked.mirrorUrl.isEmpty())
        assertTrue(linked.sha256.isEmpty()); assertTrue(linked.downloadParts.isEmpty())
        assertEquals(item.bytes, linked.bytes)
        val hosted = applyDriveArchive(baseline, source(item), listOf(old)).devices.single().resources.last()
        assertEquals(old.mirrorUrl, hosted.mirrorUrl); assertEquals(old.sha256, hosted.sha256)
        val changed = item.copy(bytes = item.bytes + 1, modifiedAt = 2000)
        val next = applyDriveArchive(baseline, source(changed), listOf(old)).devices.single().resources.last()
        assertEquals(changed.bytes, next.bytes); assertEquals(changed.sourceUrl, next.url)
        assertTrue(next.mirrorUrl.isEmpty()); assertTrue(next.sha256.isEmpty())
        val invalid = old.copy(mirrorUrl = "https://evil.test/file")
        assertEquals(original, applyDriveArchive(baseline, source(item), listOf(invalid)))
        assertEquals(baseline, applyDriveArchive(baseline, source(), listOf(old)))
        val transport = FakeTransport(item)
        val copied = mirrorDriveFile(item, transport, existing = listOf(old))
        assertEquals(old.mirrorUrl, copied.mirrorUrl); assertTrue(transport.uploaded.isEmpty())
    }

    @Test fun `shared tools and additional phones use original sources without a backup request`() {
        val shared = file(name = "replace-webview.zip", path = "replace-webview.zip", device = "")
        val qin = file(id = "file_QINONE123", path = "qin_1s/firmware/firmware.zip", device = "qin-1s")
        val vortex = file(id = "file_VORTEX123", path = "vortex_v3/firmware/firmware.zip", device = "vortex-v3")
        val source = source(shared, qin, vortex)
        val external = applyDriveArchive(Catalog(), source, emptyList())
        assertEquals(setOf("qin-1s", "vortex-v3"), external.devices.map { it.id }.toSet())
        assertTrue(external.devices.flatMap { it.resources }.all { it.mirrorUrl.isEmpty() && it.sha256.isEmpty() })
        assertTrue(external.entries.single().downloadUrl.startsWith("https://drive.google.com/uc?"))
        assertEquals(shared.sourceUrl, external.entries.single().url)
        val result = applyDriveArchive(Catalog(), source, listOf(mirror(shared), mirror(qin), mirror(vortex)))
        assertEquals(setOf("qin-1s", "vortex-v3"), result.devices.map { it.id }.toSet())
        assertTrue(result.devices.all { it.form == "unknown" })
        assertEquals("tools", result.entries.single().section); assertEquals(shared.sourceUrl, result.entries.single().url)
        assertTrue(result.entries.single().downloadUrl.startsWith("https://github.com/QinFrance/KosherHub/releases/download/"))
    }
}

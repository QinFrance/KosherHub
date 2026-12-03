import java.nio.file.Files
import kotlin.test.*

class ProjectSourcesTest {
    private val commit = "a".repeat(40)
    private val source = "https://github.com/flipphoneguy/totp_app/blob/$commit/README.md"
    private fun project(id: String = "authenticator", deviceIds: List<String> = emptyList()) = ProjectSource(
        id, "Authenticator", "Offline TOTP with keypad navigation.", "tools", "Requires Android 6.0 or newer. Upstream source and license remain separate from JHub code.",
        source, commit, "GPL-3.0", "https://github.com/flipphoneguy/totp_app/blob/$commit/LICENSE", deviceIds
    )
    private fun phone(id: String = "f21-pro") = Device(id, "Qin F21 Pro", "Qin", "bar", "Existing phone", "https://dietdroid.com/f21-pro/")

    @Test fun canonicalProjectsSurviveRebuildsWithoutChangingAppsOrExistingResources() {
        val directory = Files.createTempDirectory("jhub-project-sources-").toFile()
        val file = directory.resolve("projects.json")
        val apps = (1..154).map { AppRecord("app-$it", "App $it", "", "Tools", "", "") }
        val original = phone().copy(resources = listOf(Resource("ROM", "https://example.test/rom", "firmware")))
        val catalog = Catalog(devices = listOf(original), apps = apps, entries = listOf(ContentEntry("other-guide", "Saved guide", "guides")))
        val index = ProjectSourceIndex(projects = listOf(project(deviceIds = listOf(original.id))))
        try {
            file.writeText(catalogJson.encodeToString(ProjectSourceIndex.serializer(), index))
            val first = mergeProjectSources(catalog, file.path)
            val rebuilt = mergeProjectSources(first, file.path)
            assertEquals(first, rebuilt)
            assertEquals(apps, rebuilt.apps)
            assertEquals(original, rebuilt.devices.single())
            assertEquals(listOf("other-guide", "project-authenticator"), rebuilt.entries.map { it.id })
            val entry = rebuilt.entries.last()
            assertEquals(original.id, entry.deviceId)
            assertEquals(listOf(original.id), entry.deviceIds)
            assertEquals("GPL-3.0", entry.license)
            assertTrue(entry.downloadUrl.isEmpty())
            assertEquals(0L, entry.bytes)
            file.writeText(catalogJson.encodeToString(ProjectSourceIndex.serializer(), ProjectSourceIndex()))
            assertEquals(listOf("other-guide"), mergeProjectSources(rebuilt, file.path).entries.map { it.id })
        } finally { directory.deleteRecursively() }
    }

    @Test fun newSourceVerifiedPhonesAreAddedWithoutReplacingExistingPhoneMetadata() {
        val newId = "sonim-xp5s"
        val newPhone = ProjectDevice(newId, "Sonim XP5s / XP5800", "Sonim", "bar", "Source-specific root documentation.",
            "https://github.com/flipphoneguy/root_sonim_xp5s/blob/$commit/README.md")
        val existing = phone()
        val collision = ProjectDevice(existing.id, "Do not overwrite", "Other", "flip", "Project metadata must preserve the original phone.", source)
        val index = ProjectSourceIndex(devices = listOf(newPhone, collision), projects = listOf(project(deviceIds = listOf(existing.id, newId))))
        val result = applyProjectSources(Catalog(devices = listOf(existing)), index)
        assertEquals(2, result.devices.size)
        assertEquals(existing, result.devices.first())
        assertEquals(newId, result.devices.last().id)
        assertTrue(result.devices.last().resources.isEmpty())
        assertEquals(listOf(existing.id, newId), result.entries.single().deviceIds)
    }

    @Test fun unknownPhoneIdsAndUnsafeProjectRoutesCannotEnterTheCatalog() {
        val catalog = Catalog(devices = listOf(phone()))
        for (id in listOf("../outside", "bad/id", "bad#id", "MixedCase", "", "a".repeat(65))) {
            assertFailsWith<IllegalArgumentException>(id) { applyProjectSources(catalog, ProjectSourceIndex(projects = listOf(project(id)))) }
        }
        assertFailsWith<IllegalArgumentException> { applyProjectSources(catalog, ProjectSourceIndex(projects = listOf(project(deviceIds = listOf("f21-pro-plus-unisoc-t310"))))) }
        assertFailsWith<IllegalArgumentException> { applyProjectSources(catalog, ProjectSourceIndex(projects = listOf(project(deviceIds = listOf("f21-pro", "f21-pro"))))) }
        for (section in listOf("roms", "apps", "reviews", " Guides ")) {
            assertFailsWith<IllegalArgumentException>(section) { applyProjectSources(catalog, ProjectSourceIndex(projects = listOf(project().copy(section = section)))) }
        }
        assertFailsWith<IllegalArgumentException> { applyProjectSources(catalog, ProjectSourceIndex(projects = listOf(project(), project()))) }
    }

    @Test fun sourceAndLicenseCitationsRequireTheExactReviewedRepositoryAndCommit() {
        val invalid = listOf(
            "https://github.com.evil.test/flipphoneguy/totp_app/blob/$commit/README.md",
            "https://secret@github.com/flipphoneguy/totp_app/blob/$commit/README.md",
            "https://github.com/unknown/project/blob/$commit/README.md",
            "https://github.com/flipphoneguy/totp_app/blob/main/README.md",
            "https://github.com/flipphoneguy/totp_app/blob/${"b".repeat(40)}/README.md",
            "https://github.com/flipphoneguy/totp_app/blob/$commit/../LICENSE",
            "https://github.com/flipphoneguy/totp_app/blob/$commit/%2e%2e/LICENSE",
            "$source?token=private", "$source#instructions"
        )
        invalid.forEach { url ->
            assertFailsWith<IllegalArgumentException>(url) { applyProjectSources(Catalog(), ProjectSourceIndex(projects = listOf(project().copy(sourceUrl = url)))) }
        }
        assertFailsWith<IllegalArgumentException> {
            applyProjectSources(Catalog(), ProjectSourceIndex(projects = listOf(project().copy(licenseUrl = "https://github.com/flipphoneguy/DeviceOwnerProject/blob/$commit/LICENSE"))))
        }
    }

    @Test fun missingCanonicalFilePreservesCatalogAndOversizedMetadataIsRejected() {
        val directory = Files.createTempDirectory("jhub-project-limits-").toFile()
        val file = directory.resolve("projects.json")
        val catalog = Catalog(entries = listOf(ContentEntry("existing", "Existing", "guides")))
        try {
            assertSame(catalog, mergeProjectSources(catalog, file.path))
            file.writeBytes(ByteArray(2_000_001))
            assertFailsWith<IllegalArgumentException> { mergeProjectSources(catalog, file.path) }
        } finally { directory.deleteRecursively() }
    }
}

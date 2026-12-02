import java.io.File
import java.nio.file.Files
import kotlin.test.*

class PhoneAssetsTest {
    private fun fixtureChunks(): List<String> {
        val root = listOf(File("."), File("..")).first { File(it, "resources/phones/hero/part-1.b64").isFile }
        return (1..3).map { File(root, "resources/phones/hero/part-$it.b64").readText() }
    }

    @Test fun originalPngIsReconstructedInAnIsolatedRootAndValidOutputIsReused() {
        val root = Files.createTempDirectory("kosherhub-phone-hero-test-").toFile()
        try {
            fixtureChunks().forEachIndexed { index, part ->
                File(root, "resources/phones/hero/part-${index + 1}.b64").apply { parentFile.mkdirs(); writeText(part) }
            }
            preparePhoneHero(root)
            val output = File(root, PHONE_HERO_PATH)
            assertEquals(PHONE_HERO_BYTES.toLong(), output.length())
            assertEquals(PHONE_HERO_SHA256, sha256(output.readBytes()))
            File(root, "resources").deleteRecursively()
            preparePhoneHero(root) // A matching original needs no chunk files or network access.
            assertEquals(PHONE_HERO_SHA256, sha256(output.readBytes()))
        } finally { root.deleteRecursively() }
    }

    @Test fun corruptOrOversizedChunksAreRejectedWithoutReplacingAnExistingFile() {
        val chunks = fixtureChunks().toMutableList()
        chunks[1] = (if (chunks[1].first() == 'A') "B" else "A") + chunks[1].drop(1)
        assertFailsWith<IllegalArgumentException> { decodePhoneHeroChunks(chunks) }
        assertFailsWith<IllegalArgumentException> { decodePhoneHeroChunks(listOf("A".repeat(2_200_001), "", "")) }
        val root = Files.createTempDirectory("kosherhub-phone-hero-corrupt-").toFile()
        try {
            val output = File(root, PHONE_HERO_PATH).apply { parentFile.mkdirs(); writeText("existing output") }
            chunks.forEachIndexed { index, part -> File(root, "resources/phones/hero/part-${index + 1}.b64").apply { parentFile.mkdirs(); writeText(part) } }
            assertFailsWith<IllegalArgumentException> { preparePhoneHero(root) }
            assertEquals("existing output", output.readText())
        } finally { root.deleteRecursively() }
    }
}

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Base64

internal const val PHONE_HERO_BYTES = 1_590_007
internal const val PHONE_HERO_SHA256 = "da96189033b020194ff4f83452557a102b25b01decb5e74e57d9eb10c8487fd4"
internal const val PHONE_HERO_PATH = "frontend/src/commonMain/composeResources/drawable/phone_qin_hero.png"
private const val MAX_PHONE_HERO_BASE64 = 2_200_000

internal fun decodePhoneHeroChunks(parts: List<String>): ByteArray {
    require(parts.size == 3 && parts.sumOf { it.length.toLong() } <= MAX_PHONE_HERO_BASE64) { "Phone hero requires three bounded Base64 chunks" }
    val encoded = parts.joinToString("").filterNot { it == '\n' || it == '\r' || it == ' ' || it == '\t' }
    val bytes = Base64.getDecoder().decode(encoded)
    require(bytes.size == PHONE_HERO_BYTES && sha256(bytes) == PHONE_HERO_SHA256) { "Phone hero does not match the original PNG" }
    return bytes
}

/** Reassembles the original PNG byte for byte; this performs no image transformation. */
fun preparePhoneHero(projectRoot: File = File(".")) {
    val root = projectRoot.canonicalFile
    val output = File(root, PHONE_HERO_PATH).canonicalFile
    require(output.toPath().startsWith(root.toPath())) { "Phone hero output escapes the project" }
    if (output.isFile && output.length() == PHONE_HERO_BYTES.toLong() && sha256(output.readBytes()) == PHONE_HERO_SHA256) {
        println("Verified existing original phone hero.")
        return
    }
    val parts = (1..3).map { index ->
        val file = File(root, "resources/phones/hero/part-$index.b64")
        require(file.isFile && file.length() <= 730_000) { "Missing or oversized phone hero chunk $index" }
        file.readText(Charsets.US_ASCII)
    }
    val bytes = decodePhoneHeroChunks(parts)
    output.parentFile.mkdirs()
    val temporary = Files.createTempFile(output.parentFile.toPath(), ".phone-hero-", ".png")
    try {
        Files.write(temporary, bytes)
        Files.move(temporary, output.toPath(), StandardCopyOption.REPLACE_EXISTING)
    } finally { Files.deleteIfExists(temporary) }
    println("Reconstructed and verified original phone hero (${bytes.size} bytes).")
}

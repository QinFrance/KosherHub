import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import org.jsoup.Jsoup
import java.io.File
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile

private const val COMMUNITY_REPOSITORY = "QinFrance/KosherHub"
private const val COMMUNITY_TOPIC = "https://jtechforums.org/t/990"
internal const val COMMUNITY_MAX_BYTES = 512L * 1024 * 1024
private val communityId = Regex("[a-z0-9][a-z0-9-]{0,119}")
private val communityHash = Regex("[a-f0-9]{64}")
private val communityClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).followRedirects(HttpClient.Redirect.NEVER).build()
private fun JsonObject.communityText(key: String): String = get(key)?.jsonPrimitive?.contentOrNull.orEmpty()
private fun JsonObject.communityNumber(key: String): Int = get(key)?.jsonPrimitive?.intOrNull ?: 0
private fun JsonObject.communityArray(key: String): JsonArray = get(key) as? JsonArray ?: JsonArray(emptyList())

@Serializable data class CommunityAppCandidate(
    val id: String, val name: String, val fileName: String, val sourceUrl: String,
    val postNumber: Int = 0, val postUrl: String = "", val versionHint: String = "",
    val packageHints: List<String> = emptyList(), val compatibility: List<String> = emptyList(),
    val installationInstructions: String = "", val iabStatement: String = "", val credits: List<String> = emptyList(),
    val iconCandidates: List<String> = emptyList(), val rightsStatus: String = "Original third-party licensing unverified",
    val username: String = "", val author: String = "", val category: String = "Community",
    val optOut: Boolean = false, val expectedSha256: String = "", val expectedBytes: Long = 0,
    val autoMirrorAllowed: Boolean = false, val mirrorBlockReasons: List<String> = emptyList(),
    val reviewFlags: List<String> = emptyList(), val pendingExternal: Boolean = false,
    val pendingReason: String = "", val superseded: Boolean = false
)
@Serializable data class CommunityApkIdentity(val packageName: String, val versionName: String = "", val versionCode: String = "", val entryName: String = "")
@Serializable data class CommunityMirror(
    val id: String, val name: String, val sourceUrl: String, val sourcePostUrl: String, val postNumber: Int,
    val sourceFileName: String, val sha256: String, val bytes: Long, val downloadKind: String,
    val mirrorUrl: String, val noticeUrl: String, val releaseTag: String, val targetAssetId: Long,
    val packages: List<CommunityApkIdentity>, val mirroredAt: String, val attribution: String = "",
    val rightsStatus: String = "Original third-party licensing unverified", val driveFileId: String = ""
)
@Serializable data class CommunityMirrorIndex(
    val updated: String = "", val repository: String = COMMUNITY_REPOSITORY,
    val mirrors: List<CommunityMirror> = emptyList(), val status: String = "incomplete",
    val failures: List<String> = emptyList(), val coverage: JsonObject = JsonObject(emptyMap()),
    val pendingCount: Int = 0, val unavailableCount: Int = 0, val sourceAccessStatus: String = "not-checked",
    val reviewPendingCount: Int = 0
)
internal data class CommunityTransfer(val bytes: Long, val sha256: String)
private class CommunityOriginUnavailable(val status: Int) : IllegalStateException("Public upload origin returned HTTP $status")
private class CommunityFileUnavailable(val status: Int) : IllegalStateException("Public upload returned HTTP $status")

internal fun communitySourceAccessStatus(observed: String, verifiedMirrorCount: Int, failureCount: Int): String =
    if (observed == "not-checked" && verifiedMirrorCount == 0 && failureCount > 0) "unavailable" else observed

/** Public upload requests never carry the workflow token. No unobserved CDN is accepted. */
internal fun checkedCommunityUploadUrl(url: String): URI {
    val uri = URI(url)
    require(uri.scheme == "https" && uri.host == "jtechforums.org" && uri.port == -1 && uri.userInfo == null && uri.fragment == null)
    require(uri.rawQuery == null && uri.path.startsWith("/uploads/") && uri.path.lowercase().let { it.endsWith(".apk") || it.endsWith(".zip") }) { "Not an approved forum upload" }
    require(uri.path.split('/').none { it == "." || it == ".." } && !uri.path.contains('\\') && uri.path.none { it.isISOControl() })
    return uri
}

internal fun copyCommunityUpload(input: InputStream, destination: File, expectedBytes: Long = 0, expectedSha256: String = ""): CommunityTransfer {
    require(expectedBytes in 0..COMMUNITY_MAX_BYTES)
    require(expectedSha256.isEmpty() || communityHash.matches(expectedSha256))
    val digest = MessageDigest.getInstance("SHA-256")
    var count = 0L
    destination.outputStream().buffered().use { output ->
        val buffer = ByteArray(128 * 1024)
        while (true) {
            val size = input.read(buffer)
            if (size < 0) break
            count += size
            require(count <= COMMUNITY_MAX_BYTES && (expectedBytes == 0L || count <= expectedBytes)) { "Upload exceeds its declared or maximum size" }
            digest.update(buffer, 0, size)
            output.write(buffer, 0, size)
        }
    }
    require(count > 0 && (expectedBytes == 0L || count == expectedBytes)) { "Upload size mismatch" }
    val hash = digest.digest().joinToString("") { "%02x".format(it) }
    require(expectedSha256.isEmpty() || expectedSha256 == hash) { "Upload SHA-256 mismatch" }
    return CommunityTransfer(count, hash)
}

internal fun communityOptOut(text: String): Boolean = Regex(
    "(?i)\\b(?:(?:do not|don't|please don't|not allowed to)\\s+(?:re[- ]?upload|redistribute|mirror)|no redistribution|" +
        "(?:do not|don't|please don't)\\s+(?:add|include|put|post|publish)\\b[^\\n]{0,100}\\b(?:website|site|catalog|app page)|" +
        "I\\s+(?:do not|don't)\\s+want\\s+(?:it|this app|my app)\\s+(?:(?:to be )?(?:added|included|published|mirrored)|on [^\\n]{0,40}(?:website|site|catalog)))\\b"
).containsMatchIn(text.replace("’", "'"))

internal fun communityPlainText(cooked: String): String {
    val body = Jsoup.parseBodyFragment(cooked).body()
    body.select("script,style,aside.quote,.onebox").remove()
    return body.wholeText().lines().map { it.trim() }.joinToString("\n").replace(Regex("\n{3,}"), "\n\n").trim().take(40_000)
}

private fun communityPostUrl(number: Int): String = if (number > 0) "$COMMUNITY_TOPIC/$number" else COMMUNITY_TOPIC
private fun candidateExcluded(candidate: CommunityAppCandidate): Boolean = candidate.optOut || communityOptOut(candidate.installationInstructions)
internal fun publicCommunityReferenceUrl(url: String): Boolean = runCatching {
    val uri = URI(url)
    val host = uri.host?.lowercase()?.trimEnd('.').orEmpty()
    uri.scheme == "https" && uri.userInfo == null && uri.port in setOf(-1, 443) && host.contains('.') && !host.contains(':') &&
        !Regex("[0-9.]+").matches(host) && host != "localhost" &&
        listOf(".localhost", ".local", ".internal", ".home", ".test", ".invalid").none { host.endsWith(it) }
}.getOrDefault(false)

internal fun communityMirrorAllowed(candidate: CommunityAppCandidate): Boolean {
    val flags = (candidate.reviewFlags + candidate.name + candidate.pendingReason + candidate.rightsStatus).joinToString(" ").lowercase()
    val restricted = Regex("unlocked|premium features|happymod|paid source|royalty|requires-rights-review|access.restrict|payment required|login required").containsMatchIn(flags)
    return candidate.autoMirrorAllowed && !candidate.pendingExternal && !candidate.superseded && !candidateExcluded(candidate) &&
        candidate.mirrorBlockReasons.isEmpty() && !restricted && runCatching { checkedCommunityUploadUrl(candidate.sourceUrl) }.isSuccess
}
private fun communityOptOutPostNumbers(manifest: JsonObject): Set<Int> = manifest.communityArray("posts").map { it.jsonObject }.filter {
    it["optOut"]?.jsonPrimitive?.booleanOrNull == true || communityOptOut(it.communityText("bodyText").ifBlank { it.communityText("plainText") })
}.map { it.communityNumber("postNumber").takeIf { number -> number > 0 } ?: it.communityNumber("post_number") }.filter { it > 0 }.toSet()

private fun readCommunityManifest(path: String = "data/community-apps.json"): JsonObject {
    val file = File(path)
    return if (file.exists()) catalogJson.parseToJsonElement(file.readText()).jsonObject else buildJsonObject {
        put("source", "jtech-uploaded-apps"); put("topicId", 990); put("topicUrl", COMMUNITY_TOPIC)
        put("coverage", buildJsonObject { put("complete", false); put("accessBlockers", JsonArray(emptyList())) })
        put("applications", JsonArray(emptyList())); put("posts", JsonArray(emptyList()))
    }
}
private fun communityCandidates(manifest: JsonObject): List<CommunityAppCandidate> = manifest.communityArray("applications").mapNotNull { value ->
    try {
        catalogJson.decodeFromJsonElement<CommunityAppCandidate>(value).also {
            require(communityId.matches(it.id) && it.name.isNotBlank() && it.name.length <= 300)
            require(it.postNumber >= 0)
            if (it.postUrl.isNotEmpty()) {
                val post = URI(it.postUrl)
                require(post.scheme == "https" && post.host == "jtechforums.org" && post.userInfo == null && post.port == -1 && post.query == null && post.fragment == null &&
                    Regex("/t/(?:[A-Za-z0-9-]+/)?990(?:/[0-9]+)?").matches(post.path))
            }
        }
    } catch (error: Exception) { System.err.println("Excluded invalid community app metadata: ${error.message}"); null }
}
private fun writeCommunityJson(file: File, value: JsonElement) {
    file.parentFile?.mkdirs()
    val temporary = File(file.parentFile, file.name + ".tmp")
    temporary.writeText(catalogJson.encodeToString(JsonElement.serializer(), value) + "\n")
    Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
}

internal fun communityManifestWithFailure(previous: JsonObject, messages: List<String>): JsonObject {
    val oldCoverage = previous["coverage"] as? JsonObject ?: JsonObject(emptyMap())
    val coverage = JsonObject(oldCoverage + mapOf("complete" to (oldCoverage["complete"] ?: JsonPrimitive(false)),
        "refreshStatus" to JsonPrimitive("unavailable"), "lastRefreshAttempt" to JsonPrimitive(Instant.now().toString()),
        "verifiedAt" to JsonPrimitive(oldCoverage.communityText("verifiedAt").ifBlank { previous.communityText("updated") }),
        "accessBlockers" to JsonArray((oldCoverage.communityArray("accessBlockers") + messages.map(::JsonPrimitive)).distinct())))
    return JsonObject(previous + ("coverage" to coverage))
}

private fun communitySourceJson(url: String): JsonObject {
    val uri = URI(url)
    require(uri.scheme == "https" && uri.host == "jtechforums.org" && uri.userInfo == null && uri.port == -1)
    require(uri.path in setOf("/t/990.json", "/t/990/posts.json"))
    val request = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(60)).header("Accept", "application/json").header("User-Agent", "KosherHub-catalog/1.0").GET().build()
    val response = communityClient.send(request, HttpResponse.BodyHandlers.ofInputStream())
    return response.body().use { input ->
        require(response.statusCode() == 200) { "Public forum metadata returned HTTP ${response.statusCode()}" }
        val bytes = input.readNBytes(8_000_001)
        require(bytes.size <= 8_000_000)
        catalogJson.parseToJsonElement(bytes.decodeToString()).jsonObject
    }
}

/** A blocked/partial source keeps the checked-in inventory and records its actual coverage. */
fun syncCommunityApps() {
    val file = File("data/community-apps.json")
    val previous = readCommunityManifest()
    val blockers = mutableListOf<String>()
    var streamIds = previous["coverage"]?.jsonObject?.communityArray("streamIds")?.map { it.jsonPrimitive.int }.orEmpty()
    var expected = previous["coverage"]?.jsonObject?.communityNumber("expectedPostCount") ?: 0
    val previousCoverage = previous["coverage"]?.jsonObject ?: JsonObject(emptyMap())
    fun postNumber(post: JsonObject) = post.communityNumber("post_number").takeIf { it > 0 } ?: post.communityNumber("postNumber")
    val posts = previous.communityArray("posts").map { it.jsonObject }.associateBy { postNumber(it) }.toMutableMap()
    val originalCandidates = previous.communityArray("applications").map { it.jsonObject }.associateBy { it.communityText("id") }
    val candidates = communityCandidates(previous).associateBy { it.id }.toMutableMap()
    val loadedPosts = mutableListOf<JsonObject>()
    try {
        val topic = communitySourceJson("$COMMUNITY_TOPIC.json")
        expected = topic.communityNumber("posts_count")
        val stream = topic["post_stream"]!!.jsonObject
        streamIds = stream.communityArray("stream").map { it.jsonPrimitive.int }
        loadedPosts += stream.communityArray("posts").map { it.jsonObject }
        val initial = loadedPosts.map { it.communityNumber("id") }.toSet()
        for (batch in streamIds.filterNot { it in initial }.chunked(20)) {
            try {
                val query = batch.joinToString("&") { "post_ids%5B%5D=$it" }
                loadedPosts += communitySourceJson("$COMMUNITY_TOPIC/posts.json?$query")["post_stream"]!!.jsonObject.communityArray("posts").map { it.jsonObject }
            } catch (error: Exception) { blockers += "A public post batch could not be loaded: ${error.message}" }
        }
    } catch (error: Exception) { blockers += "Public topic unavailable; retained checked-in inventory: ${error.message}" }
    if (loadedPosts.isEmpty() && blockers.isNotEmpty()) {
        writeCommunityJson(file, communityManifestWithFailure(previous, blockers))
        println("Community source unavailable; retained the last verified inventory/coverage and recorded a separate refresh failure.")
        return
    }
    for (post in loadedPosts) {
        val number = post.communityNumber("post_number")
        val cooked = post.communityText("cooked")
        val instructions = communityPlainText(cooked)
        val excluded = communityOptOut(instructions)
        val saved = buildJsonObject {
            put("id", post.communityNumber("id")); put("post_number", number); put("username", post.communityText("username"))
            put("cooked", cooked); put("postUrl", communityPostUrl(number)); put("plainText", instructions); put("optOut", excluded)
        }
        posts[number] = saved
        if (excluded) candidates.entries.toList().filter { it.value.postNumber == number }.forEach { candidates[it.key] = it.value.copy(optOut = true) }
        val document = Jsoup.parseBodyFragment(cooked)
        document.select("aside.quote,.onebox").remove()
        for (link in document.select("a[href]")) {
            val url = try { URI("https://jtechforums.org").resolve(link.attr("href")).toString().also { checkedCommunityUploadUrl(it) } } catch (_: Exception) { continue }
            val filename = URI(url).path.substringAfterLast('/')
            val label = link.text().trim().replace(Regex("\\s*\\([0-9.]+\\s*[KMGT]?B\\)\\s*$", RegexOption.IGNORE_CASE), "")
            val old = candidates.values.firstOrNull { it.sourceUrl == url && it.postNumber == number } ?: candidates.values.firstOrNull { it.sourceUrl == url }
            val name = label.ifBlank { filename }.replace(Regex("\\.(apk|zip)$", RegexOption.IGNORE_CASE), "").replace('_', ' ').take(300)
            val id = old?.id ?: ("jtech-990-" + sha256(url.toByteArray()).take(20))
            candidates[id] = (old ?: CommunityAppCandidate(id, name, label.ifBlank { filename }, url)).copy(
                postNumber = number, postUrl = communityPostUrl(number), username = post.communityText("username"),
                installationInstructions = instructions, optOut = excluded
            )
        }
    }
    val priorLoaded = previous["coverage"]?.jsonObject?.communityArray("loadedPostIds")?.map { it.jsonPrimitive.int }.orEmpty()
    val loadedIds = (priorLoaded + posts.values.map { it.communityNumber("id") }.filter { it > 0 }).distinct().sorted()
    val missingIds = streamIds.filterNot { it in loadedIds }
    val coverage = JsonObject(previousCoverage + buildJsonObject {
        put("complete", blockers.isEmpty() && streamIds.isNotEmpty() && missingIds.isEmpty() && (expected == 0 || loadedIds.size >= expected))
        put("expectedPostCount", expected); put("streamIds", JsonArray(streamIds.map(::JsonPrimitive)))
        put("loadedPostIds", JsonArray(loadedIds.map(::JsonPrimitive))); put("missingPostIds", JsonArray(missingIds.map(::JsonPrimitive)))
        put("accessBlockers", JsonArray(blockers.map(::JsonPrimitive)))
        put("loadedPostNumbers", JsonArray(posts.keys.sorted().map(::JsonPrimitive)))
        put("refreshStatus", if (blockers.isEmpty()) "available" else "partial"); put("lastRefreshAttempt", Instant.now().toString())
        if (blockers.isEmpty() && missingIds.isEmpty()) put("verifiedAt", Instant.now().toString())
    })
    val updated = JsonObject(previous + mapOf("updated" to JsonPrimitive(Instant.now().toString()), "coverage" to coverage,
        "posts" to JsonArray(posts.values.sortedBy(::postNumber)),
        "applications" to JsonArray(candidates.values.sortedWith(compareBy({ it.postNumber }, { it.id })).map {
            JsonObject(originalCandidates[it.id].orEmpty() + catalogJson.encodeToJsonElement(it).jsonObject)
        })))
    writeCommunityJson(file, updated)
    println("Community inventory: ${candidates.size} known uploads; ${loadedIds.size}/$expected posts loaded; ${blockers.size} source access issues.")
}

private fun communitySafeZipEntry(name: String): Boolean = name.isNotBlank() && !name.startsWith('/') && !name.startsWith('\\') &&
    !Regex("^[A-Za-z]:").containsMatchIn(name) && name.none { it.isISOControl() } && name.split('/', '\\').none { it == ".." }

/** Reads only AndroidManifest.xml. APK contents are never installed, executed, or extracted to source-named paths. */
internal fun inspectCommunityApk(file: File, entryName: String = ""): CommunityApkIdentity {
    require(file.length() in 1..COMMUNITY_MAX_BYTES)
    require(file.inputStream().use { it.readNBytes(4) }.contentEquals(byteArrayOf(80, 75, 3, 4))) { "Not an APK ZIP container" }
    return ZipFile(file).use { zip ->
        val entries = zip.entries().asSequence().take(50_001).toList()
        require(entries.size <= 50_000 && entries.all { communitySafeZipEntry(it.name) }) { "Unsafe APK ZIP paths or entry count" }
        val manifest = entries.filter { it.name == "AndroidManifest.xml" }
        require(manifest.size == 1 && manifest.single().size in 1..2_000_000) { "APK must contain one bounded AndroidManifest.xml" }
        val bytes = zip.getInputStream(manifest.single()).use { it.readNBytes(2_000_001) }
        require(bytes.size <= 2_000_000)
        parseCommunityManifest(bytes).copy(entryName = entryName)
    }
}

/** Android binary XML layout: AOSP androidfw/ResourceTypes.h. All chunk/string/attribute offsets are bounded. */
internal fun parseCommunityManifest(bytes: ByteArray): CommunityApkIdentity {
    require(bytes.size in 8..2_000_000)
    val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    fun u16(at: Int): Int { require(at >= 0 && at + 2 <= bytes.size); return buffer.getShort(at).toInt() and 0xffff }
    fun i32(at: Int): Int { require(at >= 0 && at + 4 <= bytes.size); return buffer.getInt(at) }
    require(u16(0) == 0x0003 && i32(4) == bytes.size) { "APK manifest is not compiled Android XML" }
    var strings = emptyList<String>()
    var decodedCharacters = 0L
    var offset = u16(2)
    require(offset >= 8)
    while (offset < bytes.size) {
        val type = u16(offset); val header = u16(offset + 2); val size = i32(offset + 4)
        require(header >= 8 && size >= header && offset.toLong() + size <= bytes.size)
        val end = offset + size
        if (type == 0x0001) {
            require(header >= 28)
            val count = i32(offset + 8); val flags = i32(offset + 16); val dataStart = i32(offset + 20)
            require(count in 1..100_000 && dataStart >= header && header.toLong() + count * 4L <= dataStart && dataStart <= size)
            val decodedOffsets = mutableMapOf<Int, String>()
            strings = (0 until count).map { index ->
                val start = offset + dataStart + i32(offset + header + index * 4)
                require(start >= offset + dataStart && start < end)
                decodedOffsets.getOrPut(start) {
                var cursor = start
                fun length8(): Int { require(cursor < end); val first = bytes[cursor++].toInt() and 255; return if (first and 128 == 0) first else { require(cursor < end); ((first and 127) shl 8) or (bytes[cursor++].toInt() and 255) } }
                val decoded = if (flags and 0x100 != 0) {
                    length8(); val length = length8(); require(length <= 100_000 && cursor.toLong() + length + 1 <= end)
                    require(bytes[cursor + length] == 0.toByte()); String(bytes, cursor, length, StandardCharsets.UTF_8)
                } else {
                    var length = u16(cursor); cursor += 2
                    if (length and 0x8000 != 0) { require(cursor + 2 <= end); length = ((length and 0x7fff) shl 16) or u16(cursor); cursor += 2 }
                    require(length in 0..100_000 && cursor.toLong() + length * 2L + 2 <= end && u16(cursor + length * 2) == 0)
                    String(bytes, cursor, length * 2, StandardCharsets.UTF_16LE)
                }
                decodedCharacters += decoded.length
                require(decodedCharacters <= 2_000_000) { "Manifest decoded strings exceed the inspection budget" }
                decoded
                }
            }
        } else if (type == 0x0102) {
            require(header >= 16 && header + 20 <= size && strings.isNotEmpty())
            val ext = offset + header
            fun stringAt(index: Int): String { require(index in strings.indices); return strings[index] }
            if (stringAt(i32(ext + 4)) == "manifest") {
                require(i32(ext) == -1) { "Manifest root must be unqualified" }
                val attributeStart = u16(ext + 8); val attributeSize = u16(ext + 10); val count = u16(ext + 12)
                require(attributeStart >= 20 && attributeSize >= 20 && count <= 1024 && ext.toLong() + attributeStart + count.toLong() * attributeSize <= end)
                val attributes = mutableMapOf<String, String>()
                for (index in 0 until count) {
                    val at = ext + attributeStart + index * attributeSize
                    val name = stringAt(i32(at + 4)); val raw = i32(at + 8); val valueType = bytes[at + 15].toInt() and 255; val data = i32(at + 16)
                    val value = when { raw >= 0 -> stringAt(raw); valueType == 3 -> stringAt(data); valueType in 0x10..0x1f -> (data.toLong() and 0xffffffffL).toString(); else -> "" }
                    if (name in setOf("package", "versionName", "versionCode")) {
                        if (name == "package") require(i32(at) == -1) { "Package attribute must be unqualified" }
                        require(name !in attributes && value.length <= 512); attributes[name] = value
                    }
                }
                val name = attributes["package"].orEmpty()
                require((name == "android" || Regex("[A-Za-z_][A-Za-z0-9_]*(?:\\.[A-Za-z_][A-Za-z0-9_]*)+").matches(name)) && name.length <= 255) { "APK package name is invalid" }
                return CommunityApkIdentity(name, attributes["versionName"].orEmpty(), attributes["versionCode"].orEmpty())
            }
        }
        offset = end
    }
    error("APK has no compiled manifest root/package")
}

internal fun inspectCommunityUpload(file: File, kind: String): List<CommunityApkIdentity> {
    if (kind == "apk") return listOf(inspectCommunityApk(file))
    require(kind == "zip")
    require(file.inputStream().use { it.readNBytes(4) }.contentEquals(byteArrayOf(80, 75, 3, 4))) { "Not a ZIP upload" }
    return ZipFile(file).use { zip ->
        val entries = zip.entries().asSequence().take(5_001).toList()
        require(entries.size <= 5_000 && entries.all { communitySafeZipEntry(it.name) }) { "Unsafe archive paths or entry count" }
        val apks = entries.filter { !it.isDirectory && it.name.endsWith(".apk", true) }
        require(apks.isNotEmpty() && apks.size <= 100) { "ZIP upload must contain 1–100 APK files" }
        var expanded = 0L
        apks.map { entry ->
            require(entry.size in 1..COMMUNITY_MAX_BYTES)
            expanded += entry.size; require(expanded <= COMMUNITY_MAX_BYTES) { "APK bundle expands beyond 512 MB" }
            val temporary = Files.createTempFile("kosherhub-community-apk-", ".apk").toFile()
            try {
                zip.getInputStream(entry).use { copyCommunityUpload(it, temporary, entry.size) }
                inspectCommunityApk(temporary, entry.name)
            } finally { temporary.delete() }
        }
    }
}

internal fun communityReleaseTag(hash: String): String {
    require(communityHash.matches(hash))
    return "community-$hash"
}

internal fun verifyCommunityExistingAsset(asset: JsonObject, bytes: Long, hash: String) {
    require(communityHash.matches(hash) && asset.communityText("state") == "uploaded" &&
        asset["size"]?.jsonPrimitive?.longOrNull == bytes && asset.communityText("digest").removePrefix("sha256:").lowercase() == hash) {
        "Content-addressed release asset needs review; no existing asset was overwritten"
    }
}

private fun downloadCommunityUpload(candidate: CommunityAppCandidate, destination: File): CommunityTransfer {
    var uri = checkedCommunityUploadUrl(candidate.sourceUrl)
    repeat(6) {
        checkedCommunityUploadUrl(uri.toString())
        val request = communityPublicUploadRequest(uri.toString())
        val response = communityClient.send(request, HttpResponse.BodyHandlers.ofInputStream())
        if (response.statusCode() in setOf(301, 302, 303, 307, 308)) {
            response.body().close()
            uri = uri.resolve(response.headers().firstValue("Location").orElseThrow { IllegalStateException("Missing public upload redirect") })
        } else {
            if (response.statusCode() in setOf(401, 403, 429)) { response.body().close(); throw CommunityOriginUnavailable(response.statusCode()) }
            if (response.statusCode() != 200) {
                response.body().close()
                throw CommunityFileUnavailable(response.statusCode())
            }
            val declared = response.headers().firstValueAsLong("Content-Length").orElse(0)
            require(declared in 0..COMMUNITY_MAX_BYTES) { response.body().close(); "Upload is larger than 512 MB" }
            val timer = Executors.newSingleThreadScheduledExecutor { command -> Thread(command, "community-upload-timeout").apply { isDaemon = true } }
            val closing = timer.schedule({ response.body().close() }, 10, TimeUnit.MINUTES)
            try {
                return response.body().use { copyCommunityUpload(it, destination, candidate.expectedBytes.takeIf { it > 0 } ?: declared, candidate.expectedSha256) }
            } finally { closing.cancel(false); timer.shutdownNow() }
        }
    }
    error("Too many public upload redirects")
}

internal fun communityPublicUploadRequest(url: String): HttpRequest = HttpRequest.newBuilder(checkedCommunityUploadUrl(url))
    .timeout(Duration.ofMinutes(2)).header("User-Agent", "KosherHub-community-mirror/1.0").GET().build()

/** This client only authenticates API/uploads calls to our own repository. It never fetches upstream uploads. */
private class CommunityGitHub(private val token: String) {
    fun api(path: String, body: JsonObject? = null, missingAllowed: Boolean = false): JsonObject? {
        require(path.startsWith("/repos/$COMMUNITY_REPOSITORY/") && !path.contains("..") && !path.contains('#'))
        val uri = URI("https://api.github.com$path")
        val builder = HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(60))
            .header("Authorization", "Bearer $token").header("Accept", "application/vnd.github+json").header("X-GitHub-Api-Version", "2022-11-28")
        if (body == null) builder.GET() else builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString()))
        val response = communityClient.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream())
        return response.body().use { input ->
            if (response.statusCode() == 404 && missingAllowed) return null
            require(response.statusCode() in 200..299) { "Target GitHub API returned HTTP ${response.statusCode()}" }
            val bytes = input.readNBytes(2_000_001); require(bytes.size <= 2_000_000)
            catalogJson.parseToJsonElement(bytes.decodeToString()).jsonObject
        }
    }

    private fun upload(releaseId: Long, name: String, file: File, type: String): JsonObject {
        require(releaseId > 0 && Regex("[A-Za-z0-9._-]+").matches(name) && !name.contains(".."))
        val uri = URI("https://uploads.github.com/repos/$COMMUNITY_REPOSITORY/releases/$releaseId/assets?name=$name")
        val request = HttpRequest.newBuilder(uri).timeout(Duration.ofMinutes(15)).header("Authorization", "Bearer $token")
            .header("Accept", "application/vnd.github+json").header("X-GitHub-Api-Version", "2022-11-28").header("Content-Type", type)
            .POST(HttpRequest.BodyPublishers.ofFile(file.toPath())).build()
        val response = communityClient.send(request, HttpResponse.BodyHandlers.ofInputStream())
        return response.body().use { input ->
            require(response.statusCode() == 201) { "GitHub upload returned HTTP ${response.statusCode()}; existing assets were not overwritten" }
            val bytes = input.readNBytes(2_000_001); require(bytes.size <= 2_000_000)
            catalogJson.parseToJsonElement(bytes.decodeToString()).jsonObject
        }
    }

    fun publish(candidate: CommunityAppCandidate, file: File, checked: CommunityTransfer, packages: List<CommunityApkIdentity>, kind: String, checkpointBinary: (CommunityMirror) -> Unit): CommunityMirror {
        val tag = communityReleaseTag(checked.sha256)
        val release = api("/repos/$COMMUNITY_REPOSITORY/releases/tags/$tag", missingAllowed = true) ?: api("/repos/$COMMUNITY_REPOSITORY/releases", buildJsonObject {
            put("tag_name", tag); put("target_commitish", "main"); put("name", "Community app · ${candidate.name}")
            put("body", "Unmodified community upload.\n\nSource post: ${candidate.postUrl.ifBlank { communityPostUrl(candidate.postNumber) }}\nOriginal upload: ${candidate.sourceUrl}\n\nSHA-256: ${checked.sha256}\nBytes: ${checked.bytes}\n\nOriginal app licenses, notices and signatures remain applicable. A forum attachment and catalog listing do not establish third-party redistribution rights, publisher endorsement, or kosher certification. Provenance accompanies the binary. No source post commands were executed.")
            put("draft", false); put("prerelease", false); put("make_latest", "false")
        })!!
        val releaseId = release["id"]!!.jsonPrimitive.long
        val name = "${checked.sha256}.$kind"
        val existing = release.communityArray("assets").map { it.jsonObject }.firstOrNull { it.communityText("name") == name }
        val binary = if (existing != null) {
            verifyCommunityExistingAsset(existing, checked.bytes, checked.sha256)
            existing
        } else upload(releaseId, name, file, if (kind == "apk") "application/vnd.android.package-archive" else "application/zip")
        verifyCommunityExistingAsset(binary, checked.bytes, checked.sha256)
        val binaryUrl = binary.communityText("browser_download_url")
        require(binaryUrl.startsWith("https://github.com/$COMMUNITY_REPOSITORY/releases/download/$tag/"))
        val verified = CommunityMirror(candidate.id, candidate.name, candidate.sourceUrl, candidate.postUrl.ifBlank { communityPostUrl(candidate.postNumber) }, candidate.postNumber,
            candidate.fileName, checked.sha256, checked.bytes, kind, binaryUrl, "", tag,
            binary["id"]!!.jsonPrimitive.long, packages, Instant.now().toString(), candidate.credits.joinToString("; "), candidate.rightsStatus)
        checkpointBinary(verified)
        val provenance = buildJsonObject {
            put("source", "JTech Forums — Uploaded Apps, topic 990"); put("application", catalogJson.encodeToJsonElement(candidate))
            put("packages", catalogJson.encodeToJsonElement(packages)); put("sha256", checked.sha256); put("bytes", checked.bytes)
            put("sourceUrl", candidate.sourceUrl); put("postUrl", candidate.postUrl.ifBlank { communityPostUrl(candidate.postNumber) })
            put("binaryUnmodified", true); put("commandsExecuted", false); put("thirdPartyRedistributionRights", candidate.rightsStatus)
            put("notice", "Original in-APK licenses, credits, notices, and signatures are retained. Forum/catalog permission is not a blanket license for third-party software. No publisher endorsement or kosher certification is asserted.")
        }
        val noticeFile = Files.createTempFile("kosherhub-community-notice-", ".json").toFile()
        val noticeName = "${checked.sha256}-${sha256(provenance.toString().toByteArray()).take(20)}.json"
        val notice = try {
            noticeFile.writeText(provenance.toString() + "\n")
            val asset = release.communityArray("assets").map { it.jsonObject }.firstOrNull { it.communityText("name") == noticeName }
                ?: upload(releaseId, noticeName, noticeFile, "application/json")
            verifyCommunityExistingAsset(asset, noticeFile.length(), sha256(noticeFile.readBytes()))
            asset
        } finally { noticeFile.delete() }
        return verified.copy(noticeUrl = notice.communityText("browser_download_url"))
    }
}

private fun readCommunityMirrors(): CommunityMirrorIndex {
    val file = File("data/community-mirrors.json")
    return if (file.exists()) catalogJson.decodeFromString<CommunityMirrorIndex>(file.readText()).also { require(it.repository == COMMUNITY_REPOSITORY) } else CommunityMirrorIndex()
}

/** Each verified upload is checkpointed before the next source is attempted; inaccessible sources do not erase previous work. */
fun mirrorCommunityApps() {
    val manifest = readCommunityManifest()
    val optOutPosts = communityOptOutPostNumbers(manifest)
    val candidates = communityCandidates(manifest).filterNot { it.postNumber in optOutPosts }
    val previous = readCommunityMirrors()
    val mirrors = previous.mirrors.toMutableList()
    val failures = mutableListOf<String>()
    val unavailableFileIds = mutableSetOf<String>()
    var sourceAccessStatus = "not-checked"
    val drive = GoogleDriveClient(
        requireNotNull(GoogleDriveConfig.fromEnvOrNull()) {
            "Google Drive storage is required: set GDRIVE_CLIENT_ID, GDRIVE_CLIENT_SECRET, GDRIVE_REFRESH_TOKEN, and GDRIVE_FOLDER_ID"
        }
    )
    val coverage = manifest["coverage"] as? JsonObject ?: JsonObject(emptyMap())
    fun checkpoint(final: Boolean = false) {
        val hostedIds = mirrors.map { it.id }.toSet()
        val pending = candidates.count { !candidateExcluded(it) && it.id !in hostedIds }
        val eligiblePending = candidates.count { it.id !in hostedIds && communityMirrorAllowed(it) }
        val index = CommunityMirrorIndex(Instant.now().toString(), mirrors = mirrors.toList(), failures = failures.toList(), coverage = coverage,
            status = if (final && pending == 0 && failures.isEmpty() && coverage["complete"]?.jsonPrimitive?.booleanOrNull == true) "complete" else "incomplete",
            pendingCount = pending, unavailableCount = if (sourceAccessStatus == "blocked") eligiblePending else unavailableFileIds.count { it !in hostedIds },
            reviewPendingCount = pending - eligiblePending, sourceAccessStatus = communitySourceAccessStatus(sourceAccessStatus, mirrors.size, failures.size))
        writeCommunityJson(File("data/community-mirrors.json"), catalogJson.encodeToJsonElement(index))
    }
    checkpoint()
    for (candidate in candidates) {
        if (candidateExcluded(candidate)) { println("Excluded a source opt-out: ${candidate.id}"); continue }
        if (!communityMirrorAllowed(candidate)) continue
        val temporary = Files.createTempFile("kosherhub-community-upload-", ".download").toFile()
        try {
            checkedCommunityUploadUrl(candidate.sourceUrl)
            val prior = mirrors.lastOrNull { it.id == candidate.id && it.sourceUrl == candidate.sourceUrl }
            if (prior != null && prior.driveFileId.isNotBlank()) {
                println("Verified existing Google Drive community mirror: ${candidate.id}")
                continue
            }
            require(temporary.usableSpace > COMMUNITY_MAX_BYTES + 512L * 1024 * 1024) { "Insufficient temporary space" }
            val checked = downloadCommunityUpload(candidate, temporary)
            sourceAccessStatus = "available"
            val kind = if (URI(candidate.sourceUrl).path.endsWith(".zip", true)) "zip" else "apk"
            val packages = inspectCommunityUpload(temporary, kind)
            val driveName = "${checked.sha256}-${sanitizeDownloadFileName(candidate.fileName)}"
            val mime = if (kind == "apk") "application/vnd.android.package-archive" else "application/zip"
            val existing = drive.findExisting(driveName)
            val uploaded = if (existing != null && existing.size == checked.bytes &&
                (existing.sha256Checksum.isBlank() || existing.sha256Checksum == checked.sha256)) existing
            else drive.uploadResumable(driveName, temporary, mime).also {
                require(it.size == checked.bytes) { "Uploaded Drive community file size mismatch" }
                require(it.sha256Checksum.isBlank() || it.sha256Checksum == checked.sha256) { "Uploaded Drive community file SHA-256 mismatch" }
            }
            val mirrored = CommunityMirror(candidate.id, candidate.name, candidate.sourceUrl, candidate.postUrl.ifBlank { communityPostUrl(candidate.postNumber) }, candidate.postNumber,
                candidate.fileName, checked.sha256, checked.bytes, kind, drive.downloadUrlFor(checked.sha256), "", "gdrive",
                0L, packages, Instant.now().toString(), candidate.credits.joinToString("; "), candidate.rightsStatus, uploaded.id)
            val saved = mirrors.indexOfLast { it.id == mirrored.id && it.sha256 == mirrored.sha256 }
            if (saved >= 0) mirrors[saved] = mirrored else mirrors += mirrored
            checkpoint()
            println("Hosted verified community upload: ${candidate.id} (${checked.bytes} bytes, ${packages.size} APK packages)")
        } catch (error: Exception) {
            failures += "${candidate.id}: ${error.message}"
            if (error is CommunityFileUnavailable) unavailableFileIds += candidate.id
            if (error is CommunityOriginUnavailable) {
                sourceAccessStatus = "blocked"
                failures += "Source origin unavailable; remaining public uploads were not retried. Checked-in metadata and verified mirrors are retained."
                checkpoint()
                System.err.println("Stopped upstream upload requests after HTTP ${error.status}; no challenge bypass or credentials attempted.")
                break
            }
            checkpoint()
            System.err.println("Community upload not mirrored: ${candidate.id}: ${error.message}")
        } finally { temporary.delete() }
    }
    checkpoint(final = true)
    println("Community mirror index retains ${mirrors.size} verified uploads; ${failures.size} source/asset issues; topic coverage remains explicit.")
}

fun mergeCommunityApps(catalog: Catalog): Catalog {
    if (!File("data/community-apps.json").exists()) return catalog
    val manifest = readCommunityManifest()
    val index = readCommunityMirrors()
    val merged = communityCatalogRecords(manifest, index)
    val previousIds = index.mirrors.map { it.id }.toSet()
    val importedIds = previousIds + merged.map { it.id }
    return catalog.copy(apps = catalog.apps.filterNot { it.id.startsWith("jtech-990-") || it.id in importedIds } + merged)
}

internal fun communityCatalogRecords(manifest: JsonObject, index: CommunityMirrorIndex): List<AppRecord> {
    val optedOutPosts = communityOptOutPostNumbers(manifest)
    val applications = communityCandidates(manifest).filterNot { candidateExcluded(it) || it.postNumber in optedOutPosts }
    return applications.map { candidate ->
        val mirror = index.mirrors.lastOrNull { it.id == candidate.id && it.sourceUrl == candidate.sourceUrl && communityMirrorAllowed(candidate) }
        val instructions = listOf(candidate.compatibility.joinToString("; "), candidate.installationInstructions, candidate.iabStatement,
            candidate.credits.joinToString("; "), candidate.pendingReason, candidate.mirrorBlockReasons.joinToString("; "), candidate.reviewFlags.joinToString("; "),
            "Community source claims are not independently certified. Original app licensing remains applicable.").filter { it.isNotBlank() }.joinToString("\n\n")
        val kind = if (runCatching { URI(candidate.sourceUrl).path.orEmpty().endsWith(".zip", true) }.getOrDefault(false)) "zip" else "apk"
        AppRecord(id = candidate.id, name = candidate.name, description = candidate.compatibility.joinToString("; "), category = candidate.category,
            repository = "", license = candidate.rightsStatus, version = mirror?.packages?.map { it.versionName }?.filter { it.isNotBlank() }?.distinct()?.joinToString(" / ").orEmpty().ifBlank { candidate.versionHint },
            downloadUrl = mirror?.mirrorUrl.orEmpty(), sha256 = mirror?.sha256.orEmpty(), bytes = mirror?.bytes ?: 0,
            status = if (mirror != null) "mirrored" else if (communityMirrorAllowed(candidate)) "pending-mirror" else "pending-review", notes = instructions,
            source = "JTech Forums", sourceUrl = candidate.postUrl.ifBlank { communityPostUrl(candidate.postNumber) },
            originalDownloadUrl = candidate.sourceUrl.takeIf(::publicCommunityReferenceUrl).orEmpty(),
            iconUrl = candidate.iconCandidates.firstOrNull(::publicCommunityReferenceUrl).orEmpty(), downloadKind = mirror?.downloadKind ?: kind, noticeUrl = mirror?.noticeUrl.orEmpty())
    }
}

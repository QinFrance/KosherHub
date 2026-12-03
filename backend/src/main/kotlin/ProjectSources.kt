import java.io.File
import java.net.URI
import kotlinx.serialization.Serializable

@Serializable data class ProjectSource(
    val id: String,
    val name: String,
    val summary: String,
    val section: String,
    val body: String,
    val sourceUrl: String,
    val sourceCommit: String,
    val license: String,
    val licenseUrl: String = "",
    val deviceIds: List<String> = emptyList()
)

@Serializable data class ProjectDevice(
    val id: String,
    val name: String,
    val brand: String,
    val form: String,
    val description: String,
    val sourceUrl: String
)

@Serializable data class ProjectSourceIndex(
    val schemaVersion: Int = 1,
    val devices: List<ProjectDevice> = emptyList(),
    val projects: List<ProjectSource> = emptyList()
)

private val projectSlug = Regex("[a-z0-9][a-z0-9-]{0,63}")
private val projectCommit = Regex("[a-f0-9]{40}")
private val approvedProjectRepositories = setOf(
    "noochtech/awesome-qin-f21-pro", "smp971/nokia-6300-android81",
    "flipphoneguy/f21_bands_swap", "theonionsarewatching/yapchik",
    "puretech10952/tiq-m5---qin-f21-t9-dialer-app", "flipphoneguy/totp_app",
    "flipphoneguy/mtk-imei-switcheroo-app", "5e7en/twrp_e4810",
    "xsmh/qin-doov-hacking", "5e7en/kyocera-diag-interface",
    "flipphoneguy/root_sonim_xp5s", "flipphoneguy/deviceownerproject"
)

/** A citation must identify a captured source file, never an executable import instruction. */
internal fun projectSourceRepository(url: String, commit: String? = null): String {
    val uri = URI(url)
    require(uri.scheme == "https" && uri.host == "github.com" && uri.userInfo == null && uri.port == -1 && uri.rawQuery == null && uri.rawFragment == null) {
        "Project sources must use public GitHub HTTPS citations without credentials or query parameters"
    }
    require(!uri.rawPath.contains('%') && !uri.rawPath.contains('\\'))
    val parts = uri.rawPath.removePrefix("/").split('/')
    require(parts.size >= 5 && parts.none { it.isEmpty() || it in setOf(".", "..") })
    val repository = "${parts[0]}/${parts[1]}"
    require(repository.lowercase() in approvedProjectRepositories) { "Project repository has not been reviewed" }
    require(parts[2] == "blob" && projectCommit.matches(parts[3]) && (commit == null || parts[3] == commit)) {
        "Project citation must be pinned to its full reviewed commit"
    }
    return repository
}

private fun validateProjectSources(index: ProjectSourceIndex, catalog: Catalog) {
    require(index.schemaVersion == 1)
    require(index.devices.map { it.id }.distinct().size == index.devices.size) { "Duplicate project phone IDs" }
    require(index.projects.map { it.id }.distinct().size == index.projects.size) { "Duplicate project IDs" }
    index.devices.forEach { device ->
        require(projectSlug.matches(device.id) && device.form in setOf("bar", "flip", "touch"))
        require(device.name.isNotBlank() && device.name.length <= 160 && device.brand.isNotBlank() && device.brand.length <= 80)
        require(device.description.isNotBlank() && device.description.length <= 1000)
        projectSourceRepository(device.sourceUrl)
    }
    val devices = (catalog.devices.map { it.id } + index.devices.map { it.id }).toSet()
    index.projects.forEach { project ->
        require(projectSlug.matches(project.id) && project.section in setOf("guides", "tools"))
        require(project.name.isNotBlank() && project.name.length <= 160 && project.summary.isNotBlank() && project.summary.length <= 400)
        require(project.body.isNotBlank() && project.body.length <= 4000 && project.body.trim().split(Regex("\\s+")).size <= 150)
        require(projectCommit.matches(project.sourceCommit))
        val sourceRepository = projectSourceRepository(project.sourceUrl, project.sourceCommit)
        require(project.license.isNotBlank() && project.license.length <= 240)
        if (project.licenseUrl.isNotBlank()) require(projectSourceRepository(project.licenseUrl, project.sourceCommit) == sourceRepository) {
            "License citation must belong to the same reviewed project and commit"
        }
        require(project.deviceIds.distinct().size == project.deviceIds.size && project.deviceIds.all { it in devices }) {
            "Project compatibility must bind exact known phone IDs"
        }
    }
}

internal fun applyProjectSources(catalog: Catalog, index: ProjectSourceIndex): Catalog {
    validateProjectSources(index, catalog)
    val existingDeviceIds = catalog.devices.map { it.id }.toSet()
    val devices = catalog.devices + index.devices.filterNot { it.id in existingDeviceIds }.map {
        Device(it.id, it.name, it.brand, it.form, it.description, it.sourceUrl, subtitle = it.description, icon = it.form)
    }
    val entries = index.projects.map { project ->
        val repository = projectSourceRepository(project.sourceUrl, project.sourceCommit)
        ContentEntry(
            id = "project-${project.id}", title = project.name, section = project.section,
            summary = project.summary, body = project.body, deviceId = project.deviceIds.firstOrNull().orEmpty(),
            url = project.sourceUrl, source = repository, license = project.license,
            notes = "Reviewed source snapshot: ${project.sourceCommit}." + if (project.licenseUrl.isNotBlank()) " License: ${project.licenseUrl}" else "",
            deviceIds = project.deviceIds
        )
    }
    // Project records are canonical; changing or deleting one cannot leave an old generated copy behind.
    return catalog.copy(devices = devices, entries = catalog.entries.filterNot { it.id.startsWith("project-") } + entries)
}

/** Export only reads reviewed metadata. It never requests a URL or executes upstream code. */
fun mergeProjectSources(catalog: Catalog, path: String = "data/projects.json"): Catalog {
    val file = File(path)
    if (!file.exists()) return catalog
    require(file.isFile && file.length() <= 2_000_000) { "Project metadata must be a JSON file smaller than 2 MB" }
    return applyProjectSources(catalog, catalogJson.decodeFromString<ProjectSourceIndex>(file.readText()))
}

@Serializable private data class ProjectResourceDownload(val deviceId: String, val resource: Resource)
@Serializable private data class ProjectDownloads(val apps: List<AppRecord>, val resources: List<ProjectResourceDownload>)

fun mergeProjectDownloads(catalog: Catalog, file: File = File("data/project-downloads.json")): Catalog {
    if (!file.isFile) return catalog
    require(file.length() <= 2_000_000)
    val downloads = catalogJson.decodeFromString<ProjectDownloads>(file.readText())
    val hashes = Regex("[a-f0-9]{64}")
    downloads.apps.forEach { app ->
        val upstream = contributionReleaseLocation(app.downloadUrl)
        require(upstream.repository.lowercase() in approvedProjectRepositories)
        require(app.originalDownloadUrl == app.downloadUrl && app.status == "official-release")
        require(app.bytes > 0 && hashes.matches(app.sha256))
    }
    downloads.resources.forEach { entry ->
        val resource = entry.resource
        val upstream = contributionReleaseLocation(resource.url)
        require(upstream.repository.lowercase() in approvedProjectRepositories)
        require(catalog.devices.any { it.id == entry.deviceId })
        require(resource.mirrorUrl.isEmpty() && resource.downloadParts.isEmpty())
        require(resource.bytes > 0 && hashes.matches(resource.sha256))
    }
    val appIds = catalog.apps.map { it.id }.toSet()
    val appUrls = catalog.apps.flatMap { listOf(it.downloadUrl, it.originalDownloadUrl) }.toSet()
    val devices = catalog.devices.map { phone ->
        val references = downloads.resources.filter { it.deviceId == phone.id }.map { it.resource }
        phone.copy(resources = (phone.resources + references).distinctBy { it.url.ifBlank { it.title } })
    }
    return catalog.copy(devices = devices, apps = catalog.apps + downloads.apps.filter { it.id !in appIds && it.downloadUrl !in appUrls })
}

import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.serialization.kotlinx.json.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.server.http.content.*
import kotlinx.serialization.json.Json
import java.io.File

val catalogJson=Json { ignoreUnknownKeys=true;prettyPrint=true;encodeDefaults=true }
fun loadBaseCatalog(path:String = System.getenv("CATALOG_PATH")?:"data/catalog.json"):Catalog = loadSectionEntries(catalogJson.decodeFromString<Catalog>(File(path).readText()))
fun loadCatalog(path:String = System.getenv("CATALOG_PATH")?:"data/catalog.json"):Catalog {
    val catalog = loadBaseCatalog(path)
    val mirrors = File("data/firmware-mirrors.json")
    val withFirmware = if (mirrors.exists()) applyFirmwareMirrors(catalog, catalogJson.decodeFromString<FirmwareMirrorIndex>(mirrors.readText()).assets) else catalog
    val sources = mergeProjectDownloads(mergeProjectSources(mergeDriveArchive(mergeCommunityApps(withFirmware))))
    return mergeContentSubmissions(mergeContributions(sources))
}
fun Application.module(
    catalog:Catalog = loadCatalog(),
    downloadManifest:DownloadManifest = buildDownloadManifest(),
    driveClient:GoogleDriveClient? = GoogleDriveConfig.fromEnvOrNull()?.let(::GoogleDriveClient)
) {
    install(ContentNegotiation){json(catalogJson)}
    routing {
        get("/health"){call.respond(mapOf("status" to "ok","stack" to "Kotlin/Ktor","cookies" to "none","gdrive" to (driveClient != null).toString()))}
        get("/api/catalog"){call.respond(catalog)}
        get("/api/devices"){call.respond(catalog.devices)}
        get("/api/apps"){call.respond(catalog.apps)}
        get("/api/sections"){call.respond(catalogSections.associate{it.key to sectionCount(catalog,it)})}
        get("/api/roms"){call.respond(sectionResources(catalog,"roms").map{it.resource})}
        get("/api/guides"){call.respond(sectionResources(catalog,"guides").map{it.resource})}
        get("/api/tools"){call.respond(sectionResources(catalog,"tools").map{it.resource})}
        get("/api/filters"){call.respond(sectionEntries(catalog,"filters"))}
        get("/api/reviews"){call.respond(sectionEntries(catalog,"reviews"))}
        get("/catalog.json"){call.respond(catalog)}
        installDownloadProxy(downloadManifest, driveClient)
        staticFiles("/",File(System.getenv("FRONTEND_PATH")?:"frontend/build/dist/wasmJs/productionExecutable"))
    }
}
fun main(args:Array<String>){
    if("--mcp" in args){runCatalogMcp();return}
    if("--check-links" in args){checkSourceLinks();return}
    if("--mirror-drive" in args){mirrorDriveArchive();return}
    if("--sync-community" in args){syncCommunityApps();return}
    if("--mirror-community" in args){mirrorCommunityApps();return}
    if("--mirror-contributions" in args){mirrorContributions();return}
    if("--assets" in args){prepareUiAssets();return}
    if("--mirror-releases" in args){mirrorReleaseAssets();return}
    if("--sync" in args){syncCatalog();return}
    if("--mirror" in args){mirrorApps();return}
    if("--export" in args){
        val output=File("frontend/src/jsMain/resources/catalog.json")
        output.parentFile.mkdirs()
        val catalog=loadCatalog()
        output.writeText(catalogJson.encodeToString(Catalog.serializer(),catalog))
        exportAgentDocuments(catalog)
        File("data/link-health.json").takeIf{it.exists()}?.copyTo(File(output.parentFile,"link-health.json"),overwrite=true)
        File(output.parentFile,"dl-manifest.json").writeText(catalogJson.encodeToString(DownloadManifest.serializer(),buildDownloadManifest()))
        println("Exported public catalog, download manifest, and agent documents.")
        return
    }
    embeddedServer(Netty,port=(System.getenv("PORT")?:"8080").toInt(),host="0.0.0.0"){module()}.start(wait=true)
}

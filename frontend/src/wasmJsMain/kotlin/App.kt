@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class, kotlin.js.ExperimentalWasmJsInterop::class)

import androidx.compose.animation.togetherWith
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.graphics.vector.group
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.ComposeViewport
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.await
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.jetbrains.compose.resources.Font
import org.jetbrains.compose.resources.painterResource
import org.kosherhub.resources.*

private const val repository = "https://github.com/QinFrance/KosherHub"
private const val textCatalog = "https://raw.githubusercontent.com/QinFrance/KosherHub/main/frontend/src/jsMain/resources/llms-full.txt"
private val json = Json { ignoreUnknownKeys = true }
private val sections = listOf("phones", "roms", "guides", "tools")
private val appReturnSections = mutableMapOf<String,String>()
@kotlinx.serialization.Serializable private data class SourceLinkState(val url:String,val status:String,val httpStatus:Int?=null,val checkedAt:String="",val reason:String="",val finalUrl:String="")
@kotlinx.serialization.Serializable private data class SourceLinkSnapshot(val updated:String="",val results:List<SourceLinkState> = emptyList())
private val sourceLinkStates = mutableStateMapOf<String,SourceLinkState>()
private fun Resource.hosted() = mirrorUrl.isNotBlank() || downloadParts.isNotEmpty()
private data class Route(val section: String = "home", val id: String = "", val resource: Int? = null, val entry: Boolean = false) {
    val hash: String get() = buildString {
        append("#"); append(section)
        if (id.isNotEmpty()) { if(entry) append("/entry"); append("/"); append(id); resource?.let { append("/"); append(it) } }
    }
    val parent: Route get() = if (resource != null) copy(resource = null) else if (id.isNotEmpty()) Route(if(section=="apps")appReturnSections[id] ?: "apps" else section) else Route()
}
private fun routeFromHash(): Route {
    val parts = window.location.hash.removePrefix("#").split('/')
    val section=parts.firstOrNull().takeIf { it in sections || it in listOf("home","apps","contribute") } ?: "home"
    val entry=parts.getOrNull(1)=="entry"
    return Route(section,parts.getOrElse(if(entry)2 else 1){""}.take(100),if(entry)null else parts.getOrNull(2)?.toIntOrNull(),entry)
}
private fun go(route: Route) {
    if(route.section=="apps" && route.id.isNotEmpty()) {
        val current=routeFromHash()
        if(current.id.isEmpty() && current.section in listOf("home","tools","apps")) appReturnSections[route.id]=current.section
    }
    window.location.hash = route.hash
}
private fun activeSection(section: String) = if(section=="apps") "tools" else section
private fun open(url: String) {
    if (url.startsWith("https://") || url.startsWith("downloads/") || url in setOf("llms.txt","agents.json","index.md","phones.md","roms.md","apps.md","guides.md","tools.md")) window.open(url, "_blank", "noopener,noreferrer")
}
private fun queryValue(value:String):String = buildString {
    value.encodeToByteArray().forEach { byte ->
        val code=byte.toInt() and 255
        if(code in 65..90 || code in 97..122 || code in 48..57 || code in listOf(45,46,95,126)) append(code.toChar())
        else {append('%');append("0123456789ABCDEF"[code ushr 4]);append("0123456789ABCDEF"[code and 15])}
    }
}
private fun contributionUrl(template:String,vararg fields:Pair<String,String>):String =
    "$repository/issues/new?template=$template.yml"+fields.joinToString("") { (key,value) -> "&$key=${queryValue(value)}" }
private fun title(section: String) = when(section) { "apps" -> "Apps"; "contribute" -> "Contribute"; else -> CatalogSection.fromKey(section)?.label ?: "Explore" }
private fun symbol(section: String) = when(activeSection(section)) {
    "phones" -> KosherSymbols.Phone; "roms" -> KosherSymbols.Firmware; "guides" -> KosherSymbols.Document
    "tools" -> KosherSymbols.Settings; "filters" -> KosherSymbols.Filter; "reviews" -> KosherSymbols.Bookmark
    else -> KosherSymbols.Home
}

/** Every Material role belongs to one of two families: blue or achromatic neutral. */
private fun palette(dark: Boolean): ColorScheme {
    val blue = if (dark) Color(0xFFAEC6FF) else Color(0xFF2857C5)
    val onBlue = if (dark) Color(0xFF102D68) else Color.White
    val container = if (dark) Color(0xFF243D70) else Color(0xFFE1EAFF)
    val onContainer = if (dark) Color(0xFFE1EAFF) else Color(0xFF15336C)
    val surface = if (dark) Color(0xFF11151C) else Color(0xFFF7F9FF)
    val raised = if (dark) Color(0xFF1A202B) else Color.White
    val text = if (dark) Color(0xFFE8E8E8) else Color(0xFF242424)
    val muted = if (dark) Color(0xFFB7B7B7) else Color(0xFF626262)
    val line = if (dark) Color(0xFF344052) else Color(0xFFDBE0E9)
    val base = if (dark) darkColorScheme() else lightColorScheme()
    return base.copy(
        primary=blue, onPrimary=onBlue, primaryContainer=container, onPrimaryContainer=onContainer,
        inversePrimary=if(dark) Color(0xFF2857C5) else Color(0xFFAEC6FF),
        secondary=blue, onSecondary=onBlue, secondaryContainer=container, onSecondaryContainer=onContainer,
        tertiary=blue, onTertiary=onBlue, tertiaryContainer=container, onTertiaryContainer=onContainer,
        error=blue, onError=onBlue, errorContainer=container, onErrorContainer=onContainer,
        background=surface, onBackground=text, surface=surface, onSurface=text,
        surfaceVariant=raised, onSurfaceVariant=muted, surfaceTint=blue,
        inverseSurface=text, inverseOnSurface=surface, outline=muted, outlineVariant=line,
        scrim=Color(0xFF16181C), surfaceBright=raised, surfaceDim=surface,
        surfaceContainerLowest=raised, surfaceContainerLow=raised, surfaceContainer=raised,
        surfaceContainerHigh=if(dark) Color(0xFF2A3445) else Color(0xFFE9EDF5),
        surfaceContainerHighest=if(dark) Color(0xFF303D51) else Color(0xFFE2E8F3)
    )
}

@OptIn(ExperimentalComposeUiApi::class)
fun startCatalog() {
    if (window.location.protocol == "file:") return
    ComposeViewport(document.body!!, configure = { isA11YEnabled = true }) { CatalogApp() }
}


@Composable private fun catalogTypography(): Typography {
    val family=FontFamily(
        Font(Res.font.catalog_sans,FontWeight.Normal),
        Font(Res.font.catalog_sans,FontWeight.Medium),
        Font(Res.font.catalog_sans,FontWeight.SemiBold),
        Font(Res.font.catalog_sans,FontWeight.Bold)
    )
    return Typography().run { Typography(
        displayLarge=displayLarge.copy(fontFamily=family), displayMedium=displayMedium.copy(fontFamily=family), displaySmall=displaySmall.copy(fontFamily=family),
        headlineLarge=headlineLarge.copy(fontFamily=family), headlineMedium=headlineMedium.copy(fontFamily=family), headlineSmall=headlineSmall.copy(fontFamily=family),
        titleLarge=titleLarge.copy(fontFamily=family), titleMedium=titleMedium.copy(fontFamily=family), titleSmall=titleSmall.copy(fontFamily=family),
        bodyLarge=bodyLarge.copy(fontFamily=family), bodyMedium=bodyMedium.copy(fontFamily=family), bodySmall=bodySmall.copy(fontFamily=family),
        labelLarge=labelLarge.copy(fontFamily=family), labelMedium=labelMedium.copy(fontFamily=family), labelSmall=labelSmall.copy(fontFamily=family)
    ) }
}

@Composable private fun CatalogApp() {
    var route by remember { mutableStateOf(routeFromHash()) }
    var catalog by remember { mutableStateOf(Catalog()) }
    var loading by remember { mutableStateOf(true) }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableStateOf(0) }
    var dark by remember { mutableStateOf(window.matchMedia("(prefers-color-scheme: dark)").matches) }
    var overlay by remember { mutableStateOf("") }
    val queries = remember { mutableStateMapOf<String,String>() }
    val filters = remember { mutableStateMapOf<String,String>() }
    val gridStates = remember { mutableMapOf<String,LazyGridState>() }
    DisposableEffect(Unit) {
        document.getElementById("loading")?.remove()
        val listener: (org.w3c.dom.events.Event) -> Unit = { route=routeFromHash(); overlay="" }
        window.addEventListener("hashchange", listener)
        onDispose { window.removeEventListener("hashchange", listener) }
    }
    LaunchedEffect(retry) {
        loading = true
        failed = false
        try {
            catalog = withTimeout(20_000) {
                val response = window.fetch("catalog.json").await<org.w3c.fetch.Response>()
                check(response.ok)
                json.decodeFromString<Catalog>(response.text().await<kotlin.js.JsString>().toString())
            }
        } catch (_: TimeoutCancellationException) {
            failed = true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            failed = true
        } finally {
            loading = false
        }
    }
    LaunchedEffect(loading, failed) {
        if (loading || failed) return@LaunchedEffect
        try {
            val snapshot = withTimeout(10_000) {
                val response = window.fetch("link-health.json").await<org.w3c.fetch.Response>()
                if (!response.ok) return@withTimeout null
                json.decodeFromString<SourceLinkSnapshot>(response.text().await<kotlin.js.JsString>().toString())
            }
            if (snapshot != null) {
                sourceLinkStates.clear()
                sourceLinkStates.putAll(snapshot.results.associateBy { it.url })
            }
        } catch (_: TimeoutCancellationException) {
            // Link checks can be unavailable independently of the catalog.
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The catalog can still be browsed without source status.
        }
    }
    LaunchedEffect(route) { document.title = "${title(route.section)} · JHub" }
    MaterialExpressiveTheme(colorScheme=palette(dark), typography=catalogTypography()) {
        Surface(Modifier.fillMaxSize(), color=MaterialTheme.colorScheme.background) {
            BoxWithConstraints {
                val compact=maxWidth < 900.dp
                Row(Modifier.fillMaxSize()) {
                    if (!compact) Sidebar(route, catalog, { go(it) }, { overlay=it })
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        Header(route, compact, dark, { dark=!dark }, { go(route.parent) }, { overlay=it })
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            when {
                                loading -> Box(Modifier.fillMaxSize(), contentAlignment=Alignment.Center) { CircularProgressIndicator(Modifier.size(32.dp)) }
                                failed -> EmptyState(KosherSymbols.Refresh, "Couldn’t load the catalog") {
                                    FilledTonalButton(onClick={ retry++ }) { Text("Retry") }
                                    TextButton(onClick={open(textCatalog)}) { Text("Browse the text catalog") }
                                }
                                else -> AnimatedContent(route, transitionSpec={ androidx.compose.animation.fadeIn(tween(130)) togetherWith androidx.compose.animation.fadeOut(tween(90)) }, label="page") { current ->
                                    val device=catalog.devices.find { it.id==current.id }
                                    val app=catalog.apps.find { it.id==current.id }
                                    val entry=catalog.entries.find { it.id==current.id && it.section==current.section }
                                    when {
                                        current.entry && entry!=null -> EntryDetail(entry,catalog,compact)
                                        !current.entry && current.id.isNotEmpty() && current.section=="apps" && app!=null -> AppDetail(app, compact, { overlay="app:${app.id}" })
                                        !current.entry && current.id.isNotEmpty() && device!=null && current.resource!=null -> ResourceDetail(device, current.resource, compact)
                                        !current.entry && current.id.isNotEmpty() && device!=null -> PhoneDetail(device, current.section, compact, catalog.entries)
                                        current.id.isNotEmpty() -> EmptyState(KosherSymbols.Search, "Not found") { TextButton(onClick={go(current.parent)}) { Text("Back") } }
                                        current.section=="home" -> Home(catalog, compact)
                                        current.section=="contribute" -> Contribute(compact)
                                        else -> Directory(current.section,catalog,compact,queries[current.section].orEmpty(),filters[current.section] ?: if(current.section=="tools") "downloads" else "all", {queries[current.section]=it}, {filters[current.section]=it}, gridStates.getOrPut(current.section) { LazyGridState() })
                                    }
                                }
                            }
                        }
                        if(compact) BottomNavigation(route) { go(it) }
                    }
                }
            }
            if(overlay.isNotEmpty()) {
                val app=catalog.apps.find { "app:${it.id}"==overlay }
                AlertDialog(
                    onDismissRequest={overlay=""},
                    icon={ Glyph(if(overlay=="coffee") KosherSymbols.Coffee else if(overlay=="contact") KosherSymbols.Mail else KosherSymbols.Info, null, 28) },
                    title={Text(when(overlay){"coffee"->"Buy me a coffee";"contact"->"Contact";else->"Source & details"})},
                    text={Column(Modifier.heightIn(max=360.dp).verticalScroll(rememberScrollState()), verticalArrangement=Arrangement.spacedBy(12.dp)) {
                        when {
                            overlay=="coffee" -> Text("Coffee payments aren’t connected yet. Thanks for supporting this little project.")
                            overlay=="contact" -> TextButton(onClick={open("$repository/issues/new?template=contact.yml")}) { Glyph(KosherSymbols.Mail,null); Spacer(Modifier.width(8.dp)); Text("Open a GitHub issue") }
                            app!=null -> {
                                Text(app.license)
                                Text(app.notes.substringBefore(" License and attribution:").ifBlank { "Check device compatibility and permissions before installing." })
                                if(app.sha256.isNotBlank()) SelectionContainer { Text("SHA-256\n${app.sha256}",style=MaterialTheme.typography.bodySmall) }
                                TextButton(onClick={open(app.sourceUrl.ifBlank { app.repository })}) { Glyph(KosherSymbols.Github,null); Spacer(Modifier.width(8.dp)); Text(if(app.source=="JTech Forums")"Source post" else "Original project") }
                                if(app.status=="mirrored" && (app.noticeUrl.isNotEmpty() || app.downloadUrl.startsWith("downloads/"))) TextButton(onClick={open(app.noticeUrl.ifEmpty { app.downloadUrl.replace(".apk",".LICENSE.txt") })}) { Glyph(KosherSymbols.Document,null); Spacer(Modifier.width(8.dp)); Text(if(app.noticeUrl.isNotEmpty())"File provenance" else "License") }
                            }
                        }
                    }},
                    confirmButton={TextButton(onClick={overlay=""}) {Text("Done")}}
                )
            }
        }
    }
}

@Composable private fun Glyph(path: SymbolPath, label: String?, size: Int=22, tint: Color=LocalContentColor.current) {
    val vector=remember(path) {
        ImageVector.Builder(defaultWidth=24.dp,defaultHeight=24.dp,viewportWidth=path.viewport,viewportHeight=path.viewport).apply {
            group(translationY=path.translateY) { path.paths.forEach { data -> addPath(PathParser().parsePathString(data).toNodes(), fill=SolidColor(Color.White)) } }
        }.build()
    }
    Icon(vector,contentDescription=label,modifier=Modifier.size(size.dp),tint=tint)
}
@Composable private fun Action(path: SymbolPath, label: String, click: ()->Unit) {
    IconButton(onClick=click,modifier=Modifier.size(44.dp)) { Glyph(path,label) }
}
@Composable private fun Brand(compact: Boolean=false) {
    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(10.dp)) {
        Surface(shape=RoundedCornerShape(12.dp),color=MaterialTheme.colorScheme.primary,modifier=Modifier.size(if(compact)32.dp else 38.dp)) {
            Box(contentAlignment=Alignment.Center) {Glyph(KosherSymbols.Logo,null,if(compact)23 else 28,MaterialTheme.colorScheme.onPrimary)}
        }
        Text("JHub",fontSize=if(compact)20.sp else 23.sp,fontWeight=FontWeight.Bold,letterSpacing=(-0.8).sp)
    }
}
@Composable private fun Sidebar(route: Route,catalog: Catalog,navigate:(Route)->Unit,overlay:(String)->Unit) {
    Column(Modifier.width(208.dp).fillMaxHeight().padding(horizontal=20.dp,vertical=26.dp)) {
        Box(Modifier.clickable {navigate(Route())}.padding(bottom=40.dp)) {Brand()}
        Text("LIBRARY",style=MaterialTheme.typography.labelSmall,letterSpacing=2.sp,color=MaterialTheme.colorScheme.onSurfaceVariant,modifier=Modifier.padding(start=14.dp,bottom=16.dp))
        sections.forEach { section ->
            val selected=activeSection(route.section)==section
            val count=sectionCount(catalog,section)
            Surface(onClick={navigate(Route(section))},shape=RoundedCornerShape(18.dp),color=if(selected)MaterialTheme.colorScheme.primaryContainer else Color.Transparent,modifier=Modifier.fillMaxWidth().padding(bottom=8.dp)) {
                Row(Modifier.padding(horizontal=14.dp,vertical=15.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(13.dp)) {
                    Glyph(symbol(section),null,tint=if(selected)MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(title(section),style=MaterialTheme.typography.labelLarge,modifier=Modifier.weight(1f),fontWeight=if(selected)FontWeight.Bold else FontWeight.Medium)
                    if(count>0) Text("$count",style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Spacer(Modifier.weight(1f))
        FilledTonalButton(onClick={navigate(Route("contribute"))},modifier=Modifier.fillMaxWidth().padding(bottom=16.dp)) {
            Glyph(KosherSymbols.Github,null,18);Spacer(Modifier.width(8.dp));Text("Contribute")
        }
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceEvenly) {
            Action(KosherSymbols.Github,"GitHub source") {open(repository)}
            Action(KosherSymbols.Mail,"Contact") {overlay("contact")}
            Action(KosherSymbols.Coffee,"Buy me a coffee") {overlay("coffee")}
        }
    }
}
@Composable private fun Header(route: Route, compact:Boolean,dark:Boolean,toggle:()->Unit,back:()->Unit,overlay:(String)->Unit) {
    var menu by remember {mutableStateOf(false)}
    Row(Modifier.fillMaxWidth().height(if(compact)68.dp else 80.dp).padding(horizontal=if(compact)12.dp else 30.dp),verticalAlignment=Alignment.CenterVertically) {
        if(route.section!="home" || route.id.isNotEmpty()) {Action(KosherSymbols.Back,"Back to ${title(route.parent.section)}",back);Spacer(Modifier.width(8.dp))}
        if(compact && route.section=="home") Brand(true)
        else Text(title(route.section),style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.SemiBold)
        Spacer(Modifier.weight(1f))
        Action(if(dark)KosherSymbols.Sun else KosherSymbols.Moon,if(dark)"Light theme" else "Dark theme",toggle)
        if(compact) Box {
            Action(KosherSymbols.More,"More") {menu=true}
            DropdownMenu(expanded=menu,onDismissRequest={menu=false}) {
                DropdownMenuItem(text={Text("Contribute")},leadingIcon={Glyph(KosherSymbols.Github,null)},onClick={menu=false;go(Route("contribute"))})
                DropdownMenuItem(text={Text("Source")},leadingIcon={Glyph(KosherSymbols.Github,null)},onClick={menu=false;open(repository)})
                DropdownMenuItem(text={Text("Contact")},leadingIcon={Glyph(KosherSymbols.Mail,null)},onClick={menu=false;overlay("contact")})
                DropdownMenuItem(text={Text("Buy me a coffee")},leadingIcon={Glyph(KosherSymbols.Coffee,null)},onClick={menu=false;overlay("coffee")})
            }
        }
    }
}
@Composable private fun BottomNavigation(route:Route,navigate:(Route)->Unit) {
    NavigationBar(containerColor=MaterialTheme.colorScheme.surfaceContainerLow,tonalElevation=0.dp) {
        sections.forEach { section -> NavigationBarItem(selected=activeSection(route.section)==section,onClick={navigate(Route(section))},icon={Glyph(symbol(section),null)},label={Text(title(section))}) }
    }
}

@Composable private fun Home(catalog:Catalog,compact:Boolean) {
    LazyColumn(Modifier.fillMaxSize(),contentPadding=PaddingValues(start=if(compact)20.dp else 36.dp,end=if(compact)20.dp else 36.dp,bottom=28.dp),verticalArrangement=Arrangement.spacedBy(24.dp)) {
        item {
            Column(verticalArrangement=Arrangement.spacedBy(8.dp)) {
                Text("Your phone. Your way.",style=if(compact)MaterialTheme.typography.headlineLarge else MaterialTheme.typography.displaySmall,fontWeight=FontWeight.Bold,letterSpacing=(-1.1).sp)
                Text("Phones, ROMs, guides & tools.",style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        item {
            Column(verticalArrangement=Arrangement.spacedBy(12.dp)) {
                sections.chunked(2).forEach { row ->
                    Row(horizontalArrangement=Arrangement.spacedBy(12.dp)) {row.forEach {section ->CategoryTile(section,catalog,Modifier.weight(1f),compact)}}
                }
            }
        }
        item {SectionHeading("Phones",{go(Route("phones"))})}
        item {catalog.devices.find {it.id=="f21-pro"}?.let {FeaturedPhoneTile(it,compact)}}
        item {
            Column(verticalArrangement=Arrangement.spacedBy(16.dp)) {
                listOf("roms","guides").forEach {section ->
                    sectionResources(catalog,section).sortedBy {if(it.resource.hosted())0 else 1}.firstOrNull()?.let {reference ->
                        Column(verticalArrangement=Arrangement.spacedBy(12.dp)) {SectionHeading(title(section),{go(Route(section))});SectionResourceTile(reference,section)}
                    }
                }
            }
        }
        item {SectionHeading("Tools",{go(Route("tools"))})}
        item {
            val top=catalog.apps.filter {it.status=="mirrored"}.take(2).ifEmpty{catalog.apps.take(2)}
            Column(verticalArrangement=Arrangement.spacedBy(10.dp)) {top.forEach{AppTile(it)}}
        }
        item { Row(horizontalArrangement=Arrangement.spacedBy(12.dp)) {
            TextButton(onClick={go(Route("contribute"))}) {Glyph(KosherSymbols.Github,null,18);Spacer(Modifier.width(8.dp));Text("Contribute")}
            TextButton(onClick={open("llms.txt")}) {Glyph(KosherSymbols.Code,null,18);Spacer(Modifier.width(8.dp));Text("For agents")}
        } }
    }
}

@Composable private fun Contribute(compact:Boolean) {
    DetailLayout(compact) {
        IconTile(KosherSymbols.Github,56)
        Text("Make JHub better.",style=MaterialTheme.typography.headlineMedium,fontWeight=FontWeight.Bold)
        Text("Add a phone, share resources, or improve the site.",style=MaterialTheme.typography.bodyLarge)
        val options=listOf(Triple("phone","Phone",KosherSymbols.Phone),Triple("batch","Apps & ROMs",KosherSymbols.Apps),Triple("batch","Guides & tools",KosherSymbols.Document),Triple("site-improvement","Website",KosherSymbols.Code))
        options.chunked(2).forEach { row ->
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(12.dp)) { row.forEach { (template,label,icon) ->
                Card(onClick={open("$repository/issues/new?template=$template.yml")},shape=RoundedCornerShape(24.dp),modifier=Modifier.weight(1f),colors=CardDefaults.cardColors(containerColor=MaterialTheme.colorScheme.primaryContainer)) {
                    Column(Modifier.padding(20.dp).heightIn(min=94.dp),verticalArrangement=Arrangement.SpaceBetween) {
                        Glyph(icon,null,28,MaterialTheme.colorScheme.onPrimaryContainer)
                        Text(label,style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.SemiBold,color=MaterialTheme.colorScheme.onPrimaryContainer)
                    }
                }
            } }
        }
        Text("Several additions? Send one batch, or ask your agent to prepare the issue.",style=MaterialTheme.typography.bodyMedium)
        Text("Automatic checks → maintainer approval → publication. ROM additions also have a 24-hour waiting period.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        Text("A GitHub account is needed to submit. Browsing and downloading stay open to everyone.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        TextButton(onClick={open("$repository/blob/main/CONTRIBUTING.md")}) {Glyph(KosherSymbols.Code,null,18);Spacer(Modifier.width(8.dp));Text("Contribution guide & batch format")}
        TextButton(onClick={open("$repository/issues")}) {Glyph(KosherSymbols.Github,null,18);Spacer(Modifier.width(8.dp));Text("Track proposals")}
    }
}

@Composable private fun CategoryTile(section:String,catalog:Catalog,modifier:Modifier,compact:Boolean) {
    val count=sectionCount(catalog,section)
    Card(onClick={go(Route(section))},modifier=modifier,colors=CardDefaults.cardColors(containerColor=MaterialTheme.colorScheme.primaryContainer),shape=RoundedCornerShape(if(compact)24.dp else 28.dp)) {
        Column(Modifier.padding(if(compact)16.dp else 24.dp).height(if(compact)80.dp else 94.dp),verticalArrangement=Arrangement.SpaceBetween) {
            Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween,verticalAlignment=Alignment.CenterVertically) {Glyph(symbol(section),null,if(compact)26 else 32,MaterialTheme.colorScheme.onPrimaryContainer);if(!compact)Glyph(KosherSymbols.Forward,null,tint=MaterialTheme.colorScheme.onPrimaryContainer)}
            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.Bottom,horizontalArrangement=Arrangement.SpaceBetween) {Text(title(section),style=if(compact)MaterialTheme.typography.titleSmall else MaterialTheme.typography.titleLarge,color=MaterialTheme.colorScheme.onPrimaryContainer);Text("$count",style=if(compact)MaterialTheme.typography.titleSmall else MaterialTheme.typography.titleLarge,color=MaterialTheme.colorScheme.onPrimaryContainer)}
        }
    }
}
@Composable private fun SectionHeading(label:String,click:()->Unit) {Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {Text(label,style=MaterialTheme.typography.titleLarge,fontWeight=FontWeight.Bold,modifier=Modifier.weight(1f));Action(KosherSymbols.Forward,"All $label",click)}}

@Composable private fun Directory(section:String,catalog:Catalog,compact:Boolean,query:String,filter:String,search:(String)->Unit,select:(String)->Unit,gridState:LazyGridState) {
    if(section=="phones") { PhoneDirectory(catalog,compact,query,filter,search,select,gridState); return }
    Column(Modifier.fillMaxSize().padding(horizontal=if(compact)20.dp else 36.dp)) {
        if(!compact) Text(title(section),style=MaterialTheme.typography.displaySmall,fontWeight=FontWeight.Bold,modifier=Modifier.padding(bottom=20.dp))
        OutlinedTextField(value=query,onValueChange=search,placeholder={Text("Search")},leadingIcon={Glyph(KosherSymbols.Search,null)},trailingIcon={if(query.isNotEmpty())Action(KosherSymbols.Close,"Clear search"){search("")}},singleLine=true,shape=RoundedCornerShape(20.dp),modifier=Modifier.fillMaxWidth().heightIn(min=56.dp).semantics {contentDescription="Search ${title(section)}"},colors=OutlinedTextFieldDefaults.colors(unfocusedBorderColor=MaterialTheme.colorScheme.outlineVariant))
        val options=when(section) {
            "phones" -> listOf("all" to "All","bar" to "Bar","flip" to "Flip","touch" to "Touch")
            "tools" -> listOf("downloads" to "Downloads","apps" to "Apps","all" to "All","hosted" to "Hosted")
            "apps" -> listOf("all" to "All","hosted" to "Hosted","jtech" to "JTech","cfop" to "CFOP")
            "roms" -> listOf("all" to "All","hosted" to "Hosted")
            else -> emptyList()
        }
        if(options.isNotEmpty()) Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical=12.dp),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            options.forEach{(id,label)->FilterChip(selected=filter==id,onClick={select(id)},label={Text(label)},leadingIcon=if(filter==id){{Glyph(KosherSymbols.Check,null,16)}}else null)}
        } else Spacer(Modifier.height(16.dp))
        run {
            val apps=sectionApps(catalog,section).filter {
                section!="tools" || filter!="downloads"
            }.filter { (filter!="hosted"||it.status=="mirrored")&&(filter!="cfop"||it.id.startsWith("cfop-"))&&(filter!="jtech"||it.source=="JTech Forums")&&(it.name+it.category).contains(query,true) }
            val resources=if(section=="apps"||(section=="tools"&&filter=="apps"))emptyList() else sectionResources(catalog,section).filter {(filter!="hosted"||it.resource.hosted())&&(it.device.name+it.resource.title).contains(query,true)}
            val entries=if(section=="apps"||(section=="tools"&&filter=="apps"))emptyList() else sectionEntries(catalog,section).filter { entry ->
                val hasDownload = entry.downloadUrl.isNotBlank() || entry.downloadParts.isNotEmpty()
                val hosted = entry.downloadParts.isNotEmpty() || entry.downloadUrl.startsWith("$repository/releases/download/") || entry.downloadUrl.startsWith("downloads/")
                val matchesFilter = section!="tools" || when(filter) { "downloads" -> hasDownload; "hosted" -> hosted; else -> true }
                matchesFilter && (entry.title+entry.summary+entry.body).contains(query,true)
            }
            if(apps.isEmpty()&&resources.isEmpty()&&entries.isEmpty()) {
                EmptyState(symbol(section),if(query.isNotEmpty()||filter!="all")"No results" else when(section){"filters"->"No filters yet";"reviews"->"No reviews yet";else->"No content yet"})
            } else LazyVerticalGrid(state=gridState,columns=GridCells.Adaptive(if(compact)300.dp else 330.dp),contentPadding=PaddingValues(bottom=24.dp),verticalArrangement=Arrangement.spacedBy(12.dp),horizontalArrangement=Arrangement.spacedBy(16.dp)) {
                items(apps,key={"app:${it.id}"}){AppTile(it)}
                items(resources,key={"resource:${it.routeKey}"}){SectionResourceTile(it,section)}
                items(entries,key={"entry:${it.id}"}){EntryTile(it)}
            }
        }
    }
}
@Composable private fun SectionResourceTile(reference:SectionResource,section:String) {
    Card(onClick={go(Route(section,reference.device.id,reference.resourceIndex))},shape=RoundedCornerShape(22.dp),colors=CardDefaults.cardColors(containerColor=MaterialTheme.colorScheme.surfaceContainerLow),modifier=Modifier.fillMaxWidth().heightIn(min=100.dp)) {
        Row(Modifier.padding(18.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(14.dp)) {
            IconTile(symbol(section))
            Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(5.dp)) {Text(reference.resource.title,style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.SemiBold,maxLines=2,overflow=TextOverflow.Ellipsis);Text(reference.device.name,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)}
            Glyph(if(reference.resource.hosted())KosherSymbols.Download else KosherSymbols.Chevron,null,20,MaterialTheme.colorScheme.primary)
        }
    }
}
@Composable private fun EntryTile(entry:ContentEntry) {
    Card(onClick={go(Route(entry.section,entry.id,entry=true))},shape=RoundedCornerShape(22.dp),colors=CardDefaults.cardColors(containerColor=MaterialTheme.colorScheme.surfaceContainerLow),modifier=Modifier.fillMaxWidth().heightIn(min=100.dp)) {
        Row(Modifier.padding(18.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(14.dp)) {
            IconTile(symbol(entry.section));Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(5.dp)){Text(entry.title,style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.SemiBold);if(entry.summary.isNotEmpty())Text(entry.summary,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant,maxLines=2,overflow=TextOverflow.Ellipsis)};Glyph(KosherSymbols.Chevron,null,20)
        }
    }
}
@Composable private fun EntryDetail(entry:ContentEntry,catalog:Catalog,compact:Boolean) {
    DetailLayout(compact) {
        Glyph(symbol(entry.section),null,44,MaterialTheme.colorScheme.primary)
        Text(entry.title,style=MaterialTheme.typography.headlineMedium,fontWeight=FontWeight.Bold)
        if(entry.summary.isNotEmpty())Text(entry.summary,style=MaterialTheme.typography.bodyLarge)
        if(entry.body.isNotEmpty())SelectionContainer{Text(entry.body)}
        if(entry.downloadUrl.isNotBlank() || entry.downloadParts.isNotEmpty()) DownloadBlock(entry.title,entry.downloadUrl,entry.bytes,entry.sha256,entry.downloadParts)
        (entry.deviceIds+entry.deviceId).filter(String::isNotBlank).distinct().forEach { id ->catalog.devices.find{it.id==id}?.let{device->FilledTonalButton(onClick={go(Route("phones",device.id))}){Glyph(KosherSymbols.Phone,null);Spacer(Modifier.width(8.dp));Text(device.name)}} }
        SourceStatus(entry.downloadUrl.ifBlank{entry.url})
        if(entry.license.isNotBlank())Text(entry.license,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        if(entry.notes.isNotBlank() && entry.notes!=entry.body)Text(entry.notes,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        if(entry.url.isNotEmpty())TextButton(onClick={open(entry.url)}){Glyph(KosherSymbols.External,null);Spacer(Modifier.width(8.dp));Text("Original source")}
        if(entry.source.isNotEmpty())Text(entry.source,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
@Composable private fun IconTile(icon:SymbolPath,size:Int=48) {Surface(shape=RoundedCornerShape(16.dp),color=MaterialTheme.colorScheme.primaryContainer,modifier=Modifier.size(size.dp)){Box(contentAlignment=Alignment.Center){Glyph(icon,null,24,MaterialTheme.colorScheme.onPrimaryContainer)}}}

@Composable private fun AppLogo(app: AppRecord, size: Int = 48) {
    val resource = when (app.id) {
        "simple-keyboard" -> Res.drawable.app_simple_keyboard
        "fossify-calculator" -> Res.drawable.app_fossify_calculator
        "cfop-bezeq" -> Res.drawable.app_bezeq
        "cfop-bit" -> Res.drawable.app_bit
        "cfop-egg" -> Res.drawable.app_egg
        "cfop-hopon" -> Res.drawable.app_hopon
        "cfop-meld" -> Res.drawable.app_meld
        "cfop-metrolist" -> Res.drawable.app_metrolist
        "cfop-mizrahi" -> Res.drawable.app_mizrahi
        "cfop-osmand" -> Res.drawable.app_osmand
        "cfop-sealplus" -> Res.drawable.app_sealplus
        "cfop-spotify" -> Res.drawable.app_spotify
        "cfop-termux" -> Res.drawable.app_termux
        "cfop-waze" -> Res.drawable.app_waze
        "cfop-whatsapp" -> Res.drawable.app_whatsapp
        "cfop-yahav" -> Res.drawable.app_yahav
        else -> null
    }
    if (resource == null) IconTile(KosherSymbols.Apps,size) else Image(
        painter = painterResource(resource),
        contentDescription = null,
        modifier = Modifier.size(size.dp).clip(RoundedCornerShape((size / 3).dp)),
        colorFilter = ColorFilter.colorMatrix(remember { ColorMatrix().apply { setToSaturation(0f) } })
    )
}

@Composable private fun AppTile(app:AppRecord) {
    Card(onClick={go(Route("apps",app.id))},shape=RoundedCornerShape(22.dp),colors=CardDefaults.cardColors(containerColor=MaterialTheme.colorScheme.surfaceContainerLow),modifier=Modifier.fillMaxWidth().heightIn(min=100.dp)) {
        Row(Modifier.padding(18.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(14.dp)) {
            AppLogo(app)
            Column(Modifier.weight(1f),verticalArrangement=Arrangement.spacedBy(5.dp)) {
                Text(app.name,style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.SemiBold,maxLines=2,overflow=TextOverflow.Ellipsis)
                Text(app.category,style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant,maxLines=1,overflow=TextOverflow.Ellipsis)
            }
            Glyph(if(app.status=="mirrored")KosherSymbols.Download else KosherSymbols.Chevron,null,20,MaterialTheme.colorScheme.primary)
        }
    }
}
private fun phoneResourceCount(device:Device,section:String):Int = device.resources
    .filter { resourceSection(it)?.key==section }.distinctBy { it.url.ifBlank {it.mirrorUrl}.ifBlank {it.title} }.size

@Composable private fun PhoneDirectory(catalog:Catalog,compact:Boolean,query:String,filter:String,search:(String)->Unit,select:(String)->Unit,gridState:LazyGridState) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val columns=if(maxWidth<660.dp)2 else 3
        val side=if(compact)20.dp else 36.dp
        val cellWidth=(maxWidth-side*2-14.dp*(columns-1))/columns
        val imageWidth=cellWidth-14.dp
        val galleryHeight=(if(imageWidth<205.dp)160.dp else if(imageWidth<285.dp)190.dp else 218.dp)+148.dp
        val devices=catalog.devices.sortedBy { if(it.id=="f21-pro")0 else 1 }.filter { (filter=="all"||it.form==filter) && (it.name+it.brand).contains(query,true) }
        val feature=filter=="all" && query.isBlank()
        LazyVerticalGrid(state=gridState,columns=GridCells.Fixed(columns),contentPadding=PaddingValues(start=side,end=side,top=12.dp,bottom=28.dp),verticalArrangement=Arrangement.spacedBy(14.dp),horizontalArrangement=Arrangement.spacedBy(14.dp)) {
            item(key="phone-heading",span={GridItemSpan(maxLineSpan)}) {
                Column(Modifier.padding(bottom=8.dp),verticalArrangement=Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(14.dp)) {
                        Text("Phones",style=if(compact)MaterialTheme.typography.headlineLarge else MaterialTheme.typography.displaySmall,fontWeight=FontWeight.Bold,letterSpacing=(-1.3).sp)
                        Meta("${catalog.devices.size}")
                    }
                    Text("Your device. Everything it needs.",style=MaterialTheme.typography.bodyMedium,color=MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            item(key="phone-search",span={GridItemSpan(maxLineSpan)}) {
                OutlinedTextField(value=query,onValueChange=search,placeholder={Text("Find a phone")},leadingIcon={Glyph(KosherSymbols.Search,null)},trailingIcon={if(query.isNotEmpty())Action(KosherSymbols.Close,"Clear search"){search("")}},singleLine=true,shape=RoundedCornerShape(20.dp),modifier=Modifier.fillMaxWidth().heightIn(min=56.dp).semantics{contentDescription="Search Phones"},colors=OutlinedTextFieldDefaults.colors(unfocusedBorderColor=Color.Transparent,focusedBorderColor=MaterialTheme.colorScheme.primary,unfocusedContainerColor=MaterialTheme.colorScheme.surfaceContainerHigh,focusedContainerColor=MaterialTheme.colorScheme.surfaceContainerHigh))
            }
            item(key="phone-types",span={GridItemSpan(maxLineSpan)}) {
                Row(Modifier.horizontalScroll(rememberScrollState()).padding(bottom=8.dp),horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    listOf("all" to "All phones","bar" to "Bar","flip" to "Flip","touch" to "Touch").forEach { (value,label) ->
                        FilterChip(selected=filter==value,onClick={select(value)},label={Text(label)},leadingIcon=if(filter==value){{Glyph(KosherSymbols.Check,null,16)}}else null)
                    }
                }
            }
            devices.forEach { device ->
                val featured=feature && device.id=="f21-pro"
                item(key=device.id,span={GridItemSpan(if(featured)minOf(2,maxLineSpan)else 1)}) {
                    if(featured)FeaturedPhoneTile(device,compact,galleryHeight=if(columns==3)galleryHeight else null) else PhoneTile(device,compact)
                }
            }
            if(devices.isEmpty())item(key="no-phones",span={GridItemSpan(maxLineSpan)}) {Box(Modifier.fillMaxWidth().height(180.dp),contentAlignment=Alignment.Center){Text("No phones found",color=MaterialTheme.colorScheme.onSurfaceVariant)}}
        }
    }
}

@Composable private fun PhoneCounts(device:Device,tint:Color=MaterialTheme.colorScheme.onSurfaceVariant) {
    val roms=phoneResourceCount(device,"roms")
    val guides=phoneResourceCount(device,"guides")
    Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
        Row(Modifier.clearAndSetSemantics {contentDescription="$roms ROMs"},verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(4.dp)) {Glyph(KosherSymbols.Firmware,null,16,tint);Text("$roms",style=MaterialTheme.typography.bodySmall,color=tint)}
        Row(Modifier.clearAndSetSemantics {contentDescription="$guides guides"},verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(4.dp)) {Glyph(KosherSymbols.Document,null,16,tint);Text("$guides",style=MaterialTheme.typography.bodySmall,color=tint)}
    }
}

@Composable private fun PhoneTile(device:Device,compact:Boolean,modifier:Modifier=Modifier) {
    Card(onClick={go(Route("phones",device.id))},shape=RoundedCornerShape(26.dp),colors=CardDefaults.cardColors(containerColor=MaterialTheme.colorScheme.surfaceContainerLow),modifier=modifier.fillMaxWidth()) {
        BoxWithConstraints(Modifier.fillMaxWidth().padding(7.dp)) {
            val stageHeight=if(maxWidth<205.dp)160.dp else if(maxWidth<285.dp)190.dp else 218.dp
            DeviceVisual(device,Modifier.fillMaxWidth().height(stageHeight))
            Surface(shape=RoundedCornerShape(8.dp),color=MaterialTheme.colorScheme.surfaceContainerLow,modifier=Modifier.padding(10.dp)) {Text(deviceFormLabel(device),Modifier.padding(horizontal=7.dp,vertical=4.dp),style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)}
        }
        Column(Modifier.fillMaxWidth().padding(start=16.dp,end=16.dp,top=10.dp,bottom=16.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
            Text(device.brand.uppercase(),style=MaterialTheme.typography.labelSmall,letterSpacing=1.2.sp,color=MaterialTheme.colorScheme.onSurfaceVariant)
            Text(deviceLabel(device),style=MaterialTheme.typography.titleMedium,fontWeight=FontWeight.SemiBold,maxLines=2,overflow=TextOverflow.Ellipsis,modifier=Modifier.heightIn(min=48.dp))
            if(deviceVariant(device).isNotBlank() || device.subtitle.isNotBlank())Text(deviceVariant(device).ifBlank{device.subtitle},style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant,maxLines=2,overflow=TextOverflow.Ellipsis)
            Row(Modifier.fillMaxWidth().padding(top=3.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.SpaceBetween) {
                PhoneCounts(device)
                Surface(shape=RoundedCornerShape(50),color=MaterialTheme.colorScheme.surfaceContainerHigh,modifier=Modifier.size(29.dp)) {Box(contentAlignment=Alignment.Center){Glyph(KosherSymbols.Chevron,null,18,MaterialTheme.colorScheme.primary)}}
            }
        }
    }
}

@Composable private fun FeaturedPhoneTile(device:Device,compact:Boolean,modifier:Modifier=Modifier,galleryHeight:Dp?=null) {
    val colors=MaterialTheme.colorScheme
    Card(onClick={go(Route("phones",device.id))},shape=RoundedCornerShape(28.dp),colors=CardDefaults.cardColors(containerColor=colors.primaryContainer),modifier=modifier.fillMaxWidth()) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val narrow=maxWidth<440.dp
            val height=galleryHeight ?: if(narrow)258.dp else 328.dp
            Row(Modifier.fillMaxWidth().height(height),verticalAlignment=Alignment.CenterVertically) {
                Column(Modifier.weight(if(narrow).48f else .43f).fillMaxHeight().padding(start=if(narrow)21.dp else 28.dp,end=8.dp,top=24.dp,bottom=24.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
                    Text(device.brand.uppercase(),style=MaterialTheme.typography.labelSmall,letterSpacing=1.3.sp,color=colors.onPrimaryContainer.copy(alpha=.7f))
                    Text(deviceLabel(device),fontSize=if(narrow)28.sp else 34.sp,lineHeight=if(narrow)32.sp else 38.sp,fontWeight=FontWeight.SemiBold,letterSpacing=(-1).sp,color=colors.onPrimaryContainer)
                    Spacer(Modifier.weight(1f))
                    PhoneCounts(device,colors.onPrimaryContainer.copy(alpha=.75f))
                    Surface(shape=RoundedCornerShape(13.dp),color=colors.primary,contentColor=colors.onPrimary) {Row(Modifier.padding(horizontal=12.dp,vertical=10.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)){Text("Explore",style=MaterialTheme.typography.labelLarge);Glyph(KosherSymbols.Chevron,null,18)}}
                }
                DeviceVisual(device,Modifier.weight(if(narrow).52f else .57f).fillMaxHeight(),featured=true)
            }
        }
    }
}

@Composable private fun AppDetail(app:AppRecord,compact:Boolean,info:()->Unit) {
    DetailLayout(compact) {
        Row(verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(18.dp)) {AppLogo(app,64);Column(Modifier.weight(1f)){Text(app.name,style=MaterialTheme.typography.headlineMedium,fontWeight=FontWeight.Bold);Text(app.category,color=MaterialTheme.colorScheme.onSurfaceVariant)};Action(KosherSymbols.Info,"Source and license",info)}
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {Meta(app.version.ifBlank{"Release"});Meta(if(app.status=="mirrored")"Hosted" else "Community");if(app.bytes>0)Meta("${kotlin.math.round(app.bytes / 100_000.0) / 10} MB")}
        if(app.downloadUrl.isNotEmpty()) Button(onClick={open(app.downloadUrl)},contentPadding=PaddingValues(horizontal=24.dp,vertical=16.dp),shape=RoundedCornerShape(20.dp)) {Glyph(KosherSymbols.Download,null);Spacer(Modifier.width(10.dp));Text(if(app.downloadKind=="zip")"Download ZIP" else "Download APK");if(app.status!="mirrored"){Spacer(Modifier.width(10.dp));Glyph(KosherSymbols.External,null,16)}}
        if(app.status!="mirrored") Text(if(app.downloadUrl.isEmpty())"File not hosted yet" else "Hosted by ${if(app.id.startsWith("cfop-"))"CFOP" else "the original project"}",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        SourceStatus(app.originalDownloadUrl.ifBlank{app.downloadUrl})
        Text(app.description,style=MaterialTheme.typography.bodyLarge)
        if(app.source in setOf("JTech Forums","GitHub contributions") && app.notes.isNotBlank()) {
            var expanded by remember(app.id) { mutableStateOf(false) }
            FilledTonalButton(onClick={expanded=!expanded}) {Glyph(KosherSymbols.Document,null);Spacer(Modifier.width(8.dp));Text(if(expanded)"Hide setup notes" else "Setup & compatibility")}
            if(expanded) SelectionContainer {Text(app.notes,style=MaterialTheme.typography.bodyMedium)}
        }
        if(app.sourceArchive.isNotEmpty()) FilledTonalButton(onClick={open(app.sourceArchive)}) {Glyph(KosherSymbols.Code,null);Spacer(Modifier.width(8.dp));Text("Source archive")}
        HorizontalDivider(color=MaterialTheme.colorScheme.outlineVariant)
        TextButton(onClick={open(contributionUrl("app","entry" to app.id,"name" to app.name,"title" to "[App] Update ${app.name}"))}) {Glyph(KosherSymbols.Github,null,18);Spacer(Modifier.width(8.dp));Text("Suggest an update")}
        Text("Check device compatibility and permissions before installing.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
@Composable private fun PhoneDetail(device:Device,section:String,compact:Boolean,entries:List<ContentEntry>) {
    DetailLayout(compact) {
        DeviceVisual(device,Modifier.fillMaxWidth().height(if(compact)260.dp else 320.dp),featured=device.id=="f21-pro")
        Text(device.brand.uppercase(),color=MaterialTheme.colorScheme.onSurfaceVariant,style=MaterialTheme.typography.labelMedium,letterSpacing=1.3.sp)
        Text(deviceLabel(device),style=MaterialTheme.typography.headlineMedium,fontWeight=FontWeight.Bold)
        Text(listOf(deviceVariant(device),if(section!="phones")title(section) else deviceFormLabel(device)).filter{it.isNotBlank()}.joinToString(" · "),color=MaterialTheme.colorScheme.onSurfaceVariant)
        if(device.subtitle.isNotBlank())Text(device.subtitle,style=MaterialTheme.typography.titleMedium)
        if(section=="phones")Text(device.description,style=MaterialTheme.typography.bodyLarge)
        val resources=device.resources.withIndex().filter{section=="phones"||resourceSection(it.value)?.key==section}
        resources.forEach{(index,r)->
            Card(onClick={go(Route(section,device.id,index))},shape=RoundedCornerShape(20.dp),colors=CardDefaults.cardColors(containerColor=MaterialTheme.colorScheme.surfaceContainerLow),modifier=Modifier.fillMaxWidth()) {Row(Modifier.padding(18.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(14.dp)) {Glyph(symbol(resourceSection(r)?.key ?: "guides"),null);Column(Modifier.weight(1f)){Text(r.title,fontWeight=FontWeight.Medium);Text(if(r.hosted())"Hosted" else title(resourceSection(r)?.key ?: "guides"),style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)};Glyph(KosherSymbols.Chevron,null,20)}}
        }
        if(resources.isEmpty())Text("No files yet.",color=MaterialTheme.colorScheme.onSurfaceVariant)
        entries.filter { (it.deviceIds+it.deviceId).contains(device.id) && (section=="phones" || it.section==section) }.forEach { EntryTile(it) }
        TextButton(onClick={go(Route("contribute"))}) {Glyph(KosherSymbols.Github,null,18);Spacer(Modifier.width(8.dp));Text("Add or update a resource")}
        if(section=="roms")Text("Match the exact model. Back up before flashing.",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
@Composable private fun ResourceDetail(device:Device,index:Int,compact:Boolean) {
    val r=device.resources.getOrNull(index)
    if(r==null){EmptyState(KosherSymbols.Search,"Not found");return}
    val section=resourceSection(r)?.key ?: "guides"
    DetailLayout(compact) {
        Glyph(symbol(section),null,44,MaterialTheme.colorScheme.primary)
        Text(r.title,style=MaterialTheme.typography.headlineMedium,fontWeight=FontWeight.Bold)
        Text(device.name,color=MaterialTheme.colorScheme.onSurfaceVariant)
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)){Meta(title(section));Meta(if(r.hosted())"Hosted" else "Source reference")}
        DownloadBlock(r.title,r.mirrorUrl.ifEmpty{r.url},r.bytes,r.sha256,r.downloadParts)
        SourceStatus(r.url)
        if(section=="roms")TextButton(onClick={open(contributionUrl("rom","device" to device.id,"existing_rom" to r.url,"name" to r.title,"title" to "[ROM] Update ${r.title}"))}) {Glyph(KosherSymbols.Github,null,18);Spacer(Modifier.width(8.dp));Text("Suggest an update")}
        Text("Source: ${r.source}",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
        if(r.notes.isNotBlank())SelectionContainer{Text(r.notes,style=MaterialTheme.typography.bodyMedium)}
        if(r.sourceUrl.isNotBlank())TextButton(onClick={open(r.sourceUrl)}) {Glyph(KosherSymbols.Document,null,18);Spacer(Modifier.width(8.dp));Text("Source & license")}
        if(section=="roms")Text("Exact hardware revision required. Back up before flashing.",style=MaterialTheme.typography.bodyMedium)
    }
}
@Composable private fun DetailLayout(compact:Boolean,body:@Composable ColumnScope.()->Unit) {
    Box(Modifier.fillMaxSize(),contentAlignment=Alignment.TopCenter){Column(Modifier.widthIn(max=800.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal=if(compact)22.dp else 36.dp,vertical=if(compact)12.dp else 26.dp),verticalArrangement=Arrangement.spacedBy(24.dp),content=body)}
}
@Composable private fun Meta(text:String){Surface(shape=RoundedCornerShape(10.dp),color=MaterialTheme.colorScheme.surfaceContainerHigh){Text(text,Modifier.padding(horizontal=10.dp,vertical=6.dp),style=MaterialTheme.typography.labelSmall,color=MaterialTheme.colorScheme.onSurfaceVariant)}}
private fun fileSize(bytes:Long):String = when {
    bytes>=1_000_000_000 -> "${kotlin.math.round(bytes/100_000_000.0)/10} GB"
    bytes>=1_000_000 -> "${kotlin.math.round(bytes/100_000.0)/10} MB"
    bytes>=1_000 -> "${kotlin.math.round(bytes/100.0)/10} KB"
    else -> "$bytes bytes"
}
@Composable private fun SourceStatus(url:String) {
    val state=sourceLinkStates[url] ?: return
    val message=when(state.status) {
        "missing" -> "Original source not found"
        "blocked" -> "Source blocks automated checks"
        "needs-access" -> "Source may require access"
        "rate-limited" -> "Source is limiting automated checks"
        "temporary-error" -> "Source temporarily unavailable"
        else -> return
    }
    Surface(shape=RoundedCornerShape(16.dp),color=MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(Modifier.padding(14.dp),horizontalArrangement=Arrangement.spacedBy(10.dp)) {
            Glyph(KosherSymbols.Info,null,18,MaterialTheme.colorScheme.primary)
            Text(message+state.checkedAt.takeIf{it.length>=10}?.let{" · ${it.take(10)}"}.orEmpty(),style=MaterialTheme.typography.bodySmall)
        }
    }
}
@Composable private fun DownloadBlock(name:String,url:String,bytes:Long,hash:String,parts:List<DownloadPart>) {
    if(bytes>0)Meta(fileSize(bytes))
    if(parts.isEmpty()) {
        if(url.isNotBlank()) {
            val hosted=url.startsWith("downloads/") || url.startsWith("$repository/releases/download/")
            Button(onClick={open(url)},shape=RoundedCornerShape(20.dp),contentPadding=PaddingValues(20.dp,16.dp)) {
                Glyph(if(hosted)KosherSymbols.Download else KosherSymbols.External,null);Spacer(Modifier.width(10.dp));Text(if(hosted)"Download" else "Open original source")
            }
        }
    } else {
        Text("Download all ${parts.size} parts",style=MaterialTheme.typography.titleMedium)
        parts.forEachIndexed { index,part ->
            FilledTonalButton(onClick={open(part.url)},modifier=Modifier.fillMaxWidth()) {Glyph(KosherSymbols.Download,null,18);Spacer(Modifier.width(10.dp));Text("Part ${index+1} · ${fileSize(part.bytes)}")}
        }
        var windows by remember(name){mutableStateOf(false)}
        Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            FilterChip(selected=!windows,onClick={windows=false},label={Text("macOS / Linux")})
            FilterChip(selected=windows,onClick={windows=true},label={Text("Windows")})
        }
        val command=remember(name,parts,windows){runCatching{joinDownloadParts(name,parts,windows)}.getOrDefault("")}
        Text("Place every part in one folder, then run this there to restore the original file.",style=MaterialTheme.typography.bodySmall)
        if(command.isNotBlank()) {
            SelectionContainer{Text(command,style=MaterialTheme.typography.bodySmall,modifier=Modifier.fillMaxWidth())}
            val clipboard=LocalClipboardManager.current
            TextButton(onClick={clipboard.setText(AnnotatedString(command))}) {Glyph(KosherSymbols.Code,null,18);Spacer(Modifier.width(8.dp));Text("Copy command")}
        }
    }
    if(hash.isNotBlank())SelectionContainer{Text("SHA-256\n$hash",style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)}
}
@Composable private fun EmptyState(icon:SymbolPath,label:String,action:@Composable ()->Unit={}) {Column(Modifier.fillMaxSize().padding(24.dp),verticalArrangement=Arrangement.Center,horizontalAlignment=Alignment.CenterHorizontally){Glyph(icon,null,36,MaterialTheme.colorScheme.onSurfaceVariant);Spacer(Modifier.height(16.dp));Text(label,style=MaterialTheme.typography.titleMedium);Spacer(Modifier.height(12.dp));action()}}

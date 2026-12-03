fun joinDownloadParts(fileName: String, parts: List<DownloadPart>, windows: Boolean = false): String {
    fun checkName(name: String) = require(name.isNotBlank() && name !in setOf(".", "..") && name.none { it.isISOControl() || it == '/' || it == '\\' }) { "Use filenames without directories or control characters" }
    checkName(fileName)
    require(parts.size >= 2 && parts.map { it.name }.distinct().size == parts.size)
    parts.forEach { checkName(it.name) }
    fun shell(value: String) = "'" + value.replace("'", "'\"'\"'") + "'"
    fun powershell(value: String) = "'" + value.replace("'", "''") + "'"
    return if (!windows) "cat " + parts.joinToString(" ") { shell("./" + it.name) } + " > " + shell("./$fileName")
    else "\$jhubOutput = [IO.File]::Create(${powershell(fileName)}); try { foreach (\$jhubPart in @(${parts.joinToString(", ") { powershell(it.name) }})) { \$jhubInput = [IO.File]::OpenRead(\$jhubPart); try { \$jhubInput.CopyTo(\$jhubOutput) } finally { \$jhubInput.Dispose() } } } finally { \$jhubOutput.Dispose() }"
}

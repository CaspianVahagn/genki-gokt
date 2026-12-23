package genki.tui

// Compiler diagnostics in build logs. Spec: docs/spec/09-tui.md (Constraints: `file.kt:line:col` is highlighted).

// "error", "warning" or "" for a line of the form `<path>.kt:<line>:<col>: error: <text>` (a leading `e: ` / `w: ` of gokt is allowed).
fun diagnosticKind(line: String): String {
    val at = line.indexOf(".kt:")
    if (at < 0) return ""
    var i = at + 4
    // <line>:<col>: with at least one digit each
    for (part in 0 until 2) {
        val start = i
        while (i < line.length && line[i] >= '0' && line[i] <= '9') i++
        if (i == start || i >= line.length || line[i] != ':') return ""
        i++
    }
    val rest = line.substring(i).trimStart()
    if (rest.startsWith("error:")) return "error"
    if (rest.startsWith("warning:")) return "warning"
    return ""
}

// The line as drawn: an error location in the error colour (bold), a warning in the warning colour, any other line unchanged.
// The text is the same with or without colour, so it can be copied.
fun diagnosticLine(line: String): String {
    val kind = diagnosticKind(line)
    if (kind == "error") return text(line, style { fg(Palette.error); bold() })
    if (kind == "warning") return text(line, style { fg(Palette.warning) })
    return line
}

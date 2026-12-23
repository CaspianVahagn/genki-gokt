package genki.tui

import go.github.com.charmbracelet.x.ansi.strip
import go.os.setenv
import go.os.unsetenv
import kotlin.test.*

// The `file.kt:line:col` highlight of build logs (spec 09, Constraints).

@Test
fun diagnosticKindRecognisesLocationsOfErrorsAndWarnings() {
    assertEquals("error", diagnosticKind("src/main/kotlin/Pipeline.kt:12:5: error: Unresolved reference 'foo'."))
    assertEquals("error", diagnosticKind("e: /work/src/Pipeline.kt:3:1: error: boom"))
    assertEquals("warning", diagnosticKind("Pipeline.kt:7:20: warning: Condition is always 'false'."))
    assertEquals("", diagnosticKind("gokt: go.mod now requires x"))
    assertEquals("", diagnosticKind("Pipeline.kt:x:5: error: not numbers"))
    assertEquals("", diagnosticKind("Pipeline.kt:12:5 error: no colon after the column"))
    assertEquals("", diagnosticKind("Pipeline.kt:12:5: note: neither error nor warning"))
    assertEquals("", diagnosticKind(""))
}

@Test
fun diagnosticLineColoursOnlyTheDiagnosticAndKeepsTheText() {
    val err = "Pipeline.kt:12:5: error: Unresolved reference 'foo'."
    val plain = "downloading modules"
    unsetenv("NO_COLOR")
    val styled = diagnosticLine(err)
    assertTrue(styled != err && styled.contains("\u001b["), "an error line is styled")
    assertEquals(err, strip(styled), "the text (the copyable location) is unchanged")
    assertEquals(plain, diagnosticLine(plain), "other lines are not touched")
    setenv("NO_COLOR", "1")
    try {
        assertEquals(err, diagnosticLine(err), "NO_COLOR: no escape sequence")
    } finally {
        unsetenv("NO_COLOR")
    }
}

package genki.tui

import go.github.com.charmbracelet.x.ansi.strip
import go.os.setenv
import go.os.unsetenv
import kotlin.test.*

// Headless tests of genki.tui: messages go to update(), frames come from view(). Spec: docs/spec/09-tui.md.

data class Tally(val a: Int = 0, val b: Int = 0)

class PingA

class PingB(val n: Int)

val ALL_STATUSES = listOf(
    Status.PENDING,
    Status.RUNNING,
    Status.WAITING_INPUT,
    Status.SUCCEEDED,
    Status.FAILED,
    Status.SKIPPED,
    Status.CANCELLED,
)

@Test
fun counterCountsJjkInAHeadlessFrame() {
    val h = Headless(counterDemo())
    h.press("j", "j", "k")
    assertTrue(h.frame().contains("count: 1"), h.frame())
}

@Test
fun keyHandlerReturnsANewStateAndKeepsThePreviousOneUnchanged() {
    val initial = Count(0)
    val h = Headless(tuiApp(initial) {
        onKey { s, _ -> s.copy(n = s.n + 1) to none() }
        render { s -> "count: " + s.n }
    })
    h.press("j")
    assertEquals(0, initial.n, "the previous state must not change")
    assertTrue(h.frame().contains("count: 1"), h.frame())
}

// Typed handlers per message type; anything else falls through to onMessage.
@Test
fun typedHandlersDispatchByType() {
    val model = tuiApp(Tally()) {
        on<PingA> { s, m -> s.copy(a = s.a + 1) to none() }
        on<PingB> { s, m -> s.copy(b = s.b + m.n) to none() }
        onMessage { s, m -> s.copy(a = 100) to none() }
        render { s -> "a=" + s.a + " b=" + s.b }
    }
    val h = Headless(model)
    h.send(PingA())
    h.send(PingB(5))
    h.send(PingA())
    assertTrue(h.frame().contains("a=2 b=5"), h.frame())
    h.send("other")
    assertTrue(h.frame().contains("a=100 b=5"), h.frame())
}

// Dispatch by type inside one onMessage handler also works.
@Test
fun onMessageDispatchesByType() {
    val model = tuiApp(Tally()) {
        onMessage { s, m ->
            val next = when (m) {
                is PingA -> s.copy(a = s.a + 1)
                is PingB -> s.copy(b = s.b + m.n)
                else -> s
            }
            next to none()
        }
        render { s -> "a=" + s.a + " b=" + s.b }
    }
    val h = Headless(model)
    h.send(PingA())
    h.send(PingB(5))
    h.send(PingA())
    assertTrue(h.frame().contains("a=2 b=5"), h.frame())
}

@Test
fun exceptionInOnKeyShowsBannerAndTheProgramKeepsRunning() {
    val model = tuiApp(Count()) {
        onKey { s, k ->
            if (k == "x") throw IllegalStateException("bad key")
            s.copy(n = s.n + 1) to none()
        }
        render { s -> "count: " + s.n }
    }
    val h = Headless(model)
    h.press("x")
    assertTrue(h.frame().contains("bad key"), "banner missing: " + h.frame())
    h.press("j")
    assertTrue(h.frame().contains("count: 1"), h.frame())
    assertFalse(h.frame().contains("bad key"), "banner should clear after a good key: " + h.frame())
}

@Test
fun exceptionInRenderShowsBannerInsteadOfPanicking() {
    val model = tuiApp(Count()) {
        render { s -> if (s.n == 0) throw IllegalStateException("no frame") else "ok" }
    }
    val h = Headless(model)
    assertTrue(h.frame().contains("no frame"), h.frame())
}

@Test
fun badgeRendersTheIconOfEachOfTheSevenStatuses() {
    val icons = listOf("○", "●", "⏸", "✓", "✗", "⤼", "⊘")
    assertEquals(icons.size, ALL_STATUSES.size)
    for (i in 0..6) {
        val plain = strip(badge(ALL_STATUSES[i]))
        assertTrue(plain.startsWith(icons[i]), "status " + i + ": " + plain)
    }
}

@Test
fun noColorWritesNoEscapeSequences() {
    setenv("NO_COLOR", "1")
    try {
        for (s in ALL_STATUSES) {
            assertFalse(badge(s).contains("\u001b"), "escape in " + badge(s))
        }
        assertEquals("✓ Succeeded", badge(Status.SUCCEEDED))
        assertFalse(keyHints("j/k count", "q quit").contains("\u001b"))
    } finally {
        unsetenv("NO_COLOR")
    }
    // Without NO_COLOR the same badge is styled (the check above is not vacuous).
    assertTrue(badge(Status.FAILED).contains("\u001b"), "styled badge expected without NO_COLOR")
}

@Test
fun tableAlignsColumnsMarksTheSelectionAndCutsAtTheWidth() {
    val t = strip(table(listOf("Name", "Status"), listOf(listOf("a", "ok"), listOf("longer", "failed")), 1, 80))
    val lines = t.split("\n")
    assertEquals("  Name    Status", lines[0])
    assertEquals("  a       ok", lines[1])
    assertEquals("▸ longer  failed", lines[2])
    // a cut line ends in an ellipsis (P7-01)
    assertEquals("▸ long…", strip(table(listOf("Name"), listOf(listOf("longer")), 0, 7)).split("\n")[1])
    assertTrue(strip(table(listOf("Name"), listOf(), 0, 80)).contains("(none)"))
}

@Test
fun textFieldEditsByRuneAndMasksPasswords() {
    val t = TextField().press("a").press("é").press("space").press("b").press("backspace")
    assertEquals("aé ", t.value)
    assertEquals("aé ", t.press("ctrl+u").value)
    assertEquals("••▌", TextField("", true).press("x").press("y").shown(true))
}

data class Count(val n: Int = 0)

// Layer 2 demo: an immutable state and the handlers that return the next one.
fun counterDemo(): TuiModel {
    val num = style { fg(Palette.accent); bold() }
    return tuiApp(Count()) {
        onKey { s, k ->
            when (k) {
                "j", "up" -> s.copy(n = s.n + 1) to none()
                "k", "down" -> s.copy(n = s.n - 1) to none()
                "q", "ctrl+c" -> s to quit()
                else -> s to none()
            }
        }
        render { s -> keyHints("j/k count", "q quit") + "\n" + "count: " + text(s.n.toString(), num) }
    }
}

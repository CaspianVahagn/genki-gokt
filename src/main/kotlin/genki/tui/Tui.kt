package genki.tui

import go.charm.land.bubbletea.v2.newProgram
import go.os.getenv

// genki.tui: a Kotlin DSL over Bubble Tea v2, Bubbles v2 and Lip Gloss v2. Spec: docs/spec/09-tui.md, decision D25.
// Layers: TuiModel (layer 1, open class implementing tea.Model) and tuiApp { } (layer 2, lambdas over a state object).
// The showcase this mirrors is gokotlin tests/e2e/bubbletea_showcase (see the P0-S2 findings for the differences).

// Icons of the pipeline graph (spec 09, "Pipeline graph rendering") and the NO_COLOR switch (spec 09, "Constraints").
object Theme {
    const val OK = "✓"
    const val FAIL = "✗"
    const val PENDING = "○"

    // NO_COLOR convention: set and non-empty means no colour. Read on every call, so a test can flip it.
    fun noColor(): Boolean = getenv("NO_COLOR") != ""
}

// Runs the model on the terminal (tea.NewProgram(...).Run()). Blocks until the program quits.
fun runTui(model: TuiModel) {
    newProgram(model).run()
}

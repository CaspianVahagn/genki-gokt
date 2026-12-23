package genki.tui

import go.charm.land.bubbletea.v2.Cmd

// RunView keys and navigation. Spec: docs/spec/09-tui.md, "RunView layout" (keys) and "Log management".
// Pure over RunViewState, except that c calls onCancel (the caller cancels the run) and y / n call onAnswer while an input request is open.

// While a request is open, y approves and n rejects it (n is not "next match" then); the caller posts or sends the answer.
fun handleKey(s: RunViewState, k: String, onCancel: () -> Unit, onAnswer: (Long, Boolean) -> Unit = { _, _ -> }): Pair<RunViewState, Cmd?> {
    if (s.searching) return Pair(searchKey(s, k), none())
    if ((k == "y" || k == "n") && s.inputs.isNotEmpty() && s.canWrite) {
        val p = pendingInput(s) ?: return Pair(s, none())
        onAnswer(p.id, k == "y")
        return Pair(markSent(s, p.id), none())
    }
    return when (k) {
        "tab" -> Pair(moveFocus(s, 1), none())
        "shift+tab" -> Pair(moveFocus(s, -1), none())
        "f" -> Pair(toggleFollow(s), none())
        "up" -> Pair(scrollBy(s, -1), none())
        "down" -> Pair(scrollBy(s, 1), none())
        "pgup" -> Pair(scrollBy(s, -logRows(s)), none())
        "pgdown" -> Pair(scrollBy(s, logRows(s)), none())
        "w" -> Pair(s.copy(wrap = !s.wrap), none())
        "a" -> Pair(toggleAll(s), none())
        "e" -> Pair(nextError(s), none())
        "/" -> Pair(s.copy(searching = true, query = ""), none())
        "n" -> Pair(jumpMatch(s, true), none())
        "N" -> Pair(jumpMatch(s, false), none())
        // c and ctrl+c cancel a run that is going (spec 09 keys). After the end, ctrl+c leaves the screen like q.
        "c" -> {
            if (s.canWrite && s.runStatus == "") onCancel()
            Pair(s, none())
        }
        // r: the replay line of a finished Sentinel run (spec 04).
        "r" -> if (s.runStatus != "" && s.liveStatus != "") Pair(s.copy(showReplay = !s.showReplay), none()) else Pair(s, none())
        // A viewer cannot cancel: ctrl+c leaves the screen for them.
        "ctrl+c" -> if (s.runStatus == "" && s.canWrite) {
            onCancel()
            Pair(s, none())
        } else {
            Pair(s, quit())
        }
        "q" -> Pair(s, quit())
        else -> Pair(s, none())
    }
}

// Typing in the `/` prompt: enter commits (jumps to the first match), esc cancels, other keys edit the query.
fun searchKey(s: RunViewState, k: String): RunViewState {
    if (k == "enter") return commitSearch(s.copy(searching = false))
    if (k == "esc") return s.copy(searching = false, query = "", matchLine = 0)
    if (k == "backspace") return s.copy(query = dropLastRune(s.query))
    if (k == "space") return s.copy(query = s.query + " ")
    if (k.runeCount() == 1) return s.copy(query = s.query + k)
    return s
}

// Rune-aware backspace: String.length counts bytes, so the last character is found by iterating, not by index.
fun dropLastRune(s: String): String {
    var out = ""
    var pending = ""
    for (c in s) {
        out += pending
        pending = c.toString()
    }
    return out
}

// Jumps to the first match at or after the current position, or to the first match at all.
fun commitSearch(s: RunViewState): RunViewState {
    val nums = matchNumbers(s)
    if (nums.isEmpty()) return s.copy(matchLine = 0)
    val pos = if (s.follow) 0 else s.anchor - 1
    return holdAt(s, pickNext(nums, pos))
}

// n / N: the next or previous match of the query, from the last one jumped to.
fun jumpMatch(s: RunViewState, forward: Boolean): RunViewState {
    val nums = matchNumbers(s)
    if (nums.isEmpty()) return s
    val n = if (forward) pickNext(nums, s.matchLine) else pickPrev(nums, s.matchLine)
    return holdAt(s, n)
}

// e: the next stderr or error line after the view (after the bottom when following), wrapping to the first.
fun nextError(s: RunViewState): RunViewState {
    val st = focusedStage(s) ?: return s
    val nums = errorNumbers(st)
    if (nums.isEmpty()) return s
    val pos = if (s.follow) st.total else s.anchor
    return holdAt(s, pickNext(nums, pos))
}

// Holds the view with line n at its top (follow off). Used by the jumps.
fun holdAt(s: RunViewState, n: Int): RunViewState = s.copy(follow = false, anchor = n, matchLine = n)

// f: follow on sticks to the tail and clears the new-lines counter. Follow off holds where the tail is now.
fun toggleFollow(s: RunViewState): RunViewState {
    if (!s.follow) return s.copy(follow = true, unseen = 0)
    val st = focusedStage(s)
    val top = if (st == null) 1 else tailAnchor(st, logRows(s))
    return s.copy(follow = false, anchor = top)
}

// up / down (1 line) and pgup / pgdown (one page) move the anchor of the focused stage. Moving from the tail
// upwards holds the view; moving down to the tail (or past it) turns follow back on and clears the counter.
// `f` toggles follow at any time, so both ways stay available.
fun scrollBy(s: RunViewState, delta: Int): RunViewState {
    val st = focusedStage(s) ?: return s
    val rows = logRows(s)
    val tail = tailAnchor(st, rows)
    val from = if (s.follow) tail else s.anchor
    var next = from + delta
    val first = if (st.logs.isEmpty()) 1 else st.logs[0].number
    if (next < first) next = first
    if (next >= tail) return s.copy(follow = true, unseen = 0, anchor = tail)
    return s.copy(follow = false, anchor = next)
}

// Tab / shift+tab: the next or previous stage in graph order. The new stage starts at its tail.
fun moveFocus(s: RunViewState, delta: Int): RunViewState {
    val n = s.stages.size
    if (n == 0) return s
    // From the all-stages view tab goes to the first stage, shift+tab to the last.
    if (s.focus == ALL_STAGES) return withFocus(s, s.stages[if (delta > 0) 0 else n - 1].name)
    var idx = 0
    for (i in 0 until n) {
        if (s.stages[i].name == s.focus) idx = i
    }
    val next = ((idx + delta) % n + n) % n
    return withFocus(s, s.stages[next].name)
}

// a: the all-stages view (the lines of every stage in arrival order), or back to the stage it was opened from.
fun toggleAll(s: RunViewState): RunViewState {
    if (s.focus == ALL_STAGES) {
        val back = if (stageNamed(s, s.prevFocus) != null) s.prevFocus else (if (s.stages.isEmpty()) "" else s.stages[0].name)
        return if (back == "") s else withFocus(s, back)
    }
    val prev = focusedStage(s)?.name ?: ""
    return withFocus(s.copy(prevFocus = prev), ALL_STAGES)
}

fun withFocus(s: RunViewState, name: String): RunViewState {
    val st = (if (name == ALL_STAGES) s.all else stageNamed(s, name)) ?: return s
    return s.copy(focus = name, anchor = tailAnchor(st, logRows(s)), unseen = 0, matchLine = 0)
}

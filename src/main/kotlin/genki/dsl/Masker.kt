package genki.dsl

import go.encoding.base64.rawStdEncoding
import go.encoding.base64.rawURLEncoding
import go.encoding.base64.stdEncoding
import go.encoding.base64.urlEncoding
import go.net.url.pathEscape
import go.net.url.queryEscape
import go.sync.Mutex

// Replacement for every masked value (spec 02 constraints: secret() values never printed).
const val MASK = "***"

private const val MIN_PREFIX = 8

// Replaces secret values and every form they are likely to be printed in with MASK. Safe for concurrent use.
// Used by the engine before a Log leaves the agent (defense in depth), by LocalHost before printing and by the RunHost / Sentinel.
// The forms of a value: itself, base64 (standard and URL alphabet, padded and raw), query-escaped, path-escaped, and the base64 of the value
// plus a trailing newline (`echo $T | base64` encodes the newline too, which changes the last group). The full groups of a base64 form
// (the part that stays the same whatever follows the value) are masked as well when they are long enough not to hit other text.
class Masker {
    private val mu = Mutex()
    private val forms = mutableListOf<String>()

    // Empty values are ignored: replacing "" would mangle every line.
    fun add(value: String) {
        if (value == "") return
        val candidates = mutableListOf(value, queryEscape(value), pathEscape(value))
        for (b in listOf(value.toByteArray(), (value + "\n").toByteArray())) {
            val encoded = listOf(
                stdEncoding.encodeToString(b),
                urlEncoding.encodeToString(b),
                rawStdEncoding.encodeToString(b),
                rawURLEncoding.encodeToString(b),
            )
            for (e in encoded) candidates.add(e)
        }
        // The stable prefix of the base64 of the value alone: 4 characters per 3 bytes.
        val stable = (value.length / 3) * 4
        if (stable >= MIN_PREFIX) {
            val b = value.toByteArray()
            candidates.add(stdEncoding.encodeToString(b).substring(0, stable))
            candidates.add(urlEncoding.encodeToString(b).substring(0, stable))
        }
        mu.lock()
        try {
            for (f in candidates) {
                if (f != "" && !forms.contains(f)) forms.add(f)
            }
            // Longest first: a form that contains another is replaced whole, not in part.
            forms.sortByDescending { it.length }
        } finally {
            mu.unlock()
        }
    }

    fun mask(s: String): String {
        var out = s
        mu.lock()
        try {
            for (f in forms) out = out.replace(f, MASK)
        } finally {
            mu.unlock()
        }
        return out
    }
}

package genki.sentinel.auth

import go.bufio.Scanner
import go.bufio.newScanner
import go.golang.org.x.term.isTerminal
import go.golang.org.x.term.readPassword
import go.os.stderr
import go.os.stdin

// Terminal prompts for the CLI (admin create, login). One scanner for the whole stdin: a scanner per line would swallow
// the buffered rest of a piped input. Prompts go to stderr, so stdout stays clean for scripts.
class Prompter {
    private val scanner: Scanner = newScanner(stdin)
    private val fd: Int = stdin.fd().toInt()
    val interactive: Boolean = isTerminal(fd)

    // One line (no newline); "" at EOF. The prompt is shown only on a terminal.
    fun line(prompt: String): String {
        if (interactive) stderr.writeString(prompt)
        if (scanner.scan()) return scanner.text()
        return ""
    }

    // A password without echo on a terminal; one line from stdin otherwise.
    fun password(prompt: String): String {
        if (!interactive) return line(prompt)
        stderr.writeString(prompt)
        val pw = readPassword(fd).decodeToString()
        stderr.writeString("\n")
        return pw
    }
}

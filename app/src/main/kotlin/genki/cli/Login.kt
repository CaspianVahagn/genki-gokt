package genki.cli

import genki.sentinel.DEFAULT_URL

import genki.sentinel.api.TokenResponse
import genki.sentinel.auth.Prompter
import go.os.FileMode
import go.os.getenv
import go.os.mkdirAll
import gokotlin.fs.writeAtomic
import gokotlin.json.toJson
import gokotlin.GoTags

// The credentials file of `genki login`, read by `genki tui`. Spec: docs/spec/07-users-auth.md.
@GoTags("json")
data class Credentials(val url: String = "", val token: String = "", val user: String = "")

// ~/.config/genki/credentials (HOME from the environment).
fun credentialsPath(): String = getenv("HOME") + "/.config/genki/credentials"

// Dir 0700, file 0600, replaced atomically: a reader never sees half a file, and an existing file gets mode 0600 too.
fun writeCredentials(c: Credentials) {
    val path = credentialsPath()
    mkdirAll(path.substring(0, path.lastIndexOf("/")), FileMode("700".toInt(8)))
    writeAtomic(path, FileMode("600".toInt(8))) { writeString(c.toJson()) }
}

// `genki login [url] [--username u] [--password-stdin]` (url default DEFAULT_URL). Returns the exit code. The token is written to the file only, never printed.
fun login(args: List<String>): Int {
    var url = ""
    var username = ""
    var i = 0
    while (i < args.size) {
        val a = args[i]
        if (a == "--username" && i + 1 < args.size) {
            username = args[i + 1]
            i += 2
        } else if (a.startsWith("--username=")) {
            username = a.substring(11)
            i += 1
        } else if (a == "--password-stdin") {
            i += 1 // the password is read from stdin whenever it is not a terminal; the flag only documents it
        } else if (url == "" && !a.startsWith("--")) {
            url = a
            i += 1
        } else {
            println("genki login: unknown argument " + a)
            return 2
        }
    }
    if (url == "") url = DEFAULT_URL
    url = url.trimEnd('/')
    val prompter = Prompter()
    if (username == "") username = prompter.line("Username: ")
    val password = prompter.password("Password: ")
    if (username == "" || password == "") {
        println("genki login: username and password are required")
        return 1
    }
    val out: TokenResponse
    try {
        out = requestToken(url, username, password, "genki login")
    } catch (e: ApiError) {
        println("genki login: " + e.message)
        return 1
    } catch (e: Exception) {
        println("genki login: cannot reach " + url + ": " + e.message)
        return 1
    }
    writeCredentials(Credentials(url, out.token, out.user))
    println("logged in as " + out.user + " (credentials in " + credentialsPath() + ")")
    return 0
}

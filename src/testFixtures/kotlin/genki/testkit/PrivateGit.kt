package genki.testkit

import go.net.http.Handler
import go.net.http.HandlerFunc
import go.net.http.cgi.Handler as CgiHandler
import go.net.http.httptest.newServer
import go.os.exec.command

// `git http-backend` behind Basic auth on a loopback port, for the tests of the repo's git credential (runs and api packages).
const val PRIVATE_GIT_TOKEN = "tok-7f3a9c51"

// Serves the bare repos below root; without user/PRIVATE_GIT_TOKEN every request is a 401. Runs block with the base url.
fun withPrivateGit(root: String, user: String, block: (String) -> Unit) {
    val cgi = CgiHandler()
    cgi.path = command("git", "--exec-path").output().decodeToString().trim() + "/git-http-backend"
    cgi.env = mutableListOf("GIT_PROJECT_ROOT=" + root, "GIT_HTTP_EXPORT_ALL=1")
    val h: Handler = HandlerFunc { w, r ->
        val (u, p, ok) = r.basicAuth()
        if (ok && u == user && p == PRIVATE_GIT_TOKEN) {
            cgi.serveHTTP(w, r)
        } else {
            w.header().set("WWW-Authenticate", "Basic realm=\"git\"")
            w.writeHeader(401)
        }
    }
    val srv = newServer(h)
    try {
        block(srv.url)
    } finally {
        srv.close()
    }
}

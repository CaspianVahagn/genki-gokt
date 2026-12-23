package genki.sentinel.api

import genki.sentinel.auth.ALLOW
import genki.sentinel.auth.FORBIDDEN
import genki.sentinel.auth.NOT_FOUND
import genki.sentinel.auth.parseId
import go.net.http.Request
import go.net.http.ResponseWriter
import gokotlin.http.*

// Helpers shared by the REST route files. Errors are always {"error":{"code","message"}}.
const val MAX_BODY_BYTES = 1L shl 20
const val DEFAULT_LIMIT = 50L
const val MAX_LIMIT = 200L

// The answer for a denied authorization verdict. A 404 carries one fixed body, so an existing repo the caller may not see
// is indistinguishable from a missing one.
fun writeDenied(w: ResponseWriter, status: Int) {
    if (status == NOT_FOUND) {
        writeError(w, 404, "not_found", "not found")
    } else {
        writeError(w, FORBIDDEN, "forbidden", "forbidden")
    }
}

// true: allowed. false: the denial has been written.
fun allowed(w: ResponseWriter, verdict: Int): Boolean {
    if (verdict == ALLOW) return true
    writeDenied(w, verdict)
    return false
}

// Decodes the JSON body into target (a @GoTags("json") instance with default params). false: 400 has been written.
fun readJson(w: ResponseWriter, r: Request, target: Any): Boolean {
    try {
        r.json(target, MAX_BODY_BYTES)
        return true
    } catch (e: Exception) {
        writeError(w, 400, "bad_request", "invalid JSON body")
        return false
    }
}

// A path wildcard ({id}) as a number, or null (the caller answers 404: such an id cannot exist).
fun pathId(r: Request, name: String): Long? = parseId(r.pathValue(name))

class Page(val limit: Long, val before: Long?)

// ?limit=&before= ; null after answering 400.
fun pageParams(w: ResponseWriter, r: Request): Page? {
    val q = r.url.query()
    var limit = DEFAULT_LIMIT
    val l = q.get("limit")
    if (l != "") {
        val n = parseId(l)
        if (n == null || n < 1) {
            writeError(w, 400, "bad_request", "limit must be a positive number")
            return null
        }
        limit = if (n > MAX_LIMIT) MAX_LIMIT else n
    }
    var before: Long? = null
    val b = q.get("before")
    if (b != "") {
        before = parseId(b)
        if (before == null) {
            writeError(w, 400, "bad_request", "before must be a number")
            return null
        }
    }
    return Page(limit, before)
}

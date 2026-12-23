package genki.sentinel.store

import gokotlin.fs.withTempDir

// Shared by the tests of every package: src/testFixtures/kotlin, which only `gokt test` compiles (ADR-0052). Before v0.8.0-alpha each
// package kept its own copy (GK-029).


// A fresh store in a temporary directory (removed afterwards): block gets the store and the directory.
fun withTestStore(block: (Store, String) -> Unit) {
    withTempDir("genki-store-") { dir ->
        val s = openStore(dir + "/genki.db")
        try {
            block(s, dir)
        } finally {
            s.close()
        }
    }
}

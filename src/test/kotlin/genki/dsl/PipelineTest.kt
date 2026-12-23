package genki.dsl

import kotlin.test.*

@Test
fun describeFlattensParallelBranches() {
    val p = definePipeline("demo") {
        param("env", default = "staging", choices = listOf("staging", "prod"))
        stage("test") { sh("go test ./...") }
        parallel {
            stage("lint") { sh("lint") }
            stage("build") { sh("go build") }
        }
    }
    assertEquals(listOf("test", "lint", "build"), stageNames(p.root))
    val g = describe(p.root)
    assertEquals(2, g.children.size)
    assertTrue(g.children[1].parallel)
    assertEquals("staging", p.params[0].default)
}

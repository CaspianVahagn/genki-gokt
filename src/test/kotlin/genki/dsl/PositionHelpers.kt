package genki.dsl

import genki.dsl.docker.TEST_IMAGE

// Helpers in a file other than the pipeline's (FailurePositionTest.kt): a failure in them is named by this file's line, and the stage body
// that calls them is the pipeline's (P10-02, spec 02, Stage execution). Keep the *_LINE constants of FailurePositionTest.kt in sync.

fun helperFails(message: String) {
    throw IllegalStateException(message)
}

// Index past the end of the list: a Go runtime panic in this file.
fun helperIndex(i: Int): Int {
    val l = listOf(1, 2)
    return l[i]
}

// A block of a container step, as a helper of the pipeline (jdkContainer { exec(..) }): the lines of the block are the pipeline's.
fun StageScope.inContainer(block: DockerScope.() -> Unit) {
    docker(TEST_IMAGE, block)
}

// A stage defined in this file, for a pipeline of another file.
fun PipelineBuilder.failingHelperStage(name: String, message: String) {
    stage(name) { helperFails(message) }
}

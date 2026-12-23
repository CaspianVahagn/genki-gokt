package genki.dsl

import genki.protocol.StageNode

// Pipeline DSL, phase 1 (tree building only; no side effects). Spec: docs/spec/02-pipeline-dsl.md
// The stage bodies are stored lambdas: the engine (Engine.kt) invokes them later with a StageScope receiver.
sealed interface Node

class Stage(val name: String, val body: StageScope.() -> Unit) : Node

class Parallel(val children: List<Node>) : Node

class Sequence(val children: List<Node>) : Node

class Param(val name: String, val default: String, val choices: List<String>)

// post { always { }; success { }; failure { } }. A missing block is null.
class PostBlocks(
    val always: (StageScope.() -> Unit)? = null,
    val success: (StageScope.() -> Unit)? = null,
    val failure: (StageScope.() -> Unit)? = null,
)

class Pipeline(val name: String, val params: List<Param>, val root: Sequence, val post: PostBlocks = PostBlocks()) {
    // The source file of the program that calls pipeline(..), as the Go runtime names it (the frames of a trace name it the same way).
    // Set by pipeline(); "" when the pipeline was only defined (definePipeline): a failure then has no `from` position.
    var sourceFile: String = ""
}

class PostBuilder {
    private var onAlways: (StageScope.() -> Unit)? = null
    private var onSuccess: (StageScope.() -> Unit)? = null
    private var onFailure: (StageScope.() -> Unit)? = null

    fun always(body: StageScope.() -> Unit) {
        onAlways = body
    }

    fun success(body: StageScope.() -> Unit) {
        onSuccess = body
    }

    fun failure(body: StageScope.() -> Unit) {
        onFailure = body
    }

    fun build(): PostBlocks = PostBlocks(onAlways, onSuccess, onFailure)
}

// `names` is shared with the nested builders of parallel { }, so stage names are unique across the whole pipeline.
class PipelineBuilder(private val name: String, private val names: MutableSet<String>) {
    private val params = mutableListOf<Param>()
    private val nodes = mutableListOf<Node>()
    private var post = PostBlocks()

    fun param(name: String, default: String = "", choices: List<String> = listOf()) {
        params.add(Param(name, default, choices))
    }

    // Duplicate names are a phase 1 error (spec 02 constraints): thrown here, before anything runs.
    fun stage(name: String, body: StageScope.() -> Unit) {
        if (names.contains(name)) throw PipelineException("duplicate stage name: " + name)
        names.add(name)
        nodes.add(Stage(name, body))
    }

    fun parallel(block: PipelineBuilder.() -> Unit) {
        val inner = PipelineBuilder(name, names)
        inner.block()
        nodes.add(Parallel(inner.nodes.toList()))
    }

    // Stages one after the other as one node (spec 02, P8): inside parallel { } a branch of several stages.
    fun sequence(block: PipelineBuilder.() -> Unit) {
        val inner = PipelineBuilder(name, names)
        inner.block()
        nodes.add(Sequence(inner.nodes.toList()))
    }

    fun post(block: PostBuilder.() -> Unit) {
        val pb = PostBuilder()
        pb.block()
        post = pb.build()
    }

    fun build(): Pipeline = Pipeline(name, params.toList(), Sequence(nodes.toList()), post)
}

fun definePipeline(name: String, block: PipelineBuilder.() -> Unit): Pipeline {
    val b = PipelineBuilder(name, mutableSetOf<String>())
    b.block()
    return b.build()
}

fun describe(node: Node): StageNode = when (node) {
    is Stage -> StageNode(node.name, listOf(), false)
    is Parallel -> StageNode("parallel", node.children.map { describe(it) }, true)
    is Sequence -> StageNode("sequence", node.children.map { describe(it) }, false)
}

fun stageNames(node: Node): List<String> = when (node) {
    is Stage -> listOf(node.name)
    is Parallel -> node.children.flatMap { stageNames(it) }
    is Sequence -> node.children.flatMap { stageNames(it) }
}

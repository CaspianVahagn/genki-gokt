package genki.protocol

import kotlin.test.*

@Test
fun messageTypesAreStable() {
    val msgs: List<Message> = listOf(StageStart("a"), Log("a", "stdout", "hi"), RunEnd("ok"))
    assertEquals(listOf("stage.start", "log", "run.end"), msgs.map { it.type })
}

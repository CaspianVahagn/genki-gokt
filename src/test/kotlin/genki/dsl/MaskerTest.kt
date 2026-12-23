package genki.dsl

import kotlin.test.*

@Test
fun maskerHidesRawBase64AndQueryEscapedForms() {
    val m = Masker()
    m.add("a b&c")
    assertEquals("raw ***", m.mask("raw a b&c"))
    // base64 (std) of "a b&c"
    assertEquals("***", m.mask("YSBiJmM="))
    // url.QueryEscape of "a b&c"
    assertEquals("***", m.mask("a+b%26c"))
    assertEquals("nothing here", m.mask("nothing here"))
}

@Test
fun maskerIgnoresEmptyValue() {
    val m = Masker()
    m.add("")
    assertEquals("abc", m.mask("abc"))
}

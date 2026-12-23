package genki.sentinel.api

import genki.sentinel.auth.Principal
import go.github.com.coder.websocket.Conn
import kotlin.test.*

// Hub without sockets: WsClient.conn is never touched here (the writer is not started).
private fun fakeClient(): WsClient = WsClient(Principal(1, "test", false), Conn())

private fun assertNoFrame(c: WsClient) {
    var got = false
    select {
        onReceive(c.send) { _ -> got = true }
        default { }
    }
    assertFalse(got, "unexpected frame")
}

@Test
fun publishReachesOnlySubscribers() {
    val hub = Hub()
    val a = fakeClient()
    val b = fakeClient()
    hub.register(a)
    hub.register(b)
    hub.subscribe(a, "run:1")
    hub.subscribe(b, "run:2")
    hub.publish("run:1", "log", "{\"n\":1}")
    assertEquals("{\"topic\":\"run:1\",\"type\":\"log\",\"payload\":{\"n\":1}}", a.send.receive())
    assertNoFrame(b)
}

@Test
fun unsubscribeStopsDelivery() {
    val hub = Hub()
    val a = fakeClient()
    val b = fakeClient()
    hub.register(a)
    hub.register(b)
    hub.subscribe(a, "run:1")
    hub.subscribe(b, "run:2")
    hub.unsubscribe(a, "run:1")
    hub.publish("run:1", "log", "{}")
    hub.publish("run:2", "log", "{}")
    // b's frame proves the run:1 publication before it was already processed by the hub (one goroutine, FIFO)
    assertTrue(b.send.receive().contains("run:2"))
    assertNoFrame(a)
}

@Test
fun unregisteredClientGetsNothing() {
    val hub = Hub()
    val a = fakeClient()
    val b = fakeClient()
    hub.register(a)
    hub.register(b)
    hub.subscribe(a, "run:1")
    hub.subscribe(b, "run:1")
    hub.unregister(a)
    hub.publish("run:1", "log", "{}")
    assertTrue(b.send.receive().contains("run:1"))
    assertNoFrame(a)
}

@Test
fun laggingClientIsDroppedAndFastClientKeepsReceiving() {
    val hub = Hub()
    val slow = fakeClient()
    val fast = fakeClient()
    hub.register(slow)
    hub.register(fast)
    hub.subscribe(slow, "run:1")
    hub.subscribe(fast, "run:1")
    // slow never drains: its buffer holds CLIENT_BUFFER frames, the next publish drops it
    for (i in 0 until CLIENT_BUFFER + 1) {
        hub.publish("run:1", "log", "{\"i\":" + i + "}")
        assertTrue(fast.send.receive().contains("\"i\":" + i + "}"))
    }
    val (_, open) = slow.dropped.receiveOk()
    assertFalse(open, "slow client must be dropped (dropped chan closed)")
    // further publishes reach only the fast client, and do not panic on the dropped one
    hub.publish("run:1", "log", "{\"i\":\"after\"}")
    assertTrue(fast.send.receive().contains("after"))
}

@Test
fun tapSeesEveryPublishedEventButNotLogBatches() {
    val hub = Hub()
    val seen = mutableListOf<String>()
    val mu = go.sync.Mutex()
    hub.addTap { topic, type, payload ->
        mu.lock()
        seen.add(topic + "|" + type + "|" + payload)
        mu.unlock()
    }
    hub.addTap { _, _, _ -> throw Exception("a throwing tap never stops the others or the clients") }
    val a = fakeClient()
    hub.register(a)
    hub.subscribe(a, "run:1")
    hub.publish("run:1", "run.updated", "{\"id\":1}")
    hub.publish("run:2", "run.updated", "{\"id\":2}")
    hub.publishLog("run:1:log:s", genki.sentinel.runs.LogBatch(1, "s", listOf()))
    // the client's frame proves the first publication went through the hub goroutine; taps run in the publisher
    assertTrue(a.send.receive().contains("run:1"))
    mu.lock()
    val got = seen.toList()
    mu.unlock()
    assertEquals(listOf("run:1|run.updated|{\"id\":1}", "run:2|run.updated|{\"id\":2}"), got)
}

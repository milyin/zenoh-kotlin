// SPDX-License-Identifier: EPL-2.0 OR Apache-2.0

package io.zenoh

import io.zenoh.bytes.Encoding
import io.zenoh.bytes.IntoZBytes
import io.zenoh.bytes.ZBytes
import io.zenoh.exceptions.ZError
import io.zenoh.exceptions.throwZError
import io.zenoh.jni.bytes.ZBytes as NativeBytes
import io.zenoh.jni.qos.CongestionControl
import io.zenoh.jni.qos.Priority
import io.zenoh.jni.qos.Reliability
import io.zenoh.jni.query.QueryCallback
import io.zenoh.jni.sample.SampleKind
import io.zenoh.keyexpr.KeyExpr
import io.zenoh.query.Query
import io.zenoh.query.Reply
import io.zenoh.query.ReplyError
import io.zenoh.query.ReplyKeyExpr
import io.zenoh.query.Selector
import io.zenoh.sample.Sample
import java.net.ServerSocket
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.*

class CallbackOwnershipTest {
    private val target = "kotlin/queued"
    private val bytes = byteArrayOf(0, 42, -1, -128)
    private val metadata = byteArrayOf(7, 0)
    private val failedConversion = IllegalStateException("conversion failed")
    private val broken = object : IntoZBytes {
        override fun into(): ZBytes = throw failedConversion
    }

    private fun open(settings: String): Session {
        val config = Config.fromJson(
            """{$settings, scouting: {multicast: {enabled: false}, gossip: {enabled: false}}}"""
        ).getOrThrow()
        return Zenoh.open(config).getOrThrow()
    }

    @Test
    fun queuedQueriesFinishAcrossTcpAndReuseTheDeclaredKey() {
        val port = ServerSocket(0).use { it.localPort }
        val endpoint = """{endpoints: ["tcp/127.0.0.1:$port"]}"""
        val queries = LinkedBlockingQueue<Query>()
        open("mode: 'peer', listen: $endpoint").use { server ->
            val key = server.declareKeyExpr(target).getOrThrow()
            server.declareQueryable(key, callback = { queries.add(it) }).getOrThrow().use {
                open("mode: 'client', connect: $endpoint").use { client ->
                    val selector = Selector(client.declareKeyExpr(target).getOrThrow())

                    fun exchange(encoding: Encoding?, respond: (Query) -> Unit): List<Reply> {
                        val replies = LinkedBlockingQueue<Reply>()
                        val done = CountDownLatch(1)
                        val payload = encoding?.let { ZBytes.from(bytes) }
                        val attachment = encoding?.let { ZBytes.from(metadata) }
                        client.get(
                            selector, callback = { replies.add(it) }, payload = payload, encoding = encoding,
                            attachment = attachment, onClose = { done.countDown() }, timeout = Duration.ofSeconds(30)
                        ).getOrThrow()
                        val query = assertNotNull(queries.poll(5, TimeUnit.SECONDS))
                        query.use {
                            assertEquals(1L, done.count)
                            assertEquals(key, query.keyExpr)
                            assertEquals(ReplyKeyExpr.MATCHING_QUERY, query.acceptsReplies())
                            assertEquals(encoding, query.encoding)
                            respond(query)
                            // Wait before use closes the query. A missing drop must not
                            // pass because of our cleanup or the 30-second get timeout.
                            assertTrue(done.await(5, TimeUnit.SECONDS))
                            assertIs<ZError>(query.replyErr("again").exceptionOrNull())
                        }
                        assertEquals(payload, query.payload)
                        assertEquals(attachment, query.attachment)
                        return replies.toList()
                    }

                    val zero = Encoding.ZENOH_BYTES
                    val ok = exchange(zero) {
                        it.reply(key, ZBytes.from(bytes), zero, attachment = ZBytes.from(metadata)).getOrThrow()
                    }.single().result.getOrThrow()
                    assertEquals(zero, ok.encoding)
                    assertContentEquals(bytes, ok.payload.toBytes())
                    assertContentEquals(metadata, ok.attachment?.toBytes())

                    val error = exchange(null) { it.replyErr(ZBytes.from(bytes), zero).getOrThrow() }.single()
                    val failure = assertIs<ReplyError>(error.result.exceptionOrNull())
                    assertEquals(zero, failure.encoding)
                    assertContentEquals(bytes, failure.payload?.toBytes())

                    assertTrue(exchange(null) { it.close() }.isEmpty())
                    assertTrue(exchange(zero.withSchema("custom")) {
                        assertSame(failedConversion, it.reply(key, broken).exceptionOrNull())
                    }.isEmpty())
                    assertSame(failedConversion, client.get(selector, callback = {}, payload = broken).exceptionOrNull())
                    assertTrue(exchange(null) {
                        assertIs<ZError>(it.reply(KeyExpr("bad//key"), "invalid").exceptionOrNull())
                    }.isEmpty())
                    assertTrue(key.intersects(selector.keyExpr))
                }
            }
        }
    }

    @Test
    fun rejectedHandoffReleasesTheQueryAndBothBuffers() {
        val rejected = IllegalStateException("queue closed")
        val adapter = queryCallbackOf { throw rejected }
        val observed = LinkedBlockingQueue<Result<Unit>>()
        val callback = QueryCallback { key, params, payload, present, id, schema, attachment, mode, owner ->
            // Surface assertions on the test thread even if JNI clears an exception.
            observed.add(runCatching {
                val failure = assertFails {
                    adapter.run(key, params, payload, present, id, schema, attachment, mode, owner)
                }
                assertSame(rejected, failure)
                assertTrue(owner.isClosed)
                assertTrue(assertNotNull(payload).isClosed)
                assertTrue(assertNotNull(attachment).isClosed)
            })
        }
        open("mode: 'peer', listen: {endpoints: []}").use { session ->
            val key = session.declareKeyExpr(target).getOrThrow()
            val done = CountDownLatch(1)
            session.jniSession!!.declareQueryable(target, true, callback, {}, onError = throwZError).use {
                session.get(
                    Selector(key), callback = {}, payload = ZBytes.from(bytes), attachment = ZBytes.from(metadata),
                    encoding = Encoding.ZENOH_BYTES, timeout = Duration.ofSeconds(30), onClose = { done.countDown() }
                ).getOrThrow()
                assertNotNull(observed.poll(5, TimeUnit.SECONDS)).getOrThrow()
                assertTrue(done.await(5, TimeUnit.SECONDS))
            }
        }
    }

    @Test
    fun unreadAndRetainedSamplesReleaseBothNativeBuffers() {
        fun deliver(consume: (Sample) -> Unit) {
            val payload = NativeBytes.newFromVec(bytes)
            val attachment = NativeBytes.newFromVec(metadata)
            try {
                sampleCallbackOf(consume).run(
                    target, payload, 0, null, SampleKind.Put, null, false,
                    Priority.Data, CongestionControl.Drop, attachment, Reliability.Reliable, null
                )
            } finally {
                assertTrue(payload.isClosed)
                assertTrue(attachment.isClosed)
            }
        }
        deliver {}
        assertSame(failedConversion, assertFails { deliver { throw failedConversion } })
        lateinit var retained: Sample
        deliver { retained = it }
        assertContentEquals(bytes, retained.payload.toBytes())
        assertContentEquals(metadata, retained.attachment?.toBytes())
    }

    @Test
    fun bothReplyArmsCloseTheirBuffersBeforeDelivery() {
        val payload = NativeBytes.newFromVec(bytes)
        val attachment = NativeBytes.newFromVec(metadata)
        val error = NativeBytes.newFromVec(bytes)
        val replies = mutableListOf<Reply>()
        val callback = replyCallbackOf { replies.add(it) }
        callback.run(
            null, true, true, target, payload, 0, null, SampleKind.Put, null, false, Priority.Data,
            CongestionControl.Drop, attachment, Reliability.Reliable, null, false, null, null, null
        )
        callback.run(
            null, false, false, null, null, null, null, null, null, null, null,
            null, null, null, null, true, error, 0, null
        )
        assertTrue(payload.isClosed)
        assertTrue(attachment.isClosed)
        assertTrue(error.isClosed)
        val sample = replies.first().result.getOrThrow()
        assertContentEquals(bytes, sample.payload.toBytes())
        assertContentEquals(metadata, sample.attachment?.toBytes())
        val failure = assertIs<ReplyError>(replies.last().result.exceptionOrNull())
        assertContentEquals(bytes, failure.payload?.toBytes())
    }

    @Test
    fun inconsistentReplyClosesEvenTheUnusedArm() {
        val payload = NativeBytes.newFromVec(bytes)
        val attachment = NativeBytes.newFromVec(metadata)
        val error = NativeBytes.newFromVec(bytes)
        assertFailsWith<IllegalArgumentException> {
            replyCallbackOf { fail("unexpected handoff") }.run(
                null, true, true, target, payload, 0, null, SampleKind.Put, null, false, Priority.Data,
                CongestionControl.Drop, attachment, Reliability.Reliable, null, true, error, 0, null
            )
        }
        assertTrue(payload.isClosed)
        assertTrue(attachment.isClosed)
        assertTrue(error.isClosed)
    }

    @Test
    fun domainAndBindingErrorsReturnFailures() {
        assertIs<ZError>(Config.fromFile(Path.of("missing", "config.json5")).exceptionOrNull())
        val closed = Config.default()
        closed.jniConfig.close()
        assertIs<ZError>(closed.getJson("mode").exceptionOrNull())
        assertIs<ZError>(Zenoh.open(closed).exceptionOrNull())
        assertTrue(Config.default().getJson("mode").isSuccess)
    }
}

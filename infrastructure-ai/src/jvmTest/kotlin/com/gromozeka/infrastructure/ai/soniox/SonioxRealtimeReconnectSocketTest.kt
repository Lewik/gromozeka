package com.gromozeka.infrastructure.ai.soniox

import com.gromozeka.domain.service.RealtimeTranscriptionException
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.routing.routing
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.WebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import io.ktor.websocket.send
import java.net.ServerSocket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class SonioxRealtimeReconnectSocketTest {
    @Test
    fun `closing while startup awaits reconnect negotiation wakes the caller`() = runBlocking {
        val startReceived = CompletableDeferred<Unit>()
        withSocketServer(
            initial = { _ ->
                receiveCounted()
                startReceived.complete(Unit)
                for (frame in incoming) { /* Wait for close while negotiation is pending. */ }
            },
            reconnect = {},
            awaitReconnectHandler = false,
        ) { baseUrl ->
            val session = session(baseUrl, {}, {})
            val starting = async { session.start() }
            startReceived.await()
            withTimeout(1_000) { session.close() }
            assertFailsWith<CancellationException> { starting.await() }
        }
    }

    @Test
    fun `response callbacks remain ordered while a replacement socket starts`() = runBlocking {
        val firstCallbackEntered = CompletableDeferred<Unit>()
        val releaseFirstCallback = CountDownLatch(1)
        val secondResponseSent = CompletableDeferred<Unit>()
        val callbackOrder = CopyOnWriteArrayList<Long>()
        withSocketServer(
            initial = { reconnectUrl ->
                receiveCounted(respondToPings = false)
                send(reconnectOffer("ordered-token", reconnectUrl))
                receiveCounted(respondToPings = false)
                send(transcript(seq = 1, text = "one", startMillis = 0, endMillis = 100))
                for (frame in incoming) { /* Block pongs so the callback overlaps reconnect. */ }
            },
            reconnect = {
                val request = receiveCounted().textJson()
                assertEquals("1", request.getValue("last_seq").jsonPrimitive.content)
                send("""{"type":"reconnected","reconnect_token":"next-token","last_request":1}""")
                send(transcript(seq = 2, text = " two", startMillis = 100, endMillis = 200))
                secondResponseSent.complete(Unit)
                assertEquals("", receiveCounted().textData())
                send(finished(seq = 3, finalAudioMillis = 200))
            },
        ) { baseUrl ->
            val session = session(
                baseUrl = baseUrl,
                onResponse = { response ->
                    if (response.tokens.isNotEmpty()) {
                        if (response.seq == 1L) {
                            firstCallbackEntered.complete(Unit)
                            check(releaseFirstCallback.await(2, TimeUnit.SECONDS)) { "First callback was not released" }
                        }
                        callbackOrder += requireNotNull(response.seq)
                    }
                },
                onFailure = {},
                pingIntervalMillis = 50,
            )
            try {
                withTimeout(10_000) {
                    session.start()
                    session.appendAudio(byteArrayOf(1, 2))
                    firstCallbackEntered.await()
                    secondResponseSent.await()
                    delay(100)
                    releaseFirstCallback.countDown()
                    while (callbackOrder.size < 2) delay(10)
                    session.finishInput()
                }
            } finally {
                releaseFirstCallback.countDown()
                session.close()
            }
            assertEquals(listOf(1L, 2L), callbackOrder)
        }
    }

    @Test
    fun `accepted responses are delivered before a later provider failure`() = runBlocking {
        val firstCallbackEntered = CompletableDeferred<Unit>()
        val releaseFirstCallback = CountDownLatch(1)
        val failureDelivered = CompletableDeferred<Unit>()
        val deliveryOrder = CopyOnWriteArrayList<String>()
        withSocketServer(
            initial = { reconnectUrl ->
                receiveCounted()
                send(reconnectOffer("failure-order-token", reconnectUrl))
                receiveCounted()
                repeat(SONIOX_MAX_PENDING_RESPONSES) { index ->
                    val sequence = index + 1L
                    send(transcript(
                        seq = sequence,
                        text = " $sequence",
                        startMillis = index * 100L,
                        endMillis = (index + 1L) * 100L,
                    ))
                }
                send("""{"error_code":503,"error_type":"service_unavailable","error_message":"synthetic failure"}""")
                for (frame in incoming) { /* Wait for terminal client cleanup. */ }
            },
            reconnect = {},
            awaitReconnectHandler = false,
        ) { baseUrl ->
            val session = session(
                baseUrl = baseUrl,
                onResponse = { response ->
                    if (response.tokens.isNotEmpty()) {
                        if (response.seq == 1L) {
                            firstCallbackEntered.complete(Unit)
                            check(releaseFirstCallback.await(2, TimeUnit.SECONDS)) { "First callback was not released" }
                        }
                        deliveryOrder += "response-${response.seq}"
                    }
                },
                onFailure = {
                    deliveryOrder += "failure"
                    failureDelivered.complete(Unit)
                },
            )
            try {
                withTimeout(10_000) {
                    session.start()
                    session.appendAudio(byteArrayOf(1, 2))
                    firstCallbackEntered.await()
                    delay(100)
                    releaseFirstCallback.countDown()
                    failureDelivered.await()
                }
            } finally {
                releaseFirstCallback.countDown()
                session.close()
            }
            assertEquals(
                (1L..SONIOX_MAX_PENDING_RESPONSES.toLong()).map { "response-$it" } + "failure",
                deliveryOrder,
            )
        }
    }

    @Test
    fun `failure callback may close the session without joining its own delivery job`() = runBlocking {
        val sendFailure = CompletableDeferred<Unit>()
        val callbackCompleted = CompletableDeferred<Unit>()
        withSocketServer(
            initial = { reconnectUrl ->
                receiveCounted()
                send(reconnectOffer("closing-failure-token", reconnectUrl))
                receiveCounted()
                sendFailure.await()
                send("""{"error_code":503,"error_type":"service_unavailable","error_message":"synthetic failure"}""")
                for (frame in incoming) { /* Wait for callback-owned close. */ }
            },
            reconnect = {},
            awaitReconnectHandler = false,
        ) { baseUrl ->
            lateinit var session: SonioxRealtimeSttSession
            session = session(
                baseUrl = baseUrl,
                onResponse = {},
                onFailure = {
                    runBlocking { session.close() }
                    callbackCompleted.complete(Unit)
                },
            )
            try {
                withTimeout(5_000) {
                    session.start()
                    session.appendAudio(byteArrayOf(1, 2))
                    val finishing = async { runCatching { session.finishInput() }.exceptionOrNull() }
                    sendFailure.complete(Unit)
                    callbackCompleted.await()
                    assertIs<RealtimeTranscriptionException>(finishing.await())
                }
            } finally {
                session.close()
            }
        }
    }

    @Test
    fun `reconnect checkpoint releases a full resend journal before accepting new audio`() = runBlocking {
        val resent = CompletableDeferred<Unit>()
        val frame = ByteArray(SONIOX_MAX_AUDIO_FRAME_BYTES) { 1 }
        withSocketServer(
            initial = { reconnectUrl ->
                receiveCounted(respondToPings = false)
                send(reconnectOffer("capacity-token", reconnectUrl))
                repeat(20) { assertContentEquals(frame, receiveCounted(respondToPings = false).binaryData()) }
                close(CloseReason(CloseReason.Codes.INTERNAL_ERROR, "synthetic drop"))
            },
            reconnect = {
                receiveCounted()
                send("""{"type":"reconnected","reconnect_token":"next-token","last_request":0}""")
                repeat(20) { assertContentEquals(frame, receiveCounted().binaryData()) }
                resent.complete(Unit)
                assertContentEquals(frame, receiveCounted().binaryData())
                assertContentEquals(byteArrayOf(2, 2), receiveCounted().binaryData())
                assertEquals("", receiveCounted().textData())
                send(finished(seq = 1, finalAudioMillis = 100))
            },
        ) { baseUrl ->
            val session = session(baseUrl, {}, {}, pingIntervalMillis = 2_000)
            try {
                withTimeout(10_000) {
                    session.start()
                    repeat(20) { session.appendAudio(frame) }
                    resent.await()
                    session.appendAudio(frame)
                    session.appendAudio(byteArrayOf(2, 2))
                    session.finishInput()
                }
            } finally {
                session.close()
            }
        }
    }

    @Test
    fun `a WebSocket that opens after handshake timeout is still aborted`() = runBlocking {
        val server = ServerSocket(0)
        val lateSocketClosed = async(Dispatchers.IO) {
            server.use {
                val socket = it.accept()
                socket.use {
                    val headers = readHttpHeaders(socket.getInputStream())
                    val key = headers.lineSequence()
                        .first { line -> line.startsWith("Sec-WebSocket-Key:", ignoreCase = true) }
                        .substringAfter(':').trim()
                    delay(300)
                    val accept = Base64.getEncoder().encodeToString(
                        MessageDigest.getInstance("SHA-1")
                            .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray()),
                    )
                    try {
                        socket.getOutputStream().write(
                            ("HTTP/1.1 101 Switching Protocols\r\n" +
                                "Upgrade: websocket\r\n" +
                                "Connection: Upgrade\r\n" +
                                "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray(),
                        )
                        socket.getOutputStream().flush()
                        socket.soTimeout = 1_000
                        try {
                            socket.getInputStream().read() == -1
                        } catch (_: SocketException) {
                            true
                        } catch (_: SocketTimeoutException) {
                            false
                        }
                    } catch (_: SocketException) {
                        true
                    }
                }
            }
        }
        val baseUrl = "http://127.0.0.1:${server.localPort}/transcribe-websocket"
        val session = session(baseUrl, {}, {}, connectTimeoutMillis = 100)
        try {
            assertFailsWith<RealtimeTranscriptionException> { session.start() }
        } finally {
            session.close()
        }
        assertTrue(withTimeout(2_000) { lateSocketClosed.await() })
    }

    @Test
    fun `reconnect resumes one stream resends only missing audio and suppresses response replay`() = runBlocking {
        val initialCompleted = CompletableDeferred<Unit>()
        val reconnectStarted = CompletableDeferred<Unit>()
        val allowReconnect = CompletableDeferred<Unit>()
        val reconnectCompleted = CompletableDeferred<Unit>()
        val second = byteArrayOf(3, 4)
        val third = byteArrayOf(5, 6)
        withSocketServer(
            initial = { reconnectUrl ->
                val start = receiveCounted().textJson()
                assertEquals("true", start.getValue("enable_reconnect").jsonPrimitive.content)
                send(reconnectOffer("initial-token", reconnectUrl))
                assertContentEquals(byteArrayOf(1, 2), receiveCounted().binaryData())
                assertContentEquals(second, receiveCounted().binaryData())
                send(transcript(seq = 1, text = "one", startMillis = 0, endMillis = 100))
                initialCompleted.complete(Unit)
                close(CloseReason(CloseReason.Codes.INTERNAL_ERROR, "synthetic drop"))
            },
            reconnect = {
                val request = receiveCounted().textJson()
                assertEquals("reconnect", request.getValue("type").jsonPrimitive.content)
                assertEquals("initial-token", request.getValue("reconnect_token").jsonPrimitive.content)
                assertEquals("1", request.getValue("last_seq").jsonPrimitive.content)
                reconnectStarted.complete(Unit)
                allowReconnect.await()
                send("""{"type":"reconnected","reconnect_token":"next-token","last_request":1}""")
                send(transcript(seq = 1, text = "one", startMillis = 0, endMillis = 100))
                send(transcript(seq = 2, text = " two", startMillis = 100, endMillis = 200))
                assertContentEquals(second, receiveCounted().binaryData())
                assertContentEquals(third, receiveCounted().binaryData())
                assertEquals("", receiveCounted().textData())
                send(finished(seq = 3, finalAudioMillis = 200))
                reconnectCompleted.complete(Unit)
            },
        ) { baseUrl ->
            val responses = CopyOnWriteArrayList<SonioxRealtimeResponse>()
            val failures = CopyOnWriteArrayList<Exception>()
            val session = session(baseUrl, responses::add, failures::add)
            try {
                withTimeout(10_000) {
                    session.start()
                    session.appendAudio(byteArrayOf(1, 2))
                    session.appendAudio(second)
                    initialCompleted.await()
                    reconnectStarted.await()
                    session.appendAudio(third)
                    val finishing = async { session.finishInput() }
                    allowReconnect.complete(Unit)
                    finishing.await()
                    reconnectCompleted.await()
                }
            } finally {
                session.close()
            }
            assertTrue(failures.isEmpty())
            assertEquals(listOf(1L, 2L, 3L), responses.mapNotNull(SonioxRealtimeResponse::seq))
            assertEquals(listOf("one", " two"), responses.flatMap(SonioxRealtimeResponse::tokens).map(SonioxRealtimeToken::text))
        }
    }

    @Test
    fun `an unanswered ping takes over a silently lost connection`() = runBlocking {
        val firstAudio = CompletableDeferred<Unit>()
        val reconnected = CompletableDeferred<Unit>()
        withSocketServer(
            initial = { reconnectUrl ->
                receiveCounted(respondToPings = false)
                send(reconnectOffer("silent-token", reconnectUrl))
                assertContentEquals(byteArrayOf(1, 2), receiveCounted(respondToPings = false).binaryData())
                firstAudio.complete(Unit)
                for (frame in incoming) { /* Deliberately ignore application pings. */ }
            },
            reconnect = {
                val request = receiveCounted().textJson()
                assertEquals("silent-token", request.getValue("reconnect_token").jsonPrimitive.content)
                send("""{"type":"reconnected","reconnect_token":"next-token","last_request":1}""")
                reconnected.complete(Unit)
                assertEquals("", receiveCounted().textData())
                send(finished(seq = 1, finalAudioMillis = 100))
            },
        ) { baseUrl ->
            val failures = CopyOnWriteArrayList<Exception>()
            val session = session(baseUrl, {}, failures::add, pingIntervalMillis = 50)
            try {
                withTimeout(10_000) {
                    session.start()
                    session.appendAudio(byteArrayOf(1, 2))
                    firstAudio.await()
                    reconnected.await()
                    session.finishInput()
                }
            } finally {
                session.close()
            }
            assertTrue(failures.isEmpty())
        }
    }

    @Test
    fun `an unanswered reconnect attempt retries with the same stream token`() = runBlocking {
        val attempts = AtomicInteger()
        val firstAttempt = CompletableDeferred<Unit>()
        withSocketServer(
            initial = { reconnectUrl ->
                receiveCounted()
                send(reconnectOffer("retry-token", reconnectUrl))
                receiveCounted()
                close(CloseReason(CloseReason.Codes.INTERNAL_ERROR, "synthetic drop"))
            },
            reconnect = {
                val request = receiveCounted().textJson()
                assertEquals("retry-token", request.getValue("reconnect_token").jsonPrimitive.content)
                when (attempts.incrementAndGet()) {
                    1 -> {
                        firstAttempt.complete(Unit)
                        delay(300)
                    }
                    2 -> {
                        send("""{"type":"reconnected","reconnect_token":"next-token","last_request":1}""")
                        assertEquals("", receiveCounted().textData())
                        send(finished(seq = 1, finalAudioMillis = 100))
                    }
                    else -> error("Unexpected reconnect attempt")
                }
            },
        ) { baseUrl ->
            val session = session(
                baseUrl = baseUrl,
                onResponse = {},
                onFailure = {},
                reconnectReplyTimeoutMillis = 100,
            )
            try {
                withTimeout(10_000) {
                    session.start()
                    session.appendAudio(byteArrayOf(1, 2))
                    firstAttempt.await()
                    session.finishInput()
                }
            } finally {
                session.close()
            }
            assertEquals(2, attempts.get())
        }
    }

    @Test
    fun `closing during reconnect cancels the handoff without waiting for its window`() = runBlocking {
        val reconnectAttempt = CompletableDeferred<Unit>()
        withSocketServer(
            initial = { reconnectUrl ->
                receiveCounted()
                send(reconnectOffer("cancel-token", reconnectUrl))
                receiveCounted()
                close(CloseReason(CloseReason.Codes.INTERNAL_ERROR, "synthetic drop"))
            },
            reconnect = {
                receiveCounted()
                reconnectAttempt.complete(Unit)
                for (frame in incoming) { /* Wait for the client to cancel this attempt. */ }
            },
        ) { baseUrl ->
            val session = session(baseUrl, {}, {})
            session.start()
            session.appendAudio(byteArrayOf(1, 2))
            reconnectAttempt.await()
            val finishing = async { session.finishInput() }
            delay(50)
            withTimeout(1_000) { session.close() }
            assertFailsWith<CancellationException> { finishing.await() }
        }
    }

    @Test
    fun `a refused reconnect fails the stream instead of starting an unrelated session`() = runBlocking {
        val reconnectAttempt = CompletableDeferred<Unit>()
        val failed = CompletableDeferred<Exception>()
        withSocketServer(
            initial = { reconnectUrl ->
                receiveCounted()
                send(reconnectOffer("refused-token", reconnectUrl))
                receiveCounted()
                close(CloseReason(CloseReason.Codes.INTERNAL_ERROR, "synthetic drop"))
            },
            reconnect = {
                receiveCounted()
                reconnectAttempt.complete(Unit)
                send("""{"error_code":400,"error_type":"reconnect_failed","error_message":"synthetic refusal"}""")
                close(CloseReason(CloseReason.Codes.CANNOT_ACCEPT, "refused"))
            },
        ) { baseUrl ->
            val session = session(baseUrl, {}, { failed.complete(it) })
            try {
                withTimeout(10_000) {
                    session.start()
                    session.appendAudio(byteArrayOf(1, 2))
                    reconnectAttempt.await()
                    val error = assertIs<RealtimeTranscriptionException>(failed.await())
                    assertTrue(!error.retryable)
                    assertFailsWith<RealtimeTranscriptionException> { session.finishInput() }
                }
            } finally {
                session.close()
            }
        }
    }

    private fun session(
        baseUrl: String,
        onResponse: (SonioxRealtimeResponse) -> Unit,
        onFailure: (Exception) -> Unit,
        pingIntervalMillis: Long = 500,
        reconnectReplyTimeoutMillis: Long = 1_000,
        connectTimeoutMillis: Long = 1_000,
    ) = SonioxRealtimeSttSession(
        configuration = SonioxRealtimeSttConfiguration(
            baseUrl = baseUrl,
            apiKey = "synthetic",
            model = "stt-rt-v6",
            languages = listOf("en"),
            enableLanguageIdentification = true,
            enableSpeakerDiarization = true,
            enableEndpointDetection = false,
            idleTimeoutMillis = 3_000,
        ),
        onResponse = onResponse,
        onFailure = onFailure,
        timing = SonioxRealtimeTiming(
            connectTimeoutMillis = connectTimeoutMillis,
            sendTimeoutMillis = 1_000,
            initialReconnectTimeoutMillis = 1_000,
            reconnectReplyTimeoutMillis = reconnectReplyTimeoutMillis,
            finishTimeoutMillis = 5_000,
            retryDelayMillis = 25,
            pingIntervalMillis = pingIntervalMillis,
        ),
    )

    private suspend fun withSocketServer(
        initial: suspend DefaultWebSocketServerSession.(reconnectUrl: String) -> Unit,
        reconnect: suspend DefaultWebSocketServerSession.() -> Unit,
        awaitReconnectHandler: Boolean = true,
        body: suspend (baseUrl: String) -> Unit,
    ) {
        val initialResult = CompletableDeferred<Unit>()
        val reconnectResult = CompletableDeferred<Unit>()
        var reconnectUrl = ""
        val server = embeddedServer(CIO, host = "127.0.0.1", port = 0) {
            install(WebSockets)
            routing {
                webSocket("/transcribe-websocket") {
                    try {
                        assertEquals("Bearer synthetic", call.request.headers["Authorization"])
                        initial(reconnectUrl)
                        initialResult.complete(Unit)
                    } catch (error: Throwable) {
                        initialResult.completeExceptionally(error)
                        throw error
                    }
                }
                webSocket("/reconnect") {
                    try {
                        assertEquals("Bearer synthetic", call.request.headers["Authorization"])
                        reconnect()
                        reconnectResult.complete(Unit)
                    } catch (error: Throwable) {
                        reconnectResult.completeExceptionally(error)
                        throw error
                    }
                }
            }
        }.start(wait = false)
        try {
            val port = server.engine.resolvedConnectors().single().port
            reconnectUrl = "ws://127.0.0.1:$port/reconnect"
            body("http://127.0.0.1:$port/transcribe-websocket")
            withTimeout(2_000) {
                initialResult.await()
                if (awaitReconnectHandler) reconnectResult.await()
            }
        } finally {
            server.stop(0, 1_000)
        }
    }

    private suspend fun DefaultWebSocketServerSession.receiveCounted(respondToPings: Boolean = true): Frame {
        while (true) {
            val frame = incoming.receive()
            if (frame is Frame.Text && frame.readText().startsWith("{\"type\":\"ping\"")) {
                if (respondToPings) {
                    val id = Json.parseToJsonElement(frame.readText()).jsonObject.getValue("id").jsonPrimitive.content
                    send("""{"type":"pong","id":$id}""")
                }
                continue
            }
            return frame
        }
    }

    private fun Frame.textData(): String = assertIs<Frame.Text>(this).readText()

    private fun Frame.textJson(): JsonObject = Json.parseToJsonElement(textData()).jsonObject

    private fun Frame.binaryData(): ByteArray = assertIs<Frame.Binary>(this).readBytes()

    private fun readHttpHeaders(input: java.io.InputStream): String {
        val bytes = ArrayList<Byte>()
        while (bytes.size < 16_384) {
            val next = input.read()
            check(next >= 0) { "WebSocket handshake ended before its headers" }
            bytes += next.toByte()
            if (bytes.size >= 4 && bytes.takeLast(4) == listOf(13, 10, 13, 10).map(Int::toByte)) {
                return bytes.toByteArray().decodeToString()
            }
        }
        error("WebSocket handshake headers exceed the test limit")
    }

    private fun reconnectOffer(token: String, url: String): String =
        """{"type":"reconnect","reconnect_token":"$token","reconnect_url":"$url"}"""

    private fun transcript(seq: Long, text: String, startMillis: Long, endMillis: Long): String =
        """{"seq":$seq,"tokens":[{"text":"$text","is_final":true,"start_ms":$startMillis,"end_ms":$endMillis,"confidence":0.9,"speaker":"1","language":"en"}],"final_audio_proc_ms":$endMillis,"total_audio_proc_ms":$endMillis}"""

    private fun finished(seq: Long, finalAudioMillis: Long): String =
        """{"seq":$seq,"tokens":[],"final_audio_proc_ms":$finalAudioMillis,"total_audio_proc_ms":$finalAudioMillis,"finished":true}"""
}

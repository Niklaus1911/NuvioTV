package com.nuvio.tv.core.plugin

import androidx.test.ext.junit.runners.AndroidJUnit4
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith

/** Runs real plugin code in QuickJS, which has no JVM build for unit tests. */
@RunWith(AndroidJUnit4::class)
class PluginFetchBodyTest {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))

    @After
    fun tearDown() = server.close()

    @Test
    fun onlyArrayBufferDecodesTheBody() {
        serve("""{"title":"café"}""".toByteArray())
        assertEquals(
            """0 {"title":"café"} café | 1 17""",
            runPlugin(
                """
                var decodes = 0, original = atob;
                globalThis.atob = function(value) { decodes++; return original(value); };
                var response = await fetch(URL_);
                var text = await response.text(), json = await response.json();
                var before = decodes;
                await response.arrayBuffer();
                var bytes = await response.arrayBuffer();
                return before + ' ' + text + ' ' + json.title + ' | ' + decodes + ' ' + bytes.byteLength;
                """
            )
        )
    }

    @Test
    fun everyArrayBufferIsAFreshCopyOfTheExactBytes() {
        serve(ByteArray(256) { it.toByte() })
        assertEquals(
            "256 true true false",
            runPlugin(
                """
                var response = await fetch(URL_);
                await response.text();
                var exact = function(buffer) {
                    return new Uint8Array(buffer).every(function(value, i) { return value === i; });
                };
                var first = await response.arrayBuffer();
                var firstExact = exact(first);
                new Uint8Array(first).fill(7);
                var second = await response.arrayBuffer();
                return second.byteLength + ' ' + firstExact + ' ' + exact(second) + ' ' + (first === second);
                """
            )
        )
    }

    @Test
    fun emptyAndFailedResponsesGiveAnEmptyBuffer() {
        serve(ByteArray(0))
        assertEquals(
            "200 0 | 0 0",
            runPlugin(
                """
                var empty = await fetch(URL_), failed = await fetch('invalid');
                return empty.status + ' ' + (await empty.arrayBuffer()).byteLength + ' | ' +
                    failed.status + ' ' + (await failed.arrayBuffer()).byteLength;
                """
            )
        )
    }

    @Test
    fun abortDuringTheRequestStillRejects() {
        serve("ok".toByteArray())
        assertEquals(
            "AbortError",
            runPlugin(
                """
                var controller = new AbortController();
                // Serialized after the first abort check, right before the request.
                var headers = { toJSON: function() { controller.abort(); return {}; } };
                try {
                    await fetch(URL_, { headers: headers, signal: controller.signal });
                    return 'resolved';
                } catch (e) {
                    return e.name;
                }
                """
            )
        )
    }

    @Test
    fun replacingAtobAfterTheFetchDoesNotChangeTheBytes() {
        serve("ok".toByteArray())
        assertEquals(
            "111,107",
            runPlugin(
                """
                var response = await fetch(URL_);
                globalThis.atob = function() { return 'replaced'; };
                return new Uint8Array(await response.arrayBuffer()).join(',');
                """
            )
        )
    }

    private fun runPlugin(body: String): String = runBlocking {
        val code = """
            module.exports.getStreams = async function() {
                var run = async function() { $body };
                return [{ title: await run(), url: 'http://localhost/' }];
            };
        """.replace("URL_", "'http://127.0.0.1:${server.localPort}/'")
        PluginRuntime().executePlugin(code, "1", "movie", null, null, "test").single().title
    }

    private fun serve(body: ByteArray) {
        thread(isDaemon = true) {
            runCatching {
                while (true) {
                    server.accept().use { client ->
                        val reader = client.getInputStream().bufferedReader()
                        while (reader.readLine()?.isNotEmpty() == true) Unit
                        val head = "HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                        client.getOutputStream().write(head.toByteArray() + body)
                    }
                }
            }
        }
    }
}

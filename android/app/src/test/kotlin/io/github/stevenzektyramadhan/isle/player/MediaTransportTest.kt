package io.github.stevenzektyramadhan.isle.player

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import java.io.IOException
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.ResponseBody
import okhttp3.MediaType
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
@androidx.annotation.OptIn(UnstableApi::class)
class MediaTransportTest {
    private val closed = mutableSetOf<ResponseBody>()
    private fun spec(url: String = "https://example.com/audio", position: Long = 0) =
        DataSpec.Builder().setUri(Uri.parse(url)).setPosition(position).build()

    private fun source(handler: (okhttp3.Request) -> Response): ChunkedHttpDataSource {
        val client = OkHttpClient.Builder().addInterceptor { handler(it.request()) }.build()
        return ChunkedHttpDataSource(OkHttpHttpDataSource.Factory(client).createDataSource(), 4)
    }

    private fun response(request: okhttp3.Request, code: Int, body: String, range: String? = null, location: String? = null): Response {
        val original = body.toResponseBody()
        lateinit var wrapped: ResponseBody
        wrapped = object : ResponseBody() {
            private val input = object : ForwardingSource(original.source()) {
                override fun close() { closed.add(wrapped); super.close() }
            }
            private val buffered = input.buffer()
            override fun contentType(): MediaType? = original.contentType()
            override fun contentLength(): Long = original.contentLength()
            override fun source(): BufferedSource = buffered
        }
        val builder = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("test").body(wrapped)
        range?.let { builder.header("Content-Range", it) }
        location?.let { builder.header("Location", it) }
        return builder.build()
    }

    private fun readAll(source: ChunkedHttpDataSource): String {
        val bytes = ArrayList<Byte>()
        val buffer = ByteArray(3)
        while (true) {
            val count = source.read(buffer, 0, buffer.size)
            if (count == C.RESULT_END_OF_INPUT) break
            bytes.addAll(buffer.take(count))
        }
        return bytes.toByteArray().toString(Charsets.UTF_8)
    }

    @Test fun ignoredRangesReturnAllBytesAndSeekCorrectly() {
        val data = "abcdefghij"
        for (position in listOf(0L, 3L)) {
            val source = source { response(it, 200, data) }
            assertEquals(data.length.toLong() - position, source.open(spec(position = position)))
            assertEquals(data.substring(position.toInt()), readAll(source))
            source.close()
        }
    }

    @Test fun validChunksAndSeekReturnCorrectBytes() {
        val data = "abcdefghij"
        val source = source { request ->
            val match = Regex("bytes=(\\d+)-(\\d+)").matchEntire(request.header("Range")!!)!!
            val start = match.groupValues[1].toInt()
            val end = minOf(match.groupValues[2].toInt(), data.lastIndex)
            response(request, 206, data.substring(start, end + 1), "bytes $start-$end/${data.length}")
        }
        assertEquals(8, source.open(spec(position = 2)))
        assertEquals("cdefghij", readAll(source))
        source.close()
    }

    @Test fun invalidPartialResponseIsRejectedAndClosed() {
        lateinit var result: Response
        val source = source { request -> response(request, 206, "abcd", "bytes 1-4/10").also { result = it } }
        try { source.open(spec()); fail("invalid range accepted") } catch (_: IOException) { }
        assertTrue(result.body in closed)
        source.close()
    }

    @Test fun changedRangeTotalOnLaterChunkIsRejectedAndClosed() {
        lateinit var last: Response
        val source = source { request ->
            val first = request.header("Range") == "bytes=0-3"
            response(request, 206, "abcd", if (first) "bytes 0-3/10" else "bytes 4-7/11").also { last = it }
        }
        source.open(spec())
        assertEquals(4, source.read(ByteArray(4), 0, 4))
        try { source.read(ByteArray(4), 0, 4); fail("changed total accepted") } catch (_: IOException) { }
        assertTrue(last.body in closed)
        source.close()
    }

    @Test fun validSubRangeChunksReturnCorrectBytes() {
        val data = "abcdefghij"
        val source = source { request ->
            val match = Regex("bytes=(\\d+)-(\\d+)").matchEntire(request.header("Range")!!)!!
            val start = match.groupValues[1].toInt()
            val end = minOf(start + 1, match.groupValues[2].toInt(), data.lastIndex)
            response(request, 206, data.substring(start, end + 1), "bytes $start-$end/${data.length}")
        }
        assertEquals(8, source.open(spec(position = 2)))
        assertEquals("cdefghij", readAll(source))
        source.close()
    }

    @Test fun duplicateContentRangeHeaderIsRejectedAndClosed() {
        lateinit var result: Response
        val source = source { request ->
            response(request, 206, "abcd", "bytes 0-3/10").newBuilder()
                .addHeader("Content-Range", "bytes 0-3/10")
                .build()
                .also { result = it }
        }
        try { source.open(spec()); fail("duplicate Content-Range accepted") } catch (_: IOException) { }
        assertTrue(result.body in closed)
        source.close()
    }

    @Test fun realConnectionUsesCheckedDns() {
        val upstream = OkHttpHttpDataSource.Factory(OkHttpClient()).createDataSource()
        try { upstream.open(spec("http://localhost/")); fail("localhost connected") } catch (_: IOException) { }
        upstream.close()
    }

    @Test fun privateNumericRedirectsDowngradesAndLoopsAreRejected() {
        for (location in listOf("https://127.0.0.1/", "https://[::1]/", "https://audio.local/", "http://example.com/", "https://example.com/loop")) {
            val responses = mutableListOf<Response>()
            val source = source { request -> response(request, 302, "", location = location).also(responses::add) }
            try { source.open(spec()); fail("redirect accepted") } catch (_: IOException) { }
            assertEquals(if (location.endsWith("/loop")) 11 else 1, responses.size)
            assertTrue(responses.all { it.body in closed })
            source.close()
        }
        var calls = 0
        val source = source { calls++; response(it, 200, "x") }
        try { source.open(spec("http://127.0.0.1/")); fail("private initial address accepted") } catch (_: IOException) { }
        try { source.open(spec("http://localhost/")); fail("localhost initial address accepted") } catch (_: IOException) { }
        assertEquals(0, calls)
    }

    @Test fun crossOriginRedirectStripsSensitiveHeaders() {
        val seen = mutableListOf<okhttp3.Request>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            seen.add(request)
            if (request.url.host == "origin.example") {
                response(request, 302, "", location = "https://cdn.example/audio")
            } else {
                response(request, 200, "abcd")
            }
        }.build()
        val upstream = OkHttpHttpDataSource.Factory(client)
            .setDefaultRequestProperties(
                mapOf(
                    "Authorization" to "Bearer secret",
                    "Cookie" to "sid=1",
                    "Proxy-Authorization" to "Basic abc",
                )
            )
            .createDataSource()
        assertEquals(4, upstream.open(spec("https://origin.example/audio")))
        upstream.close()
        assertEquals(2, seen.size)
        assertNull(seen[1].header("Authorization"))
        assertNull(seen[1].header("Cookie"))
        assertNull(seen[1].header("Proxy-Authorization"))
    }
}

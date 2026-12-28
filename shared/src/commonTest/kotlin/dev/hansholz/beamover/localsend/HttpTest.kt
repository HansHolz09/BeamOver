package dev.hansholz.beamover.localsend

import kotlin.test.*

class HttpTest {
    private fun bytes(text: String) = text.encodeToByteArray()

    private fun requestOf(text: String): HttpRequestHead? = HttpHeadReader().also { it.feed(bytes(text)) }.request()

    @Test fun parsesRequestHeadAndReportsConsumedBytes() {
        val head = "POST /api/localsend/v2/upload?sessionId=s%201&fileId=a%2Fb&token=t+1&flag HTTP/1.1\r\n" +
            "Host: 192.168.1.5:53317\r\nContent-Length: 5\r\nX-Multi: a\r\nx-multi: b\r\n\r\n"
        val reader = HttpHeadReader()
        assertEquals(HttpHeadState.COMPLETE, reader.feed(bytes(head + "hello")))
        assertEquals(head.length, reader.headLength)
        assertEquals("hello", reader.remainder().decodeToString())
        val request = assertNotNull(reader.request())
        assertEquals("POST", request.method)
        assertEquals("/api/localsend/v2/upload", request.path)
        assertEquals(mapOf("sessionId" to "s 1", "fileId" to "a/b", "token" to "t 1", "flag" to ""), request.query)
        assertEquals("HTTP/1.1", request.version)
        assertEquals("192.168.1.5:53317", request.header("HOST"))
        assertEquals("5", request.header("content-length"))
        assertEquals("a, b", request.header("X-Multi"))
        assertNull(reader.response())
    }

    @Test fun headMayArriveInAnySplit() {
        val head = "GET /api/localsend/v1/info?fingerprint=AB HTTP/1.1\r\nHost: x\r\n\r\n"
        val all = bytes(head + "REST")
        for (split in 1 until all.size) {
            val reader = HttpHeadReader()
            val first = reader.feed(all, 0, split)
            assertEquals(if (split >= head.length) HttpHeadState.COMPLETE else HttpHeadState.INCOMPLETE, first, "split $split")
            assertEquals(HttpHeadState.COMPLETE, reader.feed(all, split, all.size - split))
            assertEquals(head.length, reader.headLength)
            assertEquals("REST", reader.remainder().decodeToString())
            assertEquals("AB", reader.request()!!.query["fingerprint"])
        }
        // Byte by byte.
        val reader = HttpHeadReader()
        all.forEachIndexed { i, b ->
            val state = reader.feed(byteArrayOf(b))
            assertEquals(i + 1 >= head.length, state == HttpHeadState.COMPLETE)
        }
        assertEquals("REST", reader.remainder().decodeToString())
    }

    @Test fun toleratesBareLineFeedsAndLeadingBlankLines() {
        val reader = HttpHeadReader()
        reader.feed(bytes("\r\n"))
        assertEquals(HttpHeadState.COMPLETE, reader.feed(bytes("\r\nGET /x HTTP/1.0\nA: 1\n\nbody")))
        val request = assertNotNull(reader.request())
        assertEquals("/x", request.path)
        assertEquals("1", request.header("a"))
        assertEquals("body", reader.remainder().decodeToString())
        assertFalse(HttpCodec.keepAlive(request))
    }

    @Test fun rejectsMalformedHeads() {
        assertNull(requestOf("GET /x\r\n\r\n"))
        assertNull(requestOf("GET /x HTTP/2\r\n\r\n"))
        assertNull(requestOf("get /x HTTP/1.1\r\n\r\n"))
        assertNull(requestOf("GET x HTTP/1.1\r\n\r\n"))
        assertNull(requestOf("GET /x HTTP/1.1\r\nNoColon\r\n\r\n"))
        assertNull(requestOf("GET /x HTTP/1.1\r\nBad Name: 1\r\n\r\n"))
        assertNull(requestOf("GET /x HTTP/1.1\r\n: 1\r\n\r\n"))
        assertNull(HttpHeadReader().also { it.feed(bytes("GET /x HTTP/1.1\r\n")) }.request(), "incomplete")
        assertNull(HttpHeadReader().also { it.feed(bytes("HTTP/1.1 abc OK\r\n\r\n")) }.response())
        assertNull(HttpHeadReader().also { it.feed(bytes("HTTP/1.1 99 Low\r\n\r\n")) }.response())
    }

    @Test fun absoluteTargetsAndFoldedHeaders() {
        val request = assertNotNull(requestOf("GET http://10.0.0.2:53317/api/localsend/v2/info?a=1#frag HTTP/1.1\r\nA: one\r\n two\r\n\r\n"))
        assertEquals("/api/localsend/v2/info", request.path)
        assertEquals(mapOf("a" to "1"), request.query)
        assertEquals("one two", request.header("a"))
        assertEquals("/", requestOf("GET http://host HTTP/1.1\r\n\r\n")!!.path)
    }

    @Test fun oversizedHeadIsReported() {
        val reader = HttpHeadReader(64)
        assertEquals(HttpHeadState.INCOMPLETE, reader.feed(bytes("GET / HTTP/1.1\r\n")))
        assertEquals(HttpHeadState.TOO_LARGE, reader.feed(bytes("X: " + "y".repeat(100))))
        assertNull(reader.request())
        val late = HttpHeadReader(20)
        assertEquals(HttpHeadState.TOO_LARGE, late.feed(bytes("GET /0123456789 HTTP/1.1\r\n\r\n")))
    }

    @Test fun parsesResponseHead() {
        val reader = HttpHeadReader()
        reader.feed(bytes("HTTP/1.1 409 Blocked by another session\r\nContent-Type: application/json\r\nConnection: close\r\n\r\n{}"))
        val response = assertNotNull(reader.response())
        assertEquals(409, response.status)
        assertEquals("Blocked by another session", response.reason)
        assertEquals("application/json", response.header("Content-Type"))
        assertFalse(HttpCodec.keepAlive(response))
        assertEquals("{}", reader.remainder().decodeToString())
        val bare = HttpHeadReader().also { it.feed(bytes("HTTP/1.1 204\r\n\r\n")) }.response()!!
        assertEquals(204, bare.status)
        assertEquals("", bare.reason)
        assertTrue(HttpCodec.keepAlive(bare))
    }

    @Test fun percentCoding() {
        assertEquals("a b/ä€😀", Percent.decode("a%20b%2F%C3%A4%E2%82%AC%F0%9F%98%80", plusIsSpace = false))
        assertEquals("a+b", Percent.decode("a+b", plusIsSpace = false))
        assertEquals("a b", Percent.decode("a+b", plusIsSpace = true))
        assertEquals("100%", Percent.decode("100%", plusIsSpace = true))
        assertEquals("%zz%4", Percent.decode("%zz%4", plusIsSpace = true))
        assertEquals("a%20b%2F%C3%A4%26%3D~-._", Percent.encode("a b/ä&=~-._"))
        val query = mapOf("pin" to "12 34&x=y", "ä" to "ü/+")
        assertEquals(query, Percent.parseQuery(Percent.buildQuery(query)))
        assertEquals(expected = mapOf("a" to "2", "b" to ""), actual = Percent.parseQuery("a=1&&b&a=2"))
        assertEquals("/p", HttpCodec.target("/p", emptyMap()))
        assertEquals("/p?sessionId=a%20b", HttpCodec.target("/p", mapOf("sessionId" to "a b")))
    }

    private fun bodyOf(vararg headers: String): HttpBody =
        HttpBody.ofRequest(requestOf("POST /x HTTP/1.1\r\n" + headers.joinToString("") { "$it\r\n" } + "\r\n")!!)

    @Test fun requestBodyFraming() {
        assertEquals(HttpBodyKind.NONE, bodyOf().kind)
        assertEquals(HttpBodyKind.NONE, bodyOf("Content-Length: 0").kind)
        bodyOf("Content-Length: 5000000000").let {
            assertEquals(HttpBodyKind.LENGTH, it.kind)
            assertEquals(5_000_000_000, it.length)
        }
        assertEquals(HttpBodyKind.LENGTH, bodyOf("Content-Length: 7", "Content-Length: 7").kind)
        assertEquals(HttpBodyKind.INVALID, bodyOf("Content-Length: 7", "Content-Length: 8").kind)
        assertEquals(HttpBodyKind.INVALID, bodyOf("Content-Length: -1").kind)
        assertEquals(HttpBodyKind.INVALID, bodyOf("Content-Length: abc").kind)
        assertEquals(HttpBodyKind.CHUNKED, bodyOf("Transfer-Encoding: Chunked").kind)
        assertEquals(HttpBodyKind.CHUNKED, bodyOf("Transfer-Encoding: gzip, chunked", "Content-Length: 3").kind)
        assertEquals(HttpBodyKind.INVALID, bodyOf("Transfer-Encoding: gzip").kind)
    }

    @Test fun responseBodyFraming() {
        fun response(text: String) = HttpHeadReader().also { it.feed(bytes(text)) }.response()!!
        assertEquals(HttpBodyKind.NONE, HttpBody.ofResponse(response("HTTP/1.1 204 No Content\r\nContent-Length: 9\r\n\r\n"), "POST").kind)
        assertEquals(HttpBodyKind.NONE, HttpBody.ofResponse(response("HTTP/1.1 200 OK\r\nContent-Length: 9\r\n\r\n"), "HEAD").kind)
        assertEquals(HttpBodyKind.LENGTH, HttpBody.ofResponse(response("HTTP/1.1 200 OK\r\nContent-Length: 9\r\n\r\n"), "POST").kind)
        assertEquals(HttpBodyKind.CHUNKED, HttpBody.ofResponse(response("HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"), "POST").kind)
        assertEquals(HttpBodyKind.UNTIL_CLOSE, HttpBody.ofResponse(response("HTTP/1.1 200 OK\r\n\r\n"), "POST").kind)
    }

    @Test fun chunkedDecoderHandlesEverySplit() {
        val encoded = bytes("5\r\nhello\r\n6;ext=1\r\n world\r\nA\r\n0123456789\r\n0\r\nTrailer: x\r\n\r\nNEXT")
        val expected = "hello world0123456789"
        for (split in 0..encoded.size) {
            val decoder = ChunkedDecoder()
            val out = decoder.feed(encoded, 0, split) + decoder.feed(encoded, split, encoded.size - split)
            assertEquals(expected, out.decodeToString(), "split $split")
            assertTrue(decoder.finished)
            assertFalse(decoder.failed)
            assertEquals(minOf(4, encoded.size - split), decoder.surplus, "split $split")
            assertEquals(expected.length.toLong(), decoder.received)
        }
        val byByte = ChunkedDecoder()
        val out = StringBuilder()
        var surplus = 0
        for (b in encoded) {
            out.append(byByte.feed(byteArrayOf(b)).decodeToString())
            surplus += byByte.surplus
        }
        assertEquals(expected, out.toString())
        assertEquals(4, surplus)
    }

    @Test fun chunkedDecoderEdgeCases() {
        ChunkedDecoder().let {
            assertEquals(0, it.feed(bytes("0\r\n\r\n")).size)
            assertTrue(it.finished)
            assertEquals(0, it.surplus)
        }
        ChunkedDecoder().let {
            assertEquals("ab", it.feed(bytes("2\nab\n0\n\n")).decodeToString())
            assertTrue(it.finished, "bare line feeds")
        }
        ChunkedDecoder().let {
            assertEquals("abc", it.feed(bytes("3\r\nabc")).decodeToString())
            assertFalse(it.finished)
            it.feed(bytes("X"))
            assertTrue(it.failed, "data must be followed by a line end")
        }
        for (bad in listOf("\r\n", "xyz\r\n", "-1\r\n", "1234567890123456\r\n", ";ext\r\n")) {
            assertTrue(ChunkedDecoder().also { it.feed(bytes(bad)) }.failed, bad)
        }
        ChunkedDecoder().let {
            it.feed(bytes("1;" + "x".repeat(9000)))
            assertTrue(it.failed, "endless extension")
        }
        // Binary payload containing CR LF survives.
        val payload = ByteArray(300) { (it % 256).toByte() }
        val decoder = ChunkedDecoder()
        assertContentEquals(payload, decoder.feed(HttpCodec.chunk(payload) + HttpCodec.lastChunk()))
        assertTrue(decoder.finished)
    }

    @Test fun chunkEncoderRoundTrip() {
        assertEquals("5\r\nhello\r\n", HttpCodec.chunk(bytes("hello")).decodeToString())
        assertEquals("b\r\nello world!\r\n", HttpCodec.chunk(bytes("hello world!"), 1, 11).decodeToString())
        assertEquals(0, HttpCodec.chunk(ByteArray(0)).size, "an empty chunk would end the body")
        assertEquals("0\r\n\r\n", HttpCodec.lastChunk().decodeToString())
    }

    @Test fun bodyDecoderWithContentLength() {
        val decoder = HttpBodyDecoder(HttpBody(HttpBodyKind.LENGTH, 10))
        assertFalse(decoder.finished)
        assertEquals("0123", decoder.feed(bytes("0123")).decodeToString())
        assertFalse(decoder.completeAtEnd())
        assertEquals("456789", decoder.feed(bytes("456789GET /")).decodeToString())
        assertTrue(decoder.finished)
        assertEquals(5, decoder.surplus)
        assertEquals(10, decoder.received)
        assertTrue(decoder.completeAtEnd())
        assertEquals(0, decoder.feed(bytes("more")).size)
        assertEquals(4, decoder.surplus)
    }

    @Test fun bodyDecoderOtherKinds() {
        HttpBodyDecoder(HttpBody(HttpBodyKind.NONE, 0)).let {
            assertTrue(it.finished)
            assertEquals(0, it.feed(bytes("abc")).size)
            assertEquals(3, it.surplus)
        }
        HttpBodyDecoder(HttpBody(HttpBodyKind.CHUNKED, 0)).let {
            assertEquals("abc", it.feed(bytes("3\r\nabc\r\n")).decodeToString())
            assertFalse(it.completeAtEnd(), "cut off before the last chunk")
            it.feed(bytes("0\r\n\r\nPOST"))
            assertTrue(it.finished)
            assertEquals(4, it.surplus)
            assertEquals(3, it.received)
        }
        HttpBodyDecoder(HttpBody(HttpBodyKind.CHUNKED, 0)).let {
            it.feed(bytes("zz\r\n"))
            assertTrue(it.failed)
            assertFalse(it.completeAtEnd())
        }
        HttpBodyDecoder(HttpBody(HttpBodyKind.UNTIL_CLOSE, 0)).let {
            assertEquals("abc", it.feed(bytes("abc")).decodeToString())
            assertFalse(it.finished)
            assertTrue(it.completeAtEnd())
        }
        assertTrue(HttpBodyDecoder(HttpBody(HttpBodyKind.INVALID, 0)).failed)
    }

    @Test fun buildsResponses() {
        val ok = HttpCodec.response(HttpReply.json(200, bytes("{\"a\":1}")), keepAlive = true).decodeToString()
        assertEquals("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 7\r\nConnection: keep-alive\r\n\r\n{\"a\":1}", ok)
        assertEquals("HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n", HttpCodec.response(HttpReply.empty(200), keepAlive = false).decodeToString())
        assertEquals("HTTP/1.1 204 No Content\r\nConnection: keep-alive\r\n\r\n", HttpCodec.response(HttpReply.empty(204), keepAlive = true).decodeToString())
        val refused = HttpReply.errorAndClose(403, "Invalid token or IP address")
        assertEquals("Invalid token or IP address", refused.message)
        val text = HttpCodec.response(refused, keepAlive = true).decodeToString()
        assertTrue(text.startsWith("HTTP/1.1 403 Forbidden\r\n"))
        assertTrue("Connection: close\r\n" in text, "a reply that demands closing overrides keep-alive")
        assertTrue(text.endsWith("{\"message\":\"Invalid token or IP address\"}"))
        // Whatever is built must be parseable again.
        val reader = HttpHeadReader().also { it.feed(bytes(text)) }
        val head = reader.response()!!
        assertEquals(403, head.status)
        assertEquals(reader.remainder().size.toLong(), HttpBody.ofResponse(head, "POST").length)
        assertEquals("HTTP/1.1 100 Continue\r\n\r\n", HttpCodec.continueResponse().decodeToString())
    }

    @Test fun buildsRequests() {
        val post = HttpCodec.request("post", "192.168.1.9", 53317, "/api/localsend/v2/register", HttpCodec.JSON, bytes("{}"), keepAlive = false).decodeToString()
        assertEquals(
            "POST /api/localsend/v2/register HTTP/1.1\r\nHost: 192.168.1.9:53317\r\nContent-Type: application/json\r\nContent-Length: 2\r\nConnection: close\r\n\r\n{}",
            post,
        )
        val cancel = HttpCodec.request("POST", "fe80::1", 53317, "/c", null, ByteArray(0), keepAlive = true).decodeToString()
        assertEquals("POST /c HTTP/1.1\r\nHost: [fe80::1]:53317\r\nContent-Length: 0\r\nConnection: keep-alive\r\n\r\n", cancel)
        val get = HttpCodec.request("GET", "h", 1, "/i", null, ByteArray(0), keepAlive = false).decodeToString()
        assertEquals("GET /i HTTP/1.1\r\nHost: h:1\r\nConnection: close\r\n\r\n", get)
        val chunked = HttpCodec.requestHead("POST", "h", 1, "/u", HttpCodec.BINARY, HttpCodec.CHUNKED_LENGTH, keepAlive = false).decodeToString()
        assertTrue("Transfer-Encoding: chunked\r\n" in chunked)
        assertFalse("Content-Length" in chunked)
        val parsed = HttpHeadReader().also { it.feed(bytes(chunked)) }.request()!!
        assertEquals(HttpBodyKind.CHUNKED, HttpBody.ofRequest(parsed).kind)
    }

    @Test fun keepAliveRules() {
        assertTrue(HttpCodec.keepAlive(requestOf("GET / HTTP/1.1\r\n\r\n")!!))
        assertFalse(HttpCodec.keepAlive(requestOf("GET / HTTP/1.1\r\nConnection: Close\r\n\r\n")!!))
        assertFalse(HttpCodec.keepAlive(requestOf("GET / HTTP/1.1\r\nConnection: keep-alive, close\r\n\r\n")!!))
        assertFalse(HttpCodec.keepAlive(requestOf("GET / HTTP/1.0\r\n\r\n")!!))
        assertTrue(HttpCodec.keepAlive(requestOf("GET / HTTP/1.0\r\nConnection: Keep-Alive\r\n\r\n")!!))
        assertTrue(HttpCodec.expectsContinue(requestOf("POST / HTTP/1.1\r\nExpect: 100-Continue\r\n\r\n")!!))
        assertFalse(HttpCodec.expectsContinue(requestOf("POST / HTTP/1.1\r\n\r\n")!!))
    }

    @Test fun pipelinedRequestsOnOneConnection() {
        val stream = bytes(
            "POST /a HTTP/1.1\r\nContent-Length: 3\r\n\r\nabc" +
                "POST /b HTTP/1.1\r\nTransfer-Encoding: chunked\r\n\r\n2\r\nde\r\n0\r\n\r\n" +
                "GET /c HTTP/1.1\r\n\r\n",
        )
        var rest = stream
        val seen = ArrayList<String>()
        repeat(3) {
            val reader = HttpHeadReader()
            assertEquals(HttpHeadState.COMPLETE, reader.feed(rest))
            val request = reader.request()!!
            val decoder = HttpBodyDecoder(HttpBody.ofRequest(request))
            val remainder = reader.remainder()
            val payload = decoder.feed(remainder)
            assertTrue(decoder.finished)
            seen += request.path + "=" + payload.decodeToString()
            rest = remainder.copyOfRange(remainder.size - decoder.surplus, remainder.size)
        }
        assertEquals(listOf("/a=abc", "/b=de", "/c="), seen)
        assertEquals(0, rest.size)
    }
}

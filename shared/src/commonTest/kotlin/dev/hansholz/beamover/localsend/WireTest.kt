package dev.hansholz.beamover.localsend

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTimedValue

class WireTest {
    private fun bytes(text: String) = text.encodeToByteArray()
    private fun json(body: ByteArray): JsonObject = LocalSendWire.json.parseToJsonElement(body.decodeToString()).jsonObject

    private val self = DeviceInfo.local("BeamOver Pixel", "Pixel 9", DeviceType.MOBILE, "AB12", 53317, https = true)

    @Test fun parsesAnnouncementOfLocalSend118() {
        // The Rust core flattens its message and adds only the v2 flag.
        val info = assertNotNull(
            LocalSendWire.decodeDeviceInfo(
                bytes("""{"alias":"Nice Orange","version":"2.2","deviceModel":"Samsung","deviceType":"mobile","fingerprint":"4BADDE53","port":53317,"protocol":"https","download":false,"announce":true}"""),
            ),
        )
        assertEquals("Nice Orange", info.alias)
        assertEquals("2.2", info.version)
        assertEquals("Samsung", info.deviceModel)
        assertEquals(DeviceType.MOBILE, info.deviceType)
        assertEquals("4BADDE53", info.fingerprint)
        assertEquals(53317, info.effectivePort)
        assertTrue(info.isHttps)
        assertTrue(info.wantsAnswer)
        assertTrue(LocalSend.speaksV2(info.version))
    }

    @Test fun parsesAnnouncementOfLocalSend117() {
        // The Dart app sends the v1 flag "announcement" next to "announce" and may send nulls.
        val info = assertNotNull(
            LocalSendWire.decodeDeviceInfo(
                bytes("""{"alias":"Secret Banana","version":"2.1","deviceModel":null,"deviceType":"desktop","fingerprint":"F00D","port":53318,"protocol":"http","download":true,"announcement":true,"announce":true}"""),
            ),
        )
        assertNull(info.deviceModel)
        assertEquals(DeviceType.DESKTOP, info.deviceType)
        assertEquals(53318, info.effectivePort)
        assertFalse(info.isHttps)
        assertTrue(info.download)
        assertTrue(info.wantsAnswer)
        val answer = LocalSendWire.decodeDeviceInfo(bytes("""{"alias":"A","version":"2.1","fingerprint":"F","announcement":false,"announce":false}"""))!!
        assertFalse(answer.wantsAnswer)
    }

    @Test fun missingOptionalFieldsGetProtocolDefaults() {
        // A protocol 1 datagram: no version, port or protocol.
        val v1 = assertNotNull(LocalSendWire.decodeDeviceInfo(bytes("""{"alias":"Old","deviceModel":"Windows","deviceType":"desktop","fingerprint":"x","announcement":true}""")))
        assertEquals("1.0", v1.version)
        assertFalse(LocalSend.speaksV2(v1.version))
        assertNull(v1.port)
        assertEquals(LocalSend.DEFAULT_PORT, v1.effectivePort)
        assertTrue(v1.isHttps, "https is the default")
        assertFalse(v1.download)

        // A register response carries neither port nor protocol, and 1.18 lets fingerprint and download default.
        val response = assertNotNull(LocalSendWire.decodeDeviceInfo(bytes("""{"alias":"Mac","version":"2.2"}""")))
        assertEquals("", response.fingerprint)
        assertEquals(DeviceType.DESKTOP, response.deviceType)
        assertNull(response.announce)
        assertFalse(response.wantsAnswer)
    }

    @Test fun toleratesUnknownAndOddValues() {
        val info = assertNotNull(
            LocalSendWire.decodeDeviceInfo(
                bytes("""{"alias":"X","version":"3.0","deviceType":"smart-fridge","fingerprint":"f","port":"8080","protocol":"HTTP","download":null,"future":{"a":[1,2]},"announce":null}"""),
            ),
        )
        assertEquals(DeviceType.DESKTOP, info.deviceType, "unknown device types read as desktop")
        assertEquals(8080, info.effectivePort)
        assertFalse(info.isHttps)
        assertFalse(info.download)
        assertTrue(LocalSend.speaksV2(info.version))
        assertEquals(DeviceType.HEADLESS, LocalSendWire.decodeDeviceInfo(bytes("""{"deviceType":"Headless"}"""))!!.deviceType)
        assertEquals(DeviceType.DESKTOP, LocalSendWire.decodeDeviceInfo(bytes("""{"deviceType":null}"""))!!.deviceType)
        assertEquals(LocalSend.DEFAULT_PORT, LocalSendWire.decodeDeviceInfo(bytes("""{"port":0}"""))!!.effectivePort)
        assertEquals(LocalSend.DEFAULT_PORT, LocalSendWire.decodeDeviceInfo(bytes("""{"port":70000}"""))!!.effectivePort)
    }

    @Test fun rejectsWhatIsNotAnObject() {
        assertNull(LocalSendWire.decodeDeviceInfo(bytes("")))
        assertNull(LocalSendWire.decodeDeviceInfo(bytes("[1,2]")))
        assertNull(LocalSendWire.decodeDeviceInfo(bytes("{\"alias\":")))
        assertNull(LocalSendWire.decodeDeviceInfo(byteArrayOf(0xFF.toByte(), 0x00, 0x7B)))
        assertNull(LocalSendWire.decodePrepareUploadRequest(bytes("""{"info":{},"files":[]}""")))
    }

    @Test fun fileIdsWithOneHashCodeTakeNoTime() {
        // "Aa" and "BB" have the same hash code, and so has everything made of them.
        val ids = (0 until 50_000).map { n -> (0 until 16).joinToString("") { if (n shr it and 1 == 0) "Aa" else "BB" } }
        val body = bytes("""{"info":{},"files":{${ids.joinToString(",") { "\"$it\":{}" }}}}""")
        val (request, time) = measureTimedValue { LocalSendWire.decodePrepareUploadRequest(body)!! }
        assertEquals(ids, request.files.values.map { it.id }, "in the order of the offer")
        assertEquals(ids[777], request.files.getValue(ids[777]).id)
        assertNull(request.files["Aa"])
        assertTrue(time < 5.seconds, "$time")
    }

    @Test fun versionCheck() {
        assertTrue(LocalSend.speaksV2("2.0"))
        assertTrue(LocalSend.speaksV2("2.1"))
        assertTrue(LocalSend.speaksV2("2"))
        assertFalse(LocalSend.speaksV2("1.0"))
        assertFalse(LocalSend.speaksV2(null))
        assertFalse(LocalSend.speaksV2("abc"))
    }

    @Test fun encodesWhatEachMessageNeeds() {
        val register = json(LocalSendWire.encodeRegister(self.copy(announce = true)))
        // LocalSend 1.18 refuses a register body without any of these.
        assertEquals(setOf("alias", "version", "deviceModel", "deviceType", "fingerprint", "port", "protocol", "download"), register.keys)
        assertEquals("\"2.2\"", register["version"].toString())
        assertEquals("\"mobile\"", register["deviceType"].toString())
        assertEquals("\"https\"", register["protocol"].toString())
        assertEquals("53317", register["port"].toString())
        assertEquals("false", register["download"].toString())

        val response = json(LocalSendWire.encodeInfoResponse(self))
        assertEquals(setOf("alias", "version", "deviceModel", "deviceType", "fingerprint", "download"), response.keys)

        val announcement = json(LocalSendWire.encodeAnnouncement(self, announce = true))
        assertEquals(register.keys + "announce", announcement.keys)
        assertEquals("true", announcement["announce"].toString())
        assertEquals("false", json(LocalSendWire.encodeAnnouncement(self, announce = false))["announce"].toString())

        val anonymous = json(LocalSendWire.encodeRegister(DeviceInfo.local("A", null, DeviceType.DESKTOP, "f", 1, https = false)))
        assertFalse("deviceModel" in anonymous.keys, "absent values are left out, not written as null")
        assertEquals("\"http\"", anonymous["protocol"].toString())
    }

    @Test fun parsesPrepareUploadOfLocalSend118() {
        val request = assertNotNull(
            LocalSendWire.decodePrepareUploadRequest(
                bytes(
                    """{"info":{"alias":"Nice Orange","version":"2.2","deviceModel":"Linux","deviceType":"desktop","fingerprint":"AA","port":53317,"protocol":"https","download":false},
                    "files":{"f1":{"id":"f1","fileName":"my image.png","size":324242,"fileType":"image/png","sha256":"0A1B","preview":"…","metadata":{"modified":"2021-01-01T12:34:56Z","accessed":"2021-01-02T12:34:56Z"}},
                             "f2":{"id":"f2","fileName":"dir/b.bin","size":5000000000,"fileType":"application/octet-stream"}}}""",
                ),
            ),
        )
        assertEquals("Nice Orange", request.info.alias)
        val first = request.files.getValue("f1")
        assertEquals("my image.png", first.fileName)
        assertEquals(324242, first.size)
        assertEquals("0A1B", first.sha256)
        assertEquals("2021-01-01T12:34:56Z", first.metadata?.modified)
        assertEquals("2021-01-02T12:34:56Z", first.metadata?.accessed)
        val second = request.files.getValue("f2")
        assertEquals(5_000_000_000, second.size)
        assertNull(second.sha256)
        assertNull(second.preview)
        assertNull(second.metadata)
        assertNull(LocalSendFiles.messageOf(request.files.values))
    }

    @Test fun parsesPrepareUploadOfLocalSend117() {
        // 1.17 writes the checksum as "hash" and leaves out what is null.
        val request = assertNotNull(
            LocalSendWire.decodePrepareUploadRequest(
                bytes(
                    """{"info":{"alias":"Dart","version":"2.1","deviceModel":"Windows","deviceType":"desktop","fingerprint":"BB","port":53317,"protocol":"https","download":false},
                    "files":{"a":{"id":"a","fileName":"doc.pdf","size":10,"fileType":"application/pdf","hash":"abcdef","metadata":{"modified":"2024-05-01T10:00:00.000Z"}},
                             "b":{"id":"WRONG","fileName":"x.txt","size":3,"fileType":"text/plain"}}}""",
                ),
            ),
        )
        assertEquals("abcdef", request.files.getValue("a").sha256)
        assertNull(request.files.getValue("a").metadata?.accessed)
        assertEquals("b", request.files.getValue("b").id, "the map key is the id uploads refer to")
        assertTrue(request.files.getValue("b").isText)
    }

    @Test fun fileDefaultsForMissingFields() {
        val request = LocalSendWire.decodePrepareUploadRequest(bytes("""{"info":{"alias":"A"},"files":{"k":{"fileName":"n"}}}"""))!!
        val file = request.files.getValue("k")
        assertEquals("k", file.id)
        assertEquals(0, file.size)
        assertEquals(LocalSendFiles.DEFAULT_MIME, file.fileType)
    }

    @Test fun writesSha256NotHash() {
        val body = LocalSendWire.encodePrepareUploadRequest(PrepareUploadRequest(self, mapOf("a" to FileDto("a", "n", 1, "text/plain", "ff", null, null))))
        val file = json(body)["files"]!!.jsonObject["a"]!!.jsonObject
        assertEquals(setOf("id", "fileName", "size", "fileType", "sha256"), file.keys)
    }

    @Test fun prepareUploadResponseRoundTrip() {
        val response = PrepareUploadResponse("s-1", mapOf("a" to "t-a", "b" to "t-b"))
        assertEquals(response, LocalSendWire.decodePrepareUploadResponse(LocalSendWire.encodePrepareUploadResponse(response)))
        val parsed = LocalSendWire.decodePrepareUploadResponse(bytes("""{"sessionId":"mySessionId","files":{"someFileId":"someFileToken"},"extra":1}"""))!!
        assertEquals("mySessionId", parsed.sessionId)
        assertEquals(mapOf("someFileId" to "someFileToken"), parsed.files)
    }

    @Test fun errorBodies() {
        assertEquals("""{"message":"Invalid \"PIN\""}""", LocalSendWire.encodeError("Invalid \"PIN\"").decodeToString())
        assertEquals("Blocked by another session", LocalSendWire.decodeErrorMessage(bytes("""{"message":"Blocked by another session"}""")))
        assertNull(LocalSendWire.decodeErrorMessage(bytes("")))
        assertNull(LocalSendWire.decodeErrorMessage(bytes("""{"message":5}""")))
        assertNull(LocalSendWire.decodeErrorMessage(bytes("<html>")))
    }

    @Test fun recognisesTextMessages() {
        val text = FileDto("i", "i.txt", 5, "text/plain", null, "Hallo", null)
        assertEquals("Hallo", LocalSendFiles.messageOf(listOf(text)))
        assertEquals("Hallo", LocalSendFiles.messageOf(listOf(text.copy(fileType = "text"))), "protocol 1 style type")
        assertNull(LocalSendFiles.messageOf(listOf(text.copy(preview = null))), "a text file without preview is a file")
        assertNull(LocalSendFiles.messageOf(listOf(text.copy(fileType = "image/png"))))
        assertNull(LocalSendFiles.messageOf(listOf(text, text.copy(id = "j"))), "only a single file is a message")
        assertNull(LocalSendFiles.messageOf(emptyList()))
    }

    @Test fun fileNamesCannotEscapeTheDestination() {
        assertEquals("photo.jpg", LocalSendFiles.safeRelativePath("photo.jpg"))
        assertEquals("Urlaub/Tag 1/a.jpg", LocalSendFiles.safeRelativePath("Urlaub/Tag 1/a.jpg"))
        assertEquals("etc/passwd", LocalSendFiles.safeRelativePath("../../etc/passwd"))
        assertEquals("etc/passwd", LocalSendFiles.safeRelativePath("/etc/./passwd"))
        assertEquals("C/Windows/x.dll", LocalSendFiles.safeRelativePath("C:\\Windows\\..\\x.dll"))
        assertEquals("a/b", LocalSendFiles.safeRelativePath("a\\..\\b"))
        assertEquals("ab.txt", LocalSendFiles.safeRelativePath("a\u0000b.txt\n"))
        assertEquals("file", LocalSendFiles.safeRelativePath("../.."))
        assertEquals("project/git/hooks", LocalSendFiles.safeRelativePath("project/. .git/.hooks"), "nothing hidden")
        assertEquals("file", LocalSendFiles.safeRelativePath(""))
    }

    @Test fun deviceInfoDisplayName() {
        assertEquals("BeamOver Pixel", self.displayName)
        assertEquals("Pixel 9", self.copy(alias = " ").displayName)
        assertEquals("LocalSend", DeviceInfo().displayName)
    }

    @Test fun decomposedNamesAreComposedBeforeTheyAreCut() {
        assertEquals("\u00E4/B\u00FCcher.pdf", LocalSendFiles.safeRelativePath("a\u0308/Bu\u0308cher.pdf"))
        // 100 umlauts: 300 bytes decomposed, 200 composed, which is just what a name may have.
        val composed = "\u00E4".repeat(98) + ".txt"
        assertEquals(composed, LocalSendFiles.safeRelativePath("a\u0308".repeat(98) + ".txt"))
        assertEquals(composed, dev.hansholz.beamover.core.Format.safeFileName("a\u0308".repeat(98) + ".txt", "file"))
        assertEquals("plain.txt", LocalSendFiles.safeRelativePath("plain.txt"))
    }

    @Test fun modificationTimes() {
        fun millis(text: String?) = FileMetadata(text, null).modifiedMillis
        assertEquals(946_684_800_000, millis("2000-01-01T00:00:00Z"))
        assertEquals(946_684_800_456, millis("2000-01-01T01:00:00.456789+01:00"))
        for (bad in listOf(null, "", "yesterday", "2000-01-01", "2000-01-01T00:00:00", "1970-01-01T00:00:00Z", "1601-01-01T00:00:00Z")) {
            assertNull(millis(bad), "$bad")
        }
        assertEquals("2000-01-01T00:00:00Z", FileMetadata.modified(946_684_800_000)?.modified)
        assertEquals(946_684_800_456, millis(FileMetadata.modified(946_684_800_456)?.modified))
        assertNull(FileMetadata.modified(0))
        assertNull(FileMetadata.modified(null))
    }
}

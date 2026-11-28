package com.EntropicSoftwareLab.ClipboardShare.quickshare

import com.EntropicSoftwareLab.ClipboardShare.TransferUtils
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.util.Base64
import java.util.UUID

/**
 * Temp-dir fake [QuickShareSink] used by the host-JVM unit tests (where Android SAF / MediaStore
 * providers do not exist): stages `.part` files in [saveDir] and atomically promotes to free leaf
 * names without overwriting existing files.
 */
internal class TempDirQuickShareSink(
    private val saveDir: File,
    private val reserved: Set<String> = emptySet(),
    private val failOnCommit: Boolean = false,
) : QuickShareSink {
    private val lock = Any()
    private val parts = HashMap<String, File>()

    override fun openPart(name: String): OutputStream {
        if (!saveDir.isDirectory && !saveDir.mkdirs()) {
            throw IOException("save folder unavailable")
        }
        val part = File(saveDir, "quickshare-${UUID.randomUUID()}.part")
        val stream = FileOutputStream(part)
        val old = synchronized(lock) { parts.put(name, part) }
        old?.delete()
        return stream
    }

    override fun commit(name: String): String? {
        val part = synchronized(lock) { parts.remove(name) } ?: return null
        if (failOnCommit) {
            part.delete()
            return null
        }
        return try {
            val dir = saveDir.canonicalFile
            val clean = TransferUtils.sanitizeIncomingFileName(name)
            val dot = clean.lastIndexOf('.')
            val stem = if (dot > 0) clean.substring(0, dot) else clean
            val ext = if (dot > 0) clean.substring(dot) else ""
            val taken = reserved.mapTo(HashSet()) { it.lowercase() }
            for (counter in 0..999) {
                val candidate = if (counter == 0) clean else "$stem ($counter)$ext"
                val target = File(dir, candidate)
                if (target.canonicalFile.parentFile != dir) {
                    throw IOException("file name escapes the save folder")
                }
                if (candidate.lowercase() in taken || target.exists() || File(dir, "$candidate.part").exists()) {
                    continue
                }
                try {
                    Files.move(part.toPath(), target.toPath())
                    return target.name
                } catch (_: FileAlreadyExistsException) {
                    continue
                }
            }
            null
        } finally {
            if (part.exists()) part.delete()
        }
    }

    override fun discard(name: String) {
        val part = synchronized(lock) { parts.remove(name) } ?: return
        part.delete()
    }
}

class QuickShareWireAndFilesTest {

    @get:Rule val folder = TemporaryFolder()

    // --- framing -----------------------------------------------------------------------------

    @Test
    fun framesRoundTripWithABigEndianLength() {
        val out = ByteArrayOutputStream()
        val big = ByteArray(70_000) { it.toByte() }
        QuickShareFraming.write(out, byteArrayOf(5, 6, 7))
        QuickShareFraming.write(out, big)
        assertArrayEquals(byteArrayOf(0, 0, 0, 3, 5, 6, 7), out.toByteArray().copyOf(7))
        val input = ByteArrayInputStream(out.toByteArray())
        assertArrayEquals(byteArrayOf(5, 6, 7), QuickShareFraming.read(input, 100_000))
        assertArrayEquals(big, QuickShareFraming.read(input, 100_000))
        assertNull(QuickShareFraming.read(input, 100_000))
    }

    @Test
    fun rejectsTruncatedFrames() {
        listOf(byteArrayOf(0), byteArrayOf(0, 0, 0), byteArrayOf(0, 0, 0, 4, 1, 2)).forEach { data ->
            assertThrows(EOFException::class.java) { QuickShareFraming.read(ByteArrayInputStream(data), 100) }
        }
    }

    @Test
    fun rejectsBadLengthsBeforeAllocating() {
        listOf(
            byteArrayOf(0, 0, 0, 0), // empty
            byteArrayOf(0, 0, 0, 101), // over the cap
            byteArrayOf(0x7f, -1, -1, -1), // 2 GiB
            byteArrayOf(-1, -1, -1, -1), // negative
        ).forEach { header ->
            assertThrows(QuickShareProtocolException::class.java) {
                QuickShareFraming.read(ByteArrayInputStream(header), 100)
            }
        }
    }

    // --- advert and endpoint info ------------------------------------------------------------

    @Test
    fun instanceNameMatchesTheNearbyLayout() {
        assertEquals("I2FiY2T8n14AAA", QuickShareEndpoint.instanceName("abcd".toByteArray()))
        assertEquals(4, QuickShareEndpoint.randomEndpointId().size)
    }

    @Test
    fun endpointInfoCarriesVisibleDeviceTypeAndName() {
        val laptop = QuickShareEndpoint.endpointInfo("Joseph's PC – ✓")
        assertEquals(6, laptop[0].toInt()) // default device type 3 (laptop) << 1, hidden bit clear
        assertEquals(laptop.size - 18, laptop[17].toInt())
        assertEquals("Joseph's PC – ✓", QuickShareEndpoint.parseDeviceName(laptop))

        val phone = QuickShareEndpoint.endpointInfo("Pixel 9", deviceType = QuickShareEndpoint.DEVICE_TYPE_PHONE)
        assertEquals(2, phone[0].toInt()) // device type 1 (phone) << 1, hidden bit clear
        assertEquals("Pixel 9", QuickShareEndpoint.parseDeviceName(phone))

        // The whole base64 TXT entry "n=..." has to fit in 255 bytes.
        val longest = QuickShareEndpoint.endpointInfo("名".repeat(500), deviceType = QuickShareEndpoint.DEVICE_TYPE_PHONE)
        assertTrue(2 + Base64.getUrlEncoder().withoutPadding().encodeToString(longest).length <= 255)
    }

    @Test
    fun longNamesAreCutBetweenCharacters() {
        val name = "📱".repeat(100) // 4 bytes and 2 UTF-16 units each
        val parsed = QuickShareEndpoint.parseDeviceName(QuickShareEndpoint.endpointInfo(name))
        assertEquals("📱".repeat(QuickShareEndpoint.MAX_NAME_BYTES / 4), parsed)
    }

    @Test
    fun unreadableEndpointInfoGivesNoName() {
        assertNull(QuickShareEndpoint.parseDeviceName(ByteArray(0)))
        assertNull(QuickShareEndpoint.parseDeviceName(ByteArray(17)))
        val hidden = QuickShareEndpoint.endpointInfo("x").also { it[0] = (it[0].toInt() or 0x10).toByte() }
        assertNull(QuickShareEndpoint.parseDeviceName(hidden))
        val lying = QuickShareEndpoint.endpointInfo("abc").also { it[17] = 100 }
        assertNull(QuickShareEndpoint.parseDeviceName(lying))
    }

    @Test
    fun senderNamesAreMadeSafeToShow() {
        assertEquals("Pixelgnp.exe", QuickShareEndpoint.displayName("Pi\u202Exel\n\u0007gnp.exe\u2066"))
        assertEquals("Quick Share", QuickShareEndpoint.displayName("  \u200B "))
        assertEquals("Quick Share", QuickShareEndpoint.displayName(null))
        assertEquals(64, QuickShareEndpoint.displayName("a".repeat(500)).length)
    }

    // --- incoming file names & sink ----------------------------------------------------------

    @Test
    fun wireFileNamesAreSanitized() {
        assertEquals("evil.exe", TransferUtils.sanitizeIncomingFileName("..\\..\\Startup\\evil.exe"))
        assertEquals("passwd", TransferUtils.sanitizeIncomingFileName("/etc/passwd"))
        assertEquals("received_file", TransferUtils.sanitizeIncomingFileName(".."))
        assertEquals("received_file", TransferUtils.sanitizeIncomingFileName(""))
        assertEquals("_CON.txt", TransferUtils.sanitizeIncomingFileName("CON.txt"))
        assertEquals("_nul.tar.gz", TransferUtils.sanitizeIncomingFileName("nul.tar.gz"))
        assertEquals("a.exe", TransferUtils.sanitizeIncomingFileName("a.exe. . ."))
        assertEquals("invoicefdp.exe", TransferUtils.sanitizeIncomingFileName("invoice\u202Efdp.exe"))
        assertEquals("abc", TransferUtils.sanitizeIncomingFileName("a:b<>|?*\"c\u0001"))
        val long = TransferUtils.sanitizeIncomingFileName("é".repeat(400) + ".jpg")
        assertTrue(long.toByteArray().size <= 200 && long.endsWith(".jpg"))
    }

    @Test
    fun sinkNeverReplacesAnExistingFile() {
        val dir = folder.newFolder()
        File(dir, "photo.jpg").writeText("mine")
        val sink = TempDirQuickShareSink(dir)

        sink.openPart("photo.jpg").use { it.write("theirs".toByteArray()) }
        assertEquals("photo (1).jpg", sink.commit("photo.jpg"))
        assertEquals("mine", File(dir, "photo.jpg").readText())
        assertEquals("theirs", File(dir, "photo (1).jpg").readText())

        sink.openPart("photo.jpg").use { it.write("again".toByteArray()) }
        assertEquals("photo (2).jpg", sink.commit("photo.jpg"))
        assertEquals("again", File(dir, "photo (2).jpg").readText())
    }

    @Test
    fun sinkSkipsNamesOtherTransfersHoldAndPreservesDotFiles() {
        val dir = folder.newFolder()
        File(dir, "a.txt.part").writeText("a paired device is writing this")
        File(dir, ".env").writeText("")
        File(dir, "README").writeText("")
        val sink = TempDirQuickShareSink(dir, reserved = setOf("A (1).TXT"))

        sink.openPart("a.txt").use { it.write("x".toByteArray()) }
        assertEquals("a (2).txt", sink.commit("a.txt"))
        assertTrue(File(dir, "a (2).txt").isFile)

        sink.openPart(".env").use {}
        assertEquals(".env (1)", sink.commit(".env"))
        assertTrue(File(dir, ".env (1)").isFile)

        sink.openPart("README").use {}
        assertEquals("README (1)", sink.commit("README"))
        assertTrue(File(dir, "README (1)").isFile)
    }

    @Test
    fun finalizingRefusesToLeaveTheSaveFolder() {
        val root = folder.newFolder()
        val parent = File(root, "sub")
        val dir = File(parent, "target").apply { mkdirs() }
        val sink = TempDirQuickShareSink(dir)
        val hostileNames = listOf(
            "../../evil.txt",
            "..\\x",
            "/abs/x",
            "a/b/c.txt",
            "..",
            "../..",
            "..\\..\\escaped.txt",
            "C:\\Windows\\evil.txt",
            "C:evil.txt",
        )
        for (raw in hostileNames) {
            val sanitized = TransferUtils.sanitizeIncomingFileName(raw)
            assertFalse("separator left in $sanitized", '/' in sanitized || '\\' in sanitized)
            assertEquals(dir.canonicalFile, File(dir, sanitized).canonicalFile.parentFile)

            sink.openPart(raw).use { it.write("payload".toByteArray()) }
            val savedName = sink.commit(raw)
            assertTrue("expected non-null saved name for $raw", savedName != null)
            val savedFile = File(dir, checkNotNull(savedName))
            assertTrue(savedFile.isFile)
            assertEquals(dir.canonicalFile, savedFile.canonicalFile.parentFile)
        }
        assertEquals(listOf("sub"), root.list().orEmpty().toList())
        assertEquals(listOf("target"), parent.list().orEmpty().toList())
    }

    @Test
    fun sinkDiscardRemovesPartFileAndLeavesNothing() {
        val dir = folder.newFolder()
        val sink = TempDirQuickShareSink(dir)
        sink.openPart("video.mp4").use { it.write(ByteArray(128)) }
        assertEquals(1, dir.list().orEmpty().count { it.endsWith(".part") })

        sink.discard("video.mp4")
        assertEquals(0, dir.list().orEmpty().size)
        assertNull(sink.commit("video.mp4"))
    }
}

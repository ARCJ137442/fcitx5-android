/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync

import org.fcitx.fcitx5.android.lib.sync.drop.DropApplier
import org.fcitx.fcitx5.android.lib.sync.drop.DropNoOp
import org.fcitx.fcitx5.android.lib.sync.drop.DropReader
import org.fcitx.fcitx5.android.lib.sync.drop.DropSource
import org.fcitx.fcitx5.android.lib.sync.drop.DropStamp
import org.fcitx.fcitx5.android.lib.sync.drop.DropStampCodec
import org.fcitx.fcitx5.android.lib.sync.scan.Hashing
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The drop handshake: a delivery is either complete and verified, or ignored.
 *
 * The interesting cases are all rejections, because the reader is the only
 * thing standing between an arbitrary file in shared storage and the engine.
 */
class DropReaderTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var drop: File
    private lateinit var rime: File

    @Before
    fun setUp() {
        drop = File(tmp.root, "drop").apply { mkdirs() }
        rime = File(tmp.root, "rime").apply { mkdirs() }
    }

    @Test
    fun `a complete delivery is read with verified bytes`() {
        val text = "碼表內容\n".toByteArray(Charsets.UTF_8)
        writeDrop("flypy.txt", text, requestId = "req-1")

        val reading = DropReader.read(DropSource.OnDisk(drop))

        assertTrue(reading is DropReader.Reading.Ready)
        val ready = reading as DropReader.Reading.Ready
        assertEquals("req-1", ready.stamp.requestId)
        assertEquals(text.toList(), ready.files.getValue("flypy.txt").toList())
    }

    @Test
    fun `no stamp means nothing was delivered`() {
        assertEquals(DropReader.Reading.Absent, DropReader.read(DropSource.OnDisk(drop)))
        assertFalse(File(drop, DropStampCodec.FILE_NAME).exists())
    }

    @Test
    fun `a hash mismatch is rejected`() {
        writeDrop("flypy.txt", "one".toByteArray(), requestId = "req-2")
        File(drop, "flypy.txt").writeText("two")

        val reading = DropReader.read(DropSource.OnDisk(drop))

        assertTrue(reading is DropReader.Reading.Invalid)
        assertTrue((reading as DropReader.Reading.Invalid).reason.contains("sha256"))
    }

    @Test
    fun `a file larger than the stamp is rejected`() {
        writeDrop("flypy.txt", "abc".toByteArray(), requestId = "req-3")
        // Growing the file must not be silently truncated to a matching hash.
        File(drop, "flypy.txt").writeText("abcdef")

        val reading = DropReader.read(DropSource.OnDisk(drop))

        assertTrue(reading is DropReader.Reading.Invalid)
        assertTrue((reading as DropReader.Reading.Invalid).reason.contains("无法读取"))
    }

    @Test
    fun `a file shorter than the stamp is rejected`() {
        writeDrop("flypy.txt", "abcdef".toByteArray(), requestId = "req-3b")
        File(drop, "flypy.txt").writeText("abc")

        val reading = DropReader.read(DropSource.OnDisk(drop))

        assertTrue(reading is DropReader.Reading.Invalid)
        assertTrue((reading as DropReader.Reading.Invalid).reason.contains("长度"))
    }

    @Test
    fun `a missing file is rejected`() {
        writeDrop("flypy.txt", "abc".toByteArray(), requestId = "req-4")
        File(drop, "flypy.txt").delete()

        val reading = DropReader.read(DropSource.OnDisk(drop))

        assertTrue(reading is DropReader.Reading.Invalid)
        assertTrue((reading as DropReader.Reading.Invalid).reason.contains("缺少文件"))
    }

    @Test
    fun `an excluded path is rejected`() {
        // user.yaml is per-installation data; a delivery must not be able to
        // replace it.
        writeDrop("user.yaml", "var:".toByteArray(), requestId = "req-5")

        val reading = DropReader.read(DropSource.OnDisk(drop))

        assertTrue(reading is DropReader.Reading.Invalid)
        assertTrue((reading as DropReader.Reading.Invalid).reason.contains("排除项"))
    }

    @Test
    fun `a traversal path is rejected`() {
        val stamp = DropStamp(
            requestId = "req-6",
            files = mapOf("../escape.txt" to DropStamp.DropFile("00", 1)),
        )
        File(drop, DropStampCodec.FILE_NAME).writeText(DropStampCodec.encode(stamp))

        val reading = DropReader.read(DropSource.OnDisk(drop))

        assertTrue(reading is DropReader.Reading.Invalid)
    }

    @Test
    fun `an unparsable stamp is rejected`() {
        File(drop, DropStampCodec.FILE_NAME).writeText("{ not json")

        val reading = DropReader.read(DropSource.OnDisk(drop))

        assertTrue(reading is DropReader.Reading.Invalid)
    }

    @Test
    fun `applying a delivery backs the old copy up and writes the new bytes`() {
        val old = "old".toByteArray()
        val new = "new".toByteArray()
        File(rime, "flypy.txt").writeBytes(old)
        writeDrop("flypy.txt", new, requestId = "req-7")
        val ready = DropReader.read(DropSource.OnDisk(drop)) as DropReader.Reading.Ready

        val applied = DropApplier(rime, File(tmp.root, "backup"))
            .apply(ready.stamp, ready.files)

        assertTrue(applied is DropApplier.Applied.Written)
        assertEquals("new", File(rime, "flypy.txt").readText())
        val outcome = (applied as DropApplier.Applied.Written)
            .outcomes.getValue("flypy.txt")
        assertEquals(Hashing.sha256(new), outcome.sha256)
        val backup = outcome.backupPath
        assertTrue("旧版应被保留", backup != null && File(backup).readText() == "old")
    }

    @Test
    fun `applying to a path that does not exist yet reports no backup`() {
        writeDrop("custom_phrase.txt", "x".toByteArray(), requestId = "req-8")
        val ready = DropReader.read(DropSource.OnDisk(drop)) as DropReader.Reading.Ready

        val applied = DropApplier(rime, File(tmp.root, "backup"))
            .apply(ready.stamp, ready.files)

        val outcome = (applied as DropApplier.Applied.Written)
            .outcomes.getValue("custom_phrase.txt")
        assertTrue(outcome.written)
        assertNull(outcome.backupPath)
    }

    @Test
    fun `the stamp carries the writer's timestamp through decoding`() {
        // The unattended path refuses a delivery older than the newest one
        // already applied, so a reinstall cannot replay a stale stamp over a
        // newer table. That guard is only possible if the field survives the
        // round trip.
        val bytes = "x".toByteArray()
        val stamp = DropStamp(
            requestId = "req-9",
            files = mapOf("flypy.txt" to DropStamp.DropFile(Hashing.sha256(bytes), 1)),
            writtenAt = 1_767_000_000_000,
        )
        val decoded = DropStampCodec.decode(DropStampCodec.encode(stamp))

        assertEquals(1_767_000_000_000, decoded?.writtenAt)
        assertEquals("req-9", decoded?.requestId)
    }

    @Test
    fun `a delivery matching the disk is a no-op`() {
        // A stamp can sit in the drop directory for hours and outlive the
        // content it describes. Applying it then would not be "import this
        // edit", it would be "revert to an older table" — so identical bytes
        // must be recognised as nothing to do.
        val bytes = "same".toByteArray()
        File(rime, "flypy.txt").writeBytes(bytes)
        val stamp = DropStamp(
            requestId = "req-10",
            files = mapOf("flypy.txt" to DropStamp.DropFile(Hashing.sha256(bytes), 4)),
        )

        assertTrue(DropNoOp.matches(rime, stamp))
    }

    @Test
    fun `a delivery differing from the disk is not a no-op`() {
        File(rime, "flypy.txt").writeText("old")
        val stamp = DropStamp(
            requestId = "req-11",
            files = mapOf("flypy.txt" to DropStamp.DropFile(Hashing.sha256("new".toByteArray()), 3)),
        )

        assertFalse(DropNoOp.matches(rime, stamp))
    }

    @Test
    fun `a missing target file is not a no-op`() {
        val stamp = DropStamp(
            requestId = "req-12",
            files = mapOf("custom_phrase.txt" to DropStamp.DropFile("00", 1)),
        )

        assertFalse(DropNoOp.matches(rime, stamp))
    }

    @Test
    fun `an empty stamp is never a no-op`() {
        // Nothing declared means nothing is known about the disk; calling that
        // "already applied" would let an empty delivery masquerade as success.
        assertFalse(DropNoOp.matches(rime, DropStamp("req-13", emptyMap())))
    }

    private fun writeDrop(path: String, bytes: ByteArray, requestId: String) {
        val file = File(drop, path)
        file.parentFile?.mkdirs()
        file.writeBytes(bytes)
        val stamp = DropStamp(
            requestId = requestId,
            files = mapOf(
                path to DropStamp.DropFile(
                    sha256 = Hashing.sha256(bytes),
                    size = bytes.size.toLong(),
                )
            ),
            writtenAt = 1_000,
        )
        File(drop, DropStampCodec.FILE_NAME).writeText(DropStampCodec.encode(stamp))
    }
}

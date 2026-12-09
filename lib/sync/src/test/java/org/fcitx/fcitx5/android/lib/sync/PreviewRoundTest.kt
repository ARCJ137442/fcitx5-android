/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync

import org.fcitx.fcitx5.android.lib.sync.engine.Endpoint
import org.fcitx.fcitx5.android.lib.sync.engine.FollowPlan
import org.fcitx.fcitx5.android.lib.sync.engine.RoundReport
import org.fcitx.fcitx5.android.lib.sync.engine.SyncEngine
import org.fcitx.fcitx5.android.lib.sync.engine.SyncNet
import org.fcitx.fcitx5.android.lib.sync.engine.SyncServer
import org.fcitx.fcitx5.android.lib.sync.engine.groupHandleOf
import org.fcitx.fcitx5.android.lib.sync.engine.runClientRound
import org.fcitx.fcitx5.android.lib.sync.engine.runPreviewRound
import org.fcitx.fcitx5.android.lib.sync.plan.DeviceFileStatus
import org.fcitx.fcitx5.android.lib.sync.plan.FileState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * The read-only round the sync screen paints its tree from.
 *
 * The point of these tests is the negative: a preview must produce the same
 * plan a real round would, while touching nothing on either device.
 */
class PreviewRoundTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val groupId = "RIME-TEST-0002"
    private val groupKey = ByteArray(32) { (it * 5 + 3).toByte() }

    private lateinit var rootA: File
    private lateinit var rootB: File
    private lateinit var a: Endpoint
    private lateinit var b: Endpoint

    private var server: SyncServer? = null
    private val serverFailure = AtomicReference<Throwable>()

    @Before
    fun setUp() {
        rootA = File(tmp.root, "A/data/rime").apply { mkdirs() }
        rootB = File(tmp.root, "B/data/rime").apply { mkdirs() }
        a = Endpoint.open(rootA, Endpoint.metaDirFor(rootA))
        b = Endpoint.open(rootB, Endpoint.metaDirFor(rootB))
        a.adoptIdentity("device-a", "平板", groupId)
        b.adoptIdentity("device-b", "手机", groupId)
    }

    @After
    fun tearDown() {
        // The accept thread reports after the client returns; give it a moment
        // so a server-side failure cannot pass unnoticed.
        Thread.sleep(100)
        server?.stop()
        serverFailure.get()?.let { throw AssertionError("服务端出错", it) }
    }

    @Test
    fun `a preview reports the plan a real round would apply`() {
        write(rootA, "a.txt", "hello")
        write(rootB, "b.txt", "world")

        val preview = preview()

        assertEquals("device-b", preview.peerDeviceId)
        assertEquals("手机", preview.peerDeviceName)
        assertTrue(preview.scanComplete)
        // Each side holds one file the other lacks, so the plan has two
        // resolutions and no conflicts.
        assertEquals(
            setOf("a.txt", "b.txt"),
            preview.plan.resolutions.map { it.path }.toSet(),
        )
        assertTrue(preview.plan.conflicts.isEmpty())
        val onPeer = preview.plan.byPath("a.txt")!!
            .devices.first { it.deviceId == "device-b" }
        assertEquals(DeviceFileStatus.ABSENT, onPeer.status)
    }

    @Test
    fun `a preview writes nothing on either device`() {
        write(rootA, "a.txt", "hello")

        preview()

        assertFalse("the peer must not receive files from a preview", File(rootB, "a.txt").exists())
        assertFalse(File(rootB, "custom_phrase.txt").exists())
        // A preview that saved its scan would leave a baseline behind, and the
        // next real round would think the file was already agreed.
        assertFalse(
            "a preview must not change the peer's baseline",
            b.current.baseline.containsKey("a.txt"),
        )
    }

    @Test
    fun `the peer reports a preview as a preview instead of a failure`() {
        write(rootA, "a.txt", "hello")
        val report = previewRoundReport()

        assertTrue(report.previewed)
        assertTrue(report.errors.toString(), report.errors.isEmpty())
    }

    @Test
    fun `a preview followed by a real round converges`() {
        write(rootA, "a.txt", "hello")
        preview()

        val report = sync()

        assertEquals("hello", File(rootB, "a.txt").readText())
        assertTrue(report.errors.isEmpty())
        assertFalse(report.previewed)
    }

    @Test
    fun `a conflicting pair shows up as a conflict, not a guess`() {
        write(rootA, "c.txt", "base", mtime = 1_000)
        sync()

        write(rootA, "c.txt", "tablet", mtime = 5_000)
        write(rootB, "c.txt", "phone", mtime = 5_000)

        val preview = preview()

        val resolution = preview.plan.byPath("c.txt")!!
        assertEquals(FileState.CONFLICT, resolution.state)
        assertTrue("a tie must be surfaced for a decision", resolution.needsUserChoice)
    }

    @Test
    fun `a preview brings the peer's side of a conflict for the diff view`() {
        write(rootA, "c.txt", "tablet version", mtime = 1_000)
        sync()
        write(rootA, "c.txt", "tablet edit", mtime = 5_000)
        write(rootB, "c.txt", "phone edit", mtime = 5_000)

        val preview = preview()

        assertEquals("phone edit", preview.peerContent("c.txt")?.toString(Charsets.UTF_8))
        // And the local side is read straight off disk by the caller.
        assertEquals("tablet edit", File(rootA, "c.txt").readText())
    }

    @Test
    fun `a preview does not pull a conflict file beyond the size budget`() {
        val huge = ByteArray(600_000) { 'x'.code.toByte() }
        writeBytes(rootA, "big.txt", huge, mtime = 1_000)
        sync()
        writeBytes(rootA, "big.txt", ByteArray(600_000) { 'a'.code.toByte() }, mtime = 5_000)
        writeBytes(rootB, "big.txt", ByteArray(600_000) { 'b'.code.toByte() }, mtime = 5_000)

        val preview = preview()

        assertEquals(FileState.CONFLICT, preview.plan.byPath("big.txt")!!.state)
        assertFalse(preview.peerContents.containsKey("big.txt"))
    }

    // ------------------------------------------------------------- plumbing

    private fun preview() = runPreviewRound(
        host = "127.0.0.1",
        port = startServer().boundPort,
        engine = SyncEngine(a, groupKey),
        groupHandle = groupHandleOf(groupId),
    )

    private fun previewRoundReport(): RoundReport {
        val captured = AtomicReference<RoundReport>()
        val latch = CountDownLatch(1)
        val started = startServer(onRound = {
            captured.set(it)
            latch.countDown()
        })
        runPreviewRound(
            host = "127.0.0.1",
            port = started.boundPort,
            engine = SyncEngine(a, groupKey),
            groupHandle = groupHandleOf(groupId),
        )
        assertTrue("对端从未报告本轮结果", latch.await(30, TimeUnit.SECONDS))
        return captured.get()
    }

    private fun startServer(onRound: (RoundReport) -> Unit = {}): SyncServer {
        server?.stop()
        val started = SyncServer(
            port = 0,
            groupKey = groupKey,
            engineFactory = { SyncEngine(b, groupKey) },
            onRound = onRound,
            onError = { serverFailure.compareAndSet(null, it) },
        )
        started.start()
        server = started
        assertNotNull(started.boundPort)
        return started
    }

    private fun sync(): RoundReport = runClientRound(
        host = "127.0.0.1",
        port = startServer().boundPort,
        engine = SyncEngine(a, groupKey),
        groupKey = groupKey,
        groupHandle = groupHandleOf(groupId),
        decisions = FollowPlan,
    )

    private fun write(root: File, path: String, text: String, mtime: Long = 0) =
        writeBytes(root, path, text.toByteArray(Charsets.UTF_8), mtime)

    private fun writeBytes(root: File, path: String, bytes: ByteArray, mtime: Long = 0) {
        val file = File(root, path)
        file.parentFile?.mkdirs()
        file.writeBytes(bytes)
        if (mtime > 0) file.setLastModified(mtime)
    }
}

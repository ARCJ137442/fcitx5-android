/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync

import org.fcitx.fcitx5.android.lib.sync.engine.Decisions
import org.fcitx.fcitx5.android.lib.sync.engine.DeleteSnapshot
import org.fcitx.fcitx5.android.lib.sync.engine.Endpoint
import org.fcitx.fcitx5.android.lib.sync.engine.FollowPlan
import org.fcitx.fcitx5.android.lib.sync.engine.MapDecisions
import org.fcitx.fcitx5.android.lib.sync.engine.RoundReport
import org.fcitx.fcitx5.android.lib.sync.engine.SyncEngine
import org.fcitx.fcitx5.android.lib.sync.engine.SyncNet
import org.fcitx.fcitx5.android.lib.sync.plan.Planner
import org.fcitx.fcitx5.android.lib.sync.engine.groupHandleOf
import org.fcitx.fcitx5.android.lib.sync.engine.runClientRound
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.ServerSocket

/**
 * Two devices, two temporary directories, one real TCP connection.
 *
 * These tests are the P1 acceptance criterion: every scenario runs through the
 * same [SyncEngine] the app uses, only the sync root is a temporary directory.
 */
class LoopbackSyncTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val groupId = "RIME-TEST-0001"
    private val groupKey = ByteArray(32) { (it * 7 + 11).toByte() }

    private lateinit var rootA: File
    private lateinit var rootB: File
    private lateinit var a: Endpoint
    private lateinit var b: Endpoint

    @Before
    fun setUp() {
        rootA = File(tmp.root, "A/data/rime").apply { mkdirs() }
        rootB = File(tmp.root, "B/data/rime").apply { mkdirs() }
        a = Endpoint.open(rootA, Endpoint.metaDirFor(rootA))
        b = Endpoint.open(rootB, Endpoint.metaDirFor(rootB))
        a.adoptIdentity("device-a", "平板", groupId)
        b.adoptIdentity("device-b", "手机", groupId)
    }

    // ------------------------------------------------------------ scenarios

    @Test
    fun `first sync copies every file to the empty device`() {
        write(rootA, "a.txt", "hello")
        write(rootA, "sub/b.txt", "world")

        val report = sync()

        assertEquals(setOf("a.txt", "sub/b.txt"), report.applied.toSet())
        assertTrue(report.errors.toString(), report.errors.isEmpty())
        assertEquals("hello", File(rootB, "a.txt").readText())
        assertEquals("world", File(rootB, "sub/b.txt").readText())
    }

    @Test
    fun `an edit on the server reaches the client`() {
        write(rootA, "a.txt", "base", mtime = 1_000)
        sync()

        write(rootB, "a.txt", "changed by phone", mtime = 9_000)
        val report = sync()

        assertEquals("changed by phone", File(rootA, "a.txt").readText())
        assertTrue(report.applied.contains("a.txt"))
    }

    @Test
    fun `an edit on the client reaches the server`() {
        write(rootA, "a.txt", "base", mtime = 1_000)
        sync()

        write(rootA, "a.txt", "changed by tablet", mtime = 9_000)
        sync()

        assertEquals("changed by tablet", File(rootB, "a.txt").readText())
    }

    @Test
    fun `binary content survives the round trip`() {
        val bytes = ByteArray(1_000) { (it % 256).toByte() }
        writeBytes(rootA, "binary.bin", bytes)
        sync()
        assertTrue(bytes.contentEquals(File(rootB, "binary.bin").readBytes()))
    }

    @Test
    fun `a file larger than one chunk arrives intact`() {
        val bytes = ByteArray(200_000) { ((it * 31) % 251).toByte() }
        writeBytes(rootA, "big.txt", bytes)
        sync()
        assertTrue(bytes.contentEquals(File(rootB, "big.txt").readBytes()))
    }

    @Test
    fun `a conflict picks the newer version and keeps the loser`() {
        write(rootA, "c.txt", "base", mtime = 1_000)
        sync()

        write(rootA, "c.txt", "from tablet", mtime = 2_000)
        write(rootB, "c.txt", "from phone", mtime = 9_000)

        val report = sync()

        assertEquals("from phone", File(rootA, "c.txt").readText())
        assertEquals("from phone", File(rootB, "c.txt").readText())
        val backup = File(a.metaDir, "conflicts/${report.roundId}/c.txt")
        assertTrue("losing version must be kept: $backup", backup.exists())
        assertEquals("from tablet", backup.readText())
    }

    @Test
    fun `a tie inside the window is skipped instead of guessed`() {
        write(rootA, "t.txt", "base", mtime = 1_000)
        sync()

        write(rootA, "t.txt", "tablet edit", mtime = 5_000)
        write(rootB, "t.txt", "phone edit", mtime = 5_000)

        val report = sync()

        assertEquals("tablet edit", File(rootA, "t.txt").readText())
        assertEquals("phone edit", File(rootB, "t.txt").readText())
        assertTrue("t.txt must be reported as skipped", report.skipped.contains("t.txt"))
    }

    @Test
    fun `a delete is not propagated without a decision`() {
        write(rootA, "d.txt", "content", mtime = 1_000)
        sync()

        File(rootB, "d.txt").delete()
        val report = sync()

        assertTrue(File(rootA, "d.txt").exists())
        assertTrue(report.skipped.contains("d.txt"))
    }

    @Test
    fun `a confirmed delete removes both copies and keeps a trash copy`() {
        write(rootA, "d.txt", "content", mtime = 1_000)
        sync()
        File(rootB, "d.txt").delete()
        sync() // observe the delete, do not act on it

        val resolution = Planner.plan(listOf(a.manifest(), b.manifest()))
            .byPath("d.txt")!!
        val report = sync(
            decisions = MapDecisions(
                mapOf(
                    "d.txt" to Decisions.Choice.ConfirmedDelete(
                        DeleteSnapshot.capture(resolution)
                    )
                )
            )
        )

        assertFalse(File(rootA, "d.txt").exists())
        assertFalse(File(rootB, "d.txt").exists())
        val trash = File(a.metaDir, "trash/${report.roundId}/d.txt")
        assertTrue("deleted file must be recoverable: $trash", trash.exists())
        assertEquals("content", trash.readText())
    }

    @Test
    fun `restoring from the peer wins over a delete`() {
        write(rootA, "r.txt", "keep me", mtime = 1_000)
        sync()
        File(rootB, "r.txt").delete()
        sync()

        val report = sync(
            decisions = MapDecisions(mapOf("r.txt" to Decisions.Choice.Adopt(
                sha256Of("keep me")
            )))
        )

        assertEquals("keep me", File(rootB, "r.txt").readText())
        assertTrue(report.errors.isEmpty())
    }

    @Test
    fun `excluded paths never enter the plan`() {
        write(rootB, "user.yaml", "installation")
        write(rootB, "installation.yaml", "install")
        write(rootB, "build/x.txt", "compiled")
        write(rootB, "flypy.userdb/data", "leveldb")
        write(rootB, "custom_phrase.txt", "测试\tcsyt\t100")

        sync()

        assertFalse(File(rootA, "user.yaml").exists())
        assertFalse(File(rootA, "installation.yaml").exists())
        assertFalse(File(rootA, "build/x.txt").exists())
        assertFalse(File(rootA, "flypy.userdb/data").exists())
        assertTrue(File(rootA, "custom_phrase.txt").exists())
    }

    @Test
    fun `a wrong group key is refused`() {
        write(rootA, "a.txt", "x")
        try {
            sync(clientKey = ByteArray(32) { 42 })
            fail("the handshake must reject a different key")
        } catch (expected: IOException) {
            assertTrue(
                "unexpected message: ${expected.message}",
                expected.message?.isNotEmpty() == true,
            )
        }
        assertFalse(File(rootB, "a.txt").exists())
    }

    @Test
    fun `an empty round changes nothing`() {
        write(rootA, "a.txt", "same", mtime = 1_000)
        sync()
        val before = File(rootB, "a.txt").readText()
        val report = sync()
        assertEquals(before, File(rootB, "a.txt").readText())
        assertTrue(report.errors.isEmpty())
    }

    @Test
    fun `a synced file is not rewritten on the next round`() {
        write(rootA, "once.txt", "value", mtime = 1_000)
        sync()
        val mtime = File(rootB, "once.txt").lastModified()
        val report = sync()
        assertEquals(
            "a SYNCED file must not be written again",
            mtime,
            File(rootB, "once.txt").lastModified(),
        )
        assertTrue(report.errors.isEmpty())
    }

    // ------------------------------------------------------------- plumbing

    private fun sync(
        clientKey: ByteArray = groupKey,
        decisions: Decisions = FollowPlan,
    ): RoundReport {
        val listener = ServerSocket(0)
        var serverReport: RoundReport? = null
        var serverFailure: Throwable? = null
        val thread = Thread {
            try {
                listener.accept().use { socket ->
                    SyncNet.configure(socket, SyncNet.TRANSFER_TIMEOUT_MS)
                    serverReport = SyncEngine(b, groupKey)
                        .runServer(SyncNet.channelFor(socket))
                }
            } catch (e: Throwable) {
                serverFailure = e
            }
        }
        thread.isDaemon = true
        thread.start()
        try {
            val clientReport = runClientRound(
                host = "127.0.0.1",
                port = listener.localPort,
                engine = SyncEngine(a, clientKey),
                groupKey = clientKey,
                groupHandle = groupHandleOf(groupId),
                decisions = decisions,
            )
            thread.join(30_000)
            // A rejected handshake is a legitimate outcome for one test; the
            // caller asserts on it. Anything else on the server side is a bug.
            val failure = serverFailure
            if (failure != null && failure !is IOException) throw failure
            assertNotNull("the server side never completed", serverReport ?: failure)
            return clientReport
        } finally {
            runCatching { listener.close() }
        }
    }

    private fun write(root: File, path: String, text: String, mtime: Long = 0) =
        writeBytes(root, path, text.toByteArray(Charsets.UTF_8), mtime)

    private fun writeBytes(root: File, path: String, bytes: ByteArray, mtime: Long = 0) {
        val file = File(root, path)
        file.parentFile?.mkdirs()
        file.writeBytes(bytes)
        if (mtime > 0) file.setLastModified(mtime)
    }

    private fun sha256Of(text: String): String =
        org.fcitx.fcitx5.android.lib.sync.scan.Hashing.sha256(
            text.toByteArray(Charsets.UTF_8)
        )
}

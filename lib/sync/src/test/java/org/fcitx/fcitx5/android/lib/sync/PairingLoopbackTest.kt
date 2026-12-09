/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.lib.sync

import org.fcitx.fcitx5.android.lib.sync.crypto.Pairing
import org.fcitx.fcitx5.android.lib.sync.engine.Endpoint
import org.fcitx.fcitx5.android.lib.sync.engine.PairingHost
import org.fcitx.fcitx5.android.lib.sync.engine.SyncEngine
import org.fcitx.fcitx5.android.lib.sync.engine.SyncServer
import org.fcitx.fcitx5.android.lib.sync.engine.groupHandleOf
import org.fcitx.fcitx5.android.lib.sync.engine.runClientRound
import org.fcitx.fcitx5.android.lib.sync.engine.runPairingClient
import org.junit.After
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
import java.util.Collections
import java.util.concurrent.atomic.AtomicReference

/**
 * Pairing over a real socket: a joiner leaves with the group key.
 *
 * The interesting cases are all refusals — the six digits are the only secret,
 * so how pairing fails matters more than how it succeeds.
 */
class PairingLoopbackTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val groupId = "RIME-2026-AAAA"
    private val groupKey = ByteArray(32) { (it * 13 + 7).toByte() }

    private lateinit var rootB: File
    private lateinit var b: Endpoint
    private lateinit var host: PairingHost
    private var server: SyncServer? = null

    private var now = 1_000L
    private val outcomes = Collections.synchronizedList(mutableListOf<PairingHost.Outcome>())
    private val serverErrors = Collections.synchronizedList(mutableListOf<Throwable>())

    @Before
    fun setUp() {
        rootB = File(tmp.root, "B/data/rime").apply { mkdirs() }
        b = Endpoint.open(rootB, Endpoint.metaDirFor(rootB))
        b.adoptIdentity("device-b", "手机", groupId)
        host = PairingHost(
            groupId = groupId,
            groupKey = groupKey,
            localId = "device-b",
            localName = "手机",
            clock = { now },
        )
    }

    @After
    fun tearDown() {
        server?.stop()
    }

    @Test
    fun `a joiner that types the code receives the group key`() {
        val code = arm()
        val grant = join(code.value)

        assertEquals(groupId, grant.groupId)
        assertEquals("device-b", grant.granterId)
        assertTrue(groupKey.contentEquals(grant.groupKey))
        // The joiner returns as soon as its key is derived; the host records
        // its outcome a moment later on the accept thread.
        awaitOutcomes(1)
        assertEquals(
            listOf(PairingHost.Outcome.Joined("device-a", "平板")),
            outcomes.toList(),
        )
    }

    @Test
    fun `a wrong code is refused and burns an attempt`() {
        val code = arm()

        expectFailure(wrongCode(code.value))

        assertEquals(2, host.attemptsLeft)
        assertTrue(host.isArmed)
        awaitOutcomes(1)
        assertTrue("对端不得被登记为已加入", outcomes.none { it is PairingHost.Outcome.Joined })
    }

    @Test
    fun `the code is burned after three wrong attempts`() {
        val code = arm()
        repeat(3) { expectFailure(wrongCode(code.value)) }

        assertEquals(0, host.attemptsLeft)
        assertFalse("三次失败后必须作废", host.isArmed)
        // Even the correct code is no longer accepted.
        expectFailure(code.value)
        awaitOutcomes(4)
        assertTrue(outcomes.none { it is PairingHost.Outcome.Joined })
    }

    @Test
    fun `an expired code is refused`() {
        val code = arm()
        now += Pairing.CODE_TTL_MS + 1

        expectFailure(code.value)

        assertEquals("过期的码不应消耗尝试次数", Pairing.MAX_ATTEMPTS, host.attemptsLeft)
        assertFalse(host.isArmed)
    }

    @Test
    fun `pairing is refused when the host is not armed`() {
        start()

        expectFailure("123456")

        awaitOutcomes(1)
        assertTrue(outcomes.none { it is PairingHost.Outcome.Joined })
    }

    @Test
    fun `a joiner expecting a different sync id is refused`() {
        val code = arm()

        expectFailure(code.value, expectedGroupId = "RIME-OTHER-BBBB")

        // The granter must not register a device that never accepted the key.
        awaitOutcomes(1)
        assertTrue(outcomes.none { it is PairingHost.Outcome.Joined })
    }

    @Test
    fun `the granted key can run a real round`() {
        write(rootB, "b.txt", "from the phone")
        val grant = join(arm().value)

        val rootA = File(tmp.root, "A/data/rime").apply { mkdirs() }
        val a = Endpoint.open(rootA, Endpoint.metaDirFor(rootA))
        a.adoptIdentity("device-a", "平板", grant.groupId)

        val report = runClientRound(
            host = "127.0.0.1",
            port = start().boundPort,
            engine = SyncEngine(a, grant.groupKey),
            groupKey = grant.groupKey,
            groupHandle = groupHandleOf(grant.groupId),
        )

        assertEquals("from the phone", File(rootA, "b.txt").readText())
        assertTrue(report.errors.toString(), report.errors.isEmpty())
    }

    @Test
    fun `pairing does not admit a round with the wrong key`() {
        join(arm().value)

        try {
            val rootC = File(tmp.root, "C/data/rime").apply { mkdirs() }
            runClientRound(
                host = "127.0.0.1",
                port = start().boundPort,
                engine = SyncEngine(Endpoint.open(rootC, Endpoint.metaDirFor(rootC)), ByteArray(32) { 9 }),
                groupKey = ByteArray(32) { 9 },
                groupHandle = groupHandleOf(groupId),
            )
            fail("错误的同步密钥必须被拒绝")
        } catch (expected: IOException) {
            assertTrue("空错误信息: ${expected.message}", expected.message?.isNotEmpty() == true)
        }
    }

    // ------------------------------------------------------------- plumbing

    private fun arm(): Pairing.Code {
        val code = host.arm(now)
        start()
        return code
    }

    private fun join(code: String, expectedGroupId: String = groupId): Pairing.Grant =
        runPairingClient(
            host = "127.0.0.1",
            port = server!!.boundPort,
            localId = "device-a",
            localName = "平板",
            expectedGroupId = expectedGroupId,
            code = code,
        )

    private fun expectFailure(code: String, expectedGroupId: String = groupId) {
        try {
            join(code, expectedGroupId)
            fail("配对必须被拒绝")
        } catch (expected: IOException) {
            assertTrue("空错误信息: ${expected.message}", expected.message?.isNotEmpty() == true)
        }
    }

    /**
     * Waits for the listener to report, so a "must not be Joined" assertion is
     * not just racing an empty list.
     */
    private fun awaitOutcomes(min: Int) {
        val deadline = System.currentTimeMillis() + 10_000
        while (outcomes.size < min && System.currentTimeMillis() < deadline) {
            Thread.sleep(10)
        }
        assertTrue("对端没有报告配对结果", outcomes.size >= min)
    }

    private fun start(): SyncServer {
        server?.stop()
        val started = SyncServer(
            port = 0,
            groupKey = groupKey,
            engineFactory = { SyncEngine(b, groupKey) },
            onError = { serverErrors += it },
            pairingHost = host,
            onPairing = { outcomes += it },
        )
        started.start()
        server = started
        assertNotNull(started.boundPort)
        return started
    }

    /** Flips the last digit, so a wrong code can never be the right one. */
    private fun wrongCode(code: String): String {
        val replacement = if (code.last() == '0') '1' else '0'
        return code.dropLast(1) + replacement
    }

    private fun write(root: File, path: String, text: String) {
        val file = File(root, path)
        file.parentFile?.mkdirs()
        file.writeText(text)
    }
}

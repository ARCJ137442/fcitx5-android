/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 * SPDX-FileCopyrightText: Copyright 2026 Fcitx5 for Android Contributors
 */

package org.fcitx.fcitx5.android.data.rimesync

import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.fcitx.fcitx5.android.BuildConfig
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.lib.sync.crypto.Pairing
import org.fcitx.fcitx5.android.lib.sync.crypto.Proofs
import org.fcitx.fcitx5.android.lib.sync.engine.Decisions
import org.fcitx.fcitx5.android.lib.sync.engine.DeleteSnapshot
import org.fcitx.fcitx5.android.lib.sync.engine.Endpoint
import org.fcitx.fcitx5.android.lib.sync.engine.MapDecisions
import org.fcitx.fcitx5.android.lib.sync.engine.PairingHost
import org.fcitx.fcitx5.android.lib.sync.engine.PreviewReport
import org.fcitx.fcitx5.android.lib.sync.engine.RoundReport
import org.fcitx.fcitx5.android.lib.sync.engine.SyncEngine
import org.fcitx.fcitx5.android.lib.sync.engine.SyncNet
import org.fcitx.fcitx5.android.lib.sync.engine.RoundCancellation
import org.fcitx.fcitx5.android.lib.sync.engine.SyncServer
import org.fcitx.fcitx5.android.lib.sync.engine.groupHandleOf
import org.fcitx.fcitx5.android.lib.sync.engine.runClientRound
import org.fcitx.fcitx5.android.lib.sync.engine.runPairingClient
import org.fcitx.fcitx5.android.lib.sync.engine.runPreviewRound
import org.fcitx.fcitx5.android.lib.sync.model.BaselineEntry
import org.fcitx.fcitx5.android.lib.sync.model.FileRecord
import org.fcitx.fcitx5.android.lib.sync.model.Tombstone
import org.fcitx.fcitx5.android.lib.sync.plan.FileResolution
import org.fcitx.fcitx5.android.lib.sync.plan.SyncPlan
import org.fcitx.fcitx5.android.utils.appContext
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.security.SecureRandom
import java.util.UUID

/** A device this installation can sync with, live or remembered. */
data class PeerView(
    val deviceId: String,
    val name: String,
    val host: String?,
    val port: Int,
    val online: Boolean,
    val lastSeen: Long,
    val groupHandle: String?,
) {
    val address: String? get() = if (host != null && port > 0) "$host:$port" else null
}

/**
 * Everything the sync screen draws.
 *
 * [plan] is the last preview; its resolutions are the per-file states. When it
 * is null the screen shows the local side only, which is also the state before
 * any peer answers.
 */
data class RimeSyncUiState(
    val loading: Boolean = true,
    val setupError: String? = null,
    val groupId: String? = null,
    val deviceId: String = "",
    val deviceName: String = "",
    val port: Int = 0,
    val peers: List<PeerView> = emptyList(),
    val activePeer: PeerView? = null,
    val plan: SyncPlan? = null,
    val peerContents: Map<String, ByteArray> = emptyMap(),
    val scanComplete: Boolean = true,
    val localFiles: Map<String, FileRecord> = emptyMap(),
    val localTombstones: Map<String, Tombstone> = emptyMap(),
    val localBaseline: Map<String, BaselineEntry> = emptyMap(),
    val excluded: List<String> = emptyList(),
    val decisions: Map<String, Decisions.Choice> = emptyMap(),
    val busy: Boolean = false,
    val progress: String? = null,
    val error: String? = null,
    val errorDiagnostic: String? = null,
    val retryCreateGroupAvailable: Boolean = false,
    val notice: String? = null,
    val lastReport: RoundReport? = null,
    val deploy: RimeDeployer.Outcome? = null,
    val pairingCode: String? = null,
    val pairingExpiresAt: Long = 0L,
    val autoDeploy: Boolean = true,
) {
    val hasGroup: Boolean get() = groupId != null
    val peerDeviceName: String get() = activePeer?.name ?: "对端"
}

/**
 * Owns the sync session.
 *
 * A singleton rather than a ViewModel: the session has to survive navigating
 * to the file detail page and back, and the preview it holds is the only place
 * the peer's manifest exists on this device.
 */
object RimeSyncManager {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val random = SecureRandom()
    private val _state = MutableStateFlow(RimeSyncUiState())

    val state: StateFlow<RimeSyncUiState> = _state.asStateFlow()

    private var endpoint: Endpoint? = null
    private var groupKey: ByteArray? = null
    private var server: SyncServer? = null
    private var discovery: NsdDiscovery? = null
    private var pairingHost: PairingHost? = null
    private var pairingExpiry: Job? = null
    private val peerRefreshLock = Any()
    private var peerRefreshJob: Job? = null
    private var activeSessionJob: Job? = null
    private var roundCancellation: RoundCancellation? = null
    @Volatile
    private var started = false

    private val manualDecisions = LinkedHashMap<String, Decisions.Choice>()
    private val deleteConfirmations = LinkedHashMap<String, DeleteSnapshot>()

    // ------------------------------------------------------------ lifecycle

    /**
     * Opens the sync root and puts the device on the network.
     *
     * Called from the sync screen's `onCreate`, so the session stays alive
     * while the user opens a detail page and returns.
     */
    fun open() {
        if (started) return
        started = true
        launchSessionTask {
            try {
                loadEndpoint()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w(e, "rime-sync: cannot open")
                _state.value = _state.value.copy(
                    loading = false,
                    setupError = e.localizedMessage ?: "无法打开同步目录",
                )
            }
        }
    }

    /** Leaves the network; the persisted state stays. */
    fun close() {
        started = false
        roundCancellation?.cancel()
        activeSessionJob?.cancel()
        activeSessionJob = null
        roundCancellation = null
        stopServing()
        discovery?.let {
            it.stopBrowsing()
            it.unregister()
        }
        discovery = null
        pairingHost?.disarm()
        pairingHost = null
        pairingExpiry?.cancel()
        pairingExpiry = null
        stopPeerRefresh()
        _state.value = _state.value.copy(
            peers = emptyList(),
            pairingCode = null,
            busy = false,
            progress = null,
        )
    }

    private fun launchSessionTask(
        cancellation: RoundCancellation? = null,
        block: suspend () -> Unit,
    ): Job {
        lateinit var task: Job
        task = scope.launch(start = CoroutineStart.LAZY) {
            try {
                currentCoroutineContext().ensureActive()
                if (!started) throw CancellationException("sync screen closed")
                block()
            } finally {
                if (activeSessionJob === task) activeSessionJob = null
                if (roundCancellation === cancellation) roundCancellation = null
            }
        }
        activeSessionJob = task
        roundCancellation = cancellation
        task.start()
        return task
    }

    private suspend fun loadEndpoint() = withContext(Dispatchers.IO) {
        val root = RimeSyncPaths.rimeDir
        root.mkdirs()
        val meta = RimeSyncPaths.metaDir
        meta.mkdirs()
        val ep = Endpoint.open(root, meta)
        val deviceId = RimeSyncPrefs.deviceId
        val deviceName = RimeSyncPrefs.deviceName
        when (val loaded = ep.load()) {
            is Endpoint.LoadResult.Ready -> {
                if (loaded.state.deviceName.isBlank()) ep.rename(deviceName)
            }
            Endpoint.LoadResult.New -> ep.adoptIdentity(deviceId, deviceName, null)
            is Endpoint.LoadResult.Damaged -> throw IOException(
                "同步状态文件已损坏（${loaded.reason}），已隔离到 state.json.corrupt"
            )
        }
        endpoint = ep
        groupKey = GroupKeyStore.load()

        val scan = ep.scan(forceRehash = true)
        currentCoroutineContext().ensureActive()
        if (!started) return@withContext
        val groupId = ep.current.groupId
        val key = groupKey
        if (groupId != null && key == null) {
            _state.value = _state.value.copy(
                loading = false,
                setupError = "同步组数据丢失（找不到本机的组密钥），请重新创建或加入同步组",
                groupId = groupId,
                deviceId = ep.deviceId,
                deviceName = ep.deviceName,
            )
            return@withContext
        }

        publish(ep, scan)
        if (groupId != null && key != null) startServing(groupId, key)
        startDiscovery(groupId)
    }

    private fun publish(ep: Endpoint, scan: org.fcitx.fcitx5.android.lib.sync.scan.Scanner.ScanResult? = null) {
        val current = ep.current
        _state.value = _state.value.copy(
            loading = false,
            setupError = null,
            groupId = current.groupId,
            deviceId = current.deviceId,
            deviceName = current.deviceName,
            localFiles = current.local,
            localTombstones = current.tombstones,
            localBaseline = current.baseline,
            excluded = scan?.excluded?.map { it.path }?.sorted() ?: _state.value.excluded,
            scanComplete = scan?.complete ?: _state.value.scanComplete,
            peers = buildPeers(),
            autoDeploy = RimeSyncPrefs.autoDeploy,
        )
    }

    // -------------------------------------------------------------- serving

    private fun startServing(groupId: String, key: ByteArray) {
        stopServing()
        val ep = endpoint ?: return
        val host = PairingHost(
            groupId = groupId,
            groupKey = key,
            localId = ep.deviceId,
            localName = ep.deviceName,
        )
        pairingHost = host
        val started = runCatching {
            SyncServer(
                port = SyncNet.DEFAULT_PORT,
                groupKey = key,
                engineFactory = { SyncEngine(ep, key) },
                onRound = { report -> scope.launch { onServerRound(report) } },
                onError = { e -> Timber.w(e, "rime-sync: server") },
                pairingHost = host,
                onPairing = { outcome -> scope.launch { onPairing(outcome) } },
            ).also { it.start() }
        }.getOrElse { e ->
            Timber.w(e, "rime-sync: cannot listen")
            _state.value = _state.value.copy(error = "无法监听局域网端口：${e.message}")
            return
        }
        server = started
        _state.value = _state.value.copy(port = started.boundPort)
    }

    private fun stopServing() {
        server?.stop()
        server = null
    }

    private fun onServerRound(report: RoundReport) {
        if (!started || report.previewed) return
        endpoint?.let { publish(it) }
        _state.value = _state.value.copy(
            plan = null,
            peerContents = emptyMap(),
            decisions = emptyMap(),
            lastReport = report,
            notice = if (report.errors.isEmpty()) {
                "已接收同步：${report.applied.size} 个文件"
            } else {
                "接收同步完成，但有 ${report.errors.size} 个问题"
            },
            error = report.errors.firstOrNull(),
        )
        manualDecisions.clear()
        deleteConfirmations.clear()
        if (started && report.applied.isNotEmpty() && _state.value.autoDeploy) {
            _state.value = _state.value.copy(busy = true)
            launchSessionTask {
                try {
                    deployNow()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _state.value = _state.value.copy(error = e.localizedMessage)
                } finally {
                    _state.value = _state.value.copy(busy = false, progress = null)
                }
            }
        }
    }

    private suspend fun onPairing(outcome: PairingHost.Outcome) {
        when (outcome) {
            is PairingHost.Outcome.Joined -> {
                val ep = endpoint ?: return
                runCatching {
                    ep.withRoundLock {
                        ep.rememberPeer(outcome.deviceId, outcome.deviceName, null)
                    }
                }.onFailure { e ->
                    Timber.w(e, "rime-sync: could not remember paired peer")
                }
                publish(ep)
                _state.value = _state.value.copy(
                    notice = "${outcome.deviceName} 已加入同步组",
                    pairingCode = null,
                )
                pairingExpiry?.cancel()
            }
            is PairingHost.Outcome.Rejected -> {
                _state.value = _state.value.copy(error = outcome.message)
            }
        }
    }

    private fun startDiscovery(groupId: String?) {
        val ep = endpoint ?: return
        val nsd = discovery ?: NsdDiscovery(appContext).also { discovery = it }
        nsd.startBrowsing()
        ensurePeerRefresh()
        val port = server?.boundPort ?: return
        val registered = nsd.register(
            deviceId = ep.deviceId,
            deviceName = ep.deviceName,
            port = port,
            groupIdHandle = groupId?.let { groupHandleOf(it) },
        )
        if (!registered) {
            _state.value = _state.value.copy(
                error = "无法在局域网内广播本机，可使用「手动添加地址」",
            )
        }
    }

    private fun ensurePeerRefresh() {
        synchronized(peerRefreshLock) {
            if (!started || peerRefreshJob?.isActive == true) return
            peerRefreshJob = scope.launch {
                while (started) {
                    delay(1_000)
                    val peers = buildPeers()
                    if (peers != _state.value.peers) {
                        _state.value = _state.value.copy(peers = peers)
                    }
                }
            }
        }
    }

    private fun stopPeerRefresh() {
        val job = synchronized(peerRefreshLock) {
            peerRefreshJob.also { peerRefreshJob = null }
        }
        job?.cancel()
    }

    private fun buildPeers(): List<PeerView> {
        val ep = endpoint ?: return emptyList()
        val self = ep.deviceId
        val known = ep.current.peers
        val byId = LinkedHashMap<String, PeerView>()
        discovery?.discovered?.value?.values?.forEach { d ->
            if (d.deviceId == self) return@forEach
            byId[d.deviceId] = PeerView(
                deviceId = d.deviceId,
                name = d.deviceName,
                host = d.host,
                port = d.port,
                online = d.host != null,
                lastSeen = d.lastSeen,
                groupHandle = d.groupIdHandle,
            )
        }
        known.values.forEach { peer ->
            if (peer.deviceId == self) return@forEach
            val live = byId[peer.deviceId]
            val (host, port) = splitAddress(peer.lastAddress)
            byId[peer.deviceId] = if (live != null) {
                live.copy(name = peer.name.ifBlank { live.name })
            } else {
                PeerView(
                    deviceId = peer.deviceId,
                    name = peer.name,
                    host = host,
                    port = port,
                    online = false,
                    lastSeen = peer.lastSeen,
                    groupHandle = null,
                )
            }
        }
        return byId.values.sortedWith(
            compareByDescending<PeerView> { it.online }.thenBy { it.name.lowercase() }
        )
    }

    private fun splitAddress(address: String?): Pair<String?, Int> {
        if (address.isNullOrBlank()) return null to 0
        val idx = address.lastIndexOf(':')
        if (idx <= 0) return address to 0
        val port = address.substring(idx + 1).toIntOrNull() ?: return address to 0
        return address.substring(0, idx) to port
    }

    // -------------------------------------------------------------- actions

    fun createGroup() {
        val ep = endpoint ?: return
        if (_state.value.busy) return
        _state.value = _state.value.copy(
            busy = true,
            error = null,
            errorDiagnostic = null,
            retryCreateGroupAvailable = false,
            progress = appContext.getString(R.string.rime_sync_create_group_running),
        )
        launchSessionTask {
            var stage = "generate_group_id"
            try {
                val groupId = RimeSyncPaths.newGroupId(random)
                val key = ByteArray(Pairing.GROUP_KEY_BYTES).also { random.nextBytes(it) }
                stage = "protect_group_key"
                GroupKeyStore.save(key)
                currentCoroutineContext().ensureActive()
                stage = "write_group_state"
                ep.withRoundLock {
                    ep.adoptIdentity(ep.deviceId, ep.deviceName, groupId)
                    ep.scan(forceRehash = true)
                }
                groupKey = key
                currentCoroutineContext().ensureActive()
                if (!started) return@launchSessionTask
                withContext(Dispatchers.Main) {
                    if (started) startServing(groupId, key)
                }
                if (!started) return@launchSessionTask
                startDiscovery(groupId)
                publish(ep)
                _state.value = _state.value.copy(
                    busy = false,
                    notice = "同步组已创建：$groupId",
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val failure = createGroupFailure(stage, e)
                Timber.e(
                    e,
                    "rime-sync: create group failed id=%s code=%s stage=%s",
                    failure.correlationId,
                    failure.code,
                    stage,
                )
                _state.value = _state.value.copy(
                    error = failure.summary,
                    errorDiagnostic = failure.diagnostic,
                    retryCreateGroupAvailable = failure.canRetry,
                )
            } finally {
                _state.value = _state.value.copy(busy = false, progress = null)
            }
        }
    }

    fun armPairing() {
        val host = pairingHost ?: run {
            _state.value = _state.value.copy(error = "同步组尚未就绪")
            return
        }
        val code = host.arm()
        _state.value = _state.value.copy(
            pairingCode = code.value,
            pairingExpiresAt = code.issuedAt + Pairing.CODE_TTL_MS,
            error = null,
        )
        pairingExpiry?.cancel()
        pairingExpiry = scope.launch {
            delay(Pairing.CODE_TTL_MS)
            if (_state.value.pairingCode == code.value) {
                host.disarm()
                _state.value = _state.value.copy(pairingCode = null)
            }
        }
    }

    fun cancelPairing() {
        pairingHost?.disarm()
        pairingExpiry?.cancel()
        _state.value = _state.value.copy(pairingCode = null)
    }

    /**
     * Joins an existing group: type its sync id plus the six digits the other
     * device is showing.
     */
    fun joinGroup(peer: PeerView?, host: String, port: Int, groupId: String, code: String) {
        val ep = endpoint ?: return
        if (_state.value.busy) return
        val expected = groupId.trim().uppercase()
        if (expected.isEmpty()) {
            _state.value = _state.value.copy(error = "请填写对方的同步 ID")
            return
        }
        if (peer != null && peer.groupHandle != null &&
            peer.groupHandle != groupHandleOf(expected)
        ) {
            _state.value = _state.value.copy(
                error = "该设备的同步 ID 与填写的不一致，请核对后重试",
            )
            return
        }
        _state.value = _state.value.copy(
            busy = true,
            error = null,
            errorDiagnostic = null,
            retryCreateGroupAvailable = false,
            progress = "正在配对…",
        )
        val cancellation = RoundCancellation()
        launchSessionTask(cancellation) {
            try {
                val grant = withContext(Dispatchers.IO) {
                    runPairingClient(
                        host = host,
                        port = port,
                        localId = ep.deviceId,
                        localName = ep.deviceName,
                        expectedGroupId = expected,
                        code = code,
                        cancellation = cancellation,
                    )
                }
                currentCoroutineContext().ensureActive()
                GroupKeyStore.save(grant.groupKey)
                ep.withRoundLock {
                    ep.adoptIdentity(ep.deviceId, ep.deviceName, grant.groupId)
                    if (peer != null) ep.rememberPeer(peer.deviceId, peer.name, peer.address)
                    ep.scan(forceRehash = true)
                }
                groupKey = grant.groupKey
                withContext(Dispatchers.Main) { startServing(grant.groupId, grant.groupKey) }
                startDiscovery(grant.groupId)
                publish(ep)
                _state.value = _state.value.copy(
                    busy = false,
                    progress = null,
                    notice = "已加入同步组 ${grant.groupId}",
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = _state.value.copy(
                    busy = false,
                    progress = null,
                    error = e.localizedMessage ?: "配对失败",
                )
            }
        }
    }

    fun renameDevice(name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        val ep = endpoint ?: return
        if (_state.value.busy) return
        _state.value = _state.value.copy(busy = true)
        launchSessionTask {
            try {
                withContext(Dispatchers.IO) { ep.withRoundLock { ep.rename(trimmed) } }
                RimeSyncPrefs.deviceName = trimmed
                withContext(Dispatchers.Main) {
                    server?.stop()
                    server = null
                    val groupId = ep.current.groupId
                    val key = groupKey
                    if (groupId != null && key != null) startServing(groupId, key)
                    startDiscovery(groupId)
                }
                publish(ep)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = _state.value.copy(error = e.localizedMessage)
            } finally {
                _state.value = _state.value.copy(busy = false, progress = null)
            }
        }
    }

    fun setAutoDeploy(enabled: Boolean) {
        RimeSyncPrefs.autoDeploy = enabled
        _state.value = _state.value.copy(autoDeploy = enabled)
    }

    fun clearMessages() {
        _state.value = _state.value.copy(
            error = null,
            errorDiagnostic = null,
            retryCreateGroupAvailable = false,
            notice = null,
        )
    }

    /** Local scan only; used by the refresh action and after a round. */
    fun rescan() {
        val ep = endpoint ?: return
        if (_state.value.busy) return
        _state.value = _state.value.copy(busy = true, progress = "正在扫描…")
        launchSessionTask {
            try {
                val scan = withContext(Dispatchers.IO) {
                    ep.withRoundLock { ep.scan(forceRehash = true) }
                }
                publish(ep, scan)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = _state.value.copy(error = e.localizedMessage)
            } finally {
                _state.value = _state.value.copy(busy = false, progress = null)
            }
        }
    }

    /** Read-only round against [peer]: manifests only, no writes. */
    fun preview(peer: PeerView) {
        val ep = endpoint ?: return
        val key = groupKey ?: return
        val groupId = ep.current.groupId ?: return
        val host = peer.host ?: run {
            _state.value = _state.value.copy(error = "该设备当前不在线，请等待发现或手动添加地址")
            return
        }
        val port = peer.port.takeIf { it > 0 } ?: SyncNet.DEFAULT_PORT
        if (_state.value.busy) return
        _state.value = _state.value.copy(
            busy = true,
            progress = "正在读取双方清单…",
            error = null,
            activePeer = peer.copy(host = host, port = port),
        )
        val cancellation = RoundCancellation()
        launchSessionTask(cancellation) {
            try {
                withContext(Dispatchers.IO) {
                    runPreviewRound(
                        host = host,
                        port = port,
                        engine = SyncEngine(ep, key),
                        groupHandle = groupHandleOf(groupId),
                        cancellation = cancellation,
                    )
                }
                    .also { report -> applyPreview(ep, peer, host, port, report) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = _state.value.copy(
                    error = e.localizedMessage ?: "无法连接到 ${peer.name}",
                )
            } finally {
                _state.value = _state.value.copy(busy = false, progress = null)
            }
        }
    }

    private fun applyPreview(
        ep: Endpoint,
        peer: PeerView,
        host: String,
        port: Int,
        report: PreviewReport,
    ) {
        runCatching {
            ep.withRoundLock {
                ep.rememberPeer(report.peerDeviceId, report.peerDeviceName, "$host:$port")
            }
        }.onFailure { Timber.w(it, "rime-sync: cannot record peer after preview") }
        publish(ep)
        _state.value = _state.value.copy(
            busy = false,
            progress = null,
            activePeer = PeerView(
                deviceId = report.peerDeviceId,
                name = report.peerDeviceName,
                host = host,
                port = port,
                online = true,
                lastSeen = System.currentTimeMillis(),
                groupHandle = groupHandleOf(ep.current.groupId ?: ""),
            ),
            plan = report.plan,
            peerContents = report.peerContents,
            scanComplete = report.scanComplete,
            decisions = emptyMap(),
        )
        manualDecisions.clear()
        deleteConfirmations.clear()
    }

    fun setDecision(path: String, choice: Decisions.Choice) {
        if (choice == Decisions.Choice.DeleteEverywhere) {
            val resolution = resolutionFor(path) ?: return
            deleteConfirmations[path] = DeleteSnapshot.capture(resolution)
        } else {
            deleteConfirmations.remove(path)
        }
        manualDecisions[path] = choice
        _state.value = _state.value.copy(decisions = LinkedHashMap(manualDecisions))
    }

    fun clearDecision(path: String) {
        manualDecisions.remove(path)
        deleteConfirmations.remove(path)
        _state.value = _state.value.copy(decisions = LinkedHashMap(manualDecisions))
    }

    fun clearDecisions() {
        manualDecisions.clear()
        deleteConfirmations.clear()
        _state.value = _state.value.copy(decisions = emptyMap())
    }

    /**
     * Runs the round with the decisions collected so far, then deploys.
     *
     * [only] restricts the round to those paths, which is how the file list's
     * selection mode works: everything else is skipped explicitly rather than
     * left to the default, so a selection can never widen into a whole-plan
     * sync. Null means the whole plan.
     */
    fun sync(only: Set<String>? = null) {
        val ep = endpoint ?: return
        val key = groupKey ?: return
        val groupId = ep.current.groupId ?: return
        val peer = _state.value.activePeer ?: run {
            _state.value = _state.value.copy(error = "请先选择一个设备")
            return
        }
        val host = peer.host ?: return
        val port = peer.port.takeIf { it > 0 } ?: SyncNet.DEFAULT_PORT
        if (_state.value.busy) return
        val decisions = LinkedHashMap(manualDecisions)
        val onlyPaths = only?.toSet()
        val confirmations = LinkedHashMap(deleteConfirmations)
        _state.value = _state.value.copy(busy = true, error = null, progress = "正在同步…")
        val cancellation = RoundCancellation()
        launchSessionTask(cancellation) {
            try {
                val report = withContext(Dispatchers.IO) {
                    runClientRound(
                        host = host,
                        port = port,
                        engine = SyncEngine(ep, key),
                        groupKey = key,
                        groupHandle = groupHandleOf(groupId),
                        decisions = MapDecisions(decisions, onlyPaths, confirmations),
                        cancellation = cancellation,
                    )
                }
                runCatching {
                    ep.withRoundLock {
                        ep.rememberPeer(report.peerDeviceId, report.peerDeviceName, "$host:$port")
                        ep.scan(forceRehash = false)
                    }
                }.onFailure { Timber.w(it, "rime-sync: post-round refresh deferred") }
                publish(ep)
                val summary = if (report.isClean) {
                    "同步完成：${report.applied.size} 个文件"
                } else {
                    "同步完成，但有 ${report.errors.size} 个问题"
                }
                _state.value = _state.value.copy(
                    progress = null,
                    lastReport = report,
                    notice = summary,
                    error = report.errors.firstOrNull(),
                    plan = null,
                    peerContents = emptyMap(),
                    decisions = emptyMap(),
                )
                manualDecisions.clear()
                deleteConfirmations.clear()
                if (_state.value.autoDeploy && report.applied.isNotEmpty()) {
                    deployNow()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = _state.value.copy(
                    error = e.localizedMessage ?: "同步失败",
                )
            } finally {
                _state.value = _state.value.copy(busy = false, progress = null)
            }
        }
    }

    fun deploy() {
        if (_state.value.busy) return
        _state.value = _state.value.copy(busy = true)
        launchSessionTask {
            try {
                deployNow()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.value = _state.value.copy(error = e.localizedMessage)
            } finally {
                _state.value = _state.value.copy(busy = false, progress = null)
            }
        }
    }

    private suspend fun deployNow() {
        _state.value = _state.value.copy(progress = "正在重新部署 Rime…")
        val ep = endpoint ?: throw IOException("同步目录尚未就绪")
        val permit = ep.tryAcquireRoundPermit()
            ?: throw IOException("同步轮次仍在运行，稍后再重新部署")
        val outcome = try {
            withContext(Dispatchers.IO) {
                RimeDeployer.deployAndConfirm()
            }
        } finally {
            permit.close()
        }
        if (started) {
            _state.value = _state.value.copy(
                progress = null,
                deploy = outcome,
                notice = when (outcome) {
                    is RimeDeployer.Outcome.Confirmed -> "Rime 已重新部署"
                    is RimeDeployer.Outcome.Unconfirmed -> "已请求重新部署，尚未确认完成"
                    is RimeDeployer.Outcome.Unavailable -> null
                },
                error = if (outcome is RimeDeployer.Outcome.Unavailable) outcome.reason
                else _state.value.error,
            )
        }
    }

    // ------------------------------------------------------------- helpers

    private data class CreateGroupFailure(
        val correlationId: String,
        val code: String,
        val summary: String,
        val diagnostic: String,
        val canRetry: Boolean,
    )

    private fun createGroupFailure(stage: String, error: Throwable): CreateGroupFailure {
        val causes = generateSequence(error) { it.cause }.take(6).toList()
        val ivRejected = causes.any {
            it.message?.contains("IV not permitted", ignoreCase = true) == true
        }
        val code = if (ivRejected) "KEYSTORE_CALLER_IV_REJECTED" else "CREATE_GROUP_FAILED"
        val occurredAt = System.currentTimeMillis()
        val occurredAtText = android.text.format.DateFormat.format(
            "yyyy-MM-dd HH:mm:ss",
            occurredAt,
        )
        val summary = appContext.getString(
            if (ivRejected) R.string.rime_sync_create_group_iv_failed
            else R.string.rime_sync_create_group_failed,
            occurredAtText,
        )
        val causeTypes = causes.joinToString(" -> ") { it.javaClass.name }
        val appFrames = causes.asSequence()
            .flatMap { it.stackTrace.asSequence() }
            .filter { it.className.startsWith("org.fcitx.fcitx5.android.") }
            .distinctBy { "${it.className}.${it.methodName}" }
            .take(8)
            .joinToString("\n") { "  at ${it.className}.${it.methodName}" }
        val safeCause = if (ivRejected) "Caller-provided IV not permitted" else "(message redacted)"
        val correlationId = UUID.randomUUID().toString().take(8)
        val diagnostic = buildString {
            appendLine("Rime sync diagnostic")
            appendLine("correlation_id=$correlationId")
            appendLine("operation=create_group")
            appendLine("stage=$stage")
            appendLine("error_code=$code")
            appendLine("occurred_at_epoch_ms=$occurredAt")
            appendLine("app_version=${BuildConfig.VERSION_NAME}")
            appendLine("package=${BuildConfig.APPLICATION_ID}")
            appendLine("build_hash=${BuildConfig.BUILD_GIT_HASH}")
            appendLine("build_time_epoch_ms=${BuildConfig.BUILD_TIME}")
            appendLine("exception_chain=$causeTypes")
            appendLine("safe_cause=$safeCause")
            if (appFrames.isNotEmpty()) {
                appendLine("app_frames:")
                append(appFrames)
            }
        }
        return CreateGroupFailure(
            correlationId = correlationId,
            code = code,
            summary = summary,
            diagnostic = diagnostic,
            canRetry = stage == "protect_group_key",
        )
    }

    fun localFile(path: String): File? {
        val root = endpoint?.root ?: return null
        return File(root, path)
    }

    fun resolutionFor(path: String): FileResolution? =
        _state.value.plan?.resolutions?.firstOrNull { it.path == path }

    fun endpointForTests(): Endpoint? = endpoint
}

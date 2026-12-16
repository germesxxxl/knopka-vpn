package app.butone.vpn.vpn

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.SystemClock
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.butone.vpn.App
import app.butone.vpn.BuildConfig
import app.butone.vpn.R
import app.butone.vpn.data.Source
import app.butone.vpn.data.SubscriptionRepository
import app.butone.vpn.diagnostics.EventJournal
import app.butone.vpn.ui.MainActivity
import app.butone.vpn.ui.TvActivity
import core.Core
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

class ButoneVpnService : VpnService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    /** Provider reloads and node selection must never race each other. */
    private val providerMutationLock = Mutex()
    private val refreshRequests = Channel<Unit>(Channel.CONFLATED)
    private var tun: ParcelFileDescriptor? = null
    private var monitorJob: Job? = null
    private var refreshJob: Job? = null
    private var recoveryJob: Job? = null
    private var recoveryAttempts = 0
    @Volatile private var searchStartedAtMs = 0L
    private val journal by lazy { EventJournal(this) }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            journal.record("vpn_stop", "Отключение запрошено пользователем")
            scope.launch { lock.withLock { stopVpnLocked() } }
            return START_NOT_STICKY
        }
        if (!VpnDisclosureConsent.isAccepted(this)) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        // ACTION_START, or the system starting us for always-on VPN.
        startForegroundCompat(notification(getString(R.string.app_name), "Подключение…"))
        journal.record("vpn_start", "Запуск VPN")
        scope.launch { lock.withLock { startVpnLocked() } }
        return START_STICKY
    }

    override fun onRevoke() {
        // Another VPN took over, or the user revoked permission in settings.
        journal.record("vpn_revoke", "Android отозвал разрешение VPN")
        scope.launch { lock.withLock { stopVpnLocked() } }
    }

    override fun onDestroy() {
        monitorJob?.cancel()
        refreshJob?.cancel()
        scope.cancel()
        if (Core.isRunning()) Core.stop()
        tun?.close()
        tun = null
        VpnState.apiSecret = null
        VpnState.resetDirectory()
        if (VpnState.status.value !is VpnStatus.Error) VpnState.set(VpnStatus.Disconnected)
        super.onDestroy()
    }

    private fun startVpnLocked() {
        if (tun != null) return
        val startedAt = SystemClock.elapsedRealtime()
        searchStartedAtMs = startedAt
        VpnState.resetDirectory()
        VpnState.set(
            VpnStatus.Connecting(
                ConnectionProgress(
                    stage = ConnectionStage.PREPARING,
                    detail = "Подготавливаем защищённое соединение",
                    startedAt = startedAt,
                )
            )
        )
        try {
            VpnState.set(
                VpnStatus.Connecting(
                    ConnectionProgress(
                        stage = ConnectionStage.LOADING_SERVERS,
                        detail = "Загружаем сохранённые списки серверов",
                        startedAt = startedAt,
                    )
                )
            )
            val repo = SubscriptionRepository(this)
            val sources = repo.prepareOffline()
            if (sources.isEmpty()) error("Нет списка серверов. Проверьте интернет и попробуйте ещё раз.")

            val pfd = Builder()
                .setSession(getString(R.string.app_name))
                .setMtu(1400)
                .addAddress("172.19.0.1", 30)
                .addRoute("0.0.0.0", 0)
                .addDnsServer("172.19.0.2")
                // Mihomo runs in this process: exclude ourselves so its sockets bypass the tunnel.
                .addDisallowedApplication(packageName)
                .setConfigureIntent(openAppIntent())
                .apply { if (Build.VERSION.SDK_INT >= 29) setMetered(false) }
                .establish()
                ?: error("Нет разрешения на VPN")
            tun = pfd

            VpnState.set(
                VpnStatus.Connecting(
                    ConnectionProgress(
                        stage = ConnectionStage.STARTING_CORE,
                        detail = "Запускаем защищённый туннель",
                        startedAt = startedAt,
                    )
                )
            )
            launchCoreLocked(repo, sources)
        } catch (e: Exception) {
            Log.e(TAG, "start failed", e)
            journal.record("vpn_error", "Не удалось запустить VPN", mapOf("error" to e.toString()))
            stopVpnLocked(VpnStatus.Error(e.message ?: e.toString()))
        }
    }

    private fun stopVpnLocked(finalStatus: VpnStatus = VpnStatus.Disconnected) {
        monitorJob?.cancel()
        refreshJob?.cancel()
        recoveryJob?.cancel()
        monitorJob = null
        refreshJob = null
        recoveryJob = null
        recoveryAttempts = 0
        searchStartedAtMs = 0L
        try {
            if (Core.isRunning()) Core.stop()
        } catch (e: Exception) {
            Log.w(TAG, "core stop", e)
        }
        tun?.close()
        tun = null
        VpnState.apiSecret = null
        VpnState.resetDirectory()
        VpnState.set(finalStatus)
        journal.record("vpn_stopped", "VPN остановлен", mapOf("status" to finalStatus.toString()))
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun launchCoreLocked(repo: SubscriptionRepository, sources: List<Source>, search: ServerSearch? = null) {
        val pfd = tun ?: error("VPN interface is closed")
        val secret = UUID.randomUUID().toString()
        VpnState.apiSecret = secret
        // Go duplicates this descriptor only after validating the config;
        // sing-tun owns and closes that duplicate on shutdown.
        Core.start(repo.homeDir.absolutePath, ConfigBuilder.build(sources, secret), pfd.fd)
        journal.record(
            "core_start",
            "VPN-ядро запущено",
            mapOf("core" to runCatching { Core.version() }.getOrDefault("?"), "providers" to sources.joinToString { it.id }),
        )

        val names = sources.map { it.id }.toSet()
        refreshRequests.tryReceive()
        monitorJob = scope.launch { monitor(repo, CoreApi(secret), names, search) }
        refreshJob = scope.launch { refreshSubscriptions(repo, CoreApi(secret), names) }
    }

    /** Tests candidates independently of the selected route. */
    private suspend fun monitor(
        repo: SubscriptionRepository,
        api: CoreApi,
        providers: Set<String>,
        resumedSearch: ServerSearch?,
    ) =
        supervisorScope {
            val nm = getSystemService(android.app.NotificationManager::class.java)
            val checker = ServiceHealthChecker()
            val watchdog = TrafficWatchdog()
            var network = networkKey()
            var search = resumedSearch?.takeIf { it.network == network } ?: ServerSearch(network)
            if (resumedSearch != null && resumedSearch.network != network) beginSearchNow()
            var reputation = NodeReputation(this@ButoneVpnService, network)
            var since: Long? = null
            var selected: CoreApi.Candidate? = null
            var report: Deferred<ServiceHealthChecker.Report>? = null
            var manual = false
            var message: String? = null
            var lastProbeAt = 0L
            var failures = 0
            var suspected = false
            var errors = 0
            var nextScanAt = 0L
            var lastSearchRefreshAt = 0L
            var nextPreferredRetryAt = 0L
            var catalog = emptyList<CoreApi.Candidate>()
            var catalogAt = 0L
            val standbyAttempted = mutableSetOf<String>()
            val verified = linkedMapOf<String, HotStandby>()
            var scan: Deferred<List<ProbeResult>>? = null

            fun publishDirectory(pending: String? = null) {
                val cutoff = SystemClock.elapsedRealtime() - VERIFIED_FRESH_MS
                verified.values.removeAll { it.checkedAt < cutoff && it.candidate.id != selected?.id }
                VpnState.directoryState.value = ServerDirectory(
                    servers = verified.values.filter { it.checkedAt >= cutoff }
                        .map { CoreApi.verifiedServer(it.candidate) },
                    selectedId = selected?.id,
                    manual = manual,
                    pendingId = pending,
                    message = message,
                )
            }

            fun record(result: ProbeResult, penalizeFailure: Boolean = true) {
                val candidate = result.candidate
                if (result.delayMs == null) {
                    verified.remove(candidate.id)
                    if (penalizeFailure) reputation.recordFailure(candidate.id)
                    return
                }
                val measured = candidate.copy(delayMs = result.delayMs)
                verified[candidate.id] = HotStandby(measured, SystemClock.elapsedRealtime())
                reputation.recordSuccess(candidate.id)
            }

            fun connecting(detail: String, stage: ConnectionStage = ConnectionStage.CHECKING_SERVERS) {
                VpnState.set(VpnStatus.Connecting(ConnectionProgress(
                    stage = stage,
                    detail = detail,
                    startedAt = ensureSearchStartedAt(),
                    candidateIndex = search.checked.size,
                    candidateTotal = search.considered.size,
                    total = catalog.size,
                )))
            }

            suspend fun promote(candidate: CoreApi.Candidate, byUser: Boolean) {
                providerMutationLock.withLock { api.selectNode(candidate.name) }
                val old = selected
                val searchTime = searchStartedAtMs.takeIf { it > 0L }
                    ?.let { SystemClock.elapsedRealtime() - it }
                selected = candidate
                manual = byUser
                report?.cancel()
                report = async {
                    checker.check().also { result ->
                        journal.record(
                            "service_probe",
                            if (result.usable) "Сервер прошёл проверку сервисов" else "Сервер не прошёл проверку сервисов",
                            mapOf("node" to CoreApi.prettyName(candidate.name), "result" to result.compact()),
                        )
                    }
                }
                reputation.remember(candidate.id)
                verified[candidate.id] = HotStandby(candidate, SystemClock.elapsedRealtime())
                since = since ?: System.currentTimeMillis()
                searchStartedAtMs = 0L
                nextPreferredRetryAt = 0L
                lastProbeAt = SystemClock.elapsedRealtime()
                failures = 0
                suspected = false
                recoveryAttempts = 0
                watchdog.reset()
                if (old != null && old.id != candidate.id) {
                    launch { runCatching { api.closeConnectionsThrough(old.name) } }
                }
                journal.record("vpn_ready", "Найден рабочий сервер", mapOf(
                    "node" to CoreApi.prettyName(candidate.name), "pool" to poolName(candidate.pool),
                    "latency" to candidate.delayMs, "manual" to byUser, "connect_ms" to searchTime,
                    "protocol" to candidate.protocol, "checked" to search.checked.size,
                    "candidates" to search.considered.size,
                ))
            }

            var choice: String? = null
            while (isActive) {
                try {
                    val now = SystemClock.elapsedRealtime()
                    val newNetwork = networkKey()
                    if (newNetwork != network) {
                        journal.record("network_change", "Сеть изменилась")
                        network = newNetwork
                        reputation = NodeReputation(this@ButoneVpnService, network)
                        scan?.cancelAndJoin()
                        scan = null
                        report?.cancel()
                        report = null
                        verified.clear()
                        standbyAttempted.clear()
                        search = ServerSearch(network)
                        beginSearchNow()
                        selected = null
                        manual = false
                        message = null
                        watchdog.reset()
                        nextScanAt = 0
                        nextPreferredRetryAt = 0
                        lastSearchRefreshAt = 0
                        publishDirectory()
                    }
                    val finishedScan = scan?.takeIf { it.isCompleted }
                    if (finishedScan != null) {
                        scan = null
                        val results = finishedScan.await()
                        if (network == networkKey()) results.forEach { record(it) }
                    }
                    if (catalogAt == 0L || now - catalogAt >= CATALOG_POLL_MS) {
                        catalog = api.candidates(providers)
                        ensureActive()
                        catalogAt = now
                        val configured = catalog.mapTo(hashSetOf()) { it.id }
                        verified.keys.retainAll(configured)
                        standbyAttempted.retainAll(configured)
                        search.considered.retainAll(configured + search.checked)
                    }

                    val current = selected
                    if (current != null) {
                        val evaluation = runCatching {
                            watchdog.observe(api.trafficSnapshot(current.name), now)
                        }.getOrNull()
                        if (evaluation?.suspect == true && !suspected) {
                            suspected = true
                            journal.record("traffic_stall_suspected", "Исходящий трафик без ответа", mapOf(
                                "node" to CoreApi.prettyName(current.name), "reason" to evaluation.reason,
                            ))
                        }
                        val interval = when {
                            suspected -> TRAFFIC_CONFIRM_INTERVAL_MS
                            failures > 0 -> QUICK_RETRY_INTERVAL_MS
                            else -> QUICK_PROBE_INTERVAL_MS
                        }
                        val routeChanged = api.currentNode() != current.name
                        if (!routeChanged && now - lastProbeAt >= interval) {
                            lastProbeAt = now
                            if (api.probeSelectedQuorum()) {
                                failures = 0
                                suspected = false
                                watchdog.reset()
                                verified[current.id] = HotStandby(current, SystemClock.elapsedRealtime())
                            } else failures++
                        }
                        val dead = failures >= if (suspected) TRAFFIC_FAILURES_BEFORE_SWITCH else QUICK_FAILURES_BEFORE_RECHECK
                        if (routeChanged || dead) {
                            report?.cancel()
                            report = null
                            if (dead) reputation.recordFailure(current.id)
                            verified.remove(current.id)
                            if (dead) launch { runCatching { api.closeConnectionsThrough(current.name) } }
                            if (manual) message = "Ручной сервер недоступен. Включён автовыбор."
                            manual = false
                            selected = null
                            scan?.cancelAndJoin()
                            scan = null
                            standbyAttempted.clear()
                            search = ServerSearch(network)
                            search.checked += current.id
                            search.considered += current.id
                            beginSearchNow()
                            journal.record("traffic_stall_confirmed", "Подбираем резервный сервер", mapOf(
                                "node" to CoreApi.prettyName(current.name), "route_changed" to routeChanged,
                            ))
                        }
                    }

                    when (val id = choice) {
                        null -> Unit
                        VpnState.AUTO -> {
                            manual = false
                            message = "Автовыбор включён"
                        }
                        else -> {
                            message = null
                            val target = verified[id]?.takeIf { now - it.checkedAt < VERIFIED_FRESH_MS }
                            if (target == null) {
                                message = "Проверка устарела. Выберите другой сервер."
                            } else if (selected?.id == id) {
                                manual = true
                            } else {
                                publishDirectory(id)
                                val delayMs = api.probeCandidate(target.candidate, SECOND_DESTINATION)
                                    ?: api.probeCandidate(target.candidate, 0)
                                ensureActive()
                                if (network == networkKey() && delayMs != null) {
                                    val candidate = target.candidate.copy(delayMs = delayMs)
                                    val applied = runCatching { promote(candidate, true) }.isSuccess
                                    if (applied) record(ProbeResult(candidate, delayMs))
                                    else {
                                        verified.remove(id)
                                        message = "Сервер исчез из списка. Текущее соединение сохранено."
                                    }
                                } else {
                                    if (network == networkKey()) record(ProbeResult(target.candidate, null))
                                    message = "Сервер не ответил. Выберите другой."
                                }
                            }
                        }
                    }

                    if (selected == null) {
                        val ordered = rankedCandidates(catalog, reputation, verified, search.checked)
                        search.considered += ordered.map { it.id }
                        var retrying = false
                        val candidates = if (ordered.isNotEmpty()) {
                            ordered
                        } else if (nextPreferredRetryAt != 0L && now >= nextPreferredRetryAt) {
                            nextPreferredRetryAt = now + PREFERRED_RETRY_MS
                            val byId = catalog.associateBy { it.id }
                            retrying = true
                            reputation.recent().mapNotNull(byId::get).take(PREFERRED_RETRY_COUNT)
                        } else {
                            emptyList()
                        }
                        if (candidates.isEmpty()) {
                            if (nextPreferredRetryAt == 0L) {
                                nextPreferredRetryAt = now + PREFERRED_RETRY_MS
                                journal.record("search_exhausted", "Рабочий сервер не найден", mapOf(
                                    "checked" to search.checked.size, "candidates" to search.considered.size,
                                    "catalog" to catalog.size,
                                ))
                            }
                            connecting(
                                "Ждём новых серверов или смены сети. VPN можно отключить кнопкой.",
                                ConnectionStage.WAITING_FOR_SERVERS,
                            )
                            if (lastSearchRefreshAt == 0L || now - lastSearchRefreshAt >= SEARCH_REFRESH_INTERVAL_MS) {
                                lastSearchRefreshAt = now
                                refreshRequests.trySend(Unit)
                            }
                        } else {
                            val fast = !retrying && now - ensureSearchStartedAt() < FAST_SEARCH_MS
                            val stage = if (fast) ConnectionStage.CHECKING_SERVERS else ConnectionStage.TRYING_NEXT
                            val detail = when {
                                retrying -> "Перепроверяем недавно работавшие серверы"
                                fast -> "Проверяем недавние серверы и резерв"
                                else -> "Проверяем остальные серверы"
                            }
                            search.considered += candidates.take(SEARCH_WINDOW).map { it.id }
                            connecting(detail, stage)
                            probeBatch(
                                api, candidates.take(SEARCH_WINDOW), SEARCH_PARALLELISM,
                                timeoutMs = if (fast) FAST_PROBE_MS else STANDARD_PROBE_MS,
                            ) { result ->
                                if (network != networkKey()) return@probeBatch true
                                search.checked += result.candidate.id
                                record(result, penalizeFailure = !fast && !retrying)
                                if (result.delayMs == null) {
                                    connecting(detail, stage)
                                    return@probeBatch false
                                }
                                val candidate = result.candidate.copy(delayMs = result.delayMs)
                                val applied = runCatching { promote(candidate, false) }.isSuccess
                                ensureActive()
                                if (applied) {
                                    publishDirectory()
                                    VpnState.set(connectedStatus(candidate, null, verified.size, catalog.size, since))
                                    nm.notify(NOTIFICATION_ID, notification(getString(R.string.app_name), "Подключено · ${CoreApi.prettyName(candidate.name)}"))
                                } else {
                                    verified.remove(candidate.id)
                                    connecting(detail, stage)
                                }
                                applied
                            }
                        }
                    } else if (scan == null && now >= nextScanAt) {
                        val currentId = selected?.id
                        val eligible = catalog.filter { it.id != currentId && it.id !in verified }
                        val other = rankedCandidates(eligible, reputation, emptyMap(), standbyAttempted)
                        val batch = other.take(STANDBY_BATCH)
                        if (batch.isNotEmpty()) {
                            standbyAttempted += batch.map { it.id }
                            scan = async { probeBatch(api, batch, STANDBY_BATCH, STANDARD_PROBE_MS) }
                        } else {
                            standbyAttempted.clear()
                        }
                        nextScanAt = now + if (verified.size < 3) INITIAL_SCAN_MS else STANDBY_SCAN_INTERVAL_MS
                    }

                    ensureActive()
                    publishDirectory()
                    selected?.let { candidate ->
                        val services = report?.takeIf { it.isCompleted }?.await()
                        VpnState.set(connectedStatus(candidate, services, VpnState.directory.value.servers.size, catalog.size, since))
                        nm.notify(NOTIFICATION_ID, notification(getString(R.string.app_name), "Подключено · ${CoreApi.prettyName(candidate.name)}"))
                    }
                    errors = 0
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    errors++
                    Log.w(TAG, "monitor", e)
                    if (errors >= CORE_ERRORS_BEFORE_RESTART) {
                        if (selected != null) {
                            search = ServerSearch(network)
                            beginSearchNow()
                        }
                        journal.record("monitor_error", "Ошибка контроля соединения", mapOf("error" to e.toString()))
                        requestRecovery(repo, search)
                        break
                    }
                }
                val pause = when {
                    selected != null -> 1_800L
                    VpnState.status.value.let { it is VpnStatus.Connecting && it.progress.stage == ConnectionStage.WAITING_FOR_SERVERS } -> 2_000L
                    catalogAt == 0L -> 3_000L
                    else -> 150L
                }
                choice = withTimeoutOrNull(pause) { VpnState.choices.receive() }
            }
            scan?.cancel()
            report?.cancel()
        }

    private class ServerSearch(val network: String) {
        val checked = mutableSetOf<String>()
        val considered = mutableSetOf<String>()
    }

    private data class HotStandby(val candidate: CoreApi.Candidate, val checkedAt: Long)
    private data class ProbeResult(val candidate: CoreApi.Candidate, val delayMs: Int?)

    private suspend fun probeBatch(
        api: CoreApi,
        candidates: List<CoreApi.Candidate>,
        parallelism: Int,
        timeoutMs: Int,
        onResult: suspend (ProbeResult) -> Boolean = { false },
    ): List<ProbeResult> = coroutineScope {
        val finished = Channel<ProbeResult>(candidates.size)
        val jobs = mutableListOf<Job>()
        var next = 0
        fun launchNext() {
            if (next >= candidates.size) return
            val index = next++
            val candidate = candidates[index]
            jobs += launch {
                val first = index % 2
                val delayMs = api.probeCandidate(candidate, first, timeoutMs)
                finished.send(ProbeResult(candidate, delayMs))
            }
        }
        repeat(parallelism) { launchNext() }
        val results = mutableListOf<ProbeResult>()
        try {
            for (ignored in candidates.indices) {
                val result = finished.receive()
                results += result
                if (onResult(result)) break
                launchNext()
            }
        } finally {
            jobs.forEach { it.cancel() }
            finished.cancel()
        }
        results
    }

    private fun rankedCandidates(
        catalog: List<CoreApi.Candidate>,
        reputation: NodeReputation,
        verified: Map<String, HotStandby>,
        attempted: Set<String>,
    ): List<CoreApi.Candidate> {
        val valid = catalog.filterNot { it.id in attempted || reputation.isCoolingDown(it.id) }
        val preferred = (verified.values
            .filter { SystemClock.elapsedRealtime() - it.checkedAt < VERIFIED_FRESH_MS }
            .sortedBy { it.candidate.delayMs }.take(2).map { it.candidate.id } + reputation.recent()).distinct()
        val byId = valid.associateBy { it.id }
        val priority = preferred.mapNotNull(byId::get)
        val (primary, fallback) = valid.filterNot { it.id in preferred }
            .partition { it.pool == 0 && it.provider != "ru_vless_full" }
        val groups = (primary + fallback).groupBy { it.provider to it.protocol }
            .values.map { ArrayDeque(it) }
        val activeGroups = ArrayDeque(groups)
        val order = priority.toMutableList()
        while (activeGroups.isNotEmpty()) {
            val group = activeGroups.removeFirst()
            order += group.removeFirst()
            if (group.isNotEmpty()) activeGroups.addLast(group)
        }
        return order
    }

    private fun networkKey(): String {
        val manager = getSystemService(ConnectivityManager::class.java)
        // The service app itself is excluded from the VPN, so use its active upstream.
        val active = manager.activeNetwork
        val capabilities = active?.let(manager::getNetworkCapabilities)
        val kind = when {
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true -> "wifi"
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true -> "cellular"
            capabilities?.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) == true -> "ethernet"
            else -> "network"
        }
        return "${kind}_${active?.networkHandle ?: 0L}"
    }

    private fun connectedStatus(
        candidate: CoreApi.Candidate, report: ServiceHealthChecker.Report?, alive: Int, total: Int, since: Long?,
    ) = VpnStatus.Connected(
        node = CoreApi.prettyName(candidate.name),
        delayMs = candidate.delayMs,
        alive = alive,
        total = total,
        serviceOk = report?.okCount ?: 0,
        serviceTotal = 4,
        services = report?.results.orEmpty().map { ServiceAvailability(it.service, it.ok, it.latencyMs) },
        pool = poolName(candidate.pool),
        since = since,
    )

    private fun poolName(pool: Int): String = when (pool) {
        0 -> "обычный"
        1 -> "ограниченная сеть"
        else -> "резервный"
    }

    private fun ensureSearchStartedAt(): Long =
        searchStartedAtMs.takeIf { it > 0L } ?: beginSearchNow()

    private fun beginSearchNow(): Long = SystemClock.elapsedRealtime().also { searchStartedAtMs = it }

    /** Restarts only Mihomo while retaining Android's VPN permission and TUN. */
    private fun requestRecovery(repo: SubscriptionRepository, search: ServerSearch) {
        if (recoveryJob?.isActive == true || tun == null) return
        recoveryJob = scope.launch {
            val attempt = ++recoveryAttempts
            val pause = when (attempt) {
                1 -> 1_000L
                2 -> 5_000L
                3 -> 15_000L
                else -> 30_000L
            }
            lock.withLock {
                if (tun == null) return@withLock
                monitorJob?.cancelAndJoin()
                refreshJob?.cancelAndJoin()
                monitorJob = null
                refreshJob = null
                VpnState.resetDirectory()
                runCatching { if (Core.isRunning()) Core.stop() }
                    .onFailure { Log.w(TAG, "core stop before recovery", it) }
                VpnState.apiSecret = null
                VpnState.set(
                    VpnStatus.Connecting(
                        ConnectionProgress(
                            stage = ConnectionStage.RECOVERING,
                            detail = "Перезапускаем ядро и продолжим с текущего места",
                            startedAt = ensureSearchStartedAt(),
                            candidateIndex = search.checked.size,
                            candidateTotal = search.considered.size,
                        )
                    )
                )
                getSystemService(android.app.NotificationManager::class.java).notify(
                    NOTIFICATION_ID,
                    notification(getString(R.string.app_name), "Переподключение…"),
                )
            }

            delay(pause)
            var retry = false
            lock.withLock {
                if (tun == null) return@withLock
                try {
                    val sources = repo.prepareOffline()
                    if (sources.isEmpty()) error("Нет доступных списков серверов")
                    launchCoreLocked(repo, sources, search)
                    Log.i(TAG, "automatic recovery attempt $attempt started")
                    journal.record("recovery_started", "Поиск продолжен после перезапуска ядра", mapOf(
                        "attempt" to attempt, "checked" to search.checked.size, "candidates" to search.considered.size,
                    ))
                } catch (e: Exception) {
                    Log.e(TAG, "automatic recovery attempt $attempt failed", e)
                    journal.record("recovery_error", "Автоматическое переподключение не удалось", mapOf("attempt" to attempt, "error" to e.toString()))
                    retry = true
                }
            }
            recoveryJob = null
            if (retry && tun != null) requestRecovery(repo, search)
        }
    }

    /** Fetches stale lists through Mihomo's own proxy, so blocked mirrors still work. */
    private suspend fun refreshSubscriptions(
        repo: SubscriptionRepository,
        api: CoreApi,
        activeProviders: Set<String>,
    ) {
        delay(15_000L) // let the first node selection settle
        while (currentCoroutineContext().isActive) {
            val proxyReady = VpnState.status.value is VpnStatus.Connected
            if (proxyReady) {
                if (!repo.refreshCatalog(ConfigBuilder.MIXED_PORT)) repo.refreshCatalog(null)
            } else {
                if (!repo.refreshCatalog(null)) repo.refreshCatalog(ConfigBuilder.MIXED_PORT)
            }
            val maxAge = if (proxyReady) SubscriptionRepository.MAX_AGE_MS else SEARCH_REFRESH_AGE_MS
            for (source in repo.staleSources(maxAge)) {
                currentCoroutineContext().ensureActive()
                val proxyReady = VpnState.status.value is VpnStatus.Connected
                val update = if (proxyReady) {
                    repo.download(source, proxyPort = ConfigBuilder.MIXED_PORT)
                        ?: repo.download(source, proxyPort = null)
                } else {
                    repo.download(source, proxyPort = null)
                        ?: repo.download(source, proxyPort = ConfigBuilder.MIXED_PORT)
                } ?: continue

                currentCoroutineContext().ensureActive()
                val installed = try {
                    repo.install(update)
                } catch (e: Exception) {
                    repo.discard(update)
                    Log.w(TAG, "install ${source.id}: $e")
                    continue
                }

                try {
                    if (source.id in activeProviders) {
                        providerMutationLock.withLock { api.reloadProvider(source.id) }
                    }
                    currentCoroutineContext().ensureActive()
                    repo.commit(installed)
                    Log.i(TAG, "updated provider ${source.id}")
                    journal.record("source_update", "Список серверов обновлён", mapOf("provider" to source.id))
                } catch (e: CancellationException) {
                    repo.rollback(installed)
                    runCatching { providerMutationLock.withLock { api.reloadProvider(source.id) } }
                    throw e
                } catch (e: Exception) {
                    repo.rollback(installed)
                    runCatching { providerMutationLock.withLock { api.reloadProvider(source.id) } }
                    Log.w(TAG, "reload ${source.id}: $e")
                    journal.record("source_update_error", "Не удалось применить список серверов", mapOf("provider" to source.id, "error" to e.toString()))
                }
            }
            withTimeoutOrNull(REFRESH_RETRY_MS) { refreshRequests.receive() }
        }
    }

    private fun openAppIntent(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, if (BuildConfig.IS_TV) TvActivity::class.java else MainActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun notification(title: String, text: String): Notification {
        val stop = PendingIntent.getService(
            this, 1, Intent(this, ButoneVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, App.CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(openAppIntent())
            .addAction(0, "Отключить", stop)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    private fun startForegroundCompat(n: Notification) {
        ServiceCompat.startForeground(
            this, NOTIFICATION_ID, n,
            if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0,
        )
    }

    companion object {
        private const val TAG = "ButoneVpn"
        private const val NOTIFICATION_ID = 1
        private const val CORE_ERRORS_BEFORE_RESTART = 3
        private const val QUICK_PROBE_INTERVAL_MS = 45_000L
        private const val QUICK_RETRY_INTERVAL_MS = 5_000L
        private const val TRAFFIC_CONFIRM_INTERVAL_MS = 3_000L
        private const val QUICK_FAILURES_BEFORE_RECHECK = 3
        private const val TRAFFIC_FAILURES_BEFORE_SWITCH = 2
        private const val FAST_SEARCH_MS = 10_000L
        private const val FAST_PROBE_MS = 1_500
        private const val STANDARD_PROBE_MS = 2_200
        private const val SEARCH_PARALLELISM = 16
        private const val SEARCH_WINDOW = 24
        private const val PREFERRED_RETRY_MS = 60_000L
        private const val PREFERRED_RETRY_COUNT = 4
        private const val STANDBY_BATCH = 3
        private const val SECOND_DESTINATION = 1
        private const val INITIAL_SCAN_MS = 3_000L
        private const val STANDBY_SCAN_INTERVAL_MS = 18_000L
        private const val VERIFIED_FRESH_MS = 4 * 60_000L
        private const val CATALOG_POLL_MS = 30_000L
        private const val SEARCH_REFRESH_INTERVAL_MS = 2 * 60_000L
        private const val SEARCH_REFRESH_AGE_MS = 15 * 60_000L
        private const val REFRESH_RETRY_MS = 30 * 60 * 1000L
        const val ACTION_START = "app.butone.vpn.START"
        const val ACTION_STOP = "app.butone.vpn.STOP"

        fun start(context: Context) {
            if (!VpnDisclosureConsent.isAccepted(context)) return
            ContextCompat.startForegroundService(
                context, Intent(context, ButoneVpnService::class.java).setAction(ACTION_START)
            )
        }

        fun stop(context: Context) {
            context.startService(Intent(context, ButoneVpnService::class.java).setAction(ACTION_STOP))
        }
    }
}

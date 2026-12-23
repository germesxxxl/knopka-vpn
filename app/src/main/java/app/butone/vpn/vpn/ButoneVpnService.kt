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
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

class ButoneVpnService : VpnService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    /** Provider reloads and node selection must never race each other. */
    private val providerMutationLock = Mutex()
    @Volatile private var protectedProvider: String? = null
    private val refreshRequests = Channel<Unit>(Channel.CONFLATED)
    @Volatile private var sessionActive = false
    @Volatile private var catalogRevision = 0L
    private var tun: ParcelFileDescriptor? = null
    private var tunnelAttached = false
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
        sessionActive = false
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
        if (sessionActive) return
        sessionActive = true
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

            VpnState.set(
                VpnStatus.Connecting(
                    ConnectionProgress(
                        stage = ConnectionStage.STARTING_CORE,
                        detail = "Запускаем проверку серверов",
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
        sessionActive = false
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
        tunnelAttached = false
        VpnState.apiSecret = null
        VpnState.resetDirectory()
        VpnState.set(finalStatus)
        journal.record("vpn_stopped", "VPN остановлен", mapOf("status" to finalStatus.toString()))
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun launchCoreLocked(repo: SubscriptionRepository, sources: List<Source>, search: ServerSearch? = null) {
        val secret = UUID.randomUUID().toString()
        protectedProvider = null
        Core.startProbe(repo.homeDir.absolutePath, ConfigBuilder.build(sources, secret))
        VpnState.apiSecret = secret
        tunnelAttached = false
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

    private fun attachTunnelLocked() {
        if (tunnelAttached) return
        val existing = tun
        val pfd = existing ?: Builder()
            .setSession(getString(R.string.app_name))
            .setMtu(1400)
            .addAddress("172.19.0.1", 30)
            .addRoute("0.0.0.0", 0)
            .addDnsServer("172.19.0.2")
            .addDisallowedApplication(packageName)
            .setConfigureIntent(openAppIntent())
            .apply { if (Build.VERSION.SDK_INT >= 29) setMetered(false) }
            .establish()
            ?: error("Android не разрешил включить VPN")
        try {
            Core.attachTun(pfd.fd)
        } catch (error: Exception) {
            if (existing == null) pfd.close()
            throw error
        }
        tun = pfd
        tunnelAttached = true
        journal.record("tun_ready", "VPN включён после проверки сервера")
    }

    private class TunnelActivationFailure(cause: Exception) : Exception(cause.message, cause)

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
            var countryProbe: Deferred<String>? = null
            val exitCodes = mutableMapOf<String, String>()
            var serviceReport: ServiceHealthChecker.Report? = null
            var badReports = 0
            var selectedAt = 0L
            var nextRequested = false
            var nextNoticeUntil = 0L
            var lastStandbyLog = 0L
            var standbyChecks = 0
            val skippedUntil = mutableMapOf<String, Long>()
            var heartbeat: Deferred<ProbeResult>? = null
            var telegram: ServiceHealthChecker.Result? = null
            var pendingNetwork: String? = null
            var pendingNetworkAt = 0L
            var manual = false
            var message: String? = null
            var lastProbeAt = 0L
            var failures = 0
            var suspected = false
            var errors = 0
            var nextScanAt = 0L
            var lastSearchRefreshAt = 0L
            var nextPassAt = 0L
            var catalog = emptyList<CoreApi.Candidate>()
            var catalogAt = 0L
            var seenCatalogRevision = -1L
            val catalogWaitStarted = SystemClock.elapsedRealtime()
            var standby = SearchQueue()
            var standbyCatalog: List<CoreApi.Candidate>? = null
            var standbyOffset = 0
            var configuredRoutes = emptyMap<String, CoreApi.Candidate>()
            val verified = linkedMapOf<String, HotStandby>()
            val scan = linkedMapOf<String, Deferred<ProbeResult>>()
            fun resetStandby() {
                scan.values.forEach { it.cancel() }
                scan.clear()
                standby = SearchQueue()
                standbyCatalog = null
                nextScanAt = 0L
                heartbeat?.cancel()
                heartbeat = null
            }
            val probing = linkedMapOf<String, Deferred<ProbeResult>>()
            var diagnostics: Job? = null
            fun stopProbes() {
                probing.values.forEach { it.cancel() }
                probing.clear()
                diagnostics?.cancel()
                diagnostics = null
            }

            fun publishDirectory(pending: String? = null) {
                val cutoff = SystemClock.elapsedRealtime() - VERIFIED_FRESH_MS
                verified.values.removeAll { it.checkedAt < cutoff && it.candidate.id != selected?.id }
                VpnState.directoryState.value = ServerDirectory(
                    servers = verified.values.filter { it.checkedAt >= cutoff }
                        .map { CoreApi.verifiedServer(it.candidate, exitCodes[it.candidate.id]) },
                    selectedId = selected?.id,
                    manual = manual,
                    pendingId = pending ?: VpnState.NEXT.takeIf { nextRequested },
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
                verified[candidate.id] = HotStandby(measured, SystemClock.elapsedRealtime(), result.telegram, result.services)
                reputation.recordSuccess(candidate.id)
            }

            fun connecting(detail: String, stage: ConnectionStage = ConnectionStage.CHECKING_SERVERS) {
                VpnState.set(VpnStatus.Connecting(ConnectionProgress(
                    stage = stage,
                    detail = if (search.pass == 1) detail else "Проход ${search.pass} · $detail",
                    startedAt = ensureSearchStartedAt(),
                    candidateIndex = search.queue.checked.size,
                    candidateTotal = search.queue.total,
                    total = catalog.size,
                )))
            }

            var lastNotifiedLabel: String? = null
            fun publishConnected(candidate: CoreApi.Candidate) {
                val services = serviceReport?.results.orEmpty().filterNot { it.service == "Telegram" } +
                    listOfNotNull(telegram)
                val label = CoreApi.prettyName(candidate.name, exitCodes[candidate.id])
                val status = connectedStatus(candidate, services, verified.size, catalog.size, since, label)
                VpnState.set(when {
                    SystemClock.elapsedRealtime() < nextNoticeUntil -> status.copy(pool = "сервер сменён")
                    !manual && badReports >= 2 -> status.copy(pool = "ищем 4 из 4")
                    else -> status
                })
                if (lastNotifiedLabel != label) {
                    nm.notify(NOTIFICATION_ID, notification(getString(R.string.app_name), "Подключено · $label"))
                    lastNotifiedLabel = label
                }
            }

            suspend fun promote(
                candidate: CoreApi.Candidate,
                byUser: Boolean,
                telegramCheck: ServiceHealthChecker.Result,
                reason: String = if (byUser) "manual" else "search",
            ): Boolean {
                try {
                    providerMutationLock.withLock {
                        api.selectNode(candidate.name)
                        protectedProvider = candidate.provider
                    }
                } catch (e: java.io.IOException) {
                    if (e is java.net.ConnectException) throw e
                    journal.record("node_select_error", "Сервер изменился во время проверки")
                    return false
                }
                lock.withLock {
                    ensureActive()
                    if (!sessionActive || network != networkKey()) return false
                    try {
                        attachTunnelLocked()
                    } catch (e: Exception) {
                        throw TunnelActivationFailure(e)
                    }
                }
                val old = selected
                val searchTime = searchStartedAtMs.takeIf { it > 0L }
                    ?.let { SystemClock.elapsedRealtime() - it }
                stopProbes()
                resetStandby()
                if (old != null && (reason == "next" || reason == "upgrade")) {
                    skippedUntil[old.id] = SystemClock.elapsedRealtime() + VERIFIED_FRESH_MS
                }
                if (old != null && reason == "next") {
                    reputation.forget(old.id)
                    reputation.recordFailure(old.id)
                }
                nextRequested = false
                selected = candidate
                manual = byUser
                report?.cancel()
                serviceReport = null
                badReports = 0
                selectedAt = SystemClock.elapsedRealtime()
                nextNoticeUntil = if (reason == "next") selectedAt + 5_000L else 0L
                telegram = telegramCheck
                report = async { checker.check(telegramCheck) }
                countryProbe?.cancel()
                exitCodes.remove(candidate.id)
                countryProbe = async {
                    runCatching { Core.exitCountry(candidate.provider, candidate.name) }.getOrDefault("")
                }
                if (telegramCheck.ok) reputation.remember(candidate.id)
                else reputation.forget(candidate.id)
                verified[candidate.id] = HotStandby(candidate, SystemClock.elapsedRealtime(), telegramCheck)
                since = since ?: System.currentTimeMillis()
                searchStartedAtMs = 0L
                nextPassAt = 0L
                lastProbeAt = SystemClock.elapsedRealtime()
                failures = 0
                suspected = false
                recoveryAttempts = 0
                watchdog.reset()
                if (old != null && old.id != candidate.id && reason != "upgrade") {
                    launch { runCatching { api.closeConnectionsThrough(old.name) } }
                }
                journal.record("vpn_ready", "Найден рабочий сервер", mapOf(
                    "node" to CoreApi.prettyName(candidate.name), "pool" to poolName(candidate.pool),
                    "latency" to candidate.delayMs, "manual" to byUser, "connect_ms" to searchTime,
                    "reason" to reason, "previous_ms" to old?.delayMs,
                    "protocol" to candidate.protocol, "provider" to candidate.provider,
                    "telegram" to if (telegramCheck.ok) "ok" else "unavailable",
                    "checked" to search.queue.checked.size,
                    "candidates" to search.queue.total, "catalog" to catalog.size,
                ))
                return true
            }

            suspend fun consider(result: ProbeResult, penalizeFailure: Boolean): Boolean {
                record(result, penalizeFailure)
                val delayMs = result.delayMs ?: return false
                val tg = result.telegram ?: return false
                val candidate = result.candidate.copy(delayMs = delayMs)
                // Keep a usable web route while the same pass continues looking
                // for Telegram. Never replace one partial result with another.
                if (!tg.ok && selected != null) return false
                if (!promote(candidate, false, tg)) {
                    verified.remove(candidate.id)
                    return false
                }
                publishDirectory()
                publishConnected(candidate)
                return true
            }

            var choice: String? = null
            while (isActive) {
                try {
                    val now = SystemClock.elapsedRealtime()
                    val newNetwork = networkKey()
                    if (newNetwork != network) {
                        if (pendingNetwork != newNetwork) {
                            pendingNetwork = newNetwork
                            pendingNetworkAt = now
                        }
                        if (now - pendingNetworkAt < NETWORK_SETTLE_MS) {
                            delay(250L)
                            continue
                        }
                        journal.record("network_change", "Сеть изменилась", mapOf(
                            "from" to network.substringBefore('_'), "to" to newNetwork.substringBefore('_'),
                        ))
                        stopProbes()
                        network = newNetwork
                        Core.networkChanged()
                        reputation.flush()
                        reputation = NodeReputation(this@ButoneVpnService, network)
                        resetStandby()
                        nextRequested = false
                        skippedUntil.clear()
                        lastStandbyLog = 0L
                        standbyChecks = 0
                        choice = null
                        report?.cancel()
                        report = null
                        serviceReport = null
                        telegram = null
                        countryProbe?.cancel()
                        countryProbe = null
                        exitCodes.clear()
                        verified.clear()
                        search = ServerSearch(network)
                        beginSearchNow()
                        selected = null
                        protectedProvider = null
                        manual = false
                        message = null
                        watchdog.reset()
                        nextScanAt = 0
                        nextPassAt = 0
                        lastSearchRefreshAt = 0
                        publishDirectory()
                    }
                    pendingNetwork = null
                    val revision = catalogRevision
                    if (catalogAt == 0L || revision != seenCatalogRevision || now - catalogAt >= CATALOG_POLL_MS) {
                        catalog = api.candidates(providers)
                        ensureActive()
                        catalogAt = now
                        seenCatalogRevision = revision
                        val configured = catalog.mapTo(hashSetOf()) { it.id }
                        verified.keys.retainAll(configured)
                        configuredRoutes = catalog.associateBy { it.id }
                        verified.replaceAll { id, hot ->
                            val updated = configuredRoutes[id]
                            if (updated != null && selected?.id != id)
                                hot.copy(candidate = updated.copy(delayMs = hot.candidate.delayMs))
                            else hot
                        }
                    }
                    if (selected == null && catalog.isEmpty() && now - catalogWaitStarted < 5_000L) {
                        connecting("Ждём, пока ядро загрузит списки", ConnectionStage.LOADING_SERVERS)
                        delay(250)
                        catalogAt = 0L
                        continue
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
                        // Feed authors change the label or its list position on refresh.
                        // Restore the exact same profile only if its full fingerprint matches.
                        val routeChanged = api.currentNode() != current.name
                        if (routeChanged) {
                            val renamed = catalog.firstOrNull { it.id == current.id && it.name != current.name }
                            if (renamed != null && network == networkKey()) {
                                val restored = providerMutationLock.withLock {
                                    runCatching {
                                        api.selectNode(renamed.name)
                                        api.currentNode() == renamed.name
                                    }.getOrDefault(false)
                                }
                                if (restored) {
                                    val updated = renamed.copy(delayMs = current.delayMs)
                                    selected = updated
                                    verified[current.id]?.let { verified[current.id] = it.copy(candidate = updated) }
                                    lastProbeAt = 0L
                                    journal.record("profile_renamed", "Сохранён маршрут после обновления названия")
                                    continue
                                }
                            }
                        }
                        // Measurements run outside the monitor, so a slow node cannot
                        // block the Next button or a network-change notification.
                        if (!routeChanged && now - lastProbeAt >= interval && heartbeat == null) {
                            lastProbeAt = now
                            heartbeat = async { checkCandidate(api, checker, current) }
                        }
                        val health = heartbeat?.takeIf { it.isCompleted }
                        if (!routeChanged && health != null) {
                            heartbeat = null
                            val result = health.await()
                            if (network != networkKey()) continue
                            if (result.delayMs != null && result.telegram != null) {
                                val updated = current.copy(delayMs = result.delayMs)
                                selected = updated
                                telegram = result.telegram
                                if (result.telegram.ok) reputation.remember(current.id)
                                else reputation.forget(current.id)
                                failures = 0
                                suspected = false
                                watchdog.reset()
                                verified[current.id] = HotStandby(updated, SystemClock.elapsedRealtime(), telegram)
                                if (report == null) report = async { checker.check(result.telegram) }
                            } else failures++
                        }
                        val dead = failures >= if (suspected) TRAFFIC_FAILURES_BEFORE_SWITCH else QUICK_FAILURES_BEFORE_RECHECK
                        if (routeChanged || dead) {
                            report?.cancel()
                            report = null
                            serviceReport = null
                            telegram = null
                            if (dead) {
                                reputation.observe(current, null, dropped = true)
                                reputation.recordFailure(current.id)
                                reputation.forget(current.id)
                            }
                            verified.remove(current.id)
                            if (dead) launch { runCatching { api.closeConnectionsThrough(current.name) } }
                            if (manual) message = "Ручной сервер недоступен. Включён автовыбор."
                            manual = false
                            selected = null
                            protectedProvider = null
                            resetStandby()
                            nextRequested = false
                            search = ServerSearch(network)
                            stopProbes()
                            nextPassAt = 0L
                            beginSearchNow()
                            journal.record("traffic_stall_confirmed", "Подбираем резервный сервер", mapOf(
                                "node" to CoreApi.prettyName(current.name), "route_changed" to routeChanged,
                            ))
                        }
                    }

                    val requested = choice
                    choice = null
                    when (val id = requested) {
                        null -> Unit
                        VpnState.NEXT -> if (selected != null) {
                            nextRequested = !nextRequested
                            message = null
                            if (nextRequested) {
                                // Recheck the freshest reserves first, without dropping the tunnel.
                                nextScanAt = 0L
                                standby = SearchQueue()
                                standbyCatalog = null
                                journal.record("next_requested", "Запрошен другой сервер")
                            }
                            publishDirectory()
                        }
                        VpnState.AUTO -> {
                            nextRequested = false
                            manual = false
                            message = "Автовыбор включён"
                        }
                        else -> {
                            message = null
                            nextRequested = false
                            val target = verified[id]?.takeIf { now - it.checkedAt < VERIFIED_FRESH_MS }
                            if (target == null) {
                                message = "Проверка устарела. Выберите другой сервер."
                            } else if (selected?.id == id) {
                                manual = true
                            } else {
                                publishDirectory(id)
                                val delayMs = api.verifiedLatency(target.candidate)
                                ensureActive()
                                if (network == networkKey() && delayMs != null) {
                                    val candidate = target.candidate.copy(delayMs = delayMs)
                                    val tg = checker.probeTelegram(candidate, STANDARD_TELEGRAM_MS)
                                    if (!promote(candidate, true, tg)) {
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
                        lastNotifiedLabel = null
                        if (network == "network_0") {
                            connecting("Нет сети. Продолжим автоматически, когда появится интернет.",
                                ConnectionStage.WAITING_FOR_SERVERS)
                            delay(750L)
                            continue
                        }
                        if (search.loadedCatalog !== catalog) {
                            val offset = search.explorationOffset
                                ?: reputation.nextExplorationOffset().also { search.explorationOffset = it }
                            val ranked = rankedCandidates(catalog, reputation, verified, search.queue.checked,
                                network.startsWith("cellular_"), offset)
                            search.queue.sync(ranked)
                            search.loadedCatalog = catalog
                            val live = ranked.mapTo(hashSetOf()) { it.id }
                            probing.keys.filterNot { it in live }.forEach { probing.remove(it)?.cancel() }
                        }

                        // Process each completed slot independently. Only completed checks
                        // count. A catalog update, cancellation or restart cannot spend a slot.
                        val ready = probing.filterValues { it.isCompleted }
                        val results = ready.map { (id, task) ->
                            probing.remove(id)
                            task.await()
                        }.filter { search.queue.isCurrent(it.candidate) }
                        if (network != networkKey()) continue
                        results.forEach {
                            search.queue.complete(it.candidate.id)
                            reputation.observe(it.candidate, it.delayMs)
                        }
                        val verifiedResults = results.filter { it.delayMs != null }
                            .sortedWith(compareByDescending<ProbeResult> { it.telegram?.ok == true }
                                .thenBy { it.delayMs })
                        var applied = false
                        for (result in verifiedResults) {
                            if (!applied) applied = consider(result, penalizeFailure = false)
                            else record(result, penalizeFailure = false)
                        }
                        if (applied) continue

                        val checked = search.queue.checked.size
                        if ((checked >= REFRESH_AFTER || !search.queue.hasPending) &&
                            (lastSearchRefreshAt == 0L || now - lastSearchRefreshAt >= SEARCH_REFRESH_INTERVAL_MS)) {
                            lastSearchRefreshAt = now
                            refreshRequests.trySend(Unit)
                        }
                        val slots = SEARCH_WINDOW
                        val batch = search.queue.next((slots - probing.size).coerceAtLeast(0), probing::containsKey)
                        for ((index, candidate) in batch.withIndex()) {
                            val first = (checked + index) % 3
                            probing[candidate.id] = async { checkCandidate(api, checker, candidate, first) }
                        }
                        if (!search.queue.hasPending && probing.isEmpty()) {
                            if (nextPassAt == 0L) {
                                nextPassAt = now + PASS_RETRY_MS
                                journal.record("search_exhausted", "Проверка каталога завершена", mapOf(
                                    "pass" to search.pass, "checked" to checked, "catalog" to catalog.size,
                                    "candidates" to search.queue.total, "reason" to "complete",
                                ))
                            } else if (now >= nextPassAt && catalog.isNotEmpty()) {
                                nextPassAt = 0L
                                search = ServerSearch(network, search.pass + 1)
                                continue
                            }
                            connecting(
                                "Список проверен. Ждём обновления и повторяем проверку.",
                                ConnectionStage.WAITING_FOR_SERVERS,
                            )
                        } else {
                            nextPassAt = 0L
                            if (batch.isNotEmpty() && checked >= search.nextLogAt) {
                                search.nextLogAt = (checked / LOG_INTERVAL + 1) * LOG_INTERVAL
                                journal.record("search_batch", if (checked == 0) "Начало поиска" else "Продолжаем поиск",
                                    mapOf("checked" to checked, "catalog" to catalog.size, "planned" to search.queue.total,
                                        "pass" to search.pass, "active" to probing.size,
                                        "learned_profiles" to reputation.learnedProfiles(),
                                        "protocols" to batch.groupingBy { it.protocol }.eachCount(),
                                        "sources" to batch.map { it.provider }.distinct()))
                            }
                            val background = now - ensureSearchStartedAt() >= BACKGROUND_LABEL_MS
                            connecting("Проверяем HTTPS и Telegram · в работе ${probing.size}",
                                if (background) ConnectionStage.BACKGROUND_SEARCH else ConnectionStage.CHECKING_SERVERS)
                            if (!BuildConfig.IS_TV && !search.diagnosed && background && batch.isNotEmpty()) {
                                search.diagnosed = true
                                val sample = batch.distinctBy { it.protocol }.take(DIAGNOSTIC_SAMPLE_SIZE)
                                diagnostics = launch { diagnose(api, sample) }
                            }
                        }
                    } else if (probing.isNotEmpty() || diagnostics != null) {
                        stopProbes()
                    }
                    val active = selected
                    if (active != null) {
                        if (standbyCatalog !== catalog) {
                            val eligible = catalog.filterNot { it.id == active.id }
                            standby.sync(rankedCandidates(eligible, reputation, verified, standby.checked,
                                network.startsWith("cellular_"), standbyOffset))
                            standbyCatalog = catalog
                        }
                        val completed = scan.filterValues { it.isCompleted }.map { (id, task) ->
                            scan.remove(id)
                            task.await()
                        }.filter { configuredRoutes[it.candidate.id]?.name == it.candidate.name && it.candidate.id != active.id }
                        if (network != networkKey()) continue
                        completed.forEach { result ->
                            standby.complete(result.candidate.id)
                            standbyChecks++
                            record(result, penalizeFailure = false)
                            reputation.observe(result.candidate, result.delayMs, result.services?.okCount)
                        }
                        val activeOk = serviceReport?.okCount ?: 0
                        val age = now - selectedAt
                        val wantsBetter = !manual && serviceReport != null &&
                            !RouteQuality.hold(active.delayMs, activeOk)
                        skippedUntil.entries.removeAll { it.value <= now }
                        fun allowed(c: CoreApi.Candidate) = c.id != active.id && c.id !in skippedUntil
                        fun better(ms: Int, ok: Int) = serviceReport != null && report == null &&
                            RouteQuality.improve(active.delayMs, activeOk, ms, ok, badReports, age, manual)
                        val recentReserves = if (nextRequested) verified.values.asSequence()
                            .filter { it.services?.okCount == 4 && now - it.checkedAt <= 10_000L }
                            .map { ProbeResult(it.candidate, it.candidate.delayMs, it.telegram, it.services) }
                        else emptySequence()
                        val best = (completed.asSequence() + recentReserves)
                            .filter { it.delayMs != null && it.telegram != null && allowed(it.candidate) }
                            .filter { if (nextRequested) (it.services?.okCount ?: 0) > 0
                                else better(checkNotNull(it.delayMs), it.services?.okCount ?: 0) }
                            .sortedWith(compareByDescending<ProbeResult> { it.services?.okCount ?: 0 }
                                .thenBy { it.delayMs }).firstOrNull()
                        if (best != null && network == networkKey()) {
                            val target = best.candidate.copy(delayMs = checkNotNull(best.delayMs))
                            val reason = if (nextRequested) "next" else "upgrade"
                            if (promote(target, false, checkNotNull(best.telegram), reason)) {
                                journal.record("server_switch", "Выбран другой сервер", mapOf(
                                    "reason" to reason, "old_ms" to active.delayMs, "new_ms" to target.delayMs,
                                    "old_ok" to activeOk, "new_ok" to best.services?.okCount))
                                publishDirectory()
                                publishConnected(target)
                                choice = null
                                continue
                            }
                            verified.remove(target.id)
                        }
                        if (completed.isNotEmpty() && (lastStandbyLog == 0L || now - lastStandbyLog >= 60_000L)) {
                            lastStandbyLog = now
                            journal.record("standby_scan", "Проверка резервных серверов", mapOf(
                                "learned_profiles" to reputation.learnedProfiles(),
                                "checked" to standbyChecks, "ready" to verified.values.count { it.services?.okCount == 4 },
                                "current_ms" to active.delayMs, "current_ok" to activeOk, "manual" to manual))
                        }
                        if (scan.isEmpty() && !standby.hasPending && now >= nextScanAt) {
                            standby = SearchQueue()
                            standbyCatalog = null
                            standbyOffset++
                            nextScanAt = now + if (nextRequested) 1_000L else STANDBY_SCAN_INTERVAL_MS
                        } else if (now >= nextScanAt) {
                            val urgent = nextRequested || (wantsBetter && badReports >= 2)
                            val capacity = if (nextRequested) SEARCH_WINDOW else if (urgent) 5 else STANDBY_BATCH
                            val room = (capacity - scan.size).coerceAtLeast(0)
                            // Revalidate an earlier excellent result when the active
                            // route degrades or the user explicitly asks for a switch.
                            val known = verified.values.filter {
                                allowed(it.candidate) && it.candidate.id !in scan && (
                                    nextRequested || now - it.checkedAt >= VERIFIED_FRESH_MS - 60_000L ||
                                        better(it.candidate.delayMs, it.services?.okCount ?: 0))
                            }.sortedWith(compareByDescending<HotStandby> { it.services?.okCount ?: 0 }
                                .thenBy { it.candidate.delayMs }).mapNotNull { configuredRoutes[it.candidate.id] }
                                .take(if (nextRequested) room else 1)
                            val batch = (known + standby.next(room, scan::containsKey)).distinctBy { it.id }.take(room)
                            for (c in batch) {
                                if (!allowed(c)) {
                                    standby.complete(c.id)
                                    continue
                                }
                                val first = (standbyChecks + scan.size) % 3
                                scan[c.id] = async {
                                    val checked = checkCandidate(api, checker, c, first)
                                    val tg = checked.telegram ?: return@async checked
                                    checked.copy(services = checker.standby(c, tg))
                                }
                            }
                            nextScanAt = now + when {
                                nextRequested -> 250L
                                urgent -> 2_000L
                                wantsBetter || verified.size < 3 -> INITIAL_SCAN_MS
                                else -> STANDBY_SCAN_INTERVAL_MS
                            }
                        }
                    }

                    ensureActive()
                    publishDirectory()
                    selected?.let { candidate ->
                        val country = countryProbe?.takeIf { it.isCompleted }
                        if (country != null) {
                            countryProbe = null
                            val code = country.await()
                            if (code.length == 2 && network == networkKey() && api.currentNode() == candidate.name) {
                                exitCodes[candidate.id] = code
                                publishDirectory()
                                journal.record("exit_country", "Проверена страна выхода",
                                    mapOf("node" to CoreApi.prettyName(candidate.name, code)))
                            }
                        }
                        val finishedReport = report?.takeIf { it.isCompleted }
                        if (finishedReport != null) {
                            report = null
                            val services = finishedReport.await()
                            if (network == networkKey() && api.currentNode() == candidate.name) {
                                serviceReport = services
                                telegram = services.results.first { it.service == "Telegram" }
                                reputation.observe(candidate, candidate.delayMs, services.okCount)
                                badReports = if (services.okCount == 4) 0 else badReports + 1
                                if (badReports == 1) {
                                    report = async {
                                        delay(5_000L)
                                        checker.check(checker.probeTelegram(candidate, STANDARD_TELEGRAM_MS))
                                    }
                                }
                                if (services.okCount <= 1 && badReports == 1) {
                                    lastProbeAt = 0L
                                    suspected = true
                                }
                                if (badReports == 2 && !manual) nextScanAt = 0L
                                journal.record(
                                    "service_probe",
                                    if (services.usable) "Сервер прошёл проверку сервисов" else "Сервер не прошёл проверку сервисов",
                                    mapOf("node" to CoreApi.prettyName(candidate.name, exitCodes[candidate.id]), "provider" to candidate.provider,
                                        "result" to services.compact()),
                                )
                            }
                        }
                        publishConnected(candidate)
                    }
                    errors = 0
                } catch (e: TunnelActivationFailure) {
                    journal.record("tun_error", "Android не включил VPN после проверки",
                        mapOf("cause" to e.cause?.javaClass?.simpleName))
                    lock.withLock {
                        ensureActive()
                        stopVpnLocked(VpnStatus.Error(e.message ?: "Не удалось включить VPN"))
                    }
                    break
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
                    nextRequested -> 180L
                    selected != null && scan.isNotEmpty() -> 650L
                    selected != null -> 1_800L
                    VpnState.status.value.let { it is VpnStatus.Connecting && it.progress.stage == ConnectionStage.WAITING_FOR_SERVERS } -> 2_000L
                    catalogAt == 0L -> 3_000L
                    else -> 150L
                }
                choice = withTimeoutOrNull(pause) { VpnState.choices.receive() }
            }
            stopProbes()
            resetStandby()
            reputation.flush()
            countryProbe?.cancel()
            report?.cancel()
        }

    private class ServerSearch(val network: String, val pass: Int = 1) {
        val queue = SearchQueue()
        var loadedCatalog: List<CoreApi.Candidate>? = null
        var explorationOffset: Int? = null
        var nextLogAt = 0
        var diagnosed = false
    }

    private data class HotStandby(
        val candidate: CoreApi.Candidate,
        val checkedAt: Long,
        val telegram: ServiceHealthChecker.Result?,
        val services: ServiceHealthChecker.Report? = null,
    )
    private data class ProbeResult(
        val candidate: CoreApi.Candidate,
        val delayMs: Int?,
        val telegram: ServiceHealthChecker.Result? = null,
        val services: ServiceHealthChecker.Report? = null,
    )

    private suspend fun checkCandidate(
        api: CoreApi, checker: ServiceHealthChecker, candidate: CoreApi.Candidate, first: Int = 0,
    ): ProbeResult {
        val delayMs = api.verifiedLatency(candidate, first)
        currentCoroutineContext().ensureActive()
        val tg = delayMs?.let { checker.probeTelegram(candidate, STANDARD_TELEGRAM_MS) }
        return ProbeResult(candidate, delayMs, tg)
    }

    /** Diagnostics are advisory. They never consume an entry or hold up search. */
    private suspend fun diagnose(api: CoreApi, sample: List<CoreApi.Candidate>) {
        for ((index, candidate) in sample.withIndex()) {
            currentCoroutineContext().ensureActive()
            val result = runCatching { api.diagnoseCandidate(candidate, index % 3) }.getOrNull() ?: continue
            currentCoroutineContext().ensureActive()
            journal.record("probe_diagnostic", "Результат проверки профиля", mapOf(
                "provider" to candidate.provider, "protocol" to candidate.protocol,
                "target" to result.target, "dns" to result.dns, "tcp" to result.tcp,
                "proxy" to result.proxy, "tls" to result.tls, "https" to result.https,
                "http" to result.httpCode.takeIf { it > 0 }, "delay_ms" to result.delayMs,
            ).filterValues { it != null })
        }
    }

    private fun rankedCandidates(
        catalog: List<CoreApi.Candidate>,
        reputation: NodeReputation,
        verified: Map<String, HotStandby>,
        attempted: Set<String>,
        cellular: Boolean,
        offset: Int,
    ): List<CoreApi.Candidate> {
        val valid = catalog.filterNot { it.id in attempted }
        val preferred = (verified.values
            .filter { SystemClock.elapsedRealtime() - it.checkedAt < VERIFIED_FRESH_MS }
            .filter { it.telegram?.ok == true }
            .sortedBy { it.candidate.delayMs }.map { it.candidate.id } + reputation.recent()).distinct()
        val ordered = SearchOrder.rank(valid, preferred, cellular, offset)
        val warm = verified.values.filter { SystemClock.elapsedRealtime() - it.checkedAt < VERIFIED_FRESH_MS }
            .sortedWith(compareByDescending<HotStandby> { it.services?.okCount ?: 0 }
                .thenBy { it.candidate.delayMs })
        val byId = valid.associateBy { it.id }
        return (warm.mapNotNull { byId[it.candidate.id] }.filterNot { reputation.isCoolingDown(it.id) } +
            reputation.prioritize(ordered)).distinctBy { it.id }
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
        candidate: CoreApi.Candidate, services: List<ServiceHealthChecker.Result>, alive: Int, total: Int, since: Long?,
        label: String,
    ) = VpnStatus.Connected(
        node = label,
        delayMs = candidate.delayMs,
        alive = alive,
        total = total,
        serviceOk = services.count { it.ok },
        serviceTotal = 4,
        services = services.map { ServiceAvailability(it.service, it.ok, it.latencyMs) },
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
        if (recoveryJob?.isActive == true || !sessionActive) return
        recoveryJob = scope.launch {
            val attempt = ++recoveryAttempts
            val pause = when (attempt) {
                1 -> 1_000L
                2 -> 5_000L
                3 -> 15_000L
                else -> 30_000L
            }
            lock.withLock {
                if (!sessionActive) return@withLock
                monitorJob?.cancelAndJoin()
                refreshJob?.cancelAndJoin()
                monitorJob = null
                refreshJob = null
                VpnState.resetDirectory()
                runCatching { if (Core.isRunning()) Core.stop() }
                    .onFailure { Log.w(TAG, "core stop before recovery", it) }
                VpnState.apiSecret = null
                tunnelAttached = false
                VpnState.set(
                    VpnStatus.Connecting(
                        ConnectionProgress(
                            stage = ConnectionStage.RECOVERING,
                            detail = "Перезапускаем ядро и продолжим с текущего места",
                            startedAt = ensureSearchStartedAt(),
                            candidateIndex = search.queue.checked.size,
                            candidateTotal = search.queue.total,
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
                if (!sessionActive) return@withLock
                try {
                    val sources = repo.prepareOffline()
                    if (sources.isEmpty()) error("Нет доступных списков серверов")
                    launchCoreLocked(repo, sources, search)
                    Log.i(TAG, "automatic recovery attempt $attempt started")
                    journal.record("recovery_started", "Поиск продолжен после перезапуска ядра", mapOf(
                        "attempt" to attempt, "checked" to search.queue.checked.size, "candidates" to search.queue.total,
                    ))
                } catch (e: Exception) {
                    Log.e(TAG, "automatic recovery attempt $attempt failed", e)
                    journal.record("recovery_error", "Автоматическое переподключение не удалось", mapOf("attempt" to attempt, "error" to e.toString()))
                    retry = true
                }
            }
            recoveryJob = null
            if (retry && sessionActive) requestRecovery(repo, search)
        }
    }

    /** Fetches stale lists through Mihomo's own proxy, so blocked mirrors still work. */
    private suspend fun refreshSubscriptions(
        repo: SubscriptionRepository,
        api: CoreApi,
        activeProviders: Set<String>,
    ) {
        delay(1_000L)
        while (currentCoroutineContext().isActive) {
            val proxyReady = VpnState.status.value is VpnStatus.Connected
            if (proxyReady) {
                if (!repo.refreshCatalog(ConfigBuilder.MIXED_PORT)) repo.refreshCatalog(null)
            } else {
                if (!repo.refreshCatalog(null)) repo.refreshCatalog(ConfigBuilder.MIXED_PORT)
            }
            val maxAge = if (proxyReady) SubscriptionRepository.MAX_AGE_MS else SEARCH_REFRESH_AGE_MS
            // Slow mirrors cannot block unrelated feeds. Serialize file replacement,
            // live reload and rollback, including catalogRevision updates.
            coroutineScope {
                val downloads = Semaphore(3)
                for (source in repo.staleSources(maxAge)) launch {
                    downloads.withPermit {
                        currentCoroutineContext().ensureActive()
                        val connected = VpnState.status.value is VpnStatus.Connected
                        val update = if (connected) {
                            repo.download(source, proxyPort = ConfigBuilder.MIXED_PORT)
                                ?: repo.download(source, proxyPort = null)
                        } else {
                            repo.download(source, proxyPort = null)
                                ?: repo.download(source, proxyPort = ConfigBuilder.MIXED_PORT)
                        } ?: return@withPermit

                        currentCoroutineContext().ensureActive()
                        providerMutationLock.withLock {
                            val installed = try {
                                if (repo.discardIfUnchanged(update)) return@withPermit
                                if (source.id == protectedProvider) {
                                    repo.stage(update)
                                    journal.record("source_update", "Список сохранён до следующего запуска",
                                        mapOf("provider" to source.id, "apply" to "next_start"))
                                    return@withPermit
                                }
                                repo.install(update)
                            } catch (e: Exception) {
                                repo.discard(update)
                                Log.w(TAG, "install ${source.id}: $e")
                                return@withPermit
                            }

                            val reloaded = source.id in activeProviders
                            try {
                                if (reloaded) api.reloadProvider(source.id)
                                currentCoroutineContext().ensureActive()
                                repo.commit(installed)
                                if (reloaded) catalogRevision++
                                Log.i(TAG, "updated provider ${source.id}")
                                journal.record("source_update", "Список серверов обновлён",
                                    mapOf("provider" to source.id, "apply" to if (reloaded) "live" else "next_start"))
                            } catch (e: CancellationException) {
                                repo.rollback(installed)
                                if (reloaded) runCatching { api.reloadProvider(source.id) }
                                throw e
                            } catch (e: Exception) {
                                repo.rollback(installed)
                                if (reloaded) runCatching { api.reloadProvider(source.id) }
                                Log.w(TAG, "reload ${source.id}: $e")
                                journal.record("source_update_error", "Не удалось применить список серверов", mapOf("provider" to source.id, "error" to e.toString()))
                            }
                        }
                    }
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
        private const val BACKGROUND_LABEL_MS = 10_000L
        private const val NETWORK_SETTLE_MS = 1_000L
        private const val DIAGNOSTIC_SAMPLE_SIZE = 4
        private const val STANDARD_TELEGRAM_MS = 5_000
        private const val SEARCH_WINDOW = 16
        private const val REFRESH_AFTER = 72
        private const val LOG_INTERVAL = 72
        private const val PASS_RETRY_MS = 60_000L
        private const val STANDBY_BATCH = 3
        private const val INITIAL_SCAN_MS = 3_000L
        private const val STANDBY_SCAN_INTERVAL_MS = 12_000L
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

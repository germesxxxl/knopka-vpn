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
import kotlinx.coroutines.awaitAll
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
            var retriedServices = false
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
            var nextPreferredRetryAt = 0L
            var catalog = emptyList<CoreApi.Candidate>()
            var catalogAt = 0L
            var seenCatalogRevision = -1L
            val catalogWaitStarted = SystemClock.elapsedRealtime()
            val standbyAttempted = mutableSetOf<String>()
            val verified = linkedMapOf<String, HotStandby>()
            var scan: Deferred<List<ProbeResult>>? = null

            fun publishDirectory(pending: String? = null) {
                val cutoff = SystemClock.elapsedRealtime() - VERIFIED_FRESH_MS
                verified.values.removeAll { it.checkedAt < cutoff && it.candidate.id != selected?.id }
                VpnState.directoryState.value = ServerDirectory(
                    servers = verified.values.filter { it.checkedAt >= cutoff }
                        .map { CoreApi.verifiedServer(it.candidate, exitCodes[it.candidate.id]) },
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
                verified[candidate.id] = HotStandby(measured, SystemClock.elapsedRealtime(), result.telegram)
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

            fun publishConnected(candidate: CoreApi.Candidate) {
                val services = serviceReport?.results.orEmpty().filterNot { it.service == "Telegram" } +
                    listOfNotNull(telegram)
                val label = CoreApi.prettyName(candidate.name, exitCodes[candidate.id])
                VpnState.set(connectedStatus(candidate, services, verified.size, catalog.size, since, label))
                nm.notify(NOTIFICATION_ID, notification(getString(R.string.app_name), "Подключено · $label"))
            }

            suspend fun promote(
                candidate: CoreApi.Candidate,
                byUser: Boolean,
                telegramCheck: ServiceHealthChecker.Result,
            ): Boolean {
                try {
                    providerMutationLock.withLock { api.selectNode(candidate.name) }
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
                selected = candidate
                manual = byUser
                report?.cancel()
                serviceReport = null
                retriedServices = false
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
                    "protocol" to candidate.protocol, "provider" to candidate.provider,
                    "telegram" to if (telegramCheck.ok) "ok" else "unavailable",
                    "checked" to search.checked.size,
                    "candidates" to search.considered.size, "catalog" to catalog.size,
                ))
                return true
            }

            suspend fun consider(result: ProbeResult, penalizeFailure: Boolean): Boolean {
                record(result, penalizeFailure)
                val delayMs = result.delayMs ?: return false
                val tg = result.telegram ?: return false
                val candidate = result.candidate.copy(delayMs = delayMs)
                if (!tg.ok) {
                    if (delayMs < (search.fallback?.delayMs ?: Int.MAX_VALUE)) search.fallback = result
                    return false
                }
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
                        network = newNetwork
                        Core.networkChanged()
                        reputation = NodeReputation(this@ButoneVpnService, network)
                        scan?.cancelAndJoin()
                        scan = null
                        report?.cancel()
                        report = null
                        serviceReport = null
                        telegram = null
                        countryProbe?.cancel()
                        countryProbe = null
                        exitCodes.clear()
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
                    pendingNetwork = null
                    val finishedScan = scan?.takeIf { it.isCompleted }
                    if (finishedScan != null) {
                        scan = null
                        val results = finishedScan.await()
                        if (network == networkKey()) {
                            results.forEach { record(it) }
                            if (telegram?.ok == false && !manual && choice == null) {
                                for (result in results.filter { it.telegram?.ok == true }) {
                                    if (consider(result, penalizeFailure = false)) break
                                }
                            }
                        }
                    }
                    val revision = catalogRevision
                    if (catalogAt == 0L || revision != seenCatalogRevision || now - catalogAt >= CATALOG_POLL_MS) {
                        val oldCatalog = catalog.mapTo(hashSetOf()) { it.id }
                        catalog = api.candidates(providers)
                        ensureActive()
                        catalogAt = now
                        seenCatalogRevision = revision
                        val configured = catalog.mapTo(hashSetOf()) { it.id }
                        search.fresh.retainAll(configured)
                        search.fresh.removeAll(search.checked)
                        if (oldCatalog.isNotEmpty()) {
                            search.fresh += catalog.asSequence().map { it.id }
                                .filterNot { it in oldCatalog || it in search.checked || it in search.planned }
                                .take((MAX_FRESH_CANDIDATES - search.fresh.size).coerceAtLeast(0)).toList()
                        }
                        verified.keys.retainAll(configured)
                        standbyAttempted.retainAll(configured)
                        search.considered.retainAll(configured + search.checked)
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
                        if (!routeChanged && now - lastProbeAt >= interval) {
                            lastProbeAt = now
                            val reachability = api.probeSelectedQuorum(current)
                            val tg = if (reachability) checker.probeTelegram(current, STANDARD_TELEGRAM_MS) else null
                            if (network != networkKey()) continue
                            if (reachability) {
                                telegram = tg
                                if (tg?.ok == true) reputation.remember(current.id)
                                else reputation.forget(current.id)
                                failures = 0
                                suspected = false
                                watchdog.reset()
                                verified[current.id] = HotStandby(current, SystemClock.elapsedRealtime(), tg)
                            } else failures++
                        }
                        val dead = failures >= if (suspected) TRAFFIC_FAILURES_BEFORE_SWITCH else QUICK_FAILURES_BEFORE_RECHECK
                        if (routeChanged || dead) {
                            report?.cancel()
                            report = null
                            serviceReport = null
                            telegram = null
                            if (dead) {
                                reputation.recordFailure(current.id)
                                reputation.forget(current.id)
                            }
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

                    if (selected != null && telegram?.ok == false && !manual && choice == null) {
                        val reserve = verified.values
                            .filter { it.telegram?.ok == true && it.candidate.id != selected?.id &&
                                now - it.checkedAt < VERIFIED_FRESH_MS }
                            .minByOrNull { it.candidate.delayMs }
                        if (reserve != null) {
                            val candidate = reserve.candidate
                            val latency = async { api.probeCandidate(candidate, SECOND_DESTINATION, FAST_PROBE_MS) }
                            val tg = async { checker.probeTelegram(candidate, FAST_TELEGRAM_MS) }
                            val result = ProbeResult(candidate, latency.await(), tg.await())
                            if (network != networkKey()) continue
                            if (result.telegram?.ok == true) consider(result, penalizeFailure = false)
                            else record(result, penalizeFailure = false)
                        }
                    }

                    if (selected == null) {
                        if (network == "network_0") {
                            connecting("Нет сети. Продолжим автоматически, когда появится интернет.",
                                ConnectionStage.WAITING_FOR_SERVERS)
                            delay(750L)
                            continue
                        }
                        val offset = search.explorationOffset
                            ?: reputation.nextExplorationOffset().also { search.explorationOffset = it }
                        val existing = catalog.associateBy { it.id }
                        // A source can remove an untested profile mid-attempt. Refill its slot.
                        search.planned.removeAll { it !in existing && it !in search.checked }
                        val needsReserve = !search.expanded && search.planned.size >= INITIAL_SEARCH_CANDIDATES &&
                            search.planned.none { it !in search.checked && !reputation.isCoolingDown(it) }
                        if (needsReserve) {
                            search.expanded = true
                            if (lastSearchRefreshAt == 0L) {
                                lastSearchRefreshAt = now
                                refreshRequests.trySend(Unit)
                            }
                        }
                        val target = if (search.expanded) MAX_SEARCH_CANDIDATES else INITIAL_SEARCH_CANDIDATES
                        if (search.planned.size < target) {
                            val eligible = rankedCandidates(catalog, reputation, verified, search.checked,
                                network.startsWith("cellular_"), offset)
                            planExploration(search, eligible, offset)
                        }
                        val byId = (search.planned + search.fresh).asSequence()
                            .filterNot { it in search.checked || reputation.isCoolingDown(it) }
                            .mapNotNull(existing::get).associateBy { it.id }
                        val planned = search.planned.mapNotNull(byId::get)
                        val ordered = (planned.take(SEARCH_WINDOW) +
                            search.fresh.mapNotNull(byId::get) + planned.drop(SEARCH_WINDOW))
                            .distinctBy { it.id }
                        search.considered += ordered.map { it.id }
                        val elapsed = now - ensureSearchStartedAt()
                        val fallback = search.fallback
                        if (fallback != null && (elapsed >= FAST_SEARCH_MS || ordered.isEmpty())) {
                            search.fallback = null
                            val verifiedAt = verified[fallback.candidate.id]?.checkedAt ?: 0L
                            val candidate = fallback.candidate.copy(delayMs = checkNotNull(fallback.delayMs))
                            if (now - verifiedAt <= FALLBACK_FRESH_MS &&
                                promote(candidate, false, checkNotNull(fallback.telegram))
                            ) {
                                publishDirectory()
                                publishConnected(candidate)
                                continue
                            }
                        }
                        if (!BuildConfig.IS_TV && !search.diagnosed && elapsed >= FAST_SEARCH_MS &&
                            search.checked.isNotEmpty() && catalog.isNotEmpty()) {
                            search.diagnosed = true
                            val available = ordered
                            if (available.isEmpty()) continue
                            val diverse = available.distinctBy { it.protocol }
                            val sample = (diverse + available).distinctBy { it.id }.take(DIAGNOSTIC_SAMPLE_SIZE)
                            connecting(
                                "Проверяем DNS, соединение и HTTPS на нескольких серверах",
                                ConnectionStage.BACKGROUND_SEARCH,
                            )
                            journal.record("probe_diagnostic_start", "Начата диагностика подключения", mapOf(
                                "profiles" to sample.size, "transport" to network.substringBefore('_'),
                            ))
                            val results = sample.mapIndexed { index, candidate ->
                                async { api.diagnoseCandidate(candidate, index % 3) }
                            }.awaitAll()
                            if (network != networkKey()) continue
                            for (result in results) {
                                search.checked += result.candidate.id
                                journal.record("probe_diagnostic", "Результат проверки профиля", mapOf(
                                    "provider" to result.candidate.provider, "protocol" to result.candidate.protocol,
                                    "target" to result.target, "dns" to result.dns, "tcp" to result.tcp,
                                    "proxy" to result.proxy, "tls" to result.tls, "https" to result.https,
                                    "http" to result.httpCode.takeIf { it > 0 }, "delay_ms" to result.delayMs,
                                ).filterValues { it != null })
                            }
                            val working = results.mapNotNull { result ->
                                result.delayMs?.let { result.candidate.copy(delayMs = it) }
                            }.sortedBy { it.delayMs }
                            val verifiedServices = working.map { candidate ->
                                async {
                                    ProbeResult(candidate, candidate.delayMs,
                                        checker.probeTelegram(candidate, STANDARD_TELEGRAM_MS))
                                }
                            }.awaitAll()
                            for (result in verifiedServices) {
                                if (consider(result, penalizeFailure = false)) break
                            }
                            continue
                        }
                        val background = elapsed >= FAST_SEARCH_MS
                        if (background && ordered.isNotEmpty() && now < search.nextBatchAt) {
                            connecting(
                                "Продолжаем проверку в фоне. VPN можно отключить кнопкой.",
                                ConnectionStage.BACKGROUND_SEARCH,
                            )
                            delay(1_000L)
                            continue
                        }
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
                                val limitReached = search.checked.size >= MAX_SEARCH_CANDIDATES
                                journal.record("search_exhausted", "Рабочий сервер не найден в этой попытке", mapOf(
                                    "checked" to search.checked.size, "candidates" to search.considered.size,
                                    "catalog" to catalog.size, "reason" to if (limitReached) "budget" else "no_eligible",
                                ))
                            }
                            connecting(
                                "Подходящий сервер пока не найден. Ждём обновления списка или смены сети.",
                                ConnectionStage.WAITING_FOR_SERVERS,
                            )
                            if (lastSearchRefreshAt == 0L || now - lastSearchRefreshAt >= SEARCH_REFRESH_INTERVAL_MS) {
                                lastSearchRefreshAt = now
                                refreshRequests.trySend(Unit)
                            }
                        } else {
                            val fast = !retrying && elapsed < FAST_SEARCH_MS
                            val stage = when {
                                background -> ConnectionStage.BACKGROUND_SEARCH
                                fast -> ConnectionStage.CHECKING_SERVERS
                                else -> ConnectionStage.TRYING_NEXT
                            }
                            val detail = when {
                                retrying -> "Перепроверяем недавно работавшие серверы"
                                search.expanded -> "Проверяем дополнительный резерв"
                                background -> "Проверяем приоритетные серверы в фоне"
                                fast -> "Проверяем недавние серверы и резерв"
                                else -> "Проверяем остальные серверы"
                            }
                            val batch = candidates.take(SEARCH_WINDOW)
                            if (background) search.nextBatchAt = now + BACKGROUND_SEARCH_INTERVAL_MS
                            search.considered += batch.map { it.id }
                            if (search.checked.isEmpty() || (search.expanded && !search.loggedExpansion)) {
                                search.loggedExpansion = search.expanded
                                journal.record("search_batch", if (search.expanded) "Дополнительный резерв" else "Начало поиска",
                                    mapOf("catalog" to catalog.size, "planned" to search.considered.size,
                                        "protocols" to batch.groupingBy { it.protocol }.eachCount(),
                                        "sources" to batch.map { it.provider }.distinct()))
                            }
                            connecting(detail, stage)
                            probeBatch(
                                api, checker, batch, SEARCH_WINDOW,
                                timeoutMs = if (fast) FAST_PROBE_MS else STANDARD_PROBE_MS,
                                telegramTimeoutMs = if (fast) FAST_TELEGRAM_MS else STANDARD_TELEGRAM_MS,
                                retryProbe = retrying,
                            ) { result ->
                                if (network != networkKey()) return@probeBatch true
                                search.checked += result.candidate.id
                                val applied = consider(result, penalizeFailure = !fast && !retrying)
                                if (!applied) {
                                    if (SystemClock.elapsedRealtime() - ensureSearchStartedAt() >= FAST_SEARCH_MS) {
                                        connecting(if (search.expanded) "Проверяем дополнительный резерв"
                                            else "Проверяем приоритетные серверы в фоне", ConnectionStage.BACKGROUND_SEARCH)
                                    } else {
                                        connecting(detail, stage)
                                    }
                                }
                                applied
                            }
                        }
                    } else if (scan == null && now >= nextScanAt) {
                        val currentId = selected?.id
                        val eligible = catalog.filter { it.id != currentId && it.id !in verified }
                        val other = rankedCandidates(eligible, reputation, emptyMap(), standbyAttempted,
                            network.startsWith("cellular_"), search.explorationOffset ?: 0)
                        val batch = other.take(STANDBY_BATCH)
                        if (batch.isNotEmpty()) {
                            standbyAttempted += batch.map { it.id }
                            scan = async {
                                probeBatch(api, checker, batch, STANDBY_BATCH, STANDARD_PROBE_MS, STANDARD_TELEGRAM_MS)
                            }
                        } else {
                            standbyAttempted.clear()
                        }
                        nextScanAt = now + if (verified.size < 3) INITIAL_SCAN_MS else STANDBY_SCAN_INTERVAL_MS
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
                                // When all web tests fail, verify the tunnel immediately and
                                // refresh the badges once. Keep the route until failure is confirmed.
                                if (services.okCount <= 1 && !retriedServices) {
                                    retriedServices = true
                                    lastProbeAt = 0L
                                    suspected = true
                                    report = async {
                                        delay(5_000L)
                                        checker.check(checker.probeTelegram(candidate, STANDARD_TELEGRAM_MS))
                                    }
                                }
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
                    selected != null -> 1_800L
                    VpnState.status.value.let { it is VpnStatus.Connecting && it.progress.stage == ConnectionStage.WAITING_FOR_SERVERS } -> 2_000L
                    catalogAt == 0L -> 3_000L
                    else -> 150L
                }
                choice = withTimeoutOrNull(pause) { VpnState.choices.receive() }
            }
            scan?.cancel()
            countryProbe?.cancel()
            report?.cancel()
        }

    private class ServerSearch(val network: String) {
        val checked = mutableSetOf<String>()
        val considered = mutableSetOf<String>()
        val planned = linkedSetOf<String>()
        val fresh = linkedSetOf<String>()
        var explorationOffset: Int? = null
        var expanded = false
        var loggedExpansion = false
        var fallback: ProbeResult? = null
        var nextBatchAt = 0L
        var diagnosed = false
    }

    private data class HotStandby(
        val candidate: CoreApi.Candidate,
        val checkedAt: Long,
        val telegram: ServiceHealthChecker.Result?,
    )
    private data class ProbeResult(
        val candidate: CoreApi.Candidate,
        val delayMs: Int?,
        val telegram: ServiceHealthChecker.Result? = null,
    )

    private suspend fun probeBatch(
        api: CoreApi,
        checker: ServiceHealthChecker,
        candidates: List<CoreApi.Candidate>,
        parallelism: Int,
        timeoutMs: Int,
        telegramTimeoutMs: Int,
        retryProbe: Boolean = false,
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
                val first = index % 3
                val delayMs = api.probeCandidate(candidate, first, timeoutMs)
                    ?: if (retryProbe) api.probeCandidate(candidate, first + 1, STANDARD_PROBE_MS) else null
                ensureActive()
                val telegram = delayMs?.let { checker.probeTelegram(candidate, telegramTimeoutMs) }
                finished.send(ProbeResult(candidate, delayMs, telegram))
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
        cellular: Boolean,
        offset: Int,
    ): List<CoreApi.Candidate> {
        val valid = catalog.filterNot { it.id in attempted || reputation.isCoolingDown(it.id) }
        val preferred = (verified.values
            .filter { SystemClock.elapsedRealtime() - it.checkedAt < VERIFIED_FRESH_MS }
            .filter { it.telegram?.ok == true }
            .sortedBy { it.candidate.delayMs }.take(2).map { it.candidate.id } + reputation.recent()).distinct()
        return SearchOrder.rank(valid, preferred, cellular, offset)
    }

    private fun planExploration(
        search: ServerSearch,
        eligible: List<CoreApi.Candidate>,
        offset: Int,
    ) {
        val budget = if (search.expanded) MAX_SEARCH_CANDIDATES else INITIAL_SEARCH_CANDIDATES
        val head = if (search.expanded) INITIAL_SEARCH_CANDIDATES + SEARCH_WINDOW else 2 * SEARCH_WINDOW
        SearchOrder.extend(search.planned, search.fresh, eligible, budget, head, offset)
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
                if (!sessionActive) return@withLock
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
                    if (repo.discardIfUnchanged(update)) continue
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
                    if (source.id in activeProviders) catalogRevision++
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
        private const val NETWORK_SETTLE_MS = 1_000L
        private const val DIAGNOSTIC_SAMPLE_SIZE = 4
        private const val BACKGROUND_SEARCH_INTERVAL_MS = 4_000L
        private const val FAST_PROBE_MS = 1_800
        private const val STANDARD_PROBE_MS = 3_000
        private const val FAST_TELEGRAM_MS = 1_600
        private const val STANDARD_TELEGRAM_MS = 2_500
        private const val FALLBACK_FRESH_MS = 15_000L
        private const val SEARCH_WINDOW = 12
        private const val INITIAL_SEARCH_CANDIDATES = 72
        private const val MAX_SEARCH_CANDIDATES = 144
        private const val MAX_FRESH_CANDIDATES = 24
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

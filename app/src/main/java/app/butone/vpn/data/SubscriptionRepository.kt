package app.butone.vpn.data

import android.content.Context
import android.util.Log
import app.butone.vpn.BuildConfig
import core.Core
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * Keeps one cached YAML file per [Source] under `filesDir/mihomo/providers`.
 *
 * Connecting uses the freshest compatible local snapshot. Lists are refreshed
 * in the background, using Mihomo's local proxy once a server is connected.
 */
class SubscriptionRepository(private val context: Context) {

    data class PendingUpdate(val source: Source, val candidate: File)
    data class InstalledUpdate(val source: Source, val backup: File?)

    val homeDir = File(context.filesDir, "mihomo")
    private val providerDir = File(homeDir, "providers")
    private val ruleDir = File(homeDir, "rules")
    private val catalogFile = File(homeDir, "source-catalog.json")
    private val bundleTimestamp by lazy {
        runCatching {
            context.assets.open("subs/snapshot-epoch.txt").bufferedReader().use {
                Math.multiplyExact(it.readText().trim().toLong(), 1_000L)
            }
        }.getOrDefault(0L)
    }
    // Cache only the digest of data that passed this version of the native filter.
    private val validated = context.getSharedPreferences("validated_provider_v1", Context.MODE_PRIVATE)

    private fun digest(bytes: ByteArray): String =
        BuildConfig.VERSION_CODE.toString() + ":" +
            android.util.Base64.encodeToString(MessageDigest.getInstance("SHA-256").digest(bytes), android.util.Base64.NO_WRAP)

    private var sources = SourceCatalog.load(catalogFile)

    fun providerFile(source: Source) = File(providerDir, "${source.id}.yaml")
    private fun stampFile(source: Source) = File(providerDir, "${source.id}.updated")

    /** Prepares provider and rule files without touching the network. Returns usable sources. */
    fun prepareOffline(): List<Source> {
        providerDir.mkdirs()
        ruleDir.mkdirs()
        for (name in RULE_FILES) copyAsset("rules/$name", File(ruleDir, name), overwrite = true)

        return sources.filter { prepareCache(it, providerFile(it)) }
    }

    fun staleSources(maxAgeMs: Long = MAX_AGE_MS): List<Source> {
        val now = System.currentTimeMillis()
        return sources.filter { source ->
            val stamp = stampFile(source)
            !stamp.exists() || now - stamp.lastModified() > maxAgeMs
        }
    }

    /** Downloads and authenticates the source list; the built-in list remains the fallback. */
    fun refreshCatalog(proxyPort: Int? = null): Boolean {
        val refreshed = SourceCatalog.refresh(catalogFile, proxyPort) ?: return false
        sources = refreshed
        return true
    }

    /**
     * Downloads [source] trying each mirror, optionally through a local HTTP proxy.
     * Downloads to a candidate file. The active file is replaced separately so
     * the caller can ask Mihomo to parse it and roll back on failure.
     */
    fun download(source: Source, proxyPort: Int? = null): PendingUpdate? {
        val proxy = proxyPort?.let { Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", it)) }
            ?: Proxy.NO_PROXY
        for (url in source.urls) {
            try {
                val conn = URL(url).openConnection(proxy) as HttpURLConnection
                conn.connectTimeout = 8_000
                conn.readTimeout = 20_000
                conn.setRequestProperty("User-Agent", "clash.meta")
                val body = try {
                    if (conn.responseCode != 200) continue
                    conn.inputStream.use(::readProvider)
                } finally {
                    conn.disconnect()
                }
                val prepared = prepareProvider(source, body) ?: continue

                val candidate = File(providerDir, "${source.id}.download")
                candidate.writeBytes(prepared)
                return PendingUpdate(source, candidate)
            } catch (e: Exception) {
                Log.w(TAG, "download ${source.id} from $url failed: $e")
            }
        }
        return null
    }

    /** Replaces the active file while keeping a rollback copy. */
    fun install(update: PendingUpdate): InstalledUpdate {
        val target = providerFile(update.source)
        val backup = File(providerDir, "${update.source.id}.bak")
        backup.delete()
        val saved = if (target.exists()) {
            Files.copy(target.toPath(), backup.toPath(), StandardCopyOption.REPLACE_EXISTING)
            backup
        } else {
            null
        }
        moveReplacing(update.candidate, target)
        return InstalledUpdate(update.source, saved)
    }

    /** A successful fetch of identical content does not need a provider reload. */
    fun discardIfUnchanged(update: PendingUpdate): Boolean {
        val active = providerFile(update.source)
        if (!active.isFile || active.length() != update.candidate.length() ||
            !active.readBytes().contentEquals(update.candidate.readBytes())
        ) return false
        markFresh(update.source)
        discard(update)
        return true
    }

    fun commit(update: InstalledUpdate) {
        val fingerprint = digest(providerFile(update.source).readBytes())
        markFresh(update.source)
        validated.edit().putString(update.source.id, fingerprint).apply()
        update.backup?.delete()
    }

    private fun markFresh(source: Source) = stampFile(source).writeText(System.currentTimeMillis().toString())

    fun rollback(update: InstalledUpdate) {
        val target = providerFile(update.source)
        if (update.backup?.exists() == true) {
            moveReplacing(update.backup, target)
        } else {
            target.delete()
        }
    }

    fun discard(update: PendingUpdate) {
        update.candidate.delete()
    }

    private fun moveReplacing(from: File, to: File) {
        try {
            Files.move(
                from.toPath(), to.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun prepareProvider(source: Source, body: ByteArray): ByteArray? {
        if (body.isEmpty() || body.size > MAX_DOWNLOAD_BYTES) return null
        val reserve = source.id == "fox_reserve"
        val limit = when {
            BuildConfig.IS_TV && reserve -> 64L
            source.id == "free_nodes" -> 1_200L
            !BuildConfig.IS_TV && source.id == "global_reserve" -> 3_000L
            else -> 2_000L
        }
        return runCatching {
            val text = String(body, Charsets.UTF_8)
            val filtered = if (BuildConfig.IS_TV) Core.filterProvider(text, limit, reserve)
                else Core.filterPhoneProvider(text, limit, source.id == "free_nodes")
            filtered.toByteArray(Charsets.UTF_8)
        }.getOrNull()
    }

    /** Revalidates the cache and prefers a newer compatible bundled snapshot. */
    private fun prepareCache(source: Source, file: File): Boolean = runCatching {
        val stamp = stampFile(source)
        val cachedAt = stamp.lastModified().takeIf { it > 0L } ?: file.lastModified()
        val cached = file.takeIf { it.isFile && it.length() in 1L..MAX_DOWNLOAD_BYTES.toLong() }
            ?.readBytes()
        if (cached != null && bundleTimestamp <= cachedAt && validated.getString(source.id, null) == digest(cached)) {
            return@runCatching true
        }
        val approvedCache by lazy { cached?.let { prepareProvider(source, it) } }
        if (bundleTimestamp > cachedAt || approvedCache == null) {
            // Only immutable assets in the signed APK are prevalidated. Never
            // bypass the filter for network downloads or unrecognized caches.
            val bundled = if (BuildConfig.IS_TV) null else runCatching {
                context.assets.open("validated-subs/${source.id}.yaml").use(::readProvider)
                    .takeIf { it.isNotEmpty() }
            }.getOrNull()
            val approvedAsset = bundled ?: runCatching {
                val asset = context.assets.open("subs/${source.id}.yaml").use(::readProvider)
                prepareProvider(source, asset)
            }.getOrNull()
            if (approvedAsset != null) {
                writeProviderAtomically(file, approvedAsset)
                validated.edit().putString(source.id, digest(approvedAsset)).apply()
                stamp.delete() // Keep missing network refreshes eligible.
                if (bundleTimestamp > 0L) file.setLastModified(bundleTimestamp)
                return@runCatching true
            }
        }
        val checked = approvedCache ?: return@runCatching false
        if (!checked.contentEquals(cached)) {
            writeProviderAtomically(file, checked)
            if (cachedAt > 0L) file.setLastModified(cachedAt)
        }
        validated.edit().putString(source.id, digest(checked)).apply()
        true
    }.onFailure { Log.w(TAG, "Could not prepare provider ${source.id}", it) }
        .getOrDefault(false)

    private fun readProvider(input: InputStream): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return output.toByteArray()
            if (output.size() + count > MAX_DOWNLOAD_BYTES) {
                throw IOException("provider exceeds $MAX_DOWNLOAD_BYTES bytes")
            }
            output.write(buffer, 0, count)
        }
    }

    private fun writeProviderAtomically(file: File, data: ByteArray) {
        val candidate = File(providerDir, "${file.name}.prepared")
        try {
            candidate.writeBytes(data)
            moveReplacing(candidate, file)
        } finally {
            candidate.delete()
        }
    }

    private fun copyAsset(assetPath: String, target: File, overwrite: Boolean) {
        if (target.exists() && !overwrite) return
        try {
            context.assets.open(assetPath).use { input ->
                target.outputStream().use { input.copyTo(it) }
            }
        } catch (e: Exception) {
            Log.w(TAG, "asset $assetPath missing: $e")
        }
    }

    companion object {
        private const val TAG = "Subscriptions"
        private const val MAX_DOWNLOAD_BYTES = 2 * 1024 * 1024
        const val MAX_AGE_MS = 3 * 60 * 60 * 1000L
        val RULE_FILES = listOf("category-ru.mrs", "geoip-ru.mrs")
    }
}

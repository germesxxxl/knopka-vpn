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

/**
 * Keeps one cached YAML file per [Source] under `filesDir/mihomo/providers`.
 *
 * Connecting never waits for the network: on first run the snapshot bundled in
 * the APK (assets/subs) is used, afterwards the last downloaded copy. Fresh lists
 * are fetched in the background once connected — through Mihomo's local proxy,
 * so the download works even where GitHub and its mirrors are blocked.
 */
class SubscriptionRepository(private val context: Context) {

    data class PendingUpdate(val source: Source, val candidate: File)
    data class InstalledUpdate(val source: Source, val backup: File?)

    val homeDir = File(context.filesDir, "mihomo")
    private val providerDir = File(homeDir, "providers")
    private val ruleDir = File(homeDir, "rules")
    private val catalogFile = File(homeDir, "source-catalog.json")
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

    fun commit(update: InstalledUpdate) {
        update.backup?.delete()
        val stamp = stampFile(update.source)
        stamp.writeText(System.currentTimeMillis().toString())
    }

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
        return runCatching {
            Core.filterProvider(
                String(body, Charsets.UTF_8), if (reserve) 64L else 2_000L,
                reserve || !BuildConfig.IS_TV,
            ).toByteArray(Charsets.UTF_8)
        }.getOrNull()
    }

    /** Revalidates an older cache before letting the phone core open it. */
    private fun prepareCache(source: Source, file: File): Boolean = runCatching {
        val cached = file.takeIf { it.isFile && it.length() in 1L..MAX_DOWNLOAD_BYTES.toLong() }
            ?.readBytes()
        if (cached != null) {
            val approvedCache = prepareProvider(source, cached)
            if (approvedCache != null) {
                if (!approvedCache.contentEquals(cached)) writeProviderAtomically(file, approvedCache)
                return@runCatching true
            }
        }
        val asset = context.assets.open("subs/${source.id}.yaml").use(::readProvider)
        val approvedAsset = prepareProvider(source, asset) ?: return@runCatching false
        writeProviderAtomically(file, approvedAsset)
        // The bundled snapshot has no network freshness timestamp.
        stampFile(source).delete()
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

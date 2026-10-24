package eu.kanade.tachiyomi.extension.manga.api

import android.content.Context
import eu.kanade.tachiyomi.extension.ExtensionUpdateNotifier
import eu.kanade.tachiyomi.extension.manga.MangaExtensionManager
import eu.kanade.tachiyomi.extension.manga.model.MangaExtension
import eu.kanade.tachiyomi.extension.manga.model.MangaLoadResult
import eu.kanade.tachiyomi.extension.manga.util.MangaExtensionLoader
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.awaitSuccess
import eu.kanade.tachiyomi.network.parseAs
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.serialization.Serializable
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import logcat.LogPriority
import mihon.domain.extensionrepo.manga.interactor.GetMangaExtensionRepo
import mihon.domain.extensionrepo.manga.interactor.UpdateMangaExtensionRepo
import mihon.domain.extensionrepo.model.ExtensionRepo
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.util.lang.withIOContext
import tachiyomi.core.common.util.system.logcat
import uy.kohesive.injekt.injectLazy
import java.time.Instant
import java.util.zip.GZIPInputStream
import kotlin.time.Duration.Companion.days

internal class MangaExtensionApi {

    private val networkService: NetworkHelper by injectLazy()
    private val preferenceStore: PreferenceStore by injectLazy()
    private val getExtensionRepo: GetMangaExtensionRepo by injectLazy()
    private val updateExtensionRepo: UpdateMangaExtensionRepo by injectLazy()
    private val extensionManager: MangaExtensionManager by injectLazy()
    private val json: Json by injectLazy()
    private val protoBuf: ProtoBuf by injectLazy()

    private val lastExtCheck: Preference<Long> by lazy {
        preferenceStore.getLong("last_ext_check", 0)
    }

    suspend fun findExtensions(): List<MangaExtension.Available> {
        return withIOContext {
            getExtensionRepo.getAll()
                .map { async { getExtensions(it) } }
                .awaitAll()
                .flatten()
        }
    }

    private suspend fun getExtensions(extRepo: ExtensionRepo): List<MangaExtension.Available> {
        val repoBaseUrl = extRepo.baseUrl
        return try {
            // Repos that moved to the tachiyomix index (e.g. Keiyoushi) only serve a stub through
            // index.min.json, so prefer the index advertised by repo.json when there is one.
            val indexV2Url = fetchIndexV2Url(repoBaseUrl)
            if (indexV2Url != null) {
                getTachiyomixExtensions(indexV2Url, repoBaseUrl)
            } else {
                getLegacyExtensions(repoBaseUrl)
            }
        } catch (e: Throwable) {
            logcat(LogPriority.ERROR, e) { "Failed to get extensions from $repoBaseUrl" }
            emptyList()
        }
    }

    private suspend fun getLegacyExtensions(repoBaseUrl: String): List<MangaExtension.Available> {
        val response = networkService.client
            .newCall(GET("$repoBaseUrl/index.min.json"))
            .awaitSuccess()

        return with(json) {
            response
                .parseAs<List<ExtensionJsonObject>>()
                .toExtensions(repoBaseUrl)
        }
    }

    /**
     * @return the absolute url of the tachiyomix index (`index_v2`) advertised by the repo, or null
     * when the repo is a plain legacy one or its repo.json can't be read.
     */
    private suspend fun fetchIndexV2Url(repoBaseUrl: String): String? {
        return try {
            val response = networkService.client
                .newCall(GET("$repoBaseUrl/repo.json"))
                .awaitSuccess()
            with(json) { response.parseAs<LegacyRepoPointer>() }
                .indexV2
                ?.takeIf { it.startsWith("https://") }
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Couldn't read repo.json of $repoBaseUrl" }
            null
        }
    }

    private suspend fun getTachiyomixExtensions(
        indexUrl: String,
        repoBaseUrl: String,
    ): List<MangaExtension.Available> {
        val store = fetchAndDecode(indexUrl, NetworkExtensionStore.serializer())
        val extensionList = store.extensionList
            ?: store.extensionListUrl?.let { fetchAndDecode(it, NetworkExtensionStore.ExtensionList.serializer()) }
            ?: return emptyList()

        return extensionList.extensions
            .mapNotNull { it.toAvailableExtension(repoBaseUrl) }
            .filter { it.libVersion >= MangaExtensionLoader.LIB_VERSION_MIN && it.libVersion <= MangaExtensionLoader.LIB_VERSION_MAX }
    }

    /**
     * Downloads [url] and decodes it as protobuf, or JSON when it starts with `{`.
     * The body may be gzip-compressed (Keiyoushi's index.pb is).
     */
    private suspend fun <T> fetchAndDecode(url: String, deserializer: DeserializationStrategy<T>): T {
        val bytes = networkService.client.newCall(GET(url)).awaitSuccess().use { it.body.bytes() }
            .decompressIfGzipped()

        return if (bytes.firstOrNull() == '{'.code.toByte()) {
            // JSON flavour of the index encodes 64-bit numbers as strings, hence lenient.
            Json(json) { isLenient = true }.decodeFromString(deserializer, bytes.decodeToString())
        } else {
            protoBuf.decodeFromByteArray(deserializer, bytes)
        }
    }

    private fun ByteArray.decompressIfGzipped(): ByteArray {
        val isGzip = size >= 2 && this[0] == 0x1F.toByte() && this[1] == 0x8B.toByte()
        return if (isGzip) GZIPInputStream(inputStream()).use { it.readBytes() } else this
    }

    private fun NetworkExtensionStore.Extension.toAvailableExtension(repoBaseUrl: String): MangaExtension.Available? {
        val libVersion = extensionLib.toDoubleOrNull() ?: return null
        val languages = sources.map { it.language }.toSet()
        return MangaExtension.Available(
            name = name.substringAfter("Tachiyomi: "),
            pkgName = packageName,
            versionName = versionName,
            versionCode = versionCode,
            libVersion = libVersion,
            lang = languages.singleOrNull() ?: "all",
            // Mixed extensions are flagged nsfw=1 in their manifest, which is what the loader checks.
            isNsfw = contentWarning == NetworkExtensionStore.ContentWarning.MIXED ||
                contentWarning == NetworkExtensionStore.ContentWarning.NSFW,
            sources = sources.map {
                MangaExtension.Available.MangaSource(
                    id = it.id,
                    lang = it.language,
                    name = it.name,
                    baseUrl = it.homeUrl,
                )
            },
            apkName = resources.apkUrl.substringAfterLast('/'),
            iconUrl = resources.iconUrl,
            repoUrl = repoBaseUrl,
            apkUrl = resources.apkUrl,
        )
    }

    suspend fun checkForUpdates(
        context: Context,
        fromAvailableExtensionList: Boolean = false,
    ): List<MangaExtension.Installed>? {
        // Limit checks to once a day at most
        if (fromAvailableExtensionList &&
            Instant.now().toEpochMilli() < lastExtCheck.get() + 1.days.inWholeMilliseconds
        ) {
            return null
        }

        // Update extension repo details
        updateExtensionRepo.awaitAll()

        val extensions = if (fromAvailableExtensionList) {
            extensionManager.availableExtensionsFlow.value
        } else {
            findExtensions().also { lastExtCheck.set(Instant.now().toEpochMilli()) }
        }

        val installedExtensions = MangaExtensionLoader.loadMangaExtensions(context)
            .filterIsInstance<MangaLoadResult.Success>()
            .map { it.extension }

        val extensionsWithUpdate = mutableListOf<MangaExtension.Installed>()
        for (installedExt in installedExtensions) {
            val pkgName = installedExt.pkgName
            val availableExt = extensions.find { it.pkgName == pkgName } ?: continue
            val hasUpdatedVer = availableExt.versionCode > installedExt.versionCode
            val hasUpdatedLib = availableExt.libVersion > installedExt.libVersion
            val hasUpdate = hasUpdatedVer || hasUpdatedLib
            if (hasUpdate) {
                extensionsWithUpdate.add(installedExt)
            }
        }

        if (extensionsWithUpdate.isNotEmpty()) {
            ExtensionUpdateNotifier(context).promptUpdates(extensionsWithUpdate.map { it.name })
        }

        return extensionsWithUpdate
    }

    private fun List<ExtensionJsonObject>.toExtensions(repoUrl: String): List<MangaExtension.Available> {
        return this
            .filter {
                val libVersion = it.extractLibVersion()
                libVersion >= MangaExtensionLoader.LIB_VERSION_MIN && libVersion <= MangaExtensionLoader.LIB_VERSION_MAX
            }
            .map {
                MangaExtension.Available(
                    name = it.name.substringAfter("Tachiyomi: "),
                    pkgName = it.pkg,
                    versionName = it.version,
                    versionCode = it.code,
                    libVersion = it.extractLibVersion(),
                    lang = it.lang,
                    isNsfw = it.nsfw == 1,
                    sources = it.sources?.map(extensionSourceMapper).orEmpty(),
                    apkName = it.apk,
                    iconUrl = "$repoUrl/icon/${it.pkg}.png",
                    repoUrl = repoUrl,
                )
            }
    }

    fun getApkUrl(extension: MangaExtension.Available): String {
        return extension.apkUrl ?: "${extension.repoUrl}/apk/${extension.apkName}"
    }

    private fun ExtensionJsonObject.extractLibVersion(): Double {
        return version.substringBeforeLast('.').toDouble()
    }
}

@Serializable
private data class ExtensionJsonObject(
    val name: String,
    val pkg: String,
    val apk: String,
    val lang: String,
    val code: Long,
    val version: String,
    val nsfw: Int,
    val sources: List<ExtensionSourceJsonObject>?,
)

@Serializable
private data class ExtensionSourceJsonObject(
    val id: Long,
    val lang: String,
    val name: String,
    val baseUrl: String,
)

private val extensionSourceMapper: (ExtensionSourceJsonObject) -> MangaExtension.Available.MangaSource = {
    MangaExtension.Available.MangaSource(
        id = it.id,
        lang = it.lang,
        name = it.name,
        baseUrl = it.baseUrl,
    )
}

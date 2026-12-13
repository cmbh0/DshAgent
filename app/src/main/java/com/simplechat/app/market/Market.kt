package com.simplechat.app.market

import android.content.Context
import com.simplechat.app.BuildConfig
import com.simplechat.app.R
import com.simplechat.app.agent.Workspace
import com.simplechat.app.data.AppText
import com.simplechat.app.data.AppTextException
import com.simplechat.app.skill.BuiltinSkills
import com.simplechat.app.skill.SkillPackage
import com.simplechat.app.skill.readLimited
import com.simplechat.app.skill.sha256
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request

private val ID_PATTERN = Regex("^[a-z0-9][a-z0-9_-]{0,63}$")
private val HASH_PATTERN = Regex("[a-fA-F0-9]{64}")

internal fun validMarketUrl(url: String): Boolean = url.toHttpUrlOrNull()?.let {
    it.isHttps && it.username.isEmpty() && it.password.isEmpty() && it.fragment == null
} == true

/** 索引 schema 1。老索引可省略 sha256 和 minVersionCode。 */
@Serializable
data class MarketPlugin(
    val id: String,
    val name: String = "",
    val description: String = "",
    val version: String = "",
    val author: String = "",
    val kind: String = "skill",
    val url: String = "",
    val homepage: String = "",
    val tags: List<String> = emptyList(),
    val sha256: String = "",
    val minVersionCode: Int = 0,
) {
    val installable get() = blocker() == null
    val displayName get() = name.ifBlank { id }

    /** 列表和实际下载使用同一套规则。MCP 不从索引导入任何命令、地址或凭据。 */
    internal fun blocker(versionCode: Int = BuildConfig.VERSION_CODE): AppText? = when {
        kind == "mcp" -> AppText.of(R.string.plugin_mcp_setup)
        kind != "skill" -> AppText.of(R.string.plugin_unsupported_kind, kind)
        !ID_PATTERN.matches(id) -> AppText.of(R.string.plugin_bad_id)
        BuiltinSkills.reserved(id) -> AppText.of(R.string.plugin_builtin, id)
        minVersionCode > versionCode -> AppText.of(R.string.plugin_update_app, minVersionCode)
        !validMarketUrl(url) -> AppText.of(R.string.plugin_invalid_url)
        sha256.isNotEmpty() && !HASH_PATTERN.matches(sha256) -> AppText.of(R.string.plugin_invalid_hash)
        else -> null
    }

    internal fun matches(query: String): Boolean = query.trim().let { term ->
        term.isEmpty() || (listOf(id, name, description, author) + tags).any { it.contains(term, ignoreCase = true) }
    }
}

@Serializable
data class MarketIndex(
    val schema: Int = 1,
    val name: String = "",
    val plugins: List<MarketPlugin> = emptyList(),
)

/**
 * 静态索引 + HTTPS 压缩包。缓存按源隔离；索引只负责发现，绝不直接写入技能目录。
 */
object Market {
    const val DefaultSource = "https://cdn.jsdelivr.net/gh/cmbh0/dsha-market@main/index.json"
    private const val PrefsName = "market"
    private const val KeySource = "index_url"
    private const val MaxIndexBytes = 512 * 1024
    private val json = Json { ignoreUnknownKeys = true }

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .followSslRedirects(false)
            .build()
    }

    private var prefs: android.content.SharedPreferences? = null

    fun init(context: Context) {
        prefs = context.applicationContext.getSharedPreferences(PrefsName, Context.MODE_PRIVATE)
    }

    fun source(): String = prefs?.getString(KeySource, null)?.takeIf { it.isNotBlank() } ?: DefaultSource

    fun setSource(url: String?): Boolean {
        val clean = url?.trim().orEmpty()
        if (clean.isNotEmpty() && !validMarketUrl(clean)) return false
        prefs?.edit()?.apply {
            if (clean.isEmpty() || clean == DefaultSource) remove(KeySource) else putString(KeySource, clean)
        }?.apply()
        return true
    }

    internal fun cacheFile(root: File, source: String): File =
        File(root, "market/${sha256(source.toByteArray())}.json")

    suspend fun fetch(url: String = source()): Result<Fetched> = withContext(Dispatchers.IO) {
        runCatching {
            val cache = cacheFile(Workspace.appDir(), url)
            val bytes = runCatching { download(url, MaxIndexBytes, R.string.plugin_index_limit).bytes }
                .getOrElse { error ->
                    val cached = runCatching {
                        cache.inputStream().use { parse(it.readLimited(MaxIndexBytes).decodeToString()) }
                    }.getOrNull().orEmpty()
                    if (cached.isEmpty()) throw error
                    return@runCatching Fetched(cached, fromCache = true)
                }
            val plugins = parseIndex(bytes.decodeToString())
            runCatching {
                cache.parentFile?.mkdirs()
                cache.writeBytes(bytes)
            }
            Fetched(plugins, fromCache = false)
        }
    }

    data class Fetched(val plugins: List<MarketPlugin>, val fromCache: Boolean)

    internal fun parse(raw: String): List<MarketPlugin> = runCatching { parseIndex(raw) }.getOrDefault(emptyList())

    /** 单个条目损坏不影响其它插件，未知 schema 则整份拒绝。 */
    internal fun parseIndex(raw: String): List<MarketPlugin> {
        val root = runCatching { json.parseToJsonElement(raw.removePrefix("\uFEFF")) as? JsonObject }.getOrNull()
            ?: throw AppTextException(R.string.plugin_bad_index)
        if ("schema" in root && runCatching { root["schema"]?.jsonPrimitive?.intOrNull }.getOrNull() != 1) {
            throw AppTextException(R.string.plugin_index_schema)
        }
        val entries = root["plugins"] as? JsonArray ?: throw AppTextException(R.string.plugin_bad_index)
        return entries.mapNotNull { entry ->
            runCatching { json.decodeFromJsonElement<MarketPlugin>(entry) }.getOrNull()
        }.filter { it.id.matches(ID_PATTERN) && it.name.isNotBlank() }
            .distinctBy { it.id }
            .ifEmpty { throw AppTextException(R.string.plugin_empty_index) }
    }

    private data class Download(val bytes: ByteArray, val host: String)

    private fun download(url: String, limit: Int, sizeError: Int): Download {
        if (!validMarketUrl(url)) throw AppTextException(R.string.plugin_invalid_url)
        val request = Request.Builder().url(url).header("User-Agent", "DSHA-Market/1").build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw AppTextException(R.string.plugin_http_error, response.code)
            if (response.body.contentLength() > limit) throw AppTextException(sizeError)
            val bytes = response.body.byteStream().use { it.readLimited(limit, sizeError) }
            return Download(bytes, response.request.url.host)
        }
    }

    internal suspend fun preview(plugin: MarketPlugin): Result<SkillPackage> = withContext(Dispatchers.IO) {
        runCatching {
            plugin.blocker()?.let { throw AppTextException(it) }
            val result = download(plugin.url, SkillPackage.MaxBytes, R.string.plugin_size_limit)
            SkillPackage.inspect(result.bytes, Workspace.appDir(), plugin.id, plugin.sha256, result.host)
        }
    }
}

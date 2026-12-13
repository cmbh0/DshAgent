package com.simplechat.app.data

import com.simplechat.app.net.ProviderHeaders
import com.simplechat.app.net.ProviderKind
import com.simplechat.app.net.normalizeBaseUrl
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/**
 * 与实际请求一样用 OkHttp 规整大小写、默认端口和 IPv6；路径、查询串和账号不是来源的一部分。
 * 不能把整条 URL 存起来：除了 /v1 等路径变化不应导致失效，URL 本身也可能带凭据。
 */
internal fun providerOrigin(providerId: String, baseUrl: String): String? {
    val raw = baseUrl.trim().ifBlank {
        ProviderKind.entries.firstOrNull { it.name == providerId }?.defaultBaseUrl.orEmpty()
    }
    if (raw.substringAfter("://").substringBefore('/').isBlank()) return null
    val url = normalizeBaseUrl(raw).toHttpUrlOrNull() ?: return null
    return url.newBuilder().username("").password("").encodedPath("/").query(null).fragment(null)
        .build().toString()
}

/**
 * 一套配置一份密文（连名称和允许发送的来源一起加密）。普通改名、换模型等操作只拷贝原密文，
 * 即使 Keystore 暂时不可读也不丢数据。只有用户明确保存时才重新加密。
 */
class ProfileHeaders private constructor(
    internal val cipher: String,
    internal val origin: String?,
    internal val values: Map<String, String>,
) {
    @Serializable
    private class Envelope(val origin: String, val fields: Map<String, String>)

    val unreadable: Boolean get() = cipher.isNotEmpty() && values.isEmpty()

    override fun toString() = "ProfileHeaders(count=${values.size})"
    override fun equals(other: Any?) = other is ProfileHeaders &&
        cipher == other.cipher && origin == other.origin && values == other.values
    override fun hashCode() = cipher.hashCode()

    companion object {
        val Empty = ProfileHeaders("", null, emptyMap())

        internal fun seal(
            values: Map<String, String>,
            origin: String?,
            encrypt: (String) -> String? = SecretBox::encrypt,
        ): ProfileHeaders? {
            if (values.isEmpty()) return Empty
            if (origin == null || ProviderHeaders.validate(values.toList()) != null) return null
            val clean = values.mapValues { it.value.trim(' ') }
            val cipher = encrypt(Json.encodeToString(Envelope(origin, clean)))?.takeIf { it.isNotBlank() } ?: return null
            return ProfileHeaders(cipher, origin, clean)
        }

        internal fun restore(
            cipher: String,
            decrypt: (String) -> String = SecretBox::decrypt,
        ): ProfileHeaders {
            if (cipher.isBlank()) return Empty
            val plain = runCatching { decrypt(cipher) }.getOrNull().orEmpty()
            val envelope = runCatching { Json.decodeFromString<Envelope>(plain) }.getOrNull()
            // 未绑定来源的旧格式仍可在编辑器里恢复，但必须手动保存一次才会使用。
            val fields = envelope?.fields
                ?: runCatching { Json.decodeFromString<Map<String, String>>(plain) }.getOrNull()
            val values = fields?.takeIf { ProviderHeaders.validate(it.toList()) == null }.orEmpty()
            return ProfileHeaders(cipher, envelope?.origin, values)
        }
    }
}

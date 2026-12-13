package com.simplechat.app.data

import com.simplechat.app.net.ProviderHeaders
import kotlinx.serialization.json.Json

/**
 * 一套配置一份密文（连名称一起加密）。普通改名、换模型等操作只拷贝原密文，
 * 即使 Keystore 暂时不可读也不丢数据。只有用户明确保存时才重新加密。
 */
class ProfileHeaders private constructor(
    internal val cipher: String,
    val values: Map<String, String>,
) {
    val unreadable: Boolean get() = cipher.isNotEmpty() && values.isEmpty()

    override fun toString() = "ProfileHeaders(count=${values.size})"
    override fun equals(other: Any?) = other is ProfileHeaders && cipher == other.cipher && values == other.values
    override fun hashCode() = cipher.hashCode()

    companion object {
        val Empty = ProfileHeaders("", emptyMap())

        internal fun seal(
            values: Map<String, String>,
            encrypt: (String) -> String? = SecretBox::encrypt,
        ): ProfileHeaders? {
            if (values.isEmpty()) return Empty
            if (ProviderHeaders.validate(values.toList()) != null) return null
            val clean = values.mapValues { it.value.trim(' ') }
            val cipher = encrypt(Json.encodeToString(clean))?.takeIf { it.isNotBlank() } ?: return null
            return ProfileHeaders(cipher, clean)
        }

        internal fun restore(
            cipher: String,
            decrypt: (String) -> String = SecretBox::decrypt,
        ): ProfileHeaders {
            if (cipher.isBlank()) return Empty
            val values = runCatching { Json.decodeFromString<Map<String, String>>(decrypt(cipher)) }
                .getOrNull()?.takeIf { ProviderHeaders.validate(it.toList()) == null }.orEmpty()
            return ProfileHeaders(cipher, values)
        }
    }
}

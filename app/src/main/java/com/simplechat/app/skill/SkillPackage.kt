package com.simplechat.app.skill

import com.simplechat.app.R
import com.simplechat.app.data.AppTextException
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipFile

/** 先预览，确认后只写入这一份字节。不二次下载、不根据安装目录反推本次安装了什么。 */
internal class SkillPackage private constructor(
    val skills: List<Candidate>,
    val sha256: String,
    val checked: Boolean,
    val sourceHost: String?,
) {
    class Candidate(
        val id: String,
        val manifest: SkillManifest,
        internal val files: Map<String, ByteArray>,
    ) {
        val hasScripts = files.keys.any {
            it.startsWith("scripts/", ignoreCase = true) ||
                it.substringAfterLast('.').lowercase() in setOf("sh", "py", "js", "ts", "ps1", "bat")
        }
    }

    /**
     * 只在临时目录里创建普通文件，不保留链接或可执行位。整包装好后才动原目录。
     * 操作期间由 SkillStore 串行化；替换前必须撤销本机启用状态，包括残留的旧 id。
     */
    fun install(
        root: File,
        confirmedReplacements: Set<String>,
        enabled: Set<String>,
        writeEnabled: (Set<String>) -> Unit,
    ): List<String> {
        val ids = skills.map { it.id }
        val existing = ids.filter { File(root, it).exists() }.toSet()
        if (existing != confirmedReplacements || existing.any { !File(root, it).isDirectory }) {
            throw AppTextException(R.string.plugin_review_again)
        }
        val staging = Files.createTempDirectory(root.parentFile!!.toPath(), "skill-import-").toFile()
        val old = File(staging, "old")
        val prepared = File(staging, "new")
        val placed = mutableListOf<File>()
        var disabled = false
        var keepBackup = false
        try {
            old.mkdirs()
            skills.forEach { skill ->
                val dir = File(prepared, skill.id)
                skill.files.forEach { (name, content) ->
                    val file = File(dir, name)
                    file.parentFile!!.mkdirs()
                    file.writeBytes(content)
                }
            }
            if (ids.any { it in enabled }) {
                writeEnabled(enabled - ids.toSet())
                disabled = true
            }
            for (id in ids) {
                val target = File(root, id)
                if (id in existing) Files.move(target.toPath(), File(old, id).toPath())
                Files.move(File(prepared, id).toPath(), target.toPath())
                placed += target
            }
            return ids
        } catch (e: Exception) {
            placed.forEach { if (!it.deleteRecursively()) keepBackup = true }
            old.listFiles().orEmpty().forEach { backup ->
                if (!backup.renameTo(File(root, backup.name))) keepBackup = true
            }
            if (disabled && !keepBackup) writeEnabled(enabled)
            if (e is IOException) throw AppTextException(R.string.plugin_write_failed)
            throw e
        } finally {
            if (!keepBackup) staging.deleteRecursively()
        }
    }

    companion object {
        const val MaxBytes = 8 * 1024 * 1024
        private const val MaxExpanded = 16 * 1024 * 1024
        private const val MaxFiles = 512
        private const val MaxManifest = 512 * 1024
        private val localId = Regex("[A-Za-z0-9_\\u4e00-\\u9fa5][A-Za-z0-9_.\\u4e00-\\u9fa5-]{0,63}")

        fun inspect(
            bytes: ByteArray,
            tempDir: File,
            expectedId: String? = null,
            expectedSha256: String = "",
            sourceHost: String? = null,
            allowMarkdown: Boolean = false,
        ): SkillPackage {
            if (bytes.size > MaxBytes) throw AppTextException(R.string.plugin_size_limit)
            val digest = sha256(bytes)
            if (expectedSha256.isNotEmpty() && !digest.equals(expectedSha256, ignoreCase = true)) {
                throw AppTextException(R.string.plugin_hash_mismatch)
            }
            val files = if (allowMarkdown && bytes.size <= MaxManifest &&
                !(bytes.size >= 2 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4b.toByte())
            ) {
                val text = decode(bytes).removePrefix("\uFEFF")
                if (!text.startsWith("---") || !text.lineSequence().any { it.startsWith("name:") }) {
                    throw AppTextException(R.string.plugin_missing_manifest)
                }
                mapOf("SKILL.md" to bytes)
            } else {
                unzip(bytes, tempDir)
            }
            val manifests = files.keys.filter { it.substringAfterLast('/').equals("SKILL.md", ignoreCase = true) }
            if (manifests.isEmpty()) throw AppTextException(R.string.plugin_missing_manifest)
            val ids = mutableSetOf<String>()
            val candidates = manifests.map { path ->
                val prefix = path.substringBeforeLast('/', "").let { if (it.isEmpty()) "" else "$it/" }
                if (manifests.any { it != path && it.startsWith(prefix) }) {
                    throw AppTextException(R.string.plugin_ambiguous_package)
                }
                val manifest = SkillParser.parseText(decode(files.getValue(path)))
                if (manifest.body.isBlank()) throw AppTextException(R.string.plugin_bad_manifest)
                val folder = prefix.dropLast(1).substringAfterLast('/')
                // GitHub 源码 zip 包的唯一根目录常叫 <name>-main。
                val id = when (folder) {
                    "", "${manifest.name}-main", "${manifest.name}-master" -> manifest.name
                    else -> folder
                }
                if (!localId.matches(id)) throw AppTextException(R.string.plugin_bad_id)
                if (BuiltinSkills.reserved(id)) throw AppTextException(R.string.plugin_builtin, id)
                if (!ids.add(id.lowercase())) throw AppTextException(R.string.plugin_ambiguous_package)
                val content = files.filterKeys { it.startsWith(prefix) }.mapKeys { (name, _) ->
                    if (name == path) "SKILL.md" else name.removePrefix(prefix)
                }
                Candidate(id, manifest, content)
            }
            if (expectedId != null && candidates.singleOrNull()?.id != expectedId) {
                throw AppTextException(R.string.plugin_id_mismatch, expectedId)
            }
            return SkillPackage(candidates, digest, expectedSha256.isNotEmpty(), sourceHost)
        }

        private fun decode(bytes: ByteArray): String = try {
            bytes.decodeToString(throwOnInvalidSequence = true).also {
                if ('\u0000' in it) throw AppTextException(R.string.plugin_bad_manifest)
            }
        } catch (_: java.nio.charset.CharacterCodingException) {
            throw AppTextException(R.string.plugin_bad_manifest)
        }

        private fun unzip(bytes: ByteArray, tempDir: File): Map<String, ByteArray> {
            // ZipFile 先读完整中央目录，避免把传输中断的半个包当作安装成功。
            val file = File.createTempFile("skill-", ".zip", tempDir)
            try {
                file.writeBytes(bytes)
                return ZipFile(file).use { zip ->
                    if (zip.size() > MaxFiles) throw AppTextException(R.string.plugin_size_limit)
                    var remaining = MaxExpanded
                    val files = linkedMapOf<String, ByteArray>()
                    val seen = mutableSetOf<String>()
                    for (entry in zip.entries()) {
                        val path = entry.name.replace('\\', '/').removePrefix("./")
                        val parts = path.removeSuffix("/").split('/')
                        if (parts.size > 24 || path.length > 1024 ||
                            parts.any { it.isBlank() || it == "." || it == ".." || ':' in it || it.any(Char::isISOControl) }
                        ) throw AppTextException(R.string.plugin_bad_path)
                        if (entry.isDirectory || "__MACOSX" in parts || parts.last() == ".DS_Store") continue
                        if (parts.any { it.startsWith('.') && it !in setOf(".agents", ".claude", ".codex") }) continue
                        if (!seen.add(path.lowercase())) throw AppTextException(R.string.plugin_ambiguous_package)
                        val isManifest = parts.last().equals("SKILL.md", ignoreCase = true)
                        val limit = if (isManifest) minOf(remaining, MaxManifest) else remaining
                        if (entry.size !in 0..limit.toLong()) throw AppTextException(R.string.plugin_size_limit)
                        val data = zip.getInputStream(entry).use { it.readLimited(limit) }
                        if (data.size.toLong() != entry.size || CRC32().apply { update(data) }.value != entry.crc) {
                            throw AppTextException(R.string.plugin_bad_zip)
                        }
                        remaining -= data.size
                        files[path] = data
                    }
                    files
                }
            } catch (_: IOException) {
                throw AppTextException(R.string.plugin_bad_zip)
            } finally {
                file.delete()
            }
        }
    }
}

internal fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
    .digest(bytes).joinToString("") { "%02x".format(it) }

/** Content-Length / ZIP 元数据不是内存上限，必须限制实际读取量。 */
internal fun InputStream.readLimited(limit: Int, error: Int = R.string.plugin_size_limit): ByteArray {
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val n = read(buffer)
        if (n == -1) break
        if (n > limit - output.size()) throw AppTextException(error)
        output.write(buffer, 0, n)
    }
    return output.toByteArray()
}

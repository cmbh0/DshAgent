package com.simplechat.app.skill

import com.simplechat.app.R
import com.simplechat.app.agent.Workspace
import com.simplechat.app.data.AppTextException
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray

/**
 * 技能的现场安装与启用。
 *
 * "现场"指用户不需要重装 App：把 zip 丢进来就装好，关掉开关就不生效。
 * 启用状态存在 `skills/.enabled.json`，和技能文件放一起 —— 整个目录拷走
 * 就是一份可迁移的技能集，不需要额外的备份逻辑。
 */
object SkillStore {

    private val lock = Any()
    private const val EnabledFile = ".enabled.json"

    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }

    private val _skills = MutableStateFlow<List<Skill>>(emptyList())
    val skills: StateFlow<List<Skill>> = _skills.asStateFlow()

    /**
     * 技能目录固定在 **App 私有目录**下，与用户绑定的工作区解耦。
     *
     * 早先挂在 `工作区/..`：一旦用户把工作区绑到 `/sdcard/xxx`，技能就会被写进
     * `/sdcard`，既污染存储，也会在换了工作区之后"技能全丢"。
     */
    private fun root(): File = File(Workspace.appDir(), "skills")

    fun rootDir(): File = root().apply { mkdirs() }

    private fun enabledIds(): Set<String> {
        val file = File(root(), EnabledFile)
        if (!file.isFile) return emptySet()
        return runCatching {
            val array = json.parseToJsonElement(file.readText()) as? JsonArray ?: return emptySet()
            array.mapNotNull { (it as? JsonPrimitive)?.content }.toSet()
        }.getOrDefault(emptySet())
    }

    private fun writeEnabled(ids: Set<String>) {
        val file = File(root(), EnabledFile)
        val payload = buildJsonArray { ids.sorted().forEach { add(JsonPrimitive(it)) } }
        val temp = File.createTempFile(".enabled-", ".tmp", rootDir())
        try {
            temp.writeText(json.encodeToString(JsonArray.serializer(), payload))
            Files.move(temp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }

    /** 重新扫描磁盘。安装 / 删除 / 外部改动之后调一次。 */
    suspend fun refresh() = withContext(Dispatchers.IO) { synchronized(lock) { reload() } }

    private fun reload() {
        val enabled = enabledIds()
        val list = rootDir().listFiles()
            ?.filter { it.isDirectory && !Files.isSymbolicLink(it.toPath()) }
            ?.mapNotNull { dir -> SkillParser.parse(dir.name, dir, dir.name in enabled) }
            ?.sortedBy { it.name.lowercase() }
            .orEmpty()
        _skills.value = list
    }

    private suspend fun <T> change(block: () -> T): Result<T> = withContext(Dispatchers.IO) {
        synchronized(lock) {
            runCatching {
                try {
                    block()
                } catch (_: IOException) {
                    throw AppTextException(R.string.plugin_write_failed)
                } finally {
                    reload()
                }
            }
        }
    }

    suspend fun setEnabled(id: String, enabled: Boolean): Result<Unit> = change {
        val ids = enabledIds().toMutableSet()
        if (enabled) ids += id else ids -= id
        writeEnabled(ids)
    }

    suspend fun delete(id: String): Result<Unit> = change {
        val dir = _skills.value.firstOrNull { it.id == id }?.dir ?: return@change
        writeEnabled(enabledIds() - id)
        if (!dir.deleteRecursively()) throw AppTextException(R.string.plugin_write_failed)
    }

    /** 读取和换包共用一把锁，不能沿用旧版的启用状态读到尚未批准的新版。 */
    internal suspend fun <T> withEnabled(id: String, block: (File) -> T): T? = withContext(Dispatchers.IO) {
        synchronized(lock) {
            _skills.value.firstOrNull { it.enabled && it.id == id }?.dir?.let(block)
        }
    }

    /** 本地文件和市场共用同一份校验与预览。打开文件、读流、解压均不占主线程。 */
    internal suspend fun preview(open: () -> InputStream?): Result<SkillPackage> = withContext(Dispatchers.IO) {
        runCatching {
            val bytes = try {
                open()?.use { it.readLimited(SkillPackage.MaxBytes) }
            } catch (_: IOException) {
                null
            } ?: throw AppTextException(R.string.error_read_failed_short)
            SkillPackage.inspect(bytes, Workspace.appDir(), allowMarkdown = true)
        }
    }

    internal suspend fun install(pkg: SkillPackage, confirmedReplacements: Set<String>): Result<List<String>> =
        change {
            val before = enabledIds()
            pkg.install(rootDir(), confirmedReplacements, before, ::writeEnabled)
        }

    /**
     * 把一个技能打包成**可以直接再导入**的 zip。
     *
     * 结构必须与 [SkillPackage.inspect] 认的形态一致：压缩包顶层就是 `<id>/SKILL.md`。
     * 只导出 SKILL.md 是不够的 —— 相当一部分技能带脚本 / 模板 / 参考资料，
     * 缺了它们，导出去的是一份"能看不能用"的说明书。
     *
     * 不导出 `.enabled.json`：启用状态是本机的选择，跟着技能走会在别人的
     * 机器上莫名其妙地生效或静默。
     */
    suspend fun exportZip(id: String): Result<ByteArray> = withContext(Dispatchers.IO) {
        runCatching {
            val dir = _skills.value.firstOrNull { it.id == id }?.dir ?: error("技能不存在：$id")
            val files = dir.walkTopDown()
                .onEnter { !Files.isSymbolicLink(it.toPath()) }
                .filter { it.isFile && !Files.isSymbolicLink(it.toPath()) }
                .sortedBy { it.absolutePath }.toList()
            require(files.isNotEmpty()) { "技能目录是空的" }

            val out = ByteArrayOutputStream()
            ZipOutputStream(out).use { zip ->
                files.forEach { file ->
                    val relative = file.relativeTo(dir).invariantSeparatorsPath
                    zip.putNextEntry(ZipEntry("$id/$relative"))
                    file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
            out.toByteArray()
        }
    }

    /**
     * 拼进系统提示词的那一段。
     *
     * 只放"名字 + 一句话 + 目录"，**不放正文**。正文动辄几百行，全塞进 system
     * 会让普通对话也背上这个开销；模型真要用了，会自己去读 `SKILL.md`。
     */
    fun enabledPromptBlock(): String {
        val enabled = _skills.value.filter { it.enabled }
        if (enabled.isEmpty()) return ""
        return buildString {
            appendLine("以下技能已启用。与任务相关时，先 read_skill 读它的说明再动手，不要凭印象猜用法：")
            enabled.forEach { appendLine(it.promptLine()) }
        }.trim()
    }
}

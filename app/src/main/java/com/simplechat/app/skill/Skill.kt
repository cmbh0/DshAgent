package com.simplechat.app.skill

import java.io.File

/** 安装前和安装后使用同一个解析结果。工具、环境要求只是说明，不参与授权。 */
data class SkillManifest(
    val name: String,
    val description: String,
    val version: String,
    val body: String,
    val author: String = "",
    val license: String = "",
    val compatibility: String = "",
    val allowedTools: String = "",
)

/** 一个技能就是一份 SKILL.md + 可选附件。目录才是 id，显示名不一定等于 id。 */
data class Skill(
    val id: String,
    val manifest: SkillManifest,
    val dir: File,
    val enabled: Boolean,
) {
    val name get() = manifest.name.ifBlank { id }
    val description get() = manifest.description
    val version get() = manifest.version
    val body get() = manifest.body
    val hasScripts get() = File(dir, "scripts").isDirectory

    /** 只把摘要放进提示词，正文通过 read_skill 按需读取。 */
    fun promptLine(): String = "- $name：$description（用 read_skill(id=\"$id\") 读说明）"
}

/**
 * 兼容原有 DSHA 头部和常见的 Agent Skills 子集，不执行 YAML 标签，不展开别名。
 * 只读取顶层标量及 metadata.author / version，避免把子对象同名字段当作顶层设置。
 */
object SkillParser {
    private val separators = Regex("\\s+")

    fun parse(id: String, dir: File, enabled: Boolean): Skill? {
        val file = File(dir, "SKILL.md").takeIf { it.isFile } ?: File(dir, "skill.md").takeIf { it.isFile }
            ?: return null
        val manifest = runCatching { parseText(file.readText()) }.getOrNull() ?: return null
        return Skill(id, manifest, dir, enabled)
    }

    internal fun parseText(raw: String): SkillManifest {
        val text = raw.removePrefix("\uFEFF").replace("\r\n", "\n")
        val lines = text.lines()
        val end = if (lines.first().trimEnd() == "---") {
            lines.indices.firstOrNull { it > 0 && lines[it].trimEnd() == "---" }
        } else null
        val body = if (end == null) text.trim() else lines.drop(end + 1).joinToString("\n").trim()
        val fields = mutableMapOf<String, String>()
        var i = 1
        while (end != null && i < end) {
            val line = lines[i++]
            if (line.isBlank() || line.first().isWhitespace() || line.startsWith('#') || ':' !in line) continue
            val key = line.substringBefore(':').trim()
            val value = line.substringAfter(':').trim()
            val blockStart = i
            while (i < end && (lines[i].isBlank() || lines[i].first().isWhitespace())) i++
            val block = lines.subList(blockStart, i)
            if (key == "metadata") {
                val indent = block.firstOrNull { it.isNotBlank() }?.indexOfFirst { !it.isWhitespace() }
                block.filter { it.indexOfFirst { c -> !c.isWhitespace() } == indent }.forEach { child ->
                    fields["metadata." + child.substringBefore(':').trim()] = scalar(child.substringAfter(':', ""))
                }
            } else if (key in setOf("name", "description", "version", "author", "license", "compatibility", "allowed-tools")) {
                val start = if (value in setOf(">", ">-", ">+", "|", "|-", "|+")) "" else value
                fields[key] = scalar((listOf(start) + block.map { it.trim() }).joinToString(" "))
            }
        }
        val title = body.lineSequence().firstOrNull { it.startsWith("# ") }?.drop(2)?.trim().orEmpty()
        return SkillManifest(
            name = fields["name"].orEmpty().ifBlank { title }.take(128),
            description = fields["description"].orEmpty().take(1024),
            version = (fields["version"] ?: fields["metadata.version"]).orEmpty().take(64),
            author = (fields["author"] ?: fields["metadata.author"]).orEmpty().take(128),
            license = fields["license"].orEmpty().take(256),
            compatibility = fields["compatibility"].orEmpty().take(500),
            allowedTools = fields["allowed-tools"].orEmpty().take(512),
            body = body,
        )
    }

    private fun scalar(value: String): String {
        val s = value.trim().replace(separators, " ")
        return when {
            s.length >= 2 && s.first() == '\'' && s.last() == '\'' -> s.drop(1).dropLast(1).replace("''", "'")
            s.length >= 2 && s.first() == '"' && s.last() == '"' -> s.drop(1).dropLast(1).replace("\\\"", "\"")
            else -> s
        }
    }
}

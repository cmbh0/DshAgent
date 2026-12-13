package com.simplechat.app.agent

import com.simplechat.app.skill.SkillStore
import com.simplechat.app.terminal.TerminalSessions
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.OkHttpClient

/**
 * 内置工具集。
 *
 * 刻意保持"最小可用"：模型能读写文件、看目录、搜索、做文件系统操作、跑命令、
 * 跑 Python、抓网页，就足以完成绝大多数任务；工具越多，选错的概率越高，
 * 上下文也越贵。
 *
 * 但"最小"不等于"什么都塞给 shell"。`ls` / `cat` / `grep` / `mv` / `rm` 每一个
 * 都对应一个专用工具 —— 专用工具能校验路径、能并发、能进回滚快照，而 shell
 * 只有一条命令字符串。**全走 shell 的 Agent 看起来什么都能做，实际上每件事都
 * 在绕过保护**，这是 [FileOps] 存在的理由。
 *
 * 每个 description 都写了**触发条件**（"当用户要…时用"）而不是功能说明。
 * 这是实践里差别最大的一处：模型是按场景匹配工具的。
 */
object BuiltinTools {

    fun all(client: OkHttpClient): List<AgentTool> = listOf(
        ReadFile,
        FileInfo,
        WriteFile,
        EditFile,
        PatchFile,
        SearchContent,
        FindFiles,
        ListDir,
        FileOps,
        RunShell,
        RunPython,
    ).map(::LocalTool) + ReadSkill

    /** 只处理当前请求绑定的目录。审批后换了工作区，不能让相同路径落到别处。 */
    private class LocalTool(private val delegate: AgentTool) : AgentTool by delegate {
        override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolOutcome {
            if (!ctx.isActive() || ctx.remote != null || ctx.workspace != Workspace.rootOrNull() ||
                Workspace.kind() == WorkspaceKind.NONE
            ) return ToolOutcome.fail(WorkspaceSelection.Changed)
            return try {
                Workspace.accessProblem()?.let { return ToolOutcome.fail(it) }
                delegate.execute(args, ctx)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                ToolOutcome.fail(e.message ?: "无法访问工作区：${ctx.workspace.path}")
            }
        }
    }

    private object FileInfo : AgentTool {
        override val name = "file_info"
        override val description =
            "确认文件或目录在本机工作区的真实位置、大小、最后修改时间。需核对文件内容时传 sha256=true，不会读取正文到对话。"
        override val parameters = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("path") { put("type", "string") }
                putJsonObject("sha256") { put("type", "boolean") }
            }
            putJsonArray("required") { add("path") }
        }

        override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolOutcome {
            val path = args.str("path") ?: return ToolOutcome.fail("缺少 path")
            return withContext(Dispatchers.IO) {
                val file = Workspace.resolve(path, ctx.workspace)
                if (!file.exists()) return@withContext ToolOutcome.fail("路径不存在：${file.absolutePath}")
                if (!file.isDirectory && !file.isFile) return@withContext ToolOutcome.fail("不是普通文件或目录")
                ToolOutcome.ok(buildString {
                    append(if (file.isDirectory) "目录" else "文件").append("：").append(file.absolutePath)
                    if (file.isFile) append("\n大小：").append(file.length()).append(" B")
                    append("\n修改时间：").append(java.time.Instant.ofEpochMilli(file.lastModified()))
                    if (file.isFile && args.bool("sha256") == true) append("\nSHA-256: ").append(TextEdits.sha256(file))
                })
            }
        }
    }

    // ── 读文件 ────────────────────────────────────────────────

    private object ReadFile : AgentTool {
        override val name = "read_file"
        override val description =
            "读取工作区里的一个文本文件。修改文件前先用它看清现状；读大文件时用 offset/limit 分段读。"
        override val parameters: JsonObject = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("path") { put("type", "string"); put("description", "相对工作区的路径") }
                putJsonObject("offset") { put("type", "integer"); put("description", "起始行，1 起") }
                putJsonObject("limit") { put("type", "integer"); put("description", "最多读多少行，默认 400") }
            }
            putJsonArray("required") { add("path") }
        }

        override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolOutcome {
            val path = args.str("path") ?: return ToolOutcome.fail("缺少 path")
            val file = Workspace.resolve(path, ctx.workspace)
            if (!file.exists()) return ToolOutcome.fail("文件不存在：${Workspace.relative(file)}")
            if (file.isDirectory) return ToolOutcome.fail("这是目录，请用 list_dir")
            if (!file.isFile) return ToolOutcome.fail("不是普通文件：${file.path}")
            if (file.length() > MaxReadBytes) {
                return ToolOutcome.fail("文件过大（${file.length() / 1024} KB），请用 offset/limit 分段读")
            }
            val offset = (args.int("offset") ?: 1).coerceAtLeast(1)
            val limit = (args.int("limit") ?: 400).coerceIn(1, 2000)
            val lines = withContext(Dispatchers.IO) { file.readLines() }
            if (lines.isEmpty()) return ToolOutcome.ok("${file.absolutePath}（空文件，0 B）")
            val slice = lines.drop(offset - 1).take(limit)
            if (slice.isEmpty()) return ToolOutcome.fail("第 $offset 行之后没有内容（共 ${lines.size} 行）")
            val numbered = slice.mapIndexed { i, line -> "${offset + i}\t$line" }.joinToString("\n")
            return ToolOutcome.ok(
                "${Workspace.relative(file)}（第 $offset–${offset + slice.size - 1} 行，共 ${lines.size} 行）\n$numbered",
            )
        }
    }

    // ── 写文件 ────────────────────────────────────────────────

    private object WriteFile : AgentTool {
        override val name = "write_file"
        override val description =
            "把内容整体写入一个文件（覆盖）。新建文件或需要整篇替换时用；只改几行请用 edit_file。"
        override val parameters: JsonObject = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("path") { put("type", "string") }
                putJsonObject("content") { put("type", "string") }
            }
            putJsonArray("required") { add("path"); add("content") }
        }
        override val mutating = true

        override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolOutcome {
            val path = args.str("path") ?: return ToolOutcome.fail("缺少 path")
            /*
             * content 缺失 ≠ content 为空。
             *
             * 早先这里是 `args.str("content") ?: ""`：参数名写错（`text`、`contents`）、
             * 传成了 null、或者参数 JSON 被截断时，工具会**把目标文件清空**并回一句
             * 「已写入（0 字符）」—— 模型当成成功，用户的文件没了。
             * 现在没给 content 就是失败；真要写空文件得显式传空字符串。
             */
            val content = when (val element = args["content"]) {
                null, is kotlinx.serialization.json.JsonNull ->
                    return ToolOutcome.fail("缺少 content。要写的正文放在 content 里；确实要写一个空文件就传空字符串。")
                // 给 .json 文件传了对象 / 数组而不是字符串：意图很明确，按格式化后的 JSON 写
                is JsonObject, is kotlinx.serialization.json.JsonArray ->
                    PrettyJson.encodeToString(kotlinx.serialization.json.JsonElement.serializer(), element) + "\n"
                else -> args.text("content").orEmpty()
            }
            val file = Workspace.resolve(path, ctx.workspace)
            if (file.isDirectory) return ToolOutcome.fail("${Workspace.relative(file)} 是一个目录，不能当文件写")
            return runCatching {
                /*
                 * 写之前先读一眼旧内容，只为了算 diff。
                 *
                 * 放在同一段 IO 里做，不额外多一次往返；文件超过 2 MB 就跳过 ——
                 * 那种文件本来也不是"改几行"的场景，硬算 diff 只会让工具变慢。
                 */
                val before = withContext(Dispatchers.IO) {
                    if (file.isFile && file.length() <= 2 * 1024 * 1024) {
                        runCatching { TextEdits.readUtf8(file) }.getOrNull()
                    } else {
                        null
                    }
                }
                val receipt = withContext(Dispatchers.IO) {
                    check(ctx.isActive()) { WorkspaceSelection.Changed }
                    TextEdits.writeVerified(file, content, expectedBefore = before)
                }
                val diff = if (before == null) {
                    // 新建文件：全部是新增行，界面上显示成绿油油一片是对的
                    content.lines().map { DiffLine(DiffLine.Kind.ADD, it) }
                } else {
                    Diffs.compute(before, content)
                }
                ToolOutcome.ok(
                    (if (receipt.changed) "已写入 " else "内容已一致，未重复写入 ") + receipt.describe(file),
                    diff,
                    artifacts = listOf(file.absolutePath),
                    keepSnapshot = receipt.changed,
                )
            }.getOrElse {
                if (it is kotlinx.coroutines.CancellationException) throw it
                ToolOutcome.fail("写入失败：${it.message}")
            }
        }
    }

    private val PrettyJson = kotlinx.serialization.json.Json { prettyPrint = true }

    // ── 局部替换 ──────────────────────────────────────────────

    private object EditFile : AgentTool {
        override val name = "edit_file"
        override val description =
            "把文件里的一段原文替换成新文本。old 要和文件内容一致（缩进必须相同；行尾空白与换行风格的差异会被容忍），" +
                "并且在文件里只出现一次。改完会回读校验。"
        override val parameters: JsonObject = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("path") { put("type", "string") }
                putJsonObject("old") { put("type", "string"); put("description", "要被替换的原文，唯一") }
                putJsonObject("new") { put("type", "string") }
            }
            putJsonArray("required") { add("path"); add("old"); add("new") }
        }
        override val mutating = true

        override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolOutcome {
            val path = args.str("path") ?: return ToolOutcome.fail("缺少 path")
            val old = args.text("old")?.takeIf { it.isNotEmpty() } ?: return ToolOutcome.fail("缺少 old")
            // new 缺失不等于「删掉这段」：那多半是参数被截断了。要删除请显式传空字符串
            val new = args.text("new")
                ?: return ToolOutcome.fail("缺少 new。要把这段原文删掉就传空字符串。")
            val file = Workspace.resolve(path, ctx.workspace)
            if (!file.isFile) return ToolOutcome.fail("文件不存在：${Workspace.relative(file)}")
            return editFile(file, listOf(EditHunk(old, new, all = false)), ctx)
        }
    }

    /** 一处替换。`edit_file` 是只有一项的 `patch_file`，两者共用 [editFile]。 */
    private class EditHunk(val old: String, val new: String, val all: Boolean)

    /**
     * 依次应用 [hunks] 并落盘。任意一处失败就整批不写。
     *
     * 读用严格的 UTF-8 解码、写完回读校验，理由都在 [TextEdits] 里。
     */
    private suspend fun editFile(file: File, hunks: List<EditHunk>, ctx: ToolContext): ToolOutcome {
        val relative = Workspace.relative(file)
        if (file.length() > 4L * 1024 * 1024) return ToolOutcome.fail("文件过大（超过 4 MB），请用 run_shell 处理")
        val before = try {
            withContext(Dispatchers.IO) { TextEdits.readUtf8(file) }
        } catch (e: java.io.IOException) {
            return ToolOutcome.fail(
                if (e.message == "NOT_UTF8") TextEdits.notUtf8Message(relative) else "读不了 $relative：${e.message}",
            )
        }

        var text = before
        var replaced = 0
        var loose = false
        hunks.forEachIndexed { index, hunk ->
            val where = if (hunks.size > 1) "第 ${index + 1} 处" else "这段原文"
            when (val outcome = TextEdits.replace(text, hunk.old, hunk.new, hunk.all)) {
                is TextEdits.Outcome.Replaced -> {
                    text = outcome.text
                    replaced += outcome.count
                    if (outcome.match != TextEdits.Match.EXACT) loose = true
                }
                is TextEdits.Outcome.NotFound -> return ToolOutcome.fail(
                    buildString {
                        append(where).append("在文件里找不到，**文件没有被修改**。")
                        if (outcome.hint.isNotEmpty()) append(outcome.hint)
                        append("先 read_file 看清那几行现在的样子，再照着文件里的原文重发。")
                    },
                )
                is TextEdits.Outcome.Ambiguous -> return ToolOutcome.fail(
                    "$where 在文件里出现了 ${outcome.count} 次，**文件没有被修改**。" +
                        "把前后几行一起带上让它唯一" + if (hunks.size > 1) "，或给这一处设 all=true。" else "。",
                )
            }
        }
        if (text == before) {
            return ToolOutcome.fail("替换前后内容完全一样（old 与 new 相同？），**文件没有被修改**。")
        }
        return try {
            val receipt = withContext(Dispatchers.IO) {
                check(ctx.isActive()) { WorkspaceSelection.Changed }
                TextEdits.writeVerified(file, text, expectedBefore = before)
            }
            ToolOutcome.ok(
                buildString {
                    append("已修改 ").append(receipt.describe(file))
                    if (hunks.size > 1 || replaced > 1) append("（").append(replaced).append(" 处）")
                    if (loose) append("（你给的 old 与文件在行尾空白或换行符上有出入，已按忽略这些差异匹配。）")
                },
                Diffs.compute(before, text),
                artifacts = listOf(file.absolutePath),
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolOutcome.fail("写入失败：${e.message}")
        }
    }

    // ── 看目录 ────────────────────────────────────────────────

    private object ListDir : AgentTool {
        override val name = "list_dir"
        override val description = "列出工作区某个目录下的文件与子目录。先看结构再动手，比猜路径可靠。"
        override val parameters: JsonObject = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("path") {
                    put("type", "string")
                    put("description", "相对路径，留空表示工作区根目录")
                }
            }
        }

        override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolOutcome {
            val dir = Workspace.resolve(args.str("path") ?: ".", ctx.workspace)
            if (!dir.exists()) return ToolOutcome.fail("目录不存在：${Workspace.relative(dir)}")
            if (!dir.isDirectory) return ToolOutcome.fail("这是文件，请用 read_file")
            val entries = withContext(Dispatchers.IO) { dir.listFiles()?.sortedWith(compareBy({ !it.isDirectory }, { it.name })) }
                ?: return ToolOutcome.fail("无法列出目录，请检查读取权限：${dir.absolutePath}")
            if (entries.isEmpty()) return ToolOutcome.ok("${dir.absolutePath}/（空目录）")
            val text = entries.take(300).joinToString("\n") { file ->
                val size = if (file.isDirectory) "" else "  ${file.length()}B"
                (if (file.isDirectory) "${file.name}/" else file.name) + size
            }
            return ToolOutcome.ok("${dir.absolutePath}/\n$text")
        }
    }

    // ── 目录 / 移动 / 复制 / 删除 ─────────────────────────────

    /**
     * 结构化的文件系统操作。
     *
     * 存在的唯一理由：**把这四件事从 shell 手里拿回来**。此前模型要建个目录、
     * 把 `a.md` 改名成 `b.md`、删掉一个临时文件，手上只有 `run_shell` ——
     * 于是每条这样的命令都是一次"终端调用"，占一次审批、占一张卡片，
     * 而它本来跟"跑构建"完全不是一回事。
     *
     * 另有两件附带的收益：
     * - **边界**：路径统一过 [Workspace.resolve]，越界直接拒绝；shell 里的
     *   `rm -rf ../..` 没有这层保护。
     * - **可回滚**：`delete` / `move` 都带 `path` 参数，[Rewind] 能按它拍快照
     *   （见 `AgentRunner.rewindTarget`）。shell 删掉的东西是真的没了。
     */
    private object FileOps : AgentTool {
        override val name = "file_ops"
        override val description =
            "文件系统操作，op 取 mkdir / move / copy / delete。建目录、改名、复制、删文件都用它，" +
                "**不要**用 run_shell 里的 mkdir / mv / cp / rm —— 专用工具只动工作区内的路径，" +
                "而且删除与改名前的原文件会被记进回滚快照。删除非空目录要把 recursive 设为 true。"
        override val parameters: JsonObject = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("op") {
                    put("type", "string")
                    put("description", "mkdir 建目录 / move 移动或改名 / copy 复制 / delete 删除")
                }
                putJsonObject("path") {
                    put("type", "string")
                    put("description", "源路径；mkdir 时是要创建的目录")
                }
                putJsonObject("to") {
                    put("type", "string")
                    put("description", "目标路径，仅 move / copy 需要；给的是已存在的目录时放进该目录")
                }
                putJsonObject("recursive") {
                    put("type", "boolean")
                    put("description", "delete 时是否连同目录内容一起删，默认 false")
                }
            }
            putJsonArray("required") { add("op"); add("path") }
        }
        override val mutating = true

        override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolOutcome {
            val op = args.str("op")?.trim()?.lowercase() ?: return ToolOutcome.fail("缺少 op")
            val rawPath = args.str("path") ?: return ToolOutcome.fail("缺少 path")
            val source = try {
                Workspace.resolve(rawPath, ctx.workspace)
            } catch (error: SecurityException) {
                return ToolOutcome.fail(error.message ?: "路径越界")
            }

            if (op == "mkdir") {
                if (source.isDirectory) return ToolOutcome.ok("目录已存在：${Workspace.relative(source)}")
                if (source.exists()) return ToolOutcome.fail("这里已经有一个同名文件：${Workspace.relative(source)}")
                val made = withContext(Dispatchers.IO) { source.mkdirs() }
                return if (made || source.isDirectory) {
                    ToolOutcome.ok("已创建目录：${Workspace.relative(source)}")
                } else {
                    ToolOutcome.fail("创建失败：${Workspace.relative(source)}（父目录不可写？）")
                }
            }

            if (!source.exists()) {
                return ToolOutcome.fail("源路径不存在：${Workspace.relative(source)}")
            }

            if (source == ctx.workspace.canonicalFile) return ToolOutcome.fail("不能删除、移动或复制工作区根目录")
            if (op == "delete") {
                val recursive = args.bool("recursive") == true
                if (source.isDirectory) {
                    if (!recursive) {
                        return ToolOutcome.fail(
                            "这是一个目录：${Workspace.relative(source)}。要整个删掉请传 recursive=true；" +
                                "只是想清空里面的东西，先 list_dir 看清再决定。",
                        )
                    }
                    val count = withContext(Dispatchers.IO) { checkedTreeSize(source) }
                    val ok = withContext(Dispatchers.IO) { source.deleteRecursively() }
                    return if (ok) {
                        ToolOutcome.ok(
                            "已删除目录：${Workspace.relative(source)}（含 $count 项）。\n" +
                                "注意：目录删除不进回滚快照，这一步不可撤销。",
                        )
                    } else {
                        ToolOutcome.fail("删除失败：${Workspace.relative(source)}（权限不足，或被占用）")
                    }
                }
                val size = source.length()
                val ok = withContext(Dispatchers.IO) { source.delete() }
                return if (ok) {
                    ToolOutcome.ok("已删除：${Workspace.relative(source)}（$size B）")
                } else {
                    ToolOutcome.fail("删除失败：${Workspace.relative(source)}（权限不足？）")
                }
            }

            if (op != "move" && op != "copy") {
                return ToolOutcome.fail("不认识的 op：$op（只支持 mkdir / move / copy / delete）")
            }

            val rawTo = args.str("to") ?: return ToolOutcome.fail("$op 需要 to 参数")
            val named = try {
                Workspace.resolve(rawTo, ctx.workspace)
            } catch (error: SecurityException) {
                return ToolOutcome.fail(error.message ?: "目标路径越界")
            }
            // to 指向一个已存在的目录 = "放进这个目录"，否则当成"就叫这个名字"
            val target = if (named.isDirectory) Workspace.resolve(File(named, source.name).path, ctx.workspace) else named
            if (target.exists() && target.canonicalPath == source.canonicalPath) {
                return ToolOutcome.fail("源和目标是同一个路径：${Workspace.relative(source)}")
            }
            if (target.exists() || java.nio.file.Files.isSymbolicLink(target.toPath())) {
                return ToolOutcome.fail(
                    "目标已存在：${Workspace.relative(target)}。改名/覆盖前先确认 —— " +
                        "要替换它请先 delete，或用别的文件名。",
                )
            }
            // 往自己肚子里搬：copy a/ a/b/ 会把无限递归下去
            if (target.canonicalPath.startsWith(source.canonicalPath + File.separator)) {
                return ToolOutcome.fail("目标在源目录内部，这样会无限递归：${Workspace.relative(target)}")
            }

            val result = withContext(Dispatchers.IO) {
                runCatching {
                    target.parentFile?.mkdirs()
                    if (op == "copy") {
                        if (source.isDirectory) {
                            checkedTreeSize(source)
                            source.copyRecursively(target, overwrite = false)
                        } else {
                            source.copyTo(target, overwrite = false)
                        }
                        true
                    } else {
                        // renameTo 在同一分区上是原子的；跨分区（内置 → sdcard）会返回 false
                        if (source.renameTo(target)) {
                            true
                        } else if (source.isDirectory) {
                            checkedTreeSize(source)
                            source.copyRecursively(target, overwrite = false) && source.deleteRecursively()
                        } else {
                            source.copyTo(target, overwrite = false)
                            source.delete()
                        }
                    }
                }
            }
            if (result.isFailure) {
                return ToolOutcome.fail("${if (op == "move") "移动" else "复制"}失败：${result.exceptionOrNull()?.message}")
            }
            if (result.getOrNull() != true) {
                return ToolOutcome.fail("${if (op == "move") "移动" else "复制"}失败：${Workspace.relative(target)} 写入不成功")
            }

            val label = Workspace.relative(source)
            val dest = Workspace.relative(target)
            return if (op == "move") {
                ToolOutcome.ok("已移动：$label → $dest")
            } else {
                ToolOutcome.ok("已复制：$label → $dest" + if (source.isDirectory) "（整目录）" else "")
            }
        }

        /** Kotlin 的递归复制/删除会跟随目录软链，不能让它跨出选定目录。 */
        private fun checkedTreeSize(source: File): Int = source.walkTopDown().onFail { _, error ->
            throw error
        }.onEach {
            check(!java.nio.file.Files.isSymbolicLink(it.toPath())) { "目录里含有符号链接，未执行递归操作：${it.path}" }
        }.count()
    }

    // ── shell ────────────────────────────────────────────────

    private object RunShell : AgentTool {
        override val name = "run_shell"
        override val description =
            "在工作区目录里执行一条 shell 命令。环境是 App 自带的 BusyBox：shell 是 ash（不是 bash，" +
                "没有数组和 \${var^^} 这类 bash 专有语法），grep / sed / awk / find / tar / unzip / wget / diff " +
                "等两百来个命令都在；装了 Python 的话 python3 / pip 也可用。命令看到的是手机的真实文件系统，" +
                "工作区路径与文件工具里的一致。每条命令是独立进程，不保留 cd 与环境变量，要连续状态就用 && 串起来；" +
                "脚本可以直接 ./x.sh 运行，不需要 chmod。没有 root、没有 apt，sudo 一定失败；" +
                "需要系统级能力时请用户换到云端工作环境。不要用它做破坏性操作。" +
                "**只把它留给「跑」这件事**（构建、脚本、管道组合）：看目录用 list_dir、读文件用 read_file、" +
                "搜内容用 search_content、找文件用 find_files、建目录/改名/复制/删除用 file_ops —— " +
                "用 shell 做这些等于绕过工作区校验和回滚快照。"
        override val parameters: JsonObject = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("command") { put("type", "string") }
                putJsonObject("timeout") { put("type", "integer"); put("description", "秒，默认 60，上限 600") }
            }
            putJsonArray("required") { add("command") }
        }
        override val mutating = true

        override val risk = ToolRisk.EXEC

        override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolOutcome {
            val command = args.str("command") ?: return ToolOutcome.fail("缺少 command")
            // 工作区访问不到时命令只会报一句「目录不存在」，模型看不出是权限的事
            Workspace.accessProblem()?.let { return ToolOutcome.fail(it) }
            val timeout = (args.int("timeout") ?: 60).coerceIn(1, 600).toLong()
            val result = Shell.run(command, ctx.workspace, timeout)
            /*
             * 记进终端的 AI 标签。
             *
             * 工具卡的摘要只有一行（"run_shell · ls -la"），用户想核实
             * "它到底跑了什么、输出了什么"得展开卡片，而那是聊天记录里的
             * 一次性东西。终端是常驻的、可以往回翻的 —— 命令记在那儿才像样。
             */
            TerminalSessions.recordAi(
                channel = "local",
                command = command,
                stdout = result.stdout,
                stderr = result.stderr,
                exitCode = result.exitCode,
                timedOut = result.timedOut,
            )
            return if (result.timedOut || result.exitCode != 0) {
                ToolOutcome.fail(result.asToolOutput())
            } else ToolOutcome.ok(result.asToolOutput())
        }
    }

    // ── python ───────────────────────────────────────────────

    private object RunPython : AgentTool {
        override val name = "python"
        override val description =
            "执行一段 Python 代码并返回 stdout，工作目录是工作区根。用于计算、数据清洗、文本处理。" +
                "缺第三方库先用 install_packages 装。"
        override val parameters: JsonObject = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("code") { put("type", "string") }
            }
            putJsonArray("required") { add("code") }
        }
        override val mutating = true

        override val risk = ToolRisk.EXEC

        override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolOutcome {
            val code = args.str("code") ?: return ToolOutcome.fail("缺少 code")
            Workspace.accessProblem()?.let { return ToolOutcome.fail(it) }
            return PyRuntime.run(code, ctx.workspace)
        }
    }

    // ── 读技能 ────────────────────────────────────────────────

    /**
     * 技能的正文不进系统提示词（几百行会把普通对话也拖贵），
     * 所以必须给模型一条"要用的时候怎么读"的路径。
     *
     * 它读的是 **App 私有目录**下的 `skills/<id>/`，与工作区无关 ——
     * 因此不能复用 read_file（那条路径被工作区边界拦着，正是故意的）。
     */
    /*
     * 技能正文不进系统提示词，所以"怎么读它"必须是一条工具。
     *
     * 它读的是 **App 私有目录**里的 `skills/<id>/`，与工作区无关 ——
     * 因此云端工作区那边也复用同一个实现：技能说明在手机上，产物在远端，
     * 这是两件事，不该因为换了个工作区就丢掉读技能的能力。
     */
    internal object ReadSkill : AgentTool {
        override val name = "read_skill"
        override val description =
            "读取一个技能包的说明（SKILL.md），或它目录下的某个文件。决定用某个技能前先读它 —— 不要凭名字猜用法。"
        override val parameters: JsonObject = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("id") { put("type", "string"); put("description", "技能 id（系统提示词里列出的那个）") }
                putJsonObject("file") {
                    put("type", "string")
                    put("description", "可选，相对技能目录的文件名，如 scripts/build.py；留空读 SKILL.md")
                }
            }
            putJsonArray("required") { add("id") }
        }

        override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolOutcome {
            val id = args.str("id") ?: return ToolOutcome.fail("缺少 id")
            val relative = args.str("file")?.trim()?.trimStart('/').orEmpty()
            return SkillStore.withEnabled(id) { dir ->
                val file = if (relative.isEmpty()) {
                    File(dir, "SKILL.md").takeIf { it.isFile } ?: File(dir, "skill.md")
                } else File(dir, relative)
                val target = file.canonicalFile
                if (!target.path.startsWith(dir.canonicalPath + File.separator)) {
                    return@withEnabled ToolOutcome.fail("文件越界：$relative")
                }
                if (!target.isFile) return@withEnabled ToolOutcome.fail("技能里没有这个文件：${relative.ifEmpty { "SKILL.md" }}")
                if (target.length() > MaxReadBytes) return@withEnabled ToolOutcome.fail("文件过大（${target.length() / 1024} KB）")
                val text = runCatching { target.readText() }.getOrNull()
                    ?: return@withEnabled ToolOutcome.fail("读取失败")
                ToolOutcome.ok("$id/${target.name}\n$text")
            } ?: ToolOutcome.fail("技能不存在或未启用：$id")
        }
    }

    // ── 批量替换 ──────────────────────────────────────────────

    private object PatchFile : AgentTool {
        override val name = "patch_file"
        override val description =
            "把一个文件里的多处改动一次性写入。hunks 里每项是一处 old/new 替换，按顺序应用；" +
                "任意一处找不到原文就整批不落盘。改两处以上时优先用它，而不是连发多次 edit_file —— " +
                "后者中间失败会留下改了一半的文件。"
        override val parameters: JsonObject = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("path") { put("type", "string") }
                putJsonObject("hunks") {
                    put("type", "array")
                    putJsonObject("items") {
                        put("type", "object")
                        putJsonObject("properties") {
                            putJsonObject("old") { put("type", "string") }
                            putJsonObject("new") { put("type", "string") }
                            putJsonObject("all") {
                                put("type", "boolean")
                                put("description", "true = 替换所有出现处；默认要求原文唯一")
                            }
                        }
                        putJsonArray("required") { add("old"); add("new") }
                    }
                }
            }
            putJsonArray("required") { add("path"); add("hunks") }
        }
        override val mutating = true

        override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolOutcome {
            val path = args.str("path") ?: return ToolOutcome.fail("缺少 path")
            val raw = args["hunks"] as? kotlinx.serialization.json.JsonArray
                ?: return ToolOutcome.fail("缺少 hunks 数组")
            if (raw.isEmpty()) return ToolOutcome.fail("hunks 是空的")
            /*
             * 残缺的一项**整批拒绝**，不是跳过。
             *
             * 早先缺 old 的项被悄悄丢掉、缺 new 的当成空串：模型发了三处改动，
             * 落盘两处还回一句「已修改」，或者一段代码被无声地删掉。
             */
            val hunks = raw.mapIndexed { index, element ->
                val obj = element as? JsonObject
                    ?: return ToolOutcome.fail("hunks 第 ${index + 1} 项不是 {old, new} 对象，整批未执行")
                val old = obj.text("old")?.takeIf { it.isNotEmpty() }
                    ?: return ToolOutcome.fail("hunks 第 ${index + 1} 项缺少 old，整批未执行")
                val new = obj.text("new")
                    ?: return ToolOutcome.fail("hunks 第 ${index + 1} 项缺少 new（要删除就传空字符串），整批未执行")
                EditHunk(old, new, obj.bool("all") == true)
            }

            val file = Workspace.resolve(path, ctx.workspace)
            if (!file.isFile) return ToolOutcome.fail("文件不存在：${Workspace.relative(file)}")
            return editFile(file, hunks, ctx)
        }
    }

    // ── 内容搜索 ──────────────────────────────────────────────

    private object SearchContent : AgentTool {
        override val name = "search_content"
        override val description =
            "在工作区的文件内容里搜索（相当于 grep -rn）。不确定某个符号、字符串、报错信息在哪时用它，" +
                "比逐个 read_file 快得多。返回命中文件清单与带行号的整行文本。"
        override val parameters: JsonObject = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("pattern") { put("type", "string"); put("description", "要搜的文本或正则") }
                putJsonObject("path") { put("type", "string"); put("description", "搜索起点，默认工作区根") }
                putJsonObject("glob") {
                    put("type", "string")
                    put("description", "只搜匹配的文件，如 **/*.kt、*.md")
                }
                putJsonObject("regex") { put("type", "boolean"); put("description", "pattern 是否按正则解释，默认 true") }
                putJsonObject("case") { put("type", "boolean"); put("description", "是否区分大小写，默认 false") }
                putJsonObject("max") { put("type", "integer"); put("description", "最多返回多少条，默认 200") }
                putJsonObject("context") { put("type", "integer"); put("description", "每条匹配前后各带几行，默认 0") }
            }
            putJsonArray("required") { add("pattern") }
        }

        override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolOutcome {
            val pattern = args.str("pattern") ?: return ToolOutcome.fail("缺少 pattern")
            val root = Workspace.resolve(args.str("path") ?: ".", ctx.workspace)
            if (!root.exists()) return ToolOutcome.fail("目录不存在：${Workspace.relative(root)}")
            val result = try {
                FileSearch.grep(
                    root = root,
                    pattern = pattern,
                    regex = args.bool("regex") ?: true,
                    caseSensitive = args.bool("case") ?: false,
                    glob = args.str("glob"),
                    max = (args.int("max") ?: 200).coerceIn(1, 1000),
                    context = (args.int("context") ?: 0).coerceIn(0, 5),
                )
            } catch (error: Exception) {
                return ToolOutcome.fail(error.message ?: "搜索失败")
            }

            if (result.hits.isEmpty()) {
                return ToolOutcome.ok("没有命中「$pattern」（扫描了 ${result.scanned} 个文件）")
            }
            val body = buildString {
                appendLine("命中 ${result.hits.size} 处，分布在 ${result.files.size} 个文件（扫描 ${result.scanned} 个，${result.ms} ms）")
                result.files.take(20).forEach { (path, count) -> appendLine("  $path（$count）") }
                appendLine()
                var lastPath = ""
                result.hits.take(120).forEach { hit ->
                    if (hit.path != lastPath) {
                        appendLine("── ${hit.path}")
                        lastPath = hit.path
                    }
                    hit.before.forEach { appendLine("   ${hit.line - 1}\t$it") }
                    appendLine("${hit.line}\t${hit.text}")
                    hit.after.forEach { appendLine("   ${hit.line + 1}\t$it") }
                }
                if (result.truncated) append("… 结果被 max 截断，把 max 调大或缩小 path 范围")
            }
            return ToolOutcome.ok(body)
        }
    }

    // ── 按名字找文件 ──────────────────────────────────────────

    private object FindFiles : AgentTool {
        override val name = "find_files"
        override val description =
            "按文件名找文件（相当于 find），支持 ** 通配符，如 **/*.kt、src/**/test_*.js。" +
                "不知道文件在哪时先用它或 list_dir，别猜路径。"
        override val parameters: JsonObject = buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                putJsonObject("pattern") { put("type", "string") }
                putJsonObject("path") { put("type", "string"); put("description", "搜索起点，默认工作区根") }
                putJsonObject("max") { put("type", "integer"); put("description", "最多返回多少个，默认 300") }
            }
            putJsonArray("required") { add("pattern") }
        }

        override suspend fun execute(args: JsonObject, ctx: ToolContext): ToolOutcome {
            val pattern = args.str("pattern") ?: return ToolOutcome.fail("缺少 pattern")
            val root = Workspace.resolve(args.str("path") ?: ".", ctx.workspace)
            if (!root.exists()) return ToolOutcome.fail("目录不存在：${Workspace.relative(root)}")
            val files = try {
                FileSearch.find(root, pattern, (args.int("max") ?: 300).coerceIn(1, 2000))
            } catch (error: Exception) {
                return ToolOutcome.fail(error.message ?: "查找失败")
            }
            if (files.isEmpty()) return ToolOutcome.ok("没有匹配「$pattern」的文件")
            return ToolOutcome.ok(
                "${files.size} 个文件\n" + files.joinToString("\n") { file ->
                    "${FileSearch.relativeName(root.canonicalFile, file)}\t${file.length()}B"
                },
            )
        }
    }

    private const val MaxReadBytes = 512 * 1024
}

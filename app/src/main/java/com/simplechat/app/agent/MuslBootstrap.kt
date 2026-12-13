package com.simplechat.app.agent

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/** 启动器只依赖 Java 文件和进程 API，主机测试与真机走同一条命令链。 */
internal object MuslBootstrap {
    private val pythonCommands = listOf("python3", "python", "pip3", "pip")

    fun argv(binary: String, command: String, ownGroup: Boolean): List<String> =
        if (ownGroup) listOf(binary, "setsid", binary, "sh", "-c", command)
        else listOf(binary, "sh", "-c", command)

    /** 只用于固定的自检与 --list。不要先 readText 再 waitFor，否则挂起时永远等不到超时。 */
    internal fun run(
        argv: List<String>,
        cwd: File,
        env: Map<String, String> = emptyMap(),
        timeoutSeconds: Long = 15,
    ): String {
        val log = File.createTempFile(".dsha-probe-", ".log", cwd)
        try {
            val process = ProcessBuilder(argv).directory(cwd).redirectErrorStream(true).redirectOutput(log)
                .apply {
                    MuslEnv.DroppedVariables.forEach(environment()::remove)
                    environment().putAll(env)
                }.start()
            try {
                process.outputStream.close()
                if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                    throw IOException("自检命令 ${timeoutSeconds} 秒没有返回")
                }
                val output = log.readText().trim()
                val code = process.exitValue()
                if (code != 0) {
                    val hint = Shell.signalHint(code)?.let { "（$it）" }.orEmpty()
                    throw IOException("自检命令退出码 $code$hint：${output.take(240)}")
                }
                return output
            } finally {
                if (process.isAlive) process.destroyForcibly()
            }
        } finally {
            log.delete()
        }
    }

    private fun pointsTo(link: File, target: File): Boolean =
        runCatching { Files.readSymbolicLink(link.toPath()) == target.toPath() }.getOrDefault(false)

    fun ready(native: File, bin: File): Boolean {
        val binary = File(native, "libbusybox.so")
        val launcher = File(native, "libdshaexec.so")
        return listOf("sh", "busybox").all { pointsTo(File(bin, it), binary) } &&
            (!launcher.isFile || pythonCommands.all { pointsTo(File(bin, it), launcher) })
    }

    /**
     * 不让 BusyBox --install 猜 /proc/self/exe。用它报告的 applet 列表逐项建绝对软链，
     * 升级、损坏或缺项时只替换工具箱负责的链接，不清空整个 bin 目录。
     */
    fun linkCommands(native: File, bin: File, refresh: Boolean = false) {
        val binary = File(native, "libbusybox.so")
        val launcher = File(native, "libdshaexec.so")
        val marker = File(bin, ".target")
        val stamp = "${native.path}\n${MuslEnv.BusyBoxVersion}\nv2\n"
        if (!refresh && ready(native, bin) && runCatching { marker.readText() }.getOrNull() == stamp) return
        val names = run(listOf(binary.path, "--list"), bin).lines()
        check("sh" in names && "busybox" in names) { "工具箱缺少 sh / busybox 命令" }
        fun link(name: String, target: File) {
            require(name.isNotBlank() && '/' !in name && !name.startsWith('.')) { "无效命令名：$name" }
            val link = File(bin, name)
            if (pointsTo(link, target)) return
            if (Files.isSymbolicLink(link.toPath())) Files.delete(link.toPath())
            Files.createSymbolicLink(link.toPath(), target.toPath())
        }
        names.forEach { link(it, binary) }
        if (launcher.isFile) pythonCommands.forEach { link(it, launcher) }
        marker.writeText(stamp)
    }

    /** 只用固定探针选择启动路径。绝不为了切换启动方式而重复执行用户命令。 */
    fun probe(binary: String, cwd: File, env: Map<String, String>): Boolean {
        fun test(ownGroup: Boolean) {
            val output = run(argv(binary, "printf dsha-ok | cat", ownGroup), cwd, env)
            check(output == "dsha-ok") { "自检输出异常：${output.take(240)}" }
        }
        try {
            test(true)
            return true
        } catch (e: Exception) {
            // 有些系统不允许创建会话；这种情况下仍可直接起 APK 里的 ash。
            try {
                test(false)
                return false
            } catch (direct: Exception) {
                throw IOException("setsid：${e.message}；ash：${direct.message}", direct)
            }
        }
    }
}

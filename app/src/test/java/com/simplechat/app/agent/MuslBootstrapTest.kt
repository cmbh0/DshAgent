package com.simplechat.app.agent

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Linux 上直接运行仓库内同 ABI 的 ELF，不依赖模拟器或安装 proot。 */
class MuslBootstrapTest {
    private val base = Files.createTempDirectory("musl test ").toFile()
    private val home = File(base, "home").apply { mkdir() }
    private val bin = File(base, "bin").apply { mkdir() }

    @After
    fun clean() {
        base.deleteRecursively()
    }

    private fun nativeDir(): File {
        assumeTrue(System.getProperty("os.name") == "Linux")
        val arch = System.getProperty("os.arch").orEmpty()
        assumeTrue(arch in setOf("amd64", "x86_64", "aarch64"))
        val abi = if (arch == "aarch64") "arm64-v8a" else "x86_64"
        val path = "src/main/jniLibs/$abi"
        return listOf(File(path), File("app", path)).first { it.isDirectory }.absoluteFile
    }

    @Test
    fun packagedToolboxStartsViaProductionArgvAndRepairsMissingLinks() = runBlocking {
        val native = nativeDir()
        val binary = File(native, "libbusybox.so").path
        val env = mapOf("PATH" to bin.path, "HOME" to home.path, "TMPDIR" to base.path)
        MuslBootstrap.linkCommands(native, bin)
        assertTrue(MuslBootstrap.ready(native, bin))
        assertTrue(File(bin, "python3").delete())
        File(bin, "user-file").writeText("keep")
        assertFalse(MuslBootstrap.ready(native, bin))
        MuslBootstrap.linkCommands(native, bin)
        assertTrue(MuslBootstrap.ready(native, bin))
        assertEquals("keep", File(bin, "user-file").readText())
        val group = MuslBootstrap.probe(binary, home, env)
        val result = Shell.exec(
            MuslBootstrap.argv(binary, "pwd; printf dsha-ok | gzip | gunzip > result; cat result", group),
            home, env, 10, group,
        )
        assertEquals(result.stderr, 0, result.exitCode)
        assertEquals("${home.canonicalPath}\ndsha-ok", result.stdout)
        assertEquals("dsha-ok", File(home, "result").readText())
    }

    @Test
    fun directAshProbeWorksIfSessionCreationIsUnavailable() {
        assumeTrue(System.getProperty("os.name") == "Linux")
        val script = File(base, "no-setsid")
        script.writeText("#!/bin/sh\n[ \"\$1\" = setsid ] && exit 1\nshift\nexec /bin/sh \"\$@\"\n")
        assertTrue(script.setExecutable(true))
        assertFalse(MuslBootstrap.probe(script.path, home, emptyMap()))
    }

    @Test(timeout = 5000)
    fun nonReturningProbeHonorsDeadlineAndCleansLog() {
        assumeTrue(System.getProperty("os.name") == "Linux")
        val failed = runCatching {
            MuslBootstrap.run(listOf("/bin/sh", "-c", "exec sleep 30"), home, timeoutSeconds = 1)
        }
        assertTrue(failed.exceptionOrNull()?.message.orEmpty().contains("没有返回"))
        assertTrue(home.list().isNullOrEmpty())
    }

    @Test
    fun optionalMuslPythonRunsViaPackagedLauncher() {
        val python = System.getenv("DSHA_TEST_PYTHON_HOME")
        assumeTrue(!python.isNullOrEmpty())
        val native = nativeDir()
        MuslBootstrap.linkCommands(native, bin)
        val env = mapOf(
            "DSHA_PYTHON_HOME" to python!!,
            "DSHA_BIN" to bin.path,
            "DSHA_MUSL_LOADER" to File(native, "libmusl.so").path,
            "PATH" to bin.path,
            "HOME" to home.path,
        )
        val binary = File(native, "libbusybox.so").path
        val group = MuslBootstrap.probe(binary, home, env)
        val cmd = "python3 -c 'import ssl, sqlite3, ctypes, zlib, sys; print(sys.version.split()[0])'"
        assertEquals(MuslPython.Version, MuslBootstrap.run(MuslBootstrap.argv(binary, cmd, group), home, env))
    }
}

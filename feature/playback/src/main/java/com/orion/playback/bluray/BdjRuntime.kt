package com.orion.playback.bluray

import android.content.Context
import android.os.Build
import android.os.Process
import android.system.Os
import java.io.File
import java.io.IOException
import java.util.zip.ZipInputStream

/**
 * The BD-J runtime packaged in the APK: a minimal OpenJDK 17 (GPLv2 with Classpath Exception) per ABI
 * in assets/bdj/<abi>/runtime.zip and the libbluray BD-J classes (LGPL). It is unpacked into the code
 * cache on the first BD-J session only; the code cache is cleared on every app update, so the unpacked
 * copy always matches the APK and can be recreated at any time.
 */
object BdjRuntime {
    private const val ROOT = "bdj"
    private const val JAR = "libbluray-j2se-1.5.0.jar"
    private const val AWT_JAR = "libbluray-awt-j2se-1.5.0.jar"
    private const val COMPLETE = ".complete"
    private const val PRELOAD = "lib/orion-preload.txt"

    /**
     * JVM limits for BD-J: serial GC, C1 only, bounded heap, metaspace and code cache. _JAVA_OPTIONS is
     * applied after the options libbluray passes, so these values take precedence.
     */
    private const val JVM_OPTIONS = "-XX:+IgnoreUnrecognizedVMOptions -Xms16m -Xmx160m -XX:+UseSerialGC " +
        "-XX:MaxMetaspaceSize=64m -XX:ReservedCodeCacheSize=32m -XX:TieredStopAtLevel=1 -XX:CICompilerCount=1 " +
        "-XX:-UsePerfData -Xshare:off"

    @Volatile private var packagedCache: Boolean? = null

    /** The ABI of this process for which the APK carries a runtime. */
    private fun abi(context: Context): String? {
        val is64 = Process.is64Bit()
        return Build.SUPPORTED_ABIS.filter { it.contains("64") == is64 }.firstOrNull { has(context, "$ROOT/$it/runtime.zip") }
    }

    private fun has(context: Context, path: String) = try {
        context.assets.open(path).close()
        true
    } catch (_: IOException) {
        false
    }

    /** True when BD-J menus can be offered on this device. Does not start or unpack anything. */
    fun packaged(context: Context): Boolean = packagedCache ?: (
        Libbluray.available && abi(context) != null && has(context, "$ROOT/$JAR") && has(context, "$ROOT/$AWT_JAR")
        ).also { packagedCache = it }

    /** Unpacks the runtime if needed and prepares the process environment. BD-J process only. */
    internal fun prepare(context: Context): BdjPaths? {
        val abi = abi(context) ?: return null
        val root = File(context.codeCacheDir, ROOT)
        val home = File(root, "jre-${stamp(context)}")
        if (!File(home, COMPLETE).isFile) {
            root.listFiles()?.forEach { it.deleteRecursively() }
            if (!home.mkdirs()) return null
            unzip(context, "$ROOT/$abi/runtime.zip", home)
            val jars = File(home, "bdj").apply { mkdirs() }
            for (jar in listOf(JAR, AWT_JAR)) copyAsset(context, "$ROOT/$jar", File(jars, jar))
            linkFonts(File(home, "lib/fonts"))
            home.walkBottomUp().filter { it.isFile }.forEach { it.setWritable(false, false) }
            File(home, COMPLETE).createNewFile()
        }
        val cache = File(context.cacheDir, "$ROOT/cache").apply { mkdirs() }
        val persistent = File(context.cacheDir, "$ROOT/persistent").apply { mkdirs() }
        val temp = File(context.cacheDir, "$ROOT/tmp").apply { mkdirs() }
        Os.setenv("LIBBLURAY_CP", File(home, "bdj/$JAR").path, true)
        Os.setenv("_JAVA_OPTIONS", "$JVM_OPTIONS -Djava.io.tmpdir=${temp.path}", true)
        // Runtime libraries depend on each other by soname; Android resolves such dependencies only for
        // libraries already loaded, so they are loaded in dependency order first.
        val preload = File(home, PRELOAD).takeIf { it.isFile }?.readLines()?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        if (preload.isEmpty() || !Libbluray.preload(preload.map { File(home, it).path }.toTypedArray())) return null
        return BdjPaths(home.path, cache.path, persistent.path)
    }

    private fun stamp(context: Context): Long =
        context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime

    private fun unzip(context: Context, asset: String, target: File) {
        val base = target.canonicalPath + File.separator
        ZipInputStream(context.assets.open(asset).buffered()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val file = File(target, entry.name)
                if (!file.canonicalPath.startsWith(base)) throw IOException("Invalid runtime entry ${entry.name}")
                if (entry.isDirectory) file.mkdirs()
                else {
                    file.parentFile?.mkdirs()
                    file.outputStream().use { zip.copyTo(it, 64 * 1024) }
                }
            }
        }
    }

    private fun copyAsset(context: Context, asset: String, target: File) {
        context.assets.open(asset).use { input -> target.outputStream().use { input.copyTo(it) } }
    }

    /**
     * libbluray maps the BD-J default fonts to java.home/lib/fonts with Lucida file names. ORION ships
     * no fonts; the names point to fonts of the device.
     */
    private fun linkFonts(target: File) {
        val system = File("/system/fonts")
        fun pick(vararg names: String): File? = names.map { File(system, it) }.firstOrNull { it.isFile }
        val sans = pick("Roboto-Regular.ttf", "NotoSans-Regular.ttf", "DroidSans.ttf")
            ?: system.listFiles { file -> file.name.endsWith(".ttf") }?.firstOrNull() ?: return
        val sansBold = pick("Roboto-Bold.ttf", "NotoSans-Bold.ttf", "DroidSans-Bold.ttf") ?: sans
        val serif = pick("NotoSerif-Regular.ttf", "DroidSerif-Regular.ttf") ?: sans
        val serifBold = pick("NotoSerif-Bold.ttf", "DroidSerif-Bold.ttf") ?: serif
        val serifItalic = pick("NotoSerif-Italic.ttf", "DroidSerif-Italic.ttf") ?: serif
        val serifBoldItalic = pick("NotoSerif-BoldItalic.ttf", "DroidSerif-BoldItalic.ttf") ?: serifBold
        val mono = pick("DroidSansMono.ttf", "CutiveMono.ttf", "NotoSansMono-Regular.ttf") ?: sans
        val links = mapOf(
            "LucidaSansRegular.ttf" to sans, "LucidaSansDemiBold.ttf" to sansBold,
            "LucidaSansOblique.ttf" to sans, "LucidaSansDemiOblique.ttf" to sansBold,
            "LucidaBrightRegular.ttf" to serif, "LucidaBrightDemiBold.ttf" to serifBold,
            "LucidaBrightItalic.ttf" to serifItalic, "LucidaBrightDemiItalic.ttf" to serifBoldItalic,
            "LucidaTypewriterRegular.ttf" to mono, "LucidaTypewriterBold.ttf" to mono,
            "LucidaTypewriterOblique.ttf" to mono, "LucidaTypewriterBoldOblique.ttf" to mono,
        )
        target.mkdirs()
        for ((name, source) in links) {
            val link = File(target, name)
            if (!link.exists()) runCatching { Os.symlink(source.path, link.path) }
        }
    }
}

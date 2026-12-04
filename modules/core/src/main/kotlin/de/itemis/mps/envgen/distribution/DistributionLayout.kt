package de.itemis.mps.envgen.distribution

import de.itemis.mps.envgen.OS
import java.io.File
import java.io.IOException

data class Launcher(val kind: Kind, val path: String) {
    enum class Kind { NATIVE, SCRIPT }
}

data class ValidationResult(val errors: List<String>, val warnings: List<String>) {
    val isValid: Boolean get() = errors.isEmpty()
}

/**
 * Turns an unpacked generic MPS zip (as published on Nexus) into a runnable MPS and checks an unpacked JBR.
 * Operates on directories only; unpacking is up to the caller.
 */
object DistributionLayout {

    /** extensions in `bin/` or `MacOS/` that stay non-executable; everything else gets the bit the Nexus zip drops */
    private val NON_EXECUTABLE_EXTENSIONS = setOf(
        "vmoptions", "properties", "policy", "svg", "png", "icns", "txt", "xml", "json", "dll", "dylib", "so", "jnilib", "plist", "ps1"
    )

    /** folder names that belong to the content itself and are never stripped as archive root */
    val MPS_CONTENT = setOf("bin", "lib", "plugins", "languages", "license")
    val JBR_CONTENT = setOf("bin", "lib", "conf", "Contents", "legal")

    private const val PLATFORM_PLUGINS = "platform-plugins"

    /**
     * Moves the content of a single top-level directory one level up; archives without one (e.g. Nexus MPS zips)
     * or whose single directory is part of the content ([contentNames]) are left untouched.
     */
    fun stripSingleTopLevelDirectory(dir: File, contentNames: Set<String>) {
        val entries = dir.listFiles().orEmpty()
        val root = entries.singleOrNull()?.takeIf { it.isDirectory && it.name !in contentNames } ?: return
        val tmp = File(dir, ".strip-${System.nanoTime()}")
        check(root.renameTo(tmp)) { "Unable to move $root" }
        tmp.listFiles().orEmpty().forEach { child ->
            check(child.renameTo(File(dir, child.name))) { "Unable to move $child" }
        }
        check(tmp.delete()) { "Unable to delete $tmp" }
    }

    /**
     * Applies the OS specific layout of the generic zip in place: files of `bin/<os>`, `bin/<os>/<arch>` and
     * `bin/<os>-<arch>` (2026.2 and later: `bin/linux-aarch64`) into `bin`, files of `lib/jna/<arch>` into `lib/jna`,
     * and the macOS bundle skeleton (`bin/mac/Contents`) into the MPS home.
     *
     * @param home MPS home, i.e. `distributionRoot/platform.homePath`
     */
    fun applyLayout(home: File, platform: Platform) {
        val bin = File(home, "bin")
        overlayFiles(File(bin, platform.distFolder), bin)
        overlayFiles(File(bin, "${platform.distFolder}/${platform.arch.mpsName}"), bin)
        overlayFiles(File(bin, "${platform.distFolder}-${platform.arch.mpsName}"), bin)
        overlayFiles(File(home, "lib/jna/${platform.arch.mpsName}"), File(home, "lib/jna"))

        val bundleSkeleton = File(bin, "${platform.distFolder}/Contents")
        if (platform.os == OS.MAC && bundleSkeleton.isDirectory) {
            bundleSkeleton.listFiles().orEmpty().forEach { it.copyRecursively(File(home, it.name), overwrite = true) }
            val archLauncher = File(home, "MacOS/mps-${platform.arch.macLauncherSuffix}")
            if (archLauncher.isFile) archLauncher.copyTo(File(home, platform.nativeLauncher), overwrite = true)
        }
    }

    /**
     * Newer generic zips (2026.2 and later) contain the native bundled plugins (`jcef-plugin`, `terminal`) for Linux x64
     * in `plugins/` and the variants of all platforms in `platform-plugins/<platform>.tar`. Replaces the plugins with
     * the host variant and removes `platform-plugins/` (about 1.7 GB).
     *
     * @return a warning if the zip has no variant for the host; the Linux x64 plugins then stay
     */
    fun installPlatformPlugins(home: File, platform: Platform): String? {
        val variants = File(home, PLATFORM_PLUGINS)
        if (!variants.isDirectory) return null
        val archive = File(home, platform.platformPluginsArchive)
        val warning = if (archive.isFile) {
            val plugins = File(home, "plugins")
            val unpacked = File(plugins, ".platform-${System.nanoTime()}")
            Archives.untar(archive, unpacked)
            unpacked.listFiles().orEmpty().forEach { plugin ->
                val target = File(plugins, plugin.name)
                if (target.exists() && !target.deleteRecursively()) throw IOException("Unable to replace $target")
                if (!plugin.renameTo(target)) throw IOException("Unable to move $plugin to $target")
            }
            unpacked.delete()
            null
        } else {
            "No ${platform.platformPluginsArchive} for ${platform.jbrClassifier}; the bundled plugins for Linux x64 " +
                "stay (JCEF and the terminal may not work)"
        }
        if (!variants.deleteRecursively()) throw IOException("Unable to delete $variants")
        return warning
    }

    /** sets the executable bit on launchers and native helpers in `bin/` and `MacOS/`; no-op on Windows file systems */
    fun setExecutableBits(home: File) {
        listOf("bin", "MacOS").map { File(home, it) }.filter { it.isDirectory }.forEach { dir ->
            dir.listFiles().orEmpty()
                .filter { it.isFile && it.extension.lowercase() !in NON_EXECUTABLE_EXTENSIONS }
                .forEach { it.setExecutable(true, false) }
        }
    }

    /** java home inside a prepared JBR folder */
    fun javaHome(jbrRoot: File, platform: Platform): File = File(jbrRoot, platform.javaHome).normalize()

    /** checks an MPS home; the JBR is prepared and checked separately ([validateJbr]) */
    fun validate(home: File, platform: Platform): ValidationResult {
        val errors = mutableListOf<String>()
        val warnings = mutableListOf<String>()

        if (!File(home, platform.scriptLauncher).isFile) errors += "Launcher ${platform.scriptLauncher} is missing"

        // MPS 2022.2 ships no lib/jna; JNA then extracts its native library from the jar
        val jna = File(home, "lib/jna")
        if (jna.listFiles().orEmpty().none { it.isFile && "jnidispatch" in it.name }) {
            warnings += "No JNA native library in lib/jna; JNA falls back to the library inside its jar"
        }
        return ValidationResult(errors, warnings)
    }

    fun validateJbr(jbrRoot: File, platform: Platform): ValidationResult {
        val java = File(javaHome(jbrRoot, platform), platform.javaExecutable)
        return ValidationResult(if (java.isFile) emptyList() else listOf("Java executable ${java.relativeTo(jbrRoot)} is missing"), emptyList())
    }

    /**
     * Native launcher if the binary exists and `product-info.json` has a launch record for the platform;
     * otherwise the script launcher. The descriptor is never modified.
     */
    fun selectLauncher(home: File, platform: Platform): Launcher {
        val native = File(home, platform.nativeLauncher)
        val descriptor = File(home, platform.productInfo)
        if (native.isFile && descriptor.isFile && hasLaunchRecord(descriptor, platform)) {
            return Launcher(Launcher.Kind.NATIVE, platform.nativeLauncher)
        }
        return Launcher(Launcher.Kind.SCRIPT, platform.scriptLauncher)
    }

    private fun hasLaunchRecord(descriptor: File, platform: Platform): Boolean {
        val json = runCatching { MiniJson.parse(descriptor.readText()) as? Map<*, *> }.getOrNull() ?: return false
        val records = json["launch"] as? List<*> ?: return false
        // the native launcher rejects descriptors with more or less than one launch record
        val record = records.singleOrNull() as? Map<*, *> ?: return false
        return (record["os"] as? String).equals(platform.productInfoOs, ignoreCase = true) &&
            record["arch"] == platform.arch.mpsName
    }

    /** copies the files (not subdirectories) of [source] into [target] */
    private fun overlayFiles(source: File, target: File) {
        if (!source.isDirectory) return
        source.listFiles().orEmpty().filter { it.isFile }.forEach { it.copyTo(File(target, it.name), overwrite = true) }
    }
}

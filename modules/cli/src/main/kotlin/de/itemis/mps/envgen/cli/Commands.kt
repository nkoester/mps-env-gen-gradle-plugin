package de.itemis.mps.envgen.cli

import com.github.ajalt.clikt.completion.CompletionCandidates
import com.github.ajalt.clikt.completion.CompletionCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.CoreCliktCommand
import com.github.ajalt.clikt.core.CoreNoOpCliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.core.context
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.output.PlaintextHelpFormatter
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.versionOption
import com.github.ajalt.clikt.parameters.types.file
import com.github.ajalt.clikt.sources.PropertiesValueSource
import de.itemis.mps.envgen.OS
import de.itemis.mps.envgen.distribution.DistributionPreparer
import de.itemis.mps.envgen.distribution.MpsVersion
import de.itemis.mps.envgen.distribution.Platform
import de.itemis.mps.envgen.environment.EnvironmentGenerator
import de.itemis.mps.envgen.environment.EnvironmentMetadata
import de.itemis.mps.envgen.environment.EnvironmentPart
import de.itemis.mps.envgen.environment.EnvironmentSpec
import de.itemis.mps.envgen.environment.MpsOrigin
import de.itemis.mps.envgen.environment.Ports
import de.itemis.mps.envgen.environment.StoredEnvironment
import de.itemis.mps.envgen.plugins.InstalledPlugin
import de.itemis.mps.envgen.plugins.PluginInstallationException
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

class MpsEnvGenCommand(services: CliServices = CliServices()) : CoreNoOpCliktCommand(name = "mps-env-gen") {

    override fun help(context: Context) =
        "Creates and maintains isolated MPS environments. Each environment is self-contained and started via its own start script."

    override fun helpEpilog(context: Context) = """
        Examples:
          mps-env-gen create 2025.1.4 --temp --start           throw-away environment, started right away
          mps-env-gen create 2025.1.4 --project ./mps-project  environment for a project in ./.mpsconfig/2025.1.4
          mps-env-gen create /opt/MPS-2025.1.4 --name review   use an installed MPS
          mps-env-gen create prerelease --temp                 newest prerelease build, e.g. prerelease-263.8311.516
          mps-env-gen copy 2025.1.4 try-2026.1 --mps 2026.1    same settings and plugins, other MPS version
          mps-env-gen refresh 2025.1.4 --start -d              start again, with debugging this time
          mps-env-gen refresh 2025.1.4 --xmx 6g                apply a setting to an existing environment
          mps-env-gen init-defaults                            template for defaults of create, e.g. installs=/vol/mps

        MPS versions are taken from --installs (or ${'$'}MPS_ENV_GEN_INSTALLS) if present there, otherwise downloaded.
        Prerelease builds: prerelease-<build> (e.g. prerelease-263.8311.479), or prerelease for the newest one.
        Without the tool, start an environment with its startMPS_<OS>_<name> script (add -d for debugging).
    """.trimIndent()

    init {
        versionOption(CliVersion.value, names = setOf("-V", "--version"))
        subcommands(
            CreateCommand(services), CopyCommand(services), RenameCommand(services), RefreshCommand(services),
            InitDefaultsCommand(services),
            CompletionCommand(
                name = "completion",
                help = "Print a tab completion script, e.g. 'source <(mps-env-gen completion bash)' in ~/.bashrc",
            ),
        )
        context { helpFormatter = { PlaintextHelpFormatter(it, showDefaultValues = true) } }
    }
}

/** shared by all commands working on environments */
abstract class EnvironmentCommand(name: String, protected val services: CliServices) : CoreCliktCommand(name) {

    protected val target by option("-T", "--target", envvar = "MPS_ENV_GEN_TARGET",
        help = "folder of the environments; bare environment names are looked up here")
        .file(canBeFile = false).default(File(".mpsconfig"))
    protected val output by OutputOptions()

    protected val targetPath: File get() = target.absoluteFile.normalize()

    protected fun info(message: String) = echo(message)
    protected fun verbose(message: String) {
        if (output.verbose) echo(message)
    }
    protected fun warn(message: String) = echo("Warning: $message", err = true)

    /** set if a plugin of uncertain compatibility could not be asked about */
    private var uncertainPluginRefused = false

    protected fun generator() = EnvironmentGenerator(
        lifecycle = ::verbose, info = ::verbose, error = { echo(it, err = true) }, warn = ::warn,
        overwriteHint = "use 'mps-env-gen refresh <env> --reset-settings' or the setting's option on refresh",
        acceptUncertainPlugin = { message ->
            services.confirm("$message\nInstall anyway? [y/N] ") ?: false.also { uncertainPluginRefused = true }
        },
    )

    /** generates via [generator]; plugin problems are reported like other failures, without a stack trace */
    protected fun generate(
        spec: EnvironmentSpec,
        history: String,
        overwrite: Set<EnvironmentPart> = emptySet(),
        installedPlugins: List<InstalledPlugin>? = null,
        reinstallPlugins: Boolean = false,
    ) {
        try {
            generator().generate(spec, overwrite = overwrite, history = history, installedPlugins = installedPlugins, reinstallPlugins = reinstallPlugins)
        } catch (e: PluginInstallationException) {
            val hint = if (uncertainPluginRefused) " Without a terminal to ask, use --plugin-compatible <name> to install it anyway." else ""
            throw failure("${e.message}$hint")
        }
    }

    /** plugins cannot be replaced while MPS runs from the environment */
    protected fun checkNotRunning(dir: File, what: String) {
        val locks = listOf("mps/config", "mps/system").flatMap { d -> LOCK_FILES.map { File(dir, "$d/$it") } }.filter(::isHeld)
        if (locks.isNotEmpty()) throw failure("MPS is running from $dir (${locks.joinToString()} locked); close it to $what")
    }

    /** `<env>`: path to an environment (or its start script); a bare name is looked up in --target */
    protected fun locate(env: String): File {
        val path = File(env).absoluteFile.normalize()
        val candidates = listOfNotNull(
            path.takeIf { it.isDirectory },
            path.parentFile?.takeIf { path.isFile },
            File(targetPath, env).takeIf { !env.contains('/') && !env.contains('\\') },
        )
        return candidates.firstOrNull(EnvironmentMetadata::isEnvironment)
            ?: throw UsageError("'$env' is not an environment (looked for ${candidates.joinToString(", ").ifEmpty { path.path }})")
    }

    protected fun read(environmentDir: File): StoredEnvironment =
        EnvironmentMetadata.read(environmentDir, placeholderSpec(environmentDir))
            ?: throw failure("$environmentDir has no ${EnvironmentMetadata.FILE_NAME}; it was generated by an older version. Recreate it with 'mps-env-gen create'.")

    protected fun checkNewName(parent: File, name: String): File {
        if (name.isBlank() || name.contains('/') || name.contains('\\')) throw UsageError("Invalid environment name '$name'")
        if (Platform.isReservedEnvironmentName(name)) throw UsageError("Environment name '$name' is reserved for prepared MPS distributions (mps-<version>-<OS>, jbr-<version>-<classifier>)")
        val dir = File(parent, name)
        if (dir.exists()) throw failure("$dir exists already; use 'mps-env-gen refresh $dir' or another name")
        return dir
    }

    /** hints the start scripts print; the scripts must work without this tool, the hints only help to repair */
    protected fun withHints(spec: EnvironmentSpec): EnvironmentSpec = spec.copy(
        missingMpsHint = when (spec.mpsOrigin) {
            MpsOrigin.NEXUS -> "Prepare it again via: mps-env-gen refresh ${spec.environmentDir}"
            else -> "Point the environment to another MPS via: mps-env-gen refresh ${spec.environmentDir} --mps <version|path>"
        },
        missingJavaHint = when {
            spec.javaHome != null && DistributionPreparer.isPrepared(spec.javaHome!!) ->
                "Prepare it again via: mps-env-gen refresh ${spec.environmentDir}"
            else -> "Point the environment to another Java via: mps-env-gen refresh ${spec.environmentDir} --java-home <path>"
        },
        pluginRestoreHint = "mps-env-gen refresh ${spec.environmentDir}",
        generatorVersion = CliVersion.value,
    )

    /** runs the start script for --start; the environment does not depend on this tool to start */
    protected fun startIfRequested(spec: EnvironmentSpec, args: List<String>?) {
        args ?: return
        val script = File(spec.environmentDir, EnvironmentGenerator.startScriptName(OS.current, spec.environmentName))
        info("")
        info("Starting ${spec.environmentName} ...")
        val exitCode = services.runScript(script, args)
        if (exitCode != 0) throw ProgramResult(exitCode)
    }

    /** always tells how to start the environment and copies the command to the clipboard */
    protected fun printStart(spec: EnvironmentSpec, verb: String) {
        val stored = EnvironmentMetadata.read(spec.environmentDir, spec)
        val script = File(spec.environmentDir, EnvironmentGenerator.startScriptName(OS.current, spec.environmentName))
        val details = listOfNotNull(
            "path" to spec.environmentDir.path,
            "created" to (stored?.created ?: "?"),
            "MPS" to "${spec.mpsSource} (${spec.mpsOrigin.name.lowercase()}" +
                (if (spec.mpsSource.startsWith(MpsVersion.PRERELEASE_PREFIX)) ", prerelease build)" else ")"),
            spec.jbrVersion?.let { "JBR" to it },
            "debugging" to if (spec.debug) "on, port ${spec.debugPort}" else "off (start script: -d)",
            spec.httpPort?.let { "http port" to "$it (fixed)" },
        )
        val width = details.maxOf { it.first.length }
        info("Environment '${spec.environmentName}' $verb")
        details.forEach { (key, value) -> info("  ${key.padEnd(width)}  $value") }
        info("")

        val copied = output.copy && services.clipboard(script.path)
        if (output.copy && !copied) verbose("No clipboard tool found (wl-copy, xclip, xsel, pbcopy or clip.exe)")
        info(if (copied) "Start it with (copied to the clipboard):" else "Start it with:")
        info("  $script")
    }

    private fun placeholderSpec(environmentDir: File) = EnvironmentSpec(
        targetPath = environmentDir.parentFile, environmentName = environmentDir.name, os = listOf(OS.current),
        mpsPath = File(""), missingMpsHint = "", generatorVersion = CliVersion.value,
    )
}

class CreateCommand(services: CliServices) : EnvironmentCommand("create", services) {

    override fun help(context: Context) =
        "Create a new environment for <mps> (version, e.g. 2025.1.4, prerelease build, or path to an installation)."

    override fun helpEpilog(context: Context) = """
        Examples:
          mps-env-gen create 2025.1.4 --temp --start
          mps-env-gen create 2025.1.4 --installs /vol/mps --project ./mps-project --theme dark
          mps-env-gen create MPS-2022.2.4-linux --installs /vol/mps --name legacy
          mps-env-gen create /opt/MPS-2025.1.4 --xmx 6g --vm-option=-Dmy.option=1
          mps-env-gen create prerelease-263.8311.479 --project ./mps-project
          mps-env-gen create prerelease --temp --start
    """.trimIndent()

    private val mps by argument(
        "mps",
        help = "MPS version, prerelease-<build>, prerelease (newest build), folder name in --installs, or path to an MPS installation",
        completionCandidates = INSTALLS_COMPLETION)
    private val name by option("-n", "--name", help = "environment name (default: MPS version; with --temp plus date and time)")
    private val temp by option("-t", "--temp", help = "throw-away environment below \$TMPDIR/mps-env-gen").flag()
    private val source by MpsSourceOptions()
    private val settings by SettingsOptions()
    private val pluginOptions by PluginOptions()
    private val startOptions by StartOptions()

    init {
        // defaults only for create: copy/refresh start from the stored settings of an environment
        context {
            valueSource = PropertiesValueSource.from(services.defaultsFile(), getKey = DEFAULTS_KEY)
        }
    }

    override fun run() {
        // checked before anything is written
        val startArgs = startOptions.scriptArguments()
        val parent = if (temp) services.tempDir().absoluteFile else targetPath
        val resolver = MpsResolver(source, services, ::info, ::verbose, ::warn)
        // the newest prerelease build names the environment; resolved before anything is downloaded
        val concreteMps = resolver.concrete(mps, parent)
        // checked before resolving, which may download MPS
        val baseName = name ?: File(concreteMps).takeIf { it.exists() && !concreteMps.startsWith(MpsVersion.PRERELEASE_PREFIX) }
            ?.absoluteFile?.normalize()?.name ?: concreteMps
        val envName = if (temp && name == null) "$baseName-${LocalDateTime.now().format(TIMESTAMP)}" else baseName
        val dir = checkNewName(parent, envName)
        val plugins = pluginOptions.applyTo(emptyList())
        val resolved = resolver.resolve(concreteMps, parent)

        val defaults = EnvironmentSpec(
            targetPath = parent, environmentName = envName, os = listOf(OS.current),
            mpsPath = resolved.home, javaHome = resolved.javaHome,
            mpsOrigin = resolved.origin, mpsSource = resolved.source, jbrVersion = resolved.jbrVersion, jbrExplicit = resolved.jbrExplicit,
            debugPort = Ports.DEBUG_BASE, missingMpsHint = "", generatorVersion = CliVersion.value, plugins = plugins,
        )
        val (spec, _) = settings.applyTo(defaults, Ports.usedBySiblings(parent), reallocatePorts = true)
        generate(withHints(spec), history = "created", reinstallPlugins = pluginOptions.reinstall)
        printStart(withHints(spec).also { check(it.environmentDir == dir) }, "created")
        startIfRequested(spec, startArgs)
    }

    companion object {
        val TIMESTAMP: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")
    }
}

class CopyCommand(services: CliServices) : EnvironmentCommand("copy", services) {

    override fun help(context: Context) =
        "Copy an environment (settings, plugins; not caches) to <new-name>, next to it or --into another folder."

    override fun helpEpilog(context: Context) = """
        Examples:
          mps-env-gen copy 2025.1.4 experiment                                next to the source, new ports
          mps-env-gen copy 2025.1.4 try-2026.1 --mps 2026.1 --start           same settings, other MPS version
          mps-env-gen copy .mpsconfig/main scratch --into /tmp --with-caches  into another folder, with caches
    """.trimIndent()

    private val env by argument("env", help = "environment path or name")
    private val newName by argument("new-name")
    private val into by option("-l", "--into", help = "folder for the copy (default: next to the source)").file(canBeFile = false)
    private val mps by option("-m", "--mps", help = "use another MPS (version, prerelease-<build>, prerelease, folder name in --installs, or path) for the copy",
        completionCandidates = INSTALLS_COMPLETION)
    private val withCaches by option("-w", "--with-caches", help = "also copy caches and logs").flag()
    private val source by MpsSourceOptions()
    private val settings by SettingsOptions()
    private val pluginOptions by PluginOptions()
    private val removePlugins by option("--remove-plugin", metavar = "NAME", help = "do not take this plugin along; repeatable").multiple()
    private val noPlugins by option("--no-plugins", help = "take none of the plugins installed by mps-env-gen along").flag()
    private val startOptions by StartOptions()

    override fun run() {
        // checked before anything is written
        val startArgs = startOptions.scriptArguments()
        val from = locate(env)
        val stored = read(from)
        val parent = (into ?: from.parentFile).absoluteFile.normalize()
        val dir = checkNewName(parent, newName)

        val plugins = pluginOptions.applyTo(stored.spec.plugins, removePlugins, noPlugins)
        var spec = stored.spec.copy(targetPath = parent, environmentName = newName, plugins = plugins)
        mps?.let { spec = spec.withMps(MpsResolver(source, services, ::info, ::verbose, ::warn).resolve(it, parent)) }

        val folders = listOf("mps/config", "mps/plugins") + if (withCaches) listOf("mps/system", "mps/log", "mps/scratch") else emptyList()
        // user owned files are taken over as they are; idea.properties then gets the paths of the copy
        listOf("mps/mps64.vmoptions", "mps/idea.properties").map { File(from, it) }.filter { it.isFile }.forEach {
            it.copyTo(File(dir, it.relativeTo(from).path), overwrite = true)
        }
        folders.map { File(from, it) }.filter { it.isDirectory }.forEach { folder ->
            folder.walkTopDown().filter { it.isFile && it.name !in LOCK_FILES }.forEach {
                it.copyTo(File(dir, it.relativeTo(from).path), overwrite = true)
            }
        }

        // the source keeps its ports, so the copy gets new ones unless given
        val (applied, parts) = settings.applyTo(spec, Ports.usedBySiblings(parent), reallocatePorts = true)
        // the copied plugin folders are the source's managed ones
        generate(withHints(applied), history = "copied from $from", overwrite = parts, installedPlugins = stored.plugins,
            reinstallPlugins = pluginOptions.reinstall)
        printStart(withHints(applied), "copied")
        startIfRequested(applied, startArgs)
    }
}

class RenameCommand(services: CliServices) : EnvironmentCommand("rename", services) {

    override fun help(context: Context) = "Rename an environment in place; caches and settings are kept."

    override fun helpEpilog(context: Context) = """
        Examples:
          mps-env-gen rename 2025.1.4 main
          mps-env-gen rename /tmp/mps-env-gen/2025.1.4-20261029-104450 keep-me
    """.trimIndent()

    private val env by argument("env", help = "environment path or name")
    private val newName by argument("new-name")
    private val force by option("-f", "--force", help = "rename even if MPS seems to be running (stale lock files)").flag()

    override fun run() {
        val from = locate(env)
        val stored = read(from)
        val locks = listOf("mps/config", "mps/system").flatMap { dir -> LOCK_FILES.map { File(from, "$dir/$it") } }.filter(::isHeld)
        if (locks.isNotEmpty() && !force) {
            throw failure("MPS is running from $from (${locks.joinToString()} locked); close it or use --force")
        }
        val dir = checkNewName(from.parentFile, newName)
        Files.move(from.toPath(), dir.toPath())

        val spec = withHints(stored.spec.copy(environmentName = newName))
        generate(spec, history = "renamed from ${from.name}")
        printStart(spec, "renamed")
    }
}

class RefreshCommand(services: CliServices) : EnvironmentCommand("refresh", services) {

    override fun help(context: Context) =
        "Rewrite the start scripts and generated files of an environment, e.g. after moving it or to change settings."

    override fun helpEpilog(context: Context) = """
        Settings files that MPS or you may have changed are kept unless --reset-settings or the setting's option is given.

        Examples:
          mps-env-gen refresh main                        after moving the environment
          mps-env-gen refresh main --start=tmuxLA -d      start in tmux with log window and debugging
          mps-env-gen refresh main --xmx 6g --theme dark  apply settings (previous files in .backup/)
          mps-env-gen refresh main --mps 2026.1           switch the MPS version
          mps-env-gen refresh main --reset-settings       back to the generated defaults
    """.trimIndent()

    private val env by argument("env", help = "environment path or name")
    private val mps by option("-m", "--mps", help = "switch to another MPS (version, prerelease-<build>, prerelease, folder name in --installs, or path)",
        completionCandidates = INSTALLS_COMPLETION)
    private val resetSettings by option("-R", "--reset-settings",
        help = "rewrite vmoptions, idea.properties and the MPS option files with the stored or given settings " +
            "(otherwise they are kept, as they may contain changes made in MPS; backup in .backup/)").flag()
    private val source by MpsSourceOptions()
    private val settings by SettingsOptions()
    private val pluginOptions by PluginOptions()
    private val removePlugins by option("--remove-plugin", metavar = "NAME", help = "remove a plugin installed by mps-env-gen; repeatable").multiple()
    private val noPlugins by option("--no-plugins", help = "remove all plugins installed by mps-env-gen").flag()
    private val startOptions by StartOptions()

    override fun run() {
        // checked before anything is written
        val startArgs = startOptions.scriptArguments()
        val dir = locate(env)
        val stored = read(dir)
        val plugins = pluginOptions.applyTo(stored.spec.plugins, removePlugins, noPlugins)
        if (plugins != stored.spec.plugins || pluginOptions.reinstall) checkNotRunning(dir, "change its plugins")
        // the location wins over what is stored: the environment may have been moved
        var spec = stored.spec.copy(targetPath = dir.parentFile, environmentName = dir.name, plugins = plugins)
        // an MPS prepared in the target folder (--mps-in-target) stays there, also after moving the environment
        val mpsWasInTarget = stored.spec.mpsPath.absoluteFile.normalize().startsWith(stored.spec.targetPath.absoluteFile.normalize())
        val resolver = MpsResolver(source, services, ::info, ::verbose, ::warn)

        // a JBR chosen by the user is kept, a default one follows the MPS version
        val explicitJbr = source.jbrVersion ?: spec.jbrVersion?.takeIf { spec.jbrExplicit }
        spec = when {
            mps != null -> spec.withMps(resolver.resolve(mps!!, spec.targetPath, explicitJbr))
            spec.mpsOrigin == MpsOrigin.NEXUS -> {
                val inTarget = source.mpsInTarget || mpsWasInTarget
                val prepared = resolver.prepared(MpsVersion.parse(spec.mpsSource), spec.targetPath, inTarget)
                val jbr = resolver.jbr(prepared, spec.targetPath, explicitJbr, inTarget)
                // a prepared JBR is replaced, a Java home of the user kept
                val javaHome = spec.javaHome?.takeUnless { DistributionPreparer.isPrepared(it) } ?: jbr.javaHome
                spec.copy(mpsPath = prepared.home, javaHome = javaHome, jbrVersion = jbr.version.toString(), jbrExplicit = explicitJbr != null)
            }
            else -> spec.also { if (!it.mpsPath.isDirectory) warn("MPS ${it.mpsPath} does not exist; use --mps to point to another one") }
        }

        val (applied, parts) = settings.applyTo(spec, Ports.usedBySiblings(spec.targetPath, exclude = dir), reallocatePorts = false)
        val overwrite = if (resetSettings) EnvironmentPart.USER_OWNED else parts
        generate(withHints(applied), history = "refreshed", overwrite = overwrite, reinstallPlugins = pluginOptions.reinstall)
        printStart(withHints(applied), "refreshed")
        startIfRequested(applied, startArgs)
    }
}

/** a prepared JBR is replaced (or dropped for an MPS without one); a Java home of the user is kept */
private fun EnvironmentSpec.withMps(resolved: ResolvedMps) = copy(
    mpsPath = resolved.home, javaHome = resolved.javaHome ?: javaHome?.takeUnless { DistributionPreparer.isPrepared(it) },
    mpsOrigin = resolved.origin, mpsSource = resolved.source, jbrVersion = resolved.jbrVersion, jbrExplicit = resolved.jbrExplicit,
)

/** lock files of IntelliJ in the config and system folders (`port.lock` since 2020.x, `.lock` before); they stay after exit */
private val LOCK_FILES = setOf("port.lock", ".lock")

/** a running MPS holds a file lock on its lock files; their mere existence says nothing */
internal fun isHeld(file: File): Boolean {
    if (!file.isFile) return false
    return try {
        RandomAccessFile(file, "rw").use { raf -> raf.channel.tryLock()?.let { it.release(); false } ?: true }
    } catch (e: OverlappingFileLockException) {
        true
    } catch (e: IOException) {
        false
    }
}

/**
 * tab completion of `<mps>`: the versions of the MPS installations in the folder given by --installs on the command
 * line, else by the environment (`MPS-2026.1-linux` completes as `2026.1`, which create resolves to that folder);
 * without one the packaged Nexus versions ([PackagedMpsVersions]), so no network call. Folders without a version
 * in their name are not offered. Paths (words with '/') complete as folders. Globs instead of `ls`, which may be aliased.
 */
private val INSTALLS_COMPLETION = CompletionCandidates.Custom { shell ->
    val versions = PackagedMpsVersions.all.joinToString(" ")
    when (shell) {
        // Clikt calls this via 'compgen -F', which sets COMP_CWORD to -1 (the last word, wrong with words after the
        // cursor); the word at the cursor is the caller's local 'word', visible through bash's dynamic scoping
        CompletionCandidates.Custom.ShellType.BASH -> """
            local cur="${'$'}{word-${'$'}{COMP_WORDS[COMP_CWORD]}}" dir="${'$'}{MPS_ENV_GEN_INSTALLS:-${'$'}{MPS_BASE_PATH:-}}" entry i version
            # a whole version in a folder name, as LocalMpsLocator matches it
            local re='(^|[^0-9.])([0-9]{4}\.[0-9]+(\.[0-9]+)?(-(EAP|RC)[0-9]*)?)([^0-9.]|${'$'})'
            local prerelease='prerelease-[0-9]{3}\.[0-9]+(\.[0-9]+)?'
            local -a names=()
            if [[ "${'$'}{cur}" == */* ]]; then
                COMPREPLY=(${'$'}(compgen -d -- "${'$'}{cur}"))
                return
            fi
            # bash splits --installs=X into three words
            for (( i = 1; i < ${'$'}{#COMP_WORDS[@]}; i++ )); do
                if [[ "${'$'}{COMP_WORDS[i]}" == "--installs" ]]; then
                    dir="${'$'}{COMP_WORDS[i+1]}"
                    [[ "${'$'}{dir}" == "=" ]] && dir="${'$'}{COMP_WORDS[i+2]}"
                fi
            done
            dir="${'$'}{dir/#\~/${'$'}HOME}"
            if [[ -n "${'$'}{dir}" ]]; then
                for entry in "${'$'}{dir}"/*/; do
                    # MPS installations only, as accepted by create
                    [[ -d "${'$'}{entry}bin" || -d "${'$'}{entry}Contents/bin" ]] || continue
                    entry="${'$'}{entry%/}"
                    if [[ "${'$'}{entry##*/}" =~ ${'$'}prerelease ]]; then
                        version="${'$'}{BASH_REMATCH[0]}"
                    elif [[ "${'$'}{entry##*/}" =~ ${'$'}re ]]; then
                        version="${'$'}{BASH_REMATCH[2]}"
                    else
                        continue
                    fi
                    # e.g. linux and mac installations of one version
                    [[ " ${'$'}{names[*]} " == *" ${'$'}{version} "* ]] || names+=("${'$'}{version}")
                done
            else
                # no installations folder: versions downloadable from Nexus, packaged with the tool
                names=($versions)
            fi
            # the newest prerelease build, resolved on use
            names+=(prerelease)
            COMPREPLY=(${'$'}(compgen -W "${'$'}{names[*]}" -- "${'$'}{cur}"))
        """.trimIndent()
        // fish: installations from the environment, else the packaged versions
        CompletionCandidates.Custom.ShellType.FISH ->
            "\"(if set -q MPS_ENV_GEN_INSTALLS; or set -q MPS_BASE_PATH; " +
                "for d in \$MPS_ENV_GEN_INSTALLS/*/bin/ \$MPS_BASE_PATH/*/bin/; " +
                "string match -rg '(?:^|[^0-9.])(\\d{4}\\.\\d+(?:\\.\\d+)?(?:-(?:EAP|RC)\\d*)?)(?:[^0-9.]|\$)' (basename (dirname \$d)); " +
                "string match -r 'prerelease-\\d{3}\\.\\d+(?:\\.\\d+)?' (basename (dirname \$d)); " +
                "end 2>/dev/null | sort -u; " +
                "else; string split ' ' '$versions'; end; echo prerelease)\""
    }
}

/** MPS versions on Nexus as of the last `./gradlew :cli:updateMpsVersions`, oldest first */
internal object PackagedMpsVersions {
    val all: List<String> by lazy {
        PackagedMpsVersions::class.java.getResource("/mps-versions.txt")?.readText().orEmpty()
            .lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
    }
}

/** a problem with the state on disk, not with the arguments: reported without usage help */
internal fun failure(message: String) = CliktError(message, statusCode = 1)

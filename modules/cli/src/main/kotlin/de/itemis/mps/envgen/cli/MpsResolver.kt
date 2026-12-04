package de.itemis.mps.envgen.cli

import com.github.ajalt.clikt.core.UsageError
import de.itemis.mps.envgen.OS
import de.itemis.mps.envgen.distributionsDir
import de.itemis.mps.envgen.distribution.DistributionPreparationException
import de.itemis.mps.envgen.distribution.DistributionPreparer
import de.itemis.mps.envgen.distribution.JbrVersion
import de.itemis.mps.envgen.distribution.JbrResolutionException
import de.itemis.mps.envgen.distribution.MpsVersion
import de.itemis.mps.envgen.distribution.Platform
import de.itemis.mps.envgen.distribution.PreparedDistribution
import de.itemis.mps.envgen.distribution.PreparedJbr
import de.itemis.mps.envgen.distribution.resolveJbr
import de.itemis.mps.envgen.environment.MpsBuild
import de.itemis.mps.envgen.environment.MpsOrigin
import java.io.File

/** [jbrExplicit]: [jbrVersion] was chosen by the user (--jbr-version), not the default of the MPS version */
data class ResolvedMps(
    val home: File, val javaHome: File?, val origin: MpsOrigin, val source: String, val jbrVersion: String?, val jbrExplicit: Boolean = false,
)

/** turns `<mps>` (version or path) into an MPS home: explicit path, local installation, or prepared from Nexus */
class MpsResolver(
    private val options: MpsSourceOptions,
    private val services: CliServices,
    private val info: (String) -> Unit,
    private val verbose: (String) -> Unit,
    private val warn: (String) -> Unit,
) {

    /**
     * MPS from Nexus is prepared in the cache (`<cache>/distributions/mps-<version>-<OS>`), its JBR next to it
     * (`jbr-<version>-<classifier>`), both shared by all environments; with --mps-in-target in [environmentParent],
     * the folder of the environment. [explicitJbr] replaces the default JBR of the MPS version.
     */
    fun resolve(mpsArgument: String, environmentParent: File, explicitJbr: String? = options.jbrVersion): ResolvedMps {
        val mps = concrete(mpsArgument, environmentParent)
        val path = File(mps)
        if (path.exists() && !mps.startsWith(MpsVersion.PRERELEASE_PREFIX)) {
            if (!path.isDirectory) throw UsageError("MPS path '$mps' is not a directory")
            val home = path.absoluteFile.normalize()
            return ResolvedMps(home, null, MpsOrigin.PATH, home.path, null)
        }
        val installs = installs()
        installs?.let { LocalMpsLocator.byName(it, mps) }?.let {
            (runCatching { MpsVersion.parse(mps) }.getOrNull() as? MpsVersion.Prerelease)?.let { version -> checkBuild(it, version) }
            info("Using local MPS installation $it")
            return ResolvedMps(it.absoluteFile.normalize(), null, MpsOrigin.LOCAL, mps, null)
        }
        val version = runCatching { MpsVersion.parse(mps) }.getOrElse {
            throw UsageError(
                "'$mps' is neither an existing MPS path, a folder in ${installs ?: "--installs"}, nor an MPS version like " +
                    "2025.1.4, ${MpsVersion.PRERELEASE_PREFIX}263.8311.479 or ${MpsVersion.LATEST_PRERELEASE}" +
                    (it.message?.takeIf { m -> "Write it as" in m || "'${MpsVersion.LATEST_PRERELEASE}'" in m }?.let { m -> ". $m" } ?: "")
            )
        }
        installs?.let { base ->
            LocalMpsLocator.find(base, version, OS.current)?.let {
                checkBuild(it, version)
                info("Using local MPS installation $it")
                return ResolvedMps(it, null, MpsOrigin.LOCAL, version.toString(), null)
            }
            verbose("No MPS $version in $base")
        }
        // with --no-download, prepared() and jbr() reuse what is prepared and refuse to download
        val prepared = prepared(version, environmentParent)
        val jbr = jbr(prepared, environmentParent, explicitJbr)
        return ResolvedMps(prepared.home, jbr.javaHome, MpsOrigin.NEXUS, version.toString(), jbr.version.toString(), explicitJbr != null)
    }

    /**
     * [mps] with `prerelease` replaced by the newest prerelease build (`prerelease-<build>`): from Nexus, with
     * --no-download the newest one prepared or in the installations folder. Anything else is returned as is.
     */
    fun concrete(mps: String, environmentParent: File): String {
        // the keyword wins over a folder of that name; ./prerelease is a path
        if (!MpsVersion.isLatestPrerelease(mps)) return mps
        val newest = if (options.noDownload) {
            val prepared = distributionsTarget(environmentParent, options.mpsInTarget).listFiles().orEmpty()
                .mapNotNull { DistributionPreparer.read(it)?.takeIf { d -> d.platform == Platform.current }?.mpsVersion }
            val local = installs()?.let { LocalMpsLocator.prereleases(it) }.orEmpty()
            (prepared + local).filterIsInstance<MpsVersion.Prerelease>().maxOrNull()
                ?: throw failure("No prerelease build prepared or in ${installs() ?: "--installs"}, and --no-download is set")
        } else {
            MpsVersion.newestPrerelease(source.prereleaseBuilds())
                ?: throw failure("No prerelease build published at ${options.repository} (com.jetbrains.mps:mps-prerelease)")
        }
        info("Newest prerelease build: $newest")
        return newest.toString()
    }

    /** a folder named after a prerelease build must hold that build */
    private fun checkBuild(home: File, version: MpsVersion) {
        if (version !is MpsVersion.Prerelease) return
        val build = MpsBuild.of(home)?.number
        if (build != version.build) {
            throw failure("$home is named after $version but holds ${build?.let { "MPS-$it" } ?: "no readable build.txt"}")
        }
    }

    /**
     * prepared MPS [version]; reused if already there. Its default JBR is resolved (network) only for a new preparation.
     * [inTarget]: in [environmentParent] instead of the cache
     */
    fun prepared(version: MpsVersion, environmentParent: File, inTarget: Boolean = options.mpsInTarget): PreparedDistribution {
        val platform = Platform.current
        val root = File(distributionsTarget(environmentParent, inTarget), Platform.distributionDirName(version, platform.os))
        DistributionPreparer.read(root)?.takeIf { it.mpsVersion == version && it.platform == platform }?.let {
            verbose("Using prepared MPS $version in $root")
            return it
        }
        if (options.noDownload) throw failure("MPS $version is not prepared in ${root.parentFile} and --no-download is set")

        info("Preparing MPS $version from ${options.repository} in $root")
        val prepared = prepare {
            DistributionPreparer.prepareMpsOrReuse(
                root, platform, version,
                defaultJbr = { resolveJbr(version, platform, null).resolution.version },
                mpsArchive = { source.mpsArchive(version) },
            )
        }
        prepared.warnings.forEach(warn)
        info("MPS $version prepared")
        return prepared
    }

    /**
     * prepared JBR for [mps]: [explicitJbr] or the default JBR recorded with the prepared MPS; reused if already there.
     * [inTarget]: next to the environments instead of the cache
     */
    fun jbr(mps: PreparedDistribution, environmentParent: File, explicitJbr: String?, inTarget: Boolean = options.mpsInTarget): PreparedJbr {
        val platform = Platform.current
        val version = explicitJbr?.let {
            JbrVersion.parseOrNull(it) ?: throw UsageError("Invalid JBR version '$it'. Expected e.g. 21.0.8-b1163.69")
        } ?: mps.jbrVersion
        val root = File(distributionsTarget(environmentParent, inTarget), Platform.jbrDirName(version, platform))
        // parsed versions: 21.0.8b1163.69 and 21.0.8-b1163.69 are the same JBR
        DistributionPreparer.readJbr(root)?.takeIf { it.version == version && it.platform == platform }?.let {
            verbose("Using prepared JBR $version in $root")
            return it
        }
        if (options.noDownload) throw failure("JBR $version is not prepared in ${root.parentFile} and --no-download is set")

        info("Preparing JBR $version from ${options.repository} in $root")
        return prepare {
            DistributionPreparer.prepareJbrOrReuse(root, platform, version) {
                if (explicitJbr != null) resolveJbr(mps.mpsVersion, platform, version.toString()).archive
                else source.jbrArchive(version, platform.jbrClassifier)
                    ?: throw failure("JBR $version (${platform.jbrClassifier}) is not published at ${options.repository}")
            }
        }.also { info("JBR $version prepared") }
    }

    private fun distributionsTarget(environmentParent: File, inTarget: Boolean): File =
        if (inTarget) environmentParent.absoluteFile.normalize() else distributionsDir(options.cacheDir)

    private val source by lazy { services.artifactSource(options.repository, File(options.cacheDir, "downloads"), verbose) }

    private fun resolveJbr(version: MpsVersion, platform: Platform, explicit: String?) = try {
        source.resolveJbr(version, platform, explicit).also { it.resolution.warning?.let(warn) }
    } catch (e: JbrResolutionException) {
        throw failure(e.message!!.replace("Set 'jbrVersion' explicitly", "Set --jbr-version, or --java-home for a local JDK"))
    }

    private fun <T> prepare(action: () -> T): T = try {
        action()
    } catch (e: DistributionPreparationException) {
        throw failure(e.message!!)
    }

    private fun installs(): File? = options.installs ?: services.getenv("MPS_BASE_PATH")?.let(::File)
}

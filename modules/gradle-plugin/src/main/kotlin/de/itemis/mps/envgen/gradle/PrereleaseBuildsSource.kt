package de.itemis.mps.envgen.gradle

import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.ValueSource
import org.gradle.api.provider.ValueSourceParameters
import java.io.FileNotFoundException
import java.io.IOException
import java.net.URI

/**
 * Published prerelease builds (`com.jetbrains.mps:mps-prerelease`) of the first repository that has any. Read
 * directly, without credentials: as a value source it is checked again at every build, also when the configuration
 * cache is reused, which Gradle's dependency resolution is not.
 */
abstract class PrereleaseBuildsSource : ValueSource<PrereleaseBuildsSource.Result, PrereleaseBuildsSource.Parameters> {

    interface Parameters : ValueSourceParameters {
        val repositories: ListProperty<String>
    }

    /** [failures]: repositories that could not be read, with the reason */
    data class Result(val builds: List<String>, val failures: List<String>) : java.io.Serializable

    override fun obtain(): Result = read(parameters.repositories.get())

    companion object {
        private const val PATH = "com/jetbrains/mps/mps-prerelease/maven-metadata.xml"
        private val VERSION = Regex("<version>([^<]+)</version>")

        /** tries [repositories] in order; one that fails (auth, network, unsupported scheme) does not stop the others */
        fun read(repositories: List<String>): Result {
            val failures = mutableListOf<String>()
            for (repository in repositories) {
                val xml = try {
                    val connection = URI.create(repository.trimEnd('/') + "/" + PATH).toURL().openConnection()
                    connection.connectTimeout = 10_000
                    connection.readTimeout = 30_000
                    connection.getInputStream().use { it.readBytes().toString(Charsets.UTF_8) }
                } catch (e: FileNotFoundException) {
                    continue
                } catch (e: IOException) {
                    failures += "$repository (${e.javaClass.simpleName}: ${e.message})"
                    continue
                } catch (e: IllegalArgumentException) {
                    failures += "$repository (${e.message})"
                    continue
                }
                val builds = VERSION.findAll(xml).map { it.groupValues[1].trim() }.toList()
                if (builds.isNotEmpty()) return Result(builds, failures)
            }
            return Result(emptyList(), failures)
        }
    }
}

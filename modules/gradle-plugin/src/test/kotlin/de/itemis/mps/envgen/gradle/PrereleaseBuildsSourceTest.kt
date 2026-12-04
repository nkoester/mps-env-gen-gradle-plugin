package de.itemis.mps.envgen.gradle

import de.itemis.mps.envgen.FakeNexus
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PrereleaseBuildsSourceTest {

    @TempDir
    lateinit var tmp: File

    @Test
    fun `failing repositories are skipped and reported`() {
        val empty = FakeNexus(File(tmp, "empty").apply { mkdirs() })
        val nexus = FakeNexus(File(tmp, "repo")).apply { prereleaseListing("263.8311.479", "263.8311.516") }
        val result = PrereleaseBuildsSource.read(
            listOf("http://127.0.0.1:1/unreachable", "s3://bucket/repo", empty.url, nexus.url)
        )
        assertEquals(listOf("263.8311.479", "263.8311.516"), result.builds)
        assertEquals(2, result.failures.size, result.failures.toString())
        assertTrue(result.failures[0].startsWith("http://127.0.0.1:1/unreachable"), result.failures.toString())
    }
}

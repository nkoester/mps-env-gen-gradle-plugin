package de.itemis.mps.envgen.distribution

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class VersionsTest {

    @ParameterizedTest
    @CsvSource("2022.2,2022.2", "2024.1.5,2024.1.5", "2026.1-RC1,2026.1-RC1", "2024.3-EAP1,2024.3-EAP1", "2025.1.0,2025.1")
    fun `parses and prints MPS versions`(input: String, expected: String) {
        assertEquals(expected, MpsVersion.parse(input).toString())
    }

    @Test
    fun `orders MPS versions with pre-releases before their release`() {
        val sorted = listOf("2024.1.1", "2024.1", "2024.1-RC1", "2023.3.2", "2024.1-EAP1").map(MpsVersion::parse).sorted()
        assertEquals(listOf("2023.3.2", "2024.1-EAP1", "2024.1-RC1", "2024.1", "2024.1.1"), sorted.map { it.toString() })
        assertTrue(MpsVersion.parse("2022.1") < MpsVersion.FIRST_SUPPORTED)
    }

    @Test
    fun `rejects invalid MPS versions`() {
        assertThrows<IllegalArgumentException> { MpsVersion.parse("24.1") }
        assertThrows<IllegalArgumentException> { MpsVersion.parse("latest") }
    }

    @Test
    fun `parses prerelease builds with their Nexus coordinates`() {
        val v = MpsVersion.parse("prerelease-263.8311.479")
        assertEquals(MpsVersion.Prerelease("263.8311.479"), v)
        assertEquals("prerelease-263.8311.479", v.toString())
        assertEquals("com.jetbrains.mps:mps-prerelease:263.8311.479", "${v.group}:${v.artifact}:${v.artifactVersion}")
        assertEquals("2026.3", v.series)
        assertFalse(v.isPreRelease, "EAP/RC flag is for releases")

        val r = MpsVersion.parse("2026.1-RC1")
        assertEquals("com.jetbrains:mps:2026.1-RC1", "${r.group}:${r.artifact}:${r.artifactVersion}")
        assertTrue(r.isPreRelease)
    }

    @Test
    fun `rejects bare builds, -latest and the unresolved prerelease keyword with a hint`() {
        val bare = assertThrows<IllegalArgumentException> { MpsVersion.parse("263.8311.479") }
        assertTrue("prerelease-263.8311.479" in bare.message!!, bare.message)
        val latest = assertThrows<IllegalArgumentException> { MpsVersion.parse("2026.3-latest") }
        assertTrue("'prerelease'" in latest.message!!, latest.message)
        assertThrows<IllegalArgumentException> { MpsVersion.parse("prerelease") }
        assertThrows<IllegalArgumentException> { MpsVersion.parse("prerelease-2026.3") }
        assertThrows<IllegalArgumentException> { MpsVersion.parse("prerelease-263.99999999999") }
        assertThrows<IllegalArgumentException> { MpsVersion.parse("prerelease-263.08311.479") }
        assertTrue(MpsVersion.isLatestPrerelease("prerelease"))
        assertFalse(MpsVersion.isLatestPrerelease("prerelease-263.8311.479"))
    }

    @Test
    fun `orders prerelease builds numerically, before the EAP of their series`() {
        val sorted = listOf("prerelease-263.8311.1000", "2026.3", "2026.3-EAP1", "prerelease-263.8311.479", "2026.2.1", "prerelease-271.10.1")
            .map(MpsVersion::parse).sorted().map { it.toString() }
        assertEquals(
            listOf("2026.2.1", "prerelease-263.8311.479", "prerelease-263.8311.1000", "2026.3-EAP1", "2026.3", "prerelease-271.10.1"), sorted
        )
    }

    @Test
    fun `picks the newest prerelease build from the Nexus listing`() {
        val builds = listOf("261.27258.1164", "263.8311.516", "263.8311.99", "junk", "263.7307.290", "263.99999999999")
        assertEquals(MpsVersion.Prerelease("263.8311.516"), MpsVersion.newestPrerelease(builds))
        assertEquals(null, MpsVersion.newestPrerelease(emptyList()))
    }

    @ParameterizedTest
    @CsvSource("21.0.8b1038.71", "21.0.8-b1038.71", "21.0.8+9-b1038.71")
    fun `normalizes JBR notations`(input: String) {
        val v = JbrVersion.parse(input)
        assertEquals("21.0.8-b1038.71", v.toString())
        assertEquals("b1038", v.buildLine)
    }

    @Test
    fun `orders JBR versions by build`() {
        val sorted = listOf("17.0.12-b1000.54", "17.0.10-b1000.50", "17.0.8.1-b1000.32").map(JbrVersion::parse).sorted()
        assertEquals(listOf("17.0.8.1-b1000.32", "17.0.10-b1000.50", "17.0.12-b1000.54"), sorted.map { it.toString() })
    }

    @Test
    fun `ignores JBR 11 notation`() {
        assertEquals(null, JbrVersion.parseOrNull("11_0_10-b1145.96"))
    }
}

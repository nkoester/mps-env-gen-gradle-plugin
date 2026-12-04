package de.itemis.mps.envgen.distribution

/**
 * MPS version as published on Nexus: a [Release] (`2022.2`, `2024.1.5`, `2026.1-RC1`, artifact `com.jetbrains:mps`)
 * or a [Prerelease] build (`prerelease-263.8311.479`, artifact `com.jetbrains.mps:mps-prerelease`).
 * [toString] and [parse] round-trip; the string is used in folder names, task names and the environment metadata.
 */
sealed class MpsVersion : Comparable<MpsVersion> {

    /** Maven coordinates of the generic zip */
    abstract val group: String
    abstract val artifact: String
    abstract val artifactVersion: String

    /** series in release notation, e.g. `2026.3` for build 263.8311.479 */
    abstract val series: String

    data class Release(val year: Int, val minor: Int, val patch: Int, val qualifier: String?) : MpsVersion() {
        override val group get() = "com.jetbrains"
        override val artifact get() = "mps"
        override val artifactVersion get() = toString()
        override val series get() = "$year.$minor"

        override fun toString(): String = buildString {
            append("$year.$minor")
            if (patch > 0) append(".$patch")
            qualifier?.let { append("-$it") }
        }
    }

    /** prerelease build [build] (`<baseline>.<build>[.<n>]`), published between releases */
    data class Prerelease(val build: String) : MpsVersion() {
        override val group get() = "com.jetbrains.mps"
        override val artifact get() = "mps-prerelease"
        override val artifactVersion get() = build
        override val series get() = "${2000 + baseline / 10}.${baseline % 10}"

        /** IntelliJ baseline, e.g. `263` */
        val baseline: Int get() = build.substringBefore('.').toInt()

        internal val numbers: List<Int> get() = build.split('.').map { it.toInt() }

        override fun toString(): String = "$PRERELEASE_PREFIX$build"
    }

    /** EAP and RC versions of a release; not [Prerelease] builds */
    val isPreRelease: Boolean get() = this is Release && qualifier != null

    /**
     * releases by number, EAP < RC < release; a prerelease build counts as a pre-release of its series and sorts
     * before its EAP and RC versions
     */
    override fun compareTo(other: MpsVersion): Int {
        compareValuesBy(this, other, { it.key[0] }, { it.key[1] }, { it.key[2] }, { it.key[3] }, { it.key[4] }).let { if (it != 0) return it }
        if (this is Prerelease && other is Prerelease) {
            for (i in 0 until maxOf(numbers.size, other.numbers.size)) {
                val c = numbers.getOrElse(i) { 0 }.compareTo(other.numbers.getOrElse(i) { 0 })
                if (c != 0) return c
            }
            return 0
        }
        return (this as? Release)?.qualifier.orEmpty().compareTo((other as? Release)?.qualifier.orEmpty())
    }

    /** year, minor, patch, rank (prerelease build < EAP < RC < release), qualifier number */
    private val key: List<Int>
        get() = when (this) {
            is Release -> listOf(
                year, minor, patch,
                when {
                    qualifier == null -> 3
                    qualifier.startsWith("RC", ignoreCase = true) -> 2
                    else -> 1
                },
                qualifier?.takeLastWhile { it.isDigit() }?.toIntOrNull() ?: 0,
            )
            is Prerelease -> listOf(2000 + baseline / 10, baseline % 10, 0, 0, 0)
        }

    companion object {
        /** prefix of prerelease builds; alone it stands for the newest prerelease build ([isLatestPrerelease]) */
        const val PRERELEASE_PREFIX = "prerelease-"
        const val LATEST_PRERELEASE = "prerelease"

        private val RELEASE = Regex("""^(\d{4})\.(\d+)(?:\.(\d+))?(?:-([A-Za-z0-9.]+))?$""")
        // components fit an Int; no leading zeros, so one build has one name
        private val BUILD = Regex("""^[1-9]\d{2}\.(?:0|[1-9]\d{0,8})(?:\.(?:0|[1-9]\d{0,8}))?$""")

        val FIRST_SUPPORTED = parse("2022.2")

        /** the newest prerelease build, resolved against Nexus before use */
        fun isLatestPrerelease(version: String): Boolean = version.trim().equals(LATEST_PRERELEASE, ignoreCase = true)

        fun parse(version: String): MpsVersion {
            val v = version.trim()
            if (v.startsWith(PRERELEASE_PREFIX, ignoreCase = true)) {
                val build = v.substring(PRERELEASE_PREFIX.length)
                require(BUILD.matches(build)) { "Invalid MPS prerelease build '$version'. Expected e.g. ${PRERELEASE_PREFIX}263.8311.479" }
                return Prerelease(build)
            }
            require(!isLatestPrerelease(v)) { "'$LATEST_PRERELEASE' stands for the newest prerelease build and must be resolved first" }
            require(!BUILD.matches(v)) { "'$version' looks like a prerelease build. Write it as $PRERELEASE_PREFIX$v" }
            val m = requireNotNull(RELEASE.matchEntire(v)) {
                "Invalid MPS version '$version'. Expected e.g. 2024.1, 2024.1.5, 2026.1-RC1, ${PRERELEASE_PREFIX}263.8311.479 or $LATEST_PRERELEASE"
            }
            val (year, minor, patch, qualifier) = m.destructured
            require(!qualifier.equals("latest", ignoreCase = true)) { "'$version' is not supported. Use '$LATEST_PRERELEASE' for the newest prerelease build" }
            return Release(year.toInt(), minor.toInt(), patch.ifEmpty { "0" }.toInt(), qualifier.ifEmpty { null })
        }

        /** the newest of [builds] (versions of `mps-prerelease` on Nexus); unparsable entries are ignored */
        fun newestPrerelease(builds: List<String>): Prerelease? =
            builds.filter { BUILD.matches(it.trim()) }.map { Prerelease(it.trim()) }.maxOrNull()
    }
}

/**
 * JBR version in Nexus notation `<feature>-b<build>`, e.g. `21.0.8-b1163.69`.
 * Accepts the notations used by mbeddr/build.publish.jdk and `mps.runtimeBuild`:
 * `21.0.8b1163.69`, `21.0.8-b1163.69`, `21.0.8+9-b1163.69` (the `+9` is dropped).
 */
data class JbrVersion(val feature: String, val build: String) : Comparable<JbrVersion> {

    /** builds of one line (same first build number) share the platform base, e.g. `b1000` */
    val buildLine: String get() = "b" + build.substringBefore('.')

    private val buildNumbers: List<Int> get() = build.split('.').map { it.toInt() }
    private val featureNumbers: List<Int> get() = feature.split('.').map { it.toInt() }

    override fun compareTo(other: JbrVersion): Int {
        compareLists(buildNumbers, other.buildNumbers).let { if (it != 0) return it }
        return compareLists(featureNumbers, other.featureNumbers)
    }

    override fun toString(): String = "$feature-b$build"

    companion object {
        private val PATTERN = Regex("""^(\d+(?:\.\d+)*)(?:\+\d+)?-?b(\d+(?:\.\d+)*)$""")

        fun parse(version: String): JbrVersion = requireNotNull(parseOrNull(version)) {
            "Invalid JBR version '$version'. Expected e.g. 21.0.8-b1163.69"
        }

        fun parseOrNull(version: String): JbrVersion? =
            PATTERN.matchEntire(version.trim())?.destructured?.let { (feature, build) -> JbrVersion(feature, build) }

        private fun compareLists(a: List<Int>, b: List<Int>): Int {
            for (i in 0 until maxOf(a.size, b.size)) {
                val c = a.getOrElse(i) { 0 }.compareTo(b.getOrElse(i) { 0 })
                if (c != 0) return c
            }
            return 0
        }
    }
}

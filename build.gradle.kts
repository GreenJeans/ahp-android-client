plugins {
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.multiplatform) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.kotlin.compose) apply false
    alias(libs.plugins.jetbrains.compose) apply false
    alias(libs.plugins.android.application) apply false
}

// INTERNAL BUILD GUARD (agent/phase-a-phone-decisions only, never main). This branch holds the Nexus-enabled phone tools and must never produce
// a release artifact, for Play, GitHub Releases, Obtainium or anywhere else. See docs/nexus-internal-build.md. Checked once the task graph is
// known, so nothing is compiled before it fails. Debug builds, tests and checks are untouched.
gradle.taskGraph.whenReady {
    val releaseArtifactTask = Regex("(assemble|bundle|package|link)[A-Za-z]*Release[A-Za-z]*")
    val blocked = allTasks.filter { releaseArtifactTask.matches(it.name) }.map { it.path }
    if (blocked.isNotEmpty()) {
        throw GradleException(
            "This is the internal Nexus build branch (agent/phase-a-phone-decisions). It must never produce a release artifact. " +
                "Refusing: ${blocked.joinToString()}. Build the released Hostline from main. Here, use a debug build, for example :app:assemblePlayDebug. " +
                "See docs/nexus-internal-build.md.",
        )
    }
}

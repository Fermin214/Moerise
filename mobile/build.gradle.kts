plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.test) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.compose.compiler) apply false
    alias(libs.plugins.ksp) apply false
    alias(libs.plugins.room) apply false
}

val warmCheckDependencies by tasks.registering
val androidCheckVariants = mapOf(
    ":androidApp" to listOf("debug", "debugUnitTest", "fixture", "fixtureUnitTest", "release", "benchmark", "profile"),
    ":benchmark" to listOf("benchmark", "profile"),
)

subprojects {
    val configurationsToWarm = androidCheckVariants[path]?.flatMap { variant ->
        listOf("${variant}CompileClasspath", "${variant}RuntimeClasspath")
    } ?: when (path) {
        ":core:model", ":core:sync", ":core:markdown" ->
            listOf("compileClasspath", "runtimeClasspath", "testCompileClasspath", "testRuntimeClasspath")
        else -> emptyList()
    }
    if (configurationsToWarm.isNotEmpty()) {
        val resolution = tasks.register("resolveCheckDependencies") {
            doLast {
                val modules = configurationsToWarm.flatMap { name ->
                    configurations.getByName(name).incoming.artifactView {
                        componentFilter { it is org.gradle.api.artifacts.component.ModuleComponentIdentifier }
                    }.files.files
                }.toSet()
                logger.lifecycle("$path: resolved ${modules.size} external artifacts for Android checks")
            }
        }
        warmCheckDependencies.configure { dependsOn(resolution) }
    }
}

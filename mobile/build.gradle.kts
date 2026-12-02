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
    val warmLint = path == ":androidApp"
    val androidProject = path in androidCheckVariants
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
                val toolchains = configurations.names.filter { name ->
                    name == "kotlinBuildToolsApiClasspath" || name == "kotlinCompilerClasspath" ||
                        name.startsWith("kotlinCompilerPluginClasspath") ||
                        name.startsWith("ksp") && name.endsWith("Classpath")
                }
                val modules = (configurationsToWarm + toolchains).flatMap { name ->
                    configurations.getByName(name).incoming.artifactView {
                        componentFilter { it is org.gradle.api.artifacts.component.ModuleComponentIdentifier }
                    }.files.files
                }.toMutableSet()
                if (warmLint) {
                    val lint = dependencies.create("com.android.tools.lint:lint-gradle:${com.android.Version.ANDROID_TOOLS_BASE_VERSION}")
                    modules.addAll(configurations.detachedConfiguration(lint).files)
                    val ksp = tasks.named<com.google.devtools.ksp.gradle.KspAATask>("kspDebugKotlin").get()
                    modules.addAll(ksp.kspClasspath.files)
                }
                if (androidProject) {
                    val aapt2 = com.android.build.gradle.internal.res.Aapt2FromMaven.create(project) { option ->
                        providers.gradleProperty(option.propertyName).orNull
                    }
                    modules.addAll(aapt2.aapt2Directory.files)
                }
                logger.lifecycle("$path: resolved ${modules.size} external artifacts for Android checks")
            }
        }
        warmCheckDependencies.configure { dependsOn(resolution) }
    }
}

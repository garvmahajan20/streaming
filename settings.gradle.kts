pluginManagement {
    repositories { google(); mavenCentral(); gradlePluginPortal() }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories { google(); mavenCentral(); maven("https://jitpack.io") }
}
rootProject.name = "FlirPairedCapture"
include(":app", ":capture-api", ":flir-e8")
val adapterDir = providers.gradleProperty("flirE8ProjectDir").orNull?.let { file(it) } ?: file("flir-e8")
val hasAdapter = adapterDir.resolve("build.gradle.kts").isFile || adapterDir.resolve("build.gradle").isFile
project(":flir-e8").projectDir = if (hasAdapter) adapterDir else file("gradle/flir-e8-placeholder")

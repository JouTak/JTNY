import org.jetbrains.kotlin.gradle.dsl.JvmTarget

val group: String by project
val version: String by project
val repo: String by project

project.group = group
project.version = version

plugins {
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.shadow)
    id("io.papermc.paperweight.userdev") version "2.0.0-beta.21"
}

val javaVersion = libs.versions.jdk.get().toInt()

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
}

dependencies {
    compileOnly(libs.kotlin)
    compileOnly(libs.paper)
    compileOnly(libs.hikari)
    paperweight.paperDevBundle(libs.versions.paper.get())
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
}

kotlin {
    jvmToolchain(javaVersion)
    compilerOptions {
        jvmTarget.set(JvmTarget.fromTarget(javaVersion.toString()))
    }
}

tasks.build {
    dependsOn(tasks.shadowJar)
}

tasks.jar {
    enabled = false
}

tasks.processResources {
    exclude("**/values.yml")
    val commitHash = project.findProperty("commitHash") as String?
    val website = if (commitHash.isNullOrBlank()) repo else "$repo/tree/$commitHash"
    val props = mapOf(
        "NAME" to project.name,
        "VERSION" to project.version,
        "MINECRAFT_VERSION" to libs.versions.minecraft.get(),
        "KOTLIN_VERSION" to libs.versions.kotlin.get(),
        "HIKARI_VERSION" to libs.versions.hikari.get(),
        "MARIADB_VERSION" to libs.versions.mariadb.get(),
        "WEBSITE" to website,
    )

    inputs.properties(props)
    filteringCharset = "UTF-8"
    filesMatching("plugin.yml") {
        expand(props)
    }
}

tasks.shadowJar {
    archiveFileName.set("${project.name}.jar")
    if (System.getenv("TEST_PLUGIN_BUILD") != null) {
        val serverPath = System.getenv("SERVER_PATH")
        if (serverPath != null) {
            destinationDirectory.set(file(serverPath).resolve("plugins"))
        }
    }
}

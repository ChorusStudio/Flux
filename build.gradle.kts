import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile

plugins {
    alias(libs.plugins.fabric.loom)
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.detekt)
    `maven-publish`
}

version = providers.gradleProperty("mod_version").get()
group = providers.gradleProperty("maven_group").get()

base {
    archivesName.set(providers.gradleProperty("archives_base_name").get())
}

loom {
    accessWidenerPath.set(file("src/main/resources/flux.accesswidener"))
    mods {
        register("flux") { sourceSet(sourceSets.main.get()) }
        register("flux_test") { sourceSet(sourceSets.test.get()) }
    }
    runs {
        register("gameTest") {
            server()
            source(sourceSets.test.get())
            vmArgs("-Dfabric-api.gametest", "-Dfabric-api.gametest.report-file=reports/results.xml")
            runDir("build/gametest-1.21.11")
        }
    }
}

repositories {
    mavenCentral()
    maven("https://libraries.minecraft.net/")
    maven("https://maven.fabricmc.net/")
}

dependencies {
    detektPlugins(libs.detekt.formatting)

    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)

    minecraft(libs.minecraft)

    mappings(loom.officialMojangMappings())
    modImplementation(libs.fabric.loader)
    modImplementation(libs.fabric.api)
    modImplementation(libs.fabric.language.kotlin)
}

detekt {
    parallel.set(true)
    config.setFrom(file("config/detekt/detekt.yml"))
    buildUponDefaultConfig.set(true)
    autoCorrect.set(true)
}

tasks {
    processResources {
        inputs.property("version", version)
        inputs.property("minecraft_version", libs.versions.minecraft.get())
        inputs.property("kotlin_loader_version", libs.versions.fabric.language.kotlin.get())
        filteringCharset = "UTF-8"

        filesMatching("fabric.mod.json") {
            expand(
                "version" to inputs.properties["version"] as String,
                "minecraft_version" to inputs.properties["minecraft_version"] as String,
                "kotlin_loader_version" to inputs.properties["kotlin_loader_version"] as String,
            )
        }
    }
    compileJava {
        options.encoding = "UTF-8"
        options.release.set(21)
    }
    withType<KotlinJvmCompile>().configureEach {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_21)
        }
    }
    jar {
        from("LICENSE", "NOTICE")
    }
    test {
        useJUnitPlatform()
    }
}

java {
    withSourcesJar()
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

publishing {
    publications {
        create<MavenPublication>("mavenJava") {
            from(components["java"])
        }
    }
}

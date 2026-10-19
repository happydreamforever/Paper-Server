version = "1.0.0-SNAPSHOT"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
}

repositories {
    mavenCentral()
}

dependencies {
    compileOnly(project(":paper-api"))
    // API surface used (ByteBuf/Channel*/handler adapters) is stable across netty 4.1/4.2;
    // the server provides its own netty at runtime.
    compileOnly("io.netty:netty-all:4.1.115.Final")
}

tasks.processResources {
    val props = mapOf(
        "version" to project.version,
        "apiversion" to "\"${rootProject.providers.gradleProperty("apiVersion").get()}\"",
    )
    inputs.properties(props)
    // Classic bukkit plugin descriptor: paper-plugin.yml forbids YAML command
    // declarations, which onEnable's getCommand("bytecounter") requires.
    filesMatching("plugin.yml") {
        expand(props)
    }
}

version = "1.0.3"

val mockitoAgent = configurations.create("mockitoAgent")
dependencies {
    compileOnly(project(":paper-api"))
    // This plugin targets this fork's mapped 1.21.11 internals. Runtime libraries
    // remain supplied by Paper; none of the server classes are bundled.
    compileOnly(project(path = ":paper-server", configuration = "runtimeElements"))
    compileOnly("com.github.luben:zstd-jni:1.5.7-6")
    testImplementation(project(":paper-api"))
    testImplementation(project(path = ":paper-server", configuration = "runtimeElements"))
    testImplementation("com.github.luben:zstd-jni:1.5.7-6")
    testImplementation("org.junit.jupiter:junit-jupiter:5.12.2")
    testImplementation("org.mockito:mockito-core:5.14.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.12.2")
    mockitoAgent("org.mockito:mockito-core:5.14.1") { isTransitive = false }
}
tasks.test {
    useJUnitPlatform()
    jvmArgs("-javaagent:${mockitoAgent.singleFile.absolutePath}")
}
tasks.jar {
    archiveBaseName = "solecraft-network-compression"
    manifest.attributes("paperweight-mappings-namespace" to "mojang")
}
tasks.processResources {
    inputs.property("version", project.version)
    filesMatching("plugin.yml") { expand("version" to project.version) }
}

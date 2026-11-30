import org.gradle.kotlin.dsl.support.serviceOf

version = "1.23.0"

val mockitoAgent = configurations.create("mockitoAgent")
// Runtime libraries packed into the plugin JAR, so a server needs exactly one file and
// never downloads libraries at startup (Paper's plugin.yml `libraries:` needs Maven Central).
val bundled = configurations.create("bundled") { isTransitive = false }
dependencies {
    compileOnly(project(":paper-api"))
    // This plugin targets this fork's mapped 1.21.11 internals. Server classes come from
    // Paper at runtime and are never bundled.
    compileOnly(project(path = ":paper-server", configuration = "runtimeElements"))
    compileOnly("com.github.luben:zstd-jni:1.5.7-6")
    bundled("com.github.luben:zstd-jni:1.5.7-6")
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
    // Optional offline corpus of recorded chunks (comma-separated .scpr files) for the codec round-trip test.
    System.getProperty("neb.chunk.corpus")?.let { systemProperty("neb.chunk.corpus", it) }
    System.getProperty("neb.codec.writeGolden")?.let { systemProperty("neb.codec.writeGolden", it) }
    testLogging { showStandardStreams = true }
    jvmArgs("-javaagent:${mockitoAgent.singleFile.absolutePath}")
}
tasks.jar {
    archiveBaseName = "solecraft-network-compression"
    manifest.attributes("paperweight-mappings-namespace" to "mojang")
    // zstd-jni keeps its own package: its JNI symbols are bound to com.github.luben.zstd,
    // so it cannot be relocated. Natives for every platform zstd-jni supports are kept.
    // Local values only: lambdas that call script members (zipTree, project) cannot be stored
    // in Gradle's configuration cache, which this build enables in gradle.properties.
    val archives = project.serviceOf<ArchiveOperations>()
    from(bundled.elements.map { jars -> jars.map { archives.zipTree(it.asFile) } }) {
        exclude("META-INF/MANIFEST.MF", "META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA", "module-info.class")
    }
    duplicatesStrategy = DuplicatesStrategy.EXCLUDE
}
tasks.processResources {
    val pluginVersion = project.version.toString()
    inputs.property("version", pluginVersion)
    filesMatching("plugin.yml") { expand("version" to pluginVersion) }
}

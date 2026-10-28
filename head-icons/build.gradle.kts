plugins {
    `java-library`
}

version = "1.0.0"

val mockitoAgent = configurations.create("mockitoAgent")
val toolsSource = sourceSets.create("tools")
dependencies {
    compileOnly(project(":paper-api"))
    testImplementation(project(":paper-api"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.12.2")
    testImplementation("org.mockito:mockito-core:5.14.1")
    testImplementation(toolsSource.output)
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    mockitoAgent("org.mockito:mockito-core:5.14.1") { isTransitive = false }
}

tasks.test {
    useJUnitPlatform()
    jvmArgs("-javaagent:${mockitoAgent.singleFile.absolutePath}")
    systemProperty("java.awt.headless", "true")
    systemProperty("headicons.packSource", layout.projectDirectory.dir("resource-pack").asFile.absolutePath)
}

tasks.jar {
    archiveBaseName = "solecraft-head-icons"
}

tasks.processResources {
    inputs.property("version", project.version)
    filesMatching("plugin.yml") { expand("version" to project.version) }
}

tasks.register<JavaExec>("buildIconPack") {
    group = "build"
    description = "Builds the optional Minecraft 1.21.11 bitmap icon resource pack."
    dependsOn(tasks.named(toolsSource.classesTaskName))
    classpath = toolsSource.runtimeClasspath
    mainClass = "net.solecraft.headicons.tools.IconPackBuilder"
    systemProperty("java.awt.headless", "true")
    inputs.dir("resource-pack")
    outputs.file(layout.buildDirectory.file("resource-pack/solecraft-head-icons.zip"))
    args(layout.projectDirectory.dir("resource-pack").asFile.absolutePath,
         layout.buildDirectory.file("resource-pack/solecraft-head-icons.zip").get().asFile.absolutePath)
}

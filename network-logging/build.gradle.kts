version = "1.0.0"
dependencies {
    compileOnly(project(":paper-api"))
    compileOnly("io.netty:netty-transport:4.1.118.Final")
    testImplementation("io.netty:netty-transport:4.1.118.Final")
    testImplementation("org.junit.jupiter:junit-jupiter:5.12.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.12.2")
}
tasks.test { useJUnitPlatform() }

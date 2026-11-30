plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
    application
}
kotlin { jvmToolchain(17) }
application { mainClass.set("net.motus.server.MainKt") }
version = providers.gradleProperty("motus.version").get()

val ktor = "3.0.1"
dependencies {
    implementation(project(":shared"))
    implementation("io.ktor:ktor-server-netty:$ktor")
    implementation("io.ktor:ktor-server-content-negotiation:$ktor")
    implementation("io.ktor:ktor-serialization-kotlinx-json:$ktor")
    implementation("io.ktor:ktor-server-auth:$ktor")
    implementation("io.ktor:ktor-server-websockets:$ktor")
    implementation("io.ktor:ktor-server-status-pages:$ktor")
    implementation("io.ktor:ktor-server-forwarded-header:$ktor")
    implementation("io.ktor:ktor-server-compression:$ktor")
    implementation("io.ktor:ktor-server-call-logging:$ktor")
    implementation("org.xerial:sqlite-jdbc:3.47.0.0")
    implementation("org.mindrot:jbcrypt:0.4")
    implementation("ch.qos.logback:logback-classic:1.5.12")
    implementation("com.anthropic:anthropic-java:3.3.0")
    testImplementation(kotlin("test"))
    testImplementation("io.ktor:ktor-server-test-host:$ktor")
    testImplementation("io.ktor:ktor-client-content-negotiation:$ktor")
}
tasks.test { useJUnitPlatform() }

// Bake the version into the jar so /api/info can report it.
tasks.processResources {
    val v = project.version.toString()
    inputs.property("version", v)
    filesMatching("motus-version.txt") { expand("version" to v) }
}

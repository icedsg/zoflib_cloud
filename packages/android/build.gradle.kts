plugins {
    kotlin("jvm") version "2.0.21"
    `java-library`
    application
}

group = "net.biz59.zoflib.cloud"
version = "0.1.0"

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    // org.json is part of the Android platform; on the desktop JVM it is needed only by tests and the driver.
    compileOnly("org.json:json:20240303")
    testImplementation("org.json:json:20240303")
    testImplementation(kotlin("test"))
}

kotlin { jvmToolchain(17) }

val driver by sourceSets.creating {
    kotlin.srcDir("src/driver/kotlin")
    compileClasspath += sourceSets.main.get().output
    runtimeClasspath += output + compileClasspath
}

configurations[driver.implementationConfigurationName].extendsFrom(configurations.implementation.get())
dependencies { driver.implementationConfigurationName("org.json:json:20240303") }

application {
    mainClass = "net.biz59.zoflib.cloud.android.conformance.DriverKt"
    applicationDefaultJvmArgs = listOf("-Dfile.encoding=UTF-8")
}

tasks.named<JavaExec>("run") { classpath = driver.runtimeClasspath }
val driverJar by tasks.registering(Jar::class) {
    archiveClassifier = "driver"
    from(driver.output)
}
val driverRuntime = configurations[driver.runtimeClasspathConfigurationName]
tasks.named<CreateStartScripts>("startScripts") {
    classpath = files(driverJar, tasks.jar) + driverRuntime
}
distributions {
    main {
        contents {
            duplicatesStrategy = DuplicatesStrategy.EXCLUDE
            from(driverJar) { into("lib") }
            from(driverRuntime) { into("lib") }
        }
    }
}

tasks.test {
    useJUnitPlatform()
    systemProperty("zoflib.repo", rootDir.resolve("../..").canonicalPath)
    testLogging { events("skipped", "failed"); showStandardStreams = false }
}

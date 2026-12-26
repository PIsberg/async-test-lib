plugins { java }
group = "se.deversity.async-test-lib"
version = "1.0.0"
java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}
repositories {
    mavenLocal()
    mavenCentral()
}
val asyncTestVersion = libs.versions.async.test.version.get()
val junitVersion = libs.versions.junit.jupiter.version.get()
val junitPlatformVersion = libs.versions.junit.platform.version.get()
dependencies {
    testImplementation("se.deversity.async-test-lib:async-test-lib:$asyncTestVersion")
    testImplementation("org.junit.jupiter:junit-jupiter:$junitVersion")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:$junitPlatformVersion")
}
// JDK 26 and later have no Thread.stop() to compile against; release 21 still has.
tasks.compileTestJava { options.release = 21 }
tasks.test {
    useJUnitPlatform()
    systemProperty("license.mock.mode", "true")
}

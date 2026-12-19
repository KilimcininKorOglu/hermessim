// The call-end wake guard: plain Java that the Zygisk library (host/zygisk) loads into system_server, where no Kotlin
// runtime exists. It reaches Android classes by reflection only, so it builds and tests on the JVM.
plugins {
    `java-library`
    checkstyle
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

// Cyclomatic complexity 10 per method, the limit the host's Kotlin (detekt) keeps too.
checkstyle {
    toolVersion = "10.26.1"
    configFile = file("checkstyle.xml")
    maxWarnings = 0
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}

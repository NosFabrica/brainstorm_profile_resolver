plugins {
    // Quartz 2.15.1 is built with Kotlin 2.4.21; an older compiler can't read its metadata.
    kotlin("jvm") version "2.5.0"
    application
}

group = "com.nosfabrica"
version = "1.0-SNAPSHOT"

repositories {
    mavenCentral()
    maven("https://repo1.maven.org/maven2")
    // Quartz depends on AndroidX KMP artifacts (sqlite, collection), published there.
    google()
}

dependencies {
    implementation("com.vitorpamplona.quartz:quartz:2.15.1")
    // Quartz ships these as runtime-only; we compile against them.
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")

    implementation("org.neo4j.driver:neo4j-java-driver:5.28.16")
    implementation("redis.clients:jedis:7.5.3")
    // User ids come from the Scorecard database (brainstorm_server's `nostr_user`).
    implementation("org.postgresql:postgresql:42.7.15")
    implementation("com.zaxxer:HikariCP:7.1.0")
    implementation("org.slf4j:slf4j-simple:2.0.20")

    // Transitive versions with security fixes, ahead of what the driver and Jedis pin.
    implementation(platform("io.netty:netty-bom:4.2.22.Final"))
    constraints {
        implementation("org.json:json:20261213")
    }

    testImplementation(kotlin("test"))
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    testImplementation("com.squareup.okhttp3:mockwebserver3:5.5.1")
}

kotlin {
    jvmToolchain(21)
}

application {
    mainClass.set("com.nosfabrica.profileresolver.MainKt")
}

tasks.test {
    useJUnitPlatform()
}

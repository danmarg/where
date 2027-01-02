plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    application
}

kotlin {
    jvmToolchain(21)
}

application {
    mainClass.set("net.af0.where.ServerKt")
}

dependencies {
    implementation(project(":shared"))
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.netty)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.ktor.server.call.logging)
    implementation(libs.ktor.server.status.pages)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.awssdk.dynamodb)
    implementation(libs.sqlite.jdbc)
    implementation(libs.logback.classic)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.content.negotiation)
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.ktor.client.mock)
    testImplementation(libs.ktor.client.content.negotiation)
    testImplementation(libs.ktor.serialization.kotlinx.json)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.libsodium.kmp)
    testImplementation(libs.sqldelight.sqlite)
    testImplementation(libs.testcontainers.core)
    testImplementation(kotlin("test"))
}

tasks.withType<Test>().configureEach {
    // PrivacyPolicyFactsTest reads it, so a change to it must rerun the tests.
    inputs.file("fly.toml")
    // Seeds for the randomized store tests, e.g. -Drollout.seeds=200 (MailboxStoreRolloutTest, MirroredMailboxStoreTest).
    for (name in listOf("store.seed", "store.seeds", "rollout.seed", "rollout.first", "rollout.seeds")) {
        System.getProperty(name)?.let { systemProperty(name, it) }
    }
}

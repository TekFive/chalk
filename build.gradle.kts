plugins {
    kotlin("jvm") version "2.4.10"
    `java-library`
    `maven-publish`
}

group = "org.tekfive"
version = "0.1.0"

repositories {
    mavenCentral()
    maven {
        name = "JitPack"
        url = uri("https://jitpack.io")
        content {
            includeGroup("com.github.TekFive")
        }
    }
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(21)
    }
    withSourcesJar()
}

dependencies {
    // KEEP brings Exposed, HikariCP, Tink, SLF4J, JFK, and ACK, which this library's own code also uses.
    api("com.github.TekFive:keep:v1.1.4")

    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    testImplementation("org.testcontainers:testcontainers-postgresql:2.0.5")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.10.2")
    testRuntimeOnly("org.postgresql:postgresql:42.7.14")
}

configurations.configureEach {
    // The TekFive libraries each ask for a different JFK build, some by commit hash, which Gradle cannot order.
    resolutionStrategy.force("com.github.TekFive:jfk:v1.0.10")
}

tasks.test {
    useJUnitPlatform()
    // The scenarios start a database in Docker and the tests run the model worker's Python files. Gradle sees
    // neither, so a passing run is never reused.
    outputs.upToDateWhen { false }
    outputs.doNotCacheIf("Starts a PostgreSQL container") { true }
}

publishing {
    publications {
        create<MavenPublication>("maven") {
            from(components["java"])
            artifactId = "chalk"
        }
    }
    repositories {
        maven {
            name = "GitHubPackages"
            url = uri(
                System.getenv("GITHUB_REPOSITORY")?.let { "https://maven.pkg.github.com/$it" }
                    ?: "https://maven.pkg.github.com/TekFive/chalk",
            )
            credentials {
                username = System.getenv("GITHUB_ACTOR") ?: findProperty("gpr.user") as String?
                password = System.getenv("GITHUB_TOKEN") ?: findProperty("gpr.key") as String?
            }
        }
    }
}

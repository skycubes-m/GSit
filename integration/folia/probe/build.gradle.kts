plugins {
    java
}

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/")
}

val gsitJarPath = providers.gradleProperty("gsitJar")
    .orElse(layout.projectDirectory.file("../build/focused-26.3/root/libs/GSit-3.8.0-26.3-test-fixture.jar").asFile.absolutePath)

dependencies {
    compileOnly("io.papermc.paper:paper-api:26.3.build.273-stable")
    compileOnly(files(gsitJarPath.get()))
}

java {
    toolchain.languageVersion.set(JavaLanguageVersion.of(25))
}

tasks.jar {
    archiveFileName.set("gsit-folia-probe-26.3-test-fixture.jar")
}

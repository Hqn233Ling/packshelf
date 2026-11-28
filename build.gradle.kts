// PackShelf：Paper 26.3 数据包管理插件（作者 Hqn）
//
// 定位：不内置任何数据包。给一个 GitHub 仓库根链接 → 抓取 → 校验 → 重打包，
//       再由人工第二步写入 <存档>/datapacks 并按需启用。
//
// 构建：gradle build（需要 JDK 25）

plugins {
    java
}

group = providers.gradleProperty("group").get()
version = providers.gradleProperty("version").get()

repositories {
    mavenCentral()
    maven("https://repo.papermc.io/repository/maven-public/") { name = "PaperMC" }
}

dependencies {
    compileOnly("io.papermc.paper:paper-api:${providers.gradleProperty("paperApiVersion").get()}")

    // 测试要跑在真实 API 之上（Gson / Adventure 都在 paper-api 里）
    testImplementation("io.papermc.paper:paper-api:${providers.gradleProperty("paperApiVersion").get()}")
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher:1.11.4")
}

tasks.test {
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}

java {
    toolchain { languageVersion = JavaLanguageVersion.of(25) }
}

tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
    options.compilerArgs.addAll(listOf("-Xlint:all", "-Xlint:-serial"))
}

tasks.processResources {
    // plugin.yml 里的 ${version} 由构建注入，避免版本两处维护
    filesMatching("plugin.yml") { expand(mapOf("version" to project.version.toString())) }
}

tasks.jar {
    archiveFileName = "packshelf-${project.version}.jar"
    manifest {
        attributes(
            "Implementation-Title" to "PackShelf",
            "Implementation-Version" to project.version,
        )
    }
}

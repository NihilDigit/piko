dependencyResolutionManagement {
    repositories {
        google()
        if (System.getenv("CI").equals("true", ignoreCase = true)) {
            // GitHub Actions 共享出口 IP 高发 Maven Central 429，优先走 Google 官方只读镜像，mavenCentral() 兜底
            maven("https://maven-central.storage-download.googleapis.com/maven2/")
        }
        mavenCentral()
        gradlePluginPortal()
        maven("https://maven.pkg.jetbrains.space/public/p/compose/dev")
    }
    versionCatalogs {
        create("libs") {
            from(files("../gradle/libs.versions.toml"))
        }
    }
}

rootProject.name = "build-logic"

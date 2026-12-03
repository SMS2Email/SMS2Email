pluginManagement {
  repositories {
    gradlePluginPortal()
    google()
    mavenCentral()
  }
}

dependencyResolutionManagement {
  repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
  repositories {
    google()
    mavenCentral()
    maven { url = uri("https://jitpack.io") }
    maven {
      url =
          uri(
              "https://github.com/rustls/rustls-platform-verifier/raw/maven-archive/android-release-support/maven/")
    }
  }
}

rootProject.name = "SMS2Email"

include(":app")

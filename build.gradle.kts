plugins {
  alias(libs.plugins.ktfmt)
  id("org.jetbrains.dokka")
}

group = "codes.laurence.akashic"

// A commit carrying a release tag (e.g. `0.2.0`) builds that version; any other commit builds a `-SNAPSHOT`
// (`0.2.0-3-gabc1234-SNAPSHOT`, or `0.0.0-SNAPSHOT` without tags), which can never become a Maven Central release.
version =
    providers
        .exec {
          commandLine("git", "describe", "--tags", "--match", "[0-9]*.[0-9]*.[0-9]*")
          isIgnoreExitValue = true
        }
        .standardOutput
        .asText
        .get()
        .trim()
        .let { described ->
          when {
            described.matches(Regex("""\d+\.\d+\.\d+""")) -> described
            described.isEmpty() -> "0.0.0-SNAPSHOT"
            else -> "$described-SNAPSHOT"
          }
        }

subprojects { apply(plugin = "com.ncorti.ktfmt.gradle") }

// `dokkaGenerate` writes the API reference for every published module to build/dokka/html.
dokka { moduleName = "Akashic" }

dependencies {
  dokka(project(":akashic-core"))
  dokka(project(":akashic-crypto"))
  dokka(project(":akashic-backend-postgres"))
  dokka(project(":akashic-backend-kurrent"))
}

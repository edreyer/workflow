import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
  alias(libs.plugins.kotlin.jvm)
  alias(libs.plugins.dokka)
  alias(libs.plugins.dokka.javadoc)
  alias(libs.plugins.versions)
  alias(libs.plugins.nmcp)
  `maven-publish`
  signing
}

group = "io.liquidsoftware"
version = "0.15.0"

repositories {
  mavenCentral()
}

dependencies {
  // Kotlin Coroutines
  implementation(libs.kotlinx.coroutines.core)

  // Either, Raise and Schedule are part of the public API, so consumers need Arrow on their compile classpath.
  api(platform(libs.arrow.stack))
  api(libs.arrow.core)
  api(libs.arrow.resilience)
  implementation(libs.slf4j.api)
  // Keeps the correlation ID in the SLF4J MDC across coroutine thread switches.
  implementation(libs.kotlinx.coroutines.slf4j)

  // Testing
  testImplementation(kotlin("test"))
  testImplementation(libs.kotlinx.coroutines.test)
  testImplementation(libs.logback.classic)
  // Only for the Micrometer recipe in docs/recipes.
  testImplementation(libs.micrometer.core)
}

tasks.test {
  useJUnitPlatform()
  // DocSnippetsTest reads these pages, so a docs-only change must rerun it.
  inputs.files("Readme.md", "docs/guide.md", fileTree("docs/recipes"))
  // CI passes -PtestJdk=17 to prove the published bytecode runs on it.
  providers.gradleProperty("testJdk").orNull?.let { jdk ->
    javaLauncher.set(javaToolchains.launcherFor { languageVersion.set(JavaLanguageVersion.of(jdk.toInt())) })
  }
}

// Build with JDK 25, but publish bytecode and Gradle metadata that consumers on Java 17+ can use.
val consumerJvmTarget = 17

kotlin {
  jvmToolchain(25)
  explicitApi()
  @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
  abiValidation()
  compilerOptions {
    jvmTarget.set(JvmTarget.fromTarget(consumerJvmTarget.toString()))
    freeCompilerArgs.add("-Xjdk-release=$consumerJvmTarget")
  }
}

java {
  withSourcesJar()
}

tasks.withType<JavaCompile>().configureEach {
  options.release.set(consumerJvmTarget)
}

tasks.register<Jar>("javadocJar") {
  archiveClassifier.set("javadoc")
  from(tasks.named("dokkaGeneratePublicationJavadoc"))
}

publishing {
  publications {
    create<MavenPublication>("mavenJava") {
      artifactId = "usekase"
      from(components["java"])
      artifact(tasks.named("javadocJar"))
    }
    // Points users of the old coordinates to the new ones. Only 0.15.0 needs it.
    create<MavenPublication>("relocation") {
      artifactId = "workflow"
      pom.distributionManagement {
        relocation {
          artifactId.set("usekase")
          message.set("workflow is now UseKase, and its package is io.liquidsoftware.usekase. See https://github.com/edreyer/UseKase/blob/main/docs/migrations/0.15.0.md")
        }
      }
    }
    withType<MavenPublication>().configureEach {
      pom {
        name.set("UseKase")
        description.set("Write each use case of an application as one Kotlin function with named steps, typed errors and undo.")
        url.set("https://github.com/edreyer/UseKase")
        licenses {
          license {
            name.set("MIT License")
            url.set("https://opensource.org/licenses/MIT")
          }
        }
        developers {
          developer {
            name.set("Erik Dreyer")
          }
        }
        scm {
          url.set("https://github.com/edreyer/UseKase")
          connection.set("scm:git:git://github.com/edreyer/UseKase.git")
          developerConnection.set("scm:git:ssh://github.com/edreyer/UseKase.git")
        }
      }
    }
  }
}

signing {
  sign(publishing.publications)
}

nmcp {
  publishAllPublicationsToCentralPortal {
    username.set(providers.gradleProperty("centralPortalUsername"))
    password.set(providers.gradleProperty("centralPortalPassword"))
    publishingType.set("AUTOMATIC")
  }
}

plugins {
    id("java-library")
}

val modulesWithoutGradleMetadata = listOf(
        "com.fasterxml.jackson.jr:jackson-jr-all", // TODO is there a reason not to add this?

        // 31-Oct-2025, tatu: does not depend on jackson-bom; 2.20 naming convention different
        "com.fasterxml.jackson.core:jackson-annotations",

        "com.fasterxml.jackson:jackson-bom", // does not need it
        "com.fasterxml.jackson.module:jackson-module-scala_2.11", // built with sbt
        "com.fasterxml.jackson.module:jackson-module-scala_2.12", // built with sbt
        "com.fasterxml.jackson.module:jackson-module-scala_2.13", // built with sbt
        "com.fasterxml.jackson.module:jackson-module-scala_3",     // built with sbt

        // 3rd-party managed dependencies, by XML module:
        "com.fasterxml.woodstox:woodstox-core",
        "org.codehaus.woodstox:stax2-api" // for Woodstox
)

dependencies {
    // 18-Jul-2025, tatu: Choose one or the other of these (regular vs SNAPSHOT)
    //                                                  |
    //                                                  V

    // implementation(platform("com.fasterxml.jackson:jackson-bom:+"))

    implementation(platform("com.fasterxml.jackson:jackson-bom:2.24.0-SNAPSHOT"))
    // Content filters: without them a lookup that falls through one repository is
    // repeated against the other, which can never have it (and Maven Central
    // throttles CI runners, failing the build with HTTP 429)
    repositories.maven("https://central.sonatype.com/repository/maven-snapshots") {
        mavenContent { snapshotsOnly() }
    }
}

repositories.mavenCentral {
    mavenContent { releasesOnly() }
}

configurations.all {
    // 23-Mar-2025: [#27] Reduce default snapshot TTL from 24h to none, to avoid
    //    failing (or passing, for that matter) on stale snapshots
    resolutionStrategy.cacheChangingModulesFor(0, "seconds") // always refresh SNAPSHOTs
}

// (miss-)use a component metadata rule to collect all entries from the BOM
val allJacksonModule = mutableListOf<String>()
dependencies.components.withModule("com.fasterxml.jackson:jackson-bom") {
    allVariants {
        withDependencyConstraints {
            allJacksonModule.addAll(map { it.toString() })
        }
    }
}

tasks.register("checkMetadata") {
    doLast {
        var message = ""

        configurations.compileClasspath.get().resolve() // triggers the rule above

        // Create dependencies to all Modules references in the BOM
        val allModules = resolver(allJacksonModule)
        val modulesWithGradleMetadata = allJacksonModule.filter { m -> modulesWithoutGradleMetadata.none { m.startsWith(it) } }

        // Tell Gradle to do the dependency resolution and return the result with dependency information
        val allModulesResolved = resolveJacksonModules(allModules)

        val allModulesWithoutBomDependency = mutableListOf<String>()
        allModulesResolved.forEach { component ->
            if (component.dependencies.map { it as ResolvedDependencyResult }.none { it.selected.moduleVersion!!.name == "jackson-bom" }) {
                allModulesWithoutBomDependency.add(component.moduleVersion.toString())
            }
        }
        if (allModulesWithoutBomDependency.isNotEmpty()) {
            message += "Missing dependency to 'jackson-bom'. Gradle Metadata publishing is most likely broken:\n  - ${allModulesWithoutBomDependency.joinToString("\n  - ")}\n"
        }

        // fetch again in a separate context using only the POM metadata
        repositories.all {
            (this as MavenArtifactRepository).metadataSources {
                mavenPom()
                ignoreGradleMetadataRedirection()
            }
        }
        val pomAllModules = resolver(allJacksonModule)
        val pomAllModulesResolved = resolveJacksonModules(pomAllModules)
        allModulesResolved.forEachIndexed { index, gmmModule ->
            val pomModule = pomAllModulesResolved[index]

            val pomDependencies = pomModule.dependencies.map { it.toString() }
            val gmmDependencies = gmmModule.dependencies.filter { !it.requested.displayName.startsWith("com.fasterxml.jackson:jackson-bom:") }.map { it.toString() }
            if (pomDependencies != gmmDependencies) {
                message += "Dependencies of ${pomModule.id} are wrong in Gradle Metadata:" +
                        "\n  POM:    ${pomDependencies.joinToString()}" +
                        "\n  Gradle: ${gmmDependencies.joinToString()}" +
                        "\n\n"
            }
        }

        val pomMetadataFiles = resolver(modulesWithGradleMetadata.map { "$it@pom" })
        val gradleMetadataFiles = resolver(modulesWithGradleMetadata.map { "$it@module" })
        val checksumFiles = resolver(modulesWithGradleMetadata.map { "$it@jar.md5" })

        val pomsWithoutMarker = pomMetadataFiles.files.filter { !it.readText().contains("<!-- do_not_remove: published-with-gradle-metadata -->") }.map { it.name }
        if (pomsWithoutMarker.isNotEmpty()) {
            message += "POMs without Gradle Metadata marker:\n  - ${pomsWithoutMarker.joinToString("\n  - ")}\n\n"
        }

        val checksumsFromFile = checksumFiles.associate { it.name.substringBeforeLast("-") to it.readText() }
        val checksumsFromMetadata = gradleMetadataFiles.associate { it.name.substringBeforeLast("-") to it.readText().lines().first {
            it.contains("\"md5\"") }.substringAfterLast(": \"").replace("\"", "").padStart(32, '0')
        }
        val checksumsDiff = checksumsFromFile.filter { (k,v) -> checksumsFromMetadata[k] != v }
        if (checksumsDiff.isNotEmpty()) {
            message += "Checksums in Gradle Metadata are wrong:\n  - ${checksumsDiff.keys.joinToString("\n  - ")}\n\n"
            throw RuntimeException(message)
        }

        if (message.isNotEmpty()) {
            throw RuntimeException(message)
        }
    }
}

fun resolveJacksonModules(allModules: Configuration) =
    allModules.incoming.resolutionResult.allComponents.filter {
        it.moduleVersion!!.group.startsWith("com.fasterxml.jackson") && !modulesWithoutGradleMetadata.contains(it.moduleVersion!!.module.toString())
    }

fun resolver(deps: List<String>) = configurations.detachedConfiguration(
    *deps.map { dependencies.create(it) }.toTypedArray()).also {
        it.resolutionStrategy.cacheChangingModulesFor(0, "seconds")
        // Version listings, needed for ranges of 3rd-party dependencies (Guice: "[4.0,5.0)"),
        // expire in 24h by default: so daily CI builds would always fetch them again, despite
        // caching, and fail if Maven Central throttles (HTTP 429). Does not affect SNAPSHOTs.
        // Must outlive the CI cache entries (at most 16 days old, see 'main.yml').
        // (not for 'configurations.all' above: there the BOM version itself may be dynamic)
        it.resolutionStrategy.cacheDynamicVersionsFor(24, "days") }

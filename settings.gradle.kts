// Repositories: in a release step the platform's init script (gradle -I "$QITS_GRADLE_INIT")
// replaces everything declared here with the platform's repository and mirrors, and drops what
// this file adds once it has run. The repositories below are for a build without that script:
// Google Maven and Maven Central directly, plus the platform's own Maven repository (the tunnel
// .aar) when -Pqits.domain names the estate, read with QITS_MAVEN_AUTH_USR/QITS_MAVEN_AUTH_PSW.
pluginManagement {
    repositories {
        google()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
        val domain = providers.gradleProperty("qits.domain").orNull?.takeIf { it.isNotBlank() }
        if (domain != null) {
            maven {
                name = "platform"
                url = uri("https://registry.qits.$domain/artifacts/maven/maven")
                val authUser = providers.environmentVariable("QITS_MAVEN_AUTH_USR").orNull
                val authPassword = providers.environmentVariable("QITS_MAVEN_AUTH_PSW").orNull
                if (!authUser.isNullOrEmpty() && !authPassword.isNullOrEmpty()) {
                    credentials {
                        username = authUser
                        password = authPassword
                    }
                }
            }
        }
    }
}

rootProject.name = "qits-landing-kotlinapp"
include(":app")

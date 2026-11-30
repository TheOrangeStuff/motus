pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositories { google(); mavenCentral() } }
rootProject.name = "motus"
include(":shared", ":server")
// The Docker image build has no Android SDK; it sets MOTUS_SKIP_ANDROID=1.
if (System.getenv("MOTUS_SKIP_ANDROID") == null) include(":android")

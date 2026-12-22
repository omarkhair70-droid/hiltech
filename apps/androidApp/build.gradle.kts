fun String.asBuildConfigString(): String =
    "\"" + replace("\\", "\\\\").replace("\"", "\\\"") + "\""

val hiltechApiBaseUrl = providers.gradleProperty("hiltech.apiBaseUrl")
    .getOrElse("")
val hiltechOidcIssuerUri = providers.gradleProperty("hiltech.oidcIssuerUri")
    .getOrElse("")
val hiltechOidcClientId = providers.gradleProperty("hiltech.oidcClientId")
    .getOrElse("hiltech-native")
val developmentPackage = providers.gradleProperty("hiltech.developmentPackage")
    .map(String::toBooleanStrict)
    .getOrElse(false)

plugins {
    id("com.hiltech.base")
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeCompiler)
}

android {
    namespace = "com.hiltech.android"
    compileSdk = libs.versions.androidCompileSdk.get().toInt()

    defaultConfig {
        applicationId = "com.hiltech.android"
        minSdk = libs.versions.androidMinSdk.get().toInt()
        targetSdk = libs.versions.androidTargetSdk.get().toInt()
        versionCode = providers.gradleProperty("hiltech.releaseVersionCode").map { it.toInt() }.getOrElse(1)
        versionName = providers.gradleProperty("hiltech.releaseVersion").getOrElse("0.1.0")
        manifestPlaceholders["hiltechAppName"] = "HILTECH"
        manifestPlaceholders["hiltechRedirectScheme"] = "com.hiltech.app"
        buildConfigField("String", "HILTECH_REDIRECT_SCHEME", "\"com.hiltech.app\"")
        buildConfigField(
            "String",
            "HILTECH_API_BASE_URL",
            hiltechApiBaseUrl.asBuildConfigString(),
        )
        buildConfigField(
            "String",
            "HILTECH_OIDC_ISSUER_URI",
            hiltechOidcIssuerUri.asBuildConfigString(),
        )
        buildConfigField(
            "String",
            "HILTECH_OIDC_CLIENT_ID",
            hiltechOidcClientId.asBuildConfigString(),
        )

    }

    buildTypes {
        if (developmentPackage) {
            require(hiltechApiBaseUrl.startsWith("https://") && hiltechOidcIssuerUri.startsWith("https://")) {
                "The remote development APK requires HTTPS API and OIDC endpoints."
            }
            debug {
                applicationIdSuffix = ".development"
                manifestPlaceholders["hiltechAppName"] = "HILTECH Development"
                manifestPlaceholders["hiltechRedirectScheme"] = "com.hiltech.app.development"
                buildConfigField("String", "HILTECH_REDIRECT_SCHEME", "\"com.hiltech.app.development\"")
            }
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation(project(":shared:core"))
    implementation(libs.compose.foundation)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.work.runtime)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.ktor.client.core)
}

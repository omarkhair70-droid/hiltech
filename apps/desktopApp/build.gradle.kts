import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    id("com.hiltech.base")
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

dependencies {
    implementation(project(":shared:core"))
    implementation(compose.desktop.currentOs)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.ktor.client.core)
    testImplementation(kotlin("test"))
    testImplementation(compose.material3)
}

val testRuntimeClasspath = sourceSets["test"].runtimeClasspath
val hiltechDesktopLauncherProperties = listOf(
    "hiltech.apiBaseUrl",
    "hiltech.oidcIssuerUri",
    "hiltech.oidcClientId",
)
val developmentPackage = providers.gradleProperty("hiltech.developmentPackage")
    .map(String::toBooleanStrict)
    .getOrElse(false)

// Hosted Linux evidence jobs render real Compose windows without GPU access.
// Keep this limited to evidence JavaExec tasks, never the production launcher.
tasks.withType<JavaExec>().configureEach {
    if (name.startsWith("renderPhase") && System.getenv("CI") == "true" &&
        System.getProperty("os.name").startsWith("Linux", ignoreCase = true)
    ) {
        systemProperty("skiko.renderApi", "SOFTWARE")
    }
}

tasks.register<JavaExec>("runOidcProviderSmoke") {
    group = "verification"
    description = "Runs the Phase 1 native OIDC provider smoke harness."
    dependsOn(tasks.named("testClasses"))
    classpath = testRuntimeClasspath
    mainClass.set(
        "com.hiltech.desktop.evidence.NativeOidcProviderSmokeKt",
    )

    System.getenv("HILTECH_OIDC_TRUST_STORE")
        ?.takeIf { it.isNotBlank() }
        ?.let {
            systemProperty(
                "javax.net.ssl.trustStore",
                it,
            )
        }
    System.getenv("HILTECH_OIDC_TRUST_STORE_PASSWORD")
        ?.takeIf { it.isNotBlank() }
        ?.let {
            systemProperty(
                "javax.net.ssl.trustStorePassword",
                it,
            )
        }
}

tasks.register<JavaExec>("renderPhase1ShellEvidence") {
    group = "verification"
    description = "Renders Phase 1 production Desktop shell evidence."
    dependsOn(tasks.named("testClasses"))
    classpath = testRuntimeClasspath
    mainClass.set(
        "com.hiltech.desktop.evidence.Phase1ShellRenderEvidenceKt",
    )
}

compose.desktop {
    application {
        mainClass = "com.hiltech.desktop.MainKt"
        hiltechDesktopLauncherProperties.forEach { property ->
            providers.gradleProperty(property).orNull?.let { value ->
                jvmArgs("-D$property=$value")
            }
        }

        nativeDistributions {
            targetFormats(TargetFormat.Exe, TargetFormat.Msi)
            packageName = if (developmentPackage) "HILTECH Development" else "HILTECH"
            packageVersion = providers.gradleProperty("hiltech.releaseVersion").getOrElse("0.1.1")
            // DesktopIdentityRuntime binds the native browser callback on loopback.
            modules("jdk.httpserver")
            windows {
                perUserInstall = true
                upgradeUuid = if (developmentPackage) "328dfab7-89aa-4ede-a636-d44d2f8ce0c5" else "c6fb84f4-f9b9-36ed-bfea-9d872b1be327"
                menu = true
                menuGroup = if (developmentPackage) "HILTECH Development" else "HILTECH"
            }
        }
    }
}


tasks.register<JavaExec>("renderPhase3OnboardingEvidence") {
    group = "verification"
    description = "Renders Phase 3 onboarding Desktop human-flow evidence."
    dependsOn(tasks.named("testClasses"))
    classpath = testRuntimeClasspath
    mainClass.set(
        "com.hiltech.desktop.evidence.Phase3OnboardingRenderEvidenceKt",
    )
}


tasks.register<JavaExec>("renderPhase3AssignmentChangeEvidence") {
    group = "verification"
    description = "Renders Phase 3 workforce assignment change Desktop human-flow evidence."
    dependsOn(tasks.named("testClasses"))
    classpath = testRuntimeClasspath
    mainClass.set(
        "com.hiltech.desktop.evidence.Phase3AssignmentChangeRenderEvidenceKt",
    )
}


tasks.register<JavaExec>("renderPhase3OffboardingEvidence") {
    group = "verification"
    description = "Renders Phase 3 offboarding Desktop human-flow evidence."
    dependsOn(tasks.named("testClasses"))
    classpath = testRuntimeClasspath
    mainClass.set(
        "com.hiltech.desktop.evidence.Phase3OffboardingRenderEvidenceKt",
    )
}


tasks.register<JavaExec>("renderPhase4ProjectSiteEvidence") {
    group = "verification"
    description = "Renders Phase 4 Project/Site Desktop human-flow evidence."
    dependsOn(tasks.named("testClasses"))
    classpath = testRuntimeClasspath
    mainClass.set(
        "com.hiltech.desktop.evidence.Phase4ProjectSiteRenderEvidenceKt",
    )
}

tasks.register<JavaExec>("renderPhase4PlanningEvidence") {
    group = "verification"
    description = "Renders Phase 4 Slice 02 planning structure human-flow evidence."
    dependsOn(tasks.named("testClasses"))
    classpath = testRuntimeClasspath
    mainClass.set(
        "com.hiltech.desktop.evidence.Phase4PlanningRenderEvidenceKt",
    )
}


tasks.register<JavaExec>("renderPhase4WorkEvidence") {
    group = "verification"
    description = "Renders Phase 4 Slice 03 WorkOrder policy-binding human proof."
    dependsOn(tasks.named("testClasses"))
    classpath = testRuntimeClasspath
    mainClass.set(
        "com.hiltech.desktop.evidence.Phase4WorkPlanningRenderEvidenceKt",
    )
}


tasks.register<JavaExec>("renderPhase4ReadinessAssignmentEvidence") {
    group = "verification"
    description = "Renders Phase 4 Slice 04 readiness and WorkAssignment human proof."
    dependsOn(tasks.named("testClasses"))
    classpath = testRuntimeClasspath
    mainClass.set(
        "com.hiltech.desktop.evidence.Phase4ReadinessAssignmentRenderEvidenceKt",
    )
}


tasks.register<JavaExec>("renderPhase4Slice05Evidence") {
    group = "verification"
    description = "Renders Phase 4 Slice 05 review, progress, health and hold human proof."
    dependsOn(tasks.named("testClasses"))
    classpath = testRuntimeClasspath
    mainClass.set(
        "com.hiltech.desktop.evidence.Phase4Slice05RenderEvidenceKt",
    )
}

tasks.register<JavaExec>("renderPhase5WarehouseEvidence") {
    group = "verification"
    description = "Captures synthetic Warehouse Setup and import-review renders."
    dependsOn(tasks.named("testClasses"))
    classpath = testRuntimeClasspath
    mainClass.set("com.hiltech.desktop.evidence.Phase5WarehouseRenderEvidenceKt")
}

tasks.register<JavaExec>("renderCommercialRenewalEvidence") {
    group = "verification"
    description = "Renders and exercises the Commercial renewal form in Arabic and English."
    dependsOn(tasks.named("testClasses"))
    classpath = testRuntimeClasspath
    mainClass.set("com.hiltech.desktop.evidence.CommercialRenewalRenderEvidenceKt")
}

tasks.register<JavaExec>("renderProjectFinanceEvidence") {
    group = "verification"
    description = "Renders the current project finance records and opens source references in both languages."
    dependsOn(tasks.named("testClasses"))
    classpath = testRuntimeClasspath
    mainClass.set("com.hiltech.desktop.evidence.ProjectFinanceRenderEvidenceKt")
}

tasks.register<JavaExec>("renderFixedAssetEvidence") {
    group = "verification"
    description = "Renders posted fixed asset cutover and sale treatments in both languages."
    dependsOn(tasks.named("testClasses"))
    classpath = testRuntimeClasspath
    mainClass.set("com.hiltech.desktop.evidence.FixedAssetRenderEvidenceKt")
}

tasks.register<JavaExec>("verifyServicePayableRecovery") {
    group = "verification"
    description = "Exercises purchased-service command recovery and denied access in the Desktop Compose UI."
    dependsOn(tasks.named("testClasses"))
    classpath = testRuntimeClasspath
    mainClass.set("com.hiltech.desktop.evidence.ServicePayableRecoveryEvidenceKt")
}

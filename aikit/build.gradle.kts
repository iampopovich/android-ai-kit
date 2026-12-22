// AI assistant for any Android app: provider wizard, key storage, streaming chat with tools, user context and memory.
// No DI framework inside, no INTERNET permission (the host app declares it), no words about any app domain.
plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    `maven-publish`
}

// group:name is what Gradle matches when an app includes this build with includeBuild.
group = "io.github.iampopovich"
version = providers.gradleProperty("VERSION").get()

kotlin {
    explicitApi()
}

android {
    namespace = "io.github.iampopovich.aikit"
    compileSdk {
        version = release(37)
    }
    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
    }
    resourcePrefix = "aikit_"
    lint {
        error += listOf("MissingTranslation", "ExtraTranslation", "MissingQuantity")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
    }
    publishing {
        singleVariant("release") { withSourcesJar() }
    }
}

dependencies {
    // Types of these are in the public API.
    api(libs.kotlinx.serialization.json)
    api(libs.kotlinx.coroutines.core)

    implementation(libs.koog.agents)
    // OpenAI and Anthropic clients come with koog-agents.
    implementation(libs.koog.openrouter)
    implementation(libs.koog.google)
    implementation(libs.koog.deepseek)
    implementation(libs.koog.mistral)
    implementation(libs.koog.ollama)
    // DataMigration is part of the API (AiStores).
    api(libs.androidx.datastore.preferences)

    // Models on the phone. A host that wants a small APK excludes the group com.google.ai.edge.litertlm.
    implementation(libs.litertlm.android)
    implementation(libs.androidx.work.runtime)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.markdown.renderer.m3)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    // Not debugImplementation: the test activity would end up in debug builds of the host app.
    testImplementation(libs.androidx.compose.ui.test.manifest)
}

publishing {
    publications {
        register<MavenPublication>("release") {
            artifactId = "aikit"
            afterEvaluate { from(components["release"]) }
        }
    }
}

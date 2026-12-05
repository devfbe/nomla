/*
 * Copyright (C) 2014 Andrew Comminos
 * Copyright (C) 2026 The Nomla Authors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

import com.android.build.api.variant.ResValue

plugins {
    id("nomla.android.application")
}

// Signing configs live in gitignored Groovy scripts next to this file; beta overrides release.
listOf("signing.gradle", "signing-beta.gradle").map(::file).filter { it.exists() }.forEach { apply(from = it) }

base {
    archivesName = "nomla"
}

// --always because CI clones have no tags.
val gitDescribe = providers.exec {
    commandLine("git", "describe", "--tags", "--match", "[0-9]*.[0-9]*.[0-9]*", "--always")
}.standardOutput.asText.get().trim()

// Build time shown on the about screen: the commit time, so that two builds of one commit are
// byte-identical (F-Droid rebuilds the release and ships it only if it matches ours).
val commitTimeMillis = providers.exec {
    commandLine("git", "log", "-1", "--format=%ct")
}.standardOutput.asText.get().trim().toLong() * 1000L

android {
    namespace = "koeln.becker.nomla"

    defaultConfig {
        applicationId = "koeln.becker.nomla"
        // Remember: a news string (app_news_items_*) in src/main/res/values*/strings.xml
        // and its entry in NEWS_ITEMS in src/main/java/koeln/becker/nomla/ui/DialogUtils.kt
        //     code:XYYZZbb (bb for build)
        versionCode = 20100
        versionName = gitDescribe

        buildConfigField("long", "TIMESTAMP", "${commitTimeMillis}L")
        buildConfigField("String", "VERSIONTAG", "\"${gitDescribe.split("-")[0]}\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildFeatures {
        viewBinding = true
        // For the per-variant channel_search_authority string (androidComponents below).
        resValues = true
    }

    flavorDimensions += "release"
    productFlavors {
        create("foss") {
            dimension = "release"
            applicationId = "koeln.becker.nomla"
        }
        create("beta") {
            dimension = "release"
            applicationId = "koeln.becker.nomla.beta"
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            (signingConfigs.findByName("beta") ?: signingConfigs.findByName("release"))?.let { signingConfig = it }
        }
        getByName("debug") {
            versionNameSuffix = "-debug"
            signingConfigs.findByName("beta")?.let { signingConfig = it }
        }
    }

    // Play would otherwise install only the device language's resources, and the in-app language
    // picker (setApplicationLocales) could switch to a language that is not on the phone.
    bundle {
        language {
            enableSplit = false
        }
    }

    packaging {
        resources {
            // protoc inputs shipped by protobuf-javalite; the lite runtime never reads them.
            excludes += "/google/protobuf/**"
            excludes += "/core/java_features_proto-descriptor-set.proto.bin"
            // bcprov, bcpkix and bcutil each ship one; merged so no notice is dropped.
            merges += "META-INF/LICENSE.md"
        }
    }

    lint {
        // Plural forms missing from a translation are reported, not fatal.
        warning += "MissingQuantity"
        // A broken android:dataExtractionRules reference would silently re-enable cloud backup of
        // server passwords and the client certificate.
        error += "DataExtractionRules"
    }
}

androidComponents {
    // The search suggestion authority follows the applicationId, as the provider's manifest entry does.
    onVariants { variant ->
        variant.resValues.put(
            variant.makeResValueKey("string", "channel_search_authority"),
            ResValue("${variant.applicationId.get()}.channel.ChannelSearchProvider"),
        )
    }
    // betas may be released every minute
    onVariants(selector().withFlavor("release" to "beta")) { variant ->
        variant.outputs.forEach { output ->
            output.versionCode.set((System.currentTimeMillis() / 60000L).toInt())
        }
    }
}

dependencies {
    implementation(project(":libraries:core"))
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.activity)
    implementation(libs.androidx.cardview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.fragment)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.viewpager2)
    implementation(libs.material)
    implementation(libs.androidx.preference)
    implementation(libs.coil.core)
    implementation(libs.coil.network.okhttp)
    implementation(libs.okhttp)

    testImplementation(libs.bundles.unit.test)
    testImplementation(testFixtures(project(":libraries:core")))
    testImplementation(libs.androidx.fragment.testing)
    testImplementation(libs.okhttp.mockwebserver)
    // Writes the EXIF orientation of test images; the app leaves EXIF to ImageDecoder.
    testImplementation(libs.androidx.exifinterface)
    androidTestImplementation(libs.bundles.android.test)
    // A manifest-only artifact: it must reach the merged debug manifest Robolectric reads.
    debugImplementation(libs.androidx.fragment.testing.manifest)
}

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "ru.example.meetingrecorder"
    compileSdk = 34

    defaultConfig {
        applicationId = "ru.example.meetingrecorder"
        if (!providers.gradleProperty("inPlace").isPresent) applicationIdSuffix = ".v2"
        minSdk = 24
        targetSdk = 34
        versionCode = 3
        versionName = "2.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    sourceSets["main"].apply {
        assets.srcDir("build/generated/aurel/assets")
        jniLibs.srcDir("build/generated/aurel/jniLibs")
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }

    buildFeatures {
        viewBinding = true
    }
}

dependencies {
    androidTestImplementation("androidx.test:runner:1.5.2")
    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.13")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
}

val prepareCore by tasks.registering(Exec::class) {
    workingDir(rootDir)
    inputs.files(rootProject.fileTree("core/src"), rootProject.fileTree("scripts"),
        rootProject.file("core/Cargo.toml"), rootProject.file("core/Cargo.lock"))
    outputs.dir(layout.buildDirectory.dir("generated/aurel"))
    commandLine("bash", "scripts/prepare-core.sh")
}
tasks.named("preBuild").configure { dependsOn(prepareCore) }

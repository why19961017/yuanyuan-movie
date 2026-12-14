plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val releaseSigning = listOf(
    "YY_RELEASE_KEYSTORE", "YY_RELEASE_STORE_PASSWORD", "YY_RELEASE_KEY_ALIAS", "YY_RELEASE_KEY_PASSWORD"
).associateWith { providers.environmentVariable(it) }

android {
    namespace = "com.yuanyuan.movie"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.yuanyuan.movie"
        minSdk = 24
        targetSdk = 34
        versionCode = 113
        versionName = "2.3.42"
        vectorDrawables { useSupportLibrary = true }
        // 只打包中文/英文资源，去掉 Material 等库自带的几十种语言字符串
        resourceConfigurations += listOf("zh-rCN", "zh", "en")
    }

    signingConfigs {
        create("release") {
            storeFile = releaseSigning.getValue("YY_RELEASE_KEYSTORE").orNull?.let { file(it) }
            storePassword = releaseSigning.getValue("YY_RELEASE_STORE_PASSWORD").orNull
            keyAlias = releaseSigning.getValue("YY_RELEASE_KEY_ALIAS").orNull
            keyPassword = releaseSigning.getValue("YY_RELEASE_KEY_PASSWORD").orNull
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        viewBinding = true
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.systemProperty("robolectric.logging", "stdout")
            it.useJUnit {
                excludeCategories("com.yuanyuan.movie.IntegrationTest")
            }
        }
    }
    packaging {
        resources.excludes += setOf("META-INF/AL2.0", "META-INF/LGPL2.1")
    }
}

val checkReleaseSigning = tasks.register("checkReleaseSigning") {
    doLast {
        check(releaseSigning.values.all { !it.orNull.isNullOrBlank() }) {
            "Set ${releaseSigning.keys.joinToString()} before packaging a release."
        }
    }
}

tasks.matching { it.name == "packageRelease" || it.name == "signReleaseBundle" }.configureEach {
    dependsOn(checkReleaseSigning)
}

tasks.register<Test>("integrationTest") {
    group = "verification"
    description = "Runs live-network tests annotated with @Category(IntegrationTest::class)."
    dependsOn(
        "compileDebugUnitTestKotlin",
        "compileDebugUnitTestJavaWithJavac",
        "processDebugUnitTestJavaRes",
        "generateDebugUnitTestConfig",
        "packageDebugUnitTestForUnitTest"
    )
    useJUnit {
        includeCategories("com.yuanyuan.movie.IntegrationTest")
    }
}

afterEvaluate {
    val debugTestTask = tasks.named<Test>("testDebugUnitTest").get()
    tasks.named<Test>("integrationTest").configure {
        testClassesDirs = debugTestTask.testClassesDirs
        classpath = debugTestTask.classpath
        doFirst {
            systemProperties.putAll(debugTestTask.systemProperties)
            jvmArgs = debugTestTask.jvmArgs
            workingDir = debugTestTask.workingDir
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.viewpager2:viewpager2:1.1.0")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.7.0")
    implementation("androidx.activity:activity-ktx:1.9.0")
    implementation("androidx.fragment:fragment-ktx:1.7.1")
    implementation("androidx.profileinstaller:profileinstaller:1.3.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.0")
    implementation("com.google.android.flexbox:flexbox:3.0.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.google.code.gson:gson:2.11.0")
    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.5.1")
    implementation("androidx.media3:media3-ui:1.5.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.12.2")
    testImplementation("androidx.test:core:1.5.0")
}

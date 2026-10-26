plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.example.drowsinessdetectionapp"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.example.drowsinessdetectionapp"
        minSdk = 26                              // MediaPipe Tasks butuh minimal 24
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
    }

    // Model face_landmarker.task tidak boleh dikompres di dalam APK supaya MediaPipe bisa memuatnya langsung.
    androidResources { noCompress += "task" }

    buildTypes {
        release {
            optimization {
                enable = true
                packageScope = setOf("androidx.**", "kotlin.**", "kotlinx.**")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}

dependencies {
    // Tampilan memakai XML View (bukan Compose): ComponentActivity dari activity-ktx.
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)

    // Kamera
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)

    // MediaPipe Face Landmarker
    implementation(libs.mediapipe.tasks.vision)

    // Tes JVM (DrowsinessLogicTest, ReportTest)
    testImplementation(libs.junit)
}

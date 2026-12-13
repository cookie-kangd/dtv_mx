plugins {
  kotlin("multiplatform")
  id("com.android.library")
  id("org.jetbrains.kotlin.plugin.compose")
  id("org.jetbrains.compose")
  kotlin("plugin.serialization")
}

kotlin {
  androidTarget()

  sourceSets {
    val commonMain by getting {
      dependencies {
        implementation(compose.runtime)
        implementation(compose.foundation)
        implementation(compose.material)
        implementation(compose.material3)
        implementation(compose.materialIconsExtended)
        implementation(compose.ui)

        val ktorVersion = "2.3.13"
        implementation("io.ktor:ktor-client-core:$ktorVersion")
        implementation("io.ktor:ktor-client-content-negotiation:$ktorVersion")
        implementation("io.ktor:ktor-serialization-kotlinx-json:$ktorVersion")

        // 与 Kotlin 2.2 配套的稳定版：协程保持 1.10.2（1.11 起要求更高 Kotlin），
        // 序列化升到 1.9.0（1.10+ 的元数据由 Kotlin 2.3 编译）。
        implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
        implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.9.0")

        // 毛玻璃（glassmorphism）效果：底栏浮岛的背景模糊。0.7.3 是兼容 CMP 1.6.x 的最新版。
        val hazeVersion = "0.7.3"
        implementation("dev.chrisbanes.haze:haze:$hazeVersion")
        implementation("dev.chrisbanes.haze:haze-materials:$hazeVersion")
      }
    }

    val commonTest by getting {
      dependencies {
        implementation(kotlin("test"))
      }
    }

    val androidMain by getting {
      dependencies {
        val ktorVersion = "2.3.13"
        implementation("io.ktor:ktor-client-cio:$ktorVersion")
        implementation("io.ktor:ktor-client-okhttp:$ktorVersion")
        implementation("io.ktor:ktor-client-logging:$ktorVersion")
        implementation("io.ktor:ktor-client-websockets:$ktorVersion")
        implementation("io.ktor:ktor-server-core:$ktorVersion")
        implementation("io.ktor:ktor-server-cio:$ktorVersion")
        implementation("io.ktor:ktor-server-content-negotiation:$ktorVersion")
        implementation("io.ktor:ktor-serialization-kotlinx-json:$ktorVersion")
        implementation("org.mozilla:rhino:1.7.14")
        implementation("com.squareup.okhttp3:okhttp:4.12.0")
        implementation("io.coil-kt:coil-compose:2.7.0")
        implementation("com.google.zxing:core:3.5.4")
        implementation("com.journeyapps:zxing-android-embedded:4.3.0")
        implementation("app.cash.quickjs:quickjs-android:0.9.2")
        // core-ktx 1.18 / activity-compose 1.13：仍要求 compileSdk 36 + AGP 8.9.1，
        // 与当前工具链匹配；再往上的 1.19 / 1.14 起要求 compileSdk 37 + AGP 9.1。
        implementation("androidx.core:core-ktx:1.18.0")
        implementation("androidx.activity:activity-compose:1.13.0")

        // media3 1.11.1：需要 Kotlin 2.2 元数据，随本次工具链升级一起解禁。
        // 解码器回退、HLS 解析与播放器缓冲逻辑均有性能修复。
        val media3Version = "1.11.1"
        implementation("androidx.media3:media3-exoplayer:$media3Version")
        implementation("androidx.media3:media3-exoplayer-hls:$media3Version")
        implementation("androidx.media3:media3-datasource:$media3Version")
        implementation("androidx.media3:media3-ui:$media3Version")
      }
    }
  }
}

android {
  namespace = "dtv.mobile.shared"
  compileSdk = 36
  buildToolsVersion = "36.1.0"

  defaultConfig {
    minSdk = 24
  }

  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
    // minSdk 低于 26 时 java.time 等 API 需要脱糖
    isCoreLibraryDesugaringEnabled = true
  }
}

dependencies {
  coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
}

plugins {
  // Keep versions centralized here for a small repo.
  // Compose Multiplatform: https://github.com/JetBrains/compose-multiplatform
  //
  // 0.3.0 工具链整体升级（需与 gradle/wrapper 的 8.14.3 配套）：
  // - AGP 8.5.2 → 8.13.2：正式支持 compileSdk 36，去掉 suppressUnsupportedCompileSdk 兜底；
  // - Kotlin 2.0.21 → 2.2.21 + Compose MP 1.6.11 → 1.9.3：Compose 编译器优化（强跳过默认开启，
  //   减少不必要重组）、K2 编译器更快的增量编译；
  // - 该组合也让 media3 能升到 1.11.1（1.11 依赖 kotlin-stdlib 2.2，旧编译器无法读取其元数据）。
  kotlin("multiplatform") version "2.2.21" apply false
  kotlin("android") version "2.2.21" apply false
  id("org.jetbrains.kotlin.plugin.compose") version "2.2.21" apply false
  id("org.jetbrains.compose") version "1.9.3" apply false
  id("com.android.application") version "8.13.2" apply false
  id("com.android.library") version "8.13.2" apply false
  kotlin("plugin.serialization") version "2.2.21" apply false
}

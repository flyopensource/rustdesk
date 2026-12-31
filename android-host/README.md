# RustDesk Host（Android 原生仅被控版）

这是与 Flutter 应用分开构建的 ARM64 应用。使用 Kotlin、XML、Android MediaProjection 和原有 Rust 服务。版本跟随 Flutter 工程。覆盖安装需要沿用原包名和签名，版本码不得降低。**不要先卸载**，卸载会清除设备身份。

## 本地构建

使用 Linux、JDK 17、Gradle 8.11.1、Android SDK 36、NDK r28c、cargo-ndk 及 Rust 的 `aarch64-linux-android` 目标。沿用现有 Android ARM64 vcpkg 配置，`$VCPKG_ROOT/installed/arm64-android` 需要包含媒体库、liboboe 和 libndk_compat。先准备好仓库子模块和 Cargo 缓存。

在本地加载现有私有注册环境，设置 `ANDROID_HOME`、`ANDROID_NDK_HOME` 和 `VCPKG_ROOT`。签名复用 `flutter/android/key.properties` 和它引用的 keystore。需要 Android Build Tools 36.0.0（可用 `BUILD_TOOLS_VERSION` 调整）、Python 3 和仓库本机 Gradle wrapper 或 PATH 中的 Gradle。从仓库根目录运行以下命令。

```bash
android-host/build-apk.sh
```

脚本依次构建 Rust 库、组装 Release、验证包名与签名、检查 ARM64 库及 JNI 接口，生成 APK、R8 mapping.txt 和 SHA256SUMS。默认输出到 `android-host/build/releases/<时间戳>/`，可设置 `OUTPUT_DIR` 指向新目录。设置 `EXPECTED_SIGNER_SHA256` 可额外比对旧包的签名证书 SHA-256 指纹（小写十六进制，无冒号）。单独构建原生库可用 `android-host/build-native.sh`。

本地私有环境需提供 `RUD_CFG_URL`、`RUD_CFG_SECRETBOX_KEY_B64`、`RUD_CFG_VERIFY_PUBLIC_KEY_B64`、`RUD_DEVICE_ENROLLMENT_KEY_B64`。仓库仅保存变量名。APK 内包含注册与解密材料，应限制分发范围。请勿提交私有环境、签名文件、编译缓存和构建产物。

## 可选的本地品牌

直接运行脚本使用 RustDesk 默认名称、包名和图标。定制 Release 时，把配置和图标保存在 Git 仓库外，通过同一个入口调用原生或 Flutter 打包脚本。

```bash
python3 flutter/android/with-branding.py "$BRAND_DIR" android-host/build-apk.sh
python3 flutter/android/with-branding.py "$BRAND_DIR" flutter/build_android_local_release.sh
```

在 `$BRAND_DIR/brand.json` 中设置 `appName`（显示名称）、`packageName`（Android 应用 ID）和 `apkName`（文件名前缀）。图标可按 `flutter/android/app/src/main/res/` 下的目录结构放在 `$BRAND_DIR/res/`，包括五种密度的启动、圆形、前景、通知图标及可选的背景色 XML。也可以在品牌目录直接放正方形的 `icon.png` 和透明底白色的 `notification.png`，脚本用 Pillow 按各分辨率生成图标，优先于对应的分密度图片。自适应图标的主体请留出裁切边距。

覆盖安装时保持包名和签名不变。切换品牌时重新编译 Rust 库，避免复用带旧名称的翻译。品牌资源仅在打包期间通过临时目录加载。

## 共享代码与合并检查

* `android-host` 是独立 Gradle 工程。app 直接编译旧工程的采集、输入、剪贴板和文件服务源码，排除原 Flutter Activity、文档选择器和启动广播。原生 Application 继承公共初始化逻辑。保留 `ffi.FFI` 和服务的原命名空间。
* Cargo 的 `android-host` feature 复用现有 Rust 侧的移动端接口，排除 Dart 生成的绑定和控制端入口。APK 不需要 Flutter 引擎及 Dart 资源。保留 H.264/H.265 硬件编码和 VP8/VP9 回退，关闭 AV1。Rust 通知保留简中、繁中和英语。
* 合并上游后检查 `MainService` 回调、`ffi.kt` 与 Rust JNI 导出、连接 JSON 字段、服务关闭路径。版本号从 `flutter/pubspec.yaml` 读取，ARM64 版本码沿用 Flutter 分架构规则（2000 加构建号）。升级时复核版本码规则与 Android 编译参数。常规 Flutter 构建不要传入 `android-host`。
* 用原签名的旧包做覆盖测试，确认本机 ID、原配置、无障碍服务组件和配置目录不变。检查取消授权、连续两轮共享启停、退到后台、横竖屏、远端接入确认和断开。联网真机还需验证托管注册、输入、文件、音频与聊天。

## 使用边界

本机点击“开始共享”后按系统提示授权。停止共享会关闭连接并释放录屏。设备管理策略和密码沿用原 Rust 配置。启用“开机提醒共享”后通过通知打开应用，仍需本机确认共享。原生版不执行旧版的 root 自动授权流程，不提供主动连接入口。原生版只提供托管存储权限入口，没有移植 Flutter 文档选择器。

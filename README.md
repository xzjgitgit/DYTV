# DYTV

面向 Android TV / 投影仪 / 电视盒子的抖音第三方原生大屏客户端，纯 Java + Media3 ExoPlayer，无 WebView、无平台 `.so`，单包通用 ARMv7 / ARM64 / x86 / x86_64。

本项目基于 [Amor5207/douyin-tv](https://github.com/Amor5207/douyin-tv) 2.0.6 二次开发，调整为最低兼容 **Android 5.0（API 21）**。

## 构建

无需 Gradle，使用 Android SDK 工具链直接构建：

```sh
ANDROID_SDK_ROOT="D:/android-build-env/sdk" JAVA_HOME="D:/android-build-env/jdk/jdk-17.0.21.1+2" sh build.sh
```

当前 `build.sh` 自动使用 `build-tools/34.0.0` 与 `platforms/android-34`；如更换环境，设置 `ANDROID_SDK_ROOT` 与 `JAVA_HOME` 即可。首次构建会自动拉取 Media3 1.5.1 依赖并预编译 DEX。

版本号（`versionName`/`versionCode`）与 `minSdk`/`targetSdk` 以 `AndroidManifest.xml` 为唯一来源，`build.sh` 自动读取，发包时只改清单即可；临时覆盖可用环境变量 `DYTV_VERSION_NAME`、`DYTV_VERSION_CODE`、`DYTV_MIN_SDK`、`DYTV_TARGET_SDK`。当前基线 `minSdk 21 / targetSdk 34`。

如需更换，可用环境变量覆盖：

```sh
DYTV_VERSION_NAME=1.0.4 DYTV_VERSION_CODE=5 \
DYTV_KEYSTORE="..." DYTV_STORE_PASS="..." sh build.sh
```

## 排障与日志

诊断日志在后台自动记录（播放器状态、host、错误码、崩溃堆栈，不含 URL 参数 / Cookie / 令牌），1MB 轮转、重复日志自动节流，电视界面不提供查看或清空按钮。需要排查时按需调用：

- 局域网遥控服务（8899–8909，端口被占用自动顺延）默认开启但**所有接口均需访问令牌**：在电视「手机遥控与投屏」页扫码或读取二维码下方的地址，其中 `t=` 参数即为令牌；带令牌访问 `http://<电视IP>:8899/api/log?lines=200&t=<令牌>`、`.../api/crash?t=<令牌>`，不带令牌返回 `401`。也可用 `-H "X-DYTV-Token: <令牌>"`。
- 设置页「我的 → 设置 → 局域网服务」可完全关闭该服务（关闭后不监听端口），或「更换令牌并开启」使旧二维码/旧链接立即失效。采集脚本支持 `DYTV_TOKEN=<令牌> sh tools/adb-debug.sh`，详见 `docs/DEBUG.md`。

## 自有化标识

- 包名 `com.xzjgitgit.dytv`；`UpdateFileProvider` 的 `android:authorities` 与之保持一致；显示名为 `DYTV`（`res/values/strings.xml` 与 `Ui.wordmark()`）。

## 协议与致谢

本项目沿用上游的 [GNU GPL v3](LICENSE) 协议，保留原作者 [@Amor5207](https://github.com/Amor5207) 及上游贡献者（详见上游 README「致谢」）的版权与贡献说明。本项目仅供个人学习与研究使用，与抖音及其关联公司无关。

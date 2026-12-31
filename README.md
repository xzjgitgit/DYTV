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

- **依赖裁剪约定**：本项目固定使用 `d8` 合并 dex，**不使用 R8 裁剪/混淆**（混淆会改类名并影响后续排查与堆栈定位；上游第三方库占包体大头，裁剪收益有限）。
- 每次构建会先清空 `build/classes`、`build/gen`、`build/dex` 等中间产物，避免删改源文件后旧 `.class` 残留；预编译的 `libs/media3/deps_dex.jar` 作为缓存保留，升级 Media3 等依赖时用 `DYTV_REBUILD_DEPS=1 sh build.sh` 强制重建。
- 渠道注入（更新清单分流）：默认 `stable`，构建 `test` 渠道包用 `DYTV_CHANNEL=test sh build.sh`，脚本会生成注入 `douyin.update.channel=test` 的清单副本并输出 `build/DYTV-<版本>-test.apk`，不改动源码清单；客户端据此读取 `update/test.json`。

默认使用专属签名 `D:/android-build-env/dytv-release.jks`（密钥密码在同目录 `dytv-signing.properties`，两者都在项目外、不进 Git）。如需更换，可用环境变量覆盖：

```sh
DYTV_VERSION_NAME=1.0.4 DYTV_VERSION_CODE=5 \
DYTV_KEYSTORE="..." DYTV_STORE_PASS="..." sh build.sh
```

## 自有更新（GitHub + 国内镜像）

更新清单托管在本仓库 `update/stable.json`（正式渠道）与 `update/test.json`（测试渠道 `DYTV_CHANNEL=test`，检查间隔更短），客户端按 `UpdateConfig.java` 中的顺序依次尝试 `raw.githubusercontent.com` 及国内镜像，任一成功即生效，无需自建服务器。

APK 下载同样自动多源回退：先试清单 `mirrors`（可选），再试主 `url`，随后对 GitHub Release 地址自动派生 7 个加速镜像（`gh-proxy.com`、`ghfast.top`、`gh-proxy.org`、`hk.gh-proxy.com`、`edgeone.gh-proxy.com`、`ghproxy.net`、`gh.llkk.cc`）；每个源支持断点续传并通过 SHA-256 校验后才落盘，全部失败时弹窗提供「打开下载页」手动下载。

发版步骤（自动，GitHub Actions）：先把 `AndroidManifest.xml` 的 `versionName`/`versionCode` 递增并推送到 `main`，然后 `git tag -a vX.Y.Z -m "DYTV X.Y.Z" && git push origin vX.Y.Z`。`.github/workflows/release.yml` 会在云端构建签名 APK、创建 GitHub Release 上传 `DYTV-<版本>.apk`，并把实际 SHA-256/大小/下载地址写回 `update/stable.json` 与 `update/test.json`（`update: true`，发布即上线）后提交到 `main`。

首次启用需在仓库 **Settings → Secrets and variables → Actions** 配置两个 Repository secret：`KEYSTORE_BASE64`（`dytv-release.jks` 的单行 base64）和 `SIGNING_PASSWORD`（签名库与 key 同一密码）。Actions 构建产物与本地构建同签名、同 versionCode，但 zip 内时间戳不同导致 SHA-256 不同属正常，更新清单的 `sha256`/`size` 以 Actions 自动回写为准。

手动发版仍可用：构建 APK 后上传到 GitHub Release，再手改 `update/stable.json`、`update/test.json` 的 `update`、`versionName`、`versionCode`、`url`、`sha256`、`size`、`notes`（如需自定义下载源可加 `mirrors` 数组）。仓库名若改动，只需改 `UpdateConfig.REPO` 一处。

## 排障与日志

诊断日志在后台自动记录（播放器状态、host、错误码、崩溃堆栈，不含 URL 参数 / Cookie / 令牌），1MB 轮转、重复日志自动节流，电视界面不提供查看或清空按钮。需要排查时按需调用：

- 局域网遥控服务（8899–8909，端口被占用自动顺延）默认开启但**所有接口均需访问令牌**：在电视「手机遥控与投屏」页扫码或读取二维码下方的地址，其中 `t=` 参数即为令牌；带令牌访问 `http://<电视IP>:8899/api/log?lines=200&t=<令牌>`、`.../api/crash?t=<令牌>`，不带令牌返回 `401`。也可用 `-H "X-DYTV-Token: <令牌>"`。
- 设置页「我的 → 设置 → 局域网服务」可完全关闭该服务（关闭后不监听端口），或「更换令牌并开启」使旧二维码/旧链接立即失效。采集脚本支持 `DYTV_TOKEN=<令牌> sh tools/adb-debug.sh`，详见 `docs/DEBUG.md`。
- 若应用一打开就闪退，进程内的 HTTP 服务不可用，改用 ADB 抓系统日志：`adb logcat -d -v threadtime | grep -iE "FATAL EXCEPTION|dytv-crash" -A 25`。应用私有目录对 `adb shell` 不可读，因此以 logcat 为准。
- 恢复顺序：先抓日志 → `adb shell pm clear com.xzjgitgit.dytv` 清数据 → 覆盖装回上一版（`adb install -r -d <旧版APK>`，同签名可降级）。卸载前务必先抓完日志。

## 自有化标识与上游嫁接

- 包名 `com.xzjgitgit.dytv`；`UpdateFileProvider` 的 `android:authorities` 与之保持一致；显示名为 `DYTV`（`res/values/strings.xml` 与 `Ui.wordmark()`）。
- 更新仓库为 `xzjgitgit/DYTV`（见 `UpdateConfig.REPO`），仓库若改名只需改这一处。
- 以后要从上游 [Amor5207/douyin-tv](https://github.com/Amor5207/douyin-tv) 嫁接新功能：先在尚未改包名的干净基线上合并上游更新，再执行 `sh tools/rebrand.sh`（可重复运行，支持从上游原包名、上一代自有包名或当前包名迁移），即可一键完成包名迁移、显示名与版本号重置；脚本会跳过 `build/`、`backup/`、`libs/` 和历史备份，不会改动播放与业务代码。`UpdateFileProvider` 的 `authorities` 随包名一并替换。

## 协议与致谢

本项目沿用上游的 [GNU GPL v3](LICENSE) 协议，保留原作者 [@Amor5207](https://github.com/Amor5207) 及上游贡献者（详见上游 README「致谢」）的版权与贡献说明。本项目仅供个人学习与研究使用，与抖音及其关联公司无关。

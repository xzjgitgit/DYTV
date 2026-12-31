# 上游更新跟进指南

本文说明如何在保留 DYTV 自有化改造的前提下，持续跟进上游项目 `Amor5207/douyin-tv` 的更新。

核心策略不是「逐版 merge/rebase」，也不是「全部当参考自己重写」，而是**按文件性质分流**：

- **契约/修复类 → 直接同步**：上游改了就整文件回拷，避免漏掉静默的接口与风控修复；
- **功能/UI 类 → 参考自选**：读上游 diff，结合 DYTV 出自己的改动方案，与上游对比取优；
- **自有差异化 → 独立维护**：不参与上游对比。

## 1. 分叉基线（2026-12-29 实测）

以合成一份归一化包名后的逐行对比为准（上游 2.0.6 tag 源码快照保存在工作区 `analysis/upstream_v206.zip`）：

| 指标 | 数值 |
|---|---|
| 上游 Java 文件 | 67 |
| DYTV Java 文件 | 66 |
| 归一化包名后**逐行一致** | **53** |
| 有自有改动的文件 | **13** |
| 真实增删行（unified diff） | **+458 / -94** |
| `LICENSE` | 与上游逐字节一致（GPLv3 原文） |
| `tools/FetchMedia3.java` | 仅 4 字节差异，不影响 Media3 1.5.1 依赖拉取 |

**结论**：主干（接口、签名、风控、播放器、推荐流、登录）与上游几乎完全一致，分叉很浅；真正的自有改动集中在 13 个文件。因此全量补丁重放层（脚本）不是必需，维护一份差异清单与决策台账即可。

### 13 个自有改动文件清单

| 文件 | 增删行 | 自有职责 | 分类 |
|---|---|---|---|
| `util/ShareHub.java` | +116 / -27 | 令牌鉴权（401 / 常量时间比对）、运行时开关与令牌轮换、伴侣页品牌与 fetch 拦截器带令牌、后台 `/api/log` 路由 | C |
| `util/Diag.java` | +93 / -6 | 1MB 轮转、重复日志节流、`tailText()`、`pickLogFile()` 私有目录回退 | C |
| `update/UpdateConfig.java` | +77 / -3 | 自有仓库地址、清单与 7 个 APK 加速镜像派生、下载页地址 | C |
| `util/Store.java` | +37 / 0 | `shareHubEnabled()`、`shareHubToken()`、`rotateShareHubToken()` 持久化偏好 | C |
| `update/UpdateChecker.java` | +36 / -31 | 自有清单多源尝试与节流 | C |
| `update/UpdateDownloader.java` | +28 / -12 | 多源回退、同源断点续传、长度 + SHA-256 校验 | C |
| `update/UpdateManager.java` | +28 / -5 | 全部源失败时弹「打开下载页」 | C |
| `ui/page/MePage.java` | +17 / 0 | 「我的 → 设置 → 局域网服务」设置行 | B/C |
| `update/UpdateInfo.java` | +13 / 0 | 解析清单可选 `mirrors` 字段 | C |
| `ShareActivity.java` | +6 / -3 | 服务关闭态提示、不出二维码 | C |
| `LoginActivity.java` | +3 / -3 | 诊断日志埋点 | A |
| `ui/Ui.java` | +2 / -2 | 诊断日志/主题微调 | A |
| `MainActivity.java` | +2 / -2 | 诊断日志埋点 | A |

> 这 13 个文件即每次上游更新时**必须人工复核**的范围；其余 53 个文件属于 A 类，可直接同步。

## 2. A / B / C 分类规则

| 类别 | 典型文件 | 跟进方式 | 理由 |
|---|---|---|---|
| **A. 契约与修复** | `net/DouyinApi.java`、`net/TicketGuard.java`、`net/Abogus.java`、`net/Dtrait.java`、`net/CookieStore.java`、`net/Http.java`、`model/Aweme.java`、`ui/VideoPage.java`、`ui/FeedView.java`、`LoginActivity.java`、`MainActivity.java`、`ui/Ui.java` 等未改动文件 | 上游版本有变动就**整文件回拷**，随后重跑 `tools/rebrand.sh` 做包名映射，并补回 2–3 行 `Diag` 埋点 | 抖音签名算法、接口路径、CDN 选流、风控参数与崩溃修复通常不写在 Release Notes 里，漏掉会导致整体不可用；这些文件我们没改逻辑，回拷零冲突 |
| **B. 功能与 UI** | `ui/page/MePage.java` 的设置布局、`ui/page/FollowPage.java`、`ui/page/SearchPage.java`、`ui/page/LivePage.java`、`ui/widget/*`、主题与导航交互 | **读上游 diff → 结合 DYTV 出改动方案 → 与上游对比取优** | 这是审美与交互分叉区，上游设计未必适合海思电视、1.8GB 内存与 DYTV 设置体系，主动设计更优 |
| **C. 自有差异化** | `util/ShareHub.java`、`util/Diag.java`、`util/Store.java`、`update/*`、`ShareActivity.java`、`tools/*`、`docs/*`、`build.sh` | **独立维护，不与上游对比** | 上游没有对应设计（令牌鉴权、多源镜像、诊断日志、自有构建与签名） |

## 3. 跟进 SOP

1. **取上游快照**：每次上游发新 tag，下载源码 zip 到工作区 `analysis/`，保留旧快照以便随时回溯。不要只看 Release Notes。
2. **做归一化逐文件对比**：把两份源码都替换成统一占位包名后按文件逐行比对，产出「新增 / 变更 / 删除文件表」。对比时只涵盖 `src/**/*.java`、`AndroidManifest.xml`、`build.sh`、`libs/`，避免把 `docs`、`README` 计入业务差异。
3. **按表分流**：
   - A 类有变更 → 整文件回拷到 DYTV 对应路径，补 `Diag` 埋点；
   - B 类有变更 → 读完改动后先写自己的方案，再逐项与上游对比（见第 4 节判据）；
   - C 类 → 仅检查上游是否改了 C 类文件所依赖的 A 类接口（例如 `ShareHub` 依赖的回调签名），有则适配。
4. **重跑自有化脚本**：执行 `sh tools/rebrand.sh`，把新回拷的上游文件统一到 DYTV 包名、显示名与版本号；该脚本幂等，不会改动业务代码。
5. **实机回归**：按第 5 节清单在海信电视上逐项验证，任一项不过则回滚该次回拷。
6. **登记台账**：把每个变更文件的处理方式、采纳/否决理由与回归结果写进 `docs/UPSTREAM-LEDGER.md`，形成可追溯的决策记录。

## 4. 对比取优判据

与上游方案做取舍时，固定按以下四条判断，不凭感觉：

1. **系统兼容底线**：DYTV 最低 Android 5.0（API 21），实机为 Android 5.1.1（API 22）。上游默认 API 23+，任何提高 minSdk、引入 API23+ 专属接口且不提供兼容分支的改动，一律不跟。
2. **海思硬解与内存基线**：Hi3751v620，1920×1080，1.8GB RAM；已实测 PSS 约 79.7MB、切视频首帧约 0.95–1.3s、1080P AVC/HEVC 硬解正常。上游若引入 Compose / Kotlin 化 / 新的重型播放器架构，不跟。
3. **自有化与分发约束**：包名、DYTV 显示名、ShareHub 令牌鉴权与默认策略、明文流量收紧、专属签名与版本号不得被上游文件覆盖。
4. **实机数据说话**：首帧耗时、硬解器名称、PSS、崩溃数为硬指标，不达标则不采纳。

## 5. 实机回归清单

设备：Hisense LED50EC680US / Hi3751v620，Android 5.1.1 API22，1920×1080，ADB `192.168.2.4:5555`。

- [ ] 冷启动进入游客播放，无崩溃；`adb logcat -d | grep -i "FATAL EXCEPTION"` 中无 DYTV 自身堆栈
- [ ] 切视频首帧耗时与 `OMX.hisi.video.decoder.*` 硬解正常（诊断日志 `first-frame` / `state=ready`）
- [ ] 五个主 Tab 与返回键、菜单键、方向键焦点链正常，播放态稳态全屏
- [ ] 登录扫码、选号页、账号切换与推荐流刷新正常
- [ ] 局域网服务：无令牌 401、带令牌 200，关闭后 8899 端口消失、轮换后旧令牌失效
- [ ] 设置页可滚动到底部，缓存清理与最近观看清空可用
- [ ] `sh tools/adb-debug.sh` 能导出 `dytv.log` 与 `crash.txt`
- [ ] `sh tools/rebrand.sh` 幂等复测 0 改动；`build.sh` 构建通过且 APK 签名指纹不变

## 6. 文档编写注意

`tools/rebrand.sh` 会遍历 `docs/*.md` 替换旧包名、旧显示名与旧环境变量前缀。因此本目录文档**不要写出那些旧字面量**，统一用「上游原包名」「上游原显示名」等描述代替；否则在从上游基线重跑脚本时，说明文字会被错误替换，也会破坏当前目录的幂等性。

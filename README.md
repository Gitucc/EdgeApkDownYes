# EdgeApkDownYes

基于 `libxposed` API 102 的 Android Xposed 模块，用于拦截 Microsoft Edge 与 Google Chrome 下载 APK 文件时的“文件可能有害”（*File might be harmful*）模态确认对话框并自动确认下载，使文件直接保存至设备存储。

## 背景

在基于 Chromium 的 Android 浏览器中下载 `.apk` 文件时，下载传输会在后台继续，同时通过 `DangerousDownloadDialogBridge` 弹出“文件可能有害”模态对话框，并将传输中的数据暂存在 `MediaStore` 的 `.pending-*` 临时文件中，直至用户确认后才正式提交并公开到 `Download/` 目录。

在 Android 版 Microsoft Edge 中，该对话框经常对“仍然下载”（*Download anyway*）按钮的点击无响应（文件较小时传输常在对话框响应前已结束，现象尤为明显）。未完成确认会导致下载记录不会出现在下载列表中，临时文件也无法转为可见的 `.apk` 文件。

Edge 与 Chrome 共用同一套 Chromium `DangerousDownloadDialogBridge` / `ModalDialogManager` 机制。本模块在对话框展示前将其拦截并直接触发确认回调，既解决 Edge 中对话框无响应导致文件无法保存的问题，也在 Edge 与 Chrome 各渠道上省去手动确认步骤。

## 特性

- 基于 `libxposed` API 102，仅引入 `compileOnly` 编译期依赖，无 AndroidX 或其他运行时库
- 无用户界面、无权限声明、未注册任何 Android 应用组件（Activity / Service / BroadcastReceiver / ContentProvider），默认不在启动器中显示图标（除非启动器或 Xposed 管理器强制展示）
- 提供 Adaptive Icon（含 Android 13+ `<monochrome>` 单色主题图标），前景采用 Material Symbols Rounded `apk_install` 矢量路径，配色使用 Material Design 3（MD3）Blue 色调（`#D3E3FD` / `#0842A0`）
- 声明静态作用域（`staticScope=true`），覆盖 Edge 与 Chrome 的 Stable / Beta / Dev / Canary 发布渠道
- 支持热重载（`autoHotReload=true`），模块更新时通过 `HookHandle.replaceHook` 替换已注册的 Hook；对非主进程直接跳过而不调用 `detach()`，避免子进程热重载失败

## 支持范围与测试情况

| 浏览器 | 包名 | 验证状态 |
| --- | --- | --- |
| Edge Stable | `com.microsoft.emmx` | 真机实测通过（`159.0.4402.72`，含热重载） |
| Edge Beta | `com.microsoft.emmx.beta` | 真机实测通过（`160.0.4443.34` 单包 APK）；同版本 APKM 仅静态分析 |
| Edge Dev | `com.microsoft.emmx.dev` | 仅静态分析（`160.0.4443.34` APK / APKM） |
| Edge Canary | `com.microsoft.emmx.canary` | 真机实测通过（`162.0.4485.0` APKM）；同版本单包 APK 仅静态分析 |
| Chrome Stable | `com.android.chrome` | 真机实测通过（`159.0.8154.112` APKM） |
| Chrome Beta | `com.chrome.beta` | 仅静态分析（`161.0.8219.7` APKM） |
| Chrome Dev | `com.chrome.dev` | 仅静态分析（`162.0.8222.0` APKM） |
| Chrome Canary | `com.chrome.canary` | 真机实测通过（`162.0.8244.0` APKM） |

真机测试环境：Android 17（`myron`）+ LSPosed `2.2.3 (7982)`，经本地 `127.0.0.1` HTTP 链路验证；未标注真机实测的渠道及打包形态仅完成了字节码静态分析。

## 作用边界

- 仅处理 `DangerousDownloadDialogBridge` 中满足 `isDangerous == true`（7 参数签名下）且文件名以 `.apk` 结尾的有害下载确认对话框。
- 不拦截其他下载对话框，包括 HTTP 明文下载警告（`InsecureDownloadDialogBridge`）、同名文件重复下载提示（`DuplicateDownloadDialogBridge`）与站点下载确认对话框（`isDangerous == false`）。
- 不绕过 Android 系统安装器（`PackageInstaller`）或“安装未知应用”授权检查，仅自动确认保存已下载的 `.apk` 文件。

## 运行要求与使用

- Android 8.0+（`minSdk 26`）
- 支持 `libxposed` API 102 的 Xposed 框架（如 LSPosed `2.2.3+`）

使用步骤：

1. 安装模块 APK。
2. 在 LSPosed 管理器中启用模块，确认目标浏览器已勾选后重启对应浏览器。
3. 模块已启用时，若后续新安装了作用域内的浏览器或升级模块扩大了 `scope.list`，LSPosed `2.2.3` 不会自动将新包加入生效作用域；需在管理器中勾选对应浏览器或停用后再启用模块，随后重启目标浏览器。

## 实现原理

1. 进程过滤以 `META-INF/xposed/scope.list` 为唯一作用域来源：仅在主进程（非 `system_server`、不含 `:` 子进程后缀且非 `_zygote` / `_zygote_native` 进程）记录进程名并在 `onPackageReady` 中核对 `param.packageName == mainProcessName`。
2. 从 `base.apk` 的 `org.chromium.ui.modaldialog.ModalDialogManagerBridge` 反射定位混淆后的 `ModalDialogManager`，Hook 其 4 参数 `showDialog` 方法（按参数类型集合匹配，兼容 R8 参数重排）。
3. 优先在 `baseClassLoader` 上 Hook `org.chromium.chrome.browser.download.DangerousDownloadDialogBridge.showDialog`（覆盖单包 APK）；若该类位于独立 Split（`split_chrome.apk`），则先检查 `org.chromium.base.BundleUtils` 缓存或通过引导 Hook 捕获 `chrome` Split 的 `ClassLoader`，安装完成后卸载引导 Hook。
4. `DangerousDownloadDialogBridge.showDialog` 收到待处理的危险 `.apk` 下载调用时，按 `guid`（`args[1]`）记录 `WeakReference(bridge)`；原方法返回后若桥接对象未保留该 `guid`，在 `finally` 中移除条目（保留后台挂起、待切回前台才展示的延迟对话框条目）。
5. `ModalDialogManager.showDialog` 触发且传入的 `PropertyModel` 与待处理对话框对象匹配时，跳过原方法调用以阻止对话框展示，置空对话框持有的 UI 引用（`ModalDialogManager` 与 `PropertyModel`），再通过主线程 `Handler` 异步复核条目仍有效后反射调用 `Callback.onResult(1)` 触发原生确认逻辑。

## 从源码构建

环境要求：JDK 21+、Android SDK Platform 37.0（`platforms;android-37.0`）、Build-Tools `37.0.0`（`build-tools;37.0.0`，通过 `ANDROID_HOME` 指定）。

```bash
# Linux / macOS
./gradlew :app:lintDebug :app:assembleRelease
```

```powershell
# Windows PowerShell
.\gradlew.bat :app:lintDebug :app:assembleRelease
```

构建产物（`:app:assembleRelease` 同时执行 `lintVitalRelease`）：

- 未配置签名参数时，输出未签名包 `app/build/outputs/apk/release/app-release-unsigned.apk`。
- 配置签名参数后，输出 V2/V3 签名包 `app/build/outputs/apk/release/app-release.apk`（已禁用 `dependenciesInfo`，不包含 Google Play 依赖信息块）。

### 本地签名

按优先级读取环境变量或 `keystore.properties`：

- 复制 `keystore.properties.example` 为 `keystore.properties`（已被 `.gitignore` 忽略），填入密钥库路径、alias 与密码；
- 或设置环境变量 `RELEASE_STORE_FILE`、`RELEASE_STORE_PASSWORD`、`RELEASE_KEY_ALIAS`、`RELEASE_KEY_PASSWORD`（任一已设置时须同时提供全部 4 项）。

### GitHub Actions

- [`.github/workflows/ci.yml`](.github/workflows/ci.yml)：在 push / PR 时运行 `:app:lintDebug :app:assembleRelease`，并通过 [`scripts/verify_apk.py`](scripts/verify_apk.py) 静态校验 `META-INF/xposed/*`、`classes.dex`、`AndroidManifest.xml`、图标资源及 `DEPENDENCY_INFO_BLOCK`。
- [`.github/workflows/release.yml`](.github/workflows/release.yml)：在推送 `v*` 标签或手动触发时构建签名包、执行 `apksigner verify` 与静态校验、生成 `SHA256SUMS.txt` 并发布 GitHub Release。需在仓库 Secrets 中配置：
  - `RELEASE_KEYSTORE_BASE64`（JKS 文件的 Base64 编码）
  - `RELEASE_STORE_PASSWORD`
  - `RELEASE_KEY_ALIAS`
  - `RELEASE_KEY_PASSWORD`

## 开发方式说明

本项目采用 AI 辅助编程（vibe coding）方式完成：由人工定义需求、约束与验收条件，AI 代理完成 Chromium APK/DEX 静态分析、Kotlin 代码实现、构建配置及 ADB 真机验证。

仓库不包含自动化单元测试或仪器测试；质量验证依赖 `:app:lintDebug`、`:app:lintVitalRelease`、`scripts/verify_apk.py` 静态校验及真机下载实测。

## 许可证与第三方致谢

本项目采用 **GNU General Public License v3.0 or later**（SPDX: `GPL-3.0-or-later`）许可，完整文本见 [LICENSE](LICENSE)。

第三方依赖与资源：

- [libxposed/api](https://github.com/libxposed/api)（`102.0.0`，`compileOnly`）：Apache License 2.0
- Material Symbols Rounded `apk_install` 图标路径（Google Fonts）：Apache License 2.0

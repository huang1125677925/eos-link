# EOS Link

一个开源的 Android 应用：支持两种佳能 Wi-Fi 协议——

- **CCAPI**（佳能官方 Camera Control API，HTTP + JSON）：面向 EOS M50 Mark II、R 系列等新机型，支持传图与实时取景遥控拍摄。
- **PTP/IP**（端口 15740，实验性）：面向 **EOS M3、初代 EOS M50、M6、M5、M10、M100** 等没有 CCAPI 的老机型，支持浏览与批量下载照片/视频。

可在手机上浏览相机里的照片和视频、批量导入原图到系统相册。

界面与交互参考了应用商店里常见的第三方 “camera connect” 工具，但协议层完全基于佳能官方公开的 CCAPI 实现，**不需要根目录、不需要 PC 中转、不经过任何云端服务器**。

> 语言：Kotlin · 最低 Android 8.0（API 26）· targetSdk 34 · 包名 `com.eoslink.app` · 版本 1.0.0

---

## ⚠️ 关于 “EOS M30” — 请先看这一段

**佳能并没有 “EOS M30” 这个型号。** 佳能 EOS M 系列里存在的是：EOS M、M2、M3、M5、M6、M6 Mark II、M10、M50、M50 Mark II、M100、M200 等，没有 M30。

更关键的是协议支持问题：

| 你的相机实际型号 | 能否用 EOS Link | 说明 |
| --- | --- | --- |
| **EOS M50 Mark II** | ✅ 支持 | 很可能是你想说的型号（常被误叫成 M30 / M50 二代） |
| **EOS M6 Mark II / EOS M200** | ✅ 支持 | 有 CCAPI |
| **EOS M3 / 初代 M50 / M6 / M5 / M10 / M100 / M / M2** | ⚠️ PTP/IP 实验模式 | 没有 CCAPI；在连接页切换到「PTP/IP」模式可尝试浏览/下载（标准 PTP/IP，仅传图，不支持遥控拍摄）；不稳定时请用官方 Camera Connect |
| EOS R50 / R50 V、R10、R100、R7、R8、R6 系列、R5 系列、RP、R、R3、R1 | ✅ 支持 | 有 CCAPI |
| EOS 90D、850D、200D II | ✅ 支持 | 有 CCAPI |
| PowerShot G5 X Mark II、G7 X Mark III、SX70 HS、V10 等 | ✅ 支持 | 有 CCAPI（以佳能官方兼容列表为准） |

**判断方法很简单**：在相机菜单里找有没有 `Camera Control API (CCAPI)` 这个选项。有，就能用 EOS Link；没有，就不行。

**EOS M3 用户请注意（v1.1.0 起支持实验性 PTP/IP 传图）**：EOS M3（2015 年发布）没有 CCAPI，默认的 CCAPI 模式连不上，但可以使用新增的 PTP/IP 模式：

1. 相机进入 Wi-Fi 功能，**选择「遥控（EOS Utility）」而不是「连接智能手机」**，让相机停留在配对/等待连接画面（基础结构模式下相机 IP 可在连接设置中查看）。首次配对时，在相机上确认新设备。
2. 手机连接同一台路由器，或直接连接相机发出的 Wi-Fi 热点。
3. 打开 EOS Link，在连接页顶部切换到「**PTP/IP（M3 / 老机型）**」，端口保持 `15740`。
4. 点击「自动搜索局域网相机」（先走 UPnP/SSDP，再扫描当前 Wi-Fi 网段），或手动输入相机 IP，然后连接。App 会显示 TCP 连接、配对、事件通道、PTP 会话分别进行到哪一步。
5. 连接成功后进入照片网格，多选并下载；照片保存到 `Pictures/EOS Link`，视频保存到 `Movies/EOS Link`。

注意：PTP/IP 模式一次只能有一个客户端，请先关闭官方 Camera Connect、EOS Utility 等其他连接；该模式目前只做浏览与下载，不包含实时取景和快门遥控。由于开发环境没有 M3 真机，协议层仅通过脚本化回环测试验证，如遇连接或枚举失败，请提 Issue 并附上失败提示与相机固件版本。

如果你手里确实是初代 EOS M50，那么任何第三方 App 都无法通过公开协议连接它，请使用佳能官方的 Camera Connect，或换一台支持 CCAPI 的机身。

---

## 功能

- **一键连接相机**：自动识别当前 Wi-Fi 热点下的相机地址（先查 `ccapi/ver100/topurlfordev`，失败回退 `ccapi/`），也支持手动填写 IP / 端口 / 账号密码，以及 HTTP(8080) ↔ HTTPS(443) 自动重试。
- **老机型 PTP/IP 模式**：连接页可切换协议；PTP/IP 默认端口 15740，支持网段扫描、PTP 会话、对象枚举、缩略图与原图流式下载（EOS M3 / 初代 M50 等）。
- **设备状态**：显示相机型号、电池电量、存储卡剩余空间。
- **图库浏览**：按文件夹（如 `DCIM/100CANON`）分页加载相机内容，缩略图懒加载，支持「全部 / 照片 / 视频」筛选、下拉刷新。
- **批量导入原图**：多选 / 全选后一次性下载，2 路并发、实时进度条、失败重试；照片保存到系统相册 `Pictures/EOS Link`，视频保存到 `Movies/EOS Link`，RAW 等文件保存到 `Download/EOS Link`（Android 10+ 走 MediaStore，无需存储权限）。
- **大图预览**：长按任意条目即可查看相机端预览图（照片用 display 图，缺失时自动回退缩略图），并可直接下载原图。
- **遥控拍摄**：实时取景画面（约 130ms 帧间隔）、快门按钮、自动对焦开关；不支持实时取景的机型仍可单独按快门。
- **中文界面与使用说明**：内置开启 CCAPI 的步骤、兼容机型列表、常见问题与隐私说明。
- **隐私**：所有请求只在手机与相机之间进行；相机账号密码仅保存在本机 SharedPreferences。

## 界面

底部导航共四个页面：

| 页面 | 作用 |
| --- | --- |
| 连接 | 显示当前 Wi-Fi、填写相机地址与账号、连接 / 断开、查看电量与存储 |
| 图库 | 选择文件夹与类型筛选、多选下载、长按预览大图、跳转系统相册 |
| 拍摄 | 实时取景 + 快门 + AF 开关 |
| 关于 | 开启 CCAPI 的步骤、兼容机型、FAQ、隐私说明、GitHub 链接 |

## 下载安装

1. 前往本仓库的 [Releases](../../releases) 页面下载最新的 `app-debug.apk`。
2. 在手机上允许「安装未知来源应用」后安装。
3. 该 APK 使用 Android 默认的 debug 签名，适合自用 / 测试；如需发布到应用商店，请自行配置 release keystore 重新签名。

## 使用步骤

1. 打开相机，进入菜单中的「网络 / Wi-Fi 设置」（不同机型名称略有差异）。
2. 找到「Camera Control API (CCAPI)」并进入，确认端口（默认 8080）以及用户名 / 密码（可不设置）。
3. 选择通过 Wi-Fi 连接，相机进入等待连接状态，屏幕会显示 SSID（热点名称）和访问 URL，例如 `http://192.168.1.2:8080`。
4. 在手机的 Wi-Fi 设置里连接相机热点，输入相机屏幕提示的密码（如有）。
5. 打开 EOS Link 的「连接」页，通常 IP 和端口保持默认即可（内置自动探测，会尝试 `192.168.1.2` 以及 DHCP 网关 / DNS 地址）；点击「连接相机」。相机若弹出确认提示，请在相机上选择确定。
6. 连接成功后自动进入「图库」：点选照片 → 点击「下载所选」，原图会保存到系统相册。
7. 想在手机上操控拍照，切换到「拍摄」页即可看到实时取景画面。

> 小贴士：相机热点没有互联网是正常现象，手机可能会提示「此 WLAN 无法访问互联网」，请选择「保持连接」。同一时间只能有一个客户端连接相机，请先关闭佳能 Camera Connect 等其他 App。

## 从源码构建

环境要求：

- JDK 17
- Android SDK Platform 34、Build-Tools 34.0.0
- Gradle 8.7（仓库自带 wrapper）

```bash
# 1. 配置 SDK 路径（local.properties 已被 .gitignore 忽略）
echo "sdk.dir=/path/to/Android/sdk" > local.properties

# 2. 打包 Debug APK
./gradlew :app:assembleDebug
# 产物：app/build/outputs/apk/debug/app-debug.apk

# 3. 运行单元测试
./gradlew :app:testDebugUnitTest
```

## 测试

项目包含 29 个 JVM 单元测试（`./gradlew :app:testDebugUnitTest`），不依赖真机：

| 测试类 | 数量 | 覆盖内容 |
| --- | --- | --- |
| `CcapiClientTest` | 7 | 用 MockWebServer 模拟相机：发现与版本解析、设备信息、存储 / 目录 / 内容分页、缩略图与预览回退、流式下载与进度、快门、实时取景、Digest 认证重试、404 回退、错误映射 |
| `CcapiLocatorTest` | 6 | CCAPI 定位器解析、URL 绝对化、查询参数拼接 |
| `DigestAuthTest` | 5 | HTTP Digest 认证（MD5 / qop=auth）响应头计算 |
| `FileFormatTest` | 4 | 文件格式识别（照片 / 视频 / RAW / 音频）与容量格式化 |
| `PtpCodecTest` | 5 | PTP 字符串、UINT32 数组、ObjectInfo / DeviceInfo 数据集解析 |
| `PtpIpClientTest` | 2 | 本地 TCP 脚本相机：PTP/IP 握手、事件连接、对象枚举与分块流式下载、Init Fail 映射 |

> 说明：开发环境没有可用的佳能真机与模拟器，CCAPI 层通过 MockWebServer、PTP/IP 层通过本地 ServerSocket 脚本相机进行验证，界面逻辑经编译与 Lint 检查（0 Error）。首次在真机使用时如遇机型差异（例如实时取景参数、存储容量单位），欢迎提 Issue 反馈日志。

## 项目结构

```
app/src/main/java/com/eoslink/app/
├── EosLinkApp.kt                 # Application：初始化 OkHttp、媒体保存器、缩略图加载器
├── data/
│   ├── Models.kt                 # 数据模型（设备信息、存储、目录、内容、状态）与格式化工具
│   ├── DigestAuth.kt             # HTTP Digest 认证实现（OkHttp Authenticator）
│   ├── CcapiLocator.kt           # CCAPI 定位器解析与 URL 构造
│   ├── CcapiClient.kt            # CCAPI 客户端：发现、信息、图库、下载、快门、实时取景
│   ├── MediaSaver.kt             # 保存到系统相册（MediaStore / 旧版文件 + 媒体扫描）
│   ├── CameraRepository.kt       # 连接状态、Wi-Fi 绑定、配置持久化、下载队列
│   ├── ThumbnailLoader.kt        # 缩略图 LruCache + 并发限制 + 复用校验
│   └── ptp/
│       ├── PtpModels.kt         # PTP 对象、设备信息与错误码映射
│       ├── PtpCodec.kt          # PTP/IP 包头、PTP 字符串/数组/ObjectInfo 解析
│       ├── PtpIpClient.kt       # TCP 15740 握手、事件连接、会话与流式下载
│       └── PtpManager.kt        # 连接状态、网段扫描、缩略图与下载队列
├── net/WifiUtils.kt              # 读取当前 Wi-Fi、DHCP 网关 / DNS、绑定网络
└── ui/
    ├── MainActivity.kt           # 底部导航
    ├── connect/ConnectFragment.kt
    ├── gallery/GalleryViewModel.kt · ContentAdapter.kt · GalleryFragment.kt
    ├── remote/RemoteFragment.kt
    ├── about/AboutFragment.kt
    └── ptp/PtpBrowseActivity.kt · PtpContentAdapter.kt  # PTP 照片网格与批量下载
```

## 技术实现要点

- **传输**：OkHttp 4.12，HTTP 明文（`usesCleartextTraffic=true`，相机热点局域网内使用）或 HTTPS（默认 443，信任自签证书）。
- **认证**：相机 CCAPI 可选 Digest 认证，`realm="CameraControlApi"`，MD5 + `qop=auth`；401 时自动重试一次。
- **API 版本**：按每个接口的 `verXXX` 后缀独立选择版本（如 `contents` 用 ver110，`shooting/liveview` 用 ver100 等）。
- **图库**：`contents?kind=list&page=N` 分页拉取；原图获取按 `main → display → thumbnail` 逐级回退；视频取 `thumbnail`。
- **下载**：流式写入 + 进度回调 + 协程取消时 `call.cancel()`；`Semaphore(2)` 控制并发；Android 10+ 通过 MediaStore `IS_PENDING` 写入。
- **实时取景**：`POST shooting/liveview` 开启、`GET` 轮询取帧（4 秒超时）、`DELETE` 关闭；连续 6 次取帧失败才停止并提示。

## 已知限制

- PTP/IP 模式为实验性实现：覆盖标准浏览/下载流程，未实现佳能私有遥控扩展（实时取景、参数调节、快门），不同固件可能存在差异。
- 一次只连接一台相机；实时取景分辨率固定为 `medium`，帧率取决于相机与 Wi-Fi 环境。
- Release 构建未配置签名，仓库提供的是 debug 签名 APK。
- 未在真机上做端到端测试（见「测试」一节说明）。

## 权限说明

| 权限 | 用途 |
| --- | --- |
| `INTERNET`、`ACCESS_NETWORK_STATE`、`ACCESS_WIFI_STATE` | 访问局域网内相机的 CCAPI 服务、绑定 Wi-Fi 网络 |
| `ACCESS_FINE_LOCATION`、`ACCESS_COARSE_LOCATION` | 仅用于读取当前 Wi-Fi 名称（Android 系统要求），不获取或上传位置 |
| `WRITE_EXTERNAL_STORAGE`（仅 Android 9 及以下） | 保存照片到公共目录 |

## 参考

- Canon 开发者资源（SDK / CCAPI 文档）：<https://asia.canon/en/campaign/developerresources/sdk>
- CCAPI 社区参考实现 `@rawback/ccapi-js`：<https://www.npmjs.com/package/@rawback/ccapi-js>

## License

[MIT](LICENSE)
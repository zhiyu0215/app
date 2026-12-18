# 应用内车辆 Web 地图（行程轨迹）

> **定位页已不用地图（v0.25+）**：`VehicleMapActivity`（车辆页 → 车辆定位）按解析包重写，没有 WebView、没有高德 Key、没有隐私同意；车图区是自绘示意（网格 + 标记 + 坐标），「位置」用离线区县表近似，导航只发 `geo:` 意图。详见 `AGENTS.md`「定制行为约定」。
> 下面这套 WebView 高德方案现在**只服务「行程记录」轨迹地图**（`RecentTripView`）。

行程轨迹地图用 Android 系统 WebView + 高德 JS API 2.0，本地页面 `app/src/main/assets/map/index.html`；不再依赖或打包高德 Android 原生地图/定位/搜索 SDK。

奇瑞 NTSP 与奇瑞 QQ 支持当前车辆位置读取。DTSP/智云保持不支持；不请求手机定位、不申请定位权限，WebChromeClient 也拒绝网页定位、媒体权限和文件选择。原发布证书及 applicationId cn.wfsever.cherycontrol 保持不变，Web Key 按网页来源域名配置，不再使用旧 Android Key。

## 必需配置

仓库外 `~/.android/chery-control-release/maps.properties`（建议权限 600）：

```properties
amapWebKey=YOUR_WEB_JS_API_KEY
amapWebServiceHost=https://car.wfsever.cn/_AMapService
```

支持 CHERY_MAP_PROPERTIES 指定文件，或 CHERY_AMAP_WEB_KEY / CHERY_AMAP_WEB_SERVICE_HOST 从 CI 读取。`amapAndroidReleaseKey` 等旧字段不再参与构建。securityJsCode 不进入 Gradle 资源、不打包到 APK/HTML，只在服务端安全代理配置中保存。

本地 HTML 由 WebViewClient 在固定 HTTPS 虚拟页面地址 `https://car.wfsever.cn/chery-map/index.html` 拦截交付，不需要部署整页；后续加载 JS API、底图和转换服务。实际来源域名随 serviceHost 的 HTTPS 域名确定。JS Key 的域名白名单须匹配该域名。服务器按高德规范提供 /_AMapService 代理，具体占位模板和操作说明见 `../ops/web-map/README.md`。当前没有部署或更改线上服务器。

release 打包必须同时有非空且合法的 Web Key 与 HTTPS serviceHost，缺配置时 verifyReleaseMapConfiguration 拒绝正式打包。`-PcheryMapValidation=true` 只让 debug 包沿用原证书便于模拟器覆盖安装，不会令调试包成为正式制品。假 Key 只用于隔离设备测试，不能作为正式配置发布。

## 车辆与网页边界

- 同意新版 Web 地图说明后才创建 WebView/联网。旧原生地图同意不会自动替代本次说明。撤回时销毁 WebView、清空位置并移除网页存储。
- 车辆查询留在原生共享串行队列，读取前后核对账号、服务、完整 VIN 归属与支持的平台；切换账号、失败、销毁或过期请求均不能继续显示旧坐标。仍保留接口 VIN、坐标范围、别名冲突及上报时间校验，不虚构手机实时位置。
- 网页只接收 latitude、longitude、明确的坐标系和随机代次 token，不传 VIN、车辆名称、会话、车控票据或登录/发布凭据，不在 URL 中放坐标。无 addJavascriptInterface 或任何网页到原生车控桥。
- 明确 GPS/WGS84、BD09 才使用 AMap.convertFrom。未声明或冲突时保留原始坐标，显示偏移提示，外部导航仍要求确认。转换失败不能启用导航；过期转换回调不能恢复旧位置。原生读取严格校验的页面状态，仅接受当前 token 的有效坐标。
- 页面主导航被拦截，只交付固定本地 HTML。子资源限 HTTPS 高德域名和指定代理路径，CSP 限制来源。文件/content 访问、混合内容、弹窗和网页权限均关闭；SSL 错误取消，不忽略证书失败。车辆 HTTP 会话不使用网页 Cookie；此应用唯一 WebView 禁用 Cookie，关闭时清除网页缓存/存储。
- 首次加载依赖网络和设备系统 WebView，错误/超时提供重新加载入口。高德署名和比例尺保留。

## 本次验证与限制

2026-11-30：用用户提供的 Key 在独立模拟器加载到真实高德底图与合成 GCJ-02 标记。随后真实 SDK 的 WGS84 转换测试失败，安全代理坐标转换接口仍为 HTTP 404。用户后台截图确认该 Key 实际类型为「Web 服务」，不是「Web端（JS API）」，因此底图可见不能作为正确类型鉴权或完整功能验收。需要新增正确类型 Key 及配套 securityJsCode，再配置代理和重验 WGS84/BD09；未部署或修改服务器。

本次 144 项宿主、49 项 SDK 离线测试通过，6 项 JavaScript 页面测试与 Android WebView double 集成验证覆盖转换状态、隐私撤回和访问边界。真实联网转换测试为显式 opt-in（instrumentation 参数 realMapNetwork=true），当前结果为失败，不能声称所有坐标系可用。

本地 0.4.1 / 1000025 正式签名验证包约 2 MB，无 .so；原发布 0.4.1 / 1000023 约 36.86 MB，历史文件未替换。当前地图配置尚未验收，未发布平台。

### 新 JS Key 后续验证

已将用户新提供的 JS Key 与配套安全密钥写入本机私有配置；服务端新增独立代理 include 并通过 Nginx 检查和重载。安全密钥只进入服务器配置，Gradle 不读取。页面 CSP 已补充配置代理路径的脚本加载许可。新代理使用 JS 平台参数验证返回 INVALID_USER_DOMAIN（10006），需调整这个 JS Key 的域名白名单为 car.wfsever.cn。当前仍未通过真实地图验收；历史候选 APK 只是当时的验证记录，不作为已修复版分发。

### 最终结果

域名白名单调整生效后，代理返回 status=1 / infocode=10000。独立模拟器真实高德 SDK 对 GCJ-02、WGS84、BD09 三种合成坐标显示/转换均通过；1 项 WebView double 设备集成测试与 6 项页面 JS 测试也通过。最终 APK 为 dist/CheryControl-Android-0.4.1-build1000025-release.apk，1,998,217 字节，原发布证书、不可调试，无 .so，未包含 securityJsCode，未发布平台。上述较早失败记录用于说明排错过程，不代表最终状态。未读取真实车辆位置或操作车辆。

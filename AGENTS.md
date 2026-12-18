# 项目说明

## GitHub 仓库设置
- 仓库：`zhiyu0215/chery-link`（公开，**原生 fork** 自 `q10283245/zhilian-car-control`）
- 本地位于 `/workspace/chery-link`
- git remote：`origin` = fork 仓库，`upstream` = 原始仓库
- **开发分支：`dev`**（当前默认工作分支，所有代码修改提交在 dev 进行）
- `main` 分支保持与上游同步，仅用于发布

## Android 签名与 APK 构建
- 签名文件：`/workspace/chery-link.keystore`（别名 `chery-link`，密码 `chery0215`，RSA 2048）
- GitHub Actions Secrets（已配置）：
  - `CHERY_KEYSTORE_BASE64`：keystore 的 Base64
  - `CHERY_KEYSTORE_PASSWORD`：`chery0215`
  - `CHERY_KEYSTORE_ALIAS`：`chery-link`
- Workflow：`.github/workflows/build-apk.yml`（dev 分支推送 / 手动触发）
  - 构建：`./gradlew :app:assembleRelease`（**只构建 app 模块**；watch 模块共享代码独立编译失败，跳过即可）
  - 签名：构建脚本从 `CHERY_SIGNING_PROPERTIES` 指向的 signing.properties 读取（workflow 自动生成）
  - 版本覆盖：`-PcheryVersionName=0.1 -PcheryVersionCode=1`（build.gradle.kts 已支持 gradle property 覆盖）
  - 版本自增：从最新 release 标签读取，起始 `0.1`，每次 `+0.1`（v0.1 → v0.2 → ...）
  - 地图配置：release 构建强制需要 `CHERY_AMAP_WEB_KEY` + `CHERY_AMAP_WEB_SERVICE_HOST`（workflow 用占位符兜底，需替换为真实高德 key）
  - 产物：签名 APK 发布到 GitHub Releases（已验证 v0.1 含 app-release.apk，签名 CN=chery-link）

## 同步上游代码
```bash
cd /workspace/chery-link
git checkout main && git fetch upstream && git merge upstream/main && git push
git checkout dev && git merge main && git push
```

## 日常开发流程
```bash
cd /workspace/chery-link   # 已在 dev 分支
git add . && git commit -m "说明" && git push
```

### 构建验证节奏（用户约定）
- **中间修复**（多个问题点逐个改）：推送后可轮询 CI 结果，确认编译通过再继续下一个
- **最后一批改完**：推送后**不要等构建结果**，直接汇报；发布由 workflow 自动完成
- CI 偶发失败先看日志区分：Maven Central `429` 是限流（重跑即可），`e: file:///…VehicleService.kt` 才是真编译错

## 工作区文件约定（/workspace 根）
- `chery-link/` 仓库本体；`chery-link.keystore`（+ `.b64`）签名文件，**不可删**
- `notes/`：各需求点的 UI 规格笔记（`notes_*.md`），实现依据，按需查阅
- `uploads/`：解析包原始 zip + 反编译源码，**接口证据来源，保留**（沙箱无 jadx/apktool，删了无法复核）
- `app-release.apk`：最新安装包；`*.py`：发版/改名/上传密钥的运维脚本
- 根目录**不要再堆 GitHub API 探测残留**（`r*.json`/`rel*.json`/`runs*.json`/`lg*.txt` 等），用完即删

## 应用内更新机制（定制后）
- `AppUpdateProtocol` 直接读本仓库 GitHub Releases：`https://api.github.com/repos/zhiyu0215/chery-link/releases/latest`
- 资产名必须是 `app-release.apk`；`browser_download_url` 需为 `github.com/zhiyu0215/chery-link/releases/download/...`
- 证书固定 `RELEASE_CERT=a194cf4ba442dc8ae0e7fd92efc5299539644857e4ba7d59dec01e61fb34c6ee`（换签名文件必须同步改这里）
- **版本号对应关系必须保持**：tag `v0.N` ↔ versionName `0.N` ↔ versionCode `N`（更新校验按此推导，错了会报「版本不匹配」）
- GitHub 未认证请求限流 60 次/小时，触发限流时界面提示「更新服务返回异常状态」
- 仓库无 release 时返回 404，按「已是最新」处理，不报错

## 定制行为约定
- **车辆定位页（`VehicleMapActivity`）已按解析包重写（v0.25+）**：不再有 WebView 地图 / 高德 Key / 隐私同意弹窗，整页结构与解析包一致——自绘车图示意区（`cv4.a` 等价物，网格 + 标记 + 坐标）+「位置」段 + 详情行「车机上报 / 本次刷新 / 坐标 / 坐标系 / 数据来源」（`c91.b` / `c91.c`）+ 按钮「刷新定位 / 导航去这里」（`z92` case 5）。导航只发 `geo:lat,lng?q=lat,lng(地址)`，没有地图应用时 Toast「没有找到可用的地图应用」（`t91` case 16）
- 「位置」是**离线区县表最近匹配**，不是逆地理接口：数据在 `android/app/src/main/assets/china_districts.csv`（来自解析包 `res/raw/`，AreaCity-JsSpider-StatsGov，MIT，高德 GCJ-02 区县中心点），算法照 `qs.e()` + `mm2.F`；阈值收紧到 0.5°（≈55km），取不到就显示「未知 / 未取到完整地址」，**绝不编造门牌地址**
- 车机上报时间只认接口给的时间串（解析包 `uf3.H` / `uf3.f0`：今天/昨天 HH:mm · N 分钟前），解析不了就原样显示，不用手机时间冒充
- **行程轨迹地图仍在用 WebView 高德**（`RecentTripView` + `WebMapPolicy` + `assets/map/index.html` + `build.gradle.kts` 的 `amapWebKey` 强校验），那块**不要删**；只有定位页不再用地图
- **解析包没有内嵌地图（已核实）**：无 amap SDK、无地图原生库、无 WebView 地图、无瓦片；首页「地图背景」只是渐变 + 车图（`ec1.java:916` 明写「不加载地图瓦片」）
- **保养履历（要求 15）走奇瑞车主服务 BFF，真数据**：`GET {bff_base}/2c/chery/car-service/reservation/read/paging-settlement-record?access_token=&pageNo=&pageSize=`，`bff_base = https://mobile-consumer-sapp.chery.cn`。响应 `{status,error,message,data={total,data[],empty}}`；记录字段（解析包 `MaintenanceRecord` 描述符全量）：`id,settlementId,reservationId,contactName,contactPhone,vehicleName,vehicleCode,vin,license,reservationType,erp,facilitator,upkeep,area,province,city,amount,receivedAmount,arrivalTime,settlementTime,syncTime,maintenanceMileage,nextMaintenanceTime,nextMaintenanceMileage,repairContractCode`。SDK：`CheryClient.maintenanceHistory(pageNo,pageSize)`；App：`VehicleService.readData("maintenance",vin,{pageNo,pageSize})` → `MaintenanceHistoryActivity`
  - 口径对齐解析包 `z92`：详情只展示 服务站 / 工单号(=settlementId) / 车架号 / 行驶里程(`maintenanceMileage` + " KM") / 结算日期(`settlementTime` 原文本)
  - **金额（amount/receivedAmount）不展示**：解析包界面同样不展示且单位未注明，只在「原始数据」里留原值，避免把分当元
  - 需 Chery 账号票（解析包原文「当前登录方式没有奇瑞账号票，保养履历需要奇瑞账号登录」），入口仅对 `provider=="chery"` 且平台 0/1/2 开放
- 车型识别：`VehicleModel.resolve()` 按奇瑞官方语义取 **`standardName` → `vehicleName` → `carName` → `modelName` → `typeDesc`**；`standardName` 是车列表接口下发的官方车名（解析包 App 只用它，其 DTO 里根本没有 vehicleName/carName/modelName），缺了它会把「M1E SQRF4J16C 730DHB 豪华型2」这类内部代号串当车名显示。车系（seriesName/series/seriesTitle）**不再排在最前**（旧版拿车系当车型名，「瑞虎8」会覆盖真实车型）。两级宽松度：先严格过滤占位词 / VIN / 纯数字 / 技术代号（SQR…、纯拉丁长串），全不中再宽松兜底；用户别名 `VehicleAliases` 优先级最高
- 天窗告警口径（解析包 `e40` 三态枚举）：**0 = 开启，1 = 关闭，2 = 翘起**（翘起仍算未关）。旧版把 1、2 都当开启，导致天窗关着也一直提示「天窗未关」；取值缺失或无法识别按「未知」处理，不报警
- 车辆页 hero 卡「车型」栏必须用 `VehicleModel.variant()`（细分级描述，与显示名相同则返回空串），**不要再用 `resolve()`**，否则车名与车型两行显示同一个值
- 车况刷新：**无定时刷新**。仅「首次进入」与「后台离开超过 10 分钟回来」时自动刷新，另有手动下拉刷新与右上角刷新按钮
- **刷新类操作一律不得置 `busy`**（要求 1/2，用户明确要求）：`busy` 只服务于真实车控指令防连点。手动刷新与首进同步都走 `quietTask()`，页面全程可滚动、可车控，只在顶部通知条显示「正在刷新车况…」；`syncing` 只用于挡重复触发
- 车辆页「在线/离线」胶囊 = **车况新鲜度**，不是 TBOX 真实在线状态（官方接口无该字段，解析包 App 是硬编码 `true`）：`VehicleDataAge.freshness()` 输出「N 分钟前更新」，超过 24h 才标「离线」
- 续航卡「纯电续航」只在 `powertrain(car)=="hybrid"` 时出现；燃油车只留 燃油/平均油耗/总里程
- 「总里程」只在续航卡内纯展示，**不再有子入口**（原 quickGrid 的总里程磁贴已移除）
- 刷新成功的「车况已刷新」提示已移除，不要加回；`noticeView` 只承载错误 / 加载 / 待确认
- 车况更新时间文案：`vehicleStamp()` → `yyyy年MM月dd日HH点mm分ss秒`
- 登录协议标签：`protocolLabel()` 显示 NTSP / DTSP / STSP / QQ 协议 / 智云 0300（取代原先写死的「老车控」）
- 「蓝牙钥匙实测库」入口已全部移除（登录页、「我的」页、数字钥匙页），`VehicleReportsActivity` 与 `ic_key_reports` 已删除
- 车辆页 `studioVehicle()` 为定制布局：浅灰底 + 白色圆角卡片，卡片不再使用 `clipToOutline`（离屏裁剪是滑动掉帧主因，勿加回）
- 「我的」页 `profileContent()` 的分区顺序对齐参考 App：账号 / 车辆 / 钥匙与权限 / 实验功能 / 交互偏好 / 车辆工具 / 外观 / 桌面与小组件 / 数据与诊断 / 关于 / 退出登录
  - 「数据与诊断」的复制脱敏日志、导出/导入登录态在 `ProfileExtras.kt`（不依赖任何第三方后端）：日志走 `DiagnosticLog.export(file, redacted=true)` 后进剪贴板；登录态读 `SecureStore("session")`，导入时校验 `accessToken` 并 `service.restore()`
  - 参考 App 里依赖它自己后端的功能**一律不移植**（备车计划、哨兵云消息、积分商城、车主分享授权、车况体检评分），入口也不要加
- 首页 `studioHome()` 为定制版式（对齐参考 App，2026 改版）：顶部标题区（车名 + 蓝牙图标 `homeKey` + 定位/消息圆钮 + 第二行「绿点 + 车牌 · 车况新鲜度」+「更新于 … + 刷新」）→ 车展台 `StudioCarView` / 车况数据条 `addTelemetryBar`（顺序由 `topLayout.carFirst` 决定）→ 场景卡 → **快捷控制**（2 行共 8 个圆钮：车锁/解锁/寻车/车窗 + 空调/天窗/尾门/远程启动，卡头胎压胶囊点击跳车辆页胎压详情）→ **车辆功能** 2×2 磁贴（空调/座椅/天窗/远程启动，右上「自定义」进 `openHomeTopLayoutEditor`）→ **车辆状态** 三行（车窗/四轮胎压/车辆安全，「详情」跳车辆页）→ **操作记录**（`recentOps`，只记本会话真实下发，最多 3 条，空态写「暂没有操作记录」）→ 保养提醒行 → 最近行程行（`driveLast` 按 VIN 懒加载一次，失败静默；平台非 0/1 时整行不出现）
  - 旧版「三圆钮 + 磁贴 dock」与横滑分页已删除，不要再加回；圆钮执行中靠 `canControl()` 置灰防连点
  - 状态胶囊的「未知」不等于「未关」：车窗/胎压/安全数据缺失时显示「未知/未上报」，不报警也不显示「未关」
  - **蓝牙钥匙只在顶部标题栏图标（`homeKey`）出现一处**，首页、车辆页 moreCard 都不要再加重复行
- 「我的」页 `profileContent()` 顶部为资料卡：头像 + 账号名 + 「已同步 N 台车 · M 条操作记录」+「已登录」胶囊，下方三列固定为 **在册车辆 / 会话操作（`recentOps`）/ 车况提醒项**。参考 App 的「积分 / 粉丝 / 认证车主」来自其自家后端，按约定不移植，**不要塞假数字**
- 车辆页顶部三块卡片克隆自参考 App `com.inkedus.hajirui` 的「车辆」页：
  - `VehicleTabStyle.kt`：配色 `VStyle`（蓝 #3E61E3 / 背景 #F3F4F7 / 文字 #101114 / 绿 #12B76A / 橙 #D85A0F）、`VehicleBatteryRing` 电量环、`VehiclePhotoStore`（照片按 VIN 存 `filesDir/vehicle-photos`，最长边压到 1080，上限 2MB）
  - `VehicleTabCards.kt`：`hero()` 车辆照片卡（112×76 照片 + 更换车辆照片 + 车名/车型/能源类型/在线胶囊）、`energy()` 续航卡（纯电=续航+电量环，其余=纯电续航/燃油/平均油耗/总里程）、`quickGrid()` 2×2 快捷入口
  - 更换车辆照片走系统图片选择器，requestCode = `11093`（11091/11092 已用于首页布局导入导出）
- 保养 / 车况提醒的逻辑**移植自同一个参考 App**，不是自创：
  - `VehicleMaintenance.kt`：对应它的 `yk2.b(...)`/`bl2`。剩余里程 = `nextMaintenanceKm − 总里程`；剩余天数 = `nextMaintenanceAt` 距今自然日；提前判定默认 500 km / 15 天（`xk2` 默认值），未到期时按「距到期比例」取更近口径
  - 数据来源：车辆接口（`car-manage/list`）下发的 `nextMaintenanceKm` / `nextMaintenanceAt` → 其次用户填写的本车保养计划（prefs `maintenance.plan.*.<vin>`，`yyyy-MM-dd` 或毫秒都可解析）；都没有就显示「未设置」，不编数字
  - `VehicleAlerts.kt`：对应它的 `uw4.f(...)`。胎压阈值 2.0 bar 且**快照需在 5 分钟内**才下结论；尾门/车窗/天窗未关、该保养了、未锁车（`doorLock=1` 且发动机熄火）、发动机未熄火
  - 提醒逐项开关见 `AlertSettings`（prefs `vehicle-alerts`），`alertSettingsDialog()` 对应它的防盗通知设置；`list()` 必须传 settings，否则默认全开
  - 保养卡点击统一进 `maintenanceDetailDialog()`（履历 + 修改计划 / 提醒设置 / 记录上次保养里程）；不要再写成「status==null 才进设置」，那会导致设过计划后改不了计划
  - 参考 App 的「车况体检（评分）」是它自家云端能力（原版也仅风云A9L 新通道支持），未移植
- 蓝牙钥匙（**协议用我们自己的，不抄参考 App**）：
  - 参考 App 的钥匙是它自建的：keystore 别名 `hajirui_ble_rsa` 生成 RSA 密钥对，激活时上报「公钥 + 它自己的 App 签名摘要 + 包名」，云端按它的签名校验（`js.java`，错误码 1020/1022/1024/2017）。换我们签名必然被拒，**这套协议不可复用，不要照抄**
  - 我们走奇瑞官方数字钥匙云：`cloudrivechery.mychery.com/cheryAppData/DKtrans/business`（appId + transportKey + applicationFingerprint），实现在 `bluetooth-key/sdk/.../provisioning/ProvisioningClient`
  - 页面 `bluetooth-key/src/BluetoothKeyActivity.kt`（步骤式 + 一键领取 `oneTapPrepareAndClaim`），控制指令见 `BleKeyForegroundService.sendHomeControl`
  - 状态统一走 `BleKeyStatus.of(context,vin)`（只读服务公开字段：`isRunning/liveVin/isSessionReadyForVin/liveReconnectWaiting/liveStepVerified`），**握手未完成不得显示「已连接」**
  - 入口四处：首页头部钥匙图标（`HomeKey.addTo`，由 `render()` 里的 `homeKey.select(...)` 提供 vin，漏掉 select 会导致图标不显示）、首页车控区底部行、车辆页底部功能区、我的页「钥匙与权限」
  - 车控「操作方式」为蓝牙优先：`requestToggle()` 在 `BleHomeBridge.isSessionReady(vin)` 为真时先走 BLE 直连，按钮带「蓝牙」角标
  - **控车必须等车辆回执**：`sendHomeControl` / 快捷控制 / 靠近远离自动锁 / 钥匙页按钮统一用 `sendControlAwaitReceipt`。早期用的 `sendControl`（只写帧）会在车辆其实没执行时也报「指令已发送」并把本地状态改掉——实测车不动、App 却说成功就是它。身份（0x80）未确认前控车帧会被车辆静默丢弃，所以 `submitControl` 会先催一次身份再最多等 2.4 秒
  - 控车回执结果码有两套：SelfKeyChannel 的 `1/0`，账号事务的 `0xf3/0x5a/0x3f`；`ProtocolEngine` 已同时识别，改动时不要只留一套
  - **蓝牙控车未确认必须转云端**：`bleControlTrusted` 为 true 才先试蓝牙；一次没拿到回执就置 false，本次运行后续直接走 `cloudSend()`。否则车辆静默丢弃时用户只有「已发送」而车不动，且每次都要干等 4 秒超时
  - 仅奇瑞汽车账号（`provider=="chery"`）支持；其他协议入口显示「仅奇瑞汽车账号支持」并禁用
- 系统通知推送（提醒的「提醒到通知栏」部分）：
  - `VehicleAlertNotifier.kt`：渠道 `vehicle-alerts`（IMPORTANCE_HIGH，API 26 必须建渠道否则通知被静默丢弃）。每条提醒一个通知，id 由标题 hash 算得（同一问题更新同一条）；同一标题 1 小时内不重复推送；问题消失后 `clear()` 清通知并删冷却记录，下次出现立刻再推
  - `VehicleAlertJob.kt`：`VehicleAlertSchedule` 用 JobScheduler（id 4103）每 15 分钟（系统最小周期）轮询，与小组件刷新同一机制，**没有常驻前台服务**；`VehicleAlertPoll.run()` 恢复会话 → `GarageCache` 取选中车 → `service.state(vin)` → 判定推送
  - 触发点：`MainActivity.acceptSnapshot()`（所有快照的唯一入口）在非 preview 下调用 `VehicleAlertPoll.post(...)`；`onCreate` 与设置页保存后调用 `VehicleAlertSchedule.ensure/refresh`
  - Android 13+ 需运行时申请 `POST_NOTIFICATIONS`（requestCode `11094`）；`VehicleAlertNotifier.needsPermission()/canNotify()` 判定，设置页有「发送测试通知」用于验证通道
  - 清单需登记 `.VehicleAlertJob`（`BIND_JOB_SERVICE`）与 `.VehicleAlertRestoreReceiver`（BOOT_COMPLETED / MY_PACKAGE_REPLACED，因为用了 `setPersisted(true)`）

## 本地无法构建
- 沙箱内 AAPT2 无法运行（glibc 二进制，Alpine 缺解释器），因此**本机跑不了 `./gradlew`**；编译与产物验证只能靠推送 dev 触发 GitHub Actions

## 发布流水线注意
- `gh release list --limit 1` 的排序不可靠，曾导致版本号回退、新包覆盖旧 release。现已改为「拉全部 tag → semver 排序取最大 → +0.1」，并对 `action-gh-release` 设置 `target_commitish: ${{ github.sha }}`，勿改回
- v0.1–v0.3 的 tag 都指向 `main` 的 e359e10（非实际构建提交）；v0.4 已手工纠正到 0b46492

## 注意
- 公开 fork 无法转私有（GitHub 限制）
- GitHub token 已配置在 `~/.git-credentials`（oauth2 方式）

## 界面改版约定（2026-12，第二批：用户逐条反馈）
- **车辆定位页**（`VehicleMapActivity`）：`位置` 与详情五行（车机上报 / 本次刷新 / 坐标 / 坐标系 / 数据来源）**永远渲染**，取不到写「—」或「未知」，不允许整段消失；`LocationSketch` 自带底色网格，无数据也画占位；20 秒看门狗把「刷新中…」收口为「定位超时，请重试」
- **爱车首页**：右上角只保留消息铃铛（定位入口已移除）；蓝牙徽标 24dp 框 / 20dp 图标（与车名 24f 同高）；「最近行程」栏与底部「车况更新于 …」已删除，不要再加回
- **操作日志**：`OperationLog.kt` 本机持久化（SharedPreferences + JSON），每页 10 条、上限 50 条、超出丢最早；卡片尾部固定「全部记录」，空态也不写「暂无」
- **快捷控制**：一屏正好 4 格 —— 格宽在 `HorizontalScrollView.post` 里按实测宽度 /4 计算，不要改回固定估宽
- **弹层底部沉浸**：`UiKit.sheet()` 在 API≥30 关闭 decor fits 并给 shell 加 `navigationBars` 底距，否则最后一行被小白条压住；子页面统一 `ui.fitSystemBars(this,view)`（`MessageCenterActivity` 已补）
- **启动即退出的元凶（已修）**：`UiKit` 伴生对象里曾用 `android.view.WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS` 初始化常量。该类 API 30 才存在，`UiKit` 一被加载（`onCreate` 里第一句 `ui.edgeToEdge`）就 `NoClassDefFoundError`，App 直接退出。现在改成字面量 `0x18 / 0x2010`，别再换回符号引用；新增 `CrashGuard.kt` 把未捕获异常写到 `files/crash/last.txt`，下次启动弹层里可复制堆栈
- **边到边（沉浸小白条）踩坑**：只把 `navigationBarColor` 设成页面色是不够的。解析包 `Theme.Hajirui` 的做法是**状态栏与导航栏颜色全透明** + 图标明暗跟随背景；再补两件 androidx 会代做的事：`isNavigationBarContrastEnforced=false`（targetSdk 35 在 Android 15 上默认给导航条压灰黑蒙层，就是那条不沉浸的色带）与 `setDecorFitsSystemWindows(false)`。统一入口：`UiKit.edgeToEdge(window)` + `UiKit.padBarInsets(view,padTop,padBottom,padHorizontal,padIme)`，后者按 insets 只加内边距，背景仍铺到屏幕边缘；新页面不要再手写 `systemBarColor` 或自定义 insets 监听。首页底部导航条由它自己吃底部 insets，外层 `chrome` 容器保持铺满
- **我的页**：顺序照解析包 `rc3`（账号资料 / 会话备份 / 行程记录 / 诊断日志 / 主题·皮肤 / 车辆照片 / 桌面小组件 / 免责声明 / 关于 / 退出登录）+ `tq2`（敬请期待 / 赞赏 / 页脚）；准入码、准入答题、车控密码属其自家后端，**不移植**
- **车辆信息弹层**：字段与顺序照解析包 `gx4`（保养提醒 / 车牌 / 车架号 / 车型 / 车型代码 / 通道 / T-Box SN / ICCID / 购车时间 / 上次保养 / 预计下次保养），空值写「—」

## 当前状态（2026-12-18 验证）
- 阶段 1-5 全部完成；`c19a4fc`（dev）CI 构建**成功**，发布产物 **v0.25** 已生成
- 追加：**车辆定位页按解析包重写**（`ea1132d`），CI 通过、发布 **v0.26**；已下载 APK 核实 `assets/china_districts.csv`（152KB）打进包内
- 交接文档 `docs/HANDOVER.md` 中的待确认项已闭环；后续可直接进入真机冒烟或可选优化

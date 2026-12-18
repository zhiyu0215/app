# 交接文档 · chery-link 对标解析包改造

> 本文件为独立可读的交接说明。新会话只需读这一份 + `AGENTS.md` 即可接手。
> 生成时间：最后一次提交 `44173d5`（分支 `dev`）之后。

---

## 1. 项目目标与背景

把 `/workspace/chery-link`（Kotlin 原生 Android 应用，**不用 androidx**，全自绘 `UiKit`，`Activity` + 代码建 UI）改造成功能与界面都对齐官方原版 App（“解析包”，已反编译在本地）的客户端：用户逐条提出差异点，我们把解析包里的**界面形态、文案、字段名、接口路径**原样搬过来，并用**真实接口数据**驱动，绝不编造占位数据。应用通过 GitHub Actions 构建并发布到 GitHub Releases，供手机端 App 内自更新。

- 仓库：`zhiyu0215/chery-link`（fork 自 `q10283245/zhilian-car-control`），**开发分支 `dev`**
- 本仓库代码：`/workspace/chery-link`
- 解析包（唯一规格来源）：`/workspace/uploads/unz/hajirui解析包/full/hajirui-recovery-full/reversed/`（jadx 反编译源码在 `jadx/sources/defpackage/*.java`，另有 `apktool/` 的 smali 与 `res/`）

### 用户长期生效的硬约束（务必遵守）

1. 所有改动“**对标解析包**”：界面形态、文案、字段名、接口路径一律照搬，不自行发明。
2. **不编造、不伪造数据**：拿不到就显示 `未设置 / 未上报 / 未知`，并给出真实入口；没有真实后端的整块功能宁可不做或标“暂不可用”。
3. **依赖解析包自家后端的模块不移植**：积分/粉丝/认证车主、QQ 绑定、车控密码、准入码/准入答题。
4. 蓝牙钥匙只能存在于**一处**（已统一到首页车辆名称右侧）。
5. 用中文回复；代码注释用中文，标识符用英文。
6. 节奏：中间问题点改完**可以等 CI** 验证再继续；最后一批全改完**不要等构建结果**，直接汇报。
7. 版本号对应关系必须保持：`tag v0.N` ↔ `versionName 0.N` ↔ `versionCode N`。
8. 沙箱内**不能**跑 `./gradlew` / AAPT2，构建只能靠推送后在 GitHub Actions 上跑。

---

## 2. 已完成的内容与关键决定

用户本轮共提出 7 项问题点，被拆成 5 阶段计划（已提案获批）。

### #1 蓝牙钥匙徽标（阶段 1，提交 `fd02cd6`）

- 从“右上角 + 下方重复一行”改为**唯一一处**：车辆名称右侧的 30dp 圆形徽标。
- 图标不是自己画的：字形 path 原样取自解析包 `res/drawable/widget_ic_ble_badge_{light,dark,auto}.xml`，落地为 `res/drawable/ic_ble_badge.xml`。
- 五态与无障碍文案照抄解析包 `lt` 枚举：
  `蓝牙钥匙，未开通` / `蓝牙钥匙，未连接，点按连接` / `蓝牙钥匙，连接中` / `蓝牙钥匙，已连接` / `蓝牙钥匙，连接失败，点按查看`。
- 颜色语义照抄 `sq1` 主题对象：未开通/未连接=次要色，连接中=橙，已连接=绿，失败=红；连接中字形缩小并 360° 旋转（`ObjectAnimator`）。
- 连接中每 900ms 刷新一次（服务没有监听 API，只能轮询）。

### #2 消息页（阶段 1）

- 首页右上角**铃声**就是消息入口：现在打开 `MessageCenterActivity`（**长按**仍进入提醒设置 `alertSettingsDialog()`，保留原功能）。
- 双 Tab：**系统消息** + **哨兵提醒**，未读数来自真实接口。
- 接口（全部核实自解析包）：

| 用途 | 方法 | 路径 |
|---|---|---|
| 系统消息 | GET | `web/message/inbox/pagingToC?pageNo=&pageSize=100&messageTypeCode=SYSTEM_MESSAGE` |
| 哨兵提醒 | GET | `web/chery/car-service/tsp-message/list?messageTypeCode=14,15,996,997&isSetRead=&pageNo=&pageSize=40` |
| 未读数 | GET | `web/chery/car-service/tsp-message/getUnread` |

- SDK 侧新增 `CheryClient.systemMessages / sentryMessages / messageUnread`；App 侧 `VehicleService.readData("messages", vin, {type,pageNo,pageSize})` 分发。
- 关键决定：解析包自己的文案写着「智云互联账号暂不提供系统消息 / 哨兵消息」，所以该页**只对 `provider=="chery"` 开放**，其它通道如实提示不支持，不伪造。

### #3.1 快捷控制重做（阶段 2，提交 `e7fad06`）

- 用户纠正过一次：**不是 12 项**，是“一排 4 个、可横滑、最后一项是自定义，自定义里 14 项可增删”。已按此实现。
- 14 项目录逐条照抄解析包 `jf3.a`（key / 中文名 / 是否可切换 / 关联动作），落在新文件 `QuickControls.kt`。
- 默认集 6 项照抄 `jf3.c`：`lock, unlock, flash, window, trunk, defrost`。
- 可见性判定照抄 `jf3.h`：可切换项**任一**动作可用即显示，否则要求**全部**动作可用。
- 编辑弹层文案照抄：「自定义快捷控制」「每页 4 个 · 本车支持的功能才能添加」；上限 12 项；另有“恢复默认 6 项”。
- 关键决定：**配置跟账号走、不跟车走**（存 `home_quick_controls`），渲染时按当前车辆能力过滤——因为解析包 `jf3.b` 也是先过滤再渲染。
- 每项点击都发真实指令（`WidgetToggle` / 车辆上报状态决定方向）；前除霜走配置型指令 `front_windshield`（`frontWindshieldHeat=1, times=10`）。

### #3.2 天窗误报“本车未开通”（阶段 2）

- 根因：解析包用 5 位权限码 `20901/20902/20903`（开/翘/关）任一存在即视为有天窗，我们旧代码写成了 3 位 `209`，恒判定不支持。
- 修正为“任一 5 位码存在即支持”，同时兼容旧分组码 `209` 与平台 `1`。
- 加了一条兜底：只要车辆自身快照里**上报过** `sunroofStatus / sunroofState / skylightStatus / sunroofOperateState`，就认定该车确实有天窗（防止权限接口偶发缺失导致误判）。

### #3.3 胎压改弹层（阶段 2）

- 点胎压胶囊**不再跳“车辆”页**，改为底部弹层显示四轮（左前/右前/左后/右后）压力与温度。
- 单位明确标注 `kPa（1 bar = 100 kPa）`；无数据时显示“本车暂未上报胎压数据”，不做假数字。

### #4 操作日志弹层（阶段 3-4，提交 `44173d5`）

- 结论：解析包里的“操作日志”**不是服务端接口**，是本地会话记录（`最近操作` / `还没有操作记录` / `车控操作会显示在这里`）。所以我们按本地记录实现，不伪造历史。
- `recordOp()` 保留条数 3 → **50**，时间戳改为 `MM-dd HH:mm`；首页头部“全部 N 条”可点，打开 `opsSheet()` 弹层，空态文案照抄解析包。

### #5 更新提醒收不到（阶段 3-4）

- 根因：`UpdateDiscovery` 用一次性 `AtomicBoolean`，**一次失败（网络抖动 / GitHub 限流）后整个进程不再重试**，且失败原因被静默吞掉，界面永远停在“无更新”。
- 改为：10 分钟冷却可重查、记录 `lastFailure` 供界面如实展示、提供忽略冷却的 `retry()`；`AppUpdateActivity.check()` 统一走它，结果同步到首页横幅与“我的 → 版本与更新”副标题（发现新版本 / 上次检查失败：原因 / 已是最新）。

### #6 “我的”页对齐解析包（阶段 3-4）

- 解析包“我的”页条目清单来自 `rc3.java`（14 条）：账号资料、会话备份、车辆照片、桌面小组件、行程记录、主题/皮肤、诊断日志、签名密钥、准入与恢复码、车控密码、退出登录、免责声明、关于本机、版本（“有新版”标记）。
- 我们侧：新增「账号资料」行 + 子页面（服务通道 / 登录态 / 绑定车辆 / 本机账号标识 / 客户端版本 / 会话备份入口）；「导入 / 导出登录态」按解析包更名为「会话备份 · 导出 / 导入」；新增「免责声明」组；诊断日志副标题改为真实占用（`DiagnosticLog.current?.status()`）；版本行与关于行带上真实更新状态。
- 明确**不移植**：准入与恢复码、车控密码、签名密钥（前两者依赖解析包自家后端，后者我们没有对应概念，做了就是假功能）。

---

## 3. 当前进度

| 阶段 | 内容 | 状态 |
|---|---|---|
| 1 | #1 蓝牙钥匙徽标 + #2 消息页 | ✅ 已推送，CI 通过（`fd02cd6`，修复 `03966cd`） |
| 2 | #3.1 快捷控制 + #3.2 天窗 + #3.3 胎压 | ✅ 已推送，CI 通过（`e7fad06`） |
| 3-4 | #4 操作日志 + #5 更新提醒 + #6 我的页 | 🟡 已推送 `44173d5`，**CI 当时处于 in_progress，未确认结果** |
| 5 | #7 车辆定位页按解析包重做 | ❌ **完全未开始** |

**当前卡点只有两个：**

1. `44173d5` 的 CI 结果未确认 —— 接手后第一件事是查它是否 `success`；失败就先修编译错再往下走。
2. #7 定位页一行代码都没改。

工作区状态：`git status` 干净，无未提交改动。

---

## 4. 下一步计划（按顺序）

1. **确认 `44173d5` 的 CI 结果**（命令见第 5 节）。若失败：拉日志区分是 Maven 429 限流（重跑）还是真编译错（读报错行号再改）。
2. **#7 车辆定位页重做**（唯一剩余问题点）。已知结论（见第 6 节坑位）：解析包**没有内嵌地图**，它打开定位的唯一方式就是 `Intent(ACTION_VIEW, "geo:lat,lng?q=lat,lng(地址)")`，失败提示“没有找到可用的地图应用”。所以要做的是：
   - 先定位 `VehicleMapActivity` 里**仍然产出“地图加载失败”的分支**（用 `search_grep` 搜“地图加载失败”，逐个看条件），把它改成解析包同款：坐标展示 + 系统地图跳转，绝不出现死路。
   - 版式按解析包对齐（车辆位置 / 地址 / 最后更新时间 / 更新时间戳 + 跳转按钮）。
   - 不要再去找高德 Key（用户明确说过“不用找解析包的 key”）。
3. **全量自查一遍首页与车辆页**是否还有“未对标”的残留（例如旧的 8 宫格快捷栏相关死代码 `HomeQuickActions`/`HomeQuickActionActivity` 是否还有入口指向；有则一并清理，避免两套并存）。
4. `AGENTS.md` 补记本轮定下的约定（快捷控制 14 项目录、天窗 5 位权限码、更新检查冷却），保持文档与代码同步。
5. 最后一批改完 → 推 `dev` → **不等 CI**，直接汇报（用户明确要求）。

---

## 5. 关键文件、路径与配置（原样）

### 本轮新增 / 重点修改

```
chery-link/android/app/src/main/java/io/github/cherycontrol/QuickControls.kt      # 新增：14 项快捷控制目录 + 持久化
chery-link/android/app/src/main/java/io/github/cherycontrol/UpdateDiscovery.kt    # 重写：带冷却/失败原因的更新检查
chery-link/android/app/src/main/java/io/github/cherycontrol/VehiclePermissionProfile.kt  # 天窗权限码修正
chery-link/android/app/src/main/java/io/github/cherycontrol/MessageCenterActivity.kt     # 阶段1：消息页
chery-link/android/app/src/main/java/io/github/cherycontrol/AppUpdateActivity.kt         # check() 改走 UpdateDiscovery
chery-link/android/app/src/main/java/io/github/cherycontrol/MainActivity.kt              # 3143 行，巨型文件，改动集中在此
chery-link/android/bluetooth-key/src/HomeKey.kt                                   # 蓝牙钥匙徽标（五态）
chery-link/android/app/src/main/res/drawable/ic_ble_badge.xml                     # 蓝牙字形（取自解析包）
chery-link/android/app/src/main/AndroidManifest.xml                               # MessageCenterActivity 注册（exported=false）
chery-link/sdk/chery-vehicle-sdk/android/src/main/kotlin/io/github/cheryvehiclesdk/Client.kt  # 消息三接口
chery-link/android/app/src/main/java/io/github/cherycontrol/VehicleService.kt     # readData("messages")
```

### 快捷控制目录原文（`QuickControls.kt` 核心，照抄 `jf3`）

```kotlin
val all: List<Item> = listOf(
    Item("lock", "车锁", true, listOf(Action.LOCK, Action.UNLOCK)),
    Item("flash", "闪灯鸣笛", false, listOf(Action.FIND)),
    Item("window", "车窗", true, listOf(Action.CLOSE, Action.OPEN, Action.VENT)),
    Item("trunk", "尾门", true, listOf(Action.TAIL_OPEN, Action.TAIL_CLOSE)),
    Item("unlock", "解锁", false, listOf(Action.UNLOCK)),
    Item("lockOnly", "锁车", false, listOf(Action.LOCK)),
    Item("windowOpen", "开窗", false, listOf(Action.OPEN)),
    Item("windowClose", "关窗", false, listOf(Action.CLOSE)),
    Item("trunkOpen", "开尾门", false, listOf(Action.TAIL_OPEN)),
    Item("trunkClose", "关尾门", false, listOf(Action.TAIL_CLOSE)),
    Item("defrost", "前除霜", true, configured = { _ ->
        ConfiguredControl(
            title = "前挡除霜 · 10分钟",
            action = "front_windshield",
            parameters = JSONObject().put("frontWindshieldHeat", "1").put("times", 10)
        )
    }),
    Item("engine", "远程启动", true, listOf(Action.START, Action.STOP)),
    Item("engineStart", "启动车辆", false, listOf(Action.START)),
    Item("engineStop", "远程熄火", false, listOf(Action.STOP))
)

val defaults: List<String> = listOf("lock", "unlock", "flash", "window", "trunk", "defrost")
```

持久化：`SharedPreferences("home_quick_controls")`，key = `keys`，逗号分隔，上限 12 项；空/全非法 → 回落默认 6 项。

### 天窗判定原文（`VehiclePermissionProfile.kt`）

```kotlin
fun listed(id: String) = VehicleCapabilities.cheryPermissionListed(response as? JSONArray, id) != false
fun anyListed(vararg ids: String) = ids.any { VehicleCapabilities.cheryPermissionListed(response as? JSONArray, it) == true }
// 解析包 af2：天窗能力码为 20901(开) / 20902(翘起) / 20903(关)，任一存在即视为支持；
// 旧通道偶尔只下发 3 位分组码 209，一并兼容（原实现只查 209，导致有窗车被判成「本车未开通」）
VehiclePermissionProfile(tailgateOpen = listed("20701"), tailgateClose = listed("20702"),
    sunroof = car.optString("platform") in setOf("0", "1") && (anyListed("20901", "20902", "20903") || listed("209")))
```

快照兜底（`MainActivity.acceptSnapshot`）：

```kotlin
if(!permissions.sunroof && listOf("sunroofStatus","sunroofState","skylightStatus","sunroofOperateState")
        .any {fresh.has(it) && !fresh.isNull(it)}) permissions=permissions.copy(sunroof=true)
```

### 更新检查（`UpdateDiscovery.kt` 骨架）

```kotlin
@Volatile var offer: UpdateOffer?=null; private set
@Volatile var lastFailure: String?=null; private set      // null = 上次成功
@Volatile var checkedOnce: Boolean=false; private set
private const val COOLDOWN_MS=10*60*1000L

fun check(context: Context,done: ()->Unit={}) { if(System.currentTimeMillis()-lastRun<COOLDOWN_MS) return; run(context,done) }
fun retry(context: Context,done: ()->Unit={}) = run(context,done)   // 忽略冷却
```

更新源与校验（固定不可乱改）：

```
https://api.github.com/repos/zhiyu0215/chery-link/releases/latest
资产名：app-release.apk
RELEASE_CERT = a194cf4ba442dc8ae0e7fd92efc5299539644857e4ba7d59dec01e61fb34c6ee
证书固定；404 视为“已是最新”；未认证请求限流 60 次/小时
```

### 应用与签名

```
applicationId = cn.wfsever.cherycontrol        namespace = io.github.cherycontrol
versionCode 默认 1_000_076（-PcheryVersionCode 覆盖）
versionName 默认 0.5.29   （-PcheryVersionName 覆盖）
keystore: /workspace/chery-link.keystore  别名 chery-link  口令 chery0215
workflow: chery-link/.github/workflows/build-apk.yml（push dev / 手动），只构建 :app:assembleRelease
minSdk 26 / compileSdk 35 / 无 androidx
```

### 常用命令

```bash
# 推送触发构建
cd /workspace/chery-link && git add -A && git commit -m "说明" && git push origin dev

# 查 CI（PAT 用环境变量，不要把 token 写进仓库）
curl -sL -H "Authorization: token $GH_TOKEN" \
  "https://api.github.com/repos/zhiyu0215/chery-link/actions/runs?per_page=3" -o /workspace/s.json
python3 -c "
import json
for r in json.load(open('/workspace/s.json'))['workflow_runs'][:3]:
    print(r['head_sha'][:7], r['status'], r['conclusion'])
"

# 看某个 run 的失败日志
curl -sL -H "Authorization: token $GH_TOKEN" \
  "https://api.github.com/repos/zhiyu0215/chery-link/actions/runs/<RUN_ID>/jobs" -o /workspace/j.json
```

---

## 6. 坑与注意事项

### 环境 / 工具

- 沙箱**没有** Android SDK 构建能力（不能 `./gradlew`、不能 AAPT2），构建只能看 CI。
- 命令**禁止** `cd ..`（用绝对路径或 `git -C`）；禁止 heredoc；禁止 `curl | python`（先写文件再解析）。
- BusyBox 的 `grep` **不支持 `--include`**，要么给显式路径，要么用 `search_grep` 工具。
- 查文件/搜索内容优先用 `read_file` / `search_grep`，不要用 `cat`/`grep`/`sed` 看文件。
- `write_file` 覆盖已存在文件必须 `overwrite: true` 或先 `read_file`，否则 409。
- `update_plan` 在未获批 `propose_plan` 前调用会 403。
- 长 sleep 轮询 CI 会被用户手动停止 —— 用 200~240s 一次性查询，别堆循环。

### 解析包取证

- `apktool` 的 **smali 里中文是 `\uXXXX` 转义**，直接 grep `蓝牙钥匙` 什么也搜不到；用 `search '\\u84dd\\u7259\\u94a5\\u5319'` 这种形式。
- jadx 的 `defpackage/*.java` 文件名是混淆后的短名，靠中文串反查：
  `grep -rhno '"[^"]*记录[^"]*"' defpackage/*.java` 这类手法最快。
- 关键证据文件索引：`jf3`（快捷控制目录）、`lt` / `nt` / `bu4`（蓝牙钥匙状态与徽标）、`rc3`（我的页条目）、`w1`（我的页组合）、`xq1`（底部三 Tab）、`af2`/`jk1`/`d40`（权限码）、`rm1`/`pt`/`cn`（消息三接口）。

### 代码约定（不符即编译失败或样式错乱）

- **无 androidx**：不要 import `androidx.*`；`Activity` 直接用 `android.app.Activity`。
- 颜色都在 `UiKit` 上：`ui.bg / card / white / secondary / mint / orange / red / ready / light`；主题派生色用 `VStyle.text(ui) / sub(ui) / faint(ui) / line(ui) / sunken(ui) / blue(ui)`。
- `ui.text(value,size,color,bold)` **不挂父容器**；要挂用 `ui.label(parent, value, ...)`。这俩混用是本项目最常见的编译错。
- 布局助手：`ui.row() / column() / gap / space / weighted / dp / shape(color,radius,border) / panel(padding,color,radius) / listRow(title,subtitle,icon,enabled){ } / sheet(activity,title,dismissible){ body,dialog -> } / interactive(view,enabled){ }`。
- `ui.sheet(...)` **已经 show 过**，不要再 `.show()`（本轮踩过：重复 show 会崩）。
- `bluetooth-key` 模块通过 `sourceSets["main"].java.srcDir("../bluetooth-key/src")` 编译进 app，所以 `HomeKey.kt` 能引 `UiKit`；`HomeKey.addTo(host, ui, enabled)` 签名被 `noBle` stub 依赖，**不要改签名**。
- `VehicleProviders.service(ctx, provider)` 返回 `VehicleGateway`（**不是** `VehicleService`）；`readData` 返回 `Any?`，取值必须 `as? JSONObject` 转型后再 `optInt/optString`。
- `MainActivity.kt` 已 3143 行：改之前必须 `read_file` 目标行区间，否则 `replace_file_content` 报 409 stale context。

### 业务判断上的坑

- 天窗：**别再只看 3 位权限码**，那是有窗车被判“未开通”的根因。
- 快捷控制：配置跟账号走不跟车走；换车要按新车的可用项过滤，不可用的差值**不要**自动写回配置（否则换回原车会丢项）。
- 胎压：单位是 kPa，`TyreReading.pressureKPa` 可能为 null，必须走 `hasData` 判断，不要 `!!`。
- 消息页：只在 `provider == "chery"` 下有意义，其它通道如实提示“暂不提供”，这是解析包自己的口径。
- 定位页：**解析包没有地图引擎**（无 amap SDK、无 WebView 地图、无瓦片），`ec1.java:916` 明写“不加载地图瓦片”；它唯一动作是 `Intent(ACTION_VIEW, "geo:...")`，失败 Toast“没有找到可用的地图应用”。所以“地图加载失败”不可能是“缺 Key”，要按代码分支逐个排查，别再去找 key。
- 更新：GitHub 限流 60 次/小时很常见，不要把限流当成“无更新”；404 才算“已是最新”。

### 用户沟通

- 用户会成批说问题点，并要求“先记录、不思考、不改代码、不构建，等我说开始”。照做，不要抢跑。
- 不要编造进度：CI 没确认就写“未确认”，功能没做就写“未开始”。
- 汇报要指出**根因**（例如“天窗是权限码位数写错”“更新是一次性失败锁死”），用户认这个。

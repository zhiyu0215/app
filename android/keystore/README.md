# Android 发布签名（本仓库 CI 用）

此目录是给 GitHub Actions 构建**已签名 APK** 用的最低限度签名材料。

| 文件 | 作用 |
| --- | --- |
| `chery-control-release.p12` | PKCS12 密钥库，别名 `chery-control`，RSA 2048，有效期至 2056-12-11 |
| `signing.properties` | Gradle 读取的凭据：`storeFile` / `storePassword` / `keyAlias` / `keyPassword` / `storeType` |

Gradle 侧（`android/app/build.gradle.kts`）通过 `CHERY_SIGNING_PROPERTIES` 环境变量
或 `-PcherySigningProperties=<路径>` 定位该配置文件，CI 里由工作流写入 `$RUNNER_TEMP`。

指纹（SHA-256）：
`4D:54:1D:D2:55:62:1F:85:C7:4B:0F:71:41:6C:E3:EA:E5:09:09:7F:BE:3F:2F:E1:BE:66:FB:FA:FA:73:CB:B3`

## 安全说明

仓库是**公开**的，所以签名私钥与口令对所有人可见 —— 这只能用于自建/测试分发的 CI 产物，
不能作为发布到应用商店的正式密钥。要换成私密密钥：

1. `base64 -w0 your-release.p12` → 存进仓库 Secret `ANDROID_KEYSTORE_BASE64`
2. 另设 Secrets：`ANDROID_KEYSTORE_PASSWORD`、`ANDROID_KEY_ALIAS`、`ANDROID_KEY_PASSWORD`
3. 工作流检测到 `ANDROID_KEYSTORE_BASE64` 时会优先使用 Secret，忽略本目录文件
4. 之后可从仓库删除本目录的密钥库

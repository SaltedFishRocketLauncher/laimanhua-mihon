# 签名设计说明

> 本文描述本仓库（来漫画 Mihon 扩展）的 APK 签名链路、密钥管理方式，
> 以及 2026-12-26 密钥轮换的背景与影响。

## 一句话

**签名私钥只存在 GitHub Secrets 里，CI 在构建时临时还原到 runner 磁盘，
签名完成后立即删除；APK 的实际证书指纹必须与 Secret 中的期望指纹一致，
否则中止发布。**

## 1. 四个 Secret

| Secret | 内容 | 说明 |
|---|---|---|
| `KEYSTORE_BASE64` | keystore 文件的 base64 | 私钥，明文密码在 `KEYSTORE_PASSWORD` |
| `KEYSTORE_PASSWORD` | keystore 密码 | |
| `KEY_ALIAS` | 密钥别名 | 固定 `laimanhua` |
| `EXPECTED_SIGNER_SHA256` | 证书 DER 的 SHA-256（小写 hex，64 位） | 用于校验签名一致性 |

仓库代码、`build.gradle`、任何提交里**都没有** keystore 或密码。

## 2. 签名流程（`publish.yml` 的 build job）

```
Prepare signing keystore   ← 从 Secret 还原 keystore，keytool 验证可读
        ↓
Build APK                  ← Gradle 用环境变量里的密钥签名
        ↓
Verify APK                 ← apksigner 读 APK 证书指纹，与 EXPECTED_SIGNER_SHA256 比对
        ↓
Generate repo index        ← gen_index.py 读 APK 证书指纹写入 index.pb
        ↓
Remove signing keystore    ← if: always()，无论成败都删临时文件
```

publish job 是**另一台 runner**，拿不到 keystore 与密码——它只负责把
build job 产出的 `dist/` 推送到 `repo` 分支。

## 3. build.gradle 的签名配置

```groovy
signingConfigs {
    release {
        def ksPath = System.getenv('KEYSTORE_PATH')
        def ksPass = System.getenv('KEYSTORE_PASSWORD')
        if (ksPath != null && ksPass != null) {
            storeFile file(ksPath)
            storePassword ksPass
            keyAlias System.getenv('KEY_ALIAS') ?: 'laimanhua'
            keyPassword System.getenv('KEY_PASSWORD') ?: ksPass
        }
    }
}
```

三条硬约束（**不要回退**）：

1. **不回退到仓库里存档的 keystore**——公开仓库里的私钥等于对所有能读仓库的人开放签名能力。
2. **不自动 `keytool -genkeypair`**——签名悄悄变掉会让所有已装用户无法覆盖安装。
3. **缺 Secret 直接失败**——`publish.yml` 里检查为空即 `exit 1`，宁可构建失败也不发错包。

## 4. 签名指纹是什么

Mihon 用 **APK 签名证书 DER 的 SHA-256 小写十六进制**作为 `signingKey`，
写在 `index.pb` 里。客户端下载扩展后，会校验下载到的 APK 签名是否匹配。

`gen_index.py` 的 `signing_cert_sha256(apk_path)` 读的是 APK 内
`META-INF/*.RSA` 证书。当前指纹：

```
5524c1e0e57027123c7388853869001de28b7acbda76c0625237b8ce52db3eea
```

## 5. 密钥轮换（2026-12-26）

### 为什么换

旧的签名 keystore 曾以 `signing/laimanhua.keystore` 形式存在于公开仓库的
**旧提交记录**里（`repo` 分支历史），且密码 `laimanhua` 在 `build.gradle`
历史里明文可见。任何人按 SHA 都能从 GitHub API 取到那份 keystore，
它和当时线上使用的是同一把。

### 换之前 vs 换之后

| 项目 | 换之前 | 换之后 |
|---|---|---|
| 签名指纹 | `b755d6a2...efe0d8a` | `5524c1e0...db3eea` |
| 旧密钥 | 暴露在公开历史 | 已作废 |
| 已装用户 | 正常使用 | 仍可用，但**无法覆盖安装新版** |

### 影响

- **升级到 1.4.93 时，Mihon 会提示签名不一致、无法覆盖安装。**
- 用户需要**卸载旧版扩展，再安装新版**。
- **书库与阅读记录不受影响**——它们存在 Mihon 应用自己的数据库里，不在扩展里。
- 旧版**仍能正常使用**（图源解析不依赖签名），只是收不到后续更新。

### 旧密钥的残留

GitHub 上旧提交里的 keystore 对象**无法删除**（`git push --force` 只是让分支
不再指向它）。但新密钥已启用、旧密钥已作废，用它签的包无法覆盖安装已升级的用户。

## 6. 故障排查

| 现象 | 可能原因 | 处理 |
|---|---|---|
| `keytool 无法读取 keystore` | 密码错 / 文件坏 | 重新生成 `KEYSTORE_BASE64` |
| `签名指纹不一致，已中止发布` | Secret 里的指纹与实际不符 | 核对 `EXPECTED_SIGNER_SHA256` |
| `缺少 Secret KEYSTORE_BASE64` | Secret 未配置 | 补齐四个 Secret |
| `EXPECTED_SIGNER_SHA256 归一化后长度 != 64` | Secret 内容格式错 | 应为 64 位小写 hex |
| 用户装不上新版 | 签名变更 | 卸载旧版重装 |

## 7. 相关文件

- `.github/workflows/publish.yml` —— 签名步骤与校验
- `build.gradle` —— signingConfigs
- `index-gen/gen_index.py` —— 从 APK 读证书指纹写索引
- `index-gen/decode_pb.py` —— 校验 index.pb 与期望指纹

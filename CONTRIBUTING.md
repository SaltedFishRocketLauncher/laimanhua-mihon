# 参与开发

## 环境

| 项 | 要求 |
|---|---|
| JDK | 17+（CI 用 Temurin 17） |
| Kotlin | 1.9.22（与 `build.gradle` 一致） |
| Android SDK | 仅出 APK 时需要（compileSdk 34）；跑回归不需要 |

本机没有 Android SDK / JDK 时也能验证逻辑，见下面的回归套件。

## 回归套件

`tools/regression/` 直接编译真实 `LaiManHua.kt`（用桩替代 extensions-lib 与 Android），对 `fixtures/` 里保存的页面跑断言，不需要模拟器。

```bash
bash tools/regression/run.sh
```

```powershell
pwsh tools/regression/run.ps1
# 工具链不在 PATH 时：
pwsh tools/regression/run.ps1 -JdkPath "C:\path\to\jdk" -KotlinJar "C:\path\to\kotlin-compiler-1.9.22.jar"
```

首次运行会下载 Kotlin 编译器与 6 个依赖 jar 到 `~/.cache/`（CI 缓存同一路径）。

**修站点 bug 时**：把出问题的页面另存到 `fixtures/`，在 `Regression.kt` 加一条 `check`，然后跑通。套件本身不联网。

## 改动流程

1. 一个 commit 一件事，能单独编译。
2. 提交前必须 `RESULT failed=0`。
3. 站点改版导致的解析变更，同时更新 `.github/workflows/publish.yml` 里的站点哨兵标记。
4. 版本号由 CI 按提交数生成，不要手改 `build.gradle` 里的版本。

## 代码约定

- Kotlin 4 空格缩进，行宽 120，禁止星号导入。
- 注释只写「为什么」（约束 / 实测依据 / workaround），不复述代码。
- `SManga.url` / `SChapter.url` 必须存相对路径，由宿主拼 `baseUrl`。
- 请求头用 `set` 不用 `add`：`super` 已带 User-Agent，`add` 会产生两个 UA 导致 400。
- 页面与图片分开配置超时与重试；HEAD 探测不重试。

## 发布

push 到 `main` 即触发 `.github/workflows/publish.yml`：JVM 回归 → 构建 APK → 校验清单 → 生成 `index.pb` → 发布到 `repo` 分支。

签名材料**只从仓库 Secrets 读取**（`KEYSTORE_BASE64` / `KEYSTORE_PASSWORD` / `KEY_ALIAS`），缺任何一个都直接失败，不存在任何回退：

- 不回退到 `repo` 分支上存档的 keystore——那是公开仓库，私钥放进去等于对所有能读仓库的人开放签名能力。
- 不自动 `keytool -genkeypair`——签名悄悄变掉会让所有已装用户无法覆盖安装，只能卸载重装（书库不受影响，Mihon 的数据存在应用自身数据库里）。

构建完成后工作流还会用 `EXPECTED_SIGNER_SHA256` 校验 APK 的实际签名指纹，对不上就中止发布。

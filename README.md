# 来漫画（laimanhua88）Mihon 图源

[![build](https://github.com/SaltedFishRocketLauncher/laimanhua-mihon/actions/workflows/publish.yml/badge.svg)](https://github.com/SaltedFishRocketLauncher/laimanhua-mihon/actions/workflows/publish.yml)

为 [Mihon](https://mihon.app) / Tachiyomi 写的 Kotlin 图源，站点为 `laimanhua88.com`。

> **定位：备用源。** 主用其他源，某些作品的章节加载不出来时，用这个源补读。
> 个人自用，不保存漫画内容；漫画版权归原作者及原站点所有，请支持正版。

## 安装

Mihon → **设置 → 浏览 → 扩展仓库** → 添加：

```
https://raw.githubusercontent.com/SaltedFishRocketLauncher/laimanhua-mihon/repo/index.pb
```

回到 **浏览 → 扩展**，下拉刷新，找到「来漫画」安装。

- 使用 `index.pb` 索引（Mihon 已不再支持旧的 `index.min.json` 商店 URL）。
- 签名固定。**1.4.93 起更换了签名密钥**（旧密钥曾暴露在公开提交里），
  因此升级到 1.4.93 及以上版本时，Mihon 会提示签名不一致、无法覆盖安装。
  此时请**先卸载旧版扩展再安装新版**。Mihon 的书库与阅读记录存在应用自己的数据库里，
  卸载扩展不会丢失书库。

## 更新

扩展列表下拉刷新即可，版本号随提交数递增。

## 功能

| 分类 | 能力 |
|---|---|
| 热门 | `zaixian_hit.html` 15 个风云榜合并去重 |
| 最新 | `zaixian_recent.html` 单页 |
| 搜索 | 站内 `/statics/search.aspx`，支持标题中间词与分页 |
| 筛选 | 浏览视图（排行 / 分类）、15 个榜单、17 个分类，分类页可翻页 |
| 详情 | OG 标签优先，缺标签时回退 DOM；自动识别 GB18030 / UTF-8 |
| 章节 | `div.plist` → `#chapterList` → 正则三级兜底，按章节号去重 |
| 图片 | `picTree` / `qTcms_S_m_murl_e` 内联列表解码，三台 CDN 自动切换，每页独立 Referer |

网络层：代理策略完全跟随 Mihon 与系统（插件不干预）、IPv4 优先、5xx 分级退避、图片主机失败自动切换、详情与章节请求单飞合并。

## 已知限制

- 依赖 extensions-lib 1.4.2.1（JitPack 上无更高版本），沿用已废弃的 `HttpSource` 旧 API；suspend 迁移需等依赖可用后独立立项。
- 图片列表由站点脚本内联生成，站点改模板时需要跟进解析。

## 开发

见 [CONTRIBUTING.md](CONTRIBUTING.md)。本地回归（不需要 Android SDK）：

```bash
bash tools/regression/run.sh          # Linux / macOS / Git Bash
```

```powershell
pwsh tools/regression/run.ps1         # Windows，可用 -JdkPath / -KotlinJar 指定工具链
```

## 许可

[MIT](LICENSE)。图源代码可自由使用；漫画内容版权归原作者与原站点，本项目不主张任何权利。

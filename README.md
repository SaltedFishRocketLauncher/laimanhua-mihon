<div align="center">

<img src="assets/icon.png" width="112" height="112" alt="来漫画 图标" />

# 来漫画 · Mihon 图源扩展

laimanhua88.com 的备用漫源。主源章节加载不出来时，切到这里继续看。

![version](https://img.shields.io/badge/dynamic/json?url=https%3A%2F%2Fraw.githubusercontent.com%2FSaltedFishRocketLauncher%2Flaimanhua-mihon%2Frepo%2Findex.min.json&query=%24%5B0%5D.version&label=version&color=F2B33D&style=flat-square)

个人自用 · 不保存漫画内容 · 自动构建

</div>

---

## 安装

在 Mihon 的 **设置 → 浏览 → 扩展仓库** 中添加：

```
https://raw.githubusercontent.com/SaltedFishRocketLauncher/laimanhua-mihon/repo/index.pb
```

回到 **浏览 → 扩展**，下拉刷新，找到「来漫画」安装。

> 使用 `index.pb` 索引，旧版 `index.min.json` 不支持新版 Mihon。
>
> 更新时如提示签名冲突，先移除旧版本再安装。

手动安装：[下载最新 APK](https://raw.githubusercontent.com/SaltedFishRocketLauncher/laimanhua-mihon/repo/apk/laimanhua-mihon-release.apk)

## 功能

- **浏览**：热门、最新、17 个分类、15 个榜单
- **搜索**：按拼音首字母查站点字母索引
- **详情**：标题、作者、封面、状态、更新时间
- **阅读**：章节列表、`picTree` 图片解析、多图床容错

## 已知限制

- 搜索不是全文检索，按字母索引查找；跨首字母时可能需要继续翻页
- 站点改版或 Cloudflare 挑战可能导致临时不可用
- `raw.githubusercontent.com` 在部分网络环境下可能较慢

## 更新

推送 `main` 后由 GitHub Actions 自动构建并更新 `repo` 索引。Mihon 下拉刷新扩展即可覆盖升级。

版本与改动见 [提交记录](https://github.com/SaltedFishRocketLauncher/laimanhua-mihon/commits/main)。

## 构建

<details>
<summary>本地构建与版本规则</summary>

```text
versionCode = git rev-list --count HEAD
versionName = 1.4.$versionCode
```

依赖 `extensions-lib 1.4.2.1`（RxJava API）。推送 `main` 自动构建 APK、生成索引并发布到 `repo` 分支。

</details>

## 免责声明

本项目仅供个人学习与技术研究使用。所有漫画内容版权归原作者及原站点所有，请支持正版。

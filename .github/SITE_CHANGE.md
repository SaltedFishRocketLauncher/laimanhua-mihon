# JVM 回归失败时，先看这里。

# 图源解析依赖站点 HTML 结构，站点改版会直接导致失效。
# 注意：publish.yml **不联网访问源站**。CI 只做编译、回归、打包与发布，
# 与 GitHub 上游（keiyoushi/extensions-source、mihonapp/mihon）一致。
# 站点是否改版由用户端感知（解析失败抛 SiteChangedException），不靠 CI 探测——
# 境外 runner 访问境内站会被挡，探出来的结果不可信，反而会阻断正常发布。

## 第一步：跑回归

```bash
bash tools/regression/run.sh
```

失败项会打印出具体的断言，指向 `Regression.kt` 里对应的 `check`。

## 第二步：确认是不是改版

```bash
curl -sSL -A "Mozilla/5.0" https://www.laimanhua88.com/kanmanhua/dafengdagengren/ | head -100
```

对照 `LaiManHua.kt` 里实际用到的选择器：

| 检查项 | 页面 | 标记 |
|---|---|---|
| 详情页 | `/kanmanhua/{slug}/` | `og:title`、`og:novel:category`、`/kanmanhua/{slug}/{id}.html` |
| 最新更新 | `/kanmanhua/zaixian_recent.html` | `updateList`、`class="[^"]*video` |
| 搜索页 | `/statics/search.aspx?key=…` | `dmList`、`class="fl cover"` |
| 榜单 | `/kanmanhua/zaixian_hit.html` | `allTop`、`vtip` |

## 第三步：修解析

1. 把新页面另存到 `tools/regression/fixtures/`（**必须保留原始字节**，`.gitattributes` 已对 `*.html` 关掉换行转换）。
2. 在 `Regression.kt` 加一条断言，先让它红。
3. 改 `LaiManHua.kt` 里的解析，修到绿。
4. 站点的稳定标记变了，同步更新本文件的表格。

## 常见失效点

| 症状 | 通常原因 |
|---|---|
| 详情页字段为空 | OG 标签被去掉，且 DOM 回退选择器也变了 |
| 阅读页 0 张图 | 图片列表变量改名（`picTree` / `qTcms_S_m_murl_e`）或分隔符变化 |
| 章节列表空 | `div.plist` 结构变了，且正则兜底的路径格式也变了 |
| 搜索恒空 | `/statics/search.aspx` 改路径或参数名 |
| 分类翻页到底 | `#pagerH` 改结构 |
| 图片 403/415 | 图床换了 Referer 规则或 CDN 域名 |

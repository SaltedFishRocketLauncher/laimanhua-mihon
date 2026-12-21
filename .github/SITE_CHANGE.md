# 站点改版哨兵或 JVM 回归失败时，先看这里。
#
# 图源解析依赖站点 HTML 结构，站点改版会直接导致失效。
# publish.yml 在构建前会用 curl 抓几个页面并 grep 关键标记，
# 全部标记消失才失败（单个 class 改名不算改版，避免误报阻断构建）。

## 第一步：确认是不是改版

```bash
curl -sSL -A "Mozilla/5.0" https://www.laimanhua88.com/kanmanhua/dafengdagengren/ | head -100
```

对照 `publish.yml` 里 `check_page` 的标记：

| 检查项 | 页面 | 标记 |
|---|---|---|
| 详情页 | `/kanmanhua/{slug}/` | `og:title`、`og:novel:category`、`/kanmanhua/{slug}/{id}.html` |
| 最新更新 | `/kanmanhua/zaixian_recent.html` | `updateList`、`class="[^"]*video` |
| 搜索页 | `/statics/search.aspx?key=…` | `dmList`、`/kanmanhua/25470/` |
| 榜单 | `/kanmanhua/zaixian_hit.html` | `allTop`、`vtip` |

网络超时（HTTP≠200）只会告警、不阻断构建——那是抖动，不是改版。

## 第二步：跑回归

```bash
bash tools/regression/run.sh
```

失败项会打印出具体的断言，指向 `Regression.kt` 里对应的 `check`。

## 第三步：修解析

1. 把新页面另存到 `tools/regression/fixtures/`（**必须保留原始字节**，`.gitattributes` 已对 `*.html` 关掉换行转换）。
2. 在 `Regression.kt` 加一条断言，先让它红。
3. 改 `LaiManHua.kt` 里的解析，修到绿。
4. 若站点的稳定标记变了，同步更新 `publish.yml` 的哨兵。

## 常见失效点

| 症状 | 通常原因 |
|---|---|
| 详情页字段为空 | OG 标签被去掉，且 DOM 回退选择器也变了 |
| 阅读页 0 张图 | 图片列表变量改名（`picTree` / `qTcms_S_m_murl_e`）或分隔符变化 |
| 章节列表空 | `div.plist` 结构变了，且正则兜底的路径格式也变了 |
| 搜索恒空 | `/statics/search.aspx` 改路径或参数名 |
| 分类翻页到底 | `#pagerH` 改结构 |
| 图片 403/415 | 图床换了 Referer 规则或 CDN 域名 |

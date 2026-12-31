# 第三方许可证与声明 / Third-party notices

LightChat 自有代码采用 MIT License。此表延续原依赖清单，rc12 新增 jsoup 1.24.1 用于离线解析已下载的 HTML。依赖项保留各自的许可证与声明。

## 可选联网资料

rc13 按用户查询主题使用[原神官网](https://ys.mihoyo.com/main/news)与[国际服官网](https://genshin.hoyoverse.com/en/news)的公开新闻列表。由 act-api-takumi-static.mihoyo.com 或 sg-public-api-static.hoyoverse.com 提供。文章、标识与其他资料归对应权利人所有。仅按需显示摘要及有限的原文片段和出处，不在源码包附带官网全文。

下列来源按需在线查询。客户端会清洗标记、筛选、排序或截取原内容。来源网页、数据、商标和第三方内容保留各自权利。发布或再利用搜索内容时请遵守每个来源的条款。

- [Mwmbl 开发者页面](https://developer.mwmbl.org/)、[v2 接口](https://api.mwmbl.org/api/v2/openapi.json)、[使用条款](https://developer.mwmbl.org/terms/)与[隐私说明](https://developer.mwmbl.org/privacy/)。其搜索结果适用 [CC BY-NC-SA 4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/) 及各内容权利人的限制。
- [MediaWiki REST 搜索](https://www.mediawiki.org/wiki/API:REST_API/Reference)返回维基百科贡献者撰写的文章摘要，注明条目地址，正文通常适用 [CC BY-SA 4.0](https://creativecommons.org/licenses/by-sa/4.0/)，详情见各条目历史和授权声明。
- [卡池速览](https://github.com/Xiao-QiLin/gacha-pools-data)提供以 jsDelivr 分发的公开排期，另按具体版本查询 [BWIKI 原神社区](https://wiki.biligame.com/ys/)。只提取对应时间和名称等事实，社区数据不能替代游戏官方公告。
- [Python 文档及许可证](https://docs.python.org/3/license.html)由 Python Software Foundation 和贡献者维护。按版本读取发布说明的摘要。
- [Coinbase Exchange ticker](https://docs.cdp.coinbase.com/api-reference/exchange-api/rest-api/products/get-product-ticker)提供特定市场的成交记录，限个人查阅。请遵守其市场数据条款。

- [GitHub 公开仓库检索](https://docs.github.com/en/rest/search/search#search-repositories)仅在相关主题下使用，不附带用户凭据。请遵守 [GitHub 条款](https://docs.github.com/en/site-policy/github-terms/github-terms-of-service)。
- [SearXNG](https://docs.searxng.org/dev/search_api.html) 需使用可信且允许 JSON 查询的实例。Bing RSS 需取得用于 AI 检索的授权。页面正文仅按用户许可访问，内容版权仍归页面权利人。

## Android APK 运行时依赖（58 distinct coordinates）

除 jsoup 使用 MIT License 外，原清单中其他运行时依赖的 Maven POM（含必要父 POM）声明 Apache License 2.0，完整标准文本见 [Apache-2.0.txt](third-party-licenses/Apache-2.0.txt)。原生包中可发现的 LICENSE/NOTICE 文件按原字节保存，坐标来源和文件映射见下方 inventory。

| Artifact (group:module:version) | Declared license | Metadata source |
|---|---|---|
| org.jsoup:jsoup:1.24.1 | [MIT License](third-party-licenses/embedded/f5d724c5818010c6-jsoup-LICENSE.txt) | https://jsoup.org/license |
| androidx.activity:activity-ktx:1.13.0 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.activity:activity-ktx:1.13.0 |
| androidx.activity:activity:1.13.0 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.activity:activity:1.13.0 |
| androidx.annotation:annotation-experimental:1.4.1 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.annotation:annotation-experimental:1.4.1 |
| androidx.annotation:annotation-jvm:1.10.0 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.annotation:annotation-jvm:1.10.0 |
| androidx.appcompat:appcompat-resources:1.7.1 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.appcompat:appcompat-resources:1.7.1 |
| androidx.appcompat:appcompat:1.7.1 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.appcompat:appcompat:1.7.1 |
| androidx.arch.core:core-common:2.2.0 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.arch.core:core-common:2.2.0 |
| androidx.arch.core:core-runtime:2.2.0 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.arch.core:core-runtime:2.2.0 |
| androidx.collection:collection-jvm:1.5.0 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.collection:collection-jvm:1.5.0 |
| androidx.compose.runtime:runtime-annotation-android:1.9.0 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.compose.runtime:runtime-annotation-android:1.9.0 |
| androidx.concurrent:concurrent-futures:1.1.0 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.concurrent:concurrent-futures:1.1.0 |
| androidx.core:core-ktx:1.19.1 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.core:core-ktx:1.19.1 |
| androidx.core:core-viewtree:1.0.0 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.core:core-viewtree:1.0.0 |
| androidx.core:core:1.19.1 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.core:core:1.19.1 |
| androidx.cursoradapter:cursoradapter:1.0.0 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.cursoradapter:cursoradapter:1.0.0 |
| androidx.customview:customview-poolingcontainer:1.0.0 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.customview:customview-poolingcontainer:1.0.0 |
| androidx.customview:customview:1.0.0 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.customview:customview:1.0.0 |
| androidx.drawerlayout:drawerlayout:1.0.0 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.drawerlayout:drawerlayout:1.0.0 |
| androidx.emoji2:emoji2-views-helper:1.3.0 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.emoji2:emoji2-views-helper:1.3.0 |
| androidx.emoji2:emoji2:1.3.0 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.emoji2:emoji2:1.3.0 |
| androidx.fragment:fragment:1.5.4 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.fragment:fragment:1.5.4 |
| androidx.interpolator:interpolator:1.0.0 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.interpolator:interpolator:1.0.0 |
| androidx.lifecycle:lifecycle-common-jvm:2.11.1 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.lifecycle:lifecycle-common-jvm:2.11.1 |
| androidx.lifecycle:lifecycle-livedata-core-ktx:2.11.1 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.lifecycle:lifecycle-livedata-core-ktx:2.11.1 |
| androidx.lifecycle:lifecycle-livedata-core:2.11.1 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.lifecycle:lifecycle-livedata-core:2.11.1 |
| androidx.lifecycle:lifecycle-livedata:2.11.1 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.lifecycle:lifecycle-livedata:2.11.1 |
| androidx.lifecycle:lifecycle-process:2.11.1 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.lifecycle:lifecycle-process:2.11.1 |
| androidx.lifecycle:lifecycle-runtime-android:2.11.1 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.lifecycle:lifecycle-runtime-android:2.11.1 |
| androidx.lifecycle:lifecycle-runtime-ktx-android:2.11.1 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.lifecycle:lifecycle-runtime-ktx-android:2.11.1 |
| androidx.lifecycle:lifecycle-viewmodel-android:2.11.1 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.lifecycle:lifecycle-viewmodel-android:2.11.1 |
| androidx.lifecycle:lifecycle-viewmodel-ktx:2.11.1 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.lifecycle:lifecycle-viewmodel-ktx:2.11.1 |
| androidx.lifecycle:lifecycle-viewmodel-savedstate-android:2.11.1 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.lifecycle:lifecycle-viewmodel-savedstate-android:2.11.1 |
| androidx.lifecycle:lifecycle-viewmodel:2.11.1 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.lifecycle:lifecycle-viewmodel:2.11.1 |
| androidx.loader:loader:1.0.0 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.loader:loader:1.0.0 |
| androidx.navigationevent:navigationevent-android:1.0.0 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.navigationevent:navigationevent-android:1.0.0 |
| androidx.profileinstaller:profileinstaller:1.4.0 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.profileinstaller:profileinstaller:1.4.0 |
| androidx.recyclerview:recyclerview:1.3.2 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.recyclerview:recyclerview:1.3.2 |
| androidx.resourceinspection:resourceinspection-annotation:1.0.1 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.resourceinspection:resourceinspection-annotation:1.0.1 |
| androidx.savedstate:savedstate-android:1.4.0 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.savedstate:savedstate-android:1.4.0 |
| androidx.savedstate:savedstate-ktx:1.4.0 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.savedstate:savedstate-ktx:1.4.0 |
| androidx.startup:startup-runtime:1.2.0 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.startup:startup-runtime:1.2.0 |
| androidx.tracing:tracing:1.2.0 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.tracing:tracing:1.2.0 |
| androidx.vectordrawable:vectordrawable-animated:1.1.0 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.vectordrawable:vectordrawable-animated:1.1.0 |
| androidx.vectordrawable:vectordrawable:1.1.0 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.vectordrawable:vectordrawable:1.1.0 |
| androidx.versionedparcelable:versionedparcelable:1.1.1 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.versionedparcelable:versionedparcelable:1.1.1 |
| androidx.viewpager:viewpager:1.0.0 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | androidx.viewpager:viewpager:1.0.0 |
| com.google.guava:listenablefuture:1.0 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | com.google.guava:guava-parent:26.0-android |
| com.squareup.okhttp3:okhttp-android:5.5.1 | [The Apache Software License, Version 2.0](https://www.apache.org/licenses/LICENSE-2.0.txt) | com.squareup.okhttp3:okhttp-android:5.5.1 |
| com.squareup.okhttp3:okhttp-sse:5.5.1 | [The Apache Software License, Version 2.0](https://www.apache.org/licenses/LICENSE-2.0.txt) | com.squareup.okhttp3:okhttp-sse:5.5.1 |
| com.squareup.okio:okio-jvm:3.18.1 | [The Apache Software License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | com.squareup.okio:okio-jvm:3.18.1 |
| org.jetbrains.kotlin:kotlin-stdlib:2.5.0 | [Apache-2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | org.jetbrains.kotlin:kotlin-stdlib:2.5.0 |
| org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0 | [Apache-2.0](https://www.apache.org/licenses/LICENSE-2.0.txt) | org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0 |
| org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.11.0 | [Apache-2.0](https://www.apache.org/licenses/LICENSE-2.0.txt) | org.jetbrains.kotlinx:kotlinx-coroutines-core-jvm:1.11.0 |
| org.jetbrains.kotlinx:kotlinx-serialization-core-jvm:1.13.0 | [Apache-2.0](https://www.apache.org/licenses/LICENSE-2.0.txt) | org.jetbrains.kotlinx:kotlinx-serialization-core-jvm:1.13.0 |
| org.jetbrains.kotlinx:kotlinx-serialization-json-jvm:1.13.0 | [Apache-2.0](https://www.apache.org/licenses/LICENSE-2.0.txt) | org.jetbrains.kotlinx:kotlinx-serialization-json-jvm:1.13.0 |
| org.jetbrains:annotations:23.0.0 | [The Apache Software License, Version 2.0](https://www.apache.org/licenses/LICENSE-2.0.txt) | org.jetbrains:annotations:23.0.0 |
| org.jspecify:jspecify:1.0.0 | [The Apache License, Version 2.0](http://www.apache.org/licenses/LICENSE-2.0.txt) | org.jspecify:jspecify:1.0.0 |

## Host/Android unit-test only (not shipped intentionally in app runtime)

| Artifact | Declared license |
|---|---|
| com.squareup.okhttp3:mockwebserver3:5.5.1 | [The Apache Software License, Version 2.0](https://www.apache.org/licenses/LICENSE-2.0.txt) |
| com.squareup.okhttp3:mockwebserver:5.5.1 | [The Apache Software License, Version 2.0](https://www.apache.org/licenses/LICENSE-2.0.txt) |
| junit:junit:4.13.2 | [Eclipse Public License 1.0](http://www.eclipse.org/legal/epl-v10.html) |
| org.hamcrest:hamcrest-core:1.3 | [New BSD License](http://www.opensource.org/licenses/bsd-license.php) |
| org.jetbrains.kotlinx:kotlinx-coroutines-test-jvm:1.11.0 | [Apache-2.0](https://www.apache.org/licenses/LICENSE-2.0.txt) |

## 原始声明与审计范围

- [实际 Maven metadata/运行时 artifact SHA-256/嵌入许可证映射](third-party-licenses/runtime-license-inventory.json)。
- [Embedded original notices](third-party-licenses/embedded/) 收集上述已缓存 AAR/JAR 文件的 LICENSE/NOTICE/COPYING（包含 AAR 的 classes.jar 内嵌条目），按内容哈希去重，保存原始字节。
- Android SDK、Gradle/JDK 工具链由使用者根据各官方许可证安装，不作为 APK 或源码包中的二进制依赖分发。测试支持依赖不计入 APK 运行时列表。
- 未原作者提供的素材/复制代码的来源，不作独立权属认证；如后续引入第三方资源必须另记录出处与许可证。

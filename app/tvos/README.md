# tvOS 版

原生 Apple TV 客户端。这是一个**独立的 Gradle 构建**，仓库根构建不引用它，它也不修改其他目录的任何文件，因此合并上游更新时不会因为 tvOS 产生冲突。

- 源码：直接引用仓库内各模块的源集目录（`compileUpstreamModules`），不复制。
- 依赖版本：读取仓库根的 `gradle/libs.versions.toml`。
- mediamp：没有发布 tvOS 目标，`:mediamp` 下载相同版本的 iOS 源码包并为 tvOS 编译。

| 模块 | 内容 |
|---|---|
| `:mediamp` | 播放器内核（AVFoundation） |
| `:base` | 基础工具：平台、日志、IO、XML |
| `:core` | 网络客户端、数据源、弹幕、BT 接口 |

尚未包含：`app/shared/app-data`（数据库、登录、选源等业务逻辑）、`torrent/pikpak`、SwiftUI 界面，以及供 Xcode 使用的 framework。

## 编译检查

在仓库根目录运行。Linux、Windows 和 macOS 都可以编译；链接和运行需要 macOS 与 Xcode。

```shell
./gradlew -p app/tvos :core:compileKotlinTvosArm64 :core:compileKotlinTvosSimulatorArm64
```

## 合并上游更新

合并后运行上面的编译检查。可能需要处理的情况：

- 上游移动或删除了模块：构建会提示 `上游模块不存在或已移动`，更新 `base` 或 `core` 的模块列表。
- 上游模块增加了依赖：在对应的 `build.gradle.kts` 中补上。
- 上游升级 mediamp 后提示 KVO observer 结构有变化：检查 `buildSrc` 中的 `ExtractMediampSources`。
- `build-logic` 修改了编译选项或 opt-in：同步到 `buildSrc` 中的 `ani.tvos-upstream`。

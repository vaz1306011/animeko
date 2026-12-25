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
| `:framework` | 供 Xcode 使用的 `AnimekoKit.framework`，目前只包含播放器 |
| `app/` | SwiftUI App 与 Xcode 工程 |

尚未包含：`app/shared/app-data`（数据库、登录、选源等业务逻辑）、`torrent/pikpak`，以及播放测试视频以外的界面。

## 编译检查

在仓库根目录运行。Linux、Windows 和 macOS 都可以编译；链接和运行需要 macOS 与 Xcode。

```shell
./gradlew -p app/tvos :core:compileKotlinTvosArm64 :core:compileKotlinTvosSimulatorArm64
```

## 运行 App

需要 Xcode 及其 tvOS 模拟器（`xcodebuild -downloadPlatform tvOS`）和 JDK 21（`brew install openjdk@21`）。

用 Xcode 打开 `app/AnimekoTV.xcodeproj`，选择 Apple TV 模拟器后运行。构建时会通过 `app/build-framework.sh` 自动编译 Kotlin framework。

App 启动后播放 Apple 的公开 HLS 测试流，并在左上角显示 mediamp 回调的状态、进度和事件。添加启动参数 `-videoURL <url>` 可以播放其他视频。状态变化也会写入系统日志：

```shell
xcrun simctl spawn booted log stream --predicate 'subsystem == "org.openani.animeko.tvos"'
```

遥控器的播放和暂停由系统播放界面直接作用于 `AVPlayer`，mediamp 通过 KVO 得知变化。升级 mediamp 或 Kotlin 后，用遥控器暂停并确认状态变为 `PAUSED`，即可检查 KVO observer 是否正常。

## 合并上游更新

合并后运行上面的编译检查。可能需要处理的情况：

- 上游移动或删除了模块：构建会提示 `上游模块不存在或已移动`，更新 `base` 或 `core` 的模块列表。
- 上游模块增加了依赖：在对应的 `build.gradle.kts` 中补上。
- 上游升级 mediamp 后提示 KVO observer 结构有变化：检查 `buildSrc` 中的 `ExtractMediampSources`。
- `build-logic` 修改了编译选项或 opt-in：同步到 `buildSrc` 中的 `ani.tvos-upstream`。

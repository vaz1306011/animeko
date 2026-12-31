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
| `:third-party` | 没有发布 tvOS 目标的第三方库，从 iOS 源码包重新编译 |
| `:compose-stubs` | 业务逻辑引用到的 Compose UI 类型（颜色、尺寸、图标等）的同名替身 |
| `:app-data` | 数据库、设置、登录、选源、弹幕加载等业务逻辑，以及从网页源码中提取视频的 `PageSourceMediaResolver` |
| `:application` | Koin 装配、服务器选择和启动任务 |
| `:framework` | 供 Xcode 使用的 `AnimekoKit.framework`：App 启动入口，以及供 SwiftUI 使用的条目、剧集播放、登录和弹幕接口 |
| `app/` | SwiftUI App、Top Shelf 扩展与 Xcode 工程 |

分页的名称和顺序与 Android TV 版相同：搜索、探索、时间表、追番，另有「我的」，用于查看播放记录、管理账号和打开设置。设置由整台电视共用，分为播放、数据源和弹幕三部分，另外可以选择 NSFW 内容的显示方式。

在搜索、探索、时间表、追番和条目详情中，按遥控器的播放键刷新当前页面。刷新时保留之前的内容，并在右上角显示提示。搜索页的系统键盘用播放键切换键盘，因此只在焦点位于搜索结果时刷新。

追番的每个分类保留各自的浏览位置，分类固定在列表上方。在列表中按返回键回到分类，列表不滚动；向下移动时回到该分类上次的条目。在分类上按下确认键时，列表回到顶部。

条目详情在选集下方显示前传、续集等关联条目，数据来自 `BangumiRelatedPeopleService`。

图片由 `RemoteImage` 显示，它在内存中保留解码后的图片，因此切换分类、返回页面或滚动回来时立即显示；条目列表会预先加载之后约 5 行的封面；超出内存上限的图片会保留缩小的版本，滚动回来时先显示它，再从磁盘读取清晰的图片；下载的文件缓存在磁盘中，上限为 1 GB。

## tvOS 的限制

- 没有 WebKit：无法运行网页脚本，也无法处理需要浏览器的验证码。直链和 API 数据源不受影响；网页数据源由 `PageSourceMediaResolver` 从网页源码中查找视频地址，地址由脚本生成或使用网站自定义加密时无法播放，会自动换到其他数据源。2k动漫、MiFun、森之屋动漫和嘀哩嘀哩由脚本请求地址，`SitePlayer` 为它们实现了相同的请求；网站改版后需要更新规则。
- App 只能写入 Caches 目录：数据库、设置和登录状态都保存在其中，系统空间不足时可能会清除。
- App Transport Security 会拦截明文 HTTP：`upgradeToHttps` 把公网的 `http://` 地址换成 `https://`，只支持 HTTP 的网站无法使用。本机、局域网和指定了其他端口的地址不替换。
- 没有缓存和 BT：与 Android TV 版相同，使用 `enableMediaCache = false` 的装配。
- 没有 FFmpeg。

## 自动选源

由 `FastestMediaAutoSelectUseCase` 按顺序选择：

1. 为番剧手动选择过的数据源。一直有效，在播放时的「数据源」面板中选择第一行的「自动」后恢复自动选源，不影响正在播放的视频。自动选源时，「自动」一行显示正在使用的数据源；选中下方的资源表示手动选择。
2. 同一轮播放中上一次播放的数据源，例如自动连播和切换剧集时。退出播放界面后，下次播放是新的一轮。
3. 最先可以播放的资源。各个数据源一有精确匹配的资源就同时开始解析，并检查服务器能否提供视频。有一个可以播放后，再等待优先级更高的数据源最多 1 秒，使用其中优先级最高的。

没有结果、超过 15 秒或关闭了「快速选源」时，第 3 步使用上游的规则。

换集或换源后 1 秒内就能播放时，只显示黑色背景，不显示加载进度。

手动选择过数据源时，加载画面从查询开始就显示「正在连接 <数据源>（手动选择）」；它没有可以播放的资源时，显示实际使用的数据源。

当前剧集已经缓冲了 30 秒时，`TvNextEpisodePreloader` 按相同的规则为下一集选源，并把开头约 1 分钟的视频下载到内存，切换到下一集时直接使用，不再请求其他数据源。网络较慢、缓冲不足时不预载，优先保证当前剧集流畅。预载时优先的数据源无法播放时才尝试其他数据源；都失败时 5 秒后重试，之后逐渐延长到 1 分钟。

更换数据源后重新准备。视频地址可能有时效，因此播放期间每 15 分钟更新一次，超过 20 分钟的结果不会使用。

## 多账号的数据

每个账号（包括游客）的登录状态、数据库、观看记录和选源偏好分别保存在 `accounts/<ID>/`，播放器设定、数据源等由整台电视共用。启动时直接使用 `current-account` 中的账号，没有时为游客。目录结构和分类见 `TvAccountStorage`。

「我的」中的「切换账号」可以添加、切换和移除账号，见 `TvQrLogin` 和 `TvAccountSwitcher`。每个用户使用自己的目录：游客首次登录时使用当前目录并保留观看记录，其他用户登录时添加新目录。

切换账号时会停止当前账号的所有服务，再用新账号重新启动 Koin。上游的 `object` 不会随之重建，如果它持有账号的数据，需要在 `accountModule` 中换成普通实例。

上游增加保存用户数据的 DataStore 时，需要在 `accountModule` 中增加绑定，否则它会由所有账号共用。

## 弹弹play 配置

`local.properties` 中的 `ani.dandanplay.app.id` 和 `ani.dandanplay.app.secret` 会写入 tvOS 版。未配置时，弹弹play 弹幕由 Animeko 服务器提供；服务器匹配不到剧集时没有弹弹play 弹幕。

上游用功能开关 `danmaku_server_pool` 控制是否从服务器获取，默认关闭；tvOS 版默认启用，服务器把它的 `enabled` 设为 `false` 时关闭。

## 编译检查

在仓库根目录运行。Linux、Windows 和 macOS 都可以编译；链接和运行需要 macOS 与 Xcode。

```shell
./gradlew -p app/tvos :application:compileKotlinTvosArm64 :application:compileKotlinTvosSimulatorArm64
```

单元测试在 tvOS 模拟器中运行，需要 macOS：

```shell
./gradlew -p app/tvos :app-data:tvosSimulatorArm64Test :framework:tvosSimulatorArm64Test
```

## 运行 App

需要 Xcode 及其 tvOS 模拟器（`xcodebuild -downloadPlatform tvOS`）和 JDK 21（`brew install openjdk@21`）。

用 Xcode 打开 `app/AnimekoTV.xcodeproj`，选择 Apple TV 模拟器后运行。构建时会通过 `app/build-framework.sh` 自动编译 Kotlin framework。

调试用的启动参数，ID 与 Bangumi 相同：

- `-subjectID <id>`：启动后打开条目详情。
- `-subjectID <id> -episodeID <id>`：启动后直接播放指定剧集。

安装到 Apple TV 时，用构建设置 `APP_BUNDLE_ID` 指定自己的 Bundle ID，Top Shelf 扩展和 App Group 的 ID 由它生成：

```shell
xcodebuild -project app/AnimekoTV.xcodeproj -scheme AnimekoTV -destination "id=<设备 UDID>" -allowProvisioningUpdates DEVELOPMENT_TEAM=<团队 ID> APP_BUNDLE_ID=<Bundle ID> build
```

选源和播放状态的变化会写入系统日志：

```shell
xcrun simctl spawn booted log stream --predicate 'subsystem == "org.openani.animeko.tvos"'
```

遥控器的播放和暂停由系统播放界面直接作用于 `AVPlayer`，mediamp 通过 KVO 得知变化。升级 mediamp 或 Kotlin 后，用遥控器暂停并确认状态变为 `PAUSED`，即可检查 KVO observer 是否正常。

播放结束后，mediamp 忽略 `AVPlayer` 的变化。从结尾拖动回去继续播放时，由 `TvPlayer` 让 mediamp 恢复播放，否则弹幕会静止，播放进度也不更新。

## 数据源设置

`TvSourceSettings` 读写上游的数据源、订阅和自动选源设置：字幕语言和清晰度的优先顺序、快速选源、等待优先数据源的时间、是否使用没有字幕的资源，以及是否启用上次为番剧选择、但已停用的数据源。只显示在线数据源，因为 tvOS 版没有 BT。

可以停用、更新和删除订阅，但不能添加，因为用遥控器输入链接很不方便。数据源的顺序由订阅决定，每次更新时都会恢复，因此不提供排序。

## 播放与进度同步

选源、自动换源、连播、续播和标记看过使用上游的 `EpisodeFetchSelectPlayState` 及其扩展，由 `TvEpisodePlayback` 装配。`TvPlaybackSettings` 读写上游的播放设置，包括自动连播、自动标记看过、跳过片头和片尾及其长度、出错时自动换源、倍速及其范围和过滤贴片广告。过滤广告与其他平台相同，默认只过滤订阅标记为含有广告的数据源，修改后从下一次加载视频时开始生效。

播放时在控制栏的「倍速」菜单中选择倍速。菜单通过 mediamp 设置倍速，因此暂停、缓冲和切换剧集后仍然有效；系统自带的倍速菜单不经过 mediamp，已隐藏。

向下轻扫出现的「简介」面板中有「从头开始」和「下一集」按钮。无法播放时，加载画面上也有「下一集」按钮。下一集的判断与自动连播相同，没有下一集或下一集还没有播出时不显示按钮。

条目封面、剧集标题和简介会提供给系统，显示在「简介」面板和 iPhone 的遥控器中。

登录并收藏条目后，可以在选集列表长按一集，手动标记看过或取消看过。

观看进度总是保存在本机。登录后由上游的 `PlaybackHistorySyncer` 与其他设备同步：保存进度时、App 回到前台时和打开条目详情时触发。

「我的」页面右侧显示播放记录，每集一条，按今天、昨天和更早分组，选择后从上次的位置继续播放，长按可以打开详情或删除记录。`TvPlaybackHistoryObserver` 提供数据。记录中没有剧照，因此只为屏幕上的条目加载详情；加载前不知道是否为 NSFW，因此只显示文字。

## 一起看

从「我的」或播放时控制栏的「一起看」加入房间，与其他平台使用相同的房间，需要登录。`TvWatchTogether` 把上游的 `WatchTogetherManager` 提供给界面，播放由 `WatchTogetherPlayerExtension` 同步。加入后，视频加载完成时先暂停，等待房主开始播放。

跟随房主时，会自动打开房主正在观看的剧集，倍速与房主相同，并且不自动连播，不显示跳过片头和片尾的按钮。房间由整台电视共用：重新启动 App 或切换账号后，会用当前的账号重新加入上次的房间。

## 画质增强

在播放设置中选择默认档位，播放时可以在控制栏的「画质增强」菜单中临时切换。档位和着色器与 iOS 版相同：Xcode 工程直接引用 `app/ios` 的 `VideoEnhancementRenderer.swift` 和 `utils/video-enhancement-shader-provider` 中的 Anime4K 着色器。

`VideoEnhancementView` 把增强后的画面叠在系统播放界面的视频之上、弹幕之下，视频仍由系统播放界面播放。HDR 视频、选择了内嵌字幕和渲染失败时不增强。需要 A11 或更新的芯片，因此 Apple TV HD 和第一代 Apple TV 4K 不显示这些选项。

## 进度条预览

数据源的服务器通常限制每个连接的速度，因此 MP4 和 HLS 都通过本机服务提供给播放器，并由 `ParallelRangeCache` 用多个连接（`VideoConnections`）下载，以加快首次加载和跳转。播放器正在读取的部分优先使用单独的连接。服务器不支持 Range，或拒绝同时使用多个连接时，只使用一个连接。

- MP4：`CachedVideoPlaybackPreparer` 使用 `Mp4RangeCache`，先下载播放所需的索引，再下载播放位置之后的内容，并在内存中保留最多 96 MB。预载下一集的优先级较低。
- HLS：上游的 `PlatformHlsPlaybackPreparer` 转发和提前下载分片，`withParallelDownloads` 把其中每个分片的下载换成多个连接，由 `build.gradle.kts` 中的 `patchUpstreamFile` 加入上游的代码。不经过本机服务的播放列表，例如直播，由播放器直接下载。

系统会在 App 挂起一段时间后回收本机服务的监听 socket，因此回到前台时，`ForegroundRestoringHlsProxyServer` 会检查能否连接，不能时在原来的端口上重新监听，使播放器从暂停的位置继续播放。

HEVC 视频的标记为 `hev1` 时，AVFoundation 只播放声音而没有画面，因此本机服务会把 MP4 索引中的 `hev1` 换成 `hvc1`，杜比视界的 `dvhe` 换成 `dvh1`。HLS 没有这个限制。索引中没有解码参数的视频无法这样播放，视为播放失败。

AVFoundation 不支持视频的编码时不会报错，只播放声音。`EpisodePlayerModel` 在开始播放时检查编码，AV1、VP9 和 10 位 H.264 等无法解码的视频会立即停止，并由 `SwitchMediaOnNoPictureExtension` 自动换源。播放器没有找到视频时，例如 TS 分片中的 HEVC，在 1 秒后换源。检查不出来的，播放 8 秒后仍没有画面时换源。

续播 HLS 时，`IFrameHlsPlaybackPreparer` 在主播放列表中用 `#EXT-X-START` 写入续播位置，使播放器直接从该处加载，而不是先下载片头再跳转。

拖动进度条时，由系统播放界面在上方显示目标位置的画面。系统只为 MP4 和带有 I-frame 播放列表的 HLS 显示预览，因此 `IFrameHlsPlaybackPreparer` 会为点播 HLS 生成 I-frame 播放列表，并通过本机服务提供给播放器。它把每个分片的第一个关键帧作为预览，精度为分片的长度，通常是几秒。直播没有预览。

系统读取一个预览画面超过 2 秒时，会在这次播放中关闭预览，并且不通知 App。打开视频时读取的是视频中间的一个画面，因此 `CachedVideoPlaybackPreparer` 会在播放器打开视频前先下载它，最多等待 1.5 秒。播放 MP4 时，`SlowReadMonitor` 会在播放器等待过久时通知界面，`EpisodePlayerModel` 等到继续播放并收起控制栏后，把系统播放界面重新连接到播放器，使预览再次显示，期间画面会停顿片刻，声音和弹幕继续。播放 HLS 时没有这个处理。

## 从后台返回

系统在 App 进入后台后释放视频的画面，返回后需要重新准备。`PictureHolder` 在进入后台时保留当前的画面，返回后显示到视频准备好为止，期间不显示加载界面。

## 跳过片头和片尾

播放到片头或片尾时，画面上会显示跳过按钮并自动获得焦点，按下后跳到结尾；5 秒内没有按下，或按返回键，则隐藏按钮。之后在片头或片尾内显示控制栏时，控制栏的图标上方也有跳过按钮，向上移动焦点即可选中，随控制栏一起隐藏。可以在设置页关闭，与其他平台的「自动跳过 OP 和 ED」是同一个设置。

播放 HLS 时，会在片头或片尾开始前 30 秒内，等到之前的内容都缓冲好后，提前下载跳过后的 30 秒，由上游的 `MediaPrefetchController` 完成。播放 MP4 时，`Mp4RangeCache` 总是提前下载之后的内容，因此不需要处理。

位置来自 Animeko 服务器的规则，由 `TvOpEdSkipper` 判断；没有规则的剧集不显示按钮。规则来自用户跳过的位置，起点不到 1 秒的通常是刚开始播放时的误操作，会被忽略。

## Top Shelf

App 位于主屏幕第一行并被选中时，屏幕上方显示当前账号可以继续看的 10 个条目和要看的剧集，包括播放过的和收藏为在看的，最近播放或更新收藏的在前。已经看完、正在等待更新，以及标记为看过或抛弃的条目不显示。选择后打开详情，按遥控器的播放键直接播放。

内容由独立进程中的扩展 `TopShelf` 提供。它不启动 Kotlin 部分，只读取 App 通过 App Group 写入的列表：`TvTopShelfObserver` 观察播放记录和收藏，`TopShelfPublisher` 写入并通知系统刷新。系统的界面不能模糊图片，因此只在用户选择直接显示时才包含 NSFW 条目。扩展通过 `animeko-tv://subject/<条目 ID>?episode=<剧集 ID>` 打开 App。

App 在后台时，系统会不定期唤醒它，由 `TvTopShelfObserver.refresh` 从服务器取得其他设备的观看进度和收藏，因此在手机上看过后不打开 App 也会更新。每次进入后台时请求在 15 分钟后唤醒，实际时间由系统决定，可能是几小时后；用户关闭后台刷新或强制退出 App 后不会唤醒。模拟器不支持 `BGTaskScheduler`，只能在 Apple TV 上测试：用 Xcode 运行，让 App 进入后台后暂停，在 LLDB 中执行以下命令，继续运行后会立即触发：

```
e -l objc -- (void)[[BGTaskScheduler sharedScheduler] _simulateLaunchForTaskWithIdentifier:@"org.openani.animeko.tvos.refresh-top-shelf"]
```

模拟器首次安装扩展后可能不显示内容，重启模拟器即可。

## 弹幕

加载、匹配、过滤和时间轴使用上游的 `EpisodeDanmakuLoader`。上游的绘制（`danmaku/ui`）依赖 Compose，因此由 `DanmakuHostView` 用 Core Animation 绘制，放置规则与上游相同。文字的测量和弹幕图片的绘制都在后台线程进行并缓存：跳转后需要重新填充弹幕，没有用过的文字还需要系统载入字体，都可能卡住界面。弹幕设置以 960dp 宽的屏幕为基准换算。

`TvDanmakuSettings` 读写上游的弹幕设置和屏蔽规则，各项的范围和每级的大小与 Android TV 版相同。「我的」中的设置包含所有项目；播放时向下轻扫出现的「弹幕」面板只有常用的：开关、匹配弹幕、字号、不透明度、显示区域和速度。调整时，`DanmakuHostView` 会把屏幕上的弹幕留在原来的位置，只移除放不下的。

自动匹配的弹幕不对时，可以在播放时的「弹幕」面板中选择「匹配弹幕」，搜索番剧并选择剧集，由 `TvDanmakuLoader.match` 替换弹弹play 弹幕。弹弹play 的搜索接口需要密钥，因此这里搜索的是 Animeko 的条目，弹幕由 Animeko 服务器按 Bangumi 剧集 ID 提供。匹配结果只对本次播放有效。

「弹幕质量」按服务器的评分筛选弹幕，与其他平台是同一个设置，默认隐藏低分弹幕。

「屏蔽繁体弹幕」默认关闭，由 `TraditionalDanmakuFilter` 作为额外的屏蔽规则实现，不受「使用屏蔽规则」影响。只屏蔽含有繁体专用字的弹幕；简体也会使用的字不算繁体，含有假名或日本新字体的弹幕视为日文，不屏蔽。

简繁转换需要的 sokkuri 词典没有打包进 App，因此目前总是显示原文。

## 图标

`Assets.xcassets` 中的图标由 `app/android/src/tv/res/drawable/tv_banner.xml` 的图案生成，分为背景、圆形和文字三层，以支持 tvOS 的视差效果。

## 合并上游更新

合并后运行上面的编译检查。可能需要处理的情况：

- 上游移动或删除了模块：构建会提示 `上游模块不存在或已移动`，更新对应 `build.gradle.kts` 中的模块列表。
- 上游修改了 tvOS 版替换的代码：构建会提示 `需要检查替换规则`，更新对应 `build.gradle.kts` 中的 `patchUpstreamFile`。只替换一个文件中的少量代码时使用它，不要排除整个文件再复制其余内容，这样上游在同一文件中的其他修改会直接生效。
- 上游使用了新的 Compose UI 类型：在 `:compose-stubs` 中补上，或排除只用于界面的文件。
- 上游模块增加了依赖：在对应的 `build.gradle.kts` 中补上。
- 上游升级 mediamp 后提示 KVO observer 结构有变化：检查 `buildSrc` 中的 `ExtractMediampSources`。
- `build-logic` 修改了编译选项或 opt-in：同步到 `buildSrc` 中的 `ani.tvos-upstream`。

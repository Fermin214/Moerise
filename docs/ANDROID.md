# Android 开发

Android 工程位于 `mobile/`，应用模块为 `androidApp`，纯 Kotlin 逻辑位于 `core/model`、`core/sync` 和 `core/markdown`。Android 包名为 `io.github.fermin214.moerise`，最低系统版本为 Android 10（API 29），目标和编译 SDK 为 36。应用、benchmark 和发行检查共用 `mobile/gradle.properties` 的 `moerise.minSdk`。

## 文件与产物

| 路径 | 职责与版本管理 |
| --- | --- |
| `mobile/androidApp/src/main/`、`src/debug/` | 应用入口、平台集成、资源及开发网络配置，提交源码 |
| `mobile/androidApp/src/main/`、`mobile/core/` | Android 应用及纯 Kotlin 模型、同步和 Markdown 逻辑，提交源码 |
| `mobile/androidApp/src/test/`、`mobile/core/*/src/test/`、`mobile/androidApp/src/androidTest/` | 协议、恢复与设备回归流程，提交测试和虚构契约数据 |
| `mobile/benchmark/`、`mobile/androidApp/src/benchmark/` | 性能 runner 与隔离性能场景，提交源码，发行包不包含性能 Activity |
| `mobile/androidApp/schemas/` | Room 数据库版本契约，提交并保留已发行版本 |
| `mobile/gradle/`、`gradlew*`、`*.gradle.kts` | 可复现构建、依赖版本与摘要校验，提交；Wrapper JAR 是构建入口 |
| `mobile/androidApp/src/main/baselineProfiles/` | 经设备采集、整理后用于发行的文本优化规则，提交；原始采集包放在 `.local/android/` |
| `scripts/android/` | 可重复使用的构建、设备、隔离服务与发行工具，提交；入口见[脚本说明](../scripts/README.md) |
| `docs/android/THIRD_PARTY_NOTICES.md`、`docs/android/licenses/*.txt` | 发行依赖清单和基础许可正文，随依赖更新 |
| `mobile/**/build/`、`.gradle/`、`.kotlin/`、`.cxx/` | 构建、代码生成、报告、缓存与提取的依赖许可，忽略 |
| `.local/android/` | APK、ADB 日志、截图、录屏、Perfetto trace、Profile 原始采集、隔离服务数据与发行归档，忽略 |
| `mobile/local.properties`、`.idea/`、签名档案与密钥 | 机器配置或私密资料，忽略；发行密钥放在仓库外 |

新增文件先归入对应模块；可复用的测试与脚本属于源码。一次性排障脚本、执行记录和设备导出物放在 `.local/android/`。不把整个测试、schema、Profile 源规则或 Gradle 校验目录加入忽略规则。第三方归档中的许可由 `licenses.py` 写入构建报告目录，并随发行许可 ZIP 分发。

## Linux 工具链

需要 Linux x86_64、JDK 17、Android SDK 命令行工具、Python 3.11 以上、curl 和 util-linux。设置 `JAVA_HOME` 和 `ANDROID_HOME`，用 SDK Manager 安装平台、构建工具和 ADB：

```bash
"$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" 'platforms;android-36' 'build-tools;36.0.0' platform-tools
scripts/android/check.sh
```

未设置 `JAVA_HOME` 和 `ANDROID_HOME` 时，脚本从 `~/.local/share/moerise-android/` 查找工具链；可通过 `MOERISE_ANDROID_TOOLS` 指定工具目录。

Gradle Wrapper 固定为 8.13，并校验发行包 SHA-256。依赖版本见 [版本目录](../mobile/gradle/libs.versions.toml)：Kotlin 2.2.20、Jetpack Compose 1.9.3、AGP 8.11.1、KSP 2.2.20-2.0.4、Room 2.8.3 和 SQLite 2.6.1。

## 检查与 APK

`scripts/android/check.sh` 运行纯 Kotlin 模块测试、Android 单元测试、lint 和 debug APK 构建，并检查非零执行数量。Android 单元测试使用 Robolectric 与系统 SQLite 文件数据库，覆盖关闭重开后草稿、冻结请求、游标和账号隔离。

Room 使用 [schema 3](../mobile/androidApp/schemas/io.github.fermin214.moerise.data.LocalDatabase/3.json)。从 schema 2 升级时为笔记增加 `revision`，保留账号、确认笔记、草稿、冻结请求和功能恢复记录。结构变化时递增 Room 版本并新增迁移，保留已发行的 schema 文件。

共享检查覆盖数据库关闭重开、创建与编辑的丢失响应恢复、保存确认事务期间续写，以及原键重放返回外部修改时的冲突合并。队列保存每次点击时的内容快照；后续输入只在本机保存，继续提交的修订在创建确认后绑定远端笔记。

构建默认限制一个 Gradle worker、单 CPU、1.5 GiB JVM 堆与 768 MiB 元空间；不并发执行多个构建。`MOERISE_ANDROID_CPU` 可指定允许使用的 CPU 编号。构建日志和设备产物放在 `.local/android/`。

APK 位于 `mobile/androidApp/build/outputs/apk/debug/androidApp-debug.apk`。开发包名为 `io.github.fermin214.moerise.dev`，桌面名称为 Moerise Dev，可与发行包并存。连接启用 USB 调试的设备后安装：

```bash
source scripts/android/environment.sh
adb devices
adb install -r mobile/androidApp/build/outputs/apk/debug/androidApp-debug.apk
```

发行配置只允许 HTTPS；debug 配置允许 localhost、127.0.0.1 和 IPv6 回环的 HTTP。凭据、数据库和受保护内容排除云备份及设备迁移，持久数据库使用 `noBackupFilesDir`。

## 共享与平台边界

`androidApp` 使用标准 Android 插件、Compose、Coroutines 和 Room，数据库使用系统 SQLite。`core/model`、`core/sync`、`core/markdown` 为纯 Kotlin 模块，不依赖 `android.*`。数据库沿用 `noBackupFilesDir/data/moerise.sqlite3`，Keystore 沿用 `moerise-session-v1`。

主页的颜色、字号、编辑器、笔记卡片和导航侧栏与手机 Web 共用视觉规范。笔记列表在平板上居中显示，阅读区最大宽度为 800 dp。侧栏的日历、导航与标签共用纵向滚动区域。底部固定一行，左侧显示用户图标和用户名，右侧显示齿轮，点击整行打开设置。

笔记卡片时间使用服务时区，当日显示时分，同年省年份，往年补年份。三点菜单与日期同行，图标居中于 44 dp 触控区，按压只加深图标并显示同心淡底。菜单提供编辑、复制原始正文及适用的归档、删除和探索操作。归档与恢复直接将笔记移出所在列表。应用不提供独立详情页。

主页贴底写作栏显示「此刻……」和青绿 `+` 印章。归档、回顾和漫步从顶栏 `+` 新建笔记，已有笔记从三点菜单进入编辑。新建与编辑共用底部写作浮层，取消、点遮罩和系统返回先落盘并清除活动记录，再关闭浮层。归档撤销提示在写作栏上方显示三秒，不占用写作入口。

`active-note-editor` 按账号记录 `kind`（`new` 或 `edit`）、`draft_id` 和编辑笔记时可用的 `key`。冷启动时，若所选账号无需重新登录且对应草稿仍存在，应用会恢复写作浮层，离线时也可恢复。旧记录通过草稿槽位推断类型。主动关闭或保存入队后清除匹配记录，草稿未保存时只留在本机。

在距屏幕左缘至少 32 dp、且未被交互控件占用的位置横向右拖可拉出侧栏，向左拖可收起。写作浮层中的长正文内部滚动并跟随光标，动作区提供附件、`#` 标签、保存和取消。退到后台会清除焦点并收起键盘。

已同步笔记只识别服务端标签：纯标签行不显示，句中标签原位着色，底部只保留未在句中显示的标签。主页与归档的标签在原页面筛选，回顾、漫步和观星的标签跳转主页筛选。待发笔记从正文识别标签，只展示、不筛选。段落和同一引用块内的单回车保留换行；代码、链接、转义和 Markdown 标题不识别为标签。编辑时实时高亮有效标签，输入前缀可从已缓存或已同步的本机标签中快选，不发网络请求。

## Core 连接与真实服务联调

连接页接受与 `web.public_origin` 相同的 Web 入口，API 位于 `/api/app/v1`。登录密码仅用于登录请求；会话 Cookie 使用 Android Keystore 的 AES-GCM 密钥加密后存入免备份目录，CSRF 只保存在内存。Cookie 限定同一 scheme、host 和端口，不跟随重定向，不启用底层写入自动重试。
会话恢复、连接检查与普通 API 共用 65 秒请求时限，建立连接的时限为 10 秒。
GET 与只读 POST `/search` 遇到复用连接的 EOF 时，
清除该客户端的空闲连接后重连一次，两次请求共用 65 秒时限。各客户端使用独立连接池；
空闲连接在 IO 线程清理；写入发送前先清理空闲连接，传输失败交给调用方处理；已持久化的请求沿用原键和正文恢复。连接诊断日志包含操作类型、资源类别及异常类型链。

登录页使用通铺宣纸、居中青印和衬线题签，语言入口位于右上角。首次登录需要输入服务器地址。已有账号重新登录时沿用保存的地址，点击更换服务器后显示地址输入框。表单未填完整时不可提交，提交期间锁定输入和切换。提交时清除输入焦点、收起键盘并遮蔽密码；失败保留输入，成功后清除密码。

服务来源、实例 ID 和作者资源名共同组成账号隔离键。恢复会话时重新读取身份，身份变化要求登录；非 GET/HEAD 操作携带 Origin 和 CSRF，CSRF 校验失败时仅刷新一次。退出先清除本机身份，再尝试撤销服务端会话；旧响应不能覆盖新登录的 Cookie。

真实服务检查需要 Go 1.27 和 Node.js 24。观星夹具运行私有布局服务。执行：

```bash
scripts/android/live-check.sh
```

脚本启动独立 Core，使用本地账号验证登录、重开会话、同键创建、读回、删除与注销。观星夹具使用本机隔离 Embedding 模型。Linux JVM 检查使用与 Android 相同的 OkHttp 引擎。


一次性设备联调使用以下命令启动隔离服务：

```bash
MOERISE_ANDROID_FIXTURE_DISPOSE_ON_EXIT=1 scripts/android/start-fixture.sh
```

脚本输出 Web 来源、私有连接档案路径和 `adb reverse` 命令。连接档案包含虚构账号和临时凭据。按 Ctrl+C 停止服务并清理容器、数据卷和本机连接档案。观星六类顶层状态及更新中的固定响应样本位于 `mobile/androidApp/src/test/resources/contracts/map/`。

复用已有观星语料时，设置
`MOERISE_ANDROID_CORPUS` 为笔记 JSON 数组路径、`MOERISE_ANDROID_VECTORS` 为按相同行序排列的
Float32 小端向量文件、`MOERISE_ANDROID_DIMENSIONS` 为向量维度（默认 1024）。
脚本通过客户端接口写入正文，向量服务直接返回已有数据，Core 生成真实索引与 UMAP
快照；运行环境需要 `moerise-android-layout:fixture` 镜像。连接档案记录语料数量、维度和
两份输入的 SHA-256。`MOERISE_ANDROID_LAYOUT_IMAGE` 可指定布局镜像，
`MOERISE_ANDROID_FIXTURE_PORT` 指定 Web 端口，`MOERISE_ANDROID_WEB_DIST` 指定 Web 构建目录。

`scripts/android/stars-check.sh` 构建独立布局镜像，启动限制为半个 CPU、1 GiB 内存的
布局 worker、私有模型卷和 32 篇固定笔记。共享 OkHttp 客户端读取真实 UMAP 快照，
检查新增与向量变化的 transform、删除、主动重建和模型文件丢失后的重新拟合。
检查比较旧坐标、星体属性、frame 与正文摘要，并从 worker 模型文件确认 UMAP 类型
和首次拟合数量；布局镜像摘要与结果保存在隔离服务日志目录。结束时清理专用容器、
卷及凭据。该入口与 Gradle 构建串行执行。

## 记录与同步

手机窗口固定竖屏。Activity 重建、切入后台和进程重开时，编辑内容仍通过本机数据库恢复。文件选择结果先到达时，会等原账号的目标草稿恢复后导入。切换账号、需要重新登录或目标草稿恢复失败时，结束这次选择。

已配置账号启动时从 `session-profile` 读取非敏感连接资料，并行打开 Room、检查本机清理标记和预读本机前 20 条笔记。加密存储中的连接资料首次读取时迁入偏好，Cookie 和凭据保留在加密存储中。清理检查通过后先绘制列表和写作栏，草稿恢复就绪后开放写作入口，并恢复活动的写作浮层。旧快照的其余条目可离线续页。本机索引未初始化时，缺少快照或旧快照为空都不作为空库确认。检测到未完成的退出清理时，丢弃预读并完成退出后显示登录页。会话失效后重新登录同一账号也会重跑首屏恢复。启动窗最多等待本机首屏 300 毫秒，超时后先显示与应用主题一致的纸面。

本机有可绘制的列表或已确认的空库时，前台会话探测在实际页面绘制后开始，适用于恢复到设置、归档、阅读等页面。与前台启动重叠的系统同步任务共用首绘等待；缺少可用缓存的会话恢复和没有前台页面的系统同步可直接探测会话。只读取加密档案的客户端需要联网重新登录。升级时，重新出现的加密档案优先迁移；对应 Cookie 已清除的连接档案不能用于恢复本机数据。

阅读使用浅色宣纸 `#F7F6F2` 或深色墨砚 `#161614`。主页和归档条目之间由缩进细线分隔；合计超过 17 个正文行高的正文、附件和末尾标签折叠到 11 个行高，底部渐隐，时间与操作留在折叠区外。落款按服务时区显示当日 `HH:mm`、同年 `M月D日` 或 `Nov 24`、跨年 `yyyy年M月D日` 或 `yyyy-MM-dd`；跨零点、前台恢复或服务时区改变时原地更新。

写作浮层使用全屏 18% 暖墨遮罩，宣纸笺顶部圆角、底部直角。面板避开状态栏、刘海与键盘；导航栏内边距由面板内容承担，动作栏不落入导航区域。点击遮罩关闭并保留本机草稿。

新建和编辑共用底部写作浮层，退出后保留来源页面、筛选条件和滚动位置。输入在 300 毫秒防抖后落盘，持续输入最多等待约一秒合并落盘。主动关闭浮层、切页和进入后台时立即刷入数据库。进程回收后恢复仍处于打开状态的写作浮层，主动关闭后可从原入口继续写作。

保存先在 SQLite 冻结正文、来源摘要、附件和幂等键，将记录加入同步队列并清除活动浮层标记。本机提交成功后关闭浮层。未筛选主页在首个条目时滚回顶部展示新笔记；深滚、筛选和跨页写作保留原视口，以轻触感和所在页写作入口短暂同色的「已记录」反馈。离线笔记在连接恢复后串行上传，重开应用也会恢复队列。未保存的输入不自动提交；重试复用原键原体，来源冲突保留原文并进入合并界面。

队列记录保存稳定的本机时间与已提交修订的快照。编辑队列笔记后再次点击保存，会记住这次修订；原请求确认后使用新的远端来源摘要继续提交。确认期间的后续输入作为本机编辑副本保留，只有再次点击保存才进入发送队列。本机保存时间为 0 的记录不推算日期。

本机新建和入队笔记统一通过 `TimelineNoteCard` 与服务器笔记共同排序展示，仅同步失败或存在冲突时在右上角显示红色感叹号，待同步普通卡片不显示黄色待发角标；确认后沿用同一卡片位置。

顶部工具栏仅在待同步、离线、需要登录或冲突时显示同步图标。主页可下拉刷新，「设置 → 通用」显示上次同步时间并提供「同步」。该页底部的「账号」区读取本机会话，离线和服务端设置读取失败时也可退出登录。前台空闲每 180 秒检查增量，手动操作、保存入队和网络恢复可立即触发。进程内首次进入前台、存在待发记录或距上次成功同步至少 10 秒时，从后台返回也会触发同步。Android 需要 Core 提供 `/api/app/v1/sync/notes`。

Room 保存 Android 确认的唯一笔记副本。时间线、标签统计、当月日历、离线详情和关键词筛选随本机副本刷新。列表按创建时间（含纳秒）、笔记名称依次降序排列。离线时可继续读取本机的全部筛选分页。Room v2 升级至 v3 保留笔记、标签、草稿和待发队列，并添加实体版本。同代增量只覆盖同版本或更早的笔记。服务端切换同步代次后以完整快照替换确认副本，未提交的草稿与待发队列继续保留。

归档及恢复先保存状态请求并移出来源列表。响应丢失后，总同步复用原请求及幂等键核销归档与恢复，并查询笔记确认删除结果。提前撤销会持久化，收到归档回执后用最新来源摘要在同一事务内转为恢复请求。本机写回执可直接落库。在途增量遇到本端回执时，从原游标重新拉取。

短笔记打开编辑时自动聚焦到末尾纯标签行之前，长笔记从正文顶部开始浏览。原生写作控件以恒等偏移映射保留正文和输入法组合区。非光标行的 Markdown 标记使用淡副色，选区所在行和组合输入期间的标记使用清晰副色，行内代码和围栏代码使用纸面底色。主页、归档和纯标签或日期筛选中的长卡将正文、附件和末尾标签整体折叠；离线待发笔记确认后保留展开状态。图片全屏预览支持双击或双指缩放，可用右下角下载或长按「保存到相册」，原图写入 `Pictures/Moerise/`。超过 8 MiB 或无法解码的图片仍可外部打开。

Android Application 持有同一组会话、数据库和控制器；界面与系统任务共享串行发送入口，取得同步锁后重新判断是否需要同步。已保存队列通过持久 JobScheduler 网络任务恢复，系统停止任务只取消这次同步，原键原体仍可重放。前台空闲时掉线会将下次重试提前至 5 秒内，网络恢复并通过系统校验时立即唤醒。后台任务使用系统退避与执行配额。普通进程回收和重启保留任务，系统“强行停止”后需要重新启动 App 才恢复调度。

恢复会话时，受保护下载清理和未完成的退出登录分别核对。安全检查通过后，首页写作栏即可打开输入区，时间线读取和旧草稿恢复独立进行。旧草稿可接回尚未输入的编辑器，已开始输入时可在草稿页找回旧稿。`reportFullyDrawn` 在首屏数据、已打开的写作区、登录页或恢复的其他页面绘制后记录，`note_editor_ready` 在首页写作栏首次可交互时记录。相册待发布记录与暂存附件清理由首次实绘或启动 1500 毫秒后的定时器触发，以先到者为准。无界面启动的后台同步任务正常结束前会等待同一次清理。

## 本地设备测试

`mobile/androidApp/src/androidTest/` 的测试在本地设备运行。测试目标使用 `fixture` 变体 `io.github.fermin214.moerise.fixture`，与发行包数据隔离。GitHub Actions 的 Android 检查覆盖 JVM、Lint、APK 构建和真实 Core API。

| 用例 | 运行前提 |
| --- | --- |
| `StarRenderingTest` | 使用 `.fixture` 包和内存 `MockEngine`，无需测试服或连接档案 |
| `ImeLifecycleTest` | 使用 `.fixture` 包，设备必须能访问隔离服务，并在 `/data/local/tmp/moerise-android-fixture.json` 提供 `origin`、`username` 和 `password` |
| `QuickNoteTest` | 使用和 `ImeLifecycleTest` 相同的连接配置。测试账号须预置至少 30 条可编辑的正常笔记。在新隔离实例中可运行 `MOERISE_ANDROID_FIXTURE=/绝对路径/connection.json node scripts/android/seed-benchmark.mjs`，也可通过 API 预置 |

运行 `ImeLifecycleTest` 或 `QuickNoteTest` 前，若更换隔离实例，先用 `adb shell pm clear io.github.fermin214.moerise.fixture` 清除已安装测试包的数据，确保用例进入登录页并读取新档案。用[一次性联调命令](#core-连接与真实服务联调)启动隔离服务后，执行脚本给出的 `adb reverse` 命令，再把连接档案中的三个登录字段写入设备档案。运行完成后删除设备档案和本机的临时副本。

连接单台设备后，可按类运行。下面的命令选择 `StarRenderingTest`：

```bash
mobile/gradlew -p mobile :androidApp:connectedFixtureAndroidTest \
  -Pandroid.testInstrumentationRunnerArguments.class=io.github.fermin214.moerise.StarRenderingTest
```

## 笔记管理与附件

时间线的三点菜单支持打开写作浮层、归档、恢复与删除。来源阅读在主页定位卡片并读取 Core 的实时正文，归档列表位于侧栏浏览导航。编辑草稿按笔记资源名保存，切换编辑目标先落盘前一条。归档与恢复在发送前记录原始请求和幂等键，结果不明时使用原请求核对。归档回执到达后，提前撤销使用回执中的状态和摘要结算，仍处于归档时发起恢复。删除结果不明时通过笔记读取接口复查，资源确实不存在才清理本机记录。

卡片恢复内容后在共享本机锁内登记单个编辑器，网络确认会同步更新正在编辑的笔记。请求途中开始编辑也会收到确认，后续保存沿用对应远端笔记，避免重新创建。

选择文件后复制到免备份目录，完成大小检查、SHA-256 计算和落盘再绑定草稿。文件复制期间禁用服务器保存；绑定时检查账号和草稿 UUID，迟到结果不能写入其他草稿。新增文件最多 10 个，合计不超过 8 MiB；请求以 JSON Base64 提交，编码后的 JSON 不超过 Core 的 12 MiB 限制。发送期间可续写正文，附件变更在请求完成后操作。未确认请求和冲突草稿持有文件引用；没有引用且超过一天的暂存文件在保存后回收。

笔记中的内嵌图片只读取该笔记管理的附件。图片下载和解码最多并行两个任务，内嵌上限为 8 MiB，解码最长边为 1024 像素。超限或解码失败的附件保留系统打开入口，外部图片显示浏览器链接，原始 HTML 作为文本显示。下载按来源与笔记资源校验，写入应用缓存，通过只读 FileProvider URI 交给系统应用。系统打开附件的缓存按 256 MiB 和 24 小时回收。账号切换、退出或会话失效清理受保护下载缓存。会话失效清理中断后，冷启动先完成清理，再开放该账号的缓存读取。

保存相册以 `MediaStore` 的待发布状态隔离尚未写完的图片。提交前核对会话、绑定账号与缓存代际；退出、切换账号、会话失效或中断时移除未发布记录，冷启动恢复清理强制停止留下的记录。已发布图片不随会话或缓存清理删除。

编辑来源冲突时展示提交正文、服务器正文和本机合并文本。附件列表用于确认要移除的远端文件，以及需要重新添加的本机文件；不根据同名判断上传完成。笔记保存成功后，若服务端响应附带 `attachment_receipts`，优先校对本地计算的文件 SHA-256 与幂等回执摘要，匹配即可直接确认而无需重新下载附件字节；缺少回执时再按字节流和摘要确认。

待同步与冲突记录通过时间线三点菜单编辑，远端笔记删除后仍可恢复本机正文。冲突可合并到远端笔记，或另存为使用新 UUID 的主页输入；另存保留原始冲突请求和已有主页输入，附件按显式选择加入，不继承远端移除操作。点击保存后加入同步队列。

在「设置 → 通用 → 账号」选择「退出登录」。普通退出清除会话与受保护下载缓存，保留账号的草稿、待发笔记、冲突副本、暂存附件和 Room 数据。勾选同时清除本地数据时，应用删除该账号的本机记录、索引和文件。如果存在待发笔记、冲突副本或暂存附件，应用列出数量并要求再次确认。清除途中中断后，下次启动先完成本机会话与受保护下载缓存清理，再尝试恢复登录状态，同时继续处理待删除的暂存附件。其他账号的记录及服务器已保存的笔记仍可使用。

## 搜索与日期

搜索入口位于列表顶部。关键词及空查询按状态、标签和日期从 Room 选出候选笔记，再在后台匹配正文和解码分页结果。语义与混合检索继续提交 Core 保持服务器相关度顺序，包括混合查询降为关键词后的结果。空查询保留用户选择的模式，更换条件取消旧查询并清除旧游标；游标失效时保留阅读结果，重新搜索从第一页开始。

搜索在主页工具栏展开，通过输入和 IME 搜索操作提交查询。标签与日历筛选通过侧栏访问，笔记卡片中的标签也可直接应用筛选。侧栏从 Room 统计标签、按服务时区的月界查询日历，并随本机笔记副本的更新刷新计数。

侧栏标签在归档页统计归档笔记，其余页面统计正常笔记。日历在所有页面统计正常笔记，点选日期进入主页。从其他页面进入时只应用日期筛选，在主页再次点选同一天可清除日期，保留主页标签与关键词。

月份和笔记时间使用会话提供的服务时区，日期查询直接提交服务端日期字符串。写作浮层保留来源列表的滚动位置，保存确认后刷新已加载的搜索范围，同一张仍匹配的卡片沿用原列表键。退出或会话失效时清理搜索内容。

## 设置

设置分为「通用」「检索与观星」「回顾与推送」「隐私」四个页签，使用无框书目行、细分隔线和青绿页签底线。登录和设置弹窗共用表单字段：副色小标题贴近输入文字，输入文字靠近单底线，字段间距大于组内间距。通用含语言、外观、单行时区和本机同步摘要；时区选中即保存，时间线和日历立即应用，已生成的回顾计划不改写。语言和外观存于设备偏好。Android 12 起系统启动窗使用应用外观，Android 10–11 启动窗跟随系统、从应用首帧使用应用外观。

设置优先以只读方式显示同账号的公开设置快照，刷新成功后才允许修改。账号缓存存放在独立的 `settings` 快照条目，不含 Telegram 绑定链接，在退出或切换账号完成前清除。进入「通用」后预读访问令牌、AI 修改记录和回收站的数据。弹窗优先呈现内存中的首屏，冷加载和数据列表共用稳定的滚动区域，标题与底部操作不随行数移动。令牌删除后立即失效，AI 修改记录按来源和批次归组。登录、认领及修改密码使用同款显隐控件，密钥框只在输入新值时显示该控件。

首次启动的欢迎框提供默认关闭的统计开关，安装升级沿用本机选择。登录本人 Core 且实例允许分享时，开启开关才会汇总使用次数、操作结果、等待时间档、客户端与 Core 版本和 Android API 级别。开启满 24 小时后才可发送，每 24 小时最多尝试一次。发送前冻结批次，收到 Core 的 HTTP `2xx` 后清除已发送的计数。重试保留每个窗口的原始版本和 48 小时寿命，进程运行时按窗口到期时间清理，启动与回前台也会清理过期统计。关闭统计会立即停止采集和发送，写入失败时可重试。关闭统计或切换账号会清除未发数据。项目维护者保留每日汇总 30 天。「设置 → 隐私」可随时预览和复制本机诊断摘要，近期异常会附带脱敏信息。

检索与观星中的观星开关与 Core 共用配置，新实例默认关闭。关闭后隐藏导航入口，停止观星读取并清除本机星图视图。重新启用后按服务状态恢复。连接身份携带 `stargazing_enabled`，禁用响应通过 `disabled_reason` 区分观星关闭与 Embedding 关闭。布局服务不可用时会提示检查 `layout` 服务。

语义索引只在等待同步或构建、构建中或故障时显示状态，有构建进度时显示进度条。首次读取、索引就绪和关闭时保持静默。关闭向量模型即跳过索引请求。停留在设置页时，同一设置版本确认就绪后停止轮询。重新打开设置后，首次进入「检索与观星」时检查。保存新设置、重新加载或请求重新生成星图时重新检查。

凭据使用单行密码框。留空保留已保存的值，直接输入可更新；点「清除」后保存才会删除，也可先点「恢复」。Embedding 弹窗的连接检查结果显示在检查按钮旁，有未保存的修改时通过「测试并保存」验证；「高级参数」按需展开。服务端设置通过版本化 PATCH 串行保存，测试和提交使用同一版本与候选配置。版本冲突时保留输入并提供重载入口。设置刷新按变化字段更新受影响的视图和缓存。保存、复制和归档结果从底部提示，归档可在 3 秒内撤销。

退出登录时可勾选「同时清除本机数据」，整行可点。勾选后确认操作以红色提示，清除草稿、待发笔记与缓存，不影响服务器。存在待发笔记、冲突或暂存附件时，弹窗列出数量并要求再次确认。

## 回顾与漫步

回顾读取 `/reviews/daily` 的固定计划，同批保留位置，新批从第一条开始。在线打开侧栏可预取漫步起点，进入漫步时复用；笔记投影、设置或账号变更后不再使用旧预取。没有可复用的起点时直接请求漫步接口，接管中的请求失败后由用户重试；离线从本机正常笔记中抽取。「从这条漫步」先显示已有的笔记，再校验起点并预取下一条。「换一条路」清空轨迹并重新抽取；「继续漫步」优先重放走过的笔记，再读取新笔记。离开阅读页会取消读取，返回时保留已走轨迹。已知 Embedding 关闭时，重新进入漫步或恢复连接会重查开关。回翻历史不会中断复查，复查失败可重试。

两页共用近居中的阅读画布，长文可上下滚动，标签旁显示完整的服务日期。图片与正文和标签左对齐。回顾预热当页及随后两条笔记的图片，漫步预热当页及预取页的图片。导航栏与沉浸页脚共用随字号和宽度测量的底部空间，显隐保持正文坐标。中央 34% 轻点切换导航，右侧 33% 轻点前进并进入沉浸，左侧 33% 在沉浸时轻点回翻。导航态左滑前进并进入沉浸，右滑打开侧栏，底栏按钮翻页时保留导航。沉浸时完整日期和进度留在页脚两角。系统返回直接离开阅读页并回到主页。

轻点、横滑、底栏按钮与进度点直接切换不透明单页，正文、日期与步数同帧更新。拖动时正文不位移，松手越过距离或同向速度阈值才翻页。漫步等待数据时保留手上的页，结果到达即切换；回翻历史会取消尚未完成的前进请求。翻页失败时，恢复导航可查看原因并重试，正文位置不变。链接、图片、标签、选字和纵向滚动保留自身操作。首次引导在成功翻页或恢复导航后消失。

## 观星

观星直接使用 Compose Canvas 绘制 Core 发布的 `umap-balanced-v1` 快照，移除旧 `pca-topics-v3` 兼容路径。坐标、点位摘要 `excerpt`、`create_time`、星体属性、主题、子主题与关联来自服务端，客户端校验有限数值、资源唯一性和成员引用。未知算法或缺失契约显示兼容错误并停止自动读取和重建。

星图支持单指平移、双指缩放、主题聚焦、回到全图、工具栏主动触发重新生成星图以及系统全屏。绘制和点击共用坐标变换，在触控范围内选择最近的真实笔记。点星或点选未定位笔记会在图内阅读卡优先显示本地或实时正文，`MapUnplacedNotes` 将创建日期与关闭按钮顶部对齐并用 `notePresentation` 解析底部标签。手机使用底部阅读卡，宽屏使用右侧阅读区。系统返回先关闭阅读卡并保留镜头，再退出全屏或离开页面。

辉光、密度柔光和主题文字按快照缓存，密度柔光只由真实语义点生成。单个 Canvas 绘制星点，按视口裁剪；静止页面不运行持续动画。近景与悬停摘要优先读取点位 `excerpt` 和本机 `notes` 表而无需额外网络往返。返回星图优先从 `cached_snapshots` 恢复上次快照、视口、选择与阅读位置。

星点摘要沿用 Web 处理：移除 Markdown 图片，保留链接文字，去除标题、粗体与引用标记，压缩空白后按 Unicode 码点取前 100 字符。正文为空时使用首个附件文件名。

同一坐标框架更新保留视口，新框架重新取景；来源摘要变化会清除旧摘要和阅读结果，迟到响应不能覆盖新选择。更新失败和网络中断保留可读快照。稳定页面每 60 秒检查，生成或重建期间每 3 秒检查，失败后至少退避 10 秒；离页和后台停止读取。

浏览和重试均通过 GET 读取已发布快照。后台布局由 Core 根据索引变化更新。

Android 将响应体积、解析、首绘、绘制和摘要请求计数写入 `MoeriseMap` 日志及 `moerise_map_*` Trace 计数器，日志仅含指标和布局版本。设备测量可通过 `adb logcat -s MoeriseMap:I` 收集，结合系统帧耗时和 Perfetto 分析。

## 性能测量与 Baseline Profile

`mobile/benchmark/` 是独立的 AndroidX Macrobenchmark 测试模块。目标包为
`io.github.fermin214.moerise.benchmark`：`benchmark` 构建启用 R8 和资源裁剪，
`profile` 构建保留原始方法名用于采集，二者均关闭应用调试、使用测试签名并只对回环
地址开放 HTTP。固定星图 Activity 只包含在这两个构建中。
测试 runner 使用相同的调试签名，Perfetto tracing 三个组件固定为 1.0.1；应用包与 runner
均检查签名、ZIP 和 64 位 native 库的 16 KiB 对齐。
runner 的 Trace Processor 固定为官方 v59.1，`trace-processor.py` 校验各 ABI 的 SHA-256 并下载到忽略的构建目录。该版本可识别 Android 16 trace 中的 RenderThread 线程名；程序仅进入测试 runner。

在 Linux 或 WSL2 中通过 USB 连接固定 arm64 真机，确认 `adb devices` 能列出设备，并启动隔离服务后执行：

```bash
export ANDROID_SERIAL=设备序列号
export MOERISE_ANDROID_FIXTURE=/绝对路径/connection.json
scripts/android/benchmark.sh profile
scripts/android/benchmark.sh run
```

脚本构建 APK 后通过 `benchmark-device.py` 执行带安装日志的 `adb install -r -t` 和 instrumentation，清空性能包的数据，通过独立 Core 准备后端固定数据集 100 篇笔记。
启动首屏实际缓存 20 篇，其中包含一篇 64 KiB 长文及其 10 个附件元数据；
登录和 Room 副本首屏校验在计时区间外完成，之后测量冷启动与后台返回。
100 条本机快照的长列表场景通过额外分页加载检查。
Profile 采集使用 API 33 及以上设备，
将设备生成的规则写入 `androidApp/src/main/baselineProfiles/` 下的
`baseline-prof.txt` 和 `startup-prof.txt`；
启动规则与星图规则分别采集；Baseline 规则合并两组路径，Startup 规则只保留启动路径。AGP 在构建时转写。更新规则后提交源文件，再构建
发行包。Profile 为可选优化；同时存在两份非空规则时，发行脚本检查 APK 内的编译产物。
`benchmark.sh startup-without-profile` 只测量无 Profile 的启动与前台恢复，无需预先生成规则。
设备性能测试的最低 API 取自 [`moerise.minSdk`](../mobile/gradle.properties)，后续规划见[路线图](ROADMAP.md#1-android-客户端演进)。

| 场景 | 采样与输出 |
| --- | --- |
| 冷启动 | 无 Profile 与使用 Profile 各 50 次，记录 TTID、TTFD、`note_editor_ready` |
| 后台返回 | 同进程 HOT 启动，两种编译模式各 50 次，记录 `note_foreground_ready` |
| 星图首绘 | 1,000/5,000 点与两种氛围共四组，每组 50 次，记录解析、完整首绘和系统帧耗时 |
| 星图手势 | 四组场景分别执行平移、双指缩放、摘要到达和快照刷新，每组 10 次 |

星图场景复用共享 `StarCanvas`，使用确定性的坐标、星体属性、主题与关联；计时从
Activity 创建开始，包含固定快照生成、JSON 解析和完整首绘，摄影氛围包含密度柔光生成。网络和 Core 布局耗时通过真实观星
流程另行记录。场景名、编译模式、响应体积、JSON、系统 trace、APK SHA-256、提交号、
设备、页大小、电池和温度信息保存在 `.local/android/benchmark-*`。
`StarSprites` 按配色将星核与径向光晕缓存到同一张纹理，逐星复用，减少渐变着色器切换。
星核与光晕分别应用透明度，通过浮点变换保持平移和缩放连续；特殊星光芒和选中环单独绘制。
`benchmark-report.py` 从原始 `benchmarkData.json` 计算每项指标的 P50/P95，
写入 `summary.json`。可用 `benchmark.sh startup` 或 `benchmark.sh stars` 单独测量。
Core 请求累计数写入 `MoeriseStartup` 日志与 `moerise_network_requests` Trace 计数器，
可按启动区间区分会话恢复和首帧后的列表请求。

## 发行

发行 ABI 为 `arm64-v8a`、`x86_64`。构建、R8、依赖许可检查和静态
16 KiB 对齐检查共用以下入口：

```bash
scripts/android/release.sh --unsigned
```

签名时设置 `MOERISE_ANDROID_KEYSTORE`、`MOERISE_ANDROID_KEY_ALIAS`、
`MOERISE_ANDROID_STORE_PASSWORD` 和 `MOERISE_ANDROID_KEY_PASSWORD`，然后运行
`scripts/android/release.sh --sign`。密码通过环境变量传给 `apksigner`，密钥放在
私有目录或 CI Secret 中。入口要求 Git 工作区干净，产物归档到
`.local/android/releases/v<版本>-code<versionCode>-<提交号前七位>/`，包含 APK、SHA-256、构建信息、
安装说明和第三方声明；R8 mapping 随构建保存。

`verify-apk.py` 检查包名、版本、发行调试标志、签名、ZIP 和 native ELF 的
16 KiB 对齐，并拒绝打包 SQLite 原生库。`Checks` 同时运行发行 Lint，并构建 `benchmark` 与 `profile` APK。

运行时依赖来自 `:androidApp:exportReleaseDependencies`，第三方许可清单见
[Android 第三方许可](android/THIRD_PARTY_NOTICES.md)。更新依赖后重新导出清单并执行
`python3 scripts/android/licenses.py`；CI 使用 `--check` 比较。

Android 与 Linux 联合发布在同一个 `v<版本>` Release。合并后 `Main CI` 从 GitHub Actions Secrets 读取
`ANDROID_SIGNING_KEYSTORE`（Base64 keystore）、`ANDROID_KEY_ALIAS`、
`ANDROID_STORE_PASSWORD` 和 `ANDROID_KEY_PASSWORD`。工作流下载 `v0.5.0` 正式 APK，读取其 `versionCode` 作为构建下限，再核对正式签名产物的证书一致、`versionCode` 严格高于基线。手动运行 `Android release` 时使用临时密钥签名，并验证 APK 与发布附件。

发布前使用当次 `Main CI` 的正式签名 APK 按[发版前真机检查](android/RELEASE-CHECKLIST.md)验证覆盖升级和主要交互。`Publish release` 核对 APK 摘要、构建提交和产物完整性，再用原产物发布。具体步骤见[发布](DEVELOPMENT.md#发布)，随 APK 分发的说明见[安装与升级](android/INSTALL.md)。

# NeLuaJ+ Builder 维护说明

本文面向后续维护者，记录 NeLuaJ+ Builder 与主应用之间的稳定协议、配置安全边界、构建流水线、签名与安装流程，以及修改后的验证方法。

续接当前工作先看[工作台改版与模拟器联验](#工作台改版与模拟器联验)。当前 Debug 包、已签发的底栏修正版及更早的对照包分别记录。

## 1. 仓库与版本基线

- Builder 仓库：`NeLuaJ+Builder`
- 主应用仓库：`NeLuaJ+`
- Builder applicationId / namespace：`com.nekolaska.Builder`
- Builder 入口 Activity：`com.nekolaska.MainActivity`
- 当前 Android 配置：`minSdk 26`、`targetSdk 37`、`compileSdk 37`
- 构建进程使用 JDK 21，应用 Java/Kotlin toolchain 为 17；具体 Gradle、AGP 和 Kotlin 版本以当前配置为准。
- APKEditor 源码位于 `app/src/main/java/com/reandroid/apkeditor/`，当前基于 1.4.x 代码。

版本号和工具链可能升级，因此修改前应以 `app/build.gradle.kts`、`gradle/libs.versions.toml` 和 `gradle/wrapper/gradle-wrapper.properties` 为准。

存储授权、项目列表、项目配置、打包选项、打包进度和历史的标题跟随系统语言。标题和标题栏菜单提供简体中文、繁体中文、日文，默认资源为英语；项目名、路径、APK 等内容保持原样。新增页面时用 Android 字符串资源，勿在 Fragment 写固定标题。

## 2. NeLuaJ+ 到 Builder 的打开协议

这是两个应用之间的稳定契约，修改时必须同步更新两端。

| 项目 | 值 |
|---|---|
| Builder package | `com.nekolaska.Builder` |
| Builder Activity | `com.nekolaska.MainActivity` |
| Intent action | `com.nekolaska.Builder.action.OPEN_PROJECT` |
| Project path extra | `com.nekolaska.Builder.extra.PROJECT_PATH` |

主应用调用端：

- `NeLuaJ+/app/src/main/assets/activities/main/Actions.lua`
- `Actions.openBuild()` 校验当前工程和 `init.lua`，保存当前编辑文件，然后使用显式 `ComponentName` 启动 Builder。
- `NeLuaJ+/app/src/main/AndroidManifest.xml` 通过 `<queries>` 声明 Builder 包可见性。

Builder 接收端：

- `app/src/main/AndroidManifest.xml` 声明公开的 `OPEN_PROJECT` intent-filter，并使用 `singleTop`。
- `MainActivity.onNewIntent()` 处理 Builder 已运行时的新工程。
- 待打开路径会跨 Activity 重建保存，并在存储权限返回后继续处理。
- 连续到达多个 Intent 时只打开最新路径，旧异步任务不清除新请求或显示旧路径错误。界面已保存时保留待办，等 Fragment 恢复后再打开。

Builder 不会收到 Intent 后自动开始构建，只会进入对应的 `ProjectDetailFragment`。

## 3. 工程目录与存储权限

Builder 只接受以下根目录中的工程：

```text
/sdcard/LuaJ/Projects/<project>/
```

接收外部路径时必须：

1. 转换为 canonical path。
2. 确认目标为目录。
3. 确认 canonical path 位于 canonical `LuaJ/Projects` 根目录下。
4. 确认工程根目录存在常规文件 `init.lua`。

构建产物保存到：

```text
/sdcard/LuaJ/Builds/
```

Android 11 及以上使用 `MANAGE_EXTERNAL_STORAGE`；低版本使用读写外部存储权限。相关入口在 `MainActivity` 和 `NeedPermissionFragment`。授权页明确拒绝或返回后的状态，授权成功后接续最新待打开工程。项目列表区分加载、空目录、读取失败及配置无效；项目配置先进入草稿，权限选择只有明确应用才改草稿，实际写入 `init.lua` 仍需保存。

## 4. `init.lua` 安全模型

工程的 `init.lua` 是 IDE 与 Builder 配置的来源。项目列表、配置表单和打包预检均静态读取；表单和预检还会编译检查语法，编译过程不执行该文件。直接运行旧项目仍由本体运行时处理。

核心文件：

- `app/src/main/java/com/nekolaska/ktx/io/LuaConfig.kt`
- `app/src/main/java/com/nekolaska/ktx/io/LuaConfigParser.kt`
- `app/src/main/java/com/nekolaska/data/InitConfigContract.kt`
- `app/src/main/java/com/nekolaska/data/InitConfigWriter.kt`
- `app/src/main/java/com/nekolaska/data/InitConfigFile.kt`：Builder 的表单基线、校验与条件保存。
- `app/src/main/java/com/nekolaska/ktx/io/InitConfigLock.kt`：IDE 与 Builder 的共用保存锁。

`LuaConfig`、`LuaConfigParser`、`InitConfigContract`、`InitConfigWriter` 与 `InitConfigLock` 在本体和 Builder 各保留一份相同的 Kotlin 源码，以便两个仓库可独立构建。解析、写回或加锁规则修改时同步对应文件，并用同一份工程配置串行验证两端。

解析器只接受受限字面量：

- 引号字符串和 Lua 长字符串
- 数字
- `true`、`false`、`nil`
- 有深度限制的字面量表
- 普通全局赋值
- `return { ... }` 配置表
- 与受管配置无关的单变量标量 `local` 声明可保留；受管字段和 `_ENV` 的局部声明须在源码中处理。

安全约束：

- 配置最大 1 MiB、最多 100,000 个 token、表嵌套最大 16 层。
- 受管字段使用计算表达式时，诊断指向字段和值所在的位置；缺失字段只提示字段名。设置页和预检不会以默认值代替算不出的值。
- `user_permission` 必须是纯字符串数组，不接受布尔值、命名字段或计算表达式。
- `return {}` 中未知的计算型自定义字段可以保留，但不得执行。
- 不支持的结构应明确失败，不要猜测其语义。

受管字段及兼容别名包括：

```text
app_name / appname
package_name
ver_name / version_name
ver_code / version_code
debug_mode / debugmode
target_sdk
min_sdk
NeLuaJ_Theme
user_permission
```

首选字段有值时覆盖旧别名。包名必须明确配置；缺省应用名取工程目录名，版本为 `1.0`／`100`，最低／目标 SDK 为 `21`／`29`，调试关闭。未设 `NeLuaJ_Theme` 时可读取旧 `theme`；修改其他字段时保留平台主题。`INTERNET` 与 `android.permission.INTERNET` 等价，清单中只生成一次。自定义权限按完整名称处理。

### 精确写回

`InitConfigWriter` 只替换解析得到的值范围，不应整文件重写。必须保留：

- 注释、换行风格和文件开头已有的 UTF-8 BOM
- 未知字段与项目代码
- 旧字段别名
- 逗号和分号
- 普通全局赋值或 `return {}` 的原结构

`ProjectInitValues` 是设置草稿和冻结预检共用的配置值。`InitConfigDocument.edit()` 只处理改过的字段，复解析一次并返回核对后的文档；App 和 Builder 用返回的源码检查语法、写盘。两端表单与 IDE 编辑器保存 `init.lua` 时，在同目录的 `.neluaj-init.lock` 文件锁内完成最后的版本比较和替换。锁文件保持稳定并从打包素材排除；忙或版本已变时保留当前输入。其他编辑器或旧版本不参与这把锁时，完整来源比较仍可发现已发生的修改，但不能提供跨进程的条件写入保证。

## 5. 构建流水线

选项页为 `app/src/main/java/com/nekolaska/fragments/AppProcessFragment.kt`。`BuildExecutingFragment` 接收确认和类选择，展示进度、处理取消；`app/src/main/java/com/nekolaska/apk/BuildPipeline.kt` 执行同一套解包、改写、重建、核验、签名和导出。重建及清单核验可以单独在 JVM 上用底包运行。

当前流水线：

1. 选项页先显示底包名称、版本、当前签名身份及 Lua 预编译。签名组合本身可提前校验；依赖 SDK 的结果先提示，预检再读取工程副本中的实际配置并决定能否继续。缺失底包或实际拆分 APK 不能继续。系统返回空或 `null` 的 `splitNames` 按无拆分处理，清单和其他拆分标记仍核对。
2. 从工程副本读取 `init.lua`、根级 `main.lua`、图标和 `welcome.lua`。预检静态加载 `.lua` 和已有 `.luac` 以验证语法与底包能力，不执行这些文件。开启 Lua 预编译时写入字节码；关闭时逐字节复制。复制期间发现文件内容变化则提示重新预检。
3. 确认页显示工程与底包的实际包名、版本、预计输出、Lua 处理方式、图标与启动页来源、非默认选项和可展开的签名证书 SHA-256。确认使用该份副本；需要纳入随后保存的修改时，应返回选项并重新预检。
4. APKEditor 解包或恢复解包缓存，应用配置和资源并复制固定的资源文件。启用类移除时，返回键只收起选择器，打包仍等待；明确选择移除、保留继续或取消才改变状态。签名前读回二进制清单；未拆 DEX 时另核对每个 `classes*.dex` 的名称、长度及 CRC。
5. 签名时复核已确认的证书，验包名、版本和所有勾选的签名方案。常规验签跳过较早方案时会补验；开启 V4 时同时验证 `.idsig`。已确认的证书变更会使本次操作失败，不发布结果。
6. 独占创建 `LuaJ/Builds` 下的 APK 路径，写完后校验实际 APK 和选用的 `.idsig` 摘要，再发布构建记录。取消会等清理收尾；已完成导出的仍按成功显示。失败可保留构建开关重新预检，也可返回修改选项。

Builder `1.3.3`（版本码 `14`）与本体 `75` 配套。打包页滚动、按钮顺序、慢读骨架和短文案来自本轮动效回归；上次圆角卡片、顶栏图标和功能修复的签名基线为 `1.3.2`／`74`，见[验证记录](#工作台改版与模拟器联验)。

### 清单与资源改写

- `BuildManifest` 按 Android XML 命名空间定位属性。服务选项只处理 `<application>` 下匹配的服务节点，保留同级的其他服务。换应用包名时，原 DEX 中组件的类名保持可解析，包名相关的 Provider authority 和本应用声明的自定义权限按所属范围改写。
- 包名前缀型 Provider authority 和形如 `startup.<旧包名>[.<后缀>]` 的 authority 都按完整包名边界改写；第三方前缀和部分匹配保持原样。authority 引用固定的本包字符串时会先解析，无法解析成固定名称的引用会在导出前报错。带显式标签的启动 Activity 和启动别名使用项目应用名（包括原先从目标 Activity 继承标签的别名），保留其他页面的标签与共享资源；重建后读回清单和资源核对。
- 明确设置版本码、版本名、最低／目标 SDK 及调试状态，清除继承的 `versionCodeMajor`。标准权限请求由项目选择生成；保留底包里的其他自定义权限请求及非受管元素。
- `DecodedApkResources` 以底包包名匹配 `package.json` 后修改资源包，保留资源 ID。项目应用名写入清单的应用标签和需要重写的启动标签，保留共享字符串和语言变体。项目图标替换清单中引用的本包 PNG 槽位及兼容的 `@drawable/icon`，缺少所需槽位时明确失败。

### 启动页 `welcome.lua`

工程根目录可以有可选的 `welcome.lua`。没有它时，保留基础 APK 里的 `welcome.xml`。有它时，`WelcomeXml` 在替换 `icon.png` 之后生成新的窗口背景，覆盖本应用已有的 `@drawable/welcome` 及其变体；缺少该资源时提示更换兼容底包。

`WelcomeXml` 用只含 `string`、`table`、`math`、`bit32` 和 `utf8` 的 LuaJ 环境执行它，不提供 `io`、`os`、`package`、`debug`、`require` 或 Java 桥。脚本必须返回一张表，源文件不能是字节码，最大 64 KiB。

简单字段是 `background`、`icon`、`icon_size`、`gravity`、`image`、`text`、`text_size`、`text_color` 和 `text_gravity`。`text` 在打包设备上用系统字体画成 PNG，再作为 bitmap 放进窗口背景；窗口背景不能放 TextView。更复杂的画面用 `layers` 数组，每层是纯色、渐变、图标、图片或文字之一，并可设置 `shape`、`corners`、`size`、`gravity` 和 `inset`。`layers` 不能和简单字段混用。颜色只能是 `#RRGGBB` 或 `#AARRGGBB`，尺寸只能是 `dp`，图片必须是工程根目录中的小写资源文件名，例如 `welcome.png`。生成的 XML 只包含 `layer-list`、`item`、`bitmap`、`shape`、`solid`、`gradient`、`corners` 和 `color`。

`image` 会铺满启动页并忽略 `icon`。自定义图片和文字不会新增资源名。它们覆盖基础 APK 里 `res/drawable-nodpi/` 中已经存在的 `welcome_image.png` 和 `welcome_text.png`（各最多 4 张）。这些文件必须是 nodpi，否则系统会把无密度的 `drawable/` 当成 mdpi 再缩放一次。文字按 4 倍密度绘制，字体缩放固定为 1，图层宽高是像素除以 4 得到的 dp，不跟随打包手机的显示密度或字体大小。不要改 `public.xml`，APKEditor 会按这份声明重建资源表，错误的新 ID 会覆盖已有 drawable。`welcome.lua` 最多执行 100000 条指令。缺省背景是 `?colorSurface`，缺省图标是已经替换过的 `@drawable/icon`。

### Workspace 与缓存

相关文件：

- `app/src/main/java/com/nekolaska/apk/BuildWorkspace.kt`
- `app/src/main/java/com/nekolaska/apk/Editor.kt`

每次构建使用 `cacheDir/apk_builds/` 下的独立目录。`BuildWorkspace.mutex` 串行化 APKEditor 解包、重建和清缓存；等待用户选 Smali 时释放锁，此时仍保留活动工作区。实删 Smali 后重建禁用旧 DEX 缓存。

反编译缓存由基础 APK canonical path、文件大小、SHA-256、deDex，以及开启 deDex 时的 Smali 开关共同校验。缓存文件清单核对相对路径、类型和长度；文件被系统回收或旧标记缺少清单时，本次从底包重新解包一次。

APKEditor 解包/构建与 APK 签名 API 是阻塞调用，协程取消只能在阶段之间检查。修改流水线时应在耗时阶段后及导出前保留 `ensureActive()`，防止页面离开后继续签名或覆盖已有产物。

### 导出事务

APK、可选的 V4 `.idsig` 与 `.build.properties` 构建记录作为一组导出。文件名含包名和版本码，遇到重名选择新的后缀；使用独占创建，已有文件不被覆盖。取消或失败清理本次创建的文件；共享存储上多个文件不保证在强杀或断电时原子发布。

构建记录包含底包包名／版本及摘要、工程包名／版本、Lua 预编译状态、实际验证的签名方案、证书 SHA-256、APK 摘要及本次产物的实际文件名。新记录还保存项目在 `LuaJ/Projects` 下的相对路径和 APK 字节数。

APK 文件名必须：

- 替换文件系统非法字符。
- 限制 UTF-8 字节长度，而不是只限制 Kotlin 字符数。
- 为 `.apk`、重名后缀和构建记录扩展名保留空间。

### 构建历史

从工程详情点「构建历史」，按产物时间查看最近 200 次构建的版本、底包与证书指纹。新记录按工程目录匹配；没有目录字段的旧记录按当前已保存的包名匹配。没有构建记录的裸 APK、产物不在原位的记录和无效记录不显示。改名或移动工程目录后，新格式的旧记录仍属于记录里的原目录。

历史列表读取 `LuaJ/Builds` 的记录，无需在加载列表时逐个解包。构建结果和历史均在「安装」或「分享 APK」时复制 APK 到私有缓存，核对文件摘要、APK 签名证书和清单包名／版本，通过后才交给系统。缓存预算为 1 GiB，下次交接会清理一天前的副本。分享和安装交接只提供 APK；可选 `.idsig` 仍与原产物一起保存在构建目录。记录在共享存储中，核验保证交付的文件与选中记录一致；记录不用于证明某个来源发布过文件。

## 6. 签名配置、JKS 导入与导出

核心文件：

- `app/src/main/java/com/nekolaska/apk/MySigner.kt`
- `app/src/main/java/com/nekolaska/dialog/SignConfigDialog.kt`
- `MainActivity` 的系统文件选择器入口

当前 JKS 私有文件：

```text
filesDir/neluaj.jks
```

签名配置保存在 SharedPreferences `sign_config` 中，包括别名、密钥密码、密钥库密码、CN、组织、国家和有效期。

- 「签名管理」从打包选项和菜单进入。选项页用 `currentCertificateSha256(expected: SigningSettings)` 核对设置快照并读取已登记证书，不创建密钥。编辑凭据会检查现有 JKS 的私钥；生成资料单独保存，只用于新密钥。已有可用签名时若新别名对应另一张证书，改用导入或生成入口明确换签。
- 「导入 JKS」先验证私钥，再与当前证书对照 SHA-256；生成候选密钥也需要同样的确认。换签前可备份旧密钥。校验和生成阶段可取消；进入替换阶段后，等待提交或回滚结果。
- “导出签名文件”的默认文件名为 `neluaj-signing-key.jks`。导出的是私有目录中的当前 JKS；密码和别名仍由设置管理，不进入构建记录或日志。
- 别名查找与系统语言无关。读取时用已验证的 JKS 数据构造临时的内存别名；旧别名有多条匹配时明确拒绝。已有 JKS 和保存的凭据保持原样，导出的 JKS 字节与导入时一致。
- 签名、导出和替换共用进程内锁。换签将候选 JKS 写入临时文件，保留旧文件直到凭据保存完成；中断后按事务标记决定保留新文件还是恢复旧文件。缺少已登记的 JKS 或现有 JKS 无法解锁时，构建提示修复或导入，不自动生成替代密钥。
- 打包预检读取证书 SHA-256，签名前在同一把锁内再核对一次。如果其间已换签，旧的确认失效，必须重新预检。只有从未配置签名身份时才按已有默认配置生成首个 JKS。

## 7. 构建完成后的安装流程

成功页显示已核验并导出的 APK 回执，可安装、分享、复制路径或进入本工程的构建历史。安装流程由 `BuildExecutingFragment` 交给 `ApkHandoff`：

1. 用回执或历史记录中的大小、摘要、包名、版本和证书复核导出的 APK，生成经过验证的私有副本。分享也走同一流程。
2. Android 8+ 检查 `canRequestPackageInstalls()`。
3. 未授权时打开当前 Builder 的「安装未知应用」设置页；授予权限后继续使用同一份已验证副本。
4. 使用 `FileProvider` 生成 `content://` URI。
5. 使用 APK MIME 类型和 `FLAG_GRANT_READ_URI_PERMISSION` 调起系统安装器。

Manifest 需要保留：

- `android.permission.REQUEST_INSTALL_PACKAGES`
- authority `${applicationId}.fileprovider`
- `android:exported="false"`
- `android:grantUriPermissions="true"`

`app/src/main/res/xml/file_paths.xml` 的范围为外部 `LuaJ/Builds/` 和私有缓存 `history-apks/`；当前回执和历史从私有缓存交付已验证副本。维持这两个范围，并使用 `content://` URI。

## 8. 关键文件索引

| 功能 | 文件 |
|---|---|
| 外部 Intent、权限、工程导航、JKS 导入与导出 | `app/src/main/java/com/nekolaska/MainActivity.kt` |
| Builder manifest / Provider | `app/src/main/AndroidManifest.xml` |
| 工程列表和异步扫描 | `app/src/main/java/com/nekolaska/fragments/ProjectListFragment.kt` |
| 配置编辑和构建前校验 | `app/src/main/java/com/nekolaska/fragments/ProjectDetailFragment.kt` |
| 打包选项；构建、签名和导出 | `app/src/main/java/com/nekolaska/fragments/AppProcessFragment.kt`、`app/src/main/java/com/nekolaska/fragments/BuildExecutingFragment.kt` |
| 构建历史与 APK 安装／分享交接 | `app/src/main/java/com/nekolaska/fragments/BuildHistoryFragment.kt`、`app/src/main/java/com/nekolaska/apk/BuildHistory.kt`、`app/src/main/java/com/nekolaska/utils/ApkHandoff.kt` |
| 打包执行、APKEditor 调用与反编译缓存 | `app/src/main/java/com/nekolaska/apk/BuildPipeline.kt`、`app/src/main/java/com/nekolaska/apk/Editor.kt` |
| 输入快照、工作区与构建互斥 | `app/src/main/java/com/nekolaska/apk/BuildInputs.kt`、`app/src/main/java/com/nekolaska/apk/BuildWorkspace.kt` |
| 成品验证与导出 | `app/src/main/java/com/nekolaska/apk/BuildVerification.kt`、`app/src/main/java/com/nekolaska/apk/BuildExport.kt` |
| 签名身份、导入验证与恢复 | `app/src/main/java/com/nekolaska/apk/MySigner.kt`、`app/src/main/java/com/nekolaska/dialog/SignConfigDialog.kt` |
| 配置值与文件会话 | `app/src/main/java/com/nekolaska/data/InitConfigContract.kt`、`app/src/main/java/com/nekolaska/data/InitConfigFile.kt` |
| 配置解析 / 写回 | `app/src/main/java/com/nekolaska/ktx/io/LuaConfigParser.kt`、`app/src/main/java/com/nekolaska/data/InitConfigWriter.kt` |
| 清单改写、读回核对与资源定位 | `app/src/main/java/com/nekolaska/apk/BuildManifest.kt`、`app/src/main/java/com/nekolaska/apk/DecodedApkResources.kt` |
| FileProvider 路径 | `app/src/main/res/xml/file_paths.xml` |
| 主应用调用端 | `NeLuaJ+/app/src/main/assets/activities/main/Actions.lua` |

## 9. 测试与验证

### 工作台改版与模拟器联验

视觉调整以最近发布版为对照：保留 Material 3 Expressive 的圆角卡片、主题色分组和原生顶栏图标。改打包流程时同时检查工程列表、项目详情、选项、预检和结果页，窄窗中的次要顶栏操作由原生更多菜单承接。

- 正式签名 `1.3.3`（14）：`app/build/outputs/apk/release-signed/Builder-2026-12-09_16_09_00-1.3.3.APK`，SHA-256 `2bfd768c6e8462ab885095f2860c6c51de9462999f807a3a65f4a713bdc58bca`。清单、对齐和 V2 通过，沿用 `1.3.2` 分发证书。Android 14 AVD 从 `1.3.2` 修正版覆盖安装后保留文件访问授权，正常打开项目列表。配套本体是 `app-75-2026-12-09_16_07_59.APK`。
- 打包执行页让应用标识和内容一起滚动，底部操作与系统导航安全区隔开。确认页保留工程、底包、签名及输出；完整指纹、素材来源与非默认选项在折叠区，日志独立。新增动效只随阶段或展开状态变化；系统关闭动画时直接更新。首次慢读的项目、历史、权限和签名用局部占位代替加载行，保留读屏状态；普通刷新保留已显示内容。打包显示真实阶段。历史详情的底部保留安装和关闭，分享放入回执内容，避免窄窗堆叠三枚对话框按钮。
- 动效回归候选 `app/build/outputs/apk/debug/Builder-2026-12-09_15_45_35-1.3.2.APK`，SHA-256 `1c14292f760ac6b390d8bf4a9079fe8159b5c5251f8723fb4da62190d965dde3`。Android 14 AVD 实际导出；320dp／1.3× 深色核对滚动、确认与历史按钮，关系统动画补验确认页；小底包通过类选择 Back、保留与导出。历史分享打开系统选择器，该镜像没有接收应用。配对 APK、分帧和其他验证见 `NeLuaJ+/docs/HOME_VALIDATION.md`。
- 视觉回归修正版 `app/build/outputs/apk/debug/Builder-2026-12-08_20_45_59-1.3.2.APK`，SHA-256 `08e8e7fe149edf9f0cb533c1af3b291f2ae97b66db7f35ea702e378d607b1069`。Android 14 AVD 验证顶栏图标、项目与构建卡片、预检及实际导出；在深色 320dp／1.3× 字号下查看成品回执，安装按钮仍可见。从构建历史也能打开本次导出的 APK 回执。
- 功能回归修正版 `app/build/outputs/apk/debug/Builder-2026-12-08_22_02_55-1.3.2.APK`，SHA-256 `8346ee08b03faf09d04bde080f9257f584d12c0cf4cba5ced718bdb58fe884ae`。100 项 JVM 全通过，实际底包重建使用本体 `app-74-2026-12-08_22_02_26.APK`。Android 14 AVD 复查签名管理分组，用本体 `22_23_32` 不拆 DEX 实际导出；小测试底包另验拆 DEX、类选择按返回仍等待、保留全部类后导出。完整本体冷拆 DEX 的复验在观察时限内未到选择器。
- 视觉与功能修复的正式签名包为 `app/build/outputs/apk/release-signed/Builder-2026-12-08_23_03_40-1.3.2.APK`，版本码 `13`，SHA-256 `ebe3ff14222c5efa4e47e05d019143a8d125192280d484db8e19c17b8007e745`。已通过 V2 验签并核对原分发证书；配套本体为 `app-74-2026-12-08_23_03_00.APK`。Android 14 AVD 从同版本初版覆盖安装后，文件访问授权保留，项目列表和顶栏图标正常显示。
- 本批 Builder Debug 为 `app/build/outputs/apk/debug/Builder-2026-12-07_21_00_25-1.3.1.APK`（版本码 `12`，SHA-256 `97a811fbb33d86f52a8889f098e65b539881b3ac8eed48d66d3e1cbdd402429d`）。100 项 JVM 测试通过、零跳过；`BuildPipelineTest` 实际使用本体 `app-73-2026-12-07_20_58_26.APK` 检查冷解包、热命中和逐出 `classes2.dex` 后重建。
- 配对使用这两个 Debug APK 在本机独立的 Android 14 / API 34 模拟器验证：授权拒绝后返回和随后接续、IDE 工程交接、签名组合提示、冻结预检、类选择返回后继续等待。显式保留全部类后导出测试 APK，通过 V2 和 V3 验签；从历史打开系统安装器并安装成功。环境为三键导航、1.2× 字体。尚未验证实体设备、分享目标、正式签名覆盖更新及换签／备份完整系统流程。本体的后续字号、高亮和文案补验见其 `docs/HOME_VALIDATION.md`。
- 已签发的 `1.3.1` 底栏修正版为 `app/build/outputs/apk/release-signed/Builder-2026-12-06_20_46_23-1.3.1.APK`，SHA-256 `f617f4d47b479a6450228b80b47cfaf78a9826d8e018742957603a38597b1a32`。V2 验签通过，沿用原分发证书；未包含本批工作台改版，不能用于验收本批 UI。
- `1.3.2` 初版正式签名包为 `app/build/outputs/apk/release-signed/Builder-2026-12-08_19_55_20-1.3.2.APK`，版本码 `13`，SHA-256 `c4f524c8584d22820b5486b7aa015d4cc2cbe6cfdad3255bf65fa6512f5fcb69`。成品清单和 V2 签名已核对，沿用 `1.3.1` 分发证书，配套本体为 `app-74-2026-12-08_19_52_55.APK`。Android 14 AVD 上从旧正式包覆盖升级后，首次安装时间和文件访问授权保留，Builder 可启动。

### 历史对照包

签名与导出收口通过 24 项定向 JVM 测试。引擎改造后 Debug 构建及 22 项定向 JVM 测试通过；其中实际使用本体版本 72 的 `app-72-2026-12-05_19_12_37.APK` 冷解包、按配置重建并读回清单，确认仅移除 Lua 前台服务，同时核对资源包、应用显示名、Provider authority、Lua 资产和原 DEX。设备的跨应用打包和更新安装待验。

`init.lua` 代码整理后通过 37 项 Builder 定向 JVM 测试。串行验收时，本体 `ProjectInitEditorTest` 通过 `NELUAJ_BUILDER_TEST_INIT_LUA` 导出设置页 Lua 桥的实际输出；Builder `BuildPipelineTest` 同时接收该路径与 `NELUAJ_BUILDER_TEST_BASE_APK`，核对冻结预检值、二进制清单与原样打入的 `assets/init.lua`。补齐无关字面量 `local` 声明后，重跑解析、写回和真实底包重建通过；最新一次底包为 `app-72-2026-12-05_23_39_19.APK`，Builder 为 `Builder-2026-12-05_23_39_30-1.3.0.APK`。

JKS 地区别名、自选底包和构建历史通过 42 项定向 JVM 测试；对自选底包的清单和资源又做了 14 项定向复验。实际重建使用 `app-72-2026-12-05_23_39_19.APK` 加本体保存的配置。配套 Debug 包为 `Builder-2026-12-06_11_51_24-1.3.0.APK`。系统安装器、分享与外部存储流程待设备验证。

复审后的配套候选包为 `Builder-2026-12-06_16_48_09-1.3.0.APK` 和本体 `app-72-2026-12-06_16_47_57.APK`。Builder 100 项 JVM 测试全部执行；`BuildPipelineTest` 使用新底包和 `ProjectInitEditorTest` 实际保存的 `init.lua`，跑冷解包、热命中及缺失 `classes2.dex` 后恢复，每次核对原底包所有 DEX，最终核对清单和原样配置文件。Builder 候选包通过 V2 验签，证书与上一个本机 Debug 包一致。系统安装、分享和覆盖更新仍在同一对包上做设备联验。

该阶段配套 Debug 包为 `app/build/outputs/apk/debug/Builder-2026-12-06_18_32_47-1.3.1.APK`（版本码 `12`），本体为 `app-73-2026-12-06_18_32_41.APK`（版本码 `73`）。两包已通过 V2 验签；`BuildPipelineTest` 用该本体底包及 IDE 写出的 `init.lua` 再次核对冷解包、热命中、缓存文件逐出后恢复、全部 DEX 和清单。英文、简中、繁中和日语标题与菜单均已入包。

首批配套 Release 为 `app/build/outputs/apk/release-signed/Builder-2026-12-06_18_41_00-1.3.1.APK` 与 `app-73-2026-12-06_18_39_55.APK`。两包已核对清单版本并通过 V2 验签，证书与上一版本体和 Builder 的分发证书一致；之后分别有本体字号及 Builder 底栏修正版。

在 Builder 仓库根目录运行：

```bash
./gradlew :app:assembleDebug :app:lintDebug :app:testDebugUnitTest
```

Windows PowerShell 也可使用：

```powershell
.\gradlew.bat :app:assembleDebug :app:lintDebug :app:testDebugUnitTest
```

重要单元测试：

- `LuaConfigParserTest`：字面量、注释、长字符串、返回表、非法结构、计算字段。
- `InitConfigWriterTest`：精确写回、别名、注释保留、`return {}`、缺失逗号。
- `AppProcessFragmentTest`：APK 文件名清洗与 UTF-8 长度。
- `BuildInputsTest`：工程输入冻结、变化检测、选择范围和旧底包 Lua ABI。
- `BuildManifestTest`、`DecodedApkResourcesTest`：清单节点改写、版本和资源包范围，检查变体与缺失资源。
- `BuildExportTest`：同名及并发导出、已存在文件保护、APK 摘要、取消与失败补偿。
- `BuildHistoryTest`：新旧记录的工程匹配、顺序、缺失／异常文件；`BuildVerificationTest` 也用真实签名验证历史 APK 的摘要、证书、包名和版本。
- `BuildVerificationTest`：在 JVM 上用同一证书连续签名、验签和导出，拒绝未验证的签名方案、错误的包名、版本、证书或 V4 `.idsig`；设备打包与更新安装另验。
- `MySignerTest`：旧 JKS、设置保存与签名身份保留、导入验证、取消与写入失败回滚、旧预检或导出请求隔离。
- `WelcomeXmlTest`：沙箱执行 `welcome.lua`、简单字段和 `layers`。
- `CompileUtilTest`：旧底包兼容、跨 `try` 循环跳转的 ABI 检查和字节码扩展字。

`BuildPipelineTest` 需要本地 NeLuaJ+ Debug 底包，经 APKEditor 实际解包和重建再读回。使用包含 Lua 前台服务、通知监听、沙盒、Agent 保活及 `FileProvider` 的底包；不指定路径时跳过。Windows 示例：

```powershell
$env:NELUAJ_BUILDER_TEST_BASE_APK = (Resolve-Path '../NeLuaJ+/app/build/outputs/apk/debug/实际文件名.APK').Path
.\gradlew.bat :app:testDebugUnitTest --tests 'com.nekolaska.apk.BuildPipelineTest'
```

本地单元测试会给 JVM 加上 `-noverify`，因为 `luajpp.jar` 缺少 `StackMapTable`。这只影响桌面测试，不影响 Android 构建。

Builder 使用 `:app:mergeLuajppCompiler` 将原始 `app/libs/luajpp.jar` 与四个替换类的 `app/libs/luajpp-try-transfer.jar` 合并；任务会检查两个输入 JAR 的 SHA-256。重新生成 overlay 时，在相邻的 `NeLuaJ+` 仓库根目录运行：

```bash
./gradlew :app:patchLuajppCompilerJar -PluajppCompilerJar=../NeLuaJ+Builder/app/libs/luajpp.jar -PluajppCompilerOverlay=true
```

将任务输出复制为 `NeLuaJ+Builder/app/libs/luajpp-try-transfer.jar`。如果输入有变化，核对类清单和兼容性后更新 `app/build.gradle.kts` 中固定的哈希。包含跨 `try` 的 `break` / `continue` 的源码或已有字节码都要求底包声明 `com.nekolaska.luajpp.try_loop_transfer=1`。返回配置表的 `init.lua` 以及不预编译、带 UTF-8 BOM 的 `init.lua` 要求底包声明 `com.nekolaska.luajpp.init_return_table=1`。普通 Lua 和旧式顶层赋值仍可用旧底包。`CompileUtil` 自己关闭读取流，避免 Windows 上的遗留句柄挡住文件替换。

涉及主应用调用端时，在 `NeLuaJ+` 仓库运行：

```bash
./gradlew :app:assembleDebug :app:testDebugUnitTest
```

还应执行：

```bash
git diff --check
adb devices
```

有设备时至少手动验证：

1. 从 NeLuaJ+ 当前工程打开 Builder。
2. 权限未授予和已授予两条路径。
3. Builder 已运行时连续打开不同工程；在读取目标期间将 Builder 切到后台，再返回，确认只打开最新工程。
4. 修改并保存普通赋值和 `return {}` 两种 `init.lua`。
5. 同一个测试工程连续打包两次，中间保存一次证书资料；核对证书 SHA-256 一致、文件名不同，且第二次可更新安装。开启 V4 时核对 `.idsig` 与对应 APK；校验构建记录与实际文件。
6. 导出或导入测试 JKS：错误凭据和取消确认都保留旧证书；确认换签后新预检显示新证书。打开预检后换签，旧确认须失败。
7. 缓存构建、取消、失败重试；在确认前改一个文件、再确认，结果应只使用确认时显示的那份输入。需要使用最新编辑时取消并重新预检。
8. 新底包构建含跨 `try` 跳转的脚本并安装运行；旧底包仍能预编译普通 Lua，但拒绝跨 `try` 新字节码。首次安装前验证未知来源授权返回。
9. 同工程连续构建后打开「构建历史」，核对两条记录、重启后仍可打开详情、安装和分享。替换测试产物后应提示核验失败。另用显式启动标签和 `startup.<底包包名>` 的自选底包验证桌面名称与共存安装。

## 10. 后续修改检查清单

- 修改 action、extra、package 或 Activity 名称时是否同步两端和 manifest？
- 是否仍然只接受 canonical `LuaJ/Projects` 子目录？
- 是否避免执行项目 `init.lua`？
- 新增配置字段是否同时更新解析、验证、写回和测试？
- 写回是否保留未知代码、注释、别名和 `return {}`？
- 构建是否继续使用独立 workspace 和互斥锁？
- 同名构建是否有独立的产物名与构建记录？导出失败是否只清理本次创建的文件？
- 普通保存、导入失败及取消是否保留当前 JKS？明确换签后，旧预检是否会拒绝签名？
- FileProvider 是否仍只覆盖 `LuaJ/Builds/` 和历史 APK 专用缓存目录？
- Android 8+ 安装未知来源授权返回后是否能继续安装？
- 是否运行 Builder 的 assemble、lint、unit tests 和设备验证？

## 11. 已知限制

- split base APK 当前明确不支持。
- APKEditor、签名和部分文件操作是阻塞 API，无法在调用中途强制取消。
- 真正的跨应用跳转、系统 JKS 保存器和系统 APK 安装器必须在设备或模拟器上验证。
- Builder 依赖已安装的 NeLuaJ+ 作为基础 APK；默认基础包名可以在 Builder 菜单中修改。
- 工作树可能同时包含 APKEditor 升级或其他未提交改动，维护时不要回滚无关文件。

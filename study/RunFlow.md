# Run Flow — iOS 模拟器上跑 `launchApp` + `tapOn: Login`

以本地命令为例：

```bash
/xxx/xxx/Maestro/maestro-cli/build/install/maestro/bin/maestro test /xxx/xxx/Maestro/test1.yaml
```

flow 内容：

```yaml
appId: xxx
---
- launchApp
- tapOn: Login
```

本文只覆盖 **iOS Simulator** 路径：从 CLI 入口到 XCTest runner 真正点到屏幕。官方命令的 YAML→模型拆解见 [OffcialCmmandFlow.md](OffcialCmmandFlow.md)。

---

## 0. 先澄清两件事

| 说法 | 实际含义 |
|------|----------|
| 「安装 driver」 | 安装并启动 **Maestro XCTest runner**（`maestro-driver-iosUITests.xctrunner`），不是装用户 App |
| 「安装 app」 | **`launchApp` 不会安装 App**，只把已安装的 `appId` 拉到前台。要装包需另写 `installApp`，或事先用 Xcode / `simctl install` 装好 |

两种配置也要分开：

| 配置 | 文件 / 位置 | 何时读 |
|------|-------------|--------|
| Workspace `config.yaml` | flow 同目录或 `--config` | `TestCommand` → `WorkspaceExecutionPlanner.plan()` |
| Flow 头配置 | `appId: xxx`（`---` 之前） | `YamlCommandReader.readCommands()` → `MaestroFlowParser.parseFlow()` |

---

## 1. 端到端总览

```
maestro test test1.yaml
        │
        ▼
① TestCommand.call()
        │  WorkspaceExecutionPlanner.plan()     ← 可选读 config.yaml
        │  选设备 / 开 session
        ▼
② MaestroSessionManager.newSession()
        │  PickDeviceInteractor 选 iOS Simulator
        │  createIOS() 组装 IOSDriver + XCTest 安装器
        │  Maestro.ios(openDriver=true)  ← 这里触发启动 driver
        ▼
③ 【启动测试 Driver】driver.open() → restartXCTestRunner()
        │  a. （默认）uninstall 旧 runner
        │  b. 从 classpath 解出 driver-iPhoneSimulator 产物
        │       maestro-driver-ios.zip
        │       maestro-driver-iosUITests-Runner.zip
        │       *.xctestrun
        │  c. xcodebuild test-without-building -xctestrun … -destination id=<UDID>
        │       → 在模拟器上安装并启动 xctrunner
        │  d. 轮询 GET http://127.0.0.1:<port>/status 直到 200
        │       driver HTTP 服务就绪后，才能跑 flow
        ▼
④ TestRunner.runSingle()
        │  YamlCommandReader.readCommands(test1.yaml)
        │    → ApplyConfigurationCommand(appId=xxx)
        │    → LaunchAppCommand(appId=xxx)
        │    → TapOnElementCommand(textRegex=Login)
        ▼
⑤ MaestroCommandRunner → Orchestra.runFlow()
        │
        ├─ executeCommand(LaunchAppCommand)
        │    默认权限 all=allow → stopApp → simctl launch xxx
        │
        └─ executeCommand(TapOnElementCommand)
             findElement("Login") → tap 中心点
        ▼
⑥ findElement("Login")
        │  Maestro.viewHierarchy() → IOSDriver → HTTP POST /viewHierarchy
        │  按 textRegex 过滤，得到中心点 (x, y)
        ▼
⑦ Maestro.tap() → IOSDriver.tap() → HTTP POST /touch
        │
        ▼
⑧ XCTest TouchRouteHandler
        │  RunnerDaemonProxy.synthesize(指针点击事件)
        ▼
模拟器屏幕上点到 Login
```

> **要点**：Driver 的启动发生在 **解析 / 执行 flow YAML 之前**。`launchApp` / `tapOn` 都假设 XCTest runner 已经在模拟器里跑着，并且 `/status` 已通。

---

## 2. 分步：CLI → Session → Driver

### 2.1 入口与 workspace 规划

`maestro-cli/.../TestCommand.kt`

1. `WorkspaceExecutionPlanner.plan(input = [test1.yaml], config = --config?)`
2. 若同目录有 `config.yaml`（或显式 `--config`）：`YamlCommandReader.readWorkspaceConfig()`  
   用途：tags、executionOrder、plugins、`platform.ios.*` 等；**单文件最小 flow 可以没有它**
3. `handleSessions` → 列出已连接设备 → 按 platform / deviceId 选模拟器
4. `MaestroSessionManager.newSession(deviceId, reinstallDriver=true, …)`

### 2.2 连接模拟器并组装 iOS 栈

`maestro-cli/.../MaestroSessionManager.createIOS()`

| 组件 | 职责 |
|------|------|
| `SimctlIOSDevice` | simctl：装包、录屏、设备控制 |
| `LocalXCTestInstaller` | 从资源 `driver-iPhoneSimulator` 解出 zip / `.xctestrun`，装并起 runner |
| `XCTestDriverClient` | 对 `127.0.0.1:<port>` 发 JSON HTTP |
| `XCTestIOSDevice` | 把 tap / hierarchy 转成 client 调用 |
| `LocalIOSDevice` | XCTest 能力 + simctl 能力的门面 |
| `IOSDriver` | `maestro-client` 的 `Driver` 实现 |

最后：

```kotlin
Maestro.ios(driver = iosDriver, openDriver = true)
// openDriver=true → driver.open()
```

### 2.3 【重点】启动测试 Driver

这一步把 **Maestro 自己的 XCTest runner** 装进模拟器并拉起来。不做完，后面的 hierarchy / tap 全会失败。

触发点：

```kotlin
// MaestroSessionManager.createIOS() 末尾
Maestro.ios(driver = iosDriver, openDriver = true)
// Maestro.ios → if (openDriver) driver.open()
```

完整调用链：

```
IOSDriver.open()
  → LocalIOSDevice.open()
  → XCTestIOSDevice.open()
  → XCTestDriverClient.restartXCTestRunner()
       │
       ├─ ① 若 reinstallDriver=true（CLI 默认 true）
       │     LocalXCTestInstaller.uninstall()
       │     杀掉旧 xctrunner 进程
       │
       └─ ② LocalXCTestInstaller.start()
              │
              ├─ startXCTestRunner()
              │    │
              │    ├─ IOSBuildProductsExtractor.extract("driver-iPhoneSimulator")
              │    │    从 jar/resources 拷出并解压：
              │    │      • maestro-driver-ios.zip
              │    │      • maestro-driver-iosUITests-Runner.zip
              │    │      • maestro-driver-ios-config.xctestrun
              │    │
              │    └─ XCRunnerCLIUtils.runXcTestWithoutBuild(...)
              │         后台进程：
              │           xcodebuild test-without-building \
              │             -xctestrun <path> \
              │             -destination id=<模拟器 UDID>
              │         env: TEST_RUNNER_PORT=<driverHostPort>
              │         → 在模拟器上安装 UITests-Runner.app 并启动
              │           bundle: dev.mobile.maestro-driver-iosUITests.xctrunner
              │
              └─ 轮询 GET http://127.0.0.1:<port>/status
                   直到 HTTP 200（默认超时 ~120s，
                   可用 MAESTRO_DRIVER_STARTUP_TIMEOUT 调大）
                   超时抛 IOSDriverTimeoutException
```

| 子步骤 | 做什么 | 关键代码 |
|--------|--------|---------|
| uninstall 旧 runner | 清掉上次残留的 xctrunner | `LocalXCTestInstaller.uninstall()` |
| 解压产物 | 从 `maestro-ios-driver` 资源解出 zip / xctestrun | `IOSBuildProductsExtractor` |
| xcodebuild 启动 | 装 runner 到模拟器并跑起来，开 HTTP | `XCRunnerCLIUtils.runXcTestWithoutBuild` |
| status 就绪 | 确认 runner 的 HTTP 服务能响应 | `LocalXCTestInstaller.isChannelAlive()` |

Driver 就绪后：

- hierarchy / tap / terminateApp 等 → `http://127.0.0.1:<port>/…`
- `launchApp` → **不走** 这个 HTTP，走 `xcrun simctl launch`

Session 结束时（`reinstallDriver=true`）会再 uninstall 并清理临时目录。

---

## 3. 分步：解析 YAML

发生在 **session 已建好、driver 已 open 之后**（`TestRunner.runSingle`）。

### 3.1 读 flow

```
YamlCommandReader.readCommands(test1.yaml)
  → MaestroFlowParser.parseFlow()
       1. parseConfig()     # --- 之前
       2. parseCommands()   # --- 之后
       3. 拼成 List<MaestroCommand>
```

对本例大致得到：

1. `ApplyConfigurationCommand(MaestroConfig(appId = "xxx"))`  
   - Orchestra 里执行时 **直接 return false**（不碰设备），只给后续命令提供 `config.appId`
2. `LaunchAppCommand(appId = "xxx")` — 裸 `- launchApp` 没有自己的 appId，回填 header 里的 `xxx`
3. `TapOnElementCommand(selector = ElementSelector(textRegex = "Login"), …)`

### 3.2 `- launchApp` 如何变成模型

`- launchApp` 是 **字符串命令**（登记在 `MaestroFlowParser.stringCommands`），不是对象字段：

```
YAML: - launchApp
  → stringCommands["launchApp"] → YamlFluentCommand.launchApp = YamlLaunchApp(appId=null, …)
  → YamlFluentCommand.launchApp(command, appId="xxx")
  → MaestroCommand(LaunchAppCommand(appId = command.appId ?: appId))
       # null 时用 flow header 的 appId
```

也可以写成 `- launchApp: com.other.app`，那时用命令上的 appId，不再回填 header。

### 3.3 `tapOn: Login` 如何变成模型

```
YAML: tapOn: Login
  → Jackson 填 YamlFluentCommand.tapOn = StringElementSelector("Login")
  → YamlFluentCommand._toCommands() → tapCommand()
  → toElementSelector()：字符串 → ElementSelector(textRegex = "Login")
  → MaestroCommand(TapOnElementCommand(selector = …))
```

模型定义在 `maestro-orchestra-models/.../Commands.kt`；执行在 `Orchestra.executeCommand()`。

---

## 4. 分步：执行命令

### 4.1 Orchestra

```
TestRunner → MaestroCommandRunner.runCommands()
  → Orchestra(maestro).runFlow(commands)
  → executeCommands()          # 按列表顺序，跳过 ApplyConfiguration
  → executeCommand(LaunchAppCommand)  → launchAppCommand()
  → executeCommand(TapOnElementCommand) → tapOnElement()
```

### 4.2 执行 `launchApp`

`Orchestra.launchAppCommand()` 默认会做几件事（YAML 没写时）：

1. **权限**：`permissions` 缺省为 `all → allow`，`maestro.setPermissions(appId, …)`（simctl privacy）
2. **先停再启**：`stopApp` 缺省 `true` → `Maestro.launchApp(stopIfRunning=true)` → `driver.stopApp(appId)`（XCTest `/terminateApp`）
3. **启动**：`driver.launchApp(appId)` → **不走 XCTest HTTP**，走 simctl：

```
IOSDriver.launchApp("xxx")
  → LocalIOSDevice.launch()          # deviceController，不是 xcTestDevice
  → SimctlIOSDevice.launch()
  → LocalSimulatorUtils.launch()
       xcrun simctl launch <UDID> xxx
```

`clearState` / `clearKeychain` 只有 YAML 显式写了才做。启动后 App 在前台，后面的 `tapOn` 才能看到 `Login`。

### 4.3 执行 `tapOn: Login`

`tapOnElement()` 核心两步：

1. **找元素**：`findElement(selector)`  
2. **点中心**：`maestro.tap(element, hierarchy, …)`

#### 找元素（拉 hierarchy + 过滤）

```
Orchestra.findElement(textRegex=Login)
  → Maestro.findElementWithTimeout(filter)
       循环：
         Maestro.viewHierarchy()
           → IOSDriver.contentDescriptor()
           → iosDevice.viewHierarchy()
           → XCTestDriverClient.viewHierarchy()
           → HTTP POST http://127.0.0.1:<port>/viewHierarchy
           → Swift ViewHierarchyHandler 扫 accessibility 树
         用 filter 匹配 text / accessibilityText / …
  → 得到 UiElement（含 bounds）
```

超时默认跟最近交互时间相关；找不到抛 `MaestroException.ElementNotFound`。

#### 点击（坐标 → HTTP → 合成触控）

```
Maestro.tap(element)
  → waitForAppToSettle（可选等画面静止）
  → 取 bounds.center() → (x, y)
  → performTap → driver.tap(Point)
       IOSDriver.tap()
         → LocalIOSDevice.tap()
         → XCTestIOSDevice.tap(x, y)
         → XCTestDriverClient.tap(x, y)
         → HTTP POST /touch  { x, y }
              Swift TouchRouteHandler
                EventRecord.addPointerTouchEvent
                RunnerDaemonProxy().synthesize(...)
```

到这里，模拟器上完成一次真实点击。

---

## 5. 对照用户清单

| # | 你列的步骤 | 代码里实际发生 |
|---|------------|----------------|
| 1 | 安装 driver | ✅ 解压 `driver-iPhoneSimulator` zip → `xcodebuild test-without-building` 装入模拟器 |
| 2 | 启动 driver | ✅ 同上一步启动 xctrunner；轮询 `/status` 直到 HTTP 服务就绪（**在跑 flow 之前**） |
| 3 | 安装 app | ❌ `launchApp` **不装包**，只 `simctl launch`；需事先已装或另写 `installApp` |
| 4 | 解析 config.yaml | ✅ 可选；`WorkspaceExecutionPlanner`，workspace 级 |
| 5 | 解析运行 yaml | ✅ 得到 `ApplyConfiguration` + `LaunchApp` + `TapOnElement` |
| 6 | 连接模拟器 | ✅ `PickDeviceInteractor` + `SimctlIOSDevice(deviceId)`（在启 driver 之前） |
| 7 | 调用 driver | ✅ launch 走 simctl；tap / hierarchy 走已启动的 XCTest HTTP |
| 8 | 执行操作 | ✅ 先 launch `xxx`，再 hierarchy 匹配 `Login` → `/touch` |

更贴近真实顺序：

1. 解析 workspace `config.yaml`（若有）  
2. 选中 / 连接 iOS Simulator  
3. **安装并启动 XCTest driver**（解压 → xcodebuild → 等 `/status`）  
4. 解析 flow YAML（`appId` + `launchApp` + `tapOn`）  
5. Orchestra：`simctl launch xxx` → 拉 hierarchy → 匹配 Login → HTTP tap  

---

## 6. 关键类速查

| 阶段 | 位置 |
|------|------|
| CLI | `maestro-cli/.../TestCommand.kt` |
| Session / 组 iOS | `maestro-cli/.../MaestroSessionManager.kt` |
| Workspace 规划 | `maestro-orchestra/.../WorkspaceExecutionPlanner.kt` |
| 跑单 flow | `maestro-cli/.../TestRunner.kt`、`MaestroCommandRunner.kt` |
| YAML 解析 | `YamlCommandReader`、`MaestroFlowParser`、`YamlFluentCommand` |
| 命令执行 | `maestro-orchestra/.../Orchestra.kt` |
| Host API | `maestro-client/.../Maestro.kt` |
| iOS Driver | `maestro-client/.../IOSDriver.kt` |
| XCTest 封装 | `maestro-ios/.../XCTestIOSDevice.kt`、`LocalIOSDevice.kt` |
| HTTP client / 安装 / 启动 | `maestro-ios-driver/.../XCTestDriverClient.kt`、`LocalXCTestInstaller.kt`、`IOSBuildProductsExtractor.kt`、`XCRunnerCLIUtils.kt` |
| 模拟器侧 HTTP | `maestro-ios-xctest-runner/.../TouchRouteHandler.swift`、`ViewHierarchyHandler.swift` |
| simctl 启动 App | `maestro-ios-driver/.../SimctlIOSDevice.kt`、`LocalSimulatorUtils.launch()` |

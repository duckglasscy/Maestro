# Official Command Flow

当前 Maestro 命令的注册、解析、建模、执行分散在多个模块。本文记录这条链路的现状，以及命令插件协议的设计。

协议的本质是 **输入 / 输出契约**：host 给插件什么、插件必须还什么。不规定用什么语言、跑在哪个进程、内部怎么实现。Kotlin 类、JS、Python、二进制、HTTP 服务都只是契约的适配器。

目标：旁路接入新命令，**不影响现有内建逻辑**。

---

## 1. 现状：一条命令散落在哪些地方

以 `swipe` 为例，从 YAML 到设备动作，至少要改 4～6 处。其它命令同构。

| 阶段 | 位置 | 职责 |
|------|------|------|
| YAML 命令名注册 | `maestro-orchestra/.../yaml/MaestroFlowParser.kt` | `stringCommands`（无参数写法如 `- back`）+ `YamlFluentCommand` 构造参数（有参数写法如 `- tapOn:`） |
| YAML 形态 | `YamlFluentCommand.kt` 字段 + 可选的 `YamlXxx.kt`（如 `YamlSwipe.kt`） | Jackson 反序列化用户 YAML |
| YAML → 模型 | `YamlFluentCommand._toCommands()` | 巨大 `when`，把 YAML DTO 转成 `MaestroCommand` |
| 命令模型 | `maestro-orchestra-models/.../Commands.kt` | `sealed interface Command` 的 data class；`evaluateScripts()`、`description()` |
| 序列化并集 | `maestro-orchestra-models/.../MaestroCommand.kt` | 每个命令一个可空字段；云端 / DB 依赖这套 JSON |
| 执行 | `maestro-orchestra/.../Orchestra.kt` `executeCommand()` | 另一个巨大 `when`，再调私有 `xxxCommand()` |
| 设备 API | `maestro-client/.../Maestro.kt` + `Driver` 实现 | 真正打到 Android / iOS / Web |
| 测试 | `YamlCommandReaderTest`、`IntegrationTest`、E2E YAML | 解析、FakeDriver、真机各一层 |

没有 ServiceLoader、没有 `CommandRegistry`、没有插件入口。MCP 侧（`maestro-cli/.../mcp/tools/`）已经是「一个 Tool 一个类」，命令层还不是。

---

## 2. 端到端执行链路

```
YAML flow
    │
    ▼
YamlCommandReader.readCommands()
    │
    ▼
MaestroFlowParser.parseFlow()
    │  Jackson YAML + YamlCommandDeserializer
    │  识别命令名 → 填 YamlFluentCommand 某一个字段
    ▼
YamlFluentCommand.toCommands()
    │  _toCommands() when { tapOn != null -> ... swipe != null -> ... }
    ▼
List<MaestroCommand>          ← 并集容器，asCommand() 取出真正的 Command
    │
    ▼
Orchestra.executeCommands()
    │  1. command.evaluateScripts(jsEngine)   // ${...} / JS
    │  2. executeCommand(evaluated)
    ▼
Orchestra.executeCommand() when (command)
    │  is SwipeCommand -> swipeCommand(...)
    │  is TapOnElementCommand -> tapOnElement(...)
    ▼
Maestro.swipe() / tap() / ...
    │
    ▼
Driver (AndroidDriver / IOSDriver / WebDriver / FakeDriver)
```

### 2.1 解析（注册发生在这里）

`MaestroFlowParser` 用反射扫 `YamlFluentCommand` 的主构造参数，得到合法命令名列表：

```kotlin
private val objectCommands = yamlFluentCommandConstructor.parameters
    .filter { it.name != "_sourceInfo" }
    .map { it.name!! }
```

因此：**在 `YamlFluentCommand` 上加一个字段，YAML 里就能写这个命令名。** 这是目前唯一的「注册」。

两种 YAML 形态：

| 形态 | 例子 | 处理 |
|------|------|------|
| 字符串命令 | `- back` / `- scroll` | `stringCommands` map，必须单独登记，否则报 Invalid Command |
| 对象命令 | `- tapOn: Submit` / `- swipe: { direction: UP }` | `YamlCommandDeserializer.parseObjectCommand()`，按字段名反序列化对应类型 |

对象命令只允许一个 top-level key。未知命令名会做相似词提示。

`parseFlow()` 顺序：config → command 列表 → `toCommands(flowPath, appId)` → `withEnv(config.env)` → 前面插入 `ApplyConfigurationCommand`。

### 2.2 YAML → 模型

`YamlFluentCommand._toCommands()` 是约 370 行的 `when`。每个分支构造对应 `Command`，包进 `MaestroCommand(...)`。对不上任何字段则：

```text
SyntaxError("Invalid command: No mapping provided for $this")
```

复合命令（`runFlow` / `repeat` / `retry`）在这里递归 `toCommands()`。

### 2.3 模型与序列化

`Command` 是 sealed interface，约束每条命令实现：

- `originalDescription` / `label` / `optional`
- `evaluateScripts(jsEngine)` — 把 `${expr}` 求值成最终值
- 可选 `CompositeCommand.subCommands()`

`MaestroCommand` **不是** sealed 层次，而是「每个命令一个 nullable 字段」的并集。注释写明：Mobile.dev 云端 / DB 依赖这套 JSON，不能随便改形状。

`asCommand()` 再把并集还原成单一 `Command`。`Orchestra` 和测试都走这条路径。

### 2.4 执行

`Orchestra.executeCommands()` 对每条命令：

1. `flowController.waitIfPaused()`
2. `onCommandStart` / 调试 metadata
3. `evaluateScripts(jsEngine)` — GraalJS
4. `executeCommand()` — `when` 分发
5. 成功 / optional 失败（`CommandWarned`）/ `CommandSkipped` / 真正失败

`executeCommand()` 末尾 `else -> true`：未知类型被当成 no-op，**不会报错**。解析阶段拦未知 YAML；模型层漏接会静默跳过。

JS 已有两个内建口，但它们是「跑脚本」不是「注册新 YAML 命令」：

- `evalScript` — 内联 JS
- `runScript` — 外部 `.js`，可带 `env`、条件

### 2.5 设备层

`Orchestra` 调 `Maestro`（host SDK），`Maestro` 再调 `Driver`。平台差异（auto-grant、系统弹窗）在 driver，不在命令模型。

集成测试用 `maestro-test` 的 `FakeDriver`，不需要真机。

---

## 3. 今天加一条新命令要改什么

以一条普通命令（非复合、不新设备 API）为例：

1. `YamlXxx` DTO（或直接用 `String` / 已有 selector 类型）
2. `YamlFluentCommand` 加字段
3. 若支持 `- commandName` 无参数写法：`stringCommands` 加一项
4. `_toCommands()` 加分支
5. `Commands.kt` 加 `data class XxxCommand : Command`（含 `evaluateScripts`）
6. `MaestroCommand` 加字段 + 次级构造 + `asCommand()` 分支（云端 JSON 兼容）
7. `Orchestra.executeCommand()` 加分支 + 执行函数
8. 若需新设备能力：`Maestro` + `Driver` + 各平台实现 + `FakeDriver`
9. `YamlCommandReaderTest` + `IntegrationTest`；E2E 可再加 flow

每一步都是改核心 `when` / 并集类型。漏一处表现为：YAML 报未知命令、转模型失败、执行 no-op、或云端反序列化丢字段。

---

## 4. 协议：约定输入输出，不约定实现

插件不是「一个 Kotlin 类」，也不是「必须用 JS/Python」。插件是满足下列契约的黑盒。Host（Orchestra）只认契约；语言、进程模型、内部算法都是插件作者的事。

```
        YAML 节点 + 运行上下文          规范化 payload / 错误
                    │                              ▲
                    ▼                              │
              ┌─────────── 契约 ───────────┐
              │  manifest / parse / execute │
              └─────────── 契约 ───────────┘
                    │                              ▲
                    ▼                              │
              任意实现：Kotlin / JS / Python / Go / HTTP / WASM / ...
```

「把注册、解析、执行收到一处」指的是 **对 host 暴露的三个操作**，不是强迫作者写成同一个源文件或同一种语言。

### 4.1 契约本身（语言无关）

三个操作，全部是结构化数据进、结构化数据出。传输可以是函数调用、stdio JSON-RPC、HTTP，那是适配层，不是契约。

#### `manifest` — 注册

插件声明自己是谁、YAML 长什么样、需要 host 提供什么能力。

| | |
|--|--|
| **输入** | 空，或 host 能力列表（可选） |
| **输出** | 见下表 |

| 字段 | 含义 |
|------|------|
| `name` | YAML top-level key，如 `slackNotify`。不得与内建命令冲突 |
| `allowBare` | 是否允许 `- slackNotify` 无参数写法 |
| `inputSchema` | JSON Schema（或等价描述），描述 YAML 值的形状 |
| `capabilities` | 执行时向 host 要什么：`env`、`output`、`hierarchy`、`tap`、…。没有声明的，host 不提供 |

Host 用 `name` + `inputSchema` 做解析期校验和未知命令建议。**注册 = 交出这份 manifest**，不是往 `YamlFluentCommand` 加字段。

### 4.2 发现：官方之外的指令从哪来

**今天：不查找。** 合法命令名是封闭集合，只来自两处编译期信息：

1. `YamlFluentCommand` 主构造参数名 → `objectCommands`（`- tapOn:` 这类）
2. `stringCommands` map 的 key（`- back` 这类）

解析时名字不在这个集合里，立刻 `Invalid Command` + 相似词建议。没有目录扫描、没有 `workspace.yaml` 插件表、没有 ServiceLoader。`runScript` 也不会多注册一个 YAML 关键字。

**协议下：不猜实现，只问 endpoint。** Host 仍然不根据「这是 .py / .js / .jar」推断命令。查找过程只有两步：

```
1. 收集 endpoint 列表（人声明的，不是语言探测）
2. 对每个 endpoint 调 manifest，把返回的 name 记进 registry
```

```
workspace.yaml / CLI / 环境变量
        │  只提供「去哪问」，不提供命令名
        ▼
   endpoint 列表
     - stdio: ./bin/slack-plugin
     - stdio: ["python", "-m", "team_plugins"]
     - http:  http://127.0.0.1:9100
        │
        ▼  每个 endpoint：契约 manifest（I/O）
   registry: name → endpoint
     slackNotify  → ./bin/slack-plugin
     jiraComment  → http://127.0.0.1:9100
        │
        ▼  解析 YAML 时
   内建 objectCommands / stringCommands ？ → 旧路径
   否则 registry[name] ？                 → 对该 endpoint 调 parse
   否则                                   → Invalid Command（建议里可带上 registry 的 name）
```

endpoint 是「能完成三次契约 I/O 的地址」，不是插件类型。Host 不知道对面是 Python 还是 Go；spawn 一行命令或 POST 一个 URL 即可。一个 endpoint 的 `manifest` 可以一次返回多条命令（一个进程托管一组命令）。

建议的声明位置（显式，默认定空）：

```yaml
# config.yaml / workspace.yaml
plugins:
  - endpoint: ./plugins/slack-notify      # 可执行文件，stdio JSON
  - endpoint: ["python", "-m", "acme.maestro_plugin"]
  - endpoint: http://plugin-host:9100
```

也可被 CLI / 环境变量追加，例如 `MAESTRO_PLUGINS=./bin/a,http://127.0.0.1:9100`。解析 flow 之前（或 CLI 启动时）做一次 manifest 收集；跑命令时不再扫盘。

不要默认「扫描 `plugins/**/*.py`」。按扩展名找实现，等于把语言写进发现规则。若某团队想要约定目录，那是他们自己的包装（生成上面的 `plugins:` 列表），不是 Maestro 核心行为。

冲突规则：内建名永远赢；两个 endpoint 交出同一个 `name` 则加载失败（宁可启动时报错，也不静默覆盖）。

#### `parse` — 解析

把用户 YAML 收成 host 可存储、可序列化、可展示的规范化 payload。

| | |
|--|--|
| **输入** | `name`；YAML 值（JSON 等价物，标量 / 对象 / 省略）；`source`（文件路径、行列） |
| **输出（成功）** | `payload`（任意 JSON）；`description`；`optional`；`label` |
| **输出（失败）** | `error`（机器可读 code + 给人看的 message） |

Host 不解释 `payload` 内部结构。云端 / DB 只存：

```json
{
  "pluginCommand": {
    "name": "slackNotify",
    "payload": { "channel": "#qa" },
    "description": "Notify #qa",
    "optional": false
  }
}
```

内建命令继续用各自的 `MaestroCommand` 字段；插件共用这一个形状，避免每来一个社区命令就改 models。

#### `execute` — 执行

| | |
|--|--|
| **输入** | `name`；`payload`（已经过 host 的 `${…}` / JS 求值）；`env`；`output`（flow 变量快照）；manifest 声明过的 host 能力结果 |
| **输出（成功）** | `mutating`（是否改了设备状态）；`output`（要写回 flow 的变量，可空）；`logs` |
| **输出（失败）** | `error`；可选 `retryable` |

Host 负责 pause / retry / optional / insight / 生命周期。插件只回答「这条命令做完了没有、改没改设备、要不要写变量」。

设备动作（tap / swipe / hierarchy）**不是契约的必选项**。插件若声明了对应 `capabilities`，host 在 execute 期间提供调用口（RPC 或注入）；没声明就没有。插件也可以完全不碰设备（发 HTTP、算值、写 `output`）。

### 4.2 实现是适配器，不是协议

任何能完成上述三次 I/O 的东西都是合法插件。下面只是例子，**不是白名单**：

| 适配器 | 实现者可能怎么做 | Host 怎么调契约 |
|--------|------------------|-----------------|
| 进程内函数 | Kotlin/Java 实现三个函数 | 直接调用 |
| 脚本文件 | `.js` / `.py` 读 stdin 写 stdout | spawn + JSON-RPC |
| 可执行文件 | Go/Rust 二进制 | 同上 |
| HTTP 服务 | 已有内部 API | `POST /parse`、`POST /execute` |
| WASM | 沙箱模块 | 实例化后调 export |

Kotlin `interface CommandPlugin` 若出现，只是 **JVM 适配器的类型**，方便 in-process 实现去符合契约。它不是插件的定义，Python 作者永远不必看见它。

Host 侧只需一个 registry：`name → 某个能打三次 I/O 的 endpoint`。endpoint 内部是类、子进程还是 URL，registry 不关心。

```
YamlCommandDeserializer
    ├─ name ∈ 内建 YamlFluentCommand / stringCommands  → 旧路径（不动）
    └─ name ∈ registry（来自某份 manifest）            → 调 parse 契约
           未知                                         → 现有 Invalid Command + 建议

Orchestra.executeCommand()
    ├─ 现有 when 各分支不变
    ├─ pluginCommand → 调 execute 契约
    └─ else → true                                    → 保持原 no-op
```

内建命令不迁出 `Orchestra`。旁路只服务契约命中的名字。

### 4.3 接到现有链路上，且不改变旧逻辑

- `YamlFluentCommand._toCommands()`、内建 `MaestroCommand` 字段、`executeCommand()` 现有分支：不改行为
- 插件名不得覆盖 `tapOn` / `swipe` 等内建 key
- `evaluateScripts`、optional、label、sourceInfo 仍由 Orchestra 处理；对插件而言，求值发生在 **调用 execute 之前**，送进契约的 `payload` 已是求值后的 JSON
- 不开放未在 manifest 声明的设备能力

现有测试、云端、MCP `run` 对内建命令的行为不变。

### 4.4 和工作区脚本的关系

`evalScript` / `runScript` 是「跑一段 JS」，不是插件：

- 不能注册新 YAML 关键字
- 不出现在未知命令建议里
- 没有独立的 parse 输出，不能作为一等 `pluginCommand` 存云端

插件契约把「一段实现」升级成「有名字、有 schema、有规范化 I/O 的命令」。脚本可以是某种适配器背后的实现，但用户 YAML 看到的是命令名，不是 `runScript: foo.js`。

### 4.5 安全与边界（约束 I/O，不约束语言）

限制的是 **数据面和能力面**，不是实现语言：

- 工作区 / CLI 只声明 endpoint；命令名来自 `manifest`，不写死在配置里
- execute 超时；stdout / HTTP body 必须是契约 JSON，其它输出进 log，不进协议
- 只提供 manifest 声明的 capabilities
- 云端若要执行，环境里必须有对应 endpoint；没有实现时仍能反序列化 `pluginCommand`（显示 `name` + `description`）

---

## 5. 落地状态

**已实现（Host 旁路 + 语言无关传输）**

- 契约方法：`manifest` / `parse` / `execute`（JSON-RPC 2.0，一行一条）
- 发现：`config.yaml` 的 `plugins:` 与环境变量 `MAESTRO_PLUGINS`；只声明 endpoint，命令名来自 `manifest`
- 适配器：stdio 子进程、HTTP POST、进程内（测试 / JVM）
- 解析与执行旁路：未知官方名才查 registry；内建 `when` 未改
- 模型：单一 `pluginCommand` 字段

用法：

```yaml
# config.yaml
plugins:
  - endpoint: ./plugins/echo_plugin.py   # 或 ["python3", "./plugins/echo_plugin.py"]
  - endpoint: http://127.0.0.1:9100
```

```yaml
# flow.yaml
appId: com.example.app
---
- customLog: hello   # 名字来自插件 manifest，不是 Maestro 源码
```

参考实现：`maestro-orchestra/src/test/resources/plugins/echo_plugin.py`

**未做**

- 按 manifest `capabilities` 向插件注入 tap/hierarchy
- 官方 Python/JS SDK 包
- 把内建命令迁出 `Orchestra`

---

## 6. 结论

1. 插件协议 = **三次 I/O**（`manifest` / `parse` / `execute`）的数据形状和语义。语言和实现方式不在协议里。
2. 官方之外的命令：host **不扫实现文件**；只对声明过的 endpoint 调 `manifest`，用返回的 `name` 建 registry。
3. Host 用 registry 旁路接入；**内建 `when` / `YamlFluentCommand` / `MaestroCommand` 字段保持不动**。
4. 所有实现（Kotlin 类、JS、Python、二进制、HTTP）都是适配器，对 Orchestra 等价。
5. 现有 `runScript` 不是插件；插件的价值是新的 YAML 关键字 + 规范化的 parse/execute 输出。
6. 云端只多一个稳定的 `pluginCommand` 字段，避免社区命令膨胀 models 模块。
)
</parameter>
</invoke>
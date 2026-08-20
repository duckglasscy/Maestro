# Custom Command Flow

自定义命令（插件命令）让 YAML 里出现官方指令之外的关键字。Maestro **不规定实现语言**，只约定三次 I/O。官方命令链路见 [OffcialCmmandFlow.md](OffcialCmmandFlow.md)。

---

## 1. 调用链

```
maestro test / Record / MCP run
        │
        ▼
WorkspaceExecutionPlanner.plan()
        │  读 config.yaml 的 plugins:  + 环境变量 MAESTRO_PLUGINS
        ▼
PluginDiscovery.load()
        │  对每个 endpoint：open → manifest()
        ▼
CommandRegistry          name → endpoint
        │
        ▼
YamlCommandReader.readCommands()
        │
        ▼
YamlCommandDeserializer
        │  1. 官方 stringCommands / objectCommands ？ → 旧路径
        │  2. registry.find(name) ？                 → YamlPluginCommand
        │  3. 否则 Invalid Command
        ▼
YamlFluentCommand.toPluginCommand()
        │  endpoint.parse(name, yaml 值)
        ▼
MaestroCommand(pluginCommand = PluginCommand(name, payload, …))
        │
        ▼
Orchestra.executeCommands()
        │  evaluateScripts(jsEngine)   // payload 里的 ${…}
        │  executeCommand()
        ▼
is PluginCommand → Orchestra.pluginCommand()
        │  endpoint.execute(name, payload, env, output)
        ▼
写回 jsEngine.putEnv(output) ；mutating 决定是否算设备交互
```

关键代码：

| 步骤 | 位置 |
|------|------|
| 加载 endpoint、调 `manifest` | `PluginDiscovery` ← `WorkspaceExecutionPlanner.installPlugins()` |
| YAML 名字分流 | `MaestroFlowParser.YamlCommandDeserializer` |
| 调 `parse` | `YamlFluentCommand.toPluginCommand()` |
| 存模型 | `PluginCommand` / `MaestroCommand.pluginCommand` |
| 调 `execute` | `Orchestra.pluginCommand()` |
| 传输 | `StdioPluginEndpoint`（stdin/stdout 一行 JSON）或 `HttpPluginEndpoint`（POST JSON-RPC） |

---

## 2. 实现原理

### 2.1 契约，不是语言

插件是黑盒：能完成下面三次 JSON 交换即可。Kotlin 接口、Python 脚本、HTTP 服务都是适配器。

传输：JSON-RPC 2.0，**一行一个 JSON 对象**（stdio）或一次 HTTP POST 一个 JSON 对象。

方法名：`manifest` / `parse` / `execute`。

Host 请求：

```json
{"jsonrpc":"2.0","id":1,"method":"manifest","params":{}}
```

插件成功响应：

```json
{"jsonrpc":"2.0","id":1,"result":{ ... }}
```

失败：

```json
{"jsonrpc":"2.0","id":1,"error":{"code":-32000,"message":"..."}}
```

stderr 只进 Maestro 日志，不能混进 stdout，否则会破坏协议。

完整字段与约束写在参考实现头部：`maestro-orchestra/src/test/resources/plugins/echo_plugin.py`。下面是 Host 强制执行的规范摘要。

### 2.2 约束规范

传输：

- 必须是 JSON-RPC 2.0；stdio 为一行一个 JSON 对象（不要 LSP 的 Content-Length）。
- **stdout 只能写协议 JSON + 换行**，写完立刻 flush。print / logging 默认打 stdout 会拆掉会话。
- 调试、traceback 只走 stderr。
- 进程要常驻，同一 stdin 上接收多次 `manifest` / `parse` / `execute`。stdin EOF 后退出码 0。
- 响应必须带回请求的 `id`。未知 `method` 用 `error` 对象，不要让进程崩溃。
- 不要在 JSON 对象内部插入换行（不要 pretty-print）。

命令名：

- `name` 非空；禁止与官方 YAML 关键字冲突（`tapOn`、`swipe`、`launchApp`、…），加载期失败。
- 两个 endpoint 返回同一个 `name` → 加载失败。
- 发现只来自 `config.yaml` 的 `plugins:` 和 `MAESTRO_PLUGINS`，不按扩展名扫盘。
- `commands` 为空 → Host 拒绝该 endpoint。

数据：

- Host **不解释** `payload` 内部结构，只对其中的字符串做 `${…}` 插值后原样交给 `execute`。
- `parse` / `execute` 的业务失败走 result 里的 `error: {message, code?}`，或 JSON-RPC 层 `error`。
- `execute.output` 的 key/value 必须是字符串，Host 用 `putEnv` 写回。
- `mutating: true` 才算设备交互；本参考插件只打日志，必须为 `false`。
- 不要私自调 adb / simctl 充当 tap/swipe；设备 API 尚未注入本协议。

`allowBare`：

- 日常写法和 `tapOn` 一样，不依赖这项：
  `- customLog: abc` 或 `- customLog:` 下面缩进字段。
- `true`：额外允许无值的 `- customLog`。
- `false`：无值写法报 Missing Command Options。

### 2.3 三次 I/O

#### `manifest` — 发现命令名

Host 启动时对每个声明过的 endpoint 调一次。返回的 `name` 才能出现在 YAML 里。

| 字段 | 含义 |
|------|------|
| `commands[].name` | YAML top-level key，如 `customLog` |
| `commands[].allowBare` | 是否允许 `- customLog` 无参数 |
| `commands[].inputSchema` | 可选，描述 YAML 值形状 |
| `commands[].capabilities` | 声明需要 env / output 等（当前 host 总会带上 env/output；设备 API 尚未注入） |

#### `parse` — YAML → payload

解析 flow 时调用。Host 不解释 payload 内部结构。

输入：`name`、`value`（YAML 转成的 JSON 值，bare 命令为 `null`）、`source`（文件路径、行号）。

输出：`payload`、`description`、`optional`、`label`；或 `error`。

云端 / 序列化只存：

```json
{
  "pluginCommand": {
    "name": "customLog",
    "payload": "hello",
    "pluginDescription": "customLog",
    "optional": false
  }
}
```

#### `execute` — 真正做事

跑 flow 时调用。此时 payload 已经过 `${…}` JS 求值。

输入：`name`、`payload`、`env`、`output`。

输出：`mutating`（是否改了设备）、`output`（写回 flow 环境变量）、`logs`；或 `error`。

Orchestra 生命周期（pause / optional / insight）仍由 host 处理。插件只回答做完没有、改没改设备、要不要写变量。

### 2.4 发现：只问 endpoint

不按 `.py` / `.js` / `.jar` 扫描。配置只提供「去哪问」：

```yaml
# config.yaml 或 config.yml
plugins:
  - endpoint: ./plugins/echo_plugin.py
  - endpoint:
      - python3
      - ./plugins/echo_plugin.py
  - endpoint: http://127.0.0.1:9100
```

环境变量（逗号分隔，追加到上面的列表）：

```bash
export MAESTRO_PLUGINS=./plugins/echo_plugin.py,http://127.0.0.1:9100
```

规则：

- `http://` / `https://` 且只有一个 token → HTTP 适配器
- 其它 → stdio：spawn argv，工作目录为 workspace 根
- 相对路径若在 workspace 下存在，会解析成绝对路径；`python3`、`-m` 原样保留
- 官方名永远优先；两个 endpoint 交出同一 `name` → 加载失败
- 插件不得注册 `tapOn` / `swipe` 等内建名

### 2.5 旁路，不改官方逻辑

```
Deserializer
  ├─ 官方命令 → YamlFluentCommand 原字段 → 原 _toCommands / Orchestra when
  └─ registry 命中 → _plugin → parse → PluginCommand → Orchestra.pluginCommand
```

内建 `when` 分支保持不动。未知名字的建议列表会带上 registry 里的插件名。

---

## 3. 调用 Demo

下面用仓库里的参考插件跑通一条自定义命令。脚本：`maestro-orchestra/src/test/resources/plugins/echo_plugin.py`。

### 3.1 工作区

```
my-workspace/
  config.yaml
  flow.yaml
  plugins/
    echo_plugin.py      # 从仓库拷贝，保持可执行或用 python3 调用
```

`config.yaml`：

```yaml
plugins:
  - endpoint:
      - python3
      - ./plugins/echo_plugin.py
```

`flow.yaml`：

```yaml
appId: com.example.app
---
- launchApp
- customLog:
    name: hello
    age: 10
- customLog: abc
```

和官方命令同一套写法：冒号后面可以是标量，也可以是缩进的对象。

运行：

```bash
maestro test flow.yaml
```

Planner 会先 `manifest`，YAML 里的 `customLog` 才能过解析；执行时各调一次 `execute`。日志里会出现 `[plugin:customLog] customLog: …`，环境变量 `PLUGIN_RAN=1` 被写回 JS engine。

### 3.2 插件进程实际看到的 RPC

Host → 插件（启动后第一行）：

```json
{"jsonrpc":"2.0","id":1,"method":"manifest","params":{}}
```

插件 → Host：

```json
{"jsonrpc":"2.0","id":1,"result":{"commands":[{"name":"customLog","allowBare":true,"capabilities":["env","output"]}]}}
```

解析 `- customLog: abc` 时，`value` 是标量：

```json
{"jsonrpc":"2.0","id":2,"method":"parse","params":{"name":"customLog","value":"abc","source":{"path":"/abs/flow.yaml","startLine":8}}}
```

解析带字段的写法时，`value` 是对象：

```yaml
- customLog:
    name: hello
    age: 10
```

```json
{"jsonrpc":"2.0","id":3,"method":"parse","params":{"name":"customLog","value":{"name":"hello","age":10},"source":{"path":"/abs/flow.yaml","startLine":5}}}
```

`parse` 把 `value` 原样放进 `payload`。执行对象写法时：

```json
{"jsonrpc":"2.0","id":4,"method":"execute","params":{"name":"customLog","payload":{"name":"hello","age":10},"env":{},"output":{}}}
```

```json
{"jsonrpc":"2.0","id":4,"result":{"mutating":false,"output":{"PLUGIN_RAN":"1"},"logs":["customLog: {\"name\":\"hello\",\"age\":10}"]}}
```

进程在整个 test session 内保持存活，后续命令复用同一条 stdio。

### 3.3 Python 最小实现

完整文件见 `echo_plugin.py`。契约就是三个函数；JSON-RPC 循环只负责把 `method` 调到对应函数。

```python
def manifest(params):
    return {"commands": [{"name": "customLog", "allowBare": True}]}

def parse(params):
    return {"payload": params.get("value"), "description": "customLog"}

def execute(params):
    return {"mutating": False, "logs": [f"customLog: {params.get('payload')}"]}
```

其它语言同样：实现这三个操作；传输层把 JSON-RPC 的 `method` 映射过去。

### 3.4 runPyScript：runScript 的 Python 等价示例

仓库里提供了可运行的 `runPyScript` 插件，行为对齐官方 `runScript`：

| | runScript | runPyScript |
|--|-----------|-------------|
| YAML 关键字 | `runScript` | `runPyScript`（来自插件 manifest） |
| 脚本文件 | `.js` | `.py` |
| 额外入参 | `env:` | `env:` |
| Host 注入 | JS 全局 env + `output` / `http` / `faker` / `maestro` | `execute.env` + `execute.output`（JS 引擎快照） |
| 写回 flow | 脚本改 `output.xxx` | 脚本改 `output['xxx']`，Host 经 `jsOutput` 写回 |
| 后续引用 | `${output.sum}` | `${output.sum}` |

文件：

- 插件：`maestro-orchestra/src/test/resources/plugins/run_py_script_plugin.py`
- 示例脚本：`maestro-orchestra/src/test/resources/plugins/scripts/calc_sum.py`、`calc_conditional.py`

工作区：

```
my-workspace/
  config.yaml
  flow.yaml
  plugins/
    run_py_script_plugin.py
  scripts/
    calc_sum.py
```

`config.yaml`：

```yaml
plugins:
  - endpoint:
      - python3
      - ./plugins/run_py_script_plugin.py
```

`flow.yaml`：

```yaml
appId: com.example.app
---
- evalScript: ${output.before = 'unset'}

- runPyScript: scripts/calc_sum.py

- runPyScript:
    file: scripts/calc_sum.py
    env:
      a: "10"
      b: "32"

- assertTrue: ${output.sum == '42'}

- runPyScript:
    file: scripts/calc_conditional.py
    env:
      THIS_THING: "six"
- assertTrue: ${output.something == 'foo'}
```

`scripts/calc_sum.py`（与 runScript 一样读写 `output` / `env`）：

```python
a = int(env.get("a", "0"))
b = int(env.get("b", "0"))
output["sum"] = str(a + b)
output["message"] = f"Hello, {env.get('USER', 'world')}! sum={a + b}"
```

`env` 里的键也会作为全局变量注入（例如 `payload.env` 里的 `THIS_THING` 可直接当变量用）；未传入的键请用 `env.get(...)`，Python 没有 JS 的 `undefined`。

execute 时 Host 传入（payload 已做 `${…}` 求值）：

```json
{
  "name": "runPyScript",
  "payload": {"file": "/abs/scripts/calc_sum.py", "env": {"a": "10", "b": "32"}},
  "env": {"USER": "maestro", "MAESTRO_ARTIFACTS_DIR": "..."},
  "output": {"before": "unset"}
}
```

插件返回：

```json
{
  "mutating": false,
  "jsOutput": {"sum": "42", "message": "Hello, maestro! sum=42"},
  "logs": ["runPyScript: /abs/scripts/calc_sum.py"]
}
```

Host 把 `jsOutput` 写入 JS 引擎的 `output` 对象（与 `runScript` 相同），把 `output` 字段（若存在）写入 env 变量。

### 3.5 HTTP 插件

`endpoint: http://127.0.0.1:9100` 时，Host 对同一 URL 做 POST，body 仍是上面的 JSON-RPC 对象，响应 body 仍是 JSON-RPC result。适合已经在跑的内部服务。

### 3.6 进程内（测试 / JVM）

不走子进程，直接实现三次函数。测试里的写法：

```kotlin
val endpoint = InProcessPluginEndpoint(
    onManifest = {
        PluginManifest(commands = listOf(PluginCommandManifest(name = "customLog", allowBare = true)))
    },
    onExecute = { request ->
        ExecuteResult(mutating = false, logs = listOf("got ${request.payload}"))
    },
)
val registry = CommandRegistry()
endpoint.manifest().commands.forEach {
    registry.register(it, endpoint, officialYamlCommandNames())
}
CommandRegistry.install(registry)
```

这只是 host 适配器，插件作者不必写 Kotlin。

---

## 4. 尚未接入

- 按 `capabilities` 向插件注入 tap / hierarchy 等设备 API
- 官方语言 SDK（有 JSON-RPC 即可，SDK 只是帮发这三份 JSON）
- 云端镜像里自动带上用户的 endpoint；现在只能保证 `pluginCommand` JSON 能序列化

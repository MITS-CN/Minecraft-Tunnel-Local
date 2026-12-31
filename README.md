# NekoProxy

**NekoProxy** 是一个使用 Rust 编写、以 [ViaProxy](https://github.com/ViaVersion/ViaProxy) 为协议转换核心的 Minecraft Java Edition TCP 代理。项目将轻量级连接转发、连接状态跟踪与流量统计交给 Rust 处理，并通过 ViaProxy / ViaVersion 的协议管线兼容不同 Minecraft 客户端版本；同时提供代理层管理命令、SQLite 封禁名单和聊天消息注入插件。

> 项目仍在持续开发中。Minecraft 协议兼容性取决于所使用的 ViaProxy 版本及其协议支持范围。

## 功能

- **Rust TCP 代理入口**：默认监听 `0.0.0.0:25565`，接收 Minecraft Java Edition 客户端连接。
- **ViaProxy 协议转换**：由独立 Java 子进程处理实际的 Minecraft 协议转换与后端连接。
- **自定义后端**：可指定目标服务器地址和端口；默认目标为项目配置的时光墟服务器。
- **代理层管理命令**：支持 `say`、`tell`、`kick`、`ban`、`unban`、`banlist`、`list`、`op` 和 `deop`，不依赖后端 RCON 或服务端管理插件。
- **SQLite 封禁名单**：在 `plugins/NekoGate/bans.sqlite3` 保存玩家名、可用时的 UUID、封禁原因、操作者和时间；玩家连接后由 ViaProxy 插件检查封禁状态，并断开已封禁玩家。
- **玩家活动审计日志（默认关闭）**：可通过 `plugins/NekoGate/config.properties` 开关，按需记录玩家聊天、玩家指令、上下线时间及游戏内坐标/维度；日志以 JSON Lines 格式持续追加到 `plugins/NekoGate/player-activity.jsonl`，不会覆盖旧记录。
- **聊天消息注入**：自动构建并安装 ViaProxy 插件，通过 ViaVersion 转换管线按目标玩家客户端协议发送系统聊天消息。
- **连接状态跟踪**：跟踪连接数、玩家状态以及握手、登录和配置阶段。
- **流量统计**：统计上行、下行和总流量，并定期输出报告。
- **可配置 MOTD 与 LAN 发现**：支持自定义局域网广播 MOTD、指定广播网卡或关闭广播。
- **可配置日志**：支持调整日志等级，并将日志写入 `Log/proxy.log`。

## 工作方式

```text
Minecraft 客户端
       |
       | TCP（默认 :25565；可选第二入口需显式启用）
       v
   NekoProxy（Rust）
       |
       | 本机 TCP（默认 127.0.0.1:25568）
       v
 ViaProxy（Java / ViaVersion）
       |
       | Minecraft 协议转换与转发
       v
   目标 Minecraft 服务器

NekoProxy Rust  <---- 本机 IPC（Windows Named Pipe / Unix Domain Socket） ----> ViaProxy 管理插件
                                                   |
                                                   +---- SQLite 封禁数据库
```

Rust 代理负责接入客户端、跟踪连接状态和统计流量；ViaProxy 负责协议转换及后端连接。Rust 接入层最多保留 256 条活动连接；每个代理工作线程的栈限制为 512 KiB；握手读取超时为 5 秒，登录后的空闲读取超时为 180 秒，阻塞写入超时为 30 秒。ViaProxy 管理插件通过本机 IPC 接收 Rust 控制台的 JSON 命令，直接管理 ViaProxy 玩家会话；Windows 使用 Named Pipe，Linux/macOS 使用 Unix Domain Socket。该 IPC 只承载管理/API 控制消息，Minecraft 客户端与 ViaProxy、ViaProxy 与后端之间的游戏数据仍走原有 TCP。消息包仍经 ViaVersion 转换。封禁数据由插件写入 SQLite，并在玩家登录时检查。

## 环境要求

- **Rust 工具链**：安装稳定版 Rust（包含 Cargo）。
- **Java**：基础 NekoProxy / NekoGate 功能需要 JDK 21 或更高版本：NekoGate 必需的 PlayerKernel ViaProxy 插件使用 Java 21 工具链构建并运行（NekoGate 插件本身仍以 Java 17 为目标）。只有选择安装独立的 Login-Hall 大厅插件时，才需要 Java 25 或更高版本。
- **ViaProxy**：启动时自动从官方 GitHub Releases 下载最新稳定版（编译 API 基线为 3.5.1），并检查更新；仓库不存储 ViaProxy 成品 JAR。首次启动需要访问 GitHub Releases。
- **Gradle 构建环境**：首次启动时，项目会调用 `scripts/build-viaproxy-plugin.ps1`（Windows）或 `scripts/build-viaproxy-plugin.sh`（Linux / macOS）自动构建 NekoGate 插件；该步骤不会构建 PlayerKernel，且构建脚本会自动下载 Gradle，无需预装。
- **PlayerKernel**：NekoGate 运行时依赖 PlayerKernel ViaProxy 插件（`PlayerKernel-ViaProxy-0.1.0-SNAPSHOT.jar`），共享命令运行时现已内置于 PlayerKernel。必须先按下方步骤构建并将该 JAR 安装到 ViaProxy 的 `plugins/` 目录，再安装 NekoGate 插件；不再单独安装 `ViaProxy-CommandAPI`。

## 快速开始

### 1. 获取项目

```powershell
git clone https://github.com/MITS-CN/Minecraft-Tunnel-Local.git
cd Minecraft-Tunnel-Local
```

### 2. 准备 PlayerKernel

NekoGate 依赖 PlayerKernel 及其内置的共享命令运行时，不再依赖独立的 ViaProxy-CommandAPI 插件。PlayerKernel 适配器需要用运行时使用的 `ViaProxy.jar` 构建；请先准备官方 ViaProxy 运行时 JAR（编译基线为官方 3.5.1，例如放在当前项目根目录并命名为 `ViaProxy.jar`）。如果本地还没有该 JAR，NekoProxy 首次启动时会先下载/更新它，再尝试构建 NekoGate；在 PlayerKernel 适配器就绪之前，后一步会给出缺少 JAR 的提示。

在项目同级目录克隆 XD1137/PlayerKernel，并先构建其 ViaProxy 适配器：

```sh
git clone https://github.com/XD1137/PlayerKernel.git ../PlayerKernel
gradle -p ../PlayerKernel -PviaProxyJar="$(pwd)/ViaProxy.jar" :viaproxy-adapter:build
mkdir -p plugins
cp ../PlayerKernel/viaproxy-adapter/build/libs/PlayerKernel-ViaProxy-0.1.0-SNAPSHOT.jar plugins/
```

Windows PowerShell（`-PviaProxyJar` 使用 `ViaProxy.jar` 的绝对路径）：

```powershell
git clone https://github.com/XD1137/PlayerKernel.git ..\PlayerKernel
gradle -p ..\PlayerKernel -PviaProxyJar="$((Resolve-Path .\ViaProxy.jar).Path)" :viaproxy-adapter:build
New-Item -ItemType Directory -Force .\plugins | Out-Null
Copy-Item ..\PlayerKernel\viaproxy-adapter\build\libs\PlayerKernel-ViaProxy-0.1.0-SNAPSHOT.jar .\plugins\
```

构建 PlayerKernel 适配器需要 JDK 21 工具链。PlayerKernel 中集成共享命令运行时的改动必须位于你检出的分支上，并已生成上述 `PlayerKernel-ViaProxy-0.1.0-SNAPSHOT.jar`。本仓库的 CI 工作流检出 `XD1137/PlayerKernel` 的 `main` 分支并使用相同的 `-PviaProxyJar` 构建参数；只有这些改动进入该分支后，远端 CI 才能成功构建 NekoGate。NekoGate 插件构建通过 Gradle 属性 `playerKernelJar` 读取该 JAR（默认相对于 `viaproxy-plugin` 为 `../../PlayerKernel/viaproxy-adapter/build/libs/PlayerKernel-ViaProxy-0.1.0-SNAPSHOT.jar`），缺失时会直接报告构建前准备错误。

### 3. 构建

```sh
cargo build --release
```

首次启动时会按需构建并安装 NekoGate 插件；这一步不会替代前面单独构建和安装 PlayerKernel 适配器。

### 4. 启动

```sh
cargo run --release -- --target 127.0.0.1:25570
```

启动时先检查并更新 ViaProxy 官方最新稳定 Release（编译 API 固定为 3.5.1），再构建 NekoGate 插件并复制到 `plugins/`，最后启动 ViaProxy。下载前会校验 GitHub Release 提供的 SHA-256、文件大小和 JAR 主类；更新前备份旧 JAR，更新失败时保留旧版本。首次启动如果下载失败且没有可用 JAR，程序会停止并报告错误。必须将 `--target` 替换为真实后端地址；如果后端与代理运行在同一台机器，后端端口不能与代理公开监听端口冲突。PlayerKernel 是必需的运行时依赖（其 ViaProxy 插件提供内置的共享命令运行时），必须先完成构建并将 `PlayerKernel-ViaProxy-0.1.0-SNAPSHOT.jar` 放入 `plugins/`；不再单独安装 ViaProxy-CommandAPI。

如需禁用自动更新，可设置环境变量 `NEKOGATE_DISABLE_VIAPROXY_AUTO_UPDATE=1`；禁用时必须已有运行目录下的 `ViaProxy.jar`。运行时 JAR、更新状态文件和备份均为本地文件，不会提交到 Git。

如果希望直接运行编译后的程序：

```powershell
cargo build --release
.\\target\\release\\rust-proxy.exe
```

Linux / macOS 可运行：

```sh
cargo build --release
./target/release/rust-proxy
```

## 命令行参数

| 参数 | 默认值 | 说明 |
| --- | --- | --- |
| `--listen` | `0.0.0.0:25565` | NekoProxy 对 Minecraft 客户端开放的主监听地址 |
| `--game-listen` | `0.0.0.0:25566` | 第二个游戏入口；默认启用，可自定义监听地址 |
| `--no-game-listen` | 关闭第二入口 | 禁用默认的第二个游戏监听，适用于单公网端口部署 |
| `--target` | 必须指定 | 后端 Minecraft 服务器地址；不再提供隐式默认值，以免与代理监听端口冲突或回连自身 |
| `--motd` | 通用 NekoProxy MOTD | 局域网发现广播使用的 MOTD |
| `--lan-ip` | 未指定 | 指定用于 UDP 局域网发现的本机 IP |
| `--no-broadcast` | 关闭 | 禁用 UDP 局域网发现广播 |
| `--log-level` | `INFO` | 日志等级 |
| `--viaproxy-port` | `25568` | Rust 与 ViaProxy 之间的本机监听端口 |
| `--force-transfer [true|false]` | `true` | 是否将客户端 Transfer Intent 3 改写为普通 Login Intent 2 |
| `--no-force-transfer` | — | 关闭强制转服，Transfer Intent 3 原样转发 |

也可以将后端地址作为位置参数传入：

```sh
cargo run --release -- play.example.com:25565
```

示例：更改客户端主监听端口、后端地址和 MOTD：

```sh
cargo run --release -- --listen 0.0.0.0:25566 --target play.example.com:25565 --motd "My Minecraft Server"
```

强制转服默认开启，以保持旧版本行为。需要让 ViaProxy 原样处理 Transfer Intent 3 时，可关闭此选项：

```powershell
target\\release\\rust-proxy.exe --target 127.0.0.1:25565 --no-force-transfer
```

也可以显式指定 `--force-transfer true` 或 `--force-transfer false`。

示例：指定 LAN 广播网卡并调整日志等级：

```sh
cargo run --release -- --lan-ip 192.168.1.10 --log-level DEBUG
```

关闭 LAN 发现：

```sh
cargo run --release -- --no-broadcast
```

## 控制台命令

Rust 始终提供标准输入控制台。可选 TCP 控制台仅在设置有效的 `NEKOGATE_CONSOLE_TOKEN`（至少 32 字节）时监听 `127.0.0.1:25625`；连接后必须先将令牌作为第一行发送，认证成功后才能执行管理命令。未配置令牌时，TCP 端口不会打开，标准输入控制台不受影响。TCP 客户端最多同时连接 8 个，认证阶段 10 秒超时，命令行长度限制为 4096 字节。

启动示例：

```sh
export NEKOGATE_CONSOLE_TOKEN="$(openssl rand -hex 32)"
cargo run --release
```

Windows PowerShell：

```powershell
$bytes = New-Object byte[] 32
$rng = [Security.Cryptography.RandomNumberGenerator]::Create()
$rng.GetBytes($bytes)
$env:NEKOGATE_CONSOLE_TOKEN = [BitConverter]::ToString($bytes).Replace('-', '')
cargo run --release
```

将同一个令牌配置到需要连接 TCP 控制台的本机管理客户端。不要把令牌提交到仓库、写入公开日志或分享给不可信进程。管理操作通过本机 IPC 转发给 ViaProxy 插件，不需要连接后端 RCON。

| 命令 | 别名 | 用法与说明 |
| --- | --- | --- |
| `help` | — | 显示命令帮助 |
| `list` | — | 查看 ViaProxy 当前在线玩家 |
| `say` | — | `say <消息>`，向在线玩家广播系统消息 |
| `tell` | `msg`、`w` | `tell <玩家> <消息>`，向指定玩家发送消息 |
| `kick` | — | `kick <玩家> [原因]`，断开指定玩家连接 |
| `ban` | — | `ban <玩家> [原因]`，写入 SQLite 封禁名单，并断开在线玩家 |
| `unban` | — | `unban <玩家名或 UUID>`，移除封禁记录 |
| `banlist` | — | 查看 SQLite 中保存的封禁记录 |
| `op` | — | `op <玩家名或 UUID>`，授予玩家全部 NekoGate 扩展权限（仅控制台） |
| `deop` | — | `deop <玩家名或 UUID>`，撤销玩家全部 NekoGate 扩展权限（仅控制台） |
| `quit` | `exit` | 关闭代理 |

示例：

```text
say 欢迎来到时光墟！
tell Steve 欢迎回来
kick Steve 请先阅读服务器规则
ban Alex 多次恶意破坏
banlist
unban Alex
op Steve
deop Steve
list
help
```

封禁数据库默认保存在 `plugins/NekoGate/bans.sqlite3`。请定期备份该文件；删除它会丢失本地封禁记录。封禁检查由 ViaProxy 插件执行，命令和封禁数据都不依赖后端服务器的 RCON。

`op` / `deop` 只存在于 Rust 标准输入控制台和启用了令牌认证的本机 TCP 控制台（`127.0.0.1:25625`），不会注册为游戏内命令。OP 状态写入 `plugins/NekoGate/permissions.properties`，执行后立即生效并在重启后保留；默认没有任何玩家获得扩展权限。

## NekoGate 独立账号认证

NekoGate 的 `/ng` 命令树和 NekoGate 扩展命令注册现在统一使用 PlayerKernel 内置的共享命令运行时（`dev.xd1137.playerkernel.viaproxy.command`）。`/ng register`、`/ng login` 等认证命令仍由 NekoGate 的连接级认证处理器执行；`/ng start` 和 `/ng exit` 继续交给可选的 Login-Hall 连接处理器，避免大厅切换被 API 截断。扩展注册的独立根命令则由共享 API 负责命令树、权限过滤、执行和 Tab 补全。

NekoGate 提供一套只运行在 ViaProxy 插件内的独立账号系统，与后端 Minecraft 登录、AuthMe 或其他服务端登录插件互不干扰。它不控制玩家能否进入服务器，只用于验证 NekoGate 自己的扩展命令/API 权限。服务器原有的 `/login`、`/register` 等命令仍会正常转发给后端。

玩家账号名由玩家自行选择，不绑定 Minecraft UUID，也不要求与游戏昵称相同。可用命令：

| 命令 | 用法 |
| --- | --- |
| 注册 | `/ng register <账号> <密码> <确认密码>` |
| 登录 | `/ng login <账号> <密码>` |
| 登出 | `/ng logout` |
| 修改密码 | `/ng changepassword <旧密码> <新密码>` |
| 查看状态 | `/ng status` |

账号名长度为 3–32 位，只允许英文字母、数字和下划线；密码默认至少 10 位，最多 128 位。密码参数如需包含空格，请用引号括起。NekoGate 密码必须与后端 AuthMe/服务器密码分开。

账号保存在独立的 `plugins/NekoGate/auth.sqlite3`，与封禁数据库 `bans.sqlite3` 分离。密码使用 Argon2id（每个账号独立随机盐）哈希，不保存明文；SQL 全部使用参数化语句。连续登录失败会触发逐步延长的临时锁定，同一连接的认证命令也有速率限制。会话绑定到单次 ViaProxy 连接，断开连接或执行 `/ng logout` 后立即失效；同一账号不能同时在多个连接登录。

首次启动会自动生成 `plugins/NekoGate/auth.properties`，可调整以下安全参数：

```properties
password.minLength=10
password.maxLength=128
login.maxFailures=5
login.baseLockoutSeconds=60
login.maxLockoutSeconds=900
login.attemptIntervalMillis=1000
diagnostics.enabled=true
diagnostics.slowOperationMillis=25
```

认证诊断默认关闭，以避免常态输出队列、Argon2、SQLite、堆内存和 GC 指标，也不会为每条连接安装诊断数据包观察器。需要排查性能问题时，可在 `plugins/NekoGate/auth.properties` 中临时设置 `diagnostics.enabled=true`；排查完成后恢复为 `false`。诊断日志不会记录账号名、密码或密码哈希。

**离线模式安全提醒：** 离线服务器的 Minecraft 玩家名和 UUID 都不能证明 Mojang 账号所有权。NekoGate 因此使用独立账号名和密码验证；请不要把 NekoGate 密码复用于其他服务。

## 玩家活动日志

ViaProxy 插件首次启动时会生成 `plugins/NekoGate/config.properties`。默认配置不会记录玩家活动：

```properties
logging.enabled=false
logging.chat=true
logging.server_chat=true
logging.commands=true
logging.connections=true
logging.locations=true
```

将 `logging.enabled` 改为 `true` 并重启代理即可启用。隧道玩家自己发送的聊天、后端广播给隧道玩家的其他玩家聊天、玩家指令、上下线事件和游戏内位置可以分别控制。`logging.server_chat` 默认开启：只要至少一名隧道玩家在线，就从后端发往隧道客户端的玩家聊天数据包中记录其他玩家的消息；多名隧道玩家同时在线时会去重，避免同一条广播重复写入。后端聊天记录包含发送者 UUID、原始消息和消息时间戳。日志写入 `plugins/NekoGate/player-activity.jsonl`，每行是一条独立的 JSON 事件，采用追加写入，重启后继续累计。

上线和下线事件会尽可能包含玩家最后观测到的维度、X/Y/Z 坐标及朝向（Yaw/Pitch）；维度切换会单独生成 `dimension_change` 事件。坐标来自玩家移动数据包，初次上线位置可能要等客户端发出第一条移动数据后才可用；若协议包未提供可识别的位置或维度，相关字段会缺省，而不会伪造数据。位置日志只保存上线、下线和维度切换节点，不会把每次移动都写入文件。

**注意：** 聊天日志会保存玩家发送的原文；指令日志记录代理观察到的玩家指令，不代表后端一定执行成功。活动日志可能包含个人信息并持续增长，请告知玩家相关记录规则，并妥善限制文件访问、定期归档或清理。

## 网络与安全说明

- 默认的 Minecraft 监听地址是 `0.0.0.0:25565`，这意味着代理会接受来自所有网络接口的连接。请通过防火墙控制可访问范围。
- ViaProxy 的监听地址由 Rust 程序设置为本机回环地址，默认端口为 `25568`。
- NekoGate 与 ViaProxy 插件之间使用本机 IPC：Windows Named Pipe `\\\\.\\pipe\\nekogate-control`；Linux/macOS 使用运行目录 `plugins/NekoGate/nekogate-control.sock`。Unix socket 文件限制为当前用户读写，Windows 管道拒绝远程客户端。
- Rust TCP 管理控制台默认关闭；只有设置 `NEKOGATE_CONSOLE_TOKEN` 后才会绑定 `127.0.0.1:25625`，并要求每个客户端先认证。NekoGate IPC 不监听 TCP 端口；Windows Named Pipe DACL 限制为当前进程用户 SID，Unix socket 权限为 0600。
- ViaProxy 启动参数当前使用 `--auth-method NONE`。请确认后端服务器的在线模式、身份验证和访问控制符合你的部署需求。

## 项目结构

```text
.
├── src/                    # Rust 代理、协议处理、控制台、日志与统计
│   ├── main.rs
│   ├── proxy.rs
│   ├── viaproxy.rs
│   ├── console.rs
│   ├── lan.rs
│   ├── mc.rs
│   ├── traffic.rs
│   ├── logger.rs
│   └── util.rs
├── viaproxy-plugin/        # ViaProxy 聊天注入插件工程
├── scripts/                # 插件自动构建脚本
├── data/                   # 日志文本与界面字符等运行数据
├── plugins/                # 运行时安装的 ViaProxy 插件
├── Log/                    # 运行日志
├── Cargo.toml
└── ViaProxy.jar            # 需自行放置的 ViaProxy 程序
```

## 开发

格式检查：

```sh
cargo fmt --check
```

构建：

```sh
cargo build --release
```

运行：

```sh
cargo run --release -- --log-level DEBUG
```

## 许可证

请以仓库中的许可证文件为准。ViaProxy、ViaVersion、Minecraft 及其相关商标和项目归各自权利人所有；本项目不代表 Mojang 或 Microsoft。


## 可选 Login-Hall 内置大厅插件

登录大厅是独立的 ViaProxy 插件，源码位于 [XD1137/Login-Hall](https://github.com/XD1137/Login-Hall)，不会混入本仓库的 NekoGate 插件工程。**此功能完全可选。默认不安装 Login-Hall、也不传入 `--game-listen`，NekoProxy 只监听 `--listen`（默认 `0.0.0.0:25565`），继续按原有方式将玩家转发到正式服；不会尝试连接大厅，也不会额外绑定 `25566`。基础代理不需要 Java 25。**

需要启用大厅时，构建 Login-Hall 并将 `login-hall-plugin.jar` 放入 NekoProxy 运行目录的 `plugins/` 文件夹。安装该插件时，ViaProxy 运行环境需要 **Java 25 或更高版本**。默认启用第二个游戏入口，适用于两个公网端口均可用的部署：

```sh
cargo run --release -- --target 127.0.0.1:25565 --game-listen 0.0.0.0:25566
```

启用后：
- `25565`（默认 `--listen`）：大厅入口，由 Login-Hall 插件路由到内嵌 Minestom 世界。
- `25566`（`--game-listen`）：正式游戏入口，路由到 NekoProxy 配置的后端服务器。

两个端口都应转发到同一个 NekoProxy 实例。

如果服务商只允许开放一个公网 TCP 端口，可在 Login-Hall 的 `plugins/Login-Hall/lobby.properties` 中将 `entry.lobby-port` 和 `entry.game-port` 都设置为 `25565`，并在 NekoProxy 启动命令中添加 `--no-game-listen`。此时 `/ng start` 会复用现有大厅入口，通过握手主机名标记区分正式服连接，不需要额外开放 `25566`。

单端口启动示例：

```powershell
target\\release\\rust-proxy.exe --target backend.example.net:25565 --no-game-listen
```

### 使用 Minecraft SRV 记录

Minecraft Java 客户端首次连接时会查询 `_minecraft._tcp.<玩家输入的域名>`。若 SRV 记录指向另一个主机，客户端握手中携带的是解析后的目标主机名；Login-Hall 会沿用握手中的主机名发送 Transfer Packet，不会写死某个服务器域名。

例如（仅为格式示例）：

```dns
_minecraft._tcp.play.example.org.  300  IN  SRV  0 5 25565 edge.example.net.
edge.example.net.                  300  IN  A    203.0.113.10
```

SRV 记录中的端口用于玩家首次进入大厅。执行 `/ng start` 后，Transfer Packet 会连接同一目标主机的游戏入口端口（默认 `25566`）。因此，除 SRV 指向的大厅入口外，还必须让游戏入口 TCP 端口从公网可达，并转发到同一个 NekoProxy 实例；同时确保 Login-Hall 的 `entry.game-port` 与 NekoProxy 的 `--game-listen` 端口一致。SRV 记录本身不会开放或转发第二个端口。

如果后端与游戏入口端口冲突，请另选空闲端口，并同步修改 `--game-listen`、Login-Hall 的 `entry.game-port`、防火墙和 NAT 转发规则。这里的 `--target` 是 NekoProxy 连接的后端地址，必须填写后端实际可达的 IP 或域名，不能填写监听用的通配地址 `0.0.0.0` / `::`。

地图、出生点和插件配置请查看 Login-Hall 仓库说明。

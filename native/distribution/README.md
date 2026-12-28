# P3 Linux 隔离供包与交接演练

本目录只处理候选发布字节和本地演练状态。不访问 SSH、系统设置、旧服务、真实数据或凭据；没有实际安装、注册、启动、停止或卸载入口。本轮没有生成或交付可发布的 `dalapp-host` ELF。

## 旧链核对

- [APK 构建](../../app/build.gradle.kts#L13-L30)将旧 `distZip` 原样内嵌；[旧发行构建](../../server/build.gradle.kts#L27-L56)包含 JVM 宿主和 Linux 两架构 Go relay。不能把旧 relay 当成新宿主，也不以新清单替换旧 APK 资源。
- [管理 SSH 安装](../../core/environment/src/main/kotlin/com/henry/dalapp/env/DalappSshHost.kt#L156-L223)固定目标和暂存路径，上传、按事务激活、用业务 `ping` 核对后确认；回执不明不重放。旧 [系统脚本](../../core/environment/src/main/kotlin/com/henry/dalapp/env/DalappHostScripts.kt#L136-L241)另管用户 unit、原数据边界与回退；保留旧链，不把本演练的状态嫁接给它。
- [原受限桥](../../server/bridge/main.go#L45-L126)固定 forced command、身份头、套接字、部署锁和当前二进制，不加载业务库；[原受限凭据投影](../../server/src/main/kotlin/com/henry/dalapp/server/LinuxClientLogins.kt#L22-L95)需要独立策略确认，只发布受限命令。本目录从不读取或改写凭据，也不会把受限请求接到本机权限的 `dalapp-host request ROOT`。没有等价的候选受限来源契约之前保持未接通。

## 供包和验收

Python 工具只依赖 Python 3.10+ 标准库。[供包工具](release.py)输入是可信、私有、操作期间不被别人修改的目录中的两个真实产物：`dalapp-host-linux-amd64`、`dalapp-host-linux-arm64`。供包格式是这两个普通文件及 `manifest.json`，不使用压缩、解压或文件路径映射。校验按实际字节检查 ELF64 小端、目标机器、类型、程序头、可执行入口和段范围，拒绝已知 Android 解释器路径，但不据此证明完整 Linux ABI、动态运行依赖、构建来源或业务健康。每份文件摘要和长度由同一清单给出，验收要求显式受信的**清单 SHA-256**，需由可信签名或等价独立通道交付；不能拿未受信清单自己算出的摘要当真实性证明。路径遍历、文件/父目录链接及 Windows 重解析点、硬链接、超限、非规范 JSON、额外/错名目标、错误哈希、架构互换均不被接受。目录路径检查不声称能隔离同账户主动竞态修改；不要用公共可写目录。

未来拿到候选产物后的离线用法（POSIX shell 的 `>` 保留生成的原始字节，清单不可重编码）：

```sh
python3 -B release.py generate "$CANDIDATES" > "$OUTPUT/manifest.json"
python3 -B release.py verify "$CANDIDATES" "$OUTPUT/manifest.json" "$TRUSTED_MANIFEST_SHA256"
```

`verify` 验收两个文件；`verify_selected` 是给目标暂存使用的同一逻辑，严格核对两架构清单结构，但只打开目标文件，返回同一份已验字节。`kernel_arch` 仅映射已确认目标的系统/机器名，不执行远程识别。没有凭据要求、未知 URL 或网络兜底。

### 从现有离线工具链构建 APK 输入

[构建脚本](build_linux.py)由普通 Linux 用户（含 WSL）运行，需要**已准备好**的 Cargo vendor 目录、已安装的 Cargo/Rust（不是 rustup shim）、两套 Linux GNU `std` 目标库与 C 编译器/归档工具。脚本把所需源码和 vendor 快照到私有 `/tmp` 工作树，用 `cargo build --release --offline --locked` 分别构建 amd64/arm64；不继承用户 Cargo 配置，不获取依赖。运行名必须新建，不能覆盖或复用输出目录。

```sh
python3 -B build_linux.py "$RUN" --vendor "$EXISTING_VENDOR" --tool-bin "$INSTALLED_TOOL_BIN"
python3 -B release.py verify-assets ".candidate-$RUN/ready/apk" "$TRUSTED_MANIFEST_SHA256"
```

两个架构均成功且通过内容校验后才出现 `.candidate-$RUN/ready/`。其中 `apk/assets/dalapp-host-linux/` 是唯一供 APK 打包的输入树；`build.json` 记录输入指纹、工具链和命令，运行根另存每架构日志，失败则留失败说明而不发布 `ready/`。[`verify-assets`](release.py#L172-L181) 对照独立受信的清单摘要核对这个独立 `apk` 输入树的精确布局、架构和内容；不遍历已构建 APK、不验签、不执行二进制、不替换旧 Android 资源。本轮只为该流程运行了合成产物的 Python 测试，没有执行构建脚本的 Cargo 步骤。

## 升级、投影与卸载演练

[文件级演练](rehearsal.py)只在模块所在目录下自建带工具标记的私有临时根；可复制本目录脚本至原生文件系统上的独立临时目录运行。不接收实际 `ROOT`、外部安装路径、真实授权或执行器。每个候选分配新槽，先持久化并复验不带执行位的二进制与清单，再原子公布待处理引用。`active` 是最后确认的槽，不表示进程正在运行；遗留的未引用文件不被自动采纳或递归清理。

`Rehearsal.create()` 初始化样本根；调用者可在 `fixture-data/` 放入**合成内容**。用 `stage`、`begin` 和 `confirm` 走完首次确认后，显式 `publish_projection()` 发布初始空投影。`grant`、`revoke` 只修改 `synthetic-…` ID 台账；`publish_projection()` 将台账重建为按家、活动槽和修订绑定的惰性 JSON，写后复核，再记录确认。`projected_grants()` 只报告当前样本中可见的 ID，不是登录或授权服务。重开 `Rehearsal(root)` 只读现存事实，不自动重试或重建；历史投影和旧 ID 都不能成为新的授权来源。

| 模拟输入 | 行为 |
|---|---|
| 旧写者还在运行、来源未知或遇到旧产品冲突 | 暂存可留；拒绝切换。只有确认不存在，或本演练上个版本已确认停机，才能进入 `switching`。 |
| 同一架构、同一个家，`identify` 匹配 | 再验暂存字节，原子确认新引用，保留旧槽；新槽投影需另行确认。 |
| 先撤权，投影陈旧、缺失、内容变动、不可读，或写入结果未确认 | 持久化撤权先于投影，旧 ID 不再生效；拒绝暂存升级或推进已有暂存。没有切换在途时可显式从台账重建投影。 |
| 已切换在途，发生撤权、投影不一致、身份不符，或未确认停机/无副作用 | 保全两份引用，冻结；不自动回退、重发或恢复授权。仅确认候选停机、无新写入及外部效果且原投影仍可信，才允许放弃待处理引用回到旧槽。 |
| 无待处理事务，明确确认停机，且所有合成授权均已撤销、空投影已确认 | 移除惰性投影和活动引用；保留 `fixture-data/` 原样、已确认的家身份、旧槽和撤权记录。若移除投影后中断，旧槽引用也不能发起升级；已撤销的 ID 即使重开或同家重新装入也不可复用。 |

[用户 unit 模板](dalapp-host.service.in)是惰性文本；预览只接受语法受限的槽标识，不会写入 systemd 目录，没有自动启用段。`%h` 展开后使用独立候选位置和绝对数据根；`serve ROOT` 重开，`shutdown ROOT` 停机；不调用 `init ROOT`。首次建家只能另经明确授权使用 `init ROOT`；`identify ROOT` 应以 `{"ok":{"home":"…","protocol":1}}` 核对已知本机身份。预览可接受合成槽标识，不能证明槽已部署；演练路径与 unit 目标路径刻意不相通，亦不把 `Type=exec` 当作探活或对旧服务的互斥证明。

在已有 systemd 工具的 Linux 上，普通用户可用 `python3 -B verify_user_unit.py` 运行[静态解析检查](verify_user_unit.py)。它在 `/tmp` 创建临时 HOME 和 runtime，从固定模板渲染合成槽，调用 `systemd-analyze --user --man=no --generators=no verify`；用指向 `/usr/bin/false` 的占位链接只满足解析器的路径检查，不启动宿主、不运行用户 manager、不写任何实际 unit 位置。本轮在 WSL Ubuntu 22.04 以普通用户独立执行该检查，退出码 0；只证明系统解析器接受渲染的模板。

## 实测与缺口

### 离线输入（2026-12-28）

- 在 Windows 按 [Cargo.lock](../Cargo.lock) 的校验值逐一核对本地 92 份 `.crate` 归档，无缺失或不符。仅复制现有 sparse 索引和归档到隔离 `CARGO_HOME`，用 `cargo vendor --locked --offline --versioned-dirs` 生成[本机临时依赖树](../target/linux-vendor-c16d54c736d446089aa6e557324080ae/vendor/)，再用目录源替换 crates.io 跑 `cargo metadata --locked --offline`，解析 99 个包（含 7 个工作区成员）。缓存和 vendor 不纳入源码交付。
- 在 WSL 普通用户下用[构建脚本的快照逻辑](build_linux.py#L47-L96)从 `/mnt/d` 复制到独立 ext4 临时根，核对 92 包中 `.cargo-checksum.json` 列出的 5,983 份文件，全部相符。锁文件 SHA-256 `14d52b4b9500cc423c7cd39dbf503f62c9f95c02db4bb2b8044a1f616f6603d5`，此次 vendor 树指纹 `6270a0fe091ef6c97929f6a1c3cdf1bb11002f8823d7529d4c954d3bdd4a03cb`（包含来源文件的可执行位，换文件系统可能改变）。
- WSL Ubuntu 22.04 x86-64（UID 1000）预检缺 Cargo、rustc、本机 C 编译器、`aarch64-linux-gnu-gcc` 和 `aarch64-linux-gnu-ar`；未取得两套 Linux GNU 标准库。上述输入检查没有编译、运行或签发任何 Linux 宿主，未产生可供 Android 接收的发行清单。

### 分发演练

仅复制本目录 Python 脚本和 unit 模板到临时目录，再在各自原生文件系统上执行（WSL 不在 `/mnt/d` 上运行）：

| 环境 | 复现命令（从临时副本所在目录运行） | 结果 |
|---|---|---:|
| Windows x64，NTFS，Python 3.13.5 | `python -E -s -B -m unittest -v` | **24 通过，0 失败** |
| WSL Ubuntu-22.04，普通用户，ext4 `/tmp`，Python 3.10.12 | `python3 -E -s -B -m unittest -v` | **24 通过，0 失败** |

除原有供包、APK 资源布局、旧写者冲突、版本和身份校验外，本轮以真实样本文件测试修订和槽绑定、硬链接导致投影发布失败、过期投影重放、投影写成但未确认、在切换中撤权与冻结、卸载中断、原样保留字节、重开后旧 ID 不复活。测试二进制是不可执行的合成字节。下表是此前只读解析过的旧构建缓存（未执行、未视为新宿主）：

| 旧桥样本 | 读出的 ELF 架构 | 字节数 | SHA-256 |
|---|---|---:|---|
| `dalapp-rpc-amd64` | amd64 | 2,138,296 | `f2440bb344987122aff469931fd9de694753cf1c8d1ca661d312cfde882d1514` |
| `dalapp-rpc-arm64` | arm64 | 2,162,872 | `a679f64427049dc7fd6470eddef75c08198b27cb41466c42c1b8f547591bf63f` |

这是单写者、受信临时根的状态机。停机和外部效果由用例显式提供，测试只在真实文件上验证状态发布与中断，不模拟任意进程竞态或断电持久性；在台账提交之前失败不等于已经撤权。`held` 无自动恢复入口。Windows 不据此证明 ACL 隔离，Linux 不据此证明用户服务启动、停机或私有套接字。未验证真实候选构建与运行、systemd manager、旧服务迁入、OpenSSH/sshd 策略、真实凭据撤销或卸载、APK 内嵌或手机 SSH 旅程；未改 Rust、Android、旧栈或共享文档。

# Linux 候选宿主：供包与本机用户服务

范围是同一台 Linux 上、同一个普通账号的 `dalapp-host`。宿主只开私有 Unix 套接字。本机和手机 SSH 管理共用账号、管理锁、程序槽及用户服务。旧服务迁入和正式发布另排。

## 手机管理 VPS

[原页候选](../../docs/dev/MOBILE_UX.md#原页候选手机管理-vps)使用已核对指纹的 SSH 账号，要求 Linux、普通用户、Python 3.9 以上和可用的 systemd 用户服务。若需要退出后常驻，仍由管理员单独允许。手动目标 `vps-candidate` 将同一次通过 Linux 验收的两份程序和清单装入 APK，独立传入清单摘要。普通安卓候选不带安装包时仍可管理已接入的服务。

手机只发送当前架构的程序；[一次性管理器](phone.py)经 SSH 标准输入接收请求，不安装第二个守护进程。传输未完成时原版本不动。[切换](phone_switch.py)中断后从原页面核对并继续，升级可回退程序，保留同一个数据目录。卸载不清除身份、资料和历史程序槽。

丢失手机时，从可信的同账号登录，在候选包根执行 `python3 -E -s -B manager/hostctl.py revoke-phone` 收回当前管理授权。此授权限制 Dalapp 管理入口。拥有完整 SSH 登录权限的账号仍然可以在系统中重新授权，因此丢失 SSH 密钥或密码后也要从服务器撤销相应登录凭据。

## 开通 VPS 网页

宿主自带页面，默认关闭网页访问。要从浏览器使用，请先安装本批宿主，准备一个独占的 HTTPS 站点。证书和反向代理由服务器管理员配置，不随助手安装。转发进程须与宿主使用同一个普通账号；禁止把管理通道、整个用户目录或其他站点一起公开。只转发到手机「网页访问」显示的 `web.sock`。不要放宽目录或套接字权限。

以已具备 HTTPS 服务条件的 Caddy 为例（替换域名、账号和路径）：

```caddyfile
desk.example.com {
    reverse_proxy unix//home/alice/.local/share/dalapp-host-candidate/home/web.sock {
        header_up Host {http.request.hostport}
        header_up X-Forwarded-Proto https
    }
}
```

保留原始站点和来源、请求长度、Cookie 与页面版本头；不缓存页面或接口、不在代理记录请求正文和 Cookie、不重试写请求。请勿将明文入口标成 HTTPS。按[手机授权流程](../../docs/dev/MOBILE_UX.md#原页候选网页访问)填写同一网址后，在浏览器打开该站点根路径。站点关闭后要改用新域名，请在手机重新启用并逐台扫码。

## 获取和核对候选包

在候选分支手动触发 [Verify Dalapp](../../.github/workflows/verify.yml) 的 `linux-host` 目标，调用同一提交的 [Linux host candidate](../../.github/workflows/linux-host.yml)。只使用**同次可信运行**末尾的 `dalapp-host-linux-<提交 SHA>`，从该次运行的摘要单独取得清单 SHA-256，设为下文的 `TRUSTED_MANIFEST_SHA256`。不要把下载后自行计算的摘要当作信任依据。清单绑定两个宿主文件；管理工具、模板和收据必须来自可信的同一包，不能只凭该清单信任它们。解包到当前账号独占、无链接的目录，以下命令从包根执行。

```sh
python3 -E -s -B manager/release.py verify-assets apk "$TRUSTED_MANIFEST_SHA256" --evidence evidence
```

这一步检查 `apk/assets/dalapp-host-linux/` 内两架构的文件布局、ELF、长度与摘要，以及同一清单对应的两张完整服务验收收据。它不运行服务。

## 安装和使用

- 目标为 amd64 或 arm64 的 GNU/Linux，按 Ubuntu 24.04、systemd 254+ 用户服务设计。使用运行助手的普通账号登录，需可连接本账号的用户服务管理器。账号主目录、安装目录及服务目录的各层上级只允许该账号或系统管理员控制，不接受链接或共享写权限。管理工具仅需 Python 3.10+ 标准库。
- 运行需匹配架构的 GNU 加载器、glibc 及宿主动态库、`/proc/self/fd`、`tzdata`、启用 HTTPS 和异步 DNS 的 `libcurl.so.4`（7.80.0+，Debian/Ubuntu 的 `libcurl4` 或 `libcurl4t64`）和 `ca-certificates`（`/etc/ssl/certs/ca-certificates.crt`）。安装时执行加载器检查和宿主 `check-runtime`，不向模型供应商发请求。
- 登记命令执行另需 Linux 5.11+ 的 `close_range(CLOSE_RANGE_CLOEXEC)`、`prctl(PR_SET_PDEATHSIG)`。原件直改另需内核与目标文件系统支持 `openat2`、`O_TMPFILE`、`linkat`、`renameat2(RENAME_EXCHANGE)` 同目录原子交换和目录同步。
- 有 `~/.local/share/dalapp-server` 或旧用户服务 `dalapp-server.service` 时，安装和启用会拒绝操作。请换独立账号验证，保留原服务与数据。

**仅首次创建**：确认要建立新家时才加 `--init`。安装只落盘，随后明确启动。

```sh
python3 -E -s -B manager/hostctl.py install apk/assets/dalapp-host-linux "$TRUSTED_MANIFEST_SHA256" --init
python3 -E -s -B manager/hostctl.py check
python3 -E -s -B manager/hostctl.py start
python3 -E -s -B manager/hostctl.py status
```

返回 `ok` 表示该操作成功。启动必须真正向宿主握手，核对原家、协议、内核返回的进程号及 systemd 启动实例。状态中 `active` 表示此次是否运行，`enabled` 表示是否随用户服务启动，`linger` 表示该账号退出登录后是否允许常驻。服务异常退出后限次重启；正常停止向主进程发 SIGTERM，等待退出结果，超时或强杀不算正常停止。

**退出登录后常驻**：管理员明确同意该账号的权限后，由管理员单独运行 `loginctl enable-linger <账号>`；本工具不修改账号策略。确认已启动且健康再执行 `python3 -E -s -B manager/hostctl.py enable`。用 `status` 核对三项；`restart` 重启现有服务。

**升级或重装**：先使用原包停用并确认停止，再用新包按前文校验后执行下列安装命令，**去掉** `--init`。接着依次 `start`、`status`，按需再 `enable`。

```sh
python3 -E -s -B manager/hostctl.py disable
python3 -E -s -B manager/hostctl.py stop
python3 -E -s -B manager/hostctl.py install apk/assets/dalapp-host-linux "$TRUSTED_MANIFEST_SHA256"
```

**卸载**：`disable`、`stop` 后执行 `python3 -E -s -B manager/hostctl.py uninstall`。只移除核对过的 `~/.config/systemd/user/dalapp-host-candidate.service` 和当前槽内宿主与清单。保留 `~/.local/share/dalapp-host-candidate/` 下的 `home/`（家及凭据）、`identity.env`（预期家身份）和旧槽。重装从上面的无 `--init` 安装命令开始。卸载不更改账号常驻权限。

**管理操作失败时**：命令返回非零及 `error`、`step`、`detail`、`next`。先按 `next` 提示核对，用 `status` 查当前结果，用 `journalctl --user -u dalapp-host-candidate.service` 查看服务日志。运行依赖修好后可用 `check`，失败的服务用 `restart` 重新启动。初始化中断、身份不符、外来服务文件或停机未确认时保留现场，核对原家和执行记录；禁止重新初始化、自动回退或重发执行结果未知的任务。

## 在 VPS 本机使用助手

登录运行助手的账号，从同一个包目录执行 `python3 -E -s -B manager/hostctl.py owner <操作>`。管理器核对已安装程序、原家和服务状态，然后交给宿主。输入从标准输入读取，密钥不放在命令行或日志里。宿主返回 JSON，只有拿到 `ok` 才表示该操作成功；即便进程正常退出也要检查 `error`。命令提交成功与任务执行完成分开看。

1. **登记模型**：新装后、启动前，或用 `stop` 确认正常停机后，通过 `owner configure-service` 输入[模型配置](../resident/src/connect.rs)。`home` 使用安装回执中的标识，每次修改递增修订。需要从供应商拉模型清单才使用 `owner discover-models`，这一步会访问所配置的地址。移除用 `owner remove-service`。
2. **启动并创建助手**：执行 `start` 后，用 `owner request` 输入一份[本机请求](../resident/src/api.rs)并结束输入。例如将下方占位标识替换为 `status` 的 `home`。保存返回的完整目标，后续操作用这个目标区分同名助手。

   ```json
   {"protocol":1,"home":"原家标识","intent":{"action":"create","name":"小林"}}
   ```

3. **安排工作**：用同一请求入口查看模型与修订（`models`），选择模型（`choose`），登记私有记忆（`remember`）、技能（`save_skill`），查看项目授权（`project_permissions`）。按授权选择执行方式（`set_channel_mode`）并安排计划（`schedule`）。VPS 常驻后，关闭手机或断开管理连接不影响 VPS 领取已授权的到期工作。所用模型、工具及资料须能由 VPS 自行访问；需要审批时等主人决定。重连后通过 `plan_runs` 核对原计划结果。已发出又断线的付费请求先检查原记录，勿新建或重发。
4. **配置工具或命令**：停机后使用 `owner configure-resource` 输入[工具或命令配置](../host/src/resources.rs)，移除用 `owner remove-resource`，完成后重新 `start`。匿名网页读取只允许直连公网；模型和其他支持代理的服务使用明确配置的代理。命令仅登记该账号信任的程序、固定参数、环境、工作目录和项目。模型不能追加命令行参数；仅显式允许输入时可传已批准的文件内容。程序按该系统账号权限执行，不同主人应使用独立账号。
5. **导入外部副本或写回原件**：停机后使用 `owner import-copy` 或 `owner write-original`。先发一行[文件选择](../host/src/workspace/owner.rs)；只能选本人家目录下可见项目中的普通文件，不能选链接、可执行文件或私有配置。核对 `preview` 中的助手、方向、路径、旧版与新版，确认时在同一进程 120 秒内再发一行 `{"approve":true,"preview":"本次 confirmation 的值"}`。更换文件、过期或拒绝均需重新预览。未确认写回结果时先核对文件和摘要。处理完毕再 `start`。

需要独占数据的操作不会替主人停机。若收到 `STOP_REQUIRED`，先核对尚在运行的工作和待审批项。停机期间计划不会执行。独占的 `owner export`、`owner sample`、`owner rebuild-indexes` 也遵循同一规则。

## 离线导出与恢复演练

仅供本机主人在私人终端操作。先核对正在执行的工作，记下原家的身份。Linux 用上面的 `stop` 和 `status` 确认停机；Windows 从托盘选择「停止助手并退出」。停机期间计划暂停。手机见[备份与恢复](../../docs/dev/MOBILE_UX.md#安卓候选的设备备份与系统入口)。

Linux 在已核验的候选包根使用下列命令。Windows 在同版源码根用 `py -3 -I -B native/distribution/owner_archive.py` 替换每行开头的 `python3 -E -s -B manager/owner_archive.py`。Windows 只在这次命令行演练需要 Python 3；桌面运行不需要。

```text
python3 -E -s -B manager/owner_archive.py backup
python3 -E -s -B manager/owner_archive.py export
python3 -E -s -B manager/owner_archive.py inspect <备份文件>
python3 -E -s -B manager/owner_archive.py restore <备份文件> <不存在的新目录>
python3 -E -s -B manager/owner_archive.py export --copy <副本目录>
```

1. `backup` 备份本机整家，在隐藏输入时设置密码。把输出的加密文件另存到可信位置，单独记下来源、数量和 SHA-256，妥善保管密码。`export` 另存未加密的可读目录，确认前先选好私人环境。打开 `history.txt` 阅读，按 `FORMAT.txt` 和 `manifest.json` 核对记录及原件。检查完毕可重新启动原服务。
2. 在目标账户用 `inspect` 读回加密文件，与单独保存的记录比对。用 `restore` 指定私人目录下尚不存在的新目录，核对来源和摘要再确认。原服务已不在时，`inspect`、`restore`、`export --copy` 可在末尾加 `--program <已独立核验的同版宿主绝对路径>`，程序须适配目标系统和架构。
3. 用 `export --copy` 再读副本，核对原助手、历史顺序、待办、成品和回执。副本拥有新身份，不接管原服务；密钥、配对和执行授权需重新配置。失败或中断先核对现有目录，保留原件和原回执，必要时改用另一新目录。范围及容量见[数据与升级](../../docs/dev/ARCHITECTURE.md#数据与升级)。

旧安卓包只用主人指定的副本，在源码根以 Python 3.11+ 运行 `python -I -B tools/cutover/legacy_inventory.py <旧版ZIP副本>`。只报告包摘要、格式和分类数量；`entries_verified` 表示清单与条目相符，`requires_original_app` 由原程序处理，`blocked` 保留原件并查明原因。盘点不解包落地、不迁移，其他资料逐类按[旧数据处置表](../../docs/dev/ARCHITECTURE_AUDIT.md#数据处置)另取原件。

## 供包与验收契约

手动工作流在两种架构上各自准备固定 Rust 版本和锁定依赖，再离线运行宿主、共享库与分发契约和模板解析。每一架构从两个独立临时目录重建，汇合到同一清单，再分别在一次性云主机上用包内管理工具和实际 ELF 验收。只有一次性主机可为验收临时启用账号常驻，收尾恢复先前设置。

- 源码、锁文件、依赖树、重复构建字节、架构或清单绑定不一致，禁止交付，避免把错误程序交给用户。
- 旧写者、身份或进程不符时，拒绝替换或报告就绪，避免串家或同时写入。
- 正常停止必须确认退出；[包内管理入口](verify_live.py)在重启、崩溃自动恢复与卸载重装后必须读回原助手、私有记忆、技能和工作区文件原版本，避免串家或丢数据。
- [离线计划](../host/tests/service/connect.rs)在无客户端时仍须按计划执行，重新启动不得重复请求；凭据写入失败须保留原登记，坏凭据不得牵连其他模型，避免重复计费或泄露。
- [固定命令](../host/tests/process/approval.rs)不得被同名程序或目录替换；[外部文件](../host/tests/workspace/owner.rs)未经本次确认或写入失败时不得截断原件，避免越权或破坏用户资料。
- 一种架构缺收据、恢复未成功或清单不同，禁止生成最终候选包，避免把未验的服务当成通过。

仓库内已有可信离线工具链时，从 `native/distribution` 运行下列命令。普通 Linux 账号、全新运行名、已准备的 Cargo vendor 目录、实际安装的 Rust/Cargo 工具目录（非 rustup 代理）和两套 GNU 目标标准库、C 编译器及归档工具是前提：

```sh
python3 -E -s -B build_linux.py "$RUN" --vendor "$EXISTING_VENDOR" --tool-bin "$INSTALLED_TOOL_BIN"
```

成功后 `.candidate-$RUN/ready/` 含 `apk/`、`manager/` 和 `build.json`，尚无运行收据。工作流使用 `--native-only` 分架构原生构建，再用 `--assemble <包含 amd64 和 arm64 的目录>` 汇合。[文件演练](rehearsal.py) 的升级中断、撤权与投影仅使用合成数据，独立于实际服务。

本轮仅静态核对；双架构构建与运行、系统依赖、真实用户服务、退出登录和整机重启均待实测。云端的进程重启和常驻配置核对不能替代整机重启。

# Linux 宿主与手机管理

[同一份 Rust 宿主](../host/src/management/mod.rs)提供本机管理、手机 SSH 管理和常驻服务。常驻进程使用普通账号，只开私有 Unix 套接字；程序管理不依赖 Python，也不安装第二个守护进程。

## 手机管理 VPS

使用已核对指纹的 SSH 登录，打开该主机的管理页。手机根据目标 CPU 选择 APK 中的程序，通过[固定引导](../mobile/src/devices/host-bootstrap.sh)传输，并在运行前核对大小和摘要。管理请求和凭据经标准输入发送。已管理账号可复用独占的 `.dalapp-ssh-host` 缓存，每次先核对摘要。没有可用的 Linux 资产时无法建立管理通道。

- 普通账号使用本账号的 systemd 用户服务。若仅 `~/.local` 是该账号独占、无扩展 ACL 的 0775 目录，手机明确确认后可去掉组写权限。
- 使用 root 登录安装时，[专用服务账号](../host/src/management/account.rs)为 `dalapp-host`，主目录为 `/var/lib/dalapp-host`，禁止登录。管理员只负责创建和启动该账号；服务操作和助手均降权执行。家庭邀请、电脑中继和委托需要能被 SSH 限制登录的普通账号，禁止给访客添加 root 密钥。
- [安装与升级](../host/src/management/switch.rs)先核验新程序。传输中断不切换；切换中断时重新打开页面，继续或回退至上一个程序。两者使用同一个资料目录，不回滚聊天记录。卸载保留资料和身份。
- 丢失手机时，用可信账号执行下文的 `manage revoke-phone`。旧手机、关联访客和网页授权将失效；如连 SSH 密钥或密码也已丢失，需另行从服务器撤销它们。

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

## 获取和核对安装包

使用[同一轮云端工作流](../../.github/workflows/linux-host.yml)的 `dalapp-host-linux-<提交 SHA>`。从该次可信运行的摘要单独取得清单 SHA-256，设为 `TRUSTED_MANIFEST_SHA256`。解包到当前账号独占、无链接的目录，从包根执行。**首次运行前**必须先核对清单与程序；不要只凭包内的摘要信任程序。

```sh
SOURCE=apk/assets/dalapp-host-linux
case "$(uname -m)" in
  x86_64) CPU=amd64 ;;
  aarch64) CPU=arm64 ;;
  *) exit 1 ;;
esac
HOST="$SOURCE/dalapp-host-linux-$CPU"
printf '%s  %s\n' "$TRUSTED_MANIFEST_SHA256" "$SOURCE/manifest.json" | sha256sum -c - || exit 1
EXPECTED=$(jq -er --arg arch "$CPU" '.targets[$arch].sha256' "$SOURCE/manifest.json") || exit 1
printf '%s  %s\n' "$EXPECTED" "$HOST" | sha256sum -c - || exit 1
chmod 500 "$HOST"
```

上例使用 `jq` 读取清单。手机安装已由 APK 内的清单和引导校验处理。

## 安装和使用

- 目标为 amd64 或 arm64 的 GNU/Linux，按 Ubuntu 24.04、systemd 254+ 用户服务设计。使用运行助手的普通账号登录，需可连接本账号的用户服务管理器。账号主目录、安装目录及服务目录的各层上级只允许该账号或系统管理员控制，不接受链接或共享写权限。手机引导需要标准 shell、GNU coreutils、`mktemp` 和 SSH。
- 运行需匹配架构的 GNU 加载器、glibc 及宿主动态库、`/proc/self/fd`、`tzdata`、启用 HTTPS 和异步 DNS 的 `libcurl.so.4`（7.80.0+，Debian/Ubuntu 的 `libcurl4` 或 `libcurl4t64`）和 `ca-certificates`（`/etc/ssl/certs/ca-certificates.crt`）。安装时执行加载器检查和宿主 `check-runtime`，不向模型供应商发请求。
- 登记命令执行另需 Linux 5.11+ 的 `close_range(CLOSE_RANGE_CLOEXEC)`、`prctl(PR_SET_PDEATHSIG)`。原件直改另需内核与目标文件系统支持 `openat2`、`O_TMPFILE`、`linkat`、`renameat2(RENAME_EXCHANGE)` 同目录原子交换和目录同步。
**仅首次创建**：确认要建立新家时才加 `--init`。安装只落盘，随后明确启动。

```sh
"$HOST" manage install "$SOURCE" "$TRUSTED_MANIFEST_SHA256" --init
"$HOST" manage check
"$HOST" manage start
"$HOST" manage status
```

返回 `ok` 表示该操作成功。启动时会与宿主握手，核对原家、协议、内核返回的进程号及 systemd 启动实例。`active` 表示是否运行，`enabled` 表示是否随用户服务启动，`linger` 表示该账号退出登录后是否允许常驻。服务异常退出后限次重启；正常停止向主进程发 SIGTERM，超时或强杀不算正常停止。

**退出登录后常驻**：普通账号由管理员单独运行 `loginctl enable-linger <账号>`。确认已启动且健康后执行 `"$HOST" manage enable`。用 `status` 核对；`restart` 重启现有服务。

**升级或重装**：先使用原包停用并确认停止，再用新包按前文校验后执行安装，**去掉** `--init`。接着依次 `start`、`status`，按需再 `enable`。

```sh
"$HOST" manage disable
"$HOST" manage stop
"$HOST" manage install "$SOURCE" "$TRUSTED_MANIFEST_SHA256"
```

**卸载**：先移除中继、撤销仍在执行的委托。`disable`、`stop` 后执行 `"$HOST" manage uninstall`，只移除核对过的 `~/.config/systemd/user/dalapp-host-candidate.service` 和当前槽内宿主与清单。保留 `~/.local/share/dalapp-host-candidate/` 下的 `home/`（家及凭据）、`identity.env`（预期家身份）和旧槽。重装使用无 `--init` 的安装命令。卸载不更改账号常驻权限。

**管理操作失败时**：命令返回非零及 `error`、`step`。用 `status` 查当前结果，用 `journalctl --user -u dalapp-host-candidate.service` 查看服务日志。依赖修好后可用 `check`，失败的服务用 `restart` 启动。中断的切换可用 `resume` 继续；有前一个程序才可 `rollback`。身份不符、服务文件异常或停机未确认时保留现场，禁止重新初始化或重发结果未知的任务。

## 在 VPS 本机使用助手

登录运行助手的账号，从同一个包目录执行 `"$HOST" manage owner <操作>`。管理器核对已安装程序、原家和服务状态，然后交给宿主。输入从标准输入读取，密钥不放在命令行或日志里。宿主返回 JSON，只有拿到 `ok` 才表示该操作成功；即便进程正常退出也要检查 `error`。命令提交成功与任务执行完成分开看。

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

Linux 在已核验的包根使用下列命令。Windows 可在同版源码根用 `py -3 -I -B native/distribution/owner_archive.py` 替换命令开头的 `"$HOST" manage archive`。Windows 只在这次命令行演练需要 Python 3，桌面运行不需要。

```text
"$HOST" manage archive backup
"$HOST" manage archive export
"$HOST" manage archive inspect <备份文件>
"$HOST" manage archive restore <备份文件> <不存在的新目录>
"$HOST" manage archive export --copy <副本目录>
```

1. `backup` 备份本机整家，在隐藏输入时设置密码。把输出的加密文件另存到可信位置，单独记下来源、数量和 SHA-256，妥善保管密码。`export` 另存未加密的可读目录，确认前先选好私人环境。打开 `history.txt` 阅读，按 `FORMAT.txt` 和 `manifest.json` 核对记录及原件。检查完毕可重新启动原服务。
2. 在目标账户用 `inspect` 读回加密文件，与单独保存的记录比对。用 `restore` 指定私人目录下尚不存在的新目录，核对来源和摘要再确认。Linux 这两步只需核验过的宿主文件。
3. 用 `export --copy` 再读副本，核对原助手、历史顺序、待办、成品和回执。副本拥有新身份，不接管原服务；密钥、配对和执行授权需重新配置。失败或中断先核对现有目录，保留原件和原回执，必要时改用另一新目录。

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

成功后 `.candidate-$RUN/ready/` 含 `apk/`、`README.md` 和 `build.json`，尚无运行收据。工作流使用 `--native-only` 分架构原生构建，再用 `--assemble <包含 amd64 和 arm64 的目录>` 汇合。两侧必须使用同一份 `web/dist`。Python 用于源码仓库内的打包和验收，不进入 Linux 安装包。

[手机管理验收](verify_phone_management.py)在一次性云主机上用实际引导与发布程序，检查传输中断、权限确认、降权运行、切换中断后的继续和回退、重启后好友保留、成员限制与撤权、电脑转发密钥范围及卸载后资料保留。缺失这些检查会带来丢资料、权限泄漏或错误重发风险。真实 SSH 网络、手机和实际 VPS 仍需单独联合验收。

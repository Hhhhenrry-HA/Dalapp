# DSH v0.3.0-alpha.1 线协议笔记（历史验证）

研究日期：2026-12-12。对象：`@deepseek-ai/dsh` **0.3.0-alpha.1**（`dsh/package.json:4`）。
当前接入见[官方网页边界](DSH_REMOTE.md#现行入口与边界)。当时的源码位置：`node_modules/@deepseek-ai/`。下文路径都相对这个目录，写成 `包名/src/文件:行`。
先读源码写成；2026-12-12 已用真实实例实测第 0、1.1A、2、4、5 节的主要内容，结果见 [DSH_REMOTE.md](DSH_REMOTE.md) 第 3 节。标「未确认」的是源码里没找到依据、也还没实测的内容。

远程模式的总体设定见 [DSH_REMOTE.md](DSH_REMOTE.md)。本文只写线协议事实。

---

## 0. 一页速览

| 项 | 值 | 依据 |
|---|---|---|
| RPC | `POST /api/<namespace>/<method>`，`Content-Type: application/json` | `dsh-client-connection/src/rpc-host.ts:243-252`、`api-path.ts:7` |
| RPC 请求体 | `{"type":"client-request","rpcId":"<串>","method":"<namespace/method>","payload":{"args":{...}}}` | `rpc-schema.ts:34-47`、`dsh-api-gateway/src/index.ts:1251-1254` |
| RPC 响应 | HTTP 200，`{"type":"server-response","rpcId":..,"result":{"ok":true,"value":..}}` 或 `{"ok":false,"error":{code,message,details}}` | `rpc-host.ts:309-316` |
| 流 | WebSocket `ws(s)://host/api/remote.mux`，只收发文本帧，一条连接复用多个逻辑流 | `dsh-api-gateway/src/stream-protocol.ts:8`、`stream-server.ts:200-210` |
| 鉴权 | Cookie。最简单的原生做法：`GET /?token=<启动令牌>`，拿 303 里的 `Set-Cookie` | 见第 1 节 |
| 来源限制 | `Host` 必须是回环地址、`trustedHosts` 里的地址或监听 IP；不发 `Origin` 最省事 | `dsh-client-connection/src/api-request-trust.ts:121-151` |
| 事件和审批 | 在 mux 上开逻辑流 `$events`，用 `POST /api/$events/result` 回答 | `stream-protocol.ts:10-17`，`dsh-api-gateway/src/index.ts:474-517` |

---

## 1. 鉴权

### 1.0 共同的入口检查（所有路由，包括匿名路由）

WebServer 处理每个请求时都会先调用 `webserver/authorize`（`dsh-host-webserver/src/index.ts:635-641`、`:784-791`）。Connection 插件在那里先做来源检查，再做凭据检查（`dsh-client-connection/src/rpc-host.ts:87-95`）：

1. **Host 检查**（`api-request-trust.ts:134-140`）：必须有 `Host`，且主机名满足以下之一：
   - 是回环地址：`localhost`、`[::1]`、`127.x.x.x`（`loopback-hostname.ts:12-17`）；
   - 在 `trustedHosts` 配置中（`dsh-client-connection/src/index.ts:97`）。写了端口就要求端口完全一致，没写端口则任意端口都行（`api-request-trust.ts:77-84`）；
   - 是监听地址本身，不比较端口（`:105-111`）。
   - 推论：手机通过局域网 IP 访问时，`Host` 是 `192.168.x.x:port`。只要它不在 `trustedHosts` 里、也不是监听地址字面值，就会返回 **403**。如果监听在 `0.0.0.0`，它和局域网 IP 字面上不相等，所以也不放行；不过 `webServer.host` 运行时实际保存的值**未确认**。
2. 请求头带 `Sec-Fetch-Site: cross-site` 时拒绝（`:143`）。
3. 带 `Origin` 时，它必须和 `Host` 是同一个 authority；不带也可以（`:148-150`）。**原生客户端不要发 `Origin`。**
4. 检查失败返回 403；需要鉴权但凭据无效返回 401；鉴权服务不可用返回 503。响应体分别是 `forbidden`、`unauthorized` 和 `authentication unavailable`（`dsh-host-webserver/src/index.ts:637-640`、`:786-791`）。

### 1.1 启动令牌（Token 插件，默认启用）

- 令牌是 32 字节随机数，编码为无填充 base64url，共 43 个字符。它只存在于**当前进程内存**中，**Host 重启后会变**（`dsh-host-authentication-token/src/browser-auth.ts:20,35,114-120,343`）。
- `dsh web` 打印的 URL 是 `<baseUrl>?token=<令牌>`（`browser-auth.ts:383-387`；入口登记在 `dsh-host-authentication-token/src/index.ts:200-202`；打印逻辑在 `dsh-web-app/src/index.ts:228-250`）。
- 登录后 owner 可以调用 `remoteConnection/loginUrl` 取回这个带令牌的 URL（`dsh-client-remote-connection/src/index.ts:258-264`）。

令牌有两种换取 Cookie 的方式：

#### A. 浏览器式登录 `GET /?token=X`（推荐给原生 App）

- 由 `dsh-host-authentication-token/src/index.ts:96-106` 拦截，交给 `authorizeIndex`（`browser-auth.ts:406-431`）处理。
- 要求方法是 `GET`、路径正好是 `/`、`token` 参数只出现一次（`:411-419`）。
- 成功时返回 **303**，带 `Location: ./`、`Set-Cookie`，以及 `Accept-CH: Sec-CH-UA-Model, Sec-CH-UA-Platform-Version, Sec-CH-UA-Full-Version-List`（`browser-auth.ts:451-458`；`dsh-device-hub/src/browser-request.ts:43`）。**OkHttp 必须关闭自动跟随重定向，或者用 CookieJar 接住这个 Cookie。**
- Cookie 名是 `dsh-auth-` 加上 `base64url(SHA-256(authority))`（`browser-auth.ts:22,189-191`）。HTTP 下的 authority 是 `host:port`，HTTPS 下是 `https://host:port` 这个 origin（`:152-161`）。
- Cookie 属性：`Max-Age=<天数×86400>; Path=/; Expires=..; HttpOnly; SameSite=Strict`，TLS 下再加 `Secure`（`:247-256`）。默认有效期 30 天（`dsh-host-authentication-token/src/index.ts:20-39`）。
- Cookie 值是 `v1.<base64url(JSON)>.<HMAC-SHA256 签名>`（`browser-auth.ts:262-265`）。签名密钥持久保存在 credentials 中，所以 **Host 重启后 Cookie 仍然有效**，直到过期或被登出（`:327-365`）。
- 服务端校验时，Cookie 中的 authority 必须等于本次请求的 `Host`（`:569-581`）。**同一个 Cookie 不能跨 Host 名或 IP 使用。**
- 对应的 Peer 是 `principal: {kind:'owner'}`，`interactions` 取默认值 `'answer'`（`login-peers.ts:187`、`dsh-client-connection/src/peer.ts:40`），所以可以回答审批和提问。
- 会在设备目录中登记一台设备，设备信息来自请求头（第 6 节）。

#### B. API 登录 `GET /connect?token=X&interactions=answer`

- 路由在 `dsh-host-authentication-token/src/index.ts:107-124`，匿名访问，路径是 `/connect`（`dsh-client-connection/src/connect-protocol.ts:7`）。
- `interactions` 只能出现一次，取值为 `answer` 或 `none`，**省略时是 `none`**；其他值返回 400（`browser-auth.ts:490-497`）。
- 成功时返回 **302**，`Location: ./api/remote.mux`，并通过 `Set-Cookie` 下发 v2 Cookie，内容是 `{version:2, authority, id, issuedAt, expiresAt}`（`:505-517`）。
- 限制：
  - Cookie 指向一个只存在于内存中的 API Peer（`index.ts:84-85,118-121`）。Peer 一旦释放，Cookie 就失效。
  - **每个 API Peer 只能有一条 WS**，第二条会收到 `409 Conflict`（`:142-152`）。
  - **WS 关闭后 Peer 会被释放**（`:155-177`），之后必须重新用启动令牌走 `/connect`。
  - 这类 Peer 不在设备目录中登记。
- 结论：适合 CLI 或脚本，不适合需要断线重连的手机 App。

### 1.2 扫码登录（Remote Connection 插件）

- 已登录的 owner 调用 `remoteConnection/create()`，得到 `{id, url, lifetimeMs}`（`dsh-client-remote-connection/src/index.ts:248-252`）。URL 格式是 `<root>/?login=qr#<43 字符令牌>`，令牌是 32 字节随机数（`login-tickets.ts:26-39`）。默认 120 秒内有效，用一次即作废（`index.ts:78`、`login-tickets.ts:65-75`）。
- 前置条件：部署可用性必须是 `available`，否则报 `remote-connection/unavailable`（`index.ts:311-318`）。具体需要配置 `publicUrl` 还是 `trustedHosts` **未确认**。
- 兑换方式：`POST <root>/?login=qr`（URL 中不能同时带 `token`，见 `host-route.ts:26-29`）。要求如下：
  - `Content-Type: text/plain`；
  - 请求体就是那 43 个字符的令牌，最多 43 字节；
  - `Host` 必须和 advertised root 的 host 一致，否则返回 403（`host-route.ts:39-97`；入口在 `index.ts:129-165`）。
- 兑换成功返回 **204** 和 `Set-Cookie`。令牌无效或已过期返回 410 `{"code":"invalid-or-expired"}`（`host-route.ts:93-118`）。
- 下发的 Cookie 名是 `dsh-remote-<base64url(sha256(origin))>`，属性同样是 `HttpOnly; SameSite=Strict`（`remote-auth.ts:156-158,250`）。默认 30 天（`index.ts:74`），对应 owner Peer，`interactions` 默认为 answer（`remote-sessions.ts:137`）。

### 1.3 配对码登录（Remote Connection 插件）

三个匿名路由：`POST /pairing/request`、`/pairing/status`、`/pairing/cancel`（`pairing-routes.ts:33-41`）。

- 请求要求 `Content-Type: application/json`，体积不超过 1 KiB（`:13,68-71`）。
- 请求体严格为 `{"id":"<UUID>","secret":"<43 字符 base64url>"}`，两个值都由**客户端自己生成**，重试时保持不变（`:14`）。
- `request` 成功返回 200 和 `PairingTicket`：`{id, code, authority, sourceIp, expiresInMs, secret, pollIntervalMs}`（`pairing-types.ts:16-29`）。`code` 是 8 位人眼可读码，字母表为 `23456789ABCDEFGHJKLMNPQRSTUVWXYZ`（`pairing-requests.ts:88-92`）。请求过于频繁或池子已满时返回 429 `{"status":"busy"}`（`pairing-routes.ts:103-109`）。
- 用 `status` 轮询，间隔不小于 `pollIntervalMs`（默认 2000）。响应 `{"status": ...}` 的取值：
  - `pending`、`denied`、`cancelled`、`expired`：HTTP 200；
  - `slow-down`：HTTP 429；
  - `unavailable`：HTTP 503；
  - `completed`：HTTP 200，并带 `Set-Cookie`。
  - 依据：`pairing-routes.ts:111-125`、`pairing-requests.ts:143-159`、`pairing-types.ts:44`。
- 默认有效期 300 秒，同时最多 32 个请求，创建间隔 1 秒（`index.ts:80-88`）。
- owner 端用 `remoteConnection/pairingRequests()` 列出待批请求，用 `remoteConnection/decidePairing(id, 'allow'|'deny')` 做决定（`index.ts:283-302`）。
- 下发的 Cookie 与扫码登录相同，是 `dsh-remote-…`（`pairing-routes.ts:112-116`）。

### 1.4 Dalapp 应选哪种

| 场景 | 推荐 |
|---|---|
| 用户手里有 `dsh web` 打印的 URL | **1.1A**：`GET /?token=` 换 30 天 Cookie，持久保存，以后只带 Cookie |
| 手机首次接入、Host 已有登录设备 | 1.3 配对码（不需要复制令牌），或 1.2 扫码 |
| 一次性脚本 | 1.1B `/connect` |

Cookie 失效时（401）回退到上面任一登录方式。

---

## 2. HTTP RPC

- 路由：`/api` 前缀路由，要求鉴权（`dsh-client-connection/src/index.ts:124-134`）。
- endpoint 由路径段组成，每段必须匹配 `[A-Za-z0-9_$.-]+`（`rpc-host.ts:31,294-303`）。
- 方法必须是 `POST`，否则返回 404。媒体类型必须是 `application/json`，否则返回 415。JSON 解析失败返回 400（`rpc-host.ts:243-259`）。
- 请求体过大返回 413，上限由 `maxRequestBodyBytes` 配置（`http-bridge.ts:65-77`、`index.ts:98`）。
- 请求体中的 `method` 必须等于路径里的 endpoint，否则 HTTP 200 + `gateway/bad-request`（`rpc-host.ts:266-271`）。信封格式错误同样返回 `gateway/bad-request`（`:284-291`）。
- Gateway 未声明的 endpoint 返回 HTTP **404 `not found`**（`rpc-host.ts:160-163`；声明判断在 `dsh-api-gateway/src/index.ts:357-364`）。**可以用这一点探测某个能力是否存在。**
- `payload` 必须是只含 `args` 一个键的普通对象（`dsh-api-gateway/src/index.ts:1251-1254`）。
  - `args` 的键名就是源码里的**参数名**（`dsh-typert-protocol/src/remote-info.ts:50`）。例如 `session/list` 的参数叫 `_request`（`dsh-api-session-controller/lib/typert.remote-client.js:2490-2511`）；`session/prompt` 和 `session/follow` 的参数叫 `request`（`lib/typert.remote-client.d.ts:73,79`）。
  - `signal` 是取消参数，不出现在线上（`typert.remote-client.js:2513`）。
- 返回值没有内容（void）时，结果里**没有 `value` 字段**（`dsh-api-gateway/src/index.ts:760-763`）。
- 业务错误来自 `RemoteError`，透传 `{code, message, details}`；其他异常统一为 `gateway/internal`（`index.ts:1493-1506`）。
- 返回值含二进制附件时，响应会改用 `multipart/form-data`：`metadata` 部分是 JSON 信封加 `attachments` 列表，二进制内容放在 `bytes-N` 部分（`rpc-host.ts:316-325`）。哪些 endpoint 会这样返回**未确认**。

示例：

```http
POST /api/session/list HTTP/1.1
Host: 127.0.0.1:8080
Cookie: dsh-auth-XXXX=v1....
Content-Type: application/json

{"type":"client-request","rpcId":"r1","method":"session/list","payload":{"args":{"_request":{}}}}
```

---

## 3. WebSocket 多路复用 `/api/remote.mux`

- 握手要求鉴权，必须带 Cookie，`Host` 检查规则同 1.0（`dsh-api-gateway/src/index.ts:279-287`；升级入口在 `dsh-host-webserver/src/index.ts:690-731`）。
- **只能发文本帧**。收到二进制帧时服务端以 1003 关闭；帧无法解析时以 1008 关闭（`stream-server.ts:200-210`）。
- 服务端每 2 秒发一次 ping，连续两次没收到 pong 就断开（`stream-server.ts:134-154`、`index.ts:148-169`）。OkHttp 会自动回复 pong。
- 客户端 → 服务端（`stream-protocol.ts:236-245,265-287`），键集合必须完全一致：
  - `{"type":"open","streamId":S,"endpoint":"session/follow","payload":{"args":{...}}}`
  - `{"type":"item","streamId":S,"value":...}`：上行数据，只有双向流需要
  - `{"type":"end","streamId":S}`：上行半关闭
  - `{"type":"cancel","streamId":S}`
- 服务端 → 客户端（`:255-258,294-316`）：
  - `{"type":"item","streamId":S,"value":...}`
  - `{"type":"error","streamId":S,"error":{code,message,details}}`
  - `{"type":"end","streamId":S}`
- 同一个 `streamId` 重复 `open` 会让整条连接被关闭；已结束的流再收到帧会被忽略（`stream-server.ts:222-258`）。`streamId` 只要是非空字符串就行（`stream-protocol.ts:344-346`），用 UUID 即可。
- 缓冲：每条流的入站上限是 262144 字节，整条连接的出站上限是 1 MiB（`index.ts:148-169`）。

---

## 4. Session API（`session/*`，Peer 是 owner 时无额外资源检查）

方法列表见 `dsh-api-session-controller/lib/typert.remote-client.d.ts:37-57`，类型定义在 `src/types.ts`。

| endpoint | 形态 | args | 返回 |
|---|---|---|---|
| `session/list` | 一元调用 | `_request: {cursor?}` | `{items: SessionSummary[]}`（`types.ts:190-197`；字段见 `:99-112`） |
| `session/create` | 一元调用 | `request: {workspaceId?, cwd?, sessionId?, agentPreset?}` | `{sessionId, agentPreset?}`（`:211-228`） |
| `session/prompt` | 一元调用 | `request: {requestId, sessionId, mode:'queue'\|'steer', content: PromptContentPart[], clientTimeZone?}` | `{accepted:true}`（`:269-282`）。`requestId` 由客户端生成，会写进用户消息来源，`kind:'user-rpc', rpcId`（`:321-330`） |
| `session/cancel` | 一元调用 | `request: {sessionId}` | `{accepted:true}`（`:311-318`） |
| `session/events`（`page` 是已弃用的同义方法） | 一元调用 | `request: SessionPageRequest` | `{records, hasMore, cursor}`（`:403-419,483-486,588-590`；`src/index.ts:345-359`） |
| `session/state` | 一元调用 | `request: {sessionId}` | `SessionState {cursor, active, running, queue, pendingInput: ('approval'\|'question'\|'other')[]}`（`:541-554`） |
| `session/wait` | 一元调用 | `request: {sessionId, timeoutMs?, afterSeq?, maxMessages?}` | `{reason:'idle'\|'input-required'\|'timeout', state, output}`（`:562-582`） |
| `session/follow` | 流 | `request: {address, maxMessages?, turnWindow?, activate?, assistantStream?: true}` | 先发一个 `snapshot`，之后是 `event` 和 `assistant-stream` 帧（`:422-500`） |
| `session/observeState` | 流 | `request: {sessionId}` | 每次推送完整的 `SessionState`（`src/index.ts:400-403`） |
| `session/control` | 流 | 无参数 | 先发 `baseline`，之后是 `projection` 帧（`types.ts:503-530`） |
| 其他 | | `rename`、`fork`、`selectModel`、`updateQueue`、`attachment`、`search`、`projections`、`observeEvent`、`observeProjections`、`skills/list` | 见 d.ts |

补充说明：

- `PromptContentPart` 有三种（`types.ts:71-79`）：
  - `{type:'text', text}`
  - `{type:'image', mediaType, data, name?}`，`data` 是 base64
  - `{type:'file', receiptId}`
- `SessionAddress` 有两种（`:337-344`）：
  - `{kind:'session', sessionId}`
  - `{kind:'subagent', parentSessionId, childSessionId, mode}`
- 历史事件 `SessionWireEvent` 的字段是 `{type, seq, time, data, ignorable?, sourceEventSeqs?, surfaceOp?}`（`:390-400`）。`seq` 单调递增。
- 向前翻页：带 `beforeSeq`，可选再带 `throughSeq` 固定截止点（`:403-419`）。
- `follow` 的 `snapshot` 帧包含 `header`、`cursor`、`records`、`hasMore`、`projections` 和可选的 `assistantStream`。之后的 `event` 帧保证**无间隙**（`src/index.ts:416-426`；`web/controller.ts:32-77`）。
- `follow` 请求**没有** resume/afterSeq 字段（`types.ts:422-428`）。断线重连后会重新收到一个 snapshot，客户端按 `seq` 去重即可。
- `assistant-stream` 帧是流式输出的增量，`start`/`chunk`/`end` 三种，`end` 带 `committed` 或 `abandoned` 结果（`types.ts:450-480`）。`chunk` 的内部结构是 `JsonValue`，**未确认**。
- Session 相关错误码见 `types.ts:126-163`，例如 `session/writer-held`、`session/agent-busy`、`session/model-unavailable`。

工作区相关 API 在 `workspace/*`、`directoryPicker/*`（`dsh-api-workspace-controller/lib/typert.remote-client.d.ts`）；设置和模型在 `settings/*`、`models/*`、`credentials/*`（`dsh-api-settings-controller/...`）。

---

## 5. 转发事件、审批、提问（`$events`）

- 在 mux 上执行 `open` 打开逻辑流：`endpoint:"$events"`，`payload:{"args":{}}`。`args` 必须是空对象（`stream-protocol.ts:11,17`；`dsh-api-gateway/src/index.ts:529-541`）。
- 要求 `peer.interactions === 'answer'`，否则报 `gateway/interactions-forbidden`（`index.ts:511-516,1219-1226`）。1.1B 方式**必须显式带 `interactions=answer`**。
- 流里的 item（`stream-protocol.ts:35-72`）：
  - 第一帧：`{"type":"ready","clientId":C,"host":{"home":"<Host 用户目录>"}}`（`index.ts:568`）
  - `{"type":"emit","event":E,"args":[...]}`：广播通知
  - `{"type":"waterfall","event":E,"eventId":I,"agentId":A,"request":{...}}`：需要客户端回答（`index.ts:650-660`）
  - `{"type":"cancel","eventId":I}`：Host 撤回请求，或请求已被别的客户端回答（`index.ts:728-739`）
- 只有 owner 会收到 waterfall。新连接接入时，所有未决的 waterfall 会**补发**给它（`index.ts:561-566,670-672`）。
- 转发事件白名单见 `dsh-api-remotes/src/remote-events.ts:27-59`：
  - waterfall 只有 `approval/request` 和 `user-questions/request`；
  - emit 包括 `api-session/activity`、`added`、`error`、`removed`、`status` 等。
- 回答方式：`POST /api/$events/result`，`payload:{"args":{"clientId":C,"eventId":I,"outcome":O}}`（`index.ts:474-494,1228-1236`；结构校验在 `stream-protocol.ts:89-139`）。`O` 有三种：
  - `{"kind":"result","value":V}`：认领并作答
  - `{"kind":"next"}`：交给下一个应答者
  - `{"kind":"rejected","error":{name,message,code?,details?}}`
- 第一个 `result` 生效，晚到的结果不会产生任何效果（`index.ts:685-704`）。
- **审批**：`request` 中去掉了 `agent` 和 `signal`，剩下 `{toolName, callId?, reason?, displayReason?:{en,...}}`（`dsh-user-approval/src/types.ts:63-76`；投影逻辑在 `stream-protocol.ts:147-174`）。回答值 `V` 取 `"allowed-once" | "rejected" | "cancelled" | "unavailable"`（`types.ts:32`）。
- **提问**：`request` 是 `{questions: AskUserQuestionItem[], wait?:{callId, timed?}}`（`dsh-user-questions/src/types.ts:146-163`；题目结构 `:55-70`）。回答值 `V` 为 `{answers:[{id, selected:string[], custom?}]}`（`:73-86`）。
  - 也可以不走 `$events`，直接调用 RPC `userQuestions/answer(agentId, callId, answer)`，args 键名是 `agentId`、`callId`、`answer`（`dsh-user-questions/lib/typert.remote-client.d.ts`）。
  - `agentId` 和 SessionId 的对应关系**未确认**：d.ts 中参数类型写的是 `SessionId`。
- 不连 `$events` 时，可以从 `session/state.pendingInput` 看到某个会话在等审批或提问（`dsh-api-session-controller/src/types.ts:541`；`state/controller.ts:168`）。但审批本身没有对应的 RPC，**只能通过 `$events` 回答**；全仓也没找到 `approval/*` RPC。

---

## 6. 设备目录（`deviceHub/*`）

- 方法列表见 `dsh-device-hub/lib/typert.remote-client.d.ts`：`list`、`presence`（流）、`reportBrowserDetails`、`reportRecognition`、`requestLogout`。
- `deviceHub/list()` 只允许 owner 调用（`dsh-device-hub/src/index.ts:605-618`），返回 `{hostId, currentDeviceId, devices: DeviceInfo[], pollIntervalMs}`（`types.ts:185-192`；`DeviceInfo` 见 `:146-154`）。
- 在线状态来自 `states`（`index.ts:109-124`）：
  - `{source:'dsh/gateway', status:'live'|'disconnected'}`：设备当前有没有打开 `deviceHub/presence` 流；
  - `{source:'dsh/admission', status:'pending'|'preparing'|'unknown'}`。
- **想在目录里显示为「在线」，就要在 mux 上一直保持 `deviceHub/presence` 流打开**（`index.ts:641-681`）。它会推送 `{hostId, recognition}`，`recognition` 可以为 null（`types.ts:35-39`）。
- 设备信息只从登录请求的请求头推断（`identity.ts:19-42`；`browser-request.ts:141-174`）：
  - `kind`：平台是 Android 或 iOS、或 `Sec-CH-UA-Mobile: ?1`，判为 `phone`；
  - 平台：读 `Sec-CH-UA-Platform: "Android"`；
  - 型号：读 `Sec-CH-UA-Model: "Pixel 8"`，只在 android 平台时保留（`browser-auth.ts:146`）；
  - 系统版本：读 `Sec-CH-UA-Platform-Version`。
  - **原生 App 在 `GET /?token=` 时带上这几个请求头，就能显示为手机和对应型号**，不需要 WebView。
- `reportBrowserDetails` 需要先打开 presence 流，否则报 `device-hub/browser-report-unavailable`（`types.ts:204-205`）。
- `requestLogout(deviceId)`：当前设备不能登出自己（`index.ts:244-256`）。返回值见 `login-types.ts:59-66`。
- 推荐的刷新间隔默认 2000 ms（`timing.ts:2`）。

---

## 7. 版本与能力探测

- **没有找到版本查询或能力握手的 endpoint。** 对所有包的 `typert.remote-client.d.ts` 搜过 version/info/capab/health 等关键词，只有和本题无关的插件方法。服务端如何暴露自身版本**未确认**。
- 可行的替代办法：
  1. 调用某个 endpoint，返回 HTTP 404 `not found` 就说明它不存在（`rpc-host.ts:160-163`）。
  2. `$events` 的 `ready` 帧带 `host.home`（`stream-protocol.ts:29-40`），可以当作连接已通的信号。
  3. 参数不符合 strict schema 时会报 `gateway/arguments-invalid` 等错误（`index.ts:777-778`），可以借此发现参数变化。
- 建议：Dalapp 记录「验证过的 DSH 版本」，连接后调用一次 `session/list` 作为冒烟测试。遇到 404 或 `gateway/bad-request` 时提示用户版本不兼容。

---

## 8. 最小接入流程（Kotlin/OkHttp）

1. 用户粘贴 `http://host:port/?token=XXX`。
2. 用 `followRedirects(false)` 发 `GET /?token=XXX`，带 `Sec-CH-UA-Platform: "Android"`、`Sec-CH-UA-Mobile: ?1`、`Sec-CH-UA-Model: "<Build.MODEL>"`，**不带 `Origin`**。期望响应 303。
3. 从 303 响应中取出 `dsh-auth-*` Cookie，加密保存，同时记住 `Host`，因为 Cookie 和 `Host` 绑定。
4. 所有 `POST /api/...` 请求都带上 `Cookie`。
5. 打开 `ws://host:port/api/remote.mux`，带上 `Cookie`，然后在上面开以下逻辑流：
   - `$events`：审批和提问；
   - `deviceHub/presence`：在线状态；
   - 当前会话的 `session/follow`，参数为 `{request:{address:{kind:'session',sessionId}, assistantStream:true}}`。
6. 收到 401 时清除 Cookie，重新走第 1 步，或者改用配对码登录。

## 9. 未确认清单

- `webServer.host` 是 `0.0.0.0` 时，局域网 IP 能否不配 `trustedHosts` 就通过来源检查（看代码大概率不能）。
- 扫码和配对需要的部署「available」条件是什么（`publicUrl` 还是 `trustedHosts`）。
- `assistant-stream` 中 `chunk` 的结构；会话事件 `data` 的各 `type` 的结构。
- `userQuestions/answer` 的 `agentId` 是否就是 sessionId。
- 服务端版本号的获取方式。
- 已实测更正：`assistant-stream` 的 `chunk` 是 `{type:"block-start",index,blockType}` 等块级结构；`user-questions/request` 的回答 `{answers:[{id,selected:[label]}]}` 有效；`agentId` 未单独核对。

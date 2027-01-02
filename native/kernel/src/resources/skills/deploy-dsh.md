---
name: 部署 DSH 并连接 Dalapp
description: 在 Debian 或 Ubuntu VPS 上部署独立的 DeepSeek Harness 网页，用 Cloudflare Tunnel 和手机连接。
enabled: true
---

# 在 VPS 部署 DSH 网页并用手机连接

这是独立的 DeepSeek Harness 网页，和安装 Dalapp 助手分开。仅在用户要部署 DSH 时使用。确认目标服务器和授权后再改动。现有部署先核对运行方式和版本，避免重复安装或更换已有服务。

## 前置准备

- 一台使用 apt 的 Debian 或 Ubuntu VPS，以及可以运行 sudo 的账户。
- 一个由 Cloudflare 管理的域名。把文中的 `dsh.example.com` 换成你的子域名。
- 下列命令在 VPS 上运行。需要用户自己打开的登录链接只在用户的终端里查看，分享排错日志前遮住 Token 和 API Key。

## 1. 准备 Node.js、DSH 和进程管理工具

按 DSH 当前版本要求和系统官方文档准备 Node.js 和 npm。在新部署上可使用 PM2 管理 DSH。先核对版本和帮助中列出的参数。

```bash
node --version
npm --version
sudo npm install -g @deepseek-ai/dsh@latest pm2 \
  --registry=https://registry.npmjs.org

dsh --version
dsh web --help
```

如需兼容特定客户端，将 `@latest` 替换成明确的版本号。

## 2. 启动 Web

```bash
mkdir -p ~/dsh/workspace
cd ~/dsh/workspace

pm2 start "$(command -v dsh)" --name dsh -- web \
  --no-open \
  --host 127.0.0.1 \
  --port 3080 \
  --public-url https://dsh.example.com/ \
  --trusted-host dsh.example.com

pm2 save
pm2 startup
```

执行 `pm2 startup` 输出的那条命令，完成开机自启。用 `pm2 status` 确认 `dsh` 已经在线。

## 3. 配置域名访问

在 Cloudflare 创建 Tunnel，按照页面指引在同一台 VPS 安装并连接隧道，然后添加应用路由。

| 配置项 | 内容 |
|---|---|
| 主机名 | `dsh.example.com` |
| 服务类型 | HTTP |
| 服务地址 | `127.0.0.1:3080` |

保存时通常会自动创建橙云 DNS 记录。为该域名配置 HTTP 跳转 HTTPS。DSH 只监听本机，公网流量通过隧道进入，无需对外开放 3080 端口。

## 4. 获取登录链接并连接 Dalapp

```bash
pm2 logs dsh --lines 30 --nostream
```

找到最新启动日志中带 `?token=...` 的完整 HTTPS 链接。

- **在手机上**，打开 Dalapp 的「我 → DSH 网页」。首次进入会显示登录页，已有设备时选择「添加 DSH 设备」。将完整链接粘贴到「设备地址或登录链接」，点「保存并连接」。
- **在浏览器中**，直接打开完整链接。登录后浏览器会记住会话，通常可以直接打开域名。

**Token 是登录凭据，请勿分享。** 重启 DSH 后，如果需要重新登录，从最新启动日志获取新的 Token。

## 5. 配置模型、开始使用

进入 DSH 的「设置 → 模型」，填写模型 API 地址和 API Key，再选择项目工作区。发送一条消息，确认可以收到回复。

Token 用于登录 DSH，API Key 用于调用模型。两者请分别保管。

## 常用维护命令

```bash
pm2 status
pm2 logs dsh
pm2 restart dsh
```

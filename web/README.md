# Dalapp 共享前端

Windows 和 VPS 浏览器使用同一个独立的 TypeScript 工程。原生窗口通过专用协议，浏览器通过同源 HTTPS 使用相同的页面和用例。桌面能力只在本机授权后开放。

## 构建边界

- [contracts/web.json](../contracts/web.json) 定义字段、操作和返回值。更改契约后在仓库根目录执行 `node contracts/generate.mjs`，提交三端生成结果。持续集成使用 `--check` 防止漂移。
- Node.js 22.18 或更新版本。根目录执行 `npm ci --prefix web --ignore-scripts`，`npm --prefix web run check` 只做静态检查，`npm --prefix web run build` 编译发布产物。
- 一次编译的 `web/dist` 包含入口、按内容版本命名的 ES 模块、CSS 和散列清单。各目标都使用同一份产物，保持 `web` 与 `native` 同级。宿主构建时核对清单、入口及每个文件，运行时只返回确切版本的静态资源。服务器和电脑运行时不依赖 Node.js。

## 交互与数据

授权决定可见的好友、文件和操作；页面不能选择宿主、凭据或执行任意内核命令。浏览器本地只留该授权下的显示设置、导航、草稿、工作区现场和待核对的发送请求。重开先核对授权；断线重连只重试读取，消息和委托按原请求号查回执，只有用户明确重试才重新提交。撤权或退出清理该浏览器授权下的本地现场，服务器任务继续由 Rust 宿主管理。

正式流程的 [Web 验收](../native/distribution/verify_web.py) 核对页面、产物版本和越权；[浏览器验收](../native/distribution/verify_browser.py) 使用隔离浏览器，核对扫码登录、草稿恢复和撤权。真实设备的跨端验收单独记录。

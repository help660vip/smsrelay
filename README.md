# smsrelay

**把 Android 手机上的短信、响铃来电和指定应用通知转发到企业微信或邮箱。**

smsrelay 是纯 Magisk 模块。三个功能可以独立启用，分别选择企业微信机器人、SMTP 邮箱或两个渠道。适合备用机和双卡手机。转发服务由 Magisk 启动，WebUI 是可选的管理入口。

[最新正式版](https://github.com/help660vip/smsrelay/releases/latest) · [WebUI 使用说明](docs/WEBUI.md) · [配置手册](docs/USAGE.md) · [兼容性](docs/COMPATIBILITY.md)

## 下载 v0.2.1

[Magisk 模块 ZIP](https://github.com/help660vip/smsrelay/releases/download/v0.2.1/smsrelay-0.2.1.zip) · [SHA-256 校验文件](https://github.com/help660vip/smsrelay/releases/download/v0.2.1/smsrelay-0.2.1.zip.sha256) · [版本说明](https://github.com/help660vip/smsrelay/releases/tag/v0.2.1)

### 正式版 v0.2.1 的变化

- **来电号码和双卡信息**　修复 Redmi K40 的来电提醒显示「未知号码」的问题。系统提供主叫号码时，在响铃阶段显示。短信和来电都显示接收卡、运营商以及该卡的本机号码。系统未提供的号码会显示为未知。
- **WebUI 响应**　首屏和常规保存各使用一次后台请求，等待时页面会显示进度。规则预览明确标为「仅预览」，应用勾选数量即时更新。
- **开机自启**　K40 上等到 Android 首次解锁再启动，避免提前打开加密的短信数据库。开机最多等约三分钟，超时后可在 WebUI 或 Magisk「操作」里启动。

### 开发分支：v0.2.2-rc4

这是候选版本，不替代上面的正式版下载。具体产物和验收范围以 [测试记录](docs/TESTING.md) 为准。

- **修复延迟解锁停运**：移除固定三分钟等待上限，通过 Magisk 只读属性变更阻塞等待；首次正常解锁后再初始化，不绕过凭据存储保护。
- **尊重停止与停用**：主动停止持久保存，直到明确点击启动；模块停用取消等待。重复启动受跨进程锁保护，异常恢复有次数上限。
- **队列与配置修复**：补全首次历史去重覆盖，恢复被前段阻塞的失败分段，批量重试保留邮件主题和原目标，拒绝重复 SMTP 收件人与溢出数值。
- **发送事务**：发送状态、尝试次数和时间线一起提交；数据库异常交给有限监督恢复，避免部分写入后任务卡在发送中。
- **真实短信 HTML 邮件**：rc4把排版接到正常SMTP自动转发，而非仅手动模拟邮件。保留原纯文本兼容版、接收卡和本机号码；来电、通知及企业微信格式不变。
- **更稳的 WebUI**：保留配置草稿、避免旧请求覆盖页面、合并重复读取、日志本地筛选，停运时仍可查看日志与历史启动记录。

本轮已构建ZIP并在K40备份后热升级，使用真实WebUI确认运行；设备隔离回归与合成渠道接受已验证。原生只读通道减少每次ART启动，测量范围和未做的整机重启/长期待机见[测试记录](docs/TESTING.md)。本分支不等同正式Release。

不承诺第三方端到端“恰好一次”。服务端接受后响应丢失，或发送途中进程退出，仍可能重复；系统不提供的号码仍显示未知。

## 安装与配置

已实测 **Redmi K40 / HyperOS 1.0.10.0 / Android 13**。使用其他设备可查看 [兼容矩阵](docs/COMPATIBILITY.md)。

1. 打开 Magisk → 模块 → 从本地安装，选中 ZIP。安装后重启并解锁一次。升级保留配置和队列。
2. 使用 [KsuWebUIStandalone](https://github.com/5ec1cff/KsuWebUIStandalone) 打开 `smsrelay`，在「规则与渠道」填写企业微信 Webhook 或 SMTP 设置，再勾选各功能使用的渠道。
3. 用「规则预览」检查匹配结果。点「测试这条路线」并确认后，会向配置的渠道发送一条带测试标记的消息。收发时间和逐渠道结果可在「收发记录」查看。

也可以用支持 root 的文件管理器编辑 `/data/adb/smsrelay/config.json`。文件支持 `//` 注释。改完后在 Magisk「操作」菜单选择「检查并重载配置」。首次安装默认关闭转发，首次启用短信会跳过历史短信。[带中文注释的配置模板](module/config/config.json)

## 日常使用

- 短信可按卡槽、发件号码和正文关键词筛选。应用通知按白名单转发应用名、标题和正文。来电提醒在进入响铃时触发一次。
- 断网时保存待发消息，网络恢复后继续发送。企业微信与邮件分别记录结果，可以补发原目标中尚未成功的任务。
- WebUI 可检查监听、查看收发记录和运行日志。完整记录保存在手机，分享时可以导出脱敏内容。
- 可从 Magisk「操作」停止服务。菜单用音量上键切换、音量下键确认。通过 Magisk 停用或卸载前可先停止服务，配置和队列默认保留。

遇到问题可附上脱敏诊断、手机型号和系统版本提交反馈。[提交 Issue](https://github.com/help660vip/smsrelay/issues/new)

## 从源码构建

在仓库根目录使用 PowerShell 7：

~~~powershell
.\scripts\prepare-tools.ps1 -Tools .\tools
.\scripts\build.ps1 -Tools .\tools
.\scripts\test-host.ps1 -Tools .\tools
~~~

Windows 构建产物位于 `dist/`。Linux / 手机 Ubuntu 使用 Python 3.11+ 与 JDK 17，见 [可复现 Linux 构建](docs/BUILD-LINUX.md)；默认离线，依赖按锁文件校验，每次构建使用独立目录。

[设备验收与离线测试](docs/TESTING.md) · [备份与回滚](docs/UPGRADE-ROLLBACK.md) · [设计文档](docs/DESIGN.md) · [MIT 许可证](LICENSE)

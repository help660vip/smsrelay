# 实现与设计

[返回项目首页](../README.md) · [兼容矩阵](COMPATIBILITY.md) · [测试记录](TESTING.md)

## 事件入口和低功耗

K40 的系统 ContentService 会拒绝未登记在 ActivityManager 的独立 root 进程直接注册观察器（`Failed to find PID`）。本模块使用系统框架的 **远程 Cursor 通知桥**：短信 Provider 的 Cursor 在 Provider 进程注册通知观察器，经 `CursorToBulkCursorAdaptor / BulkCursorToCursorAdaptor` 的 Binder 回调送达 root 进程，再触发本地 `ContentObserver`。持续保留一个空结果 Cursor，收到事件后才读新增收件短信。这条路径已通过 K40 真实来信验证。

不存在短信轮询、进程定时巡检、心跳、周期 ping 或持续唤醒锁。正常监督阻塞 `waitFor()`。v0.2.2对初始化和异常退出统一采用有限恢复，连续失败最多五次尝试，间隔 2、5、15、30 秒；子进程稳定运行十分钟后重置预算。主动停止不重启。跨进程锁保护监督、核心和人工启动操作。

开机入口不再每两秒查询系统并在三分钟后退出。监督进程用 Magisk `resetprop -w NAME OLD_VALUE` **只读等待**属性变化（不设置系统属性），醒来后由系统 `IUserManager.isUserUnlocked(0)` 确认首次正常解锁。普通锁屏不会撤销已解锁状态。`FileObserver` 负责停止/停用取消等待，不为此增加轮询。等待前先读属性旧值、再查状态，避免错过状态变化。依赖 Magisk 的阻塞式属性等待及 ROM 的 CE 状态属性；不支持时明确失败，不静默退回高频轮询。

不能将 APK 的 Manifest Receiver 方案照搬到 APKless 进程。K40 的隔离探针中，动态广播注册返回成功但未投递合成广播；AOSP Android 13 `BroadcastQueue` 也会跳过没有 ProcessRecord 的接收者。因此当前启动方案不依赖这条不可用路径。代码不绕过首次解锁或修改 SELinux/Doze。

重启恢复先建立观察器，再补查增量。新增 ID、最近 48 小时和最近 512 条的有限重叠补查配合稳定指纹，处理重复通知和低 ID。首次建立状态库时，一次性覆盖整个配置的去重时间窗，避免“早于两天且超出512条”的历史记录日后恢复重编号被误发；首次快照后的延迟入库消息仍作为新消息处理。不会在每次启动或空闲时全库扫描。旧版已经漏建的基线无法无歧义地追补，不会擅自用日期水位吞掉迟到的新短信。首次历史量超过容量时安全回滚整个初始化事务，不推进游标。

有待发任务时才注册网络回调；网络不可用时不消耗重试次数。退避使用 Handler 的非唤醒延迟，深睡会推迟重试时刻，不承诺准点唤醒。处理短信采集和实际发送时持有 `smsrelay:work` 短时唤醒锁，带硬超时并在完成／取消路径释放。

## 队列、日志与恢复

完整任务、正文和采集进度在同一个 SQLite FULL 同步事务中提交，之后才发送。每个邮箱收件人、企业微信分段分别记录 PENDING、SENDING、SUCCEEDED、FAILED、次数和下次时间。启动时 SENDING 恢复为待处理；手动重启不清空队列。

企业微信按 UTF-8 字节分段，保留码点、顺序和段号；发送间隔至少约 3.1 秒。前段失败时后段标为阻塞失败，邮箱仍独立处理。企业微信同时校验 HTTP 状态和解析后的业务 errcode。SMTP 使用 Android 专用 JavaMail 1.6.7，465 端口实测为隐式 TLS；SMTP 接受不等于收件人已看到通知。

本地去重不能实现第三方端到端 exactly-once：服务端已接受但响应丢失、发送中进程被强杀，可能产生重复。邮件保留稳定 Message-ID，内部标识不会放入普通标题或正文。

rc4正常短信SMTP任务按kind进入真实HTML邮件构造：从已有事件只读取得正文和接收信息，不复制进配置快照；发送进程通过统一的prepareSmtp构造`multipart/alternative`，原任务payload作为第一份纯文本，HTML作为第二份正文。原收件目标和稳定Message-ID不变。旧短信任务缺少结构化历史时安全包装完整payload，不猜测SIM或时间；来电、通知与普通渠道连通性测试仍保持原纯文本。HTML转义短信和元数据，不加载远程图片/脚本/字体，只有固定项目链接；主题按开头/末尾签名生成，不把验证码数字串写入主题。显示日期和时间，不重复显示时区名称；内部时间换算固定为Asia/Shanghai。时间标签是本次开始发送而非送达或已读。SMTP接受后默认INFO日志只记录任务ID和实际MIME类型，不记录正文、主题、号码或凭据。

数据库损坏会停止并保留文件，不自动删除重建。消息数量达到上限时采集事务失败且游标不前移，日志报告错误；不会丢弃待发消息腾空间。失败任务正文会保留供恢复，因而长期故障需要人工处理容量。

达到容量时先在现有事务内回收已过期、可安全删除的记录，再重新判断容量，解决只有基线/被筛选消息、没有发送完成回调时无法自行回收的问题；没有额外定时任务。手动重试始终保留已成功目标、原收件人以及任务主题等元数据；重试被前段阻塞的分段时同时恢复同目标的失败前段。发送结算使用该任务的配置快照，途中保存设置不改变本次重试预算。

日志平时追加，仅在启动、当天首次实际写入、达到容量或手动维护时检查。按配置时区保留今天与前六个自然日；容量优先，异常爆量可能少于七天。维护同目录临时文件后原子替换，失败保留原文件。时钟明显跳变／回拨时暂缓按年龄删除，容量限制继续有效；同一次开机内跨重启可结合单调时钟识别跳变。跨整机重启的向前校时与真实长时间关机无法完全区分。空闲不为日志单独唤醒。

## 技术参考

- [Magisk 模块开发指南](https://topjohnwu.github.io/Magisk/guides.html)
- [Android Cursor 观察器](https://developer.android.com/reference/android/database/Cursor)
- [AOSP CursorToBulkCursorAdaptor](https://android.googlesource.com/platform/frameworks/base/+/android-13.0.0_r1/core/java/android/database/CursorToBulkCursorAdaptor.java)
- [AOSP Android 13 BroadcastQueue](https://android.googlesource.com/platform/frameworks/base/+/android-13.0.0_r1/services/core/java/com/android/server/am/BroadcastQueue.java)
- [Magisk resetprop](https://github.com/topjohnwu/Magisk/tree/master/native/src/core/resetprop)
- [JavaMail for Android（最低 API 19）](https://javaee.github.io/javamail/Android)
- [企业微信群机器人配置说明](https://developer.work.weixin.qq.com/document/path/91770)
- 各版本查询接口核对和实际限制见兼容记录。

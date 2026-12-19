# Linux / ARM64 可复现构建与离线测试

Linux 脚本与原 Windows PowerShell 脚本并存，不需要 Android Studio、Gradle、root、手机连接或 apt。要求 Python 3.11+、可运行的 Linux JDK 17；WebUI 测试另需 Node.js（验证环境为 24）及 jsdom 26.1.0。脚本不会安装系统工具、读取私有 Android 配置、启动守护进程或真实发送。

## 依赖与信任边界

- `scripts/tools.lock.json` 继续提供 R8 8.3.37、JavaMail/Activation 1.6.7、Android API 33 平台 ZIP 的原始 URL 与 SHA256。Windows JDK 不用于 Linux。
- `scripts/tools-linux.lock.json` 仅补充平台 ZIP 中 `android-33/android.jar` 的提取哈希，以及离线主机测试使用的 `com.vaadin.external.google:android-json:0.0.20131108.vaadin1`。SDK Android JSON 是抛出 Stub 异常的接口，不能替代主机 JSON。
- 每次运行都校验依赖哈希。已有文件不匹配立即失败，绝不自动替换。构建默认离线，仅显式 `--fetch-deps` 才下载缺失公开依赖。下载完成并校验后才发布文件；已有 `android.jar` 直接按提取哈希校验，缺失时下载、校验完整平台 ZIP 后只提取指定成员。
- JDK 由调用方安装并通过 `--jdk` 指定根目录或 `bin`，脚本核对 Java 主版本为 17 并记录完整版本；不会下载 JDK。验证环境使用 Amazon Corretto `17.0.21.1.2` Linux aarch64。字节级复现应使用相同 JDK 发行版与版本；本项目没有对外部 JDK 安装目录作供应链认证。
- jsdom 由调用方预先准备，脚本只检查版本不安装 npm 包。复核依赖时应同时保存其锁文件和 npm integrity；本工程不将 jsdom 打入模块。

## 构建

以下路径仅为本机示例，可替换为自己的目录：

```sh
TOOLS=/root/workspace/verify-libs
JDK=/root/workspace/jdk-local/amazon-corretto-17.0.21.1.2-linux-aarch64

# 首次允许下载缺失的公开依赖；只编译 DEX JAR，不生成模块安装包
python3 scripts/build.py --tools "$TOOLS" --jdk "$JDK" --fetch-deps --probe-only

# 依赖齐全后完全离线，同一输入可重复执行，不覆盖之前的运行
python3 scripts/build.py --tools "$TOOLS" --jdk "$JDK" --probe-only

# 最终集成验收时才使用：生成本地模块 ZIP，不上传或创建 Release
python3 scripts/build.py --tools "$TOOLS" --jdk "$JDK"
```

每次使用全新 `build/linux-<随机串>/`，不会清空其他目录、覆盖 `build/smsrelay.jar` 或已有 `dist/`。目录内有源码快照、classes、DEX、`smsrelay.jar`、SHA256 文件和 `build-report.json`。非 probe 构建还会生成按 `module.prop` 版本命名的模块 ZIP。失败保留独立运行目录供排障，退出码非零；不存在成功审计报告就不要视为构建成功。

正式 classes 只来自 `src/**/*.java`；测试桩永不进入正式 DEX。D8 的 min-api 为 25，与 Windows 流程一致。依赖的非 class 资源（包括 JavaMail 的服务描述和配置）保留；签名和旧 manifest 排除；许可证归档到 `third-party/<依赖名>/`，没有许可证或同名资源内容冲突就失败。

模块只打包固定白名单：`module.prop`、`service.sh`、`notify-stopped.sh`、`action.sh`、`smsrelay`、`uninstall.sh`、`customize.sh`、空 `skip_mount`、`config/config.json`、`webctl`、`webroot/index.html`，再加 DEX JAR、根 LICENSE 和 THIRD_PARTY_NOTICES。不遍历私有目录，也不复制工具、测试数据或工作树的其他文件。

所有 ZIP/JAR 条目按名称排序，时间固定为 2026-01-01 00:00:00，普通文件 0644、模块 shell/命令 0755，UTF-8 文本规范为 LF 且无 BOM。使用 ZIP STORED 避免压缩库版本影响，包略大但压缩字节不依赖 zlib。ZIP 不是签名；SHA256 用于完整性和复现核对，不代表发布背书。审计报告记录源码和依赖哈希、JDK 版本与输出哈希，不包含完整本地配置。

两次独立运行的 `smsrelay.jar.sha256`（以及非 probe 时模块 ZIP 的 sha256）应完全相同。时间戳、随机运行目录不进入成品。为避免合并进行中的源码产生不一致快照，最终验收前应停止所有源码编辑；快照隔离编译，但不是文件系统级原子快照。

## 离线主机测试

```sh
python3 scripts/test-host.py \
  --tools /root/workspace/verify-libs \
  --jdk /root/workspace/jdk-local/amazon-corretto-17.0.21.1.2-linux-aarch64 \
  --host-json /root/workspace/host-libs/android-json.jar \
  --node-modules /root/workspace/ui-test-env/node_modules
```

测试不联网获取依赖。缺少 JDK、Android/邮件/JSON JAR、Node 或指定版本 jsdom 会明确失败。`--node` 可指定 Node 可执行文件；只有显式 `--skip-web-race` 或 `--skip-web` 才跳过相应套件，报告会列出跳过项，不能宣称全量测试通过。

目前自动运行 RulesTest、SampleMailTest、SmsMailTest、AutoMailTest、MaintenanceTest、LifecycleTest、QueueConfigTest、WebUiTest 和 WebUiRaceTest。AutoMailTest直接调用生产SMTP邮件构造、序列化并解析MIME，不建立网络连接；SmsMailTest验证真实短信模板而非仅模拟模板。生命周期测试只验证状态/重试策略，队列配置测试只使用合成 JSON 和纯设置合并逻辑，不打开数据库或执行渠道发送。第一阶段只用 Android SDK 和邮件依赖将生产源码编译到独立 `build/host-<随机串>/classes-production`，不让测试桩掩盖真实 Android 接口；第二阶段才将测试与桩编译到 `classes-host`。运行时 host classes 前置于 production classes，主机 JSON 前置于 Android SDK Stub。测试读取公开配置模板的副本，合成日志和临时配置均位于该运行目录；不会运行 Android Main/SelfTest 或 LogTailBench。WebUI 测试和工程 HTML 也复制到独立运行目录并记录哈希，以虚构响应运行 Node VM/jsdom，不连接设备桥接。新增 Java 测试会被编译，但新入口必须审查后加入明确运行清单，不自动执行任意 `main`。

通过会输出 `HOST_TESTS_OK` 和 `test-report.json`。主机通过只证明合成回归结果，不等同于 Android 权限、首次解锁、重启自启、OEM 后台限制、真实发送或长待机验收。

## 真机验证的环境注意事项

Android shell 与这里的 Ubuntu/JDK 构建环境不同。维护者在本机真机验证中观察到：某些 shell 即使 UID 为 0，也未继承 `BOOTCLASSPATH`；此时 `app_process` 可能没有业务输出却返回 0。退出码 0 本身不能证明探针或守护进程实际执行成功。设备验证需由操作者单独核对 Android 运行环境、预期输出及服务状态；已确认可从 `system_server` 的进程环境仅提取该变量作为环境修正依据，切勿转储整个环境或把设备配置混入构建报告。Linux 构建和主机测试脚本不执行这一步，不操作手机，也不把环境问题掩盖为测试通过。

## 安装包核对与独立设备夹具

```sh
python3 scripts/check-package.py build/linux-<本轮目录>/smsrelay-0.2.2-rc4.zip
python3 scripts/build-device-tests.py --tools "$TOOLS" --jdk "$JDK"
```

检查器核对14项白名单、普通文件类型/权限、LF、模板配置与当前源码版本、DEX版本、依赖许可证及SHA文件。API25允许DEX037，不能误以为只有035才有效。它不会解压到手机或执行安装。

设备夹具另生成`smsrelay-device-tests.jar`及`device-test-build.json`。生产类仍来自正式构建快照，设备测试类单独编译再合并；该JAR不是模块安装包，不能替换正式模块使用，也不上传为发布资产。脚本只构建，不会自动执行设备测试。

- `dev.smsrelay.ControlSocketTest HOME [bench [旧模块JAR]]`：使用全新`/data/local/tmp/smsrelay-control-fixture-*`，以root运行；全部合成请求，不读真实短信、不联网。`bench`将首请求与后续7次分别输出；使用独立waitFor等待线程，避免Android带超时waitFor的100ms轮询量化误差。不要用测试本身的等待粒度宣传性能收益。
- 正式JAR的`dev.smsrelay.Main selftest HOME`与`dev.smsrelay.GateTest HOME`只接受相应隔离路径。SelfTest需要准备启用虚构渠道的合成配置，不能复制正式凭据；输出必须包含完整`SELFTEST_OK`或`GATE_TEST_OK`，仅exit 0不算通过。
- `dev.smsrelay.DeliveryFixture HOME`是**需要机主明确授权**的单独渠道准备工具：只读正式配置，将渠道复制进全新Root私有临时目录，关闭所有真实事件路线并禁用重试。它不自行发送；后续显式`test-both`才发送合成消息。测试完须停止实例并删除这个精确临时目录（含任务设置中的凭据），不能将其数据库/配置上传。
- `dev.smsrelay.UpgradeAudit BACKUP_DB`以SQLite `OPEN_READONLY`对比Root备份和现行任务，仅输出聚合计数与完整性结论，不输出正文/目标/凭据。备份必须先有序停止服务，不能直接复制运行中的SQLite文件当一致性备份。

本轮成品及结果见[TESTING](TESTING.md)。ARM32、其他ROM和真实延迟解锁不因Linux构建成功而获得兼容性认证。

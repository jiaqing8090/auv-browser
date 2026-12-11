# auv 浏览器

Android WebView 浏览器，支持独立标签页、恢复上次打开的网址、历史、书签、页面查找、桌面站点、文件选择、全屏视频和系统下载列表。

- 广告拦截默认开启，按内置域名及子域名拦截网页子资源，可在设置关闭。
- 在 **设置 → AI 服务商** 填入 OpenAI 兼容 HTTPS 基础地址、模型 ID 和 API Key。浏览器里的 AI 面板可拖动、关闭，支持多轮对话。附加当前页正文需要主动选择并确认发送。
- 在 **设置 → MCP 服务** 保存 Streamable HTTP 的 HTTPS 端点和可选 Bearer Token。通过 **查看工具** 获取工具列表，填写 JSON 参数并确认后执行。服务凭据经 Android Keystore 加密保存。
- 启动时查询 GitHub Releases。发现更新时可点击版本提示下载，在下载列表打开 APK，由 Android 安装器确认。

当前采用单个 AI 服务配置和单个 MCP 服务配置。MCP 工具由用户手动调用。广告规则采用域名匹配。登录后可调用隔离代码沙盒，支持 Python、Node.js、Java、Go、Rust、PHP；各语言 OCI 镜像由管理员后台单独拉取。执行任务使用独立 Podman/Docker 容器，禁网、只读根文件系统并限制 CPU、内存、进程数和时长。

## 云端沙盒环境

AUV 后台提供项目内 Alpine 3.21.3 x86_64 minirootfs 下载、状态与归档管理，归档位于 `sandbox/rootfs/archives/`；软件源可分别配置 Alpine APK、Python pip、Node.js npm，并测速，选择结果写入 Rootfs 对应配置文件。Rootfs 下载后会自动生成项目归档，新服务器可从归档载入。该 Rootfs 管理功能与沙盒执行隔离层分开：用户 Python 任务仍由 Podman/Docker 每任务独立容器执行，Rootfs 不会直接作为宿主机执行环境。

## 构建和发布

配置 JDK 17 和 Android SDK 35 后执行 `gradle :app:assembleDebug`。`VERSION` 统一管理应用版本与 Release 标签。GitHub Actions 使用仓库 Secrets 中的 DIY 签名构建，校验证书后发布 `auv-<version>.apk`。发布下一版时递增 `VERSION`。

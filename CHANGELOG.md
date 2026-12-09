# Changelog

## 0.7.10

- 修书签删除后又复活：墓碑时间戳严格递增，云端同批合并按时间取新，删掉不再回来
- 同一网址再次添加时复活旧墓碑并换新 uid，请求里不再出现重复 uid
- 主菜单的「账号」入口撤掉，仍从设置里进；登录页不再显示后台地址


## 0.7.9

- 更新检查改为先问自己的后台 `/api/version`，管理员在后台填版本号 + 直链即可发更新，仓库转私也能更新
- GitHub 发布接口降级为兜底：后台没填版本时才走，且失败静默不打扰


## 0.7.8

- 主菜单直接加「账号」入口，不再必须钻进设置里找
- 登录/注册页显示当前实际使用的服务端地址，一眼看出连的是哪条线


## 0.7.7

- 云服务地址彻底写死不再读 `cloud.url`，老版本残留的脏域名（已废弃的旧域名）不再接管
- 启动自动清除 `cloud.url` 脏键，装新包即生效，不用手动清数据
- 请求层加入多域名回退（FALLBACK_BASES），主域名解析/连接失败时按序换线下一次


## 0.7.6

- “无法解析服务器地址”报错里带上实际请求的主机名，一眼分清是域名失效还是本机断网
- 云服务地址改为可回退域名池（FALLBACK_BASES），主域名解析失败时按序换线

## 0.7.5
- 注册/登录任何失败都不再吞成「响应格式有误」：服务端原话（用户名已被占用、用户名格式不符、密码至少 6 位、这个账号已被停用）原样弹给用户
- 网络层错误分门别类：无法解析服务器地址 / 连接或响应超时 / 证书校验失败（站点不是云服务）/ 服务返回的不是 JSON（可能命中防火墙或错误页），各报各的，不再混成一句话
- 请求头补 Accept、User-Agent，个别反代需要这两个头才不返回 HTML 错误页

## 0.7.4
- 注册/登录失败时把服务端原话转给用户（用户名被占用、用户名格式不符、密码太短都直接显示成中文提示，不再只弹一句「响应格式有误」）
- 证书不对时明确报「证书校验失败，接触到的站点不是云服务」，不再和网络超时混成一句

## 0.7.3
- 账号页重做成独立卡片式面板：顶部大字「登录 auv」，用户名和密码框白底圆角，底部「登录」实心绿钮 + 「注册新账号」浅色钮，不再是一个光秃秃的 AlertDialog
- 服务器地址写死在包里（Cloud.DEFAULT_BASE），用户打开账号页直接填用户名密码就能登录，不需要知道也不经手任何服务器地址
- 已登录状态改成卡片：用户名大字、本地书签数、最近同步状态，「立即同步」和「退出登录」两个大按钮，退出前弹确认
- 账号菜单项文案区分未登录/已登录：未登录显示「账号 · 未登录（点这里登录）」

## 0.7.2
- 设置里去掉重复的「图像模型」入口：AI 服务商面板已含图像模型、视频模型、图像路径、视频路径四项，那个独立入口只能改一个字段，还容易让人以为配完就能生图
- 图像模型关键字扩容：新增 nano-banana、banana、cogview、hidream、t2i、text2image、playground、janus、pixart、lumina、gpt-image、sd- 等，22 个常见图像模型名全部认得（已验证），对话模型不误判
- 关键字表合成一份：菜单筛选、自动选模型、失败时的候选提示共用 MainActivity.matchesKind，不再各处维护两份走岔
- 点「图像」筛不出模型时不再只弹一句 toast，直接列出全部模型让用户自己挑，标题写明总数

## 0.7.1
- 生图重写为「形状列表 + 单次调用」：OpenAI 标准 /images/generations 排最前，依次是 b64_json、极简、url、aspect_ratio、generation_config、/image/generations、/images/generate、对话式 /chat/completions，逐个试，谁通用谁
- 每个形状都自动补 /v1 前缀回退：base 带不带 /v1 都能命中，换任何中转都不用手改路径
- 生图失败时把每条路径的真实报错（HTTP 码 + 服务端原话）逐条列出，不再只显示「接口不可用」
- 视频提交同样加了 /v1 路径回退
- 视频保存提示更明确：相册 Movies/auv，点卡片直接播放

## 0.7.0
- 生成结果直接落进系统相册：视频 Movies/auv、图片 Pictures/auv，相册和文件管理器都能看到
- AI 面板里视频变成卡片：自动取首帧做缩略图，带「播放」按钮，点了直接系统播放器打开
- 图片预览支持 content:// 地址
- Android 9 及以下自动申请存储权限

## 0.6.9
- 图像模型位误填视频模型（grok-imagine-video 之类）时自动换成真正的图像模型
- 生图失败时把服务商支持的图像模型名列出来，直接照着填
- 生图再加三种极简请求体（只发 model+prompt / response_format=url / aspect_ratio），应付「Invalid request parameter」

## 0.6.8
- 生图 / 生视频改成协议自适应：/images/generations、/chat/completions(modalities)、/image/generations、/images/generate、/videos、/video/generations、/videos/generations、/video/create 逐个试探，成功的路径自动记住，换中转不用改代码
- 视频任务完成但没有直链时，自动去 /videos/{id}/content 之类端点取文件（修掉「任务完成却没成片」）
- 模型名按种类互斥：grok-imagine-video 不会再被当成图像模型
- 设置里可以手填图像/视频接口路径覆盖自动试探

## 0.1.0
- Initial auv Android browser shell
- WebView browsing and navigation
- Host-based advertisement blocking
- GitHub release update check
- AI/MCP entry point reserved

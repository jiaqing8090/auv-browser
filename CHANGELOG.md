# Changelog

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

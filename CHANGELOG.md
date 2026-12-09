# Changelog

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

# auv Browser

Android intelligent browser foundation: WebView browsing, tab shell, ad blocking, AI/MCP-ready settings, and GitHub release updates.

## Build

```bash
gradle :app:assembleDebug
```

The version source is `VERSION`. CI reads it and publishes `auv-<version>.apk` on every change to `VERSION` or `main`.

## Current features

- WebView browser with navigation controls
- URL/search bar
- Ad blocking through host-based request filtering
- Popup/new-window handling
- Download manager integration
- Desktop mode toggle
- Dark mode toggle
- AI provider and MCP settings placeholders
- Release update check against GitHub Releases API

## Roadmap

AI floating panel, provider adapters, MCP permission broker, bookmarks/history persistence, and stronger filter-list support.

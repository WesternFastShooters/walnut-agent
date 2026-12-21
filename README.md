# 核桃 Agent · Walnut Agent

> 活不沾身：把杂事交给 Agent，把时间留给自己。

基于深度剪裁版 DeepSeek Harness (0.3.x) 构建的个人 Super-Agent（Monorepo）。

## 目录结构

```text
walnut/
├── deepseek-harness/
│   ├── packages/
│   │   ├── walnut-agent-engine/   # 核桃 Agent核心引擎（前台受理 + 后台项目经理 Worker + 内置 Code Mode + 手机桥接）
│   │   └── ...             # 深度剪裁后的纯净 DSH 底座（零 Windows / Team / Client / Host / API / Office / 终端包）
│   └── vendor/             # Cordis / Cosmokit / Schemastery 极简内核
└── apps/
    └── android/            # 纯 Kotlin + Jetpack Compose 安卓原生前端
```

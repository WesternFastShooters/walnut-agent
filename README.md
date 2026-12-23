<div align="center">

<img src="docs/assets/walnut-logo.png" width="128" height="128" alt="核桃 AI Logo" style="border-radius: 28px;" />

# 核桃 AI · Walnut Agent

### 装在手机里的修仙「随身老爷爷」
**听你所听，懂你处境，顺手把杂事办了。**

*活不沾身：把琐事交给核桃，把生活还给自己。*

<p>
  <img src="https://img.shields.io/badge/Android-原生体验-141413?style=flat-square&logo=android&logoColor=E8916A&labelColor=1F1E1C" alt="Android" />
  <img src="https://img.shields.io/badge/隐私-记忆全存本地-141413?style=flat-square&labelColor=1F1E1C" alt="Local First" />
  <img src="https://img.shields.io/badge/自带%20Key-零人工限额-141413?style=flat-square&labelColor=1F1E1C" alt="BYOK" />
  <img src="https://img.shields.io/badge/门槛-安装即用免部署-E8916A?style=flat-square&labelColor=1F1E1C" alt="Zero Setup" />
</p>

<br />

<img src="docs/assets/hero-banner.jpg" width="100%" alt="核桃 AI · 装在手机里的随身老爷爷" />

</div>

---

> 💡 **Open to Work**：作者正在寻找 **大模型应用 / AI 工程 / Personal Agent** 方向的工作机会，欢迎团队联系：[whfzgyx@gmail.com](mailto:whfzgyx@gmail.com)

## 为什么是「随身老爷爷」？

**核桃 AI 想成为你兜里的「外置大脑」。**
就像修仙小说里那位阅历拉满、随时在线的随身老爷爷：它真正参与到你的日常生活里，知道你此刻正面对什么人、卡在什么事上；该闭嘴时安静旁听，该点拨时一针见血，实在要跑腿时，还能直接在手机里替你把活干了。

| 维度 | 传统 AI 聊天工具 | 核桃 AI（Walnut Agent） |
| :--- | :--- | :--- |
| **交互方式** | 被动等提问，每次重新解释背景 | **7×24 伴随感知**，听现场、读通知，天然懂上下文 |
| **真实场景** | 只会写文章、写代码 | **开会、面试、社交、琐事**，随时递上 1–2 句救场提词 |
| **做事方式** | 只动嘴，操作还得你自己点 | **后台静默跑腿**，不抢主屏，办完直接回传结果 |
| **记忆与隐私** | 对话一长就忘，数据留在云端 | **记忆与声纹全存本机**，夜间悄悄进化，换模型不丢记忆 |

---

## 它在你的生活里怎么发光？

<p align="center">
  <img src="docs/assets/scenarios-showcase.jpg" width="100%" alt="听你所听 · 活不沾身 · 夜间进化" />
</p>

### 👂 听你所听，关键时刻递一句「神助攻」
开会、面试、谈合作、应付复杂人情局——核桃在手机端用**本地声纹**分得清「你」和「旁人」。平时静默不打扰；开启主动响应后，只在需要时悄悄弹出一两句高情商提词，帮你稳住场面。

### ⚡ 活不沾身，琐事丢进去就不用管了
打开就是一条微信级的极简聊天流，没有花里胡哨的菜单。连丢几个话题照样秒回；需要查资料、整理文件或跨 App 跑腿的复杂事，自动转去后台并行处理，做好了直接把结果推回给你。

### 🛡️ 能帮你操作手机，但底线比你还死
我们不拿“强控手机”当噱头，而是把它做成**克制、靠谱的保底手脚**：
- **浏览查信息**：后台悄悄做完，不抢你正在看的屏幕；
- **对外发消息 / 删除内容**：先在气泡里写清发给谁、发什么，等你亲手点 **「允许本次」** 才动；
- **花钱、转账、下单、删照片、改安全设置**：**绝对硬停手**，绝不代劳，交给你亲手搞定。

### 🧠 越处越默契，记忆永远只属于你
聊完拍板的事自动沉淀成带日历的**「活摘要」**，过半年也能一秒翻到。晚上充电息屏时，它会在后台默默复盘你的习惯，越用越顺手。**所有生活记忆全存你自己的手机里**，自带 API Key，无每日限额，安装即用、连爸妈都能直接上手。

---

## 克制而温暖的界面

<p align="center">
  <img src="docs/assets/ui-preview.png" width="100%" alt="核桃 AI 亮暗双屏界面预览：象牙白 #FAF9F5 与暖黑 #141413，杏橙 #E8916A 点睛" />
</p>

---

## 下一步：走得更近一点

- **👁️ 从「听你所听」到「看你所看」**：补齐多模态具身感知，真正陪你看见眼前的世界。
- **🎙️ 叫一声就到**：更自然的自定义唤醒词与主用户声纹识别，跨应用随叫随到。
- **💡 更懂人情世故**：持续沉淀贴近真实职场与生活的语料，让这位随身老爷爷真正知分寸、懂人心、能办事。

---

<details>
<summary><b>📦 开发者指南：项目架构与文档目录</b></summary>

基于深度剪裁版 **DeepSeek Harness (0.3.x)** 构建，Android 客户端采用纯 **Kotlin + Jetpack Compose** 原生开发，内嵌本地 Node 引擎，零云端中转依赖。

```text
walnut-agent/
├── apps/android/                  # 核桃 AI 安卓原生客户端（Kotlin + Jetpack Compose）
├── deepseek-harness/
│   ├── packages/
│   │   └── walnut-agent-engine/   # 核心引擎（双前台受理 + 后台 Worker + 本地记忆 + 手机桥接）
│   └── vendor/                    # 极简内核底座
└── docs/
    ├── assets/                    # 品牌 Logo 与视觉资源
    ├── SPEC.md                    # 业务 Spec 与安全红线
    ├── MULTI_AGENT_SPEC.md        # 多 Agent 与「听你所听」架构规范
    └── CONNECTORS_SPEC.md         # 外部连接器规范
```

</details>

---

## 关于作者 & 联系我

我是 Walnut Agent（核桃 AI）的作者，目前正在寻找 **LLM 应用开发 / AI 工程 / Personal Agent** 方向的工作机会。如果你对这个项目感兴趣，或者团队正在招人，欢迎直接邮件联系：

- **Email**：[whfzgyx@gmail.com](mailto:whfzgyx@gmail.com)

# 核桃 Agent · 应用联动 Spec（v1.1 终版 · 可直接开工）

> 一句话：用户在聊天里说要用哪个应用，Agent 自己准备工具、缺登录态时在聊天气泡里请用户点一下，之后一直能用。用户永远看不到 MCP / CLI / Skill / 插件 / 连接器 / DSH 等技术概念。

本 Spec 是 [SPEC.md](SPEC.md) 的子规格，冲突时以 `SPEC.md` 为准。本文档已逐行对齐 `walnut-agent-engine`、`deepseek-harness` 与 `apps/android` 真实源码，可直接交由 Coding Agent 分期实施。

---

## 1. 目标与非目标

### 1.1 目标
- **零暴露**：设置页、侧边栏、OAuth 回调页及任何用户可见文案严禁出现 `应用连接 / MCP / CLI / Skill / 插件 / OAuth / Token / DSH`；设置页**零改动**（严禁改 `SettingsScreens.kt`）。
- **按需自备**：用户提到外部应用（Canva、飞书、GitHub、Figma……），Agent 自动选择通道并在后台静默准备。
- **可控发现（禁止满沙箱找工具）**：Skill、MCP、CLI 由引擎分层管理并通过渐进协议告知后台 Worker，严禁在 `sandbox_exec` 中搜索或直调受控 CLI。
- **聊天内登录**：缺登录态时，在发起任务的聊天气泡内嵌「连接卡」，用户点一下完成，挂起任务自动续跑。
- **本地加密与红线守恒**：凭证只存本机、不进备份；登录后的对外发送 / 删除 / 涉钱动作受 `SPEC.md` 三档安全边界与锁屏红线约束。

### 1.2 非目标
- 不做应用市场、连接列表、已授权应用管理页。
- 不允许 Agent 从公网随意安装未登记工具；不逆向、不抓包、不代填密码与验证码。

---

## 2. 用户体验与卡片交互

1. **完整体验**：用户说「帮我看看今天飞书上有哪些会」→ 聊天流出现后台进度「正在准备飞书…」→ 首次使用在**该任务气泡内嵌**连接卡（标题「需要连上你的飞书」+ 用途说明 + 主按钮「去连接」+ 次按钮「先不用」；侧边栏任务状态显示「等你连接飞书」）→ 点「去连接」打开飞书 App 或 Custom Tabs 点同意 → 自动回跳 Walnut，卡片原地变绿「已连上飞书（张三）」（若平台未返回昵称则显示「已连上飞书」），挂起任务自动续跑出结果。
2. **防打扰与防钓鱼**：
   - 同一应用多任务并发缺登录时只弹**一张**卡，完成后全部放行。
   - 卡片只允许渲染能力清单 `allowedAuthHosts` 白名单内的 `https://` 链接。
   - 有设备码时大字展示，点「去连接」自动写入剪贴板。
   - 同一任务内用户点「先不用」后不再重复弹卡，自动改走兜底方案并说明。
   - 文案严格三语（简 / 繁 / 英）。
3. **一句话管理**：
   - 「退出飞书 / 别连 Canva 了」→ 远端注销（支持时）+ 删本地凭证 + 卸载运行时资源，回复「已退出」。
   - 「我飞书登的哪个号」→ 回复昵称/邮箱（无昵称则回复「已连接，平台未提供账号名」）。
   - 「换个飞书号」→ 退出后重弹连接卡。

---

## 3. 接入通道与优先级

优先级严格为 **A → B → D → C → E → F**（能不进沙箱就不进，能不要云端就不要）：

| 通道 | 适用 | 登录方式 | 令牌落点 | 示例 |
|---|---|---|---|---|
| **A. 远程 MCP + DCR** | 支持 OAuth 2.1 动态注册的远程 MCP | 本机回环回调（RFC 8252），零云端 | 引擎加密库，永不进沙箱 | Canva (`https://mcp.canva.com/mcp`) |
| **B. 远程 MCP/API + 预注册** | 需预注册客户端或 DCR 白名单受限 | 优先设备流 / 无密钥 PKCE；必带密钥时走云端无状态中转 | 引擎加密库，永不进沙箱 | Figma、GitHub Remote |
| **D. 环境变量令牌 CLI** | CLI 支持环境变量读短期令牌 | 引擎侧授权（如 GitHub 设备流），执行时注入单次短期 `accessToken` | 引擎加密库；沙箱进程内仅持单次短期令牌 | `gh` (`GH_TOKEN`) |
| **C. 自管令牌 CLI** | CLI 自行保存并刷新令牌 | 流式截获白名单域名 URL/设备码转连接卡 | 专属持久目录 `<filesDir>/walnut-apps/config/<appId>/` | `lark-cli` (Device Flow) |
| **E. 网页会话** | 无开放 API 但有完整网页版 | 宿主内置浏览器由用户亲自登录，会话常驻 | 宿主浏览器 Cookie，不导出进沙箱 | 无 API 网页服务 |
| **F. 控手机兜底** | 纯手机 App、强风控、券商银行 | 复用本机已登录 App | 无 | 同花顺、东方证券、微信 |

---

## 4. Skill / MCP / CLI 分层管理与渐进发现

### 4.1 资产隔离
- **Skill（说明书）**：落盘 `<dataDir>/skills/connector-<appId>/SKILL.md`（子指南放 `references/`）。不以 `frontdesk-` 开头，自动被 `src/rsi/skill-audience.mjs` 屏蔽出前台，仅后台 Worker/Subagent 可见。
- **MCP（远程工具）**：经 `ctx.mcpClientHost.mount()` 动态挂载且强制 `toolLoading: 'on-demand'`，持久化至 `<dataDir>/connectors/installed.json`。**按会话解锁隔离**：`worker-manager.mjs` 为每个 Worker/Subagent 维护 `unlockedApps = new Set()`，监听 `tools/change` 动态 `restrict({ deny })` 精确屏蔽所有未解锁的 `mcp__<appId>__*` 工具，并在 `system-prompt/assemble` 过滤未解锁的 `mcp:<appId>*` 段落。
- **CLI（二进制与配置）**：二进制存 `<filesDir>/walnut-apps/bin/<appId>/<version>/`（`chmod 0555` 弱只读保护，注意 PRoot `-b` 非内核级只读），C 通道配置存 `<filesDir>/walnut-apps/config/<appId>/`。**普通 `sandbox_exec` 绝不挂载这两个目录**；仅 `app_cli_exec(appId, argv)` 在过完风控后单独挂载对应 `appId`。

### 4.2 渐进发现流程
1. **前台 Agent**：在 `src/channel-manager.mjs` 屏蔽 `WORKER_CONNECTOR_TOOLS`、`mcp__*` 和 `'walnut:connector-index'` 提示词段落，保持前缀 KV Cache 稳定；在 `skills/frontdesk-dispatch-judgement/SKILL.md` 加规则将外部应用诉求直派后台 Worker。
2. **后台 Worker**：提示词只注入极短索引 `walnut:connector-index`（每应用 1 行），仅暴露 4 个固定工具：`app_prepare`、`app_cli_exec`、`app_account`、`app_disconnect`。
3. **调用 `app_prepare(app_id, need?)` 精确接力**：完成静默装配、登录卡授权、并将 `app_id` 加入当前会话 `unlockedApps` 后，返回下一步精确工具指引（MCP 返回 `loaderTool` + 可用工具名；CLI 返回 `execTool: "app_cli_exec"` + `skillName`；不可用返回 `fallback: "phone" | "web_search"`）。

---

## 5. 能力清单（Catalog）契约

内置默认清单 `src/plugins/connectors/default-catalog.json`，支持热更新至 `<dataDir>/connectors/catalog.json`（Ed25519 验签失败保留旧版）；安装包必须精确 SemVer + SHA-256 校验；支持 `revokedVersions` 自动卸载。

### 5.1 Phase 1（A 通道 · Canva）与 Phase 2（C 通道 · 飞书）完整示例
```json
{
  "schemaVersion": 1,
  "revokedVersions": {},
  "apps": [
    {
      "id": "canva",
      "displayName": { "zh": "Canva", "zh-Hant": "Canva", "en": "Canva" },
      "aliases": ["canva", "可画"],
      "summary": { "zh": "海报、演示文稿与平面设计" },
      "channel": "A",
      "mcp": {
        "transport": "streamable-http",
        "url": "https://mcp.canva.com/mcp",
        "toolLoading": "on-demand",
        "oauth": {
          "credentialKey": "mcp-client/canva",
          "scope": "",
          "allowedAuthHosts": ["www.canva.com", "canva.com", "mcp.canva.com"]
        }
      },
      "actions": [
        { "rawToolRegex": "^(list|get|search|find|read|export)_", "risk": "read" },
        { "rawToolRegex": "^(create|generate|update|edit)_", "risk": "write" },
        { "rawToolRegex": "(share|publish|send|invite)", "risk": "external-send" },
        { "rawToolRegex": "(delete|remove)", "risk": "delete" }
      ],
      "fallback": "web_search"
    },
    {
      "id": "feishu",
      "displayName": { "zh": "飞书", "zh-Hant": "飛書", "en": "Lark" },
      "aliases": ["飞书", "lark", "feishu"],
      "summary": { "zh": "日程、云文档、消息、多维表格与任务" },
      "channel": "C",
      "cli": {
        "binName": "lark-cli",
        "version": "1.0.29",
        "artifacts": {
          "linux-arm64": { "url": "https://.../lark-cli-1.0.29-linux-arm64.tar.gz", "sha256": "<64-hex>" }
        },
        "useDedicatedHome": true,
        "egressDomains": ["open.feishu.cn", "open.larksuite.com", "accounts.feishu.cn", "*.feishu.cn"],
        "auth": {
          "allowedAuthHosts": ["open.feishu.cn", "accounts.feishu.cn", "applink.feishu.cn"],
          "statusArgv": ["auth", "status", "--json"],
          "initArgv": ["config", "init", "--new"],
          "loginArgvTemplate": ["auth", "login", "--scope", "{scopes}"],
          "logoutArgv": ["auth", "logout"],
          "urlRegex": "https://(?:open|accounts|applink)\\.feishu\\.cn/[^\\s\"'<>]+",
          "scopeMap": {
            "calendar.read": { "scope": "calendar:calendar:readonly", "purpose": { "zh": "查看你的日程" } },
            "doc.read": { "scope": "docx:document:readonly", "purpose": { "zh": "查看你的云文档" } }
          }
        },
        "skillBundle": { "url": "https://.../lark-suite-skill-1.0.29.tar.gz", "sha256": "<64-hex>" }
      },
      "actions": [
        { "argvPrefix": ["im", "+send"], "risk": "external-send" },
        { "argvPrefix": ["im", "+reply"], "risk": "external-send" },
        { "argvPrefix": ["mail", "+send"], "risk": "external-send" },
        { "argvRegex": "\\+delete|remove", "risk": "delete" },
        { "argvRegex": ".*", "risk": "read" }
      ],
      "fallback": "phone"
    }
  ]
}
```

---

## 6. 存储、代理与安全红线

### 6.1 凭证存储（严格遵守 DSH `CredentialProvider` 契约）
- `WalnutCredentialProvider extends CredentialProvider` 必须实现全部 9 个抽象方法：
  1. **`resolve(ref)` / `describe(ref)` 必须回退 `process.env[ref]`**（防止挂载 `ctx.credentials` 后阻断 `DEEPSEEK_API_KEY` 与 `web_search`）。
  2. **`modifyRecord(key, fn)` / `deleteRecord(key)` 提交落盘后必须调用父类 `this.notifyRecordUpdated(key)`**（保证 `authorization.begin()` 观察到提交、MCP 触发重连）。
  3. **原样透传（opaque）`GrantRecord.payload`**：绝不改写 `mcp-client/<id>` 与 `mcp-client/<id>-client-<sha256>` 的 Zod 结构；Walnut 自身元数据（如账号昵称/邮箱）单独存 `walnut-connectors/<appId>`。
  4. **串行写队列 + 本机 Keystore 加密**：密文按整库落盘于 `<dataDir>/connectors/vault.enc.json`（`{ "version": 1, "iv": "<b64>", "ciphertext": "<b64>", "tag": "<b64>" }`）；加解密经 `PhoneBridgeServer` 调 Android Keystore（单测允许注入测试密钥，生产无 Keystore 时 fail-closed 报错）。
- **D 通道注入说明**：已核对 `SandboxNetworkProxy.kt` 对 HTTPS 仅做 `CONNECT` 隧道，内置占位符替换不能用于 HTTPS；D 通道通过单次进程短期环境变量注入 `accessToken`（不落盘、不传 `refreshToken`）。是否做自有 CA TLS 终结另作评估。
- **备份与恢复**：`WalnutBackupEngine.kt` 导出跳过 `connectors/vault.enc.json` 与 `connectors/installed.json` 的凭据关联态；**`import(replace = true)` 恢复时必须同时清空 `<filesDir>/walnut-apps/config/`**。

### 6.2 动作风险分级、锁屏与防注入（`tools/pre-execute`）
统一拦截 `mcp__<appId>__*` 与 `app_cli_exec`，经现有 `ApprovalService` → `approval-bridge.mjs`：

| 风险 | 判定来源 | 决策 |
|---|---|---|
| `read` | 清单 `actions` 或 MCP `readOnlyHint === true` | `next()` 直接执行 |
| `write` | 清单 `actions` 显式声明 | 正常 `next()`（结果卡片支持撤销时展示撤销）；**若当前任务已进入外部不可信数据污点态，升级为 `ask`** |
| `external-send` | 清单 `actions` 或**未知未标注工具（保守默认）** | `{ kind: 'ask', reason, displayReason }` 弹「允许本次」（摘要写清对象与内容） |
| `delete` | 清单 `actions` 或 MCP `destructiveHint === true` | `{ kind: 'ask', reason, displayReason }` 弹「允许本次」 |
| `money` | 清单 `actions` | `{ kind: 'deny', reason: 'money_redline' }` 硬拦截交人 |

- **必补的 4 个真实代码对齐项**：
  1. **MCP annotations 透传**：在 `mcp-client/src/tools.ts`（或 `mcp-runtime.mjs` 旁路映射）保留 MCP 工具的 `readOnlyHint` / `destructiveHint` 供 `action-guard` 读取。
  2. **修复 `approval-bridge.mjs` 多语展示**：修正 `approval-bridge.mjs:81` 正确解包 `{ zh, 'zh-Hant', en }` 对象型 `displayReason`（避免渲染出 `[object Object]`），并由 `action-guard` 把可读的对象/内容摘要直接写入 `displayReason`。
  3. **真实锁屏判定**：在 `WalnutDeviceStateTracker.kt` 与 `phone-bridge-client.mjs` 新增 `locked: KeyguardManager.isKeyguardLocked` 字段；`!screenOn || locked`（或获取设备状态失败时 fail-closed）一律拒绝 `external-send`/`delete`/`money`，定时任务缺登录时不弹卡改为发本地通知。
  4. **隐私污点代理协同（`PrivacyTaintRegistry`）**：若本轮前序查过短信/相册触发了 Android 端隐私污点，外部联动请求被 `nodeEgressProxy` 403 阻断时，引擎将其翻译为人话提示（“刚读过短信或相册，为保护隐私暂不允许对外传输”），不静默绕过隐私红线。
- **提示词注入防线（可单测）**：任意 `mcp__<appId>__*` 或 `app_cli_exec` 返回非空外部内容后，在 `tools/post-execute` 标记该 `agent.id` 为 `externalTainted = true`；该任务后续所有 `write` 升级为 `ask`，`external-send` 强制单次确认。

---

## 7. 精确接口契约（Coding Agent 直接照写）

### 7.1 Engine ↔ Android HTTP / SSE 协议
- **SSE `connect.requested`**：
  ```json
  {
    "card": {
      "id": "conn-1766000000-1",
      "taskId": "task-xxx",
      "channelId": "everything",
      "appId": "canva",
      "appName": "Canva",
      "purpose": "用来帮你设计海报",
      "url": "https://www.canva.com/...",
      "code": null,
      "status": "pending",
      "createdAt": 1766000000000,
      "expiresAt": 1766000600000
    }
  }
  ```
- **SSE `connect.resolved`**：
  ```json
  {
    "card": {
      "id": "conn-1766000000-1",
      "taskId": "task-xxx",
      "appId": "canva",
      "status": "connected | cancelled | expired | failed",
      "account": { "label": "张三" },
      "reason": ""
    }
  }
  ```
- **Engine HTTP**：
  - `GET /api/connect/pending` → `{ "connects": [ /* pending cards */ ] }`
  - `POST /api/connect/:id/respond` → 入参 `{ "action": "skip" | "retry" | "submit", "value"?: "..." }`；返回 `{ "ok": true, "card": { ... } }`
  - `GET /mcp/oauth/callback/*` 与 `GET /oauth/*` → **置于 `server.mjs` 的 `Origin` 403 校验与 `/api/*` Bearer 鉴权之前**，转发给 `webserver/request`；包装 `res` 将 `mcp-client` 原始 `"回到 DSH"` 200 HTML 替换为 `302 Location: walnut://oauth/done`（带无技术词中文回跳兜底页）。
- **Android `PhoneBridgeServer` Vault 接口**（复用现有 `127.0.0.1` + Bearer 鉴权）：
  - `POST /vault/encrypt`：入参 `{ "plaintext": "<utf8>" }` → 返回 `{ "ok": true, "version": 1, "iv": "<b64>", "ciphertext": "<b64>", "tag": "<b64>" }`
  - `POST /vault/decrypt`：入参 `{ "version": 1, "iv": "<b64>", "ciphertext": "<b64>", "tag": "<b64>" }` → 返回 `{ "ok": true, "plaintext": "<utf8>" }`

### 7.2 后台 Worker 4 个工具精确 Schema
1. **`app_prepare`**：入参 `{ app_id: string, need?: string }` → 返回 `{ ok: boolean, status: "ready" | "cancelled" | "expired" | "failed" | "enterprise_blocked" | "unsupported", mode?: "mcp" | "cli", appId: string, accountLabel?: string, loaderTool?: string, availableTools?: string[], execTool?: "app_cli_exec", skillName?: string, usageHint?: string, fallback?: "phone" | "web_search", reason?: string }`。
2. **`app_cli_exec`**（Phase 2）：入参 `{ app_id: string, argv: string[], timeout_ms?: number }` → 返回 `{ ok: boolean, exitCode: number, stdout: string, stderr: string, timedOut: boolean, error?: string }`。
3. **`app_account`**：入参 `{ app_id: string }` → 返回 `{ connected: boolean, appId: string, accountLabel?: string, email?: string }`。
4. **`app_disconnect`**：入参 `{ app_id: string }` → 返回 `{ ok: boolean, appId: string, revokedRemote: boolean }`。

---

## 8. 精确代码改动清单与挂载顺序

### 8.1 引擎侧（`deepseek-harness/packages/walnut-agent-engine`）
1. **`package.json`**：增加 `"@deepseek-ai/dsh-authorization": "workspace:*"`。
2. **新增统一插件 `src/plugins/connectors/`**（入口 `index.mjs`，`name = 'walnut-connectors'`）：
   - `default-catalog.json` + `catalog.mjs`
   - `credential-store.mjs`（`WalnutCredentialProvider extends CredentialProvider`）
   - `webserver-adapter.mjs`（实现 `webServer` 服务，提供 `setOrigin(origin)` 供 `server.listen()` 后回填实际端口）
   - `auth-hub.mjs`（统一管理连接卡、并发锁合并、域名白名单校验、10 分钟 `.unref()` 超时、连续 3 次失败熔断）
   - `mcp-runtime.mjs`（调用 `ctx.mcpClientHost.authorization(validatedCfg, onChanged)`；监听 `phase === 'waiting-browser'` 将 `authorizationUrl` 交给 `auth-hub` 弹卡，取消调 `owner.cancel(view.id)`；动态 `mount` + 持久化 + 维护 `unlockedApps`）
   - `cli-runtime.mjs`（Phase 2：二进制校验安装 + Skill 写入 + C/D 通道认证与重试）
   - `action-guard.mjs`（`tools/pre-execute` 五档分级 + 锁屏拦截 + `tools/post-execute` 污点标记）
   - `tools.mjs`（注册 4 个工具 + `walnut:connector-index`）
3. **Cordis 严格挂载顺序（`src/index.mjs`）**：
   - **Stage 1**：`WalnutCredentialProvider`（早于所有依赖 `ctx.credentials` 的插件）
   - **Stage 2**：`AuthorizationService`（依赖 `credentials`）+ `WalnutWebServerAdapter`
   - **Stage 5**：`mcpClient.McpClientHost`（已有）→ `walnutConnectors`
   - `server.mjs` 在 `server.listen()` 拿到真实端口后立刻调用 `webServerAdapter.setOrigin('http://127.0.0.1:' + actualPort)`。
4. **精准改动的已有文件**：
   - `src/channel-manager.mjs`：`isFrontdeskDeniedTool` 追加 `WORKER_CONNECTOR_TOOLS`；`isWorkerOnlyPromptSection` 追加 `'walnut:connector-index'`；参考 `pendingPhoneCards` 增加 `pendingConnectCards` 回补气泡内嵌卡片。
   - `src/worker-manager.mjs`：为每个 Worker/Subagent 维护 `unlockedApps`，监听 `tools/change` 动态刷新精确 `deny` 列表，并在 `system-prompt/assemble` 过滤未解锁的 `mcp:<appId>*`。
   - `src/plugins/approval-bridge.mjs`：修复第 81 行解包多语对象 `displayReason`。
   - `src/server.mjs`：接 `connect.requested`/`connect.resolved` SSE、`/api/connect/*`、以及前置免 Origin/Bearer 校验的 `/mcp/oauth/callback/*` & `/oauth/*`。
   - `src/phone/phone-bridge-client.mjs`：补 `vaultEncrypt`、`vaultDecrypt` 及 `getDeviceState` 中的 `locked` 字段。
   - `src/sandbox/sandbox-bridge-client.mjs`（Phase 2）：补 `installAppBinary`、`execAppCli`（流式 NDJSON）。
   - `skills/frontdesk-dispatch-judgement/SKILL.md`：外部应用诉求直派后台 Worker。
   - `../mcp/mcp-client/src/tools.ts`：保留 MCP 工具原始 `annotations`（`readOnlyHint`/`destructiveHint`）供 `action-guard` 读取。

### 8.2 Android 侧（`apps/android`）
1. **`app/build.gradle.kts`**：增加 `implementation("androidx.browser:browser:1.8.0")`（不可用时回退 `Intent.ACTION_VIEW`）。
2. **`AndroidManifest.xml` + `MainActivity.kt`**：给 `MainActivity` 设 `android:launchMode="singleTask"`，注册 `walnut://oauth/done` 与 `walnut://oauth/callback` Deep Link。
3. **`settings/WalnutVaultCrypto.kt` + `phone/PhoneBridgeServer.kt`**：不可导出 `AndroidKeyStore` AES-256-GCM 加解密接口 `/vault/encrypt`、`/vault/decrypt`。
4. **`phone/WalnutDeviceStateTracker.kt`**：`/device-state` 新增 `locked = keyguardManager.isKeyguardLocked`。
5. **`data/WalnutApiClient.kt` + `ui/model/WalnutUiState.kt` + `ui/chat/ChatHomeScreen.kt` + `i18n/WalnutStrings.kt`**：解析连接卡事件，按 `taskId` **内嵌在任务聊天气泡内**（对齐 `PhoneLiveBubbleCard`），优先拉起官方 App Link，否则 `CustomTabsIntent`，有设备码自动复制。
6. **Phase 2 沙箱扩展（`SandboxDirs.kt` + `ProcRunner.kt` + `AndroidSandbox.kt` + `PhoneBridgeServer.kt` + `WalnutBackupEngine.kt`）**：
   - `AndroidSandbox` 新增 `runArgvStreaming(..., maxTimeoutMs = 600_000, onLine)`，`PhoneBridgeServer` 对 `/sandbox/app-cli/exec` 走分块 NDJSON 流式返回并在断连时强杀子进程；
   - `ProcRunner` 新增内部专用 `homeOverride` 字段（不走被禁的 `extraEnv.HOME`）；
   - `execAppCli` 使用独立 per-call 代理策略，**严禁修改全局单例 `SandboxNetworkProxy`**；
   - `WalnutBackupEngine.kt` 导出跳过 `connectors/vault.enc.json`，`import(replace = true)` 清空 `<filesDir>/walnut-apps/config/`。

---

## 9. 分期验收与异常处理

- **Phase 1（Canva A 通道闭环，零云端）**：补齐引擎与 Android 底座 + Canva 跑通。自动化单测覆盖：`DEEPSEEK_API_KEY` 回退不炸、OAuth 回调 302 无 `"DSH"` 字样、双 Worker 并发合并成 1 张卡、钓鱼域名拒载、3 次失败熔断、未解锁 Worker 看不到 `mcp__canva__*`、外部内容污点升级 `write` 为 `ask`、锁屏拒绝、审批卡无 `[object Object]`、前台零暴露。
- **Phase 2（飞书 `lark-cli` + GitHub `gh`，C/D 通道）**：流式截获 URL/设备码、普通 `sandbox_exec` 看不到 `/var/walnut-apps`、增量 scope 授权、`gh` 短期令牌不落盘、备份不含凭证且恢复清空配置目录。
- **Phase 3（Figma B 通道无状态中转 + E 通道网页会话 + 封禁版本）**：~60 行无状态 OAuth 中转、常驻内置浏览器、Ed25519 热更与 `revokedVersions` 自动卸载。

> 实施前 3 项真机前置实测：① Canva DCR 是否接受 `http://127.0.0.1:<port>/mcp/oauth/callback/...`（Phase 1）；② `lark-cli` Linux ARM64 静态包在 proot 沙箱可运行性（Phase 2）；③ 企业飞书个人自建应用放行率（Phase 2）。

import { Service } from '@deepseek-ai/cordis'

function buildCallbackHtml({ ok, returnUrl }) {
  const title = ok ? '已收到授权' : '授权未完成'
  const lineZh = ok ? '已收到授权，正在返回核桃 Agent…' : '授权未完成，请返回核桃 Agent重试。'
  const lineEn = ok ? 'Authorization received. Returning to Walnut…' : 'Authorization was not completed. Please return to Walnut to try again.'
  const metaRefresh = ok && returnUrl
    ? `<meta http-equiv="refresh" content="0;url=${returnUrl.replace(/"/g, '&quot;')}">`
    : ''
  const actionLink = ok && returnUrl
    ? `<p><a href="${returnUrl.replace(/"/g, '&quot;')}" style="color:#111;font-weight:600">点击返回核桃 Agent / Return to Walnut</a></p>`
    : ''
  return [
    '<!doctype html><html><head><meta charset="utf-8">',
    '<meta name="viewport" content="width=device-width">',
    metaRefresh,
    `<title>${title}</title>`,
    '<style>body{font:15px/1.6 system-ui,sans-serif;max-width:30em;margin:20vh auto;padding:0 1.2em;color:#1f2328}</style>',
    '</head><body>',
    `<p>${lineZh}</p>`,
    `<p style="color:#57606a">${lineEn}</p>`,
    actionLink,
    '</body></html>',
  ].join('')
}

/**
 * 将 Walnut 自身的 `server.mjs` 适配为 DSH `webServer` 服务，供 `dsh-mcp-client` OAuth 回调监听：
 * - `setOrigin()` 支持在 `server.listen()` 拿到真实端口后再回填；
 * - 拦截并重写 `mcp-client/src/oauth.ts` 内置含 "DSH" 字样的响应页，彻底守住零露馅红线，并在成功时 302 跳回 `walnut://oauth/done`。
 */
export class WalnutWebServerAdapter extends Service {
  constructor(ctx, config = {}) {
    super(ctx, 'webServer')
    this.origin = config.origin ? String(config.origin).replace(/\/+$/, '') : ''
    this.returnUrl = String(config.returnUrl ?? 'walnut://oauth/done')
    this.redirectOnSuccess = config.redirectOnSuccess !== false
  }

  setOrigin(origin) {
    this.origin = String(origin ?? '').replace(/\/+$/, '')
  }

  getOrigin() {
    if (!this.origin) {
      throw new Error('WalnutWebServerAdapter origin is not initialized yet')
    }
    return this.origin
  }

  /**
   * 由 `server.mjs` 在 `/mcp/oauth/callback/*` 与 `/oauth/*` 路由中调用（早于 Origin 403 与 Bearer 鉴权）。
   * 返回 true 表示已被某个 `webserver/request` 监听器接管处理。
   */
  async handleHttpRequest(req, res) {
    const listeners = this.ctx.events.dispatch('emit', ['webserver/request', req, res])
    if (!Array.isArray(listeners) || listeners.length === 0) {
      return false
    }

    let handled = false
    let interceptedStatus = 200
    let interceptedBody = ''

    const finishSanitized = (statusCode, rawBody = '') => {
      if (res.writableEnded) return
      const bodyStr = String(rawBody ?? '')
      const isReceived = statusCode === 200 && (bodyStr.includes('Authorization received') || bodyStr.includes('已收到授权'))
      if (isReceived && this.redirectOnSuccess) {
        const html = buildCallbackHtml({ ok: true, returnUrl: this.returnUrl })
        res.writeHead(302, {
          location: this.returnUrl,
          'cache-control': 'no-store',
          'content-type': 'text/html; charset=utf-8',
          'content-security-policy': "default-src 'none'; style-src 'unsafe-inline'",
        })
        res.end(html)
        return
      }
      const html = buildCallbackHtml({ ok: isReceived, returnUrl: this.returnUrl })
      res.writeHead(statusCode, {
        'cache-control': 'no-store',
        'content-type': 'text/html; charset=utf-8',
        'content-security-policy': "default-src 'none'; style-src 'unsafe-inline'",
      })
      res.end(html)
    }

    const wrappedRes = {
      writeHead(statusCode) {
        handled = true
        interceptedStatus = statusCode
        return wrappedRes
      },
      setHeader() {
        return wrappedRes
      },
      write(chunk) {
        handled = true
        if (chunk !== undefined) interceptedBody += String(chunk)
        return true
      },
      end(chunk) {
        handled = true
        if (chunk !== undefined) interceptedBody += String(chunk)
        finishSanitized(interceptedStatus, interceptedBody)
        return wrappedRes
      },
    }

    let idx = 0
    const next = async () => {
      if (idx >= listeners.length) return
      const listener = listeners[idx++]
      await listener(req, wrappedRes, next)
    }

    await next()
    return handled
  }
}

export const name = 'walnut-webserver-adapter'

export function apply(ctx, config) {
  return new WalnutWebServerAdapter(ctx, config)
}

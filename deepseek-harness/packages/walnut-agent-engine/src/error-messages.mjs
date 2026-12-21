/**
 * 将 DSH / LLM / 网络层错误码统一翻译为面向终端用户的准确中文文案，
 * 同时保留底层技术细节供折叠“详情”与日志排查使用。
 */

export function extractLlmErrorInfo(err) {
  const code = String(err?.code ?? err?.failure?.code ?? '').trim().toUpperCase()
  const rawMessage = String(err?.message ?? err?.failure?.message ?? (err ? String(err) : '')).trim()
  const status = typeof err?.status === 'number'
    ? err.status
    : (typeof err?.failure?.status === 'number' ? err.failure.status : null)
  return { code, rawMessage, status }
}

/**
 * @param {unknown} err
 * @param {{ scope?: 'chat' | 'worker' }} [options]
 * @returns {{
 *   code: string,
 *   userMessage: string,
 *   errorDetail: string,
 *   retryable: boolean,
 *   actionHint: 'configure_key' | 'check_balance' | 'retry' | 'none',
 * }}
 */
export function formatUserFacingLlmError(err, { scope = 'chat' } = {}) {
  const { code, rawMessage, status } = extractLlmErrorInfo(err)
  const prefix = scope === 'worker' ? '后台任务执行出错：' : ''
  const detailParts = []
  if (code) detailParts.push(code)
  if (status != null) detailParts.push(`HTTP ${status}`)
  if (rawMessage) detailParts.push(rawMessage.slice(0, 200))
  const errorDetail = detailParts.join(' · ')

  switch (code) {
    case 'MISSING_CREDENTIAL':
      return {
        code,
        userMessage: '尚未配置 DeepSeek API Key，请前往「设置 → 模型与引擎」填写后重试。',
        errorDetail,
        retryable: false,
        actionHint: 'configure_key',
      }
    case 'AUTH':
      return {
        code,
        userMessage: `${prefix}DeepSeek API Key 无效或已失效，请检查并重新填写 API Key。`,
        errorDetail,
        retryable: false,
        actionHint: 'configure_key',
      }
    case 'QUOTA':
      return {
        code,
        userMessage: `${prefix}DeepSeek 账户余额或额度不足，请充值后再试。`,
        errorDetail,
        retryable: false,
        actionHint: 'check_balance',
      }
    case 'RATE_LIMIT':
      return {
        code,
        userMessage: `${prefix}模型服务当前请求较多（触发限流），稍等片刻后重试即可。`,
        errorDetail,
        retryable: true,
        actionHint: 'retry',
      }
    case 'SERVER':
      return {
        code,
        userMessage: `${prefix}模型服务暂时繁忙，请稍后重试。`,
        errorDetail,
        retryable: true,
        actionHint: 'retry',
      }
    case 'TIMEOUT':
      return {
        code,
        userMessage: `${prefix}模型响应超时，请检查网络状况后重试。`,
        errorDetail,
        retryable: true,
        actionHint: 'retry',
      }
    case 'STREAM_CLOSED':
      return {
        code,
        userMessage: `${prefix}回复传输到一半连接中断了，请重试。`,
        errorDetail,
        retryable: true,
        actionHint: 'retry',
      }
    case 'TRANSPORT':
      return {
        code,
        userMessage: `${prefix}网络连接异常，暂时连不上模型服务，请检查网络后重试。`,
        errorDetail,
        retryable: true,
        actionHint: 'retry',
      }
    case 'CONTEXT_WINDOW_EXCEEDED':
      return {
        code,
        userMessage: `${prefix}本次对话内容过长，超出了模型单次处理上限，请精简后再试或新建频道继续。`,
        errorDetail,
        retryable: false,
        actionHint: 'none',
      }
    case 'CONTENT_REFUSED':
      return {
        code,
        userMessage: `${prefix}模型拒绝生成该内容，请调整表述后再试。`,
        errorDetail,
        retryable: false,
        actionHint: 'none',
      }
    case 'INVALID_REQUEST':
      return {
        code,
        userMessage: `${prefix}请求参数异常，模型未能处理，请重试或换一种说法。`,
        errorDetail,
        retryable: true,
        actionHint: 'retry',
      }
    default:
      return {
        code: code || 'UNKNOWN',
        userMessage: `${prefix}模型调用遇到临时异常，暂时没能生成回复，请重试。`,
        errorDetail,
        retryable: true,
        actionHint: 'retry',
      }
  }
}

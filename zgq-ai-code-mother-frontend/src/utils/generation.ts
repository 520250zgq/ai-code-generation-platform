import { API_BASE_URL } from '@/config'

/**
 * 应用生成状态。
 *
 * <p>进入应用页面时先查询这个状态：running=true 说明上一轮生成仍在后台继续，前端应接管
 * 输出而不是重新发起一轮；否则按对话历史和预览状态正常回显。</p>
 */
export interface GenerationStatus {
  appId?: string | number
  generationId?: string
  /** RUNNING / COMPLETED / FAILED / CANCELLED / IDLE */
  state?: 'RUNNING' | 'COMPLETED' | 'FAILED' | 'CANCELLED' | 'IDLE'
  running: boolean
  /** 开始时间（epoch 毫秒）。 */
  startedAt?: number
  elapsedMillis?: number
  /** 本轮提示词，用于重连后补显示用户消息和“重新生成”。 */
  prompt?: string
  /** 失败或停止时的可读原因。 */
  message?: string
}

/** 状态查询超时时间，避免后端异常时页面一直等待。 */
const STATUS_TIMEOUT_MS = 10000

/**
 * 查询一次应用生成状态。
 *
 * <p>失败时返回 undefined 而不是抛错：状态查询只是体验优化，接口异常时页面应回退到
 * “按历史回显”的原有逻辑，不能阻塞用户打开应用。</p>
 */
export async function getGenerationStatus(
  appId: number | string,
  signal?: AbortSignal,
): Promise<GenerationStatus | undefined> {
  const controller = new AbortController()
  const timer = window.setTimeout(() => controller.abort(), STATUS_TIMEOUT_MS)
  const abort = () => controller.abort()
  signal?.addEventListener('abort', abort, { once: true })
  try {
    const response = await fetch(
      `${API_BASE_URL}/app/chat/gen/status?appId=${encodeURIComponent(String(appId))}`,
      {
        method: 'GET',
        credentials: 'include',
        cache: 'no-store',
        headers: { Accept: 'application/json' },
        signal: controller.signal,
      },
    )
    if (!response.ok) return undefined
    const body = (await response.json()) as {
      code?: number
      data?: GenerationStatus
      message?: string
    }
    if (body.code !== 0 || !body.data) return undefined
    return body.data
  } catch {
    return undefined
  } finally {
    window.clearTimeout(timer)
    signal?.removeEventListener('abort', abort)
  }
}

/**
 * 主动停止服务端正在进行的生成。
 *
 * <p>只关闭页面上的 SSE 是不够的：任务已经在服务端后台执行，必须调用停止接口才能
 * 真正取消模型调用并释放应用级许可。失败时静默返回 false，页面仍会把本地状态标为已停止。</p>
 */
export async function stopAppGeneration(appId: number | string): Promise<boolean> {
  try {
    const params = new URLSearchParams({ appId: String(appId) })
    const response = await fetch(`${API_BASE_URL}/app/chat/gen/stop?${params}`, {
      method: 'POST',
      credentials: 'include',
      cache: 'no-store',
      headers: { Accept: 'application/json' },
    })
    if (!response.ok) return false
    const body = (await response.json()) as { code?: number; data?: boolean }
    return body.code === 0 && body.data === true
  } catch {
    return false
  }
}

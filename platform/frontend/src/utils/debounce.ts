/**
 * 防抖工具（带 cancel / flush）
 *
 * 为什么需要 flush：时间轴拖动结束时（pointerup / change 事件）必须立刻发起最后一次请求，
 * 不能等 300ms 计时器——用户松手后眼睛在等数据。
 */
export interface DebouncedFn<A extends unknown[]> {
  (...args: A): void
  /** 取消未触发的调用（组件卸载、切换视图时必须调用，否则会打空请求） */
  cancel: () => void
  /** 立刻执行挂起的那次调用 */
  flush: () => void
  pending: () => boolean
}

export function debounce<A extends unknown[]>(
  fn: (...args: A) => void,
  wait = 300
): DebouncedFn<A> {
  let timer: ReturnType<typeof setTimeout> | null = null
  let lastArgs: A | null = null
  let lastThis: unknown = null

  const invoke = () => {
    if (!lastArgs) return
    const args = lastArgs
    const ctx = lastThis
    lastArgs = null
    timer = null
    fn.apply(ctx, args)
  }

  const wrapped = function (this: unknown, ...args: A) {
    lastArgs = args
    lastThis = this
    if (timer) clearTimeout(timer)
    timer = setTimeout(invoke, wait)
  } as DebouncedFn<A>

  wrapped.cancel = () => {
    if (timer) clearTimeout(timer)
    timer = null
    lastArgs = null
  }
  wrapped.flush = () => {
    if (!timer) return
    clearTimeout(timer)
    invoke()
  }
  wrapped.pending = () => timer !== null
  return wrapped
}

/**
 * 节流（时间轴拖动过程中的中间态：可以低频刷新标签，但不要连续打接口）
 */
export function throttle<A extends unknown[]>(fn: (...args: A) => void, wait = 100): (...args: A) => void {
  let last = 0
  let timer: ReturnType<typeof setTimeout> | null = null
  let lastArgs: A | null = null

  return (...args: A) => {
    const now = Date.now()
    const remain = wait - (now - last)
    lastArgs = args
    if (remain <= 0) {
      if (timer) {
        clearTimeout(timer)
        timer = null
      }
      last = now
      fn(...args)
    } else if (!timer) {
      timer = setTimeout(() => {
        last = Date.now()
        timer = null
        if (lastArgs) fn(...lastArgs)
      }, remain)
    }
  }
}

/** 短时防连点：用于「提交 / 开始执行」这类不可重复触发的按钮 */
export function once<T extends unknown[]>(fn: (...args: T) => Promise<unknown>, wait = 800) {
  let locked = false
  return async (...args: T) => {
    if (locked) return
    locked = true
    try {
      return await fn(...args)
    } finally {
      setTimeout(() => {
        locked = false
      }, wait)
    }
  }
}

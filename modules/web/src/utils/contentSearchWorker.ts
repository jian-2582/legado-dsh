import type { searchChapterText, SearchResponse } from './contentSearch'

/** A worker can be terminated even while a pathological regular expression is executing. */
export function createContentSearchWorker() {
  const worker = new Worker(
    new URL('./contentSearch.worker.ts', import.meta.url),
    { type: 'module' },
  )
  let cancelPending: (() => void) | undefined
  return {
    search(
      input: Parameters<typeof searchChapterText>[0],
    ): Promise<SearchResponse> {
      return new Promise((resolve, reject) => {
        const finish = () => {
          clearTimeout(timer)
          cancelPending = undefined
          worker.onmessage = null
          worker.onerror = null
        }
        const timer = setTimeout(() => {
          finish()
          worker.terminate()
          reject(
            new Error(
              '本章匹配超过 2 秒，已停止搜索；请缩短关键词或简化正则表达式',
            ),
          )
        }, 2000)
        cancelPending = () => {
          finish()
          reject(new DOMException('搜索已停止', 'AbortError'))
        }
        worker.onmessage = event => {
          finish()
          if (event.data.error) reject(new Error(event.data.error))
          else resolve(event.data.result)
        }
        worker.onerror = () => {
          finish()
          reject(new Error('搜索线程启动失败，请使用最新版浏览器'))
        }
        worker.postMessage(input)
      })
    },
    stop() {
      cancelPending?.()
      worker.terminate()
    },
  }
}

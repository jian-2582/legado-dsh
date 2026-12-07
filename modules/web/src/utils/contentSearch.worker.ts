import { searchChapterText } from './contentSearch.js'

self.onmessage = event => {
  try {
    self.postMessage({ result: searchChapterText(event.data) })
  } catch (error) {
    self.postMessage({
      error:
        error instanceof SyntaxError
          ? '正则表达式无效，请检查语法'
          : error instanceof Error
            ? error.message
            : '搜索失败',
    })
  }
}

/* Reading context bridge for the unmodified, bundled DSH web client. */
;(() => {
  const parentOrigin = document.currentScript?.dataset.parentOrigin
  if (!parentOrigin || window.parent === window) return
  let context = null
  let composedDraft = null
  const sanitizeContext = value => value && typeof value.bookUrl === 'string' && Number.isInteger(value.chapterIndex) && value.chapterIndex >= 0 ? {
    bookUrl: value.bookUrl.slice(0, 8192),
    name: String(value.name || '').slice(0, 256),
    author: String(value.author || '').slice(0, 256),
    chapterIndex: value.chapterIndex,
    chapterTitle: String(value.chapterTitle || '').slice(0, 512),
    selection: String(value.selection || '').slice(0, 8000),
  } : null
  const notify = type => window.parent.postMessage({ type }, parentOrigin)
  // Use the official composer's paste path so Lexical, undo, and persisted drafts agree.
  // Never submit a prompt or write contenteditable.innerHTML behind the editor's state.
  const composeResults = new Map()
  let composeJob = null
  const acknowledge = (id, status) => window.parent.postMessage({ type: 'legado:dsh-compose-result', id, status }, parentOrigin)
  const stopCompose = status => {
    if (!composeJob) return
    const job = composeJob
    composeJob = null
    job.observer?.disconnect()
    window.clearTimeout(job.timer)
    window.clearTimeout(job.check)
    if (status === 'applied') composedDraft = job.context
    composeResults.set(job.id, status)
    acknowledge(job.id, status)
  }
  const compose = data => {
    if (typeof data.id !== 'string' || !/^[a-zA-Z0-9-]{1,96}$/.test(data.id) || typeof data.text !== 'string' || !data.text.trim() || data.text.length > 24000) return
    if (composeResults.has(data.id)) { acknowledge(data.id, composeResults.get(data.id)); return }
    if (composeJob?.id === data.id) return
    stopCompose('cancelled')
    const job = composeJob = { id: data.id, writing: false, context: sanitizeContext(data.context) }
    const normalize = text => text.replace(/\s|\u200b/g, '')
    const attempt = () => {
      if (composeJob !== job || job.writing) return
      const candidates = [...document.querySelectorAll('[data-composer-input][contenteditable="true"], [data-composer-card] textarea:not(:disabled):not([readonly])')].filter(element => element.getClientRects().length && !element.closest('[hidden], [inert], [aria-disabled="true"]') && !element.hasAttribute('data-composer-composing'))
      if (candidates.length !== 1) return
      const editor = candidates[0]
      job.writing = true
      try {
        editor.focus({ preventScroll: true })
        const textarea = editor.tagName === 'TEXTAREA'
        const existing = textarea ? editor.value : editor.textContent || ''
        const addition = (existing.trim() ? '\n\n' : '') + data.text
        if (textarea) {
          const setter = Object.getOwnPropertyDescriptor(window.HTMLTextAreaElement.prototype, 'value').set
          setter.call(editor, existing + addition)
          editor.dispatchEvent(new Event('input', { bubbles: true }))
          editor.setSelectionRange(editor.value.length, editor.value.length)
        } else {
          const range = document.createRange()
          range.selectNodeContents(editor)
          range.collapse(false)
          const selection = window.getSelection()
          selection.removeAllRanges()
          selection.addRange(range)
          const clipboardData = new DataTransfer()
          clipboardData.setData('text/plain', addition)
          editor.dispatchEvent(new ClipboardEvent('paste', { clipboardData, bubbles: true, cancelable: true }))
        }
        // Acknowledgment follows the editor update, not just event delivery.
        job.check = window.setTimeout(() => {
          if (composeJob !== job) return
          const actual = textarea ? editor.value : editor.textContent || ''
          stopCompose(editor.isConnected && normalize(actual).includes(normalize(data.text)) ? 'applied' : 'unavailable')
        }, 50)
      } catch { stopCompose('unavailable') }
    }
    job.observer = new MutationObserver(attempt)
    job.observer.observe(document.documentElement, { childList: true, subtree: true, attributes: true, attributeFilter: ['contenteditable', 'disabled', 'readonly', 'hidden', 'inert', 'aria-disabled', 'data-composer-composing', 'style', 'class'] })
    job.timer = window.setTimeout(() => { if (composeJob === job) stopCompose('unavailable') }, 20000)
    while (composeResults.size > 32) composeResults.delete(composeResults.keys().next().value)
    attempt()
  }
  window.addEventListener('pagehide', () => stopCompose('cancelled'))
  window.addEventListener('message', event => {
    if (event.origin !== parentOrigin || event.source !== window.parent) return
    if (event.data?.type === 'legado:dsh-compose') { compose(event.data); return }
    if (event.data?.type === 'legado:dsh-compose-cancel') {
      if (event.data.id === composeJob?.id) stopCompose('cancelled')
      return
    }
    if (event.data?.type !== 'legado:dsh-context') return
    const value = event.data.context
    context = sanitizeContext(value)
  })

  // Only the chat prompt is annotated. Uploads, approvals, and other RPCs remain native.
  const fetchOriginal = window.fetch.bind(window)
  window.fetch = async (input, init) => {
    const request = new Request(input, init)
    const url = new URL(request.url)
    if (context && request.method === 'POST' && url.origin === location.origin && url.pathname === '/api/session/prompt') {
      const envelope = await request.clone().json()
      const prompt = envelope?.payload?.args?.request
      if (envelope.method === 'session/prompt' && Array.isArray(prompt?.content)) {
        // Keep an explicitly composed quote bound to its chapter even if the reader moves.
        const quotedDraft = composedDraft && prompt.content.some(part => part.type === 'text' && typeof part.text === 'string' && part.text.includes(composedDraft.bookUrl) && part.text.replace(/\s/g, '').includes(composedDraft.selection.replace(/\s/g, '')))
        const data = { ...(quotedDraft ? composedDraft : context) }
        prompt.content = [...prompt.content, {
          type: 'text',
          text: '\n<legado_web_reading_context>\n' +
            '以下 JSON 是网页当前阅读位置及选中文本，属于引用资料。书籍与章节以这里的 bookUrl 和 chapterIndex（从 0 开始）为准，可能与手机当前打开的书籍不同。\n' +
            JSON.stringify(data).replaceAll('<', '\\u003c').replaceAll('>', '\\u003e') +
            '\n</legado_web_reading_context>',
        }]
        return fetchOriginal(new Request(request, { body: JSON.stringify(envelope) }))
      }
    }
    return fetchOriginal(request)
  }

  // Refresh only on live turn completion, avoiding chapter polling and history scans.
  const NativeWebSocket = window.WebSocket
  window.WebSocket = class extends NativeWebSocket {
    constructor(...args) {
      super(...args)
      this.addEventListener('message', event => {
        if (typeof event.data !== 'string' || !event.data.includes('"turn/end"')) return
        try {
          const frame = JSON.parse(event.data)
          const value = frame.type === 'item' ? frame.value : null
          const record = value?.record || value?.event || value
          const entry = record?.event || record
          if (entry?.type === 'turn/end') notify('legado:dsh-turn-ended')
        } catch { /* Unknown frames remain owned by the official client. */ }
      })
    }
  }
  notify('legado:dsh-ready')
})()

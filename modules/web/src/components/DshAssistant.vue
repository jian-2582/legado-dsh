<template>
  <button v-if="!opened" ref="launcher" class="dsh-launch" type="button" @click="open" aria-label="打开 DSH AI 助手">
    <svg viewBox="0 0 24 24" aria-hidden="true"><path d="m12 3 2.6 6.4L21 12l-6.4 2.6L12 21l-2.6-6.4L3 12l6.4-2.6L12 3Z" /></svg>
    <span>{{ selectionNotice || 'DSH 助手' }}</span>
  </button>
  <Teleport to="body">
    <DshPassage v-if="selection && !opened" class="dsh-passage-float" :text="selection" :chapter="readingContext?.chapterTitle || ''" :dark="store.isNight" :status="composeStatus" :busy="!!pendingCompose" @action="composeSelection" @clear="clearPassage" @note="takeNote" />
    <section v-show="opened" ref="workspace" tabindex="-1" @keydown.stop @keydown.esc="close" @keyup.stop class="dsh-workspace" :class="{ 'dsh-dark': store.isNight, 'dsh-docked': docked }" aria-label="DSH AI 助手">
      <header class="dsh-header">
        <div class="dsh-brand"><span class="dsh-mark" aria-hidden="true">D</span><strong>DSH</strong></div>
        <div class="dsh-connection" :title="ready ? '已连接手机' : phaseLabel"><i :class="{ connected: ready }" /><span>{{ ready ? '已连接手机' : phaseLabel }}</span></div>
        <div class="dsh-actions">
          <button type="button" @click="reconnect" :disabled="busy || !!pendingCompose">重新连接</button>
          <button v-if="wideScreen" type="button" class="dsh-layout-toggle" :aria-label="expanded ? '切换到侧边栏' : '全屏显示 DSH'" :title="expanded ? '切换到侧边栏' : '全屏显示'" @click="expanded = !expanded">
            <svg v-if="expanded" viewBox="0 0 24 24" aria-hidden="true"><rect x="3" y="4" width="18" height="16" rx="2" /><path d="M14 4v16" /></svg>
            <svg v-else viewBox="0 0 24 24" aria-hidden="true"><path d="M9 3H3v6m12-6h6v6M3 15v6h6m12-6v6h-6" /></svg>
          </button>
          <button type="button" class="dsh-return" aria-label="收起 DSH 助手" @click="close">收起 <span aria-hidden="true">→</span></button>
        </div>
      </header>
      <div v-if="readingContext" class="dsh-context-bar">
          <label><input type="checkbox" v-model="attachContext" /> 携带阅读位置</label>
          <span class="dsh-book" :title="readingContext.chapterTitle">《{{ readingContext.name }}》<span> / {{ readingContext.chapterTitle }}</span></span>
          <button type="button" @click="refreshReading">刷新正文</button>
      </div>
      <DshPassage v-if="selection && opened" :text="selection" :chapter="readingContext?.chapterTitle || ''" :dark="store.isNight" :status="composeStatus" :busy="!!pendingCompose" @action="composeSelection" @clear="clearPassage" @note="takeNote" />
      <p v-else-if="selectionNotice && opened" class="dsh-selection-notice" role="status">{{ selectionNotice }}</p>
      <div class="dsh-body">
      <iframe v-if="frameUrl" ref="frame" :src="frameUrl" class="dsh-frame" title="DSH 聊天工作台" referrerpolicy="no-referrer" allow="clipboard-read; clipboard-write" @load="sendContext" />
      <div v-if="!ready" class="dsh-welcome">
        <div class="dsh-welcome-inner">
          <span class="dsh-welcome-mark">D</span>
          <h1>{{ error ? '暂时无法连接 DSH' : '把阅读与 AI 连在一起' }}</h1>
          <p class="dsh-intro">继续手机上的对话，让 DSH 帮你理解、翻译和编辑书籍，也能管理与调试书源。</p>
          <div class="dsh-features"><span>共享会话</span><span>流式对话</span><span>阅读工具</span><span>交互确认</span></div>
          <div class="dsh-state" role="status"><span v-if="busy" class="dsh-spinner" />{{ error || phaseLabel }}</div>
          <button v-if="!busy" type="button" class="dsh-primary" @click="reconnect">重试连接</button>
          <p class="dsh-hint">手机需保持联网并开启 Web 服务。首次使用请先在手机 AI 助手中安装环境、配置模型；手机权限仍由手机端管理。</p>
        </div>
      </div>
      </div>
    </section>
  </Teleport>
</template>

<script setup lang="ts">
import { computed, nextTick, onUnmounted, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { useBookStore } from '@/store'
import { connectDsh, dshControl, syncDshReadingContext, type DshStatus, type DshWebCommandResult, type DshWebReaderCommand } from '@/api/dsh'
import { dshReadingContext, readDshSelection, dshSelectionPrompt, type DshSelectionAction } from '@/utils/dshWeb'
import { ElMessage } from 'element-plus'
import { captureNotebookSelection } from '@/utils/notebookDom'
import DshPassage from './DshPassage.vue'

const route = useRoute()
const store = useBookStore()
const emit = defineEmits<{ 'docked-change': [docked: boolean] }>()
const opened = ref(false)
const expanded = ref(false)
const wideQuery = window.matchMedia('(min-width: 1024px)')
const wideScreen = ref(wideQuery.matches)
const docked = computed(() => opened.value && wideScreen.value && !expanded.value)
const onViewportChange = () => { wideScreen.value = wideQuery.matches }
wideQuery.addEventListener('change', onViewportChange)
watch(docked, value => emit('docked-change', value), { immediate: true })
const busy = ref(false)
const ready = ref(false)
const error = ref('')
const phaseLabel = ref('准备连接手机…')
const frameUrl = ref('')
const frame = ref<HTMLIFrameElement>()
const workspace = ref<HTMLElement>()
const launcher = ref<HTMLButtonElement>()
const attachContext = ref(true)
const selection = ref('')
const selectionChapter = ref(-1)
let notebookSelection: ReturnType<typeof captureNotebookSelection> = null
const selectionNotice = ref('')
const composeStatus = ref('')
const pendingCompose = ref<{ id: string; text: string }>()
let selectionTimer: number | undefined
let composeTimer: number | undefined
let composeSequence = 0
let operation: AbortController | undefined
let frameTimer: number | undefined
let refreshTimer: number | undefined
watch([opened, docked], ([visible, sidebar]) => {
  // A separate root class avoids interfering with Element Plus dialog scroll locks.
  document.documentElement.classList.toggle('dsh-overlay-open', visible && !sidebar)
})
const readingContext = computed(() => route.path === '/chapter'
  ? dshReadingContext(store.readingBook, store.catalog[selection.value ? selectionChapter.value : store.readingBook.chapterIndex], selection.value) : null)

const readerSessionId = `web-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 14)}`
const MAX_READER_BODY_LENGTH = 50_000
let readerSyncTimer: number | undefined
let readerSyncBusy = false
let readerSyncDisposed = false
let lastReaderBodySignature = ''
const readerCommandResults: DshWebCommandResult[] = []
const queueReaderSync = () => {
  window.clearTimeout(readerSyncTimer)
  if (readerSyncDisposed || !ready.value || !frameUrl.value) return
  readerSyncTimer = window.setTimeout(() => { void syncReaderContext() }, 80)
}
const syncReaderContext = async () => {
  if (readerSyncDisposed || readerSyncBusy || !ready.value || !frameUrl.value) return
  readerSyncBusy = true
  const results = readerCommandResults.length ? [readerCommandResults.shift()!] : []
  try {
    let context = null
    let bodySignature = ''
    if (readingContext.value) {
      const current = readingContext.value
      const chapterRoot = document.querySelector<HTMLElement>(`[data-dsh-reader] [data-chapter-index="${current.chapterIndex}"]`)
      const editor = chapterRoot?.querySelector<HTMLTextAreaElement>('.chapter-edit-textarea')
      const rawBody = editor?.value ?? chapterRoot?.innerText ?? ''
      // Keep the UTF-16 limit without sending half of a supplementary character.
      const bodyEnd = (rawBody.codePointAt(MAX_READER_BODY_LENGTH - 1) ?? 0) > 0xFFFF
        ? MAX_READER_BODY_LENGTH - 1 : MAX_READER_BODY_LENGTH
      const body = rawBody.slice(0, bodyEnd)
      bodySignature = JSON.stringify([current.bookUrl, current.chapterIndex, body])
      const includeBody = bodySignature !== lastReaderBodySignature
      context = { ...current, catalogCount: store.catalog.length, position: Math.max(0, store.readingBook.chapterPos || 0), ...(includeBody ? { content: body } : {}) }
    }
    const synced = await syncDshReadingContext(readerSessionId, context, results)
    if (readerSyncDisposed) return
    lastReaderBodySignature = synced.needsContent ? '' : bodySignature
    synced.commands.forEach((command: DshWebReaderCommand) => window.dispatchEvent(new CustomEvent('legado:dsh-command', { detail: command })))
  } catch {
    lastReaderBodySignature = ''
    readerCommandResults.unshift(...results)
    if (readerCommandResults.length > 16) readerCommandResults.length = 16
  } finally {
    readerSyncBusy = false
    if (!readerSyncDisposed && ready.value && frameUrl.value) readerSyncTimer = window.setTimeout(() => { void syncReaderContext() }, 1200)
  }
}
const onDshCommandResult = (event: Event) => {
  const result = (event as CustomEvent<DshWebCommandResult>).detail
  if (!result?.id) return
  readerCommandResults.push(result)
  if (readerCommandResults.length > 16) readerCommandResults.shift()
  queueReaderSync()
}
window.addEventListener('legado:dsh-command-result', onDshCommandResult)
watch([readingContext, ready], queueReaderSync, { deep: true })
onUnmounted(() => {
  readerSyncDisposed = true
  window.clearTimeout(readerSyncTimer)
  window.removeEventListener('legado:dsh-command-result', onDshCommandResult)
  if (ready.value && frameUrl.value) void syncDshReadingContext(readerSessionId, null, []).catch(() => {})
})


const postToDsh = (message: object) => {
  if (frameUrl.value && frame.value?.contentWindow) frame.value.contentWindow.postMessage(message, new URL(frameUrl.value).origin)
}
const cancelCompose = () => {
  if (pendingCompose.value) postToDsh({ type: 'legado:dsh-compose-cancel', id: pendingCompose.value.id })
  pendingCompose.value = undefined
  window.clearTimeout(composeTimer)
}
const clearPassage = () => {
  cancelCompose()
  selection.value = ''
  selectionChapter.value = -1
  notebookSelection = null
  selectionNotice.value = ''
  composeStatus.value = ''
}
const captureSelection = () => {
  if (route.path !== '/chapter') return
  const native = window.getSelection()
  const passage = readDshSelection(native, store.catalog)
  if (passage && 'error' in passage) {
    clearPassage()
    selectionNotice.value = passage.error
    return
  }
  if (!passage) {
    // Keep the quote while focus moves into DSH or its action buttons.
    const anchor = native?.anchorNode
    const element = anchor?.nodeType === 1 ? anchor as Element : anchor?.parentElement
    if (native?.isCollapsed && element?.closest('[data-dsh-reader]') && !document.activeElement?.closest('.dsh-workspace, .dsh-passage, .dsh-launch')) clearPassage()
    return
  }
  notebookSelection = captureNotebookSelection(native, store.catalog)
  if (passage.text === selection.value && passage.catalogIndex === selectionChapter.value) return
  cancelCompose()
  selection.value = passage.text
  selectionChapter.value = passage.catalogIndex
  selectionNotice.value = ''
  composeStatus.value = ''
}
const takeNote = () => {
  if (notebookSelection && 'error' in notebookSelection) { ElMessage.warning(notebookSelection.error); return }
  if (!notebookSelection || !readingContext.value?.bookUrl) { ElMessage.warning('请重新选择要摘录的正文'); return }
  window.dispatchEvent(new CustomEvent('legado:note-selection', { detail: { ...notebookSelection, bookUrl: readingContext.value.bookUrl } }))
  clearPassage()
}
const onSelectionChange = () => {
  window.clearTimeout(selectionTimer)
  selectionTimer = window.setTimeout(captureSelection, 80)
}
document.addEventListener('selectionchange', onSelectionChange)
watch(() => [route.fullPath, store.readingBook.bookUrl, store.readingBook.chapterIndex], clearPassage)
const flushCompose = () => {
  if (!ready.value || !pendingCompose.value) return
  sendContext()
  postToDsh({ type: 'legado:dsh-compose', ...pendingCompose.value, context: readingContext.value })
  window.clearTimeout(composeTimer)
  composeTimer = window.setTimeout(() => {
    cancelCompose()
    composeStatus.value = '输入框暂不可用，请打开 DSH 对话后重试'
  }, 22000)
}
const composeSelection = (action: DshSelectionAction) => {
  if (pendingCompose.value) return
  const text = dshSelectionPrompt(action, readingContext.value)
  if (!text) return
  attachContext.value = true
  composeStatus.value = '正在带入 DSH…'
  pendingCompose.value = { id: `reader-${Date.now()}-${++composeSequence}`, text }
  open()
  flushCompose()
}
const sendContext = () => {
  if (!frameUrl.value || !frame.value?.contentWindow) return
  frame.value.contentWindow.postMessage({ type: 'legado:dsh-context', context: attachContext.value ? readingContext.value : null }, new URL(frameUrl.value).origin)
}
watch([readingContext, attachContext], sendContext, { deep: true })
const refreshReading = () => {
  if (readingContext.value) window.dispatchEvent(new CustomEvent('legado:dsh-refresh', { detail: { bookUrl: readingContext.value.bookUrl } }))
}
const onMessage = (event: MessageEvent) => {
  if (!frameUrl.value || event.source !== frame.value?.contentWindow || event.origin !== new URL(frameUrl.value).origin) return
  if (event.data?.type === 'legado:dsh-ready') {
    window.clearTimeout(frameTimer)
    ready.value = true
    busy.value = false
    error.value = ''
    sendContext()
    flushCompose()
  } else if (event.data?.type === 'legado:dsh-compose-result') {
    if (event.data.id !== pendingCompose.value?.id) return
    pendingCompose.value = undefined
    window.clearTimeout(composeTimer)
    composeStatus.value = event.data.status === 'applied' ? '已带入输入框，确认后发送' : '输入框暂不可用，请打开 DSH 对话后重试'
  } else if (event.data?.type === 'legado:dsh-turn-ended' && readingContext.value) {
    window.clearTimeout(refreshTimer)
    refreshTimer = window.setTimeout(refreshReading, 600)
  }
}
window.addEventListener('message', onMessage)
const pause = (signal: AbortSignal) => new Promise<void>((resolve, reject) => {
  const aborted = () => { window.clearTimeout(timer); reject(new DOMException('Aborted', 'AbortError')) }
  const timer = window.setTimeout(() => { signal.removeEventListener('abort', aborted); resolve() }, 1200)
  signal.addEventListener('abort', aborted, { once: true })
  if (signal.aborted) aborted()
})
const reconnect = async () => {
  operation?.abort()
  window.clearTimeout(frameTimer)
  const current = operation = new AbortController()
  busy.value = true
  ready.value = false
  error.value = ''
  frameUrl.value = ''
  phaseLabel.value = '正在检查手机上的 DSH…'
  try {
    let status = await dshControl<DshStatus>('status', current.signal)
    if (status.phase === 'notInstalled' || status.phase === 'installing') throw new Error('请先在手机 AI 助手中完成运行环境安装')
    if (status.phase !== 'running') {
      if (status.phase === 'stopping') throw new Error('手机上的 DSH 正在停止，请稍后重试')
      phaseLabel.value = '正在启动手机运行时…'
      if (status.phase !== 'starting') await dshControl('start', current.signal)
      const deadline = Date.now() + 120000
      while (status.phase !== 'running') {
        if (Date.now() >= deadline) throw new Error('启动等待超时，请检查手机 AI 助手中的运行日志')
        await pause(current.signal)
        status = await dshControl<DshStatus>('status', current.signal)
        if (status.phase === 'error') throw new Error('手机上的 DSH 启动失败，请在手机端检查运行状态')
      }
    }
    phaseLabel.value = '正在加载聊天工作台…'
    const url = await connectDsh(current.signal)
    if (current.signal.aborted) throw new DOMException('Aborted', 'AbortError')
    frameUrl.value = url
    await nextTick()
    frameTimer = window.setTimeout(() => {
      if (ready.value || current.signal.aborted) return
      busy.value = false
      error.value = '工作台未能加载，请确认手机连接正常，并允许当前站点使用 Cookie 后重试'
      frameUrl.value = ''
      if (pendingCompose.value) { cancelCompose(); composeStatus.value = '连接未完成，选文已保留，可重试' }
    }, 45000)
  } catch (reason) {
    if (current.signal.aborted) return
    busy.value = false
    error.value = reason instanceof Error ? reason.message : '连接已取消，可以重新连接'
    if (pendingCompose.value) { cancelCompose(); composeStatus.value = '连接未完成，选文已保留，可重试' }
  }
}
const open = () => {
  if (opened.value) return
  opened.value = true
  void nextTick(() => {
    workspace.value?.focus({ preventScroll: true })
    sendContext()
  })
  // Reuse the mounted client, including drafts and an in-flight connection.
  if (!frameUrl.value && !busy.value) void reconnect()
}
const close = () => {
  opened.value = false
  refreshReading()
  void nextTick(() => launcher.value?.focus({ preventScroll: true }))
}
onUnmounted(() => {
  operation?.abort()
  window.clearTimeout(frameTimer)
  window.clearTimeout(refreshTimer)
  window.clearTimeout(selectionTimer)
  cancelCompose()
  document.removeEventListener('selectionchange', onSelectionChange)
  document.documentElement.classList.remove('dsh-overlay-open')
  wideQuery.removeEventListener('change', onViewportChange)
  emit('docked-change', false)
  window.removeEventListener('message', onMessage)
})
</script>

<style scoped>
.dsh-launch { position: fixed; right: 24px; bottom: max(24px, env(safe-area-inset-bottom)); z-index: 1900; display: flex; align-items: center; gap: 9px; border: 1px solid #ffffff40; border-radius: 32px; padding: 13px 20px; color: #fff; background: #344d78; box-shadow: 0 6px 24px #14233b30; font: 600 14px/1.2 system-ui, sans-serif; cursor: pointer; transition: transform .2s, box-shadow .2s; }
.dsh-launch:hover { transform: translateY(-2px); box-shadow: 0 9px 28px #14233b45; }
.dsh-launch svg { width: 20px; height: 20px; fill: none; stroke: currentColor; stroke-width: 1.6; }
.dsh-workspace { --dsh-bg: #f8fafc; --dsh-fg: #25344d; --dsh-line: #e3e8ef; --dsh-muted: #68768a; position: fixed; inset: 0; z-index: 1990; display: flex; flex-direction: column; background: var(--dsh-bg); color: var(--dsh-fg); font-family: system-ui, -apple-system, 'Microsoft YaHei', sans-serif; }
.dsh-docked { left: auto; width: var(--dsh-panel-width); border-left: 1px solid var(--dsh-line); box-sizing: border-box; box-shadow: -6px 0 24px #14233b12; }
.dsh-dark { --dsh-bg: #171c26; --dsh-fg: #e2e8f0; --dsh-line: #313b4c; --dsh-muted: #a3afc1; }
.dsh-header { display: flex; flex-shrink: 0; align-items: center; gap: 12px; box-sizing: border-box; min-height: 40px; padding: 4px 12px; border-bottom: 1px solid var(--dsh-line); }
.dsh-brand { display: flex; flex-shrink: 0; align-items: center; gap: 6px; }
.dsh-mark, .dsh-welcome-mark { display: grid; place-items: center; background: #344d78; color: #fff; font-weight: 700; border-radius: 13px; }
.dsh-mark { width: 24px; height: 24px; border-radius: 8px; font-size: 15px; }
.dsh-brand strong { font-size: 14px; letter-spacing: .5px; }
.dsh-connection { display: flex; align-items: center; gap: 5px; min-width: 0; font-size: 11px; color: var(--dsh-muted); }
.dsh-connection span { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.dsh-connection i { width: 6px; height: 6px; flex-shrink: 0; border-radius: 50%; background: #b7c1ce; }
.dsh-connection i.connected { background: #3a9b7a; }
.dsh-actions { display: flex; flex-shrink: 0; gap: 6px; margin-left: auto; }
.dsh-header .dsh-actions button { min-height: 28px; padding: 4px 8px; border-radius: 6px; line-height: 18px; white-space: nowrap; }
.dsh-header .dsh-actions .dsh-layout-toggle { display: grid; place-items: center; padding: 4px 6px; }
.dsh-layout-toggle svg { width: 16px; height: 16px; fill: none; stroke: currentColor; stroke-width: 1.6; }
.dsh-workspace :focus-visible { outline: 2px solid #6b91cb; outline-offset: 2px; }
.dsh-workspace button { font: inherit; font-size: 12px; border: 1px solid var(--dsh-line); background: transparent; color: inherit; border-radius: 8px; padding: 8px 12px; cursor: pointer; }
.dsh-workspace button:hover { background: #7b91b018; }
.dsh-workspace button:disabled { cursor: wait; opacity: .45; }
.dsh-workspace .dsh-return { background: #344d78; border-color: #344d78; color: #fff; }
.dsh-context-bar { display: flex; flex-shrink: 0; align-items: center; flex-wrap: wrap; gap: 8px; box-sizing: border-box; min-height: 32px; padding: 3px 12px; border-bottom: 1px solid var(--dsh-line); color: var(--dsh-muted); font-size: 12px; }
.dsh-context-bar label { display: flex; align-items: center; gap: 5px; white-space: nowrap; cursor: pointer; }
.dsh-context-bar input { accent-color: #344d78; }
.dsh-book { flex: 1; min-width: 48px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; max-width: min(45vw, 650px); color: var(--dsh-fg); }
.dsh-book span { color: var(--dsh-muted); }
.dsh-context-bar button { padding: 2px 6px; line-height: 18px; white-space: nowrap; }
.dsh-selection-notice { margin: 0; padding: 6px 12px; color: var(--dsh-muted); font-size: 12px; }
.dsh-docked .dsh-connection { max-width: 86px; }
.dsh-docked .dsh-header { gap: 8px; padding-inline: 8px; }
.dsh-docked .dsh-context-bar { gap: 6px; padding-inline: 8px; }
.dsh-body { position: relative; display: flex; flex: 1; min-height: 0; }
.dsh-frame { width: 100%; flex: 1; border: 0; min-height: 0; background: white; }
.dsh-welcome { position: absolute; inset: 0; background: var(--dsh-bg); display: grid; place-items: center; padding: 32px 20px; overflow: auto; }
.dsh-welcome-inner { max-width: 550px; text-align: center; margin: auto; }
.dsh-welcome-mark { width: 68px; height: 68px; font-size: 38px; margin: 0 auto 24px; border-radius: 22px; box-shadow: 0 10px 32px #344d7820; }
h1 { font-size: clamp(22px, 3vw, 29px); font-weight: 600; letter-spacing: -.5px; margin: 0 0 15px; }
.dsh-intro { color: var(--dsh-muted); font-size: 14px; line-height: 1.9; margin: 0; }
.dsh-features { display: flex; justify-content: center; flex-wrap: wrap; gap: 8px; margin: 25px 0 32px; }
.dsh-features span { font-size: 12px; border: 1px solid var(--dsh-line); padding: 6px 11px; border-radius: 20px; }
.dsh-state { display: flex; align-items: center; justify-content: center; gap: 8px; color: var(--dsh-muted); font-size: 13px; line-height: 1.7; }
.dsh-hint { color: var(--dsh-muted); font-size: 11px; line-height: 1.8; margin: 28px 12px 0; }
.dsh-workspace .dsh-primary { margin-top: 18px; background: #344d78; color: #fff; padding: 10px 22px; }
.dsh-spinner { width: 13px; height: 13px; flex: none; border: 2px solid #aebcd4; border-top-color: #344d78; border-radius: 50%; animation: dsh-spin .8s linear infinite; }
@keyframes dsh-spin { to { transform: rotate(360deg); } }
@media (max-width: 640px) { .dsh-header { padding: 4px 8px; gap: 8px; } .dsh-connection { max-width: 80px; } .dsh-context-bar { padding: 3px 8px; gap: 6px; } .dsh-book { max-width: none; } .dsh-launch { right: 16px; padding: 12px 16px; } }
@media (prefers-reduced-motion: reduce) { .dsh-launch { transition: none; } .dsh-spinner { animation-duration: 2s; } }
</style>

<template>
  <section class="notebook-panel" :class="{ 'notebook-night': store.isNight, 'notebook-editing': editing }" aria-label="笔记本" @keydown.stop @keyup.stop>
    <template v-if="editing">
      <header v-if="!embedded" class="note-editor-heading"><button type="button" class="note-link" :disabled="saving" @click="backToList">← 笔记列表</button><strong>{{ original ? '编辑笔记' : '记笔记' }}</strong></header>
      <form class="note-editor" @submit.prevent="save">
        <div class="note-editor-body">
          <p class="note-location" :title="`${original?.bookName || store.readingBook.name} / ${original?.chapterName || source?.chapterName || ''}`">{{ original?.bookName || store.readingBook.name }}<span> / {{ original?.chapterName || source?.chapterName }}</span></p>
          <section class="note-quote-section" aria-label="原文摘录">
            <div class="note-quote-heading"><label for="notebook-quote">原文摘录</label><button type="button" class="note-link" aria-controls="notebook-quote" :aria-expanded="quoteExpanded" @click="toggleQuote">{{ quoteExpanded ? '收起摘录' : '编辑摘录' }}</button></div>
            <blockquote v-if="!quoteExpanded && quote" class="note-quote-preview"><span class="note-quote-text">{{ quote }}</span></blockquote>
            <p v-else-if="!quoteExpanded" class="note-quote-empty">暂无摘录，可直接写笔记</p>
            <textarea v-show="quoteExpanded" id="notebook-quote" ref="quoteInput" v-model="quote" :maxlength="NOTEBOOK_QUOTE_LIMIT" rows="3" placeholder="摘录内容（可编辑）" :disabled="saving" />
          </section>
          <div class="note-writing">
            <label for="notebook-content">我的笔记 <small>{{ content.length.toLocaleString() }} 字</small></label>
            <textarea id="notebook-content" ref="noteInput" v-model="content" :maxlength="NOTEBOOK_CONTENT_LIMIT" rows="7" placeholder="写下此刻的想法…" :disabled="saving" />
          </div>
        </div>
        <footer class="note-editor-footer">
          <p v-if="editorError" class="note-error" role="alert">{{ editorError }}</p>
          <p v-else class="note-save-state" role="status">{{ saving ? '正在保存到手机…' : dirty && draftAvailable ? '草稿已暂存 · 待保存到手机' : '保存后可在手机书签中查看' }}</p>
          <div class="note-editor-actions"><button type="button" :disabled="saving" @click="backToList">暂存并返回</button><button type="submit" class="note-primary" :disabled="saving || !!notebookValidation(quote, content)">{{ saving ? '正在保存…' : '保存到手机' }}</button></div>
        </footer>
      </form>
    </template>
    <template v-else>
      <div class="notebook-summary"><div><strong>{{ total }} 条笔记</strong><p>摘录与想法，随时回到原文</p></div><button type="button" :disabled="loading" @click="load">刷新</button></div>
      <div v-if="draftAvailable" class="note-draft" role="status"><span>有一份未保存草稿</span><button type="button" @click="restoreDraft">恢复</button><button type="button" @click="discardDraft">丢弃</button></div>
      <form class="notebook-search" @submit.prevent="search"><input v-model="query" type="search" maxlength="200" aria-label="搜索笔记" placeholder="搜索摘录、笔记、书名或章节" /><button type="submit">搜索</button></form>
      <p v-if="error" class="note-error" role="alert">{{ error }} <button type="button" @click="load">重试</button></p>
      <p v-if="loading" class="note-empty" role="status">正在读取手机笔记…</p>
      <div v-else-if="!notes.length" class="note-empty"><strong>{{ appliedQuery ? '没有找到相关笔记' : '把阅读中的灵感留下来' }}</strong><p>{{ appliedQuery ? '试试其他关键词' : '在阅读页选中文字，点击「记笔记」即可收录。' }}</p></div>
      <div v-else class="notebook-list" :aria-busy="loading">
        <article v-for="note in notes" :key="note.time" class="note-card">
          <header><strong>{{ note.bookName }}</strong><time :datetime="new Date(note.time).toISOString()">{{ date(note.time) }}</time></header>
          <p class="note-chapter">{{ note.chapterName || '未记录章节' }}<span v-if="note.bookAuthor"> · {{ note.bookAuthor }}</span></p>
          <blockquote v-if="note.bookText">{{ note.bookText }}</blockquote><p v-if="note.content" class="note-thought">{{ note.content }}</p>
          <footer><button type="button" class="note-link" :disabled="!note.bookUrl || deleting !== null" :title="note.bookUrl ? '回到笔记所在章节' : '书籍已不在书架，仍可编辑笔记'" @click="emit('jump', note)">返回原文</button><span /><button type="button" :disabled="deleting !== null" @click="edit(note)">编辑</button><button type="button" :disabled="deleting !== null" @click="remove(note)">{{ deleting === note.time ? '删除中…' : '删除' }}</button></footer>
        </article>
      </div>
      <div v-if="total > 40" class="notebook-pagination"><button type="button" :disabled="loading || offset === 0" @click="page(-40)">上一页</button><span>{{ Math.floor(offset / 40) + 1 }} / {{ Math.max(1, Math.ceil(total / 40)) }}</span><button type="button" :disabled="loading || offset + 40 >= total" @click="page(40)">下一页</button></div>
    </template>
  </section>
</template>

<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import API from '@api'
import ajax from '@/api/axios'
import { useBookStore } from '@/store'
import type { NotebookNote, NotebookSeed } from '@/notebook'
import { NOTEBOOK_QUOTE_LIMIT, NOTEBOOK_CONTENT_LIMIT, notebookDraftKey, notebookValidation } from '@/utils/notebook'
const props = defineProps<{ bookUrl?: string; seed?: NotebookSeed | null; embedded?: boolean }>()
const emit = defineEmits<{ jump: [note: NotebookNote]; 'mode-change': [mode: 'list' | 'new' | 'edit'] }>()
const store = useBookStore()
const endpoint = ajax.defaults.baseURL || location.origin
const stateKey = JSON.stringify(['legado-notebook-view-v1', endpoint, props.bookUrl || 'all'])
const lastDraftKey = stateKey + ':draft'
const notes = ref<NotebookNote[]>([])
const total = ref(0), offset = ref(0), query = ref(''), appliedQuery = ref('')
const loading = ref(false), saving = ref(false), deleting = ref<number | null>(null)
const error = ref(''), editorError = ref(''), editing = ref(false)
const original = ref<NotebookNote | null>(null), source = ref<NotebookSeed | null>(null)
const quote = ref(''), content = ref(''), baseline = ref(''), draftAvailable = ref(false)
const noteInput = ref<HTMLTextAreaElement>(), quoteInput = ref<HTMLTextAreaElement>()
const quoteExpanded = ref(false)
watch([editing, original], () => emit('mode-change', editing.value ? original.value ? 'edit' : 'new' : 'list'), { immediate: true })
function toggleQuote() {
  quoteExpanded.value = !quoteExpanded.value
  void nextTick(() => (quoteExpanded.value ? quoteInput.value : noteInput.value)?.focus({ preventScroll: true }))
}
const dirty = computed(() => JSON.stringify([quote.value, content.value]) !== baseline.value)
let request: AbortController | undefined, generation = 0, disposed = false
const read = (key: string) => { try { return localStorage.getItem(key) } catch { return null } }
const write = (key: string, value: string) => { try { localStorage.setItem(key, value); return true } catch { return false } }
const erase = (key: string) => { try { localStorage.removeItem(key) } catch { /* private browsing */ } }
const draftKey = () => notebookDraftKey(endpoint, original.value?.bookUrl || source.value?.bookUrl || '', original.value?.time)
const checkDraft = () => { const key = read(lastDraftKey); draftAvailable.value = !!(key && read(key)) }
const persistDraft = () => {
  if (!editing.value) return true
  const key = draftKey()
  if (!dirty.value) { erase(key); if (read(lastDraftKey) === key) erase(lastDraftKey); checkDraft(); return true }
  const ok = write(key, JSON.stringify({ original: original.value, source: source.value, quote: quote.value, content: content.value }))
  if (ok) { write(lastDraftKey, key); draftAvailable.value = true }
  else editorError.value = '浏览器无法暂存草稿，请保持本页打开并保存到手机'
  return ok
}
watch([quote, content], persistDraft, { flush: 'sync' })
const clearDraft = () => {
  const key = draftKey(); erase(key)
  if (read(lastDraftKey) === key) erase(lastDraftKey)
  checkDraft()
}
const date = (time: number) => new Intl.DateTimeFormat('zh-CN', { month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit' }).format(time)
async function load() {
  request?.abort(); const current = ++generation
  request = new AbortController(); loading.value = true; error.value = ''
  write(stateKey, JSON.stringify({ query: appliedQuery.value, offset: offset.value }))
  try {
    const { data } = await API.getNotebookNotes(props.bookUrl || '', appliedQuery.value, offset.value, request.signal)
    if (disposed || current !== generation) return
    if (!data.isSuccess) throw new Error(data.errorMsg || '无法读取笔记')
    notes.value = data.data.items; total.value = data.data.total
    if (offset.value && offset.value >= total.value) { offset.value = Math.max(0, Math.floor((total.value - 1) / 40) * 40); await load() }
  } catch (cause) {
    if (!disposed && current === generation && !request.signal.aborted) error.value = cause instanceof Error ? cause.message : '无法连接手机，请重试'
  } finally { if (!disposed && current === generation) loading.value = false }
}
function search() { appliedQuery.value = query.value.trim(); offset.value = 0; void load() }
function page(delta: number) { offset.value = Math.max(0, offset.value + delta); void load() }
async function confirmLeave() {
  if (saving.value) { ElMessage.info('正在保存，请稍候'); return false }
  if (!editing.value || !dirty.value) return true
  if (!persistDraft()) { ElMessage.warning('无法暂存草稿，请先保存到手机'); return false }
  try { await ElMessageBox.confirm('当前笔记尚未保存到手机。是否离开编辑？草稿会保留在此浏览器。', '保留草稿', { confirmButtonText: '保留草稿并离开', cancelButtonText: '继续编辑' }); return true } catch { return false }
}
async function backToList() {
  if (!await confirmLeave()) return
  editing.value = false; checkDraft(); void load()
}
function showEditor(note: NotebookNote | null, seed: NotebookSeed | null, saved?: { quote: string; content: string }) {
  editing.value = false
  original.value = note; source.value = seed
  quote.value = saved?.quote ?? note?.bookText ?? seed?.bookText ?? ''
  content.value = saved?.content ?? note?.content ?? ''
  baseline.value = JSON.stringify([note?.bookText ?? '', note?.content ?? ''])
  editorError.value = ''; quoteExpanded.value = false; editing.value = true
  if (dirty.value) persistDraft()
  void nextTick(() => noteInput.value?.focus({ preventScroll: true }))
}
function restoreDraft() {
  try {
    const key = read(lastDraftKey); const draft = JSON.parse(key ? read(key) || 'null' : 'null')
    if (!draft || typeof draft.quote !== 'string' || typeof draft.content !== 'string' || (!draft.original && !draft.source)) throw new Error()
    if (props.bookUrl && (draft.source?.bookUrl || draft.original?.bookUrl) !== props.bookUrl) throw new Error()
    showEditor(draft.original, draft.source, draft)
    editorError.value = '已恢复浏览器草稿，请保存到手机后再离开。'
  } catch { error.value = '草稿已失效'; discardDraft() }
}
function discardDraft() { const key = read(lastDraftKey); if (key) erase(key); erase(lastDraftKey); checkDraft() }
async function guardDraft() {
  checkDraft()
  if (!draftAvailable.value) return true
  try { await ElMessageBox.confirm('还有一份未保存草稿。继续编辑新内容会替换它。', '未保存草稿', { confirmButtonText: '替换草稿', cancelButtonText: '返回恢复草稿' }); discardDraft(); return true } catch { return false }
}
async function openSeed(seed: NotebookSeed) {
  if (seed.bookUrl !== props.bookUrl || !await confirmLeave()) return
  if (!await guardDraft()) return
  showEditor(null, seed)
}
async function edit(note: NotebookNote) {
  const key = notebookDraftKey(endpoint, note.bookUrl || '', note.time)
  if (read(key)) { write(lastDraftKey, key); restoreDraft(); return }
  if (!await guardDraft()) return
  showEditor(note, null)
}
async function save() {
  if (saving.value) return
  const invalid = notebookValidation(quote.value, content.value)
  if (invalid) { editorError.value = invalid; return }
  saving.value = true; editorError.value = ''
  try {
    const { data } = await API.saveNotebookNote(original.value ? {
      time: original.value.time, revision: original.value.revision, bookText: quote.value, content: content.value,
    } : { ...source.value!, bookText: quote.value, content: content.value })
    if (!data.isSuccess) throw new Error(data.errorMsg || '保存失败')
    clearDraft(); baseline.value = JSON.stringify([quote.value, content.value]); editing.value = false
    ElMessage.success('笔记已保存到手机'); await load()
  } catch (cause) { editorError.value = cause instanceof Error ? cause.message : '保存失败，输入已保留'; persistDraft() }
  finally { saving.value = false }
}
async function remove(note: NotebookNote) {
  if (deleting.value !== null) return
  try { await ElMessageBox.confirm('删除后手机书签中也会移除这条笔记。', '删除笔记？', { type: 'warning', confirmButtonText: '删除', cancelButtonText: '取消' }) } catch { return }
  deleting.value = note.time; error.value = ''
  try {
    const { data } = await API.deleteNotebookNote(note)
    if (!data.isSuccess) throw new Error(data.errorMsg || '删除失败')
    const key = notebookDraftKey(endpoint, note.bookUrl || '', note.time); erase(key)
    if (read(lastDraftKey) === key) erase(lastDraftKey)
    checkDraft(); ElMessage.success('已删除笔记'); await load()
  } catch (cause) { error.value = cause instanceof Error ? cause.message : '删除失败' }
  finally { deleting.value = null }
}
const refresh = () => { if (!document.hidden && !editing.value && !saving.value && deleting.value === null) void load() }
const beforeUnload = (event: BeforeUnloadEvent) => { if (editing.value && dirty.value) { persistDraft(); event.preventDefault(); event.returnValue = '' } }
onMounted(() => {
  try { const state = JSON.parse(read(stateKey) || 'null'); if (typeof state?.query === 'string' && Number.isInteger(state.offset) && state.offset >= 0 && state.offset <= 1000000) { query.value = appliedQuery.value = state.query.slice(0, 200); offset.value = state.offset } } catch { /* first visit */ }
  checkDraft(); void load()
  if (props.seed) void openSeed(props.seed)
  window.addEventListener('focus', refresh); document.addEventListener('visibilitychange', refresh); window.addEventListener('beforeunload', beforeUnload)
})
watch(() => props.seed, seed => { if (seed) void openSeed(seed) })
onUnmounted(() => { persistDraft(); disposed = true; generation++; request?.abort(); window.removeEventListener('focus', refresh); document.removeEventListener('visibilitychange', refresh); window.removeEventListener('beforeunload', beforeUnload) })
defineExpose({ confirmLeave, openSeed, backToList })
</script>

<style scoped>
.notebook-panel { --note-bg: #fff; --note-ink: #27364a; --note-muted: #738197; --note-line: #e4e9ef; --note-soft: #f5f7fb; --note-accent: #385f92; color: var(--note-ink); background: var(--note-bg); font: 14px/1.6 system-ui, sans-serif; min-width: 0; }
.notebook-night { --note-bg: #20252e; --note-ink: #e0e6ef; --note-muted: #a6b0c0; --note-line: #3d4653; --note-soft: #292f3b; --note-accent: #a6c7f5; }
.notebook-panel button { border: 1px solid var(--note-line); background: var(--note-bg); color: inherit; padding: 6px 12px; border-radius: 7px; font: inherit; cursor: pointer; }
.notebook-panel button:hover:not(:disabled) { border-color: var(--note-accent); color: var(--note-accent); }
.notebook-panel button:disabled { opacity: .45; cursor: default; }
.notebook-panel button:focus-visible, .notebook-panel input:focus-visible, .notebook-panel textarea:focus-visible { outline: 2px solid var(--note-accent); outline-offset: 2px; }
.notebook-summary, .note-editor-heading { display: flex; align-items: center; justify-content: space-between; gap: 12px; margin-bottom: 18px; }
.notebook-summary strong { font-size: 19px; }.notebook-summary p { margin: 2px 0 0; font-size: 12px; color: var(--note-muted); }
.notebook-search { display: flex; gap: 8px; margin-bottom: 18px; }.notebook-search input { flex: 1; min-width: 0; }
.notebook-panel input, .notebook-panel textarea { box-sizing: border-box; border: 1px solid var(--note-line); border-radius: 8px; padding: 10px 12px; background: var(--note-bg); color: inherit; font: inherit; }
.notebook-list { display: grid; gap: 16px; }.note-card { padding: 18px; border: 1px solid var(--note-line); border-radius: 12px; overflow-wrap: anywhere; }
.note-card header { display: flex; flex-wrap: wrap; justify-content: space-between; gap: 4px 12px; }.note-card time { color: var(--note-muted); font-size: 12px; }
.note-chapter, .note-location { color: var(--note-muted); font-size: 12px; margin: 4px 0 12px; overflow-wrap: anywhere; }
.note-card blockquote { border-left: 3px solid #7b9bc3; background: var(--note-soft); padding: 10px 14px; margin: 12px 0; white-space: pre-wrap; max-height: 240px; overflow: auto; }
.note-thought { white-space: pre-wrap; max-height: 260px; overflow: auto; }.note-card footer { display: flex; gap: 8px; align-items: center; margin-top: 14px; }.note-card footer > span { flex: 1; }
.notebook-panel .note-link { border-color: transparent; padding-left: 0; color: var(--note-accent); }.note-editor-heading strong { font-size: 17px; }
.note-empty { padding: 56px 12px; text-align: center; color: var(--note-muted); }.note-empty p { font-size: 13px; }
.notebook-editing { display: flex; flex-direction: column; height: 100%; min-height: 0; }
.note-editor-heading { flex-shrink: 0; margin-bottom: 12px; }
.note-editor { display: flex; flex: 1; flex-direction: column; min-height: 0; }
.note-editor-body { display: flex; flex: 1; flex-direction: column; gap: var(--notebook-editor-gap, 12px); min-height: 0; overflow-y: auto; overscroll-behavior: contain; padding: 3px; }
.note-editor .note-location { display: var(--notebook-location-display, block); flex-shrink: 0; white-space: nowrap; text-overflow: ellipsis; overflow: hidden; margin: 0; }
.note-editor label { display: flex; justify-content: space-between; align-items: center; gap: 8px; font-weight: 600; }
.note-editor small { font-weight: 400; color: var(--note-muted); font-size: 12px; }
.note-quote-section { flex-shrink: 0; min-width: 0; }
.note-quote-heading { display: flex; justify-content: space-between; align-items: center; gap: 8px; }
.notebook-panel .note-quote-heading button { padding: 2px 0 2px 8px; font-size: 12px; }
.note-quote-preview { display: var(--notebook-preview-display, block); overflow: hidden; overflow-wrap: anywhere; white-space: pre-wrap; margin: 6px 0 0; padding: 6px 10px; border-left: 3px solid var(--note-line); border-radius: 0 6px 6px 0; background: var(--note-soft); color: var(--note-muted); font-size: 13px; line-height: 1.6; }
.note-quote-text { display: -webkit-box; -webkit-line-clamp: var(--notebook-quote-lines, 2); -webkit-box-orient: vertical; overflow: hidden; }
.note-quote-empty { display: var(--notebook-preview-display, block); margin: 4px 0 0; color: var(--note-muted); font-size: 12px; }
.note-editor textarea { width: 100%; resize: none; font-size: 16px; line-height: 1.7; }
#notebook-quote { display: block; height: var(--notebook-quote-height, clamp(56px, 14dvh, 120px)); margin-top: 6px; }
.note-writing { display: flex; flex: 1; flex-direction: column; gap: min(8px, var(--notebook-editor-gap, 8px)); min-height: 112px; }
#notebook-content { flex: 1; min-height: 80px; }
.note-editor-footer { flex-shrink: 0; padding: 10px 3px max(12px, env(safe-area-inset-bottom)); border-top: 1px solid var(--note-line); margin-top: 12px; }
.note-editor-actions, .notebook-pagination { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.notebook-pagination { margin-top: 16px; }
.notebook-panel .note-editor-actions button { min-height: 40px; padding: 8px 14px; }
.notebook-panel .note-primary { color: #fff; background: #385f92; border-color: #385f92; }.notebook-panel .note-primary:hover:not(:disabled) { color: #fff; background: #2e527f; }
.note-save-state { font-size: 12px; color: var(--note-muted); margin: 0 0 8px; }
.note-error { color: #c54444; overflow-wrap: anywhere; }.notebook-night .note-error { color: #ffaaaa; }
.note-editor-footer .note-error { font-size: 12px; margin: 0 0 8px; max-height: 64px; overflow-y: auto; }
@media (max-height: 520px) { .note-editor-body { gap: 6px; }.note-editor .note-location { display: none; }.note-quote-text { -webkit-line-clamp: 1; }.note-quote-preview { padding-top: 3px; padding-bottom: 3px; }.note-editor-footer { margin-top: 6px; padding-top: 6px; }.note-save-state { margin-bottom: 4px; } }
.note-draft { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; padding: 10px; margin-bottom: 14px; background: var(--note-soft); border-radius: 8px; }.note-draft span { flex: 1; min-width: 130px; }
@media (max-width: 400px) { .note-card { padding: 12px; }.notebook-panel button { padding: 6px 9px; } }
</style>

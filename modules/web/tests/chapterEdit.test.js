import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import test from 'node:test'

const component = readFileSync(
  new URL('../src/views/BookChapter.vue', import.meta.url),
  'utf8',
)
const api = readFileSync(new URL('../src/api/api.ts', import.meta.url), 'utf8')

test('edits text inline in the reader and keeps the editor unobtrusive', () => {
  assert.match(component, /v-else-if="showContent && editMode && editChapterIndex === data\.index"/)
  assert.match(component, /:ref="setEditTextarea"[\s\S]*?class="chapter-edit-textarea"/)
  assert.match(component, /const setEditTextarea = \(element: unknown\)[\s\S]*?element instanceof HTMLTextAreaElement/)
  assert.match(component, /aria-label="编辑章节正文，内容会自动保存并同步到手机"/)
  assert.match(component, /\.chapter-edit-status[\s\S]*?position: fixed/)
  assert.match(component, /width: readWidth\.value/)
  assert.doesNotMatch(component, /chapter-wrapper\.chapter-editing \.chapter|width: editMode\.value \? '100%'/)
  assert.match(component, /const resizeEditTextarea = \(textarea = editTextarea\.value\)[\s\S]*?const currentHeight = textarea\.getBoundingClientRect\(\)\.height[\s\S]*?Math\.max\(textarea\.scrollHeight, minHeight, currentHeight\)/)
  assert.doesNotMatch(component, /textarea\.style\.height = 'auto'/)
  assert.match(component, /const updateReadingProgress = \(\) =>[\s\S]*?if \(editMode\.value \|\| readerKind\.value !== 'text'\) return/)
  assert.match(component, /const handleKeyPress = \(event: KeyboardEvent\) =>[\s\S]*?editMode\.value \|\| reviewVisible\.value/)
  assert.match(component, /watch\(editMode, editing[\s\S]*?rootStyle\.setProperty\('overflow-anchor', 'none'\)/)
  assert.match(component, /onUnmounted\(\(\) => \{[\s\S]*?restoreReaderScrollAnchor\(\)/)
  assert.match(component, /\.chapter-inline-editor \{[\s\S]*?overflow-anchor: none;/)
  assert.match(component, /watch\(\[fontFamily, fontSize\][\s\S]*?nextTick\(resizeEditTextarea\)/)
  assert.match(component, /min-height: max\(60vh, 420px\)/)
  assert.match(component, /overflow: hidden;[\s\S]*?resize: none;/)
})

test('supports Ctrl+Z after completion and refuses to overwrite later phone changes', () => {
  assert.match(component, /editSessionStartContent\.value = snapshot\.content/)
  assert.match(component, /if \(synced && sourceIndex !== null && completedText !== editSessionStartContent\.value\)[\s\S]*?saveCompletedEditUndo\([\s\S]*?before: editSessionStartContent\.value[\s\S]*?afterHash: editFingerprint\(completedText\)/)
  assert.match(component, /const handleCompletedEditUndo = \(event: KeyboardEvent\)[\s\S]*?event\.ctrlKey \|\| event\.metaKey[\s\S]*?event\.key\.toLowerCase\(\) !== 'z'[\s\S]*?undoCompletedChapterEdit\(\)/)
  assert.match(component, /API\.openChapterEdit\(store\.readingBook\.bookUrl, history\.sourceIndex\)[\s\S]*?editFingerprint\(snapshot\.content\) !== history\.afterHash[\s\S]*?API\.saveChapterEdit\(snapshot\.editId, history\.before\)/)
  assert.match(component, /window\.addEventListener\('keydown', handleCompletedEditUndo, true\)/)
  assert.match(component, /window\.removeEventListener\('keydown', handleCompletedEditUndo, true\)/)
})

test('debounces local recovery writes and serializes automatic server saves', () => {
  assert.match(component, /queuePersistEditDraft\(\)/)
  assert.match(component, /\}, 300\)/)
  assert.match(component, /editSaveTimer = window\.setTimeout\(\(\) => \{ void saveChapterDraft\(\) \}, 850\)/)
  assert.match(component, /if \(editSavePromise\) \{[\s\S]*?await editSavePromise/)
  assert.match(component, /API\.saveChapterEdit\(editSessionId\.value, body\)/)
  assert.match(api, /const saveChapterEdit = \(editId: string, content: string\) =>[\s\S]*?ajax\.post<LeagdoApiResponse<boolean>>\('saveChapterEdit'/)
})

test('preserves drafts on page exit and flushes pending changes when hidden', () => {
  assert.match(component, /const warnBeforeEditDraftExit = \(event: BeforeUnloadEvent\)[\s\S]*?persistEditDraft\(\)/)
  assert.match(component, /document\.visibilityState === 'hidden'[\s\S]*?persistEditDraft\(\)[\s\S]*?void saveChapterDraft\(\)/)
  assert.match(component, /仍有正文未同步。草稿已保存在此浏览器/)
})

test('requires a safe rebase or explicit confirmation before replacing changed phone text', () => {
  assert.match(component, /snapshot\.content !== editBaseline\.value/)
  assert.match(component, /手机正文已有不同修改；确认后可用此草稿覆盖/)
  assert.match(component, /覆盖手机正文/)
  assert.match(component, /snapshot\.content === editText\.value/)
})

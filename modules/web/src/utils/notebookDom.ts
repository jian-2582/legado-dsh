import { NOTEBOOK_QUOTE_LIMIT, notebookQuotePosition } from './notebook'
import { makeSearchAnchor } from './contentSearch'
import { revealContentSearchHit } from './contentSearchDom'
import type { NotebookNote, NotebookSeed } from '@/notebook'

function notebookDocument(root: HTMLElement) {
  const elements: (HTMLElement | null)[] = [root.querySelector('.title-text')]
  root.querySelectorAll<HTMLElement>('.paragraph').forEach(paragraph => {
    elements.push(paragraph.querySelector(':scope > p'))
  })
  let position = 0
  const parts = elements.map(element => {
    const text = element?.textContent || ''
    const part = { element, text, position }
    position += text.length + 1
    return part
  })
  return { text: parts.map(part => part.text).join('\n'), parts }
}

/** UTF-16 offsets match Android String/Bookmark positions, including emoji and nested inline HTML. */
export function captureNotebookSelection(selection: Selection | null, catalog: { index: number; title: string }[]):
  Omit<NotebookSeed, 'bookUrl'> | { error: string } | null {
  if (!selection || selection.isCollapsed || selection.rangeCount !== 1) return null
  const range = selection.getRangeAt(0)
  const element = (node: Node) => node.nodeType === 1 ? node as Element : node.parentElement
  const start = element(range.startContainer)?.closest<HTMLElement>('.title-text, .paragraph > p')
  const end = element(range.endContainer)?.closest<HTMLElement>('.title-text, .paragraph > p')
  const root = start?.closest<HTMLElement>('[data-chapter-index]')
  if (!start || !end || !root?.closest('[data-dsh-reader]')) return null
  if (end.closest('[data-chapter-index]') !== root) return { error: '请在同一章节内选择文本' }
  const chapter = catalog[Number(root.dataset.chapterIndex)]
  if (!chapter) return null
  const snapshot = notebookDocument(root)
  const offset = (block: HTMLElement, node: Node, at: number) => {
    const part = snapshot.parts.find(part => part.element === block)
    if (!part) return null
    const prefix = document.createRange()
    prefix.selectNodeContents(block)
    prefix.setEnd(node, at)
    return part.position + prefix.toString().length
  }
  const from = offset(start, range.startContainer, range.startOffset)
  const to = offset(end, range.endContainer, range.endOffset)
  if (from === null || to === null || to <= from) return null
  const selected = snapshot.text.slice(from, to)
  const bookText = selected.trim()
  if (!bookText) return null
  if (bookText.length > NOTEBOOK_QUOTE_LIMIT) return { error: '摘录最多 20000 字，请缩小选文范围' }
  return { chapterIndex: chapter.index, chapterName: chapter.title,
    chapterPos: from + selected.length - selected.trimStart().length, bookText }
}

export function revealNotebookNote(root: HTMLElement, note: Pick<NotebookNote, 'bookText' | 'chapterPos' | 'chapterIndex' | 'chapterName'>): boolean {
  const { text } = notebookDocument(root)
  const position = notebookQuotePosition(text, note.bookText, note.chapterPos)
  if (position === null) return false
  return revealContentSearchHit(root, {
    ...makeSearchAnchor(text, position), chapterIndex: note.chapterIndex, chapterTitle: note.chapterName,
    length: note.bookText.length, tail: note.bookText.slice(-48),
    excerptBefore: '', excerptMatch: note.bookText, excerptAfter: '',
  })
}

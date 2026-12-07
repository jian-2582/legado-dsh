import DOMPurify from 'dompurify'
import { makeSearchAnchor, resolveSearchAnchor } from './contentSearch'
import type { ContentSearchHit, ReadingSearchAnchor } from './contentSearch'

type SearchPart = { text: string; start: number; element: HTMLElement | null }

export async function searchDocumentText(
  title: string,
  content: string,
  signal: AbortSignal,
): Promise<string> {
  const text: string[] = [title]
  let lastYield = performance.now()
  for (const paragraph of content.split(/\n+/)) {
    if (signal.aborted) throw new DOMException('搜索已停止', 'AbortError')
    if (!/[<&]/.test(paragraph)) text.push(paragraph)
    else if (/^\s*<img[^>]*src[^>]+>$/.test(paragraph)) text.push('')
    else {
      if (paragraph.length > 128000)
        throw new Error('章节中的 HTML 段落过大，请先整理正文后重试')
      const template = document.createElement('template')
      template.innerHTML = DOMPurify.sanitize(paragraph, {
        USE_PROFILES: { html: true },
        FORBID_TAGS: ['form', 'iframe', 'object', 'embed', 'style'],
        FORBID_ATTR: ['srcdoc'],
      })
      text.push(template.content.textContent || '')
    }
    // HTML decoding needs the DOM. Yield between paragraphs so Stop/typing still work.
    if (performance.now() - lastYield > 8) {
      await new Promise<void>(resolve => setTimeout(resolve, 0))
      lastYield = performance.now()
    }
  }
  return text.join('\n')
}

function renderedDocument(root: HTMLElement) {
  const elements: (HTMLElement | null)[] = [root.querySelector('.title-text')]
  for (const paragraph of root.querySelectorAll<HTMLElement>('.paragraph')) {
    elements.push(paragraph.querySelector(':scope > p'))
  }
  let start = 0
  const parts: SearchPart[] = elements.map(element => {
    const text = element?.textContent || ''
    const part = { text, start, element }
    start += text.length + 1
    return part
  })
  return { text: parts.map(part => part.text).join('\n'), parts }
}

/** Capture the visible text, excluding comment buttons and other reading controls. */
export function captureReadingSearchAnchor(
  root: HTMLElement,
  chapters: { index: number }[],
): ReadingSearchAnchor | null {
  const chapterRoots = root.querySelectorAll<HTMLElement>(
    '[data-chapter-index]',
  )
  for (const chapterRoot of chapterRoots) {
    if (chapterRoot.getBoundingClientRect().bottom <= 24) continue
    const chapter = chapters[Number(chapterRoot.dataset.chapterIndex)]
    if (!chapter) continue
    const snapshot = renderedDocument(chapterRoot)
    const part = snapshot.parts.find(
      part => part.element && part.element.getBoundingClientRect().bottom > 24,
    )
    if (!part?.element) continue
    let offset = 0
    const rect = part.element.getBoundingClientRect()
    const caretDocument = document as Document & {
      caretRangeFromPoint?: (x: number, y: number) => Range | null
      caretPositionFromPoint?: (
        x: number,
        y: number,
      ) => { offsetNode: Node; offset: number } | null
    }
    const x = Math.min(rect.right - 1, rect.left + 1)
    const y = Math.max(25, rect.top + 1)
    const caret =
      rect.top < 24 ? caretDocument.caretPositionFromPoint?.(x, y) : null
    const range =
      rect.top < 24 ? caretDocument.caretRangeFromPoint?.(x, y) : null
    const node = caret?.offsetNode || range?.startContainer
    const nodeOffset = caret?.offset ?? range?.startOffset
    if (node && nodeOffset !== undefined && part.element.contains(node)) {
      const prefix = document.createRange()
      prefix.selectNodeContents(part.element)
      prefix.setEnd(node, nodeOffset)
      offset = prefix.toString().length
    }
    return {
      chapterIndex: chapter.index,
      ...makeSearchAnchor(snapshot.text, part.start + offset),
    }
  }
  return null
}

type HighlightRegistry = {
  set(name: string, value: unknown): void
  delete(name: string): void
}
const registry = () =>
  (globalThis.CSS as typeof CSS & { highlights?: HighlightRegistry })
    ?.highlights
let fallbackSelection: Range | null = null
export function clearContentSearchHighlight() {
  registry()?.delete('legado-search-match')
  if (fallbackSelection) {
    const selection = window.getSelection()
    if (selection?.rangeCount && selection.getRangeAt(0) === fallbackSelection)
      selection.removeAllRanges()
    fallbackSelection = null
  }
}

function textRange(
  element: HTMLElement,
  start: number,
  end: number,
): Range | null {
  const walker = document.createTreeWalker(element, NodeFilter.SHOW_TEXT)
  const range = document.createRange()
  let offset = 0
  let started = false
  while (walker.nextNode()) {
    const node = walker.currentNode
    const length = node.textContent?.length || 0
    if (!started && start <= offset + length) {
      range.setStart(node, Math.max(0, start - offset))
      started = true
    }
    if (started && end <= offset + length) {
      range.setEnd(node, Math.max(0, end - offset))
      return range
    }
    offset += length
  }
  return null
}

export function revealContentSearchHit(
  root: HTMLElement,
  hit: ContentSearchHit,
): boolean {
  clearContentSearchHighlight()
  const snapshot = renderedDocument(root)
  const position = resolveSearchAnchor(snapshot.text, hit)
  if (position === null) return false
  if (
    hit.length &&
    snapshot.text.slice(
      position + hit.length - hit.tail.length,
      position + hit.length,
    ) !== hit.tail
  )
    return false
  // Zero-width matches still need a visible target, including at a newline or EOF.
  let visualPosition = position
  if (!hit.length) {
    const nonempty = snapshot.parts.filter(
      part => part.element && part.text.length,
    )
    const part =
      nonempty.find(part => part.start + part.text.length > position) ||
      nonempty[nonempty.length - 1]
    if (part)
      visualPosition = Math.max(
        part.start,
        Math.min(position, part.start + part.text.length - 1),
      )
  }
  const end = Math.min(
    snapshot.text.length,
    visualPosition + Math.max(1, hit.length),
  )
  const ranges: Range[] = []
  for (const part of snapshot.parts) {
    if (
      !part.element ||
      part.start >= end ||
      part.start + part.text.length <= visualPosition
    )
      continue
    const range = textRange(
      part.element,
      Math.max(0, visualPosition - part.start),
      Math.min(part.text.length, end - part.start),
    )
    if (range) ranges.push(range)
  }
  const target =
    ranges[0]?.startContainer.parentElement ||
    snapshot.parts.find(part => part.start >= position)?.element
  if (!target) return false
  const HighlightCtor = (
    globalThis as unknown as { Highlight?: new (...ranges: Range[]) => unknown }
  ).Highlight
  if (HighlightCtor && registry())
    registry()!.set('legado-search-match', new HighlightCtor(...ranges))
  else if (ranges.length) {
    const selection = window.getSelection()
    selection?.removeAllRanges()
    selection?.addRange(ranges[0])
    fallbackSelection = ranges[0]
  }
  window.scrollTo({
    top: Math.max(
      0,
      window.scrollY +
        (ranges[0]?.getBoundingClientRect().top ??
          target.getBoundingClientRect().top) -
        100,
    ),
    behavior: 'instant',
  })
  return true
}

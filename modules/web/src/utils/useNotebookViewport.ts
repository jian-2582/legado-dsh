import { onUnmounted, ref, watch, type CSSProperties, type Ref } from 'vue'

// Follow the visible area when a mobile keyboard resizes or pans the viewport.
export function useNotebookViewport(active: Ref<boolean>): Ref<CSSProperties> {
  const style = ref<CSSProperties>({})
  let cleanup: (() => void) | undefined
  watch(active, enabled => {
    cleanup?.()
    cleanup = undefined
    if (!enabled) { style.value = {}; return }
    const viewport = window.visualViewport
    let frame = 0
    const measure = () => {
      const height = viewport?.height ?? window.innerHeight
      style.value = {
        top: `${Math.max(0, viewport?.offsetTop ?? 0)}px`, height: `${height}px`,
        '--notebook-editor-gap': height <= 520 ? '6px' : '12px',
        '--notebook-location-display': height <= 520 ? 'none' : 'block',
        '--notebook-quote-lines': height <= 520 ? '1' : '2',
        '--notebook-preview-display': height <= 520 ? 'none' : 'block',
        '--notebook-quote-height': `${Math.max(56, Math.min(120, height * 0.14))}px`,
      }
    }
    const schedule = () => {
      cancelAnimationFrame(frame)
      frame = requestAnimationFrame(measure)
    }
    measure()
    viewport?.addEventListener('resize', schedule)
    viewport?.addEventListener('scroll', schedule)
    window.addEventListener('resize', schedule)
    cleanup = () => {
      cancelAnimationFrame(frame)
      viewport?.removeEventListener('resize', schedule)
      viewport?.removeEventListener('scroll', schedule)
      window.removeEventListener('resize', schedule)
    }
  }, { immediate: true })
  onUnmounted(() => cleanup?.())
  return style
}

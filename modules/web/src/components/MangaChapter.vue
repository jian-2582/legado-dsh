<template>
  <section ref="reader" class="manga-reader" aria-label="漫画阅读">
    <header class="manga-heading">
      <h1>{{ title }}</h1>
      <label>跳至 <select :value="currentPage" aria-label="漫画页码" @change="jumpToPage(Number(($event.target as HTMLSelectElement).value))">
        <option v-for="(_, index) in images" :key="index" :value="index">{{ index + 1 }} / {{ images.length }}</option>
      </select> 页</label>
    </header>
    <figure v-for="(src, index) in images" :key="`${index}:${src}`" :ref="element => setPage(element, index)"
      :data-chapterpos="index" class="manga-page" :aria-label="`第 ${index + 1} 页`">
      <img v-if="!failed.has(index)" :src="imageUrl(src, index)" :alt="`${title} · 第 ${index + 1} 页`"
        :loading="Math.abs(index - startPage) <= 1 ? 'eager' : 'lazy'" decoding="async"
        @load="onImageLoaded(index)" @error="failed.add(index)" />
      <div v-else class="manga-error" role="status">
        <span>第 {{ index + 1 }} 页加载失败</span><button type="button" @click="retry(index)">重新加载</button>
      </div>
      <figcaption>{{ index + 1 }} / {{ images.length }}</figcaption>
    </figure>
  </section>
</template>

<script setup lang="ts">
import API from '@api'
import { mangaPage } from '@/utils/mediaProgress'
import type { ComponentPublicInstance } from 'vue'
const props = defineProps<{ title: string; images: string[]; bookUrl: string; startPosition: number; active: boolean }>()
const emit = defineEmits<{ progress: [position: number] }>()
const reader = ref<HTMLElement>()
const startPage = mangaPage(props.startPosition, props.images.length)
const currentPage = ref(startPage)
const failed = reactive(new Set<number>())
const retries = reactive(new Map<number, number>())
const pages: HTMLElement[] = []
let restoring: number | null = null
let observer: IntersectionObserver | undefined
let resizeObserver: ResizeObserver | undefined
let resizeFrame: number | undefined
let previousWidth = 0
const imageUrl = (src: string, index: number) => {
  const url = new URL(API.getProxyImageUrl(props.bookUrl, src, 1600))
  if (retries.has(index)) url.searchParams.set('_retry', String(retries.get(index)))
  return url.toString()
}
const setPage = (element: Element | ComponentPublicInstance | null, index: number) => {
  if (element instanceof HTMLElement) pages[index] = element
}
const scrollToReadedLength = (position: number) => {
  const index = mangaPage(position, props.images.length)
  restoring = index
  currentPage.value = index
  emit('progress', index)
  pages[index]?.scrollIntoView({ block: 'start' })
}
const jumpToPage = (index: number) => {
  scrollToReadedLength(index)
  const image = pages[index]?.querySelector('img')
  if (image) image.loading = 'eager'
}
const onImageLoaded = (index: number) => {
  if (restoring !== index) return
  void nextTick(() => { pages[index]?.scrollIntoView({ block: 'start' }); restoring = null })
}
const retry = (index: number) => { retries.set(index, Date.now()); failed.delete(index) }
const cancelRestore = () => { restoring = null }
onMounted(() => {
  observer = new IntersectionObserver(entries => {
    const visible = entries.filter(item => item.isIntersecting).sort((a, b) => a.boundingClientRect.top - b.boundingClientRect.top)
    if (visible[0] && restoring === null) {
      const position = Number((visible[0].target as HTMLElement).dataset.chapterpos)
      currentPage.value = position
      emit('progress', position)
    }
  }, { rootMargin: '-10% 0px -50% 0px' })
  pages.forEach(page => observer?.observe(page))
  window.addEventListener('wheel', cancelRestore, { passive: true })
  window.addEventListener('touchstart', cancelRestore, { passive: true })
  // Preserve the current page when the DSH sidebar or device orientation changes width.
  previousWidth = reader.value?.getBoundingClientRect().width || 0
  resizeObserver = new ResizeObserver(entries => {
    const width = entries[0]?.contentRect.width || 0
    const changed = Math.abs(width - previousWidth) > 1
    previousWidth = width
    if (!changed || !props.active) return
    const index = currentPage.value
    if (resizeFrame !== undefined) cancelAnimationFrame(resizeFrame)
    resizeFrame = requestAnimationFrame(() => pages[index]?.scrollIntoView({ block: 'start' }))
  })
  if (reader.value) resizeObserver.observe(reader.value)
})
onBeforeUnmount(() => {
  observer?.disconnect()
  resizeObserver?.disconnect()
  if (resizeFrame !== undefined) cancelAnimationFrame(resizeFrame)
  window.removeEventListener('wheel', cancelRestore)
  window.removeEventListener('touchstart', cancelRestore)
})
defineExpose({ scrollToReadedLength })
</script>

<style scoped>
.manga-reader { width: 100%; }
.manga-heading { display: flex; flex-wrap: wrap; align-items: center; justify-content: space-between; gap: 12px; padding: 20px 0; }
h1 { font-size: 1.3rem; margin: 0; }
select, button { color: inherit; font: inherit; border: 1px solid #8886; background: transparent; border-radius: 8px; padding: 6px 10px; }
.manga-heading label { font-size: 14px; white-space: nowrap; }
.manga-page { margin: 0; position: relative; scroll-margin-top: 12px; overflow-anchor: auto; }
.manga-page img { display: block; width: 100%; height: auto; aspect-ratio: auto 2 / 3; object-fit: contain; }
figcaption { position: absolute; bottom: 6px; right: 8px; background: #0009; color: white; padding: 2px 7px; border-radius: 5px; font: 12px sans-serif; pointer-events: none; }
.manga-error { min-height: 360px; display: flex; align-items: center; justify-content: center; flex-direction: column; gap: 14px; background: #8881; font-size: 15px; }
</style>

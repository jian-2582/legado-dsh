<template>
  <main class="notebook-page" :class="{ night: store.isNight, 'notebook-page-editing': editing }" :style="editorViewport">
    <header v-if="!editing" class="notebook-header"><h1>笔记本</h1><nav aria-label="阅读导航"><router-link to="/">书架</router-link><router-link to="/explore">发现</router-link><router-link to="/bookSource">书源</router-link><router-link to="/notebook" aria-current="page">笔记本</router-link></nav></header>
    <NotebookPanel ref="panel" @mode-change="editing = $event !== 'list'" @jump="jump" />
  </main>
</template>
<script setup lang="ts">
import { ref } from 'vue'
import { onBeforeRouteLeave, useRouter } from 'vue-router'
import { useBookStore } from '@/store'
import NotebookPanel from '@/components/NotebookPanel.vue'
import { useNotebookViewport } from '@/utils/useNotebookViewport'
import type { NotebookNote } from '@/notebook'
const store = useBookStore(), router = useRouter()
const editing = ref(false)
const editorViewport = useNotebookViewport(editing)
const panel = ref<InstanceType<typeof NotebookPanel>>()
onBeforeRouteLeave(async () => (await panel.value?.confirmLeave()) !== false)
function jump(note: NotebookNote) {
  if (!note.bookUrl) return
  sessionStorage.setItem('bookUrl', note.bookUrl)
  sessionStorage.setItem('bookName', note.bookName)
  sessionStorage.setItem('bookAuthor', note.bookAuthor)
  sessionStorage.setItem('chapterIndex', String(note.chapterIndex))
  sessionStorage.setItem('chapterPos', String(note.chapterPos))
  sessionStorage.setItem('isSeachBook', 'false')
  sessionStorage.setItem('notebookReadingTarget', JSON.stringify(note))
  void router.push({ path: '/chapter', state: { readingReturnTo: '/notebook' } })
}
</script>
<style scoped>
.notebook-page { box-sizing: border-box; min-height: 100vh; padding: 28px max(20px, calc((100% - 860px) / 2)) 70px; background: #fff; color: #27364a; }
.notebook-page.night { background: #20252e; color: #e0e6ef; }.notebook-header { display: flex; justify-content: space-between; align-items: center; gap: 16px; padding-bottom: 24px; margin-bottom: 24px; border-bottom: 1px solid #899bb533; }.notebook-header h1 { font: 600 24px/1.4 system-ui, sans-serif; margin: 0; white-space: nowrap; }.notebook-header nav { display: flex; gap: 18px; flex-wrap: wrap; }.notebook-header a { color: inherit; text-decoration: none; font-size: 14px; opacity: .65; }.notebook-header a[aria-current] { opacity: 1; color: #668fc4; }
@media (max-width: 480px) { .notebook-page { padding: 20px 14px 80px; }.notebook-header { align-items: flex-start; flex-direction: column; gap: 12px; }.notebook-header nav { gap: 24px; } }
.notebook-page.notebook-page-editing { position: fixed; z-index: 1902; left: 0; right: var(--dsh-sidebar-width, 0px); display: flex; flex-direction: column; min-height: 0; padding: 12px max(14px, calc((100% - 860px) / 2)) 0; overflow: hidden; }
.notebook-page-editing :deep(.notebook-panel) { flex: 1; min-height: 0; }
</style>

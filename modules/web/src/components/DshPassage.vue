<template>
  <aside class="dsh-passage" :class="{ 'dsh-passage-dark': dark }" aria-label="DSH 选文" @keydown.stop @keyup.stop @pointerdown.stop>
    <div class="dsh-passage-heading"><strong>已选 {{ [...text].length }} 字</strong><span :title="chapter">{{ chapter }}</span><button type="button" aria-label="清除 DSH 选文" @click="$emit('clear')">×</button></div>
    <p :title="text">{{ text }}</p>
    <div class="dsh-passage-actions">
      <button type="button" class="dsh-note-action" @click="$emit('note')">记笔记</button>
      <button v-for="action in actions" :key="action.id" type="button" :disabled="busy" @click="$emit('action', action.id)">{{ action.label }}</button>
    </div>
    <small v-if="status" role="status">{{ status }}</small>
  </aside>
</template>

<script setup lang="ts">
import type { DshSelectionAction } from '@/utils/dshWeb'
defineProps<{ text: string; chapter: string; dark: boolean; status: string; busy: boolean }>()
defineEmits<{ action: [action: DshSelectionAction]; clear: []; note: [] }>()
const actions: { id: DshSelectionAction; label: string }[] = [
  { id: 'explain', label: '解释' }, { id: 'translate', label: '白话翻译' },
  { id: 'polish', label: '润色' }, { id: 'ask', label: '提问' },
]
</script>

<style scoped>
.dsh-passage { --quote-bg: #f1f5fb; --quote-text: #304564; --quote-muted: #65758b; flex-shrink: 0; box-sizing: border-box; padding: 9px 12px; border-bottom: 1px solid #899bb52b; background: var(--quote-bg); color: var(--quote-text); font: 12px/1.5 system-ui, sans-serif; }
.dsh-passage-dark { --quote-bg: #202a39; --quote-text: #dce5f4; --quote-muted: #a7b4c9; }
.dsh-passage-float { position: fixed; right: 24px; bottom: max(82px, calc(env(safe-area-inset-bottom) + 82px)); z-index: 1901; width: 340px; max-width: calc(100vw - 32px); border: 1px solid #899bb53b; border-radius: 12px; box-shadow: 0 8px 32px #14233b26; }
.dsh-passage-heading { display: flex; align-items: center; gap: 8px; }
.dsh-passage-heading strong { font-weight: 600; white-space: nowrap; }
.dsh-passage-heading span { flex: 1; overflow: hidden; white-space: nowrap; text-overflow: ellipsis; color: var(--quote-muted); }
.dsh-passage p { display: -webkit-box; -webkit-box-orient: vertical; -webkit-line-clamp: 2; overflow: hidden; overflow-wrap: anywhere; margin: 4px 0 8px; white-space: pre-wrap; }
.dsh-passage button { border: 1px solid #899bb547; border-radius: 6px; padding: 4px 10px; background: transparent; color: inherit; font: inherit; cursor: pointer; }
.dsh-passage button:hover { background: #718bb51c; }
.dsh-passage button:disabled { opacity: .5; cursor: wait; }
.dsh-passage-heading button { margin-left: auto; border: 0; padding: 0 4px; font-size: 19px; line-height: 22px; }
.dsh-passage-actions { display: flex; gap: 6px; flex-wrap: wrap; }
.dsh-passage small { display: block; margin-top: 5px; color: var(--quote-muted); font-size: 11px; }
@media (max-width: 640px) { .dsh-passage-float { right: 16px; } }
</style>

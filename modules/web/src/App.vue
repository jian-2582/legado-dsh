<template>
  <div class="web-main" :style="{ '--dsh-sidebar-width': dshDocked ? 'var(--dsh-panel-width)' : '0px' }">
    <router-view v-slot="{ Component }">
      <keep-alive include="BookExplore,SourceSearch" :max="2">
        <component :is="Component" />
      </keep-alive>
    </router-view>
  </div>
  <DshAssistant @docked-change="dshDocked = $event" />
</template>

<script setup lang="ts">
import { ref } from 'vue'
import DshAssistant from '@/components/DshAssistant.vue'

const dshDocked = ref(false)
</script>

<style>
:root { --dsh-panel-width: clamp(360px, 34vw, 520px); }
.dsh-overlay-open { overflow: hidden; }
.web-main { min-height: 100%; margin-right: var(--dsh-sidebar-width, 0px); }
</style>

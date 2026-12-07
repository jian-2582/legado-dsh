<template>
  <el-checkbox
    size="large"
    border
    :value="sourceUrl"
    :class="{
      error: isSaveError,
      edit: sourceUrl == currentSourceUrl,
    }"
  >
    <span class="source-name" :title="getSourceName(source)">
      {{ getSourceName(source) }}
    </span>
    <span v-if="'bookSourceUrl' in source" class="check-status" :title="checkDetail">{{ checkLabel }}</span>
    <router-link
      v-if="'bookSourceUrl' in source"
      class="search-source"
      :to="sourceSearchPath(source.bookSourceUrl, source.bookSourceName)"
      :title="`在 ${source.bookSourceName} 中搜索`"
      :aria-label="`在 ${source.bookSourceName} 中搜索`"
      @click.stop
    ><el-icon><Search /></el-icon></router-link>
    <el-button
      class="edit-source"
      text
      :icon="Edit"
      title="编辑源"
      aria-label="编辑源"
      @click="handleSourceClick(source)"
    />
  </el-checkbox>
</template>

<script setup lang="ts">
import { Edit, Search } from '@element-plus/icons-vue'
import { sourceSearchPath } from '@/utils/sourceSearch'
import { getSourceUniqueKey, getSourceName } from '@/utils/souce'
import type { Source } from '@/source'
import { sourceCheckOptions } from '@/utils/sourceCheckState'

const props = defineProps<{
  source: Source
}>()

const store = useSourceStore()
const checkLabel = computed(() => sourceCheckOptions.find(option => option.value === store.checkStatus(props.source))?.label)

const currentSourceUrl = computed(() => store.currentSourceUrl)
const sourceUrl = computed(() => getSourceUniqueKey(props.source))
const checkDetail = computed(() => store.checkStatus(props.source) === 'NEEDS_CHECK' ? '' : store.checkStates[sourceUrl.value]?.detail ?? '')

const handleSourceClick = (source: Source) => {
  store.changeCurrentSource(source)
}
const isSaveError = computed(() => {
  const map = store.savedSourcesMap
  if (map.size == 0) return false
  return !map.has(sourceUrl.value)
})
</script>
<style lang="scss" scoped>
:deep(.el-checkbox__label) {
  flex: 1;
  min-width: 0;
  display: flex;
  justify-content: space-between;
  align-items: center;
}
.source-name {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.search-source {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 32px;
  height: 32px;
  flex: none;
  color: var(--el-color-primary);
  border-radius: 4px;
}
.search-source:hover { background: var(--el-fill-color-light); }
.edit-source {
  flex: none;
}
.check-status { flex: none; font-size: 12px; margin-left: 6px; }
.error {
  border-color: var(--el-color-error) !important;
  color: var(--el-color-error) !important;
  --el-checkbox-checked-text-color: var(--el-color-error);
  --el-checkbox-checked-bg-color: var(--el-color-error);
  --el-checkbox-checked-input-border-color: var(--el-color-error);
}
.edit {
  border-color: var(--el-color-dark) !important;
}
</style>

<template>
  <section class="video-reader" data-video-player aria-label="视频播放">
    <header><span class="media-label">正在观看</span><h1>{{ title }}</h1></header>
    <div class="video-frame" ref="frame">
      <video ref="video" controls playsinline preload="metadata" :aria-label="title"
        @timeupdate="saveProgress()" @pause="flushProgress" @loadedmetadata="restorePosition" @ended="onEnded" />
      <div v-if="loading" class="video-status" role="status">正在加载视频…</div>
    </div>
    <div v-if="errorMessage" class="video-error" role="alert">
      <span>{{ errorMessage }}</span><button type="button" @click="$emit('retry')">重新加载本集</button>
    </div>
    <div class="video-toolbar">
      <label>倍速 <select v-model.number="speed" aria-label="播放倍速" @change="setSpeed">
        <option v-for="rate in [0.5, 0.75, 1, 1.25, 1.5, 1.75, 2]" :key="rate" :value="rate">{{ rate }}×</option>
      </select></label>
      <button type="button" @click="fullscreen">全屏播放</button>
      <button type="button" @click="$emit('catalog')">选集目录</button>
      <button type="button" @click="$emit('next')">下一集</button>
    </div>
  </section>
</template>

<script setup lang="ts">
import API from '@api'
import type { ReaderVideo } from '@/utils/readerMedia'
import { videoMilliseconds, videoStartSeconds, sniffMediaMime } from '@/utils/mediaProgress'
import type shakaType from 'shaka-player'
const props = defineProps<{ title: string; media: ReaderVideo; startPosition: number }>()
const emit = defineEmits<{
  progress: [position: number, immediate: boolean]
  retry: []
  next: []
  catalog: []
}>()
const video = ref<HTMLVideoElement>()
const frame = ref<HTMLElement>()
const speed = ref(1)
const loading = ref(true)
const errorMessage = ref('')
let player: shakaType.Player | undefined
const probe = new AbortController()
let disposed = false
let restored = false
const start = videoStartSeconds(props.startPosition)
const restorePosition = () => {
  const element = video.value
  if (!element || restored) return
  // Live streams have no durable seek position.
  if (start > 0 && Number.isFinite(element.duration)) element.currentTime = Math.min(start, Math.max(0, element.duration - 1))
  restored = true
  loading.value = false
}
const saveProgress = (immediate = false) => {
  if (restored && video.value && !disposed) emit('progress', videoMilliseconds(video.value.currentTime), immediate === true)
}
const flushProgress = () => saveProgress(true)
const onEnded = () => { flushProgress() }
const setSpeed = () => { if (video.value) video.value.playbackRate = speed.value }
const fullscreen = async () => {
  try {
    if (frame.value?.requestFullscreen) await frame.value.requestFullscreen()
    else (video.value as HTMLVideoElement & { webkitEnterFullscreen?: () => void })?.webkitEnterFullscreen?.()
  } catch { errorMessage.value = '浏览器未允许全屏，请使用播放器自带的全屏按钮' }
}
const onHidden = () => {
  if (document.visibilityState === 'hidden') { video.value?.pause(); flushProgress() }
}
const onError = () => { loading.value = false; errorMessage.value = '视频播放失败，可能是书源失效或浏览器不支持此编码，请重新加载本集' }
onMounted(async () => {
  const element = video.value!
  element.addEventListener('error', onError)
  document.addEventListener('visibilitychange', onHidden)
  window.addEventListener('pagehide', flushProgress)
  try {
    const url = API.getReaderMediaUrl(props.media.token, props.media.url)
    let mime = props.media.mime
    if (!mime) {
      const timer = window.setTimeout(() => probe.abort(), 15000)
      try {
        const response = await fetch(url, { headers: { Range: 'bytes=0-1023' }, signal: probe.signal })
        if (!response.ok) throw new Error('媒体探测失败')
        const reader = response.body?.getReader()
        try {
          const part = await reader?.read()
          mime = sniffMediaMime(part?.value || new Uint8Array(), response.headers.get('content-type') || '')
        } finally { await reader?.cancel().catch(() => {}) }
      } finally { window.clearTimeout(timer) }
      if (disposed) return
    }
    const native = ['video/mp4', 'video/webm'].includes(mime) ||
      (mime.includes('mpegurl') && !!element.canPlayType('application/vnd.apple.mpegurl'))
    if (native) { element.src = url; return }
    // Lazy loaded: novels and comics never download the streaming engine.
    const { default: shaka } = await import('shaka-player')
    if (disposed) return
    shaka.polyfill.installAll()
    if (!shaka.Player.isBrowserSupported()) {
      element.src = url
      return
    }
    const instance = new shaka.Player()
    player = instance
    await instance.attach(element)
    if (disposed) { await instance.destroy(); return }
    instance.configure({
      streaming: { bufferingGoal: 20, rebufferingGoal: 2, bufferBehind: 15 },
      manifest: { retryParameters: { maxAttempts: 2, timeout: 30000 } },
    })
    const network = instance.getNetworkingEngine()!
    network.registerRequestFilter((_type, request) => {
      request.uris = request.uris.map(uri => API.getReaderMediaUrl(props.media.token, uri))
      request.allowCrossSiteCredentials = false
    })
    network.registerResponseFilter((_type, response) => {
      // DASH resolves relative BaseURL/SegmentTemplate against the final upstream URI.
      // HLS paths are rewritten by the phone so Safari's native HLS works as well.
      const mime = response.headers['content-type'] || ''
      const original = response.headers['x-legado-media-url']
      if (original && !mime.toLowerCase().includes('mpegurl')) response.uri = original
    })
    instance.addEventListener('error', onError)
    await instance.load(props.media.url, start || undefined, mime || undefined)
    if (!disposed) { loading.value = false; restorePosition() }
  } catch { if (!disposed) onError() }
})
onBeforeUnmount(() => {
  flushProgress()
  disposed = true
  probe.abort()
  document.removeEventListener('visibilitychange', onHidden)
  window.removeEventListener('pagehide', flushProgress)
  if (video.value) {
    video.value.removeEventListener('error', onError)
    video.value.pause()
    video.value.removeAttribute('src')
    video.value.load()
  }
  if (player) void player.destroy().catch(() => {})
  API.closeReaderMedia(props.media.token)
})
defineExpose({ saveProgress: flushProgress, scrollToReadedLength: () => {} })
</script>

<style scoped>
.video-reader { padding: 16px 0 28px; }
header { margin-bottom: 18px; }
.media-label { opacity: .6; font-size: 13px; letter-spacing: .12em; }
h1 { font-size: clamp(19px, 3vw, 28px); line-height: 1.5; margin: 7px 0 0; }
.video-frame { background: #080b10; border-radius: 14px; overflow: hidden; aspect-ratio: 16 / 9; position: relative; box-shadow: 0 12px 35px #0002; }
.video-frame video { display: block; width: 100%; height: 100%; }
.video-frame:fullscreen { border-radius: 0; width: 100%; height: 100%; aspect-ratio: auto; }
.video-status { position: absolute; top: 16px; left: 16px; color: white; padding: 7px 12px; background: #0008; border-radius: 8px; font-size: 14px; pointer-events: none; }
.video-toolbar { display: flex; gap: 10px; align-items: center; flex-wrap: wrap; margin-top: 18px; font-size: 14px; }
button, select { border: 1px solid #8885; border-radius: 8px; padding: 7px 11px; background: #8881; color: inherit; font: inherit; cursor: pointer; }
button:hover { background: #8883; }
.video-error { display: flex; flex-wrap: wrap; align-items: center; gap: 12px; background: #c4424215; padding: 16px; border-radius: 10px; margin-top: 14px; font-size: 14px; }
@media(max-width: 600px) { .video-frame { border-radius: 8px; } .video-toolbar { gap: 8px; } }
</style>

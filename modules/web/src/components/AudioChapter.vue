<template>
  <section class="audio-reader" data-audio-player aria-label="音频播放" @click.stop>
    <header><span class="media-label">正在收听</span><h1>{{ title }}</h1></header>
    <div class="audio-card">
      <div class="audio-symbol" aria-hidden="true">♫</div>
      <audio ref="audio" controls preload="metadata" :aria-label="title"
        @timeupdate="saveProgress()" @pause="flushProgress" @seeked="flushProgress"
        @loadedmetadata="restorePosition" @durationchange="restorePosition"
        @canplay="onReady" @playing="loading = false; playNotice = ''" @waiting="loading = true"
        @error="onError" @ended="onEnded" />
      <p v-if="loading && !errorMessage" class="audio-status" role="status">正在加载音频…</p>
      <p v-if="playNotice" class="audio-status" role="status">{{ playNotice }}</p>
      <div class="audio-toolbar">
        <button type="button" @click="seek(-15)">后退 15 秒</button>
        <button type="button" @click="seek(30)">前进 30 秒</button>
        <label>倍速 <select v-model.number="speed" aria-label="音频播放倍速" @change="setSpeed">
          <option v-for="rate in [0.5, 0.75, 1, 1.25, 1.5, 1.75, 2, 2.5, 3]" :key="rate" :value="rate">{{ rate }}×</option>
        </select></label>
      </div>
    </div>
    <div v-if="errorMessage" class="audio-error" role="alert">
      <span>{{ errorMessage }}</span><button type="button" @click="$emit('retry')">重新加载本集</button>
    </div>
    <nav class="audio-toolbar" aria-label="音频选集">
      <button type="button" @click="$emit('previous')">上一集</button>
      <button type="button" @click="$emit('catalog')">选集目录</button>
      <button type="button" @click="$emit('next')">下一集</button>
      <label class="audio-continuous"><input v-model="continuous" type="checkbox" @change="saveContinuous" />连续播放</label>
    </nav>
  </section>
</template>

<script setup lang="ts">
import API from '@api'
import type { ReaderMedia } from '@/utils/readerMedia'
import { videoMilliseconds as playbackMilliseconds, videoStartSeconds as playbackSeconds, sniffMediaMime } from '@/utils/mediaProgress'
import { audioRate, audioSeekSeconds } from '@/utils/audioPlayback'
import type shakaType from 'shaka-player'
const props = defineProps<{ title: string; media: ReaderMedia; startPosition: number; autoplay: boolean }>()
const emit = defineEmits<{
  progress: [position: number, immediate: boolean]
  retry: []
  next: []
  previous: []
  catalog: []
}>()
const audio = ref<HTMLAudioElement>()
const speed = ref(1)
const continuous = ref(true)
const loading = ref(true)
const errorMessage = ref('')
const playNotice = ref('')
let player: shakaType.Player | undefined
let disposed = false
let restored = false
let autoplayAttempted = false
const probe = new AbortController()
const start = playbackSeconds(props.startPosition)
const saveProgress = (immediate = false) => {
  if (restored && audio.value && !disposed) emit('progress', playbackMilliseconds(audio.value.currentTime), immediate === true)
}
const flushProgress = () => saveProgress(true)
const restorePosition = () => {
  const element = audio.value
  if (!element || restored || element.readyState < 1) return
  if (start > 0 && element.duration === 0) return
  if (start > 0 && Number.isFinite(element.duration)) element.currentTime = Math.min(start, Math.max(0, element.duration - 1))
  element.playbackRate = speed.value
  restored = true
}
const onReady = () => {
  if (disposed) return
  loading.value = false
  restorePosition()
  void attemptAutoplay()
}
const attemptAutoplay = async () => {
  if (!props.autoplay || autoplayAttempted || !audio.value || disposed) return
  autoplayAttempted = true
  try { await audio.value.play() }
  catch (error) {
    if (disposed) return
    if (error instanceof DOMException && error.name === 'NotAllowedError') playNotice.value = '点击播放按钮，继续收听'
    else onError()
  }
}
const onEnded = () => { flushProgress(); if (continuous.value) emit('next') }
const seek = (delta: number) => {
  const element = audio.value
  if (element && restored) element.currentTime = audioSeekSeconds(element.currentTime, delta, element.duration)
}
const setSpeed = () => {
  speed.value = audioRate(speed.value)
  if (audio.value) audio.value.playbackRate = speed.value
  try { localStorage.setItem('readerAudioRate', String(speed.value)) } catch {}
}
const saveContinuous = () => { try { localStorage.setItem('readerAudioContinuous', String(continuous.value)) } catch {} }
const onError = () => {
  if (disposed) return
  loading.value = false
  errorMessage.value = '音频播放失败，可能是书源失效或浏览器不支持此编码，请重新加载本集'
}
const onHidden = () => { if (document.visibilityState === 'hidden') flushProgress() }
onMounted(async () => {
  const element = audio.value!
  try {
    speed.value = audioRate(localStorage.getItem('readerAudioRate'))
    continuous.value = localStorage.getItem('readerAudioContinuous') !== 'false'
  } catch {}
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
    if (!mime.includes('mpegurl') && mime !== 'application/dash+xml' ||
        mime.includes('mpegurl') && !!element.canPlayType('application/vnd.apple.mpegurl')) {
      element.src = url
      void attemptAutoplay()
      return
    }
    // Only adaptive streams need the bundled streaming engine.
    const { default: shaka } = await import('shaka-player')
    if (disposed) return
    shaka.polyfill.installAll()
    if (!shaka.Player.isBrowserSupported()) { element.src = url; void attemptAutoplay(); return }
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
      const original = response.headers['x-legado-media-url']
      if (original && !(response.headers['content-type'] || '').toLowerCase().includes('mpegurl')) response.uri = original
    })
    instance.addEventListener('error', onError)
    await instance.load(props.media.url, start || undefined, mime || undefined)
    if (!disposed) onReady()
  } catch { if (!disposed) onError() }
})
onBeforeUnmount(() => {
  flushProgress()
  disposed = true
  probe.abort()
  document.removeEventListener('visibilitychange', onHidden)
  window.removeEventListener('pagehide', flushProgress)
  if (audio.value) {
    audio.value.pause()
    audio.value.removeAttribute('src')
    audio.value.load()
  }
  if (player) void player.destroy().catch(() => {})
  API.closeReaderMedia(props.media.token)
})
defineExpose({ saveProgress: flushProgress, scrollToReadedLength: () => {} })
</script>

<style scoped>
.audio-reader { padding: 20px 0 32px; }
header { margin-bottom: 24px; }
.media-label { opacity: .6; font-size: 13px; letter-spacing: .12em; }
h1 { font-size: clamp(20px, 3vw, 28px); line-height: 1.5; margin: 7px 0 0; overflow-wrap: anywhere; }
.audio-card { padding: 28px 24px 24px; background: #8881; border: 1px solid #8883; border-radius: 18px; }
.audio-symbol { display: grid; place-items: center; width: 88px; height: 88px; margin: 0 auto 24px; border-radius: 50%; background: #8882; font-size: 42px; }
audio { display: block; width: 100%; min-width: 0; }
.audio-status { margin: 14px 0 0; font-size: 14px; opacity: .7; text-align: center; }
.audio-toolbar { display: flex; gap: 10px; align-items: center; flex-wrap: wrap; margin-top: 20px; font-size: 14px; }
.audio-card .audio-toolbar { justify-content: center; }
button, select { border: 1px solid #8885; border-radius: 8px; padding: 8px 11px; background: #8881; color: inherit; font: inherit; cursor: pointer; }
button:hover { background: #8883; }
button:focus-visible, select:focus-visible, input:focus-visible { outline: 2px solid currentColor; outline-offset: 3px; }
label { display: inline-flex; align-items: center; gap: 6px; }
.audio-continuous { margin-left: auto; cursor: pointer; }
.audio-error { display: flex; flex-wrap: wrap; align-items: center; gap: 12px; background: #c4424215; padding: 16px; border-radius: 10px; margin-top: 16px; font-size: 14px; }
:global(.night) audio { color-scheme: dark; }
@media(max-width: 600px) { .audio-card { padding: 24px 14px 20px; } .audio-toolbar { gap: 8px; } .audio-continuous { margin-left: 0; } }
</style>

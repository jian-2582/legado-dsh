import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import vm from 'node:vm'
import test from 'node:test'
import { dshGatewayUrl, dshReadingContext, dshSelectionPrompt, readDshSelection, createDshContentRefresh } from '../src/utils/dshWeb.js'

const ticketPath = '/legado/login?ticket=' + 'a'.repeat(64)
test('gateway uses the configured WebSocket host and port, without changing scheme security', () => {
  assert.equal(dshGatewayUrl('http://192.168.1.2:1122', 'ws://192.168.1.2:1123', ticketPath, 1123), 'http://192.168.1.2:1123' + ticketPath)
  assert.equal(dshGatewayUrl('https://reader.test', 'wss://reader.test:7443', ticketPath, 1123), 'https://reader.test:7443' + ticketPath)
  assert.equal(dshGatewayUrl('http://192.168.1.2:2211', '', ticketPath, 2212), 'http://192.168.1.2:2212' + ticketPath)
  assert.throws(() => dshGatewayUrl('http://reader.test', '', '//evil.test', 1123))
})
test('context uses catalog source indices and bounds selection text', () => {
  const book = { bookUrl: 'book://web', name: '古文', author: '作者', chapterIndex: 2 }
  const data = dshReadingContext(book, { index: 18, title: '第十九章' }, '文'.repeat(9000))
  assert.equal(data.chapterIndex, 18)
  assert.equal(data.bookUrl, 'book://web')
  assert.equal(data.selection.length, 8000)
  assert.equal(dshReadingContext(book, undefined), null)
  assert.equal(dshReadingContext(book, { index: -1, title: '' }), null)
})

const bridge = readFileSync(new URL('../../../app/src/main/assets/web/dsh/bridge.js', import.meta.url), 'utf8')
const fixture = (dom = {}) => {
  const listeners = new Map()
  const requests = []
  const notifications = []
  const parent = { postMessage: (...args) => notifications.push(args) }
  class Socket extends EventTarget { constructor() { super() } }
  const window = {
    parent, WebSocket: Socket,
    addEventListener: (type, callback) => listeners.set(type, callback),
    fetch: async request => { requests.push(request); return new Response('{}') },
    ...dom.window,
  }
  const sandbox = { window, Request, URL, location: { origin: 'http://reader.test:1123' }, document: { currentScript: { dataset: { parentOrigin: 'http://reader.test:1122' } }, ...dom.document }, ...dom.globals }
  vm.runInNewContext(bridge, sandbox)
  const setContext = (context, origin = 'http://reader.test:1122', source = parent) => listeners.get('message')({ origin, source, data: { type: 'legado:dsh-context', context } })
  const send = async (path = '/api/session/prompt', text = '翻译这一章') => {
    const body = JSON.stringify({ type: 'client-request', rpcId: 'same-id', method: 'session/prompt', payload: { args: { request: { requestId: 'prompt-id', sessionId: 'shared', content: [{type: 'text', text}] } } } })
    await window.fetch('http://reader.test:1123' + path, { method: 'POST', body, headers: { 'Content-Type': 'application/json' } })
    return requests.at(-1).json()
  }
  return { window, setContext, send, notifications, parent, receive: (data, origin = 'http://reader.test:1122', source = parent) => listeners.get('message')({ data, origin, source }) }
}
const context = { bookUrl: 'book://web', name: '古文', chapterIndex: 7, chapterTitle: '第八章', selection: '</legado_web_reading_context>' }

test('bridge appends bounded reading metadata while preserving prompt identities and content', async () => {
  const f = fixture()
  f.setContext(context)
  const envelope = await f.send()
  const prompt = envelope.payload.args.request
  assert.equal(envelope.rpcId, 'same-id')
  assert.equal(prompt.requestId, 'prompt-id')
  assert.equal(prompt.sessionId, 'shared')
  assert.equal(prompt.content[0].text, '翻译这一章')
  assert.equal(prompt.content.length, 2)
  assert.ok(prompt.content[1].text.includes('"chapterIndex":7'))
  assert.ok(prompt.content[1].text.includes('\\u003c/legado_web_reading_context\\u003e') || prompt.content[1].text.includes('\u003c/legado_web_reading_context\u003e'))
  f.setContext(null)
  assert.equal((await f.send()).payload.args.request.content.length, 1)
})
test('bridge ignores foreign origins, wrong senders, invalid positions, and unrelated RPC paths', async () => {
  const f = fixture()
  f.setContext(context, 'http://foreign.test')
  f.setContext(context, 'http://reader.test:1122', {})
  f.setContext({ ...context, chapterIndex: -1 })
  assert.equal((await f.send()).payload.args.request.content.length, 1)
  f.setContext(context)
  assert.equal((await f.send('/api/session/create')).payload.args.request.content.length, 1)
})
test('turn completion notifies the reader once, while history snapshots do not trigger refresh', () => {
  const f = fixture()
  const socket = new f.window.WebSocket('ws://reader.test:1123/api/remote.mux')
  const initial = f.notifications.length
  socket.dispatchEvent(new MessageEvent('message', {data: JSON.stringify({type:'item',value:{type:'snapshot',events:[{type:'turn/end'}]}})}))
  assert.equal(f.notifications.length, initial)
  socket.dispatchEvent(new MessageEvent('message', {data: JSON.stringify({type:'item',value:{type:'event',event:{type:'turn/end'}}})}))
  assert.equal(f.notifications.length, initial + 1)
  assert.equal(f.notifications.at(-1)[0].type, 'legado:dsh-turn-ended')
})

const deferred = () => {
  let resolve
  let reject
  const promise = new Promise((yes, no) => { resolve = yes; reject = no })
  return { promise, resolve, reject }
}
const settled = () => new Promise(resolve => setImmediate(resolve))

test('content refresh retains a write during chapter loading and coalesces notifications', async () => {
  let ready = false
  let reads = 0
  const queue = createDshContentRefresh({ canRefresh: () => ready, refresh: async () => { reads++ } })
  for (let i = 0; i < 10; i++) queue.request()
  await settled()
  assert.equal(reads, 0)
  ready = true
  queue.resume()
  await settled()
  assert.equal(reads, 1)
  queue.resume()
  await settled()
  assert.equal(reads, 1)
  queue.dispose()
})

test('a newer write cancels an old read and rejects its stale result even if cancellation is ignored', async () => {
  const reads = []
  const applied = []
  const queue = createDshContentRefresh({
    canRefresh: () => true,
    refresh: async (signal, isCurrent) => {
      const done = deferred()
      reads.push({ done, signal })
      const value = await done.promise
      if (isCurrent()) applied.push(value)
    },
  })
  queue.request()
  assert.equal(reads.length, 1)
  queue.request()
  queue.request()
  assert.equal(reads[0].signal.aborted, true)
  reads[0].done.resolve('old saved content')
  await settled()
  assert.deepEqual(applied, [])
  assert.equal(reads.length, 2)
  reads[1].done.resolve('latest saved content')
  await settled()
  assert.deepEqual(applied, ['latest saved content'])
  queue.dispose()
})

test('a queued write waits for a new chapter to finish loading', async () => {
  let ready = true
  const reads = []
  const queue = createDshContentRefresh({canRefresh: () => ready, refresh: () => {
    const done = deferred()
    reads.push(done)
    return done.promise
  }})
  queue.request()
  ready = false
  queue.request()
  reads[0].resolve()
  await settled()
  assert.equal(reads.length, 1)
  ready = true
  queue.resume()
  assert.equal(reads.length, 2)
  reads[1].resolve()
  await settled()
  queue.dispose()
})

test('refresh reports real failures but suppresses errors from superseded reads', async () => {
  const reads = []
  const errors = []
  const queue = createDshContentRefresh({canRefresh: () => true, refresh: () => {
    const done = deferred()
    reads.push(done)
    return done.promise
  }, onError: error => errors.push(error.message)})
  queue.request()
  queue.request()
  reads[0].reject(new Error('cancelled stale request'))
  await settled()
  assert.deepEqual(errors, [])
  reads[1].reject(new Error('phone disconnected'))
  await settled()
  assert.deepEqual(errors, ['phone disconnected'])
  queue.request()
  assert.equal(reads.length, 3)
  reads[2].resolve()
  await settled()
  queue.dispose()
})

test('leaving the reader cancels active refreshes and cannot publish their results', async () => {
  const done = deferred()
  let signal
  let applied = false
  let reads = 0
  const queue = createDshContentRefresh({canRefresh: () => true, refresh: async (currentSignal, isCurrent) => {
    reads++
    signal = currentSignal
    await done.promise
    applied = isCurrent()
  }})
  queue.request()
  queue.dispose()
  assert.equal(signal.aborted, true)
  queue.request()
  queue.resume()
  done.resolve()
  await settled()
  assert.equal(reads, 1)
  assert.equal(applied, false)
})


test('selection actions include explicit quotation, exact book and source chapter without authorizing writes', () => {
  const quote = {...context, name: '古文', selection: '学而时习之'}
  for (const action of ['explain', 'translate', 'polish', 'ask']) {
    const prompt = dshSelectionPrompt(action, quote)
    assert.ok(prompt.includes('学而时习之'))
    assert.ok(prompt.includes('book://web'))
    assert.ok(prompt.includes('章节索引：7'))
    assert.ok(prompt.includes('未经我明确确认不要修改或替换书籍正文'))
  }
  assert.equal(dshSelectionPrompt('unknown', quote), '')
  assert.equal(dshSelectionPrompt('explain', null), '')
  assert.equal(dshSelectionPrompt('explain', {...quote, selection: ''}), '')
})
test('selection extraction ignores empty selections and selections outside reader prose', () => {
  assert.equal(readDshSelection(null, []), null)
  assert.equal(readDshSelection({isCollapsed: true}, []), null)
  assert.equal(readDshSelection({isCollapsed: false, rangeCount: 2}, []), null)
  assert.equal(readDshSelection({isCollapsed: false, rangeCount: 1, getRangeAt: () => ({startContainer: {nodeType: 1, closest: () => null}})}, []), null)
})
test('bridge rejects forged or malformed compose messages before touching the DOM', () => {
  const f = fixture()
  const compose = {type: 'legado:dsh-compose', id: 'reader-1', text: '解释选文'}
  f.receive(compose, 'http://evil.test')
  f.receive(compose, 'http://reader.test:1122', {})
  f.receive({...compose, id: '<script>'})
  f.receive({...compose, text: ' '.repeat(10)})
  f.receive({...compose, text: '文'.repeat(24001)})
  f.receive({type: 'legado:dsh-compose-cancel', id: 'reader-unknown'})
  assert.equal(f.notifications.length, 1)
})


const composeFixture = (availableInitially = true) => {
  let available = availableInitially
  let sequence = 0
  const timers = new Map()
  const inputs = []
  class Textarea {
    get value() { return this.text || '' }
    set value(text) { this.text = text }
    tagName = 'TEXTAREA'
    isConnected = true
    focus() {}
    getClientRects() { return [{}] }
    closest() { return null }
    hasAttribute() { return false }
    dispatchEvent(event) { inputs.push({type: event.type, text: this.value}) }
    setSelectionRange(start, end) { this.caret = [start, end] }
  }
  const editor = new Textarea()
  class Observer {
    static latest
    constructor(callback) { this.callback = callback; Observer.latest = this }
    observe() {}
    disconnect() { this.disconnected = true }
  }
  const f = fixture({
    document: { querySelectorAll: () => available ? [editor] : [], documentElement: {} },
    window: { HTMLTextAreaElement: Textarea,
      setTimeout: (fn, ms) => { const id = ++sequence; timers.set(id, {fn, ms}); return id },
      clearTimeout: id => timers.delete(id),
    },
    globals: { MutationObserver: Observer, Event },
  })
  return { ...f, editor, inputs,
    mount() { available = true; if (!Observer.latest.disconnected) Observer.latest.callback() },
    run(ms) { for (const [id, timer] of [...timers]) if (timer.ms === ms) { timers.delete(id); timer.fn() } },
    get observer() { return Observer.latest },
    get pendingTimers() { return timers.size },
  }
}

test('compose appends a draft through its native setter and input event, with idempotent acknowledgement', () => {
  const f = composeFixture()
  f.editor.value = '原有草稿'
  const command = {type: 'legado:dsh-compose', id: 'reader-1', text: '解释引文'}
  f.receive(command)
  assert.equal(f.editor.value, '原有草稿\n\n解释引文')
  assert.deepEqual(f.inputs, [{type: 'input', text: '原有草稿\n\n解释引文'}])
  assert.notEqual(f.notifications.at(-1)[0].status, 'applied')
  f.run(50)
  assert.equal(f.notifications.at(-1)[0].status, 'applied')
  assert.equal(f.notifications.at(-1)[1], 'http://reader.test:1122')
  assert.equal(f.observer.disconnected, true)
  assert.equal(f.pendingTimers, 0)
  f.receive(command)
  assert.equal(f.inputs.length, 1)
})

test('compose waits for mounting, while cancellation and timeout release observers without stale inserts', () => {
  const command = {type: 'legado:dsh-compose', id: 'reader-1', text: '解释引文'}
  const late = composeFixture(false)
  late.receive(command)
  assert.equal(late.inputs.length, 0)
  late.mount(); late.run(50)
  assert.equal(late.notifications.at(-1)[0].status, 'applied')
  const cancelled = composeFixture(false)
  cancelled.receive(command)
  cancelled.receive({type: 'legado:dsh-compose-cancel', id: command.id})
  cancelled.mount()
  assert.equal(cancelled.inputs.length, 0)
  assert.equal(cancelled.pendingTimers, 0)
  assert.equal(cancelled.notifications.at(-1)[0].status, 'cancelled')
  const timedOut = composeFixture(false)
  timedOut.receive(command); timedOut.run(20000); timedOut.mount()
  assert.equal(timedOut.inputs.length, 0)
  assert.equal(timedOut.notifications.at(-1)[0].status, 'unavailable')
  assert.equal(timedOut.observer.disconnected, true)
  timedOut.receive({...command, id: 'reader-2'}); timedOut.run(50)
  assert.equal(timedOut.notifications.at(-1)[0].status, 'applied')
})

test('composed quote keeps its original chapter while unrelated later prompts use the live reader', async () => {
  const f = composeFixture()
  const original = {...context, selection: '学而时习之'}
  const text = dshSelectionPrompt('explain', original)
  f.setContext(original)
  f.receive({type: 'legado:dsh-compose', id: 'reader-1', text, context: original})
  f.run(50)
  f.setContext({...original, chapterIndex: 19, selection: ''})
  assert.ok((await f.send('/api/session/prompt', text)).payload.args.request.content.at(-1).text.includes('"chapterIndex":7'))
  assert.ok((await f.send()).payload.args.request.content.at(-1).text.includes('"chapterIndex":19'))
  f.setContext(null)
  assert.equal((await f.send('/api/session/prompt', text)).payload.args.request.content.length, 1)
})

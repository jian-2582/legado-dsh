import assert from 'node:assert/strict'
import fs from 'node:fs'
import vm from 'node:vm'
import { test } from 'node:test'
import ts from 'typescript'

// Exercise the component's real heartbeat with a controlled transport and DOM.
const component = fs.readFileSync(
  new URL('../src/components/DshAssistant.vue', import.meta.url),
  'utf8',
)
const start = component.indexOf('const readerSessionId =')
const end = component.indexOf('const postToDsh =', start)
assert.ok(start >= 0 && end > start)
const { outputText } = ts.transpileModule(component.slice(start, end), {
  compilerOptions: { target: ts.ScriptTarget.ES2022 },
})

function fixture(send = async () => ({ commands: [], needsContent: false })) {
  const requests = []
  const timers = []
  const dispatched = []
  let dispose
  const readingContext = {
    value: {
      bookUrl: 'book://reader',
      name: 'Book',
      chapterIndex: 0,
      chapterTitle: 'Chapter',
    },
  }
  let body = 'chapter body'
  const sandbox = {
    ready: { value: true },
    frameUrl: { value: 'http://reader.test/dsh/' },
    readingContext,
    store: { catalog: [{}], readingBook: { chapterPos: 12 } },
    document: {
      querySelector: () => ({ innerText: body, querySelector: () => null }),
    },
    window: {
      clearTimeout() {},
      setTimeout(callback) {
        timers.push(callback)
        return timers.length
      },
      addEventListener() {},
      removeEventListener() {},
      dispatchEvent(event) {
        dispatched.push(event)
      },
    },
    watch() {},
    onUnmounted(callback) {
      dispose = callback
    },
    CustomEvent: class {
      constructor(type, options) {
        this.type = type
        this.detail = options.detail
      }
    },
    syncDshReadingContext: async (session, context, results) => {
      requests.push(structuredClone({ session, context, results }))
      return send(session, context, results)
    },
  }
  vm.runInNewContext(
    outputText +
      ';globalThis.run = syncReaderContext; globalThis.onResult = onDshCommandResult;',
    sandbox,
  )
  return {
    requests,
    timers,
    dispatched,
    dispose: () => dispose(),
    run: sandbox.run,
    onResult: sandbox.onResult,
    readingContext,
    setBody(value) {
      body = value
    },
  }
}

test('reader heartbeat retries chapter content and command receipts after a failed sync', async () => {
  let attempt = 0
  const f = fixture(async () => {
    if (attempt++ === 0) throw new Error('connection lost')
    return { commands: [], needsContent: false }
  })
  f.onResult({ detail: { id: 'command', success: true, message: 'done' } })
  await f.run()
  await f.run()
  assert.equal(f.requests[0].context.content, 'chapter body')
  assert.equal(f.requests[1].context.content, 'chapter body')
  assert.deepEqual(f.requests[1].results, f.requests[0].results)
  await f.run()
  assert.equal(f.requests[2].context.content, undefined)
  assert.deepEqual(f.requests[2].results, [])
})

test('reader heartbeat sends changed chapters and restores content after leaving the reader', async () => {
  const f = fixture()
  await f.run()
  await f.run()
  assert.equal(f.requests[1].context.content, undefined)
  f.setBody('edited chapter')
  await f.run()
  assert.equal(f.requests[2].context.content, 'edited chapter')
  const context = f.readingContext.value
  f.readingContext.value = null
  await f.run()
  assert.equal(f.requests[3].context, null)
  f.readingContext.value = context
  await f.run()
  assert.equal(f.requests[4].context.content, 'edited chapter')
})

test('reader heartbeat resends previously confirmed content after an interrupted connection', async () => {
  let attempt = 0
  const f = fixture(async () => {
    if (attempt++ === 1) throw new Error('connection lost')
    return { commands: [], needsContent: false }
  })
  await f.run()
  await f.run()
  await f.run()
  assert.equal(f.requests[0].context.content, 'chapter body')
  assert.equal(f.requests[1].context.content, undefined)
  assert.equal(f.requests[2].context.content, 'chapter body')
})

test('reader heartbeat resends unchanged content when the server has lost its retained body', async () => {
  let retainedBody = null
  const f = fixture(async (_session, context) => {
    retainedBody = context.content ?? retainedBody
    return { commands: [], needsContent: retainedBody === null }
  })
  await f.run()
  await f.run()
  assert.equal(f.requests[1].context.content, undefined)
  // The phone expired the lease or restarted while the browser was asleep.
  retainedBody = null
  await f.run()
  assert.equal(f.requests[2].context.content, undefined)
  assert.equal(retainedBody, null)
  await f.run()
  assert.equal(f.requests[3].context.content, 'chapter body')
  assert.equal(retainedBody, 'chapter body')
  await f.run()
  assert.equal(f.requests[4].context.content, undefined)
})

const apiSource = fs.readFileSync(
  new URL('../src/api/dsh.ts', import.meta.url),
  'utf8',
)
const apiStart = apiSource.indexOf('export type DshWebReaderContext =')
assert.ok(apiStart >= 0)
const apiCode = ts.transpileModule(apiSource.slice(apiStart), {
  compilerOptions: {
    target: ts.ScriptTarget.ES2022,
    module: ts.ModuleKind.CommonJS,
  },
}).outputText

async function syncResponse(data, { ok = true, isSuccess = true } = {}) {
  const requests = []
  const sandbox = {
    exports: {},
    URL,
    requestSourceApiToken: async () => 'reader-token',
    legado_http_entry_point: 'http://reader.test',
    fetch: async (url, options) => {
      requests.push({ url: String(url), ...options })
      return {
        ok,
        json: async () => ({ isSuccess, data, errorMsg: 'sync failed' }),
      }
    },
  }
  vm.runInNewContext(apiCode, sandbox)
  const response = await sandbox.exports.syncDshReadingContext(
    'tab',
    { bookUrl: 'book://reader', chapterIndex: 0 },
    [],
  )
  return { response: structuredClone(response), requests }
}

test('reader sync transport preserves the server body request and command envelope', async () => {
  const commands = [{ id: 'next', type: 'navigate', action: 'next' }]
  const { response, requests } = await syncResponse({
    commands,
    needsContent: true,
  })
  assert.deepEqual(response, { commands, needsContent: true })
  assert.equal(requests[0].headers['X-Legado-Token'], 'reader-token')
  assert.equal(requests[0].cache, 'no-store')
  assert.deepEqual(JSON.parse(requests[0].body), {
    sessionId: 'tab',
    context: { bookUrl: 'book://reader', chapterIndex: 0 },
    results: [],
  })
})

test('reader sync transport supports older servers without a body request', async () => {
  assert.deepEqual((await syncResponse({ commands: [] })).response, {
    commands: [],
    needsContent: false,
  })
  assert.deepEqual((await syncResponse(null)).response, {
    commands: [],
    needsContent: false,
  })
})

test('reader sync transport rejects unsuccessful acknowledgements', async () => {
  await assert.rejects(syncResponse({}, { ok: false }), /sync failed/)
  await assert.rejects(syncResponse({}, { isSuccess: false }), /sync failed/)
})

test('unmounting while a heartbeat is pending prevents late commands and polling resurrection', async () => {
  let finish
  const pending = new Promise(resolve => {
    finish = resolve
  })
  const f = fixture(async (_session, context) =>
    context === null ? { commands: [], needsContent: false } : pending,
  )
  const running = f.run()
  assert.equal(f.requests.length, 1)
  f.dispose()
  assert.equal(f.requests[1].context, null)
  finish({
    commands: [{ id: 'late', type: 'navigate', action: 'next' }],
    needsContent: false,
  })
  await running
  assert.equal(f.timers.length, 0)
  assert.equal(f.dispatched.length, 0)
  await f.run()
  assert.equal(f.requests.length, 2)
})

test('unmounting while a heartbeat fails does not schedule another retry', async () => {
  let fail
  const pending = new Promise((_resolve, reject) => {
    fail = reject
  })
  const f = fixture(async (_session, context) =>
    context === null ? { commands: [], needsContent: false } : pending,
  )
  const running = f.run()
  f.dispose()
  fail(new Error('connection lost'))
  await running
  assert.equal(f.timers.length, 0)
  await f.run()
  assert.equal(f.requests.length, 2)
})

test('reader heartbeat sends different same-length bodies even when their former 32-bit hashes collide', async () => {
  const f = fixture()
  f.setBody('8fcJo5O7Al')
  await f.run()
  f.setBody('edIdEB6t29')
  await f.run()
  assert.equal(f.requests[1].context.content, 'edIdEB6t29')
})

test('reader heartbeat never splits a supplementary character at the body limit', async () => {
  const f = fixture()
  f.setBody('x'.repeat(49_999) + '😀tail')
  await f.run()
  const content = f.requests[0].context.content
  assert.equal(content.length, 49_999)
  assert.equal(content, 'x'.repeat(49_999))
})

test('reader heartbeat keeps a complete supplementary character at the body limit', async () => {
  const f = fixture()
  f.setBody('x'.repeat(49_998) + '😀tail')
  await f.run()
  const content = f.requests[0].context.content
  assert.equal(content.length, 50_000)
  assert.equal(content, 'x'.repeat(49_998) + '😀')
})

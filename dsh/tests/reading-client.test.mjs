import assert from 'node:assert/strict';
import { mkdtemp, writeFile, rename, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { resolve, join } from 'node:path';
import { pathToFileURL } from 'node:url';
import { setTimeout as delay } from 'node:timers/promises';
import test from 'node:test';
import { createServer } from 'node:http';
import { connectReading } from '../src/main/assets/legado/reading-client.mjs';

// Use the pinned runtime's Cordis, including its real async child-plugin disposal.
// DSH_ENGINE_PREFIX is the engine directory prepared for dsh/repack_runtime.py.
assert(process.env.DSH_ENGINE_PREFIX, 'Set DSH_ENGINE_PREFIX to the prepared runtime engine directory');
const { Context } = await import(pathToFileURL(resolve(process.env.DSH_ENGINE_PREFIX,
  'node_modules/@deepseek-ai/cordis/lib/index.js')));

async function eventually(check) {
  const deadline = Date.now() + 10000;
  while (!check()) {
    assert(Date.now() < deadline, 'Reading bridge did not reach the expected state');
    await delay(20);
  }
}

async function fixture(run) {
  const dir = await mkdtemp(join(tmpdir(), 'legado-reading-'));
  const file = join(dir, 'endpoint.json');
  const root = new Context();
  const seen = [];
  let active = 0;
  let disposed = 0;
  const child = {
    name: 'reading-transport-probe',
    async apply(ctx, config) {
      assert.equal(active, 0, 'Two transports reserved the same reading namespace');
      active++;
      seen.push(config);
      ctx.effect(() => async () => {
        await delay(50); // A real client closes its connection asynchronously.
        active--;
        disposed++;
      }, 'transport-probe');
    },
  };
  const wrapper = {
    name: 'reading-bridge-probe',
    async apply(ctx) {
      await connectReading(ctx, child, { toolCallTimeoutMs: 120000 }, file);
    },
  };
  const publish = async value => {
    await writeFile(file + '.tmp', JSON.stringify(value));
    await rename(file + '.tmp', file);
  };
  try {
    await run({ root, wrapper, seen, publish, active: () => active, disposed: () => disposed });
  } finally {
    await root.fiber.dispose();
    assert.equal(active, 0, 'Disposal left a reading transport alive');
    await rm(dir, { recursive: true, force: true });
  }
}

test('atomic endpoint rotations replace one transport and preserve configuration', async () => {
  await fixture(async ({ root, wrapper, seen, publish, active, disposed }) => {
    await publish({ port: 1236, token: 'initial' });
    const bridge = await root.plugin(wrapper);
    assert.equal(seen.length, 1);
    assert.equal(seen[0].url, 'http://127.0.0.1:1236/mcp');
    assert.equal(seen[0].toolCallTimeoutMs, 120000);
    await publish({ port: 1236, token: "rotated'credential" });
    await eventually(() => seen.length === 2);
    assert.deepEqual(seen[1].headers, { 'X-Legado-Token': "rotated'credential" });
    assert.equal(disposed(), 1);
    assert.equal(active(), 1);

    await publish({ port: 4321, token: null });
    await eventually(() => seen.length === 3);
    assert.equal(seen[2].url, 'http://127.0.0.1:4321/mcp');
    assert.deepEqual(seen[2].headers, {});
    for (const token of ['invalid\nheader', '令牌', 'café', 'key🔑']) {
      await publish({ port: 4321, token });
      await delay(1500);
      assert.equal(seen.length, 3, 'Invalid credentials replaced a working transport');
      assert.equal(active(), 1);
    }

    for (let index = 0; index < 10; index++) await publish({ port: 5000 + index, token: null });
    await eventually(() => seen.at(-1).url === 'http://127.0.0.1:5009/mcp');
    await bridge.dispose();
    const count = seen.length;
    await publish({ port: 6000, token: null });
    await delay(1500);
    assert.equal(seen.length, count, 'Disposed bridge kept watching the endpoint');
    assert.equal(active(), 0);
  });
});

test('a missing initial endpoint recovers when the host publishes it', async () => {
  await fixture(async ({ root, wrapper, publish, seen }) => {
    await root.plugin(wrapper);
    assert.equal(seen.length, 0);
    await publish({ port: 1236, token: null });
    await eventually(() => seen.length === 1);
    assert.deepEqual(seen[0].headers, {});
  });
});


test('the packaged MCP client reconnects through Cordis after port and token changes', async () => {
  const load = name => import(pathToFileURL(resolve(process.env.DSH_ENGINE_PREFIX,
    `node_modules/@deepseek-ai/${name}/lib/index.js`)));
  const [{ SystemPrompt }, { ToolRuntime }, mcp] = await Promise.all(
    ['dsh-system-prompt', 'dsh-tools', 'dsh-mcp-client'].map(load));
  const root = new Context();
  const dir = await mkdtemp(join(tmpdir(), 'legado-reading-http-'));
  const file = join(dir, 'endpoint.json');
  const servers = [];
  async function server(text, initialToken) {
    const state = { token: initialToken, lastHeader: null };
    const http = createServer(async (request, response) => {
      const header = request.headers['x-legado-token'];
      if (state.token !== null && header !== state.token) {
        response.writeHead(401).end();
        return;
      }
      if (request.method !== 'POST') {
        response.writeHead(405).end();
        return;
      }
      const chunks = [];
      for await (const chunk of request) chunks.push(chunk);
      const rpc = JSON.parse(Buffer.concat(chunks).toString());
      if (rpc.id === undefined) {
        response.writeHead(202).end();
        return;
      }
      let result;
      switch (rpc.method) {
        case 'initialize':
          result = { protocolVersion: rpc.params.protocolVersion, capabilities: { tools: {} },
            serverInfo: { name: 'reading-fixture', version: '1.0.0' } };
          break;
        case 'tools/list':
          result = { tools: [{ name: 'probe', description: 'Read the endpoint fixture',
            inputSchema: { type: 'object', properties: {} }, annotations: { readOnlyHint: true } }] };
          break;
        case 'tools/call':
          state.lastHeader = header;
          result = { content: [{ type: 'text', text }] };
          break;
        default: result = {};
      }
      response.writeHead(200, { 'Content-Type': 'application/json' });
      response.end(JSON.stringify({ jsonrpc: '2.0', id: rpc.id, result }));
    });
    await new Promise(resolve => http.listen(0, '127.0.0.1', resolve));
    state.port = http.address().port;
    state.close = () => new Promise(resolve => http.close(resolve));
    servers.push(state);
    return state;
  }
  const publish = async endpoint => {
    await writeFile(file + '.tmp', JSON.stringify({ port: endpoint.port, token: endpoint.token }));
    await rename(file + '.tmp', file);
  };
  async function expectToolText(expected, endpoint) {
    let found = false;
    const deadline = Date.now() + 10000;
    while (!found && Date.now() < deadline) {
      try {
        const tool = root.tools.get('mcp__legado__probe');
        const result = await tool?.execute({}, { signal: new AbortController().signal });
        found = result?.content?.some(item => item.type === 'text' && item.text === expected) === true &&
          (!endpoint || endpoint.lastHeader === (endpoint.token ?? undefined));
      } catch { /* Only this read is retried while its connection generation changes. */ }
      if (!found) await delay(50);
    }
    assert(found, 'Real packaged MCP tool did not recover the endpoint fixture');
  }
  try {
    await root.plugin(SystemPrompt);
    await root.plugin(ToolRuntime);
    const first = await server('first endpoint', 'initial');
    await publish(first);
    const bridge = await root.plugin({
      name: 'real-reading-probe',
      async apply(ctx) {
        await connectReading(ctx, mcp, { failOnStartupError: true, reconnect: { enabled: false },
          toolCallTimeoutMs: 1000 }, file);
      },
    });
    await expectToolText('first endpoint');
    first.token = "rotated'credential";
    await publish(first);
    await expectToolText('first endpoint');
    assert.equal(first.lastHeader, first.token);

    const second = await server('second endpoint', first.token);
    await publish(second);
    await expectToolText('second endpoint');
    await first.close();
    second.token = null;
    await publish(second);
    await expectToolText('second endpoint', second);
    await bridge.dispose();
    assert.equal(root.tools.get('mcp__legado__probe'), undefined);
  } finally {
    await root.fiber.dispose();
    await Promise.all(servers.map(server => server.close()));
    await rm(dir, { recursive: true, force: true });
  }
});

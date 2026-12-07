import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { createRequire } from 'node:module';
import { createInterface } from 'node:readline';
import { pathToFileURL } from 'node:url';

// No model or paid API is used: this is DSH's real plugin/registry/transport path.
const watchdog = setTimeout(() => process.exit(124), 100_000);
const send = value => console.log('LEGADO_TEST ' + JSON.stringify(value));
const load = name => import(pathToFileURL(`/opt/dsh/node_modules/@deepseek-ai/${name}/lib/index.js`));
let ctx;
let phase;
const step = value => { phase = value; console.log("LEGADO_TEST_PHASE " + value); };
step("load");
try {
  const [{ Context }, { SystemPrompt }, { ToolRuntime }, { Loader }] = await Promise.all(
    ['cordis', 'dsh-system-prompt', 'dsh-tools', 'cordis-plugin-loader'].map(load));
  step("overlay");
  const require = createRequire('/opt/dsh/package.json');
  const overlay = require('yaml').parse(await readFile('/opt/dsh-app/legado/reading.patch.yml', 'utf8'));
  const entry = overlay.flatMap(item => item.insert ?? []).find(item => item.id === 'mcp-legado-reading');
  assert.equal(entry.name, '/opt/dsh-app/legado/reading-client.mjs');
  step("services");
  ctx = new Context();
  await ctx.plugin(SystemPrompt);
  await ctx.plugin(ToolRuntime);
  step("connect");
  await ctx.plugin(Loader, { baseUrl: 'file:///opt/dsh/package.json' });
  const plugin = await ctx.loader.create({ ...entry, config: { ...entry.config, failOnStartupError: true,
    maxInstructionBytes: 32768, reconnect: { enabled: false }, toolCallTimeoutMs: 15000 } });
  await ctx.loader.await();
  step("registry");
  const tools = ctx.tools.definitions().map(tool => tool.name);
  assert(tools.includes('mcp__legado__get_book_content'));
  send({ tools });
  const lines = createInterface({ input: process.stdin, crlfDelay: Infinity });
  for await (const line of lines) {
    const request = JSON.parse(line);
    step("invoke");
    try {
      const deadline = Date.now() + (request.retryUntilReady ? 15000 : 0);
      while (true) {
        try {
          const tool = ctx.tools.get(request.name);
          assert(tool, 'Reading MCP tool must be registered');
          const result = await tool.execute(request.arguments, { signal: new AbortController().signal });
          if (result?.isError) throw new Error('Reading tool is not ready');
          send({ result });
          break;
        } catch (error) {
          if (Date.now() >= deadline) throw error;
          await new Promise(resolve => setTimeout(resolve, 100));
        }
      }
    } catch {
      // DSH turns MCP isError responses into rejected tool executions.
      send({ result: { isError: true, content: [] } });
    }
  }
  await ctx.loader.remove(plugin);
  await ctx.loader.await();
  assert.equal(ctx.tools.get('mcp__legado__get_book_content'), undefined);
} catch (error) {
  // Credentials and server response content must not be printed in test output.
  send({ error: error?.code ?? error?.name ?? 'GuestClientError', phase });
  process.exitCode = 1;
} finally {
  await ctx?.fiber.dispose();
  clearTimeout(watchdog);
}

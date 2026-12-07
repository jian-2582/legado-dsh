import { readFile, watchFile, unwatchFile } from 'node:fs';
import { promisify } from 'node:util';

const read = promisify(readFile);
const endpointPath = '/opt/dsh-app/legado/reading.endpoint.json';

export const name = 'legado-reading';
export const inject = ['tools'];

// Keep the upstream MCP client intact. Each endpoint generation owns one child plugin,
// disposed before the next takes the same mcp__legado__ namespace. Atomic native writes
// are observed by pathname polling: inotify is not reliable across every PRoot build.
export async function connectReading(ctx, mcp, config, file = endpointPath) {
  let stopped = false;
  let child;
  let signature;
  let pending = Promise.resolve();

  async function replace() {
    if (stopped) return;
    const endpoint = JSON.parse(await read(file, 'utf8'));
    const { port, token } = endpoint;
    if (!Number.isInteger(port) || port < 1024 || port > 65530 ||
        token !== null && (typeof token !== 'string' || !token.trim() || /[^\x20-\x7e]/.test(token))) {
      throw new Error('Invalid reading endpoint');
    }
    const next = JSON.stringify([port, token]);
    if (stopped || signature === next) return;
    await child?.dispose();
    child = undefined;
    signature = undefined;
    if (stopped) return;
    child = ctx.plugin(mcp, {
      ...config,
      serverName: 'legado',
      transport: 'streamable-http',
      url: `http://127.0.0.1:${port}/mcp`,
      headers: token === null ? {} : { 'X-Legado-Token': token },
    });
    await child;
    signature = next;
  }

  const refresh = () => {
    pending = pending.then(replace).catch(() => {
      // Never log a credential, endpoint file contents or a transport response.
      if (!stopped) ctx.logger.warn('Reading MCP endpoint refresh failed');
    });
    return pending;
  };
  const changed = () => { void refresh(); };
  ctx.effect(() => {
    watchFile(file, { interval: 1000, persistent: false }, changed);
    return async () => {
      stopped = true;
      unwatchFile(file, changed);
      await pending;
      await child?.dispose();
    };
  }, 'legado-reading.endpoint');
  await refresh();
}

export async function apply(ctx, config) {
  const mcp = await import('/opt/dsh/node_modules/@deepseek-ai/dsh-mcp-client/lib/index.js');
  await connectReading(ctx, mcp, config);
}

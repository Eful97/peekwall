#!/usr/bin/env node
/**
 * Minimal static file server for the web receiver.
 *
 * No runtime dependencies: `npm run build`, then `npm run serve`, then open
 * http://localhost:8080. The signaling server is a separate process on 8787.
 */
import { createServer } from 'node:http';
import { createReadStream, existsSync } from 'node:fs';
import { stat } from 'node:fs/promises';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, '..');
const port = Number.parseInt(process.env.PORT ?? '8080', 10);
const host = process.env.HOST?.trim() || '0.0.0.0';

if (!Number.isInteger(port) || port < 1 || port > 65535) {
  console.error(`PORT must be an integer between 1 and 65535 (got "${process.env.PORT}")`);
  process.exit(1);
}

const MIME_TYPES = new Map([
  ['.html', 'text/html; charset=utf-8'],
  ['.css', 'text/css; charset=utf-8'],
  ['.js', 'text/javascript; charset=utf-8'],
  ['.mjs', 'text/javascript; charset=utf-8'],
  ['.map', 'application/json; charset=utf-8'],
  ['.json', 'application/json; charset=utf-8'],
  ['.svg', 'image/svg+xml'],
  ['.png', 'image/png'],
  ['.ico', 'image/x-icon'],
  ['.woff2', 'font/woff2'],
]);

function sendText(response, status, body) {
  response.writeHead(status, {
    'content-type': 'text/plain; charset=utf-8',
    'cache-control': 'no-store',
    'x-content-type-options': 'nosniff',
  });
  response.end(body);
}

const server = createServer(async (request, response) => {
  if (request.method !== 'GET' && request.method !== 'HEAD') {
    response.writeHead(405, { allow: 'GET, HEAD' });
    response.end();
    return;
  }

  let pathname;
  try {
    pathname = decodeURIComponent(new URL(request.url ?? '/', 'http://localhost').pathname);
  } catch {
    sendText(response, 400, 'Bad request');
    return;
  }
  if (pathname === '/') pathname = '/index.html';

  const resolved = path.resolve(root, `.${pathname}`);
  if (resolved !== root && !resolved.startsWith(root + path.sep)) {
    sendText(response, 403, 'Forbidden');
    return;
  }

  let filePath = resolved;
  try {
    const info = await stat(filePath);
    if (info.isDirectory()) filePath = path.join(filePath, 'index.html');
    const fileInfo = await stat(filePath);
    if (!fileInfo.isFile()) throw new Error('not a file');

    response.writeHead(200, {
      'content-type': MIME_TYPES.get(path.extname(filePath).toLowerCase()) ?? 'application/octet-stream',
      'content-length': fileInfo.size,
      'cache-control': 'no-store',
      'x-content-type-options': 'nosniff',
      'referrer-policy': 'no-referrer',
      'content-security-policy':
        "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:; media-src 'self' blob:; connect-src ws: wss:; base-uri 'none'; form-action 'none'",
    });
    if (request.method === 'HEAD') {
      response.end();
      return;
    }
    const stream = createReadStream(filePath);
    stream.on('error', () => {
      if (!response.headersSent) sendText(response, 500, 'Read error');
      else response.destroy();
    });
    stream.pipe(response);
  } catch {
    sendText(response, 404, 'Not found');
  }
});

server.listen(port, host, () => {
  const shownHost = host === '0.0.0.0' ? 'localhost' : host;
  if (!existsSync(path.join(root, 'dist', 'app.js'))) {
    console.warn('[web-receiver] dist/app.js is missing — run `npm run build` first');
  }
  console.log(`[web-receiver] serving ${root}`);
  console.log(`[web-receiver] open http://${shownHost}:${port}`);
  console.log('[web-receiver] signaling server must be running on ws://<host>:8787/ws');
});

function shutdown(signal) {
  console.log(`[web-receiver] ${signal}; shutting down`);
  server.close(() => process.exit(0));
}

process.on('SIGINT', () => shutdown('SIGINT'));
process.on('SIGTERM', () => shutdown('SIGTERM'));

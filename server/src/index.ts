/**
 * Entry point for the SmartMirror LAN signaling server.
 *
 * Usage:
 *   npm run build && npm start
 *   SM_PORT=9000 npm start
 */
import { fileURLToPath } from 'node:url';
import { lanAddress } from './net.js';
import { createSignalingServer, type Logger } from './server.js';
import { SIGNALING_PORT, SUBPROTOCOL } from './protocol.js';

function parsePort(raw: string | undefined): number {
  if (raw === undefined || raw.trim() === '') return SIGNALING_PORT;
  const port = Number.parseInt(raw, 10);
  if (!Number.isInteger(port) || port < 1 || port > 65535) {
    throw new Error(`SM_PORT must be an integer between 1 and 65535 (got "${raw}")`);
  }
  return port;
}

const logger: Logger = {
  info: (message) => console.log(`[smartmirror] ${message}`),
  warn: (message) => console.warn(`[smartmirror] ${message}`),
  error: (message) => console.error(`[smartmirror] ${message}`),
  debug: () => undefined,
};

async function main(): Promise<void> {
  const port = parsePort(process.env.SM_PORT);
  const host = process.env.SM_HOST?.trim() || '0.0.0.0';
  const serverName = process.env.SM_SERVER_NAME?.trim() || undefined;

  const server = await createSignalingServer({
    port,
    host,
    serverName,
    logger,
    webRoot: fileURLToPath(new URL('../../web-receiver/', import.meta.url)),
  });

  logger.info(
    `listening on ws://${host}:${server.port}/ws (subprotocol ${SUBPROTOCOL}, protocol 0.1)`,
  );
  logger.info(`health check: http://127.0.0.1:${server.port}/health`);

  logger.info(`\n\n  Apri il ricevitore:  http://${lanAddress() ?? 'localhost'}:${server.port}\n`);

  let shuttingDown = false;
  const shutdown = (signal: string): void => {
    if (shuttingDown) return;
    shuttingDown = true;
    logger.info(`received ${signal}, shutting down`);
    server
      .close()
      .then(() => process.exit(0))
      .catch((error: unknown) => {
        logger.error(`shutdown failed: ${error instanceof Error ? error.message : String(error)}`);
        process.exit(1);
      });
  };

  process.on('SIGINT', () => shutdown('SIGINT'));
  process.on('SIGTERM', () => shutdown('SIGTERM'));
}

main().catch((error: unknown) => {
  logger.error(`failed to start: ${error instanceof Error ? error.message : String(error)}`);
  process.exit(1);
});

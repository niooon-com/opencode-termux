import http from 'node:http';
import net from 'node:net';
import { spawn } from 'node:child_process';

const PROXY_HOST = process.env.PROXY_HOST || '127.0.0.1';
const PROXY_PORT = Number.parseInt(process.env.PROXY_PORT || '3000', 10);
const UPSTREAM_HOST = process.env.OPENCODE_HOST || '127.0.0.1';
const UPSTREAM_PORT = Number.parseInt(process.env.OPENCODE_PORT || '4096', 10);
const PASSWORD = process.env.OPENCODE_SERVER_PASSWORD || '';

if (!PASSWORD) {
  console.error('ERROR: OPENCODE_SERVER_PASSWORD is required.');
  process.exit(1);
}

const AUTH_HEADER = 'Basic ' + Buffer.from(`opencode:${PASSWORD}`, 'utf8').toString('base64');
const ALLOWED_HOSTS = new Set([
  `${PROXY_HOST}:${PROXY_PORT}`,
  `localhost:${PROXY_PORT}`,
  PROXY_HOST,
  'localhost',
]);
const ALLOWED_ORIGINS = new Set([
  `http://${PROXY_HOST}:${PROXY_PORT}`,
  `http://localhost:${PROXY_PORT}`,
]);

const BACKOFF_MS = [250, 500, 1000, 2000, 5000];
let shuttingDown = false;
let child = null;
let restartAttempt = 0;
let restartTimer = null;

function isLoopbackRequest(req) {
  const host = String(req.headers.host || '').toLowerCase();
  if (!ALLOWED_HOSTS.has(host)) return false;
  const origin = req.headers.origin;
  if (origin && !ALLOWED_ORIGINS.has(String(origin).toLowerCase())) {
    return false;
  }
  return true;
}

function buildUpstreamHeaders(reqHeaders) {
  const out = {};
  for (const [k, v] of Object.entries(reqHeaders)) {
    const lk = k.toLowerCase();
    if (lk === 'host' || lk === 'origin' || lk === 'referer' || lk === 'authorization' || lk === 'connection') {
      continue;
    }
    if (v !== undefined) out[k] = v;
  }
  out['host'] = `${UPSTREAM_HOST}:${UPSTREAM_PORT}`;
  out['origin'] = `http://${UPSTREAM_HOST}:${UPSTREAM_PORT}`;
  out['authorization'] = AUTH_HEADER;
  return out;
}

function startOpenCode() {
  if (shuttingDown) return;
  console.log(`Starting OpenCode backend on ${UPSTREAM_HOST}:${UPSTREAM_PORT}...`);
  child = spawn('opencode', ['serve', '--hostname', UPSTREAM_HOST, '--port', String(UPSTREAM_PORT)], {
    cwd: '/root/workspace',
    env: process.env,
    stdio: 'inherit',
  });

  child.on('error', (err) => {
    console.error(`Failed to launch opencode: ${err.message}`);
  });

  child.on('exit', (code, signal) => {
    child = null;
    if (shuttingDown) return;
    const delay = BACKOFF_MS[Math.min(restartAttempt, BACKOFF_MS.length - 1)];
    restartAttempt += 1;
    console.log(`OpenCode exited (code=${code}, signal=${signal}). Restarting in ${delay}ms...`);
    restartTimer = setTimeout(startOpenCode, delay);
  });
}

const server = http.createServer((req, res) => {
  if (!isLoopbackRequest(req)) {
    res.writeHead(403, { 'content-type': 'text/plain' });
    res.end('Forbidden');
    return;
  }

  const upstreamHeaders = buildUpstreamHeaders(req.headers);
  if (req.headers.connection) {
    upstreamHeaders['connection'] = req.headers.connection;
  }

  const proxyReq = http.request(
    {
      hostname: UPSTREAM_HOST,
      port: UPSTREAM_PORT,
      method: req.method,
      path: req.url || '/',
      headers: upstreamHeaders,
    },
    (proxyRes) => {
      const respHeaders = {};
      for (const [k, v] of Object.entries(proxyRes.headers)) {
        const lk = k.toLowerCase();
        if (lk === 'www-authenticate' || lk === 'x-frame-options') continue;
        if (v !== undefined) respHeaders[k] = v;
      }
      res.writeHead(proxyRes.statusCode || 502, respHeaders);
      proxyRes.pipe(res);
    }
  );

  proxyReq.on('error', (err) => {
    if (!res.headersSent) {
      res.writeHead(502, { 'content-type': 'application/json' });
      res.end(JSON.stringify({ error: 'upstream_unavailable', detail: err.message }));
    } else {
      res.destroy();
    }
  });

  // Use res 'close' rather than req 'close' (Node 22 fires req 'close' immediately on GET).
  res.on('close', () => {
    if (!res.writableEnded) {
      proxyReq.destroy();
    }
  });

  req.pipe(proxyReq);
});

server.on('upgrade', (req, clientSocket, head) => {
  if (!isLoopbackRequest(req)) {
    clientSocket.write('HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\n');
    clientSocket.destroy();
    return;
  }

  const upstreamSocket = net.connect(UPSTREAM_PORT, UPSTREAM_HOST, () => {
    const headers = buildUpstreamHeaders(req.headers);
    headers['connection'] = 'Upgrade';
    headers['upgrade'] = req.headers.upgrade || 'websocket';

    const lines = [`${req.method || 'GET'} ${req.url || '/'} HTTP/1.1`];
    for (const [k, v] of Object.entries(headers)) {
      if (Array.isArray(v)) {
        for (const item of v) lines.push(`${k}: ${item}`);
      } else {
        lines.push(`${k}: ${v}`);
      }
    }
    upstreamSocket.write(lines.join('\r\n') + '\r\n\r\n');
    if (head && head.length > 0) {
      upstreamSocket.write(head);
    }
    clientSocket.pipe(upstreamSocket);
    upstreamSocket.pipe(clientSocket);
  });

  const cleanup = () => {
    clientSocket.destroy();
    upstreamSocket.destroy();
  };
  upstreamSocket.on('error', cleanup);
  clientSocket.on('error', cleanup);
});

server.listen(PROXY_PORT, PROXY_HOST, () => {
  console.log(`Loopback auth proxy listening on http://${PROXY_HOST}:${PROXY_PORT} -> http://${UPSTREAM_HOST}:${UPSTREAM_PORT}`);
  startOpenCode();
});

function shutdown(signal) {
  if (shuttingDown) return;
  shuttingDown = true;
  console.log(`Received ${signal}, stopping proxy and OpenCode...`);
  if (restartTimer) clearTimeout(restartTimer);
  server.close();
  if (child) {
    try { child.kill('SIGTERM'); } catch {}
    setTimeout(() => {
      if (child) {
        try { child.kill('SIGKILL'); } catch {}
      }
      process.exit(0);
    }, 1500).unref();
  } else {
    process.exit(0);
  }
}

process.on('SIGTERM', () => shutdown('SIGTERM'));
process.on('SIGINT', () => shutdown('SIGINT'));

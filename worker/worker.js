// Cloudflare Worker (ES module) serving both app modes:
//
//   Compat : https://<worker>/https://example.com/path?q=1  ->  proxies to the target URL (WebSocket supported).
//            The Worker sees HTTP in clear (the app decrypts HTTPS locally) and strips WebView fingerprints.
//   Blind  : wss://<worker>/_t?h=<host>&p=<port>[&k=<secret>]  ->  raw TCP relay to host:port.
//            TLS runs end-to-end between the browser and the destination site; the Worker only sees ciphertext.
//            Over HTTP/3 the same relay is a streaming POST /_t (Content-Type: application/grpc): request body = upload,
//            response body = one 0x00 byte once connected, then the download.
//   Health : GET /_health  ->  JSON, used by the app's "Connection test" to check this version is deployed.
//
// Errors are always JSON { ok:false, code, message } with the HTTP status below and an `X-Proxy-Error: <code>` header:
//   400 missing_url        Compat: path is not /https://host/...
//   400 bad_target         Blind: missing/invalid h or p
//   403 forbidden          Blind: wrong or missing secret (k)
//   403 target_not_allowed Blind: Workers refused the destination (e.g. Cloudflare-hosted sites)
//   426 upgrade_required   Blind: request was neither a WebSocket upgrade nor a streaming POST
//   502 connect_failed     Blind: TCP connect to the destination failed (message has the reason)
//   502 upstream_failed    Compat: fetch() to the destination threw
//   504 connect_timeout    Blind: destination did not accept the TCP connection in time
//   500 internal           unexpected Worker exception
//
// Deploy: Workers & Pages -> Create Worker -> Edit code -> paste this file -> Deploy.

import { connect } from 'cloudflare:sockets'

const VERSION = 4
const CONNECT_TIMEOUT_MS = 10000

// Optional shared secret for Blind mode (the TCP relay is more abusable than an HTTP proxy).
// Leave '' to disable; otherwise set the same value in the app (Settings -> Worker secret).
const SECRET = ''

// Headers that reveal "WebView" / proxy traces: Google uses them to block sign-in
const DROP_HEADERS = [
  'x-original-host', 'x-requested-with', 'x-forwarded-for', 'x-forwarded-proto', 'x-real-ip',
  'sec-ch-ua', 'sec-ch-ua-full-version-list',
]

function fail(status, code, message, extra) {
  return new Response(JSON.stringify({ ok: false, code, message, ...extra }), {
    status,
    headers: { 'content-type': 'application/json; charset=utf-8', 'x-proxy-error': code, 'cache-control': 'no-store' },
  })
}

export default {
  async fetch(request) {
    try {
      const url = new URL(request.url)
      if (url.pathname === '/_health') {
        return new Response(JSON.stringify({
          ok: true, version: VERSION, modes: ['compat', 'blind'], secret: !!SECRET,
          colo: (request.cf && request.cf.colo) || null,
        }), { headers: { 'content-type': 'application/json', 'cache-control': 'no-store' } })
      }
      if (url.pathname === '/_t') return await handleTunnel(request, url)
      return await handleProxy(request, url)
    } catch (e) {
      return fail(500, 'internal', String((e && e.message) || e))
    }
  },
}

// ======================== Blind mode: WebSocket <-> TCP relay ========================
async function handleTunnel(request, url) {
  const stream = request.method === 'POST' && !!request.body
  if (!stream && (request.headers.get('Upgrade') || '').toLowerCase() !== 'websocket') {
    return fail(426, 'upgrade_required', 'Expected a WebSocket upgrade or a streaming POST')
  }
  if (SECRET && url.searchParams.get('k') !== SECRET) {
    return fail(403, 'forbidden', 'Missing or wrong secret')
  }
  const host = url.searchParams.get('h') || ''
  const port = parseInt(url.searchParams.get('p') || '', 10)
  if (!host || !(port > 0 && port < 65536)) return fail(400, 'bad_target', 'Need ?h=<host>&p=<port>')

  // Connect first so a failure becomes a clean HTTP error instead of a dead WebSocket.
  // Note: Workers cannot open sockets to Cloudflare-hosted sites, so those fail here.
  let sock, timer
  try {
    sock = connect({ hostname: host, port })
    await Promise.race([
      sock.opened,
      new Promise((_, rej) => { timer = setTimeout(() => rej(new Error('__timeout__')), CONNECT_TIMEOUT_MS) }),
    ])
  } catch (e) {
    try { sock && sock.close() } catch (_) {}
    const msg = String((e && e.message) || e)
    if (msg === '__timeout__') return fail(504, 'connect_timeout', `${host}:${port} did not accept the connection within ${CONNECT_TIMEOUT_MS / 1000}s`)
    if (/cloudflare|not allowed|blocked|prohibited/i.test(msg)) {
      return fail(403, 'target_not_allowed', msg, { hint: 'Workers cannot connect to Cloudflare-hosted sites' })
    }
    return fail(502, 'connect_failed', msg)
  } finally {
    clearTimeout(timer)
  }

  if (stream) return streamTunnel(request, sock)

  const pair = new WebSocketPair()
  const [client, server] = [pair[0], pair[1]]
  server.accept()

  const writer = sock.writable.getWriter()
  const closeAll = () => {
    try { server.close(1000) } catch (_) {}
    try { sock.close() } catch (_) {}
  }

  // browser -> destination
  // IMPORTANT: newer Workers compatibility dates follow the WebSocket standard and deliver binary frames as Blob
  // by default. `new Uint8Array(blob)` silently gives an EMPTY array, so the destination received zero bytes
  // (tunnel opens, TLS handshake never gets an answer). Force ArrayBuffer and still handle Blob defensively.
  try { server.binaryType = 'arraybuffer' } catch (_) {}
  let chain = Promise.resolve() // keeps frames strictly in order even if a Blob has to be awaited
  server.addEventListener('message', ev => {
    const d = ev.data
    chain = chain
      .then(async () => {
        let bytes
        if (typeof d === 'string') bytes = new TextEncoder().encode(d)
        else if (d instanceof ArrayBuffer) bytes = new Uint8Array(d)
        else if (ArrayBuffer.isView(d)) bytes = new Uint8Array(d.buffer, d.byteOffset, d.byteLength)
        else if (d && typeof d.arrayBuffer === 'function') bytes = new Uint8Array(await d.arrayBuffer())
        else return
        if (bytes.byteLength) await writer.write(bytes)
      })
      .catch(closeAll)
  })
  server.addEventListener('close', closeAll)
  server.addEventListener('error', closeAll)

  // destination -> browser
  sock.readable.pipeTo(new WritableStream({
    write(chunk) { server.send(chunk) },
    close() { closeAll() },
    abort() { closeAll() },
  })).catch(closeAll)

  return new Response(null, { status: 101, webSocket: client })
}

// ======================== Blind mode: streaming POST <-> TCP relay ========================
function streamTunnel(request, sock) {
  const close = () => { try { sock.close() } catch (_) {} }

  // browser -> destination
  request.body.pipeTo(sock.writable).catch(close)

  // destination -> browser. The first byte goes out at once so the client knows the stream is live.
  const reader = sock.readable.getReader()
  let greeted = false
  const body = new ReadableStream({
    async pull(controller) {
      if (!greeted) {
        greeted = true
        controller.enqueue(new Uint8Array(1))
        return
      }
      try {
        const { value, done } = await reader.read()
        if (!done) return controller.enqueue(value)
        controller.close()
      } catch (e) {
        controller.error(e)
      }
      close()
    },
    cancel: close,
  })

  return new Response(body, {
    headers: { 'content-type': 'application/grpc', 'cache-control': 'no-store', 'x-tunnel': 'stream' },
  })
}

// ======================== Compat mode: HTTP/WebSocket proxy ========================
async function handleProxy(request, url) {
  // /https://example.com/ -> https://example.com/ ; fixes the case where "//" got collapsed into "/"
  const targetUrl = (url.pathname.substring(1) + url.search).replace(/^(https?:)\/(?!\/)/, '$1//')
  if (!/^https?:\/\//.test(targetUrl)) {
    return fail(400, 'missing_url', 'Expected /https://host/path')
  }

  const headers = new Headers(request.headers)
  for (const h of DROP_HEADERS) headers.delete(h)

  try {
    // ---- WebSocket: fetch() the target URL with Upgrade, return the 101 response directly (it has .webSocket) ----
    if ((request.headers.get('Upgrade') || '').toLowerCase() === 'websocket') {
      return await fetch(targetUrl, { method: 'GET', headers })
    }

    // ---- Plain HTTP ----
    // redirect: 'manual' is VERY IMPORTANT: return the 3xx + Location + Set-Cookie untouched so the browser follows on its own.
    // With 'follow', cookies set during redirect hops are lost -> Google sign-in (many redirects) breaks.
    const upstream = await fetch(targetUrl, {
      method: request.method,
      headers,
      body: ['GET', 'HEAD'].includes(request.method) ? undefined : request.body,
      redirect: 'manual',
    })

    // Create a new response (headers are mutable); keep multiple Set-Cookie headers intact
    return new Response(upstream.body, upstream)
  } catch (e) {
    return fail(502, 'upstream_failed', String((e && e.message) || e))
  }
}

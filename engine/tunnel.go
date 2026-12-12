package engine

import (
	"bufio"
	"context"
	"crypto/rand"
	"crypto/sha1"
	"encoding/base64"
	"encoding/binary"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"net/url"
	"sync"
	"sync/atomic"
	"time"
)

// Blind mode: the Worker is a dumb TCP relay. The browser's TLS session runs end-to-end with the
// destination site; this file only moves raw bytes between the browser and the Worker over a
// WebSocket, or an HTTP/3 stream (h3tunnel.go), both carried over TLS 1.3 + ECH. The Worker never sees plaintext HTTPS.

const (
	wsGUID     = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
	tunnelPath = "/_t"
)

// wsConn is a minimal RFC 6455 client connection exposing a plain byte stream (binary frames only).
type wsConn struct {
	c    net.Conn
	br   *bufio.Reader
	wmu  sync.Mutex
	rem  int64 // payload bytes left in the current data frame
	once sync.Once
}

// dialTunnel opens a WebSocket to the Worker asking it to connect to host:port.
func (e *core) dialTunnel(ctx context.Context, host, port string) (*wsConn, error) {
	raw, err := e.dialWorker(ctx, []string{"http/1.1"})
	if err != nil {
		return nil, err
	}
	kb := make([]byte, 16)
	rand.Read(kb)
	key := base64.StdEncoding.EncodeToString(kb)

	q := url.Values{"h": {host}, "p": {port}}
	if e.secret != "" {
		q.Set("k", e.secret)
	}
	req, err := http.NewRequest("GET", "https://"+e.workerHost+tunnelPath+"?"+q.Encode(), nil)
	if err != nil {
		raw.Close()
		return nil, err
	}
	req.Host = e.workerHost
	req.Header.Set("User-Agent", "") // empty value = header omitted (no Go fingerprint)
	req.Header.Set("Upgrade", "websocket")
	req.Header.Set("Connection", "Upgrade")
	req.Header.Set("Sec-WebSocket-Key", key)
	req.Header.Set("Sec-WebSocket-Version", "13")

	raw.SetDeadline(time.Now().Add(20 * time.Second))
	if err := req.Write(raw); err != nil {
		raw.Close()
		return nil, err
	}
	br := bufio.NewReader(raw)
	resp, err := http.ReadResponse(br, req)
	if err != nil {
		raw.Close()
		return nil, err
	}
	if resp.StatusCode != http.StatusSwitchingProtocols {
		te := &tunnelErr{status: resp.StatusCode, code: resp.Header.Get("X-Proxy-Error")}
		body, _ := io.ReadAll(io.LimitReader(resp.Body, 1024))
		te.msg = workerMessage(body)
		raw.Close()
		return nil, te
	}
	sum := sha1.Sum([]byte(key + wsGUID))
	if resp.Header.Get("Sec-WebSocket-Accept") != base64.StdEncoding.EncodeToString(sum[:]) {
		raw.Close()
		return nil, errors.New("tunnel: bad Sec-WebSocket-Accept")
	}
	raw.SetDeadline(time.Time{})
	return &wsConn{c: raw, br: br}, nil
}

func (w *wsConn) Read(p []byte) (int, error) {
	for w.rem == 0 {
		var h [2]byte
		if _, err := io.ReadFull(w.br, h[:]); err != nil {
			return 0, err
		}
		op, n := h[0]&0x0f, int64(h[1]&0x7f)
		if h[1]&0x80 != 0 {
			return 0, errors.New("ws: masked server frame")
		}
		switch n {
		case 126:
			var b [2]byte
			if _, err := io.ReadFull(w.br, b[:]); err != nil {
				return 0, err
			}
			n = int64(binary.BigEndian.Uint16(b[:]))
		case 127:
			var b [8]byte
			if _, err := io.ReadFull(w.br, b[:]); err != nil {
				return 0, err
			}
			u := binary.BigEndian.Uint64(b[:])
			if u>>63 != 0 {
				return 0, errors.New("ws: frame too large")
			}
			n = int64(u)
		}
		switch op {
		case 0, 1, 2: // continuation / text / binary: all just stream bytes
			w.rem = n
		case 8: // close
			return 0, io.EOF
		case 9, 10: // ping / pong
			if n > 125 {
				return 0, errors.New("ws: control frame too large")
			}
			buf := make([]byte, n)
			if _, err := io.ReadFull(w.br, buf); err != nil {
				return 0, err
			}
			if op == 9 {
				w.writeFrame(0xA, buf)
			}
		default:
			return 0, errors.New("ws: bad opcode")
		}
	}
	if int64(len(p)) > w.rem {
		p = p[:w.rem]
	}
	n, err := w.br.Read(p)
	w.rem -= int64(n)
	return n, err
}

func (w *wsConn) writeFrame(op byte, p []byte) error {
	var hdr [14]byte
	hdr[0] = 0x80 | op // FIN + opcode
	n := 2
	switch {
	case len(p) < 126:
		hdr[1] = 0x80 | byte(len(p))
	case len(p) <= 0xffff:
		hdr[1] = 0x80 | 126
		binary.BigEndian.PutUint16(hdr[2:], uint16(len(p)))
		n = 4
	default:
		hdr[1] = 0x80 | 127
		binary.BigEndian.PutUint64(hdr[2:], uint64(len(p)))
		n = 10
	}
	var mk [4]byte // client frames must be masked
	rand.Read(mk[:])
	copy(hdr[n:], mk[:])
	n += 4
	buf := make([]byte, n+len(p))
	copy(buf, hdr[:n])
	for i, b := range p {
		buf[n+i] = b ^ mk[i&3]
	}
	w.wmu.Lock()
	defer w.wmu.Unlock()
	_, err := w.c.Write(buf)
	return err
}

func (w *wsConn) Write(p []byte) (int, error) {
	sent := 0
	for sent < len(p) {
		end := min(sent+16<<10, len(p))
		if err := w.writeFrame(2, p[sent:end]); err != nil {
			return sent, err
		}
		sent = end
	}
	return sent, nil
}

func (w *wsConn) Close() error {
	w.once.Do(func() {
		w.c.SetWriteDeadline(time.Now().Add(2 * time.Second))
		w.writeFrame(8, nil)
		w.c.Close()
	})
	return nil
}

// tunnelErr is a refusal from the Worker (see worker.js `fail()` for the codes).
type tunnelErr struct {
	status    int
	code, msg string
}

func (t *tunnelErr) Error() string {
	if t.code == "" {
		return fmt.Sprintf("Worker answered HTTP %d without an error code (outdated worker.js? redeploy the latest one). %s", t.status, clip(t.msg, 120))
	}
	return fmt.Sprintf("Worker error %s (HTTP %d): %s", t.code, t.status, clip(t.msg, 160))
}

// workerMessage extracts the message of a worker.js `fail()` body.
func workerMessage(body []byte) string {
	var j struct {
		Message string `json:"message"`
	}
	if json.Unmarshal(body, &j) == nil && j.Message != "" {
		return j.Message
	}
	return string(body)
}

// net.Conn plumbing so a wsConn can carry a tls.Client (used by Diagnose).
func (w *wsConn) LocalAddr() net.Addr                { return w.c.LocalAddr() }
func (w *wsConn) RemoteAddr() net.Addr               { return w.c.RemoteAddr() }
func (w *wsConn) SetDeadline(t time.Time) error      { return w.c.SetDeadline(t) }
func (w *wsConn) SetReadDeadline(t time.Time) error  { return w.c.SetReadDeadline(t) }
func (w *wsConn) SetWriteDeadline(t time.Time) error { return w.c.SetWriteDeadline(t) }

// counter counts bytes written through it and remembers when the first byte went through.
type counter struct {
	w     io.Writer
	n     int64
	first int64 // unix nanos of the first write, 0 = none yet
}

func (c *counter) Write(p []byte) (int, error) {
	n, err := c.w.Write(p)
	if n > 0 && atomic.AddInt64(&c.n, int64(n)) == int64(n) {
		atomic.StoreInt64(&c.first, time.Now().UnixNano())
	}
	return n, err
}

// serveBlind handles one browser connection in Blind mode: CONNECT host:port becomes a raw tunnel;
// a plain-HTTP proxy request is replayed through the tunnel to port 80 (the Worker sees it in clear,
// as anyone on the path to an http:// site would).
func (e *core) serveBlind(c net.Conn, br *bufio.Reader, req *http.Request) {
	defer c.Close()
	var host, port string
	connect := req.Method == http.MethodConnect
	kind := "CONNECT"
	if connect {
		var err error
		if host, port, err = net.SplitHostPort(req.Host); err != nil {
			c.Write([]byte("HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n"))
			return
		}
	} else {
		kind = req.Method
		host, port = req.URL.Hostname(), req.URL.Port()
		if host == "" {
			host = req.Host
			if h, p, err := net.SplitHostPort(req.Host); err == nil {
				host, port = h, p
			}
		}
		if port == "" {
			port = "80"
		}
	}
	target := net.JoinHostPort(host, port)

	// Cloudflare-hosted HTTPS sites cannot go through the Worker: serve them directly (pinned IP + ECH).
	if connect && port == "443" {
		cctx, ccancel := context.WithTimeout(context.Background(), 8*time.Second)
		info, cerr := e.classify(cctx, host)
		ccancel()
		if cerr == nil && info.cf {
			e.serveCFDirect(c, br, req.Host, host, info)
			return
		}
		if cerr != nil {
			logf("BLIND  %-7s %s DNS check failed (%v), using the Worker", kind, target, cerr)
		}
	}

	// LAN goes straight out. So does plain HTTP / ws to a Cloudflare site, which the Worker is not allowed to dial.
	local := IsLocalHost(host)
	direct := ""
	if local {
		direct = target
	} else if cfWebPorts[port] && (!connect || port == "80") {
		cctx, ccancel := context.WithTimeout(context.Background(), 8*time.Second)
		info, cerr := e.classify(cctx, host)
		ccancel()
		if cerr == nil && info.cf {
			fctx, fcancel := context.WithTimeout(context.Background(), 10*time.Second)
			if ip, ferr := e.forcedAddr(fctx); ferr == nil {
				direct = net.JoinHostPort(ip, port)
			}
			fcancel()
		}
	}

	t0 := time.Now()
	ctx, cancel := context.WithTimeout(context.Background(), 25*time.Second)
	var up io.ReadWriteCloser
	var err error
	if direct != "" {
		up, err = e.dialLocal(ctx, direct)
	} else {
		up, err = e.openTunnel(ctx, host, port)
	}
	cancel()
	if err != nil {
		logf("BLIND  %-7s %s FAIL %v (%dms)", kind, target, err, ms(t0))
		msg := e.pageErr(host, err)
		fmt.Fprintf(c, "HTTP/1.1 502 Bad Gateway\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: %d\r\nConnection: close\r\n\r\n%s", len(msg), msg)
		return
	}
	defer up.Close()
	tOpen := time.Now()
	via := ""
	if _, ok := up.(*h3Tunnel); ok {
		via = " over HTTP/3"
	}
	logf("BLIND  %-7s %s tunnel open%s (%dms)", kind, target, via, tOpen.Sub(t0).Milliseconds())

	if connect {
		c.Write([]byte("HTTP/1.1 200 Connection Established\r\n\r\n"))
	} else {
		req.Header.Del("Proxy-Connection")
		req.Close = true // one request per tunnel
		if err := req.Write(up); err != nil {
			logf("BLIND  %-7s %s FAIL write request: %v", kind, target, err)
			return
		}
	}

	sent, recv := &counter{w: up}, &counter{w: c}
	// A tunnel that opens but never answers is the classic "timed out" symptom: say so in the log.
	warn := time.AfterFunc(20*time.Second, func() {
		if atomic.LoadInt64(&recv.n) == 0 {
			logf("BLIND  %-7s %s WARN no bytes from destination after 20s (browser sent %s)", kind, target, human(atomic.LoadInt64(&sent.n)))
		}
	})
	done := make(chan struct{}, 2)
	go func() { io.Copy(sent, br); done <- struct{}{} }() // browser -> Worker (br may hold buffered bytes)
	go func() { io.Copy(recv, up); done <- struct{}{} }() // Worker -> browser
	<-done
	warn.Stop()

	ttfb := "none"
	if f := atomic.LoadInt64(&recv.first); f != 0 {
		ttfb = fmt.Sprintf("%dms", (f-tOpen.UnixNano())/1e6)
	}
	note := ""
	if atomic.LoadInt64(&recv.n) == 0 {
		note = "  <- destination sent nothing"
	}
	logf("BLIND  %-7s %s closed up=%s down=%s ttfb=%s total=%dms%s", kind, target,
		human(atomic.LoadInt64(&sent.n)), human(atomic.LoadInt64(&recv.n)), ttfb, ms(t0), note)
}


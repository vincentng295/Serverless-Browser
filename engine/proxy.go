package engine

import (
	"bufio"
	"context"
	"crypto/tls"
	"io"
	"net"
	"net/http"
	"net/url"
	"strings"
	"sync"
	"time"
)

var hopByHop = []string{"Connection", "Keep-Alive", "Proxy-Connection", "Proxy-Authenticate",
	"Proxy-Authorization", "Te", "Trailer", "Transfer-Encoding", "Upgrade"}

func stripHop(h http.Header) {
	for _, t := range strings.Split(h.Get("Connection"), ",") {
		if t = strings.TrimSpace(t); t != "" {
			h.Del(t)
		}
	}
	for _, k := range hopByHop {
		h.Del(k)
	}
}

// scrub: removes "Android WebView" fingerprints (Google blocks sign-in from embedded WebViews).
func scrub(h http.Header) {
	h.Del("X-Requested-With")
	h.Del("Sec-Ch-Ua")
	h.Del("Sec-Ch-Ua-Full-Version-List")
}

func (e *core) serveClient(c net.Conn) {
	defer recoverLog("serveClient")
	br := bufio.NewReader(c)
	req, err := http.ReadRequest(br)
	if err != nil {
		c.Close()
		return
	}
	if req.Method == http.MethodConnect && IsLocalHost(req.URL.Hostname()) {
		e.spliceLocal(c, br, req.Host)
		return
	}
	if e.mode == modeBlind {
		e.serveBlind(c, br, req)
		return
	}
	if req.Method == http.MethodConnect {
		host := req.URL.Hostname()
		if host == "" {
			host = strings.Split(req.Host, ":")[0]
		}
		c.Write([]byte("HTTP/1.1 200 Connection Established\r\n\r\n"))
		tc := tls.Server(c, &tls.Config{
			NextProtos:     []string{"http/1.1"}, // browser side: h1 so WebSocket hijacking is easy
			GetCertificate: func(h *tls.ClientHelloInfo) (*tls.Certificate, error) {
				n := h.ServerName
				if n == "" {
					n = host
				}
				return e.ca.leaf(n)
			},
		})
		if err := tc.Handshake(); err != nil {
			c.Close()
			return
		}
		e.serveHTTP(tc, "https", req.Host)
		return
	}
	// Plain HTTP (proxy with absolute-URI): goes through the same handler
	e.serveHTTP(&prefixConn{Conn: c, r: io.MultiReader(reqBytes(req), br)}, "http", req.Host)
}

func reqBytes(req *http.Request) io.Reader {
	pr, pw := io.Pipe()
	go func() { req.Write(pw); pw.Close() }()
	return pr
}

type prefixConn struct {
	net.Conn
	r io.Reader
}

func (p *prefixConn) Read(b []byte) (int, error) { return p.r.Read(b) }

type oneShot struct {
	c    net.Conn
	done chan struct{}
	once sync.Once
	used bool
}

func (o *oneShot) Accept() (net.Conn, error) {
	if !o.used {
		o.used = true
		return &notifyConn{Conn: o.c, o: o}, nil
	}
	<-o.done
	return nil, net.ErrClosed
}
func (o *oneShot) Close() error   { o.once.Do(func() { close(o.done) }); return nil }
func (o *oneShot) Addr() net.Addr { return o.c.LocalAddr() }

type notifyConn struct {
	net.Conn
	o *oneShot
}

func (n *notifyConn) Close() error { n.o.Close(); return n.Conn.Close() }

func (e *core) serveHTTP(c net.Conn, scheme, hostport string) {
	ln := &oneShot{c: c, done: make(chan struct{})}
	srv := &http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		e.forward(w, r, scheme, hostport)
	})}
	srv.Serve(ln)
}

// forward: rewrites the URL at the transport layer. The browser only sees example.com.
func (e *core) forward(w http.ResponseWriter, r *http.Request, scheme, hostport string) {
	host := r.Host
	if host == "" {
		host = hostport
	}
	target := scheme + "://" + host + r.URL.RequestURI()
	if r.URL.IsAbs() {
		target = r.URL.String()
	}
	upURL := "https://" + e.workerHost + "/" + target
	rt, local := http.RoundTripper(e.rt), false
	if u, err := url.Parse(target); err == nil && u.Scheme == "http" && IsLocalHost(u.Hostname()) {
		upURL, rt, local = target, e.lt, true
	}

	if strings.EqualFold(r.Header.Get("Upgrade"), "websocket") {
		e.forwardWS(w, r, upURL)
		return
	}

	out, err := http.NewRequestWithContext(r.Context(), r.Method, upURL, r.Body)
	if err != nil {
		http.Error(w, e.pageErr(host, err), 502)
		return
	}
	out.Header = r.Header.Clone()
	stripHop(out.Header)
	scrub(out.Header)
	out.ContentLength = r.ContentLength
	if !local {
		out.Host = e.workerHost
		out.Header.Set("X-Original-Host", host)
	}

	t0 := time.Now()
	if r.ContentLength == 0 {
		out.Body = http.NoBody // lets a failed HTTP/3 GET be retried over HTTP/2
	}
	var resp *http.Response
	if local {
		resp, err = rt.RoundTrip(out)
	} else {
		resp, err = e.workerRoundTrip(out)
	}
	if err != nil {
		logf("COMPAT %-7s %s%s FAIL %v (%dms)", r.Method, host, shortPath(r.URL.Path), err, ms(t0))
		http.Error(w, e.pageErr(host, err), 502)
		return
	}
	defer resp.Body.Close()
	var sentBytes int64
	defer func() {
		extra := ""
		if code := resp.Header.Get("X-Proxy-Error"); code != "" {
			extra = "  worker-error=" + code
		}
		logf("COMPAT %-7s %s%s -> %d %s %s (%dms)%s", r.Method, host, shortPath(r.URL.Path), resp.StatusCode, resp.Proto, human(sentBytes), ms(t0), extra)
	}()
	stripHop(resp.Header)
	for k, v := range resp.Header { // Location, Set-Cookie... kept as is
		w.Header()[k] = v
	}
	// Responses that declare no caching: WebView may cache heuristically and return stale data to
	// SPA fetch/XHR calls. no-cache = still cached but always revalidated (ETag/Last-Modified -> cheap 304).
	if w.Header().Get("Cache-Control") == "" && w.Header().Get("Expires") == "" {
		w.Header().Set("Cache-Control", "no-cache")
	}
	w.WriteHeader(resp.StatusCode)
	fl, _ := w.(http.Flusher)
	buf := make([]byte, 32<<10)
	for {
		n, rerr := resp.Body.Read(buf)
		if n > 0 {
			if _, werr := w.Write(buf[:n]); werr != nil {
				return
			}
			sentBytes += int64(n)
			if fl != nil {
				fl.Flush()
			}
		}
		if rerr != nil {
			return
		}
	}
}

func (e *core) forwardWS(w http.ResponseWriter, r *http.Request, upURL string) {
	hj, ok := w.(http.Hijacker)
	if !ok {
		http.Error(w, "no hijack", 500)
		return
	}
	up, err := e.dialWorker(r.Context(), []string{"http/1.1"}) // WebSocket needs h1
	if err != nil {
		http.Error(w, e.pageErr(r.Host, err), 502)
		return
	}
	out, _ := http.NewRequest(r.Method, upURL, nil)
	out.Header = r.Header.Clone() // keep Upgrade, Connection, Sec-WebSocket-*, Origin
	scrub(out.Header)
	out.Host = e.workerHost
	if err := out.Write(up); err != nil {
		up.Close()
		http.Error(w, e.pageErr(r.Host, err), 502)
		return
	}
	ubr := bufio.NewReader(up)
	resp, err := http.ReadResponse(ubr, out)
	if err != nil {
		up.Close()
		http.Error(w, e.pageErr(r.Host, err), 502)
		return
	}
	logf("COMPAT WS      %s -> %d", r.Host, resp.StatusCode)
	cc, cbuf, err := hj.Hijack()
	if err != nil {
		up.Close()
		return
	}
	resp.Write(cbuf) // 101 Switching Protocols (or an error)
	cbuf.Flush()
	if resp.StatusCode != 101 {
		cc.Close()
		up.Close()
		return
	}
	go func() { io.Copy(up, cbuf); up.Close() }()
	io.Copy(cc, ubr)
	cc.Close()
}

func (e *core) pageErr(host string, err error) string {
	// Don't leak the Worker URL in the error page
	m := strings.ReplaceAll(err.Error(), e.workerHost, "Magic Browser")
	return "Magic Browser: cannot load " + host + "\n" + m
}

var _ = context.Background

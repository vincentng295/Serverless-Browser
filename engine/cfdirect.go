package engine

import (
	"bufio"
	"context"
	"crypto/tls"
	"encoding/base64"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"strings"
	"sync/atomic"
	"time"
)

// Blind mode cannot reach Cloudflare-hosted sites through the Worker (Workers refuse sockets to Cloudflare IPs).
// For those sites the engine skips the Worker: it terminates the browser's TLS locally (local CA) and connects
// straight to the pinned Cloudflare IP with TLS 1.3 + ECH, using the ECH config the site itself publishes.
// The ISP only sees the pinned IP and the ECH public name. Sites without ECH are still reached (plain TCP splice to the
// pinned IP, browser TLS untouched) but their name is visible, so the app flags the padlock with a warning.

// https://www.cloudflare.com/ips/
var cfNets = mustCIDRs(
	"173.245.48.0/20", "103.21.244.0/22", "103.22.200.0/22", "103.31.4.0/22", "141.101.64.0/18",
	"108.162.192.0/18", "190.93.240.0/20", "188.114.96.0/20", "197.234.240.0/22", "198.41.128.0/17",
	"162.158.0.0/15", "104.16.0.0/13", "104.24.0.0/14", "172.64.0.0/13", "131.0.72.0/22",
	"2400:cb00::/32", "2606:4700::/32", "2803:f800::/32", "2405:b500::/32", "2405:8100::/32",
	"2a06:98c0::/29", "2c0f:f248::/32",
)

func mustCIDRs(l ...string) []*net.IPNet {
	out := make([]*net.IPNet, 0, len(l))
	for _, s := range l {
		_, n, err := net.ParseCIDR(s)
		if err != nil {
			panic(err)
		}
		out = append(out, n)
	}
	return out
}

func isCF(ip net.IP) bool {
	for _, n := range cfNets {
		if n.Contains(ip) {
			return true
		}
	}
	return false
}

// cfInfo is the cached DNS verdict for one host. Treated as immutable once stored.
type cfInfo struct {
	cf  bool
	ech []byte // ECHConfigList from the host's HTTPS RR (nil = none)
	exp time.Time
}

func cfKey(host string) string { return strings.ToLower(strings.TrimSuffix(host, ".")) }

func (e *core) newDoHClient() *http.Client {
	tr := &http.Transport{
		DialContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
			return e.dialForced(ctx, "443")
		},
		TLSClientConfig:     &tls.Config{ServerName: "dns.cloudflare.com", MinVersion: tls.VersionTLS12},
		MaxIdleConnsPerHost: 4,
		IdleConnTimeout:     60 * time.Second,
	}
	return &http.Client{Transport: tr, Timeout: 10 * time.Second}
}

// dohRaw asks dns.cloudflare.com (reached through the pinned IP) for any record type.
func (e *core) dohRaw(ctx context.Context, name string, qtype uint16) ([]byte, error) {
	u := "https://dns.cloudflare.com/dns-query?dns=" + base64.RawURLEncoding.EncodeToString(buildDNSQuery(name, qtype))
	req, err := http.NewRequestWithContext(ctx, "GET", u, nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Accept", "application/dns-message")
	resp, err := e.dohc.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != 200 {
		return nil, fmt.Errorf("DoH HTTP %d", resp.StatusCode)
	}
	return io.ReadAll(io.LimitReader(resp.Body, 64<<10))
}

// parseAddrs returns the A / AAAA addresses of a DNS answer.
func parseAddrs(m []byte) []net.IP {
	if len(m) < 12 {
		return nil
	}
	qd, an := int(binary.BigEndian.Uint16(m[4:])), int(binary.BigEndian.Uint16(m[6:]))
	p := 12
	var err error
	for i := 0; i < qd; i++ {
		if p, err = skipName(m, p); err != nil {
			return nil
		}
		p += 4
	}
	var ips []net.IP
	for i := 0; i < an; i++ {
		if p, err = skipName(m, p); err != nil || p+10 > len(m) {
			break
		}
		typ := binary.BigEndian.Uint16(m[p:])
		rl := int(binary.BigEndian.Uint16(m[p+8:]))
		p += 10
		if p+rl > len(m) {
			break
		}
		rd := m[p : p+rl]
		p += rl
		if (typ == 1 && rl == 4) || (typ == 28 && rl == 16) {
			ips = append(ips, append(net.IP(nil), rd...))
		}
	}
	return ips
}

// classify tells whether host is served from Cloudflare IPs and, if so, fetches its ECH config. Cached 5 min.
func (e *core) classify(ctx context.Context, host string) (*cfInfo, error) {
	key := cfKey(host)
	if ip := net.ParseIP(key); ip != nil {
		return &cfInfo{cf: isCF(ip)}, nil
	}
	e.cfMu.Lock()
	if c := e.cfCache[key]; c != nil && time.Now().Before(c.exp) {
		e.cfMu.Unlock()
		return c, nil
	}
	e.cfMu.Unlock()

	type res struct {
		m   []byte
		err error
	}
	ask := func(t uint16) <-chan res {
		ch := make(chan res, 1)
		go func() {
			m, err := e.dohRaw(ctx, key, t)
			ch <- res{m, err}
		}()
		return ch
	}
	a, aaaa, https := ask(1), ask(28), ask(65)
	ra, r6, rh := <-a, <-aaaa, <-https
	if ra.err != nil && r6.err != nil {
		return nil, ra.err
	}
	info := &cfInfo{exp: time.Now().Add(5 * time.Minute)}
	for _, r := range []res{ra, r6} {
		if r.err != nil {
			continue
		}
		for _, ip := range parseAddrs(r.m) {
			if isCF(ip) {
				info.cf = true
			}
		}
	}
	if info.cf {
		if rh.err == nil {
			if cfg, _, err := parseHTTPSRR(rh.m); err == nil {
				info.ech = cfg
			}
		}
		if len(info.ech) == 0 {
			// The site publishes no ECH: borrow Cloudflare's shared config, if the edge accepts it for this host.
			info.ech = e.borrowECH(ctx, key)
		}
	}
	e.cfMu.Lock()
	if len(e.cfCache) > 2000 {
		e.cfCache = map[string]*cfInfo{}
	}
	e.cfCache[key] = info
	e.cfMu.Unlock()
	return info, nil
}

// echDonor is a Cloudflare host whose HTTPS RR always carries the shared ECHConfigList.
const echDonor = "crypto.cloudflare.com"

// donorECH returns the ECHConfigList of echDonor, cached for its DNS TTL (1 min .. 1 h).
func (e *core) donorECH(ctx context.Context) ([]byte, error) {
	e.donorMu.Lock()
	defer e.donorMu.Unlock()
	if len(e.donor) > 0 && time.Now().Before(e.donorExp) {
		return e.donor, nil
	}
	m, err := e.dohRaw(ctx, echDonor, 65)
	if err != nil {
		return nil, err
	}
	cfg, ttl, err := parseHTTPSRR(m)
	if err != nil {
		return nil, err
	}
	e.donor, e.donorExp = cfg, time.Now().Add(min(max(ttl, time.Minute), time.Hour))
	return cfg, nil
}

// borrowECH test-handshakes host with the donor's config. It returns the config that was accepted, or nil so that
// the caller keeps the no-ECH behaviour instead of breaking a site that is reachable today.
func (e *core) borrowECH(ctx context.Context, host string) []byte {
	cfg, err := e.donorECH(ctx)
	if err != nil {
		logf("ECH fallback for %s: cannot get config of %s: %v", host, echDonor, err)
		return nil
	}
	ctx, cancel := context.WithTimeout(ctx, 10*time.Second)
	defer cancel()
	for attempt := 0; attempt < 2; attempt++ {
		raw, err := e.dialForced(ctx, "443")
		if err != nil {
			logf("ECH fallback for %s: %v", host, err)
			return nil
		}
		c := tls.Client(raw, &tls.Config{
			ServerName:                     host,
			MinVersion:                     tls.VersionTLS13,
			EncryptedClientHelloConfigList: cfg,
		})
		err = c.HandshakeContext(ctx)
		accepted := err == nil && c.ConnectionState().ECHAccepted
		raw.Close()
		if accepted {
			logf("ECH fallback for %s: accepted with config of %s", host, echDonor)
			return cfg
		}
		var rej *tls.ECHRejectionError
		if errors.As(err, &rej) && len(rej.RetryConfigList) > 0 {
			cfg = rej.RetryConfigList
			continue
		}
		logf("ECH fallback for %s: not accepted: %v", host, err)
		break
	}
	return nil
}

// dialECHHost: TCP to the pinned IP, TLS 1.3 + ECH with the site's own config (inner SNI = host).
func (e *core) dialECHHost(ctx context.Context, host string, protos []string) (net.Conn, error) {
	for attempt := 0; attempt < 2; attempt++ {
		info, err := e.classify(ctx, host)
		if err != nil {
			return nil, err
		}
		if len(info.ech) == 0 {
			return nil, fmt.Errorf("%s is behind Cloudflare but publishes no ECH config (refused: its name would leak)", host)
		}
		raw, err := e.dialForced(ctx, "443")
		if err != nil {
			return nil, err
		}
		c := tls.Client(raw, &tls.Config{
			ServerName:                     host,
			MinVersion:                     tls.VersionTLS13,
			NextProtos:                     protos,
			EncryptedClientHelloConfigList: info.ech,
		})
		err = c.HandshakeContext(ctx)
		if err == nil {
			if !c.ConnectionState().ECHAccepted {
				raw.Close()
				return nil, errors.New("ECH not accepted by " + host)
			}
			return c, nil
		}
		raw.Close()
		var rej *tls.ECHRejectionError
		if errors.As(err, &rej) && attempt == 0 && len(rej.RetryConfigList) > 0 {
			e.cfMu.Lock()
			e.cfCache[cfKey(host)] = &cfInfo{cf: true, ech: rej.RetryConfigList, exp: time.Now().Add(10 * time.Minute)}
			e.cfMu.Unlock()
			continue
		}
		return nil, fmt.Errorf("ECH handshake with %s failed: %w", host, err)
	}
	return nil, errors.New("ECH retry failed")
}

// HostNoECH reports whether host is a Cloudflare site that publishes no ECH and is therefore reached directly
// with its name visible to the network. The app shows a warning on the padlock for such pages.
func HostNoECH(host string) bool {
	e := cur
	if e == nil {
		return false
	}
	e.cfMu.Lock()
	defer e.cfMu.Unlock()
	c := e.cfCache[cfKey(host)]
	return c != nil && c.cf && len(c.ech) == 0
}

// serveCFRaw: Cloudflare site without ECH. A plain TCP splice to the pinned Cloudflare IP: the browser keeps its own
// end-to-end TLS (real certificate, no local CA) and Cloudflare routes by SNI, so any Cloudflare IP works.
// The SNI is visible to the network: the app marks these pages with a warning on the padlock.
func (e *core) serveCFRaw(c net.Conn, br io.Reader, hostport string) {
	t0 := time.Now()
	up, err := e.dialForced(context.Background(), "443")
	if err != nil {
		logf("DIRECT CONNECT %s FAIL %v (%dms)", hostport, err, ms(t0))
		msg := e.pageErr(hostport, err)
		fmt.Fprintf(c, "HTTP/1.1 502 Bad Gateway\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: %d\r\nConnection: close\r\n\r\n%s", len(msg), msg)
		return
	}
	defer up.Close()
	logf("DIRECT CONNECT %s Cloudflare site WITHOUT ECH -> pinned IP (site name visible to the network)", hostport)
	c.Write([]byte("HTTP/1.1 200 Connection Established\r\n\r\n"))
	sent, recv := &counter{w: up}, &counter{w: c}
	done := make(chan struct{}, 2)
	go func() { io.Copy(sent, br); done <- struct{}{} }()
	go func() { io.Copy(recv, up); done <- struct{}{} }()
	<-done
	logf("DIRECT CONNECT %s (no ECH) closed up=%s down=%s total=%dms", hostport,
		human(atomic.LoadInt64(&sent.n)), human(atomic.LoadInt64(&recv.n)), ms(t0))
}

// serveCFDirect handles a Blind-mode CONNECT to a Cloudflare-hosted site on :443.
func (e *core) serveCFDirect(c net.Conn, br io.Reader, hostport, host string, info *cfInfo) {
	if len(info.ech) == 0 {
		e.serveCFRaw(c, br, hostport)
		return
	}
	logf("DIRECT CONNECT %s Cloudflare site -> pinned IP + ECH (Worker bypassed)", hostport)
	c.Write([]byte("HTTP/1.1 200 Connection Established\r\n\r\n"))
	tc := tls.Server(c, &tls.Config{
		NextProtos: []string{"http/1.1"},
		GetCertificate: func(h *tls.ClientHelloInfo) (*tls.Certificate, error) {
			n := h.ServerName
			if n == "" {
				n = host
			}
			return e.ca.leaf(n)
		},
	})
	if err := tc.Handshake(); err != nil {
		return
	}
	ln := &oneShot{c: tc, done: make(chan struct{})}
	srv := &http.Server{Handler: http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		e.forwardDirect(w, r, hostport)
	})}
	srv.Serve(ln)
}

func (e *core) forwardDirect(w http.ResponseWriter, r *http.Request, hostport string) {
	host := r.Host
	if host == "" {
		host = hostport
	}
	if strings.EqualFold(r.Header.Get("Upgrade"), "websocket") {
		e.forwardDirectWS(w, r, hostport, host)
		return
	}
	out, err := http.NewRequestWithContext(r.Context(), r.Method, "https://"+hostport+r.URL.RequestURI(), r.Body)
	if err != nil {
		http.Error(w, e.pageErr(host, err), 502)
		return
	}
	out.Header = r.Header.Clone()
	stripHop(out.Header)
	scrub(out.Header)
	out.ContentLength = r.ContentLength
	out.Host = host

	t0 := time.Now()
	resp, err := e.dt.RoundTrip(out)
	if err != nil {
		logf("DIRECT %-7s %s%s FAIL %v (%dms)", r.Method, host, shortPath(r.URL.Path), err, ms(t0))
		http.Error(w, e.pageErr(host, err), 502)
		return
	}
	defer resp.Body.Close()
	var sentBytes int64
	defer func() {
		logf("DIRECT %-7s %s%s -> %d %s (%dms)", r.Method, host, shortPath(r.URL.Path), resp.StatusCode, human(sentBytes), ms(t0))
	}()
	stripHop(resp.Header)
	for k, v := range resp.Header {
		w.Header()[k] = v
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

func (e *core) forwardDirectWS(w http.ResponseWriter, r *http.Request, hostport, host string) {
	hj, ok := w.(http.Hijacker)
	if !ok {
		http.Error(w, "no hijack", 500)
		return
	}
	dialHost := hostport
	if h, _, err := net.SplitHostPort(hostport); err == nil {
		dialHost = h
	}
	up, err := e.dialECHHost(r.Context(), dialHost, []string{"http/1.1"}) // WebSocket needs h1
	if err != nil {
		http.Error(w, e.pageErr(host, err), 502)
		return
	}
	out, _ := http.NewRequest(r.Method, "https://"+hostport+r.URL.RequestURI(), nil)
	out.Header = r.Header.Clone() // keep Upgrade, Connection, Sec-WebSocket-*, Origin
	scrub(out.Header)
	out.Host = host
	if err := out.Write(up); err != nil {
		up.Close()
		http.Error(w, e.pageErr(host, err), 502)
		return
	}
	ubr := bufio.NewReader(up)
	resp, err := http.ReadResponse(ubr, out)
	if err != nil {
		up.Close()
		http.Error(w, e.pageErr(host, err), 502)
		return
	}
	logf("DIRECT WS      %s -> %d", host, resp.StatusCode)
	cc, cbuf, err := hj.Hijack()
	if err != nil {
		up.Close()
		return
	}
	resp.Write(cbuf)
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

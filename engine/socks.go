package engine

import (
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"strconv"
	"sync/atomic"
	"time"
)

// VPN Mode: a SOCKS5 inbound for Magic V2Ray (Blind mode only).
//
// Magic V2Ray owns the VpnService. It hijacks DNS with FakeDNS and sniffs the TLS/HTTP header (routeOnly off), so the
// SOCKS5 request that reaches this file carries the real *domain name*, not a fake IP. Each CONNECT is then routed like
// a Blind-mode browser tunnel, with one difference: the app is not our browser, so we never terminate its TLS.
//
//	site behind Cloudflare (A/AAAA in Cloudflare ranges, Cloudflare web port) -> raw TCP to the pinned static IP
//	everything else                                                          -> Worker raw TCP relay (WebSocket <-> TCP)
//
// Only CONNECT is served. UDP ASSOCIATE (QUIC, games, VoIP) is refused: the Worker is a TCP relay, so apps fall back to TCP.
// The listener is bound to a random 127.16.0.0/12 address and port, with no authentication (the random address and
// port are the only secret, like the browser's own local proxy).

// Ports on which Cloudflare's proxy serves web traffic. A Cloudflare-hosted name on any other port goes to the Worker.
var cfWebPorts = map[string]bool{
	"80": true, "443": true, "2052": true, "2053": true, "2082": true, "2083": true,
	"2086": true, "2087": true, "2095": true, "2096": true, "8080": true, "8443": true, "8880": true,
}

// StartVPN opens the SOCKS5 inbound and returns the node uri for Magic V2Ray: socks://127.x.y.z:port.
// Needs the engine started in Blind mode. Calling it again returns the same uri.
func StartVPN() (string, error) {
	e := cur
	if e == nil {
		return "", errors.New("engine not started")
	}
	if e.mode != modeBlind {
		return "", errors.New("VPN Mode needs Blind mode (the Worker must be a raw TCP relay): switch Settings > Connection to Blind")
	}
	e.vpnMu.Lock()
	defer e.vpnMu.Unlock()
	if e.vpnLn != nil {
		return e.vpnURI, nil
	}
	ln, host, err := listenLoopback(0)
	if err != nil {
		return "", err
	}
	port := ln.Addr().(*net.TCPAddr).Port
	e.vpnLn = ln
	e.vpnURI = "socks://" + net.JoinHostPort(host, strconv.Itoa(port))
	logf("VPN    SOCKS5 listening on %s", net.JoinHostPort(host, strconv.Itoa(port)))
	go func() {
		defer recoverLog("socks accept loop")
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go e.serveSocks(c)
		}
	}()
	return e.vpnURI, nil
}

// StopVPN closes the SOCKS5 inbound. Connections already open end when Magic V2Ray closes its side.
func StopVPN() {
	if e := cur; e != nil {
		e.stopVPN()
	}
}

// VPNActive reports whether the SOCKS5 inbound is open.
func VPNActive() bool {
	e := cur
	if e == nil {
		return false
	}
	e.vpnMu.Lock()
	defer e.vpnMu.Unlock()
	return e.vpnLn != nil
}

// ProxyPort: the port of the browser's local proxy (pair it with ProxyHost). 0 when the engine is not running.
func ProxyPort() int {
	if cur == nil || cur.ln == nil {
		return 0
	}
	return cur.ln.Addr().(*net.TCPAddr).Port
}

func (e *core) stopVPN() {
	e.vpnMu.Lock()
	defer e.vpnMu.Unlock()
	if e.vpnLn != nil {
		e.vpnLn.Close()
		e.vpnLn, e.vpnURI = nil, ""
		logf("VPN    SOCKS5 stopped")
	}
}

func socksReply(c net.Conn, code byte) {
	c.Write([]byte{5, code, 0, 1, 0, 0, 0, 0, 0, 0})
}

func (e *core) serveSocks(c net.Conn) {
	defer recoverLog("serveSocks")
	defer c.Close()
	c.SetDeadline(time.Now().Add(15 * time.Second))
	host, port, err := socksHandshake(c)
	if err != nil {
		return // the handshake already answered where the protocol asks for it
	}
	c.SetDeadline(time.Time{})
	e.vpnConnect(c, host, port)
}

// socksHandshake: RFC 1928 greeting (no authentication), then the request. Only CONNECT is accepted.
func socksHandshake(c net.Conn) (string, int, error) {
	var h [2]byte
	if _, err := io.ReadFull(c, h[:]); err != nil {
		return "", 0, err
	}
	if h[0] != 5 {
		return "", 0, errors.New("not SOCKS5")
	}
	methods := make([]byte, h[1])
	if _, err := io.ReadFull(c, methods); err != nil {
		return "", 0, err
	}
	found := false
	for _, m := range methods {
		if m == 0x00 {
			found = true
		}
	}
	if !found {
		c.Write([]byte{5, 0xFF})
		return "", 0, errors.New("no acceptable authentication method")
	}
	c.Write([]byte{5, 0x00})
	var rq [4]byte // ver, cmd, rsv, atyp
	if _, err := io.ReadFull(c, rq[:]); err != nil {
		return "", 0, err
	}
	if rq[0] != 5 {
		return "", 0, errors.New("bad request version")
	}
	if rq[1] != 1 {
		socksReply(c, 7) // command not supported (BIND, UDP ASSOCIATE)
		return "", 0, errors.New("only CONNECT is supported")
	}
	var host string
	switch rq[3] {
	case 1:
		var b [4]byte
		if _, err := io.ReadFull(c, b[:]); err != nil {
			return "", 0, err
		}
		host = net.IP(b[:]).String()
	case 4:
		var b [16]byte
		if _, err := io.ReadFull(c, b[:]); err != nil {
			return "", 0, err
		}
		host = net.IP(b[:]).String()
	case 3:
		var l [1]byte
		if _, err := io.ReadFull(c, l[:]); err != nil {
			return "", 0, err
		}
		b := make([]byte, l[0])
		if _, err := io.ReadFull(c, b); err != nil {
			return "", 0, err
		}
		host = string(b)
	default:
		socksReply(c, 8) // address type not supported
		return "", 0, errors.New("bad address type")
	}
	var pb [2]byte
	if _, err := io.ReadFull(c, pb[:]); err != nil {
		return "", 0, err
	}
	return host, int(pb[0])<<8 | int(pb[1]), nil
}

// publicIP: only globally routable unicast addresses may leave the phone (the Worker could not reach the others anyway).
func publicIP(ip net.IP) bool {
	if !ip.IsGlobalUnicast() || ip.IsPrivate() {
		return false
	}
	if v4 := ip.To4(); v4 != nil && v4[0] == 100 && v4[1]&0xC0 == 64 { // 100.64.0.0/10 carrier-grade NAT
		return false
	}
	return true
}

// socksCode maps a failure to the RFC 1928 reply code.
func socksCode(err error) byte {
	var te *tunnelErr
	if errors.As(err, &te) {
		switch te.code {
		case "target_not_allowed", "forbidden":
			return 2 // connection not allowed by ruleset
		case "connect_timeout":
			return 6 // TTL expired
		case "connect_failed":
			return 4 // host unreachable
		}
	}
	return 1
}

// vpnDial picks the route for one CONNECT and opens it.
func (e *core) vpnDial(host string, port int) (net.Conn, string, error) {
	ps := strconv.Itoa(port)
	direct := func(addr string) (net.Conn, error) {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		return (&net.Dialer{}).DialContext(ctx, "tcp", addr)
	}
	viaWorker := func() (net.Conn, string, error) {
		ctx, cancel := context.WithTimeout(context.Background(), 25*time.Second)
		defer cancel()
		w, err := e.openTunnel(ctx, host, ps)
		if err != nil {
			return nil, "", err
		}
		return w, "worker", nil
	}

	if IsLocalHost(host) {
		ctx, cancel := context.WithTimeout(context.Background(), 10*time.Second)
		defer cancel()
		c, err := e.dialLocal(ctx, net.JoinHostPort(host, ps))
		return c, "lan", err
	}

	if ip := net.ParseIP(host); ip != nil {
		if !publicIP(ip) {
			return nil, "", &tunnelErr{status: 403, code: "forbidden", msg: "private, loopback or link-local address"}
		}
		if isCF(ip) { // a Cloudflare address itself: the Worker is not allowed to dial it
			c, err := direct(net.JoinHostPort(ip.String(), ps))
			return c, "direct", err
		}
		return viaWorker()
	}

	if host == "" {
		return nil, "", &tunnelErr{status: 403, code: "forbidden", msg: "empty host"}
	}
	if cfWebPorts[ps] {
		cctx, ccancel := context.WithTimeout(context.Background(), 8*time.Second)
		info, cerr := e.classify(cctx, host)
		ccancel()
		if cerr != nil {
			logf("VPN    %s DNS check failed (%v), using the Worker", net.JoinHostPort(host, ps), cerr)
		} else if info.cf {
			// Cloudflare routes by SNI / Host, so any Cloudflare IP serves any Cloudflare site: use the pinned static IP.
			fctx, fcancel := context.WithTimeout(context.Background(), 10*time.Second)
			fip, ferr := e.forcedAddr(fctx)
			fcancel()
			if ferr != nil {
				return nil, "cloudflare", ferr
			}
			c, err := direct(net.JoinHostPort(fip, ps))
			return c, "cloudflare", err
		}
	}
	return viaWorker()
}

func (e *core) vpnConnect(c net.Conn, host string, port int) {
	host = cfKey(host)
	target := net.JoinHostPort(host, strconv.Itoa(port))
	t0 := time.Now()
	up, route, err := e.vpnDial(host, port)
	if err != nil {
		logf("VPN    %s FAIL %v (%dms)", target, err, ms(t0))
		socksReply(c, socksCode(err))
		return
	}
	defer up.Close()
	tOpen := time.Now()
	note := ""
	if route == "cloudflare" {
		note = " -> pinned IP (Worker bypassed; the site name is visible unless the app uses ECH itself)"
	}
	logf("VPN    %s via %s open (%dms)%s", target, route, tOpen.Sub(t0).Milliseconds(), note)
	socksReply(c, 0)

	sent, recv := &counter{w: up}, &counter{w: c}
	done := make(chan int, 2)
	go func() { io.Copy(sent, c); done <- 0 }() // app -> destination
	go func() { io.Copy(recv, up); done <- 1 }() // destination -> app
	if <-done == 0 {
		// The app finished sending. Keep reading the answer: half-close a TCP socket, give the Worker tunnel a moment.
		if cw, ok := up.(interface{ CloseWrite() error }); ok {
			cw.CloseWrite()
			<-done
		} else {
			select {
			case <-done:
			case <-time.After(3 * time.Second):
			}
		}
	}

	ttfb := "none"
	if f := atomic.LoadInt64(&recv.first); f != 0 {
		ttfb = fmt.Sprintf("%dms", (f-tOpen.UnixNano())/1e6)
	}
	logf("VPN    %s closed up=%s down=%s ttfb=%s total=%dms", target,
		human(atomic.LoadInt64(&sent.n)), human(atomic.LoadInt64(&recv.n)), ttfb, ms(t0))
}

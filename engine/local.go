package engine

import (
	"context"
	"io"
	"net"
	"net/netip"
	"strings"
	"time"
)

// LAN bypass: loopback / private addresses and local-only names are dialed straight from the phone,
// never through the Worker. Public names that merely resolve to a private address are NOT bypassed.

// Keep in sync with addLanBypass in MainActivity.kt.
var localSuffixes = []string{".localhost", ".local", ".lan", ".home.arpa", ".internal", ".home", ".localdomain", ".intranet", ".corp"}

var cgnat = netip.MustParsePrefix("100.64.0.0/10")

// IsLocalHost reports whether host (no port) stays on the local network.
func IsLocalHost(host string) bool {
	h := strings.TrimSuffix(strings.ToLower(strings.Trim(host, "[]")), ".")
	if h == "" {
		return false
	}
	bare, _, _ := strings.Cut(h, "%") // IPv6 zone
	if ip, err := netip.ParseAddr(bare); err == nil {
		ip = ip.Unmap()
		return ip.IsLoopback() || ip.IsPrivate() || ip.IsLinkLocalUnicast() || cgnat.Contains(ip)
	}
	if !strings.Contains(h, ".") { // single label: "localhost", "router", "nas"
		return true
	}
	for _, s := range localSuffixes {
		if strings.HasSuffix(h, s) {
			return true
		}
	}
	return false
}

// dialLocal connects directly, refusing the engine's own proxy listener (it would loop).
func (e *core) dialLocal(ctx context.Context, addr string) (net.Conn, error) {
	c, err := (&net.Dialer{Timeout: 10 * time.Second}).DialContext(ctx, "tcp", addr)
	if err != nil {
		return nil, err
	}
	if e.ln != nil && c.RemoteAddr().String() == e.ln.Addr().String() {
		c.Close()
		return nil, net.ErrClosed
	}
	return c, nil
}

// spliceLocal: CONNECT to a LAN destination, end to end (no local CA, no Worker).
func (e *core) spliceLocal(c net.Conn, br io.Reader, target string) {
	defer c.Close()
	up, err := e.dialLocal(context.Background(), target)
	if err != nil {
		logf("LAN    CONNECT %s FAIL %v", target, err)
		io.WriteString(c, "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
		return
	}
	defer up.Close()
	logf("LAN    CONNECT %s direct", target)
	io.WriteString(c, "HTTP/1.1 200 Connection Established\r\n\r\n")
	done := make(chan struct{}, 2)
	go func() { io.Copy(up, br); done <- struct{}{} }()
	go func() { io.Copy(c, up); done <- struct{}{} }()
	<-done
}

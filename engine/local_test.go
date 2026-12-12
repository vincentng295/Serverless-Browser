package engine

import (
	"bufio"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strconv"
	"testing"
)

func TestIsLocalHost(t *testing.T) {
	for _, h := range []string{"localhost", "127.0.0.1", "[::1]", "::1", "10.1.2.3", "192.168.1.1", "172.31.0.1",
		"169.254.1.1", "100.64.0.1", "fe80::1%wlan0", "fd00::1", "::ffff:192.168.0.1", "nas", "printer.local", "Router.LAN.", "a.home.arpa"} {
		if !IsLocalHost(h) {
			t.Errorf("%q should be local", h)
		}
	}
	for _, h := range []string{"", "8.8.8.8", "172.32.0.1", "2606:4700::1", "example.com", "local.example.com", "evillan.com", "192.168.1.1.nip.io"} {
		if IsLocalHost(h) {
			t.Errorf("%q should not be local", h)
		}
	}
}

// Plain HTTP to a LAN server must be served directly in both modes (there is no Worker in this test).
func TestPlainHTTPLocal(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { io.WriteString(w, "lan "+r.URL.Path) }))
	defer srv.Close()
	for _, mode := range []int{modeCompat, modeBlind} {
		port, err := Start(t.TempDir(), "worker.invalid", "192.0.2.1", 0, mode, "")
		if err != nil {
			t.Fatal(err)
		}
		pu := &url.URL{Scheme: "http", Host: net.JoinHostPort(ProxyHost(), strconv.Itoa(port))}
		for _, p := range []string{"/a", "/b"} {
			c, err := net.Dial("tcp", pu.Host)
			if err != nil {
				t.Fatal(err)
			}
			got := proxyGet(t, c, srv.URL+p)
			if got != "lan "+p {
				t.Errorf("mode %d: got %q", mode, got)
			}
		}
		Stop()
	}
}

func proxyGet(t *testing.T, c net.Conn, u string) string {
	defer c.Close()
	req, _ := http.NewRequest("GET", u, nil)
	if err := req.WriteProxy(c); err != nil {
		t.Fatal(err)
	}
	resp, err := http.ReadResponse(bufio.NewReader(c), req)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	b, _ := io.ReadAll(resp.Body)
	return string(b)
}

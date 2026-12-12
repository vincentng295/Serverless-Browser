// Package engine: local MITM proxy that routes every request through a Cloudflare Worker over TLS 1.3 + ECH, with a forced (pinned) IP.
// Build: gomobile bind -target=android -androidapi 24 -o engine.aar .
package engine

import (
	"context"
	"errors"
	"fmt"
	"math/rand/v2"
	"net"
	"net/http"
	"strconv"
	"sync"
	"sync/atomic"
	"time"
)

const (
	modeCompat = 0 // MITM: local CA decrypts HTTPS, requests are rewritten and sent to the Worker in clear
	modeBlind  = 1 // end-to-end TLS: the Worker is a raw TCP relay and never sees plaintext HTTPS
)

type core struct {
	workerHost, forcedIP, dohIP string
	fmu                         sync.Mutex // guards fip/fexp: the resolved forced host (resolve.go)
	fip                         string
	fexp                        time.Time
	secret                      string
	mode                        int
	host                        string
	dohc                        *http.Client
	dt                          *http.Transport // direct-to-Cloudflare transport (Blind mode, Cloudflare-hosted sites)
	lt                          *http.Transport // direct to the LAN
	cfMu                        sync.Mutex
	cfCache                     map[string]*cfInfo
	ca                          *localCA
	rt                          *http.Transport
	h3                          h3State      // optional HTTP/3 to the Worker (h3.go)
	h3Tunnels                   atomic.Int32 // open Blind tunnels over HTTP/3
	h3NoTunnel                  atomic.Int64 // unix nanos: no HTTP/3 tunnels before this (old worker.js)
	ln                          net.Listener
	mu                          sync.Mutex
	vpnMu                       sync.Mutex // VPN Mode SOCKS5 inbound (socks.go)
	vpnLn                       net.Listener
	vpnURI                      string
	ech                         []byte
	echExp                      time.Time
	donorMu                     sync.Mutex
	donor                       []byte // shared Cloudflare ECHConfigList, for sites that publish none
	donorExp                    time.Time
}

var cur *core

// listenLoopback binds the local proxy to a random 127.x.y.z:port (127.16.0.0/12, ports 1024-65535) and
// retries with a new random pair while the address is taken. port != 0 pins 127.0.0.1:port instead.
func listenLoopback(port int) (net.Listener, string, error) {
	if port != 0 {
		ln, err := net.Listen("tcp", "127.0.0.1:"+strconv.Itoa(port))
		return ln, "127.0.0.1", err
	}
	var lastErr error
	for i := 0; i < 64; i++ {
		host := fmt.Sprintf("127.%d.%d.%d", 16+rand.IntN(16), rand.IntN(256), 1+rand.IntN(254))
		ln, err := net.Listen("tcp", net.JoinHostPort(host, strconv.Itoa(1024+rand.IntN(65536-1024))))
		if err == nil {
			return ln, host, nil
		}
		lastErr = err
	}
	return nil, "", fmt.Errorf("no free loopback address after 64 tries: %w", lastErr)
}

// ProxyHost: the loopback IP the proxy listens on (pair it with the port returned by Start).
func ProxyHost() string {
	if cur == nil {
		return "127.0.0.1"
	}
	return cur.host
}

// Start: dir = the app's private directory; port=0 to pick a random 127.16.0.0/12 address and port (see ProxyHost). Returns the actual port.
// mode: 0 = Compat (MITM rewrite), 1 = Blind (end-to-end TLS through a TCP-relay Worker).
// secret: optional shared key sent to the Worker in Blind mode (empty = none).
func Start(dir, workerHost, forcedIP string, port, mode int, secret string) (int, error) {
	Stop()
	setCrashDir(dir)
	if mode != modeCompat && mode != modeBlind {
		return 0, errors.New("unknown mode")
	}
	// The local CA is used by Compat mode, and by Blind mode for Cloudflare-hosted sites (served directly with ECH).
	ca, err := loadOrCreateCA(dir)
	if err != nil {
		return 0, err
	}
	// DoH shares the Worker's IP, so no additional IP is exposed
	e := &core{workerHost: workerHost, forcedIP: forcedIP, dohIP: forcedIP, ca: ca, mode: mode, secret: secret}
	e.cfCache = map[string]*cfInfo{}
	e.dohc = e.newDoHClient()
	e.dt = &http.Transport{
		ForceAttemptHTTP2:   true,
		MaxIdleConnsPerHost: 16,
		IdleConnTimeout:     90 * time.Second,
		DialTLSContext: func(ctx context.Context, _, addr string) (net.Conn, error) {
			h := addr
			if hh, _, err := net.SplitHostPort(addr); err == nil {
				h = hh
			}
			return e.dialECHHost(ctx, h, []string{"h2", "http/1.1"})
		},
	}
	e.rt = &http.Transport{
		ForceAttemptHTTP2:   true,
		MaxIdleConnsPerHost: 16,
		IdleConnTimeout:     90 * time.Second,
		DialTLSContext: func(ctx context.Context, _, _ string) (net.Conn, error) {
			return e.dialWorker(ctx, []string{"h2", "http/1.1"})
		},
	}
	e.lt = &http.Transport{ // plain HTTP to the LAN: no proxy
		MaxIdleConnsPerHost: 8,
		IdleConnTimeout:     30 * time.Second,
		DialContext: func(ctx context.Context, _, addr string) (net.Conn, error) {
			return e.dialLocal(ctx, addr)
		},
	}
	ln, host, err := listenLoopback(port)
	if err != nil {
		return 0, err
	}
	e.ln, e.host = ln, host
	cur = e
	go func() {
		defer recoverLog("accept loop")
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go e.serveClient(c)
		}
	}()
	return ln.Addr().(*net.TCPAddr).Port, nil
}

func Stop() {
	if cur != nil {
		cur.stopVPN()
		cur.ln.Close()
		cur.rt.CloseIdleConnections()
		cur.h3Close()
		cur.dt.CloseIdleConnections()
		cur.lt.CloseIdleConnections()
		cur.dohc.CloseIdleConnections()
		cur = nil
	}
}

// CACertPEM: the local CA the app trusts inside its WebView (Compat mode, and Cloudflare-hosted sites in Blind mode).
func CACertPEM() string {
	if cur == nil || cur.ca == nil {
		return ""
	}
	return string(cur.ca.certPEM)
}

// Probe: tries an ECH handshake. "" = ECH active; non-empty = error (UI shows ⚠ and blocks).
func Probe() string {
	if cur == nil {
		return errors.New("engine not started").Error()
	}
	ctx, cancel := context.WithTimeout(context.Background(), 15*time.Second)
	defer cancel()
	c, err := cur.dialWorker(ctx, []string{"http/1.1"})
	if err != nil {
		return err.Error()
	}
	st := c.ConnectionState()
	c.Close()
	if !st.ECHAccepted {
		return "ECH not accepted"
	}
	return ""
}

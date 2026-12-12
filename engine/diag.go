package engine

import (
	"bufio"
	"context"
	"crypto/tls"
	"fmt"
	"io"
	"net"
	"net/http"
	"strings"
	"time"
)

// Test target for the tunnel steps: not hosted on Cloudflare, so a failure points at the Worker/tunnel.
const diagHost = "www.wikipedia.org"

// Diagnose walks the Blind-mode path step by step and returns a human-readable report.
// Each step runs only if the previous one passed, so the first ✗ is where things break.
func Diagnose() string {
	e := cur
	if e == nil {
		return "Engine not started."
	}
	ctx, cancel := context.WithTimeout(context.Background(), 60*time.Second)
	defer cancel()

	var sb strings.Builder
	failed := false
	step := func(name string, f func() (string, error)) {
		if failed {
			fmt.Fprintf(&sb, "– %s: skipped\n", name)
			return
		}
		t := time.Now()
		info, err := f()
		if err != nil {
			failed = true
			fmt.Fprintf(&sb, "✗ %s (%dms)\n    %v\n", name, ms(t), err)
			logf("TEST   %s FAIL %v", name, err)
			return
		}
		if info != "" {
			info = "\n    " + info
		}
		fmt.Fprintf(&sb, "✓ %s (%dms)%s\n", name, ms(t), info)
		logf("TEST   %s ok (%dms)", name, ms(t))
	}
	mode := "Compat"
	if e.mode == modeBlind {
		mode = "Blind"
	}
	fmt.Fprintf(&sb, "Mode: %s\nWorker: %s -> %s\n\n", mode, e.workerHost, e.forcedIP)

	step("1. ECH config (DNS over HTTPS)", func() (string, error) {
		cfg, err := e.echConfig(ctx)
		if err != nil {
			return "", err
		}
		return fmt.Sprintf("%d bytes", len(cfg)), nil
	})

	step("2. TLS 1.3 + ECH to Worker", func() (string, error) {
		c, err := e.dialWorker(ctx, []string{"http/1.1"})
		if err != nil {
			return "", err
		}
		c.Close()
		return "ECH accepted", nil
	})

	step("3. Worker /_health (is the new worker.js deployed?)", func() (string, error) {
		c, err := e.dialWorker(ctx, []string{"http/1.1"})
		if err != nil {
			return "", err
		}
		defer c.Close()
		c.SetDeadline(time.Now().Add(15 * time.Second))
		req, _ := http.NewRequest("GET", "https://"+e.workerHost+"/_health", nil)
		req.Host = e.workerHost
		req.Header.Set("User-Agent", "")
		req.Close = true
		if err := req.Write(c); err != nil {
			return "", err
		}
		resp, err := http.ReadResponse(bufio.NewReader(c), req)
		if err != nil {
			return "", err
		}
		body, _ := io.ReadAll(io.LimitReader(resp.Body, 512))
		if resp.StatusCode != 200 || !strings.Contains(string(body), `"ok":true`) {
			return "", fmt.Errorf("HTTP %d %s\n    -> worker.js is outdated or not deployed: paste the latest worker/worker.js and Deploy", resp.StatusCode, clip(string(body), 100))
		}
		return clip(string(body), 140), nil
	})

	if useH3.Load() && !failed {
		// optional: a failure here only means HTTP/2 (Compat) or WebSocket (Blind) is used
		t := time.Now()
		if info, err := e.h3Health(ctx); err != nil {
			fmt.Fprintf(&sb, "! HTTP/3 (QUIC) unavailable, using TCP (%dms)\n    %v\n", ms(t), err)
		} else {
			fmt.Fprintf(&sb, "✓ HTTP/3 (QUIC) (%dms)\n    %s\n", ms(t), info)
		}
	}

	var up net.Conn
	step("4. Open tunnel to "+diagHost+":443", func() (string, error) {
		var err error
		up, err = e.openTunnel(ctx, diagHost, "443")
		if _, ok := up.(*h3Tunnel); ok {
			return "over HTTP/3", err
		}
		return "over WebSocket", err
	})
	if up != nil {
		defer up.Close()
	}

	step("5. TLS + HTTP through the tunnel", func() (string, error) {
		up.SetDeadline(time.Now().Add(20 * time.Second))
		tc := tls.Client(up, &tls.Config{ServerName: diagHost, NextProtos: []string{"http/1.1"}})
		if err := tc.HandshakeContext(ctx); err != nil {
			return "", fmt.Errorf("TLS handshake via tunnel failed: %w", err)
		}
		if _, err := fmt.Fprintf(tc, "HEAD / HTTP/1.1\r\nHost: %s\r\nConnection: close\r\n\r\n", diagHost); err != nil {
			return "", err
		}
		resp, err := http.ReadResponse(bufio.NewReader(tc), nil)
		if err != nil {
			return "", fmt.Errorf("no HTTP answer: %w", err)
		}
		return fmt.Sprintf("end-to-end TLS ok, %s answered HTTP %d", diagHost, resp.StatusCode), nil
	})

	if failed {
		sb.WriteString("\nFirst ✗ is where it breaks. Details are in the Traffic log.")
	} else {
		sb.WriteString("\nAll good: the Blind path works. If a site still fails, check the Traffic log for that host\n(sites behind Cloudflare cannot be reached in Blind mode).")
	}
	return sb.String()
}

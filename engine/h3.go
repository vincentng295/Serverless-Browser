package engine

import (
	"context"
	"crypto/tls"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"sync"
	"sync/atomic"
	"time"

	"github.com/quic-go/quic-go"
	"github.com/quic-go/quic-go/http3"
)

// HTTP/3 to the Worker: Compat mode requests here, Blind mode tunnels in h3tunnel.go.
// Compat mode over HTTP/3 (QUIC) to the Worker, with the same rules as TCP: forced IP, TLS 1.3 + ECH mandatory.
// Carriers often block or throttle UDP, so every failure to connect falls back to HTTP/2 (e.rt) and HTTP/3 is left
// alone for a while. Compat WebSockets always use HTTP/1.1 over TCP.

var useH3 atomic.Bool

// SetHTTP3: try HTTP/3 first (Compat requests and Blind tunnels). Safe to call at any time.
func SetHTTP3(on bool) { useH3.Store(on) }

const (
	h3DialTimeout = 4 * time.Second
	h3RetryAfter  = 3 * time.Minute
)

type h3State struct {
	mu   sync.Mutex
	tr   http3.Transport
	conn *quic.Conn
	cc   *http3.ClientConn
	down time.Time // don't try HTTP/3 before this
}

// h3Client returns the shared HTTP/3 connection to the Worker, dialing it if needed. Requests that arrive during a
// dial wait for it, so a blocked UDP path costs one timeout, not one per request.
func (e *core) h3Client() (*http3.ClientConn, error) {
	s := &e.h3
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.conn != nil && s.conn.Context().Err() == nil {
		return s.cc, nil
	}
	s.conn, s.cc = nil, nil
	if time.Now().Before(s.down) {
		return nil, errors.New("HTTP/3 unavailable")
	}
	// its own context: a cancelled page request must not count as "UDP is blocked"
	ctx, cancel := context.WithTimeout(context.Background(), h3DialTimeout)
	defer cancel()
	conn, err := e.dialH3(ctx)
	if err != nil {
		s.down = time.Now().Add(h3RetryAfter)
		logf("H3     connect FAIL %v -> HTTP/2 for %v", err, h3RetryAfter)
		return nil, err
	}
	s.conn, s.cc = conn, s.tr.NewClientConn(conn)
	logf("H3     connected to the Worker (ECH accepted)")
	return s.cc, nil
}

func (e *core) dialH3(ctx context.Context) (*quic.Conn, error) {
	ech, err := e.echConfig(ctx)
	if err != nil {
		return nil, err
	}
	ip, err := e.forcedAddr(ctx)
	if err != nil {
		return nil, err
	}
	conn, err := quic.DialAddr(ctx, net.JoinHostPort(ip, "443"), &tls.Config{
		ServerName:                     e.workerHost,
		MinVersion:                     tls.VersionTLS13,
		NextProtos:                     []string{http3.NextProtoH3},
		EncryptedClientHelloConfigList: ech,
	}, e.quicConfig())
	if err != nil {
		return nil, err
	}
	if !conn.ConnectionState().TLS.ECHAccepted {
		conn.CloseWithError(0, "")
		return nil, errors.New("ECH not accepted")
	}
	return conn, nil
}

// quicConfig: Blind tunnels can stay silent for minutes (long polling), so that mode pings to keep the connection.
func (e *core) quicConfig() *quic.Config {
	c := &quic.Config{MaxIdleTimeout: 20 * time.Second}
	if e.mode == modeBlind {
		c.KeepAlivePeriod = 8 * time.Second
	}
	return c
}

// h3Fail drops the connection after a failed request.
func (e *core) h3Fail(cc *http3.ClientConn, err error) {
	s := &e.h3
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.cc != cc {
		return // already replaced
	}
	s.conn.CloseWithError(0, "")
	s.conn, s.cc = nil, nil
	s.down = time.Now().Add(h3RetryAfter)
	logf("H3     request FAIL %v -> HTTP/2 for %v", err, h3RetryAfter)
}

func (e *core) h3Close() {
	s := &e.h3
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.conn != nil {
		s.conn.CloseWithError(0, "")
		s.conn, s.cc = nil, nil
	}
}

// replayable: safe to send a second time (no body, no side effects).
func replayable(r *http.Request) bool {
	switch r.Method {
	case http.MethodGet, http.MethodHead, http.MethodOptions:
		return r.Body == nil || r.Body == http.NoBody
	}
	return false
}

// workerRoundTrip sends a Compat request to the Worker: HTTP/3 if enabled and reachable, else HTTP/2 (or 1.1).
// A request that already went out over HTTP/3 and failed is only repeated if it is replayable.
func (e *core) workerRoundTrip(r *http.Request) (*http.Response, error) {
	if !useH3.Load() {
		return e.rt.RoundTrip(r)
	}
	cc, err := e.h3Client()
	if err != nil {
		return e.rt.RoundTrip(r) // nothing was sent: the body is untouched
	}
	// http3 closes the body it is given; hide Close so the original stays usable by the caller
	q := r.Clone(r.Context())
	if q.Body != nil && q.Body != http.NoBody {
		q.Body = io.NopCloser(q.Body)
	}
	resp, err := cc.RoundTrip(q)
	if err == nil {
		return resp, nil
	}
	if r.Context().Err() != nil {
		return nil, err // the browser gave up: says nothing about HTTP/3
	}
	// a stream reset by the server concerns one request only, the connection is fine
	var se *http3.Error
	if !errors.As(err, &se) || !se.Remote {
		e.h3Fail(cc, err)
	}
	if replayable(r) {
		return e.rt.RoundTrip(r)
	}
	return nil, fmt.Errorf("HTTP/3: %w", err)
}

// h3Health: for the connection test, GET /_health over a fresh HTTP/3 connection.
func (e *core) h3Health(ctx context.Context) (string, error) {
	dctx, cancel := context.WithTimeout(ctx, h3DialTimeout+8*time.Second)
	defer cancel()
	conn, err := e.dialH3(dctx)
	if err != nil {
		return "", err
	}
	defer conn.CloseWithError(0, "")
	tr := &http3.Transport{}
	defer tr.Close()
	req, _ := http.NewRequestWithContext(dctx, "GET", "https://"+e.workerHost+"/_health", nil)
	resp, err := tr.NewClientConn(conn).RoundTrip(req)
	if err != nil {
		return "", err
	}
	resp.Body.Close()
	return fmt.Sprintf("HTTP/3 %d", resp.StatusCode), nil
}

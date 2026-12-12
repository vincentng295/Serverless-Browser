package engine

import (
	"context"
	"errors"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"sync"
	"sync/atomic"
	"time"
)

// Blind mode over HTTP/3: each tunnel is one POST stream on the shared QUIC connection (request body = upload,
// response body = download). It is labelled application/grpc because Cloudflare otherwise holds back the response
// until the upload ends; the bytes are not real gRPC. Anything that stops it from opening falls back to WebSocket.

const (
	h3HeaderTimeout = 12 * time.Second // above the Worker's own 10 s connect timeout
	// Every tunnel holds a QUIC stream for its whole life and the server limits how many may be open at once.
	// Past this many, new tunnels use WebSocket instead of waiting for a free stream.
	h3MaxTunnels = 64
)

// openTunnel connects to host:port through the Worker: HTTP/3 if enabled and usable, else WebSocket over TCP.
func (e *core) openTunnel(ctx context.Context, host, port string) (net.Conn, error) {
	if useH3.Load() && time.Now().UnixNano() >= e.h3NoTunnel.Load() {
		if e.h3Tunnels.Add(1) <= h3MaxTunnels {
			t, err := e.dialH3Tunnel(ctx, host, port)
			if err == nil {
				return t, nil // Close releases the slot
			}
			e.h3Tunnels.Add(-1)
			var te *tunnelErr
			if errors.As(err, &te) && te.code != "" && te.code != "upgrade_required" {
				return nil, err // the Worker's own verdict: WebSocket would get the same one
			}
		} else {
			e.h3Tunnels.Add(-1)
		}
	}
	w, err := e.dialTunnel(ctx, host, port)
	if err != nil {
		return nil, err
	}
	return w, nil
}

func (e *core) dialH3Tunnel(ctx context.Context, host, port string) (*h3Tunnel, error) {
	cc, err := e.h3Client()
	if err != nil {
		return nil, err
	}
	q := url.Values{"h": {host}, "p": {port}}
	if e.secret != "" {
		q.Set("k", e.secret)
	}
	// The stream outlives ctx, which only bounds the wait for the response headers.
	sctx, cancel := context.WithCancel(context.Background())
	pr, pw := io.Pipe()
	fail := func(err error) (*h3Tunnel, error) {
		cancel()
		pw.Close()
		return nil, err
	}
	req, err := http.NewRequestWithContext(sctx, http.MethodPost, "https://"+e.workerHost+tunnelPath+"?"+q.Encode(), pr)
	if err != nil {
		return fail(err)
	}
	req.ContentLength = -1
	req.Header.Set("Content-Type", "application/grpc")
	req.Header.Set("Accept-Encoding", "identity")
	req.Header.Set("User-Agent", "") // empty value = header omitted

	stop := context.AfterFunc(ctx, cancel)
	timer := time.AfterFunc(h3HeaderTimeout, cancel)
	resp, err := cc.RoundTrip(req)
	if err != nil {
		stop()
		timer.Stop()
		if ctx.Err() == nil { // not cancelled by the caller: the path or the connection is bad
			e.h3Fail(cc, err)
		}
		return fail(err)
	}
	var hello [1]byte
	if resp.StatusCode == http.StatusOK && resp.Header.Get("X-Tunnel") == "stream" {
		_, err = io.ReadFull(resp.Body, hello[:])
	} else {
		te := &tunnelErr{status: resp.StatusCode, code: resp.Header.Get("X-Proxy-Error")}
		if te.code == "" || te.code == "upgrade_required" { // old worker.js, or something in between refused it
			e.h3NoTunnel.Store(time.Now().Add(h3RetryAfter).UnixNano())
			logf("H3     tunnels unavailable (HTTP %d, redeploy worker.js?) -> WebSocket for %v", resp.StatusCode, h3RetryAfter)
		}
		body, _ := io.ReadAll(io.LimitReader(resp.Body, 1024))
		te.msg = workerMessage(body)
		err = te
	}
	alive := stop()
	alive = timer.Stop() && alive
	if err == nil && !alive {
		err = context.DeadlineExceeded
	}
	if err != nil {
		resp.Body.Close()
		return fail(err)
	}
	return &h3Tunnel{body: resp.Body, pr: pr, pw: pw, cancel: cancel, count: &e.h3Tunnels}, nil
}

// h3Tunnel is one stream as a net.Conn.
type h3Tunnel struct {
	body    io.ReadCloser
	pr      *io.PipeReader
	pw      *io.PipeWriter
	cancel  context.CancelFunc
	count   *atomic.Int32
	once    sync.Once
	dmu     sync.Mutex
	dead    *time.Timer
	expired atomic.Bool
}

func (t *h3Tunnel) Read(p []byte) (int, error) {
	n, err := t.body.Read(p)
	if err != nil && t.expired.Load() {
		err = os.ErrDeadlineExceeded
	}
	return n, err
}

func (t *h3Tunnel) Write(p []byte) (int, error) { return t.pw.Write(p) }

func (t *h3Tunnel) Close() error {
	t.once.Do(func() {
		t.cancel() // resets both directions; the Worker then closes its socket
		t.pr.CloseWithError(io.ErrClosedPipe)
		t.body.Close()
		t.count.Add(-1)
	})
	return nil
}

func (t *h3Tunnel) LocalAddr() net.Addr  { return &net.UDPAddr{} }
func (t *h3Tunnel) RemoteAddr() net.Addr { return &net.UDPAddr{} }

// SetDeadline (used by Diagnose) gives up the whole tunnel when it expires.
func (t *h3Tunnel) SetDeadline(d time.Time) error {
	t.dmu.Lock()
	defer t.dmu.Unlock()
	if t.dead != nil {
		t.dead.Stop()
		t.dead = nil
	}
	if !d.IsZero() {
		t.dead = time.AfterFunc(time.Until(d), func() {
			t.expired.Store(true)
			t.Close()
		})
	}
	return nil
}

func (t *h3Tunnel) SetReadDeadline(d time.Time) error  { return t.SetDeadline(d) }
func (t *h3Tunnel) SetWriteDeadline(d time.Time) error { return t.SetDeadline(d) }

package engine

import (
	"io"
	"net/http"
	"strings"
	"testing"
	"time"
)

type rtFunc func(*http.Request) (*http.Response, error)

func (f rtFunc) RoundTrip(r *http.Request) (*http.Response, error) { return f(r) }

// With HTTP/3 unreachable, the request (body included) must still go out over e.rt.
func TestHTTP3Fallback(t *testing.T) {
	SetHTTP3(true)
	defer SetHTTP3(false)
	var got string
	e := &core{workerHost: "worker.invalid", forcedIP: "127.0.0.1"}
	e.ech, e.echExp = []byte{0, 0}, time.Now().Add(time.Hour) // unusable: the QUIC dial fails
	e.rt = &http.Transport{}
	e.rt.RegisterProtocol("test", rtFunc(func(r *http.Request) (*http.Response, error) {
		b, _ := io.ReadAll(r.Body)
		got = string(b)
		return &http.Response{StatusCode: 200, Body: http.NoBody}, nil
	}))
	r, _ := http.NewRequest("POST", "test://worker.invalid/x", strings.NewReader("hello"))
	if _, err := e.workerRoundTrip(r); err != nil || got != "hello" {
		t.Fatalf("got %q, err %v", got, err)
	}
	if !e.h3.down.After(time.Now()) {
		t.Fatal("HTTP/3 should be paused after a failed dial")
	}
}

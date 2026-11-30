// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

package libtailscale

import (
	"context"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"sync"
	"time"

	"github.com/nhubaotruong/tailmix/controlapi"
	"github.com/nhubaotruong/tailmix/daemon"
	"github.com/nhubaotruong/tailmix/hosttun"
)

// TunnelHost is implemented on the Kotlin side. Establish configures the
// VpnService builder with the given addresses and routes, establishes a new
// interface, and returns its descriptor. The descriptor becomes owned by the
// tunnel: it must not be closed on the Java side.
//
// gomobile only binds []byte slices, so addrs and routes are newline-separated.
type TunnelHost interface {
	Establish(addrs string, routes string) (int, error)
}

// ControlTimeout bounds one control API call. The call runs on the goroutine
// that made it, so a stuck handler must not block the caller forever.
const ControlTimeout = 30 * time.Second

// Tunnel runs the tailmix daemon in this process over a single VpnService
// interface, and answers control API calls in memory.
type Tunnel struct {
	java TunnelHost

	mu      sync.RWMutex
	host    hosttun.Host
	handler http.Handler
	runErr  error

	cancel context.CancelFunc
}

// StartTunnel starts tailmix in this process. fd is the descriptor of an
// already established VpnService interface; the daemon replaces it once it
// knows the addresses and routes the connected profiles need.
func StartTunnel(dataDir, tunName string, fd int, java TunnelHost) (*Tunnel, error) {
	if java == nil {
		return nil, errors.New("tailmix: nil tunnel host")
	}
	if dataDir == "" {
		return nil, errors.New("tailmix: empty data directory")
	}
	if tunName == "" {
		tunName = "tailscale0"
	}
	t := &Tunnel{java: java}
	host, err := hosttun.NewAndroidHost(fd, tunName, log.Printf, t.configure)
	if err != nil {
		return nil, err
	}
	t.host = host

	ctx, cancel := context.WithCancel(context.Background())
	t.cancel = cancel
	args := []string{
		"--state", filepath.Join(dataDir, "tailmix", "state.json"),
		"--socket-dir", filepath.Join(dataDir, "tailmix", "sockets"),
		"--tun-name", tunName,
		"--auto-update=false",
	}
	go func() {
		err := daemon.Run(ctx, args, io.Discard, log.Writer(), daemon.Options{
			Host: host,
			Ready: func(sv *daemon.Supervisor) {
				t.mu.Lock()
				t.handler = controlapi.Handler(sv)
				t.mu.Unlock()
			},
		})
		// A stopped daemon must not answer control calls with a stale handler.
		t.mu.Lock()
		t.handler = nil
		if err != nil {
			t.runErr = err
		}
		t.mu.Unlock()
	}()
	return t, nil
}

// configure is the hosttun configurer: it asks Kotlin for a configured
// interface and retargets the existing descriptor at it.
func (t *Tunnel) configure(cfg hosttun.Config) error {
	addrs := make([]string, 0, len(cfg.LocalAddrs))
	for _, p := range cfg.LocalAddrs {
		addrs = append(addrs, p.String())
	}
	routes := make([]string, 0, len(cfg.Routes))
	for _, r := range cfg.Routes {
		routes = append(routes, r.Destination.String())
	}
	fd, err := t.java.Establish(strings.Join(addrs, "\n"), strings.Join(routes, "\n"))
	if err != nil {
		return fmt.Errorf("tailmix: establishing interface: %w", err)
	}
	t.mu.RLock()
	host := t.host
	t.mu.RUnlock()
	swapper, ok := host.(interface{ SetDescriptor(int) error })
	if !ok {
		return errors.New("tailmix: host cannot swap descriptors")
	}
	return swapper.SetDescriptor(fd)
}

// Control makes one control API call and returns the response body. method is
// an HTTP method and path is a control API route such as "/v1/status".
func (t *Tunnel) Control(method, path, body string) (string, error) {
	t.mu.RLock()
	handler := t.handler
	runErr := t.runErr
	t.mu.RUnlock()
	if handler == nil {
		if runErr != nil {
			return "", fmt.Errorf("tailmix: daemon stopped: %w", runErr)
		}
		return "", errors.New("tailmix: daemon is starting")
	}
	req := httptest.NewRequest(method, path, strings.NewReader(body))
	req.Header.Set("Content-Type", "application/json")
	rec := httptest.NewRecorder()
	done := make(chan struct{})
	go func() {
		defer close(done)
		handler.ServeHTTP(rec, req)
	}()
	select {
	case <-done:
	case <-time.After(ControlTimeout):
		return "", fmt.Errorf("tailmix: %s %s timed out", method, path)
	}
	if rec.Code >= http.StatusBadRequest {
		return rec.Body.String(), fmt.Errorf("tailmix: %s %s: %s", method, path, rec.Body.String())
	}
	return rec.Body.String(), nil
}

// Close stops the daemon. The VpnService interface is left to Android.
func (t *Tunnel) Close() error {
	if t.cancel != nil {
		t.cancel()
	}
	return nil
}

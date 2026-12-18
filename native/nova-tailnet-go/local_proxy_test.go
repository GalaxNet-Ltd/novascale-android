// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0

package novatailnet

import (
	"bufio"
	"context"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net"
	"net/http"
	"strings"
	"testing"
	"time"

	"cc.galaxnet.novascale/native/novatailnet/internal/localproxy"
)

const (
	localSecret   = "local-proxy-fixture-password-only"
	browserSecret = "webview-proxy-fixture-password-only"
)

func proxySocket(t *testing.T, address string) net.Conn {
	t.Helper()
	c, err := net.DialTimeout("tcp", address, 3*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { c.Close() })
	c.SetDeadline(time.Now().Add(3 * time.Second))
	return c
}

func requireClosed(t *testing.T, c net.Conn) {
	t.Helper()
	if _, err := c.Read(make([]byte, 1)); err == nil {
		t.Fatal("connection still open")
	} else if ne, ok := err.(net.Error); ok && ne.Timeout() {
		t.Fatal("timed out waiting for connection close")
	}
}

func TestProxyListenersHaveIndependentAuthentication(t *testing.T) {
	n, err := NewNode(t.TempDir(), "proxy-fixture", "")
	if err != nil {
		t.Fatal(err)
	}
	// Test the exact mobile bindings without starting tsnet. Both requests
	// target loopback so the destination policy always prevents a real dial.
	n.started = true
	defer func() {
		n.started = false
		n.Close()
	}()
	web, err := n.StartWebViewProxy("nova", browserSecret, "browser")
	if err != nil {
		t.Fatal(err)
	}
	local, err := n.StartLocalProxy(0, "nova", localSecret, "external")
	if err != nil {
		t.Fatal(err)
	}
	var a, b struct{ ID, Address string }
	if json.Unmarshal([]byte(web), &a) != nil || json.Unmarshal([]byte(local), &b) != nil ||
		a.ID == "" || b.ID == "" || a.ID == b.ID || a.Address == b.Address ||
		strings.Contains(web, browserSecret) || strings.Contains(local, localSecret) {
		t.Fatal("expected distinct endpoints and IDs without credentials")
	}
	for _, test := range []struct {
		address, password, realm string
		status                   int
	}{
		{a.Address, localSecret, "browser", http.StatusProxyAuthRequired},
		{b.Address, browserSecret, "external", http.StatusProxyAuthRequired},
		{a.Address, browserSecret, "", http.StatusForbidden},
		{b.Address, localSecret, "", http.StatusForbidden},
	} {
		c := proxySocket(t, test.address)
		auth := base64.StdEncoding.EncodeToString([]byte("nova:" + test.password))
		fmt.Fprintf(c, "GET http://127.0.0.1/ HTTP/1.1\r\nHost: 127.0.0.1\r\nProxy-Authorization: Basic %s\r\n\r\n", auth)
		resp, err := http.ReadResponse(bufio.NewReader(c), nil)
		if err != nil {
			t.Fatal(err)
		}
		resp.Body.Close()
		if resp.StatusCode != test.status || (test.realm != "" && resp.Header.Get("Proxy-Authenticate") != `Basic realm="`+test.realm+`"`) {
			t.Fatalf("unexpected authentication response %d", resp.StatusCode)
		}
	}
	// Only the public Local Proxy offers SOCKS5 username/password negotiation.
	browserConn := proxySocket(t, a.Address)
	browserConn.Write([]byte{5, 1, 2})
	requireClosed(t, browserConn)
	localConn := proxySocket(t, b.Address)
	localConn.Write([]byte{5, 1, 2})
	var reply [2]byte
	if _, err := io.ReadFull(localConn, reply[:]); err != nil || reply != [2]byte{5, 2} {
		t.Fatal("external SOCKS5 unavailable", err)
	}
}

type proxyPeer struct{ net.Conn }

func (proxyPeer) RemoteAddr() net.Addr {
	return &net.TCPAddr{IP: net.ParseIP("100.64.0.42"), Port: 443}
}

func echoTunnel(t *testing.T, p *authenticatedProxy, password string) net.Conn {
	t.Helper()
	cfg := localproxy.Config{Username: "nova", Password: password, Realm: "fixture", HTTPOnly: password == browserSecret}
	_, err := p.replace(cfg, func(context.Context, string, string) (net.Conn, error) {
		a, b := net.Pipe()
		go func() { defer b.Close(); io.Copy(b, b) }()
		return proxyPeer{a}, nil
	})
	if err != nil {
		t.Fatal(err)
	}
	c := proxySocket(t, p.server.Address())
	auth := base64.StdEncoding.EncodeToString([]byte("nova:" + password))
	fmt.Fprintf(c, "CONNECT fixture.invalid:443 HTTP/1.1\r\nHost: fixture.invalid:443\r\nProxy-Authorization: Basic %s\r\n\r\n", auth)
	resp, err := http.ReadResponse(bufio.NewReader(c), nil)
	if err != nil || resp.StatusCode != 200 {
		t.Fatal("CONNECT failed", err)
	}
	return c
}

func requireEcho(t *testing.T, c net.Conn) {
	t.Helper()
	if _, err := c.Write([]byte("ping")); err != nil {
		t.Fatal(err)
	}
	b := make([]byte, 4)
	if _, err := io.ReadFull(c, b); err != nil || string(b) != "ping" {
		t.Fatal("tunnel interrupted", err)
	}
}

func TestProxyTunnelLifetimes(t *testing.T) {
	for _, action := range []string{"logout", "close"} {
		t.Run(action, func(t *testing.T) {
			var n Node
			defer n.Close()
			local := echoTunnel(t, &n.localProxy, localSecret)
			web := echoTunnel(t, &n.webViewProxy, browserSecret)
			oldLocalID, oldWebID := n.localProxy.id, n.webViewProxy.id
			n.StopLocalProxy(oldWebID)
			n.StopWebViewProxy(oldLocalID)
			requireEcho(t, local)
			requireEcho(t, web)

			// Rotation replaces only the external listener. A delayed stop
			// carrying the old ID must not touch its replacement.
			replacement := echoTunnel(t, &n.localProxy, localSecret+"-new")
			requireClosed(t, local)
			n.StopLocalProxy(oldLocalID)
			requireEcho(t, replacement)
			requireEcho(t, web)
			n.StopLocalProxy(n.localProxy.id)
			requireClosed(t, replacement)
			requireEcho(t, web)

			local = echoTunnel(t, &n.localProxy, localSecret)
			n.StopWebViewProxy(oldWebID)
			requireClosed(t, web)
			requireEcho(t, local)
			web = echoTunnel(t, &n.webViewProxy, browserSecret)
			n.StopWebViewProxy(oldWebID)
			requireEcho(t, web)

			if action == "logout" {
				if err := n.Logout(); err != nil {
					t.Fatal(err)
				}
			} else if err := n.Close(); err != nil {
				t.Fatal(err)
			}
			requireClosed(t, local)
			requireClosed(t, web)
		})
	}
}

func TestLogoutCancelsBothPendingProxyDials(t *testing.T) {
	var n Node
	defer n.Close()
	waiting := make(chan struct{}, 2)
	canceled := make(chan struct{}, 2)
	dial := func(ctx context.Context, network, address string) (net.Conn, error) {
		waiting <- struct{}{}
		<-ctx.Done()
		canceled <- struct{}{}
		return nil, ctx.Err()
	}
	for proxy, secret := range map[*authenticatedProxy]string{&n.localProxy: localSecret, &n.webViewProxy: browserSecret} {
		_, err := proxy.replace(localproxy.Config{Username: "nova", Password: secret, Realm: "fixture"}, dial)
		if err != nil {
			t.Fatal(err)
		}
		c := proxySocket(t, proxy.server.Address())
		auth := base64.StdEncoding.EncodeToString([]byte("nova:" + secret))
		fmt.Fprintf(c, "GET http://fixture.invalid/ HTTP/1.1\r\nHost: fixture.invalid\r\nProxy-Authorization: Basic %s\r\n\r\n", auth)
	}
	awaitBoth := func(ch <-chan struct{}) {
		t.Helper()
		for range 2 {
			select {
			case <-ch:
			case <-time.After(3 * time.Second):
				t.Fatal("timed out waiting for both proxy dials")
			}
		}
	}
	awaitBoth(waiting)
	if err := n.Logout(); err != nil {
		t.Fatal(err)
	}
	awaitBoth(canceled)
}

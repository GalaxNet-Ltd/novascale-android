// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0

package novatailnet

import (
	"encoding/json"
	"errors"

	"cc.galaxnet.novascale/native/novatailnet/internal/localproxy"
)

// A node holds one of these per consumer, both guarded by Node.mu.
type authenticatedProxy struct {
	server *localproxy.Server
	id     string
}

// StartLocalProxy replaces only the proxy configured for other applications.
func (n *Node) StartLocalProxy(port int, username, password, realm string) (string, error) {
	return n.startAuthenticatedProxy(&n.localProxy, localproxy.Config{
		Port: port, Username: username, Password: password, Realm: realm,
	})
}

func (n *Node) StopLocalProxy(id string) {
	n.stopAuthenticatedProxy(&n.localProxy, id)
}

// StartWebViewProxy always binds an ephemeral HTTP/CONNECT-only listener.
func (n *Node) StartWebViewProxy(username, password, realm string) (string, error) {
	return n.startAuthenticatedProxy(&n.webViewProxy, localproxy.Config{
		HTTPOnly: true, Username: username, Password: password, Realm: realm,
	})
}

func (n *Node) StopWebViewProxy(id string) {
	n.stopAuthenticatedProxy(&n.webViewProxy, id)
}

func (n *Node) startAuthenticatedProxy(proxy *authenticatedProxy, config localproxy.Config) (string, error) {
	// Starting tsnet may suspend long enough for logout to revoke the request.
	n.mu.Lock()
	epoch, loggingOut := n.proxyEpoch, n.loggingOut
	n.mu.Unlock()
	if loggingOut {
		return "", errors.New("logout in progress")
	}
	if err := n.Start(); err != nil {
		return "", err
	}
	n.mu.Lock()
	defer n.mu.Unlock()
	if n.closed || n.proxyEpoch != epoch {
		return "", errors.New("node unavailable")
	}
	return proxy.replace(config, n.server.Dial)
}

func (n *Node) stopAuthenticatedProxy(proxy *authenticatedProxy, id string) {
	n.mu.Lock()
	defer n.mu.Unlock()
	if id != "" && id == proxy.id {
		proxy.close()
	}
}

func (p *authenticatedProxy) replace(config localproxy.Config, dial localproxy.DialFunc) (string, error) {
	p.close()
	id, err := randomConnectionID()
	if err != nil {
		return "", err
	}
	proxy, err := localproxy.Start(config, dial)
	if err != nil {
		return "", err
	}
	p.server, p.id = proxy, id
	// The result is safe to pass across the binding without any credentials.
	out, _ := json.Marshal(struct {
		ID       string `json:"id"`
		Address  string `json:"address"`
		Fallback bool   `json:"fallback"`
	}{id, proxy.Address(), proxy.Fallback})
	return string(out), nil
}

func (p *authenticatedProxy) close() {
	if p.server != nil {
		p.server.Close()
		*p = authenticatedProxy{}
	}
}

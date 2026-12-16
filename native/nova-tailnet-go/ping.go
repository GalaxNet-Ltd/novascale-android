// NovaScale for Android
// Copyright (C) 2026 NovaScale contributors
//
// SPDX-License-Identifier: Apache-2.0

package novatailnet

import (
	"context"
	"encoding/json"
	"errors"
	"net/netip"
	"slices"
	"strings"
	"time"

	"tailscale.com/client/local"
	"tailscale.com/ipn/ipnstate"
	"tailscale.com/tailcfg"
)

const (
	defaultPingTimeout    = 2 * time.Second
	pingStatusTimeout     = 250 * time.Millisecond
	handshakeProbeTimeout = 750 * time.Millisecond
	pingStatusRetryDelay  = 30 * time.Millisecond
)

type pingDocument struct {
	Version            int      `json:"version"`
	IP                 string   `json:"ip"`
	LatencyMillis      *float64 `json:"latencyMillis,omitempty"`
	Failure            string   `json:"failure,omitempty"`
	Path               string   `json:"path,omitempty"`
	DirectEndpoint     string   `json:"directEndpoint,omitempty"`
	RelayRegion        string   `json:"relayRegion,omitempty"`
	PeerRelayEndpoint  string   `json:"peerRelayEndpoint,omitempty"`
	WireGuardHandshake string   `json:"wireGuardHandshake,omitempty"`
}

// PingJSON performs one Tailscale disco ping using the shared tsnet runtime.
// requestID gives Kotlin a narrow cancellation handle while the generated
// gomobile call is blocked.
func (n *Node) PingJSON(requestID, address string, timeoutMillis int64) (string, error) {
	return n.pingJSON(requestID, address, timeoutMillis, nil)
}

// PingPeerJSON is for the user-initiated Ping screen. Its first successful
// discovery may also send one in-tunnel TSMP ping to an idle, verified peer.
// Later rounds and background route measurements never send that probe.
func (n *Node) PingPeerJSON(requestID, address, expectedNodeKeyDigest string, probeHandshake bool, timeoutMillis int64) (string, error) {
	return n.pingJSON(requestID, address, timeoutMillis, &pingPeerOptions{
		expectedDigest: expectedNodeKeyDigest,
		probeHandshake: probeHandshake,
	})
}

type pingPeerOptions struct {
	expectedDigest string
	probeHandshake bool
}

func (n *Node) pingJSON(requestID, address string, timeoutMillis int64, options *pingPeerOptions) (string, error) {
	requestID = strings.TrimSpace(requestID)
	if requestID == "" {
		return "", errors.New("ping request ID must not be empty")
	}
	ip, err := netip.ParseAddr(strings.TrimSpace(address))
	if err != nil {
		return "", errors.New("ping destination must be an IP address")
	}

	timeout := boundedTimeout(timeoutMillis, 30*time.Second)
	if timeout == 0 {
		timeout = defaultPingTimeout
	}
	ctx, cancel := context.WithTimeout(context.Background(), timeout)

	n.mu.Lock()
	if n.closed {
		n.mu.Unlock()
		cancel()
		return "", errors.New("node is closed")
	}
	if !n.started || n.localClient == nil {
		n.mu.Unlock()
		cancel()
		return "", errors.New("tailnet is not started")
	}
	if _, exists := n.pings[requestID]; exists {
		n.mu.Unlock()
		cancel()
		return "", errors.New("ping request ID is already active")
	}
	lc := n.localClient
	n.pings[requestID] = cancel
	n.mu.Unlock()

	defer func() {
		cancel()
		n.mu.Lock()
		delete(n.pings, requestID)
		n.mu.Unlock()
	}()

	unreachable := pingDocument{Version: apiVersion, IP: ip.String(), Failure: "unreachable"}
	if options != nil && options.expectedDigest != "" {
		// A saved selection may no longer own this IP. Check before sending
		// traffic, then verify again when correlating the reply with status.
		if _, mismatch := lookupPingPeer(ctx, lc, ip, "", options.expectedDigest); mismatch {
			return marshalPingDocument(unreachable)
		}
	}
	result, err := lc.Ping(ctx, ip, tailcfg.PingDisco)
	if err != nil {
		if errors.Is(err, context.DeadlineExceeded) || errors.Is(err, context.Canceled) {
			return marshalPingDocument(pingDocument{
				Version: apiVersion,
				IP:      ip.String(),
				Failure: "timeout",
			})
		}
		return "", errors.New("tailnet ping unavailable")
	}
	if result == nil || (result.IP != "" && result.IP != ip.String()) {
		return marshalPingDocument(unreachable)
	}
	document := pingDocumentFromResult(ip.String(), result)
	if document.Failure == "" || (options != nil && document.Path != "") {
		handshake, mismatch := pingHandshake(ctx, lc, ip, result, options)
		if mismatch && options != nil {
			// Discard the route and endpoint too if the peer changed.
			return marshalPingDocument(unreachable)
		}
		document.WireGuardHandshake = handshake
	}
	return marshalPingDocument(document)
}

func pingHandshake(ctx context.Context, lc *local.Client, ip netip.Addr, result *ipnstate.PingResult, options *pingPeerOptions) (handshake string, mismatch bool) {
	var expectedDigest string
	if options != nil {
		expectedDigest = options.expectedDigest
	}
	peer, mismatch := lookupPingPeer(ctx, lc, ip, result.NodeIP, expectedDigest)
	if result.IP == "" || result.Err != "" || (options != nil && expectedDigest == "") {
		return "", mismatch
	}
	recheck := func() (*ipnstate.PeerStatus, bool) {
		select {
		case <-ctx.Done():
			return nil, false
		case <-time.After(pingStatusRetryDelay):
			return lookupPingPeer(ctx, lc, ip, result.NodeIP, expectedDigest)
		}
	}
	// Only the first successful discovery gets a chance to establish the
	// tunnel. Retry one unavailable status, never a contradictory identity.
	if peer == nil && !mismatch && options != nil && options.probeHandshake {
		peer, mismatch = recheck()
	}
	if peer == nil {
		return "", mismatch
	}
	if peer.Protocol == "" && options != nil {
		if options.probeHandshake {
			// Discovery uses magicsock outside the tunnel. A TSMP packet
			// can establish WireGuard. Neither reply proves the protocol.
			probeCtx, stop := context.WithTimeout(ctx, handshakeProbeTimeout)
			_, _ = lc.Ping(probeCtx, ip, tailcfg.PingTSMP)
			stop()
		}
		// WireGuard publishes session transitions asynchronously. Sample
		// once more after a short delay, including during a later rekey.
		peer, mismatch = recheck()
		if peer == nil {
			return "", mismatch
		}
	}
	return currentWireGuardHandshake(peer), false
}

// A failed LocalAPI read loses only the optional diagnostic. A successful
// snapshot that contradicts the selected identity invalidates the sample.
func lookupPingPeer(ctx context.Context, lc *local.Client, ip netip.Addr, nodeIP, expectedDigest string) (peer *ipnstate.PeerStatus, mismatch bool) {
	statusCtx, stop := context.WithTimeout(ctx, pingStatusTimeout)
	defer stop()
	status, err := lc.Status(statusCtx)
	if err != nil || status == nil || statusCtx.Err() != nil {
		return nil, false
	}
	peer = matchingPingPeer(status, ip, nodeIP)
	if peer == nil || (expectedDigest != "" && nodeKeyDigest(peer.PublicKey) != expectedDigest) {
		return nil, true
	}
	return peer, false
}

func matchingPingPeer(status *ipnstate.Status, ip netip.Addr, nodeIP string) *ipnstate.PeerStatus {
	var match *ipnstate.PeerStatus
	for publicKey, peer := range status.Peer {
		if peer == nil || !slices.Contains(peer.TailscaleIPs, ip) {
			continue
		}
		if match != nil || (!peer.PublicKey.IsZero() && publicKey != peer.PublicKey) {
			return nil // Ambiguous ownership.
		}
		match = peer
	}
	// A dual-stack peer may return its other address as NodeIP.
	if match != nil && nodeIP != "" {
		addr, err := netip.ParseAddr(nodeIP)
		if err != nil || !slices.Contains(match.TailscaleIPs, addr) {
			return nil
		}
	}
	return match
}

func currentWireGuardHandshake(peer *ipnstate.PeerStatus) string {
	if peer == nil {
		return ""
	}
	// LastProtocol survives idle sessions. Only Protocol reports a live one.
	switch peer.Protocol {
	case ipnstate.ProtocolWireGuardV1TSPQHybridV1:
		return "hybrid"
	case ipnstate.ProtocolWireGuardV1:
		return "classic"
	default:
		return ""
	}
}

// CancelPing interrupts an active PingJSON call. It is safe to call more than
// once or after the request has already completed.
func (n *Node) CancelPing(requestID string) {
	n.mu.Lock()
	cancel := n.pings[strings.TrimSpace(requestID)]
	delete(n.pings, strings.TrimSpace(requestID))
	n.mu.Unlock()
	if cancel != nil {
		cancel()
	}
}

func pingDocumentFromResult(fallbackIP string, result *ipnstate.PingResult) pingDocument {
	document := pingDocument{
		Version: apiVersion,
		IP:      fallbackIP,
	}
	if result == nil {
		document.Failure = "unreachable"
		return document
	}
	if result.IP != "" {
		document.IP = result.IP
	}
	switch {
	case result.Endpoint != "":
		document.Path = "direct"
		document.DirectEndpoint = result.Endpoint
	case result.PeerRelay != "":
		document.Path = "peer-relay"
		document.PeerRelayEndpoint = result.PeerRelay
	case result.DERPRegionID != 0 || result.DERPRegionCode != "":
		document.Path = "derp"
		document.RelayRegion = strings.ToUpper(strings.TrimSpace(result.DERPRegionCode))
	}
	if strings.TrimSpace(result.Err) != "" {
		document.Failure = classifyPingFailure(result.Err)
		return document
	}
	latencyMillis := result.LatencySeconds * 1000
	document.LatencyMillis = &latencyMillis
	return document
}

func classifyPingFailure(message string) string {
	normalized := strings.ToLower(message)
	if strings.Contains(normalized, "timeout") ||
		strings.Contains(normalized, "timed out") ||
		strings.Contains(normalized, "deadline") {
		return "timeout"
	}
	return "unreachable"
}

func marshalPingDocument(document pingDocument) (string, error) {
	data, err := json.Marshal(document)
	if err != nil {
		return "", errors.New("encode ping result")
	}
	return string(data), nil
}

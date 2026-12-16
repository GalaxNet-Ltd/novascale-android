// SPDX-License-Identifier: Apache-2.0

package novatailnet

import (
	"context"
	"encoding/json"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	"tailscale.com/client/local"
	"tailscale.com/ipn/ipnstate"
	"tailscale.com/tailcfg"
	"tailscale.com/types/key"
)

func TestPingDocumentClassifiesConnectionPaths(t *testing.T) {
	tests := []struct {
		name       string
		result     *ipnstate.PingResult
		wantPath   string
		wantDetail string
	}{
		{
			name:       "direct",
			result:     &ipnstate.PingResult{IP: "100.64.0.2", LatencySeconds: 0.0125, Endpoint: "192.0.2.4:41641"},
			wantPath:   "direct",
			wantDetail: "192.0.2.4:41641",
		},
		{
			name:       "peer relay",
			result:     &ipnstate.PingResult{LatencySeconds: 0.021, PeerRelay: "100.64.0.9:40000:vni:7"},
			wantPath:   "peer-relay",
			wantDetail: "100.64.0.9:40000:vni:7",
		},
		{
			name:       "DERP relay",
			result:     &ipnstate.PingResult{LatencySeconds: 0.074, DERPRegionID: 4, DERPRegionCode: "fra"},
			wantPath:   "derp",
			wantDetail: "FRA",
		},
	}

	for _, test := range tests {
		t.Run(test.name, func(t *testing.T) {
			got := pingDocumentFromResult("100.64.0.2", test.result)
			if got.Path != test.wantPath {
				t.Fatalf("path = %q, want %q", got.Path, test.wantPath)
			}
			detail := got.DirectEndpoint + got.PeerRelayEndpoint + got.RelayRegion
			if detail != test.wantDetail {
				t.Fatalf("detail = %q, want %q", detail, test.wantDetail)
			}
			if got.LatencyMillis == nil {
				t.Fatal("successful ping omitted latency")
			}
		})
	}
}

func TestPingDocumentRedactsFailures(t *testing.T) {
	got := pingDocumentFromResult(
		"100.64.0.2",
		&ipnstate.PingResult{Err: "request timeout while contacting 100.64.0.2"},
	)
	if got.Failure != "timeout" {
		t.Fatalf("failure = %q", got.Failure)
	}
	if got.LatencyMillis != nil {
		t.Fatal("failed ping included latency")
	}
}

func TestCurrentWireGuardHandshake(t *testing.T) {
	v4 := netip.MustParseAddr("100.64.0.2")
	v6 := netip.MustParseAddr("fd7a:115c:a1e0::2")
	other := netip.MustParseAddr("100.64.0.3")
	for _, tc := range []struct {
		name     string
		target   netip.Addr
		nodeIP   string
		protocol string
		want     string
	}{
		{"hybrid", v4, v4.String(), "wg-v1-ts-pqh-v1", "hybrid"},
		{"dual-stack", v6, v4.String(), "wg-v1-ts-pqh-v1", "hybrid"},
		{"classic after hybrid", v4, "", "wg-v1", "classic"},
		{"idle after hybrid", v4, v4.String(), "", ""},
		{"unknown", v4, v4.String(), "wg-v1-ts-pqh-v2", ""},
		{"wrong responder", v4, other.String(), "wg-v1-ts-pqh-v1", ""},
		{"subnet destination", other, v4.String(), "wg-v1-ts-pqh-v1", ""},
	} {
		t.Run(tc.name, func(t *testing.T) {
			status := &ipnstate.Status{Peer: map[key.NodePublic]*ipnstate.PeerStatus{
				{}: {TailscaleIPs: []netip.Addr{v4, v6}, Protocol: tc.protocol, LastProtocol: "wg-v1-ts-pqh-v1"},
			}}
			if got := currentWireGuardHandshake(matchingPingPeer(status, tc.target, tc.nodeIP)); got != tc.want {
				t.Fatalf("handshake = %q, want %q", got, tc.want)
			}
		})
	}
	if currentWireGuardHandshake(nil) != "" {
		t.Fatal("missing status reported a handshake")
	}
	duplicate := &ipnstate.PeerStatus{TailscaleIPs: []netip.Addr{v4}, Protocol: "wg-v1-ts-pqh-v1"}
	status := &ipnstate.Status{Peer: map[key.NodePublic]*ipnstate.PeerStatus{
		key.NewNode().Public(): duplicate,
		key.NewNode().Public(): duplicate,
	}}
	if currentWireGuardHandshake(matchingPingPeer(status, v4, "")) != "" {
		t.Fatal("ambiguous peer reported a handshake")
	}
}

func TestPingJSONReadsCurrentHandshake(t *testing.T) {
	const address = "100.64.0.2"
	for _, tc := range []struct {
		name string
		want string
	}{
		{"success", "hybrid"},
		{"passive idle", ""},
		{"lookup failed", ""},
		{"lookup canceled", ""},
		{"lookup timed out", ""},
		{"ping failed", ""},
	} {
		t.Run(tc.name, func(t *testing.T) {
			node := &Node{started: true, pings: make(map[string]context.CancelFunc)}
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				switch r.URL.Path {
				case "/localapi/v0/ping":
					if r.URL.Query().Get("ip") != address || r.URL.Query().Get("type") != "disco" {
						t.Error("unexpected ping request")
					}
					result := ipnstate.PingResult{IP: address, DERPRegionCode: "fra", LatencySeconds: .015}
					if tc.name == "ping failed" {
						result.Err = "unreachable"
					}
					json.NewEncoder(w).Encode(result)
				case "/localapi/v0/status":
					switch tc.name {
					case "lookup failed":
						http.Error(w, "sensitive status", http.StatusInternalServerError)
					case "lookup canceled", "lookup timed out":
						if tc.name == "lookup canceled" {
							node.CancelPing("test")
						}
						select {
						case <-r.Context().Done():
						case <-time.After(2 * time.Second):
							t.Error("status lookup outlived its budget")
						}
					case "ping failed":
						t.Error("failed ping triggered status request")
					default:
						protocol := "wg-v1-ts-pqh-v1"
						if tc.name == "passive idle" {
							protocol = ""
						}
						json.NewEncoder(w).Encode(ipnstate.Status{Peer: map[key.NodePublic]*ipnstate.PeerStatus{
							key.NewNode().Public(): {
								HostName: "sensitive host", TailscaleIPs: []netip.Addr{netip.MustParseAddr(address)},
								Protocol: protocol, LastProtocol: "wg-v1-ts-pqh-v1",
							},
						}})
					}
				default:
					t.Errorf("unexpected local API path %s", r.URL.Path)
				}
			}))
			defer server.Close()
			node.localClient = &local.Client{Dial: func(ctx context.Context, _, _ string) (net.Conn, error) {
				return (&net.Dialer{}).DialContext(ctx, "tcp", server.Listener.Addr().String())
			}}
			raw, err := node.PingJSON("test", address, 5_000)
			if err != nil {
				t.Fatal(err)
			}
			var got pingDocument
			if err := json.Unmarshal([]byte(raw), &got); err != nil {
				t.Fatal(err)
			}
			if got.WireGuardHandshake != tc.want || strings.Contains(raw, "wireGuardHandshake") != (tc.want != "") {
				t.Fatalf("unexpected handshake field in %s", raw)
			}
			if strings.Contains(raw, "wg-v1") || strings.Contains(raw, "sensitive") {
				t.Fatal("raw status leaked in ping result")
			}
			if got.Path != "derp" || got.RelayRegion != "FRA" {
				t.Fatal("lost ping path")
			}
			if tc.name == "ping failed" {
				if got.Failure != "unreachable" || got.LatencyMillis != nil {
					t.Fatal("lost ping error")
				}
			} else if got.Failure != "" || got.LatencyMillis == nil || *got.LatencyMillis != 15 {
				t.Fatal("lost successful ping")
			}
		})
	}
}

func TestPingPeerJSONBindsProbeAndEvidenceToSelectedPeer(t *testing.T) {
	const (
		address  = "fd7a:115c:a1e0::2"
		nodeIP   = "100.64.0.2"
		endpoint = "192.0.2.2:41641"
	)
	selectedKey := key.NewNode().Public()
	peer := func(publicKey key.NodePublic, protocol string) *ipnstate.PeerStatus {
		return &ipnstate.PeerStatus{
			PublicKey:    publicKey,
			TailscaleIPs: []netip.Addr{netip.MustParseAddr(nodeIP), netip.MustParseAddr(address)},
			Protocol:     protocol,
			LastProtocol: ipnstate.ProtocolWireGuardV1TSPQHybridV1,
		}
	}
	idle := peer(selectedKey, "")
	hybrid := peer(selectedKey, ipnstate.ProtocolWireGuardV1TSPQHybridV1)
	classic := peer(selectedKey, ipnstate.ProtocolWireGuardV1)
	replacement := peer(key.NewNode().Public(), ipnstate.ProtocolWireGuardV1TSPQHybridV1)
	digest := peerFromStatus(idle).NodeKeyDigest
	for _, tc := range []struct {
		name                              string
		preflight, afterDisco, recheck    *ipnstate.PeerStatus
		probe, cancel, mismatch           bool
		transientStatusError, rejectProbe bool
		want                              string
	}{
		{name: "cold peer", preflight: idle, afterDisco: idle, recheck: hybrid, probe: true, want: "hybrid"},
		{name: "transient status error then probe", preflight: idle, afterDisco: idle, recheck: hybrid, probe: true, transientStatusError: true, want: "hybrid"},
		{name: "transient status error then active", preflight: idle, afterDisco: classic, probe: true, transientStatusError: true, want: "classic"},
		{name: "transient status error then key rotation", preflight: idle, afterDisco: replacement, probe: true, transientStatusError: true, mismatch: true},
		{name: "cold classic peer", preflight: idle, afterDisco: idle, recheck: classic, probe: true, want: "classic"},
		{name: "already classic", preflight: classic, afterDisco: classic, probe: true, want: "classic"},
		{name: "already hybrid", preflight: hybrid, afterDisco: hybrid, probe: true, want: "hybrid"},
		{name: "later rekey", preflight: hybrid, afterDisco: idle, recheck: classic, want: "classic"},
		{name: "idle after probe", preflight: idle, afterDisco: idle, recheck: idle, probe: true},
		{name: "probe rejected", preflight: idle, afterDisco: idle, recheck: idle, probe: true, rejectProbe: true},
		{name: "later idle", preflight: hybrid, afterDisco: idle, recheck: idle},
		{name: "missing digest", afterDisco: hybrid, probe: true},
		{name: "status unavailable", preflight: idle, probe: true},
		{name: "cancel during TSMP", preflight: idle, afterDisco: idle, probe: true, cancel: true},
		{name: "IP reassigned before discovery", preflight: replacement, probe: true, mismatch: true},
		{name: "IP reassigned during discovery", preflight: idle, afterDisco: replacement, probe: true, mismatch: true},
		{name: "key rotated while probing", preflight: idle, afterDisco: idle, recheck: replacement, probe: true, mismatch: true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			expected := digest
			if tc.preflight == nil {
				expected = ""
			}
			node := &Node{started: true, pings: make(map[string]context.CancelFunc)}
			var discoveries, probes, statuses atomic.Int32
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				switch r.URL.Path {
				case "/localapi/v0/status":
					index := statuses.Add(1)
					if expected == "" {
						index++ // No identity was provided for preflight.
					}
					if tc.transientStatusError && index >= 2 {
						if index == 2 {
							http.Error(w, "transient status failure", http.StatusServiceUnavailable)
							return
						}
						index--
					}
					if index > 3 {
						t.Error("unexpected extra status request")
						return
					}
					p := []*ipnstate.PeerStatus{tc.preflight, tc.afterDisco, tc.recheck}[index-1]
					if p == nil {
						http.Error(w, "status unavailable", http.StatusServiceUnavailable)
						return
					}
					json.NewEncoder(w).Encode(ipnstate.Status{Peer: map[key.NodePublic]*ipnstate.PeerStatus{p.PublicKey: p}})
				case "/localapi/v0/ping":
					if r.URL.Query().Get("ip") != address {
						t.Error("ping sent to another destination")
					}
					switch tailcfg.PingType(r.URL.Query().Get("type")) {
					case tailcfg.PingDisco:
						discoveries.Add(1)
						json.NewEncoder(w).Encode(ipnstate.PingResult{IP: address, NodeIP: nodeIP, Endpoint: endpoint, LatencySeconds: .019})
					case tailcfg.PingTSMP:
						probes.Add(1)
						if tc.rejectProbe {
							http.Error(w, "unavailable", http.StatusServiceUnavailable)
							return
						}
						if tc.cancel {
							node.CancelPing("sample")
							select {
							case <-r.Context().Done():
							case <-time.After(time.Second):
								t.Error("TSMP request outlived cancellation")
							}
							return
						}
						json.NewEncoder(w).Encode(ipnstate.PingResult{IP: address, NodeIP: address, LatencySeconds: .110})
					default:
						t.Error("unexpected probe")
					}
				default:
					t.Error("unexpected LocalAPI request")
				}
			}))
			defer server.Close()
			node.localClient = &local.Client{Dial: func(ctx context.Context, _, _ string) (net.Conn, error) {
				return (&net.Dialer{}).DialContext(ctx, "tcp", server.Listener.Addr().String())
			}}
			raw, err := node.PingPeerJSON("sample", address, expected, tc.probe, 2_000)
			if err != nil {
				t.Fatal(err)
			}
			var result pingDocument
			if err := json.Unmarshal([]byte(raw), &result); err != nil {
				t.Fatal(err)
			}
			if result.WireGuardHandshake != tc.want || strings.Contains(raw, digest) || strings.Contains(raw, "wg-v1") {
				t.Fatal("incorrect handshake or leaked peer metadata")
			}
			wantProbe := tc.probe && tc.afterDisco == idle
			if (probes.Load() == 1) != wantProbe || probes.Load() > 1 {
				t.Fatalf("TSMP count = %d, expected probe = %v", probes.Load(), wantProbe)
			}
			if (discoveries.Load() == 1) != (tc.preflight != replacement) || discoveries.Load() > 1 {
				t.Fatal("unexpected discovery count")
			}
			if tc.mismatch {
				if result.Failure != "unreachable" || result.Path != "" || result.DirectEndpoint != "" || result.LatencyMillis != nil {
					t.Fatal("reassigned peer exposed discovery data")
				}
			} else if result.Failure != "" || result.Path != "direct" || result.DirectEndpoint != endpoint ||
				result.LatencyMillis == nil || *result.LatencyMillis != 19 {
				t.Fatal("handshake probe changed discovery results")
			}
		})
	}
}

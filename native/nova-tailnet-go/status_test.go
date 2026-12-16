// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package novatailnet

import (
	"tailscale.com/ipn/ipnstate"
	"tailscale.com/tailcfg"
	"tailscale.com/types/key"
	"testing"
)

func TestSelfIdentityUsesLocalNodeUser(t *testing.T) {
	status := &ipnstate.Status{
		Self: &ipnstate.PeerStatus{HostName: "dev-phone", UserID: 7},
		User: map[tailcfg.UserID]tailcfg.UserProfile{
			7: {LoginName: "owner@example.invalid"},
			8: {LoginName: "other@example.invalid"},
		},
	}
	self := selfFromStatus(status)
	if self.DisplayName != "dev-phone" || self.LoginName != "owner@example.invalid" {
		t.Fatal("local identity did not use the self node user")
	}
	status.Self.UserID = 0
	if selfFromStatus(status).LoginName != "" {
		t.Fatal("node without profile inherited another user")
	}
}

func TestPeerIdentityTracksKeyRotationAndOmitsLocalKey(t *testing.T) {
	peer := &ipnstate.PeerStatus{ID: "peer"}
	if peerFromStatus(peer).NodeKeyDigest != "" {
		t.Fatal("absent key must not produce a usable identity")
	}
	peer.PublicKey = key.NewNode().Public()
	digest := peerFromStatus(peer).NodeKeyDigest
	if len(digest) != 64 || peerFromStatus(peer).NodeKeyDigest != digest {
		t.Fatal("expected a stable SHA-256 fingerprint")
	}
	peer.PublicKey = key.NewNode().Public()
	if peerFromStatus(peer).NodeKeyDigest == digest {
		t.Fatal("rotation must invalidate previous desktop credentials")
	}
	if selfFromStatus(&ipnstate.Status{Self: peer}).NodeKeyDigest != "" {
		t.Fatal("local key must stay private")
	}
}

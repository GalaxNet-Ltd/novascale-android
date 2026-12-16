// Copyright (C) 2026 NovaScale contributors
// SPDX-License-Identifier: Apache-2.0
package novatailnet

import (
	"testing"

	"tailscale.com/ipn"
	"tailscale.com/ipn/ipnstate"
	"tailscale.com/tailcfg"
)

func TestWatcherOptionsAndPeerRemoval(t *testing.T) {
	if err := ipn.ValidateNotifyWatchOpt(nodeWatchOptions); err != nil {
		t.Fatal(err)
	}
	if nodeWatchOptions&ipn.NotifyInitialStatus == 0 || nodeWatchOptions&ipn.NotifyPeerChanges == 0 {
		t.Fatal("watcher must receive initial status and peer updates")
	}
	if !peerSnapshotChanged(ipn.Notify{InitialStatus: &ipnstate.Status{}}) {
		t.Fatal("initial status ignored")
	}
	if !peerSnapshotChanged(ipn.Notify{SelfChange: &tailcfg.Node{}}) {
		t.Fatal("self change ignored")
	}
	if !peerSnapshotChanged(ipn.Notify{PeersRemoved: []tailcfg.NodeID{42}}) {
		t.Fatal("peer removal would leave stale discovery")
	}
	if !peerSnapshotChanged(ipn.Notify{PeersChanged: []*tailcfg.Node{{}}}) {
		t.Fatal("peer add/replacement ignored")
	}
	if !peerSnapshotChanged(ipn.Notify{PeerChangedPatch: []*tailcfg.PeerChange{{}}}) {
		t.Fatal("online change ignored")
	}
	if peerSnapshotChanged(ipn.Notify{}) {
		t.Fatal("empty notification refreshes peers")
	}
}

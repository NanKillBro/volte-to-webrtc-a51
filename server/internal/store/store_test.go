package store

import (
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestDeviceStoreIssueLookupRevokeAndPersist(t *testing.T) {
	path := filepath.Join(t.TempDir(), "devices.json")
	ds, err := NewDeviceStore(path)
	if err != nil {
		t.Fatalf("NewDeviceStore: %v", err)
	}

	if _, _, err := ds.Issue("bad", "invalid-role", ""); err != ErrInvalidRole {
		t.Fatalf("expected ErrInvalidRole, got %v", err)
	}

	gwRec, gwTok, err := ds.Issue("a51-gw", RoleGateway, "Galaxy A51")
	if err != nil {
		t.Fatalf("Issue gateway: %v", err)
	}
	if gwRec.DeviceID != "a51-gw" || gwRec.Role != RoleGateway || len(gwTok) != 64 {
		t.Fatalf("unexpected gateway record: %+v tokenLen=%d", gwRec, len(gwTok))
	}

	// Ensure plaintext token is never written to disk.
	raw, err := os.ReadFile(path)
	if err != nil {
		t.Fatalf("read persisted devices: %v", err)
	}
	if strings.Contains(string(raw), gwTok) {
		t.Fatal("plaintext token leaked into persisted devices.json")
	}

	// Reload from disk and verify lookup.
	ds2, err := NewDeviceStore(path)
	if err != nil {
		t.Fatalf("reload DeviceStore: %v", err)
	}
	got, err := ds2.Lookup(gwTok)
	if err != nil || got.DeviceID != "a51-gw" || got.Role != RoleGateway {
		t.Fatalf("Lookup after reload: got=%+v err=%v", got, err)
	}

	// Re-issuing same deviceId revokes the previous token.
	_, gwTok2, err := ds2.Issue("a51-gw", RoleGateway, "Galaxy A51 rotated")
	if err != nil {
		t.Fatalf("re-issue gateway: %v", err)
	}
	if _, err := ds2.Lookup(gwTok); err != ErrRevokedToken {
		t.Fatalf("expected old token to be revoked, got %v", err)
	}
	if _, err := ds2.Lookup(gwTok2); err != nil {
		t.Fatalf("expected new token valid, got %v", err)
	}

	// Revoke by ID.
	if err := ds2.RevokeByID("a51-gw"); err != nil {
		t.Fatalf("RevokeByID: %v", err)
	}
	if _, err := ds2.Lookup(gwTok2); err != ErrRevokedToken {
		t.Fatalf("expected ErrRevokedToken after RevokeByID, got %v", err)
	}
}

func TestFCMStorePersistAndRemoveIfMatches(t *testing.T) {
	path := filepath.Join(t.TempDir(), "fcm.json")
	fs, err := NewFCMStore(path)
	if err != nil {
		t.Fatalf("NewFCMStore: %v", err)
	}
	if err := fs.Register("client-1", "token-aaa"); err != nil {
		t.Fatalf("Register: %v", err)
	}
	fs.RemoveIfMatches("client-1", "token-wrong")
	if tok, ok := fs.Lookup("client-1"); !ok || tok != "token-aaa" {
		t.Fatalf("RemoveIfMatches removed mismatched token: ok=%v tok=%q", ok, tok)
	}

	fs2, err := NewFCMStore(path)
	if err != nil {
		t.Fatalf("reload FCMStore: %v", err)
	}
	if tok, ok := fs2.Lookup("client-1"); !ok || tok != "token-aaa" {
		t.Fatalf("reload lookup mismatch: ok=%v tok=%q", ok, tok)
	}

	fs2.RemoveIfMatches("client-1", "token-aaa")
	if _, ok := fs2.Lookup("client-1"); ok {
		t.Fatal("expected token removed after matching RemoveIfMatches")
	}
}

func TestOfflineQueueCapTTLAndAck(t *testing.T) {
	path := filepath.Join(t.TempDir(), "queue.json")
	q, err := NewOfflineQueue(path, 2, time.Hour)
	if err != nil {
		t.Fatalf("NewOfflineQueue: %v", err)
	}

	for _, id := range []string{"m1", "m2", "m3"} {
		if err := q.Enqueue(QueuedEnvelope{
			ID:         id,
			From:       "gw-1",
			FromRole:   RoleGateway,
			TargetRole: RoleClient,
			Event:      "call.missed",
			Ciphertext: "Y2lwaGVy",
			Nonce:      "bm9uY2U=",
			TS:         1000,
		}); err != nil {
			t.Fatalf("Enqueue %s: %v", id, err)
		}
	}

	// Cap is 2: m1 should have been dropped, leaving m2 and m3.
	pending := q.PendingFor("client-1", RoleClient)
	if len(pending) != 2 || pending[0].ID != "m2" || pending[1].ID != "m3" {
		t.Fatalf("unexpected capped pending items: %+v", pending)
	}

	// Gateway should not receive client-targeted items.
	if gwPending := q.PendingFor("gw-1", RoleGateway); len(gwPending) != 0 {
		t.Fatalf("gateway should not see client queue: %+v", gwPending)
	}

	// Reload from disk and verify Ack persists.
	q2, err := NewOfflineQueue(path, 2, time.Hour)
	if err != nil {
		t.Fatalf("reload OfflineQueue: %v", err)
	}
	if !q2.Ack("m2", "client-1", RoleClient) {
		t.Fatal("expected Ack(m2) to return true")
	}
	if q2.Ack("m2", "client-1", RoleClient) {
		t.Fatal("expected duplicate Ack(m2) to return false")
	}
	remaining := q2.PendingFor("client-1", RoleClient)
	if len(remaining) != 1 || remaining[0].ID != "m3" {
		t.Fatalf("unexpected remaining items: %+v", remaining)
	}

	// Expired items are pruned automatically.
	if err := q2.Enqueue(QueuedEnvelope{
		ID:         "expired-1",
		From:       "gw-1",
		FromRole:   RoleGateway,
		TargetRole: RoleClient,
		Ciphertext: "Y2lwaGVy",
		Nonce:      "bm9uY2U=",
		ExpiresAt:  time.Now().Add(-time.Second),
	}); err != nil {
		t.Fatalf("Enqueue expired: %v", err)
	}
	for _, it := range q2.PendingFor("client-1", RoleClient) {
		if it.ID == "expired-1" {
			t.Fatal("expired item was not pruned")
		}
	}
}

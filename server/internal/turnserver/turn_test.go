package turnserver

import (
	"bytes"
	"net"
	"testing"
	"time"

	"github.com/pion/turn/v4"
)

func TestEphemeralCredentialsAndAuth(t *testing.T) {
	secret := "super-secret-turn-key-for-testing"
	realm := "volte-to-webrtc"
	baseTime := time.Unix(1750000000, 0).UTC()

	user, pass, err := GenerateEphemeralCredentials(secret, baseTime, 10*time.Minute)
	if err != nil {
		t.Fatalf("GenerateEphemeralCredentials: %v", err)
	}

	key, ok := AuthenticateUsername(secret, realm, user, realm, baseTime.Add(5*time.Minute))
	if !ok {
		t.Fatal("expected valid credentials before expiry")
	}
	expected := turn.GenerateAuthKey(user, realm, pass)
	if !bytes.Equal(key, expected) {
		t.Fatal("auth key mismatch against turn.GenerateAuthKey")
	}

	// Wrong realm rejected.
	if _, ok := AuthenticateUsername(secret, realm, user, "other-realm", baseTime); ok {
		t.Fatal("expected wrong realm to fail")
	}

	// Expired username rejected.
	if _, ok := AuthenticateUsername(secret, realm, user, realm, baseTime.Add(11*time.Minute)); ok {
		t.Fatal("expected expired credentials to fail")
	}

	// Malformed username rejected.
	if _, ok := AuthenticateUsername(secret, realm, "not-a-timestamp", realm, baseTime); ok {
		t.Fatal("expected malformed username to fail")
	}
}

func TestIsPublicPeerIPBlocksSSRFTargets(t *testing.T) {
	blocked := []string{
		"127.0.0.1",
		"10.0.0.1",
		"172.16.5.4",
		"192.168.1.1",
		"169.254.169.254",
		"100.64.0.1",
		"100.127.255.254",
		"0.0.0.0",
		"224.0.0.1",
		"::1",
		"fe80::1",
		"fc00::1",
	}
	for _, s := range blocked {
		if IsPublicPeerIP(net.ParseIP(s)) {
			t.Errorf("expected %s to be blocked as non-public peer IP", s)
		}
	}

	allowed := []string{
		"1.1.1.1",
		"8.8.8.8",
		"203.0.113.42",
		"2606:4700:4700::1111",
	}
	for _, s := range allowed {
		if !IsPublicPeerIP(net.ParseIP(s)) {
			t.Errorf("expected %s to be allowed as public peer IP", s)
		}
	}
}

func TestEmbeddedTURNServerStartAndIssue(t *testing.T) {
	srv, err := Start(Config{
		ListenAddr:   "127.0.0.1:0",
		PublicIP:     "127.0.0.1",
		PublicHost:   "turn.example.com",
		Realm:        "volte-test",
		SharedSecret: "test-shared-secret-1234567890abcdef",
		DefaultTTL:   5 * time.Minute,
	})
	if err != nil {
		t.Fatalf("Start: %v", err)
	}
	defer srv.Close()

	if srv.LocalAddr() == nil {
		t.Fatal("expected non-nil LocalAddr")
	}

	creds, err := srv.IssueCredentials(5*time.Minute, true)
	if err != nil {
		t.Fatalf("IssueCredentials: %v", err)
	}
	if len(creds.URLs) != 2 || creds.Username == "" || creds.Credential == "" || !creds.RelayOnly {
		t.Fatalf("unexpected credentials: %+v", creds)
	}

	if _, ok := srv.AuthHandler(creds.Username, "volte-test", nil); !ok {
		t.Fatal("issued credentials failed server AuthHandler")
	}
	if srv.PermissionHandler(nil, net.ParseIP("127.0.0.1")) {
		t.Fatal("expected loopback peer blocked by default PermissionHandler")
	}
	if !srv.PermissionHandler(nil, net.ParseIP("8.8.8.8")) {
		t.Fatal("expected public peer allowed by PermissionHandler")
	}
}

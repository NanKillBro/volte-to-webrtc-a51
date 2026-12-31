package signal

import (
	"bytes"
	"context"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"strings"
	"sync"
	"testing"
	"time"

	"github.com/gorilla/websocket"
	"volte-to-webrtc/server/internal/store"
	"volte-to-webrtc/server/internal/turnserver"
)

const testAdminSecret = "test-admin-secret-at-least-32-chars-long"

type mockWakeCall struct {
	deviceID string
	wakeType string
	callID   string
}

type mockWaker struct {
	mu       sync.Mutex
	fcmStore *store.FCMStore
	calls    []mockWakeCall
	notifyCh chan mockWakeCall
}

func newMockWaker(fcmStore *store.FCMStore) *mockWaker {
	return &mockWaker{
		fcmStore: fcmStore,
		notifyCh: make(chan mockWakeCall, 16),
	}
}

func (m *mockWaker) CanWake(deviceID string) bool {
	_, ok := m.fcmStore.Lookup(deviceID)
	return ok
}

func (m *mockWaker) WakeCall(_ context.Context, deviceID, callID string) error {
	return m.WakeEvent(context.Background(), deviceID, "incoming_call", callID)
}

func (m *mockWaker) WakeEvent(_ context.Context, deviceID, wakeType, eventID string) error {
	ev := mockWakeCall{deviceID: deviceID, wakeType: wakeType, callID: eventID}
	m.mu.Lock()
	m.calls = append(m.calls, ev)
	m.mu.Unlock()
	select {
	case m.notifyCh <- ev:
	default:
	}
	return nil
}

type mockICE struct{}

func (mockICE) IssueCredentials(ttl time.Duration, relayOnly bool) (turnserver.Credentials, error) {
	return turnserver.Credentials{
		URLs:       []string{"stun:turn.example.com:3478", "turn:turn.example.com:3478?transport=udp"},
		Username:   "1999999999:abcdef",
		Credential: "fake-hmac-pass",
		TTLSeconds: int(ttl.Seconds()),
		RelayOnly:  relayOnly,
	}, nil
}

func newTestServer(t *testing.T, wakeAckTimeout time.Duration) (*Server, *httptest.Server, *mockWaker) {
	t.Helper()
	devices, err := store.NewDeviceStore("")
	if err != nil {
		t.Fatalf("NewDeviceStore: %v", err)
	}
	queue, err := store.NewOfflineQueue("", 100, time.Hour)
	if err != nil {
		t.Fatalf("NewOfflineQueue: %v", err)
	}
	fcmStore, err := store.NewFCMStore("")
	if err != nil {
		t.Fatalf("NewFCMStore: %v", err)
	}
	waker := newMockWaker(fcmStore)

	srv := NewServer(Config{
		AdminSecret:    testAdminSecret,
		PingInterval:   30 * time.Second,
		WakeAckTimeout: wakeAckTimeout,
		RatePerMinute:  600,
		RateBurst:      100,
	}, devices, queue)
	srv.SetFCM(fcmStore, waker)
	srv.SetICEIssuer(mockICE{})

	ts := httptest.NewServer(srv.Handler())
	t.Cleanup(func() {
		srv.Hub().CloseAll()
		ts.Close()
	})
	return srv, ts, waker
}

func doJSON(t *testing.T, client *http.Client, method, url, bearer string, body any) (*http.Response, map[string]any) {
	t.Helper()
	var buf bytes.Buffer
	if body != nil {
		if err := json.NewEncoder(&buf).Encode(body); err != nil {
			t.Fatalf("encode json: %v", err)
		}
	}
	req, err := http.NewRequest(method, url, &buf)
	if err != nil {
		t.Fatalf("new request: %v", err)
	}
	req.Header.Set("Content-Type", "application/json")
	if bearer != "" {
		req.Header.Set("Authorization", "Bearer "+bearer)
	}
	resp, err := client.Do(req)
	if err != nil {
		t.Fatalf("http %s %s: %v", method, url, err)
	}
	defer resp.Body.Close()
	var out map[string]any
	_ = json.NewDecoder(resp.Body).Decode(&out)
	return resp, out
}

func dialWS(t *testing.T, baseURL, token string) *websocket.Conn {
	t.Helper()
	wsURL := "ws" + strings.TrimPrefix(baseURL, "http") + "/ws"
	hdr := http.Header{}
	hdr.Set("Authorization", "Bearer "+token)
	conn, resp, err := websocket.DefaultDialer.Dial(wsURL, hdr)
	if err != nil {
		status := 0
		if resp != nil {
			status = resp.StatusCode
		}
		t.Fatalf("dial ws (status=%d): %v", status, err)
	}
	t.Cleanup(func() { _ = conn.Close() })
	return conn
}

func readMsg(t *testing.T, conn *websocket.Conn, timeout time.Duration) SignalMessage {
	t.Helper()
	_ = conn.SetReadDeadline(time.Now().Add(timeout))
	_, raw, err := conn.ReadMessage()
	if err != nil {
		t.Fatalf("read ws msg: %v", err)
	}
	var msg SignalMessage
	if err := json.Unmarshal(raw, &msg); err != nil {
		t.Fatalf("unmarshal ws msg: %v", err)
	}
	return msg
}

func readUntil(t *testing.T, conn *websocket.Conn, timeout time.Duration, pred func(SignalMessage) bool) SignalMessage {
	t.Helper()
	deadline := time.Now().Add(timeout)
	for {
		rem := time.Until(deadline)
		if rem <= 0 {
			t.Fatal("timed out waiting for expected WS message")
		}
		msg := readMsg(t, conn, rem)
		if pred(msg) {
			return msg
		}
	}
}

func TestPairingRedeemAndOneTimeUse(t *testing.T) {
	_, ts, _ := newTestServer(t, 500*time.Millisecond)
	client := ts.Client()

	// Unauthenticated admin call rejected.
	resp, _ := doJSON(t, client, http.MethodPost, ts.URL+"/api/v1/admin/pair", "wrong", map[string]any{"role": "client"})
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected 401, got %d", resp.StatusCode)
	}

	// Create pairing ticket.
	resp, out := doJSON(t, client, http.MethodPost, ts.URL+"/api/v1/admin/pair", testAdminSecret, map[string]any{
		"role":          "client",
		"deviceId":      "xiaomi-14t-pro",
		"label":         "14T Pro",
		"bootstrapBlob": "opaque-e2ee-qr-blob",
	})
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("create pair failed: status=%d out=%+v", resp.StatusCode, out)
	}
	pairCode := out["pairCode"].(string)

	// Redeem once succeeds.
	resp, redeemed := doJSON(t, client, http.MethodPost, ts.URL+"/api/v1/pair/redeem", "", map[string]any{
		"pairCode": pairCode,
	})
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("redeem pair failed: status=%d out=%+v", resp.StatusCode, redeemed)
	}
	if redeemed["deviceId"] != "xiaomi-14t-pro" || redeemed["bootstrapBlob"] != "opaque-e2ee-qr-blob" || redeemed["token"] == "" {
		t.Fatalf("unexpected redeem payload: %+v", redeemed)
	}

	// Replay redeem fails.
	resp, _ = doJSON(t, client, http.MethodPost, ts.URL+"/api/v1/pair/redeem", "", map[string]any{
		"pairCode": pairCode,
	})
	if resp.StatusCode != http.StatusUnauthorized {
		t.Fatalf("expected replay redeem to fail with 401, got %d", resp.StatusCode)
	}
}

func TestSignalingAntiSpoofICECredentialsAndRevoke(t *testing.T) {
	_, ts, _ := newTestServer(t, 500*time.Millisecond)
	client := ts.Client()

	_, gwResp := doJSON(t, client, http.MethodPost, ts.URL+"/api/v1/admin/devices", testAdminSecret, map[string]any{
		"deviceId": "a51-gw",
		"role":     "gateway",
		"label":    "Galaxy A51",
	})
	_, clResp := doJSON(t, client, http.MethodPost, ts.URL+"/api/v1/admin/devices", testAdminSecret, map[string]any{
		"deviceId": "xiaomi-14t",
		"role":     "client",
		"label":    "Xiaomi 14T Pro",
	})
	gwTok := gwResp["token"].(string)
	clTok := clResp["token"].(string)

	// Gateway cannot register FCM token (client role required).
	resp, _ := doJSON(t, client, http.MethodPost, ts.URL+"/api/v1/fcm/register", gwTok, map[string]any{
		"fcmToken": "abcdefghijklmnop1234567890",
	})
	if resp.StatusCode != http.StatusForbidden {
		t.Fatalf("expected 403 for gateway registering FCM, got %d", resp.StatusCode)
	}

	// Client can request ICE credentials with relayOnly flag.
	resp, iceOut := doJSON(t, client, http.MethodPost, ts.URL+"/api/v1/ice-credentials", clTok, map[string]any{
		"ttlSeconds": 300,
		"relayOnly":  true,
	})
	if resp.StatusCode != http.StatusOK || iceOut["relayOnly"] != true || iceOut["username"] == "" {
		t.Fatalf("unexpected ice credentials response: status=%d out=%+v", resp.StatusCode, iceOut)
	}

	gwWS := dialWS(t, ts.URL, gwTok)
	clWS := dialWS(t, ts.URL, clTok)

	// Both should see presence showing gateway online + 1 client online.
	readUntil(t, clWS, 2*time.Second, func(m SignalMessage) bool {
		return m.Type == "presence" && m.Presence != nil && m.Presence.GatewayOnline && m.Presence.ClientsOnline == 1
	})

	// Gateway sends envelope attempting to spoof "from": "fake-id".
	if err := gwWS.WriteJSON(SignalMessage{
		V:          1,
		Type:       "envelope",
		CallID:     "call-100",
		From:       "fake-spoofed-id",
		FromRole:   "client",
		Event:      "call.offer",
		Ciphertext: "ZW5jcnlwdGVkLXNkcA==",
		Nonce:      "MTIzNDU2Nzg5MDEy",
	}); err != nil {
		t.Fatalf("gw write: %v", err)
	}

	got := readUntil(t, clWS, 2*time.Second, func(m SignalMessage) bool { return m.Type == "envelope" })
	if got.From != "a51-gw" || got.FromRole != "gateway" || got.CallID != "call-100" {
		t.Fatalf("server failed to enforce sender identity: %+v", got)
	}
	if got.Ciphertext != "ZW5jcnlwdGVkLXNkcA==" {
		t.Fatalf("ciphertext altered: %+v", got)
	}

	// Revoking client immediately closes its active WS and rejects subsequent HTTP calls with 410 Gone.
	resp, _ = doJSON(t, client, http.MethodPost, ts.URL+"/api/v1/admin/devices/revoke", testAdminSecret, map[string]any{
		"deviceId": "xiaomi-14t",
	})
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("revoke failed: %d", resp.StatusCode)
	}
	_ = clWS.SetReadDeadline(time.Now().Add(2 * time.Second))
	if _, _, err := clWS.ReadMessage(); err == nil {
		t.Fatal("expected revoked client WS to be closed")
	}
	resp, _ = doJSON(t, client, http.MethodGet, ts.URL+"/api/v1/status", clTok, nil)
	if resp.StatusCode != http.StatusGone {
		t.Fatalf("expected 410 Gone for revoked device, got %d", resp.StatusCode)
	}
}

func TestOfflineFCMWakeAndBufferedCallReplay(t *testing.T) {
	_, ts, waker := newTestServer(t, 150*time.Millisecond)
	client := ts.Client()

	_, gwResp := doJSON(t, client, http.MethodPost, ts.URL+"/api/v1/admin/devices", testAdminSecret, map[string]any{
		"deviceId": "a51-gw", "role": "gateway",
	})
	_, clResp := doJSON(t, client, http.MethodPost, ts.URL+"/api/v1/admin/devices", testAdminSecret, map[string]any{
		"deviceId": "xiaomi-14t", "role": "client",
	})
	gwTok := gwResp["token"].(string)
	clTok := clResp["token"].(string)

	resp, _ := doJSON(t, client, http.MethodPost, ts.URL+"/api/v1/fcm/register", clTok, map[string]any{
		"fcmToken": "valid-fcm-token-xiaomi-14t-pro",
	})
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("fcm register failed: %d", resp.StatusCode)
	}

	gwWS := dialWS(t, ts.URL, gwTok)

	// Client is OFFLINE; gateway sends call.offer + early call.ice.
	_ = gwWS.WriteJSON(SignalMessage{
		V: 1, Type: "envelope", CallID: "call-wake-1", Event: "call.offer",
		WakeIfOffline: true, Ciphertext: "b2ZmZXI=", Nonce: "bm9uY2Ux",
	})
	_ = gwWS.WriteJSON(SignalMessage{
		V: 1, Type: "envelope", CallID: "call-wake-1", Event: "call.ice",
		Ciphertext: "aWNlLTE=", Nonce: "bm9uY2Uy",
	})

	// Expect immediate FCM wake for offline client.
	select {
	case ev := <-waker.notifyCh:
		if ev.deviceID != "xiaomi-14t" || ev.callID != "call-wake-1" {
			t.Fatalf("unexpected wake event: %+v", ev)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("timed out waiting for FCM wake")
	}

	// Client wakes up and connects over WS -> should receive both buffered offer and ICE candidate.
	clWS := dialWS(t, ts.URL, clTok)
	offer := readUntil(t, clWS, 2*time.Second, func(m SignalMessage) bool { return m.Event == "call.offer" })
	ice := readUntil(t, clWS, 2*time.Second, func(m SignalMessage) bool { return m.Event == "call.ice" })
	if offer.Ciphertext != "b2ZmZXI=" || ice.Ciphertext != "aWNlLTE=" {
		t.Fatalf("buffered messages mismatch: offer=%+v ice=%+v", offer, ice)
	}

	// Now simulate half-open / Doze zombie socket: client stays connected but does NOT ack call-wake-2.
	_ = gwWS.WriteJSON(SignalMessage{
		V: 1, Type: "envelope", CallID: "call-wake-2", Event: "call.offer",
		WakeIfOffline: true, Ciphertext: "b2ZmZXIy", Nonce: "bm9uY2Uz",
	})

	select {
	case ev := <-waker.notifyCh:
		if ev.deviceID != "xiaomi-14t" || ev.callID != "call-wake-2" {
			t.Fatalf("unexpected fallback wake event: %+v", ev)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("timed out waiting for ACK-timeout FCM fallback")
	}
}

func TestOfflineMissedCallQueueAndAck(t *testing.T) {
	_, ts, _ := newTestServer(t, 500*time.Millisecond)
	client := ts.Client()

	_, gwResp := doJSON(t, client, http.MethodPost, ts.URL+"/api/v1/admin/devices", testAdminSecret, map[string]any{
		"deviceId": "a51-gw", "role": "gateway",
	})
	_, clResp := doJSON(t, client, http.MethodPost, ts.URL+"/api/v1/admin/devices", testAdminSecret, map[string]any{
		"deviceId": "xiaomi-14t", "role": "client",
	})
	gwTok := gwResp["token"].(string)
	clTok := clResp["token"].(string)

	gwWS := dialWS(t, ts.URL, gwTok)
	_ = gwWS.WriteJSON(SignalMessage{
		V: 1, Type: "envelope", ID: "missed-1", CallID: "call-m1",
		Event: "call.missed", QueueIfOffline: true,
		Ciphertext: "bWlzc2VkLWNhbGw=", Nonce: "bm9uY2UtbQ==",
	})

	// Allow gateway message to be processed before client connects.
	_ = gwWS.WriteJSON(SignalMessage{V: 1, Type: "ping", ID: "sync-1"})
	readUntil(t, gwWS, 2*time.Second, func(m SignalMessage) bool { return m.Type == "pong" && m.ID == "sync-1" })

	// First connect receives queued missed-call record.
	clWS1 := dialWS(t, ts.URL, clTok)
	missed := readUntil(t, clWS1, 2*time.Second, func(m SignalMessage) bool { return m.ID == "missed-1" })
	if missed.Event != "call.missed" || missed.Ciphertext != "bWlzc2VkLWNhbGw=" {
		t.Fatalf("unexpected queued missed call: %+v", missed)
	}

	// Ack it and confirm a subsequent reconnect does NOT re-deliver it.
	_ = clWS1.WriteJSON(SignalMessage{V: 1, Type: "ack", ID: "missed-1"})
	_ = clWS1.WriteJSON(SignalMessage{V: 1, Type: "ping", ID: "sync-ack"})
	readUntil(t, clWS1, 2*time.Second, func(m SignalMessage) bool { return m.Type == "pong" && m.ID == "sync-ack" })
	_ = clWS1.Close()

	clWS2 := dialWS(t, ts.URL, clTok)
	_ = clWS2.WriteJSON(SignalMessage{V: 1, Type: "ping", ID: "sync-2"})
	for {
		m := readMsg(t, clWS2, 2*time.Second)
		if m.ID == "missed-1" {
			t.Fatal("acked offline message was re-delivered after reconnect")
		}
		if m.Type == "pong" && m.ID == "sync-2" {
			break
		}
	}
}

func TestSmsWakeHalfOpenFallbackAndQueuePersistence(t *testing.T) {
	_, ts, waker := newTestServer(t, 120*time.Millisecond)
	client := ts.Client()

	_, gwResp := doJSON(t, client, http.MethodPost, ts.URL+"/api/v1/admin/devices", testAdminSecret, map[string]any{
		"deviceId": "a51-gw", "role": "gateway",
	})
	_, clResp := doJSON(t, client, http.MethodPost, ts.URL+"/api/v1/admin/devices", testAdminSecret, map[string]any{
		"deviceId": "xiaomi-14t", "role": "client",
	})
	gwTok := gwResp["token"].(string)
	clTok := clResp["token"].(string)

	resp, _ := doJSON(t, client, http.MethodPost, ts.URL+"/api/v1/fcm/register", clTok, map[string]any{
		"fcmToken": "valid-fcm-token-xiaomi-14t-pro",
	})
	if resp.StatusCode != http.StatusOK {
		t.Fatalf("fcm register failed: %d", resp.StatusCode)
	}

	gwWS := dialWS(t, ts.URL, gwTok)
	// Simulate half-open client socket that never sends ACK.
	zombieWS := dialWS(t, ts.URL, clTok)
	readUntil(t, zombieWS, 2*time.Second, func(m SignalMessage) bool { return m.Type == "presence" })

	_ = gwWS.WriteJSON(SignalMessage{
		V: 1, Type: "envelope", ID: "sms-wire-1", CallID: "sms-1",
		Event: "sms.received", QueueIfOffline: true, WakeIfOffline: true,
		Ciphertext: "ZW5jcnlwdGVkLXNtcw==", Nonce: "bm9uY2Utc21z",
	})

	select {
	case ev := <-waker.notifyCh:
		if ev.deviceID != "xiaomi-14t" || ev.wakeType != "incoming_sms" || ev.callID != "sms-1" {
			t.Fatalf("unexpected sms wake event: %+v", ev)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("timed out waiting for incoming_sms FCM fallback")
	}

	// Reconnected client must still receive sms-wire-1 from OfflineQueue because zombie socket never ACKed.
	freshWS := dialWS(t, ts.URL, clTok)
	sms := readUntil(t, freshWS, 2*time.Second, func(m SignalMessage) bool { return m.ID == "sms-wire-1" })
	if sms.Event != "sms.received" || sms.Ciphertext != "ZW5jcnlwdGVkLXNtcw==" {
		t.Fatalf("unexpected queued sms envelope: %+v", sms)
	}
	_ = freshWS.WriteJSON(SignalMessage{V: 1, Type: "ack", ID: "sms-wire-1", CallID: "sms-1"})
}

package fcm

import (
	"context"
	"crypto/rand"
	"crypto/rsa"
	"crypto/x509"
	"encoding/json"
	"encoding/pem"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"

	"volte-to-webrtc/server/internal/store"
)

func makeTestServiceAccountJSON(t *testing.T, tokenURI string) []byte {
	t.Helper()
	key, err := rsa.GenerateKey(rand.Reader, 2048)
	if err != nil {
		t.Fatalf("generate rsa key: %v", err)
	}
	pkcs8, err := x509.MarshalPKCS8PrivateKey(key)
	if err != nil {
		t.Fatalf("marshal pkcs8: %v", err)
	}
	pemBytes := pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: pkcs8})

	raw, err := json.Marshal(ServiceAccount{
		ProjectID:   "volte-test-proj",
		ClientEmail: "fcm@volte-test-proj.iam.gserviceaccount.com",
		PrivateKey:  string(pemBytes),
		TokenURI:    tokenURI,
	})
	if err != nil {
		t.Fatalf("marshal sa: %v", err)
	}
	return raw
}

func TestWakeCallZeroPIIAndTokenCaching(t *testing.T) {
	var oauthHits atomic.Int32
	var receivedBody map[string]any

	mockServer := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		switch r.URL.Path {
		case "/oauth/token":
			oauthHits.Add(1)
			w.Header().Set("Content-Type", "application/json")
			_ = json.NewEncoder(w).Encode(map[string]any{
				"access_token": "mock-access-token",
				"expires_in":   3600,
			})
		case "/v1/projects/volte-test-proj/messages:send":
			if r.Header.Get("Authorization") != "Bearer mock-access-token" {
				w.WriteHeader(http.StatusUnauthorized)
				return
			}
			_ = json.NewDecoder(r.Body).Decode(&receivedBody)
			w.WriteHeader(http.StatusOK)
			_, _ = w.Write([]byte(`{"name":"projects/volte-test-proj/messages/1"}`))
		default:
			w.WriteHeader(http.StatusNotFound)
		}
	}))
	defer mockServer.Close()

	fcmStore, err := store.NewFCMStore("")
	if err != nil {
		t.Fatalf("NewFCMStore: %v", err)
	}
	if err := fcmStore.Register("client-14t", "fcm-reg-token-1234567890"); err != nil {
		t.Fatalf("Register: %v", err)
	}

	saJSON := makeTestServiceAccountJSON(t, mockServer.URL+"/oauth/token")
	dispatcher, err := NewDispatcherFromJSON(saJSON, fcmStore, mockServer.URL, mockServer.Client())
	if err != nil {
		t.Fatalf("NewDispatcherFromJSON: %v", err)
	}

	if err := dispatcher.WakeCall(context.Background(), "client-14t", "call-abc-123"); err != nil {
		t.Fatalf("first WakeCall: %v", err)
	}
	if err := dispatcher.WakeCall(context.Background(), "client-14t", "call-abc-456"); err != nil {
		t.Fatalf("second WakeCall: %v", err)
	}

	if oauthHits.Load() != 1 {
		t.Fatalf("expected OAuth token to be cached (1 hit), got %d", oauthHits.Load())
	}

	msg := receivedBody["message"].(map[string]any)
	data := msg["data"].(map[string]any)
	if len(data) != 3 {
		t.Fatalf("zero-PII violation: expected only {type, callId, ts}, got %+v", data)
	}
	if data["type"] != "incoming_call" || data["callId"] != "call-abc-456" || data["ts"] == "" {
		t.Fatalf("unexpected wake data payload: %+v", data)
	}
	androidCfg := msg["android"].(map[string]any)
	if androidCfg["priority"] != "HIGH" {
		t.Fatalf("expected HIGH android priority, got %+v", androidCfg)
	}
}

func TestWakeCallPrunesUnregisteredToken(t *testing.T) {
	mockServer := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/oauth/token" {
			_ = json.NewEncoder(w).Encode(map[string]any{"access_token": "tok", "expires_in": 3600})
			return
		}
		w.WriteHeader(http.StatusNotFound)
		_, _ = w.Write([]byte(`{"error":{"status":"NOT_FOUND","details":[{"errorCode":"UNREGISTERED"}]}}`))
	}))
	defer mockServer.Close()

	fcmStore, _ := store.NewFCMStore("")
	_ = fcmStore.Register("client-stale", "stale-fcm-token-12345678")

	saJSON := makeTestServiceAccountJSON(t, mockServer.URL+"/oauth/token")
	dispatcher, err := NewDispatcherFromJSON(saJSON, fcmStore, mockServer.URL, mockServer.Client())
	if err != nil {
		t.Fatalf("NewDispatcherFromJSON: %v", err)
	}

	err = dispatcher.WakeCall(context.Background(), "client-stale", "call-1")
	if err != ErrNoFCMToken {
		t.Fatalf("expected ErrNoFCMToken on UNREGISTERED, got %v", err)
	}
	if dispatcher.CanWake("client-stale") {
		t.Fatal("expected UNREGISTERED token to be pruned from store")
	}
}

func TestWakeEventIncomingSmsZeroPII(t *testing.T) {
	var receivedBody map[string]any
	mockServer := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/oauth/token" {
			_ = json.NewEncoder(w).Encode(map[string]any{"access_token": "tok", "expires_in": 3600})
			return
		}
		_ = json.NewDecoder(r.Body).Decode(&receivedBody)
		w.WriteHeader(http.StatusOK)
		_, _ = w.Write([]byte(`{"name":"projects/volte-test-proj/messages/2"}`))
	}))
	defer mockServer.Close()

	fcmStore, _ := store.NewFCMStore("")
	_ = fcmStore.Register("client-14t", "fcm-reg-token-1234567890")
	saJSON := makeTestServiceAccountJSON(t, mockServer.URL+"/oauth/token")
	dispatcher, err := NewDispatcherFromJSON(saJSON, fcmStore, mockServer.URL, mockServer.Client())
	if err != nil {
		t.Fatalf("NewDispatcherFromJSON: %v", err)
	}

	if err := dispatcher.WakeEvent(context.Background(), "client-14t", "incoming_sms", "sms-evt-1"); err != nil {
		t.Fatalf("WakeEvent: %v", err)
	}
	msg := receivedBody["message"].(map[string]any)
	data := msg["data"].(map[string]any)
	if len(data) != 3 || data["type"] != "incoming_sms" || data["eventId"] != "sms-evt-1" || data["ts"] == "" {
		t.Fatalf("unexpected zero-PII SMS wake data: %+v", data)
	}
	androidCfg := msg["android"].(map[string]any)
	if androidCfg["ttl"] != "3600s" || androidCfg["priority"] != "HIGH" {
		t.Fatalf("unexpected android config for sms wake: %+v", androidCfg)
	}
}

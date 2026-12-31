package fcm

import (
	"bytes"
	"context"
	"crypto"
	"crypto/rand"
	"crypto/rsa"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"strconv"
	"strings"
	"sync"
	"time"

	"volte-to-webrtc/server/internal/store"
)

const (
	defaultFCMTokenURI = "https://oauth2.googleapis.com/token"
	defaultFCMAPIBase  = "https://fcm.googleapis.com"
	fcmScope           = "https://www.googleapis.com/auth/firebase.messaging"
)

var ErrNoFCMToken = errors.New("device has no registered fcm token")

type ServiceAccount struct {
	ProjectID   string `json:"project_id"`
	ClientEmail string `json:"client_email"`
	PrivateKey  string `json:"private_key"`
	TokenURI    string `json:"token_uri"`
}

type WakeDispatcher struct {
	sa         ServiceAccount
	privateKey *rsa.PrivateKey
	store      *store.FCMStore
	httpClient *http.Client
	apiBase    string

	tokMu     sync.Mutex
	tokValue  string
	tokExpiry time.Time
}

func LoadDispatcher(credPath string, fcmStore *store.FCMStore) (*WakeDispatcher, error) {
	raw, err := os.ReadFile(credPath)
	if err != nil {
		return nil, fmt.Errorf("read fcm credentials: %w", err)
	}
	return NewDispatcherFromJSON(raw, fcmStore, "", nil)
}

func NewDispatcherFromJSON(raw []byte, fcmStore *store.FCMStore, apiBase string, client *http.Client) (*WakeDispatcher, error) {
	var sa ServiceAccount
	if err := json.Unmarshal(raw, &sa); err != nil {
		return nil, fmt.Errorf("parse service account json: %w", err)
	}
	if sa.ProjectID == "" || sa.ClientEmail == "" || sa.PrivateKey == "" {
		return nil, errors.New("service account json missing project_id, client_email, or private_key")
	}
	if sa.TokenURI == "" {
		sa.TokenURI = defaultFCMTokenURI
	}
	key, err := parseRSAPrivateKey(sa.PrivateKey)
	if err != nil {
		return nil, err
	}
	if apiBase == "" {
		apiBase = defaultFCMAPIBase
	}
	if client == nil {
		transport := http.DefaultTransport.(*http.Transport).Clone()
		transport.MaxIdleConnsPerHost = 4
		transport.IdleConnTimeout = 120 * time.Second
		transport.ForceAttemptHTTP2 = true
		client = &http.Client{
			Timeout:   8 * time.Second,
			Transport: transport,
		}
	}
	return &WakeDispatcher{
		sa:         sa,
		privateKey: key,
		store:      fcmStore,
		httpClient: client,
		apiBase:    strings.TrimRight(apiBase, "/"),
	}, nil
}

func (f *WakeDispatcher) ProjectID() string {
	return f.sa.ProjectID
}

func (f *WakeDispatcher) CanWake(deviceID string) bool {
	_, ok := f.store.Lookup(deviceID)
	return ok
}

func (f *WakeDispatcher) StartTokenRefresher(ctx context.Context) {
	go func() {
		for {
			refreshCtx, cancel := context.WithTimeout(ctx, 8*time.Second)
			_, err := f.getAccessToken(refreshCtx)
			cancel()

			var wait time.Duration
			if err != nil {
				wait = 30 * time.Second
			} else {
				f.tokMu.Lock()
				remaining := time.Until(f.tokExpiry) - 6*time.Minute
				f.tokMu.Unlock()
				if remaining < 30*time.Second {
					remaining = 30 * time.Second
				}
				wait = remaining
			}

			timer := time.NewTimer(wait)
			select {
			case <-ctx.Done():
				timer.Stop()
				return
			case <-timer.C:
			}
		}
	}()
}

// WakeCall sends a zero-PII high-priority FCM data message containing only type, callId, and ts.
func (f *WakeDispatcher) WakeCall(ctx context.Context, deviceID, callID string) error {
	return f.WakeEvent(ctx, deviceID, "incoming_call", callID)
}

// WakeEvent sends a zero-PII high-priority FCM data message for calls or SMS.
// Never includes phone numbers, SMS body, or server URLs.
func (f *WakeDispatcher) WakeEvent(ctx context.Context, deviceID, wakeType, eventID string) error {
	fcmToken, ok := f.store.Lookup(deviceID)
	if !ok {
		return ErrNoFCMToken
	}
	accessToken, err := f.getAccessToken(ctx)
	if err != nil {
		return fmt.Errorf("fcm auth: %w", err)
	}

	if wakeType == "" {
		wakeType = "incoming_call"
	}
	data := map[string]string{
		"type": wakeType,
		"ts":   strconv.FormatInt(time.Now().UnixMilli(), 10),
	}
	ttl := "45s"
	if wakeType == "incoming_call" {
		data["callId"] = eventID
	} else {
		data["eventId"] = eventID
		ttl = "3600s"
	}

	msg := map[string]any{
		"message": map[string]any{
			"token": fcmToken,
			"data":  data,
			"android": map[string]any{
				"priority": "HIGH",
				"ttl":      ttl,
			},
		},
	}
	body, err := json.Marshal(msg)
	if err != nil {
		return err
	}

	endpoint := fmt.Sprintf("%s/v1/projects/%s/messages:send", f.apiBase, url.PathEscape(f.sa.ProjectID))
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, endpoint, bytes.NewReader(body))
	if err != nil {
		return err
	}
	req.Header.Set("Authorization", "Bearer "+accessToken)
	req.Header.Set("Content-Type", "application/json")

	resp, err := f.httpClient.Do(req)
	if err != nil {
		return err
	}
	defer resp.Body.Close()

	respBody, _ := io.ReadAll(io.LimitReader(resp.Body, 4096))
	if resp.StatusCode >= 200 && resp.StatusCode < 300 {
		return nil
	}
	if resp.StatusCode == http.StatusNotFound || strings.Contains(string(respBody), "UNREGISTERED") {
		f.store.RemoveIfMatches(deviceID, fcmToken)
		return ErrNoFCMToken
	}
	return fmt.Errorf("fcm send failed (HTTP %d)", resp.StatusCode)
}

func (f *WakeDispatcher) getAccessToken(ctx context.Context) (string, error) {
	f.tokMu.Lock()
	defer f.tokMu.Unlock()

	if f.tokValue != "" && time.Now().Add(5*time.Minute).Before(f.tokExpiry) {
		return f.tokValue, nil
	}

	assertion, err := f.signJWT()
	if err != nil {
		return "", err
	}
	form := url.Values{
		"grant_type": {"urn:ietf:params:oauth:grant-type:jwt-bearer"},
		"assertion":  {assertion},
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, f.sa.TokenURI, strings.NewReader(form.Encode()))
	if err != nil {
		return "", err
	}
	req.Header.Set("Content-Type", "application/x-www-form-urlencoded")

	resp, err := f.httpClient.Do(req)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()

	if resp.StatusCode != http.StatusOK {
		return "", fmt.Errorf("oauth token exchange failed (HTTP %d)", resp.StatusCode)
	}
	var out struct {
		AccessToken string `json:"access_token"`
		ExpiresIn   int    `json:"expires_in"`
	}
	if err := json.NewDecoder(io.LimitReader(resp.Body, 8192)).Decode(&out); err != nil {
		return "", err
	}
	if out.AccessToken == "" {
		return "", errors.New("empty access_token in oauth response")
	}
	ttl := time.Duration(out.ExpiresIn) * time.Second
	if ttl <= 0 {
		ttl = time.Hour
	}
	f.tokValue = out.AccessToken
	f.tokExpiry = time.Now().Add(ttl)
	return f.tokValue, nil
}

func (f *WakeDispatcher) signJWT() (string, error) {
	now := time.Now().Unix()
	headerJSON := `{"alg":"RS256","typ":"JWT"}`
	claims, err := json.Marshal(map[string]any{
		"iss":   f.sa.ClientEmail,
		"scope": fcmScope,
		"aud":   f.sa.TokenURI,
		"iat":   now,
		"exp":   now + 3600,
	})
	if err != nil {
		return "", err
	}
	unsigned := base64.RawURLEncoding.EncodeToString([]byte(headerJSON)) + "." +
		base64.RawURLEncoding.EncodeToString(claims)

	sum := sha256.Sum256([]byte(unsigned))
	sig, err := rsa.SignPKCS1v15(rand.Reader, f.privateKey, crypto.SHA256, sum[:])
	if err != nil {
		return "", err
	}
	return unsigned + "." + base64.RawURLEncoding.EncodeToString(sig), nil
}

func parseRSAPrivateKey(pemStr string) (*rsa.PrivateKey, error) {
	block, _ := pem.Decode([]byte(pemStr))
	if block == nil {
		return nil, errors.New("invalid private_key PEM")
	}
	if k, err := x509.ParsePKCS8PrivateKey(block.Bytes); err == nil {
		rsaKey, ok := k.(*rsa.PrivateKey)
		if !ok {
			return nil, errors.New("service account key is not RSA")
		}
		return rsaKey, nil
	}
	if k, err := x509.ParsePKCS1PrivateKey(block.Bytes); err == nil {
		return k, nil
	}
	return nil, errors.New("unsupported RSA private_key format")
}

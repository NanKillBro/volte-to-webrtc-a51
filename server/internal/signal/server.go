package signal

import (
	"crypto/subtle"
	"encoding/json"
	"errors"
	"io"
	"log"
	"net/http"
	"strings"
	"sync"
	"time"

	"github.com/gorilla/websocket"
	"volte-to-webrtc/server/internal/store"
	"volte-to-webrtc/server/internal/turnserver"
)

const (
	DefaultPairTTL     = 5 * time.Minute
	MaxPairTTL         = 15 * time.Minute
	MaxBootstrapBytes  = 8192
	MinICETTLSeconds   = 60
	MaxICETTLSeconds   = 3600
	DefaultICETTL      = 600 * time.Second
)

type ICEIssuer interface {
	IssueCredentials(ttl time.Duration, relayOnly bool) (turnserver.Credentials, error)
}

type Config struct {
	AdminSecret    string
	PublicWSURL    string
	TrustProxy     bool
	PingInterval   time.Duration
	WakeAckTimeout time.Duration
	RatePerMinute  float64
	RateBurst      float64
	AllowedOrigins []string
}

type pairingTicket struct {
	Code          string
	Role          string
	DeviceID      string
	Label         string
	BootstrapBlob string
	ExpiresAt     time.Time
}

type Server struct {
	cfg      Config
	devices  *store.DeviceStore
	fcmStore *store.FCMStore
	waker    CallWaker
	ice      ICEIssuer
	hub      *Hub
	limiter  *RateLimiter

	pairMu   sync.Mutex
	pairings map[string]pairingTicket

	upgrader websocket.Upgrader
}

func NewServer(cfg Config, devices *store.DeviceStore, queue *store.OfflineQueue) *Server {
	if cfg.RatePerMinute <= 0 {
		cfg.RatePerMinute = 60
	}
	if cfg.RateBurst <= 0 {
		cfg.RateBurst = 20
	}

	allowed := make(map[string]struct{}, len(cfg.AllowedOrigins))
	for _, o := range cfg.AllowedOrigins {
		if trimmed := strings.TrimSpace(o); trimmed != "" {
			allowed[trimmed] = struct{}{}
		}
	}

	s := &Server{
		cfg:      cfg,
		devices:  devices,
		hub:      NewHub(cfg.PingInterval, cfg.WakeAckTimeout, queue),
		limiter:  NewRateLimiter(cfg.RatePerMinute, cfg.RateBurst),
		pairings: make(map[string]pairingTicket),
		upgrader: websocket.Upgrader{
			ReadBufferSize:  4096,
			WriteBufferSize: 4096,
			// Native Android clients omit Origin; reject arbitrary cross-site browser upgrades.
			CheckOrigin: func(r *http.Request) bool {
				origin := r.Header.Get("Origin")
				if origin == "" {
					return true
				}
				_, ok := allowed[origin]
				return ok
			},
		},
	}
	return s
}

func (s *Server) Hub() *Hub {
	return s.hub
}

func (s *Server) SetFCM(fcmStore *store.FCMStore, waker CallWaker) {
	s.fcmStore = fcmStore
	s.waker = waker
	s.hub.SetWaker(fcmStore, waker)
}

func (s *Server) SetICEIssuer(issuer ICEIssuer) {
	s.ice = issuer
}

func (s *Server) Handler() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /healthz", s.handleHealth)

	// Admin & pairing bootstrap
	mux.HandleFunc("POST /api/v1/admin/devices", s.handleAdminIssueDevice)
	mux.HandleFunc("GET /api/v1/admin/devices", s.handleAdminListDevices)
	mux.HandleFunc("POST /api/v1/admin/devices/revoke", s.handleAdminRevokeDevice)
	mux.HandleFunc("POST /api/v1/admin/pair", s.handleAdminCreatePair)
	mux.HandleFunc("POST /api/v1/pair/redeem", s.handleRedeemPair)

	// Authenticated device endpoints
	mux.HandleFunc("GET /ws", s.handleWS)
	mux.HandleFunc("GET /api/v1/status", s.handleStatus)
	mux.HandleFunc("POST /api/v1/ice-credentials", s.handleICECredentials)
	mux.HandleFunc("POST /api/v1/fcm/register", s.handleRegisterFCM)
	mux.HandleFunc("POST /api/v1/fcm/unregister", s.handleUnregisterFCM)

	return mux
}

func (s *Server) handleHealth(w http.ResponseWriter, _ *http.Request) {
	writeJSON(w, http.StatusOK, map[string]string{"status": "ok"})
}

func (s *Server) handleAdminIssueDevice(w http.ResponseWriter, r *http.Request) {
	if !s.allowRequest(r, "admin") {
		writeJSON(w, http.StatusTooManyRequests, map[string]string{"result": "RATE_LIMITED"})
		return
	}
	if !s.checkAdminAuth(r) {
		writeJSON(w, http.StatusUnauthorized, map[string]string{"result": "UNAUTHORIZED"})
		return
	}

	var req struct {
		DeviceID string `json:"deviceId"`
		Role     string `json:"role"`
		Label    string `json:"label"`
	}
	if !decodeJSONBody(w, r, &req) {
		return
	}
	if !store.ValidRole(req.Role) || len(req.DeviceID) > 128 || len(req.Label) > 128 {
		writeJSON(w, http.StatusBadRequest, map[string]string{"result": "INVALID_REQUEST"})
		return
	}

	rec, token, err := s.devices.Issue(req.DeviceID, req.Role, req.Label)
	if err != nil {
		log.Printf("issue device failed: %v", err)
		writeJSON(w, http.StatusInternalServerError, map[string]string{"result": "ERROR"})
		return
	}

	writeJSON(w, http.StatusOK, map[string]any{
		"result":   "OK",
		"deviceId": rec.DeviceID,
		"role":     rec.Role,
		"label":    rec.Label,
		"token":    token,
		"wsUrl":    s.wsURLFor(r),
	})
}

func (s *Server) handleAdminListDevices(w http.ResponseWriter, r *http.Request) {
	if !s.allowRequest(r, "admin") {
		writeJSON(w, http.StatusTooManyRequests, map[string]string{"result": "RATE_LIMITED"})
		return
	}
	if !s.checkAdminAuth(r) {
		writeJSON(w, http.StatusUnauthorized, map[string]string{"result": "UNAUTHORIZED"})
		return
	}

	writeJSON(w, http.StatusOK, map[string]any{
		"result":   "OK",
		"devices":  s.devices.List(),
		"presence": s.hub.PresenceSnapshot(),
	})
}

func (s *Server) handleAdminRevokeDevice(w http.ResponseWriter, r *http.Request) {
	if !s.allowRequest(r, "admin") {
		writeJSON(w, http.StatusTooManyRequests, map[string]string{"result": "RATE_LIMITED"})
		return
	}
	if !s.checkAdminAuth(r) {
		writeJSON(w, http.StatusUnauthorized, map[string]string{"result": "UNAUTHORIZED"})
		return
	}

	var req struct {
		DeviceID string `json:"deviceId"`
		Token    string `json:"token"`
	}
	if !decodeJSONBody(w, r, &req) {
		return
	}

	var revokedID string
	var err error
	switch {
	case req.DeviceID != "":
		revokedID = strings.TrimSpace(req.DeviceID)
		err = s.devices.RevokeByID(revokedID)
	case req.Token != "":
		revokedID, err = s.devices.RevokeByToken(req.Token)
	default:
		writeJSON(w, http.StatusBadRequest, map[string]string{"result": "INVALID_REQUEST"})
		return
	}

	if err != nil {
		writeJSON(w, http.StatusNotFound, map[string]string{"result": "NOT_FOUND"})
		return
	}

	s.hub.DisconnectDevice(revokedID, "device revoked")
	if s.fcmStore != nil {
		_ = s.fcmStore.Unregister(revokedID)
	}
	writeJSON(w, http.StatusOK, map[string]string{
		"result":   "OK",
		"deviceId": revokedID,
	})
}

func (s *Server) handleAdminCreatePair(w http.ResponseWriter, r *http.Request) {
	if !s.allowRequest(r, "admin") {
		writeJSON(w, http.StatusTooManyRequests, map[string]string{"result": "RATE_LIMITED"})
		return
	}
	if !s.checkAdminAuth(r) {
		writeJSON(w, http.StatusUnauthorized, map[string]string{"result": "UNAUTHORIZED"})
		return
	}

	var req struct {
		Role          string `json:"role"`
		DeviceID      string `json:"deviceId"`
		Label         string `json:"label"`
		BootstrapBlob string `json:"bootstrapBlob"`
		TTLSeconds    int    `json:"ttlSeconds"`
	}
	if !decodeJSONBody(w, r, &req) {
		return
	}
	if !store.ValidRole(req.Role) || len(req.DeviceID) > 128 || len(req.Label) > 128 || len(req.BootstrapBlob) > MaxBootstrapBytes {
		writeJSON(w, http.StatusBadRequest, map[string]string{"result": "INVALID_REQUEST"})
		return
	}

	ttl := DefaultPairTTL
	if req.TTLSeconds > 0 {
		ttl = time.Duration(req.TTLSeconds) * time.Second
		if ttl > MaxPairTTL {
			ttl = MaxPairTTL
		}
	}

	code, err := store.RandomHex(24)
	if err != nil {
		writeJSON(w, http.StatusInternalServerError, map[string]string{"result": "ERROR"})
		return
	}

	now := time.Now().UTC()
	ticket := pairingTicket{
		Code:          code,
		Role:          req.Role,
		DeviceID:      strings.TrimSpace(req.DeviceID),
		Label:         strings.TrimSpace(req.Label),
		BootstrapBlob: req.BootstrapBlob,
		ExpiresAt:     now.Add(ttl),
	}

	s.pairMu.Lock()
	for k, t := range s.pairings {
		if now.After(t.ExpiresAt) {
			delete(s.pairings, k)
		}
	}
	s.pairings[code] = ticket
	s.pairMu.Unlock()

	writeJSON(w, http.StatusOK, map[string]any{
		"result":    "OK",
		"pairCode":  code,
		"wsUrl":     s.wsURLFor(r),
		"expiresAt": ticket.ExpiresAt.Format(time.RFC3339),
	})
}

func (s *Server) handleRedeemPair(w http.ResponseWriter, r *http.Request) {
	if !s.allowRequest(r, "pair_redeem") {
		writeJSON(w, http.StatusTooManyRequests, map[string]string{"result": "RATE_LIMITED"})
		return
	}

	var req struct {
		PairCode string `json:"pairCode"`
		Label    string `json:"label"`
	}
	if !decodeJSONBody(w, r, &req) {
		return
	}
	provided := strings.TrimSpace(req.PairCode)
	if len(provided) < 16 || len(provided) > 128 || len(req.Label) > 128 {
		writeJSON(w, http.StatusBadRequest, map[string]string{"result": "INVALID_PAIR_CODE"})
		return
	}

	now := time.Now().UTC()
	var matched pairingTicket
	found := false

	s.pairMu.Lock()
	for k, t := range s.pairings {
		if now.After(t.ExpiresAt) {
			delete(s.pairings, k)
			continue
		}
		if subtle.ConstantTimeCompare([]byte(provided), []byte(t.Code)) == 1 {
			matched = t
			found = true
			delete(s.pairings, k)
		}
	}
	s.pairMu.Unlock()

	if !found {
		writeJSON(w, http.StatusUnauthorized, map[string]string{"result": "INVALID_OR_EXPIRED_PAIR_CODE"})
		return
	}

	label := matched.Label
	if strings.TrimSpace(req.Label) != "" {
		label = strings.TrimSpace(req.Label)
	}

	rec, token, err := s.devices.Issue(matched.DeviceID, matched.Role, label)
	if err != nil {
		log.Printf("redeem pair issue device failed: %v", err)
		writeJSON(w, http.StatusInternalServerError, map[string]string{"result": "ERROR"})
		return
	}

	resp := map[string]any{
		"result":   "OK",
		"deviceId": rec.DeviceID,
		"role":     rec.Role,
		"label":    rec.Label,
		"token":    token,
		"wsUrl":    s.wsURLFor(r),
	}
	if matched.BootstrapBlob != "" {
		resp["bootstrapBlob"] = matched.BootstrapBlob
	}
	writeJSON(w, http.StatusOK, resp)
}

func (s *Server) handleWS(w http.ResponseWriter, r *http.Request) {
	if !s.allowRequest(r, "ws") {
		writeJSON(w, http.StatusTooManyRequests, map[string]string{"result": "RATE_LIMITED"})
		return
	}
	rec, ok := s.authenticateDevice(w, r)
	if !ok {
		return
	}

	conn, err := s.upgrader.Upgrade(w, r, nil)
	if err != nil {
		return
	}
	s.hub.ServeConn(rec, conn)
}

func (s *Server) handleStatus(w http.ResponseWriter, r *http.Request) {
	if !s.allowRequest(r, "status") {
		writeJSON(w, http.StatusTooManyRequests, map[string]string{"result": "RATE_LIMITED"})
		return
	}
	rec, ok := s.authenticateDevice(w, r)
	if !ok {
		return
	}
	presence := s.hub.PresenceSnapshot()
	writeJSON(w, http.StatusOK, map[string]any{
		"result":        "OK",
		"deviceId":      rec.DeviceID,
		"role":          rec.Role,
		"gatewayOnline": presence.GatewayOnline,
		"clientsOnline": presence.ClientsOnline,
		"turnEnabled":   s.ice != nil,
		"fcmEnabled":    s.waker != nil,
	})
}

func (s *Server) handleICECredentials(w http.ResponseWriter, r *http.Request) {
	if !s.allowRequest(r, "ice") {
		writeJSON(w, http.StatusTooManyRequests, map[string]string{"result": "RATE_LIMITED"})
		return
	}
	if _, ok := s.authenticateDevice(w, r); !ok {
		return
	}
	if s.ice == nil {
		writeJSON(w, http.StatusNotImplemented, map[string]string{"result": "TURN_NOT_CONFIGURED"})
		return
	}

	var req struct {
		TTLSeconds int  `json:"ttlSeconds"`
		RelayOnly  bool `json:"relayOnly"`
	}
	// Body is optional; treat empty body as defaults.
	if r.Body != nil {
		body, err := io.ReadAll(io.LimitReader(r.Body, 4096))
		if err != nil {
			writeJSON(w, http.StatusBadRequest, map[string]string{"result": "INVALID_BODY"})
			return
		}
		if len(strings.TrimSpace(string(body))) > 0 {
			if err := json.Unmarshal(body, &req); err != nil {
				writeJSON(w, http.StatusBadRequest, map[string]string{"result": "INVALID_JSON"})
				return
			}
		}
	}

	ttl := DefaultICETTL
	if req.TTLSeconds > 0 {
		clamped := req.TTLSeconds
		if clamped < MinICETTLSeconds {
			clamped = MinICETTLSeconds
		}
		if clamped > MaxICETTLSeconds {
			clamped = MaxICETTLSeconds
		}
		ttl = time.Duration(clamped) * time.Second
	}

	creds, err := s.ice.IssueCredentials(ttl, req.RelayOnly)
	if err != nil {
		log.Printf("issue ice credentials failed: %v", err)
		writeJSON(w, http.StatusInternalServerError, map[string]string{"result": "ERROR"})
		return
	}

	writeJSON(w, http.StatusOK, map[string]any{
		"result":     "OK",
		"urls":       creds.URLs,
		"username":   creds.Username,
		"credential": creds.Credential,
		"ttlSeconds": creds.TTLSeconds,
		"relayOnly":  creds.RelayOnly,
	})
}

func (s *Server) handleRegisterFCM(w http.ResponseWriter, r *http.Request) {
	if !s.allowRequest(r, "fcm") {
		writeJSON(w, http.StatusTooManyRequests, map[string]string{"result": "RATE_LIMITED"})
		return
	}
	rec, ok := s.authenticateDevice(w, r)
	if !ok {
		return
	}
	if rec.Role != store.RoleClient {
		writeJSON(w, http.StatusForbidden, map[string]string{"result": "CLIENT_ROLE_REQUIRED"})
		return
	}
	if s.fcmStore == nil || s.waker == nil {
		writeJSON(w, http.StatusNotImplemented, map[string]string{"result": "FCM_NOT_CONFIGURED"})
		return
	}

	var req struct {
		FCMToken string `json:"fcmToken"`
	}
	if !decodeJSONBody(w, r, &req) {
		return
	}
	tok := strings.TrimSpace(req.FCMToken)
	if len(tok) < 16 || len(tok) > 4096 {
		writeJSON(w, http.StatusBadRequest, map[string]string{"result": "INVALID_FCM_TOKEN"})
		return
	}
	if err := s.fcmStore.Register(rec.DeviceID, tok); err != nil {
		log.Printf("register fcm token failed: %v", err)
		writeJSON(w, http.StatusInternalServerError, map[string]string{"result": "ERROR"})
		return
	}
	writeJSON(w, http.StatusOK, map[string]string{"result": "OK"})
}

func (s *Server) handleUnregisterFCM(w http.ResponseWriter, r *http.Request) {
	if !s.allowRequest(r, "fcm") {
		writeJSON(w, http.StatusTooManyRequests, map[string]string{"result": "RATE_LIMITED"})
		return
	}
	rec, ok := s.authenticateDevice(w, r)
	if !ok {
		return
	}
	if rec.Role != store.RoleClient {
		writeJSON(w, http.StatusForbidden, map[string]string{"result": "CLIENT_ROLE_REQUIRED"})
		return
	}
	if s.fcmStore == nil {
		writeJSON(w, http.StatusNotImplemented, map[string]string{"result": "FCM_NOT_CONFIGURED"})
		return
	}
	if err := s.fcmStore.Unregister(rec.DeviceID); err != nil {
		log.Printf("unregister fcm token failed: %v", err)
		writeJSON(w, http.StatusInternalServerError, map[string]string{"result": "ERROR"})
		return
	}
	writeJSON(w, http.StatusOK, map[string]string{"result": "OK"})
}

func (s *Server) checkAdminAuth(r *http.Request) bool {
	if s.cfg.AdminSecret == "" {
		return false
	}
	provided, ok := extractBearer(r)
	if !ok {
		return false
	}
	return subtle.ConstantTimeCompare([]byte(provided), []byte(s.cfg.AdminSecret)) == 1
}

func (s *Server) authenticateDevice(w http.ResponseWriter, r *http.Request) (store.DeviceRecord, bool) {
	token, ok := extractBearer(r)
	if !ok {
		writeJSON(w, http.StatusUnauthorized, map[string]string{"result": "UNAUTHORIZED"})
		return store.DeviceRecord{}, false
	}
	rec, err := s.devices.Lookup(token)
	if errors.Is(err, store.ErrRevokedToken) {
		writeJSON(w, http.StatusGone, map[string]string{"result": "DEVICE_REVOKED"})
		return store.DeviceRecord{}, false
	}
	if err != nil {
		writeJSON(w, http.StatusUnauthorized, map[string]string{"result": "UNAUTHORIZED"})
		return store.DeviceRecord{}, false
	}
	return rec, true
}

func (s *Server) allowRequest(r *http.Request, scope string) bool {
	ip := ClientIP(r, s.cfg.TrustProxy)
	return s.limiter.Allow(scope + ":" + ip)
}

func (s *Server) wsURLFor(r *http.Request) string {
	if s.cfg.PublicWSURL != "" {
		return s.cfg.PublicWSURL
	}
	scheme := "ws"
	if r.TLS != nil || strings.EqualFold(r.Header.Get("X-Forwarded-Proto"), "https") {
		scheme = "wss"
	}
	return scheme + "://" + r.Host + "/ws"
}

func extractBearer(r *http.Request) (string, bool) {
	auth := r.Header.Get("Authorization")
	const prefix = "Bearer "
	if !strings.HasPrefix(auth, prefix) {
		return "", false
	}
	tok := strings.TrimSpace(auth[len(prefix):])
	if tok == "" {
		return "", false
	}
	return tok, true
}

func decodeJSONBody(w http.ResponseWriter, r *http.Request, dst any) bool {
	if r.Body == nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"result": "EMPTY_BODY"})
		return false
	}
	dec := json.NewDecoder(io.LimitReader(r.Body, 64*1024))
	if err := dec.Decode(dst); err != nil {
		writeJSON(w, http.StatusBadRequest, map[string]string{"result": "INVALID_JSON"})
		return false
	}
	return true
}

func writeJSON(w http.ResponseWriter, status int, payload any) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(payload)
}

package main

import (
	"context"
	"log"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"time"

	"volte-to-webrtc/server/internal/fcm"
	sig "volte-to-webrtc/server/internal/signal"
	"volte-to-webrtc/server/internal/store"
	"volte-to-webrtc/server/internal/turnserver"
)

func main() {
	addr := envOr("VOLTE_LISTEN", ":8080")
	adminSecret := os.Getenv("VOLTE_ADMIN_SECRET")
	if len(adminSecret) < 24 {
		log.Fatal("VOLTE_ADMIN_SECRET must be set and at least 24 characters long")
	}

	dataDir := envOr("VOLTE_DATA_DIR", "/data")
	devicesPath := envOr("VOLTE_DEVICES_PATH", filepath.Join(dataDir, "devices.json"))
	queuePath := envOr("VOLTE_QUEUE_PATH", filepath.Join(dataDir, "queue.json"))
	publicWSURL := os.Getenv("VOLTE_PUBLIC_WS_URL")
	trustProxy := envBool("VOLTE_TRUST_PROXY", false)
	pingSec := envInt("VOLTE_WS_PING_SECONDS", 45)
	wakeAckMs := envInt("VOLTE_WAKE_ACK_MS", 1500)
	allowedOrigins := splitCSV(os.Getenv("VOLTE_ALLOWED_ORIGINS"))

	devices, err := store.NewDeviceStore(devicesPath)
	if err != nil {
		log.Fatalf("load device store: %v", err)
	}
	queue, err := store.NewOfflineQueue(queuePath, store.DefaultMaxQueuedPerTarget, store.DefaultQueueItemTTL)
	if err != nil {
		log.Fatalf("load offline queue: %v", err)
	}

	srv := sig.NewServer(sig.Config{
		AdminSecret:    adminSecret,
		PublicWSURL:    publicWSURL,
		TrustProxy:     trustProxy,
		PingInterval:   time.Duration(pingSec) * time.Second,
		WakeAckTimeout: time.Duration(wakeAckMs) * time.Millisecond,
		AllowedOrigins: allowedOrigins,
	}, devices, queue)

	bgCtx, bgCancel := context.WithCancel(context.Background())
	defer bgCancel()

	if fcmCreds := os.Getenv("VOLTE_FCM_CREDENTIALS"); fcmCreds != "" {
		fcmTokensPath := envOr("VOLTE_FCM_TOKENS_PATH", filepath.Join(dataDir, "fcm_tokens.json"))
		fcmStore, err := store.NewFCMStore(fcmTokensPath)
		if err != nil {
			log.Fatalf("load fcm store: %v", err)
		}
		dispatcher, err := fcm.LoadDispatcher(fcmCreds, fcmStore)
		if err != nil {
			log.Fatalf("load fcm credentials: %v", err)
		}
		dispatcher.StartTokenRefresher(bgCtx)
		srv.SetFCM(fcmStore, dispatcher)
		log.Printf("FCM wake enabled (project=%s)", dispatcher.ProjectID())
	}

	var turnSrv *turnserver.Server
	if envBool("VOLTE_TURN_ENABLED", false) {
		turnSecret := os.Getenv("VOLTE_TURN_SECRET")
		if len(turnSecret) < 24 {
			log.Fatal("VOLTE_TURN_SECRET must be set and at least 24 characters long when VOLTE_TURN_ENABLED=true")
		}
		publicIP := os.Getenv("VOLTE_TURN_PUBLIC_IP")
		if publicIP == "" {
			log.Fatal("VOLTE_TURN_PUBLIC_IP must be set when VOLTE_TURN_ENABLED=true")
		}
		turnCfg := turnserver.Config{
			ListenAddr:        envOr("VOLTE_TURN_LISTEN", "0.0.0.0:3478"),
			PublicIP:          publicIP,
			PublicHost:        envOr("VOLTE_TURN_PUBLIC_HOST", publicIP),
			PublicPort:        envInt("VOLTE_TURN_PUBLIC_PORT", 3478),
			Realm:             envOr("VOLTE_TURN_REALM", "volte-to-webrtc"),
			SharedSecret:      turnSecret,
			MinPort:           uint16(envInt("VOLTE_TURN_MIN_PORT", 49152)),
			MaxPort:           uint16(envInt("VOLTE_TURN_MAX_PORT", 49252)),
			DefaultTTL:        time.Duration(envInt("VOLTE_TURN_TTL_SECONDS", 600)) * time.Second,
			AllowPrivatePeers: envBool("VOLTE_TURN_ALLOW_PRIVATE_PEERS", false),
		}
		turnSrv, err = turnserver.Start(turnCfg)
		if err != nil {
			log.Fatalf("start embedded turn server: %v", err)
		}
		srv.SetICEIssuer(turnSrv)
		log.Printf("Embedded STUN/TURN enabled on %s (public=%s:%d, relay=%d-%d)",
			turnCfg.ListenAddr, turnCfg.PublicHost, turnCfg.PublicPort, turnCfg.MinPort, turnCfg.MaxPort)
	}

	httpSrv := &http.Server{
		Addr:              addr,
		Handler:           srv.Handler(),
		ReadHeaderTimeout: 10 * time.Second,
		IdleTimeout:       120 * time.Second,
	}

	go func() {
		log.Printf("volte-to-webrtc server listening on %s", addr)
		if err := httpSrv.ListenAndServe(); err != nil && err != http.ErrServerClosed {
			log.Fatalf("listen: %v", err)
		}
	}()

	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, syscall.SIGINT, syscall.SIGTERM)
	<-sigCh

	log.Printf("shutting down...")
	bgCancel()
	srv.Hub().CloseAll()
	if turnSrv != nil {
		_ = turnSrv.Close()
	}

	ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
	defer cancel()
	_ = httpSrv.Shutdown(ctx)
}

func envOr(k, fallback string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return fallback
}

func envInt(k string, fallback int) int {
	v := os.Getenv(k)
	if v == "" {
		return fallback
	}
	n, err := strconv.Atoi(v)
	if err != nil || n <= 0 {
		return fallback
	}
	return n
}

func envBool(k string, fallback bool) bool {
	v := strings.TrimSpace(strings.ToLower(os.Getenv(k)))
	switch v {
	case "1", "true", "yes":
		return true
	case "0", "false", "no":
		return false
	default:
		return fallback
	}
}

func splitCSV(v string) []string {
	if strings.TrimSpace(v) == "" {
		return nil
	}
	parts := strings.Split(v, ",")
	out := make([]string, 0, len(parts))
	for _, p := range parts {
		if t := strings.TrimSpace(p); t != "" {
			out = append(out, t)
		}
	}
	return out
}

package turnserver

import (
	"crypto/hmac"
	"crypto/rand"
	"crypto/sha1"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"net"
	"strconv"
	"strings"
	"time"

	"github.com/pion/turn/v4"
)

type Config struct {
	ListenAddr        string
	PublicIP          string
	PublicHost        string
	PublicPort        int
	Realm             string
	SharedSecret      string
	MinPort           uint16
	MaxPort           uint16
	DefaultTTL        time.Duration
	AllowPrivatePeers bool
}

type Credentials struct {
	URLs       []string `json:"urls"`
	Username   string   `json:"username"`
	Credential string   `json:"credential"`
	TTLSeconds int      `json:"ttlSeconds"`
	RelayOnly  bool     `json:"relayOnly"`
}

type Server struct {
	cfg      Config
	listener net.PacketConn
	server   *turn.Server
	nowFunc  func() time.Time
}

func Start(cfg Config) (*Server, error) {
	if cfg.SharedSecret == "" {
		return nil, errors.New("turn shared secret is required")
	}
	if cfg.PublicIP == "" {
		return nil, errors.New("turn public IP is required")
	}
	relayIP := net.ParseIP(cfg.PublicIP)
	if relayIP == nil {
		return nil, fmt.Errorf("invalid turn public IP: %q", cfg.PublicIP)
	}
	if cfg.ListenAddr == "" {
		cfg.ListenAddr = "0.0.0.0:3478"
	}
	if cfg.Realm == "" {
		cfg.Realm = "volte-to-webrtc"
	}
	if cfg.DefaultTTL <= 0 {
		cfg.DefaultTTL = 10 * time.Minute
	}

	udpListener, err := net.ListenPacket("udp4", cfg.ListenAddr)
	if err != nil {
		return nil, fmt.Errorf("listen turn udp %s: %w", cfg.ListenAddr, err)
	}

	if cfg.PublicPort <= 0 {
		if udpAddr, ok := udpListener.LocalAddr().(*net.UDPAddr); ok {
			cfg.PublicPort = udpAddr.Port
		} else {
			cfg.PublicPort = 3478
		}
	}
	if cfg.PublicHost == "" {
		cfg.PublicHost = cfg.PublicIP
	}

	s := &Server{
		cfg:      cfg,
		listener: udpListener,
		nowFunc:  time.Now,
	}

	var gen turn.RelayAddressGenerator
	if cfg.MinPort > 0 && cfg.MaxPort >= cfg.MinPort {
		gen = &turn.RelayAddressGeneratorPortRange{
			RelayAddress: relayIP,
			Address:      "0.0.0.0",
			MinPort:      cfg.MinPort,
			MaxPort:      cfg.MaxPort,
		}
	} else {
		gen = &turn.RelayAddressGeneratorStatic{
			RelayAddress: relayIP,
			Address:      "0.0.0.0",
		}
	}

	tSrv, err := turn.NewServer(turn.ServerConfig{
		Realm:       cfg.Realm,
		AuthHandler: s.AuthHandler,
		PacketConnConfigs: []turn.PacketConnConfig{
			{
				PacketConn:            udpListener,
				RelayAddressGenerator: gen,
				PermissionHandler:     s.PermissionHandler,
			},
		},
	})
	if err != nil {
		_ = udpListener.Close()
		return nil, fmt.Errorf("start pion/turn server: %w", err)
	}

	s.server = tSrv
	return s, nil
}

func (s *Server) LocalAddr() net.Addr {
	if s.listener == nil {
		return nil
	}
	return s.listener.LocalAddr()
}

func (s *Server) Close() error {
	if s.server != nil {
		return s.server.Close()
	}
	if s.listener != nil {
		return s.listener.Close()
	}
	return nil
}

func (s *Server) IssueCredentials(ttl time.Duration, relayOnly bool) (Credentials, error) {
	if ttl <= 0 {
		ttl = s.cfg.DefaultTTL
	}
	username, password, err := GenerateEphemeralCredentials(s.cfg.SharedSecret, s.nowFunc(), ttl)
	if err != nil {
		return Credentials{}, err
	}
	hostPort := net.JoinHostPort(s.cfg.PublicHost, strconv.Itoa(s.cfg.PublicPort))
	urls := []string{
		"stun:" + hostPort,
		"turn:" + hostPort + "?transport=udp",
	}
	return Credentials{
		URLs:       urls,
		Username:   username,
		Credential: password,
		TTLSeconds: int(ttl.Seconds()),
		RelayOnly:  relayOnly,
	}, nil
}

func (s *Server) AuthHandler(username, realm string, _ net.Addr) ([]byte, bool) {
	return AuthenticateUsername(s.cfg.SharedSecret, s.cfg.Realm, username, realm, s.nowFunc())
}

// PermissionHandler blocks relaying to loopback, link-local, multicast, or private IPs unless explicitly enabled.
func (s *Server) PermissionHandler(_ net.Addr, peerIP net.IP) bool {
	if peerIP == nil {
		return false
	}
	if s.cfg.AllowPrivatePeers {
		return true
	}
	return IsPublicPeerIP(peerIP)
}

func GenerateEphemeralCredentials(secret string, now time.Time, ttl time.Duration) (string, string, error) {
	if secret == "" {
		return "", "", errors.New("empty turn secret")
	}
	if ttl <= 0 {
		ttl = 10 * time.Minute
	}
	nonce := make([]byte, 8)
	if _, err := rand.Read(nonce); err != nil {
		return "", "", err
	}
	expiry := now.UTC().Add(ttl).Unix()
	username := fmt.Sprintf("%d:%s", expiry, hex.EncodeToString(nonce))
	password := computeTURNPassword(secret, username)
	return username, password, nil
}

func AuthenticateUsername(secret, expectedRealm, username, realm string, now time.Time) ([]byte, bool) {
	if secret == "" || username == "" {
		return nil, false
	}
	if expectedRealm != "" && realm != expectedRealm {
		return nil, false
	}
	parts := strings.SplitN(username, ":", 2)
	if len(parts) != 2 || parts[1] == "" {
		return nil, false
	}
	expUnix, err := strconv.ParseInt(parts[0], 10, 64)
	if err != nil {
		return nil, false
	}
	if now.UTC().Unix() > expUnix {
		return nil, false
	}
	password := computeTURNPassword(secret, username)
	return turn.GenerateAuthKey(username, realm, password), true
}

func computeTURNPassword(secret, username string) string {
	mac := hmac.New(sha1.New, []byte(secret))
	_, _ = mac.Write([]byte(username))
	return base64.StdEncoding.EncodeToString(mac.Sum(nil))
}

func IsPublicPeerIP(ip net.IP) bool {
	if ip == nil {
		return false
	}
	if ip4 := ip.To4(); ip4 != nil {
		ip = ip4
	}
	if ip.IsLoopback() || ip.IsPrivate() || ip.IsLinkLocalUnicast() ||
		ip.IsLinkLocalMulticast() || ip.IsMulticast() || ip.IsUnspecified() {
		return false
	}
	// Block CGNAT 100.64.0.0/10 (RFC 6598) to prevent relaying to Tailscale or carrier-internal endpoints.
	if ip4 := ip.To4(); ip4 != nil {
		if ip4[0] == 100 && ip4[1] >= 64 && ip4[1] <= 127 {
			return false
		}
	}
	return true
}

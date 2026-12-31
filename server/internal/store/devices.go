package store

import (
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"
)

const (
	RoleGateway = "gateway"
	RoleClient  = "client"
)

var (
	ErrUnknownToken = errors.New("unknown token")
	ErrRevokedToken = errors.New("revoked token")
	ErrUnknownID    = errors.New("unknown device id")
	ErrInvalidRole  = errors.New("invalid role")
)

type DeviceRecord struct {
	DeviceID  string    `json:"deviceId"`
	Role      string    `json:"role"`
	Label     string    `json:"label,omitempty"`
	TokenHash string    `json:"tokenHash"`
	CreatedAt time.Time `json:"createdAt"`
	Revoked   bool      `json:"revoked"`
}

type DeviceSummary struct {
	DeviceID  string    `json:"deviceId"`
	Role      string    `json:"role"`
	Label     string    `json:"label,omitempty"`
	CreatedAt time.Time `json:"createdAt"`
	Revoked   bool      `json:"revoked"`
}

type DeviceStore struct {
	mu          sync.RWMutex
	path        string
	byTokenHash map[string]DeviceRecord
	byDeviceID  map[string]string
}

func NewDeviceStore(path string) (*DeviceStore, error) {
	s := &DeviceStore{
		path:        path,
		byTokenHash: make(map[string]DeviceRecord),
		byDeviceID:  make(map[string]string),
	}
	if err := s.load(); err != nil {
		return nil, err
	}
	return s, nil
}

func ValidRole(role string) bool {
	return role == RoleGateway || role == RoleClient
}

func HashToken(token string) string {
	sum := sha256.Sum256([]byte(token))
	return hex.EncodeToString(sum[:])
}

func RandomHex(numBytes int) (string, error) {
	buf := make([]byte, numBytes)
	if _, err := rand.Read(buf); err != nil {
		return "", err
	}
	return hex.EncodeToString(buf), nil
}

func (s *DeviceStore) Issue(deviceID, role, label string) (DeviceRecord, string, error) {
	if !ValidRole(role) {
		return DeviceRecord{}, "", ErrInvalidRole
	}
	deviceID = strings.TrimSpace(deviceID)
	if deviceID == "" {
		suffix, err := RandomHex(8)
		if err != nil {
			return DeviceRecord{}, "", err
		}
		deviceID = role + "-" + suffix
	}
	label = strings.TrimSpace(label)

	token, err := RandomHex(32)
	if err != nil {
		return DeviceRecord{}, "", err
	}
	hash := HashToken(token)

	rec := DeviceRecord{
		DeviceID:  deviceID,
		Role:      role,
		Label:     label,
		TokenHash: hash,
		CreatedAt: time.Now().UTC(),
		Revoked:   false,
	}

	s.mu.Lock()
	defer s.mu.Unlock()

	var prevHash string
	var prevRec DeviceRecord
	var hadPrev bool
	if oldHash, exists := s.byDeviceID[deviceID]; exists {
		prevHash = oldHash
		prevRec, hadPrev = s.byTokenHash[oldHash]
		if hadPrev {
			prevCopy := prevRec
			prevCopy.Revoked = true
			s.byTokenHash[oldHash] = prevCopy
		}
	}

	s.byTokenHash[hash] = rec
	s.byDeviceID[deviceID] = hash
	if err := s.saveLocked(); err != nil {
		delete(s.byTokenHash, hash)
		if hadPrev {
			s.byTokenHash[prevHash] = prevRec
			s.byDeviceID[deviceID] = prevHash
		} else {
			delete(s.byDeviceID, deviceID)
		}
		return DeviceRecord{}, "", err
	}
	return rec, token, nil
}

func (s *DeviceStore) Lookup(token string) (DeviceRecord, error) {
	if token == "" {
		return DeviceRecord{}, ErrUnknownToken
	}
	hash := HashToken(token)

	s.mu.RLock()
	rec, ok := s.byTokenHash[hash]
	s.mu.RUnlock()
	if !ok {
		return DeviceRecord{}, ErrUnknownToken
	}
	if rec.Revoked {
		return DeviceRecord{}, ErrRevokedToken
	}
	return rec, nil
}

func (s *DeviceStore) RevokeByToken(token string) (string, error) {
	hash := HashToken(token)
	s.mu.Lock()
	defer s.mu.Unlock()
	rec, ok := s.byTokenHash[hash]
	if !ok {
		return "", ErrUnknownToken
	}
	prev := rec
	rec.Revoked = true
	s.byTokenHash[hash] = rec
	if err := s.saveLocked(); err != nil {
		s.byTokenHash[hash] = prev
		return "", err
	}
	return rec.DeviceID, nil
}

func (s *DeviceStore) RevokeByID(deviceID string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	hash, ok := s.byDeviceID[deviceID]
	if !ok {
		return ErrUnknownID
	}
	rec, ok := s.byTokenHash[hash]
	if !ok {
		return ErrUnknownID
	}
	prev := rec
	rec.Revoked = true
	s.byTokenHash[hash] = rec
	if err := s.saveLocked(); err != nil {
		s.byTokenHash[hash] = prev
		return err
	}
	return nil
}

func (s *DeviceStore) List() []DeviceSummary {
	s.mu.RLock()
	out := make([]DeviceSummary, 0, len(s.byDeviceID))
	for _, hash := range s.byDeviceID {
		if r, ok := s.byTokenHash[hash]; ok {
			out = append(out, DeviceSummary{
				DeviceID:  r.DeviceID,
				Role:      r.Role,
				Label:     r.Label,
				CreatedAt: r.CreatedAt,
				Revoked:   r.Revoked,
			})
		}
	}
	s.mu.RUnlock()
	sort.Slice(out, func(i, j int) bool {
		return out[i].CreatedAt.Before(out[j].CreatedAt)
	})
	return out
}

func (s *DeviceStore) load() error {
	if s.path == "" {
		return nil
	}
	data, err := os.ReadFile(s.path)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	var list []DeviceRecord
	if err := json.Unmarshal(data, &list); err != nil {
		return err
	}
	for _, r := range list {
		if r.TokenHash == "" || r.DeviceID == "" {
			continue
		}
		s.byTokenHash[r.TokenHash] = r
		if curHash, exists := s.byDeviceID[r.DeviceID]; !exists {
			s.byDeviceID[r.DeviceID] = r.TokenHash
		} else if cur := s.byTokenHash[curHash]; r.CreatedAt.After(cur.CreatedAt) {
			s.byDeviceID[r.DeviceID] = r.TokenHash
		}
	}
	return nil
}

func (s *DeviceStore) saveLocked() error {
	if s.path == "" {
		return nil
	}
	list := make([]DeviceRecord, 0, len(s.byTokenHash))
	for _, r := range s.byTokenHash {
		list = append(list, r)
	}
	return atomicWriteJSON(s.path, ".devices-*.tmp", list)
}

func atomicWriteJSON(path, tmpPattern string, v any) error {
	dir := filepath.Dir(path)
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return err
	}
	data, err := json.MarshalIndent(v, "", "  ")
	if err != nil {
		return err
	}
	tmp, err := os.CreateTemp(dir, tmpPattern)
	if err != nil {
		return err
	}
	tmpName := tmp.Name()
	if _, err := tmp.Write(data); err != nil {
		_ = tmp.Close()
		_ = os.Remove(tmpName)
		return err
	}
	if err := tmp.Chmod(0o600); err != nil {
		_ = tmp.Close()
		_ = os.Remove(tmpName)
		return err
	}
	if err := tmp.Close(); err != nil {
		_ = os.Remove(tmpName)
		return err
	}
	return os.Rename(tmpName, path)
}

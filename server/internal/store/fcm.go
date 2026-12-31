package store

import (
	"encoding/json"
	"errors"
	"os"
	"sync"
	"time"
)

type FCMRecord struct {
	DeviceID  string    `json:"deviceId"`
	Token     string    `json:"token"`
	UpdatedAt time.Time `json:"updatedAt"`
}

type FCMStore struct {
	mu      sync.RWMutex
	path    string
	records map[string]FCMRecord
}

func NewFCMStore(path string) (*FCMStore, error) {
	s := &FCMStore{
		path:    path,
		records: make(map[string]FCMRecord),
	}
	if err := s.load(); err != nil {
		return nil, err
	}
	return s, nil
}

func (s *FCMStore) Register(deviceID, token string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	prev, hadPrev := s.records[deviceID]
	s.records[deviceID] = FCMRecord{
		DeviceID:  deviceID,
		Token:     token,
		UpdatedAt: time.Now().UTC(),
	}
	if err := s.saveLocked(); err != nil {
		if hadPrev {
			s.records[deviceID] = prev
		} else {
			delete(s.records, deviceID)
		}
		return err
	}
	return nil
}

func (s *FCMStore) Unregister(deviceID string) error {
	s.mu.Lock()
	defer s.mu.Unlock()
	prev, ok := s.records[deviceID]
	if !ok {
		return nil
	}
	delete(s.records, deviceID)
	if err := s.saveLocked(); err != nil {
		s.records[deviceID] = prev
		return err
	}
	return nil
}

func (s *FCMStore) Lookup(deviceID string) (string, bool) {
	s.mu.RLock()
	rec, ok := s.records[deviceID]
	s.mu.RUnlock()
	if !ok || rec.Token == "" {
		return "", false
	}
	return rec.Token, true
}

func (s *FCMStore) ListDeviceIDs() []string {
	s.mu.RLock()
	ids := make([]string, 0, len(s.records))
	for id, rec := range s.records {
		if rec.Token != "" {
			ids = append(ids, id)
		}
	}
	s.mu.RUnlock()
	return ids
}

func (s *FCMStore) RemoveIfMatches(deviceID, token string) {
	s.mu.Lock()
	defer s.mu.Unlock()
	rec, ok := s.records[deviceID]
	if !ok || rec.Token != token {
		return
	}
	delete(s.records, deviceID)
	_ = s.saveLocked()
}

func (s *FCMStore) load() error {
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
	var list []FCMRecord
	if err := json.Unmarshal(data, &list); err != nil {
		return err
	}
	for _, r := range list {
		if r.DeviceID != "" && r.Token != "" {
			s.records[r.DeviceID] = r
		}
	}
	return nil
}

func (s *FCMStore) saveLocked() error {
	if s.path == "" {
		return nil
	}
	list := make([]FCMRecord, 0, len(s.records))
	for _, r := range s.records {
		list = append(list, r)
	}
	return atomicWriteJSON(s.path, ".fcm-*.tmp", list)
}

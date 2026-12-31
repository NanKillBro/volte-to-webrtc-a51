package store

import (
	"encoding/json"
	"errors"
	"os"
	"sync"
	"time"
)

const (
	DefaultMaxQueuedPerTarget = 250
	DefaultQueueItemTTL       = 7 * 24 * time.Hour
)

type QueuedEnvelope struct {
	ID         string    `json:"id"`
	CallID     string    `json:"callId,omitempty"`
	From       string    `json:"from"`
	FromRole   string    `json:"fromRole"`
	To         string    `json:"to,omitempty"`
	TargetRole string    `json:"targetRole"`
	Event      string    `json:"event,omitempty"`
	Ciphertext string    `json:"ciphertext"`
	Nonce      string    `json:"nonce"`
	TS         int64     `json:"ts"`
	ExpiresAt  time.Time `json:"expiresAt"`
}

type OfflineQueue struct {
	mu           sync.Mutex
	path         string
	maxPerTarget int
	ttl          time.Duration
	items        []QueuedEnvelope
}

func NewOfflineQueue(path string, maxPerTarget int, ttl time.Duration) (*OfflineQueue, error) {
	if maxPerTarget <= 0 {
		maxPerTarget = DefaultMaxQueuedPerTarget
	}
	if ttl <= 0 {
		ttl = DefaultQueueItemTTL
	}
	q := &OfflineQueue{
		path:         path,
		maxPerTarget: maxPerTarget,
		ttl:          ttl,
	}
	if err := q.load(); err != nil {
		return nil, err
	}
	return q, nil
}

func (q *OfflineQueue) Enqueue(item QueuedEnvelope) error {
	now := time.Now().UTC()
	if item.ExpiresAt.IsZero() {
		item.ExpiresAt = now.Add(q.ttl)
	}
	if item.ID == "" {
		id, err := RandomHex(16)
		if err != nil {
			return err
		}
		item.ID = id
	}

	q.mu.Lock()
	defer q.mu.Unlock()

	q.pruneExpiredLocked(now)
	q.items = append(q.items, item)

	// Cap queued items per logical target (specific deviceId or role broadcast).
	targetKey := item.To
	if targetKey == "" {
		targetKey = "role:" + item.TargetRole
	}
	count := 0
	for _, it := range q.items {
		k := it.To
		if k == "" {
			k = "role:" + it.TargetRole
		}
		if k == targetKey {
			count++
		}
	}
	if count > q.maxPerTarget {
		drop := count - q.maxPerTarget
		kept := make([]QueuedEnvelope, 0, len(q.items)-drop)
		for _, it := range q.items {
			k := it.To
			if k == "" {
				k = "role:" + it.TargetRole
			}
			if k == targetKey && drop > 0 {
				drop--
				continue
			}
			kept = append(kept, it)
		}
		q.items = kept
	}

	return q.saveLocked()
}

func (q *OfflineQueue) PendingFor(deviceID, role string) []QueuedEnvelope {
	now := time.Now().UTC()
	q.mu.Lock()
	defer q.mu.Unlock()

	if q.pruneExpiredLocked(now) {
		_ = q.saveLocked()
	}

	var out []QueuedEnvelope
	for _, it := range q.items {
		if it.To != "" && it.To == deviceID {
			out = append(out, it)
		} else if it.To == "" && it.TargetRole == role {
			out = append(out, it)
		}
	}
	return out
}

func (q *OfflineQueue) Ack(id, deviceID, role string) bool {
	if id == "" {
		return false
	}
	q.mu.Lock()
	defer q.mu.Unlock()

	for i, it := range q.items {
		if it.ID != id {
			continue
		}
		allowed := (it.To != "" && it.To == deviceID) || (it.To == "" && it.TargetRole == role)
		if !allowed {
			return false
		}
		q.items = append(q.items[:i], q.items[i+1:]...)
		_ = q.saveLocked()
		return true
	}
	return false
}

func (q *OfflineQueue) pruneExpiredLocked(now time.Time) bool {
	changed := false
	kept := q.items[:0]
	for _, it := range q.items {
		if now.After(it.ExpiresAt) {
			changed = true
			continue
		}
		kept = append(kept, it)
	}
	q.items = kept
	return changed
}

func (q *OfflineQueue) load() error {
	if q.path == "" {
		return nil
	}
	data, err := os.ReadFile(q.path)
	if errors.Is(err, os.ErrNotExist) {
		return nil
	}
	if err != nil {
		return err
	}
	var list []QueuedEnvelope
	if err := json.Unmarshal(data, &list); err != nil {
		return err
	}
	now := time.Now().UTC()
	for _, it := range list {
		if !now.After(it.ExpiresAt) {
			q.items = append(q.items, it)
		}
	}
	return nil
}

func (q *OfflineQueue) saveLocked() error {
	if q.path == "" {
		return nil
	}
	return atomicWriteJSON(q.path, ".queue-*.tmp", q.items)
}

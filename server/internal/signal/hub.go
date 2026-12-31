package signal

import (
	"context"
	"encoding/json"
	"log"
	"sort"
	"sync"
	"time"

	"github.com/gorilla/websocket"
	"volte-to-webrtc/server/internal/store"
)

const (
	ProtocolVersion        = 1
	MaxWSMessageBytes      = 128 * 1024
	DefaultPingInterval    = 45 * time.Second
	DefaultWakeAckTimeout  = 1500 * time.Millisecond
	DefaultCallBufferTTL   = 60 * time.Second
	MaxBufferedPerCall     = 32
	MaxBufferedCalls       = 64
	WriteTimeout           = 10 * time.Second
)

type SignalMessage struct {
	V              int              `json:"v"`
	Type           string           `json:"type"`
	ID             string           `json:"id,omitempty"`
	CallID         string           `json:"callId,omitempty"`
	From           string           `json:"from,omitempty"`
	FromRole       string           `json:"fromRole,omitempty"`
	To             string           `json:"to,omitempty"`
	Event          string           `json:"event,omitempty"`
	QueueIfOffline bool             `json:"queueIfOffline,omitempty"`
	WakeIfOffline  bool             `json:"wakeIfOffline,omitempty"`
	Ciphertext     string           `json:"ciphertext,omitempty"`
	Nonce          string           `json:"nonce,omitempty"`
	TS             int64            `json:"ts,omitempty"`
	Presence       *PresencePayload `json:"presence,omitempty"`
	Error          string           `json:"error,omitempty"`
}

type OnlineDevice struct {
	DeviceID string `json:"deviceId"`
	Role     string `json:"role"`
}

type PresencePayload struct {
	GatewayOnline bool           `json:"gatewayOnline"`
	ClientsOnline int            `json:"clientsOnline"`
	Devices       []OnlineDevice `json:"devices"`
}

type CallWaker interface {
	WakeCall(ctx context.Context, deviceID, callID string) error
	WakeEvent(ctx context.Context, deviceID, wakeType, eventID string) error
	CanWake(deviceID string) bool
}

type deviceConn struct {
	deviceID  string
	role      string
	conn      *websocket.Conn
	writeMu   sync.Mutex
	done      chan struct{}
	closeOnce sync.Once
}

func (d *deviceConn) signalDone() {
	d.closeOnce.Do(func() {
		close(d.done)
	})
}

func (d *deviceConn) sendJSON(msg SignalMessage) error {
	raw, err := json.Marshal(msg)
	if err != nil {
		return err
	}
	d.writeMu.Lock()
	defer d.writeMu.Unlock()
	_ = d.conn.SetWriteDeadline(time.Now().Add(WriteTimeout))
	return d.conn.WriteMessage(websocket.TextMessage, raw)
}

func (d *deviceConn) closeWithCode(code int, reason string) {
	d.signalDone()
	d.writeMu.Lock()
	defer d.writeMu.Unlock()
	_ = d.conn.SetWriteDeadline(time.Now().Add(2 * time.Second))
	_ = d.conn.WriteControl(
		websocket.CloseMessage,
		websocket.FormatCloseMessage(code, reason),
		time.Now().Add(2*time.Second),
	)
	_ = d.conn.Close()
}

type callBuffer struct {
	targetDevice string
	targetRole   string
	messages     []SignalMessage
	expiresAt    time.Time
}

type pendingWakeKey struct {
	deviceID string
	callID   string
}

type Hub struct {
	mu             sync.RWMutex
	conns          map[string]*deviceConn
	callBuffers    map[string]*callBuffer
	pendingWakes   map[pendingWakeKey]chan struct{}
	pingInterval   time.Duration
	wakeAckTimeout time.Duration
	callBufferTTL  time.Duration
	queue          *store.OfflineQueue
	fcmStore       *store.FCMStore
	waker          CallWaker
}

func NewHub(pingInterval, wakeAckTimeout time.Duration, queue *store.OfflineQueue) *Hub {
	if pingInterval <= 0 {
		pingInterval = DefaultPingInterval
	}
	if wakeAckTimeout <= 0 {
		wakeAckTimeout = DefaultWakeAckTimeout
	}
	return &Hub{
		conns:          make(map[string]*deviceConn),
		callBuffers:    make(map[string]*callBuffer),
		pendingWakes:   make(map[pendingWakeKey]chan struct{}),
		pingInterval:   pingInterval,
		wakeAckTimeout: wakeAckTimeout,
		callBufferTTL:  DefaultCallBufferTTL,
		queue:          queue,
	}
}

func (h *Hub) SetWaker(fcmStore *store.FCMStore, waker CallWaker) {
	h.mu.Lock()
	h.fcmStore = fcmStore
	h.waker = waker
	h.mu.Unlock()
}

func (h *Hub) PresenceSnapshot() PresencePayload {
	h.mu.RLock()
	defer h.mu.RUnlock()
	return h.presenceLocked()
}

func (h *Hub) presenceLocked() PresencePayload {
	var p PresencePayload
	p.Devices = make([]OnlineDevice, 0, len(h.conns))
	for _, dc := range h.conns {
		p.Devices = append(p.Devices, OnlineDevice{
			DeviceID: dc.deviceID,
			Role:     dc.role,
		})
		if dc.role == store.RoleGateway {
			p.GatewayOnline = true
		} else if dc.role == store.RoleClient {
			p.ClientsOnline++
		}
	}
	sort.Slice(p.Devices, func(i, j int) bool {
		return p.Devices[i].DeviceID < p.Devices[j].DeviceID
	})
	return p
}

func (h *Hub) DisconnectDevice(deviceID string, reason string) {
	h.mu.Lock()
	dc, ok := h.conns[deviceID]
	if ok {
		delete(h.conns, deviceID)
	}
	h.mu.Unlock()
	if ok {
		dc.closeWithCode(websocket.ClosePolicyViolation, reason)
		h.broadcastPresence()
	}
}

func (h *Hub) CloseAll() {
	h.mu.Lock()
	all := make([]*deviceConn, 0, len(h.conns))
	for id, dc := range h.conns {
		all = append(all, dc)
		delete(h.conns, id)
	}
	h.mu.Unlock()
	for _, dc := range all {
		dc.closeWithCode(websocket.CloseGoingAway, "server shutting down")
	}
}

func (h *Hub) ServeConn(rec store.DeviceRecord, conn *websocket.Conn) {
	conn.SetReadLimit(MaxWSMessageBytes)
	dc := &deviceConn{
		deviceID: rec.DeviceID,
		role:     rec.Role,
		conn:     conn,
		done:     make(chan struct{}),
	}

	var replaced *deviceConn
	h.mu.Lock()
	if old, ok := h.conns[rec.DeviceID]; ok {
		replaced = old
	}
	h.conns[rec.DeviceID] = dc
	h.mu.Unlock()

	if replaced != nil {
		replaced.closeWithCode(websocket.CloseGoingAway, "replaced by newer connection")
	}

	defer func() {
		dc.signalDone()
		removed := false
		h.mu.Lock()
		if cur, ok := h.conns[rec.DeviceID]; ok && cur == dc {
			delete(h.conns, rec.DeviceID)
			removed = true
		}
		h.mu.Unlock()
		_ = conn.Close()
		if removed {
			h.broadcastPresence()
		}
	}()

	readWait := h.pingInterval*2 + 15*time.Second
	_ = conn.SetReadDeadline(time.Now().Add(readWait))
	conn.SetPongHandler(func(string) error {
		return conn.SetReadDeadline(time.Now().Add(readWait))
	})

	go func() {
		ticker := time.NewTicker(h.pingInterval)
		defer ticker.Stop()
		for {
			select {
			case <-ticker.C:
				dc.writeMu.Lock()
				_ = dc.conn.SetWriteDeadline(time.Now().Add(WriteTimeout))
				err := dc.conn.WriteMessage(websocket.PingMessage, nil)
				dc.writeMu.Unlock()
				if err != nil {
					_ = dc.conn.Close()
					return
				}
			case <-dc.done:
				return
			}
		}
	}()

	h.broadcastPresence()
	h.flushBufferedCalls(dc)
	h.flushOfflineQueue(dc)

	for {
		msgType, raw, err := conn.ReadMessage()
		if err != nil {
			return
		}
		_ = conn.SetReadDeadline(time.Now().Add(readWait))
		if msgType != websocket.TextMessage {
			continue
		}

		var msg SignalMessage
		if err := json.Unmarshal(raw, &msg); err != nil {
			_ = dc.sendJSON(SignalMessage{
				V:     ProtocolVersion,
				Type:  "error",
				Error: "INVALID_JSON",
				TS:    time.Now().UnixMilli(),
			})
			continue
		}

		h.handleInbound(dc, msg)
	}
}

func (h *Hub) handleInbound(sender *deviceConn, msg SignalMessage) {
	switch msg.Type {
	case "ping":
		_ = sender.sendJSON(SignalMessage{
			V:    ProtocolVersion,
			Type: "pong",
			ID:   msg.ID,
			TS:   time.Now().UnixMilli(),
		})
	case "ack":
		if msg.CallID != "" {
			h.resolveWakeAck(sender.deviceID, msg.CallID)
		}
		if msg.ID != "" {
			h.resolveWakeAck(sender.deviceID, msg.ID)
			if h.queue != nil {
				h.queue.Ack(msg.ID, sender.deviceID, sender.role)
			}
		}
	case "envelope":
		h.handleEnvelope(sender, msg)
	default:
		_ = sender.sendJSON(SignalMessage{
			V:     ProtocolVersion,
			Type:  "error",
			ID:    msg.ID,
			Error: "UNSUPPORTED_TYPE",
			TS:    time.Now().UnixMilli(),
		})
	}
}

func (h *Hub) handleEnvelope(sender *deviceConn, msg SignalMessage) {
	if msg.Ciphertext == "" || msg.Nonce == "" {
		_ = sender.sendJSON(SignalMessage{
			V:     ProtocolVersion,
			Type:  "error",
			ID:    msg.ID,
			Error: "MISSING_CIPHERTEXT",
			TS:    time.Now().UnixMilli(),
		})
		return
	}

	// Always stamp sender identity from the authenticated connection to prevent spoofing.
	msg.V = ProtocolVersion
	msg.From = sender.deviceID
	msg.FromRole = sender.role
	if msg.TS <= 0 {
		msg.TS = time.Now().UnixMilli()
	}
	if msg.ID == "" {
		if id, err := store.RandomHex(12); err == nil {
			msg.ID = id
		}
	}

	// Any call-correlated reply from a client implicitly acknowledges a pending wake.
	if sender.role == store.RoleClient && msg.CallID != "" {
		h.resolveWakeAck(sender.deviceID, msg.CallID)
	}

	targetRole := oppositeRole(sender.role)
	if msg.CallID != "" && sender.role == store.RoleGateway {
		switch msg.Event {
		case "call.end", "call.reject", "call.missed":
			h.clearCallBuffer(msg.CallID)
		case "call.offer", "call.ice":
			h.bufferCallMessage(msg, targetRole)
		default:
			// Persistent offline-queued events (e.g. sms.received) are stored in OfflineQueue
			// rather than the 60s in-memory call buffer to avoid duplicate delivery on reconnect.
			if msg.WakeIfOffline && !msg.QueueIfOffline {
				h.bufferCallMessage(msg, targetRole)
			}
		}
	}

	// Always enqueue QueueIfOffline records before live delivery so half-open/Doze sockets
	// cannot lose SMS or missed-call envelopes; the client's immediate ACK removes the record.
	if msg.QueueIfOffline && h.queue != nil {
		if err := h.queue.Enqueue(store.QueuedEnvelope{
			ID:         msg.ID,
			CallID:     msg.CallID,
			From:       msg.From,
			FromRole:   msg.FromRole,
			To:         msg.To,
			TargetRole: targetRole,
			Event:      msg.Event,
			Ciphertext: msg.Ciphertext,
			Nonce:      msg.Nonce,
			TS:         msg.TS,
		}); err != nil {
			log.Printf("offline queue enqueue failed: %v", err)
		}
	}

	targets := h.findTargets(msg.To, targetRole, sender.deviceID)
	deliveredIDs := make(map[string]*deviceConn, len(targets))
	for _, target := range targets {
		if err := target.sendJSON(msg); err == nil {
			deliveredIDs[target.deviceID] = target
		}
	}

	wakeID := msg.CallID
	if wakeID == "" {
		wakeID = msg.ID
	}
	shouldWake := sender.role == store.RoleGateway && wakeID != "" &&
		(msg.WakeIfOffline || msg.Event == "call.offer")
	if shouldWake {
		wakeType := "incoming_call"
		if msg.Event == "sms.received" {
			wakeType = "incoming_sms"
		}
		h.triggerClientWakes(msg.To, wakeType, wakeID, deliveredIDs)
	}
}

func (h *Hub) triggerClientWakes(explicitTarget, wakeType, wakeID string, delivered map[string]*deviceConn) {
	h.mu.RLock()
	fcmStore := h.fcmStore
	waker := h.waker
	ackTimeout := h.wakeAckTimeout
	h.mu.RUnlock()

	if fcmStore == nil || waker == nil {
		return
	}

	var candidateIDs []string
	if explicitTarget != "" {
		if waker.CanWake(explicitTarget) {
			candidateIDs = []string{explicitTarget}
		}
	} else {
		candidateIDs = fcmStore.ListDeviceIDs()
	}

	for _, clientID := range candidateIDs {
		if !waker.CanWake(clientID) {
			continue
		}
		conn, wasOnline := delivered[clientID]
		if !wasOnline {
			go h.dispatchFCMWake(waker, clientID, wakeType, wakeID)
			continue
		}

		// Client appeared connected over WS; require a quick ACK or fall back to FCM for Doze/half-open sockets.
		ackCh := h.registerPendingWake(clientID, wakeID)
		go func(id string, dc *deviceConn, ch <-chan struct{}) {
			timer := time.NewTimer(ackTimeout)
			defer timer.Stop()
			select {
			case <-ch:
				return
			case <-dc.done:
				if !h.consumePendingWake(id, wakeID, ch) {
					return
				}
				h.dispatchFCMWake(waker, id, wakeType, wakeID)
			case <-timer.C:
				if !h.consumePendingWake(id, wakeID, ch) {
					return
				}
				h.evictConn(id, dc)
				h.dispatchFCMWake(waker, id, wakeType, wakeID)
			}
		}(clientID, conn, ackCh)
	}
}

func (h *Hub) dispatchFCMWake(waker CallWaker, deviceID, wakeType, wakeID string) {
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	var err error
	if wakeType == "" || wakeType == "incoming_call" {
		err = waker.WakeCall(ctx, deviceID, wakeID)
	} else {
		err = waker.WakeEvent(ctx, deviceID, wakeType, wakeID)
	}
	if err != nil {
		log.Printf("fcm wake (%s) failed for device=%s: %v", wakeType, deviceID, err)
	}
}

func (h *Hub) registerPendingWake(deviceID, callID string) chan struct{} {
	key := pendingWakeKey{deviceID: deviceID, callID: callID}
	ch := make(chan struct{})
	h.mu.Lock()
	if old, ok := h.pendingWakes[key]; ok {
		close(old)
	}
	h.pendingWakes[key] = ch
	h.mu.Unlock()
	return ch
}

func (h *Hub) resolveWakeAck(deviceID, callID string) {
	key := pendingWakeKey{deviceID: deviceID, callID: callID}
	h.mu.Lock()
	ch, ok := h.pendingWakes[key]
	if ok {
		delete(h.pendingWakes, key)
	}
	h.mu.Unlock()
	if ok {
		close(ch)
	}
}

func (h *Hub) consumePendingWake(deviceID, callID string, expected <-chan struct{}) bool {
	key := pendingWakeKey{deviceID: deviceID, callID: callID}
	h.mu.Lock()
	ch, ok := h.pendingWakes[key]
	if ok && ch == expected {
		delete(h.pendingWakes, key)
		h.mu.Unlock()
		return true
	}
	h.mu.Unlock()
	return false
}

func (h *Hub) evictConn(deviceID string, target *deviceConn) {
	h.mu.Lock()
	removed := false
	if cur, ok := h.conns[deviceID]; ok && cur == target {
		delete(h.conns, deviceID)
		removed = true
	}
	h.mu.Unlock()
	target.closeWithCode(websocket.CloseGoingAway, "wake ack timeout")
	if removed {
		h.broadcastPresence()
	}
}

func (h *Hub) bufferCallMessage(msg SignalMessage, targetRole string) {
	now := time.Now()
	h.mu.Lock()
	defer h.mu.Unlock()

	for k, buf := range h.callBuffers {
		if now.After(buf.expiresAt) {
			delete(h.callBuffers, k)
		}
	}

	buf, ok := h.callBuffers[msg.CallID]
	if !ok {
		if len(h.callBuffers) >= MaxBufferedCalls {
			var oldestKey string
			var oldestExp time.Time
			for k, b := range h.callBuffers {
				if oldestKey == "" || b.expiresAt.Before(oldestExp) {
					oldestKey = k
					oldestExp = b.expiresAt
				}
			}
			if oldestKey != "" {
				delete(h.callBuffers, oldestKey)
			}
		}
		buf = &callBuffer{
			targetDevice: msg.To,
			targetRole:   targetRole,
			expiresAt:    now.Add(h.callBufferTTL),
		}
		h.callBuffers[msg.CallID] = buf
	}
	if len(buf.messages) < MaxBufferedPerCall {
		buf.messages = append(buf.messages, msg)
		buf.expiresAt = now.Add(h.callBufferTTL)
	}
}

func (h *Hub) clearCallBuffer(callID string) {
	h.mu.Lock()
	delete(h.callBuffers, callID)
	h.mu.Unlock()
}

func (h *Hub) flushBufferedCalls(dc *deviceConn) {
	now := time.Now()
	var toSend []SignalMessage

	h.mu.Lock()
	for k, buf := range h.callBuffers {
		if now.After(buf.expiresAt) {
			delete(h.callBuffers, k)
			continue
		}
		matches := (buf.targetDevice != "" && buf.targetDevice == dc.deviceID) ||
			(buf.targetDevice == "" && buf.targetRole == dc.role)
		if matches {
			toSend = append(toSend, buf.messages...)
		}
	}
	h.mu.Unlock()

	for _, msg := range toSend {
		if err := dc.sendJSON(msg); err != nil {
			return
		}
	}
}

func (h *Hub) flushOfflineQueue(dc *deviceConn) {
	if h.queue == nil {
		return
	}
	items := h.queue.PendingFor(dc.deviceID, dc.role)
	for _, it := range items {
		msg := SignalMessage{
			V:          ProtocolVersion,
			Type:       "envelope",
			ID:         it.ID,
			CallID:     it.CallID,
			From:       it.From,
			FromRole:   it.FromRole,
			To:         it.To,
			Event:      it.Event,
			Ciphertext: it.Ciphertext,
			Nonce:      it.Nonce,
			TS:         it.TS,
		}
		if err := dc.sendJSON(msg); err != nil {
			return
		}
	}
}

func (h *Hub) findTargets(explicitTo, targetRole, excludeID string) []*deviceConn {
	h.mu.RLock()
	defer h.mu.RUnlock()

	if explicitTo != "" {
		if dc, ok := h.conns[explicitTo]; ok && dc.deviceID != excludeID {
			return []*deviceConn{dc}
		}
		return nil
	}

	var targets []*deviceConn
	for _, dc := range h.conns {
		if dc.role == targetRole && dc.deviceID != excludeID {
			targets = append(targets, dc)
		}
	}
	return targets
}

func (h *Hub) broadcastPresence() {
	h.mu.RLock()
	snapshot := h.presenceLocked()
	peers := make([]*deviceConn, 0, len(h.conns))
	for _, dc := range h.conns {
		peers = append(peers, dc)
	}
	h.mu.RUnlock()

	msg := SignalMessage{
		V:        ProtocolVersion,
		Type:     "presence",
		TS:       time.Now().UnixMilli(),
		Presence: &snapshot,
	}
	for _, dc := range peers {
		_ = dc.sendJSON(msg)
	}
}

func oppositeRole(role string) string {
	if role == store.RoleGateway {
		return store.RoleClient
	}
	return store.RoleGateway
}

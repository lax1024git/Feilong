package hub

import (
	"sync"

	"github.com/gorilla/websocket"
)

type Conn struct {
	UserID   uint
	DeviceID string
	ws       *websocket.Conn
	mu       sync.Mutex
}

func NewConn(ws *websocket.Conn, userID uint) *Conn {
	return &Conn{ws: ws, UserID: userID}
}

func (c *Conn) Send(v any) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.ws.WriteJSON(v)
}

func (c *Conn) SendRaw(typ string, payload any) error {
	return c.Send(map[string]any{"type": typ, "payload": payload})
}

type Hub struct {
	mu    sync.RWMutex
	byDev map[string]*Conn
}

func New() *Hub {
	return &Hub{byDev: map[string]*Conn{}}
}

func (h *Hub) Bind(c *Conn) {
	h.mu.Lock()
	if old, ok := h.byDev[c.DeviceID]; ok && old != c {
		_ = old.ws.Close()
	}
	h.byDev[c.DeviceID] = c
	h.mu.Unlock()
}

func (h *Hub) Unbind(c *Conn) {
	h.mu.Lock()
	if cur, ok := h.byDev[c.DeviceID]; ok && cur == c {
		delete(h.byDev, c.DeviceID)
	}
	h.mu.Unlock()
}

func (h *Hub) Get(deviceID string) *Conn {
	h.mu.RLock()
	defer h.mu.RUnlock()
	return h.byDev[deviceID]
}

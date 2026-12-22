package api

import (
	"context"
	"crypto/rand"
	"encoding/json"
	"math/big"
	"net/http"
	"time"

	proto "github.com/feilong/protocol"
	"github.com/feilong/server/internal/hub"
	"github.com/feilong/server/internal/models"
	"github.com/google/uuid"
)

type wsMsg struct {
	Type    string          `json:"type"`
	ID      string          `json:"id"`
	Payload json.RawMessage `json:"payload"`
}

func (s *Server) ws(w http.ResponseWriter, r *http.Request) {
	uid, err := s.userFromRequest(r)
	if err != nil {
		writeJSON(w, 401, map[string]string{"error": "unauthorized"})
		return
	}
	ws, err := s.upgrader.Upgrade(w, r, nil)
	if err != nil {
		return
	}
	conn := hub.NewConn(ws, uid)
	defer func() {
		if conn.DeviceID != "" {
			s.Presence.Drop(context.Background(), conn.DeviceID)
			s.Hub.Unbind(conn)
		}
		_ = ws.Close()
	}()

	for {
		_, data, err := ws.ReadMessage()
		if err != nil {
			return
		}
		var msg wsMsg
		if err := json.Unmarshal(data, &msg); err != nil {
			_ = conn.SendRaw(proto.TypeError, map[string]string{"code": "bad_json", "message": "invalid frame"})
			continue
		}
		s.handleWS(r.Context(), conn, msg)
	}
}

func (s *Server) handleWS(ctx context.Context, c *hub.Conn, msg wsMsg) {
	switch msg.Type {
	case proto.TypeHello:
		var p proto.HelloPayload
		_ = json.Unmarshal(msg.Payload, &p)
		s.onHello(ctx, c, p.DeviceID)
	case proto.TypeHeartbeat:
		if c.DeviceID != "" {
			s.Presence.Touch(ctx, c.DeviceID)
			s.DB.Model(&models.Device{}).Where("id = ?", c.DeviceID).Update("last_seen", time.Now())
		}
	case proto.TypeSessionCode:
		s.onSessionCode(c)
	case proto.TypeSessionInvite:
		var p proto.SessionInvitePayload
		_ = json.Unmarshal(msg.Payload, &p)
		s.onInvite(c, p)
	case proto.TypeSessionAccept:
		var p proto.SessionIDPayload
		_ = json.Unmarshal(msg.Payload, &p)
		s.onAccept(c, p.SessionID)
	case proto.TypeSessionReject:
		var p proto.SessionIDPayload
		_ = json.Unmarshal(msg.Payload, &p)
		s.onReject(c, p.SessionID, p.Reason)
	case proto.TypeSessionHangup:
		var p proto.SessionIDPayload
		_ = json.Unmarshal(msg.Payload, &p)
		s.onHangup(c, p.SessionID, p.Reason)
	case proto.TypeWebrtcSDP:
		var p proto.SDPPayload
		_ = json.Unmarshal(msg.Payload, &p)
		s.forward(c, p.SessionID, proto.TypeWebrtcSDP, p)
	case proto.TypeWebrtcICE:
		var p proto.ICEPayload
		_ = json.Unmarshal(msg.Payload, &p)
		s.forward(c, p.SessionID, proto.TypeWebrtcICE, p)
	default:
		_ = c.SendRaw(proto.TypeError, map[string]string{"code": "unknown", "message": msg.Type})
	}
}

func (s *Server) onHello(ctx context.Context, c *hub.Conn, deviceID string) {
	var d models.Device
	if err := s.DB.Where("id = ? AND user_id = ?", deviceID, c.UserID).First(&d).Error; err != nil {
		_ = c.SendRaw(proto.TypeError, map[string]string{"code": "device", "message": "unknown device"})
		return
	}
	c.DeviceID = d.ID
	s.Hub.Bind(c)
	s.Presence.Touch(ctx, d.ID)
	s.DB.Model(&d).Update("last_seen", time.Now())
	_ = c.SendRaw(proto.TypeHelloOK, map[string]any{"deviceId": d.ID, "userId": c.UserID})
}

func (s *Server) onSessionCode(c *hub.Conn) {
	if c.DeviceID == "" {
		_ = c.SendRaw(proto.TypeError, map[string]string{"code": "hello", "message": "call hello first"})
		return
	}
	sess, err := s.mintHostCode(c.DeviceID)
	if err != nil {
		_ = c.SendRaw(proto.TypeError, map[string]string{"code": "db", "message": "session"})
		return
	}
	s.pushHostCode(c, sess)
}

// mintHostCode 作废该主机旧的 pending 码，再发一个新的（会话结束后可立刻再连）。
func (s *Server) mintHostCode(hostDeviceID string) (*models.Session, error) {
	now := time.Now()
	_ = s.DB.Model(&models.Session{}).
		Where("host_device_id = ? AND status = ?", hostDeviceID, "pending").
		Updates(map[string]any{"status": "ended", "ended_at": &now})
	sess := models.Session{
		ID:           uuid.NewString(),
		HostDeviceID: hostDeviceID,
		Code:         randomCode(6),
		Status:       "pending",
	}
	if err := s.DB.Create(&sess).Error; err != nil {
		return nil, err
	}
	return &sess, nil
}

func (s *Server) pushHostCode(c *hub.Conn, sess *models.Session) {
	exp := time.Now().Add(s.Cfg.SessionCodeTTL)
	_ = c.SendRaw(proto.TypeSessionCode, map[string]any{
		"code":      sess.Code,
		"expiresAt": exp.UTC().Format(time.RFC3339),
		"sessionId": sess.ID,
	})
}

func (s *Server) renewHostCode(hostDeviceID string) {
	host := s.Hub.Get(hostDeviceID)
	if host == nil {
		return
	}
	sess, err := s.mintHostCode(hostDeviceID)
	if err != nil {
		return
	}
	s.pushHostCode(host, sess)
}

func (s *Server) onInvite(c *hub.Conn, p proto.SessionInvitePayload) {
	if c.DeviceID == "" {
		_ = c.SendRaw(proto.TypeError, map[string]string{"code": "hello", "message": "call hello first"})
		return
	}
	var sess models.Session
	q := s.DB.Where("status = ?", "pending")
	if p.Code != "" {
		q = q.Where("code = ?", p.Code).Order("created_at desc")
	} else if p.DeviceID != "" {
		q = q.Where("host_device_id = ?", p.DeviceID).Order("created_at desc")
	} else {
		_ = c.SendRaw(proto.TypeError, map[string]string{"code": "invite", "message": "code or deviceId required"})
		return
	}
	if err := q.First(&sess).Error; err != nil {
		msg := "会话码无效或已过期，请让对方重新获取会话码"
		if p.Code != "" {
			var ended models.Session
			if s.DB.Where("code = ?", p.Code).Order("created_at desc").First(&ended).Error == nil {
				msg = "该会话码已使用过，请使用对方屏幕上的新会话码"
			}
		}
		_ = c.SendRaw(proto.TypeError, map[string]string{"code": "not_found", "message": msg})
		return
	}
	if time.Since(sess.CreatedAt) > s.Cfg.SessionCodeTTL {
		_ = c.SendRaw(proto.TypeError, map[string]string{"code": "expired", "message": "session code expired"})
		return
	}
	if sess.HostDeviceID == c.DeviceID {
		_ = c.SendRaw(proto.TypeError, map[string]string{"code": "self", "message": "cannot control this device"})
		return
	}
	var hostDev models.Device
	if err := s.DB.First(&hostDev, "id = ?", sess.HostDeviceID).Error; err != nil {
		_ = c.SendRaw(proto.TypeError, map[string]string{"code": "host", "message": "host missing"})
		return
	}
	// Session code is the capability: any logged-in viewer may ring the host.
	// Inviting by deviceId is limited to devices on the same account.
	if p.Code == "" && hostDev.UserID != c.UserID {
		_ = c.SendRaw(proto.TypeError, map[string]string{"code": "forbidden", "message": "not your host"})
		return
	}
	host := s.Hub.Get(sess.HostDeviceID)
	if host == nil {
		_ = c.SendRaw(proto.TypeError, map[string]string{"code": "offline", "message": "host is offline"})
		return
	}
	var viewer models.Device
	_ = s.DB.First(&viewer, "id = ?", c.DeviceID)
	s.DB.Model(&sess).Updates(map[string]any{"viewer_device_id": c.DeviceID})
	_ = host.SendRaw(proto.TypeSessionIncoming, map[string]any{
		"sessionId":    sess.ID,
		"fromDeviceId": c.DeviceID,
		"fromName":     viewer.Name,
		"fromPlatform": viewer.Platform,
	})
	_ = c.SendRaw("session.ringing", map[string]any{"sessionId": sess.ID})
}

func (s *Server) onAccept(c *hub.Conn, sessionID string) {
	var sess models.Session
	if err := s.DB.First(&sess, "id = ?", sessionID).Error; err != nil || sess.HostDeviceID != c.DeviceID {
		_ = c.SendRaw(proto.TypeError, map[string]string{"code": "session", "message": "cannot accept"})
		return
	}
	if sess.Status != "pending" && sess.Status != "ringing" {
		_ = c.SendRaw(proto.TypeError, map[string]string{"code": "session", "message": "session not pending"})
		return
	}
	s.DB.Model(&sess).Update("status", "active")
	payload := map[string]any{"sessionId": sess.ID}
	_ = c.SendRaw(proto.TypeSessionAccepted, payload)
	if v := s.Hub.Get(sess.ViewerDeviceID); v != nil {
		_ = v.SendRaw(proto.TypeSessionAccepted, payload)
	}
}

func (s *Server) onReject(c *hub.Conn, sessionID, reason string) {
	var sess models.Session
	if err := s.DB.First(&sess, "id = ?", sessionID).Error; err != nil || sess.HostDeviceID != c.DeviceID {
		return
	}
	now := time.Now()
	s.DB.Model(&sess).Updates(map[string]any{"status": "ended", "ended_at": &now})
	payload := map[string]any{"sessionId": sess.ID, "reason": reason}
	if v := s.Hub.Get(sess.ViewerDeviceID); v != nil {
		_ = v.SendRaw(proto.TypeSessionRejected, payload)
	}
	// 拒绝后立刻换新码，旧码不可再用
	s.renewHostCode(sess.HostDeviceID)
}

func (s *Server) onHangup(c *hub.Conn, sessionID, reason string) {
	var sess models.Session
	if err := s.DB.First(&sess, "id = ?", sessionID).Error; err != nil {
		return
	}
	if c.DeviceID != sess.HostDeviceID && c.DeviceID != sess.ViewerDeviceID {
		return
	}
	now := time.Now()
	s.DB.Model(&sess).Updates(map[string]any{"status": "ended", "ended_at": &now})
	payload := map[string]any{"sessionId": sess.ID, "reason": reason}
	for _, id := range []string{sess.HostDeviceID, sess.ViewerDeviceID} {
		if id == "" || id == c.DeviceID {
			continue
		}
		if peer := s.Hub.Get(id); peer != nil {
			_ = peer.SendRaw(proto.TypeSessionHangup, payload)
		}
	}
	// 挂断后主机自动换新会话码，否则界面上的旧码已失效无法再连
	s.renewHostCode(sess.HostDeviceID)
}

func (s *Server) forward(from *hub.Conn, sessionID, typ string, payload any) {
	var sess models.Session
	if err := s.DB.First(&sess, "id = ?", sessionID).Error; err != nil {
		return
	}
	if from.DeviceID != sess.HostDeviceID && from.DeviceID != sess.ViewerDeviceID {
		return
	}
	target := sess.HostDeviceID
	if from.DeviceID == sess.HostDeviceID {
		target = sess.ViewerDeviceID
	}
	if peer := s.Hub.Get(target); peer != nil {
		_ = peer.SendRaw(typ, payload)
	}
}

func randomCode(n int) string {
	const digits = "0123456789"
	b := make([]byte, n)
	for i := range b {
		k, _ := rand.Int(rand.Reader, big.NewInt(10))
		b[i] = digits[k.Int64()]
	}
	return string(b)
}

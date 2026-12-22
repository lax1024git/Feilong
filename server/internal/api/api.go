package api

import (
	"encoding/json"
	"net/http"
	"strconv"
	"strings"
	"time"

	"github.com/feilong/server/internal/auth"
	"github.com/feilong/server/internal/config"
	"github.com/feilong/server/internal/hub"
	"github.com/feilong/server/internal/models"
	"github.com/feilong/server/internal/presence"
	"github.com/feilong/server/internal/turncred"
	"github.com/google/uuid"
	"github.com/gorilla/websocket"
	"gorm.io/gorm"
)

type Server struct {
	Cfg      config.Config
	DB       *gorm.DB
	Presence *presence.Store
	Hub      *hub.Hub
	upgrader websocket.Upgrader
}

func New(cfg config.Config, db *gorm.DB, p *presence.Store) *Server {
	return &Server{
		Cfg:      cfg,
		DB:       db,
		Presence: p,
		Hub:      hub.New(),
		upgrader: websocket.Upgrader{
			CheckOrigin: func(r *http.Request) bool { return true },
		},
	}
}

func (s *Server) Routes() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("/", s.index)
	mux.HandleFunc("/healthz", func(w http.ResponseWriter, _ *http.Request) {
		writeJSON(w, 200, map[string]string{"status": "ok"})
	})
	mux.HandleFunc("/api/v1/auth/register", s.register)
	mux.HandleFunc("/api/v1/auth/login", s.login)
	mux.HandleFunc("/api/v1/devices", s.auth(s.devices))
	mux.HandleFunc("/api/v1/session/code", s.auth(s.sessionCode))
	mux.HandleFunc("GET /api/v1/turn", s.auth(s.turn))
	mux.HandleFunc("/api/v1/ws", s.ws)
	return withCORS(mux)
}

func withCORS(next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Access-Control-Allow-Origin", "*")
		w.Header().Set("Access-Control-Allow-Headers", "Authorization, Content-Type")
		w.Header().Set("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
		if r.Method == http.MethodOptions {
			w.WriteHeader(204)
			return
		}
		next.ServeHTTP(w, r)
	})
}

type credBody struct {
	Email    string `json:"email"`
	Password string `json:"password"`
}

func (s *Server) index(w http.ResponseWriter, r *http.Request) {
	if r.URL.Path != "/" {
		http.NotFound(w, r)
		return
	}
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	_, _ = w.Write([]byte(`<!doctype html>
<html lang="zh-CN"><head><meta charset="utf-8"><title>Feilong 信令</title>
<style>
body{font-family:Segoe UI,sans-serif;background:#0f141c;color:#e8eef7;margin:40px}
code,pre{background:#1a2330;padding:2px 6px;border-radius:4px}
a{color:#93c5fd}
.ok{color:#4ade80}
</style></head><body>
<h1>Feilong 信令服务</h1>
<p class="ok">运行中 · 这是 API 服务，不是远程桌面网页。</p>
<p>请在 <b>Windows 客户端</b> 或 <b>Android App</b> 里填写：</p>
<pre>http://127.0.0.1:8080</pre>
<p>Android 模拟器请填 <code>http://10.0.2.2:8080</code></p>
<ul>
<li><a href="/healthz">/healthz</a> 健康检查</li>
<li>POST /api/v1/auth/register</li>
<li>POST /api/v1/auth/login</li>
<li>POST/GET /api/v1/devices</li>
<li>GET /api/v1/turn</li>
<li>WebSocket /api/v1/ws</li>
</ul>
</body></html>`))
}

func (s *Server) register(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "method", 405)
		return
	}
	var b credBody
	if err := json.NewDecoder(r.Body).Decode(&b); err != nil || b.Email == "" || len(b.Password) < 6 {
		writeJSON(w, 400, map[string]string{"error": "invalid email or password"})
		return
	}
	hash, err := auth.HashPassword(b.Password)
	if err != nil {
		writeJSON(w, 500, map[string]string{"error": "hash"})
		return
	}
	u := models.User{Email: strings.ToLower(strings.TrimSpace(b.Email)), PasswordHash: hash}
	if err := s.DB.Create(&u).Error; err != nil {
		writeJSON(w, 409, map[string]string{"error": "email already registered"})
		return
	}
	s.issueToken(w, u)
}

func (s *Server) login(w http.ResponseWriter, r *http.Request) {
	if r.Method != http.MethodPost {
		http.Error(w, "method", 405)
		return
	}
	var b credBody
	if err := json.NewDecoder(r.Body).Decode(&b); err != nil {
		writeJSON(w, 400, map[string]string{"error": "bad json"})
		return
	}
	var u models.User
	if err := s.DB.Where("email = ?", strings.ToLower(strings.TrimSpace(b.Email))).First(&u).Error; err != nil {
		writeJSON(w, 401, map[string]string{"error": "invalid credentials"})
		return
	}
	if auth.CheckPassword(u.PasswordHash, b.Password) != nil {
		writeJSON(w, 401, map[string]string{"error": "invalid credentials"})
		return
	}
	s.issueToken(w, u)
}

func (s *Server) issueToken(w http.ResponseWriter, u models.User) {
	tok, err := auth.Sign(s.Cfg.JWTSecret, u.ID)
	if err != nil {
		writeJSON(w, 500, map[string]string{"error": "token"})
		return
	}
	writeJSON(w, 200, map[string]any{"token": tok, "user": map[string]any{"id": u.ID, "email": u.Email}})
}

func (s *Server) auth(next func(http.ResponseWriter, *http.Request, uint)) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		uid, err := s.userFromRequest(r)
		if err != nil {
			writeJSON(w, 401, map[string]string{"error": "unauthorized"})
			return
		}
		next(w, r, uid)
	}
}

func (s *Server) userFromRequest(r *http.Request) (uint, error) {
	h := r.Header.Get("Authorization")
	tok := strings.TrimPrefix(h, "Bearer ")
	if tok == h {
		tok = r.URL.Query().Get("token")
	}
	c, err := auth.Parse(s.Cfg.JWTSecret, tok)
	if err != nil {
		return 0, err
	}
	return c.UserID, nil
}

func (s *Server) devices(w http.ResponseWriter, r *http.Request, uid uint) {
	switch r.Method {
	case http.MethodPost:
		var b struct {
			Name     string `json:"name"`
			Platform string `json:"platform"`
		}
		if err := json.NewDecoder(r.Body).Decode(&b); err != nil || b.Name == "" {
			writeJSON(w, 400, map[string]string{"error": "name required"})
			return
		}
		if b.Platform != "windows" && b.Platform != "android" {
			writeJSON(w, 400, map[string]string{"error": "platform must be windows or android"})
			return
		}
		d := models.Device{
			ID:       uuid.NewString(),
			UserID:   uid,
			Name:     b.Name,
			Platform: b.Platform,
			LastSeen: time.Now(),
		}
		if err := s.DB.Create(&d).Error; err != nil {
			writeJSON(w, 500, map[string]string{"error": "create device"})
			return
		}
		writeJSON(w, 200, d)
	case http.MethodGet:
		var list []models.Device
		if err := s.DB.Where("user_id = ?", uid).Find(&list).Error; err != nil {
			writeJSON(w, 500, map[string]string{"error": "list"})
			return
		}
		ids := make([]string, len(list))
		for i, d := range list {
			ids[i] = d.ID
		}
		online := s.Presence.FilterOnline(r.Context(), ids)
		out := make([]map[string]any, 0, len(list))
		for _, d := range list {
			out = append(out, map[string]any{
				"id": d.ID, "name": d.Name, "platform": d.Platform,
				"lastSeen": d.LastSeen, "online": online[d.ID],
			})
		}
		writeJSON(w, 200, map[string]any{"devices": out})
	default:
		http.Error(w, "method", 405)
	}
}

func (s *Server) sessionCode(w http.ResponseWriter, r *http.Request, uid uint) {
	if r.Method != http.MethodPost {
		http.Error(w, "method", 405)
		return
	}
	var b struct {
		DeviceID string `json:"deviceId"`
	}
	if err := json.NewDecoder(r.Body).Decode(&b); err != nil || b.DeviceID == "" {
		writeJSON(w, 400, map[string]string{"error": "deviceId required"})
		return
	}
	var d models.Device
	if err := s.DB.Where("id = ? AND user_id = ?", b.DeviceID, uid).First(&d).Error; err != nil {
		writeJSON(w, 404, map[string]string{"error": "unknown device"})
		return
	}
	sess, err := s.mintHostCode(d.ID)
	if err != nil {
		writeJSON(w, 500, map[string]string{"error": "session"})
		return
	}
	// 若设备在线，同步推一条 WS，避免 HTTP/WS 各建一套码
	if host := s.Hub.Get(d.ID); host != nil {
		s.pushHostCode(host, sess)
	}
	exp := time.Now().Add(s.Cfg.SessionCodeTTL)
	writeJSON(w, 200, map[string]any{
		"code":      sess.Code,
		"expiresAt": exp.UTC().Format(time.RFC3339),
		"sessionId": sess.ID,
	})
}

func (s *Server) turn(w http.ResponseWriter, r *http.Request, uid uint) {
	c := turncred.Issue(s.Cfg.TurnSecret, s.Cfg.TurnURIs, "u"+itoa(uid), time.Hour)
	hasTurn := false
	for _, u := range c.URLs {
		if strings.HasPrefix(u, "turn:") || strings.HasPrefix(u, "turns:") {
			hasTurn = true
			break
		}
	}
	if !hasTurn {
		c.Username = ""
		c.Credential = ""
	}
	writeJSON(w, 200, c)
}

func writeJSON(w http.ResponseWriter, code int, v any) {
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(code)
	_ = json.NewEncoder(w).Encode(v)
}

func itoa(u uint) string {
	return strconv.FormatUint(uint64(u), 10)
}

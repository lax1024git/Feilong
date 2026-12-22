package presence

import (
	"context"
	"strings"
	"sync"
	"time"

	"github.com/redis/go-redis/v9"
)

type Store struct {
	rdb *redis.Client
	ttl time.Duration
	mu  sync.Mutex
	mem map[string]time.Time
}

func New(redisURL string, ttl time.Duration) *Store {
	s := &Store{ttl: ttl, mem: map[string]time.Time{}}
	if redisURL != "" {
		opt, err := redis.ParseURL(redisURL)
		if err == nil {
			s.rdb = redis.NewClient(opt)
		}
	}
	return s
}

func key(id string) string { return "feilong:online:" + id }

func (s *Store) Touch(ctx context.Context, deviceID string) {
	if s.rdb != nil {
		_ = s.rdb.Set(ctx, key(deviceID), "1", s.ttl).Err()
		return
	}
	s.mu.Lock()
	s.mem[deviceID] = time.Now().Add(s.ttl)
	s.mu.Unlock()
}

func (s *Store) Drop(ctx context.Context, deviceID string) {
	if s.rdb != nil {
		_ = s.rdb.Del(ctx, key(deviceID)).Err()
		return
	}
	s.mu.Lock()
	delete(s.mem, deviceID)
	s.mu.Unlock()
}

func (s *Store) Online(ctx context.Context, deviceID string) bool {
	if s.rdb != nil {
		n, err := s.rdb.Exists(ctx, key(deviceID)).Result()
		return err == nil && n == 1
	}
	s.mu.Lock()
	defer s.mu.Unlock()
	exp, ok := s.mem[deviceID]
	return ok && time.Now().Before(exp)
}

func (s *Store) FilterOnline(ctx context.Context, ids []string) map[string]bool {
	out := make(map[string]bool, len(ids))
	for _, id := range ids {
		out[id] = s.Online(ctx, id)
	}
	return out
}

func (s *Store) Close() error {
	if s.rdb != nil {
		return s.rdb.Close()
	}
	return nil
}

func IsMemory(s *Store) bool { return s.rdb == nil }

func RedisPingHint(url string) string {
	return strings.TrimSpace(url)
}

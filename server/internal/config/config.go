package config

import (
	"os"
	"strconv"
	"time"
)

type Config struct {
	Addr          string
	DatabaseURL   string
	RedisURL      string
	JWTSecret     string
	TurnSecret    string
	TurnURIs      string
	SessionCodeTTL time.Duration
	PresenceTTL   time.Duration
}

func Load() Config {
	return Config{
		Addr:           env("FEILONG_ADDR", ":8080"),
		DatabaseURL:    env("DATABASE_URL", "sqlite:feilong.db"),
		RedisURL:       env("REDIS_URL", ""),
		JWTSecret:      env("JWT_SECRET", "dev-change-me"),
		TurnSecret:     env("TURN_SECRET", "dev-turn-secret"),
		TurnURIs:       env("TURN_URIS", "stun:stun.l.google.com:19302"),
		SessionCodeTTL: duration("SESSION_CODE_TTL", 10*time.Minute),
		PresenceTTL:    duration("PRESENCE_TTL", 45*time.Second),
	}
}

func env(k, d string) string {
	if v := os.Getenv(k); v != "" {
		return v
	}
	return d
}

func duration(k string, d time.Duration) time.Duration {
	if v := os.Getenv(k); v != "" {
		if n, err := strconv.Atoi(v); err == nil {
			return time.Duration(n) * time.Second
		}
	}
	return d
}

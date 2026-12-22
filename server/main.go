package main

import (
	"log"
	"net/http"

	"github.com/feilong/server/internal/api"
	"github.com/feilong/server/internal/config"
	"github.com/feilong/server/internal/dbx"
	"github.com/feilong/server/internal/presence"
)

func main() {
	cfg := config.Load()
	db, err := dbx.Open(cfg.DatabaseURL)
	if err != nil {
		log.Fatal(err)
	}
	p := presence.New(cfg.RedisURL, cfg.PresenceTTL)
	defer p.Close()
	srv := api.New(cfg, db, p)
	log.Printf("feilong signaling listening on %s", cfg.Addr)
	log.Fatal(http.ListenAndServe(cfg.Addr, srv.Routes()))
}

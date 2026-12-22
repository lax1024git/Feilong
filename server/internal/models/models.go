package models

import (
	"time"

	"gorm.io/gorm"
)

type User struct {
	ID           uint      `json:"id" gorm:"primaryKey"`
	Email        string    `json:"email" gorm:"uniqueIndex;size:255;not null"`
	PasswordHash string    `json:"-" gorm:"not null"`
	CreatedAt    time.Time `json:"createdAt"`
}

type Device struct {
	ID        string    `json:"id" gorm:"primaryKey;size:36"`
	UserID    uint      `json:"userId" gorm:"index;not null"`
	Name      string    `json:"name" gorm:"size:128;not null"`
	Platform  string    `json:"platform" gorm:"size:32;not null"`
	CreatedAt time.Time `json:"createdAt"`
	LastSeen  time.Time `json:"lastSeen"`
}

type Session struct {
	ID             string     `json:"id" gorm:"primaryKey;size:36"`
	HostDeviceID   string     `json:"hostDeviceId" gorm:"size:36;index;not null"`
	ViewerDeviceID string     `json:"viewerDeviceId" gorm:"size:36;index"`
	Code           string     `json:"code" gorm:"size:8;index"`
	Status         string     `json:"status" gorm:"size:16;index;not null"`
	CreatedAt      time.Time  `json:"createdAt"`
	EndedAt        *time.Time `json:"endedAt"`
}

func AutoMigrate(db *gorm.DB) error {
	return db.AutoMigrate(&User{}, &Device{}, &Session{})
}

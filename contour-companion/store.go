package main

import (
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"log"
	"os"
	"path/filepath"
	"regexp"
	"slices"
	"strings"
	"sync"
	"time"
)

const (
	minPhotos = 12
	maxPhotos = 250
	maxFile   = int64(40 << 20)
	maxUpload = int64(750 << 20)
	maxResult = int64(1 << 30)
)

var uploadPattern = regexp.MustCompile(`^[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$`)

type device struct {
	Role   string    `json:"role"`
	ID     string    `json:"id"`
	Name   string    `json:"name"`
	Hash   string    `json:"hash"`
	Paired time.Time `json:"paired"`
}

type job struct {
	Kind        string    `json:"kind"`
	Mode        string    `json:"mode"`
	Seconds     float64   `json:"seconds,omitempty"`
	ID          string    `json:"id"`
	Owner       string    `json:"owner"`
	Upload      string    `json:"upload"`
	Quality     string    `json:"quality"`
	Status      string    `json:"status"`
	Message     string    `json:"message,omitempty"`
	Photos      int       `json:"photos"`
	Created     time.Time `json:"created"`
	ResultBytes int64     `json:"resultBytes,omitempty"`
	ResultKind  string    `json:"resultKind,omitempty"`
}

type diskState struct {
	Partner       *pcLink  `json:"partner,omitempty"`
	ID            string   `json:"id"`
	Name          string   `json:"name"`
	Engine        string   `json:"engine"`
	EngineVersion string   `json:"engineVersion,omitempty"`
	AutoUpdate    bool     `json:"autoUpdate,omitempty"`
	Devices       []device `json:"devices"`
	Jobs          []job    `json:"jobs"`
}

type invite struct {
	Role    string
	Hash    string
	Code    string
	QR      string
	Expires time.Time
}

type store struct {
	mu               sync.Mutex
	file             string
	dir              string
	state            diskState
	invite           invite
	installing       bool
	installingDriver bool
	installingApp    bool
	note             string
	wake             chan struct{}
}

func openStore(dir string, name string) (*store, error) {
	for _, path := range []string{dir, filepath.Join(dir, "jobs"), filepath.Join(dir, "incoming")} {
		if err := os.MkdirAll(path, 0700); err != nil {
			return nil, err
		}
	}
	s := &store{file: filepath.Join(dir, "state.json"), dir: dir, wake: make(chan struct{}, 1)}
	data, err := os.ReadFile(s.file)
	if err != nil && !errors.Is(err, os.ErrNotExist) {
		return nil, err
	}
	if err == nil {
		if err := json.Unmarshal(data, &s.state); err != nil {
			return nil, fmt.Errorf("read state: %w", err)
		}
	}
	if s.state.ID == "" {
		s.state.ID = newKey(16)
	}
	if s.state.Name == "" {
		s.state.Name = cleanName(name, "Contour PC")
	}
	for i := range s.state.Jobs {
		if s.state.Jobs[i].Status == "processing" {
			s.state.Jobs[i].Status = "queued"
			s.state.Jobs[i].Message = ""
		}
	}
	if err := s.saveLocked(); err != nil {
		return nil, err
	}
	return s, nil
}

func newKey(n int) string {
	data := make([]byte, n)
	if _, err := rand.Read(data); err != nil {
		panic(err)
	}
	return base64.RawURLEncoding.EncodeToString(data)
}

func tokenHash(secret string) string {
	digest := sha256.Sum256([]byte(secret))
	return hex.EncodeToString(digest[:])
}

func validToken(secret string) bool {
	raw, err := base64.RawURLEncoding.DecodeString(secret)
	return err == nil && len(raw) == 32 && base64.RawURLEncoding.EncodeToString(raw) == secret
}

func cleanName(name string, fallback string) string {
	fields := strings.Fields(name)
	runes := []rune(strings.Join(fields, " "))
	if len(runes) > 64 {
		runes = runes[:64]
	}
	if len(runes) == 0 {
		return fallback
	}
	return string(runes)
}

func atomicWrite(filename string, data []byte) error {
	f, err := os.CreateTemp(filepath.Dir(filename), ".contour-")
	if err != nil {
		return err
	}
	defer os.Remove(f.Name())
	if _, err = f.Write(data); err == nil {
		err = f.Sync()
	}
	if closeErr := f.Close(); err == nil {
		err = closeErr
	}
	if err != nil {
		return err
	}
	return os.Rename(f.Name(), filename)
}

func (s *store) saveLocked() error {
	data, err := json.MarshalIndent(s.state, "", "  ")
	if err != nil {
		return err
	}
	return atomicWrite(s.file, data)
}

func (s *store) changeLocked(change func(*diskState)) error {
	before := s.state
	s.state.Devices = slices.Clone(before.Devices)
	s.state.Jobs = slices.Clone(before.Jobs)
	change(&s.state)
	if err := s.saveLocked(); err != nil {
		s.state = before
		return err
	}
	return nil
}

func (s *store) jobDir(id string) string { return filepath.Join(s.dir, "jobs", id) }

func (s *store) wakeWorker() {
	select {
	case s.wake <- struct{}{}:
	default:
	}
}

func (s *store) nextJob() (job, string, bool) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if s.state.Engine == "" || s.installingDriver || s.installingApp {
		return job{}, "", false
	}
	for i, candidate := range s.state.Jobs {
		if candidate.Status != "queued" {
			continue
		}
		candidate.Status = "processing"
		candidate.Message = ""
		if err := s.changeLocked(func(state *diskState) { state.Jobs[i] = candidate }); err != nil {
			log.Printf("unable to start job: %v", err)
			return job{}, "", false
		}
		return candidate, s.state.Engine, true
	}
	return job{}, "", false
}

func (s *store) finishJob(id string, status string, message string, kind string, bytes int64, seconds float64) {
	s.mu.Lock()
	defer s.mu.Unlock()
	for i, candidate := range s.state.Jobs {
		if candidate.ID != id {
			continue
		}
		candidate.Status, candidate.Message, candidate.ResultKind, candidate.ResultBytes = status, message, kind, bytes
		candidate.Seconds = seconds
		if err := s.changeLocked(func(state *diskState) { state.Jobs[i] = candidate }); err != nil {
			log.Printf("unable to save job result: %v", err)
		}
		return
	}
}

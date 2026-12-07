package main

import (
	"crypto/rand"
	"crypto/sha256"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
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
	Title       string    `json:"title,omitempty"`
	Source      string    `json:"source,omitempty"`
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

func qualityRank(quality string) int {
	switch quality {
	case "medium":
		return 1
	case "high":
		return 2
	case "extreme":
		return 3
	default:
		return 0
	}
}

func (s *store) reprocess(id, owner, quality, title string) (job, int, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	if owner != "" && !slices.ContainsFunc(s.state.Devices, func(d device) bool { return d.ID == owner }) {
		return job{}, 401, errors.New("This device is no longer paired.")
	}
	var source job
	for _, task := range s.state.Jobs {
		if task.ID == id && task.Kind != "depth" && (owner == "" || task.Owner == owner) {
			source = task
			break
		}
	}
	if source.ID == "" || source.Status != "done" {
		return job{}, 404, errors.New("The original completed scan is unavailable.")
	}
	if qualityRank(quality) <= qualityRank(source.Quality) {
		return job{}, 400, errors.New("Choose a higher quality than the original scan.")
	}
	original := source.Source
	if original == "" {
		original = source.ID
	}
	for i, task := range s.state.Jobs {
		if task.Source != original || task.Owner != source.Owner || task.Quality != quality {
			continue
		}
		if task.Status == "failed" {
			task.Status, task.Message = "queued", ""
			if err := s.changeLocked(func(state *diskState) { state.Jobs[i] = task }); err != nil {
				return job{}, 500, errors.New("Could not queue the retry.")
			}
			s.wakeWorker()
		}
		return task, 200, nil
	}
	input := filepath.Join(s.jobDir(source.ID), "input.zip")
	if info, err := os.Stat(input); err != nil || !info.Mode().IsRegular() {
		return job{}, 409, errors.New("The original photos are no longer on this PC.")
	}
	task := job{ID: newKey(16), Owner: source.Owner, Source: original, Title: cleanName(title, source.Title),
		Quality: quality, Status: "queued", Photos: source.Photos, Created: time.Now().UTC(), Kind: "scan", Mode: "single"}
	dir := s.jobDir(task.ID)
	if err := os.Mkdir(dir, 0700); err != nil {
		return job{}, 500, errors.New("Could not create the new job.")
	}
	// Both jobs keep an independent reference to the same immutable photo archive.
	if err := os.Link(input, filepath.Join(dir, "input.zip")); err != nil {
		if copyErr := copyPhotoArchive(input, filepath.Join(dir, "input.zip")); copyErr != nil {
			os.RemoveAll(dir)
			return job{}, 500, errors.New("Could not save the photos for reprocessing. Check available PC storage.")
		}
	}
	if err := s.changeLocked(func(state *diskState) { state.Jobs = append(state.Jobs, task) }); err != nil {
		os.RemoveAll(dir)
		return job{}, 500, errors.New("Could not save the new job.")
	}
	s.wakeWorker()
	return task, 201, nil
}

func copyPhotoArchive(source, destination string) error {
	input, err := os.Open(source)
	if err != nil {
		return err
	}
	defer input.Close()
	output, err := os.OpenFile(destination, os.O_WRONLY|os.O_CREATE|os.O_EXCL, 0600)
	if err != nil {
		return err
	}
	_, err = io.Copy(output, input)
	if err == nil {
		err = output.Sync()
	}
	closeErr := output.Close()
	return errors.Join(err, closeErr)
}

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

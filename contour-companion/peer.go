package main

import (
	"archive/zip"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"encoding/pem"
	"errors"
	"fmt"
	"image/jpeg"
	"io"
	"log"
	"math/big"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"time"
	"unicode/utf8"
)

type pairing struct {
	Role  string `json:"role"`
	URL   string `json:"url"`
	Pin   string `json:"pin"`
	CA    string `json:"ca"`
	Token string `json:"token"`
}

type identity struct {
	Hardware       hardware `json:"hardware"`
	Partner        string   `json:"partner,omitempty"`
	MediumSeconds  float64  `json:"mediumSeconds,omitempty"`
	HighSeconds    float64  `json:"highSeconds,omitempty"`
	ExtremeSeconds float64  `json:"extremeSeconds,omitempty"`
	Extreme        bool     `json:"extreme"`
	ID             string   `json:"id"`
	Name           string   `json:"name"`
	Ready          bool     `json:"ready"`
	DriverUpdating bool     `json:"driverUpdating,omitempty"`
	Queued         int      `json:"queued"`
	Busy           bool     `json:"busy"`
}

type peer struct {
	hardware    hardware
	certificate []byte
	s           *store
	pin         string
	port        string
}

var photoName = regexp.MustCompile(`^[0-9]{4}\.jpg$`)

func loadTLS(dir string) (tls.Certificate, string, error) {
	file := filepath.Join(dir, "identity.pem")
	data, err := os.ReadFile(file)
	if errors.Is(err, os.ErrNotExist) {
		key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
		if err != nil {
			return tls.Certificate{}, "", err
		}
		serial, err := rand.Int(rand.Reader, new(big.Int).Lsh(big.NewInt(1), 128))
		if err != nil {
			return tls.Certificate{}, "", err
		}
		template := &x509.Certificate{
			SerialNumber: serial, Subject: pkix.Name{CommonName: "Contour Companion"},
			NotBefore: time.Now().Add(-24 * time.Hour), NotAfter: time.Now().AddDate(8, 0, 0),
			KeyUsage: x509.KeyUsageDigitalSignature, ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		}
		der, err := x509.CreateCertificate(rand.Reader, template, template, &key.PublicKey, key)
		if err != nil {
			return tls.Certificate{}, "", err
		}
		keyDER, err := x509.MarshalPKCS8PrivateKey(key)
		if err != nil {
			return tls.Certificate{}, "", err
		}
		data = append(pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: der}),
			pem.EncodeToMemory(&pem.Block{Type: "PRIVATE KEY", Bytes: keyDER})...)
		if err := atomicWrite(file, data); err != nil {
			return tls.Certificate{}, "", err
		}
	} else if err != nil {
		return tls.Certificate{}, "", err
	}
	cert, err := tls.X509KeyPair(data, data)
	if err != nil {
		return tls.Certificate{}, "", err
	}
	hash := sha256.Sum256(cert.Certificate[0])
	return cert, hex.EncodeToString(hash[:]), nil
}

func (p *peer) handlers() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /api/v1/pair", func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Cache-Control", "no-store")
		w.WriteHeader(http.StatusNoContent)
	})
	mux.HandleFunc("POST /api/v1/pair", p.pair)
	mux.HandleFunc("GET /api/v1/status", p.auth("", p.status))
	mux.HandleFunc("GET /api/v1/jobs", p.auth("phone", p.list))
	mux.HandleFunc("POST /api/v1/jobs", p.auth("phone", p.submit))
	mux.HandleFunc("POST /api/v1/jobs/{id}/reprocess", p.auth("phone", p.reprocess))
	mux.HandleFunc("GET /api/v1/jobs/{id}/result", p.auth("phone", p.result))
	mux.HandleFunc("POST /api/v1/depth", p.auth("pc", p.submitDepth))
	mux.HandleFunc("GET /api/v1/depth/{id}", p.auth("pc", p.depthStatus))
	mux.HandleFunc("GET /api/v1/depth/{id}/result", p.auth("pc", p.depthResult))
	return mux
}

func jsonReply(w http.ResponseWriter, code int, data any) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(code)
	if err := json.NewEncoder(w).Encode(data); err != nil {
		log.Printf("writing response: %v", err)
	}
}

func problem(w http.ResponseWriter, code int, message string) {
	jsonReply(w, code, map[string]string{"error": message})
}

func (p *peer) createInvite(host string, role string) (string, error) {
	if role != "phone" && role != "pc" {
		return "", errors.New("Choose an Android or PC pairing code.")
	}
	host = strings.TrimSpace(host)
	ip := net.ParseIP(host)
	isHost := regexp.MustCompile(`^[a-zA-Z0-9](?:[a-zA-Z0-9.-]{0,250}[a-zA-Z0-9])?$`).MatchString(host)
	if ip == nil && !isHost {
		return "", errors.New("Enter a valid IP address or hostname.")
	}
	token := newKey(32)
	address := net.JoinHostPort(host, p.port)
	data, err := json.Marshal(pairing{URL: "https://" + address, Pin: p.pin,
		CA: base64.RawURLEncoding.EncodeToString(p.certificate), Token: token, Role: role})
	if err != nil {
		return "", err
	}
	code := "contour:v1:" + base64.RawURLEncoding.EncodeToString(data)
	var qr string
	if role == "phone" {
		fingerprint := sha256.Sum256(p.certificate)
		qr = "contour:v2:" + address + "|" + base64.RawURLEncoding.EncodeToString(fingerprint[:]) + "|" + token
	}
	p.s.mu.Lock()
	p.s.invite = invite{Hash: tokenHash(token), Code: code, QR: qr, Expires: time.Now().Add(10 * time.Minute), Role: role}
	p.s.mu.Unlock()
	return code, nil
}

func (p *peer) pair(w http.ResponseWriter, r *http.Request) {
	var request struct {
		Token string `json:"token"`
		Key   string `json:"key"`
		Name  string `json:"name"`
	}
	decoder := json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096))
	decoder.DisallowUnknownFields()
	if err := decoder.Decode(&request); err != nil || !validToken(request.Token) || !validToken(request.Key) {
		problem(w, 400, "Invalid pairing request.")
		return
	}
	p.s.mu.Lock()
	defer p.s.mu.Unlock()
	current := p.s.invite
	if time.Now().After(current.Expires) || subtle.ConstantTimeCompare([]byte(current.Hash), []byte(tokenHash(request.Token))) != 1 {
		problem(w, 403, "This pairing code has expired or has already been used.")
		return
	}
	newDevice := device{ID: newKey(16), Name: cleanName(request.Name, "Device"), Hash: tokenHash(request.Key), Paired: time.Now().UTC(), Role: current.Role}
	if err := p.s.changeLocked(func(state *diskState) { state.Devices = append(state.Devices, newDevice) }); err != nil {
		problem(w, 500, "Could not store the device.")
		return
	}
	p.s.invite = invite{}
	jsonReply(w, 200, p.identityLocked())
}

func (p *peer) auth(role string, handler func(http.ResponseWriter, *http.Request, device)) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		token, ok := strings.CutPrefix(r.Header.Get("Authorization"), "Bearer ")
		if !ok || !validToken(token) {
			problem(w, 401, "Pair this device first.")
			return
		}
		hash := tokenHash(token)
		p.s.mu.Lock()
		var match device
		for _, d := range p.s.state.Devices {
			if subtle.ConstantTimeCompare([]byte(d.Hash), []byte(hash)) == 1 {
				match = d
				break
			}
		}
		p.s.mu.Unlock()
		if match.ID == "" {
			problem(w, 401, "This device is no longer paired.")
			return
		}
		if role != "" && match.Role != role {
			problem(w, 403, "This pairing does not allow that operation.")
			return
		}
		handler(w, r, match)
	}
}

func (p *peer) identityLocked() identity {
	s := p.s.state
	result := identity{ID: s.ID, Name: s.Name, Ready: s.Engine != "" && !p.s.installingDriver,
		DriverUpdating: p.s.installingDriver, Hardware: p.hardware, Extreme: true}
	if s.Partner != nil {
		result.Partner = s.Partner.ID
	}
	var medium, high, extreme int
	for _, task := range s.Jobs {
		switch task.Status {
		case "processing":
			result.Busy = true
		case "queued":
			result.Queued++
		}
		if task.Status == "done" && task.Kind == "scan" && task.Mode == "single" && task.Seconds > 0 && task.Photos > 0 {
			switch task.Quality {
			case "extreme":
				result.ExtremeSeconds += task.Seconds / float64(task.Photos)
				extreme++
			case "high":
				result.HighSeconds += task.Seconds / float64(task.Photos)
				high++
			case "medium":
				result.MediumSeconds += task.Seconds / float64(task.Photos)
				medium++
			}
		}
	}
	if medium > 0 {
		result.MediumSeconds /= float64(medium)
	}
	if high > 0 {
		result.HighSeconds /= float64(high)
	}
	if extreme > 0 {
		result.ExtremeSeconds /= float64(extreme)
	}
	return result
}

func (p *peer) status(w http.ResponseWriter, r *http.Request, d device) {
	p.s.mu.Lock()
	out := p.identityLocked()
	p.s.mu.Unlock()
	jsonReply(w, 200, out)
}

func (p *peer) list(w http.ResponseWriter, r *http.Request, d device) {
	p.s.mu.Lock()
	jobs := make([]job, 0)
	for i := len(p.s.state.Jobs) - 1; i >= 0; i-- {
		task := p.s.state.Jobs[i]
		if task.Owner == d.ID {
			jobs = append(jobs, task)
		}
	}
	p.s.mu.Unlock()
	jsonReply(w, 200, map[string][]job{"jobs": jobs})
}

func (p *peer) submit(w http.ResponseWriter, r *http.Request, d device) {
	upload := r.Header.Get("X-Contour-Upload")
	quality := r.Header.Get("X-Contour-Quality")
	mode := r.Header.Get("X-Contour-Mode")
	if mode == "" {
		mode = "single"
	}
	if mode != "single" && mode != "split" {
		problem(w, 400, "Invalid processing mode.")
		return
	}
	if !uploadPattern.MatchString(upload) || qualityRank(quality) == 0 {
		problem(w, 400, "Invalid upload ID or quality setting.")
		return
	}
	if quality == "extreme" && mode == "split" {
		problem(w, 400, "Maximum detail uses one PC.")
		return
	}
	title, err := scanTitle(r)
	if err != nil {
		problem(w, 400, err.Error())
		return
	}
	if r.Header.Get("Content-Type") != "application/zip" {
		problem(w, 415, "Expected a ZIP of JPEG photos.")
		return
	}
	p.s.mu.Lock()
	for _, task := range p.s.state.Jobs {
		if task.Owner == d.ID && task.Upload == upload {
			p.s.mu.Unlock()
			jsonReply(w, 200, task)
			return
		}
	}
	p.s.mu.Unlock()
	if r.ContentLength > maxUpload {
		problem(w, 413, "The photo set exceeds 750 MiB.")
		return
	}

	temp, err := os.CreateTemp(filepath.Join(p.s.dir, "incoming"), "upload-")
	if err != nil {
		problem(w, 500, "PC storage is unavailable.")
		return
	}
	defer os.Remove(temp.Name())
	_, copyErr := io.Copy(temp, http.MaxBytesReader(w, r.Body, maxUpload))
	closeErr := temp.Close()
	if copyErr != nil || closeErr != nil {
		var tooLarge *http.MaxBytesError
		if errors.As(copyErr, &tooLarge) {
			problem(w, 413, "The photo set exceeds 750 MiB.")
			return
		}
		problem(w, 400, "Upload interrupted. Try again.")
		return
	}
	count, err := readPhotos(temp.Name(), "")
	if err != nil {
		problem(w, 422, err.Error())
		return
	}
	p.s.mu.Lock()
	defer p.s.mu.Unlock()
	stillPaired := false
	for _, paired := range p.s.state.Devices {
		if paired.ID == d.ID {
			stillPaired = true
		}
	}
	if !stillPaired {
		problem(w, 401, "This device is no longer paired.")
		return
	}
	for _, task := range p.s.state.Jobs {
		if task.Owner == d.ID && task.Upload == upload {
			jsonReply(w, 200, task)
			return
		}
	}
	task := job{ID: newKey(16), Owner: d.ID, Upload: upload, Title: title, Quality: quality, Status: "queued", Photos: count, Created: time.Now().UTC(), Kind: "scan", Mode: mode}
	dir := p.s.jobDir(task.ID)
	if err := os.Mkdir(dir, 0700); err != nil {
		problem(w, 500, "Could not create job.")
		return
	}
	if err := os.Rename(temp.Name(), filepath.Join(dir, "input.zip")); err != nil {
		os.RemoveAll(dir)
		problem(w, 500, "Could not store photos.")
		return
	}
	if err := p.s.changeLocked(func(state *diskState) { state.Jobs = append(state.Jobs, task) }); err != nil {
		os.RemoveAll(dir)
		problem(w, 500, "Could not store the job.")
		return
	}
	p.s.wakeWorker()
	jsonReply(w, 201, task)
}

func scanTitle(r *http.Request) (string, error) {
	value := r.Header.Get("X-Contour-Title")
	if len(value) > 512 {
		return "", errors.New("Scan title is too long.")
	}
	title, err := base64.RawURLEncoding.DecodeString(value)
	if err != nil || !utf8.Valid(title) {
		return "", errors.New("Scan title is invalid.")
	}
	return cleanName(string(title), ""), nil
}

func (p *peer) reprocess(w http.ResponseWriter, r *http.Request, d device) {
	title, err := scanTitle(r)
	if err != nil {
		problem(w, 400, err.Error())
		return
	}
	task, status, err := p.s.reprocess(r.PathValue("id"), d.ID, r.Header.Get("X-Contour-Quality"), title)
	if err != nil {
		problem(w, status, err.Error())
		return
	}
	jsonReply(w, status, task)
}

func (p *peer) result(w http.ResponseWriter, r *http.Request, d device) {
	id := r.PathValue("id")
	p.s.mu.Lock()
	var ready bool
	for _, task := range p.s.state.Jobs {
		if task.Owner == d.ID && task.ID == id && task.Status == "done" {
			ready = true
			break
		}
	}
	p.s.mu.Unlock()
	if !ready {
		problem(w, 404, "This result is unavailable.")
		return
	}
	w.Header().Set("Content-Type", "application/octet-stream")
	w.Header().Set("Content-Disposition", `attachment; filename="contour-model.ply"`)
	w.Header().Set("Cache-Control", "private, no-store")
	http.ServeFile(w, r, filepath.Join(p.s.jobDir(id), "result.ply"))
}

func readPhotos(archive string, target string) (int, error) {
	z, err := zip.OpenReader(archive)
	if err != nil {
		return 0, errors.New("The photo ZIP is unreadable.")
	}
	defer z.Close()
	if len(z.File) < minPhotos || len(z.File) > maxPhotos {
		return 0, fmt.Errorf("Choose between %d and %d JPEG photos.", minPhotos, maxPhotos)
	}
	names := make(map[string]bool, len(z.File))
	var total uint64
	for _, file := range z.File {
		if !photoName.MatchString(file.Name) || names[file.Name] || !file.Mode().IsRegular() || file.UncompressedSize64 > uint64(maxFile) {
			return 0, errors.New("The ZIP contains an unsupported photo entry.")
		}
		names[file.Name] = true
		total += file.UncompressedSize64
		if total > uint64(maxUpload) {
			return 0, errors.New("The photo set exceeds 750 MiB.")
		}
		r, err := file.Open()
		if err != nil {
			return 0, errors.New("Could not open a photo.")
		}
		if target == "" {
			cfg, decodeErr := jpeg.DecodeConfig(io.LimitReader(r, 2<<20))
			r.Close()
			if decodeErr != nil || cfg.Width < 320 || cfg.Height < 320 || int64(cfg.Width)*int64(cfg.Height) > 120_000_000 {
				return 0, errors.New("Use readable camera JPEGs of at least 320 by 320 pixels.")
			}
			continue
		}
		f, err := os.OpenFile(filepath.Join(target, file.Name), os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
		if err != nil {
			r.Close()
			return 0, err
		}
		n, copyErr := io.Copy(f, io.LimitReader(r, int64(file.UncompressedSize64)+1))
		err = f.Close()
		r.Close()
		if copyErr != nil || err != nil || n != int64(file.UncompressedSize64) {
			return 0, errors.New("A photo in the ZIP is damaged.")
		}
	}
	return len(z.File), nil
}

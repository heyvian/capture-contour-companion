package main

import (
	"context"
	"crypto/ecdsa"
	"crypto/sha256"
	"crypto/x509"
	_ "embed"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"runtime"
	"strings"
	"time"
)

var appVersion = "0.2.13"

const updateRepo = "https://github.com/heyvian/capture-contour-companion/releases/"
const updateChannel = "https://raw.githubusercontent.com/heyvian/capture-contour-companion/app-updates/"

//go:embed update_public_key.txt
var releasePublicKey string

var appReleaseVersion = regexp.MustCompile(`^\d{1,4}\.\d{1,4}\.\d{1,4}$`)

type updateAsset struct {
	File   string `json:"file"`
	Digest string `json:"sha256"`
	Bytes  int64  `json:"bytes"`
}

type appRelease struct {
	Version string      `json:"version"`
	Windows updateAsset `json:"windows"`
}

type appUpdateState struct {
	Release                          appRelease
	Status                           string
	LastCheck                        time.Time
	Checking, Downloading, Requested bool
	Installer                        string
	Failed                           bool
}

func githubReleaseGet(ctx context.Context, endpoint string) (*http.Response, error) {
	client := &http.Client{CheckRedirect: func(next *http.Request, chain []*http.Request) error {
		host := next.URL.Hostname()
		if len(chain) >= 5 || next.URL.Scheme != "https" ||
			host != "github.com" && host != "release-assets.githubusercontent.com" && host != "objects.githubusercontent.com" && host != "raw.githubusercontent.com" {
			return errors.New("Unexpected GitHub Releases redirect.")
		}
		return nil
	}}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, endpoint, nil)
	if err != nil {
		return nil, err
	}
	resp, err := client.Do(req)
	if err != nil {
		return nil, err
	}
	if resp.StatusCode != http.StatusOK {
		resp.Body.Close()
		return nil, fmt.Errorf("GitHub Releases returned HTTP %d.", resp.StatusCode)
	}
	return resp, nil
}

func releaseOrChannel(ctx context.Context, releasePath, channelPath string) (*http.Response, error) {
	response, err := githubReleaseGet(ctx, updateRepo+releasePath)
	if err == nil {
		return response, nil
	}
	return githubReleaseGet(ctx, updateChannel+channelPath)
}

func readAppRelease(ctx context.Context) (appRelease, error) {
	ctx, cancel := context.WithTimeout(ctx, 15*time.Second)
	defer cancel()
	resp, err := releaseOrChannel(ctx, "latest/download/update.json", "update.json")
	if err != nil {
		return appRelease{}, err
	}
	defer resp.Body.Close()
	data, err := io.ReadAll(io.LimitReader(resp.Body, 8193))
	if err != nil || len(data) > 8192 {
		return appRelease{}, errors.New("The release manifest could not be read.")
	}
	return verifyAppManifest(data)
}

func verifyAppManifest(data []byte) (appRelease, error) {
	var envelope struct{ Payload, Signature string }
	if json.Unmarshal(data, &envelope) != nil {
		return appRelease{}, errors.New("The release manifest is unreadable.")
	}
	payload, err := base64.RawURLEncoding.DecodeString(envelope.Payload)
	if err != nil {
		return appRelease{}, err
	}
	signature, err := base64.RawURLEncoding.DecodeString(envelope.Signature)
	if err != nil {
		return appRelease{}, err
	}
	pinned, err := base64.StdEncoding.DecodeString(strings.TrimSpace(releasePublicKey))
	if err != nil {
		return appRelease{}, err
	}
	key, err := x509.ParsePKIXPublicKey(pinned)
	if err != nil {
		return appRelease{}, err
	}
	publicKey, ok := key.(*ecdsa.PublicKey)
	hash := sha256.Sum256(payload)
	if !ok || !ecdsa.VerifyASN1(publicKey, hash[:], signature) {
		return appRelease{}, errors.New("The release signature could not be verified.")
	}
	var release appRelease
	if json.Unmarshal(payload, &release) != nil || !appReleaseVersion.MatchString(release.Version) ||
		release.Windows.File != "Contour-Companion-Setup-"+release.Version+"-x64.exe" ||
		!certHash.MatchString(release.Windows.Digest) || release.Windows.Bytes <= 0 || release.Windows.Bytes > 150<<20 {
		return appRelease{}, errors.New("The signed release data is invalid.")
	}
	return release, nil
}

func downloadAppRelease(ctx context.Context, root string, release appRelease) (string, error) {
	ctx, cancel := context.WithTimeout(ctx, 10*time.Minute)
	defer cancel()
	dir := filepath.Join(root, "app-updates")
	if err := os.MkdirAll(dir, 0700); err != nil {
		return "", err
	}
	out := filepath.Join(dir, release.Windows.File)
	if verifyUpdateFile(out, release.Windows) {
		return out, nil
	}
	versioned := "v" + release.Version + "/" + release.Windows.File
	resp, err := releaseOrChannel(ctx, "download/"+versioned, versioned)
	if err != nil {
		return "", err
	}
	defer resp.Body.Close()
	temp, err := os.CreateTemp(dir, ".update-")
	if err != nil {
		return "", err
	}
	defer os.Remove(temp.Name())
	hash := sha256.New()
	bytes, copyErr := io.Copy(io.MultiWriter(temp, hash), io.LimitReader(resp.Body, release.Windows.Bytes+1))
	closeErr := temp.Close()
	if copyErr != nil || closeErr != nil || bytes != release.Windows.Bytes || hex.EncodeToString(hash.Sum(nil)) != release.Windows.Digest {
		return "", errors.New("The downloaded setup did not match the signed release.")
	}
	if err := os.Rename(temp.Name(), out); err != nil {
		return "", err
	}
	return out, nil
}

func verifyUpdateFile(path string, asset updateAsset) bool {
	file, err := os.Open(path)
	if err != nil {
		return false
	}
	defer file.Close()
	hash := sha256.New()
	n, err := io.Copy(hash, io.LimitReader(file, asset.Bytes+1))
	return err == nil && n == asset.Bytes && hex.EncodeToString(hash.Sum(nil)) == asset.Digest
}

func (d *dashboard) appUpdateLoop() {
	if runtime.GOOS != "windows" {
		return
	}
	d.checkAppRelease()
	tick := time.NewTicker(5 * time.Second)
	defer tick.Stop()
	for {
		select {
		case <-d.ctx.Done():
			return
		case <-tick.C:
			s := d.p.s
			s.mu.Lock()
			last := d.appUpdate.LastCheck
			auto := s.state.AutoUpdate
			failed := d.appUpdate.Failed
			s.mu.Unlock()
			if time.Since(last) >= 6*time.Hour {
				d.checkAppRelease()
			}
			if auto && !failed {
				d.stageAppUpdate(false)
			}
			d.applyAppUpdate()
		}
	}
}

func (d *dashboard) checkAppRelease() {
	s := d.p.s
	s.mu.Lock()
	if d.appUpdate.Checking || d.appUpdate.Downloading || d.appUpdate.Installer != "" {
		s.mu.Unlock()
		return
	}
	d.appUpdate.Checking = true
	d.appUpdate.LastCheck = time.Now()
	d.appUpdate.Failed = false
	d.appUpdate.Status = "Checking GitHub Releases…"
	s.mu.Unlock()
	go func() {
		release, err := readAppRelease(d.ctx)
		s.mu.Lock()
		defer s.mu.Unlock()
		d.appUpdate.Checking = false
		d.appUpdate.Release = appRelease{}
		if err != nil {
			d.appUpdate.Status = err.Error()
			return
		}
		if !newer(release.Version, appVersion) {
			d.appUpdate.Status = "Companion is up to date."
			return
		}
		d.appUpdate.Release = release
		d.appUpdate.Status = "Companion " + release.Version + " is available."
	}()
}

func (d *dashboard) stageAppUpdate(manual bool) {
	if runtime.GOOS != "windows" {
		return
	}
	s := d.p.s
	s.mu.Lock()
	if manual {
		d.appUpdate.Requested = true
		d.appUpdate.Failed = false
		if d.appUpdate.Installer != "" {
			s.installingApp = true
		}
	}
	release := d.appUpdate.Release
	if release.Version == "" || d.appUpdate.Checking || d.appUpdate.Downloading || d.appUpdate.Installer != "" {
		s.mu.Unlock()
		return
	}
	d.appUpdate.Downloading = true
	d.appUpdate.Status = "Downloading Companion " + release.Version + "…"
	s.mu.Unlock()
	go func() {
		file, err := downloadAppRelease(d.ctx, s.dir, release)
		s.mu.Lock()
		defer s.mu.Unlock()
		d.appUpdate.Downloading = false
		if err != nil {
			d.appUpdate.Failed = true
			d.appUpdate.Status = err.Error()
			return
		}
		d.appUpdate.Installer = file
		d.appUpdate.Status = "Update verified. Waiting for active scans to finish."
		s.installingApp = d.appUpdate.Requested || s.state.AutoUpdate
	}()
}

func (d *dashboard) applyAppUpdate() {
	s := d.p.s
	s.mu.Lock()
	if d.appUpdate.Installer == "" || s.installing || s.installingDriver || d.appUpdate.Failed ||
		!d.appUpdate.Requested && !s.state.AutoUpdate {
		s.mu.Unlock()
		return
	}
	for _, task := range s.state.Jobs {
		if task.Status == "processing" {
			s.mu.Unlock()
			return
		}
	}
	path, asset := d.appUpdate.Installer, d.appUpdate.Release.Windows
	s.installingApp = true
	s.mu.Unlock()
	if err := restartWithUpdate(path, asset.Digest); err != nil {
		s.mu.Lock()
		s.installingApp = false
		d.appUpdate.Failed = true
		d.appUpdate.Status = err.Error()
		s.mu.Unlock()
		s.wakeWorker()
		return
	}
	d.stop()
}

func (d *dashboard) appUpdateStatus(w http.ResponseWriter, r *http.Request) {
	s := d.p.s
	s.mu.Lock()
	view := map[string]any{
		"installed": appVersion,
		"available": d.appUpdate.Release.Version,
		"status":    d.appUpdate.Status,
		"working":   d.appUpdate.Checking || d.appUpdate.Downloading || s.installingApp,
		"auto":      s.state.AutoUpdate,
	}
	s.mu.Unlock()
	jsonReply(w, http.StatusOK, view)
}

func (d *dashboard) changeAutoUpdate(w http.ResponseWriter, r *http.Request) {
	s := d.p.s
	enable := r.FormValue("enabled") == "1"
	s.mu.Lock()
	err := s.changeLocked(func(state *diskState) { state.AutoUpdate = enable })
	if err == nil && !enable && !d.appUpdate.Requested {
		s.installingApp = false
		s.wakeWorker()
	}
	s.mu.Unlock()
	if err != nil {
		d.reply(w, r, "Could not save the update preference.")
		return
	}
	if enable {
		d.checkAppRelease()
	}
	http.Redirect(w, r, d.base, http.StatusSeeOther)
}

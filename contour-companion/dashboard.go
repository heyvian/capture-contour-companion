package main

import (
	"context"
	_ "embed"
	"fmt"
	"html/template"
	"net"
	"net/http"
	"os"
	"path/filepath"
	"runtime"
	"slices"
	"strings"
	"time"

	qrcode "github.com/skip2/go-qrcode"
)

//go:embed dashboard.html
var dashboardHTML string

//go:embed dashboard.css
var dashboardCSS string

//go:embed dashboard.js
var dashboardJS string

var dashboardTemplate = template.Must(template.New("dashboard").Parse(dashboardHTML))

type dashboard struct {
	p         *peer
	host      string
	base      string
	stop      context.CancelFunc
	ctx       context.Context
	updates   dependencyStatus
	checking  bool
	driver    driverProgress
	appUpdate appUpdateState
}

type dashboardData struct {
	Base, Name, Engine, Notice, Invite, InviteRole, Expires, Partner string
	Hardware                                                         hardware
	Addresses                                                        []string
	Devices                                                          []device
	Jobs                                                             []job
	Installing, Windows                                              bool
	Checking, InstallingDriver                                       bool
	MagicDNS, EngineUpdate, EngineVersion, EngineNote                string
	DriverVersion, DriverNote                                        string
	DriverUpdate                                                     driverRelease
	AppVersion                                                       string
	AutoUpdate                                                       bool
}

func (d *dashboard) handlers() http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /{$}", d.home)
	mux.HandleFunc("GET /ping", func(w http.ResponseWriter, r *http.Request) { w.WriteHeader(204) })
	mux.HandleFunc("GET /app.css", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/css; charset=utf-8")
		fmt.Fprint(w, dashboardCSS)
	})
	mux.HandleFunc("GET /app.js", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/javascript; charset=utf-8")
		fmt.Fprint(w, dashboardJS)
	})
	mux.HandleFunc("POST /invite", d.invite)
	mux.HandleFunc("POST /settings", d.settings)
	mux.HandleFunc("POST /engine", d.install)
	mux.HandleFunc("POST /updates", d.checkUpdates)
	mux.HandleFunc("POST /driver", d.installDriver)
	mux.HandleFunc("GET /driver-progress", d.driverProgress)
	mux.HandleFunc("GET /app-update-status", d.appUpdateStatus)
	mux.HandleFunc("POST /app-update-check", func(w http.ResponseWriter, r *http.Request) {
		d.checkAppRelease()
		http.Redirect(w, r, d.base, http.StatusSeeOther)
	})
	mux.HandleFunc("POST /app-update-install", func(w http.ResponseWriter, r *http.Request) {
		d.stageAppUpdate(true)
		http.Redirect(w, r, d.base, http.StatusSeeOther)
	})
	mux.HandleFunc("POST /app-update-auto", d.changeAutoUpdate)
	mux.HandleFunc("GET /invite.png", d.invitePNG)
	mux.HandleFunc("POST /revoke", d.revoke)
	mux.HandleFunc("POST /partner", d.partner)
	mux.HandleFunc("POST /unpartner", d.unpartner)
	mux.HandleFunc("POST /delete", d.delete)
	mux.HandleFunc("POST /reprocess", d.reprocess)
	mux.HandleFunc("GET /log/{id}", d.jobFile("colmap.log", "text/plain; charset=utf-8"))
	mux.HandleFunc("GET /result/{id}", d.jobFile("result.ply", "application/octet-stream"))
	mux.HandleFunc("POST /stop", func(w http.ResponseWriter, r *http.Request) {
		fmt.Fprint(w, "Contour Companion has stopped. Open it from the Start menu to restart.")
		time.AfterFunc(500*time.Millisecond, d.stop)
	})
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.Host != d.host || !strings.HasPrefix(r.URL.Path, d.base) {
			http.NotFound(w, r)
			return
		}
		if r.Method == "POST" {
			origin := r.Header.Get("Origin")
			if origin != "" && origin != "http://"+d.host {
				http.Error(w, "Invalid origin", 403)
				return
			}
			r.Body = http.MaxBytesReader(w, r.Body, 32<<10)
		}
		w.Header().Set("Cache-Control", "no-store")
		w.Header().Set("X-Content-Type-Options", "nosniff")
		// Chromium sends Origin: null on form POSTs from a no-referrer document.
		w.Header().Set("Referrer-Policy", "same-origin")
		w.Header().Set("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self'; connect-src 'self'; form-action 'self'; base-uri 'none'; frame-ancestors 'none'")
		http.StripPrefix(strings.TrimSuffix(d.base, "/"), mux).ServeHTTP(w, r)
	})
}

func (d *dashboard) home(w http.ResponseWriter, r *http.Request) {
	s := d.p.s
	s.mu.Lock()
	state := s.state
	data := dashboardData{Base: d.base, Name: state.Name, Engine: state.Engine, Notice: s.note,
		Hardware: d.p.hardware, Installing: s.installing, Windows: runtime.GOOS == "windows",
		Devices: slices.Clone(state.Devices), Jobs: slices.Clone(state.Jobs),
		Checking: d.checking, InstallingDriver: s.installingDriver, MagicDNS: d.updates.MagicDNS,
		EngineVersion: d.updates.EngineVersion, EngineNote: d.updates.EngineNote,
		DriverVersion: d.updates.DriverVersion, DriverNote: d.updates.DriverNote, DriverUpdate: d.updates.DriverRelease,
		AppVersion: appVersion, AutoUpdate: state.AutoUpdate}
	if data.EngineVersion == "" {
		data.EngineVersion = state.EngineVersion
	}
	if data.DriverVersion == "" {
		data.DriverVersion = d.p.hardware.Driver
	}
	if state.Engine != "" && newer(d.updates.EngineRelease.Version, data.EngineVersion) {
		data.EngineUpdate = d.updates.EngineRelease.Version
	}
	if state.Partner != nil {
		data.Partner = state.Partner.Name
	}
	if s.invite.Code != "" && time.Now().Before(s.invite.Expires) {
		data.Invite, data.InviteRole, data.Expires = s.invite.Code, s.invite.Role, s.invite.Expires.Local().Format("15:04")
	}
	s.mu.Unlock()
	data.Addresses = addresses()
	slices.Reverse(data.Jobs)
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	_ = dashboardTemplate.Execute(w, data)
}

func addresses() []string {
	list, _ := net.InterfaceAddrs()
	var hosts []string
	for _, candidate := range list {
		netIP, _, err := net.ParseCIDR(candidate.String())
		if err != nil || netIP.To4() == nil || netIP.IsLoopback() || netIP.IsLinkLocalUnicast() {
			continue
		}
		hosts = append(hosts, netIP.String())
	}
	if len(hosts) == 0 {
		hosts = append(hosts, "127.0.0.1")
	}
	return hosts
}

func (d *dashboard) reply(w http.ResponseWriter, r *http.Request, note string) {
	d.p.s.mu.Lock()
	d.p.s.note = note
	d.p.s.mu.Unlock()
	http.Redirect(w, r, d.base, http.StatusSeeOther)
}

func (d *dashboard) invite(w http.ResponseWriter, r *http.Request) {
	host, role := r.FormValue("address"), r.FormValue("role")
	_, err := d.p.createInvite(host, role)
	if err != nil {
		d.reply(w, r, err.Error())
		return
	}
	d.reply(w, r, "Pairing code ready. It expires in 10 minutes.")
}

func (d *dashboard) settings(w http.ResponseWriter, r *http.Request) {
	if err := r.ParseForm(); err != nil {
		d.reply(w, r, "Could not read the settings form.")
		return
	}
	var engine string
	if r.PostForm.Has("engine") {
		var err error
		engine, err = resolveEngine(r.PostForm.Get("engine"))
		if err != nil {
			d.reply(w, r, err.Error())
			return
		}
	}
	s := d.p.s
	s.mu.Lock()
	err := s.changeLocked(func(state *diskState) {
		if r.PostForm.Has("engine") {
			if state.Engine != engine {
				state.EngineVersion = ""
				d.updates.EngineVersion = ""
				d.updates.EngineNote = ""
			}
			state.Engine = engine
		}
		state.Name = cleanName(r.PostForm.Get("name"), state.Name)
	})
	s.mu.Unlock()
	if err != nil {
		d.reply(w, r, "Could not save PC settings.")
		return
	}
	s.wakeWorker()
	d.reply(w, r, "PC settings saved.")
}

func (d *dashboard) install(w http.ResponseWriter, r *http.Request) {
	s := d.p.s
	s.mu.Lock()
	if s.installing {
		s.mu.Unlock()
		d.reply(w, r, "COLMAP is already downloading.")
		return
	}
	release := d.updates.EngineRelease
	if s.state.Engine == "" && release.Version == "" {
		release = defaultCOLMAP
	}
	installed := s.state.EngineVersion
	if installed == "" {
		installed = d.updates.EngineVersion
	}
	if release.Version == "" || s.state.Engine != "" && !newer(release.Version, installed) {
		s.mu.Unlock()
		d.reply(w, r, "Check for a newer COLMAP release first.")
		return
	}
	s.installing = true
	s.note = "Downloading and verifying COLMAP. Refresh for progress."
	s.mu.Unlock()
	go func() {
		path, err := fetchEngine(d.ctx, s.dir, release)
		s.mu.Lock()
		defer s.mu.Unlock()
		s.installing = false
		if err == nil {
			err = s.changeLocked(func(state *diskState) {
				state.Engine = path
				state.EngineVersion = release.Version
			})
		}
		if err != nil {
			s.note = "Engine setup failed. " + err.Error()
			return
		}
		d.updates.EngineVersion = release.Version
		d.updates.EngineNote = ""
		s.note = "COLMAP is ready."
		s.wakeWorker()
	}()
	http.Redirect(w, r, d.base, http.StatusSeeOther)
}

func (d *dashboard) revoke(w http.ResponseWriter, r *http.Request) {
	id := r.FormValue("id")
	s := d.p.s
	s.mu.Lock()
	err := s.changeLocked(func(state *diskState) {
		state.Devices = slices.DeleteFunc(state.Devices, func(item device) bool { return item.ID == id })
	})
	s.mu.Unlock()
	if err != nil {
		d.reply(w, r, "Could not revoke the connection.")
		return
	}
	d.reply(w, r, "Connection revoked.")
}

func (d *dashboard) partner(w http.ResponseWriter, r *http.Request) {
	s := d.p.s
	s.mu.Lock()
	name, id := s.state.Name, s.state.ID
	s.mu.Unlock()
	ctx, cancel := context.WithTimeout(r.Context(), 12*time.Second)
	defer cancel()
	link, err := linkPC(ctx, r.FormValue("code"), name, id)
	if err != nil {
		d.reply(w, r, "Could not link the PC. "+err.Error())
		return
	}
	s.mu.Lock()
	err = s.changeLocked(func(state *diskState) { state.Partner = &link })
	s.mu.Unlock()
	if err != nil {
		d.reply(w, r, "Could not save the PC link.")
		return
	}
	d.reply(w, r, "Split partner linked.")
}

func (d *dashboard) unpartner(w http.ResponseWriter, r *http.Request) {
	s := d.p.s
	s.mu.Lock()
	err := s.changeLocked(func(state *diskState) { state.Partner = nil })
	s.mu.Unlock()
	if err != nil {
		d.reply(w, r, "Could not remove the PC link.")
		return
	}
	d.reply(w, r, "Split partner disconnected.")
}

func (d *dashboard) reprocess(w http.ResponseWriter, r *http.Request) {
	_, _, err := d.p.s.reprocess(r.FormValue("id"), "", r.FormValue("quality"), "")
	if err != nil {
		d.reply(w, r, err.Error())
		return
	}
	d.reply(w, r, "Higher-quality scan queued from the original photos.")
}

func (d *dashboard) delete(w http.ResponseWriter, r *http.Request) {
	id := r.FormValue("id")
	s := d.p.s
	s.mu.Lock()
	var err error
	deleted := false
	for i, task := range s.state.Jobs {
		if task.ID != id || task.Status == "processing" {
			continue
		}
		err = s.changeLocked(func(state *diskState) { state.Jobs = slices.Delete(state.Jobs, i, i+1) })
		deleted = err == nil
		break
	}
	s.mu.Unlock()
	if deleted {
		err = os.RemoveAll(s.jobDir(id))
	}
	if err != nil || !deleted {
		d.reply(w, r, "The job could not be removed.")
		return
	}
	d.reply(w, r, "Job removed.")
}

func (d *dashboard) jobFile(filename string, mime string) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		id := r.PathValue("id")
		s := d.p.s
		s.mu.Lock()
		found := false
		for _, task := range s.state.Jobs {
			if task.ID == id {
				found = true
				break
			}
		}
		s.mu.Unlock()
		if !found {
			http.NotFound(w, r)
			return
		}
		w.Header().Set("Content-Type", mime)
		if filename == "result.ply" {
			w.Header().Set("Content-Disposition", `attachment; filename="contour-model.ply"`)
		}
		http.ServeFile(w, r, filepath.Join(s.jobDir(id), filename))
	}
}

func (d *dashboard) invitePNG(w http.ResponseWriter, r *http.Request) {
	s := d.p.s
	s.mu.Lock()
	code := s.invite.QR
	usable := s.invite.Role == "phone" && code != "" && time.Now().Before(s.invite.Expires)
	s.mu.Unlock()
	if !usable {
		http.NotFound(w, r)
		return
	}
	png, err := qrcode.Encode(code, qrcode.High, -12)
	if err != nil {
		http.Error(w, "Could not display the invitation QR code.", 500)
		return
	}
	w.Header().Set("Content-Type", "image/png")
	_, _ = w.Write(png)
}

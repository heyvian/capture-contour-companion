package main

import (
	"errors"
	"net/http"
	"os"
	"runtime"
)

type driverProgress struct {
	Phase      string `json:"phase"`
	Version    string `json:"version"`
	Downloaded int64  `json:"downloaded"`
	Total      int64  `json:"total"`
	Message    string `json:"message"`
}

func (d *dashboard) driverProgress(w http.ResponseWriter, _ *http.Request) {
	s := d.p.s
	s.mu.Lock()
	progress := d.driver
	s.mu.Unlock()
	jsonReply(w, http.StatusOK, progress)
}

type dependencyStatus struct {
	MagicDNS      string
	EngineVersion string
	EngineNote    string
	DriverVersion string
	DriverNote    string
	EngineRelease colmapRelease
	DriverRelease driverRelease
}

func (d *dashboard) startChecks() {
	s := d.p.s
	s.mu.Lock()
	if d.checking {
		s.mu.Unlock()
		return
	}
	d.checking = true
	engine, engineVersion := s.state.Engine, s.state.EngineVersion
	s.mu.Unlock()

	go func() {
		report := dependencyStatus{MagicDNS: detectMagicDNS(d.ctx), EngineVersion: engineVersion}
		if runtime.GOOS == "windows" {
			report.EngineVersion = installedCOLMAP(d.ctx, engine)
			if report.EngineVersion == "" {
				report.EngineVersion = engineVersion
			}
			release, err := latestCOLMAP(d.ctx)
			if err != nil {
				report.EngineNote = "Could not check COLMAP releases."
			} else {
				report.EngineRelease = release
				switch {
				case engine != "" && report.EngineVersion == "":
					report.EngineNote = "Could not read the installed COLMAP version."
				case engine != "" && !newer(release.Version, report.EngineVersion):
					report.EngineNote = "COLMAP is up to date."
				}
			}

			graphics := detectHardware()
			report.DriverVersion = graphics.Driver
			if graphics.GPU == "" {
				report.DriverNote = "Use NVIDIA App or the driver finder if your PC has an NVIDIA GPU."
			} else {
				driver, err := latestNVIDIA(d.ctx, graphics.GPU, driverOSID(d.ctx))
				if err != nil {
					report.DriverNote = err.Error()
				} else if newer(driver.Version, graphics.Driver) {
					report.DriverRelease = driver
				} else {
					report.DriverNote = "NVIDIA reports no newer Game Ready driver for this GPU."
				}
			}
		}
		s.mu.Lock()
		defer s.mu.Unlock()
		if engine != s.state.Engine {
			report.EngineVersion = s.state.EngineVersion
			report.EngineNote = ""
		}
		d.updates = report
		d.checking = false
	}()
}

func (d *dashboard) checkUpdates(w http.ResponseWriter, r *http.Request) {
	d.startChecks()
	http.Redirect(w, r, d.base, http.StatusSeeOther)
}

func (d *dashboard) installDriver(w http.ResponseWriter, r *http.Request) {
	s := d.p.s
	s.mu.Lock()
	offer := d.updates.DriverRelease
	if s.installingDriver || offer.Version == "" {
		s.mu.Unlock()
		d.reply(w, r, "Check for a compatible NVIDIA driver before installing.")
		return
	}
	for _, task := range s.state.Jobs {
		if task.Status == "processing" {
			s.mu.Unlock()
			d.reply(w, r, "Finish the active scan before updating the GPU driver.")
			return
		}
	}
	s.installingDriver = true
	d.driver = driverProgress{Phase: "download", Version: offer.Version}
	s.mu.Unlock()
	go func() {
		file, err := downloadDriver(d.ctx, s.dir, offer, func(downloaded, total int64) {
			s.mu.Lock()
			d.driver.Downloaded, d.driver.Total = downloaded, total
			s.mu.Unlock()
		})
		if err == nil {
			s.mu.Lock()
			d.driver.Phase = "verify"
			s.mu.Unlock()
			err = runDriverSetup(d.ctx, file, func() {
				s.mu.Lock()
				d.driver.Phase = "installer"
				s.mu.Unlock()
			})
			if errors.Is(err, invalidDriverSignature) {
				_ = os.Remove(file)
			}
		}
		s.mu.Lock()
		s.installingDriver = false
		if err == nil {
			d.driver.Phase = "done"
			d.driver.Message = "NVIDIA installer finished. Restart Windows if the installer requested it."
		} else {
			d.driver.Phase = "error"
			d.driver.Message = err.Error()
		}
		s.mu.Unlock()
		s.wakeWorker()
		d.startChecks()
	}()
	http.Redirect(w, r, d.base, http.StatusSeeOther)
}

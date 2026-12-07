package main

import (
	"context"
	"crypto/tls"
	"errors"
	"flag"
	"fmt"
	"log"
	"net"
	"net/http"
	"os"
	"os/signal"
	"path/filepath"
	"runtime"
	"strings"
	"time"
)

func main() {
	dir := flag.String("data", "", "data directory")
	addr := flag.String("listen", ":47653", "HTTPS address for paired devices")
	adminAddr := flag.String("dashboard", "127.0.0.1:0", "local dashboard address")
	engine := flag.String("engine", "", "initial path to COLMAP")
	noBrowser := flag.Bool("no-browser", false, "do not open a browser at startup")
	flag.Parse()
	if *dir == "" {
		base := os.Getenv("LOCALAPPDATA")
		if base == "" {
			base, _ = os.UserConfigDir()
		}
		if base == "" {
			log.Fatal("data directory unavailable")
		}
		*dir = filepath.Join(base, "Contour Companion")
	}
	if err := os.MkdirAll(*dir, 0700); err != nil {
		log.Fatal(err)
	}
	if !*noBrowser {
		if prior, err := os.ReadFile(filepath.Join(*dir, "dashboard.url")); err == nil {
			url := strings.TrimSpace(string(prior))
			if strings.HasPrefix(url, "http://127.0.0.1:") {
				client := &http.Client{Timeout: time.Second}
				resp, err := client.Get(url + "ping")
				if err == nil {
					resp.Body.Close()
					if resp.StatusCode == http.StatusNoContent {
						_ = openBrowser(url)
						return
					}
				}
			}
		}
	}
	local, err := net.Listen("tcp", *adminAddr)
	if err != nil {
		log.Fatal(err)
	}
	defer local.Close()
	if ip := local.Addr().(*net.TCPAddr).IP; !ip.IsLoopback() {
		log.Fatal("dashboard must bind to loopback")
	}
	remote, err := net.Listen("tcp", *addr)
	if err != nil {
		log.Fatal(err)
	}
	defer remote.Close()
	logFile, err := os.OpenFile(filepath.Join(*dir, "companion.log"), os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0600)
	if err == nil {
		defer logFile.Close()
		log.SetOutput(logFile)
	}
	host, _ := os.Hostname()
	s, err := openStore(*dir, host)
	if err != nil {
		log.Fatal(err)
	}
	if *engine != "" {
		path, err := resolveEngine(*engine)
		if err != nil {
			log.Fatal(err)
		}
		s.mu.Lock()
		err = s.changeLocked(func(state *diskState) { state.Engine = path; state.EngineVersion = "" })
		s.mu.Unlock()
		if err != nil {
			log.Fatal(err)
		}
	}
	tlsCert, pin, err := loadTLS(*dir)
	if err != nil {
		log.Fatal(err)
	}
	_, port, _ := net.SplitHostPort(remote.Addr().String())
	p := &peer{s: s, pin: pin, port: port, hardware: detectHardware(), certificate: tlsCert.Certificate[0]}
	ctx, cancel := signal.NotifyContext(context.Background(), os.Interrupt)
	defer cancel()
	web := &dashboard{p: p, host: local.Addr().String(), base: "/" + newKey(24) + "/", stop: cancel, ctx: ctx}
	localURL := "http://" + web.host + web.base
	shortcut := filepath.Join(*dir, "dashboard.url")
	if err := atomicWrite(shortcut, []byte(localURL)); err != nil {
		log.Fatal(err)
	}
	defer os.Remove(shortcut)
	localServer := &http.Server{Handler: web.handlers(), ReadHeaderTimeout: 5 * time.Second, ReadTimeout: 15 * time.Second, IdleTimeout: 30 * time.Second, MaxHeaderBytes: 32 << 10}
	remoteServer := &http.Server{Handler: p.handlers(), ReadHeaderTimeout: 7 * time.Second, ReadTimeout: 30 * time.Minute, WriteTimeout: 35 * time.Minute, IdleTimeout: 45 * time.Second, MaxHeaderBytes: 32 << 10}
	go func() {
		if err := localServer.Serve(local); err != nil && !errors.Is(err, http.ErrServerClosed) {
			log.Printf("dashboard: %v", err)
			cancel()
		}
	}()
	go func() {
		tlsListener := tls.NewListener(remote, &tls.Config{Certificates: []tls.Certificate{tlsCert}, MinVersion: tls.VersionTLS12})
		if err := remoteServer.Serve(tlsListener); err != nil && !errors.Is(err, http.ErrServerClosed) {
			log.Printf("peer: %v", err)
			cancel()
		}
	}()
	done := make(chan struct{})
	go func() { defer close(done); worker(ctx, s, p.hardware) }()
	if runtime.GOOS == "windows" {
		web.startChecks()
		go web.appUpdateLoop()
	}
	if *noBrowser {
		fmt.Println(localURL)
	} else if err := openBrowser(localURL); err != nil {
		log.Printf("dashboard could not open: %v", err)
	}
	<-ctx.Done()
	_ = localServer.Close()
	_ = remoteServer.Close()
	select {
	case <-done:
	case <-time.After(12 * time.Second):
	}
}

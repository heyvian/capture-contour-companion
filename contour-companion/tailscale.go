package main

import (
	"context"
	"encoding/json"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"runtime"
	"strings"
	"time"
)

var magicDNSName = regexp.MustCompile(`^[a-z0-9](?:[a-z0-9.-]*[a-z0-9])?\.ts\.net$`)

func detectMagicDNS(ctx context.Context) string {
	binary, err := exec.LookPath("tailscale")
	if err != nil && runtime.GOOS == "windows" {
		for _, root := range []string{os.Getenv("ProgramFiles"), os.Getenv("ProgramW6432")} {
			if root == "" {
				continue
			}
			path := filepath.Join(root, "Tailscale", "tailscale.exe")
			if info, check := os.Stat(path); check == nil && info.Mode().IsRegular() {
				binary = path
				break
			}
		}
	}
	if binary == "" {
		return ""
	}
	check, cancel := context.WithTimeout(ctx, 2500*time.Millisecond)
	defer cancel()
	command := exec.CommandContext(check, binary, "status", "--json")
	hideWindow(command)
	output, err := command.Output()
	if err != nil {
		return ""
	}
	return readMagicDNS(output)
}

func readMagicDNS(output []byte) string {
	var status struct {
		BackendState   string
		Self           struct{ DNSName string }
		CurrentTailnet *struct{ MagicDNSEnabled *bool }
	}
	if json.Unmarshal(output, &status) != nil || status.BackendState != "Running" {
		return ""
	}
	if status.CurrentTailnet != nil && status.CurrentTailnet.MagicDNSEnabled != nil && !*status.CurrentTailnet.MagicDNSEnabled {
		return ""
	}
	name := strings.ToLower(strings.TrimSuffix(status.Self.DNSName, "."))
	if len(name) > 253 || !magicDNSName.MatchString(name) || strings.Contains(name, "..") {
		return ""
	}
	return name
}

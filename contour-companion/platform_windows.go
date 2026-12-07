package main

import (
	"bufio"
	"context"
	"errors"
	"os"
	"os/exec"
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"time"
)

func hideWindow(cmd *exec.Cmd) {
	cmd.SysProcAttr = &syscall.SysProcAttr{HideWindow: true, CreationFlags: 0x08000000}
}

func driverOSID(ctx context.Context) string {
	ctx, cancel := context.WithTimeout(ctx, 3*time.Second)
	defer cancel()
	cmd := exec.CommandContext(ctx, "reg.exe", "query", `HKLM\SOFTWARE\Microsoft\Windows NT\CurrentVersion`, "/v", "CurrentBuildNumber")
	hideWindow(cmd)
	data, err := cmd.Output()
	if err != nil {
		return ""
	}
	fields := strings.Fields(string(data))
	if len(fields) == 0 {
		return ""
	}
	build, _ := strconv.Atoi(fields[len(fields)-1])
	if build >= 22000 {
		return "135"
	}
	if build >= 10240 {
		return "57"
	}
	return ""
}

var invalidDriverSignature = errors.New("Windows could not verify the NVIDIA signature. No installer was run.")

func runDriverSetup(ctx context.Context, installer string, installerStarted func()) error {
	ctx, cancel := context.WithTimeout(ctx, time.Hour)
	defer cancel()
	const script = `
$ErrorActionPreference = 'Stop'
$file = $env:CONTOUR_DRIVER_INSTALLER
$signature = Get-AuthenticodeSignature -LiteralPath $file
if ($signature.Status -ne 'Valid' -or $signature.SignerCertificate.Subject -notmatch '(?:^|,\s*)O=NVIDIA Corporation(?:,|$)') { exit 3 }
Write-Output 'CONTOUR_INSTALLER'
try { $process = Start-Process -FilePath $file -Verb RunAs -PassThru -Wait }
catch { exit 5 }
if ($process.ExitCode -notin @(0, 1641, 3010)) {
    Write-Output ('CONTOUR_EXIT=' + $process.ExitCode)
    exit 4
}
`
	cmd := exec.CommandContext(ctx, "powershell.exe", "-NoLogo", "-NoProfile", "-NonInteractive", "-Command", script)
	cmd.Env = append(os.Environ(), "CONTOUR_DRIVER_INSTALLER="+installer)
	hideWindow(cmd)
	output, err := cmd.StdoutPipe()
	if err != nil {
		return err
	}
	if err := cmd.Start(); err != nil {
		return errors.New("Could not start Windows PowerShell to verify the NVIDIA installer.")
	}
	scanner := bufio.NewScanner(output)
	var installerCode string
	for scanner.Scan() {
		line := strings.TrimSpace(scanner.Text())
		if line == "CONTOUR_INSTALLER" {
			installerStarted()
		} else if value, ok := strings.CutPrefix(line, "CONTOUR_EXIT="); ok {
			if _, err := strconv.ParseInt(value, 10, 64); err == nil {
				installerCode = value
			}
		}
	}
	if err := cmd.Wait(); err != nil {
		var exit *exec.ExitError
		if errors.As(err, &exit) {
			switch exit.ExitCode() {
			case 3:
				return invalidDriverSignature
			case 4:
				if installerCode != "" {
					return errors.New("NVIDIA installation ended with exit code " + installerCode + ".")
				}
			case 5:
				return errors.New("Windows authorization was declined or the NVIDIA installer could not open.")
			}
		}
		return errors.New("The NVIDIA installer could not start. Review the Windows authorization prompt and try again.")
	}
	return nil
}

func openBrowser(url string) error {
	cmd := exec.Command("rundll32.exe", "url.dll,FileProtocolHandler", url)
	hideWindow(cmd)
	return cmd.Start()
}

func restartWithUpdate(installer, digest string) error {
	executable, err := os.Executable()
	if err != nil {
		return err
	}
	if _, err := os.Stat(filepath.Join(filepath.Dir(executable), "Uninstall.exe")); err != nil {
		return errors.New("Install Companion using its setup EXE before enabling automatic installation.")
	}
	const script = `
$ErrorActionPreference = 'Stop'
$exe = $env:CONTOUR_UPDATE_EXE
$setup = $env:CONTOUR_UPDATE_SETUP
try { Wait-Process -Id $env:CONTOUR_UPDATE_PID -Timeout 45 -ErrorAction Stop }
catch {
    if (Get-Process -Id $env:CONTOUR_UPDATE_PID -ErrorAction SilentlyContinue) { exit 2 }
}
try {
    if ((Get-FileHash -LiteralPath $setup -Algorithm SHA256).Hash -ne $env:CONTOUR_UPDATE_HASH) { exit 3 }
    $result = Start-Process -FilePath $setup -ArgumentList '/S' -PassThru -Wait
    if ($result.ExitCode -ne 0) { exit 4 }
}
finally { Start-Process -FilePath $exe }
`
	cmd := exec.Command("powershell.exe", "-NoLogo", "-NoProfile", "-NonInteractive", "-Command", script)
	cmd.Env = append(os.Environ(), "CONTOUR_UPDATE_EXE="+executable, "CONTOUR_UPDATE_SETUP="+installer,
		"CONTOUR_UPDATE_HASH="+digest, "CONTOUR_UPDATE_PID="+strconv.Itoa(os.Getpid()))
	hideWindow(cmd)
	return cmd.Start()
}

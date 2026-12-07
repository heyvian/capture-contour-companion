//go:build !windows

package main

import (
	"context"
	"errors"
	"os/exec"
)

func hideWindow(cmd *exec.Cmd)     {}
func openBrowser(url string) error { return exec.Command("xdg-open", url).Start() }

func driverOSID(context.Context) string { return "" }

var invalidDriverSignature = errors.New("Windows signature verification is unavailable.")

func runDriverSetup(context.Context, string, func()) error { return invalidDriverSignature }

func restartWithUpdate(string, string) error { return errors.New("The app setup runs on Windows.") }

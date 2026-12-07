package main

import (
	"context"
	"encoding/csv"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"time"
)

type hardware struct {
	GPU    string `json:"gpu"`
	VRAM   int    `json:"vram"`
	Cores  int    `json:"cores"`
	Driver string `json:"driver,omitempty"`
}

func detectHardware() hardware {
	h := hardware{Cores: runtime.NumCPU()}
	ctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
	defer cancel()
	binary, err := exec.LookPath("nvidia-smi")
	if err != nil && runtime.GOOS == "windows" && os.Getenv("ProgramFiles") != "" {
		binary = filepath.Join(os.Getenv("ProgramFiles"), "NVIDIA Corporation", "NVSMI", "nvidia-smi.exe")
	}
	if binary == "" {
		return h
	}
	command := exec.CommandContext(ctx, binary, "--query-gpu=name,memory.total,driver_version", "--format=csv,noheader,nounits")
	hideWindow(command)
	data, err := command.Output()
	if err != nil {
		return h
	}
	reader := csv.NewReader(strings.NewReader(string(data)))
	reader.TrimLeadingSpace = true
	rows, err := reader.ReadAll()
	if err != nil {
		return h
	}
	for _, row := range rows {
		if len(row) != 3 {
			continue
		}
		memory, err := strconv.Atoi(strings.TrimSpace(row[1]))
		if err == nil && memory > h.VRAM {
			h.GPU = cleanName(row[0], "NVIDIA GPU")
			h.VRAM = memory
			h.Driver = strings.TrimSpace(row[2])
		}
	}
	return h
}

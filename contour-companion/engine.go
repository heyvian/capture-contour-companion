package main

import (
	"archive/zip"
	"bufio"
	"context"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"log"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"time"
)

func resolveEngine(path string) (string, error) {
	path = strings.Trim(strings.TrimSpace(path), `"`)
	if path == "" {
		return "", nil
	}
	path, err := filepath.Abs(path)
	if err != nil {
		return "", err
	}
	info, err := os.Stat(path)
	if err != nil {
		return "", errors.New("COLMAP could not be found at that path.")
	}
	if info.IsDir() {
		for _, name := range []string{"bin/colmap.exe", "colmap.exe", "bin/colmap", "colmap"} {
			if stat, err := os.Stat(filepath.Join(path, name)); err == nil && stat.Mode().IsRegular() {
				return resolveEngine(filepath.Join(path, name))
			}
		}
		return "", errors.New("Choose the COLMAP folder or its executable.")
	}
	name := strings.ToLower(info.Name())
	if !info.Mode().IsRegular() || (name != "colmap.exe" && (runtime.GOOS == "windows" || name != "colmap")) {
		return "", errors.New("Choose the COLMAP executable (colmap.exe).")
	}
	return path, nil
}

func fetchEngine(ctx context.Context, root string, release colmapRelease) (string, error) {
	if runtime.GOOS != "windows" {
		return "", errors.New("Automatic engine installation runs on Windows.")
	}
	if !releasedVersion.MatchString(release.Version) || !certHash.MatchString(release.SHA256) || release.Size <= 0 {
		return "", errors.New("The COLMAP release could not be verified.")
	}
	final := filepath.Join(root, "COLMAP-"+release.Version)
	if path := findEngine(final); path != "" {
		return path, nil
	}
	stage, err := os.MkdirTemp(root, "engine-")
	if err != nil {
		return "", err
	}
	defer os.RemoveAll(stage)
	ctx, cancel := context.WithTimeout(ctx, 45*time.Minute)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, release.URL, nil)
	if err != nil {
		return "", err
	}
	response, err := http.DefaultClient.Do(req)
	if err != nil {
		return "", err
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		return "", fmt.Errorf("COLMAP download returned %s", response.Status)
	}
	archive := filepath.Join(stage, "colmap.zip")
	f, err := os.OpenFile(archive, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
	if err != nil {
		return "", err
	}
	hash := sha256.New()
	n, err := io.Copy(io.MultiWriter(f, hash), io.LimitReader(response.Body, release.Size+1))
	closeErr := f.Close()
	if err != nil {
		return "", err
	}
	if closeErr != nil {
		return "", closeErr
	}
	if n != release.Size || hex.EncodeToString(hash.Sum(nil)) != release.SHA256 {
		return "", errors.New("The COLMAP download did not match its published checksum.")
	}
	unpack := filepath.Join(stage, "files")
	if err := os.Mkdir(unpack, 0700); err != nil {
		return "", err
	}
	if err := unpackEngine(archive, unpack); err != nil {
		return "", err
	}
	engine := findEngine(unpack)
	if engine == "" {
		return "", errors.New("The COLMAP archive contained no executable.")
	}
	relative, err := filepath.Rel(unpack, engine)
	if err != nil {
		return "", err
	}
	if err := os.Rename(unpack, final); err != nil {
		return "", err
	}
	return resolveEngine(filepath.Join(final, relative))
}

func findEngine(root string) string {
	var found string
	_ = filepath.WalkDir(root, func(path string, entry os.DirEntry, err error) error {
		if err != nil {
			return err
		}
		if !entry.IsDir() && strings.EqualFold(entry.Name(), "colmap.exe") {
			found = path
			return io.EOF
		}
		return nil
	})
	return found
}

func unpackEngine(path string, dest string) error {
	z, err := zip.OpenReader(path)
	if err != nil {
		return err
	}
	defer z.Close()
	var total uint64
	for _, item := range z.File {
		name := strings.TrimSuffix(item.Name, "/")
		if !filepath.IsLocal(filepath.FromSlash(name)) || strings.ContainsAny(name, ":\\") {
			return errors.New("Invalid path in the COLMAP archive.")
		}
		target := filepath.Join(dest, filepath.FromSlash(name))
		if item.FileInfo().IsDir() {
			if err := os.MkdirAll(target, 0700); err != nil {
				return err
			}
			continue
		}
		if !item.Mode().IsRegular() || item.UncompressedSize64 > 1<<30 || total+item.UncompressedSize64 > 3<<30 {
			return errors.New("The COLMAP archive exceeded its extraction limits.")
		}
		total += item.UncompressedSize64
		if err := os.MkdirAll(filepath.Dir(target), 0700); err != nil {
			return err
		}
		src, err := item.Open()
		if err != nil {
			return err
		}
		out, err := os.OpenFile(target, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0600)
		if err != nil {
			src.Close()
			return err
		}
		n, err := io.Copy(out, io.LimitReader(src, int64(item.UncompressedSize64)+1))
		outErr := out.Close()
		src.Close()
		if err != nil || outErr != nil || n != int64(item.UncompressedSize64) {
			return errors.New("A file in the COLMAP archive could not be extracted.")
		}
	}
	return nil
}

func worker(ctx context.Context, s *store, hardware hardware) {
	tick := time.NewTicker(3 * time.Second)
	defer tick.Stop()
	for ctx.Err() == nil {
		task, path, ok := s.nextJob()
		if !ok {
			select {
			case <-ctx.Done():
				return
			case <-s.wake:
			case <-tick.C:
			}
			continue
		}
		started := time.Now()
		dir := s.jobDir(task.ID)
		var kind, message string
		var bytes int64
		var err error
		if task.Kind == "depth" {
			kind = "Depth maps"
			bytes, err = runDepthJob(ctx, dir, path, task.Quality)
		} else if task.Mode == "split" {
			s.mu.Lock()
			partner := s.state.Partner
			s.mu.Unlock()
			if partner == nil {
				err = errors.New("No split partner configured.")
			} else {
				kind, bytes, err = reconstructSplit(ctx, dir, path, task, *partner, hardware)
			}
			if err != nil && ctx.Err() == nil {
				log.Printf("split job %s fell back to this PC: %v", task.ID, err)
				message = "Split unavailable. Processed on this PC."
				kind, bytes, err = reconstruct(ctx, dir, path, task.Quality)
			}
		} else {
			kind, bytes, err = reconstruct(ctx, dir, path, task.Quality)
		}
		if ctx.Err() != nil {
			s.finishJob(task.ID, "queued", "", "", 0, 0)
			return
		}
		if err != nil {
			log.Printf("job %s failed: %v", task.ID, err)
			s.finishJob(task.ID, "failed", err.Error(), "", 0, 0)
			continue
		}
		s.finishJob(task.ID, "done", message, kind, bytes, time.Since(started).Seconds())
	}
}

func reconstruct(ctx context.Context, dir string, engine string, quality string) (string, int64, error) {
	engine, err := resolveEngine(engine)
	if err != nil || engine == "" {
		return "", 0, errors.New("Set a working COLMAP path in Companion.")
	}
	work := filepath.Join(dir, "work")
	if err := os.RemoveAll(work); err != nil {
		return "", 0, err
	}
	images := filepath.Join(work, "photos")
	workspace := filepath.Join(work, "model")
	for _, path := range []string{images, workspace} {
		if err := os.MkdirAll(path, 0700); err != nil {
			return "", 0, err
		}
	}
	if _, err := readPhotos(filepath.Join(dir, "input.zip"), images); err != nil {
		return "", 0, err
	}
	output, err := os.OpenFile(filepath.Join(dir, "colmap.log"), os.O_CREATE|os.O_TRUNC|os.O_WRONLY, 0600)
	if err != nil {
		return "", 0, err
	}
	defer output.Close()
	command := exec.CommandContext(ctx, engine, "automatic_reconstructor", "--workspace_path", workspace, "--image_path", images,
		"--quality", quality, "--data_type", "individual", "--mesher", "poisson", "--use_gpu", "1")
	command.Dir = filepath.Dir(engine)
	command.Stdout, command.Stderr = output, output
	hideWindow(command)
	runErr := command.Run()
	dense := filepath.Join(workspace, "dense")
	candidates, _ := os.ReadDir(dense)
	var best, kind string
	var count int64
	for _, model := range candidates {
		if !model.IsDir() {
			continue
		}
		for _, name := range []string{"meshed-poisson.ply", "fused.ply"} {
			file := filepath.Join(dense, model.Name(), name)
			bytes := plySize(file)
			if bytes == 0 || (kind == "Mesh" && name == "fused.ply") {
				continue
			}
			if bytes > count || (kind == "Point cloud" && name == "meshed-poisson.ply") {
				best, count = file, bytes
				kind = "Mesh"
				if name == "fused.ply" {
					kind = "Point cloud"
				}
			}
		}
	}
	if best == "" {
		if runErr != nil {
			return "", 0, errors.New("COLMAP stopped. Check the PC job log, CUDA driver and photo overlap.")
		}
		return "", 0, errors.New("COLMAP found no surface. Try a brighter scene and more overlapping photos.")
	}
	to := filepath.Join(dir, "result.ply")
	if err := os.Rename(best, to); err != nil {
		return "", 0, err
	}
	if err := os.RemoveAll(work); err != nil {
		log.Printf("cleaning job workspace: %v", err)
	}
	return kind, count, nil
}

func plySize(path string) int64 {
	f, err := os.Open(path)
	if err != nil {
		return 0
	}
	defer f.Close()
	stat, err := f.Stat()
	if err != nil || stat.Size() < 64 || stat.Size() > maxResult {
		return 0
	}
	r := bufio.NewScanner(io.LimitReader(f, 64<<10))
	if !r.Scan() || strings.TrimSpace(r.Text()) != "ply" {
		return 0
	}
	for r.Scan() {
		line := strings.TrimSpace(r.Text())
		if strings.HasPrefix(line, "element vertex ") && line != "element vertex 0" {
			return stat.Size()
		}
	}
	return 0
}

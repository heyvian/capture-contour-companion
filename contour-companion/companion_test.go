package main

import (
	"archive/zip"
	"bytes"
	"context"
	"crypto/tls"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"image"
	"image/jpeg"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strings"
	"testing"
	"time"
)

func testPeer(t *testing.T, name string) (*peer, string) {
	t.Helper()
	s, err := openStore(t.TempDir(), name)
	if err != nil {
		t.Fatal(err)
	}
	certificate, pin, err := loadTLS(s.dir)
	if err != nil {
		t.Fatal(err)
	}
	p := &peer{s: s, pin: pin, certificate: certificate.Certificate[0], hardware: hardware{GPU: "Test GPU", VRAM: 8192, Cores: 6}}
	server := httptest.NewUnstartedServer(p.handlers())
	server.TLS = &tls.Config{Certificates: []tls.Certificate{certificate}}
	server.StartTLS()
	t.Cleanup(server.Close)
	_, p.port, _ = net.SplitHostPort(server.Listener.Addr().String())
	return p, server.URL
}

func pairPhone(t *testing.T, p *peer, endpoint string) (pcLink, string) {
	t.Helper()
	_, err := p.createInvite("127.0.0.1", "phone")
	if err != nil {
		t.Fatal(err)
	}
	p.s.mu.Lock()
	code := p.s.invite.Code
	p.s.mu.Unlock()
	inv := decodeTestInvitation(t, code)
	link := pcLink{URL: endpoint, Pin: inv.Pin, Key: newKey(32)}
	request, _ := json.Marshal(map[string]string{"token": inv.Token, "key": link.Key, "name": "Test Android"})
	client := link.client()
	t.Cleanup(client.CloseIdleConnections)
	ctx, cancel := context.WithTimeout(t.Context(), 4*time.Second)
	defer cancel()
	var info identity
	if err := link.call(ctx, client, http.MethodPost, "/api/v1/pair", "application/json",
		bytes.NewReader(request), int64(len(request)), nil, &info); err != nil {
		t.Fatal(err)
	}
	link.ID = info.ID
	if err := link.call(ctx, client, http.MethodPost, "/api/v1/pair", "application/json",
		bytes.NewReader(request), int64(len(request)), nil, &info); err == nil {
		t.Fatal("invitation could be reused")
	}
	return link, code
}

func testPhotos(t *testing.T) []byte {
	t.Helper()
	var encoded bytes.Buffer
	if err := jpeg.Encode(&encoded, image.NewGray(image.Rect(0, 0, 360, 360)), nil); err != nil {
		t.Fatal(err)
	}
	var archive bytes.Buffer
	z := zip.NewWriter(&archive)
	for i := 1; i <= 12; i++ {
		file, err := z.Create(fmt.Sprintf("%04d.jpg", i))
		if err != nil {
			t.Fatal(err)
		}
		if _, err := file.Write(encoded.Bytes()); err != nil {
			t.Fatal(err)
		}
	}
	if err := z.Close(); err != nil {
		t.Fatal(err)
	}
	return archive.Bytes()
}

func uploadTest(t *testing.T, link pcLink, mode string, data []byte) job {
	t.Helper()
	client := link.client()
	defer client.CloseIdleConnections()
	headers := map[string]string{"X-Contour-Quality": "high", "X-Contour-Mode": mode,
		"X-Contour-Upload": "11111111-2222-4333-8444-555555555555"}
	var task, again job
	for _, out := range []*job{&task, &again} {
		err := link.call(t.Context(), client, http.MethodPost, "/api/v1/jobs", "application/zip",
			bytes.NewReader(data), int64(len(data)), headers, out)
		if err != nil {
			t.Fatal(err)
		}
	}
	if task.ID != again.ID {
		t.Fatal("retry created a second job")
	}
	return task
}

func TestPairingScopeAndRetry(t *testing.T) {
	p, endpoint := testPeer(t, "Test")
	phone, _ := pairPhone(t, p, endpoint)
	bad := phone
	bad.Pin = strings.Repeat("0", 64)
	client := bad.client()
	defer client.CloseIdleConnections()
	var info identity
	if err := bad.call(t.Context(), client, http.MethodGet, "/api/v1/status", "", nil, 0, nil, &info); err == nil {
		t.Fatal("wrong TLS fingerprint was accepted")
	}
	peerClient := phone.client()
	defer peerClient.CloseIdleConnections()
	if err := phone.call(t.Context(), peerClient, http.MethodGet, "/api/v1/depth/invalid", "", nil, 0, nil, &info); err == nil ||
		!strings.Contains(err.Error(), "does not allow") {
		t.Fatalf("phone reached the PC-only API: %v", err)
	}
	task := uploadTest(t, phone, "single", testPhotos(t))
	other, _ := pairPhone(t, p, endpoint)
	otherClient := other.client()
	defer otherClient.CloseIdleConnections()
	var otherJobs map[string][]job
	if err := other.call(t.Context(), otherClient, http.MethodGet, "/api/v1/jobs", "", nil, 0, nil, &otherJobs); err != nil ||
		len(otherJobs["jobs"]) != 0 {
		t.Fatalf("another phone could list the job: %v", err)
	}
	p.s.mu.Lock()
	if len(p.s.state.Jobs) != 1 || p.s.state.Jobs[0].ID != task.ID {
		t.Fatal("unexpected queue")
	}
	p.s.state.Devices = nil
	p.s.mu.Unlock()
	if err := phone.call(t.Context(), peerClient, http.MethodGet, "/api/v1/status", "", nil, 0, nil, &info); err == nil {
		t.Fatal("revoked phone could still authenticate")
	}
}

func TestReprocessFromRetainedPhotos(t *testing.T) {
	p, endpoint := testPeer(t, "Test")
	phone, _ := pairPhone(t, p, endpoint)
	other, _ := pairPhone(t, p, endpoint)
	client := phone.client()
	defer client.CloseIdleConnections()
	otherClient := other.client()
	defer otherClient.CloseIdleConnections()

	photos := testPhotos(t)
	title := "Pièce d’essai"
	headers := map[string]string{"X-Contour-Quality": "medium",
		"X-Contour-Upload": "11111111-2222-4333-8444-555555555555",
		"X-Contour-Title":  base64.RawURLEncoding.EncodeToString([]byte(title))}
	var original job
	if err := phone.call(t.Context(), client, http.MethodPost, "/api/v1/jobs", "application/zip",
		bytes.NewReader(photos), int64(len(photos)), headers, &original); err != nil {
		t.Fatal(err)
	}
	if original.Title != title {
		t.Fatalf("upload lost title: %q", original.Title)
	}
	p.s.finishJob(original.ID, "done", "", "Mesh", 100, 10)
	path := "/api/v1/jobs/" + original.ID + "/reprocess"
	reprocess := func(link pcLink, client *http.Client, path, quality string) (job, error) {
		var result job
		err := link.call(t.Context(), client, http.MethodPost, path, "", nil, 0,
			map[string]string{"X-Contour-Quality": quality}, &result)
		return result, err
	}
	if _, err := reprocess(other, otherClient, path, "extreme"); err == nil {
		t.Fatal("another phone queued a copy of the original job")
	}
	if _, err := reprocess(phone, client, path, "medium"); err == nil {
		t.Fatal("same-quality reprocessing was accepted")
	}
	high, err := reprocess(phone, client, path, "high")
	if err != nil {
		t.Fatal(err)
	}
	p.s.finishJob(high.ID, "done", "", "Mesh", 110, 15)
	maximum, err := reprocess(phone, client, path, "extreme")
	if err != nil {
		t.Fatal(err)
	}
	again, err := reprocess(phone, client, "/api/v1/jobs/"+high.ID+"/reprocess", "extreme")
	if err != nil || again.ID != maximum.ID || maximum.ID == original.ID || maximum.Title != title ||
		maximum.Photos != original.Photos || maximum.Status != "queued" || maximum.Quality != "extreme" {
		t.Fatalf("unexpected reprocessing jobs: %+v, %+v, %v", maximum, again, err)
	}
	p.s.mu.Lock()
	preserved := p.s.state.Jobs[0]
	p.s.mu.Unlock()
	if preserved.Status != "done" || preserved.ResultBytes != 100 {
		t.Fatalf("original result changed: %+v", preserved)
	}
	if err := os.RemoveAll(p.s.jobDir(original.ID)); err != nil {
		t.Fatal(err)
	}
	archive, err := os.ReadFile(filepath.Join(p.s.jobDir(maximum.ID), "input.zip"))
	if err != nil || !bytes.Equal(photos, archive) {
		t.Fatalf("reprocess copy lost its source photos: %v", err)
	}
}

func TestSplitAcrossTwoCompanions(t *testing.T) {
	if runtime.GOOS == "windows" {
		t.Skip("test fixture uses a POSIX script")
	}
	if _, err := exec.LookPath("python3"); err != nil {
		t.Skip("test fixture needs Python")
	}
	main, endpoint := testPeer(t, "Main")
	secondary, _ := testPeer(t, "Secondary")
	code, err := secondary.createInvite("127.0.0.1", "pc")
	if err != nil {
		t.Fatal(err)
	}
	linked, err := linkPC(t.Context(), code, "Main", main.s.state.ID)
	if err != nil {
		t.Fatal(err)
	}
	engine := filepath.Join(t.TempDir(), "colmap")
	if err := os.WriteFile(engine, []byte(mockCOLMAP), 0700); err != nil {
		t.Fatal(err)
	}
	for _, p := range []*peer{main, secondary} {
		p.s.mu.Lock()
		if err := p.s.changeLocked(func(state *diskState) { state.Engine = engine }); err != nil {
			t.Fatal(err)
		}
		p.s.mu.Unlock()
	}
	main.s.mu.Lock()
	if err := main.s.changeLocked(func(state *diskState) { state.Partner = &linked }); err != nil {
		t.Fatal(err)
	}
	main.s.mu.Unlock()
	phone, _ := pairPhone(t, main, endpoint)
	task := uploadTest(t, phone, "split", testPhotos(t))
	ctx, cancel := context.WithTimeout(t.Context(), 45*time.Second)
	defer cancel()
	for _, p := range []*peer{main, secondary} {
		done := make(chan struct{})
		go func() { defer close(done); worker(ctx, p.s, p.hardware) }()
		t.Cleanup(func() { cancel(); <-done })
	}
	for {
		main.s.mu.Lock()
		current := main.s.state.Jobs[0]
		main.s.mu.Unlock()
		if current.Status == "failed" {
			t.Fatal(current.Message)
		}
		if current.Status == "done" {
			if current.Message != "" {
				t.Fatalf("split fell back: %s", current.Message)
			}
			break
		}
		select {
		case <-time.After(300 * time.Millisecond):
		case <-ctx.Done():
			t.Fatal(ctx.Err())
		}
	}
	secondary.s.mu.Lock()
	depth := secondary.s.state.Jobs[0]
	secondary.s.mu.Unlock()
	if depth.Kind != "depth" || depth.Status != "done" {
		t.Fatalf("secondary did not finish depth: %+v", depth)
	}
	client := phone.client()
	defer client.CloseIdleConnections()
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, endpoint+"/api/v1/jobs/"+task.ID+"/result", nil)
	if err != nil {
		t.Fatal(err)
	}
	request.Header.Set("Authorization", "Bearer "+phone.Key)
	response, err := client.Do(request)
	if err != nil {
		t.Fatal(err)
	}
	defer response.Body.Close()
	data, err := io.ReadAll(response.Body)
	if err != nil || response.StatusCode != 200 || !bytes.HasPrefix(data, []byte("ply\n")) {
		t.Fatal("could not download the reconstructed PLY")
	}
}

func decodeTestInvitation(t *testing.T, code string) pairing {
	t.Helper()
	raw, err := base64.RawURLEncoding.DecodeString(strings.TrimPrefix(code, "contour:v1:"))
	if err != nil {
		t.Fatal(err)
	}
	var inv pairing
	if err := json.Unmarshal(raw, &inv); err != nil {
		t.Fatal(err)
	}
	return inv
}

const mockCOLMAP = `#!/usr/bin/env python3
import pathlib, shutil, struct, sys
step = sys.argv[1]
flags = dict(zip(sys.argv[2::2], sys.argv[3::2]))
def path(key):
    return pathlib.Path(flags[key])
if step == 'automatic_reconstructor' and flags.get('--dense') == '0':
    root=path('--workspace_path')/'sparse'/'0'
    root.mkdir(parents=True)
    (root/'images.bin').write_bytes(struct.pack('<Q',12))
elif step == 'image_undistorter':
    root=path('--output_path')
    root.mkdir()
    shutil.copytree(path('--image_path'),root/'images')
    shutil.copytree(path('--input_path'),root/'sparse')
    stereo=root/'stereo'
    stereo.mkdir()
    (stereo/'patch-match.cfg').write_text(''.join(f'{i:04}.jpg\n__auto__, 12\n' for i in range(1,13)))
    (stereo/'fusion.cfg').write_text(''.join(f'{i:04}.jpg\n' for i in range(1,13)))
elif step == 'patch_match_stereo':
    stereo=path('--workspace_path')/'stereo'
    for name in (stereo/'patch-match.cfg').read_text().splitlines()[::2]:
        for folder in ('depth_maps','normal_maps'):
            (stereo/folder/(name+'.photometric.bin')).write_bytes(b'map')
elif step == 'stereo_fusion':
    stereo=path('--workspace_path')/'stereo'
    assert all(len(list((stereo/folder).glob('*.bin')))==12 for folder in ('depth_maps','normal_maps'))
    path('--output_path').write_bytes(b'ply\nformat ascii 1.0\nelement vertex 1\nproperty float x\nproperty float y\nproperty float z\nend_header\n0 0 0\n')
elif step == 'poisson_mesher':
    shutil.copy(path('--input_path'),path('--output_path'))
else:
    sys.exit(2)
`

func TestDriverUpdateReportsDistinctState(t *testing.T) {
	p, endpoint := testPeer(t, "Tower")
	link, _ := pairPhone(t, p, endpoint)
	client := link.client()
	defer client.CloseIdleConnections()
	p.s.mu.Lock()
	p.s.state.Engine = "COLMAP.exe"
	p.s.installingDriver = true
	p.s.mu.Unlock()

	var status identity
	if err := link.call(t.Context(), client, http.MethodGet, "/api/v1/status", "", nil, 0, nil, &status); err != nil {
		t.Fatal(err)
	}
	if status.Ready || !status.DriverUpdating {
		t.Fatalf("expected a driver update pause on a configured PC: %+v", status)
	}

	p.s.mu.Lock()
	p.s.installingDriver = false
	p.s.mu.Unlock()
	status = identity{}
	if err := link.call(t.Context(), client, http.MethodGet, "/api/v1/status", "", nil, 0, nil, &status); err != nil {
		t.Fatal(err)
	}
	if !status.Ready || status.DriverUpdating {
		t.Fatalf("expected PC to be ready again: %+v", status)
	}
}

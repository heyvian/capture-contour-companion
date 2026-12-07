package main

import (
	"context"
	"encoding/json"
	"encoding/xml"
	"errors"
	"fmt"
	"io"
	"net/http"
	"net/url"
	"os"
	"os/exec"
	"path"
	"path/filepath"
	"regexp"
	"runtime"
	"strconv"
	"strings"
	"time"
)

const colmapAsset = "colmap-x64-windows-cuda.zip"

type colmapRelease struct {
	Version string
	URL     string
	SHA256  string
	Size    int64
}

var defaultCOLMAP = colmapRelease{
	Version: "4.2.1",
	URL:     "https://github.com/colmap/colmap/releases/download/4.2.1/" + colmapAsset,
	SHA256:  "e9c5cbd84c2ea986d2e970a2473fc2d2e6b34a2cdcf5d3df2765c319a63af881",
	Size:    414666626,
}

type driverRelease struct {
	Name      string
	Version   string
	URL       string
	SizeLabel string
}

var releasedVersion = regexp.MustCompile(`^\d{1,4}(?:\.\d{1,4}){1,3}$`)

func newer(remote, current string) bool {
	if !releasedVersion.MatchString(remote) || !releasedVersion.MatchString(current) {
		return false
	}
	left, right := strings.Split(remote, "."), strings.Split(current, ".")
	for i := 0; i < max(len(left), len(right)); i++ {
		a, b := 0, 0
		if i < len(left) {
			a, _ = strconv.Atoi(left[i])
		}
		if i < len(right) {
			b, _ = strconv.Atoi(right[i])
		}
		if a != b {
			return a > b
		}
	}
	return false
}

var engineHelpVersion = regexp.MustCompile(`(?im)\bCOLMAP\s+(\d{1,4}(?:\.\d{1,4}){1,3})\b`)

func installedCOLMAP(ctx context.Context, executable string) string {
	if executable == "" {
		return ""
	}
	ctx, cancel := context.WithTimeout(ctx, 5*time.Second)
	defer cancel()
	command := exec.CommandContext(ctx, executable, "-h")
	command.Dir = filepath.Dir(executable)
	hideWindow(command)
	result, _ := command.CombinedOutput()
	match := engineHelpVersion.FindSubmatch(result)
	if len(match) != 0 {
		return string(match[1])
	}
	return ""
}

func latestCOLMAP(ctx context.Context) (colmapRelease, error) {
	var release struct {
		Tag    string `json:"tag_name"`
		Assets []struct {
			Name   string `json:"name"`
			URL    string `json:"browser_download_url"`
			Digest string `json:"digest"`
			Size   int64  `json:"size"`
		} `json:"assets"`
	}
	const endpoint = "https://api.github.com/repos/colmap/colmap/releases/latest"
	if err := vendorResponse(ctx, endpoint, func(body io.Reader) error {
		return json.NewDecoder(body).Decode(&release)
	}); err != nil {
		return colmapRelease{}, err
	}
	version := strings.TrimPrefix(release.Tag, "v")
	if !releasedVersion.MatchString(version) {
		return colmapRelease{}, errors.New("The release version was unreadable.")
	}
	expected := "https://github.com/colmap/colmap/releases/download/" + release.Tag + "/" + colmapAsset
	for _, asset := range release.Assets {
		hash, _ := strings.CutPrefix(asset.Digest, "sha256:")
		if asset.Name == colmapAsset && asset.URL == expected && certHash.MatchString(hash) &&
			asset.Size > 0 && asset.Size <= 2<<30 {
			return colmapRelease{Version: version, URL: asset.URL, SHA256: hash, Size: asset.Size}, nil
		}
	}
	return colmapRelease{}, errors.New("The release has no verified Windows CUDA package.")
}

func vendorResponse(ctx context.Context, endpoint string, decode func(io.Reader) error) error {
	ctx, cancel := context.WithTimeout(ctx, 8*time.Second)
	defer cancel()
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, endpoint, nil)
	if err != nil {
		return err
	}
	request.Header.Set("User-Agent", "Contour Companion")
	response, err := http.DefaultClient.Do(request)
	if err != nil {
		return err
	}
	defer response.Body.Close()
	if response.StatusCode != http.StatusOK {
		return fmt.Errorf("Vendor service returned HTTP %d.", response.StatusCode)
	}
	return decode(io.LimitReader(response.Body, 2<<20))
}

type nvidiaChoice struct {
	Name string `xml:"Name"`
	ID   string `xml:"Value"`
}

func nvidiaChoices(ctx context.Context, group, parent string) ([]nvidiaChoice, error) {
	values := url.Values{"TypeID": {group}, "ParentID": {parent}}
	const endpoint = "https://www.nvidia.com/Download/API/lookupValueSearch.aspx?"
	var list struct {
		Values []nvidiaChoice `xml:"LookupValues>LookupValue"`
	}
	err := vendorResponse(ctx, endpoint+values.Encode(), func(body io.Reader) error {
		return xml.NewDecoder(body).Decode(&list)
	})
	return list.Values, err
}

var geforceModel = regexp.MustCompile(`^geforce (rtx|gtx) (\d{3,4})(?: |$)`)

func normalizedGPU(name string) string {
	return strings.Join(strings.Fields(strings.TrimPrefix(strings.ToLower(strings.TrimSpace(name)), "nvidia ")), " ")
}

func matchingSeries(name string, choices []nvidiaChoice) string {
	model := geforceModel.FindStringSubmatch(normalizedGPU(name))
	if len(model) == 0 {
		return ""
	}
	family := model[2][:2]
	if len(model[2]) == 3 {
		family = model[2][:1] + "00"
	}
	prefix := "geforce " + model[1] + " " + family + " series"
	laptop := strings.Contains(normalizedGPU(name), "laptop") || strings.Contains(normalizedGPU(name), "notebook")
	for _, item := range choices {
		series := normalizedGPU(item.Name)
		if laptop && series == prefix+" (notebooks)" || !laptop && series == prefix {
			return item.ID
		}
	}
	return ""
}

func latestNVIDIA(ctx context.Context, gpu, osID string) (driverRelease, error) {
	if !geforceModel.MatchString(normalizedGPU(gpu)) || (osID != "57" && osID != "135") {
		return driverRelease{}, errors.New("Use NVIDIA App to check drivers for this configuration.")
	}
	choices, err := nvidiaChoices(ctx, "2", "1")
	if err != nil {
		return driverRelease{}, err
	}
	series := matchingSeries(gpu, choices)
	if series == "" {
		return driverRelease{}, errors.New("NVIDIA did not list a matching GPU series.")
	}
	products, err := nvidiaChoices(ctx, "3", series)
	if err != nil {
		return driverRelease{}, err
	}
	var product string
	for _, item := range products {
		if normalizedGPU(item.Name) == normalizedGPU(gpu) {
			product = item.ID
			break
		}
	}
	if product == "" {
		return driverRelease{}, errors.New("NVIDIA did not list an exact match for this GPU.")
	}

	query := url.Values{
		"func": {"DriverManualLookup"}, "psid": {series}, "pfid": {product}, "osID": {osID},
		"languageCode": {"1033"}, "isWHQL": {"1"}, "dch": {"1"}, "sort1": {"0"}, "numberOfResults": {"1"},
	}
	const endpoint = "https://gfwsl.geforce.com/services_toolkit/services/com/nvidia/services/AjaxDriverService.php?"
	var result struct {
		Success string
		IDs     []struct {
			Info struct {
				Name                string
				Version             string
				DownloadURL         string
				DownloadURLFileSize string
				IsWHQL              string
			} `json:"downloadInfo"`
		} `json:"IDS"`
	}
	if err := vendorResponse(ctx, endpoint+query.Encode(), func(body io.Reader) error {
		return json.NewDecoder(body).Decode(&result)
	}); err != nil {
		return driverRelease{}, err
	}
	if result.Success == "1" && len(result.IDs) > 0 {
		match := result.IDs[0].Info
		name, _ := url.QueryUnescape(match.Name)
		if match.IsWHQL == "1" && releasedVersion.MatchString(match.Version) && validDriverURL(match.DownloadURL) {
			return driverRelease{Name: name, Version: match.Version, URL: match.DownloadURL, SizeLabel: match.DownloadURLFileSize}, nil
		}
	}
	return driverRelease{}, errors.New("NVIDIA returned no verified driver download for this GPU.")
}

func validDriverURL(value string) bool {
	u, err := url.Parse(value)
	if err != nil || u.Scheme != "https" || u.User != nil || u.Port() != "" || u.RawQuery != "" || u.Fragment != "" {
		return false
	}
	host := strings.ToLower(u.Hostname())
	return (host == "download.nvidia.com" || strings.HasSuffix(host, ".download.nvidia.com")) &&
		strings.EqualFold(path.Ext(u.Path), ".exe")
}

func downloadDriver(ctx context.Context, dir string, release driverRelease, progress func(int64, int64)) (string, error) {
	if runtime.GOOS != "windows" || !validDriverURL(release.URL) || !releasedVersion.MatchString(release.Version) {
		return "", errors.New("A compatible NVIDIA driver is unavailable.")
	}
	root := filepath.Join(dir, "drivers")
	if err := os.MkdirAll(root, 0700); err != nil {
		return "", err
	}
	final := filepath.Join(root, "NVIDIA-"+release.Version+".exe")
	if info, err := os.Stat(final); err == nil && info.Mode().IsRegular() {
		return final, nil
	}
	ctx, cancel := context.WithTimeout(ctx, 45*time.Minute)
	defer cancel()
	request, err := http.NewRequestWithContext(ctx, http.MethodGet, release.URL, nil)
	if err != nil {
		return "", err
	}
	client := &http.Client{CheckRedirect: func(next *http.Request, prior []*http.Request) error {
		if len(prior) >= 5 || !validDriverURL(next.URL.String()) {
			return errors.New("Unexpected NVIDIA download redirect.")
		}
		return nil
	}}
	response, err := client.Do(request)
	if err != nil {
		return "", err
	}
	defer response.Body.Close()
	const maxDriver int64 = 2 << 30
	if response.StatusCode != http.StatusOK || response.ContentLength > maxDriver {
		return "", errors.New("The NVIDIA driver download is unavailable.")
	}
	temp, err := os.CreateTemp(root, ".driver-")
	if err != nil {
		return "", err
	}
	defer os.Remove(temp.Name())
	transfer := &driverDownload{target: temp, total: response.ContentLength, progress: progress}
	count, copyErr := io.Copy(transfer, io.LimitReader(response.Body, maxDriver+1))
	closeErr := temp.Close()
	if copyErr != nil || closeErr != nil || count == 0 || count > maxDriver ||
		response.ContentLength >= 0 && count != response.ContentLength {
		return "", errors.New("The NVIDIA driver download was interrupted.")
	}
	if err := os.Rename(temp.Name(), final); err != nil {
		return "", err
	}
	return final, nil
}

type driverDownload struct {
	target       io.Writer
	total, count int64
	lastReport   time.Time
	progress     func(int64, int64)
}

func (d *driverDownload) Write(data []byte) (int, error) {
	written, err := d.target.Write(data)
	d.count += int64(written)
	if time.Since(d.lastReport) >= 500*time.Millisecond || d.count == d.total {
		d.lastReport = time.Now()
		d.progress(d.count, d.total)
	}
	return written, err
}

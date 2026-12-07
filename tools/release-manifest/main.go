package main

import (
	"crypto/ecdsa"
	"crypto/rand"
	"crypto/sha256"
	"crypto/x509"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"encoding/pem"
	"flag"
	"fmt"
	"io"
	"log"
	"os"
	"path/filepath"
	"regexp"
)

type asset struct {
	File string `json:"file"`
	SHA256 string `json:"sha256"`
	Bytes int64 `json:"bytes"`
}

func main() {
	version:=flag.String("version","","published app version")
	code:=flag.Int("android-code",0,"Android versionCode")
	key:=flag.String("key","","release signing key file")
	android:=flag.String("android","","signed APK")
	windows:=flag.String("windows","","Windows setup EXE")
	out:=flag.String("out","update.json","signed envelope output")
	flag.Parse()
	if !regexp.MustCompile(`^\d{1,4}\.\d{1,4}\.\d{1,4}$`).MatchString(*version) || *code<=0 {
		log.Fatal("a release version and Android version code are required")
	}
	privatePEM,err:=os.ReadFile(*key)
	if err!=nil {log.Fatal(err)}
	block,_:=pem.Decode(privatePEM)
	if block==nil {log.Fatal("the release signing key is not valid PEM")}
	private,err:=x509.ParseECPrivateKey(block.Bytes)
	if err!=nil || private.Curve.Params().Name!="P-256" {log.Fatal("a P-256 SEC1 signing key is required")}
	apk:=readAsset(*android,"Contour-Scanner-"+*version+".apk")
	setup:=readAsset(*windows,"Contour-Companion-Setup-"+*version+"-x64.exe")
	payload,err:=json.Marshal(map[string]any{"version":*version,"androidCode":*code,"android":apk,"windows":setup})
	if err!=nil {log.Fatal(err)}
	hash:=sha256.Sum256(payload)
	signature,err:=ecdsa.SignASN1(rand.Reader,private,hash[:])
	if err!=nil {log.Fatal(err)}
	encode:=base64.RawURLEncoding.EncodeToString
	envelope,err:=json.Marshal(map[string]string{"payload":encode(payload),"signature":encode(signature)})
	if err!=nil {log.Fatal(err)}
	if err:=os.WriteFile(*out,append(envelope,'\n'),0644);err!=nil {log.Fatal(err)}
	fmt.Println("Signed update manifest for Contour",*version)
}

func readAsset(path, expected string) asset {
	if filepath.Base(path)!=expected {log.Fatalf("expected file name %s",expected)}
	f,err:=os.Open(path)
	if err!=nil {log.Fatal(err)}
	defer f.Close()
	hash:=sha256.New()
	n,err:=io.Copy(hash,f)
	if err!=nil || n==0 {log.Fatal("could not hash the release asset")}
	return asset{File:expected,SHA256:hex.EncodeToString(hash.Sum(nil)),Bytes:n}
}

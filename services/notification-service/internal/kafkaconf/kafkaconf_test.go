package kafkaconf

import (
	"context"
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"math/big"
	"net"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/twmb/franz-go/pkg/kfake"
	"github.com/twmb/franz-go/pkg/kgo"
)

// testCA makes a CA and a server certificate for 127.0.0.1 signed by it; it returns the server's
// TLS config and the path of the CA's PEM file.
func testCA(t *testing.T) (*tls.Config, string) {
	t.Helper()
	caKey, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	caTmpl := &x509.Certificate{
		SerialNumber: big.NewInt(1), Subject: pkix.Name{CommonName: "test CA"},
		NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(time.Hour),
		IsCA: true, BasicConstraintsValid: true, KeyUsage: x509.KeyUsageCertSign,
	}
	caDER, err := x509.CreateCertificate(rand.Reader, caTmpl, caTmpl, &caKey.PublicKey, caKey)
	if err != nil {
		t.Fatal(err)
	}
	ca, _ := x509.ParseCertificate(caDER)
	key, _ := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	tmpl := &x509.Certificate{
		SerialNumber: big.NewInt(2), Subject: pkix.Name{CommonName: "kafka"},
		NotBefore: time.Now().Add(-time.Hour), NotAfter: time.Now().Add(time.Hour),
		IPAddresses: []net.IP{net.ParseIP("127.0.0.1")}, DNSNames: []string{"localhost"},
		ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth}, KeyUsage: x509.KeyUsageDigitalSignature,
	}
	der, err := x509.CreateCertificate(rand.Reader, tmpl, ca, &key.PublicKey, caKey)
	if err != nil {
		t.Fatal(err)
	}
	caFile := filepath.Join(t.TempDir(), "ca.crt")
	if err := os.WriteFile(caFile, pem.EncodeToMemory(&pem.Block{Type: "CERTIFICATE", Bytes: caDER}), 0o600); err != nil {
		t.Fatal(err)
	}
	return &tls.Config{Certificates: []tls.Certificate{{Certificate: [][]byte{der}, PrivateKey: key}}, MinVersion: tls.VersionTLS12}, caFile
}

func TestSignsInOverTLSWithItsOwnUser(t *testing.T) {
	serverTLS, caFile := testCA(t)
	cluster, err := kfake.NewCluster(
		kfake.NumBrokers(1), kfake.TLS(serverTLS), kfake.EnableSASL(),
		kfake.Superuser("PLAIN", "notification-service", "s3cret"), kfake.SeedTopics(1, "payment.events"),
	)
	if err != nil {
		t.Fatal(err)
	}
	defer cluster.Close()

	connect := func(s Security) error {
		opts, err := s.Options()
		if err != nil {
			return err
		}
		client, err := kgo.NewClient(append([]kgo.Opt{kgo.SeedBrokers(cluster.ListenAddrs()...)}, opts...)...)
		if err != nil {
			return err
		}
		defer client.Close()
		ctx, cancel := context.WithTimeout(context.Background(), 5*time.Second)
		defer cancel()
		return client.Ping(ctx)
	}

	if err := connect(Security{Username: "notification-service", Password: "s3cret", CAFile: caFile}); err != nil {
		t.Fatalf("signing in with the right password over TLS: %v", err)
	}
	if err := connect(Security{Username: "notification-service", Password: "wrong", CAFile: caFile}); err == nil {
		t.Fatal("a wrong password was accepted")
	}
	_, otherCA := testCA(t)
	if err := connect(Security{Username: "notification-service", Password: "s3cret", CAFile: otherCA}); err == nil {
		t.Fatal("a broker certificate from another CA was trusted")
	}
}

func TestRefusesHalfConfiguredSecurity(t *testing.T) {
	_, caFile := testCA(t)
	if opts, err := (Security{}).Options(); err != nil || opts != nil {
		t.Fatalf("no settings means plaintext (tests, kfake): %v %v", opts, err)
	}
	for name, s := range map[string]Security{
		"password without user": {Password: "p", CAFile: caFile},
		"user without TLS":      {Username: "u", Password: "p"},
		"user without password": {Username: "u", CAFile: caFile},
		"missing CA file":       {Username: "u", Password: "p", CAFile: "/nonexistent/ca.crt"},
	} {
		if _, err := s.Options(); err == nil {
			t.Errorf("%s: accepted", name)
		}
	}
	empty := filepath.Join(t.TempDir(), "empty.crt")
	_ = os.WriteFile(empty, []byte("not a certificate"), 0o600)
	if _, err := (Security{Username: "u", Password: "p", CAFile: empty}).Options(); err == nil {
		t.Error("a CA file without certificates was accepted")
	}
}

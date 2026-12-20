// Package kafkaconf turns the service's Kafka security settings into client options: TLS that
// trusts the platform's CA, and SASL/PLAIN as this service's own Kafka user (ADR 19).
package kafkaconf

import (
	"crypto/tls"
	"crypto/x509"
	"errors"
	"fmt"
	"os"

	"github.com/twmb/franz-go/pkg/kgo"
	"github.com/twmb/franz-go/pkg/sasl/plain"
)

// Security is how the service signs in to Kafka.
type Security struct {
	Username string // KAFKA_SASL_USERNAME; empty means plaintext without authentication
	Password string // KAFKA_SASL_PASSWORD
	CAFile   string // KAFKA_CA_FILE: PEM certificates of the CA that signed the brokers' certificates
}

// FromEnv reads the settings from the environment.
func FromEnv() Security {
	return Security{
		Username: os.Getenv("KAFKA_SASL_USERNAME"),
		Password: os.Getenv("KAFKA_SASL_PASSWORD"),
		CAFile:   os.Getenv("KAFKA_CA_FILE"),
	}
}

// Options returns the client options for s. A username without a CA is refused: a password must
// never travel over plaintext.
func (s Security) Options() ([]kgo.Opt, error) {
	if s.Username == "" {
		if s.CAFile != "" || s.Password != "" {
			return nil, errors.New("kafka: KAFKA_SASL_USERNAME is required with a password or CA")
		}
		return nil, nil
	}
	if s.Password == "" || s.CAFile == "" {
		return nil, errors.New("kafka: SASL needs KAFKA_SASL_PASSWORD and KAFKA_CA_FILE (TLS)")
	}
	pem, err := os.ReadFile(s.CAFile)
	if err != nil {
		return nil, fmt.Errorf("kafka: reading the CA: %w", err)
	}
	roots := x509.NewCertPool()
	if !roots.AppendCertsFromPEM(pem) {
		return nil, fmt.Errorf("kafka: no certificate in %s", s.CAFile)
	}
	return []kgo.Opt{
		kgo.DialTLSConfig(&tls.Config{RootCAs: roots, MinVersion: tls.VersionTLS12}),
		kgo.SASL(plain.Auth{User: s.Username, Pass: s.Password}.AsMechanism()),
	}, nil
}

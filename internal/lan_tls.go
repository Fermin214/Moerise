package moerise

import (
	"crypto/ecdsa"
	"crypto/elliptic"
	"crypto/rand"
	"crypto/tls"
	"crypto/x509"
	"crypto/x509/pkix"
	"encoding/pem"
	"errors"
	"math/big"
	"net"
	"os"
	"path/filepath"
	"time"
)

type lanAuthority struct {
	certificate *x509.Certificate
	key         *ecdsa.PrivateKey
	fingerprint string
}

func lanCertificateSerial() (*big.Int, error) {
	return rand.Int(rand.Reader, new(big.Int).Lsh(big.NewInt(1), 128))
}

func loadLANAuthority(directory string, reset bool, now time.Time) (lanAuthority, error) {
	path := filepath.Join(directory, "lan-tls", "ca.pem")
	if !reset {
		encoded, err := os.ReadFile(path)
		if err == nil {
			pair, err := tls.X509KeyPair(encoded, encoded)
			if err != nil {
				return lanAuthority{}, err
			}
			key, ok := pair.PrivateKey.(*ecdsa.PrivateKey)
			if !ok || !pair.Leaf.IsCA || now.Before(pair.Leaf.NotBefore) || !now.Before(pair.Leaf.NotAfter) {
				return lanAuthority{}, errors.New("invalid or expired Moerise LAN authority")
			}
			return lanAuthority{pair.Leaf, key, hashBytes(pair.Leaf.Raw)}, nil
		}
		if !errors.Is(err, os.ErrNotExist) {
			return lanAuthority{}, err
		}
	}
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return lanAuthority{}, err
	}
	serial, err := lanCertificateSerial()
	if err != nil {
		return lanAuthority{}, err
	}
	ca := &x509.Certificate{
		SerialNumber: serial, Subject: pkix.Name{CommonName: "Moerise Local Authority"},
		NotBefore: now.Add(-time.Hour), NotAfter: now.AddDate(10, 0, 0),
		IsCA: true, BasicConstraintsValid: true, MaxPathLenZero: true,
		KeyUsage: x509.KeyUsageCertSign | x509.KeyUsageDigitalSignature,
	}
	data, err := x509.CreateCertificate(rand.Reader, ca, ca, &key.PublicKey, key)
	if err != nil {
		return lanAuthority{}, err
	}
	certificate, err := x509.ParseCertificate(data)
	if err != nil {
		return lanAuthority{}, err
	}
	secret, err := x509.MarshalPKCS8PrivateKey(key)
	if err != nil {
		return lanAuthority{}, err
	}
	if err := os.MkdirAll(filepath.Dir(path), 0700); err != nil {
		return lanAuthority{}, err
	}
	file, err := os.CreateTemp(filepath.Dir(path), ".ca-*")
	if err != nil {
		return lanAuthority{}, err
	}
	defer os.Remove(file.Name())
	if err := errors.Join(pem.Encode(file, &pem.Block{Type: "CERTIFICATE", Bytes: data}),
		pem.Encode(file, &pem.Block{Type: "PRIVATE KEY", Bytes: secret}), file.Sync(), file.Close()); err != nil {
		return lanAuthority{}, err
	}
	if err := os.Rename(file.Name(), path); err != nil {
		return lanAuthority{}, err
	}
	return lanAuthority{certificate, key, hashBytes(data)}, nil
}

func (ca lanAuthority) serverCertificate(address net.IP, now time.Time) (tls.Certificate, error) {
	key, err := ecdsa.GenerateKey(elliptic.P256(), rand.Reader)
	if err != nil {
		return tls.Certificate{}, err
	}
	serial, err := lanCertificateSerial()
	if err != nil {
		return tls.Certificate{}, err
	}
	server := &x509.Certificate{
		SerialNumber: serial, Subject: pkix.Name{CommonName: "Moerise Local Server"},
		NotBefore: now.Add(-time.Hour), NotAfter: now.AddDate(1, 0, 0),
		KeyUsage: x509.KeyUsageDigitalSignature, ExtKeyUsage: []x509.ExtKeyUsage{x509.ExtKeyUsageServerAuth},
		IPAddresses: []net.IP{address},
	}
	leaf, err := x509.CreateCertificate(rand.Reader, server, ca.certificate, &key.PublicKey, ca.key)
	if err != nil {
		return tls.Certificate{}, err
	}
	return tls.Certificate{Certificate: [][]byte{leaf, ca.certificate.Raw}, PrivateKey: key}, nil
}

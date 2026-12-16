package core

import (
	"context"
	"encoding/json"
	"fmt"
	"net"
	"syscall"
	"testing"
)

func TestProbeDiagnosisKeepsStagesSeparate(t *testing.T) {
	raw, err := json.Marshal(proxyDiagnosis{
		endpointDiagnosis: endpointDiagnosis{DNS: "literal", TCP: "ok"},
		Target: "cloudflare", Proxy: "ok", TLS: "ok", HTTPS: "unexpected_status", HTTP: 403,
	})
	if err != nil {
		t.Fatal(err)
	}
	var report map[string]any
	if err := json.Unmarshal(raw, &report); err != nil {
		t.Fatal(err)
	}
	for field, expected := range map[string]any{
		"dns": "literal", "tcp": "ok", "proxy": "ok", "tls": "ok",
		"https": "unexpected_status", "http": float64(403),
	} {
		if got := report[field]; got != expected {
			t.Errorf("%s = %v, want %v", field, got, expected)
		}
	}
	if _, ok := report["delay_ms"]; ok {
		t.Error("an unexpected HTTP response cannot mark the candidate usable")
	}
}

func TestProbeErrorClassification(t *testing.T) {
	for expected, err := range map[string]error{
		"ok":          nil,
		"timeout":     context.DeadlineExceeded,
		"dns_error":   &net.DNSError{Err: "no such host", Name: "private-name"},
		"refused":     fmt.Errorf("private-endpoint: %w", syscall.ECONNREFUSED),
		"unreachable": syscall.ENETUNREACH,
		"closed":      syscall.ECONNRESET,
	} {
		if got := probeError(err); got != expected {
			t.Errorf("probeError(%v) = %q, want %q", err, got, expected)
		}
	}
}

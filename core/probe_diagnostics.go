package core

import (
	"bufio"
	"context"
	"crypto/x509"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"net/netip"
	"strings"
	"syscall"
	"time"

	"github.com/metacubex/mihomo/component/ca"
	"github.com/metacubex/mihomo/component/dialer"
	"github.com/metacubex/mihomo/component/resolver"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/tunnel"
	"github.com/metacubex/tls"
)

var diagnosticTargets = [...]struct {
	label, url string
	expected   int
}{
	{"google", "https://www.gstatic.com/generate_204", http.StatusNoContent},
	{"cloudflare", "https://cp.cloudflare.com/generate_204", http.StatusNoContent},
	{"apple", "https://www.apple.com/library/test/success.html", http.StatusOK},
}

type endpointDiagnosis struct {
	DNS string `json:"dns"`
	TCP string `json:"tcp"`
}

type proxyDiagnosis struct {
	country string
	endpointDiagnosis
	Target string `json:"target"`
	Proxy  string `json:"proxy"`
	TLS    string `json:"tls"`
	HTTPS  string `json:"https"`
	HTTP   int    `json:"http,omitempty"`
	Delay  int64  `json:"delay_ms,omitempty"`
}

// DiagnoseCandidate checks only a candidate already loaded into Mihomo.
// The response uses fixed categories so addresses and credentials stay private.
func DiagnoseCandidate(provider, name string, destination int32) string {
	result := proxyDiagnosis{
		endpointDiagnosis: endpointDiagnosis{DNS: "skipped", TCP: "skipped"},
		Proxy: "missing", TLS: "skipped", HTTPS: "skipped",
	}
	if destination >= 0 && int(destination) < len(diagnosticTargets) {
		if source := tunnel.Providers()[provider]; source != nil {
			for _, proxy := range source.Proxies() {
				if proxy.Name() == name {
					result = diagnoseProxy(proxy, int(destination))
					break
				}
			}
		}
	}
	data, _ := json.Marshal(result)
	return string(data)
}

func diagnoseProxy(proxy C.Proxy, destination int) proxyDiagnosis {
	target := diagnosticTargets[destination]
	result := proxyDiagnosis{Target: target.label, Proxy: "skipped", TLS: "skipped", HTTPS: "skipped"}
	ctx, cancel := context.WithTimeout(context.Background(), 6*time.Second)
	defer cancel()

	endpoint := make(chan endpointDiagnosis, 1)
	go func() { endpoint <- diagnoseEndpoint(ctx, proxy) }()
	checkProxyHTTPS(ctx, proxy, target.url, target.expected, &result)
	result.endpointDiagnosis = <-endpoint
	return result
}

func diagnoseEndpoint(ctx context.Context, proxy C.Proxy) endpointDiagnosis {
	result := endpointDiagnosis{DNS: "skipped", TCP: "skipped"}
	host, _, err := net.SplitHostPort(proxy.Addr())
	if err != nil {
		return result
	}

	if _, err := netip.ParseAddr(host); err == nil {
		result.DNS = "literal"
	} else {
		lookupCtx, cancel := context.WithTimeout(ctx, 1800*time.Millisecond)
		_, err := resolver.ResolveIPWithResolver(lookupCtx, host, resolver.ProxyServerHostResolver)
		cancel()
		if err != nil {
			result.DNS = probeError(err)
			return result
		}
		result.DNS = "ok"
	}

	switch proxy.Type() {
	case C.Vless, C.Vmess, C.Trojan, C.Shadowsocks:
		if proxy.ProxyInfo().DialerProxy != "" {
			return result
		}
		dialCtx, cancel := context.WithTimeout(ctx, 1800*time.Millisecond)
		defer cancel()
		conn, err := dialer.DialContext(dialCtx, "tcp", proxy.Addr())
		result.TCP = probeError(err)
		if conn != nil {
			_ = conn.Close()
		}
	}
	return result
}

func checkProxyHTTPS(ctx context.Context, proxy C.Proxy, target string, expected int, result *proxyDiagnosis) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, target, nil)
	if err != nil {
		result.HTTPS = "request_error"
		return
	}
	req.Close = true
	var address C.Metadata
	if err := address.SetRemoteAddress(net.JoinHostPort(req.URL.Hostname(), "443")); err != nil {
		result.Proxy = "address_error"
		return
	}

	started := time.Now()
	conn, err := proxy.DialContext(ctx, &address)
	result.Proxy = probeError(err)
	if err != nil {
		return
	}
	defer conn.Close()
	stop := context.AfterFunc(ctx, func() { _ = conn.Close() })
	defer stop()

	config, err := ca.GetTLSConfig(ca.Option{})
	if err != nil {
		result.TLS = "config_error"
		return
	}
	config.ServerName = req.URL.Hostname()
	secure := tls.Client(conn, config)
	if err = secure.HandshakeContext(ctx); err != nil {
		result.TLS = probeError(err)
		return
	}
	result.TLS = "ok"
	if err = req.Write(secure); err != nil {
		result.HTTPS = probeError(err)
		return
	}
	response, err := http.ReadResponse(bufio.NewReader(secure), req)
	if err != nil {
		if ctx.Err() != nil {
			err = ctx.Err()
		}
		result.HTTPS = probeError(err)
		return
	}

	result.HTTP = response.StatusCode
	if response.StatusCode == expected {
		result.HTTPS = "ok"
		if target == countryURL {
			result.country = traceCountry(response.Body)
		} else if target == "https://www.instagram.com/robots.txt" || target == "https://web.whatsapp.com/favicon.ico" {
			var first [1]byte
			if _, err := io.ReadFull(response.Body, first[:]); err != nil {
				result.HTTPS = "empty_response"
				return
			}
		}
		result.Delay = max(1, time.Since(started).Milliseconds())
	} else {
		result.HTTPS = "unexpected_status"
	}
}

func probeError(err error) string {
	var netErr net.Error
	var dnsErr *net.DNSError
	var certificateErr *tls.CertificateVerificationError
	var unknownAuthority x509.UnknownAuthorityError
	var hostnameErr x509.HostnameError
	var invalidCert x509.CertificateInvalidError
	switch {
	case err == nil:
		return "ok"
	case errors.Is(err, context.DeadlineExceeded), errors.As(err, &netErr) && netErr.Timeout():
		return "timeout"
	case errors.As(err, &dnsErr), errors.Is(err, resolver.ErrIPNotFound):
		return "dns_error"
	case errors.Is(err, syscall.ECONNREFUSED):
		return "refused"
	case errors.Is(err, syscall.ENETUNREACH), errors.Is(err, syscall.EHOSTUNREACH):
		return "unreachable"
	case errors.Is(err, syscall.ECONNRESET), errors.Is(err, io.EOF), errors.Is(err, io.ErrUnexpectedEOF):
		return "closed"
	case errors.As(err, &certificateErr), errors.As(err, &unknownAuthority),
		errors.As(err, &hostnameErr), errors.As(err, &invalidCert):
		return "certificate_error"
	default:
		return "failed"
	}
}

const countryURL = "https://www.cloudflare.com/cdn-cgi/trace"

// ExitCountry runs on the selected provider connection only. No direct
// fallback, redirects, cookies or persistence of the trace or exit address.
func ExitCountry(provider, name string) string {
	source := tunnel.Providers()[provider]
	if source == nil {
		return ""
	}
	for _, proxy := range source.Proxies() {
		if proxy.Name() == name {
			ctx, cancel := context.WithTimeout(context.Background(), 3500*time.Millisecond)
			defer cancel()
			var result proxyDiagnosis
			checkProxyHTTPS(ctx, proxy, countryURL, http.StatusOK, &result)
			return result.country
		}
	}
	return ""
}

func traceCountry(body io.Reader) string {
	scanner := bufio.NewScanner(io.LimitReader(body, 4096))
	for scanner.Scan() {
		if code, ok := strings.CutPrefix(scanner.Text(), "loc="); ok && len(code) == 2 &&
			code[0] >= 'A' && code[0] <= 'Z' && code[1] >= 'A' && code[1] <= 'Z' {
			return code
		}
	}
	return ""
}

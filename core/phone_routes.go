package core

import (
	"context"
	"encoding/json"
	"time"

	"github.com/metacubex/mihomo/tunnel"
)

// PhoneRoutes avoids copying the controller's full history and metadata
// for every route on each catalogue refresh.
func PhoneRoutes(provider string) string {
	source := tunnel.Providers()[provider]
	if source == nil {
		return "[]"
	}
	proxies := source.Proxies()
	rows := make([][2]string, 0, len(proxies))
	for _, p := range proxies {
		rows = append(rows, [2]string{p.Name(), p.Type().String()})
	}
	data, _ := json.Marshal(rows)
	return string(data)
}

// SelectedRoute avoids serializing the selector's entire list each tick.
func SelectedRoute(group string) string {
	if p := tunnel.Proxies()[group]; p != nil {
		if selector, ok := p.Adapter().(interface{ Now() string }); ok {
			return selector.Now()
		}
	}
	return ""
}

// CheckRoute verifies the HTTP status through exactly one provider route.
// The bridge returns only a duration; no selector change or direct fallback.
func CheckRoute(provider, name string, destination, timeoutMs int32) int64 {
	if timeoutMs <= 0 || destination < 0 || int(destination) >= len(diagnosticTargets) {
		return 0
	}
	source := tunnel.Providers()[provider]
	if source == nil {
		return 0
	}
	for _, p := range source.Proxies() {
		if p.Name() == name {
			ctx, cancel := context.WithTimeout(context.Background(), time.Duration(timeoutMs)*time.Millisecond)
			defer cancel()
			target := diagnosticTargets[destination]
			var result proxyDiagnosis
			checkProxyHTTPS(ctx, p, target.url, target.expected, &result)
			return result.Delay
		}
	}
	return 0
}

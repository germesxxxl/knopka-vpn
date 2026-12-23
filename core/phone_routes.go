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
	if destination < 0 || int(destination) >= len(diagnosticTargets) {
		return 0
	}
	target := diagnosticTargets[destination]
	return routeDelay(provider, name, target.url, target.expected, timeoutMs)
}

// CheckService uses the same fixed resources as the visible badges, but
// dials through the candidate without touching AUTO or the active tunnel.
func CheckService(provider, name string, service, timeoutMs int32) int64 {
	switch service {
	case 0:
		return routeDelay(provider, name, "https://www.youtube.com/generate_204", 204, timeoutMs)
	case 1:
		return routeDelay(provider, name, "https://www.instagram.com/robots.txt", 200, timeoutMs)
	case 2:
		return routeDelay(provider, name, "https://web.whatsapp.com/favicon.ico", 200, timeoutMs)
	default:
		return 0
	}
}

func routeDelay(provider, name, url string, status int, timeoutMs int32) int64 {
	if timeoutMs <= 0 {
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
			var result proxyDiagnosis
			checkProxyHTTPS(ctx, p, url, status, &result)
			return result.Delay
		}
	}
	return 0
}

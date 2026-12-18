package core

import "github.com/metacubex/mihomo/component/resolver"

// NetworkChanged refreshes the core's DNS state after the Android upstream
// network changes. Mihomo schedules the resets on the current resolvers.
func NetworkChanged() {
	mu.Lock()
	defer mu.Unlock()
	if !running {
		return
	}

	resolver.ClearCache()
	resolver.ResetConnection()
}

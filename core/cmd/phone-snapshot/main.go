// Command phone-snapshot validates public lists while building the signed APK.
// It performs no network tests. Reachability is always measured on Android.
package main

import (
	"fmt"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"time"

	"butone/core"
)

func main() {
	files, err := filepath.Glob("../app/src/main/assets/subs/*.yaml")
	if err != nil || len(files) == 0 {
		panic("missing subscription snapshots")
	}
	const dest = "../app/src/phone/assets/validated-subs"
	if err := os.MkdirAll(dest, 0755); err != nil {
		panic(err)
	}
	previous := os.Getenv("PHONE_RESERVE")
	var stamp []byte
	if previous != "" {
		stamp, err = os.ReadFile(filepath.Join(previous, "snapshot-epoch.txt"))
		if err != nil {
			panic(err)
		}
		epoch, err := strconv.ParseInt(strings.TrimSpace(string(stamp)), 10, 64)
		age := time.Since(time.Unix(epoch, 0))
		if err != nil || age < 0 || age > 24*time.Hour {
			panic("invalid or expired phone reserve")
		}
	}
	saved := 0
	for _, path := range files {
		base := filepath.Base(path)
		id := strings.TrimSuffix(base, ".yaml")
		raw, err := os.ReadFile(path)
		if err != nil {
			panic(err)
		}
		filtered, err := core.FilterPhoneProvider(string(raw))
		if err != nil {
			fmt.Printf("%s: snapshot unavailable\n", id)
			continue
		}
		if previous != "" {
			old, readErr := os.ReadFile(filepath.Join(previous, base))
			const header = "proxies:\n"
			if readErr == nil && strings.HasPrefix(string(old), header) &&
				strings.Count(string(old), " [#") > strings.Count(filtered, " [#") {
				// Reprocess the union, even though the earlier APK was signed.
				// Fresh entries win when only the human-readable label changed.
				combined := filtered + strings.TrimPrefix(string(old), header)
				merged, mergeErr := core.FilterPhoneProvider(combined)
				if mergeErr == nil {
					fmt.Printf("%s: supplemented a shorter feed from signed reserve\n", id)
					filtered = merged
					if err := os.WriteFile(filepath.Join(dest, "reserve-epoch.txt"), stamp, 0644); err != nil {
						panic(err)
					}
				}
			}
		}
		if err := os.WriteFile(filepath.Join(dest, base), []byte(filtered), 0644); err != nil {
			panic(err)
		}
		saved++
		fmt.Printf("%s: %d profiles before cross-provider deduplication\n", id, strings.Count(filtered, " [#"))
	}
	if saved == 0 {
		panic("no usable snapshots")
	}
}

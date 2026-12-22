// Command phone-snapshot validates public lists while building the signed APK.
// It performs no network tests. Reachability is always measured on Android.
package main

import (
	"fmt"
	"os"
	"path/filepath"
	"strings"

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
	saved := 0
	for _, path := range files {
		base := filepath.Base(path)
		id := strings.TrimSuffix(base, ".yaml")
		limit := 2000
		switch id {
		case "global_reserve":
			limit = 3000
		case "free_nodes":
			limit = 1200
		}
		raw, err := os.ReadFile(path)
		if err != nil {
			panic(err)
		}
		filtered, err := core.FilterPhoneProvider(string(raw), limit, id == "free_nodes")
		if err != nil {
			fmt.Printf("%s: snapshot unavailable\n", id)
			continue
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

package core

import (
	"strings"
	"testing"
)

func TestTraceCountry(t *testing.T) {
	for input, want := range map[string]string{
		"colo=LHR\nip=192.0.2.1\nloc=CA\r\n": "CA",
		"loc=USA\n":                          "",
		"loc=ZZZ\nloc=@x":                    "",
		"colo=AMS\n":                         "",
		strings.Repeat("x", 4096) + "\nloc=US": "",
	} {
		if got := traceCountry(strings.NewReader(input)); got != want {
			t.Errorf("got %q, want %q", got, want)
		}
	}
}

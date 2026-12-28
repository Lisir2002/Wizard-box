package main

import "testing"

func TestParseHexAddr(t *testing.T) {
	cases := []struct {
		hex  string
		addr string
		kind string
	}{
		{"00000000", "0.0.0.0", "wildcard"},
		{"0100007F", "127.0.0.1", "loopback"},
		{"0F02000A", "10.0.2.15", "interface"},
		{"00000000000000000000000000000000", "::", "wildcard"},
		{"00000000000000000000000001000000", "::1", "loopback"},
	}
	for _, tc := range cases {
		ip := parseHexAddr(tc.hex)
		if ip == nil {
			t.Fatalf("parseHexAddr(%s) returned nil", tc.hex)
		}
		if got := ip.String(); got != tc.addr {
			t.Errorf("parseHexAddr(%s) = %s, want %s", tc.hex, got, tc.addr)
		}
		if got := classifyScope(ip); got != tc.kind {
			t.Errorf("classifyScope(%s) = %s, want %s", tc.hex, got, tc.kind)
		}
	}
}
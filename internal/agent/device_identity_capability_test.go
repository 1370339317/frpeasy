package agent

import (
	"net/http"
	"net/http/httptest"
	"testing"
)

func TestDeviceIdentityCapabilityResponsesAndCache(t *testing.T) {
	for _, tc := range []struct {
		name      string
		status    int
		supported bool
		failure   bool
	}{
		{"new", 204, true, false}, {"old", 404, false, false},
		{"gateway", 502, false, true}, {"unauthorized", 401, false, true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			calls := 0
			srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				if r.Method != http.MethodGet || r.URL.Path != "/api/agent/device-identity-capability" {
					t.Errorf("unexpected request: %s %s", r.Method, r.URL.Path)
				}
				calls++
				w.WriteHeader(tc.status)
			}))
			defer srv.Close()
			c, err := NewClient(srv.URL, "install", "phone", t.TempDir())
			if err != nil {
				t.Fatal(err)
			}
			for i := 0; i < 2; i++ {
				supported, err := c.probeDeviceIdentityCapability()
				if (err != nil) != tc.failure || (!tc.failure && supported != tc.supported) {
					t.Fatalf("attempt %d: supported=%v err=%v", i, supported, err)
				}
			}
			want := 1
			if tc.failure {
				want = 2
			}
			if calls != want {
				t.Fatalf("calls=%d want=%d", calls, want)
			}
		})
	}
}

func TestDeviceIdentityCapabilityNetworkErrorNotLegacy(t *testing.T) {
	c, err := NewClient("http://127.0.0.1:0", "install", "phone", t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	supported, err := c.probeDeviceIdentityCapability()
	if err == nil || supported || c.deviceIdentityCapability != 0 {
		t.Fatalf("network error treated as old panel: supported=%v err=%v cache=%d", supported, err, c.deviceIdentityCapability)
	}
}

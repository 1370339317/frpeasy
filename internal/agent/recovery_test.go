package agent

import (
	"context"
	"errors"
	"net"
	"testing"
	"time"
)

func TestTransientNetworkErrorClassification(t *testing.T) {
	cases := []struct {
		name string
		err  error
		want bool
	}{
		{"nil", nil, false},
		{"deadline", context.DeadlineExceeded, true},
		{"net timeout", &net.OpError{Op: "dial", Net: "tcp", Err: context.DeadlineExceeded}, true},
		{"io timeout", errors.New("dial tcp 8.213.157.153:27900: i/o timeout"), true},
		{"network unreachable", errors.New("dial tcp: connect: network is unreachable"), true},
		{"connection refused", errors.New("connect: connection refused"), true},
		{"connection reset", errors.New("read tcp: connection reset by peer"), true},
		{"http rejection", errors.New("面板返回 403: token invalid"), false},
		{"protocol mismatch", errors.New("Android APK 认领身份失败: 面板返回不同 agent_id"), false},
		{"response missing identity", errors.New("注册响应缺少 agent_id 或 agent_token"), false},
	}
	for _, tc := range cases {
		t.Run(tc.name, func(t *testing.T) {
			if got := transientNetworkError(tc.err); got != tc.want {
				t.Fatalf("transientNetworkError(%v)=%v want %v", tc.err, got, tc.want)
			}
		})
	}
}

func TestNetworkBackoffRecoversQuickly(t *testing.T) {
	want := []time.Duration{
		2 * time.Second,
		4 * time.Second,
		8 * time.Second,
		16 * time.Second,
		20 * time.Second,
		20 * time.Second,
	}
	for i, w := range want {
		if got := networkBackoff(i + 1); got != w {
			t.Fatalf("networkBackoff(%d)=%v want %v", i+1, got, w)
		}
	}
	if got := networkBackoff(30); got != 20*time.Second {
		t.Fatalf("networkBackoff must cap at 20s, got %v", got)
	}
	if authBackoff(1) <= networkBackoff(1) {
		t.Fatalf("auth backoff should still be slower than link recovery backoff")
	}
}

func TestWantForceFrpcRestart(t *testing.T) {
	cases := []struct {
		cfg, last, recovered bool
		want                 bool
	}{
		{false, false, false, false},
		{true, true, false, false},
		{true, false, false, true},
		{false, false, true, true},
		{true, true, true, true},
	}
	for _, tc := range cases {
		if got := wantForceFrpcRestart(tc.cfg, tc.last, tc.recovered); got != tc.want {
			t.Fatalf("wantForceFrpcRestart(%v,%v,%v)=%v want %v",
				tc.cfg, tc.last, tc.recovered, got, tc.want)
		}
	}
}

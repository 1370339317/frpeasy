package agent

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"testing"

	"frpeasy/internal/shared"
)

const testDeviceID = "123e4567-e89b-42d3-a456-426614174000"

func TestAPKRegisterRequiresValidDeviceID(t *testing.T) {
	t.Setenv("FRPEASY_ANDROID_APK", "1")
	calls := 0
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) { calls++ }))
	defer srv.Close()
	c, err := NewClient(srv.URL, "install", "phone", t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	for _, v := range []string{"", "invalid", "123e4567-e89b-42d3-a456-426614174000/"} {
		t.Setenv("FRPEASY_DEVICE_ID", v)
		if err := c.register(); err == nil {
			t.Fatalf("设备标识 %q 不该允许注册", v)
		}
	}
	if calls != 0 {
		t.Fatalf("无效标识时产生 %d 次请求", calls)
	}
}

func TestAPKRegisterClaimsExistingStateAndRejectsUnauthorized(t *testing.T) {
	t.Setenv("FRPEASY_ANDROID_APK", "1")
	t.Setenv("FRPEASY_DEVICE_ID", testDeviceID)
	calls := 0
	deny := false
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls++
		var req shared.RegisterRequest
		if err := json.NewDecoder(r.Body).Decode(&req); err != nil {
			t.Errorf("解码: %v", err)
			return
		}
		if req.DeviceID != testDeviceID || req.AgentID != "old-id" || req.AgentToken != "old-token" {
			t.Errorf("缺少身份认领: %+v", req)
		}
		if deny {
			w.WriteHeader(http.StatusUnauthorized)
			return
		}
		_ = json.NewEncoder(w).Encode(shared.RegisterResponse{AgentID: "old-id", AgentToken: "refreshed"})
	}))
	defer srv.Close()
	c, err := NewClient(srv.URL, "install", "phone", t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	c.agentID = "old-id"
	c.agentTok = "old-token"
	if err := c.saveState(); err != nil {
		t.Fatal(err)
	}
	deny = true
	if err := c.register(); err == nil {
		t.Fatal("面板 401 必须阻止新建")
	}
	if c.agentID != "old-id" || c.agentTok != "old-token" {
		t.Fatal("401 篡改了本地身份")
	}
	deny = false
	if err := c.register(); err != nil {
		t.Fatal(err)
	}
	if calls != 2 || c.agentID != "old-id" || c.agentTok != "refreshed" {
		t.Fatalf("认领结果错误 calls=%d id=%q token=%q", calls, c.agentID, c.agentTok)
	}
	data, err := os.ReadFile(filepath.Join(c.dataDir, "agent.state"))
	if err != nil {
		t.Fatal(err)
	}
	var s state
	if err = json.Unmarshal(data, &s); err != nil {
		t.Fatal(err)
	}
	if s.AgentID != "old-id" || s.AgentTok != "refreshed" {
		t.Fatalf("持久身份错误 %+v", s)
	}
}

func TestAPKFreshRegistrationAndClaimMismatch(t *testing.T) {
	t.Setenv("FRPEASY_ANDROID_APK", "1")
	t.Setenv("FRPEASY_DEVICE_ID", testDeviceID)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var req shared.RegisterRequest
		_ = json.NewDecoder(r.Body).Decode(&req)
		if req.DeviceID != testDeviceID {
			t.Errorf("设备 ID 未发送: %+v", req)
		}
		if req.AgentID != "" && req.AgentToken == "" {
			t.Error("已有身份未发送凭据")
		}
		_ = json.NewEncoder(w).Encode(shared.RegisterResponse{AgentID: "new-id", AgentToken: "new-token"})
	}))
	defer srv.Close()
	c, err := NewClient(srv.URL, "install", "phone", t.TempDir())
	if err != nil {
		t.Fatal(err)
	}
	if err := c.register(); err != nil {
		t.Fatal(err)
	}
	c.agentID = "old-id"
	c.agentTok = "old-token"
	if err := c.register(); err == nil {
		t.Fatal("面板返回不同 ID 不得覆盖已有身份")
	}
	if c.agentID != "old-id" || c.agentTok != "old-token" {
		t.Fatal("认领失败覆盖了已有身份")
	}
}

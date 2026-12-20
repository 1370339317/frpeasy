package panel

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"testing"

	"frpeasy/internal/shared"
)

// 掉线重连必须自动把日志要上来。
//
// 背景（2026-12-20）：root agent 被 App 的看门狗反复杀掉，手机上明明有日志，
// 但云端要等人工点「查看日志」才拿得到。现在客户端的心跳过期（离线判定）后
// 只要重新来拉配置，面板就自动排一个日志请求随这次配置下发 —— 上线即回传。
func TestAgentConfigAutoRequestsLogWhenBackOnline(t *testing.T) {
	db := newTestDB(t)
	if err := db.CreateAgent(&shared.Agent{
		ID: "ag-auto", Name: "phone", Os: "android", Arch: "arm64", AgentToken: "tok-auto",
	}); err != nil {
		t.Fatal(err)
	}
	p := &Panel{db: db, listenPort: "8080", frps: NewFrpsManager(db, t.TempDir())}
	_ = db.SetSetting("frps_bind_port", "7000")

	fetch := func() shared.AgentConfig {
		t.Helper()
		r := httptest.NewRequest(http.MethodGet,
			"http://127.0.0.1:8080/api/agent/config?agent_id=ag-auto&token=tok-auto", nil)
		r.Host = "127.0.0.1:8080"
		w := httptest.NewRecorder()
		p.agentConfigHandler(w, r)
		if w.Code != http.StatusOK {
			t.Fatalf("期望 200，实际 %d：%s", w.Code, w.Body.String())
		}
		var cfg shared.AgentConfig
		if err := json.Unmarshal(w.Body.Bytes(), &cfg); err != nil {
			t.Fatalf("响应解析失败: %v", err)
		}
		return cfg
	}

	// 刚注册、在线：不该自动要日志
	if cfg := fetch(); cfg.LogRequest != "" {
		t.Fatalf("在线客户端不该自动请求日志，实际 %q", cfg.LogRequest)
	}

	// 模拟掉线超过在线阈值（60s）
	if _, err := db.Exec("UPDATE agents SET last_seen = datetime('now','-5 minutes') WHERE id=?", "ag-auto"); err != nil {
		t.Fatal(err)
	}
	first := fetch().LogRequest
	if first == "" {
		t.Fatal("离线后重连的第一次拉配置应当自动带上日志请求")
	}
	// 还在等回传：不覆盖同一个请求（否则客户端会反复上传）
	if second := fetch().LogRequest; second != first {
		t.Fatalf("待答复期间不该换请求 ID：first=%q second=%q", first, second)
	}
	// 客户端回传后请求清空
	if err := db.SaveAgentLog("ag-auto", first, "[agent] 启动\n"); err != nil {
		t.Fatal(err)
	}
	if got := fetch().LogRequest; got != "" {
		t.Fatalf("回传后不该再有请求，实际 %q", got)
	}
}

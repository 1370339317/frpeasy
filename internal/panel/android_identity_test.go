package panel

import (
	"bytes"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"sync"
	"testing"

	"frpeasy/internal/shared"
)

func registerDevice(t *testing.T, p *Panel, req shared.RegisterRequest) (int, shared.RegisterResponse) {
	t.Helper()
	body, err := json.Marshal(req)
	if err != nil {
		t.Fatal(err)
	}
	w := httptest.NewRecorder()
	p.agentRegisterHandler(w, httptest.NewRequest(http.MethodPost, "http://localhost/api/agent/register", bytes.NewReader(body)))
	var response shared.RegisterResponse
	if w.Code == http.StatusOK {
		if err := json.Unmarshal(w.Body.Bytes(), &response); err != nil {
			t.Fatal(err)
		}
	}
	return w.Code, response
}

func TestAndroidDeviceRegistrationStableAndDistinct(t *testing.T) {
	db := newTestDB(t)
	p := &Panel{db: db, listenPort: "8080"}
	req := shared.RegisterRequest{InstallToken: db.GetSetting("install_token"), Os: "android", Arch: "arm64", Name: "same", IPs: []string{"192.168.1.1"}, DeviceID: "device-a"}
	code, first := registerDevice(t, p, req)
	if code != 200 {
		t.Fatalf("first: %d", code)
	}
	code, second := registerDevice(t, p, req)
	if code != 200 || first.AgentID != second.AgentID || first.AgentToken != second.AgentToken {
		t.Fatalf("repeat %d: %+v %+v", code, first, second)
	}
	const n = 12
	results := make([]shared.RegisterResponse, n)
	statuses := make([]int, n)
	var wg sync.WaitGroup
	for i := range results {
		wg.Add(1)
		go func(i int) { defer wg.Done(); statuses[i], results[i] = registerDevice(t, p, req) }(i)
	}
	wg.Wait()
	for i := range results {
		if statuses[i] != 200 || results[i].AgentID != first.AgentID || results[i].AgentToken != first.AgentToken {
			t.Fatalf("parallel %d: %d %+v", i, statuses[i], results[i])
		}
	}
	req.DeviceID = "device-b"
	code, other := registerDevice(t, p, req)
	if code != 200 || other.AgentID == first.AgentID {
		t.Fatalf("distinct: %d %+v", code, other)
	}
	agents, err := db.ListAgents()
	if err != nil || len(agents) != 2 {
		t.Fatalf("agents=%d err=%v", len(agents), err)
	}
	// Android device identity cannot be inferred from name or IP by legacy registration.
	req.DeviceID = ""
	req.Os = "windows"
	code, legacy := registerDevice(t, p, req)
	if code != 200 || legacy.AgentID == first.AgentID || legacy.AgentID == other.AgentID {
		t.Fatalf("legacy: %d %+v", code, legacy)
	}
}

func TestAndroidClaimExistingIdentityRequiresCredentials(t *testing.T) {
	db := newTestDB(t)
	p := &Panel{db: db, listenPort: "8080"}
	root := &shared.Agent{ID: "root-id", Name: "old", Os: "android", Arch: "arm64", AgentToken: "old-secret"}
	if err := db.CreateAgent(root); err != nil {
		t.Fatal(err)
	}
	req := shared.RegisterRequest{InstallToken: db.GetSetting("install_token"), Os: "android", Arch: "arm64", Name: "new", DeviceID: "physical-id", AgentID: root.ID, AgentToken: "wrong"}
	code, _ := registerDevice(t, p, req)
	if code != http.StatusUnauthorized {
		t.Fatalf("wrong credentials: %d", code)
	}
	req.AgentToken = root.AgentToken
	code, claimed := registerDevice(t, p, req)
	if code != 200 || claimed.AgentID != root.ID || claimed.AgentToken != root.AgentToken {
		t.Fatalf("claim: %d %+v", code, claimed)
	}
	req.AgentID = ""
	req.AgentToken = ""
	code, repeat := registerDevice(t, p, req)
	if code != 200 || repeat != claimed {
		t.Fatalf("repeat: %d %+v", code, repeat)
	}
	agents, err := db.ListAgents()
	if err != nil || len(agents) != 1 {
		t.Fatalf("agents=%d err=%v", len(agents), err)
	}
}

func TestAndroidDeviceMigrationFromLegacyDB(t *testing.T) {
	path := filepath.Join(t.TempDir(), "migration.db")
	db, err := NewDB(path)
	if err != nil {
		t.Fatal(err)
	}
	if _, err = db.Exec("DROP INDEX agents_android_device_id_unique"); err != nil {
		t.Fatal(err)
	}
	// Simulate an older schema by rebuilding only the agents table prior to opening it.
	if _, err = db.Exec("ALTER TABLE agents DROP COLUMN device_id"); err != nil {
		t.Fatal(err)
	}
	if err = db.CreateAgent(&shared.Agent{ID: "old", AgentToken: "original"}); err != nil {
		t.Fatal(err)
	}
	db.Close()
	db, err = NewDB(path)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	var device string
	if err = db.QueryRow("SELECT device_id FROM agents WHERE id='old'").Scan(&device); err != nil || device != "" {
		t.Fatalf("migration: %q %v", device, err)
	}
	if _, err = db.Exec("UPDATE agents SET device_id='one' WHERE id='old'"); err != nil {
		t.Fatal(err)
	}
	if err = db.CreateAgent(&shared.Agent{ID: "another"}); err != nil {
		t.Fatal(err)
	}
	if _, err = db.Exec("UPDATE agents SET device_id='one' WHERE id='another'"); err == nil {
		t.Fatal("unique index did not reject duplicate device")
	}
}

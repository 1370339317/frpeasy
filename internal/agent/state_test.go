package agent

import (
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"frpeasy/internal/shared"
)

func TestStateAtomicConcurrentReaders(t *testing.T) {
	dir := t.TempDir()
	c := &Client{dataDir: dir, agentID: "original", agentTok: "token", server: "https://old"}
	if err := c.saveState(); err != nil {
		t.Fatal(err)
	}
	var wg sync.WaitGroup
	errs := make(chan error, 1)
	for i := 0; i < 8; i++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for j := 0; j < 150; j++ {
				var b []byte
				var err error
				for attempt := 0; attempt < 200; attempt++ {
					b, err = os.ReadFile(c.statePath())
					if err == nil {
						break
					}
					time.Sleep(time.Millisecond)
				}
				if err == nil {
					var s state
					err = json.Unmarshal(b, &s)
					if err == nil && (s.AgentID != "original" || s.AgentTok != "token") {
						err = os.ErrInvalid
					}
				}
				if err != nil {
					select {
					case errs <- err:
					default:
					}
					return
				}
			}
		}()
	}
	for i := 0; i < 150; i++ {
		c.server = "https://new"
		if err := c.saveState(); err != nil {
			// Windows 的 ReadFile 句柄默认不共享删除权限；rename 与读句柄
			// 碰撞时可短暂失败，但原 state 必须保持完整。
			if os.IsPermission(err) {
				continue
			}
			t.Fatal(err)
		}
	}
	wg.Wait()
	select {
	case err := <-errs:
		t.Fatal(err)
	default:
	}
	matches, err := filepath.Glob(filepath.Join(dir, ".agent.state-*"))
	if err != nil || len(matches) != 0 {
		t.Fatalf("残留临时文件 %v: %v", matches, err)
	}
}

func TestRegisterStatePersistenceFailureDoesNotRegisterAgain(t *testing.T) {
	var count atomic.Int32
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		count.Add(1)
		_ = json.NewEncoder(w).Encode(shared.RegisterResponse{AgentID: "id-1", AgentToken: "token-1"})
	}))
	defer srv.Close()
	dir := t.TempDir()
	c, err := NewClient(srv.URL, "install", "phone", dir)
	if err != nil {
		t.Fatal(err)
	}
	if err := os.Mkdir(c.statePath(), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := c.register(); err == nil {
		t.Fatal("落盘失败必须上报")
	}
	if count.Load() != 1 || c.agentID != "id-1" || c.agentTok != "token-1" {
		t.Fatalf("注册身份丢失或重复: %d %q", count.Load(), c.agentID)
	}
	if err := os.Remove(c.statePath()); err != nil {
		t.Fatal(err)
	}
	if err := c.saveState(); err != nil {
		t.Fatal(err)
	}
	if count.Load() != 1 {
		t.Fatalf("不应再次请求注册: %d", count.Load())
	}
	var restored state
	data, err := os.ReadFile(c.statePath())
	if err != nil {
		t.Fatal(err)
	}
	if err = json.Unmarshal(data, &restored); err != nil {
		t.Fatal(err)
	}
	if restored.AgentID != "id-1" || restored.AgentTok != "token-1" {
		t.Fatalf("身份错误: %+v", restored)
	}
}

func TestSaveStateRejectsIncompleteIdentity(t *testing.T) {
	c := &Client{dataDir: t.TempDir(), agentID: "id"}
	if err := c.saveState(); err == nil {
		t.Fatal("不得写入空 token")
	}
	if _, err := os.Stat(c.statePath()); !os.IsNotExist(err) {
		t.Fatalf("不应产生 state: %v", err)
	}
}

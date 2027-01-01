package tunnel

import (
	"context"
	"encoding/json"
	"fmt"
	"runtime"
	"sync"
	"testing"
	"time"

	mihomoCfg "github.com/metacubex/mihomo/config"
	"github.com/metacubex/mihomo/hub/route"
	"github.com/metacubex/mihomo/tunnel"
)

func TestLocalClientEndpointsAndNoGoroutineLeak(t *testing.T) {
	route.SetEmbedMode(true)
	client := route.NewLocalClient()

	cfg, err := mihomoCfg.Parse([]byte("rules:\n  - DOMAIN-SUFFIX,example.com,DIRECT\n  - MATCH,DIRECT\n"))
	if err != nil {
		t.Fatalf("Parse minimal config: %v", err)
	}
	oldRules, oldSub, oldProviders := tunnel.UpdateRules(cfg.Rules, cfg.SubRules, cfg.RuleProviders)
	defer tunnel.UpdateRules(oldRules, oldSub, oldProviders)

	ctx, cancel := context.WithTimeout(context.Background(), 20*time.Second)
	defer cancel()

	// 1. GET /memory
	code, data, err := client.Call(ctx, "GET", "/memory", nil)
	if err != nil || code != 200 {
		t.Fatalf("GET /memory failed: code=%d err=%v body=%s", code, err, string(data))
	}
	var mem struct {
		Inuse uint64 `json:"inuse"`
	}
	if err := json.Unmarshal(data, &mem); err != nil {
		t.Fatalf("GET /memory invalid JSON: %v (%s)", err, string(data))
	}

	// 2. GET /connections + DELETE /connections/{id} + DELETE /connections
	code, data, err = client.Call(ctx, "GET", "/connections", nil)
	if err != nil || code != 200 {
		t.Fatalf("GET /connections failed: code=%d err=%v body=%s", code, err, string(data))
	}
	var snap map[string]any
	if err := json.Unmarshal(data, &snap); err != nil {
		t.Fatalf("GET /connections invalid JSON: %v (%s)", err, string(data))
	}

	code, _, err = client.Call(ctx, "DELETE", "/connections/nonexistent-connection-id", nil)
	if err != nil || (code != 204 && code != 404) {
		t.Fatalf("DELETE /connections/{id} failed: code=%d err=%v", code, err)
	}

	code, _, err = client.Call(ctx, "DELETE", "/connections", nil)
	if err != nil || code != 204 {
		t.Fatalf("DELETE /connections failed: code=%d err=%v", code, err)
	}

	// 3. GET /rules + PATCH /rules/disable round-trip
	checkDisabled := func(want bool) {
		t.Helper()
		c, body, callErr := client.Call(ctx, "GET", "/rules", nil)
		if callErr != nil || c != 200 {
			t.Fatalf("GET /rules failed: code=%d err=%v", c, callErr)
		}
		var resp struct {
			Rules []struct {
				Index int `json:"index"`
				Extra *struct {
					Disabled bool `json:"disabled"`
				} `json:"extra"`
			} `json:"rules"`
		}
		if err := json.Unmarshal(body, &resp); err != nil {
			t.Fatalf("GET /rules invalid JSON: %v", err)
		}
		if len(resp.Rules) != 2 {
			t.Fatalf("expected 2 rules, got %d", len(resp.Rules))
		}
		got := resp.Rules[0].Extra != nil && resp.Rules[0].Extra.Disabled
		if got != want {
			t.Fatalf("rule[0].extra.disabled = %v, want %v", got, want)
		}
	}

	checkDisabled(false)
	code, _, err = client.Call(ctx, "PATCH", "/rules/disable", []byte(`{"0":true}`))
	if err != nil || code < 200 || code >= 300 {
		t.Fatalf("PATCH /rules/disable true failed: code=%d err=%v", code, err)
	}
	checkDisabled(true)

	code, _, err = client.Call(ctx, "PATCH", "/rules/disable", []byte(`{"0":false}`))
	if err != nil || code < 200 || code >= 300 {
		t.Fatalf("PATCH /rules/disable false failed: code=%d err=%v", code, err)
	}
	checkDisabled(false)

	// Out-of-bounds index and empty JSON object are safely ignored (204) without changing rules.
	code, _, err = client.Call(ctx, "PATCH", "/rules/disable", []byte(`{"999":true}`))
	if err != nil || code != 204 {
		t.Fatalf("PATCH /rules/disable out-of-bounds expected HTTP 204, got code=%d err=%v", code, err)
	}
	checkDisabled(false)

	code, _, err = client.Call(ctx, "PATCH", "/rules/disable", []byte(`{}`))
	if err != nil || code != 204 {
		t.Fatalf("PATCH /rules/disable empty JSON object expected HTTP 204, got code=%d err=%v", code, err)
	}
	checkDisabled(false)

	// Empty body returns HTTP 400 with nil transport err.
	code, data, err = client.Call(ctx, "PATCH", "/rules/disable", nil)
	if err != nil {
		t.Fatalf("PATCH empty body should return HTTP 400 with nil err, got err=%v", err)
	}
	if code != 400 || len(data) == 0 {
		t.Fatalf("PATCH empty body expected HTTP 400 with body, got code=%d body=%q", code, string(data))
	}

	// 4. Non-2xx HTTP responses and transport errors stay distinct (code, data, err)
	code, data, err = client.Call(ctx, "PATCH", "/rules/disable", []byte("not-json"))
	if err != nil {
		t.Fatalf("PATCH invalid JSON should return HTTP 400 with nil err, got err=%v", err)
	}
	if code != 400 || len(data) == 0 {
		t.Fatalf("PATCH invalid JSON expected HTTP 400 with body, got code=%d body=%q", code, string(data))
	}

	code, _, err = client.Call(ctx, "GET", "/nonexistent-endpoint-test", nil)
	if err != nil {
		t.Fatalf("GET unknown path should return HTTP 404 with nil err, got err=%v", err)
	}
	if code != 404 {
		t.Fatalf("GET unknown path expected HTTP 404, got code=%d", code)
	}

	code, _, err = client.Call(ctx, "GET", "invalid-relative-path", nil)
	if err == nil {
		t.Fatalf("GET invalid path expected non-nil err, got code=%d err=nil", code)
	}

	// 5. Concurrent burst: verify zero goroutine leak and bounded heap growth
	runtime.GC()
	baseGoroutines := runtime.NumGoroutine()
	var beforeMem, afterMem runtime.MemStats
	runtime.ReadMemStats(&beforeMem)

	var wg sync.WaitGroup
	errCh := make(chan error, 400)
	for g := 0; g < 8; g++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for i := 0; i < 50; i++ {
				for _, path := range []string{"/memory", "/connections", "/rules"} {
					c, _, e := client.Call(ctx, "GET", path, nil)
					if e != nil || c != 200 {
						errCh <- fmt.Errorf("GET %s failed: code=%d err=%v", path, c, e)
						return
					}
				}
			}
		}()
	}
	wg.Wait()
	close(errCh)
	for e := range errCh {
		t.Fatalf("concurrent LocalClient call failed: %v", e)
	}

	runtime.GC()
	time.Sleep(50 * time.Millisecond)
	afterGoroutines := runtime.NumGoroutine()
	runtime.ReadMemStats(&afterMem)

	if afterGoroutines > baseGoroutines+6 {
		t.Fatalf("goroutine leak detected: before=%d after=%d", baseGoroutines, afterGoroutines)
	}
	if afterMem.HeapAlloc > beforeMem.HeapAlloc+16*(1024*1024) {
		t.Fatalf("unexpected heap growth across 1200 LocalClient calls: before=%d after=%d",
			beforeMem.HeapAlloc, afterMem.HeapAlloc)
	}
}

func waitReclaimIdle(t *testing.T) {
	t.Helper()
	deadline := time.Now().Add(2 * time.Second)
	for reclaimInFlight.Load() {
		if time.Now().After(deadline) {
			t.Fatalf("ReclaimMemory goroutine did not finish in time")
		}
		time.Sleep(5 * time.Millisecond)
	}
}

func TestReclaimMemoryCoalescing(t *testing.T) {
	waitReclaimIdle(t)
	lastReclaimMono.Store(0)
	t.Cleanup(func() {
		waitReclaimIdle(t)
		lastReclaimMono.Store(0)
	})

	runtime.GC()
	var before, after runtime.MemStats
	runtime.ReadMemStats(&before)
	baseGoroutines := runtime.NumGoroutine()

	for i := 0; i < 20; i++ {
		ReclaimMemory("unit-test", 5*time.Second)
	}
	waitReclaimIdle(t)

	runtime.ReadMemStats(&after)
	gcDelta := after.NumGC - before.NumGC
	// A single coalesced reclaim runs 2 GC cycles (sync.Pool eviction + FreeOSMemory).
	if gcDelta < 2 || gcDelta > 4 {
		t.Fatalf("expected 20 rate-limited ReclaimMemory calls to coalesce to 1 reclaim (2 GC cycles), got gcDelta=%d", gcDelta)
	}
	if got := runtime.NumGoroutine(); got > baseGoroutines+4 {
		t.Fatalf("ReclaimMemory spawned too many goroutines: base=%d got=%d", baseGoroutines, got)
	}

	// Verify minInterval=0 bypasses the 5s cooldown immediately while still coalescing
	// AND evicts sync.Pool victim caches (preventing +30-50 MiB post-burst buffer retention).
	var pool sync.Pool
	pool.Put(make([]byte, 2<<20))

	var beforeZero, afterZero runtime.MemStats
	runtime.ReadMemStats(&beforeZero)
	for i := 0; i < 10; i++ {
		ReclaimMemory("unit-test-zero", 0)
	}
	waitReclaimIdle(t)
	runtime.ReadMemStats(&afterZero)
	zeroGcDelta := afterZero.NumGC - beforeZero.NumGC
	if zeroGcDelta < 2 || zeroGcDelta > 4 {
		t.Fatalf("expected minInterval=0 ReclaimMemory to bypass cooldown and coalesce, got gcDelta=%d", zeroGcDelta)
	}
	if got := pool.Get(); got != nil {
		t.Fatalf("expected ReclaimMemory to evict sync.Pool victim cache, but pooled buffer survived")
	}
}

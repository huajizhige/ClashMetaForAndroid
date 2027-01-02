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

func mustCall(t *testing.T, ctx context.Context, client *route.LocalClient, method, path string, body []byte, wantCodes ...int) []byte {
	t.Helper()
	code, data, err := client.Call(ctx, method, path, body)
	if err != nil {
		t.Fatalf("%s %s unexpected err: code=%d err=%v body=%q", method, path, code, err, string(data))
	}
	for _, want := range wantCodes {
		if code == want {
			return data
		}
	}
	t.Fatalf("%s %s got HTTP %d, want %v (body=%q)", method, path, code, wantCodes, string(data))
	return nil
}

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

	// 1. GET /memory & GET /connections
	var mem struct {
		Inuse uint64 `json:"inuse"`
	}
	if err := json.Unmarshal(mustCall(t, ctx, client, "GET", "/memory", nil, 200), &mem); err != nil {
		t.Fatalf("GET /memory invalid JSON: %v", err)
	}
	var snap map[string]any
	if err := json.Unmarshal(mustCall(t, ctx, client, "GET", "/connections", nil, 200), &snap); err != nil {
		t.Fatalf("GET /connections invalid JSON: %v", err)
	}

	// 2. GET /rules + PATCH /rules/disable round-trip
	checkDisabled := func(want bool) {
		t.Helper()
		var resp struct {
			Rules []struct {
				Index int `json:"index"`
				Extra *struct {
					Disabled bool `json:"disabled"`
				} `json:"extra"`
			} `json:"rules"`
		}
		if err := json.Unmarshal(mustCall(t, ctx, client, "GET", "/rules", nil, 200), &resp); err != nil {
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
	mustCall(t, ctx, client, "PATCH", "/rules/disable", []byte(`{"0":true}`), 200, 204)
	checkDisabled(true)
	mustCall(t, ctx, client, "PATCH", "/rules/disable", []byte(`{"0":false}`), 200, 204)
	checkDisabled(false)

	// 3. DELETE /connections, out-of-bounds / empty-object PATCH, and non-2xx / transport error preservation
	mustCall(t, ctx, client, "DELETE", "/connections", nil, 204)
	mustCall(t, ctx, client, "DELETE", "/connections/nonexistent-connection-id", nil, 204, 404)
	mustCall(t, ctx, client, "PATCH", "/rules/disable", []byte(`{"9999":true}`), 204)
	checkDisabled(false)
	mustCall(t, ctx, client, "PATCH", "/rules/disable", []byte(`{}`), 204)
	checkDisabled(false)

	for _, badBody := range []string{"", "not-json"} {
		if data := mustCall(t, ctx, client, "PATCH", "/rules/disable", []byte(badBody), 400); len(data) == 0 {
			t.Fatalf("PATCH /rules/disable (%q) expected non-empty 400 body", badBody)
		}
	}
	mustCall(t, ctx, client, "GET", "/nonexistent-endpoint-test", nil, 404)
	if code, _, err := client.Call(ctx, "GET", "invalid-relative-path", nil); err == nil {
		t.Fatalf("GET invalid path expected non-nil err, got code=%d err=nil", code)
	}

	// 4. Concurrent burst: verify zero goroutine leak and bounded heap growth
	runtime.GC()
	baseGoroutines := runtime.NumGoroutine()
	var beforeMem, afterMem runtime.MemStats
	runtime.ReadMemStats(&beforeMem)

	var wg sync.WaitGroup
	errCh := make(chan error, 8)
	for g := 0; g < 8; g++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			for i := 0; i < 50; i++ {
				for _, path := range []string{"/memory", "/connections", "/rules"} {
					if c, _, e := client.Call(ctx, "GET", path, nil); e != nil || c != 200 {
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

package mempolicy

import (
	"math"
	"runtime"
	"runtime/debug"
	"testing"
	"time"
)

func TestSteadyPolicyPreventsThrashing(t *testing.T) {
	gcPercent, memLimit := Steady()
	if gcPercent < 50 || gcPercent > 100 {
		t.Fatalf("steady GC percent %d out of safe range [50, 100]", gcPercent)
	}
	if memLimit != math.MaxInt64 {
		t.Fatalf("steady memory limit must be unbounded (math.MaxInt64) to avoid thrashing on heavy profiles, got %d", memLimit)
	}

	prevGC := debug.SetGCPercent(-1)
	prevLimit := debug.SetMemoryLimit(-1)
	defer func() {
		debug.SetGCPercent(prevGC)
		debug.SetMemoryLimit(prevLimit)
	}()

	ApplySteady()

	if gotGC := debug.SetGCPercent(-1); gotGC != gcPercent {
		t.Fatalf("applied GOGC = %d, want %d", gotGC, gcPercent)
	}
	if gotLimit := debug.SetMemoryLimit(-1); gotLimit != memLimit {
		t.Fatalf("applied GOMEMLIMIT = %d, want %d", gotLimit, memLimit)
	}

	ApplyLoad()
	if gotLoadGC := debug.SetGCPercent(-1); gotLoadGC != LoadGCPercent() {
		t.Fatalf("applied load GOGC = %d, want %d", gotLoadGC, LoadGCPercent())
	}
	if gotLoadLimit := debug.SetMemoryLimit(-1); gotLoadLimit != LoadMemoryLimit() {
		t.Fatalf("applied load GOMEMLIMIT = %d, want %d", gotLoadLimit, LoadMemoryLimit())
	}
	ApplySteady()
	if gotRestoredLimit := debug.SetMemoryLimit(-1); gotRestoredLimit != math.MaxInt64 {
		t.Fatalf("restored steady GOMEMLIMIT = %d, want math.MaxInt64", gotRestoredLimit)
	}
}

var heapChurnSink []byte

// Regression test for the 64 MiB GOMEMLIMIT GC-thrashing bug observed on heavy
// real-device profiles (114+ proxies, QUIC/TUIC pools, GeoIP/GeoSite/ASN) where
// the live working set exceeds 60 MiB.
func TestSteadyPolicyNoGCThrashingAbove64MiB(t *testing.T) {
	prevGC := debug.SetGCPercent(-1)
	prevLimit := debug.SetMemoryLimit(-1)
	defer func() {
		heapChurnSink = nil
		debug.SetGCPercent(prevGC)
		debug.SetMemoryLimit(prevLimit)
		runtime.GC()
		debug.FreeOSMemory()
	}()

	ApplySteady()

	// Retain a ~70 MiB pointer-bearing live heap (strictly above the old 64 MiB wall).
	const chunkSize = 64 * 1024
	const liveChunks = 1120 // 70 MiB
	type holder struct {
		buf  []byte
		next *holder
	}
	live := make([]*holder, liveChunks)
	for i := range live {
		h := &holder{buf: make([]byte, chunkSize)}
		h.buf[0] = byte(i)
		if i > 0 {
			h.next = live[i-1]
		}
		live[i] = h
	}
	runtime.GC()

	var before, after runtime.MemStats
	runtime.ReadMemStats(&before)
	start := time.Now()

	// Simulate heavy sustained heap packet-buffer churn (3200 x 64 KiB = 200 MiB).
	// Storing into package-level heapChurnSink ensures real heap allocation rather
	// than compiler stack-promotion. Under the old GOGC=25 + GOMEMLIMIT=64 MiB bug,
	// this triggers dozens/hundreds of thrashing GC cycles; with GOGC=75 and
	// unbounded GOMEMLIMIT, headroom is ~52.5 MiB so ~4 cycles suffice.
	for i := 0; i < 3200; i++ {
		pkt := make([]byte, chunkSize)
		pkt[0] = byte(i)
		pkt[len(pkt)-1] = byte(i ^ 0x5a)
		heapChurnSink = pkt
	}
	heapChurnSink = nil

	elapsed := time.Since(start)
	runtime.ReadMemStats(&after)
	runtime.KeepAlive(live)

	allocDelta := after.TotalAlloc - before.TotalAlloc
	gcDelta := after.NumGC - before.NumGC
	pauseDelta := time.Duration(after.PauseTotalNs - before.PauseTotalNs)
	t.Logf("70 MiB live heap + %.1f MiB heap churn: gcDelta=%d pauseDelta=%v elapsed=%v heapAlloc=%.1fMiB",
		float64(allocDelta)/(1024*1024), gcDelta, pauseDelta, elapsed, float64(after.HeapAlloc)/(1024*1024))

	if allocDelta < 190*(1024*1024) {
		t.Fatalf("expected >= 190 MiB real heap allocations, got %.1f MiB", float64(allocDelta)/(1024*1024))
	}
	if gcDelta > 12 {
		t.Fatalf("GC thrashed under 70 MiB live heap: %d cycles for 200 MiB churn (want <= 12)", gcDelta)
	}

	// Verify memory reclaims cleanly once transient/live references drop.
	live = nil
	runtime.GC()
	debug.FreeOSMemory()

	var reclaimed runtime.MemStats
	runtime.ReadMemStats(&reclaimed)
	if reclaimed.HeapAlloc+50*(1024*1024) > after.HeapAlloc {
		t.Fatalf("expected >= 50 MiB heap reclaim after releasing live set: before=%d after=%d",
			after.HeapAlloc, reclaimed.HeapAlloc)
	}
}

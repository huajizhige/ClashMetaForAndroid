package tunnel

import (
	"runtime"
	"runtime/debug"
	"sync/atomic"
	"time"

	"github.com/metacubex/mihomo/log"
)

const (
	screenOffReclaimCooldown = 3 * time.Minute
	forceGcMinInterval       = 10 * time.Second
)

var (
	// reclaimBootTime anchors Go's monotonic clock so cooldown checks are
	// immune to NTP / NITZ / manual wall-clock jumps.
	reclaimBootTime = time.Now()
	reclaimInFlight atomic.Bool
	// Monotonic nanoseconds since reclaimBootTime + 1 (0 means never reclaimed).
	lastReclaimMono atomic.Int64
)

func monotonicNow() int64 {
	elapsed := time.Since(reclaimBootTime)
	if elapsed < 0 {
		elapsed = 0
	}
	return int64(elapsed) + 1
}

// ReclaimMemory asynchronously runs two GC cycles (evicting sync.Pool victim
// caches) and returns freed heap spans to the OS via MADV_DONTNEED. Concurrent
// requests are always coalesced via reclaimInFlight; when minInterval > 0,
// overly frequent requests within minInterval are skipped using Go's monotonic
// clock.
func ReclaimMemory(reason string, minInterval time.Duration) {
	if minInterval > 0 {
		nowMono := monotonicNow()
		last := lastReclaimMono.Load()
		if last > 0 && nowMono >= last && nowMono-last < int64(minInterval) {
			return
		}
	}
	if !reclaimInFlight.CompareAndSwap(false, true) {
		return
	}
	nowMono := monotonicNow()
	if minInterval > 0 {
		last := lastReclaimMono.Load()
		if last > 0 && nowMono >= last && nowMono-last < int64(minInterval) {
			reclaimInFlight.Store(false)
			return
		}
	}
	lastReclaimMono.Store(nowMono)

	go func() {
		defer reclaimInFlight.Store(false)
		log.Infoln("[APP] reclaim memory (%s)", reason)
		// Run two GC cycles (runtime.GC + the GC inside debug.FreeOSMemory):
		// Go's sync.Pool requires 2 GC cycles (local -> victim -> freed) to
		// actually evict mihomo/common/pool and TLS/QUIC buffers before
		// FreeOSMemory unmaps the freed spans via MADV_DONTNEED.
		runtime.GC()
		debug.FreeOSMemory()
	}()
}

func Suspend(s bool) {
	// Caused by ACTION_SCREEN_OFF / ACTION_SCREEN_ON.
	// WARNING: never call core's Tunnel.OnSuspend/OnRunning here — that would stop
	// processing incoming connections while the screen is locked.
	// Instead, trigger a rate-limited memory reclaim on screen-off for both VPN and SOCKS modes.
	if s {
		ReclaimMemory("screen-off", screenOffReclaimCooldown)
	}
}

func ForceReclaim() {
	ReclaimMemory("force-gc", forceGcMinInterval)
}

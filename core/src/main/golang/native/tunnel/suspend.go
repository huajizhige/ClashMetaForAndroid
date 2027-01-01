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
	reclaimInFlight atomic.Bool
	lastReclaimUnix atomic.Int64
)

// ReclaimMemory asynchronously runs two GC cycles (flushing Go's two-generation
// sync.Pool victim caches such as Mihomo's packet buffer pools) and returns freed
// spans to the OS immediately via MADV_DONTNEED. Concurrent or overly frequent
// requests within minInterval are coalesced to avoid CPU/battery waste.
func ReclaimMemory(reason string, minInterval time.Duration) {
	now := time.Now().UnixNano()
	if minInterval > 0 {
		last := lastReclaimUnix.Load()
		if last > 0 && now-last < int64(minInterval) {
			return
		}
	}
	if !reclaimInFlight.CompareAndSwap(false, true) {
		return
	}
	lastReclaimUnix.Store(now)

	go func() {
		defer reclaimInFlight.Store(false)
		log.Infoln("[APP] reclaim memory (%s)", reason)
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

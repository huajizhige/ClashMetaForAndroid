package mempolicy

import (
	"math"
	"runtime/debug"
)

const (
	// Keep Go heap compact while always preserving proportional headroom above
	// the actual live working set (whether 20 MiB or 100+ MiB).
	// Never impose a tight fixed steady-state GOMEMLIMIT: heavy profiles with
	// 100+ nodes, rule-providers, and QUIC/TUIC pools can hold 60+ MiB live,
	// where a fixed 64 MiB soft limit causes continuous GC/page-fault thrashing.
	steadyGCPercent   = 50
	steadyMemoryLimit = math.MaxInt64
	// Use tighter GC pacing + a load-only soft memory limit exclusively inside
	// the short config Load()/FetchAndValid() parse + 2s startup burst window
	// so concurrent YAML/Geo/MRS/url-test allocations do not spike VmHWM, then
	// immediately restore unbounded steadyMemoryLimit once steady state begins.
	loadGCPercent   = 25
	loadMemoryLimit = 128 << 20
)

func Steady() (gcPercent int, memoryLimit int64) {
	return steadyGCPercent, steadyMemoryLimit
}

func LoadGCPercent() int {
	return loadGCPercent
}

func LoadMemoryLimit() int64 {
	return loadMemoryLimit
}

func ApplySteady() {
	debug.SetGCPercent(steadyGCPercent)
	debug.SetMemoryLimit(steadyMemoryLimit)
}

func ApplyLoad() {
	debug.SetGCPercent(loadGCPercent)
	debug.SetMemoryLimit(loadMemoryLimit)
}

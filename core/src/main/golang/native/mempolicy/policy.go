package mempolicy

import (
	"math"
	"runtime/debug"
)

const (
	// Keep Go heap moderately compact while always preserving proportional
	// headroom above the actual live working set (whether 20 MiB or 100+ MiB).
	// Never impose a tight fixed GOMEMLIMIT: heavy profiles with 100+ nodes,
	// rule-providers, and QUIC/TUIC pools can hold 60+ MiB live, where a fixed
	// 64 MiB soft limit causes continuous GC/scavenger/page-fault thrashing.
	steadyGCPercent   = 75
	steadyMemoryLimit = math.MaxInt64
	// Use tighter pacing only inside the short config Load() parse window so
	// transient YAML/Geo/MRS parsing allocations do not spike VmHWM, then
	// immediately restore steadyGCPercent upon return.
	loadGCPercent = 25
)

func Steady() (gcPercent int, memoryLimit int64) {
	return steadyGCPercent, steadyMemoryLimit
}

func LoadGCPercent() int {
	return loadGCPercent
}

func ApplySteady() {
	debug.SetGCPercent(steadyGCPercent)
	debug.SetMemoryLimit(steadyMemoryLimit)
}

func ApplyLoad() {
	debug.SetGCPercent(loadGCPercent)
	debug.SetMemoryLimit(steadyMemoryLimit)
}

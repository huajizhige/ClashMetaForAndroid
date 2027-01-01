package main

/*
#cgo LDFLAGS: -llog

#include "bridge.h"
*/
import "C"

import (
	"runtime"
	"runtime/debug"

	"cfa/native/config"
	"cfa/native/delegate"
	"cfa/native/tunnel"
)

func main() {
	panic("Stub!")
}

//export coreInit
func coreInit(home, versionName, gitVersion C.c_string, sdkVersion C.int) {
	// Keep Go heap compact on mobile devices to avoid OEM PSI/LMK kills during standby.
	config.ApplySteadyMemoryPolicy()

	h := C.GoString(home)
	v := C.GoString(versionName)
	g := C.GoString(gitVersion)
	s := int(sdkVersion)

	delegate.Init(h, v, g, s)

	reset()
}

//export reset
func reset() {
	wasReset := config.LoadDefault()
	tunnel.ResetStatistic()
	tunnel.CloseAllConnections()

	if wasReset {
		// Two GC cycles evict sync.Pool victim caches before FreeOSMemory unmaps spans.
		runtime.GC()
		debug.FreeOSMemory()
	}
}

//export forceGc
func forceGc() {
	tunnel.ForceReclaim()
}

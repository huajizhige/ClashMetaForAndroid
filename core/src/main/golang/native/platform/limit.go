// +build linux

package platform

import (
	"sync/atomic"
	"syscall"
	"time"
)

const fdProbeIntervalNs = int64(250 * time.Millisecond)

var (
	nullFd         int
	maxFdCount     int
	highWaterFd    int
	probeBoot      = time.Now()
	lastProbeMono  atomic.Int64
	lastObservedFd atomic.Int64
)

func init() {
	fd, err := syscall.Open("/dev/null", syscall.O_WRONLY, 0644)
	if err != nil {
		panic(err.Error())
	}

	nullFd = fd

	var limit syscall.Rlimit

	if err := syscall.Getrlimit(syscall.RLIMIT_NOFILE, &limit); err != nil {
		maxFdCount = 1024
	} else {
		maxFdCount = int(limit.Cur)
	}

	maxFdCount = maxFdCount / 4 * 3
	highWaterFd = maxFdCount / 2
}

func ShouldBlockConnection() bool {
	// Skip per-dial dup/close syscalls while comfortably below the FD high-water mark,
	// re-probing every 250ms (and on every dial once above half the limit).
	elapsed := time.Since(probeBoot)
	if elapsed < 0 {
		elapsed = 0
	}
	nowMono := int64(elapsed) + 1
	last := lastProbeMono.Load()
	if int(lastObservedFd.Load()) < highWaterFd && last > 0 && nowMono >= last && nowMono-last < fdProbeIntervalNs {
		return false
	}

	fd, err := syscall.Dup(nullFd)
	if err != nil {
		return true
	}

	_ = syscall.Close(fd)

	lastObservedFd.Store(int64(fd))
	lastProbeMono.Store(nowMono)

	return fd > maxFdCount
}

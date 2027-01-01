package app

import (
	"net"
	"sync/atomic"
	"syscall"

	"cfa/native/platform"
)

var (
	markSocketImpl     atomic.Pointer[func(fd int)]
	querySocketUidImpl atomic.Pointer[func(protocol int, source, target string) int]
)

func HasMarkSocket() bool {
	return markSocketImpl.Load() != nil
}

func HasQueryUid() bool {
	return querySocketUidImpl.Load() != nil
}

func MarkSocket(fd int) {
	if fn := markSocketImpl.Load(); fn != nil {
		(*fn)(fd)
	}
}

func QuerySocketUid(source, target net.Addr) int {
	var protocol int

	switch source.Network() {
	case "udp", "udp4", "udp6":
		protocol = syscall.IPPROTO_UDP
	case "tcp", "tcp4", "tcp6":
		protocol = syscall.IPPROTO_TCP
	default:
		return -1
	}

	if PlatformVersion() < 29 {
		return platform.QuerySocketUidFromProcFs(source, target)
	}

	if fn := querySocketUidImpl.Load(); fn != nil {
		return (*fn)(protocol, source.String(), target.String())
	}

	return -1
}

func ApplyTunContext(markSocket func(fd int), querySocketUid func(int, string, string) int) {
	if markSocket != nil {
		markSocketImpl.Store(&markSocket)
	} else {
		markSocketImpl.Store(nil)
	}

	if querySocketUid != nil {
		querySocketUidImpl.Store(&querySocketUid)
	} else {
		querySocketUidImpl.Store(nil)
	}
}

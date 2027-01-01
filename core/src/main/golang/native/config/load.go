package config

import (
	"os"
	P "path"
	"runtime/debug"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"cfa/native/app"
	"cfa/native/mempolicy"
	"cfa/native/tunnel"

	"github.com/metacubex/mihomo/common/yaml"
	"github.com/metacubex/mihomo/component/geodata"
	"github.com/metacubex/mihomo/config"
	"github.com/metacubex/mihomo/hub"
	"github.com/metacubex/mihomo/log"
)

var (
	loadGcMux          sync.Mutex
	loadGen            atomic.Uint64
	defaultLoaded      atomic.Bool
	postLoadTimers     []*time.Timer
	postLoadPolicyHeld bool

	gcPolicyMux    sync.Mutex
	loadPolicyRefs int
)

func beginLoadPolicy() {
	gcPolicyMux.Lock()
	loadPolicyRefs++
	if loadPolicyRefs == 1 {
		mempolicy.ApplyLoad()
	}
	gcPolicyMux.Unlock()
}

func endLoadPolicy() {
	gcPolicyMux.Lock()
	if loadPolicyRefs > 0 {
		loadPolicyRefs--
		if loadPolicyRefs == 0 {
			mempolicy.ApplySteady()
		}
	}
	gcPolicyMux.Unlock()
}

func releasePostLoadPolicyLocked() {
	if postLoadPolicyHeld {
		postLoadPolicyHeld = false
		endLoadPolicy()
	}
}

func stopPostLoadTimersLocked() {
	for i, t := range postLoadTimers {
		if t != nil {
			t.Stop()
			postLoadTimers[i] = nil
		}
	}
	postLoadTimers = postLoadTimers[:0]
}

func ApplySteadyMemoryPolicy() {
	gcPolicyMux.Lock()
	if loadPolicyRefs == 0 {
		mempolicy.ApplySteady()
	}
	gcPolicyMux.Unlock()
}

func logDns(cfg *config.RawConfig) {
	if log.Level() > log.DEBUG {
		log.Infoln("dns: enable=%v listen=%s mode=%s ipv6=%v", cfg.DNS.Enable, cfg.DNS.Listen, cfg.DNS.EnhancedMode, cfg.DNS.IPv6)
		return
	}

	bytes, err := yaml.Marshal(&cfg.DNS)
	if err != nil {
		log.Warnln("Marshal dns: %s", err.Error())

		return
	}

	log.Infoln("dns:")

	for _, line := range strings.Split(string(bytes), "\n") {
		log.Infoln("  %s", line)
	}
}

func UnmarshalAndPatch(profilePath string) (*config.RawConfig, error) {
	configPath := P.Join(profilePath, "config.yaml")

	configData, err := os.ReadFile(configPath)
	if err != nil {
		return nil, err
	}

	rawConfig, err := config.UnmarshalRawConfig(configData)
	configData = nil
	if err != nil {
		return nil, err
	}

	if err := process(rawConfig, profilePath); err != nil {
		return nil, err
	}

	return rawConfig, nil
}

func Parse(rawConfig *config.RawConfig) (*config.Config, error) {
	cfg, err := config.ParseRawConfig(rawConfig)
	if err != nil {
		return nil, err
	}

	return cfg, nil
}

func Load(path string) error {
	loadGcMux.Lock()
	defer loadGcMux.Unlock()

	stopPostLoadTimersLocked()
	releasePostLoadPolicyLocked()
	gen := loadGen.Add(1)

	beginLoadPolicy()
	policyOwned := true
	defer func() {
		if policyOwned {
			endLoadPolicy()
		}
	}()

	rawCfg, err := UnmarshalAndPatch(path)
	if err != nil {
		log.Errorln("Load %s: %s", path, err.Error())

		return err
	}

	logDns(rawCfg)

	subtitlePattern := rawCfg.ClashForAndroid.UiSubtitlePattern

	cfg, err := Parse(rawCfg)
	rawCfg = nil
	if err != nil {
		log.Errorln("Load %s: %s", path, err.Error())

		return err
	}

	// like hub.Parse()
	hub.ApplyConfig(cfg)
	defaultLoaded.Store(false)

	cfg = nil
	debug.FreeOSMemory()

	app.ApplySubtitlePattern(subtitlePattern)

	// Hand off our load-policy ref to the 2s post-load timer so loadGCPercent=25
	// and loadMemoryLimit=128MiB stay active through the initial 2s startup burst
	// (listeners bind + async URLTest/provider healthchecks), then restore steady
	// GOGC=50 + unbounded GOMEMLIMIT and reclaim memory at t=2s, with a second
	// reclaim at t=10s once async bursts settle.
	postLoadPolicyHeld = true
	policyOwned = false

	t2 := time.AfterFunc(2*time.Second, func() {
		loadGcMux.Lock()
		active := loadGen.Load() == gen
		if active {
			releasePostLoadPolicyLocked()
		}
		loadGcMux.Unlock()
		if active {
			tunnel.ReclaimMemory("post-load-2s", 0)
		}
	})
	t10 := time.AfterFunc(10*time.Second, func() {
		if loadGen.Load() == gen {
			tunnel.ReclaimMemory("post-load-10s", 0)
		}
	})
	postLoadTimers = append(postLoadTimers, t2, t10)

	return nil
}

func LoadDefault() bool {
	loadGcMux.Lock()
	defer loadGcMux.Unlock()

	stopPostLoadTimersLocked()
	releasePostLoadPolicyLocked()
	loadGen.Add(1)
	ApplySteadyMemoryPolicy()

	if defaultLoaded.Load() {
		return false
	}

	cfg, err := config.Parse([]byte{})
	if err != nil {
		panic(err.Error())
	}

	hub.ApplyConfig(cfg)
	geodata.ClearGeoSiteCache()
	geodata.ClearGeoIPCache()
	defaultLoaded.Store(true)

	return true
}

func IsDefaultLoaded() bool {
	return defaultLoaded.Load()
}

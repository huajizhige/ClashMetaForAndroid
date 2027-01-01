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
	loadGcMux      sync.Mutex
	loadGen        atomic.Uint64
	defaultLoaded  atomic.Bool
	postLoadTimers []*time.Timer
)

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
	mempolicy.ApplySteady()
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
	gen := loadGen.Add(1)
	mempolicy.ApplyLoad()

	succeeded := false
	defer func() {
		if !succeeded {
			ApplySteadyMemoryPolicy()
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

	// Keep loadGCPercent=25 through the initial 2s startup burst (listeners bind +
	// async URLTest/provider healthchecks), then restore steady GOGC=75 and reclaim
	// memory at t=2s, with a second reclaim at t=10s once async bursts settle.
	t2 := time.AfterFunc(2*time.Second, func() {
		loadGcMux.Lock()
		active := loadGen.Load() == gen
		if active {
			ApplySteadyMemoryPolicy()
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
	succeeded = true

	return nil
}

func LoadDefault() {
	loadGcMux.Lock()
	defer loadGcMux.Unlock()

	stopPostLoadTimersLocked()
	loadGen.Add(1)
	ApplySteadyMemoryPolicy()

	if defaultLoaded.Load() {
		return
	}

	cfg, err := config.Parse([]byte{})
	if err != nil {
		panic(err.Error())
	}

	hub.ApplyConfig(cfg)
	geodata.ClearGeoSiteCache()
	geodata.ClearGeoIPCache()
	defaultLoaded.Store(true)
}

func IsDefaultLoaded() bool {
	return defaultLoaded.Load()
}

// Package xraycore — своя обвязка над официальным Xray-core для Android-клиента.
// Собирается в app/libs/xraycore.aar через gomobile (см. .github/workflows/build.yml).
//
// Сам Xray-core не меняется: он подключён как обычная Go-библиотека той же версии,
// что и в Windows-клиенте. Здесь только то, что нужно приложению: запуск и остановка
// ядра с TUN-дескриптором от VpnService, счётчики трафика и проверка пинга.
package xraycore

import (
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"

	"github.com/mkred/xray-client/xraycore/internal/profile"
	"github.com/xtls/xray-core/common/platform"
	"github.com/xtls/xray-core/common/platform/filesystem"
	"github.com/xtls/xray-core/core"
	"github.com/xtls/xray-core/features/stats"
	_ "github.com/xtls/xray-core/main/distro/all"
	"golang.org/x/mobile/asset"
)

// Версия обвязки: меняется, когда меняется её API для приложения.
const wrapperVersion = 6

// startMu: Xray читает TUN-дескриптор из переменной окружения при создании входа,
// поэтому запуски ядер (основного и временных) не должны пересекаться.
var startMu sync.Mutex

// Setup задаёт каталог с базами geoip/geosite. Если файла в каталоге нет,
// он берётся из assets APK.
func Setup(dataDir string) {
	if dataDir != "" {
		_ = os.Setenv(platform.AssetLocation, dataDir)
		_ = os.Setenv(platform.CertLocation, dataDir)
	}
	filesystem.NewFileReader = func(path string) (io.ReadCloser, error) {
		f, err := os.Open(path)
		if err == nil {
			return f, nil
		}
		if !errors.Is(err, os.ErrNotExist) {
			return nil, err
		}
		return asset.Open(filepath.Base(path))
	}
}

// Version — версия обвязки и Xray-core, для логов и экрана «О приложении».
func Version() string {
	return fmt.Sprintf("xraycore v%d, Xray-core v%s", wrapperVersion, core.Version())
}

// Core — одно запущенное ядро Xray.
type Core struct {
	mu    sync.Mutex
	inst  *core.Instance
	stats stats.Manager
	// Трафик проверок через это ядро по исходящим (probe.go)
	probes map[string]*probeBytes
	// Правила на ходу (rules.go): поколение, теги действующих правил, балансировщики в ядре
	gen       int
	ruleTags  []string
	balancers map[string]*routeOutbound
}

// NewCore создаёт остановленное ядро.
func NewCore() *Core { return &Core{} }

// Start запускает ядро с JSON-конфигом. tunFd — дескриптор VpnService или 0 без TUN.
// Если ядро уже запущено, ничего не делает.
func (c *Core) Start(config string, tunFd int32) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.inst != nil {
		return nil
	}
	config, tags, bals, err := tagRules(config, 0)
	if err != nil {
		return err
	}
	inst, err := newInstance(config, tunFd)
	if err != nil {
		return err
	}
	routes := make(map[string]*routeOutbound, len(bals))
	for _, b := range bals {
		h, err := b.bind(inst)
		if err != nil {
			_ = inst.Close()
			return err
		}
		routes[b.Tag] = h
	}
	if err := inst.Start(); err != nil {
		_ = inst.Close()
		return fmt.Errorf("запуск ядра: %w", err)
	}
	c.inst = inst
	c.gen, c.ruleTags, c.balancers = 0, tags, routes
	if m, ok := inst.GetFeature(stats.ManagerType()).(stats.Manager); ok {
		c.stats = m
	}
	return nil
}

// Stop останавливает ядро. TUN-дескриптор остаётся у приложения.
func (c *Core) Stop() error {
	_, err := c.StopWithReport()
	return err
}

// Shutdown хранит отдельные отчёты для старого набора маршрутов при
// пересоздании интерфейса (например, при входе в режим «Маршруты»).
type Shutdown struct {
	reports map[string]*Closure
}

func (s *Shutdown) Report(balancer string) *Closure { return s.reports[balancer] }

func (c *Core) StopWithReport() (*Shutdown, error) {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.inst == nil {
		return nil, nil
	}
	stopped := &Shutdown{reports: make(map[string]*Closure, len(c.balancers))}
	for b, r := range c.balancers {
		stopped.reports[b] = r.switchTo(nil)
	}
	err := c.inst.Close()
	c.inst, c.stats, c.probes, c.balancers = nil, nil, nil, nil
	return stopped, err
}

// IsRunning — запущено ли ядро.
func (c *Core) IsRunning() bool {
	c.mu.Lock()
	defer c.mu.Unlock()
	return c.inst != nil
}

// QueryTraffic забирает и обнуляет счётчики трафика исходящих.
// Формат: «тег,uplink|downlink,байты;» подряд, без нулевых счётчиков.
func (c *Core) QueryTraffic() string {
	c.mu.Lock()
	m := c.stats
	probes := make(map[string]*probeBytes, len(c.probes))
	for k, v := range c.probes {
		probes[k] = v
	}
	c.mu.Unlock()
	if m == nil {
		return ""
	}
	var b strings.Builder
	m.VisitCounters(func(name string, counter stats.Counter) bool {
		// outbound>>>тег>>>traffic>>>uplink
		p := strings.Split(name, ">>>")
		if len(p) != 4 || p[0] != "outbound" || p[2] != "traffic" {
			return true
		}
		v := counter.Set(0)
		// Трафик пингов и тестов скорости — не трафик человека
		if pb := probes[p[1]]; pb != nil && v > 0 {
			if p[3] == "uplink" {
				v = take(&pb.up, v)
			} else {
				v = take(&pb.down, v)
			}
		}
		if v > 0 {
			b.WriteString(p[1] + "," + p[3] + "," + strconv.FormatInt(v, 10) + ";")
		}
		return true
	})
	return b.String()
}

func newInstance(config string, tunFd int32) (*core.Instance, error) {
	cfg, groups, err := profile.Decode(strings.NewReader(config))
	if err != nil {
		return nil, fmt.Errorf("конфиг: %w", err)
	}
	startMu.Lock()
	defer startMu.Unlock()
	_ = os.Setenv(platform.TunFdKey, strconv.Itoa(int(tunFd)))
	inst, err := profile.New(cfg, groups)
	if err != nil {
		return nil, fmt.Errorf("ядро: %w", err)
	}
	return inst, nil
}

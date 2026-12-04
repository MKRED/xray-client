package xraycore

import (
	"net/http"
	"net/http/httptest"
	"strconv"
	"strings"
	"testing"

	"github.com/xtls/xray-core/common/log"
)

// Ядро как у VPN: s-a и s-b — «серверы», s-b блокирует всё (blackhole), счётчики трафика включены.
const probeConfig = `{
  "log": {"loglevel": "none"},
  "stats": {},
  "policy": {"system": {"statsOutboundUplink": true, "statsOutboundDownlink": true}},
  "outbounds": [
    {"tag": "s-a", "protocol": "freedom"},
    {"tag": "s-b", "protocol": "blackhole"},
    {"tag": "direct", "protocol": "freedom"}
  ],
  "routing": {
    "balancers": [{"tag": "proxy", "selector": ["s-"]}],
    "rules": [{"type": "field", "network": "tcp,udp", "balancerTag": "proxy"}]
  }
}`

type progressFunc func(int64, float64) bool

func (f progressFunc) OnProgress(b int64, m float64) bool { return f(b, m) }

func traffic(q string) map[string]int64 {
	r := map[string]int64{}
	for _, e := range strings.Split(q, ";") {
		p := strings.Split(e, ",")
		if len(p) == 3 {
			v, _ := strconv.ParseInt(p[2], 10, 64)
			r[p[0]+","+p[1]] += v
		}
	}
	return r
}

func TestProbeThroughRunningCore(t *testing.T) {
	body := strings.Repeat("x", 300_000)
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.URL.Path == "/204" {
			w.WriteHeader(http.StatusNoContent)
			return
		}
		w.Write([]byte(body))
	}))
	defer srv.Close()

	c := NewCore()
	if ms, err := c.Delay("s-a", srv.URL+"/204"); ms != NoCore || err != nil {
		t.Fatalf("без ядра ждали NoCore, получили %d %v", ms, err)
	}
	if err := c.Start(probeConfig, 0); err != nil {
		t.Fatal(err)
	}
	defer c.Stop()
	// Цель балансировщика — s-b (blackhole): проверка s-a не должна от неё зависеть
	if err := c.Use("proxy", "s-b"); err != nil {
		t.Fatal(err)
	}

	if ms, err := c.Delay("s-a", srv.URL+"/204"); err != nil || ms < 0 {
		t.Fatalf("пинг через s-a: %d %v", ms, err)
	}
	if _, err := c.Delay("s-b", srv.URL+"/204"); err == nil {
		t.Fatal("через blackhole пинг должен падать")
	}
	if ms, _ := c.Delay("s-x", srv.URL+"/204"); ms != NoCore {
		t.Fatalf("нет исходящего — ждали NoCore, получили %d", ms)
	}

	calls := 0
	mb, err := c.Download("s-a", srv.URL+"/file", int64(len(body)), 5000, progressFunc(func(int64, float64) bool { calls++; return true }))
	if err != nil || mb <= 0 {
		t.Fatalf("загрузка через s-a: %v %v", mb, err)
	}
	if calls == 0 {
		t.Fatal("ход загрузки не сообщался")
	}

	// Проверки не считаются трафиком человека
	if q := traffic(c.QueryTraffic()); q["s-a,downlink"] != 0 || q["s-a,uplink"] != 0 {
		t.Fatalf("трафик проверок попал в счётчики: %v", q)
	}

	// Остановка из Progress
	_, err = c.Download("s-a", srv.URL+"/file", int64(len(body)), 5000, progressFunc(func(int64, float64) bool { return false }))
	if err != nil && err != errCancelled {
		// маленький файл может успеть скачаться до первого вызова — тогда ошибки нет
		t.Fatalf("остановка: %v", err)
	}
}

// Одно ядро без VPN проверяет все серверы и не трогает общий лог
func TestProbeCore(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusNoContent) }))
	defer srv.Close()

	h := &countHandler{}
	log.RegisterHandler(h)
	c := NewCore()
	if err := c.StartProbe(probeConfig); err != nil {
		t.Fatal(err)
	}
	defer c.Stop()
	if ms, err := c.Delay("s-a", srv.URL); err != nil || ms < 0 {
		t.Fatalf("пинг через s-a: %d %v", ms, err)
	}
	if _, err := c.Delay("s-b", srv.URL); err == nil {
		t.Fatal("через blackhole пинг должен падать")
	}
	before := h.n.Load()
	log.Record(&log.GeneralMessage{Severity: log.Severity_Warning, Content: "проверка"})
	if h.n.Load() == before {
		t.Fatal("ядро проверки подменило общий лог")
	}
}

func TestTakeCarriesOver(t *testing.T) {
	var n probeBytes
	n.down.Store(100)
	if v := take(&n.down, 60); v != 0 || n.down.Load() != 40 {
		t.Fatalf("v=%d остаток=%d", v, n.down.Load())
	}
	if v := take(&n.down, 100); v != 60 || n.down.Load() != 0 {
		t.Fatalf("v=%d остаток=%d", v, n.down.Load())
	}
}

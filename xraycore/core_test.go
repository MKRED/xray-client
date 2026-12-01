package xraycore

import (
	"strings"
	"testing"
)

const testConfig = `{
  "log": {"loglevel": "none"},
  "inbounds": [{"tag": "in", "listen": "127.0.0.1", "port": 0, "protocol": "http"}],
  "outbounds": [{"tag": "direct", "protocol": "freedom"}],
  "stats": {},
  "policy": {"system": {"statsOutboundUplink": true, "statsOutboundDownlink": true}}
}`

func TestStartStop(t *testing.T) {
	c := NewCore()
	if err := c.Start(testConfig, 0); err != nil {
		t.Fatal(err)
	}
	if !c.IsRunning() {
		t.Fatal("ядро не запущено")
	}
	// повторный запуск ничего не делает
	if err := c.Start(testConfig, 0); err != nil {
		t.Fatal(err)
	}
	if got := c.QueryTraffic(); got != "" {
		t.Fatalf("трафика ещё не было, а счётчики: %q", got)
	}
	if err := c.Stop(); err != nil {
		t.Fatal(err)
	}
	if c.IsRunning() || c.QueryTraffic() != "" {
		t.Fatal("ядро не остановилось")
	}
	if err := c.Stop(); err != nil {
		t.Fatal(err)
	}
}

func TestBadConfig(t *testing.T) {
	if err := NewCore().Start("{", 0); err == nil || !strings.Contains(err.Error(), "конфиг") {
		t.Fatalf("ждали ошибку конфига, получили %v", err)
	}
	if d, err := MeasureDelay("{", ""); d != -1 || err == nil {
		t.Fatalf("ждали -1 и ошибку, получили %d, %v", d, err)
	}
}

func TestVersion(t *testing.T) {
	if v := Version(); !strings.Contains(v, "Xray-core v") {
		t.Fatal(v)
	}
}

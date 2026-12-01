package xraycore

import "testing"

// Конфиг режима «Маршруты» в том виде, как его собирает XrayConfig.forVpn:
// балансировщик на маршрут, правила с условием process (uid), routeOnly в sniffing.
const routesConfig = `{
  "log": {"loglevel": "none"},
  "inbounds": [{"tag": "in", "listen": "127.0.0.1", "port": 0, "protocol": "http",
    "sniffing": {"enabled": true, "destOverride": ["http", "tls", "quic"], "routeOnly": true}}],
  "outbounds": [
    {"tag": "s-a", "protocol": "freedom"},
    {"tag": "s-b", "protocol": "freedom"},
    {"tag": "direct", "protocol": "freedom"},
    {"tag": "block", "protocol": "blackhole"}
  ],
  "routing": {
    "balancers": [
      {"tag": "proxy", "selector": ["s-"]},
      {"tag": "rest", "selector": ["s-"]},
      {"tag": "r-tg", "selector": ["s-"]},
      {"tag": "r-ds", "selector": ["s-"]}
    ],
    "rules": [
      {"type": "field", "ip": ["10.0.0.0/8"], "outboundTag": "direct"},
      {"type": "field", "process": ["10123", "10124"], "network": "tcp,udp", "balancerTag": "r-tg"},
      {"type": "field", "process": ["10200"], "ip": ["1.2.3.0/24"], "outboundTag": "direct"},
      {"type": "field", "process": ["10200"], "network": "tcp,udp", "balancerTag": "r-ds"},
      {"type": "field", "network": "tcp,udp", "balancerTag": "rest"}
    ]
  }
}`

type fixedUid int32

func (u fixedUid) FindUid(network, srcIP string, srcPort int32, dstIP string, dstPort int32) int32 {
	return int32(u)
}

func TestRoutesConfig(t *testing.T) {
	SetUidFinder(fixedUid(10123))
	defer SetUidFinder(nil)

	c := NewCore()
	if err := c.Start(routesConfig, 0); err != nil {
		t.Fatal(err)
	}
	defer c.Stop()

	// У каждого маршрута своя цель; запасные варианты — block и direct
	for bal, target := range map[string]string{"r-tg": "s-a", "r-ds": "block", "rest": "direct", "proxy": "s-b"} {
		if err := c.Use(bal, target); err != nil {
			t.Fatalf("%s → %s: %v", bal, target, err)
		}
		if got := c.Current(bal); got != target {
			t.Fatalf("%s: текущий %q, ждали %q", bal, got, target)
		}
	}
	// Переключение одного маршрута не трогает другие
	if err := c.Use("r-ds", "s-b"); err != nil {
		t.Fatal(err)
	}
	if c.Current("r-tg") != "s-a" || c.Current("rest") != "direct" {
		t.Fatal("переключение маршрута задело другие балансировщики")
	}
}

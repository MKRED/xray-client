package xraycore

import (
	"fmt"
	"net"
	"net/http"
	"net/http/httptest"
	"net/url"
	"testing"
	"time"
)

func freePort(t *testing.T) int {
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer l.Close()
	return l.Addr().(*net.TCPAddr).Port
}

// Петля маршрутов: вход распознаёт домен только для правил (routeOnly, как TUN в маршрутах),
// петля распознаёт его снова и подставляет в адрес — сервер должен получить имя, а не IP.
// «Сервер» здесь — socks-вход того же ядра: имя localhost он пускает, IP — блокирует.
func loopConfig(in, socks, target int, viaLoop bool) string {
	first := `{"type": "field", "inboundTag": ["in"], "network": "tcp", "outboundTag": "lo-rest"}`
	if !viaLoop {
		first = `{"type": "field", "inboundTag": ["in"], "network": "tcp", "balancerTag": "rest"}`
	}
	return fmt.Sprintf(`{
  "log": {"loglevel": "none"},
  "inbounds": [
    {"tag": "in", "listen": "127.0.0.1", "port": %d, "protocol": "dokodemo-door",
     "settings": {"address": "127.0.0.1", "port": %d, "network": "tcp"},
     "sniffing": {"enabled": true, "destOverride": ["http", "tls"], "routeOnly": true}},
    {"tag": "socks-in", "listen": "127.0.0.1", "port": %d, "protocol": "socks", "settings": {"udp": false}}
  ],
  "outbounds": [
    {"tag": "s-a", "protocol": "socks", "settings": {"address": "127.0.0.1", "port": %d}},
    {"tag": "lo-rest", "protocol": "loopback",
     "settings": {"inboundTag": "via-rest", "sniffing": {"enabled": true, "destOverride": ["http", "tls"]}}},
    {"tag": "direct", "protocol": "freedom"},
    {"tag": "block", "protocol": "blackhole"}
  ],
  "routing": {
    "balancers": [{"tag": "rest", "selector": ["s-"]}],
    "rules": [
      {"type": "field", "inboundTag": ["via-rest"], "balancerTag": "rest"},
      {"type": "field", "inboundTag": ["socks-in"], "domain": ["full:localhost"], "outboundTag": "direct"},
      {"type": "field", "inboundTag": ["socks-in"], "outboundTag": "block"},
      %s
    ]
  }
}`, in, target, socks, socks, first)
}

func TestRouteLoopSendsDomain(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusNoContent) }))
	defer srv.Close()
	target, _ := url.Parse(srv.URL)
	port := target.Port()

	get := func(viaLoop bool) error {
		in, socks := freePort(t), freePort(t)
		var tp int
		fmt.Sscan(port, &tp)
		c := NewCore()
		if err := c.Start(loopConfig(in, socks, tp, viaLoop), 0); err != nil {
			t.Fatal(err)
		}
		defer c.Stop()
		if err := c.Use("rest", "s-a"); err != nil {
			t.Fatal(err)
		}
		req, _ := http.NewRequest(http.MethodGet, fmt.Sprintf("http://127.0.0.1:%d/", in), nil)
		req.Host = "localhost:" + port
		resp, err := (&http.Client{Timeout: 3 * time.Second}).Do(req)
		if err != nil {
			return err
		}
		resp.Body.Close()
		if resp.StatusCode != http.StatusNoContent {
			return fmt.Errorf("ответ %s", resp.Status)
		}
		return nil
	}

	if err := get(true); err != nil {
		t.Fatalf("через петлю сервер должен получить имя localhost: %v", err)
	}
	if err := get(false); err == nil {
		t.Fatal("без петли сервер получает IP — контрольный запрос должен был заблокироваться")
	}
}

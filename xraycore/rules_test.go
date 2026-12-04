package xraycore

import (
	"bufio"
	"fmt"
	"io"
	"net"
	"strings"
	"testing"
	"time"
)

// echoServer отвечает каждой строкой обратно.
func echoServer(t *testing.T) int {
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { l.Close() })
	go func() {
		for {
			c, err := l.Accept()
			if err != nil {
				return
			}
			go func() { defer c.Close(); _, _ = io.Copy(c, c) }()
		}
	}()
	return l.Addr().(*net.TCPAddr).Port
}

// dokodemo-вход ведёт на эхо-сервер; правила решают, пустить (direct) или заблокировать.
func rulesConfig(in, echo int) string {
	return fmt.Sprintf(`{
  "log": {"loglevel": "none"},
  "inbounds": [{"tag": "in", "listen": "127.0.0.1", "port": %d, "protocol": "dokodemo-door",
    "settings": {"address": "127.0.0.1", "port": %d, "network": "tcp"}}],
  "outbounds": [
    {"tag": "s-a", "protocol": "freedom"},
    {"tag": "direct", "protocol": "freedom"},
    {"tag": "block", "protocol": "blackhole"}
  ],
  "routing": {
    "balancers": [{"tag": "proxy", "selector": ["s-"]}],
    "rules": [{"type": "field", "inboundTag": ["in"], "balancerTag": "proxy"}]
  }
}`, in, echo)
}

func echoOnce(conn net.Conn, r *bufio.Reader, msg string) error {
	_ = conn.SetDeadline(time.Now().Add(2 * time.Second))
	if _, err := conn.Write([]byte(msg + "\n")); err != nil {
		return err
	}
	line, err := r.ReadString('\n')
	if err != nil {
		return err
	}
	if strings.TrimSpace(line) != msg {
		return fmt.Errorf("ответ %q", line)
	}
	return nil
}

func dialEcho(t *testing.T, port int) (net.Conn, *bufio.Reader) {
	c, err := net.DialTimeout("tcp", fmt.Sprintf("127.0.0.1:%d", port), 2*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { c.Close() })
	return c, bufio.NewReader(c)
}

// Правила меняются на ходу: открытое соединение живёт, новые идут по новым правилам.
func TestSetRoutingLive(t *testing.T) {
	in, echo := freePort(t), echoServer(t)
	c := NewCore()
	if err := c.Start(rulesConfig(in, echo), 0); err != nil {
		t.Fatal(err)
	}
	defer c.Stop()
	if err := c.Use("proxy", "s-a"); err != nil {
		t.Fatal(err)
	}
	if got := c.RuleTags(); got != "g0-0" {
		t.Fatalf("теги при запуске %q", got)
	}

	old, oldR := dialEcho(t, in)
	if err := echoOnce(old, oldR, "до"); err != nil {
		t.Fatalf("до смены правил: %v", err)
	}

	// Всё блокируем, плюс новый балансировщик и балансировщик, который уже есть (не должен мешать)
	err := c.SetRouting(`{
	  "balancers": [{"tag": "proxy", "selector": ["s-"]}, {"tag": "r-x", "selector": ["s-"]}],
	  "rules": [
	    {"type": "field", "inboundTag": ["nope"], "balancerTag": "r-x"},
	    {"type": "field", "inboundTag": ["in"], "outboundTag": "block"}
	  ]}`)
	if err != nil {
		t.Fatal(err)
	}
	if got := c.RuleTags(); got != "g1-0,g1-1" {
		t.Fatalf("теги после смены %q", got)
	}
	// Цель нового балансировщика задаётся как обычно, цель старого сохранилась
	if err := c.Use("r-x", "s-a"); err != nil {
		t.Fatalf("новый балансировщик: %v", err)
	}
	if c.Current("proxy") != "s-a" {
		t.Fatal("цель proxy потерялась")
	}

	if err := echoOnce(old, oldR, "после"); err != nil {
		t.Fatalf("открытое соединение оборвалось: %v", err)
	}
	blocked, br := dialEcho(t, in)
	if err := echoOnce(blocked, br, "новое"); err == nil {
		t.Fatal("новое соединение должно идти по новым правилам (block)")
	}

	// Обратно, и ещё раз: поколения не путаются, балансировщики не дублируются
	for i := 2; i <= 3; i++ {
		if err := c.SetRouting(`{"balancers": [{"tag": "r-x", "selector": ["s-"]}],
		  "rules": [{"type": "field", "inboundTag": ["in"], "balancerTag": "proxy"}]}`); err != nil {
			t.Fatal(err)
		}
		if got, want := c.RuleTags(), fmt.Sprintf("g%d-0", i); got != want {
			t.Fatalf("теги %q, ждали %q", got, want)
		}
	}
	again, ar := dialEcho(t, in)
	if err := echoOnce(again, ar, "снова"); err != nil {
		t.Fatalf("после возврата правил: %v", err)
	}
	if err := echoOnce(old, oldR, "всё ещё"); err != nil {
		t.Fatalf("старое соединение: %v", err)
	}

	// Ошибка в правилах ничего не меняет
	if err := c.SetRouting(`{"rules": [{"type": "field", "balancerTag": "nope"}]}`); err == nil {
		t.Fatal("ждали ошибку неизвестного балансировщика")
	}
	if got := c.RuleTags(); got != "g3-0" {
		t.Fatalf("после ошибки теги %q", got)
	}
	if err := ReloadGeo(); err != nil {
		t.Fatalf("ReloadGeo: %v", err)
	}
}

func TestSetRoutingStopped(t *testing.T) {
	if err := NewCore().SetRouting(`{"rules": []}`); err == nil {
		t.Fatal("остановленное ядро")
	}
}

// Новый маршрут на ходу, как его добавляет приложение: петля-исходящий lo-r-x через
// AddOutbound, затем правила с новым балансировщиком r-x. Соединение идёт по петле на сервер.
func TestSetRoutingAddsLoopRoute(t *testing.T) {
	in, echo := freePort(t), echoServer(t)
	cfg := fmt.Sprintf(`{
  "log": {"loglevel": "none"},
  "inbounds": [{"tag": "in", "listen": "127.0.0.1", "port": %d, "protocol": "dokodemo-door",
    "settings": {"address": "127.0.0.1", "port": %d, "network": "tcp"},
    "sniffing": {"enabled": true, "destOverride": ["http", "tls"], "routeOnly": true}}],
  "outbounds": [
    {"tag": "s-a", "protocol": "freedom"},
    {"tag": "direct", "protocol": "freedom"},
    {"tag": "block", "protocol": "blackhole"}
  ],
  "routing": {
    "balancers": [{"tag": "proxy", "selector": ["s-"]}, {"tag": "rest", "selector": ["s-"]}],
    "rules": [{"type": "field", "inboundTag": ["in"], "outboundTag": "block"}]
  }
}`, in, echo)
	c := NewCore()
	if err := c.Start(cfg, 0); err != nil {
		t.Fatal(err)
	}
	defer c.Stop()
	blocked, br := dialEcho(t, in)
	if err := echoOnce(blocked, br, "x"); err == nil {
		t.Fatal("до смены правил соединение должно блокироваться")
	}

	if err := c.AddOutbound(`{"tag": "lo-r-x", "protocol": "loopback",
	  "settings": {"inboundTag": "via-r-x", "sniffing": {"enabled": true, "destOverride": ["http", "tls"]}}}`); err != nil {
		t.Fatal(err)
	}
	if err := c.SetRouting(`{
	  "balancers": [{"tag": "proxy", "selector": ["s-"]}, {"tag": "rest", "selector": ["s-"]}, {"tag": "r-x", "selector": ["s-"]}],
	  "rules": [
	    {"type": "field", "inboundTag": ["via-r-x"], "balancerTag": "r-x"},
	    {"type": "field", "inboundTag": ["in"], "network": "tcp", "outboundTag": "lo-r-x"}
	  ]}`); err != nil {
		t.Fatal(err)
	}
	if err := c.Use("r-x", "s-a"); err != nil {
		t.Fatal(err)
	}
	ok, or := dialEcho(t, in)
	if err := echoOnce(ok, or, "через петлю"); err != nil {
		t.Fatalf("новый маршрут не работает: %v", err)
	}
}

package xraycore

import (
	"bufio"
	"fmt"
	"net"
	"os"
	"testing"
	"time"
)

const balancerConfig = `{
  "log": {"loglevel": "none"},
  "inbounds": [{"tag": "in", "listen": "127.0.0.1", "port": 0, "protocol": "http"}],
  "outbounds": [
    {"tag": "s-a", "protocol": "freedom"},
    {"tag": "s-b", "protocol": "freedom"},
    {"tag": "direct", "protocol": "freedom"}
  ],
  "routing": {
    "balancers": [{"tag": "proxy", "selector": ["s-"]}],
    "rules": [{"type": "field", "inboundTag": ["in"], "balancerTag": "proxy"}]
  }
}`

func TestSwitch(t *testing.T) {
	c := NewCore()
	if err := c.Use("proxy", "s-a"); err == nil {
		t.Fatal("остановленное ядро не должно переключаться")
	}
	if err := c.Start(balancerConfig, 0); err != nil {
		t.Fatal(err)
	}
	defer c.Stop()

	if err := c.Use("proxy", "s-a"); err != nil {
		t.Fatal(err)
	}
	if got := c.Current("proxy"); got != "s-a" {
		t.Fatalf("текущий %q, ждали s-a", got)
	}
	if err := c.Use("proxy", "s-b"); err != nil || c.Current("proxy") != "s-b" {
		t.Fatalf("не переключились на s-b: %v", err)
	}
	if err := c.Use("proxy", "s-c"); err == nil {
		t.Fatal("переключение на несуществующий исходящий должно давать ошибку")
	}

	if err := c.AddOutbound(`{"tag": "s-c", "protocol": "freedom"}`); err != nil {
		t.Fatal(err)
	}
	// повторное добавление заменяет
	if err := c.AddOutbound(`{"tag": "s-c", "protocol": "freedom"}`); err != nil {
		t.Fatal(err)
	}
	if !c.HasOutbound("s-c") {
		t.Fatal("s-c не добавился")
	}
	if err := c.Use("proxy", "s-c"); err != nil || c.Current("proxy") != "s-c" {
		t.Fatalf("не переключились на добавленный s-c: %v", err)
	}
	if err := c.RemoveOutbound("s-a"); err != nil || c.HasOutbound("s-a") {
		t.Fatalf("s-a не убрался: %v", err)
	}
	if err := c.RemoveOutbound("s-a"); err != nil {
		t.Fatal("повторное удаление не должно давать ошибку")
	}
	if err := c.AddOutbound(`{"tag": "bad", "protocol": "nope"}`); err == nil {
		t.Fatal("ждали ошибку неизвестного протокола")
	}
}

// Живые TCP через два разных балансировщика с одним сервером и тот же
// исходящий напрямую. Начальная цель работает до первого вызова Use.
func TestSwitchClosesOnlyChangedRoute(t *testing.T) {
	a, b, skip := freePort(t), freePort(t), freePort(t)
	echo := echoServer(t)
	config := fmt.Sprintf(`{
        "log":{"loglevel":"none"},
        "inbounds":[
            {"tag":"one","listen":"127.0.0.1","port":%d,"protocol":"dokodemo-door","settings":{"address":"127.0.0.1","port":%d}},
            {"tag":"two","listen":"127.0.0.1","port":%d,"protocol":"dokodemo-door","settings":{"address":"127.0.0.1","port":%d}},
            {"tag":"skip","listen":"127.0.0.1","port":%d,"protocol":"dokodemo-door","settings":{"address":"127.0.0.1","port":%d}}
        ],
        "outbounds":[{"tag":"block","protocol":"blackhole"},{"tag":"s-a","protocol":"freedom"},
                     {"tag":"s-b","protocol":"freedom"},{"tag":"direct","protocol":"freedom"},
                     {"tag":"lo-r-a","protocol":"loopback","settings":{"inboundTag":"via-r-a"}}],
        "routing":{"balancers":[{"tag":"r-a","selector":["s-a"]},{"tag":"r-b","selector":["s-a"]}],
        "rules":[{"inboundTag":["one"],"outboundTag":"lo-r-a"},
                 {"inboundTag":["via-r-a"],"balancerTag":"r-a"},{"inboundTag":["two"],"balancerTag":"r-b"},
                 {"inboundTag":["skip"],"outboundTag":"direct"}]}
    }`, a, echo, b, echo, skip, echo)
	c := NewCore()
	if err := c.Start(config, 0); err != nil {
		t.Fatal(err)
	}
	defer c.Stop()
	original := c.inst
	open := func(port int) net.Conn {
		t.Helper()
		conn, r := dialEcho(t, port)
		if err := echoOnce(conn, r, "open"); err != nil {
			t.Fatal(err)
		}
		return conn
	}
	alive := func(conn net.Conn) {
		t.Helper()
		if err := echoOnce(conn, bufio.NewReader(conn), "alive"); err != nil {
			t.Fatal(err)
		}
	}
	closed := func(conn net.Conn) {
		t.Helper()
		conn.SetReadDeadline(time.Now().Add(2 * time.Second))
		if n, err := conn.Read(make([]byte, 1)); n != 0 || err == nil || os.IsTimeout(err) {
			t.Fatalf("соединение не закрылось: %v", err)
		}
	}
	change := func(target string) *Closure {
		t.Helper()
		report, err := c.SwitchTarget("r-a", target)
		if err != nil {
			t.Fatal(err)
		}
		if c.inst != original || c.Current("r-a") != target || c.Current("r-b") != "s-a" {
			t.Fatal("сменилось ядро или неверная цель")
		}
		return report
	}
	first, second, other, direct := open(a), open(a), open(b), open(skip)
	if change("s-a") != nil {
		t.Fatal("повторный выбор сервера попал в историю")
	}
	if c.Use("r-a", "missing") == nil {
		t.Fatal("приняли неверную цель")
	}
	alive(first)
	alive(second)
	report := change("s-b")
	closed(first)
	closed(second)
	requireClosure(t, report, 2)
	active := open(a)
	change("direct")
	closed(active)
	active = open(a)
	change("block")
	closed(active)
	conn, r := dialEcho(t, a)
	if echoOnce(conn, r, "blocked") == nil {
		t.Fatal("прошло через block")
	}
	change("direct")
	active = open(a)
	change("s-b")
	closed(active)
	open(a)
	alive(other)
	alive(direct)
	stopped, err := c.StopWithReport()
	if err != nil || stopped == nil {
		t.Fatalf("остановка: %v", err)
	}
	requireClosure(t, stopped.Report("r-a"), 1)
	requireClosure(t, stopped.Report("r-b"), 1)
}

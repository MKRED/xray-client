package xraycore

import "testing"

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

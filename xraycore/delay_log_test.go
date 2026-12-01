package xraycore

import (
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"

	"github.com/xtls/xray-core/common/log"
)

type countHandler struct{ n atomic.Int32 }

func (h *countHandler) Handle(log.Message) { h.n.Add(1) }

// Проверка пинга не должна подменять лог основного ядра: обработчик лога в Xray общий.
func TestMeasureDelayKeepsLog(t *testing.T) {
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, _ *http.Request) { w.WriteHeader(http.StatusNoContent) }))
	defer srv.Close()

	h := &countHandler{}
	log.RegisterHandler(h)
	cfg := `{"log": {"loglevel": "none"}, "outbounds": [{"tag": "proxy", "protocol": "freedom"}]}`
	if _, err := MeasureDelay(cfg, srv.URL); err != nil {
		t.Fatal(err)
	}
	before := h.n.Load()
	log.Record(&log.GeneralMessage{Severity: log.Severity_Warning, Content: "проверка"})
	if h.n.Load() == before {
		t.Fatal("после проверки пинга лог основного ядра пропал")
	}
}

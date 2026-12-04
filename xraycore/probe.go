package xraycore

import (
	"context"
	"errors"
	"fmt"
	"net"
	"net/http"
	"sync"
	"sync/atomic"
	"time"

	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/common/session"
	"github.com/xtls/xray-core/core"
)

// Проверки через работающее ядро, как в Windows-клиенте: пинг и тест скорости идут
// прямо через исходящий сервера в ядре VPN, без временного ядра на каждый сервер.
// Соединения открываются из процесса приложения, а приложение всегда исключено из
// туннеля (addDisallowedApplication или не в списке разрешённых), поэтому в TUN они
// не попадают. Трафик проверок вычитается из счётчиков (QueryTraffic), чтобы
// статистика и «идёт загрузка» не считали его трафиком человека.

// NoCore — результат проверки, когда работающего ядра или исходящего в нём нет:
// приложение проверяет сервер старым способом, через временное ядро.
const NoCore = -2

// probeBytes — трафик проверок по исходящему, ещё не вычтенный из счётчиков ядра.
type probeBytes struct{ up, down atomic.Int64 }

func (c *Core) probe(tag string) *probeBytes {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.probes == nil {
		c.probes = map[string]*probeBytes{}
	}
	p := c.probes[tag]
	if p == nil {
		p = new(probeBytes)
		c.probes[tag] = p
	}
	return p
}

// take вычитает из значения счётчика трафик проверок; остаток переносится на следующий опрос.
func take(n *atomic.Int64, v int64) int64 {
	for {
		p := n.Load()
		if p == 0 {
			return v
		}
		sub := min(p, v)
		if n.CompareAndSwap(p, p-sub) {
			return v - sub
		}
	}
}

type countedConn struct {
	net.Conn
	b *probeBytes
}

func (c countedConn) Read(p []byte) (int, error) {
	n, err := c.Conn.Read(p)
	c.b.down.Add(int64(n))
	return n, err
}

func (c countedConn) Write(p []byte) (int, error) {
	n, err := c.Conn.Write(p)
	c.b.up.Add(int64(n))
	return n, err
}

// via — транспорт, все соединения которого идут через исходящий tag экземпляра inst.
func (c *Core) via(inst *core.Instance, tag string) *http.Transport {
	b := c.probe(tag)
	return &http.Transport{
		TLSHandshakeTimeout: 6 * time.Second,
		DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
			dest, err := xnet.ParseDestination(network + ":" + addr)
			if err != nil {
				return nil, err
			}
			conn, err := core.Dial(session.SetForcedOutboundTagToContext(ctx, tag), inst, dest)
			if err != nil {
				return nil, err
			}
			return countedConn{conn, b}, nil
		},
	}
}

// StartProbe запускает ядро только с исходящими из config: без входов, TUN и своего лога.
// Так одно временное ядро проверяет сразу все серверы (Delay, Download по тегу), когда VPN выключен.
func (c *Core) StartProbe(config string) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	if c.inst != nil {
		return nil
	}
	inst, err := outboundsOnly(config)
	if err != nil {
		return err
	}
	if err := inst.Start(); err != nil {
		_ = inst.Close()
		return fmt.Errorf("запуск ядра: %w", err)
	}
	c.inst = inst
	return nil
}

// live — работающий экземпляр, если в нём есть исходящий tag.
func (c *Core) live(tag string) *core.Instance {
	inst, err := c.running()
	if err != nil || !hasHandler(inst, tag) {
		return nil
	}
	return inst
}

// stillRunning — ядро не остановили и не перезапустили, пока шла проверка.
func (c *Core) stillRunning(inst *core.Instance) bool {
	cur, err := c.running()
	return err == nil && cur == inst
}

// Delay — задержка в мс до url через исходящий tag работающего ядра: два запроса по одному
// соединению, берётся лучший (первый включает рукопожатие с сервером), как MeasureDelay.
// NoCore — ядро не запущено, в нём нет tag или его перезапустили во время проверки.
func (c *Core) Delay(tag, url string) (int64, error) {
	inst := c.live(tag)
	if inst == nil {
		return NoCore, nil
	}
	tr := c.via(inst, tag)
	defer tr.CloseIdleConnections()
	ctx, cancel := context.WithTimeout(context.Background(), delayTimeout)
	defer cancel()
	ms, err := measureWith(ctx, tr, url)
	if err != nil && !c.stillRunning(inst) {
		return NoCore, nil
	}
	return ms, err
}

// Progress получает ход загрузки раз в 250 мс; false — остановить загрузку.
type Progress interface {
	OnProgress(bytes int64, mbps float64) bool
}

// Download скачивает url через исходящий tag работающего ядра и возвращает Мбит/с.
// Время считается от первого байта; через limitMs после него загрузка обрывается и скорость
// считается по тому, что успело прийти. size — сколько байт отдаёт url (для порога «слишком мало»).
// NoCore — ядро не запущено, в нём нет tag или его перезапустили во время проверки.
func (c *Core) Download(tag, url string, size, limitMs int64, p Progress) (float64, error) {
	inst := c.live(tag)
	if inst == nil {
		return NoCore, nil
	}
	tr := c.via(inst, tag)
	tr.ResponseHeaderTimeout = 10 * time.Second
	defer tr.CloseIdleConnections()
	mbps, err := download(tr, url, size, time.Duration(limitMs)*time.Millisecond, p)
	if err != nil && !errors.Is(err, errCancelled) && !c.stillRunning(inst) {
		return NoCore, nil
	}
	return mbps, err
}

var errCancelled = errors.New("проверка остановлена")

func download(tr *http.Transport, url string, size int64, limit time.Duration, p Progress) (float64, error) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	var got atomic.Int64
	var started atomic.Int64 // UnixNano первого байта
	var cancelled atomic.Bool
	speed := func(now time.Time) float64 {
		s := started.Load()
		if s == 0 {
			return 0
		}
		return mbps(got.Load(), now.Sub(time.Unix(0, s)))
	}
	// Ход загрузки — по таймеру, а не по чтению: так остановка срабатывает и на зависшем сервере
	var wg sync.WaitGroup
	done := make(chan struct{})
	wg.Add(1)
	go func() {
		defer wg.Done()
		t := time.NewTicker(250 * time.Millisecond)
		defer t.Stop()
		for {
			select {
			case <-done:
				return
			case now := <-t.C:
				if p != nil && !p.OnProgress(got.Load(), speed(now)) {
					cancelled.Store(true)
					cancel()
					return
				}
			}
		}
	}()
	var stopOnce sync.Once
	stop := func() { stopOnce.Do(func() { close(done); wg.Wait() }) }
	defer stop()

	// Без ответа за 10 с после подключения сервер считается недоступным
	timeout := time.AfterFunc(10*time.Second+limit, cancel)
	defer timeout.Stop()

	req, err := http.NewRequestWithContext(ctx, http.MethodGet, url, nil)
	if err != nil {
		return 0, err
	}
	resp, err := (&http.Client{Transport: tr}).Do(req)
	if err != nil {
		if cancelled.Load() {
			return 0, errCancelled
		}
		return 0, err
	}
	defer resp.Body.Close()
	if resp.StatusCode/100 != 2 {
		return 0, fmt.Errorf("HTTP %d", resp.StatusCode)
	}
	buf := make([]byte, 64<<10)
	for {
		n, rerr := resp.Body.Read(buf)
		if n > 0 {
			if started.Load() == 0 {
				started.Store(time.Now().UnixNano())
				timeout.Stop()
				defer time.AfterFunc(limit, cancel).Stop()
			}
			got.Add(int64(n))
		}
		if rerr != nil {
			break
		}
	}
	if cancelled.Load() {
		return 0, errCancelled
	}
	stop()
	now := time.Now()
	if p != nil {
		p.OnProgress(got.Load(), speed(now))
	}
	if b := got.Load(); b < min(64<<10, size/2) {
		return 0, fmt.Errorf("скачано только %d Б", b)
	}
	return speed(now), nil
}

func mbps(b int64, d time.Duration) float64 {
	if d <= 0 {
		return 0
	}
	return float64(b) * 8 / 1e6 / d.Seconds()
}

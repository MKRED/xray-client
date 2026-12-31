package xraycore

import (
	"context"
	"fmt"
	"io"
	"net"
	"net/http"
	"strings"
	"time"

	"github.com/mkred/xray-client/xraycore/internal/profile"
	xnet "github.com/xtls/xray-core/common/net"
	"github.com/xtls/xray-core/core"
)

const (
	delayTimeout  = 12 * time.Second
	delayAttempts = 2
	defaultURL    = "https://www.google.com/generate_204"
)

// MeasureDelay — задержка в мс до url через исходящие из config (без входов).
// Берётся лучшая из двух попыток: первая включает установку соединения с сервером.
func MeasureDelay(config, url string) (int64, error) {
	inst, err := outboundsOnly(config)
	if err != nil {
		return -1, err
	}
	if err := inst.Start(); err != nil {
		return -1, fmt.Errorf("запуск ядра: %w", err)
	}
	defer inst.Close()

	ctx, cancel := context.WithTimeout(context.Background(), delayTimeout)
	defer cancel()
	return measure(ctx, inst, url)
}

// outboundsOnly — ядро только с исходящими из config: без входов (не занимает порты и TUN)
// и без своего лога.
func outboundsOnly(config string) (*core.Instance, error) {
	cfg, groups, err := profile.Decode(strings.NewReader(config))
	if err != nil {
		return nil, fmt.Errorf("конфиг: %w", err)
	}
	// Для проверки нужны только исходящие: без входов ядро не занимает порты и TUN
	cfg.Inbound = nil
	keep := cfg.App[:0]
	for _, a := range cfg.App {
		switch a.Type {
		// Без xray.app.log.Config: обработчик лога в Xray общий на процесс, и временное
		// ядро с «loglevel: none» выключало бы лог основного ядра до его перезапуска.
		case "xray.app.proxyman.OutboundConfig", "xray.app.dispatcher.Config":
			keep = append(keep, a)
		}
	}
	cfg.App = keep
	inst, err := profile.New(cfg, groups)
	if err != nil {
		return nil, fmt.Errorf("ядро: %w", err)
	}
	return inst, nil
}

func measure(ctx context.Context, inst *core.Instance, url string) (int64, error) {
	tr := &http.Transport{
		TLSHandshakeTimeout: 6 * time.Second,
		DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
			dest, err := xnet.ParseDestination(network + ":" + addr)
			if err != nil {
				return nil, err
			}
			return core.Dial(ctx, inst, dest)
		},
	}
	defer tr.CloseIdleConnections()
	return measureWith(ctx, tr, url)
}

// measureWith — лучшая из двух попыток по одному соединению транспорта tr.
func measureWith(ctx context.Context, tr *http.Transport, url string) (int64, error) {
	if url == "" {
		url = defaultURL
	}
	client := &http.Client{Transport: tr, Timeout: delayTimeout}

	best := int64(-1)
	var lastErr error
	for i := 0; i < delayAttempts && ctx.Err() == nil; i++ {
		ms, err := once(ctx, client, url)
		if err != nil {
			lastErr = err
			continue
		}
		if best < 0 || ms < best {
			best = ms
		}
	}
	if best < 0 {
		if lastErr == nil {
			lastErr = ctx.Err()
		}
		return -1, lastErr
	}
	return best, nil
}

func once(ctx context.Context, client *http.Client, url string) (int64, error) {
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, url, nil)
	if err != nil {
		return -1, err
	}
	start := time.Now()
	resp, err := client.Do(req)
	if err != nil {
		return -1, err
	}
	_, err = io.Copy(io.Discard, resp.Body)
	resp.Body.Close()
	if err != nil {
		return -1, err
	}
	if resp.StatusCode != http.StatusOK && resp.StatusCode != http.StatusNoContent {
		return -1, fmt.Errorf("ответ %s", resp.Status)
	}
	return time.Since(start).Milliseconds(), nil
}

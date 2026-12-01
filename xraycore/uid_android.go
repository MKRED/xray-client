//go:build android

package xraycore

import (
	"errors"
	"strconv"
	"sync"
	"time"

	xnet "github.com/xtls/xray-core/common/net"
)

// Одно соединение проверяется несколькими правилами подряд (по правилу на маршрут),
// а запрос к системе — вызов через JNI и binder. Ответ запоминается ненадолго.
const (
	uidCacheTTL  = 10 * time.Second
	uidCacheSize = 2048
)

type uidEntry struct {
	uid int32
	at  time.Time
}

var (
	uidMu    sync.Mutex
	uidCache = map[string]uidEntry{}
)

func setUidFinder(f UidFinder) {
	uidMu.Lock()
	uidCache = map[string]uidEntry{}
	uidMu.Unlock()
	if f == nil {
		xnet.RegisterAndroidProcessFinder(nil)
		return
	}
	xnet.RegisterAndroidProcessFinder(func(network, srcIP string, srcPort uint16, dstIP string, dstPort uint16) (int, string, string, error) {
		if dstIP == "" {
			return 0, "", "", errors.New("нет адреса назначения")
		}
		uid := cachedUid(f, network, srcIP, srcPort, dstIP, dstPort)
		if uid < 0 {
			// Так система отвечает на свои запросы (DNS и т. п.): это не ошибка, и ядро
			// не пишет её в лог. Соединение просто не подходит ни под один маршрут.
			return 0, "", "", xnet.ErrNotLocal
		}
		return 0, strconv.Itoa(int(uid)), "", nil
	})
}

func cachedUid(f UidFinder, network, srcIP string, srcPort uint16, dstIP string, dstPort uint16) int32 {
	key := network + " " + srcIP + ":" + strconv.Itoa(int(srcPort)) + " " + dstIP + ":" + strconv.Itoa(int(dstPort))
	now := time.Now()
	uidMu.Lock()
	if e, ok := uidCache[key]; ok && now.Sub(e.at) < uidCacheTTL {
		uidMu.Unlock()
		return e.uid
	}
	uidMu.Unlock()

	uid := askUid(f, network, srcIP, srcPort, dstIP, dstPort)

	uidMu.Lock()
	if len(uidCache) >= uidCacheSize {
		for k, e := range uidCache {
			if now.Sub(e.at) >= uidCacheTTL {
				delete(uidCache, k)
			}
		}
		if len(uidCache) >= uidCacheSize {
			uidCache = map[string]uidEntry{}
		}
	}
	uidCache[key] = uidEntry{uid, now}
	uidMu.Unlock()
	return uid
}

// askUid — вопрос к приложению. Ошибка в его коде не должна ронять ядро.
func askUid(f UidFinder, network, srcIP string, srcPort uint16, dstIP string, dstPort uint16) (uid int32) {
	defer func() {
		if r := recover(); r != nil {
			uid = -1
		}
	}()
	return f.FindUid(network, srcIP, int32(srcPort), dstIP, int32(dstPort))
}

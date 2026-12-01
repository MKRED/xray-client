package xraycore

// UidFinder — приложение Android по соединению. Реализуется в Kotlin через
// ConnectivityManager.getConnectionOwnerUid (Android 10+): для VPN-приложения
// система отвечает, какой uid открыл соединение через туннель.
type UidFinder interface {
	// FindUid возвращает uid приложения или -1, если его не удалось определить.
	FindUid(network, srcIP string, srcPort int32, dstIP string, dstPort int32) int32
}

// SetUidFinder включает правила маршрутизации по приложениям: правило
// {"process": ["10123"]} срабатывает для соединений приложения с uid 10123.
// nil выключает определение. Вызывать до запуска ядра.
func SetUidFinder(f UidFinder) { setUidFinder(f) }

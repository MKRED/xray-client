//go:build !android

package xraycore

// Вне Android определение приложения по соединению не нужно (тесты на ПК).
func setUidFinder(UidFinder) {}

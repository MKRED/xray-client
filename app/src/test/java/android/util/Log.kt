package android.util

/** В локальных JVM-тестах нет logcat. Остальные вызовы Android SDK по-прежнему бросают исключения. */
@Suppress("UNUSED_PARAMETER")
object Log {
    @JvmStatic fun d(tag: String, msg: String) = 0
    @JvmStatic fun i(tag: String, msg: String) = 0
    @JvmStatic fun w(tag: String, msg: String, error: Throwable?) = 0
    @JvmStatic fun e(tag: String, msg: String, error: Throwable?) = 0
}

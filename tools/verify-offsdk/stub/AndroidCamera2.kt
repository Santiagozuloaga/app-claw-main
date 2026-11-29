package android.hardware.camera2

class CameraManager {
    var cameraIdList: Array<String> = emptyArray()
    private val characteristics = mutableMapOf<String, CameraCharacteristics>()
    var failSetTorchMode: Boolean = false

    fun getCameraCharacteristics(cameraId: String): CameraCharacteristics =
        characteristics.getOrPut(cameraId) { CameraCharacteristics() }

    fun setTorchMode(cameraId: String, enabled: Boolean) {
        if (failSetTorchMode) throw SecurityException("linterna denegada por el arnés")
    }
}

class CameraCharacteristics {
    private val values = mutableMapOf<Key<*>, Any?>()

    fun <T> put(key: Key<T>, value: T) {
        values[key] = value
    }

    @Suppress("UNCHECKED_CAST")
    fun <T> get(key: Key<T>): T? = values[key] as? T

    class Key<T>

    companion object {
        val FLASH_INFO_AVAILABLE = Key<Boolean>()
    }
}

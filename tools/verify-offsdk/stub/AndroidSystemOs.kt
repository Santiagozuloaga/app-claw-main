package android.system

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

object Os {
    @Volatile
    var failNextRename = false

    @Volatile
    var beforeRename: (() -> Unit)? = null

    @JvmStatic
    fun rename(oldPath: String, newPath: String) {
        beforeRename?.invoke()
        if (failNextRename) {
            failNextRename = false
            throw IOException("rename simulado fallido")
        }
        Files.move(
            File(oldPath).toPath(),
            File(newPath).toPath(),
            StandardCopyOption.REPLACE_EXISTING
        )
    }
}

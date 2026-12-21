package ai.walnut.app.sandbox

import java.io.Closeable
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel

/** File metadata from fstat/lstat. */
data class FdStat(val kind: Kind, val nlink: Long, val size: Long, val dev: Long, val ino: Long) {
    enum class Kind { FILE, DIR, LINK, OTHER }
}

/** Open descriptor verified via handle (on Android via `/proc/self/fd/N`). */
interface OpenFd : Closeable {
    fun realPath(): String
    fun stat(): FdStat
    fun channel(): FileChannel
    fun truncate(size: Long)
}

enum class OpenHow { READ, CREATE_NEW, WRITE, APPEND }

class FdSysException(val kind: Kind, cause: Throwable? = null) : IOException(kind.name, cause) {
    enum class Kind { NOT_FOUND, EXISTS, LINK, NOT_DIR, NOT_FILE }
}

/** Low-level fd-anchored filesystem operations used by [WorkspaceFileGate]. */
interface FdSys {
    fun openRoot(path: File): OpenFd
    fun openDir(dir: OpenFd, name: String, create: Boolean): OpenFd
    fun openFile(dir: OpenFd, name: String, how: OpenHow): OpenFd
    fun lstat(dir: OpenFd, name: String): FdStat?
    fun readlink(dir: OpenFd, name: String): String?
    fun list(dir: OpenFd): List<String>
    fun remove(dir: OpenFd, name: String)
    fun rename(dir: OpenFd, from: String, to: String)
    fun symlink(dir: OpenFd, name: String, target: String)
    fun chmod(fd: OpenFd, mode: Int)
    fun chmodAt(dir: OpenFd, name: String, mode: Int)
}

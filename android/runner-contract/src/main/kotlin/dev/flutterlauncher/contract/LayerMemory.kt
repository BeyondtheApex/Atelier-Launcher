package dev.flutterlauncher.contract

internal object LayerMemory {
    val available = runCatching { System.loadLibrary("launcher_layer") }.isSuccess
    external fun attach(id: Long, fd: Int, bytes: Int, capacity: Int, epoch: Long): Int
    external fun detach(id: Long)
}

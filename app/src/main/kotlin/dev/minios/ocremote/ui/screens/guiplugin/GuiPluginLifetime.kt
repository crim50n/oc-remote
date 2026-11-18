package dev.minios.ocremote.ui.screens.guiplugin

/** Main-thread ownership, independent of Compose frames and Android objects. */
internal class GuiPluginLifetime(initialForeground: Boolean) {
    var foreground: Boolean = initialForeground
        private set
    var generation: Long = 0
        private set
    private var destroyed = false
    private var current: Instance? = null

    fun start() {
        if (!destroyed) foreground = true
    }

    fun stop() {
        if (!foreground) return
        foreground = false
        invalidate()
    }

    /** Retire before teardown: callbacks fired during cleanup already see a dead instance. */
    fun invalidate() {
        generation++
        val previous = current
        current = null
        previous?.release()
    }

    fun destroy() {
        if (destroyed) return
        destroyed = true
        foreground = false
        invalidate()
    }

    fun createInstance(expectedGeneration: Long): Instance {
        val instance = Instance(expectedGeneration)
        if (!destroyed && foreground && expectedGeneration == generation) {
            current?.release()
            current = instance
        }
        return instance
    }

    inner class Instance internal constructor(private val epoch: Long) {
        private var released = false
        private var bound = false
        private var teardown: (() -> Unit)? = null
        val isAlive: Boolean
            get() = !released && !destroyed && foreground && epoch == generation && current === this

        /** A delayed factory cannot attach a resource to a retired generation. */
        fun bind(cleanup: () -> Unit) {
            check(!bound)
            bound = true
            if (isAlive) teardown = cleanup else cleanup()
        }

        fun release() {
            if (released) return
            released = true
            if (current === this) current = null
            val cleanup = teardown
            teardown = null
            cleanup?.invoke()
        }
    }
}

package dev.minios.ocremote.ui.screens.guiplugin

import org.junit.Assert.*
import org.junit.Test

class GuiPluginLifetimeTest {
    @Test fun `stop start without a render immediately tears down and requires a new generation`() {
        val lifetime = GuiPluginLifetime(initialForeground = true)
        val oldGeneration = lifetime.generation
        val old = lifetime.createInstance(oldGeneration)
        var teardownCount = 0
        old.bind {
            assertFalse(old.isAlive)
            assertNotEquals(oldGeneration, lifetime.generation)
            teardownCount++
        }
        val lateCallback = { old.isAlive }
        assertTrue(lateCallback())
        lifetime.stop()
        assertEquals(1, teardownCount) // No recomposition, queued frame, Android object or scheduler involved.
        assertFalse(lateCallback())
        lifetime.start()
        assertTrue(lifetime.foreground)
        assertFalse(lateCallback())
        val fresh = lifetime.createInstance(lifetime.generation)
        assertTrue(fresh.isAlive)
        old.release() // The old AndroidView's eventual onRelease cannot dispose the replacement.
        lifetime.stop()
        lifetime.stop()
        assertEquals(1, teardownCount)
        assertFalse(fresh.isAlive)
    }

    @Test fun `stale factory binding after stop start destroys its resource immediately`() {
        val lifetime = GuiPluginLifetime(initialForeground = true)
        val epoch = lifetime.generation
        val old = lifetime.createInstance(epoch)
        lifetime.stop()
        lifetime.start()
        var retiredBindings = 0
        old.bind { retiredBindings++ }
        val staleFactory = lifetime.createInstance(epoch)
        staleFactory.bind { retiredBindings++ }
        assertEquals(2, retiredBindings)
        assertFalse(old.isAlive)
        assertFalse(staleFactory.isAlive)
        val current = lifetime.createInstance(lifetime.generation)
        old.release()
        staleFactory.release()
        assertTrue(current.isAlive)
        assertEquals(2, retiredBindings)
    }

    @Test fun `reload disable and delayed release clean up each instance once`() {
        val lifetime = GuiPluginLifetime(initialForeground = true)
        var releases = 0
        val first = lifetime.createInstance(lifetime.generation)
        first.bind { releases++ }
        lifetime.invalidate()
        assertEquals(1, releases)
        val second = lifetime.createInstance(lifetime.generation)
        second.bind { releases++ }
        first.release()
        assertTrue(second.isAlive)
        lifetime.invalidate()
        second.release()
        assertEquals(2, releases)
        assertFalse(first.isAlive)
        assertFalse(second.isAlive)
    }

    @Test fun `destroy is terminal and teardown is idempotent even for a later bind`() {
        val lifetime = GuiPluginLifetime(initialForeground = true)
        val instance = lifetime.createInstance(lifetime.generation)
        var releases = 0
        instance.bind { assertFalse(instance.isAlive); releases++ }
        lifetime.destroy()
        lifetime.destroy()
        instance.release()
        lifetime.start()
        assertFalse(lifetime.foreground)
        val rejected = lifetime.createInstance(lifetime.generation)
        rejected.bind { releases++ }
        rejected.release()
        assertFalse(rejected.isAlive)
        assertEquals(2, releases)
    }
}

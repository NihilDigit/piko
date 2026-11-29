package dev.piko.ui.workbench

import java.util.concurrent.Executors
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.MainCoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.internal.MainDispatcherFactory

@OptIn(InternalCoroutinesApi::class)
class TestMainDispatcherFactory : MainDispatcherFactory {
    override val loadPriority: Int = 0

    override fun createDispatcher(allFactories: List<MainDispatcherFactory>): MainCoroutineDispatcher =
        TestMainDispatcher(immediateMode = false)
}

private class TestMainDispatcher(private val immediateMode: Boolean) : MainCoroutineDispatcher() {
    override val immediate: MainCoroutineDispatcher by lazy {
        if (immediateMode) this else TestMainDispatcher(immediateMode = true)
    }

    override fun isDispatchNeeded(context: CoroutineContext): Boolean =
        !immediateMode || Thread.currentThread() !== mainThread

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        executor.execute(block)
    }

    private companion object {
        @Volatile
        var mainThread: Thread? = null

        val executor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "piko-ui-core-test-main").apply {
                isDaemon = true
                mainThread = this
            }
        }
    }
}

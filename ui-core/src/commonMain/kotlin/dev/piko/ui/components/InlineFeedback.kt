package dev.piko.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 按钮或操作项的瞬时就地确认状态（例如复制后图标短时切为对勾、清除后文案短时切为「已清除」），
 * 替代不必要的 Snackbar 弹窗打扰。
 */
@Stable
class TransientFlag internal constructor(
    private val scope: CoroutineScope,
    private val durationMillis: Long,
) {
    var active by mutableStateOf(false)
        private set

    private var resetJob: Job? = null

    fun trigger() {
        resetJob?.cancel()
        active = true
        resetJob = scope.launch {
            delay(durationMillis)
            active = false
        }
    }
}

@Composable
fun rememberTransientFlag(durationMillis: Long = 1_500L): TransientFlag {
    val scope = rememberCoroutineScope()
    return remember(scope, durationMillis) { TransientFlag(scope, durationMillis) }
}

/**
 * 列表或多项按钮场景的瞬时就地确认状态：同一时刻仅高亮最近触发的一项，到期自动复原。
 */
@Stable
class TransientKeyFlag<K> internal constructor(
    private val scope: CoroutineScope,
    private val durationMillis: Long,
) {
    var activeKey by mutableStateOf<K?>(null)
        private set

    private var resetJob: Job? = null

    fun isActive(key: K): Boolean = activeKey == key

    fun trigger(key: K) {
        resetJob?.cancel()
        activeKey = key
        resetJob = scope.launch {
            delay(durationMillis)
            if (activeKey == key) activeKey = null
        }
    }
}

@Composable
fun <K> rememberTransientKeyFlag(durationMillis: Long = 1_500L): TransientKeyFlag<K> {
    val scope = rememberCoroutineScope()
    return remember(scope, durationMillis) { TransientKeyFlag(scope, durationMillis) }
}

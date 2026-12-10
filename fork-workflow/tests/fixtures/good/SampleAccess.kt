/*
 * 测试用样例：符合 Fork 规范的 Kotlin 文件。
 *
 * 只用于 fork-workflow/tests 的自测，不参与编译。
 */
package dev.piko.fork.sample

/** 样例访问器，演示注释与结构要求。 */
class SampleAccess {

    /**
     * 返回指定条目的名称；条目不存在时返回空字符串。
     *
     * @param id 条目标识，调用方保证非空。
     */
    fun nameOf(id: String): String {
        if (id.isEmpty()) return ""
        val trimmed = id.trim()
        return if (trimmed.isEmpty()) "" else trimmed
    }

    /**
     * 按层级查找条目，最多查找三层。
     *
     * @param segments 路径片段，空表示根目录。
     */
    fun find(segments: List<String>): String {
        var current = ""
        for (segment in segments.take(3)) {
            if (segment.isBlank()) continue
            current = if (current.isEmpty()) segment else "$current/$segment"
        }
        return current
    }
}

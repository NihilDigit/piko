package dev.piko.fork.sample

// 测试用反例：缺文件头中文注释、五层嵌套、TODO、!!、println、空 catch
class BadAccess {

    fun load(ids: List<String>, flag: Boolean): String {
        if (ids.isNotEmpty()) {
            if (flag) {
                if (ids.size > 1) {
                    if (ids[0].isNotEmpty()) {
                        if (ids[0].length > 2) {
                            TODO("待实现")
                        }
                    }
                }
            }
        }
        println("debug")
        try {
            return ids.first().trim()
        } catch (e: Exception) {
        }
        val first: String? = ids.firstOrNull()
        return first!!.trim()
    }
}

package cn.xingyeji.cn.xingyeji.vmp.vm

class VmProgram(val words: ArrayList<Int>) {
    init {
        require(words.count() > 0 && words.count() % 2 == 0) { "wordsCount must be a positive even number" }
    }

    fun open() = this.words
}
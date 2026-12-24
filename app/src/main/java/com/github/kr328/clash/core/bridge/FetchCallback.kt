package com.github.kr328.clash.core.bridge

interface FetchCallback {
    fun report(statusJson: String)
    fun complete(error: String?)
}

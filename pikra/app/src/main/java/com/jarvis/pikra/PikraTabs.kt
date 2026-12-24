package com.jarvis.pikra

import android.view.View

/** 하단 탭 하나. [view]는 탭 화면, [refresh]는 1초 주기 갱신. */
interface PikraTab {
    val view: View
    fun refresh()
}

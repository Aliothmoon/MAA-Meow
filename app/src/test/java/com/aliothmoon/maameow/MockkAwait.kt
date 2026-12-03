package com.aliothmoon.maameow

import io.mockk.MockKVerificationScope
import io.mockk.coVerify

/**
 * 异步调用恰好发生 [exactly] 次
 * coVerify(timeout, exactly) 要把整个 timeout 等满才能证明没有多余调用；这里先等到第 [exactly] 次，再留 [settleMs] 看有没有多出来的
 */
fun coVerifyEventually(
    exactly: Int,
    timeoutMs: Long = 5_000,
    settleMs: Long = 200,
    block: suspend MockKVerificationScope.() -> Unit,
) {
    require(exactly >= 1) { "exactly = 0 第一步直接通过，只剩 settleMs 的窗口，验证不调用请自己控制等待" }
    coVerify(timeout = timeoutMs, atLeast = exactly, verifyBlock = block)
    Thread.sleep(settleMs)
    coVerify(exactly = exactly, verifyBlock = block)
}

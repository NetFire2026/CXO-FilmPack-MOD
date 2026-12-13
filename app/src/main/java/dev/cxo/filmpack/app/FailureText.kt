package dev.cxo.filmpack.app

/** Text for a failure caught at a worker boundary. An OutOfMemoryError means
 *  the frame was too large for the device right now; its own message is an
 *  allocation dump, so the user gets a sentence that says what to do instead. */
internal fun failureText(failure: Throwable, fallback: String): String =
    if (failure is OutOfMemoryError) "内存不足，请关闭其它应用后重试"
    else failure.message?.takeIf { it.isNotBlank() } ?: fallback

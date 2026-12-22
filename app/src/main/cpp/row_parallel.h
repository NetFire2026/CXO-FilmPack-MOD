// Row-band parallelism for pure per-element passes (B-3).
//
// The passes that use this helper (white-balance normalisation, sRGB table
// lookup) are element-wise functions of independent samples, so splitting the
// rows across worker threads produces bit-identical output to the serial loop.
// Threads are created per call and joined before returning; callers must not
// touch JNI or the cancellation probe from inside `fn` (JNIEnv is per-thread).
#pragma once

#include <algorithm>
#include <exception>
#include <mutex>
#include <thread>
#include <vector>

namespace cxo_parallel {

// Runs fn(beginRow, endRow) over a partition of [0, rows). Falls back to a
// single serial call for small inputs, where thread startup would dominate.
// An exception thrown in a worker is captured and rethrown on the calling
// thread after all workers have joined (a dng_exception from a worker must
// reach the JNI frame, where it is translated; letting it escape a
// std::thread would terminate the process).
template <typename Fn>
void forRows(int rows, Fn &&fn) {
    if (rows <= 0) return;
    constexpr int kMinRowsForThreads = 64;
    const unsigned hardware = std::thread::hardware_concurrency();
    int workers = static_cast<int>(std::min<unsigned>(hardware ? hardware : 1u, 8u));
    workers = std::min(workers, rows);
    if (workers <= 1 || rows < kMinRowsForThreads) {
        fn(0, rows);
        return;
    }
    std::vector<std::thread> threads;
    threads.reserve(static_cast<size_t>(workers - 1));
    std::exception_ptr failure;
    std::mutex failureMutex;
    const auto guarded = [&](int begin, int end) {
        try {
            fn(begin, end);
        } catch (...) {
            std::lock_guard<std::mutex> lock(failureMutex);
            if (!failure) failure = std::current_exception();
        }
    };
    const int perWorker = (rows + workers - 1) / workers;
    for (int w = 1; w < workers; ++w) {
        const int begin = w * perWorker;
        if (begin >= rows) break;
        const int end = std::min(rows, begin + perWorker);
        threads.emplace_back([begin, end, &guarded] { guarded(begin, end); });
    }
    const int firstEnd = std::min(rows, perWorker);
    guarded(0, firstEnd);
    for (auto &thread : threads) thread.join();
    if (failure) std::rethrow_exception(failure);
}

}  // namespace cxo_parallel

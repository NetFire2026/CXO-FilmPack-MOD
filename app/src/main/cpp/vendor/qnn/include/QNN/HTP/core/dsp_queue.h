// ==============================================================================
//
// Copyright (c) Qualcomm Technologies, Inc. and/or its subsidiaries.
// SPDX-License-Identifier: BSD-3-Clause-Clear
//
// ==============================================================================

#pragma once

#include <atomic>
#include <cstdio>
#include <cstring>
#include <inttypes.h>
#include <functional>
#include <utility>

#include "throw_error.h"

// LCOV_EXCL_START [SAFTYSWCCB-1735]
//
// We can convert tests to coverage once the feature is added
//

// DSP buffer information.
struct BufItem {
    uint32_t fd = 0;
    void *ptr = nullptr;

    bool valid() const { return fd > 0; }
};

#if (defined(ANDROID) || defined(__hexagon__)) &&                                                                      \
        __has_include(<dspqueue.h>) && __has_include(<AEEStdErr.h>) && !defined(USE_OS_H2)
// Use the real dspqueue SDK when the headers are actually available AND
// we are on a platform that supports it (Hexagon QURT or Android/QCLinux host
// with the SDK linked).

#include <AEEStdErr.h>
#include <dspqueue.h>
#include <remote.h>
#if __has_include(<remote_work.h>)
#include <remote_work.h>
#pragma weak remote_work_control
#define HEXNN_HAS_REMOTE_WORK 1
#endif

// For on-device runs (meaning Android on the host side and Hexagon/QuRT on the NSP side), use the
// DSP packet queue from the Hexagon SDK.

#pragma weak remote_session_control
#pragma weak dspqueue_create
#pragma weak dspqueue_export
#ifdef HEXNN_HAS_REMOTE_WORK
#pragma weak dspqueue_request
#endif

namespace hnnx {

// Free functions take void* so callers need no <dspqueue.h> include or casts.
// set_queue_app_id errors are silently ignored — no active NPU session is not fatal.
// Only available when remote_work.h is present (same SDK version that adds DSPQUEUE_SET_APPID).
inline void set_queue_app_id([[maybe_unused]] void *q, [[maybe_unused]] uint32_t app_id)
{
#ifdef HEXNN_HAS_REMOTE_WORK
    if (!static_cast<bool>(&dspqueue_request)) return;
    dspqueue_request_payload req{};
    req.id = DSPQUEUE_SET_APPID;
    req.set_appid.queue = static_cast<dspqueue_t>(q);
    req.set_appid.appid = app_id;
    dspqueue_request(&req);
#endif
}

#ifdef HEXNN_HAS_REMOTE_WORK
inline void notify_dspqueue_impl(void *q, decltype(remote_work_status_update{}.status) status)
{
    if (!static_cast<bool>(&remote_work_control)) return;
    remote_work_status_update upd{};
    upd.type = REMOTE_WORK_TYPE_DSPQUEUE;
    upd.status = status;
    dspqueue_t dq = static_cast<dspqueue_t>(q);
    upd.handle = &dq;
    remote_work_control(REMOTE_WORK_NOTIFY_STATUS, &upd, sizeof(upd));
}
#endif

inline void notify_dspqueue_start([[maybe_unused]] void *q)
{
#ifdef HEXNN_HAS_REMOTE_WORK
    notify_dspqueue_impl(q, REMOTE_WORK_STATUS_START);
#endif
}

inline void notify_dspqueue_end([[maybe_unused]] void *q)
{
#ifdef HEXNN_HAS_REMOTE_WORK
    notify_dspqueue_impl(q, REMOTE_WORK_STATUS_END);
#endif
}

} // namespace hnnx

// Pretty simplistic wrapper around the DSP async queues.  This just handles an arbitrary data type
// and a single buffer in either direction.
template <typename T> class DspQueue {
  public:
    using value_type = T;
    static_assert(sizeof(value_type) > 0, "DspQueue message type must not be empty");
    struct data_type {
        value_type val{};
        BufItem bufitem;
        size_t msg_len = sizeof(value_type);
    };
    using cb_type = std::function<void(const data_type &)>;
    using this_type = DspQueue<value_type>;

    // Creates a queue.  Uses dspqueue_request (newer SDK) when available, otherwise
    // falls back to dspqueue_create/dspqueue_export for older devices.
    DspQueue(int domain_id, uint32_t req_queue_size, uint32_t resp_queue_size, cb_type callback = cb_type{})
        : m_cb(callback)
    {
        int actual_req_size = static_cast<int>(get_queue_size(sizeof(value_type), req_queue_size));
        int actual_resp_size = static_cast<int>(get_queue_size(sizeof(value_type), resp_queue_size));

#ifdef HEXNN_HAS_REMOTE_WORK
        if (static_cast<bool>(&dspqueue_request)) {
            uint32_t eff_domain_id = static_cast<uint32_t>(domain_id);
            fastrpc_context_create domain_info{};
            domain_info.effec_domain_ids = &eff_domain_id;
            domain_info.num_domain_ids = 1;
            int err = remote_session_control(FASTRPC_CONTEXT_CREATE, &domain_info, sizeof(domain_info));
            if (err || !domain_info.ctx) {
                throw_error("FASTRPC_CONTEXT_CREATE failed: 0x%08x", err);
            }
            m_context_id = domain_info.ctx;

            dspqueue_request_payload req{};
            req.id = DSPQUEUE_CREATE;
            req.create.ctx = m_context_id;
            req.create.flags = 0;
            req.create.req_queue_size = static_cast<uint32_t>(actual_req_size);
            req.create.resp_queue_size = static_cast<uint32_t>(actual_resp_size);
            req.create.packet_callback = callback ? mdq_callback_internal : nullptr;
            req.create.error_callback = mdq_error_callback_fatal;
            req.create.callback_context = this;
            req.create.ids = &m_q_id;
            req.create.num_ids = 1;
            req.create.priority = 0;

            err = dspqueue_request(&req);
            if (err != 0) {
                throw_error("dspqueue_request DSPQUEUE_CREATE failed: 0x%08x", err);
            }
            m_q = req.create.queue;
        } else
#endif
        {
            // Legacy path for older devices that lack dspqueue_request.
            int err = dspqueue_create(domain_id, 0, actual_req_size, actual_resp_size,
                                      callback ? callback_internal : nullptr, error_callback_fatal, this, &m_q);
            if (err != 0) {
                throw_error("dspqueue_create failed: 0x%08x", err);
            }
            err = dspqueue_export(m_q, &m_q_id);
            if (err != 0) {
                throw_error("dspqueue_export failed: 0x%08x", err);
            }
        }
    }

    // This imports a queue.  Use this on the skel (NSP) side.
    // packet_callback_internal is registered so the SDK signals the dsp on each
    // incoming packet; it increments the local m_packet_count without consuming
    // the message. All reads use recv_noblock() busy loops — blocking dspqueue_read()
    // is incompatible with a registered callback.
    explicit DspQueue(uint64_t q_id) : m_q_id(q_id)
    {
        int err = dspqueue_import(m_q_id, packet_callback_internal, error_callback_fatal, this, &m_q);
        if (err != 0) {
            throw_error("dspqueue_import failed: 0x%08x", err);
        }
    }

    ~DspQueue()
    {
        dspqueue_close(m_q);
#ifdef HEXNN_HAS_REMOTE_WORK
        if (m_context_id) {
            fastrpc_context_destroy destroy_req{};
            destroy_req.ctx = m_context_id;
            remote_session_control(FASTRPC_CONTEXT_DESTROY, &destroy_req, sizeof(destroy_req));
        }
#endif
    }

    DspQueue(const DspQueue &) = delete;
    DspQueue &operator=(const DspQueue &) = delete;
    DspQueue(DspQueue &&) = delete;
    DspQueue &operator=(DspQueue &&) = delete;

    uint64_t queue_id() const { return m_q_id; };
    void *handle() const { return static_cast<void *>(m_q); }

    void set_app_id([[maybe_unused]] uint32_t app_id)
    {
#ifdef HEXNN_HAS_REMOTE_WORK
        if (!static_cast<bool>(&dspqueue_request)) return;
        dspqueue_request_payload req{};
        req.id = DSPQUEUE_SET_APPID;
        req.set_appid.queue = m_q;
        req.set_appid.appid = app_id;
        dspqueue_request(&req);
#endif
    }

    void notify_start() { hnnx::notify_dspqueue_start(static_cast<void *>(m_q)); }
    void notify_end() { hnnx::notify_dspqueue_end(static_cast<void *>(m_q)); }

    // local packet arrival counter — incremented by the dspqueue packet_callback.
    uint64_t packet_count() const { return m_packet_count.load(std::memory_order_relaxed); }

    void send(const value_type &v) { send(v, BufItem{}); }

    // Performs a blocking write.
    void send(const value_type &v, const BufItem &buf)
    {
        struct dspqueue_buffer dsp_buf;
        uint32_t num_bufs;
        if (buf.valid()) {
            num_bufs = 1;
            memset(&dsp_buf, 0, sizeof(struct dspqueue_buffer));
            dsp_buf.fd = buf.fd;
            dsp_buf.flags = (DSPQUEUE_BUFFER_FLAG_REF | // Take a reference
                             DSPQUEUE_BUFFER_FLAG_FLUSH_SENDER | // Flush CPU
                             DSPQUEUE_BUFFER_FLAG_INVALIDATE_RECIPIENT); // Invalidate DSP
        } else {
            num_bufs = 0;
        }

        int err = dspqueue_write(m_q, 0, num_bufs, &dsp_buf, sizeof(value_type), (const uint8_t *)&v,
                                 DSPQUEUE_TIMEOUT_NONE);
        if (err != 0) {
            throw_error("dspqueue_write failed: 0x%08x", err);
        }
    }

    // Send a message of a sub-type smaller than value_type (variable-size support).
    // Only sizeof(SubT) bytes are written to the shared-memory ring buffer.
    template <typename SubT> void send_as(const SubT &v)
    {
        static_assert(sizeof(SubT) <= sizeof(value_type), "SubT exceeds max queue element size");
        int err = dspqueue_write(m_q, 0, 0, nullptr, sizeof(SubT), (const uint8_t *)&v, DSPQUEUE_TIMEOUT_NONE);
        if (err != 0) {
            throw_error("dspqueue_write (send_as) failed: 0x%08x", err);
        }
    }

    // Send a variable-size message. Only `len` bytes of `data` are written.
    void send_n(const void *data, size_t len)
    {
        int err = dspqueue_write(m_q, 0, 0, nullptr, len, (const uint8_t *)data, DSPQUEUE_TIMEOUT_NONE);
        if (err != 0) {
            throw_error("dspqueue_write (send_n) failed: 0x%08x", err);
        }
    }

    // Perform a blocking read of the queue. Returns the value and buffer info, if relevant (file
    // descriptor and pointer).
    data_type recv()
    {
        data_type d{};
        uint32_t flags;
        uint32_t num_bufs;
        uint32_t msg_len;
        struct dspqueue_buffer dsp_buf;

        int err = dspqueue_read(m_q, &flags, 1, &num_bufs, &dsp_buf, sizeof(value_type), &msg_len, (uint8_t *)&d.val,
                                DSPQUEUE_TIMEOUT_NONE);
        if (err != 0) {
            throw_error("dspqueue_read failed: 0x%08x", err);
        }
        if (msg_len > sizeof(value_type)) {
            throw_error("dspqueue_read: msg too large (%" PRIu32 " > %zu)", msg_len, sizeof(value_type));
        }
        d.msg_len = msg_len;
        if (num_bufs > 0) {
            d.bufitem = BufItem{dsp_buf.fd, dsp_buf.ptr};
        }
        return d;
    }

    bool recv_noblock(data_type &data)
    {
        uint32_t flags;
        uint32_t num_bufs;
        uint32_t msg_len;
        struct dspqueue_buffer dsp_buf;

        int err = dspqueue_read_noblock(m_q, &flags, 1, &num_bufs, &dsp_buf, sizeof(value_type), &msg_len,
                                        (uint8_t *)&data.val);
        if (err == AEE_EWOULDBLOCK) {
            return false;
        }
        if (err != 0) {
            throw_error("dspqueue_read_noblock failed: 0x%08x", err);
        }
        if (msg_len > sizeof(value_type)) {
            throw_error("dspqueue_read_noblock: msg too large (%" PRIu32 " > %zu)", msg_len, sizeof(value_type));
        }
        data.msg_len = msg_len;
        if (num_bufs > 0) {
            data.bufitem = BufItem{dsp_buf.fd, dsp_buf.ptr};
        }
        return true;
    }

  protected:
    static constexpr size_t Alignment = 8;

    // Get the size of the request or response queue (in bytes) based upon the element size.  We add
    // in some overhead (a 1.5x factor) and space for one buffer along with each message element.
    // We also have to round up to the nearest 8 bytes.
    static size_t get_queue_size(size_t elm_size, unsigned qsize)
    {
        size_t sz = static_cast<size_t>((elm_size + sizeof(dspqueue_buffer)) * qsize * 1.5f);
        if (sz % Alignment) {
            sz += (Alignment - (sz % Alignment));
        }
        return sz;
    }

    static void callback_internal(dspqueue_t queue, int err, void *ctx)
    {
        this_type *self = reinterpret_cast<this_type *>(ctx);
        this_type::data_type data;

        while (true) {
            if (!self->recv_noblock(data)) {
                break;
            }
            self->m_cb(data);
        }
    }

    static void packet_callback_internal(dspqueue_t, AEEResult, void *ctx)
    {
        reinterpret_cast<this_type *>(ctx)->m_packet_count.fetch_add(1, std::memory_order_relaxed);
    }

#ifdef HEXNN_HAS_REMOTE_WORK
    static void mdq_callback_internal(dspqueue_t queue, AEEResult err, void *ctx, int /*logical_id*/,
                                      int /*effec_domain_id*/)
    {
        packet_callback_internal(queue, err, ctx);
        callback_internal(queue, err, ctx);
    }

    static void mdq_error_callback_fatal(dspqueue_t queue, AEEResult error, void *context, int /*logical_id*/,
                                         int /*effec_domain_id*/)
    {
        error_callback_fatal(queue, error, context);
    }
#endif // HEXNN_HAS_REMOTE_WORK

    static void error_callback_fatal(dspqueue_t queue, AEEResult error, void *context)
    {
        throw_error("ERROR 0x%x: for queue %pK\n", error, (void *)queue);
    }

    dspqueue_t get_raw_handle() const { return m_q; }

    uint64_t m_q_id;
    dspqueue_t m_q;
    cb_type m_cb;
    std::atomic<uint64_t> m_packet_count{0};
#ifdef HEXNN_HAS_REMOTE_WORK
    uint64_t m_context_id = 0;
#endif
};

#define HAS_DSP_QUEUE 1
#else
// Simulation fallback — used on x86 and any platform where the real dspqueue
// SDK headers are not available (including Android strict-compile checks).

#include <deque>
#include <map>
#include <memory>
#include <mutex>
#include <condition_variable>

class DspQueueBase;

using DspQueueMap = std::map<uint64_t, DspQueueBase *>;

uint64_t register_queue(DspQueueBase *);
void remove_queue(uint64_t id) noexcept;
DspQueueBase *find_shared_base_queue(uint64_t id);

// If running on x86, then we use a simple queue using standard containers and condition variables.
//
// This is the base type (not type specific).
class DspQueueBase {
  public:
    DspQueueBase() { m_q_id = register_queue(this); }

    virtual ~DspQueueBase() { remove_queue(m_q_id); }

    uint64_t id() const { return m_q_id; }

  private:
    uint64_t m_q_id = 0;
};

// Note that we're not modeling a queue of a limited size, so we can always send.
template <typename T> class DspQueueImpl : public DspQueueBase, public std::enable_shared_from_this<DspQueueImpl<T>> {
  public:
    using value_type = T;
    struct data_type {
        value_type val{};
        BufItem bufitem;
        size_t msg_len = sizeof(value_type);
    };
    using cb_type = std::function<void(const data_type &)>;
    using this_type = DspQueueImpl<T>;

    DspQueueImpl(cb_type callback) : m_cb(callback) {}

    void send(data_type &&data, bool dsp_side)
    {
        if (dsp_side) {
            // A send, from the DSP, is just handled immediately by the receive callback.
            m_cb(data);
        } else {
            std::unique_lock lk{m_mtx};

            m_q.emplace_back(data);
            m_packet_count.fetch_add(1, std::memory_order_relaxed);

            lk.unlock();
            m_data_avail.notify_one();
        }
    }

    data_type recv()
    {
        std::unique_lock lk{m_mtx};

        m_data_avail.wait(lk, [this] { return !m_q.empty(); });

        auto x = m_q.front();
        m_q.pop_front();

        return x;
    }

    bool recv_noblock(data_type &data)
    {
        std::unique_lock lk{m_mtx};

        if (m_q.empty()) return false;

        data = m_q.front();
        m_q.pop_front();

        return true;
    }

    std::shared_ptr<this_type> get_this() { return this->shared_from_this(); }

    uint64_t packet_count() const { return m_packet_count.load(std::memory_order_relaxed); }

  private:
    std::mutex m_mtx;
    std::condition_variable m_data_avail;

    std::deque<data_type> m_q;
    cb_type m_cb;
    std::atomic<uint64_t> m_packet_count{0};
};

template <typename T> inline std::shared_ptr<DspQueueImpl<T>> find_shared_queue(uint64_t q_id)
{
    DspQueueImpl<T> *q = reinterpret_cast<DspQueueImpl<T> *>(find_shared_base_queue(q_id));
    if (!q) {
        throw_error("Shared queue (id=%" PRIu64 ") not found.", q_id);
    }

    return q->get_this();
}

// This is the outer wrapper for the queue.
template <typename T> class DspQueue {
  public:
    using value_type = T;
    using queue_type = DspQueueImpl<T>;
    using data_type = typename queue_type::data_type;
    using cb_type = std::function<void(const data_type &)>;
    using this_type = DspQueue<value_type>;

    // Creates and exports a queue.  Once created, the ID must be transported over to the NSP
    // using a FastRPC call.
    DspQueue(int, uint32_t, uint32_t, cb_type callback = cb_type{})
        : m_q(std::make_shared<queue_type>(callback)), m_dsp_side(false)
    {
    }

    // This imports a queue.  Use this on the skel (NSP) side.
    DspQueue(uint64_t q_id) : m_q(find_shared_queue<value_type>(q_id)), m_dsp_side(true) {}

    ~DspQueue() {}

    uint64_t queue_id() const { return m_q->id(); }

    uint64_t packet_count() const { return m_q->packet_count(); }
    void *handle() const { return nullptr; }
    void set_app_id([[maybe_unused]] uint32_t) {}
    void notify_start() {}
    void notify_end() {}

    void send(const value_type &v) { send(v, BufItem{}); }

    // Performs a blocking write.
    void send(const value_type &v, const BufItem &buf) { m_q->send(data_type{v, buf}, m_dsp_side); }

    // Send a message of a sub-type smaller than value_type (variable-size support).
    template <typename SubT> void send_as(const SubT &v)
    {
        static_assert(sizeof(SubT) <= sizeof(value_type), "SubT exceeds max queue element size");
        data_type d{};
        std::memcpy(&d.val, &v, sizeof(SubT));
        d.msg_len = sizeof(SubT);
        m_q->send(std::move(d), m_dsp_side);
    }

    // Send a variable-size message. Only `len` bytes are transmitted.
    void send_n(const void *data, size_t len)
    {
        data_type d{};
        std::memcpy(&d.val, data, len);
        d.msg_len = len;
        m_q->send(std::move(d), m_dsp_side);
    }

    // Perform a blocking read of the queue. Returns the value and buffer info, if relevant (file
    // descriptor and pointer).
    data_type recv() { return m_q->recv(); }

    bool recv_noblock(data_type &data) { return m_q->recv_noblock(data); }

  private:
    std::shared_ptr<queue_type> m_q;
    bool m_dsp_side;
};

namespace hnnx {
inline void set_queue_app_id(void *, uint32_t) {}
inline void notify_dspqueue_start(void *) {}
inline void notify_dspqueue_end(void *) {}
} // namespace hnnx

#define HAS_DSP_QUEUE 1
#endif

#ifdef HAS_DSP_QUEUE

using dma_va_tag = uint32_t;

inline static constexpr dma_va_tag UNMPPED = 0;
inline static constexpr dma_va_tag VAMISS = 1;
inline static constexpr dma_va_tag MAP = 2;
inline static constexpr dma_va_tag UNMAP = 3;
inline static constexpr dma_va_tag MADVISE = 4;

// Maximum number of VVAs in a single MADVISE message.
inline static constexpr uint32_t MADVISE_MAX_VVAS = 512;

// Message payload for the DMA virtual-address queue.
// Single-address messages (VAMISS, MAP, UNMAP, UNMPPED) use .single_address.vva and .single_address.va;
// batch messages (MADVISE) use .count and .vvas[].
struct DspQueueMsg {
    struct SingleAddress {
        uint64_t vva;
        uint64_t va;
    };

    dma_va_tag tag;
    uint32_t count; // MADVISE: number of valid entries in vvas[]; 0 for single messages
    union {
        SingleAddress single_address;
        uint64_t vvas[MADVISE_MAX_VVAS]; // MADVISE: VVAs for prefetch
    };
};

// Single-address message (24 bytes) — layout-compatible with the first 24 bytes
// of DspQueueMsg. Use with send_as<DspQueueSmallMsg>() to send only the tag,
// count, vva, and va fields without the unused trailing 48 bytes.
struct DspQueueSmallMsg {
    dma_va_tag tag;
    uint32_t count; // Always 0 for single-address messages
    uint64_t vva;
    uint64_t va;
};
static_assert(sizeof(DspQueueSmallMsg) == 24);

// MADVISE message — carries up to MADVISE_MAX_VVAS VVAs as uint64_t.
// Use send_n(&msg, msg.wire_size()) to send only the bytes needed.
struct DspQueueMadviseMsg {
    dma_va_tag tag;
    uint32_t count; // number of valid entries in vvas[]
    uint64_t vvas[MADVISE_MAX_VVAS]; // VVAs for prefetch

    // Actual byte size for this message given `count` valid entries.
    size_t wire_size() const
    {
        return offsetof(DspQueueMadviseMsg, vvas) + static_cast<size_t>(count) * sizeof(uint64_t);
    }
};

using UInt64Queue = DspQueue<DspQueueMsg>;

// Print a single DMA log entry: address and VA tag.
inline void print_dma_log_entry(const UInt64Queue::value_type &entry)
{
    static const char *tag_names[] = {"UNMPPED", "VAMISS", "MAP", "UNMAP", "MADVISE"};
    const uint32_t t = entry.tag;
    const char *tag_str = (t < 5) ? tag_names[t] : "UNKNOWN";
    if (t == MADVISE) {
        printf("DMA [%s] count=%" PRIu32 " vvas=[", tag_str, entry.count);
        for (uint32_t i = 0; i < entry.count && i < MADVISE_MAX_VVAS; i++)
            printf("%s0x%016" PRIx64, (i != 0) ? "," : "", entry.vvas[i]);
        printf("]\n");
    } else {
        printf("DMA src: 0x%016" PRIx64 " va: 0x%016" PRIx64 " [%s (%lu)]\n", entry.single_address.vva,
               entry.single_address.va, tag_str, static_cast<unsigned long>(t));
    }
}

#endif // HAS_DSP_QUEUE

// LCOV_EXCL_STOP

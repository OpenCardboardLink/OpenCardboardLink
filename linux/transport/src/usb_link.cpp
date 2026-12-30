#include "usb_link.h"

#include <algorithm>
#include <cstring>

#include "ocl/log.h"

namespace ocl::usb {
namespace {

std::chrono::steady_clock::time_point deadline_after(std::chrono::milliseconds timeout) {
    // Clamped, so that "forever" does not overflow.
    return std::chrono::steady_clock::now() +
           std::clamp(timeout, std::chrono::milliseconds(0), std::chrono::milliseconds(std::chrono::hours(24)));
}

}  // namespace

UsbLink::UsbLink(Context context, Handle handle, const Interface& interface, std::shared_ptr<LinkState> state)
    : context_(std::move(context)), handle_(std::move(handle)), interface_(interface), state_(std::move(state)) {}

std::unique_ptr<UsbLink> UsbLink::start(Context context, Handle handle, const Interface& interface,
                                        std::shared_ptr<LinkState> state) {
    std::unique_ptr<UsbLink> link(
        new UsbLink(std::move(context), std::move(handle), interface, std::move(state)));
    if (!link->begin()) return nullptr;
    return link;
}

bool UsbLink::begin() {
    const auto prepare = [this](Slot& slot, uint8_t endpoint, int size) {
        slot.link = this;
        slot.transfer = libusb_alloc_transfer(0);
        if (!slot.transfer) return false;
        // No libusb timeout: whoever waits has its own, and a head pose may take as long as it likes.
        libusb_fill_bulk_transfer(slot.transfer, handle_.get(), endpoint, slot.buffer.data(), size, on_done, &slot, 0);
        return true;
    };
    bool ok = prepare(flush_, interface_.bulk_out, 0);
    for (Slot& slot : reads_) ok = ok && prepare(slot, interface_.bulk_in, kBufferSize);
    for (Slot& slot : writes_) ok = ok && prepare(slot, interface_.bulk_out, 0);
    if (!ok) return false;

    std::lock_guard lock(mutex_);
    for (Slot& slot : reads_) ok = ok && submit(slot);
    // An earlier connection may have ended in the middle of a transfer. The phone would add our first bytes to it. An
    // empty packet ends that transfer; Android ignores it if there was none.
    ok = ok && submit(flush_);
    // Even after a failure, because transfers in flight must be collected before they can be freed.
    events_ = std::thread(&UsbLink::run, this);
    return ok;
}

UsbLink::~UsbLink() {
    close();
    if (events_.joinable()) events_.join();
    const auto free = [](Slot& slot) { libusb_free_transfer(slot.transfer); };  // accepts null
    std::for_each(reads_.begin(), reads_.end(), free);
    std::for_each(writes_.begin(), writes_.end(), free);
    free(flush_);
    if (handle_) handle_.reset();  // only if the thread never started
    state_->released = true;
}

Transport::ReadResult UsbLink::read(std::span<uint8_t> buffer, std::chrono::milliseconds timeout) {
    std::unique_lock lock(mutex_);
    readable_.wait_until(lock, deadline_after(timeout), [&] { return closed_ || failed_ || !received_.empty(); });
    if (closed_) return {Status::Closed, 0};
    if (received_.empty()) return {failed_ ? Status::Closed : Status::Timeout, 0};
    Slot& slot = *received_.front();
    const size_t available = static_cast<size_t>(slot.transfer->actual_length) - read_offset_;
    const size_t size = std::min(available, buffer.size());
    std::memcpy(buffer.data(), slot.buffer.data() + read_offset_, size);
    read_offset_ += size;
    if (size == available) {
        received_.pop_front();
        read_offset_ = 0;
        if (!failed_) submit(slot);
    }
    return {Status::Ok, size};
}

Transport::Status UsbLink::write(std::span<const uint8_t> transfer, std::chrono::milliseconds timeout) {
    if (transfer.empty()) return Status::Ok;
    if (transfer.size() > kBufferSize) {
        log("usb: refused to send a transfer of %zu bytes", transfer.size());
        close();
        return Status::Closed;
    }
    std::unique_lock lock(mutex_);
    Slot* slot = nullptr;
    writable_.wait_until(lock, deadline_after(timeout), [&] {
        const auto free = std::find_if(writes_.begin(), writes_.end(), [](const Slot& s) { return !s.in_flight; });
        slot = free == writes_.end() ? nullptr : &*free;
        return closed_ || failed_ || slot;
    });
    if (closed_ || failed_) return Status::Closed;
    if (!slot) {
        stuck_ = true;
        return Status::Timeout;
    }
    std::memcpy(slot->buffer.data(), transfer.data(), transfer.size());
    slot->transfer->length = static_cast<int>(transfer.size());
    // Callers avoid whole packets; if one slips through, the phone must not wait for the rest.
    slot->transfer->flags = LIBUSB_TRANSFER_ADD_ZERO_PACKET;
    return submit(*slot) ? Status::Ok : Status::Closed;
}

void UsbLink::close() {
    {
        std::lock_guard lock(mutex_);
        if (closed_) return;
        closed_ = true;
        linger_until_ = Clock::now() + kLinger;
    }
    readable_.notify_all();
    writable_.notify_all();
    wake_event_thread();
}

void UsbLink::run() {
    for (;;) {
        // close() interrupts this. The limit is for the case that another thread in libusb took the interrupt.
        timeval limit{0, 20'000};
        const int result = libusb_handle_events_timeout_completed(context_.get(), &limit, nullptr);
        std::unique_lock lock(mutex_);
        if (result != 0 && result != LIBUSB_ERROR_INTERRUPTED) {
            fail(libusb_error_name(result));
            lock.unlock();
            std::this_thread::sleep_for(std::chrono::milliseconds(1));  // do not spin if it keeps failing
            lock.lock();
        }
        if (!closed_ && !failed_) continue;
        const bool wait_for_writes = !failed_ && !stuck_ && writes_in_flight() && Clock::now() < linger_until_;
        if (cancel_all(!wait_for_writes)) break;
    }
    libusb_release_interface(handle_.get(), interface_.number);
    handle_.reset();
    state_->released = true;
}

void UsbLink::on_done(libusb_transfer* transfer) {
    Slot& slot = *static_cast<Slot*>(transfer->user_data);
    UsbLink& link = *slot.link;
    std::lock_guard lock(link.mutex_);
    link.finished(slot);
}

void UsbLink::finished(Slot& slot) {
    const libusb_transfer& t = *slot.transfer;
    const bool incoming = (t.endpoint & LIBUSB_ENDPOINT_DIR_MASK) == LIBUSB_ENDPOINT_IN;
    slot.in_flight = false;
    if (t.actual_length > 0) state_->phone_active = true;
    switch (t.status) {
        case LIBUSB_TRANSFER_COMPLETED:
            if (incoming && t.actual_length == 0) {
                if (!closed_ && !failed_) submit(slot);
            } else if (incoming) {
                received_.push_back(&slot);
                readable_.notify_one();
            } else if (t.actual_length != t.length) {
                fail("the phone took only part of a transfer");
            } else {
                writable_.notify_one();
            }
            break;
        case LIBUSB_TRANSFER_CANCELLED:
            if (!slot.cancelled) fail("a transfer was cancelled");
            break;
        case LIBUSB_TRANSFER_NO_DEVICE: fail("the phone was unplugged"); break;
        case LIBUSB_TRANSFER_STALL: fail("the phone refused a transfer"); break;
        case LIBUSB_TRANSFER_OVERFLOW: fail("the phone sent too much"); break;
        case LIBUSB_TRANSFER_ERROR:
        case LIBUSB_TRANSFER_TIMED_OUT:
        default: fail("transfer error, check the cable"); break;
    }
}

bool UsbLink::submit(Slot& slot) {
    slot.cancelled = false;
    const int result = libusb_submit_transfer(slot.transfer);
    if (result != 0) {
        fail(result == LIBUSB_ERROR_NO_DEVICE ? "the phone was unplugged" : libusb_error_name(result));
        return false;
    }
    slot.in_flight = true;
    slot.order = ++submitted_;
    return true;
}

void UsbLink::fail(const char* reason) {
    if (failed_) return;
    failed_ = true;
    if (!closed_) log("usb: connection lost: %s", reason);
    readable_.notify_all();
    writable_.notify_all();
}

bool UsbLink::writes_in_flight() const {
    return flush_.in_flight ||
           std::any_of(writes_.begin(), writes_.end(), [](const Slot& slot) { return slot.in_flight; });
}

/** True once nothing is in flight any more. */
bool UsbLink::cancel_all(bool also_writes) {
    bool idle = true;
    const auto cancel = [&](Slot& slot, bool now) {
        if (!slot.in_flight) return;
        idle = false;
        if (!now || slot.cancelled) return;
        slot.cancelled = true;
        libusb_cancel_transfer(slot.transfer);  // fails only if it is just finishing; on_done comes either way
    };
    for (Slot& slot : reads_) cancel(slot, true);
    // Newest first: otherwise a later transfer could still go out after an earlier one was taken away.
    std::array<Slot*, kWrites> newest_first;
    std::transform(writes_.begin(), writes_.end(), newest_first.begin(), [](Slot& slot) { return &slot; });
    std::sort(newest_first.begin(), newest_first.end(), [](Slot* a, Slot* b) { return a->order > b->order; });
    for (Slot* slot : newest_first) cancel(*slot, also_writes);
    cancel(flush_, also_writes);
    return idle;
}

}  // namespace ocl::usb

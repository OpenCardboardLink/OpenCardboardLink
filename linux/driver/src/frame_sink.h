#pragma once

#include <cstdint>
#include <memory>
#include <mutex>
#include <optional>

#include "ocl/ipc.h"

namespace ocl::driver {

/** The shared memory finished frames go into, and which slots of it are free. Any thread. */
class FrameSink {
public:
    /** A slot that nobody else writes to until publish() or cancel(). */
    struct Lease {
        std::shared_ptr<ipc::FrameMemory> memory;
        uint32_t slot = 0;
    };

    void connected(std::shared_ptr<ipc::DriverEnd> client);
    void disconnected();

    /** Makes new memory and tells the client, unless it has that size already. False if the client cannot be told. */
    bool configure(uint32_t width, uint32_t height);

    /** The client is done with a slot. */
    void done(uint32_t slot);

    bool wanted() const;
    /** What a frame must look like now. Nothing if there is no client. */
    std::optional<ipc::FrameBuffers> size() const;
    /** Nothing if there is no client, or it still works on all slots. */
    std::optional<Lease> acquire();
    /** False if the client is gone, has other memory by now, or cannot keep up. */
    bool publish(const Lease& lease, ipc::FrameReady frame);
    void cancel(const Lease& lease);

private:
    mutable std::mutex mutex_;
    std::shared_ptr<ipc::DriverEnd> client_;
    std::shared_ptr<ipc::FrameMemory> memory_;
    std::array<bool, ipc::kFrameSlots> busy_{};
};

}  // namespace ocl::driver

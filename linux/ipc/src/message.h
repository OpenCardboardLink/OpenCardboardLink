#pragma once

#include <algorithm>
#include <cstring>
#include <type_traits>

#include "ocl/ipc.h"

/** What both platforms send. */
namespace ocl::ipc {

inline constexpr uint32_t kMagic = 0x49434C4F;

/** First datagram in each direction. */
struct Greeting {
    uint32_t magic = kMagic;
    uint32_t version = kVersion;
};

inline uint64_t page_align(uint64_t size) { return (size + 4095) & ~uint64_t{4095}; }

/** Whether both sides may rely on these sizes. The size of the memory is checked elsewhere. */
inline bool sane(const FrameBuffers& layout) {
    return layout.width != 0 && layout.height != 0 && layout.width <= kMaxFrameSide && layout.height <= kMaxFrameSide &&
           layout.stride >= layout.width * 4 && layout.stride <= kMaxFrameSide * 8 &&
           layout.slot_bytes >= uint64_t{layout.stride} * layout.height && layout.slot_bytes <= (uint64_t{1} << 30);
}

/** The layout for new memory. */
inline FrameBuffers layout_for(uint32_t width, uint32_t height) {
    return {width, height, width * 4, page_align(uint64_t{width} * 4 * height)};
}

/** Reads the message with that index out of the datagram. */
template <class Variant, size_t I = 0>
bool unpack(uint32_t index, const uint8_t* data, size_t size, Variant& out) {
    if constexpr (I == std::variant_size_v<Variant>) {
        return false;
    } else {
        if (index != I) return unpack<Variant, I + 1>(index, data, size, out);
        using T = std::variant_alternative_t<I, Variant>;
        static_assert(std::is_trivially_copyable_v<T>);
        if (size != sizeof(T)) return false;
        T message;
        std::memcpy(static_cast<void*>(&message), data, sizeof message);
        out = message;
        return true;
    }
}

template <class Variant>
struct LargestOf;
template <class... T>
struct LargestOf<std::variant<T...>> {
    static constexpr size_t value = std::max({sizeof(T)...});
};

}  // namespace ocl::ipc

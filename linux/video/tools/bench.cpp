// Measures the video encoders of this PC: ocl-video-bench --help

#include <algorithm>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <thread>

#include "color.h"
#include "ocl/clock.h"
#include "ocl/video_encoder.h"

namespace {

constexpr const char* kUsage =
    "Usage: ocl-video-bench [options]\n"
    "  --size WxH         both eyes side by side (2560x1440)\n"
    "  --fps N            (60)\n"
    "  --bitrate KBPS     (40000)\n"
    "  --codec h264|h265  (h264)\n"
    "  --backend auto|nvenc|vaapi|software   (auto)\n"
    "  --device PATH      VAAPI render node, e.g. /dev/dri/renderD129\n"
    "  --frames N         (300)\n";

double ms(uint64_t ns) { return static_cast<double>(ns) / 1e6; }

/** A textured scene turning like a head movement. */
void draw(std::vector<uint8_t>& texture, uint32_t width, uint32_t height) {
    uint32_t noise = 1;
    for (uint32_t y = 0; y < height; ++y) {
        for (uint32_t x = 0; x < width; ++x) {
            noise = noise * 1664525 + 1013904223;
            const uint32_t block = ((x / 48) * 7919 + (y / 48) * 104729) % 200;
            uint8_t* p = &texture[(size_t{y} * width + x) * 4];
            p[0] = static_cast<uint8_t>(block + (noise >> 28));
            p[1] = static_cast<uint8_t>(y * 200 / height + (noise >> 28));
            p[2] = static_cast<uint8_t>((x * 13 + y * 5) / 16 % 240);
            p[3] = 255;
        }
    }
}

struct Times {
    std::vector<uint64_t> all;
    double at(double share) {
        std::ranges::sort(all);
        return ms(all[static_cast<size_t>(share * static_cast<double>(all.size() - 1))]);
    }
};

}  // namespace

int main(int argc, char** argv) {
    ocl::VideoSettings settings{2560, 1440, 60, 40000};
    unsigned long frames = 300;
    for (int i = 1; i < argc; i += 2) {
        const std::string option = argv[i];
        const char* value = i + 1 < argc ? argv[i + 1] : nullptr;
        bool good = value != nullptr;
        if (!good) {
        } else if (option == "--size") {
            good = std::sscanf(value, "%ux%u", &settings.width, &settings.height) == 2;
        } else if (option == "--fps") {
            settings.fps = static_cast<uint32_t>(std::strtoul(value, nullptr, 10));
        } else if (option == "--bitrate") {
            settings.bitrate_kbps = static_cast<uint32_t>(std::strtoul(value, nullptr, 10));
        } else if (option == "--frames") {
            frames = std::strtoul(value, nullptr, 10);
            good = frames >= 1 && frames <= 1'000'000;
        } else if (option == "--device") {
            settings.vaapi_device = value;
        } else if (option == "--codec") {
            good = !std::strcmp(value, "h264") || !std::strcmp(value, "h265");
            settings.codec = std::strcmp(value, "h265") ? ocl::VideoCodec::H264 : ocl::VideoCodec::H265;
        } else if (option == "--backend") {
            constexpr const char* kNames[] = {"auto", "nvenc", "vaapi", "software"};
            const auto name = std::ranges::find_if(kNames, [&](const char* n) { return !std::strcmp(n, value); });
            good = name != std::end(kNames);
            if (good) settings.backend = static_cast<ocl::VideoBackend>(name - std::begin(kNames));
        } else {
            good = false;
        }
        if (!good) {
            std::fputs(kUsage, option == "--help" || option == "-h" ? stdout : stderr);
            return option == "--help" || option == "-h" ? 0 : 2;
        }
    }

    std::string error;
    const uint64_t start = ocl::now_ns();
    const auto encoder = ocl::make_video_encoder(settings, error);
    if (!encoder) {
        std::fprintf(stderr, "%s\n", error.c_str());
        return 1;
    }
    std::printf("%s, %ux%u at %u fps, %u kbit/s, %u CPU threads, started in %.0f ms\n", encoder->name(), settings.width,
                settings.height, settings.fps, settings.bitrate_kbps, std::thread::hardware_concurrency(),
                ms(ocl::now_ns() - start));

    constexpr uint32_t kMargin = 256;
    const uint32_t stride = (settings.width + kMargin) * 4;
    std::vector<uint8_t> texture(size_t{stride} * (settings.height + kMargin));
    draw(texture, settings.width + kMargin, settings.height + kMargin);
    std::vector<uint8_t> yuv(size_t{settings.width} * settings.height * 3 / 2);

    Times convert, encode;
    size_t total = 0, largest = 0, largest_keyframe = 0;
    ocl::EncodedFrame out;
    for (unsigned long i = 0; i < frames; ++i) {
        const uint32_t x = static_cast<uint32_t>(i * 5 % kMargin), y = static_cast<uint32_t>(i * 2 % kMargin);
        const auto picture = std::span<const uint8_t>(texture).subspan(size_t{y} * stride + size_t{x} * 4);
        uint64_t before = ocl::now_ns();
        ocl::video::rgba_to_yuv420(picture.data(), stride, settings.width, settings.height,
                                   {yuv.data(), yuv.data() + size_t{settings.width} * settings.height, nullptr,
                                    settings.width, settings.width});
        convert.all.push_back(ocl::now_ns() - before);
        before = ocl::now_ns();
        if (!encoder->encode(picture, stride, i % 120 == 60, out, error)) {
            std::fprintf(stderr, "frame %lu: %s\n", i, error.c_str());
            return 1;
        }
        encode.all.push_back(ocl::now_ns() - before);
        total += out.data.size();
        (out.keyframe ? largest_keyframe : largest) =
            std::max(out.keyframe ? largest_keyframe : largest, out.data.size());
    }
    const double average = static_cast<double>(total) / static_cast<double>(frames);
    std::printf("color conversion alone:      median %6.2f ms, 99%% %6.2f ms\n", convert.at(0.5), convert.at(0.99));
    std::printf("encode, with conversion:     median %6.2f ms, 99%% %6.2f ms, a frame lasts %.2f ms\n", encode.at(0.5),
                encode.at(0.99), 1000.0 / settings.fps);
    std::printf("frame size: average %.0f bytes (%.1f Mbit/s), largest %zu, largest keyframe %zu\n", average,
                average * 8 * settings.fps / 1e6, largest, largest_keyframe);
    if (encode.at(0.99) > 1000.0 / settings.fps) std::printf("Too slow for this frame rate.\n");
    return 0;
}

#include <chrono>
#include <thread>

#include "fake_libusb.h"
#include "ocl/test.h"
#include "ocl/transport.h"

using namespace ocl;
using namespace ocl::usb;
using namespace std::chrono_literals;
using Status = Transport::Status;

namespace {

const Interface kMtp{0, 0x06, 0x01, 0x01, 0x81, 0x01};
const Interface kOldMtp{0, 0xff, 0xff, 0x00, 0x81, 0x01};
const Interface kAdb{1, 0xff, 0x42, 0x01, 0x82, 0x02};
const Interface kHid{0, 0x03, 0x01, 0x01};
const Interface kStorage{0, 0x08, 0x06, 0x50, 0x81, 0x01};

Device device(uint16_t vendor, uint16_t product, std::vector<Interface> interfaces, uint8_t device_class = 0) {
    static uint8_t address = 1;
    return {1, address++, vendor, product, device_class, std::move(interfaces)};
}

fake::PhonePtr accessory(uint16_t product = 0x2d00) {
    auto phone = std::make_shared<fake::Phone>();
    phone->info = device(0x18d1, product, {{0, 0xff, 0xff, 0x00, 0x83, 0x04}});
    if (product == 0x2d01) phone->info.interfaces.push_back(kAdb);
    return phone;
}

/** A phone as plugged in. After the start request it leaves and comes back as `then`. */
fake::PhonePtr phone(fake::PhonePtr then, std::vector<Interface> interfaces = {kMtp}) {
    auto result = std::make_shared<fake::Phone>();
    result->info = device(0x04e8, 0x6860, std::move(interfaces));
    result->protocol = 2;
    result->on_start = [then, old = std::weak_ptr(result)] {
        fake::unplug(old.lock());
        if (then) fake::plug_in(then);
    };
    return result;
}

/** Each test starts with an empty bus and must leave nothing open. */
struct Bench {
    std::unique_ptr<Connector> connector = make_usb_connector();
    std::string problem;
    std::unique_ptr<Transport> connect() { return connector->try_connect(problem); }
    bool problem_has(const char* text) const { return problem.find(text) != std::string::npos; }
    ~Bench() {
        fake::unplug_all();
        CHECK(fake::open_handles() == 0);
        CHECK(fake::violations() == 0);
    }
};

std::vector<uint8_t> bytes(size_t size, uint8_t value) { return std::vector<uint8_t>(size, value); }

auto elapsed(auto action) {
    const auto start = std::chrono::steady_clock::now();
    action();
    return std::chrono::steady_clock::now() - start;
}

}  // namespace

TEST(filter_finds_phones) {
    CHECK(may_be_phone(device(0x04e8, 0x6860, {kMtp})));
    CHECK(may_be_phone(device(0x04e8, 0x6860, {kOldMtp})));
    CHECK(may_be_phone(device(0x1234, 0x0001, {kMtp})));
    CHECK(may_be_phone(device(0x1234, 0x0001, {kStorage, kAdb})));
    CHECK(may_be_phone(device(0x22b8, 0x2e24, {{0, 0xe0, 0x01, 0x03}}, 0xef)));
    CHECK(is_surely_android(device(0x04e8, 0x6860, {kMtp})));
    CHECK(!is_surely_android(device(0x04a9, 0x0001, {kMtp})));  // could be a camera
}

TEST(filter_leaves_other_devices_alone) {
    CHECK(!may_be_phone(device(0x1d6b, 0x0002, {{0, 0x09, 0, 0}}, 0x09)));
    CHECK(!may_be_phone(device(0x04e8, 0x0001, {kHid})));
    CHECK(!may_be_phone(device(0x04e8, 0x61f5, {kStorage})));                         // Samsung SSD
    CHECK(!may_be_phone(device(0x04e8, 0x3301, {{0, 0x07, 0x01, 0x02}, kOldMtp})));   // Samsung printer
    CHECK(!may_be_phone(device(0x0bda, 0x8153, {kOldMtp})));                          // network adapter
    CHECK(!may_be_phone(device(0x17ef, 0x3082, {kOldMtp})));                          // the same in a Lenovo dock
    CHECK(!may_be_phone(device(0x8087, 0x0026, {{0, 0xe0, 0x01, 0x01}}, 0xe0)));      // Bluetooth
    CHECK(!may_be_phone(device(0x0403, 0x6001, {{0, 0xff, 0xff, 0xff, 0x81, 0x02}})));  // serial adapter
    CHECK(!may_be_phone(device(0x046d, 0x0825, {{0, 0x0e, 0x01, 0}, {1, 0x01, 0x01, 0}}, 0xef)));
    CHECK(!may_be_phone(device(0x04e8, 0x6860, {})));
}

TEST(accessory_ids_and_interface) {
    for (uint16_t product = 0x2d00; product <= 0x2d06; ++product) {
        const bool data = product == 0x2d00 || product == 0x2d01 || product == 0x2d04 || product == 0x2d05;
        CHECK(is_accessory(device(0x18d1, product, {})) == data);
    }
    CHECK(!is_accessory(device(0x04e8, 0x2d00, {})));
    const Device both = device(0x18d1, 0x2d01, {kAdb, {3, 0xff, 0xff, 0x00, 0x81, 0x01}});
    CHECK(accessory_interface(both) && accessory_interface(both)->number == 3);
    CHECK(!accessory_interface(device(0x18d1, 0x2d01, {kAdb})));
    CHECK(!accessory_interface(device(0x18d1, 0x2d00, {{0, 0xff, 0xff, 0, 0x81, 0}})));
}

TEST(nothing_plugged_in) {
    Bench b;
    CHECK(elapsed([&] { CHECK(!b.connect()); }) < 300ms);
    CHECK(b.problem.empty());
}

TEST(switches_a_phone_to_accessory_mode) {
    Bench b;
    const auto after = accessory();
    const auto before = phone(after);
    fake::plug_in(before);
    const auto link = b.connect();
    CHECK(link != nullptr);
    CHECK(b.problem.empty());
    const std::vector<std::string> expected = {
        std::string("OpenCardboardLink\0", 18), std::string("OpenCardboardLink PC\0", 21),
        std::string("Streams PC VR to this phone\0", 28), std::string("1\0", 2),
        std::string("https://github.com/OpenCardboardLink/OpenCardboardLink\0", 55), std::string("\0", 1)};
    CHECK(before->strings == expected);
    CHECK(after->clear_halts == 2);
    CHECK(after->questions == 0);
}

TEST(waits_for_the_phone_between_calls) {
    Bench b;
    const auto before = phone(nullptr);
    fake::plug_in(before);
    CHECK(elapsed([&] { CHECK(!b.connect()); }) < 1200ms);
    CHECK(b.problem_has("Waiting"));
    // Another phone is not started meanwhile.
    const auto other = phone(nullptr);
    fake::plug_in(other);
    CHECK(!b.connect());
    CHECK(other->questions == 0);
    fake::plug_in(accessory(0x2d01));
    CHECK(b.connect() != nullptr);
}

TEST(tells_what_a_phone_does_instead_of_switching) {
    const auto until = [](Bench& b, const char* text) {
        for (int i = 0; i < 30 && !b.problem_has(text); ++i) CHECK(!b.connect());
        return b.problem_has(text);
    };
    {
        Bench b;
        const auto stubborn = phone(nullptr);
        stubborn->on_start = [p = stubborn.get()] { p->strings.clear(); };
        fake::plug_in(stubborn);
        CHECK(until(b, "Restart the phone"));
        CHECK(stubborn->questions == 3);
    }
    {
        Bench b;
        fake::plug_in(phone(nullptr));
        CHECK(until(b, "did not come back"));
        fake::plug_in(phone(accessory()));
        CHECK(b.connect() != nullptr);
        CHECK(b.problem.empty());
    }
}

TEST(asks_a_device_only_once) {
    Bench b;
    auto camera = std::make_shared<fake::Phone>();
    camera->info = device(0x04a9, 0x1234, {kMtp});
    fake::plug_in(camera);
    for (int i = 0; i < 3; ++i) CHECK(!b.connect());
    CHECK(camera->questions == 1);
    CHECK(b.problem.empty());
    // Plugged in again it gets a new address and may be something else.
    fake::unplug(camera);
    CHECK(!b.connect());
    fake::plug_in(camera);
    CHECK(!b.connect());
    CHECK(camera->questions == 2);
}

TEST(phone_without_accessory_support) {
    Bench b;
    const auto p = phone(nullptr);
    p->protocol = 0;
    fake::plug_in(p);
    for (int i = 0; i < 2; ++i) {
        CHECK(!b.connect());
        CHECK(b.problem_has("does not support"));
    }
    CHECK(p->questions == 1);
}

TEST(phone_that_does_not_answer_is_asked_three_times) {
    Bench b;
    const auto p = phone(nullptr);
    p->protocol = LIBUSB_ERROR_TIMEOUT;
    fake::plug_in(p);
    for (int i = 0; i < 5; ++i) CHECK(!b.connect());
    CHECK(p->questions == 3);
    CHECK(b.problem_has("does not answer"));
}

TEST(unrelated_devices_are_not_opened) {
    Bench b;
    auto adapter = std::make_shared<fake::Phone>();
    adapter->info = device(0x0bda, 0x8153, {kOldMtp});
    fake::plug_in(adapter);
    CHECK(!b.connect());
    CHECK(adapter->opens == 0);
}

TEST(permission_denied) {
    Bench b;
    const auto p = phone(accessory());
    p->open_error = LIBUSB_ERROR_ACCESS;
    fake::plug_in(p);
    CHECK(elapsed([&] { CHECK(!b.connect()); }) < 1200ms);
#ifdef _WIN32
    CHECK(b.problem_has("Zadig"));
#else
    CHECK(b.problem_has("permission denied"));
    CHECK(b.problem_has("linux/README.md"));
#endif
    // It works as soon as access is there, without plugging in again.
    fake::locked([&] { p->open_error = 0; });
    CHECK(b.connect() != nullptr);
}

TEST(permission_denied_for_something_else_is_not_a_phone_problem) {
    Bench b;
    auto camera = std::make_shared<fake::Phone>();
    camera->info = device(0x04a9, 0x1234, {kMtp});
    camera->open_error = LIBUSB_ERROR_ACCESS;
    fake::plug_in(camera);
    CHECK(!b.connect());
    CHECK(b.problem.empty());
}

TEST(waits_for_udev_after_the_switch) {
    Bench b;
    const auto after = accessory();
    after->open_error = LIBUSB_ERROR_ACCESS;
    fake::plug_in(phone(after));
    std::thread udev([&] {
        std::this_thread::sleep_for(200ms);
        fake::locked([&] { after->open_error = 0; });
    });
    const auto link = b.connect();
    udev.join();
    CHECK(link != nullptr);
}

TEST(interface_in_use) {
    Bench b;
    const auto p = accessory();
    p->claim_error = LIBUSB_ERROR_BUSY;
    fake::plug_in(p);
    CHECK(!b.connect());
    CHECK(b.problem_has("Another program"));
}

TEST(sends_and_receives) {
    Bench b;
    const auto p = accessory();
    fake::plug_in(p);
    const auto link = b.connect();
    CHECK(link != nullptr);
    if (!link) return;
    for (uint8_t i = 1; i <= 20; ++i) CHECK(link->write(bytes(100u * i + 1, i), 1s) == Status::Ok);
    // One more than written: the empty packet at the start.
    CHECK(fake::eventually([&] { return p->received.size() == 21; }));
    fake::locked([&] {
        CHECK(p->received[0].empty());
        for (uint8_t i = 1; i <= 20 && i < p->received.size(); ++i) CHECK(p->received[i] == bytes(100u * i + 1, i));
    });

    std::vector<uint8_t> buffer(16384);
    for (uint8_t i = 1; i <= 20; ++i) fake::send(p, bytes(i, i));
    for (uint8_t i = 1; i <= 20; ++i) {
        const auto r = link->read(buffer, 1s);
        CHECK(r.status == Status::Ok && r.size == i && buffer[0] == i && buffer[i - 1u] == i);
    }
    fake::send(p, {});
    CHECK(link->read(buffer, 30ms).status == Status::Timeout);
    fake::send(p, bytes(16384, 7));
    CHECK(link->read(buffer, 1s).size == 16384);
    CHECK(fake::transfers_in_flight(0x80) == 4);
    // A smaller buffer than asked for loses nothing.
    fake::send(p, bytes(10, 9));
    CHECK(link->read(std::span(buffer).first(6), 1s).size == 6);
    CHECK(link->read(std::span(buffer).first(6), 1s).size == 4);
}

TEST(write_times_out_until_the_app_opens) {
    Bench b;
    const auto p = accessory();
    p->app_reads = false;
    fake::plug_in(phone(p));
    auto link = b.connect();
    CHECK(link != nullptr);
    if (!link) return;
    for (int i = 0; i < 3; ++i) CHECK(link->write(bytes(33, 1), 20ms) == Status::Ok);
    CHECK(link->write(bytes(33, 1), 20ms) == Status::Timeout);
    CHECK(fake::max_out_in_flight() == 3);
    link->close();
    // The old object may still exist when the next connection is made.
    const auto second = b.connect();
    CHECK(second != nullptr);
    CHECK(p->resets == 0);  // we started it, so the app just is not open yet
    if (!second) return;
    CHECK(second->write(bytes(33, 2), 20ms) == Status::Ok);
    fake::locked([&] { p->app_reads = true; });
    CHECK(fake::eventually([&] { return p->received.size() == 2; }));
    fake::locked([&] { CHECK(p->received.size() == 2 && p->received[1] == bytes(33, 2)); });
}

TEST(silent_leftover_accessory_is_reset_once) {
    Bench b;
    const auto p = accessory();
    p->app_reads = false;
    fake::plug_in(p);
    for (int i = 0; i < 4; ++i) {
        const auto link = b.connect();
        CHECK(link != nullptr);
        if (link) CHECK(link->write(bytes(33, 1), 1ms) == Status::Ok);
    }
    CHECK(p->resets == 1);
}

TEST(reset_brings_a_leftover_phone_back) {
    Bench b;
    const auto stale = accessory(), fresh = accessory();
    stale->app_reads = false;
    const auto normal = phone(fresh);
    stale->on_reset = [&] {
        fake::unplug(stale);
        fake::plug_in(normal);
    };
    fake::plug_in(stale);
    b.connect().reset();
    CHECK(b.connect() != nullptr);
    CHECK(normal->strings.size() == 6);
}

TEST(working_leftover_accessory_is_not_reset) {
    Bench b;
    const auto p = accessory();
    fake::plug_in(p);
    for (int i = 0; i < 3; ++i) {
        const auto link = b.connect();
        CHECK(link && link->write(bytes(33, 1), 100ms) == Status::Ok);
    }
    CHECK(p->resets == 0);
}

TEST(close_wakes_reader_and_writer) {
    Bench b;
    const auto p = accessory();
    p->app_reads = false;
    fake::plug_in(p);
    const auto link = b.connect();
    CHECK(link != nullptr);
    if (!link) return;
    for (int i = 0; i < 3; ++i) link->write(bytes(33, 1), 0ms);
    std::thread reader([&] {
        std::vector<uint8_t> buffer(16384);
        CHECK(link->read(buffer, 1h).status == Status::Closed);
    });
    std::thread writer([&] { CHECK(link->write(bytes(33, 1), std::chrono::milliseconds::max()) == Status::Closed); });
    std::this_thread::sleep_for(20ms);
    CHECK(elapsed([&] {
              link->close();
              reader.join();
              writer.join();
          }) < 500ms);
    CHECK(link->write(bytes(33, 1), 1ms) == Status::Closed);
}

TEST(close_lets_the_last_message_arrive) {
    Bench b;
    const auto p = accessory();
    p->app_reads = false;
    fake::plug_in(p);
    auto link = b.connect();
    CHECK(link != nullptr);
    if (!link) return;
    CHECK(link->write(bytes(33, 5), 1s) == Status::Ok);
    link->close();
    fake::locked([&] { p->app_reads = true; });
    link.reset();
    CHECK(p->received.size() == 2);
}

TEST(unplugging_ends_the_connection) {
    Bench b;
    const auto p = accessory();
    p->app_reads = false;
    fake::plug_in(p);
    const auto link = b.connect();
    CHECK(link != nullptr);
    if (!link) return;
    for (int i = 0; i < 3; ++i) link->write(bytes(33, 1), 0ms);
    std::thread writer([&] { CHECK(link->write(bytes(33, 1), 5s) == Status::Closed); });
    std::thread reader([&] {
        std::vector<uint8_t> buffer(16384);
        CHECK(link->read(buffer, 5s).status == Status::Closed);
    });
    std::this_thread::sleep_for(20ms);
    CHECK(elapsed([&] {
              fake::unplug(p);
              reader.join();
              writer.join();
          }) < 1s);
    CHECK(fake::eventually([] { return true; }));
    CHECK(!b.connect());
}

TEST(received_data_survives_unplugging) {
    Bench b;
    const auto p = accessory();
    fake::plug_in(p);
    const auto link = b.connect();
    CHECK(link != nullptr);
    if (!link) return;
    fake::send(p, bytes(5, 1));
    std::this_thread::sleep_for(50ms);
    fake::unplug(p);
    std::this_thread::sleep_for(50ms);
    std::vector<uint8_t> buffer(16384);
    CHECK(link->read(buffer, 1s).size == 5);
    CHECK(link->read(buffer, 1s).status == Status::Closed);
}

TEST(transfer_errors_end_the_connection) {
    for (const auto status : {LIBUSB_TRANSFER_ERROR, LIBUSB_TRANSFER_STALL, LIBUSB_TRANSFER_OVERFLOW,
                              LIBUSB_TRANSFER_CANCELLED}) {
        Bench b;
        const auto p = accessory();
        fake::plug_in(p);
        const auto link = b.connect();
        CHECK(link != nullptr);
        if (!link) return;
        fake::break_transfers(p, status);
        std::vector<uint8_t> buffer(16384);
        CHECK(link->read(buffer, 1s).status == Status::Closed);
        CHECK(link->write(bytes(33, 1), 1s) == Status::Closed);
    }
}

TEST(oversized_transfer_is_refused) {
    Bench b;
    fake::plug_in(accessory());
    const auto link = b.connect();
    CHECK(link && link->write(bytes(16385, 1), 1s) == Status::Closed);
}

TEST(both_directions_under_load) {
    Bench b;
    const auto p = accessory();
    fake::plug_in(p);
    const auto link = b.connect();
    CHECK(link != nullptr);
    if (!link) return;
    constexpr int kCount = 3000;
    std::thread writer([&] {
        for (int i = 0; i < kCount; ++i) CHECK(link->write(bytes(1001, static_cast<uint8_t>(i)), 2s) == Status::Ok);
    });
    std::thread sender([&] {
        for (int i = 0; i < kCount; ++i) fake::send(p, bytes(65, static_cast<uint8_t>(i)));
    });
    std::vector<uint8_t> buffer(16384);
    bool in_order = true;
    for (int i = 0; i < kCount; ++i) {
        const auto r = link->read(buffer, 2s);
        in_order = in_order && r.size == 65 && buffer[64] == static_cast<uint8_t>(i);
    }
    CHECK(in_order);
    writer.join();
    sender.join();
    CHECK(fake::eventually([&] { return p->received.size() == kCount + 1; }));
    fake::locked([&] {
        for (size_t i = 1; i < p->received.size(); ++i) in_order = in_order && p->received[i][0] == uint8_t(i - 1);
    });
    CHECK(in_order);
}

TEST_MAIN()

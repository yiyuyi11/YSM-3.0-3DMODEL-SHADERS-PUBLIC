#include <gtest/gtest.h>

#include <array>
#include <cstdint>
#include <string>

#include <codec/zstd.h>

namespace ysm::codec {
namespace {
BufferManaged Compress(BufferViewR input) {
    auto bound = ZstdGetCompressMaxSize(input.size()).value();
    BufferManaged compressed(bound);
    auto size = ZstdCompress(input, compressed, 16).value();
    compressed.resize(size);
    return compressed;
}

BufferManaged CompressMt(BufferViewR input, int workers) {
    auto bound = ZstdGetCompressMaxSize(input.size()).value();
    BufferManaged compressed(bound);
    auto size = ZstdCompressMt(input, compressed, 16, workers, 1 << 20).value();
    compressed.resize(size);
    return compressed;
}

// Compressible bytes over several 1 MiB jobs.
BufferManaged Sample() {
    BufferManaged input(3 * (1 << 20) + 12345);
    std::uint32_t state = 1;
    for (std::size_t i = 0; i < input.size(); ++i) {
        state = state * 1664525u + 1013904223u;
        const auto noise = static_cast<unsigned>(state >> 28);
        input.data()[i] = static_cast<Byte>((i / 64) % 7 == 0 ? noise : i % 13);
    }
    return input;
}

TEST(ZstdTest, MultithreadedBytesDoNotDependOnWorkerCount) {
    auto input = Sample();
    auto one = CompressMt(input, 1);
    auto four = CompressMt(input, 4);
    ASSERT_EQ(one.size(), four.size());
    EXPECT_TRUE(Cmp(one, four));

    BufferManaged output(input.size());
    BufferView output_view = output;
    auto result = ZstdDecompress(one, output_view);
    ASSERT_TRUE(result.ok()) << result.status();
    EXPECT_EQ(result.value(), input.size());
    EXPECT_TRUE(Cmp(output, input));
}

TEST(ZstdTest, FixedOutputAcceptsEmptyFrame) {
    BufferManaged input;
    auto compressed = Compress(input);
    BufferManaged output;
    BufferView output_view = output;

    auto result = ZstdDecompress(compressed, output_view);

    ASSERT_TRUE(result.ok()) << result.status();
    EXPECT_EQ(result.value(), 0);
}

TEST(ZstdTest, FixedOutputReportsActualDecodedSize) {
    const std::array input{Byte{1}, Byte{2}, Byte{3}, Byte{4}};
    auto compressed = Compress(input);
    BufferManaged output(input.size() + 3);
    BufferView output_view = output;

    auto result = ZstdDecompress(compressed, output_view);

    ASSERT_TRUE(result.ok()) << result.status();
    EXPECT_EQ(result.value(), input.size());
    EXPECT_TRUE(Cmp(Slice(output, 0, input.size()), input));
}

TEST(ZstdTest, FixedOutputRejectsCorruptFrame) {
    const std::array input{Byte{1}, Byte{2}, Byte{3}, Byte{4}};
    auto compressed = Compress(input);
    compressed.data()[0] ^= Byte{0x7f};
    BufferManaged output(input.size());
    BufferView output_view = output;

    auto result = ZstdDecompress(compressed, output_view);

    ASSERT_FALSE(result.ok());
    EXPECT_EQ(result.status().code(), absl::StatusCode::kDataLoss);
    EXPECT_NE(result.status().message().find("zstd frame"), std::string::npos);
}
}  // namespace
}  // namespace ysm::codec

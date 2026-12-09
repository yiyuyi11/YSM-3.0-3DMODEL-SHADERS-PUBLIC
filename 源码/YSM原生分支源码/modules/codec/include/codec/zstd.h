#pragma once

#include "buffer_managed.h"
#include "err.h"

namespace ysm::codec {
absl::StatusOr<size_t> ZstdGetCompressMaxSize(size_t uncompress_size);
absl::StatusOr<size_t> ZstdCompress(BufferViewR input, BufferView dst,
                                    int level);
// One zstd frame made by `workers` threads (zstd's multithreaded mode) from
// jobs of `job_size` bytes. The bytes depend on the level and the job size,
// never on the number of workers; they differ from ZstdCompress's. Unimplemented
// when zstd was built without multithreading.
absl::StatusOr<size_t> ZstdCompressMt(BufferViewR input, BufferView dst,
                                      int level, int workers, int job_size);
absl::Status ZstdDecompress(BufferViewR input, BufferManaged& dst);
absl::StatusOr<size_t> ZstdDecompress(BufferViewR input, BufferView dst);
}  // namespace ysm::codec

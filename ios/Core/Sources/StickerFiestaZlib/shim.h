#include <zlib.h>

static inline int stickerfiesta_inflate_raw_init(z_stream *stream) {
    // ZIP method 8 stores raw DEFLATE without a zlib or gzip header.
    return inflateInit2(stream, -MAX_WBITS);
}

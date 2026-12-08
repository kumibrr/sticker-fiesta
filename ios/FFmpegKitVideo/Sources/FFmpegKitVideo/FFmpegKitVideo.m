#import "FFmpegKitVideo.h"

#import <ffmpegkit/FFmpegKit.h>
#import <ffmpegkit/ReturnCode.h>
#import <zlib.h>

@implementation StickerFiestaNativeMedia

+ (nullable NSData *)inflateStickerGzip:(NSData *)input {
    if (input.length == 0 || input.length > 2 * 1024 * 1024) {
        return nil;
    }

    z_stream stream = {0};
    // A 16-bit window flag selects a gzip header and validates its checksum.
    if (inflateInit2(&stream, 16 + MAX_WBITS) != Z_OK) {
        return nil;
    }

    stream.next_in = (Bytef *)input.bytes;
    stream.avail_in = (uInt)input.length;
    NSMutableData *output = [NSMutableData data];
    unsigned char buffer[16384];
    const NSUInteger limit = 4 * 1024 * 1024;
    int status;
    do {
        stream.next_out = buffer;
        stream.avail_out = sizeof(buffer);
        status = inflate(&stream, Z_NO_FLUSH);
        NSUInteger produced = sizeof(buffer) - stream.avail_out;
        if (produced > limit - output.length) {
            inflateEnd(&stream);
            return nil;
        }
        [output appendBytes:buffer length:produced];
    } while (status == Z_OK);

    BOOL valid = status == Z_STREAM_END && stream.avail_in == 0 && output.length > 0;
    inflateEnd(&stream);
    return valid ? output : nil;
}

+ (BOOL)runFFmpeg:(NSArray<NSString *> *)arguments {
    @autoreleasepool {
        FFmpegSession *session = [FFmpegKit executeWithArguments:arguments];
        ReturnCode *result = [session getReturnCode];
        return result != nil && [ReturnCode isSuccess:result];
    }
}

@end

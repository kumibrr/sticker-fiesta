#import <Foundation/Foundation.h>

NS_ASSUME_NONNULL_BEGIN

@interface StickerFiestaNativeMedia : NSObject

+ (nullable NSData *)inflateStickerGzip:(NSData *)input
    NS_SWIFT_NAME(inflateStickerGzip(_:));

+ (BOOL)runFFmpeg:(NSArray<NSString *> *)arguments
    NS_SWIFT_NAME(runFFmpeg(_:));

@end

NS_ASSUME_NONNULL_END

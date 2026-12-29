#import <AVFoundation/AVFoundation.h>

@interface EqualizerTap : NSObject

+ (void)configure:(NSDictionary *)settings;
+ (void)attach:(AVPlayerItem *)item;

@end

#import "./include/just_audio/EqualizerTap.h"
#import <MediaToolbox/MediaToolbox.h>
#import <os/lock.h>

#define MAX_BANDS 32
#define MAX_CHANNELS 8

typedef struct {
    BOOL on;
    double preamp, width, crossfeed;
    int count;
    double bands[MAX_BANDS][4];
} Settings;

typedef struct {
    Settings settings;
    int version;
    double rate;
    BOOL interleaved;
    double coefs[MAX_BANDS][5];
    BOOL active[MAX_BANDS];
    double state[MAX_BANDS][MAX_CHANNELS][2];
    double mix, fade, gain, release, lowpass, low[2];
} Engine;

static os_unfair_lock lock = OS_UNFAIR_LOCK_INIT;
static Settings latest = {.preamp = 1, .width = 1};
static int latestVersion = 1;

static BOOL design(double *k, const double *band, double rate) {
    int type = (int)band[0];
    double freq = band[1], db = band[2];
    if (db == 0 || freq >= rate * 0.49) return NO;
    double a = pow(10, db / 40);
    double w = 2 * M_PI * freq / rate;
    double alpha = sin(w) / (2 * band[3]);
    double b0, b1, b2, a0, a1, a2;
    if (type == 0) {
        b0 = 1 + alpha * a;
        b1 = a1 = -2 * cos(w);
        b2 = 1 - alpha * a;
        a0 = 1 + alpha / a;
        a2 = 1 - alpha / a;
    } else {
        double sign = type == 1 ? 1 : -1;
        double c = sign * cos(w);
        double root = 2 * sqrt(a) * alpha;
        b0 = a * ((a + 1) - (a - 1) * c + root);
        b1 = sign * 2 * a * ((a - 1) - (a + 1) * c);
        b2 = a * ((a + 1) - (a - 1) * c - root);
        a0 = (a + 1) + (a - 1) * c + root;
        a1 = sign * -2 * ((a - 1) + (a + 1) * c);
        a2 = (a + 1) + (a - 1) * c - root;
    }
    k[0] = b0 / a0;
    k[1] = b1 / a0;
    k[2] = b2 / a0;
    k[3] = a1 / a0;
    k[4] = a2 / a0;
    return YES;
}

static void update(Engine *e) {
    if (!os_unfair_lock_trylock(&lock)) return;
    BOOL changed = e->version != latestVersion;
    if (changed) {
        e->settings = latest;
        e->version = latestVersion;
    }
    os_unfair_lock_unlock(&lock);
    if (!changed) return;
    for (int i = 0; i < e->settings.count; i++) {
        e->active[i] = design(e->coefs[i], e->settings.bands[i], e->rate);
    }
}

static void run(Engine *e, double *frame, int channels) {
    const Settings *s = &e->settings;
    if (!s->on && e->mix == 0) return;
    e->mix = s->on ? fmin(1, e->mix + e->fade) : fmax(0, e->mix - e->fade);
    double wet[MAX_CHANNELS];
    for (int c = 0; c < channels; c++) {
        double x = frame[c] * s->preamp;
        for (int i = 0; i < s->count; i++) {
            if (!e->active[i]) continue;
            const double *k = e->coefs[i];
            double *z = e->state[i][c];
            double y = k[0] * x + z[0];
            z[0] = k[1] * x - k[3] * y + z[1];
            z[1] = k[2] * x - k[4] * y;
            x = y;
        }
        wet[c] = x;
    }
    if (channels == 2) {
        double mid = (wet[0] + wet[1]) / 2;
        double side = (wet[0] - wet[1]) / 2 * s->width;
        double left = mid + side, right = mid - side;
        e->low[0] += (left - e->low[0]) * e->lowpass;
        e->low[1] += (right - e->low[1]) * e->lowpass;
        wet[0] = (left + s->crossfeed * e->low[1]) / (1 + s->crossfeed);
        wet[1] = (right + s->crossfeed * e->low[0]) / (1 + s->crossfeed);
    }
    double peak = 0;
    for (int c = 0; c < channels; c++) peak = fmax(peak, fabs(wet[c]));
    e->gain = fmin(e->gain + (1 - e->gain) * e->release, peak > 0.98 ? 0.98 / peak : 1);
    for (int c = 0; c < channels; c++) frame[c] += (wet[c] * e->gain - frame[c]) * e->mix;
}

static void tapInit(MTAudioProcessingTapRef tap, void *info, void **storage) {
    *storage = calloc(1, sizeof(Engine));
}

static void tapFinalize(MTAudioProcessingTapRef tap) {
    free(MTAudioProcessingTapGetStorage(tap));
}

static void tapPrepare(MTAudioProcessingTapRef tap, CMItemCount maxFrames, const AudioStreamBasicDescription *format) {
    Engine *e = MTAudioProcessingTapGetStorage(tap);
    memset(e, 0, sizeof(Engine));
    BOOL isFloat = (format->mFormatFlags & kAudioFormatFlagIsFloat) && format->mBitsPerChannel == 32;
    e->rate = isFloat ? format->mSampleRate : 0;
    e->interleaved = !(format->mFormatFlags & kAudioFormatFlagIsNonInterleaved);
    e->fade = 1 / (0.02 * format->mSampleRate);
    e->release = 1 - exp(-1 / (0.15 * format->mSampleRate));
    e->lowpass = 1 - exp(-2 * M_PI * 700 / format->mSampleRate);
    e->gain = 1;
}

static void tapUnprepare(MTAudioProcessingTapRef tap) {
}

static void tapProcess(MTAudioProcessingTapRef tap, CMItemCount frames, MTAudioProcessingTapFlags flags, AudioBufferList *list, CMItemCount *framesOut, MTAudioProcessingTapFlags *flagsOut) {
    OSStatus status = MTAudioProcessingTapGetSourceAudio(tap, frames, list, flagsOut, NULL, framesOut);
    Engine *e = MTAudioProcessingTapGetStorage(tap);
    if (status != noErr || e->rate == 0) return;
    int channels = e->interleaved ? list->mBuffers[0].mNumberChannels : list->mNumberBuffers;
    if (channels > MAX_CHANNELS) return;
    if (*flagsOut & kMTAudioProcessingTapFlag_StartOfStream) {
        memset(e->state, 0, sizeof(e->state));
        memset(e->low, 0, sizeof(e->low));
    }
    update(e);
    float *samples[MAX_CHANNELS];
    int stride = e->interleaved ? channels : 1;
    for (int c = 0; c < channels; c++) {
        samples[c] = e->interleaved ? (float *)list->mBuffers[0].mData + c : list->mBuffers[c].mData;
    }
    double frame[MAX_CHANNELS];
    for (CMItemCount n = 0; n < *framesOut; n++) {
        for (int c = 0; c < channels; c++) frame[c] = samples[c][n * stride];
        run(e, frame, channels);
        for (int c = 0; c < channels; c++) samples[c][n * stride] = (float)frame[c];
    }
}

@implementation EqualizerTap

+ (NSHashTable<AVPlayerItem *> *)items {
    static NSHashTable *items;
    static dispatch_once_t once;
    dispatch_once(&once, ^{
        items = [NSHashTable weakObjectsHashTable];
    });
    return items;
}

+ (void)configure:(NSDictionary *)settings {
    NSArray<NSNumber *> *bands = settings[@"bands"];
    Settings s = {
        .on = [settings[@"on"] boolValue],
        .preamp = pow(10, [settings[@"preamp"] doubleValue] / 20),
        .width = [settings[@"width"] doubleValue],
        .crossfeed = [settings[@"crossfeed"] doubleValue],
        .count = MIN((int)bands.count / 4, MAX_BANDS),
    };
    for (int i = 0; i < s.count * 4; i++) s.bands[i / 4][i % 4] = bands[i].doubleValue;
    os_unfair_lock_lock(&lock);
    latest = s;
    latestVersion++;
    os_unfair_lock_unlock(&lock);
    if (s.on) {
        for (AVPlayerItem *item in [self items]) [self tap:item];
    }
}

+ (void)attach:(AVPlayerItem *)item {
    [[self items] addObject:item];
    if (latest.on) [self tap:item];
}

+ (void)tap:(AVPlayerItem *)item {
    if (item.audioMix) return;
    __weak AVPlayerItem *weakItem = item;
    AVAsset *asset = item.asset;
    [asset loadValuesAsynchronouslyForKeys:@[@"tracks"] completionHandler:^{
        dispatch_async(dispatch_get_main_queue(), ^{
            AVAssetTrack *track = [asset tracksWithMediaType:AVMediaTypeAudio].firstObject;
            if (!track || !weakItem || weakItem.audioMix) return;
            MTAudioProcessingTapCallbacks callbacks;
            callbacks.version = kMTAudioProcessingTapCallbacksVersion_0;
            callbacks.clientInfo = NULL;
            callbacks.init = tapInit;
            callbacks.finalize = tapFinalize;
            callbacks.prepare = tapPrepare;
            callbacks.unprepare = tapUnprepare;
            callbacks.process = tapProcess;
            MTAudioProcessingTapRef tap = NULL;
            if (MTAudioProcessingTapCreate(kCFAllocatorDefault, &callbacks, kMTAudioProcessingTapCreationFlag_PostEffects, &tap) != noErr) return;
            AVMutableAudioMixInputParameters *input = [AVMutableAudioMixInputParameters audioMixInputParametersWithTrack:track];
            input.audioTapProcessor = tap;
            CFRelease(tap);
            AVMutableAudioMix *mix = [AVMutableAudioMix audioMix];
            mix.inputParameters = @[input];
            weakItem.audioMix = mix;
        });
    }];
}

@end

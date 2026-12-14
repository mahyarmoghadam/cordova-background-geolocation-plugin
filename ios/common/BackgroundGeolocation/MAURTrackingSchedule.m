//
//  MAURTrackingSchedule.m
//  BackgroundGeolocation
//
#import "MAURTrackingSchedule.h"

static NSString * const kWindowsKey = @"MAURTrackingWindows";
static NSString * const kOwnerKey = @"MAURTrackingWindowsOwner";
static NSString * const kStopReasonKey = @"MAURTrackingStopReason";
static NSString * const kStopOwnerKey = @"MAURTrackingStopOwner";
static NSString * const kArmedKey = @"MAURTrackingArmed";

@implementation MAURTrackingSchedule

+ (void) saveWindows:(NSArray<NSDictionary*>*)windows owner:(NSNumber*)owner
{
    NSMutableArray *valid = [NSMutableArray array];
    for (NSDictionary *w in windows ?: @[]) {
        if (![w isKindOfClass:[NSDictionary class]]) continue;
        NSNumber *start = w[@"start"];
        NSNumber *end = w[@"end"];
        if (![start isKindOfClass:[NSNumber class]] || ![end isKindOfClass:[NSNumber class]]) continue;
        if (end.longLongValue <= start.longLongValue) continue;
        [valid addObject:@[start, end]];
    }
    [valid sortUsingComparator:^NSComparisonResult(id a, id b) {
        NSNumber *startA = (NSNumber *)((NSArray *)a)[0];
        NSNumber *startB = (NSNumber *)((NSArray *)b)[0];
        return [startA compare:startB];
    }];
    // Owner and windows together under the stop-reason lock: a concurrent setStopReason
    // never pairs one user's windows with another user's owner.
    @synchronized (self) {
        NSUserDefaults *defaults = [NSUserDefaults standardUserDefaults];
        if ([owner isKindOfClass:[NSNumber class]]) {
            [defaults setObject:owner forKey:kOwnerKey];
        } else {
            [defaults removeObjectForKey:kOwnerKey];
        }
        [defaults setObject:valid forKey:kWindowsKey];
        [defaults synchronize];
    }
}

+ (void) setStopReason:(NSString*)reason
{
    @synchronized (self) {
        NSUserDefaults *defaults = [NSUserDefaults standardUserDefaults];
        [defaults setObject:reason forKey:kStopReasonKey];
        id owner = [defaults objectForKey:kOwnerKey];
        if (owner != nil) {
            [defaults setObject:owner forKey:kStopOwnerKey];
        } else {
            [defaults removeObjectForKey:kStopOwnerKey];
        }
        // Must survive the app being terminated right after the stop.
        [defaults synchronize];
    }
}

+ (NSString*) stopReason
{
    return [[NSUserDefaults standardUserDefaults] stringForKey:kStopReasonKey];
}

+ (NSNumber*) stopReasonOwner
{
    id owner = [[NSUserDefaults standardUserDefaults] objectForKey:kStopOwnerKey];
    return [owner isKindOfClass:[NSNumber class]] ? owner : nil;
}

+ (void) clearStopReason
{
    @synchronized (self) {
        NSUserDefaults *defaults = [NSUserDefaults standardUserDefaults];
        [defaults removeObjectForKey:kStopReasonKey];
        [defaults removeObjectForKey:kStopOwnerKey];
        [defaults synchronize];
    }
}

+ (void) clearStopReasonIfOwner:(NSNumber*)owner
{
    @synchronized (self) {
        if ([self stopReason] == nil) return;
        NSNumber *current = [self stopReasonOwner];
        BOOL same = (owner == nil && current == nil) || (owner != nil && current != nil && [owner isEqualToNumber:current]);
        if (same) {
            [self clearStopReason];
        }
    }
}

+ (void) setArmed:(BOOL)armed
{
    @synchronized (self) {
        NSUserDefaults *defaults = [NSUserDefaults standardUserDefaults];
        [defaults setBool:armed forKey:kArmedKey];
        [defaults synchronize];
    }
}

+ (void) disarmWithStopReason:(NSString*)reason
{
    @synchronized (self) {
        // Disarm first: should the app die between the two writes, it stays stopped (a
        // relaunch does not resume); it is never left armed while the reason says stopped.
        [[NSUserDefaults standardUserDefaults] setBool:NO forKey:kArmedKey];
        [self setStopReason:reason]; // synchronizes; @synchronized is re-entrant
    }
}

+ (void) armClearingStopReason
{
    @synchronized (self) {
        NSUserDefaults *defaults = [NSUserDefaults standardUserDefaults];
        [defaults removeObjectForKey:kStopReasonKey];
        [defaults removeObjectForKey:kStopOwnerKey];
        [defaults setBool:YES forKey:kArmedKey];
        [defaults synchronize];
    }
}

+ (BOOL) isArmed
{
    id armed = [[NSUserDefaults standardUserDefaults] objectForKey:kArmedKey];
    if (armed == nil) {
        // Written by no start or stop yet (installs from before this key): armed unless a
        // stop reason is stored, which keeps the previous relaunch behaviour otherwise.
        return [self stopReason] == nil;
    }
    return [armed boolValue];
}

+ (NSArray<NSArray<NSNumber*>*>*) windows
{
    return [[NSUserDefaults standardUserDefaults] arrayForKey:kWindowsKey];
}

+ (long long) msFromDate:(NSDate*)date
{
    return (long long)([date timeIntervalSince1970] * 1000.0);
}

+ (BOOL) isAllowedAt:(NSDate*)date
{
    if ([self windows] == nil) {
        return YES; // never configured: unrestricted (backward compatible)
    }
    return [self currentWindowEndAt:date] != nil;
}

+ (NSDate*) currentWindowEndAt:(NSDate*)date
{
    long long now = [self msFromDate:date];
    for (NSArray<NSNumber*> *w in [self windows]) {
        if (now >= w[0].longLongValue && now < w[1].longLongValue) {
            return [NSDate dateWithTimeIntervalSince1970:w[1].doubleValue / 1000.0];
        }
    }
    return nil;
}

+ (NSDate*) nextWindowStartAfter:(NSDate*)date
{
    long long now = [self msFromDate:date];
    for (NSArray<NSNumber*> *w in [self windows]) {
        if (w[0].longLongValue > now) {
            return [NSDate dateWithTimeIntervalSince1970:w[0].doubleValue / 1000.0];
        }
    }
    return nil;
}

@end

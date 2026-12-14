//
//  MAURTrackingSchedule.h
//  BackgroundGeolocation
//
#import <Foundation/Foundation.h>

/**
 * Absolute tracking windows [start, end) in epoch ms, persisted in NSUserDefaults.
 * Never set = unrestricted; empty array = tracking blocked.
 */
@interface MAURTrackingSchedule : NSObject
+ (void) saveWindows:(NSArray<NSDictionary*>*)windows owner:(NSNumber*)owner;

/** Why tracking stopped ("user" / "auth"), with the windows owner at that time. */
+ (void) setStopReason:(NSString*)reason;
+ (NSString*) stopReason;
+ (NSNumber*) stopReasonOwner;
+ (void) clearStopReason;
/** Clears only while the reason still belongs to owner (a stale call cannot clear a newer stop). */
+ (void) clearStopReasonIfOwner:(NSNumber*)owner;
/**
 * Persisted armed state (survives the app being killed): YES after a valid start, NO after any
 * stop. A system relaunch on a location event resumes tracking only while armed.
 */
+ (void) setArmed:(BOOL)armed;
/** Disarms, then stores the reason (one lock; a kill in between leaves it disarmed without a reason). */
+ (void) disarmWithStopReason:(NSString*)reason;
/** A valid start: arms and clears the stop reason under one lock and one synchronize. */
+ (void) armClearingStopReason;
+ (BOOL) isArmed;
+ (BOOL) isAllowedAt:(NSDate*)date;
+ (NSDate*) currentWindowEndAt:(NSDate*)date;
+ (NSDate*) nextWindowStartAfter:(NSDate*)date;
@end

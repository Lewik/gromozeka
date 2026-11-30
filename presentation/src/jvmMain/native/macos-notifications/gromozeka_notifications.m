#import <AppKit/AppKit.h>
#import <Foundation/Foundation.h>
#import <dispatch/dispatch.h>

#pragma clang diagnostic push
#pragma clang diagnostic ignored "-Wdeprecated-declarations"

@interface GromozekaNotificationCenterDelegate : NSObject <NSUserNotificationCenterDelegate>
@end

@implementation GromozekaNotificationCenterDelegate

- (BOOL)userNotificationCenter:(NSUserNotificationCenter *)center
     shouldPresentNotification:(NSUserNotification *)notification {
    return YES;
}

@end

static GromozekaNotificationCenterDelegate *notificationDelegate(void) {
    static GromozekaNotificationCenterDelegate *delegate;
    static dispatch_once_t onceToken;
    dispatch_once(&onceToken, ^{
        delegate = [[GromozekaNotificationCenterDelegate alloc] init];
    });
    return delegate;
}

static void showNotification(NSString *title, NSString *message) {
    @autoreleasepool {
        NSUserNotification *notification = [[NSUserNotification alloc] init];
        notification.title = title;
        notification.informativeText = message;
        notification.contentImage = NSApp.applicationIconImage;

        NSUserNotificationCenter *center = NSUserNotificationCenter.defaultUserNotificationCenter;
        center.delegate = notificationDelegate();
        [center deliverNotification:notification];
    }
}

__attribute__((visibility("default")))
int gromozeka_macos_notifications_show(
    const char *titleUtf8,
    const char *messageUtf8
) {
    if (titleUtf8 == NULL || messageUtf8 == NULL) {
        return -1;
    }

    NSString *title = [NSString stringWithUTF8String:titleUtf8];
    NSString *message = [NSString stringWithUTF8String:messageUtf8];
    if (title == nil || message == nil) {
        return -2;
    }

    dispatch_block_t block = ^{
        showNotification(title, message);
    };
    if (NSThread.isMainThread) {
        block();
    } else {
        dispatch_async(dispatch_get_main_queue(), block);
    }
    return 1;
}

#pragma clang diagnostic pop

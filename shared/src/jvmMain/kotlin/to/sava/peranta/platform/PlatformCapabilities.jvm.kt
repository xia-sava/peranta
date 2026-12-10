package to.sava.peranta.platform

actual fun platformCapabilities(): PlatformCapabilities = PlatformCapabilities(
    canCaptureNotifications = false,
    canReceiveSms = false,
    hasReceiveSetup = false,
    requiresPostNotificationsPermission = false,
    supportsAutoStart = true,
)

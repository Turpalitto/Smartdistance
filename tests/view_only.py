"""Fail if an Android view-only APK contains the assisted-control implementation."""
import sys
import zipfile


def check(path):
    with zipfile.ZipFile(path) as apk:
        manifest = apk.read("AndroidManifest.xml")
        for value in ("BIND_ACCESSIBILITY_SERVICE", "RemoteControlService", "BIND_NOTIFICATION_LISTENER_SERVICE",
                      "android.permission.READ_SMS", "android.permission.RECEIVE_SMS"):
            if any(value.encode(fmt) in manifest for fmt in ("utf-8", "utf-16le")):
                raise ValueError(f"Forbidden manifest entry: {value}")
        for item in apk.namelist():
            if "accessibility_service_config" in item:
                raise ValueError(item)
            if item.endswith(".dex"):
                data = apk.read(item)
                for name in (b"RemoteControlService", b"AccessibilityInjector", b"dispatchGesture"):
                    if name in data:
                        raise ValueError(f"Unexpected control code in {item}: {name}")


if __name__ == "__main__":
    check(sys.argv[1])
    print("PASS — view-only APK")

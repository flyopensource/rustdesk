"""KDE Wayland privacy screen. RustDesk supplies a private control socket on fd 0."""
import os
from pathlib import Path
import sys
import tempfile

from PyQt6 import QtCore, QtDBus, QtGui, QtQml, QtQuick

# Probe imports and compile the embedded QML without mapping a surface, loading
# a KWin script or asking the user for screen sharing.
if sys.argv[2:] == ["--check"]:
    plugins = Path(QtCore.QLibraryInfo.path(QtCore.QLibraryInfo.LibraryPath.PluginsPath))
    if not any(plugins.glob("platforms/libqwayland*.so")):
        raise RuntimeError("Missing Qt Wayland platform plugin")
    if not (plugins / "wayland-shell-integration/liblayer-shell.so").is_file():
        raise RuntimeError("Missing KDE LayerShell Qt plugin")
    os.environ["QT_QPA_PLATFORM"] = "offscreen"
    app = QtGui.QGuiApplication(["rustdesk-privacy-check"])
    engine = QtQml.QQmlEngine()
    component = QtQml.QQmlComponent(engine)
    component.setData(sys.argv[1].encode(), QtCore.QUrl())
    if not component.isReady():
        raise RuntimeError(component.errorString())
    sys.exit(0)

os.environ["QT_QPA_PLATFORM"] = "wayland"
os.environ["QT_WAYLAND_SHELL_INTEGRATION"] = "layer-shell"
app = QtGui.QGuiApplication(["rustdesk-privacy"])
if len(sys.argv) > 2 and sys.argv[2]:
    QtCore.QLocale.setDefault(QtCore.QLocale(sys.argv[2]))
bus = QtDBus.QDBusConnection.sessionBus()
scripting = QtDBus.QDBusInterface("org.kde.KWin", "/Scripting", "org.kde.kwin.Scripting", bus)
pending = {s.name() for s in app.screens()}
screensaver = "org.freedesktop.ScreenSaver"


def screen_call(method):
    return QtDBus.QDBusMessage.createMethodCall(screensaver, "/ScreenSaver", screensaver, method)


def is_locked():
    reply = bus.call(screen_call("GetActive"), QtDBus.QDBus.CallMode.Block, 500)
    return reply.signature() == "b" and reply.arguments() == [True]


class PrivacyScreen(QtCore.QObject):
    def __init__(self):
        super().__init__()
        self.windows = []
        self.parent_socket = QtCore.QSocketNotifier(0, QtCore.QSocketNotifier.Type.Read)
        self.parent_socket.activated.connect(self.disconnected)
        self.lock_timer = QtCore.QTimer(self)
        self.lock_timer.setInterval(1000)
        self.lock_timer.timeout.connect(self.check_lock)
        self.attempts = 0

    def disconnected(self):
        self.parent_socket.setEnabled(False)
        try:
            command = os.read(0, 1)
        except OSError:
            command = b""
        if command == b"Q" or pending:
            app.quit()
            return

        # The owner disconnected. Keep the cover until the compositor confirms
        # the lock, even if the request fails or the server is already gone.
        for window in self.windows:
            window.setProperty("locking", True)
        self.lock_timer.start()
        self.check_lock()

    def check_lock(self):
        if is_locked():
            app.quit()
            return
        if self.attempts < 3:
            self.attempts += 1
            bus.call(screen_call("Lock"), QtDBus.QDBus.CallMode.NoBlock)
        elif self.attempts == 3:
            self.attempts += 1
            print("KDE lock unconfirmed, keeping privacy screen until manual lock", file=sys.stderr)

    @QtCore.pyqtSlot(str)
    def covered(self, screen):
        if screen in pending:
            pending.remove(screen)
            if not pending:
                os.write(0, b"1")

    @QtCore.pyqtSlot(bool)
    def visibility(self, visible):
        if not visible:
            self.lost()

    @QtCore.pyqtSlot(bool)
    def locked(self, active):
        if active and is_locked():
            app.quit()

    @QtCore.pyqtSlot()
    def lost(self):
        if not self.lock_timer.isActive():
            app.exit(1)


# KWin, not Qt, decides which surfaces actually appear on each shared output.
script = """
let remaining = COUNT;
function watch(w) {
    if (w.pid !== PID || typeof w.excludeFromCapture !== "boolean") return;
    if (--remaining === 0) workspace.windowAdded.disconnect(watch);
    const frame = w.frameGeometry;
    const bounds = w.output.geometry;
    if (frame.x !== bounds.x || frame.y !== bounds.y ||
        frame.width !== bounds.width || frame.height !== bounds.height) return;
    w.excludeFromCapture = true;
    if (!w.excludeFromCapture) return;
    w.excludeFromCaptureChanged.connect(() => {
        if (!w.excludeFromCapture) callDBus("BUS", "/Privacy", "local.rustdesk_privacy.PrivacyScreen", "lost");
    });
    callDBus("BUS", "/Privacy", "local.rustdesk_privacy.PrivacyScreen", "covered", w.output.name);
}
workspace.windowAdded.connect(watch);
""".replace("PID", str(os.getpid())).replace("BUS", bus.baseService()).replace("COUNT", str(len(pending)))


def main():
    service = PrivacyScreen()
    if not bus.registerObject("/Privacy", service, QtDBus.QDBusConnection.RegisterOption.ExportAllSlots):
        raise RuntimeError("Cannot register privacy screen")
    engine = QtQml.QQmlEngine()
    component = QtQml.QQmlComponent(engine)
    component.setData(sys.argv[1].encode(), QtCore.QUrl())
    if not component.isReady() or not pending or len(pending) != len(app.screens()):
        raise RuntimeError(component.errorString() or "No distinct Wayland screens")
    name = "rustdesk-privacy-" + str(os.getpid())
    with tempfile.NamedTemporaryFile(mode="w", suffix=".js", dir=os.environ["XDG_RUNTIME_DIR"]) as source:
        source.write(script)
        source.flush()
        reply = scripting.call("loadScript", source.name, name)
        if reply.errorMessage() or reply.arguments()[0] < 0:
            raise RuntimeError("KWin refused the privacy script")
        try:
            path = f"/Scripting/Script{reply.arguments()[0]}"
            obj = QtDBus.QDBusInterface("org.kde.KWin", path, "org.kde.kwin.Script", bus)
            if obj.call("run").errorMessage():
                raise RuntimeError("KWin could not start privacy script")
            for screen in app.screens():
                window = component.createWithInitialProperties({"targetScreen": screen})
                window.setScreen(screen)
                service.windows.append(window)
                window.show()
                window.visibleChanged.connect(service.visibility)
            app.screenAdded.connect(service.lost)
            app.screenRemoved.connect(service.lost)
            bus.connect(screensaver, "/ScreenSaver", screensaver, "ActiveChanged", service.locked)
            QtCore.QTimer.singleShot(4000, lambda: service.lost() if pending else None)
            return app.exec()
        finally:
            scripting.call("unloadScript", name)


sys.exit(main())

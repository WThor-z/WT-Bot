// The tray follows the Rust service. Closing the Quick window frees its
// renderer, pairing code and status polling without losing the launcher.
#include <QApplication>
#include <QDesktopServices>
#include <QFile>
#include <QDir>
#include <QMenu>
#include <QProcess>
#include <QStandardPaths>
#include <QSystemTrayIcon>
#include <QUrl>

static void openWindow() {
    // On Hyprland, focus the existing window even on a different workspace.
    const auto focus = QStandardPaths::findExecutable("omarchy-launch-or-focus");
    if (!focus.isEmpty() && !qEnvironmentVariableIsEmpty("HYPRLAND_INSTANCE_SIGNATURE")
        && QProcess::startDetached(focus, {"^wtbot-desktop$", "uwsm-app -- gtk-launch wtbot-desktop.desktop"}))
        return;
    // Keep the window outside the tray service's cgroup so it can still
    // start the runtime after the user stops it from the window.
    QProcess::startDetached("systemd-run", {"--user", "--quiet", "--collect",
        QCoreApplication::applicationDirPath() + "/wtbot-desktop"});
}

int main(int argc, char *argv[]) {
    QApplication app(argc, argv);
    app.setQuitOnLastWindowClosed(false);
    app.setApplicationName("WT-Bot Runtime");
    app.setDesktopFileName("wtbot-desktop");
    QFile language(QDir::homePath() + "/.config/omarchy/language");
    const bool zh = !language.open(QIODevice::ReadOnly) || language.readAll().trimmed().startsWith("zh");
    QMenu menu;
    menu.addAction(zh ? "打开 WT-Bot Runtime" : "Open WT-Bot Runtime", &openWindow);
    menu.addAction(zh ? "打开安卓安装包目录" : "Open Android APK folder", [] {
        QDesktopServices::openUrl(QUrl::fromLocalFile(QCoreApplication::applicationDirPath() + "/Android"));
    });
    QSystemTrayIcon tray(QIcon::fromTheme("wtbot-desktop", QIcon(":/packaging/wtbot-desktop.svg")));
    tray.setToolTip(app.applicationName());
    tray.setContextMenu(&menu);
    QObject::connect(&tray, &QSystemTrayIcon::activated, &app, [](QSystemTrayIcon::ActivationReason why) {
        if (why == QSystemTrayIcon::Trigger || why == QSystemTrayIcon::DoubleClick) openWindow();
    });
    tray.show();
    return app.exec();
}

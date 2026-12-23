#include "theme.h"
#include <QDir>
#include <QFile>
#include <QGuiApplication>
#include <QJsonDocument>
#include <QProcess>
#include <QRegularExpression>
#include <QTimer>

Theme::Theme() {
    auto timer = new QTimer(this);
    timer->setSingleShot(true);
    connect(timer, &QTimer::timeout, this, &Theme::reload);
    connect(&watcher, &QFileSystemWatcher::fileChanged, this, [timer] { timer->start(150); });
    connect(&watcher, &QFileSystemWatcher::directoryChanged, this, [timer] { timer->start(150); });
    reload();
}

QString Theme::translate(const char *, const char *source, const char *, int) const {
    return messages.value(QString::fromUtf8(source)).toString();
}

void Theme::reload() {
    auto paths = watcher.files() + watcher.directories();
    if (!paths.isEmpty()) watcher.removePaths(paths);
    const auto current = QDir::homePath() + "/.local/state/omarchy/current";
    const auto config = QDir::homePath() + "/.config/omarchy";
    for (const auto &path : {current, current + "/theme", current + "/theme/colors.toml",
                             config, config + "/language"})
        if (QFileInfo::exists(path)) watcher.addPath(path);
    QFile colors(current + "/theme/colors.toml");
    accent = "#FFD60A";
    if (colors.open(QIODevice::ReadOnly)) {
        const QRegularExpression pattern(R"rx(^\s*accent\s*=\s*["'](#[\da-fA-F]{6})["'])rx",
                                          QRegularExpression::MultilineOption);
        const auto match = pattern.match(QString::fromUtf8(colors.readAll()));
        if (match.hasMatch()) accent = match.captured(1);
    }
    if (qEnvironmentVariableIsSet("HYPRLAND_INSTANCE_SIGNATURE")) {
        QProcess control;
        control.start("hyprctl", {"-j", "getoption", "decoration:rounding"});
        if (control.waitForFinished(300))
            radius = QJsonDocument::fromJson(control.readAllStandardOutput()).object()["int"].toInt();
        else control.kill();
    }
    QFile language(config + "/language");
    const auto code = language.open(QIODevice::ReadOnly) ? language.readAll().trimmed() : QByteArray("zh-CN");
    const QLocale locale(QString::fromUtf8(code));
    QLocale::setDefault(locale);
    QGuiApplication::setLayoutDirection(locale.textDirection());
    messages = {};
    QFile catalog(":/i18n/zh-CN.json");
    if (code.startsWith("zh") && catalog.open(QIODevice::ReadOnly))
        messages = QJsonDocument::fromJson(catalog.readAll()).object();
    emit changed();
}

#include "backend.h"
#include "theme.h"
#include <QDBusConnection>
#include <QDBusMessage>
#include <QGuiApplication>
#include <QIcon>
#include <QQmlApplicationEngine>
#include <QQmlContext>
#include <QQuickStyle>
#include <QQuickWindow>

int main(int argc, char **argv) {
    QGuiApplication app(argc, argv);
    app.setApplicationName("wtbot-desktop");
    app.setDesktopFileName("wtbot-desktop");
    app.setApplicationDisplayName("WT-Bot Runtime");
    app.setWindowIcon(QIcon(":/logo.svg"));
    QQuickStyle::setStyle("Material");

    auto bus = QDBusConnection::sessionBus();
    const QString name = "dev.wthor.WTBot.Desktop";
    if (bus.isConnected() && !bus.registerService(name)) {
        bus.send(QDBusMessage::createMethodCall(name, "/", "dev.wthor.WTBot.Desktop", "activate"));
        return 0;
    }

    Theme theme;
    app.installTranslator(&theme);
    Backend backend;
    QQmlApplicationEngine engine;
    engine.rootContext()->setContextProperty("backend", &backend);
    engine.rootContext()->setContextProperty("appearance", &theme);
    QObject::connect(&theme, &Theme::changed, &engine, &QQmlEngine::retranslate);
    engine.load(QUrl("qrc:/Main.qml"));
    if (engine.rootObjects().isEmpty()) return 1;

    bus.registerObject("/", name, &backend, QDBusConnection::ExportScriptableSlots);
    backend.setRunning(true);
    return app.exec();
}

#include "backend.h"
#include "theme.h"
#include <QGuiApplication>
#include <QJsonDocument>
#include <QJsonArray>
#include <QLocalServer>
#include <QLocalSocket>
#include <QQmlApplicationEngine>
#include <QQmlContext>
#include <QQuickItem>
#include <QQuickStyle>
#include <QQuickWindow>
#include <QTest>
#include <QtEndian>

class DesktopTest : public QObject {
    Q_OBJECT
private slots:
    void pairFromWindow() {
        const auto data = QDir::homePath() + "/.local/share/wtbot";
        QVERIFY(QDir().mkpath(data));
        QLocalServer server;
        QVERIFY(server.listen(data + "/runtime.sock"));
        bool paired = false;
        QJsonObject invitation;
        connect(&server, &QLocalServer::newConnection, this, [&] {
            auto s = server.nextPendingConnection();
            connect(s, &QLocalSocket::disconnected, s, &QObject::deleteLater);
            connect(s, &QLocalSocket::readyRead, s, [&, s] {
                if (s->bytesAvailable() < 4) return;
                const auto size = qFromBigEndian<quint32>(s->peek(4).constData());
                if (s->bytesAvailable() < 4 + size) return;
                const auto cmd = QJsonDocument::fromJson(s->readAll().mid(4)).object();
                QJsonValue reply;
                const auto action = cmd["command"].toString();
                if (action == "status") reply = QJsonObject{{"activeWork", 0}, {"workerPid", QJsonValue::Null},
                    {"relay", QJsonObject{{"state", "online"}}}};
                if (action == "models") reply = QJsonArray{QJsonObject{{"modelId", "example-chat-model"}}};
                if (action == "devices") reply = paired ? QJsonArray{QJsonObject{}} : QJsonArray{};
                if (action == "pair") {
                    invitation = cmd;
                    reply = QString("wtbot2.") + QString(460, 'a');
                }
                const auto message = QJsonDocument(QJsonObject{{"data", reply}}).toJson(QJsonDocument::Compact);
                const auto length = qToBigEndian<quint32>(message.size());
                s->write(reinterpret_cast<const char *>(&length), 4);
                s->write(message);
                s->disconnectFromServer();
            });
        });
        Theme theme;
        qApp->installTranslator(&theme);
        Backend backend;
        QQmlApplicationEngine engine;
        engine.rootContext()->setContextProperty("backend", &backend);
        engine.rootContext()->setContextProperty("appearance", &theme);
        engine.load(QUrl("qrc:/Main.qml"));
        QVERIFY(!engine.rootObjects().isEmpty());
        auto window = qobject_cast<QQuickWindow *>(engine.rootObjects().first());
        QVERIFY(QTest::qWaitForWindowExposed(window));
        auto pair = window->findChild<QQuickItem *>("pair");
        QVERIFY(pair);
        backend.refresh();
        QTRY_VERIFY(pair->isEnabled());
        auto save = [&](QString name) {
            QTest::qWait(160);
            const auto path = qEnvironmentVariable("WTBOT_CAPTURE_DIR");
            if (!path.isEmpty()) QVERIFY(window->grabWindow().save(path + "/" + name + ".png"));
        };
        save("desktop");
        QTest::mouseClick(window, Qt::LeftButton, Qt::NoModifier,
            pair->mapToScene(pair->boundingRect().center()).toPoint());
        QTRY_VERIFY(!backend.property("qr").toString().isEmpty());
        QVERIFY(invitation["relay"].toBool());
        QVERIFY(!invitation["manageBots"].toBool());
        save("pair");
        paired = true;
        QTRY_VERIFY_WITH_TIMEOUT(backend.property("qr").toString().isEmpty(), 6000);
        QCOMPARE(backend.property("info").toMap().value("devices").toInt(), 1);
    }
};

QTEST_MAIN(DesktopTest)
#include "desktop.moc"
